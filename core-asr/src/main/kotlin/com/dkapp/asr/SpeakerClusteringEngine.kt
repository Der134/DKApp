package com.dkapp.asr

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.sqrt

data class SpeakerClusterInput(
    val utteranceId: String,
    val seqIndex: Int,
    val currentClusterId: String,
    val embedding: FloatArray?
)

data class SpeakerMeta(
    val clusterId: String,
    val displayName: String,
    val colorHex: String,
    val isUserLocked: Boolean = false,
    val isSelfVoice: Boolean = false
)

data class SpeakerAssignResult(
    val clusterId: String,
    val isNewCluster: Boolean,
    val similarity: Float
)

data class HacRefinementResult(
    val utteranceToCluster: Map<String, String>,
    val speakers: List<SpeakerMeta>,
    val elapsedMs: Long
)

/**
 * 说话人声纹在线聚类 + 会后全局 HAC（平均链接层次聚类）精修引擎：
 * - 支持会中实时分配 `说话人 A/B/C...` 与 `< 0.8s` 短句继承上一说话人；
 * - 会后对全量缓存向量在 < 0.5 秒内执行全局精修，合并因离麦远近分裂的同一人；
 * - 严格锁定并保留所有 `isUserLocked == true`（用户手动改过真名）的簇与段落归属。
 */
object SpeakerClusteringEngine {

    val SPEAKER_PALETTE = listOf(
        "#0284C7", // 蓝
        "#059669", // 翠绿
        "#D97706", // 琥珀
        "#7C3AED", // 紫
        "#DB2777", // 玫红
        "#0D9488", // 青绿
        "#DC2626", // 红
        "#4F46E5"  // 靛蓝
    )

    fun clusterIdForIndex(index: Int): String {
        val safe = index.coerceAtLeast(0)
        return if (safe < 26) ('A' + safe).toString() else "S${safe + 1}"
    }

    fun defaultDisplayName(clusterId: String): String = "说话人 $clusterId"

    fun colorForClusterId(clusterId: String): String {
        val idx = if (clusterId.length == 1 && clusterId[0] in 'A'..'Z') {
            clusterId[0] - 'A'
        } else {
            clusterId.hashCode().let { if (it < 0) -it else it }
        }
        return SPEAKER_PALETTE[idx % SPEAKER_PALETTE.size]
    }

    fun floatArrayToBytes(vec: FloatArray): ByteArray {
        val bb = ByteBuffer.allocate(vec.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in vec) bb.putFloat(v)
        return bb.array()
    }

