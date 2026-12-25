package com.dkapp.review.summary

import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.summary.MeetingSummaryDocument
import com.dkapp.data.summary.RejectedSummaryEntry
import com.dkapp.data.summary.SUMMARY_SCHEMA_VERSION
import com.dkapp.data.summary.SummaryCertainty
import com.dkapp.data.summary.SummaryItemStatus
import com.dkapp.data.summary.SummaryPolarity
import com.dkapp.data.summary.TOKEN_ESTIMATE_METHOD_HEURISTIC
import com.dkapp.data.summary.WHOLE_MEETING_SCOPE_NOTICE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import java.util.Locale
import kotlin.coroutines.coroutineContext

/**
 * 纯函数接口：隔离整场摘要后端（离线 LLM 或确定性测试后端），零额外依赖。
 */
interface SummaryTextBackend {
    val backendId: String
        get() = "custom-summary-backend"

    fun generateSummaryJson(prompt: String, sessionId: String): String
}

/**
 * 异步/挂起版摘要后端接口，用于真实端侧协程推理（如 [HyMt3SummaryTextBackend]）。
 */
interface SuspendSummaryTextBackend {
    val backendId: String
        get() = "custom-suspend-summary-backend"

    suspend fun generateSummaryJson(prompt: String, sessionId: String): String

    /**
     * 带真实 token 与原始输出遥测的调用入口；默认实现标记为 `UNAVAILABLE_FROM_BACKEND`，
     * 绝不将字符/启发式估算伪造为实际 tokenizer 计数。
     */
    suspend fun generateSummaryJsonWithTelemetry(
        prompt: String,
        sessionId: String
    ): SummaryBackendCallResult {
        val text = generateSummaryJson(prompt, sessionId)
        return SummaryBackendCallResult(
            text = text,
            rawText = text,
            actualInputTokens = null,
            actualOutputTokens = null,
            tokenCountStatus = TOKEN_COUNT_STATUS_UNAVAILABLE
        )
    }
}

const val TOKEN_COUNT_STATUS_ACTUAL_LLAMA = "ACTUAL_LLAMA_TOKENIZER"
const val TOKEN_COUNT_STATUS_UNAVAILABLE = "UNAVAILABLE_FROM_BACKEND"

data class SummaryBackendCallResult(
    val text: String,
    val rawText: String = text,
    val actualInputTokens: Int? = null,
    val actualOutputTokens: Int? = null,
    val tokenCountStatus: String = TOKEN_COUNT_STATUS_UNAVAILABLE,
    val prefillMs: Double? = null,
    val decodeMs: Double? = null,
    val tokensPerSec: Double? = null,
    val truncationLikely: Boolean = false
)

data class SummaryCallTelemetry(
    val chunkIndex: Int,
    val chunkCount: Int,
    val estimatedPromptTokens: Int,
    val actualInputTokens: Int? = null,
    val actualOutputTokens: Int? = null,
    val tokenCountStatus: String = TOKEN_COUNT_STATUS_UNAVAILABLE,
    val rawOutput: String = "",
    val cleanedJson: String = "",
    val prefillMs: Double? = null,
    val decodeMs: Double? = null,
    val tokensPerSec: Double? = null,
    val truncationLikely: Boolean = false
)

data class SummaryGenerationWithTelemetryResult(
    val document: MeetingSummaryDocument,
    val perCallTelemetry: List<SummaryCallTelemetry>,
    val actualInputTokens: Int?,
    val actualOutputTokens: Int?,
    val tokenCountStatus: String,
    val truncationOccurred: Boolean,
    val rawGeneratedOutputs: List<String>
)

/**
 * 保留解析/校验失败前已产生的真实模型输出与分块遥测，供协调器完整记录 failureSite。
 */
class SummaryGenerationTelemetryException(
    val stage: String,
    val causeError: Throwable,
    val perCallTelemetry: List<SummaryCallTelemetry>,
    val rawGeneratedOutputs: List<String>,
    val chunkCount: Int,
    val estimatedMaxChunkTokens: Int,
    val truncationOccurred: Boolean
) : RuntimeException(causeError.message ?: "Summary generation failed at $stage", causeError)

class SummaryJsonParseException(message: String) : IllegalArgumentException(message)

class SummaryInputOversizeException(message: String) : IllegalArgumentException(message)

/**
 * 长会议分块摘要配置（Plan B Map-Reduce）：
 * 绝不静默截断；超出单块字符或 token 预算时按时序分块并附带边界重叠句与前序摘要状态，单句超限则显式抛错。
 */
data class SummaryGenerationConfig(
    val maxPromptChars: Int = 6000,
    val maxUtterancesPerChunk: Int = 40,
    val boundaryOverlapUtterances: Int = 2,
    val maxSingleChunkChars: Int = 12000,
    val nCtx: Int = 4096,
    val maxOutputTokens: Int = 1024,
    val tokenSafetyMargin: Int = 256
) {
    val maxInputTokens: Int
        get() = (nCtx - maxOutputTokens - tokenSafetyMargin).coerceAtLeast(256)

    init {
        require(maxPromptChars >= 200) { "maxPromptChars must be >= 200" }
        require(maxUtterancesPerChunk >= 1) { "maxUtterancesPerChunk must be >= 1" }
        require(boundaryOverlapUtterances in 0 until maxUtterancesPerChunk) {
            "boundaryOverlapUtterances must be in 0 until maxUtterancesPerChunk"
        }
        require(maxSingleChunkChars >= maxPromptChars) {
            "maxSingleChunkChars must be >= maxPromptChars"
        }
        require(nCtx >= 512) { "nCtx must be >= 512" }
        require(maxOutputTokens >= 128) { "maxOutputTokens must be >= 128" }
        require(tokenSafetyMargin >= 0) { "tokenSafetyMargin must be >= 0" }
        require(nCtx > maxOutputTokens + tokenSafetyMargin) {
            "nCtx ($nCtx) must exceed maxOutputTokens ($maxOutputTokens) + tokenSafetyMargin ($tokenSafetyMargin)"
        }
    }
}

