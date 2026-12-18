package com.dkapp.review

import com.dkapp.data.db.UtteranceEmbeddingEntity
import com.dkapp.data.repo.SessionRepository
import com.dkapp.mt.GemmaEmbeddingEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest

data class SemanticIndexingState(
    val isIndexing: Boolean = false,
    val completed: Int = 0,
    val total: Int = 0
)

data class SemanticUtteranceHit(
    val sessionId: String,
    val sessionTitle: String,
    val utteranceId: String,
    val startMs: Long,
    val danishText: String,
    val translationText: String,
    val semanticScore: Float?,
    val rrfScore: Double
)

data class HybridRrfMatch(
    val id: String,
    val rrfScore: Double,
    val semanticScore: Float?
)

/**
 * 历史会话跨语种语义搜句与非阻塞增量索引管理器：
 * - 先比对 `utterances` 与 `utterance_embeddings.textHash` 差集，0 差异时绝不冷加载 EmbeddingGemma 2；
 * - 实时录音进行中主动让核（停止后台编码），7B 精校更新译文后自动按新 `textHash` 重算；
 * - 字面子串匹配 + 256d 跨语种语义匹配通过 RRF (`k = 60`) 融合返回 Top-20 并直跳 `SessionReviewScreen`。
 */
class SessionSemanticSearchManager(
    private val repository: SessionRepository,
    private val embeddingEngine: GemmaEmbeddingEngine,
    private val isRecordingActiveProvider: () -> Boolean = { false },
    private val isExclusiveTaskActiveProvider: () -> Boolean = { false }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val indexMutex = Mutex()

    private val _indexingState = MutableStateFlow(SemanticIndexingState())
    val indexingState: StateFlow<SemanticIndexingState> = _indexingState.asStateFlow()

    fun triggerBackgroundIndexing(sessionIdFilter: String? = null) {
        scope.launch {
            try {
                indexPendingUtterancesIfIdle(sessionIdFilter)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // 后台增量索引失败不打断前台交互
            }
        }
    }

    suspend fun indexPendingUtterancesIfIdle(sessionIdFilter: String? = null) = withContext(Dispatchers.Default) {
        if (isRecordingActiveProvider() || isExclusiveTaskActiveProvider()) return@withContext
        indexMutex.withLock {
            if (isRecordingActiveProvider() || isExclusiveTaskActiveProvider()) return@withLock

            val sessions = repository.listAllSessionsSnapshot().associateBy { it.id }
            val targetUtts = if (sessionIdFilter != null) {
                repository.listUtterances(sessionIdFilter)
            } else {
                repository.listAllUtterances()
            }.filter { it.danishCorrected.isNotBlank() || bestTranslation(it.refinedTranslation, it.chineseTranslation).isNotBlank() }

            if (targetUtts.isEmpty()) return@withLock

            val existingById = if (sessionIdFilter != null) {
                repository.listUtteranceEmbeddingsBySession(sessionIdFilter).associateBy { it.utteranceId }
            } else {
                repository.listAllUtteranceEmbeddings().associateBy { it.utteranceId }
            }

            val modelIdentity = embeddingEngine.currentModelIdentity()
            val pending = targetUtts.mapNotNull { u ->
                val tr = bestTranslation(u.refinedTranslation, u.chineseTranslation)
                val title = sessions[u.sessionId]?.title.orEmpty()
                val hash = computeTextHash(u.danishCorrected, tr, title, modelIdentity)
                val cur = existingById[u.id]
                if (cur != null && cur.textHash == hash && cur.quantVec.size == GemmaEmbeddingEngine.DEFAULT_DIM) {
                    null
                } else {
                    Triple(u, tr, hash)
                }
            }

            // Q3 护栏：0 差异时不加载模型（0 ms / 0 MB）
            if (pending.isEmpty()) return@withLock
            if (!embeddingEngine.isModelAvailable() || isRecordingActiveProvider() || isExclusiveTaskActiveProvider()) return@withLock

            _indexingState.value = SemanticIndexingState(isIndexing = true, completed = 0, total = pending.size)
            try {
                pending.forEachIndexed { idx, (utt, tr, hash) ->
                    if (isRecordingActiveProvider() || isExclusiveTaskActiveProvider()) return@withLock
                    val title = sessions[utt.sessionId]?.title.orEmpty()
                    val docBody = buildString {
                        append(utt.danishCorrected.trim())
                        if (tr.isNotBlank()) {
                            append(" | ")
                            append(tr.trim())
                        }
                    }
                    val vec = embeddingEngine.embedDocument(title, docBody, GemmaEmbeddingEngine.DEFAULT_DIM)
                    if (vec != null && vec.size >= GemmaEmbeddingEngine.DEFAULT_DIM) {
                        val quant = GemmaEmbeddingEngine.quantizeUnitVecToInt8(vec)
                        repository.upsertUtteranceEmbedding(
                            UtteranceEmbeddingEntity(
                                utteranceId = utt.id,
                                sessionId = utt.sessionId,
                                dim = GemmaEmbeddingEngine.DEFAULT_DIM,
                                quantVec = quant,
                                textHash = hash,
                                updatedAtMs = System.currentTimeMillis()
                            )
                        )
                    }
                    _indexingState.value = SemanticIndexingState(
                        isIndexing = true,
                        completed = idx + 1,
                        total = pending.size
                    )
                }
            } finally {
                _indexingState.value = SemanticIndexingState(isIndexing = false, completed = 0, total = 0)
            }
        }
    }

    suspend fun searchUtterances(
        rawQuery: String,
        allowedSessionIds: Set<String>? = null,
        limit: Int = 20
    ): List<SemanticUtteranceHit> = withContext(Dispatchers.Default) {
        val clean = rawQuery.trim()
        if (clean.isEmpty()) return@withContext emptyList()
        val low = clean.lowercase()

        val sessionsMap = repository.listAllSessionsSnapshot().associateBy { it.id }
        val allUtterances = repository.listAllUtterances().filter { utt ->
            allowedSessionIds == null || utt.sessionId in allowedSessionIds
        }
        if (allUtterances.isEmpty()) return@withContext emptyList()

        // 路 A：全量原句 + 译文不区分大小写字面子串检索（无模型时同样工作）
        val literalRankedIds = allUtterances.filter { u ->
            val tr = bestTranslation(u.refinedTranslation, u.chineseTranslation)
            u.danishCorrected.lowercase().contains(low) || tr.lowercase().contains(low)
        }.map { it.id }

        // 路 B：256d 跨语种语义检索（模型就绪且无独占任务时执行）
        val semanticHits = mutableListOf<Pair<String, Float>>()
        if (!isExclusiveTaskActiveProvider() && embeddingEngine.isModelAvailable()) {
            val existingVecs = repository.listAllUtteranceEmbeddings().filter { emb ->
                allowedSessionIds == null || emb.sessionId in allowedSessionIds
            }
            if (existingVecs.isNotEmpty()) {
                val queryVec = embeddingEngine.embedQuery(clean, GemmaEmbeddingEngine.DEFAULT_DIM)
                if (queryVec != null && queryVec.size >= GemmaEmbeddingEngine.DEFAULT_DIM) {
                    val qInt8 = GemmaEmbeddingEngine.quantizeUnitVecToInt8(queryVec)
                    existingVecs.forEach { emb ->
                        val sim = GemmaEmbeddingEngine.cosineInt8(qInt8, emb.quantVec)
                        if (sim >= DEFAULT_MIN_COSINE) {
                            semanticHits += (emb.utteranceId to sim)
                        }
                    }
                }
            }
        }

        val fused = fuseHybridRrf(
            literalRankedIds = literalRankedIds,
            semanticHits = semanticHits,
            k = RRF_K,
            minCosine = DEFAULT_MIN_COSINE,
            limit = limit
        )
        if (fused.isEmpty()) return@withContext emptyList()

        val uttById = allUtterances.associateBy { it.id }
        fused.mapNotNull { m ->
            val utt = uttById[m.id] ?: return@mapNotNull null
            val session = sessionsMap[utt.sessionId]
            SemanticUtteranceHit(
                sessionId = utt.sessionId,
                sessionTitle = session?.title ?: utt.sessionId,
                utteranceId = utt.id,
                startMs = utt.startMs,
                danishText = utt.danishCorrected,
                translationText = bestTranslation(utt.refinedTranslation, utt.chineseTranslation),
                semanticScore = m.semanticScore,
                rrfScore = m.rrfScore
            )
        }
    }

    companion object {
        const val RRF_K = 60
        const val DEFAULT_MIN_COSINE = 0.33f

        fun bestTranslation(refined: String, initial: String): String =
            refined.trim().ifEmpty { initial.trim() }

        fun computeTextHash(
            danish: String,
            bestTranslation: String,
            sessionTitle: String = "",
            modelIdentity: String = "unloaded"
        ): String {
            val payload = "v2|${modelIdentity.trim()}|${sessionTitle.trim()}\n${danish.trim()}\n${bestTranslation.trim()}"
            val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        /**
         * 字面 + 语义双路 RRF (`k = 60`) 融合排序纯算法：
         * score = 1/(k + rankLiteral) + 1/(k + rankSemantic)
         */
        fun fuseHybridRrf(
            literalRankedIds: List<String>,
            semanticHits: List<Pair<String, Float>>,
            k: Int = RRF_K,
            minCosine: Float = DEFAULT_MIN_COSINE,
            limit: Int = 20
        ): List<HybridRrfMatch> {
            val scores = LinkedHashMap<String, Double>()
            val semScoreById = HashMap<String, Float>()

            literalRankedIds.forEachIndexed { idx, id ->
                scores[id] = (scores[id] ?: 0.0) + (1.0 / (k + idx + 1))
            }

            val sortedSem = semanticHits
                .filter { it.second >= minCosine }
                .sortedByDescending { it.second }

            sortedSem.forEachIndexed { idx, (id, sim) ->
                val prev = semScoreById[id]
                if (prev == null || sim > prev) {
                    semScoreById[id] = sim
                }
                scores[id] = (scores[id] ?: 0.0) + (1.0 / (k + idx + 1))
            }

            return scores.entries
                .sortedWith(
                    compareByDescending<Map.Entry<String, Double>> { it.value }
                        .thenByDescending { semScoreById[it.key] ?: -1f }
                )
                .take(limit.coerceAtLeast(1))
                .map { (id, rrf) ->
                    HybridRrfMatch(
                        id = id,
                        rrfScore = rrf,
                        semanticScore = semScoreById[id]
                    )
                }
        }
    }
}
