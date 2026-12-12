package com.dkapp.asr

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.sqrt

data class SpeakerClusterInput(
    val utteranceId: String,
    val seqIndex: Int,
    val currentClusterId: String,
    val embedding: FloatArray?,
    val durationMs: Long = 2_000L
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
 * 说话人声纹在线聚类 + 会后全局 HAC（质心层次聚类）精修引擎（P13 校准版）：
 * - 适配真机 CAM++ (wespeaker 512d LM / 192d 通用 L2 余弦空间)；
 * - 在线防裂变：0.40f 吸附 + 灰区两句抱团试用期转正池 (0.42f, 2次命中方建新簇) + 时长加权质心；
 * - 会后防裂变：长句主干 (>=1.25s) 质心 HAC (0.41f) + <2句孤立微簇 0.25f 重吸收 + A/B/C 紧凑重编号 + 支持指定人数 K；
 * - 严格锁定并保留所有 `isUserLocked == true`（本人声纹 `SELF` 与用户改名）的簇与段落归属。
 */
object SpeakerClusteringEngine {

    const val DEFAULT_ONLINE_ATTACH_THRESHOLD = 0.40f
    const val DEFAULT_PROBATION_ATTACH_THRESHOLD = 0.42f
    const val DEFAULT_PROBATION_CONFIRM_COUNT = 2
    const val DEFAULT_HAC_MERGE_THRESHOLD = 0.41f
    const val DEFAULT_LOCKED_ATTACH_THRESHOLD = 0.44f
    const val DEFAULT_MICRO_REATTACH_THRESHOLD = 0.25f
    const val DEFAULT_ANCHOR_MIN_DURATION_MS = 1_250L
    const val DEFAULT_MIN_CLUSTER_UTTERANCES = 2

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

    private fun durationWeight(durationMs: Long): Float =
        (durationMs.toFloat() / 1_000f).coerceIn(0.8f, 6.0f)

    /**
     * 会中在线声纹聚类器（线程不安全，由调用方单协程/单并发序列化访问）。
     */
    class OnlineTracker(
        private val similarityThreshold: Float = DEFAULT_ONLINE_ATTACH_THRESHOLD,
        private val probationAttachThreshold: Float = DEFAULT_PROBATION_ATTACH_THRESHOLD,
        private val probationConfirmCount: Int = DEFAULT_PROBATION_CONFIRM_COUNT
    ) {
        private data class ClusterState(
            val id: String,
            val weightedSum: FloatArray,
            var centroid: FloatArray
        )

        private data class ProbationState(
            val weightedSum: FloatArray,
            var centroid: FloatArray,
            var hits: Int
        )

        private val clusters = linkedMapOf<String, ClusterState>()
        private val probationPool = ArrayList<ProbationState>()
        private var lastClusterId: String = "A"
        private var nextIndex: Int = 0

        fun seedFromUtterances(items: List<SpeakerClusterInput>) {
            clusters.clear()
            probationPool.clear()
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
                val w = durationWeight(item.durationMs)
                val existing = clusters[item.currentClusterId]
                if (existing == null) {
                    val ws = FloatArray(norm.size) { i -> norm[i] * w }
                    clusters[item.currentClusterId] = ClusterState(item.currentClusterId, ws, norm)
                } else {
                    for (i in existing.weightedSum.indices) {
                        if (i < norm.size) existing.weightedSum[i] += norm[i] * w
                    }
                    existing.centroid = l2Normalize(existing.weightedSum)
                }
            }
        }

        fun assign(embedding: FloatArray?, durationMs: Long = 2_000L): SpeakerAssignResult {
            if (embedding == null || embedding.isEmpty()) {
                return SpeakerAssignResult(
                    clusterId = lastClusterId,
                    isNewCluster = false,
                    similarity = 0f
                )
            }
            val norm = l2Normalize(embedding)
            val w = durationWeight(durationMs)

            if (clusters.isEmpty()) {
                val firstId = clusterIdForIndex(nextIndex++)
                val ws = FloatArray(norm.size) { i -> norm[i] * w }
                clusters[firstId] = ClusterState(firstId, ws, norm)
                lastClusterId = firstId
                return SpeakerAssignResult(firstId, isNewCluster = true, similarity = 1f)
            }

            var bestId: String? = null
            var bestSim = -1f
            for ((id, st) in clusters) {
                val sim = dotNormalized(norm, st.centroid)
                if (sim > bestSim) {
                    bestSim = sim
                    bestId = id
                }
            }
            if (bestId != null && bestSim >= similarityThreshold) {
                val st = clusters.getValue(bestId)
                for (i in st.weightedSum.indices) {
                    if (i < norm.size) st.weightedSum[i] += norm[i] * w
                }
                st.centroid = l2Normalize(st.weightedSum)
                lastClusterId = bestId
                return SpeakerAssignResult(bestId, isNewCluster = false, similarity = bestSim)
            }

            // Direct promotion if probation is disabled (confirmCount <= 1)
            if (probationConfirmCount <= 1) {
                val newId = nextAvailableClusterId()
                val ws = FloatArray(norm.size) { i -> norm[i] * w }
                clusters[newId] = ClusterState(newId, ws, norm)
                lastClusterId = newId
                return SpeakerAssignResult(newId, isNewCluster = true, similarity = bestSim.coerceAtLeast(0f))
            }

            // Probation pool: single outlier frame won't fragment speakers until a second consistent hit arrives
            var bestProbIdx = -1
            var bestProbSim = -1f
            for (idx in probationPool.indices) {
                val sim = dotNormalized(norm, probationPool[idx].centroid)
                if (sim > bestProbSim) {
                    bestProbSim = sim
                    bestProbIdx = idx
                }
            }

            if (bestProbIdx >= 0 && bestProbSim >= probationAttachThreshold) {
                val cand = probationPool.removeAt(bestProbIdx)
                for (i in cand.weightedSum.indices) {
                    if (i < norm.size) cand.weightedSum[i] += norm[i] * w
                }
                cand.centroid = l2Normalize(cand.weightedSum)
                cand.hits += 1
                if (cand.hits >= probationConfirmCount) {
                    val newId = nextAvailableClusterId()
                    clusters[newId] = ClusterState(newId, cand.weightedSum, cand.centroid)
                    lastClusterId = newId
                    return SpeakerAssignResult(newId, isNewCluster = true, similarity = bestProbSim)
                } else {
                    probationPool.add(cand)
                    return SpeakerAssignResult(lastClusterId, isNewCluster = false, similarity = bestProbSim)
                }
            }

            val ws = FloatArray(norm.size) { i -> norm[i] * w }
            probationPool.add(ProbationState(ws, norm, hits = 1))
            while (probationPool.size > MAX_PROBATION_POOL_SIZE) {
                probationPool.removeAt(0)
            }
            return SpeakerAssignResult(
                clusterId = lastClusterId,
                isNewCluster = false,
                similarity = bestSim.coerceAtLeast(0f)
            )
        }

        private fun nextAvailableClusterId(): String {
            var newId: String
            do {
                newId = clusterIdForIndex(nextIndex++)
            } while (clusters.containsKey(newId))
            return newId
        }

        private companion object {
            const val MAX_PROBATION_POOL_SIZE = 6
        }
    }

    private class WorkingCluster(
        val anchorMembers: MutableList<SpeakerClusterInput>,
        val attachedMembers: MutableList<SpeakerClusterInput>,
        val weightedSum: FloatArray,
        var totalWeight: Float,
        var centroid: FloatArray
    ) {
        val allMembersCount: Int get() = anchorMembers.size + attachedMembers.size
        fun earliestSeq(): Int {
            var m = Int.MAX_VALUE
            for (u in anchorMembers) if (u.seqIndex < m) m = u.seqIndex
            for (u in attachedMembers) if (u.seqIndex < m) m = u.seqIndex
            return m
        }
    }

    /**
     * 会后全局层次聚类（质心 HAC）精修：
     * 1. 严格锁定并保留用户手动改名 / 本人声纹 (`isUserLocked == true`) 的说话人及其现有段落；
     * 2. Phase A：未锁定长有效句与锁定说话人质心比对 (`>= lockedAttachThreshold`) 直接归并；
     * 3. Phase B：以 `>= anchorMinDurationMs` 长句为主干执行时长加权质心 HAC（支持自动阈值 `0.41f` 或指定人数 `targetSpeakerCount`）；短句有效向量按 `>= microReattachThreshold (0.25f)` 就近挂靠；
     * 4. Phase C（自动模式）：将 `< minClusterUtterances (2)` 孤立微簇与各大簇/锁定簇质心比对，`>= microReattachThreshold` 时重吸收消除假分裂；
     * 5. Phase D：未锁定簇按首次出现顺序紧凑重编号 (`A, B, C...`)，无向量短句沿用前句归属。
     */
    fun refineSpeakersHac(
        utterances: List<SpeakerClusterInput>,
        existingSpeakers: List<SpeakerMeta>,
        mergeThreshold: Float = DEFAULT_HAC_MERGE_THRESHOLD,
        lockedAttachThreshold: Float = DEFAULT_LOCKED_ATTACH_THRESHOLD,
        microReattachThreshold: Float = DEFAULT_MICRO_REATTACH_THRESHOLD,
        anchorMinDurationMs: Long = DEFAULT_ANCHOR_MIN_DURATION_MS,
        minClusterUtterances: Int = DEFAULT_MIN_CLUSTER_UTTERANCES,
        targetSpeakerCount: Int? = null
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
        val metaById = existingSpeakers.associateBy { it.clusterId }
        val lockedIds = existingSpeakers.filter { it.isUserLocked }.map { it.clusterId }.toSet()

        val normById = HashMap<String, FloatArray>(sorted.size)
        val weightById = HashMap<String, Float>(sorted.size)
        for (u in sorted) {
            weightById[u.utteranceId] = durationWeight(u.durationMs)
            val emb = u.embedding
            if (emb != null && emb.isNotEmpty()) {
                normById[u.utteranceId] = l2Normalize(emb)
            }
        }

        // Compute duration-weighted centroid per locked speaker
        val lockedCentroids = mutableMapOf<String, FloatArray>()
        val lockedCounts = mutableMapOf<String, Int>()
        for (lid in lockedIds) lockedCounts[lid] = 0
        val lockedWeightedSums = mutableMapOf<String, FloatArray>()
        val assignment = HashMap<String, String>(sorted.size)
        for (u in sorted) {
            if (u.currentClusterId in lockedIds) {
                assignment[u.utteranceId] = u.currentClusterId
                lockedCounts[u.currentClusterId] = (lockedCounts[u.currentClusterId] ?: 0) + 1
                val v = normById[u.utteranceId] ?: continue
                val w = weightById.getValue(u.utteranceId)
                val sum = lockedWeightedSums.getOrPut(u.currentClusterId) { FloatArray(v.size) }
                for (i in v.indices) sum[i] += v[i] * w
            }
        }
        for ((lid, sum) in lockedWeightedSums) {
            lockedCentroids[lid] = l2Normalize(sum)
        }

        // Phase A: attach unlocked valid utterances that strongly match a locked speaker centroid
        val freeWithEmb = ArrayList<SpeakerClusterInput>()
        for (u in sorted) {
            if (u.currentClusterId in lockedIds) continue
            val vec = normById[u.utteranceId] ?: continue
            var bestLock: String? = null
            var bestSim = -1f
            for ((lid, cent) in lockedCentroids) {
                val sim = dotNormalized(vec, cent)
                if (sim > bestSim) {
                    bestSim = sim
                    bestLock = lid
                }
            }
            if (bestLock != null && bestSim >= lockedAttachThreshold) {
                assignment[u.utteranceId] = bestLock
                lockedCounts[bestLock] = (lockedCounts[bestLock] ?: 0) + 1
            } else {
                freeWithEmb.add(u)
            }
        }

        // Phase B: Duration-weighted centroid HAC on anchor utterances (>= anchorMinDurationMs)
        val workingClusters = mutableListOf<WorkingCluster>()
        if (freeWithEmb.isNotEmpty()) {
            val anchorCandidates = freeWithEmb.filter { it.durationMs >= anchorMinDurationMs }
            val anchors = if (anchorCandidates.size >= 2) anchorCandidates else freeWithEmb
            val anchorIds = anchors.mapTo(HashSet(anchors.size)) { it.utteranceId }
            val shortWithEmb = freeWithEmb.filter { it.utteranceId !in anchorIds }

            for (u in anchors) {
                val v = normById.getValue(u.utteranceId)
                val w = weightById.getValue(u.utteranceId)
                workingClusters.add(
                    WorkingCluster(
                        anchorMembers = mutableListOf(u),
                        attachedMembers = mutableListOf(),
                        weightedSum = FloatArray(v.size) { i -> v[i] * w },
                        totalWeight = w,
                        centroid = v
                    )
                )
            }

            val activeLockedSpeakers = lockedIds.count { (lockedCounts[it] ?: 0) > 0 }
            val targetFreeK = targetSpeakerCount?.let { k -> (k - activeLockedSpeakers).coerceAtLeast(1) }

            val n = workingClusters.size
            val simMatrix = FloatArray(n * n)
            for (i in 0 until n) {
                for (j in i + 1 until n) {
                    val s = dotNormalized(workingClusters[i].centroid, workingClusters[j].centroid)
                    simMatrix[i * n + j] = s
                    simMatrix[j * n + i] = s
                }
            }
            val aliveIdx = IntArray(n) { it }
            var aliveCount = n

            while (aliveCount > 1) {
                if (targetFreeK != null && aliveCount <= targetFreeK) break
                var bestPa = -1
                var bestPb = -1
                var bestSim = -1f
                for (pa in 0 until aliveCount) {
                    val ci = aliveIdx[pa]
                    val rowOff = ci * n
                    for (pb in pa + 1 until aliveCount) {
                        val cj = aliveIdx[pb]
                        val s = simMatrix[rowOff + cj]
                        if (s > bestSim) {
                            bestSim = s
                            bestPa = pa
                            bestPb = pb
                        }
                    }
                }
                if (bestPa < 0) break
                if (targetFreeK == null && bestSim < mergeThreshold) break

                val keep = aliveIdx[bestPa]
                val drop = aliveIdx[bestPb]
                val cKeep = workingClusters[keep]
                val cDrop = workingClusters[drop]

                for (i in cKeep.weightedSum.indices) {
                    if (i < cDrop.weightedSum.size) cKeep.weightedSum[i] += cDrop.weightedSum[i]
                }
                cKeep.totalWeight += cDrop.totalWeight
                cKeep.centroid = l2Normalize(cKeep.weightedSum)
                cKeep.anchorMembers.addAll(cDrop.anchorMembers)
                cDrop.anchorMembers.clear()

                val keepOff = keep * n
                for (pk in 0 until aliveCount) {
                    val ck = aliveIdx[pk]
                    if (ck == keep || ck == drop) continue
                    val newSim = dotNormalized(cKeep.centroid, workingClusters[ck].centroid)
                    simMatrix[keepOff + ck] = newSim
                    simMatrix[ck * n + keep] = newSim
                }
                aliveIdx[bestPb] = aliveIdx[aliveCount - 1]
                aliveCount--
            }

            val mergedClusters = (0 until aliveCount).map { workingClusters[aliveIdx[it]] }.toMutableList()

            // Attach non-anchor valid-embedding utterances without letting them distort anchor centroids
            for (u in shortWithEmb) {
                val vec = normById.getValue(u.utteranceId)
                var bestCluster: WorkingCluster? = null
                var bestClusterSim = -1f
                for (wc in mergedClusters) {
                    val s = dotNormalized(vec, wc.centroid)
                    if (s > bestClusterSim) {
                        bestClusterSim = s
                        bestCluster = wc
                    }
                }
                var bestLockId: String? = null
                var bestLockSim = -1f
                for ((lid, lCent) in lockedCentroids) {
                    val s = dotNormalized(vec, lCent)
                    if (s > bestLockSim) {
                        bestLockSim = s
                        bestLockId = lid
                    }
                }
                if (bestLockId != null && bestLockSim >= bestClusterSim && bestLockSim >= microReattachThreshold) {
                    assignment[u.utteranceId] = bestLockId
                } else if (bestCluster != null && bestClusterSim >= microReattachThreshold) {
                    bestCluster.attachedMembers.add(u)
                }
            }

            // Phase C: In Auto mode, dissolve micro-clusters (< minClusterUtterances) into nearest major/locked cluster >= 0.25f
            if (targetFreeK == null) {
                val majors = mergedClusters.filter { it.allMembersCount >= minClusterUtterances }
                if (majors.isNotEmpty() || lockedCentroids.isNotEmpty()) {
                    val kept = mutableListOf<WorkingCluster>()
                    for (wc in mergedClusters) {
                        if (wc.allMembersCount >= minClusterUtterances) {
                            kept.add(wc)
                            continue
                        }
                        var bestMajor: WorkingCluster? = null
                        var bestMajorSim = -1f
                        for (m in majors) {
                            val s = dotNormalized(wc.centroid, m.centroid)
                            if (s > bestMajorSim) {
                                bestMajorSim = s
                                bestMajor = m
                            }
                        }
                        var bestLock: String? = null
                        var bestLockSim = -1f
                        for ((lid, cent) in lockedCentroids) {
                            val s = dotNormalized(wc.centroid, cent)
                            if (s > bestLockSim) {
                                bestLockSim = s
                                bestLock = lid
                            }
                        }
                        if (bestLock != null && bestLockSim >= bestMajorSim && bestLockSim >= microReattachThreshold) {
                            for (m in wc.anchorMembers) assignment[m.utteranceId] = bestLock
                            for (m in wc.attachedMembers) assignment[m.utteranceId] = bestLock
                        } else if (bestMajor != null && bestMajorSim >= microReattachThreshold) {
                            bestMajor.attachedMembers.addAll(wc.anchorMembers)
                            bestMajor.attachedMembers.addAll(wc.attachedMembers)
                        } else {
                            kept.add(wc)
                        }
                    }
                    mergedClusters.clear()
                    mergedClusters.addAll(kept)
                }
            }

            // Phase D.1: Compact A/B/C renumbering chronologically, skipping locked IDs
            mergedClusters.sortBy { it.earliestSeq() }
            val usedIds = lockedIds.toMutableSet()
            var nextIdx = 0
            for (wc in mergedClusters) {
                var cid: String
                do {
                    cid = clusterIdForIndex(nextIdx++)
                } while (cid in usedIds)
                usedIds += cid
                for (m in wc.anchorMembers) assignment[m.utteranceId] = cid
                for (m in wc.attachedMembers) assignment[m.utteranceId] = cid
            }
        }

        // Phase D.2: Short/skipped utterances inherit nearest preceding assigned cluster temporally
        val firstValidCluster = sorted.firstOrNull { assignment.containsKey(it.utteranceId) }
            ?.let { assignment.getValue(it.utteranceId) }
            ?: sorted.first().currentClusterId.ifBlank { "A" }
        var prevCluster = firstValidCluster
        for (u in sorted) {
            if (u.currentClusterId in lockedIds) {
                assignment[u.utteranceId] = u.currentClusterId
                prevCluster = u.currentClusterId
            } else {
                val existingCid = assignment[u.utteranceId]
                if (existingCid != null) {
                    prevCluster = existingCid
                } else {
                    assignment[u.utteranceId] = prevCluster
                }
            }
        }

        val usedFinalIds = linkedSetOf<String>()
        for (u in sorted) {
            usedFinalIds += assignment[u.utteranceId] ?: u.currentClusterId
        }
        usedFinalIds += lockedIds

        val finalSpeakers = usedFinalIds.map { cid ->
            val old = metaById[cid]
            if (old != null && old.isUserLocked) {
                old
            } else {
                SpeakerMeta(
                    clusterId = cid,
                    displayName = defaultDisplayName(cid),
                    colorHex = colorForClusterId(cid),
                    isUserLocked = false,
                    isSelfVoice = false
                )
            }
        }

        val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
        return HacRefinementResult(
            utteranceToCluster = assignment,
            speakers = finalSpeakers,
            elapsedMs = elapsedMs
        )
    }
}