/**
 * 整场会议摘要生成器（Plan B）：
 * 1. 支持短会议单次生成（`SINGLE_PASS`）与长会议时序分块 Map-Reduce（`CHUNKED_MAP_REDUCE`）；
 * 2. 100% 覆盖全部源句 ID（零静默截断），单句超限显式抛出 [SummaryInputOversizeException]；
 * 3. 分块间透传前序摘要状态以捕捉跨块修订与后块撤回，并在取消时抛出 [CancellationException]；
 * 4. 全部候选合并后强制经整场 [MeetingSummaryGroundingVerifier]（附 `expectedSessionId = session.id`）校验。
 */
class SessionSummaryGenerator(
    private val backend: SummaryTextBackend,
    private val config: SummaryGenerationConfig = SummaryGenerationConfig()
) {

    fun generate(
        session: SessionEntity,
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity> = emptyList(),
        generatedAtMs: Long = System.currentTimeMillis(),
        isCancelled: () -> Boolean = { false }
    ): MeetingSummaryDocument {
        val sortedUtterances = sortUtterances(utterances)
        val fullPrompt = buildPrompt(session, sortedUtterances, speakers)
        val chunks = planChunks(session, sortedUtterances, speakers, fullPrompt, config)
        val generationMode = if (chunks.size <= 1) MODE_SINGLE_PASS else MODE_CHUNKED_MAP_REDUCE

        val chunkCandidates = mutableListOf<CandidateMeetingSummary>()
        var priorState: PriorChunkState? = null
        var maxChunkTokens = 0
        chunks.forEachIndexed { idx, chunkUtts ->
            if (isCancelled()) throw CancellationException("Summary generation cancelled before chunk ${idx + 1}/${chunks.size}")
            val prompt = if (chunks.size == 1) {
                fullPrompt
            } else {
                buildChunkPrompt(
                    session = session,
                    chunkUtterances = chunkUtts,
                    speakers = speakers,
                    chunkIndex = idx + 1,
                    chunkCount = chunks.size,
                    priorState = priorState
                )
            }
            if (prompt.length > config.maxSingleChunkChars) {
                throw SummaryInputOversizeException(
                    "Chunk ${idx + 1}/${chunks.size} prompt length ${prompt.length} exceeds maxSingleChunkChars=${config.maxSingleChunkChars}"
                )
            }
            val chunkTokens = estimateTokens(prompt)
            if (chunkTokens > config.maxInputTokens) {
                throw SummaryInputOversizeException(
                    "Chunk ${idx + 1}/${chunks.size} estimated $chunkTokens tokens exceeds maxInputTokens=${config.maxInputTokens} (nCtx=${config.nCtx}, maxOutputTokens=${config.maxOutputTokens})"
                )
            }
            if (chunkTokens > maxChunkTokens) maxChunkTokens = chunkTokens
            val rawJson = backend.generateSummaryJson(prompt, session.id)
            if (isCancelled()) throw CancellationException("Summary generation cancelled after chunk ${idx + 1}/${chunks.size}")
            val candidate = parseCandidateJson(rawJson)
            chunkCandidates += candidate
            priorState = updatePriorState(priorState, candidate)
        }

        val coveredIds = chunks.flatten().map { it.id }.distinct().sorted()
        val lastCovered = sortedUtterances.isEmpty() || sortedUtterances.last().id in coveredIds
        val mergedCandidate = mergeChunkCandidates(sortedUtterances, chunkCandidates)
        return finalizeDocument(
            session = session,
            sortedUtterances = sortedUtterances,
            speakers = speakers,
            backendId = backend.backendId,
            generatedAtMs = generatedAtMs,
            candidate = mergedCandidate,
            chunkCount = chunks.size,
            generationMode = generationMode,
            coveredUtteranceIds = coveredIds,
            lastUtteranceCovered = lastCovered,
            estimatedMaxChunkTokens = maxChunkTokens
        )
    }

    companion object {
        const val MODE_SINGLE_PASS = "SINGLE_PASS"
        const val MODE_CHUNKED_MAP_REDUCE = "CHUNKED_MAP_REDUCE"

        suspend fun generateWithSuspendBackend(
            backend: SuspendSummaryTextBackend,
            session: SessionEntity,
            utterances: List<UtteranceEntity>,
            speakers: List<SpeakerEntity> = emptyList(),
            generatedAtMs: Long = System.currentTimeMillis(),
            config: SummaryGenerationConfig = SummaryGenerationConfig()
        ): MeetingSummaryDocument = generateWithSuspendBackendWithTelemetry(
            backend = backend,
            session = session,
            utterances = utterances,
            speakers = speakers,
            generatedAtMs = generatedAtMs,
            config = config
        ).document

        suspend fun generateWithSuspendBackendWithTelemetry(
            backend: SuspendSummaryTextBackend,
            session: SessionEntity,
            utterances: List<UtteranceEntity>,
            speakers: List<SpeakerEntity> = emptyList(),
            generatedAtMs: Long = System.currentTimeMillis(),
            config: SummaryGenerationConfig = SummaryGenerationConfig()
        ): SummaryGenerationWithTelemetryResult {
            val sortedUtterances = sortUtterances(utterances)
            val fullPrompt = buildPrompt(session, sortedUtterances, speakers)
            val chunks = planChunks(session, sortedUtterances, speakers, fullPrompt, config)
            val generationMode = if (chunks.size <= 1) MODE_SINGLE_PASS else MODE_CHUNKED_MAP_REDUCE

            val chunkCandidates = mutableListOf<CandidateMeetingSummary>()
            val perCallTelemetry = mutableListOf<SummaryCallTelemetry>()
            val rawOutputs = mutableListOf<String>()
            var priorState: PriorChunkState? = null
            var maxChunkTokens = 0
            var anyTruncation = false

            chunks.forEachIndexed { idx, chunkUtts ->
                coroutineContext.ensureActive()
                val prompt = if (chunks.size == 1) {
                    fullPrompt
                } else {
                    buildChunkPrompt(
                        session = session,
                        chunkUtterances = chunkUtts,
                        speakers = speakers,
                        chunkIndex = idx + 1,
                        chunkCount = chunks.size,
                        priorState = priorState
                    )
                }
                if (prompt.length > config.maxSingleChunkChars) {
                    throw SummaryInputOversizeException(
                        "Chunk ${idx + 1}/${chunks.size} prompt length ${prompt.length} exceeds maxSingleChunkChars=${config.maxSingleChunkChars}"
                    )
                }
                val chunkTokens = estimateTokens(prompt)
                if (chunkTokens > config.maxInputTokens) {
                    throw SummaryInputOversizeException(
                        "Chunk ${idx + 1}/${chunks.size} estimated $chunkTokens tokens exceeds maxInputTokens=${config.maxInputTokens} (nCtx=${config.nCtx}, maxOutputTokens=${config.maxOutputTokens})"
                    )
                }
                if (chunkTokens > maxChunkTokens) maxChunkTokens = chunkTokens

                val callResult = backend.generateSummaryJsonWithTelemetry(prompt, session.id)
                coroutineContext.ensureActive()
                if (callResult.truncationLikely) anyTruncation = true
                rawOutputs += callResult.rawText
                perCallTelemetry += SummaryCallTelemetry(
                    chunkIndex = idx + 1,
                    chunkCount = chunks.size,
                    estimatedPromptTokens = chunkTokens,
                    actualInputTokens = callResult.actualInputTokens,
                    actualOutputTokens = callResult.actualOutputTokens,
                    tokenCountStatus = callResult.tokenCountStatus,
                    rawOutput = callResult.rawText,
                    cleanedJson = callResult.text,
                    prefillMs = callResult.prefillMs,
                    decodeMs = callResult.decodeMs,
                    tokensPerSec = callResult.tokensPerSec,
                    truncationLikely = callResult.truncationLikely
                )

                val candidate = try {
                    parseCandidateJson(callResult.text)
                } catch (e: Throwable) {
                    throw SummaryGenerationTelemetryException(
                        stage = "JSON_PARSE",
                        causeError = e,
                        perCallTelemetry = perCallTelemetry.toList(),
                        rawGeneratedOutputs = rawOutputs.toList(),
                        chunkCount = chunks.size,
                        estimatedMaxChunkTokens = maxChunkTokens,
                        truncationOccurred = anyTruncation
                    )
                }
                chunkCandidates += candidate
                priorState = updatePriorState(priorState, candidate)
            }

            coroutineContext.ensureActive()
            val allHaveActualIn = perCallTelemetry.isNotEmpty() && perCallTelemetry.all { it.actualInputTokens != null }
            val allHaveActualOut = perCallTelemetry.isNotEmpty() && perCallTelemetry.all { it.actualOutputTokens != null }
            val actualInputTotal = if (allHaveActualIn) perCallTelemetry.sumOf { it.actualInputTokens!! } else null
            val actualOutputTotal = if (allHaveActualOut) perCallTelemetry.sumOf { it.actualOutputTokens!! } else null
            val tokenStatus = when {
                allHaveActualIn && allHaveActualOut ->
                    perCallTelemetry.map { it.tokenCountStatus }.distinct().singleOrNull()
                        ?: TOKEN_COUNT_STATUS_ACTUAL_LLAMA
                else -> TOKEN_COUNT_STATUS_UNAVAILABLE
            }

            val coveredIds = chunks.flatten().map { it.id }.distinct().sorted()
            val lastCovered = sortedUtterances.isEmpty() || sortedUtterances.last().id in coveredIds
            val mergedCandidate = mergeChunkCandidates(sortedUtterances, chunkCandidates)
            val baseDoc = finalizeDocument(
                session = session,
                sortedUtterances = sortedUtterances,
                speakers = speakers,
                backendId = backend.backendId,
                generatedAtMs = generatedAtMs,
                candidate = mergedCandidate,
                chunkCount = chunks.size,
                generationMode = generationMode,
                coveredUtteranceIds = coveredIds,
                lastUtteranceCovered = lastCovered,
                estimatedMaxChunkTokens = maxChunkTokens
            )
            val doc = if (anyTruncation) baseDoc.copy(truncationOccurred = true) else baseDoc
            return SummaryGenerationWithTelemetryResult(
                document = doc,
                perCallTelemetry = perCallTelemetry,
                actualInputTokens = actualInputTotal,
                actualOutputTokens = actualOutputTotal,
                tokenCountStatus = tokenStatus,
                truncationOccurred = anyTruncation,
                rawGeneratedOutputs = rawOutputs
            )
        }

        /**
         * 保守的多语言 token 估算器（无需外部 tokenizer 依赖）：
         * - CJK 字符按 ~1.35 tok/char 保守估算；
         * - 数字按 ~0.65 tok/digit 估算（匹配 Llama/Qwen 等常见分词器）；
         * - 拉丁/丹麦字母词按 ceil(len / 3.2) 估算；
         * - 标点、括号、JSON 结构符号按 ~0.5 tok/char 估算；
         * - 额外加固定开销 8 tokens 覆盖 BOS/EOS/chat template。
         */
        fun estimateTokens(text: String): Int {
            if (text.isEmpty()) return 0
            var cjkCount = 0
            var digitCount = 0
            var punctCount = 0
            var latinWordTokens = 0
            var currentWordLen = 0
            fun flushWord() {
                if (currentWordLen > 0) {
                    latinWordTokens += kotlin.math.ceil(currentWordLen / 3.2).toInt().coerceAtLeast(1)
                    currentWordLen = 0
                }
            }
            for (ch in text) {
                when {
                    ch in '\u4e00'..'\u9fff' || ch in '\u3000'..'\u303f' || ch in '\uff00'..'\uffef' -> {
                        flushWord()
                        cjkCount++
                    }
                    ch in '0'..'9' -> {
                        flushWord()
                        digitCount++
                    }
                    ch.isLetter() -> {
                        currentWordLen++
                    }
                    ch.isWhitespace() -> {
                        flushWord()
                    }
                    else -> {
                        flushWord()
                        punctCount++
                    }
                }
            }
            flushWord()
            val cjkTokens = kotlin.math.ceil(cjkCount * 1.35).toInt()
            val digitTokens = kotlin.math.ceil(digitCount * 0.65).toInt()
            val punctTokens = kotlin.math.ceil(punctCount * 0.5).toInt()
            return 8 + cjkTokens + digitTokens + latinWordTokens + punctTokens
        }

        private fun sortUtterances(utterances: List<UtteranceEntity>): List<UtteranceEntity> =
            utterances.sortedWith(
                compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs }.thenBy { it.id }
            )

        private fun finalizeDocument(
            session: SessionEntity,
            sortedUtterances: List<UtteranceEntity>,
            speakers: List<SpeakerEntity>,
            backendId: String,
            generatedAtMs: Long,
            candidate: CandidateMeetingSummary,
            chunkCount: Int,
            generationMode: String,
            coveredUtteranceIds: List<String>,
            lastUtteranceCovered: Boolean,
            estimatedMaxChunkTokens: Int
        ): MeetingSummaryDocument {
            val verified = MeetingSummaryGroundingVerifier.verify(
                utterances = sortedUtterances,
                speakers = speakers,
                candidate = candidate,
                expectedSessionId = session.id
            )
            return MeetingSummaryDocument(
                schemaVersion = SUMMARY_SCHEMA_VERSION,
                sessionId = session.id,
                sessionTitle = session.title,
                generatedAtMs = generatedAtMs,
                backendId = backendId,
                isWholeMeetingSummary = true,
                isPerUtteranceRefinement = false,
                scopeNotice = WHOLE_MEETING_SCOPE_NOTICE,
                sourceUtteranceCount = sortedUtterances.size,
                conclusions = verified.conclusions,
                actionItems = verified.actionItems,
                withdrawnItems = verified.withdrawnItems,
                openQuestions = verified.openQuestions,
                rejectedItems = verified.rejectedItems,
                auditReport = verified.auditReport,
                chunkCount = chunkCount.coerceAtLeast(1),
                generationMode = generationMode,
                coveredUtteranceIds = coveredUtteranceIds,
                lastUtteranceCovered = lastUtteranceCovered,
                estimatedMaxChunkTokens = estimatedMaxChunkTokens,
                tokenEstimateMethod = TOKEN_ESTIMATE_METHOD_HEURISTIC,
                truncationOccurred = false
            )
        }

        private data class PriorChunkState(
            val conclusions: List<CandidateSummaryEntry>,
            val actions: List<CandidateActionItem>,
            val withdrawn: List<CandidateSummaryEntry>,
            val openQuestions: List<CandidateSummaryEntry>
        ) {
            fun renderCompact(maxChars: Int = 1800): String {
                val sb = StringBuilder()
                sb.appendLine("前序分块已提取状态（若本块修订或撤回前序事项，必须填写 supersedesUtteranceIds 或置于 withdrawnItems 并填写 withdrawnByUtteranceIds）：")
                if (conclusions.isNotEmpty()) {
                    sb.appendLine("- 前序结论: " + conclusions.joinToString(" | ") { "[${it.id}:${it.sourceUtteranceIds.joinToString(",")}] ${it.text}" })
                }
                if (actions.isNotEmpty()) {
                    sb.appendLine("- 前序待办: " + actions.joinToString(" | ") { "[${it.id}:${it.sourceUtteranceIds.joinToString(",")}] owner=${it.owner} due=${it.dueText} ${it.text}" })
                }
                if (withdrawn.isNotEmpty()) {
                    sb.appendLine("- 前序已撤回: " + withdrawn.joinToString(" | ") { "[${it.id}:${it.withdrawnByUtteranceIds.joinToString(",")}] ${it.text}" })
                }
                if (openQuestions.isNotEmpty()) {
                    sb.appendLine("- 前序未决: " + openQuestions.joinToString(" | ") { "[${it.id}:${it.sourceUtteranceIds.joinToString(",")}] ${it.text}" })
                }
                val text = sb.toString().trimEnd()
                return if (text.length <= maxChars) text else text.take(maxChars) + " ..."
            }
        }

        private fun updatePriorState(prev: PriorChunkState?, next: CandidateMeetingSummary): PriorChunkState {
            val combinedConclusions = (prev?.conclusions.orEmpty() + next.conclusions).takeLast(12)
            val combinedActions = (prev?.actions.orEmpty() + next.actionItems).takeLast(12)
            val combinedWithdrawn = (prev?.withdrawn.orEmpty() + next.withdrawnItems).takeLast(12)
            val combinedOpen = (prev?.openQuestions.orEmpty() + next.openQuestions).takeLast(12)
            return PriorChunkState(combinedConclusions, combinedActions, combinedWithdrawn, combinedOpen)
        }

        internal fun planChunks(
            session: SessionEntity,
            sortedUtterances: List<UtteranceEntity>,
            speakers: List<SpeakerEntity>,
            fullPrompt: String,
            config: SummaryGenerationConfig
        ): List<List<UtteranceEntity>> {
            if (sortedUtterances.isEmpty()) {
                return listOf(emptyList())
            }
            val speakerByCluster = speakers.associateBy { it.clusterId }
            val header = buildHeader(session)
            val headerLen = header.length
            val headerTokens = estimateTokens(header)
            // Reserve conservative token budget for chunk banner + compact prior state
            val reservePriorTokens = 450.coerceAtMost(config.maxInputTokens / 3)
            val tokenLineBudget = (config.maxInputTokens - headerTokens - reservePriorTokens).coerceAtLeast(64)

            // Validate every single utterance fits inside maxSingleChunkChars & maxInputTokens (ZERO silent truncation)
            for (u in sortedUtterances) {
                val line = formatUtteranceLine(u, speakerByCluster)
                if (headerLen + line.length + 32 > config.maxSingleChunkChars) {
                    throw SummaryInputOversizeException(
                        "Single utterance '${u.id}' length ${line.length} exceeds maxSingleChunkChars=${config.maxSingleChunkChars}; refusing to truncate"
                    )
                }
                val lineTokens = estimateTokens(line)
                if (headerTokens + lineTokens + 32 > config.maxInputTokens) {
                    throw SummaryInputOversizeException(
                        "Single utterance '${u.id}' estimated $lineTokens tokens exceeds maxInputTokens=${config.maxInputTokens}; refusing to truncate"
                    )
                }
            }
            val fullPromptTokens = estimateTokens(fullPrompt)
            if (fullPrompt.length <= config.maxPromptChars &&
                fullPromptTokens <= config.maxInputTokens &&
                sortedUtterances.size <= config.maxUtterancesPerChunk
            ) {
                return listOf(sortedUtterances)
            }

            val chunks = mutableListOf<List<UtteranceEntity>>()
            var startIdx = 0
            val reserveForPriorState = 1200.coerceAtMost(config.maxPromptChars / 3)
            val lineBudget = (config.maxPromptChars - headerLen - reserveForPriorState).coerceAtLeast(200)

            while (startIdx < sortedUtterances.size) {
                var endIdx = startIdx
                var usedChars = 0
                var usedTokens = 0
                while (endIdx < sortedUtterances.size && (endIdx - startIdx) < config.maxUtterancesPerChunk) {
                    val line = formatUtteranceLine(sortedUtterances[endIdx], speakerByCluster)
                    val lineLen = line.length + 1
                    val lineTokens = estimateTokens(line) + 1
                    if (endIdx > startIdx && (usedChars + lineLen > lineBudget || usedTokens + lineTokens > tokenLineBudget)) {
                        break
                    }
                    usedChars += lineLen
                    usedTokens += lineTokens
                    endIdx++
                }
                if (endIdx == startIdx) {
                    endIdx = startIdx + 1
                }
                chunks += sortedUtterances.subList(startIdx, endIdx)
                if (endIdx >= sortedUtterances.size) break
                val nextStart = (endIdx - config.boundaryOverlapUtterances).coerceAtLeast(startIdx + 1)
                startIdx = nextStart
            }

            // Hard invariant: 100% of utterances must be covered with zero silent drops.
            val coveredIds = chunks.flatten().map { it.id }.toSet()
            val expectedIds = sortedUtterances.map { it.id }.toSet()
            check(coveredIds == expectedIds) {
                "Chunk planner failed coverage invariant: missing=${expectedIds - coveredIds}"
            }
            return chunks
        }

        internal fun mergeChunkCandidates(
            sortedUtterances: List<UtteranceEntity>,
            chunkCandidates: List<CandidateMeetingSummary>
        ): CandidateMeetingSummary {
            if (chunkCandidates.isEmpty()) return CandidateMeetingSummary()
            if (chunkCandidates.size == 1) return chunkCandidates.first()

            val orderIndex = sortedUtterances.mapIndexed { idx, u -> u.id to idx }.toMap()
            val conclusions = mutableListOf<CandidateSummaryEntry>()
            val actions = mutableListOf<CandidateActionItem>()
            val withdrawn = mutableListOf<CandidateSummaryEntry>()
            val openQuestions = mutableListOf<CandidateSummaryEntry>()
            val malformed = mutableListOf<RejectedSummaryEntry>()

            // Keep same-chunk duplicate IDs untouched so verifier still rejects them!
            // Disambiguate ONLY across different chunks if a later chunk reuses an ID from an earlier chunk.
            val idsFromPreviousChunks = mutableSetOf<String>()

            fun disambiguateCrossChunk(rawId: String, chunkIdx: Int): String {
                return if (rawId in idsFromPreviousChunks) {
                    "ch${chunkIdx + 1}_$rawId"
                } else {
                    rawId
                }
            }

            fun latestOrder(ids: List<String>): Int =
                ids.mapNotNull { orderIndex[it] }.maxOrNull() ?: -1

            chunkCandidates.forEachIndexed { chunkIdx, cand ->
                malformed += cand.malformedItems
                val idsInThisChunk = mutableListOf<String>()

                // Track withdrawn entries from this chunk first so active earlier items superseded/withdrawn are dropped
                val mappedWithdrawn = cand.withdrawnItems.map { w ->
                    val newId = disambiguateCrossChunk(w.id, chunkIdx)
                    idsInThisChunk += newId
                    w.copy(id = newId)
                }
                for (w in mappedWithdrawn) {
                    val withdrawnSrcSet = (w.sourceUtteranceIds + w.withdrawnByUtteranceIds).toSet()
                    conclusions.removeAll { prev ->
                        val prevActive = prev.sourceUtteranceIds.filter { it !in prev.supersedesUtteranceIds }.toSet()
                        prevActive.isNotEmpty() && prevActive.any { it in withdrawnSrcSet }
                    }
                    actions.removeAll { prev ->
                        val prevActive = prev.sourceUtteranceIds.filter { it !in prev.supersedesUtteranceIds }.toSet()
                        prevActive.isNotEmpty() && prevActive.any { it in withdrawnSrcSet }
                    }
                    withdrawn += w
                }

                // Conclusions
                val mappedConclusions = cand.conclusions.map { c ->
                    val newId = disambiguateCrossChunk(c.id, chunkIdx)
                    idsInThisChunk += newId
                    c.copy(id = newId)
                }
                for (c in mappedConclusions) {
                    val supSet = c.supersedesUtteranceIds.toSet()
                    val cOrder = latestOrder(c.sourceUtteranceIds.filter { it !in supSet })
                    if (supSet.isNotEmpty()) {
                        conclusions.removeAll { prev ->
                            val prevActive = prev.sourceUtteranceIds.filter { it !in prev.supersedesUtteranceIds }.toSet()
                            prevActive.any { it in supSet } && cOrder >= latestOrder(prevActive.toList())
                        }
                    }
                    conclusions += c
                }

                // Action items
                val mappedActions = cand.actionItems.map { a ->
                    val newId = disambiguateCrossChunk(a.id, chunkIdx)
                    idsInThisChunk += newId
                    a.copy(id = newId)
                }
                for (a in mappedActions) {
                    val supSet = a.supersedesUtteranceIds.toSet()
                    val aOrder = latestOrder(a.sourceUtteranceIds.filter { it !in supSet })
                    if (supSet.isNotEmpty()) {
                        actions.removeAll { prev ->
                            val prevActive = prev.sourceUtteranceIds.filter { it !in prev.supersedesUtteranceIds }.toSet()
                            prevActive.any { it in supSet } && aOrder >= latestOrder(prevActive.toList())
                        }
                    }
                    actions += a
                }

                // Open questions
                val mappedOpen = cand.openQuestions.map { q ->
                    val newId = disambiguateCrossChunk(q.id, chunkIdx)
                    idsInThisChunk += newId
                    q.copy(id = newId)
                }
                openQuestions += mappedOpen

                idsFromPreviousChunks += idsInThisChunk
            }

            return CandidateMeetingSummary(
                conclusions = conclusions,
                actionItems = actions,
                withdrawnItems = withdrawn,
                openQuestions = openQuestions,
                malformedItems = malformed
            )
        }

        private fun buildHeader(session: SessionEntity): String = buildString {
            appendLine("任务：生成整场会议摘要（Plan B 独立摘要，不等同于逐句 Hy-MT3-7B 上下文精校译文）。")
            appendLine("会话：${session.title} (sessionId=${session.id}, sourceLang=${session.sourceLang}, targetLang=${session.targetLang})")
            appendLine("硬性约束：")
            appendLine("1. 只输出一个合法的严格 JSON 对象（不含 Markdown 代码块或任何额外解释文字）。")
            appendLine("2. 顶级字段必须包含 conclusions、actionItems、withdrawnItems、openQuestions 四个数组。")
            appendLine("3. 四个数组的每条记录都必须输出必填字段：id（非空唯一字符串）、text（非空字符串）、polarity（AFFIRMATIVE/NEGATED/UNDETERMINED）、certainty（CONFIRMED/TENTATIVE/UNDETERMINED，其中 openQuestions 的 certainty 只能为 TENTATIVE 或 UNDETERMINED）、sourceUtteranceIds（真实存在的句 ID 字符串数组）。")
            appendLine("4. 变更必须填写 supersedesUtteranceIds；撤回必须置于 withdrawnItems 并填写 status=\"WITHDRAWN\" 与 withdrawnByUtteranceIds。")
            appendLine("5. actionItems 的 owner 若不是 \"未定\"，必须在 ownerGroundedIn 中引用提及该说话人或姓名的句 ID。")
            appendLine("6. 严禁虚构新金额、币种、百分比、钟点、周数、日期或数量；保留否定词与含税/不含税范围；禁止把提议/讨论升级为 CONFIRMED；未决争议只放 openQuestions。")
            appendLine()
        }

        private fun formatUtteranceLine(
            u: UtteranceEntity,
            speakerByCluster: Map<String, SpeakerEntity>
        ): String {
            val speaker = speakerByCluster[u.speakerClusterId]?.displayName ?: "说话人 ${u.speakerClusterId}"
            val src = u.danishCorrected.ifBlank { u.danishRaw }
            val zh = u.refinedTranslation.ifBlank { u.chineseTranslation }
            return "[u=${u.id} | #${u.seqIndex} | ${formatMmSs(u.startMs)} | $speaker] $src => $zh"
        }

        fun buildPrompt(
            session: SessionEntity,
            utterances: List<UtteranceEntity>,
            speakers: List<SpeakerEntity> = emptyList()
        ): String {
            val speakerByCluster = speakers.associateBy { it.clusterId }
            val sorted = sortUtterances(utterances)
            return buildString {
                append(buildHeader(session))
                appendLine("会议逐句文稿：")
                for (u in sorted) {
                    appendLine(formatUtteranceLine(u, speakerByCluster))
                }
            }
        }

        private fun buildChunkPrompt(
            session: SessionEntity,
            chunkUtterances: List<UtteranceEntity>,
            speakers: List<SpeakerEntity>,
            chunkIndex: Int,
            chunkCount: Int,
            priorState: PriorChunkState?
        ): String {
            val speakerByCluster = speakers.associateBy { it.clusterId }
            return buildString {
                append(buildHeader(session))
                appendLine("分块进度：第 $chunkIndex / $chunkCount 块（Map-Reduce 全量覆盖，无截断）。")
                if (priorState != null) {
                    appendLine(priorState.renderCompact())
                    appendLine()
                }
                appendLine("本块会议逐句文稿：")
                for (u in chunkUtterances) {
                    appendLine(formatUtteranceLine(u, speakerByCluster))
                }
            }
        }

        internal fun parseCandidateJson(raw: String): CandidateMeetingSummary {
            val rootValue = StrictSummaryJsonParser.parse(raw)
            val root = rootValue as? Map<*, *>
                ?: throw SummaryJsonParseException("Top-level summary JSON must be an object")

            val requiredSections = listOf("conclusions", "actionItems", "withdrawnItems", "openQuestions")
            for (key in requiredSections) {
                if (!root.containsKey(key) || root[key] !is List<*>) {
                    throw SummaryJsonParseException("Missing or non-array required section: '$key'")
                }
            }

            val malformed = mutableListOf<RejectedSummaryEntry>()

            fun parseSummaryList(section: String, defaultStatus: SummaryItemStatus): List<CandidateSummaryEntry> {
                val arr = root[section] as List<*>
                val out = mutableListOf<CandidateSummaryEntry>()
                arr.forEachIndexed { idx, elem ->
                    try {
                        val obj = elem as? Map<*, *>
                            ?: throw SummaryJsonParseException("Item $idx in '$section' must be a JSON object")
                        out += CandidateSummaryEntry(
                            id = obj.requireNonBlankString("id"),
                            text = obj.requireNonBlankString("text"),
                            polarity = obj.requireEnum("polarity"),
                            certainty = obj.requireEnum("certainty"),
                            status = obj.optEnum("status", defaultStatus),
                            sourceUtteranceIds = obj.requireStringList("sourceUtteranceIds"),
                            supersedesUtteranceIds = obj.optStringList("supersedesUtteranceIds"),
                            withdrawnByUtteranceIds = obj.optStringList("withdrawnByUtteranceIds"),
                            topic = obj.optString("topic"),
                            note = obj.optString("note")
                        )
                    } catch (e: SummaryJsonParseException) {
                        malformed += RejectedSummaryEntry(
                            id = "${section}_malformed_${idx + 1}",
                            section = section,
                            text = "",
                            reasonCode = MeetingSummaryGroundingVerifier.REASON_MALFORMED_ITEM,
                            detail = e.message ?: "Malformed summary entry"
                        )
                    }
                }
                return out
            }

            fun parseActionList(): List<CandidateActionItem> {
                val arr = root["actionItems"] as List<*>
                val out = mutableListOf<CandidateActionItem>()
                arr.forEachIndexed { idx, elem ->
                    try {
                        val obj = elem as? Map<*, *>
                            ?: throw SummaryJsonParseException("Item $idx in 'actionItems' must be a JSON object")
                        out += CandidateActionItem(
                            id = obj.requireNonBlankString("id"),
                            text = obj.requireNonBlankString("text"),
                            owner = obj.optString("owner").ifBlank { "未定" },
                            ownerGroundedIn = obj.optStringList("ownerGroundedIn"),
                            dueText = obj.optString("dueText"),
                            polarity = obj.requireEnum("polarity"),
                            certainty = obj.requireEnum("certainty"),
                            status = obj.optEnum("status", SummaryItemStatus.ACTIVE),
                            sourceUtteranceIds = obj.requireStringList("sourceUtteranceIds"),
                            supersedesUtteranceIds = obj.optStringList("supersedesUtteranceIds"),
                            withdrawnByUtteranceIds = obj.optStringList("withdrawnByUtteranceIds")
                        )
                    } catch (e: SummaryJsonParseException) {
                        malformed += RejectedSummaryEntry(
                            id = "actionItems_malformed_${idx + 1}",
                            section = "actionItems",
                            text = "",
                            reasonCode = MeetingSummaryGroundingVerifier.REASON_MALFORMED_ITEM,
                            detail = e.message ?: "Malformed action item"
                        )
                    }
                }
                return out
            }

            return CandidateMeetingSummary(
                conclusions = parseSummaryList("conclusions", SummaryItemStatus.ACTIVE),
                actionItems = parseActionList(),
                withdrawnItems = parseSummaryList("withdrawnItems", SummaryItemStatus.WITHDRAWN),
                openQuestions = parseSummaryList("openQuestions", SummaryItemStatus.ACTIVE),
                malformedItems = malformed
            )
        }

        private fun formatMmSs(ms: Long): String {
            val sec = (ms / 1000L).coerceAtLeast(0L)
            return String.format(Locale.US, "%02d:%02d", sec / 60L, sec % 60L)
        }

        private fun Map<*, *>.requireString(key: String): String {
            if (!containsKey(key)) throw SummaryJsonParseException("Missing required field: '$key'")
            val v = this[key]
            if (v !is String) throw SummaryJsonParseException("Field '$key' must be a string")
            return v
        }

        private fun Map<*, *>.requireNonBlankString(key: String): String {
            val s = requireString(key)
            if (s.isBlank()) throw SummaryJsonParseException("Field '$key' must not be blank")
            return s
        }

        private fun Map<*, *>.optString(key: String): String {
            if (!containsKey(key) || this[key] == null) return ""
            val v = this[key]
            if (v !is String) throw SummaryJsonParseException("Field '$key' must be a string")
            return v
        }

        private fun Map<*, *>.requireStringList(key: String): List<String> {
            if (!containsKey(key)) throw SummaryJsonParseException("Missing required array field: '$key'")
            val v = this[key]
            if (v !is List<*>) throw SummaryJsonParseException("Field '$key' must be an array of strings")
            return v.mapIndexed { idx, item ->
                item as? String
                    ?: throw SummaryJsonParseException("Element $idx of '$key' must be a string")
            }
        }

        private fun Map<*, *>.optStringList(key: String): List<String> {
            if (!containsKey(key) || this[key] == null) return emptyList()
            return requireStringList(key)
        }

        private inline fun <reified T : Enum<T>> Map<*, *>.requireEnum(key: String): T {
            val raw = requireNonBlankString(key)
            return enumValues<T>().firstOrNull { it.name == raw }
                ?: throw SummaryJsonParseException("Invalid enum value '$raw' for field '$key'")
        }

        private inline fun <reified T : Enum<T>> Map<*, *>.optEnum(key: String, default: T): T {
            if (!containsKey(key) || this[key] == null) return default
            return requireEnum(key)
        }
    }
}

