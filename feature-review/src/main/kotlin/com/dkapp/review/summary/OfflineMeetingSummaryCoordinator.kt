package com.dkapp.review.summary

import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.model.GgufVariant
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.model.ModelSlot
import com.dkapp.data.repo.SessionRepository
import com.dkapp.data.summary.MeetingSummaryDocument
import com.dkapp.data.summary.SessionSummaryExporter
import com.dkapp.data.summary.SessionSummaryStore
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.EngineLease
import com.dkapp.mt.EngineOwner
import com.dkapp.mt.HyMt3Engine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

data class LoadedSummaryModelInfo(
    val file: File,
    val fileName: String,
    val quantTag: String,
    val sha256: String,
    val sourceSlot: String = "mt_refine_7b"
)

data class StrictPinnedSummaryModelPolicy(
    val expectedSlot: String = "mt_refine_7b",
    val expectedQuantTag: String = "Q4_K_M",
    val expectedSha256: String
)

data class SummaryExecutionTelemetry(
    val actualInputTokens: Int? = null,
    val actualOutputTokens: Int? = null,
    val tokenCountStatus: String = TOKEN_COUNT_STATUS_UNAVAILABLE,
    val perCallTelemetry: List<SummaryCallTelemetry> = emptyList(),
    val rawGeneratedOutputs: List<String> = emptyList(),
    val chunkCount: Int? = null,
    val truncationOccurred: Boolean? = null,
    val estimatedMaxChunkTokens: Int? = null,
    val tokenEstimateMethod: String? = null
)

data class SummaryFailureSite(
    val stage: String,
    val failureCode: String,
    val failureMessage: String,
    val rejectedReasons: List<String> = emptyList(),
    val rawGeneratedOutputs: List<String> = emptyList(),
    val sourceSlot: String? = null,
    val fileName: String? = null,
    val quantTag: String? = null,
    val sha256: String? = null
)

sealed class OfflineSummaryResult {
    data class Success(
        val document: MeetingSummaryDocument,
        val summaryFile: File,
        val model: LoadedSummaryModelInfo? = null,
        val confirmedDigest: String? = null,
        val telemetry: SummaryExecutionTelemetry? = null
    ) : OfflineSummaryResult()

    data class PendingConfirmation(
        val draft: MeetingSummaryDocument,
        val preservedConfirmed: MeetingSummaryDocument?,
        val pendingFile: File,
        val pendingDigest: String,
        val existingConfirmedDigest: String?,
        val model: LoadedSummaryModelInfo,
        val diffSummary: String,
        val telemetry: SummaryExecutionTelemetry? = null
    ) : OfflineSummaryResult()

    data class NeedsReview(
        val draft: MeetingSummaryDocument,
        val preservedConfirmed: MeetingSummaryDocument?,
        val pendingFile: File,
        val model: LoadedSummaryModelInfo,
        val reason: String,
        val pendingDigest: String = "",
        val existingConfirmedDigest: String? = null,
        val diffSummary: String = "",
        val telemetry: SummaryExecutionTelemetry? = null,
        val failureSite: SummaryFailureSite? = null
    ) : OfflineSummaryResult()

    data class Failed(
        val code: String,
        val message: String,
        val expectedSha256: String? = null,
        val actualSha256: String? = null,
        val telemetry: SummaryExecutionTelemetry? = null,
        val failureSite: SummaryFailureSite? = null
    ) : OfflineSummaryResult()
}

/**
 * Plan B 端到端离线整场会议摘要协调器（两阶段暂存 + 显式确认 + 备份回滚）：
 * - 复用 [EngineOwner.REFINE_7B] 独占租约，确保与实时听译/OCR/Embedding/Piper/逐句 7B 精校严格互斥；
 * - 仅使用本地已安装的离线 GGUF 模型（日常优先 Q4_K_M；固定模型实测使用 [StrictPinnedSummaryModelPolicy] 加载前锁死量化与 SHA-256）；
 * - 读取已有已确认摘要失败时绝不视为不存在，立即返回 `EXISTING_SUMMARY_UNREADABLE` 中止；
 * - 所有新生成草稿一律先暂存至 `.summary.pending.json` 并回读校验，绝不自动覆盖 `.summary.json`；
 * - 仅在用户显式调用 [confirmPendingSummary] 并核验双摘要哈希（防陈旧覆盖）后，经备份与原子回滚晋升至 `.summary.json`；
 * - `finally` 中无条件执行 `release()`、`trimNativeMemory()` 与租约释放；
 * - 删除摘要仅移除独立 `.summary.json`，绝不触碰 Room 原记录与四格式导出。
 */