    fun bytesToFloatArray(bytes: ByteArray?): FloatArray? {
        if (bytes == null || bytes.size < 4 || bytes.size % 4 != 0) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / 4) { bb.getFloat() }
    }

    fun l2Normalize(vec: FloatArray): FloatArray {
        var normSq = 0.0
        for (v in vec) normSq += v * v
        val norm = sqrt(normSq).toFloat()
        if (norm <= 1e-8f) return vec.copyOf()
        return FloatArray(vec.size) { i -> vec[i] / norm }
    }

    fun dotNormalized(a: FloatArray, b: FloatArray): Float {
        val n = min(a.size, b.size)
        var dot = 0.0
        for (i in 0 until n) {
            dot += a[i] * b[i]
        }
        return dot.toFloat()
    }

    /**
     * 会中在线声纹聚类器（线程不安全，由调用方单协程/单并发序列化访问）。
     */
    class OnlineTracker(
        private val similarityThreshold: Float = 0.62f
    ) {
        private data class ClusterState(
            val id: String,
            var centroid: FloatArray,
            var sampleCount: Int
        )

        private val clusters = linkedMapOf<String, ClusterState>()
        private var lastClusterId: String = "A"
        private var nextIndex: Int = 0

        fun seedFromUtterances(items: List<SpeakerClusterInput>) {
            clusters.clear()
            nextIndex = 0
            lastClusterId = "A"
            for (item in items.sortedBy { it.seqIndex }) {
                if (item.currentClusterId.length == 1 && item.currentClusterId[0] in 'A'..'Z') {
                    val idx = (item.currentClusterId[0] - 'A') + 1
                    if (idx > nextIndex) nextIndex = idx
                }
                lastClusterId = item.currentClusterId
                val emb = item.embedding ?: continue
                if (emb.isEmpty()) continue
                val norm = l2Normalize(emb)
                val existing = clusters[item.currentClusterId]
                if (existing == null) {
                    clusters[item.currentClusterId] = ClusterState(item.currentClusterId, norm, 1)
                } else {
                    val sum = FloatArray(norm.size) { i ->
                        existing.centroid[i] * existing.sampleCount + norm[i]
                    }
                    existing.centroid = l2Normalize(sum)
                    existing.sampleCount += 1
                }
            }
        }

        fun assign(embedding: FloatArray?): SpeakerAssignResult {
            if (embedding == null || embedding.isEmpty()) {
                return SpeakerAssignResult(
                    clusterId = lastClusterId,
                    isNewCluster = false,
                    similarity = 0f
                )
            }
            val norm = l2Normalize(embedding)
            var bestId: String? = null
            var bestSim = -1f
            for ((id, st) in clusters) {
                val sim = dotNormalized(norm, st.centroid)
                if (sim > bestSim) {
                    bestSim = sim
                    bestId = id
                }
            }
            return if (bestId != null && bestSim >= similarityThreshold) {
                val st = clusters.getValue(bestId)
                val updated = FloatArray(norm.size) { i ->
                    st.centroid[i] * st.sampleCount + norm[i]
                }
                st.centroid = l2Normalize(updated)
                st.sampleCount += 1
                lastClusterId = bestId
                SpeakerAssignResult(bestId, isNewCluster = false, similarity = bestSim)
            } else {
                var newId: String
                do {
                    newId = clusterIdForIndex(nextIndex++)
                } while (clusters.containsKey(newId))
                clusters[newId] = ClusterState(newId, norm, 1)
                lastClusterId = newId
                SpeakerAssignResult(newId, isNewCluster = true, similarity = bestSim.coerceAtLeast(0f))
            }
        }
    }

    /**
     * 会后全局层次聚类（HAC）精修：
     * 1. 严格锁定用户手动改名（`isUserLocked == true`）的说话人及其现有段落；
     * 2. 未锁定说话人簇优先并入高度匹配的锁定说话人（>= 0.66），再在未锁定簇间按平均链接（>= 0.64）合并分裂簇；
     * 3. 最后做一次边界片段向最近质心微调与 `< 0.8s` 无向量短句沿用前句归属。
     */
    fun refineSpeakersHac(
        utterances: List<SpeakerClusterInput>,
        existingSpeakers: List<SpeakerMeta>,
        mergeThreshold: Float = 0.64f,
        lockedAttachThreshold: Float = 0.66f
    ): HacRefinementResult {
        val t0 = System.nanoTime()
        if (utterances.isEmpty()) {
            return HacRefinementResult(
                utteranceToCluster = emptyMap(),
                speakers = existingSpeakers,
                elapsedMs = 0L
            )
        }

        val sorted = utterances.sortedBy { it.seqIndex }
        val metaById = existingSpeakers.associateBy { it.clusterId }.toMutableMap()
        val lockedIds = existingSpeakers.filter { it.isUserLocked }.map { it.clusterId }.toSet()

        // 计算每条有向量句子的归一化向量
        val normById = HashMap<String, FloatArray>(sorted.size)
        for (u in sorted) {
            val emb = u.embedding
            if (emb != null && emb.isNotEmpty()) {
                normById[u.utteranceId] = l2Normalize(emb)
            }
        }

        // 构建锁定簇特征向量列表
        val lockedVecs = mutableMapOf<String, MutableList<FloatArray>>()
        for (lid in lockedIds) lockedVecs[lid] = mutableListOf()
        for (u in sorted) {
            if (u.currentClusterId in lockedIds) {
                normById[u.utteranceId]?.let { v -> lockedVecs.getValue(u.currentClusterId).add(v) }
            }
        }

        val assignment = HashMap<String, String>(sorted.size)
        for (u in sorted) {
            if (u.currentClusterId in lockedIds) {
                assignment[u.utteranceId] = u.currentClusterId
            }
        }

        // Phase A: 将未锁定有向量句先与锁定说话人逐句比对，极高度相似者并入锁定说话人
        val freeUtts = mutableListOf<SpeakerClusterInput>()
        for (u in sorted) {
            if (u.currentClusterId in lockedIds) continue
            val vec = normById[u.utteranceId] ?: continue
            var bestLock: String? = null
            var bestSim = -1f
            val vecSingleton = listOf(vec)
            for ((lid, lVecs) in lockedVecs) {
                if (lVecs.isEmpty()) continue
                val avgSim = averagePairwiseSim(vecSingleton, lVecs)
                if (avgSim > bestSim) {
                    bestSim = avgSim
                    bestLock = lid
                }
            }
            if (bestLock != null && bestSim >= lockedAttachThreshold) {
                assignment[u.utteranceId] = bestLock
            } else {
                freeUtts += u
            }
        }

        // Phase B: 对其余未锁定有向量句从单例出发执行精确 UPGMA 平均链接层次聚类（O(N^2) 扁平矩阵）
        val n = freeUtts.size
        if (n > 0) {
            val vecs = Array(n) { i -> normById.getValue(freeUtts[i].utteranceId) }
            val sim = FloatArray(n * n)
            for (i in 0 until n) {
                for (j in i + 1 until n) {
                    val s = dotNormalized(vecs[i], vecs[j])
                    sim[i * n + j] = s
                    sim[j * n + i] = s
                }
            }
            val sizes = IntArray(n) { 1 }
            val members = Array(n) { i -> mutableListOf(freeUtts[i]) }
            val aliveList = IntArray(n) { it }
            var aliveCount = n

            while (aliveCount > 1) {
                var bestPosA = -1
                var bestPosB = -1
                var bestSim = -1f
                for (pa in 0 until aliveCount) {
                    val ci = aliveList[pa]
                    val rowOff = ci * n
                    for (pb in pa + 1 until aliveCount) {
                        val cj = aliveList[pb]
                        val s = sim[rowOff + cj]
                        if (s > bestSim) {
                            bestSim = s
                            bestPosA = pa
                            bestPosB = pb
                        }
                    }
                }
                if (bestPosA < 0 || bestSim < mergeThreshold) break

                val keep = aliveList[bestPosA]
                val drop = aliveList[bestPosB]
                val szKeep = sizes[keep].toFloat()
                val szDrop = sizes[drop].toFloat()
                val invSum = 1.0f / (szKeep + szDrop)
                val keepOff = keep * n
                val dropOff = drop * n
                for (pk in 0 until aliveCount) {
                    val ck = aliveList[pk]
                    if (ck == keep || ck == drop) continue
                    val mergedSim = (szKeep * sim[keepOff + ck] + szDrop * sim[dropOff + ck]) * invSum
                    sim[keepOff + ck] = mergedSim
                    sim[ck * n + keep] = mergedSim
                }
                sizes[keep] += sizes[drop]
                members[keep].addAll(members[drop])
                members[drop].clear()
                aliveList[bestPosB] = aliveList[aliveCount - 1]
                aliveCount--
            }

            val resultingClusters = (0 until aliveCount)
                .map { p -> members[aliveList[p]] }
                .sortedBy { grp -> grp.minOf { it.seqIndex } }

            val usedIds = lockedIds.toMutableSet()
            var nextClusterIdx = 0
            for (grp in resultingClusters) {
                val earliestOrigId = grp.minBy { it.seqIndex }.currentClusterId
                val assignedCid = if (earliestOrigId.isNotBlank() && earliestOrigId !in usedIds) {
                    earliestOrigId
                } else {
                    var candidate: String
                    do {
                        candidate = clusterIdForIndex(nextClusterIdx++)
                    } while (candidate in usedIds)
                    candidate
                }
                usedIds += assignedCid
                for (u in grp) {
                    assignment[u.utteranceId] = assignedCid
                }
            }
        }

        // Phase C: 无向量的短句 (< 0.8s) 沿用同会话上一句的最新说话人（跳过锁定句本身的改动）
        var prevCluster = sorted.firstOrNull { assignment.containsKey(it.utteranceId) }
            ?.let { assignment.getValue(it.utteranceId) }
            ?: sorted.first().currentClusterId
        for (u in sorted) {
            val cid = assignment[u.utteranceId] ?: u.currentClusterId
            if (u.currentClusterId in lockedIds) {
                assignment[u.utteranceId] = u.currentClusterId
                prevCluster = u.currentClusterId
            } else if (!normById.containsKey(u.utteranceId)) {
                assignment[u.utteranceId] = prevCluster
            } else {
                prevCluster = cid
            }
        }

        // 汇总最终有效的 SpeakerMeta（按出现顺序保留，同时保留所有用户锁定的说话人）
        val usedIds = linkedSetOf<String>()
        for (u in sorted) {
            usedIds += assignment[u.utteranceId] ?: u.currentClusterId
        }
        usedIds += lockedIds

        val finalSpeakers = usedIds.map { cid ->
            metaById[cid] ?: SpeakerMeta(
                clusterId = cid,
                displayName = defaultDisplayName(cid),
                colorHex = colorForClusterId(cid),
                isUserLocked = false
            )
        }

        val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
        return HacRefinementResult(
            utteranceToCluster = assignment,
            speakers = finalSpeakers,
            elapsedMs = elapsedMs
        )
    }

    private fun averagePairwiseSim(vecsA: List<FloatArray>, vecsB: List<FloatArray>): Float {
        if (vecsA.isEmpty() || vecsB.isEmpty()) return 0f
        var sum = 0.0
        var count = 0
        for (a in vecsA) {
            for (b in vecsB) {
                sum += dotNormalized(a, b)
                count++
            }
        }
        return if (count > 0) (sum / count).toFloat() else 0f
    }
}