/**
 * 严格纯 Kotlin RFC-8259 JSON 解析器（零 `org.json` 与零外部依赖）：
 * 拒绝重复键、尾随逗号、非引号键、注释、未转义控制字符与尾随垃圾。
 */
internal class StrictSummaryJsonParser private constructor(private val src: String) {
    private var pos = 0

    companion object {
        private const val MAX_DEPTH = 64

        fun parse(raw: String): Any? {
            val parser = StrictSummaryJsonParser(raw)
            parser.skipWhitespace()
            if (parser.isAtEnd()) {
                throw SummaryJsonParseException("Empty JSON input")
            }
            val value = parser.parseValue(depth = 0)
            parser.skipWhitespace()
            if (!parser.isAtEnd()) {
                throw SummaryJsonParseException("Unexpected trailing content at index ${parser.pos}")
            }
            return value
        }
    }

    private fun parseValue(depth: Int): Any? {
        if (depth > MAX_DEPTH) {
            throw SummaryJsonParseException("JSON nesting exceeds maximum depth $MAX_DEPTH")
        }
        skipWhitespace()
        if (isAtEnd()) throw SummaryJsonParseException("Unexpected end of JSON input")
        return when (val ch = src[pos]) {
            '{' -> parseObject(depth + 1)
            '[' -> parseArray(depth + 1)
            '"' -> parseString()
            't' -> parseLiteral("true", true)
            'f' -> parseLiteral("false", false)
            'n' -> parseLiteral("null", null)
            '-', in '0'..'9' -> parseNumber()
            else -> throw SummaryJsonParseException("Unexpected character '$ch' at index $pos")
        }
    }