class OfflineMeetingSummaryCoordinator internal constructor(
    private val mtEngine: HyMt3Engine?,
    private val engineArbiter: EngineExclusiveArbiter,
    private val summaryStore: SessionSummaryStore,
    private val releaseLiveEngines: suspend () -> Unit,
    private val loadSessionData: suspend (String) -> Triple<SessionEntity, List<UtteranceEntity>, List<SpeakerEntity>>?,
    private val discoverVariants: () -> List<GgufVariant>,
    private val computeSha256: suspend (File) -> String,
    private val threadsProvider: () -> Int = { 4 },
    private val nCtx: Int = 4096,
    private val maxTokens: Int = 1024,
    private val loadModelOp: suspend (File, Int, Int) -> Unit = { file, ctx, threads ->
        checkNotNull(mtEngine) { "HyMt3Engine must not be null" }.load(modelFile = file, nCtx = ctx, nThreads = threads)
    },
    private val releaseModelOp: suspend () -> Unit = { mtEngine?.release() },
    private val trimMemoryOp: suspend () -> Unit = { mtEngine?.trimNativeMemory() },
    private val backendFactory: (LoadedSummaryModelInfo) -> SuspendSummaryTextBackend = { info ->
        HyMt3SummaryTextBackend(
            mtEngine = checkNotNull(mtEngine) { "HyMt3Engine must not be null" },
            modelFileName = info.fileName,
            quantTag = info.quantTag,
            modelSha256 = info.sha256,
            maxTokens = maxTokens
        )
    },
    private val existsDocOp: (String) -> Boolean = { sid -> summaryStore.exists(sid) },
    private val saveDocOp: (MeetingSummaryDocument) -> File = { doc -> summaryStore.save(doc) },
    private val loadDocOp: (String) -> MeetingSummaryDocument? = { sid -> summaryStore.load(sid) },
    private val readConfirmedBytesOp: (String) -> ByteArray? = { sid -> summaryStore.readConfirmedRawBytes(sid) },
    private val restoreConfirmedBytesOp: (String, ByteArray?) -> File? = { sid, bytes ->
        summaryStore.restoreConfirmedFromRawBytes(sid, bytes)
    },
    private val backupConfirmedOp: (String) -> File? = { sid -> summaryStore.backupConfirmed(sid) },
    private val deleteBackupOp: (String) -> Boolean = { sid -> summaryStore.deleteBackup(sid) },
    private val existsPendingOp: (String) -> Boolean = { sid -> summaryStore.existsPending(sid) },
    private val savePendingOp: (MeetingSummaryDocument) -> File = { doc -> summaryStore.savePending(doc) },
    private val loadPendingOp: (String) -> MeetingSummaryDocument? = { sid -> summaryStore.loadPending(sid) },
    private val readPendingBytesOp: (String) -> ByteArray? = { sid -> summaryStore.readPendingRawBytes(sid) },
    private val deletePendingOp: (String) -> Boolean = { sid -> summaryStore.deletePending(sid) }
) {

    constructor(
        repository: SessionRepository,
        registry: ModelRegistry,
        mtEngine: HyMt3Engine,
        engineArbiter: EngineExclusiveArbiter,
        summaryStore: SessionSummaryStore,
        releaseLiveEngines: suspend () -> Unit,
        threadsProvider: () -> Int = { 4 },
        nCtx: Int = 4096,
        maxTokens: Int = 1024
    ) : this(
        mtEngine = mtEngine,
        engineArbiter = engineArbiter,
        summaryStore = summaryStore,
        releaseLiveEngines = releaseLiveEngines,
        loadSessionData = { sid ->
            repository.getSession(sid)?.let { session ->
                Triple(session, repository.listUtterances(sid), repository.listSpeakers(sid))
            }
        },
        discoverVariants = { registry.discoverAllRefine7bGgufVariants() },
        computeSha256 = { f -> registry.computeSha256(f) },
        threadsProvider = threadsProvider,
        nCtx = nCtx,
        maxTokens = maxTokens
    )

    suspend fun generateAndSave(
        sessionId: String,
        config: SummaryGenerationConfig = SummaryGenerationConfig(),
        generatedAtMs: Long = System.currentTimeMillis()
    ): OfflineSummaryResult = generateAndStage(
        sessionId = sessionId,
        config = config,
        generatedAtMs = generatedAtMs,
        pinnedPolicy = null
    )

    suspend fun generateAndStage(
        sessionId: String,
        config: SummaryGenerationConfig = SummaryGenerationConfig(),
        generatedAtMs: Long = System.currentTimeMillis(),
        pinnedPolicy: StrictPinnedSummaryModelPolicy? = null
    ): OfflineSummaryResult {
        val lease: EngineLease = engineArbiter.tryAcquire(EngineOwner.REFINE_7B)
            ?: return OfflineSummaryResult.Failed(
                code = "BUSY_ENGINE",
                message = "引擎正被 ${engineArbiter.currentOwner().name} 占用，请稍后再生成整场会议摘要。"
            )

        var activeModelInfo: LoadedSummaryModelInfo? = null
        return try {
            coroutineContext.ensureActive()
            val selected: GgufVariant
            val precomputedSha256: String?
            if (pinnedPolicy != null) {
                val approvedSha = pinnedPolicy.expectedSha256.trim()
                if (!SHA256_HEX_REGEX.matches(approvedSha)) {
                    return OfflineSummaryResult.Failed(
                        code = "PINNED_APPROVED_SHA_MISSING_OR_INVALID",
                        message = "固定实测必须提供独立核准的 64 位十六进制 SHA-256，禁止缺失或使用待测文件现算值。"
                    )
                }
                val expectedSlot = pinnedPolicy.expectedSlot.trim()
                if (expectedSlot != "mt_refine_7b") {
                    return OfflineSummaryResult.Failed(
                        code = "PINNED_SLOT_MISMATCH",
                        message = "固定实测槽位不匹配：期望 mt_refine_7b，收到 '$expectedSlot'。",
                        expectedSha256 = approvedSha
                    )
                }
                val variants = discoverVariants()
                if (variants.isEmpty()) {
                    return OfflineSummaryResult.Failed(
                        code = "PINNED_MODEL_MISSING",
                        message = "未检测到固定实测所需的离线模型（slot=$expectedSlot, quant=${pinnedPolicy.expectedQuantTag}）。",
                        expectedSha256 = approvedSha
                    )
                }
                val slotCompliant = variants.filter { v ->
                    v.sourceSlot == "mt_refine_7b" &&
                        runCatching { v.file.canonicalFile.parentFile?.name }.getOrNull() == ModelSlot.MT_REFINE_7B.dirName
                }
                if (slotCompliant.isEmpty()) {
                    return OfflineSummaryResult.Failed(
                        code = "PINNED_SLOT_MISMATCH",
                        message = "未找到真实来源为 mt_refine_7b (${ModelSlot.MT_REFINE_7B.dirName}) 的候选模型，拒绝跨槽位回退。",
                        expectedSha256 = approvedSha
                    )
                }
                val expectedQuant = pinnedPolicy.expectedQuantTag.trim()
                val quantMatches = slotCompliant.filter {
                    it.quantizationTag.equals(expectedQuant, ignoreCase = true)
                }
                if (quantMatches.isEmpty()) {
                    return OfflineSummaryResult.Failed(
                        code = "PINNED_QUANT_MISMATCH",
                        message = "拒绝静默回退量化：期望 $expectedQuant，实际可用 ${slotCompliant.joinToString(",") { it.quantizationTag }}。",
                        expectedSha256 = approvedSha
                    )
                }
                if (quantMatches.size > 1) {
                    return OfflineSummaryResult.Failed(
                        code = "PINNED_MODEL_AMBIGUOUS",
                        message = "同槽位同档位 ($expectedQuant) 存在多个模型文件 (${quantMatches.joinToString(",") { it.file.name }})，拒绝猜测。",
                        expectedSha256 = approvedSha
                    )
                }
                selected = quantMatches.single()
                if (!selected.file.exists() || !selected.file.isFile) {
                    return OfflineSummaryResult.Failed(
                        code = "PINNED_MODEL_MISSING",
                        message = "固定实测模型文件不存在: ${selected.file.name}",
                        expectedSha256 = approvedSha
                    )
                }
                val actualSha = computeSha256(selected.file)
                if (!actualSha.equals(approvedSha, ignoreCase = true)) {
                    return OfflineSummaryResult.Failed(
                        code = "PINNED_MODEL_SHA_MISMATCH",
                        message = "固定实测模型 SHA-256 不匹配，已在 loadModelOp 前中止。",
                        expectedSha256 = approvedSha,
                        actualSha256 = actualSha
                    )
                }
                precomputedSha256 = actualSha
            } else {
                val variants = discoverVariants()
                selected = pickPreferredSummaryVariant(variants)
                    ?: return OfflineSummaryResult.Failed(
                        code = "NO_MODEL_INSTALLED",
                        message = "未检测到离线 GGUF 模型（mt_refine_7b），无法生成整场会议摘要。"
                    )
                precomputedSha256 = null
            }

            val sessionData = loadSessionData(sessionId)
                ?: return OfflineSummaryResult.Failed(
                    code = "SESSION_NOT_FOUND",
                    message = "未找到会话: $sessionId"
                )
            val (session, utterances, speakers) = sessionData

            // Critical: read failure on an existing confirmed summary MUST NEVER be treated as absent!
            val existingConfirmed: MeetingSummaryDocument?
            val existingConfirmedDigest: String?
            if (existsDocOp(sessionId)) {
                val loadedOld = runCatching { loadDocOp(sessionId) }
                if (loadedOld.isFailure) {
                    return OfflineSummaryResult.Failed(
                        code = "EXISTING_SUMMARY_UNREADABLE",
                        message = "已确认摘要存在但读取失败，已中止以防覆盖: ${loadedOld.exceptionOrNull()?.message}"
                    )
                }
                val oldDoc = loadedOld.getOrNull()
                    ?: return OfflineSummaryResult.Failed(
                        code = "EXISTING_SUMMARY_UNREADABLE",
                        message = "已确认摘要存在但解析结果为空，已中止以防覆盖: $sessionId"
                    )
                val oldBytes = runCatching { readConfirmedBytesOp(sessionId) }
                if (oldBytes.isFailure || oldBytes.getOrNull() == null) {
                    return OfflineSummaryResult.Failed(
                        code = "EXISTING_SUMMARY_UNREADABLE",
                        message = "已确认摘要字节无法读取，已中止以防覆盖: ${oldBytes.exceptionOrNull()?.message}"
                    )
                }
                existingConfirmed = oldDoc
                existingConfirmedDigest = SessionSummaryStore.sha256Hex(oldBytes.getOrNull()!!)
            } else {
                existingConfirmed = null
                existingConfirmedDigest = null
            }

            releaseLiveEngines()
            releaseModelOp()
            trimMemoryOp()

            val sha256 = precomputedSha256 ?: computeSha256(selected.file)
            val modelInfo = LoadedSummaryModelInfo(
                file = selected.file,
                fileName = selected.file.name,
                quantTag = selected.quantizationTag,
                sha256 = sha256,
                sourceSlot = selected.sourceSlot ?: "mt_refine_7b"
            )
            activeModelInfo = modelInfo

            coroutineContext.ensureActive()
            loadModelOp(
                selected.file,
                nCtx,
                threadsProvider().coerceIn(1, 8)
            )

            val backend = backendFactory(modelInfo)
            val genResult = SessionSummaryGenerator.generateWithSuspendBackendWithTelemetry(
                backend = backend,
                session = session,
                utterances = utterances,
                speakers = speakers,
                generatedAtMs = generatedAtMs,
                config = config
            )
            val document = genResult.document
            val telemetry = SummaryExecutionTelemetry(
                actualInputTokens = genResult.actualInputTokens,
                actualOutputTokens = genResult.actualOutputTokens,
                tokenCountStatus = genResult.tokenCountStatus,
                perCallTelemetry = genResult.perCallTelemetry,
                rawGeneratedOutputs = genResult.rawGeneratedOutputs,
                chunkCount = document.chunkCount,
                truncationOccurred = genResult.truncationOccurred,
                estimatedMaxChunkTokens = document.estimatedMaxChunkTokens,
                tokenEstimateMethod = document.tokenEstimateMethod
            )

            coroutineContext.ensureActive()

            // ALWAYS stage new draft to .summary.pending.json first — NEVER overwrite .summary.json automatically!
            val pendingFile = savePendingOp(document)
            val reloadedPending = loadPendingOp(sessionId)
                ?: return OfflineSummaryResult.Failed(
                    code = "PENDING_RELOAD_FAILED",
                    message = "待核草稿落盘后回读为空: ${pendingFile.name}",
                    telemetry = telemetry,
                    failureSite = SummaryFailureSite(
                        stage = "PENDING_RELOAD",
                        failureCode = "PENDING_RELOAD_FAILED",
                        failureMessage = "待核草稿落盘后回读为空: ${pendingFile.name}",
                        rawGeneratedOutputs = genResult.rawGeneratedOutputs,
                        sourceSlot = modelInfo.sourceSlot,
                        fileName = modelInfo.fileName,
                        quantTag = modelInfo.quantTag,
                        sha256 = modelInfo.sha256
                    )
                )
            if (!matchesDocumentContent(document, reloadedPending)) {
                return OfflineSummaryResult.Failed(
                    code = "PENDING_RELOAD_MISMATCH",
                    message = "待核草稿回读内容与生成结果不一致: ${pendingFile.name}",
                    telemetry = telemetry,
                    failureSite = SummaryFailureSite(
                        stage = "PENDING_RELOAD",
                        failureCode = "PENDING_RELOAD_MISMATCH",
                        failureMessage = "待核草稿回读内容与生成结果不一致: ${pendingFile.name}",
                        rawGeneratedOutputs = genResult.rawGeneratedOutputs,
                        sourceSlot = modelInfo.sourceSlot,
                        fileName = modelInfo.fileName,
                        quantTag = modelInfo.quantTag,
                        sha256 = modelInfo.sha256
                    )
                )
            }
            val pendingBytes = readPendingBytesOp(sessionId)
                ?: return OfflineSummaryResult.Failed(
                    code = "PENDING_RELOAD_FAILED",
                    message = "待核草稿落盘后字节为空: ${pendingFile.name}",
                    telemetry = telemetry,
                    failureSite = SummaryFailureSite(
                        stage = "PENDING_RELOAD",
                        failureCode = "PENDING_RELOAD_FAILED",
                        failureMessage = "待核草稿落盘后字节为空: ${pendingFile.name}",
                        rawGeneratedOutputs = genResult.rawGeneratedOutputs,
                        sourceSlot = modelInfo.sourceSlot,
                        fileName = modelInfo.fileName,
                        quantTag = modelInfo.quantTag,
                        sha256 = modelInfo.sha256
                    )
                )
            val pendingDigest = SessionSummaryStore.sha256Hex(pendingBytes)
            val diffSummary = buildDiffSummary(existingConfirmed, reloadedPending)

            val report = document.auditReport
            val hasEmptyGuard = document.rejectedItems.any {
                it.reasonCode == MeetingSummaryGroundingVerifier.REASON_EMPTY_SUMMARY_WITH_COMMITMENTS
            }
            val needsReview = !report.passedStrictGate ||
                hasEmptyGuard ||
                report.missingCommitmentCoverageCount > 0 ||
                report.omittedCommitmentUtteranceIds.isNotEmpty()

            if (needsReview) {
                val reason = buildString {
                    if (hasEmptyGuard) append("摘要为空但会话包含明确承诺; ")
                    if (report.missingCommitmentCoverageCount > 0) {
                        append("漏项未覆盖=${report.omittedCommitmentUtteranceIds.joinToString(",")}; ")
                    }
                    val otherReasons = document.rejectedItems
                        .map { it.reasonCode }
                        .distinct()
                        .filter {
                            it != MeetingSummaryGroundingVerifier.REASON_MISSING_COMMITMENT_COVERAGE &&
                                it != MeetingSummaryGroundingVerifier.REASON_EMPTY_SUMMARY_WITH_COMMITMENTS
                        }
                    if (otherReasons.isNotEmpty()) {
                        append("拦截原因=${otherReasons.joinToString(",")}")
                    }
                }.trim().trimEnd(';')
                val rejectedReasons = document.rejectedItems.map { it.reasonCode }.distinct()
                val failureSite = SummaryFailureSite(
                    stage = "GROUNDING_GATE",
                    failureCode = "NEEDS_REVIEW",
                    failureMessage = reason.ifBlank { "未通过严格校验门控" },
                    rejectedReasons = rejectedReasons,
                    rawGeneratedOutputs = genResult.rawGeneratedOutputs,
                    sourceSlot = modelInfo.sourceSlot,
                    fileName = modelInfo.fileName,
                    quantTag = modelInfo.quantTag,
                    sha256 = modelInfo.sha256
                )

                return OfflineSummaryResult.NeedsReview(
                    draft = reloadedPending,
                    preservedConfirmed = existingConfirmed,
                    pendingFile = pendingFile,
                    model = modelInfo,
                    reason = reason.ifBlank { "未通过严格校验门控" },
                    pendingDigest = pendingDigest,
                    existingConfirmedDigest = existingConfirmedDigest,
                    diffSummary = diffSummary,
                    telemetry = telemetry,
                    failureSite = failureSite
                )
            }

            OfflineSummaryResult.PendingConfirmation(
                draft = reloadedPending,
                preservedConfirmed = existingConfirmed,
                pendingFile = pendingFile,
                pendingDigest = pendingDigest,
                existingConfirmedDigest = existingConfirmedDigest,
                model = modelInfo,
                diffSummary = diffSummary,
                telemetry = telemetry
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (te: SummaryGenerationTelemetryException) {
            val allIn = te.perCallTelemetry.isNotEmpty() && te.perCallTelemetry.all { it.actualInputTokens != null }
            val allOut = te.perCallTelemetry.isNotEmpty() && te.perCallTelemetry.all { it.actualOutputTokens != null }
            val status = if (allIn && allOut) {
                te.perCallTelemetry.map { it.tokenCountStatus }.distinct().singleOrNull()
                    ?: TOKEN_COUNT_STATUS_ACTUAL_LLAMA
            } else {
                TOKEN_COUNT_STATUS_UNAVAILABLE
            }
            val failCode = te.causeError::class.simpleName ?: "SUMMARY_PARSE_ERROR"
            val failMsg = te.causeError.message ?: "整场会议摘要解析失败"
            OfflineSummaryResult.Failed(
                code = failCode,
                message = failMsg,
                telemetry = SummaryExecutionTelemetry(
                    actualInputTokens = if (allIn) te.perCallTelemetry.sumOf { it.actualInputTokens!! } else null,
                    actualOutputTokens = if (allOut) te.perCallTelemetry.sumOf { it.actualOutputTokens!! } else null,
                    tokenCountStatus = status,
                    perCallTelemetry = te.perCallTelemetry,
                    rawGeneratedOutputs = te.rawGeneratedOutputs,
                    chunkCount = te.chunkCount,
                    truncationOccurred = te.truncationOccurred,
                    estimatedMaxChunkTokens = te.estimatedMaxChunkTokens,
                    tokenEstimateMethod = com.dkapp.data.summary.TOKEN_ESTIMATE_METHOD_HEURISTIC
                ),
                failureSite = SummaryFailureSite(
                    stage = te.stage,
                    failureCode = failCode,
                    failureMessage = failMsg,
                    rawGeneratedOutputs = te.rawGeneratedOutputs,
                    sourceSlot = activeModelInfo?.sourceSlot,
                    fileName = activeModelInfo?.fileName,
                    quantTag = activeModelInfo?.quantTag,
                    sha256 = activeModelInfo?.sha256
                )
            )
        } catch (t: Throwable) {
            val failCode = t::class.simpleName ?: "SUMMARY_ERROR"
            val failMsg = t.message ?: "整场会议摘要生成失败"
            OfflineSummaryResult.Failed(
                code = failCode,
                message = failMsg,
                failureSite = SummaryFailureSite(
                    stage = if (activeModelInfo == null) "PRECHECK_OR_MODEL_LOAD" else "GENERATION_OR_STORAGE",
                    failureCode = failCode,
                    failureMessage = failMsg,
                    sourceSlot = activeModelInfo?.sourceSlot,
                    fileName = activeModelInfo?.fileName,
                    quantTag = activeModelInfo?.quantTag,
                    sha256 = activeModelInfo?.sha256
                )
            )
        } finally {
            withContext(NonCancellable) {
                runCatching { releaseModelOp() }
                runCatching { trimMemoryOp() }
                engineArbiter.release(lease)
            }
        }
    }

    suspend fun generateForPinnedModelVerification(
        sessionId: String,
        policy: StrictPinnedSummaryModelPolicy,
        config: SummaryGenerationConfig = SummaryGenerationConfig(),
        generatedAtMs: Long = System.currentTimeMillis()
    ): OfflineSummaryResult = generateAndStage(
        sessionId = sessionId,
        config = config,
        generatedAtMs = generatedAtMs,
        pinnedPolicy = policy
    )

    /**
     * 显式两阶段确认晋升：
     * 核验待核草稿 SHA-256、门控状态与当前已确认摘要 SHA-256 后，先备份原已确认字节再原子替换并回读校验；
     * 任何写入或回读失败均立即原子恢复原已确认字节，保证 `.summary.json` 逐字节不变。
     */
    fun confirmPendingSummary(
        sessionId: String,
        expectedPendingDigest: String,
        expectedExistingDigest: String?
    ): OfflineSummaryResult {
        if (!existsPendingOp(sessionId)) {
            return OfflineSummaryResult.Failed(
                code = "PENDING_SUMMARY_MISSING",
                message = "未找到待确认草稿: $sessionId"
            )
        }
        val pendingBytes = runCatching { readPendingBytesOp(sessionId) }.getOrNull()
            ?: return OfflineSummaryResult.Failed(
                code = "PENDING_SUMMARY_UNREADABLE",
                message = "待确认草稿字节无法读取: $sessionId"
            )
        val actualPendingDigest = SessionSummaryStore.sha256Hex(pendingBytes)
        if (!actualPendingDigest.equals(expectedPendingDigest.trim(), ignoreCase = true)) {
            return OfflineSummaryResult.Failed(
                code = "PENDING_DIGEST_MISMATCH",
                message = "待确认草稿哈希已变化，拒绝陈旧或跨会话确认。"
            )
        }

        val pendingDoc = runCatching { loadPendingOp(sessionId) }.getOrElse { err ->
            return OfflineSummaryResult.Failed(
                code = "PENDING_SUMMARY_UNREADABLE",
                message = "待确认草稿解析失败: ${err.message}"
            )
        } ?: return OfflineSummaryResult.Failed(
            code = "PENDING_SUMMARY_MISSING",
            message = "待确认草稿读取为空: $sessionId"
        )

        if (pendingDoc.sessionId != sessionId) {
            return OfflineSummaryResult.Failed(
                code = "PENDING_SESSION_MISMATCH",
                message = "待确认草稿 sessionId 不匹配: expected=$sessionId, actual=${pendingDoc.sessionId}"
            )
        }
        val hasEmptyGuard = pendingDoc.rejectedItems.any {
            it.reasonCode == MeetingSummaryGroundingVerifier.REASON_EMPTY_SUMMARY_WITH_COMMITMENTS
        }
        if (!pendingDoc.auditReport.passedStrictGate ||
            pendingDoc.auditReport.missingCommitmentCoverageCount > 0 ||
            pendingDoc.auditReport.omittedCommitmentUtteranceIds.isNotEmpty() ||
            hasEmptyGuard
        ) {
            return OfflineSummaryResult.Failed(
                code = "PENDING_NOT_CONFIRMABLE",
                message = "待核草稿未通过严格校验门控或存在漏项，禁止确认为已确认摘要。"
            )
        }

        val originalConfirmedBytes: ByteArray?
        if (existsDocOp(sessionId)) {
            val readExistingBytes = runCatching { readConfirmedBytesOp(sessionId) }
            if (readExistingBytes.isFailure) {
                return OfflineSummaryResult.Failed(
                    code = "EXISTING_SUMMARY_UNREADABLE",
                    message = "当前已确认摘要存在但无法读取，已中止替换: ${readExistingBytes.exceptionOrNull()?.message}"
                )
            }
            val bytes = readExistingBytes.getOrNull()
                ?: return OfflineSummaryResult.Failed(
                    code = "EXISTING_SUMMARY_UNREADABLE",
                    message = "当前已确认摘要字节读取为空，已中止替换: $sessionId"
                )
            val loadExistingDoc = runCatching { loadDocOp(sessionId) }
            if (loadExistingDoc.isFailure || loadExistingDoc.getOrNull() == null) {
                return OfflineSummaryResult.Failed(
                    code = "EXISTING_SUMMARY_UNREADABLE",
                    message = "当前已确认摘要解析失败，已中止替换: ${loadExistingDoc.exceptionOrNull()?.message}"
                )
            }
            val actualExistingDigest = SessionSummaryStore.sha256Hex(bytes)
            if (expectedExistingDigest == null ||
                !actualExistingDigest.equals(expectedExistingDigest.trim(), ignoreCase = true)
            ) {
                return OfflineSummaryResult.Failed(
                    code = "STALE_CONFIRMED_VERSION",
                    message = "磁盘已确认摘要版本已变更，拒绝基于旧版本覆盖替换。"
                )
            }
            originalConfirmedBytes = bytes
        } else {
            if (expectedExistingDigest != null) {
                return OfflineSummaryResult.Failed(
                    code = "STALE_CONFIRMED_VERSION",
                    message = "期望存在旧版已确认摘要，但磁盘文件已不存在，拒绝覆盖。"
                )
            }
            originalConfirmedBytes = null
        }

        if (originalConfirmedBytes != null) {
            runCatching { backupConfirmedOp(sessionId) }
        }

        var activeModelInfo: LoadedSummaryModelInfo? = null
        return try {
            val savedFile = saveDocOp(pendingDoc)
            val reloaded = loadDocOp(sessionId)
            if (reloaded == null || !matchesDocumentContent(pendingDoc, reloaded)) {
                runCatching { restoreConfirmedBytesOp(sessionId, originalConfirmedBytes) }
                runCatching { deleteBackupOp(sessionId) }
                return OfflineSummaryResult.Failed(
                    code = "RELOAD_MISMATCH",
                    message = "摘要替换后回读校验不一致，已原子回滚原已确认摘要。"
                )
            }
            val confirmedDigest = runCatching { readConfirmedBytesOp(sessionId) }
                .getOrNull()
                ?.let(SessionSummaryStore::sha256Hex)
            runCatching { deletePendingOp(sessionId) }
            runCatching { deleteBackupOp(sessionId) }
            OfflineSummaryResult.Success(
                document = reloaded,
                summaryFile = savedFile,
                confirmedDigest = confirmedDigest
            )
        } catch (t: Throwable) {
            runCatching { restoreConfirmedBytesOp(sessionId, originalConfirmedBytes) }
            runCatching { deleteBackupOp(sessionId) }
            OfflineSummaryResult.Failed(
                code = t::class.simpleName ?: "CONFIRM_WRITE_ERROR",
                message = t.message ?: "确认替换失败，已原子回滚原已确认摘要。"
            )
        }
    }

    fun loadSummary(sessionId: String): MeetingSummaryDocument? = summaryStore.load(sessionId)

    fun loadPendingSummary(sessionId: String): MeetingSummaryDocument? = summaryStore.loadPending(sessionId)

    fun currentConfirmedDigest(sessionId: String): String? = summaryStore.sha256Of(sessionId)

    fun currentPendingDigest(sessionId: String): String? = summaryStore.sha256PendingOf(sessionId)

    suspend fun exportSummaryMarkdown(
        sessionId: String,
        exportDir: File,
        prefix: String = "dkapp_${sessionId}_planb"
    ): File {
        val doc = summaryStore.load(sessionId)
            ?: throw IllegalStateException("尚未生成该会话的已确认整场会议摘要: $sessionId")
        if (doc.sessionId != sessionId) {
            throw IllegalStateException("已确认摘要 sessionId 不匹配: expected=$sessionId, actual=${doc.sessionId}")
        }
        if (!doc.auditReport.passedStrictGate || doc.auditReport.missingCommitmentCoverageCount > 0) {
            throw IllegalStateException("未通过严格校验的摘要不得导出为已确认 summary.md: $sessionId")
        }
        val data = loadSessionData(sessionId)
            ?: throw IllegalStateException("未找到会话: $sessionId")
        val (_, utterances, speakers) = data
        return SessionSummaryExporter.exportSummaryMarkdown(
            exportDir = exportDir,
            prefix = prefix,
            document = doc,
            utterances = utterances,
            speakers = speakers
        )
    }

    fun deleteSummaryKeepingOriginal(sessionId: String): Boolean =
        summaryStore.deleteSummaryKeepingOriginal(sessionId)

    fun deletePendingSummary(sessionId: String): Boolean =
        summaryStore.deletePending(sessionId)

    companion object {
        val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")

        fun buildDiffSummary(
            confirmed: MeetingSummaryDocument?,
            pending: MeetingSummaryDocument
        ): String {
            if (confirmed == null) {
                return "首次生成（当前无已确认摘要）：结论 ${pending.conclusions.size} 条，待办 ${pending.actionItems.size} 条，撤回 ${pending.withdrawnItems.size} 条，未决 ${pending.openQuestions.size} 条"
            }
            val oldConc = confirmed.conclusions.map { it.text }.toSet()
            val newConc = pending.conclusions.map { it.text }.toSet()
            val oldAct = confirmed.actionItems.map { "${it.owner}|${it.dueText}|${it.text}" }.toSet()
            val newAct = pending.actionItems.map { "${it.owner}|${it.dueText}|${it.text}" }.toSet()
            val addedConc = (newConc - oldConc).size
            val removedConc = (oldConc - newConc).size
            val addedAct = (newAct - oldAct).size
            val removedAct = (oldAct - newAct).size
            return "相对当前已确认摘要：结论 +$addedConc/-$removedConc，待办 +$addedAct/-$removedAct，" +
                "撤回 ${confirmed.withdrawnItems.size}->${pending.withdrawnItems.size}，" +
                "未决 ${confirmed.openQuestions.size}->${pending.openQuestions.size}"
        }

        fun matchesDocumentContent(
            expected: MeetingSummaryDocument,
            actual: MeetingSummaryDocument
        ): Boolean {
            if (expected.sessionId != actual.sessionId) return false
            if (expected.generatedAtMs != actual.generatedAtMs) return false
            if (expected.backendId != actual.backendId) return false
            if (expected.chunkCount != actual.chunkCount) return false
            if (expected.generationMode != actual.generationMode) return false
            if (expected.tokenEstimateMethod != actual.tokenEstimateMethod) return false
            if (expected.auditReport.passedStrictGate != actual.auditReport.passedStrictGate) return false
            if (expected.auditReport.missingCommitmentCoverageCount != actual.auditReport.missingCommitmentCoverageCount) return false
            if (expected.auditReport.hallucinatedNewFactCount != actual.auditReport.hallucinatedNewFactCount) return false
            if (expected.auditReport.omittedCommitmentUtteranceIds != actual.auditReport.omittedCommitmentUtteranceIds) return false
            if (expected.conclusions.size != actual.conclusions.size) return false
            if (expected.actionItems.size != actual.actionItems.size) return false
            if (expected.withdrawnItems.size != actual.withdrawnItems.size) return false
            if (expected.openQuestions.size != actual.openQuestions.size) return false
            expected.conclusions.forEachIndexed { idx, e ->
                val a = actual.conclusions[idx]
                if (e.text != a.text || e.sourceUtteranceIds != a.sourceUtteranceIds) return false
            }
            expected.actionItems.forEachIndexed { idx, e ->
                val a = actual.actionItems[idx]
                if (e.text != a.text || e.owner != a.owner || e.dueText != a.dueText ||
                    e.sourceUtteranceIds != a.sourceUtteranceIds
                ) return false
            }
            expected.withdrawnItems.forEachIndexed { idx, e ->
                val a = actual.withdrawnItems[idx]
                if (e.text != a.text || e.sourceUtteranceIds != a.sourceUtteranceIds ||
                    e.withdrawnByUtteranceIds != a.withdrawnByUtteranceIds
                ) return false
            }
            expected.openQuestions.forEachIndexed { idx, e ->
                val a = actual.openQuestions[idx]
                if (e.text != a.text || e.sourceUtteranceIds != a.sourceUtteranceIds) return false
            }
            return true
        }

        fun pickPreferredSummaryVariant(variants: List<GgufVariant>): GgufVariant? {
            if (variants.isEmpty()) return null
            return variants.firstOrNull { it.quantizationTag.equals("Q4_K_M", ignoreCase = true) }
                ?: variants.firstOrNull { it.quantizationTag.contains("Q4", ignoreCase = true) }
                ?: variants.firstOrNull { it.quantizationTag.equals("Q6_K", ignoreCase = true) }
                ?: variants.firstOrNull { it.quantizationTag.equals("Q8_0", ignoreCase = true) }
                ?: variants.first()
        }
    }
}