    private fun parseObject(depth: Int): Map<String, Any?> {
        expect('{')
        skipWhitespace()
        val map = LinkedHashMap<String, Any?>()
        if (peek() == '}') {
            pos++
            return map
        }
        while (true) {
            skipWhitespace()
            if (peek() != '"') {
                throw SummaryJsonParseException("Expected quoted object key at index $pos")
            }
            val key = parseString()
            if (map.containsKey(key)) {
                throw SummaryJsonParseException("Duplicate JSON object key: '$key'")
            }
            skipWhitespace()
            expect(':')
            val value = parseValue(depth)
            map[key] = value
            skipWhitespace()
            when (val sep = nextChar()) {
                ',' -> {
                    skipWhitespace()
                    if (peek() == '}') {
                        throw SummaryJsonParseException("Trailing comma in JSON object at index $pos")
                    }
                }
                '}' -> return map
                else -> throw SummaryJsonParseException("Expected ',' or '}' in object, got '$sep' at index ${pos - 1}")
            }
        }
    }

    private fun parseArray(depth: Int): List<Any?> {
        expect('[')
        skipWhitespace()
        val list = mutableListOf<Any?>()
        if (peek() == ']') {
            pos++
            return list
        }
        while (true) {
            list += parseValue(depth)
            skipWhitespace()
            when (val sep = nextChar()) {
                ',' -> {
                    skipWhitespace()
                    if (peek() == ']') {
                        throw SummaryJsonParseException("Trailing comma in JSON array at index $pos")
                    }
                }
                ']' -> return list
                else -> throw SummaryJsonParseException("Expected ',' or ']' in array, got '$sep' at index ${pos - 1}")
            }
        }
    }

    private fun parseString(): String {
        expect('"')
        val sb = StringBuilder()
        while (!isAtEnd()) {
            val ch = src[pos++]
            when {
                ch == '"' -> return sb.toString()
                ch == '\\' -> {
                    if (isAtEnd()) throw SummaryJsonParseException("Unterminated escape sequence")
                    when (val esc = src[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > src.length) {
                                throw SummaryJsonParseException("Incomplete unicode escape at index $pos")
                            }
                            val hex = src.substring(pos, pos + 4)
                            val code = hex.toIntOrNull(16)
                                ?: throw SummaryJsonParseException("Invalid unicode escape '\\u$hex'")
                            sb.append(code.toChar())
                            pos += 4
                        }
                        else -> throw SummaryJsonParseException("Invalid escape character '\\$esc'")
                    }
                }
                ch.code < 0x20 -> throw SummaryJsonParseException("Unescaped control character in string at index ${pos - 1}")
                else -> sb.append(ch)
            }
        }
        throw SummaryJsonParseException("Unterminated JSON string")
    }

    private fun parseNumber(): Number {
        val start = pos
        if (peek() == '-') pos++
        if (isAtEnd()) throw SummaryJsonParseException("Incomplete number at index $start")
        if (peek() == '0') {
            pos++
            if (!isAtEnd() && src[pos] in '0'..'9') {
                throw SummaryJsonParseException("Leading zero in JSON number at index $start")
            }
        } else if (peek() in '1'..'9') {
            while (!isAtEnd() && src[pos] in '0'..'9') pos++
        } else {
            throw SummaryJsonParseException("Invalid number at index $start")
        }
        var isFloat = false
        if (!isAtEnd() && src[pos] == '.') {
            isFloat = true
            pos++
            if (isAtEnd() || src[pos] !in '0'..'9') {
                throw SummaryJsonParseException("Invalid fractional number at index $start")
            }
            while (!isAtEnd() && src[pos] in '0'..'9') pos++
        }
        if (!isAtEnd() && (src[pos] == 'e' || src[pos] == 'E')) {
            isFloat = true
            pos++
            if (!isAtEnd() && (src[pos] == '+' || src[pos] == '-')) pos++
            if (isAtEnd() || src[pos] !in '0'..'9') {
                throw SummaryJsonParseException("Invalid exponent in number at index $start")
            }
            while (!isAtEnd() && src[pos] in '0'..'9') pos++
        }
        val token = src.substring(start, pos)
        return if (isFloat) {
            token.toDoubleOrNull() ?: throw SummaryJsonParseException("Invalid floating number '$token'")
        } else {
            token.toLongOrNull() ?: token.toDoubleOrNull()
                ?: throw SummaryJsonParseException("Invalid integer number '$token'")
        }
    }

    private fun parseLiteral(literal: String, value: Any?): Any? {
        if (!src.startsWith(literal, pos)) {
            throw SummaryJsonParseException("Invalid token at index $pos (expected $literal)")
        }
        pos += literal.length
        return value
    }

    private fun skipWhitespace() {
        while (!isAtEnd()) {
            when (src[pos]) {
                ' ', '\t', '\r', '\n' -> pos++
                else -> return
            }
        }
    }

    private fun expect(ch: Char) {
        val got = nextChar()
        if (got != ch) {
            throw SummaryJsonParseException("Expected '$ch', got '$got' at index ${pos - 1}")
        }
    }

    private fun peek(): Char = if (isAtEnd()) '\u0000' else src[pos]

    private fun nextChar(): Char {
        if (isAtEnd()) throw SummaryJsonParseException("Unexpected end of JSON input")
        return src[pos++]
    }

    private fun isAtEnd(): Boolean = pos >= src.length
}
