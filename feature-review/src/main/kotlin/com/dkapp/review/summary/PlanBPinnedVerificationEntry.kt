package com.dkapp.review.summary

import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.summary.MeetingSummaryDocument
import com.dkapp.data.summary.SessionSummaryStore
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.HyMt3Engine
import java.io.File

/**
 * 独立于待测文件现算值的模型核准记录（用于 #6 / Plan B 指定模型真机验证）。
 * 严禁使用待测设备现算哈希或 `"self"` / `"runtime_target_hash"` / `"PENDING_USER_APPROVAL"` 充当核准来源。
 */
data class ApprovedModelIdentityRecord(
    val status: String,
    val slot: String,
    val quantTag: String,
    val approvedSha256: String,
    val approvalRecordId: String,
    val approvalSource: String,
    val approvedBy: String,
    val approvedUtc: String
) {
    fun validate(): String? {
        val cleanStatus = status.trim()
        if (cleanStatus != REQUIRED_STATUS_APPROVED) {
            return "Approved record status must be '$REQUIRED_STATUS_APPROVED', got '$cleanStatus'"
        }
        val cleanSlot = slot.trim()
        if (cleanSlot != PlanBPinnedVerificationEntry.EXPECTED_PINNED_SLOT) {
            return "Approved record slot must be '${PlanBPinnedVerificationEntry.EXPECTED_PINNED_SLOT}', got '$cleanSlot'"
        }
        val cleanQuant = quantTag.trim()
        if (cleanQuant != PlanBPinnedVerificationEntry.EXPECTED_PINNED_QUANT_TAG) {
            return "Approved record quantTag must be '${PlanBPinnedVerificationEntry.EXPECTED_PINNED_QUANT_TAG}', got '$cleanQuant'"
        }
        val cleanSha = approvedSha256.trim()
        if (!OfflineMeetingSummaryCoordinator.SHA256_HEX_REGEX.matches(cleanSha)) {
            return "Approved record approvedSha256 must be a valid 64-char hex string"
        }
        val cleanRecordId = approvalRecordId.trim()
        if (cleanRecordId.isEmpty() || isDisallowedPlaceholderOrSelf(cleanRecordId)) {
            return "Approved record approvalRecordId is missing or placeholder: '$cleanRecordId'"
        }
        val cleanSource = approvalSource.trim()
        if (cleanSource.isEmpty() || isDisallowedPlaceholderOrSelf(cleanSource)) {
            return "Approved record approvalSource must be an independent source, not '$cleanSource'"
        }
        val cleanBy = approvedBy.trim()
        if (cleanBy.isEmpty() || isDisallowedPlaceholderOrSelf(cleanBy)) {
            return "Approved record approvedBy is missing or placeholder: '$cleanBy'"
        }
        val cleanUtc = approvedUtc.trim()
        if (!isValidStrictUtcTimestamp(cleanUtc)) {
            return "Approved record approvedUtc must be a valid strict ISO-8601 UTC timestamp (Z or +00:00), got '$cleanUtc'"
        }
        return null
    }

    companion object {
        const val REQUIRED_STATUS_APPROVED = "APPROVED"
        private val ISO_UTC_REGEX = Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|\+00:00)$""")
        private val STRICT_ISO_UTC_FORMATTER = java.time.format.DateTimeFormatterBuilder()
            .appendPattern("uuuu-MM-dd'T'HH:mm:ss")
            .optionalStart()
            .appendFraction(java.time.temporal.ChronoField.NANO_OF_SECOND, 1, 9, true)
            .optionalEnd()
            .appendOffset("+HH:MM", "Z")
            .toFormatter(java.util.Locale.ROOT)
            .withResolverStyle(java.time.format.ResolverStyle.STRICT)
        private val AGENT_TOKEN_REGEX = Regex("""(?i)(?:^|[^a-z])agent(?:$|[^a-z])""")
        private val DISALLOWED_VALUES = setOf(
            "self",
            "self_approved",
            "self-approved",
            "self_attestation",
            "self-attestation",
            "runtime_target_hash",
            "runtime-target-hash",
            "target_hash",
            "device_computed",
            "computed_on_device",
            "auto",
            "automated",
            "agent",
            "ai",
            "ai_agent",
            "assistant",
            "bot",
            "pending",
            "pending_user_approval",
            "rejected",
            "tbd",
            "todo",
            "unknown",
            "unapproved",
            "draft",
            "none",
            "n/a",
            "na"
        )

        private fun isValidStrictUtcTimestamp(value: String): Boolean {
            if (!ISO_UTC_REGEX.matches(value)) return false
            return try {
                val parsed = java.time.OffsetDateTime.parse(value, STRICT_ISO_UTC_FORMATTER)
                parsed.offset == java.time.ZoneOffset.UTC
            } catch (_: java.time.format.DateTimeParseException) {
                false
            }
        }

        private fun isDisallowedPlaceholderOrSelf(value: String): Boolean {
            val normalized = value.trim().lowercase()
            if (normalized in DISALLOWED_VALUES) return true
            return normalized.contains("runtime_target_hash") ||
                normalized.contains("pending_user_approval") ||
                normalized.contains("self_approved") ||
                normalized.contains("self_attest") ||
                normalized.contains("device_computed") ||
                normalized.contains("computed_on_device") ||
                normalized.contains("rejected") ||
                AGENT_TOKEN_REGEX.containsMatchIn(normalized)
        }

        fun loadFromJson(rawJson: String): ApprovedModelIdentityRecord {
            val root = StrictSummaryJsonParser.parse(rawJson) as? Map<*, *>
                ?: throw IllegalArgumentException("ApprovedModelIdentityRecord JSON must be an object")
            fun req(key: String): String {
                val v = root[key]
                if (v !is String || v.isBlank()) {
                    throw IllegalArgumentException("ApprovedModelIdentityRecord missing or blank field: '$key'")
                }
                return v.trim()
            }
            val record = ApprovedModelIdentityRecord(
                status = req("status"),
                slot = req("slot"),
                quantTag = req("quantTag"),
                approvedSha256 = req("approvedSha256"),
                approvalRecordId = req("approvalRecordId"),
                approvalSource = req("approvalSource"),
                approvedBy = req("approvedBy"),
                approvedUtc = req("approvedUtc")
            )
            val err = record.validate()
            require(err == null) { err ?: "Invalid ApprovedModelIdentityRecord" }
            return record
        }

        fun loadFromFile(file: File): ApprovedModelIdentityRecord {
            require(file.isFile && file.canRead()) {
                "ApprovedModelIdentityRecord file not readable: ${file.absolutePath}"
            }
            return loadFromJson(file.readText(Charsets.UTF_8))
        }
    }
}

data class PlanBPinnedVerificationRequest(
    val sessionId: String,
    val expectedSlot: String = PlanBPinnedVerificationEntry.EXPECTED_PINNED_SLOT,
    val expectedQuantTag: String = "Q4_K_M",
    val approvedSha256: String,
    val exportDir: File? = null,
    val confirmAndExportIfPassed: Boolean = false,
    val config: SummaryGenerationConfig = SummaryGenerationConfig(),
    val generatedAtMs: Long = System.currentTimeMillis(),
    val exportPrefix: String = "dkapp_${sessionId}_planb",
    val approvedModelRecord: ApprovedModelIdentityRecord? = null
)

data class PlanBPinnedVerificationOutcome(
    val passed: Boolean,
    val result: OfflineSummaryResult,
    val failureCode: String? = null,
    val failureMessage: String? = null,
    val sourceSlot: String? = null,
    val fileName: String? = null,
    val quantTag: String? = null,
    val sha256: String? = null,
    val pendingDigest: String? = null,
    val confirmedDigest: String? = null,
    val tokenEstimateMethod: String? = null,
    val estimatedMaxChunkTokens: Int? = null,
    val truncationOccurred: Boolean? = null,
    val chunkCount: Int? = null,
    val generationMode: String? = null,
    val confirmed: Boolean = false,
    val diskReadBackMatched: Boolean = false,
    val exportedSummaryFile: File? = null,
    val exportedSummarySha256: String? = null,
    // Explicit lifecycle statuses (R51)
    val pendingStagedOk: Boolean = false,
    val confirmedOk: Boolean = false,
    val diskReadBackOk: Boolean = false,
    val exportOk: Boolean = false,
    val confirmAndExportRequested: Boolean = false,
    val verificationScope: String = PlanBPinnedVerificationEntry.SCOPE_STAGE_ONLY,
    val fullLifecyclePassed: Boolean = false,
    // Real tokenizer telemetry (null + UNAVAILABLE_FROM_BACKEND when backend does not report it)
    val actualInputTokens: Int? = null,
    val actualOutputTokens: Int? = null,
    val tokenCountStatus: String? = null,
    val perCallTelemetry: List<SummaryCallTelemetry> = emptyList(),
    val rawGeneratedOutputs: List<String> = emptyList(),
    val failureSite: SummaryFailureSite? = null
)

/**
 * 隔离的 Plan B 指定模型生产验证入口（仅供获批单次端侧/离线复核调用，日常 UI 不走此入口）：
 * - 调用协调器前即拦截缺失/非法 64 位 SHA-256、错误槽位与非法独立核准记录，绝不允许用待测文件现算值充当核准值；
 * - 严格回传实际加载模型身份（sourceSlot/fileName/quantTag/sha256）、待确认摘要哈希、真实 tokenizer 计数（不可用时如实标明）、原始输出与 failureSite；
 * - 明确区分 `STAGE_ONLY` 与 `FULL_CONFIRM_AND_EXPORT` 生命周期状态。
 */
object PlanBPinnedVerificationEntry {
    const val EXPECTED_PINNED_SLOT = "mt_refine_7b"
    const val EXPECTED_PINNED_QUANT_TAG = "Q4_K_M"
    const val SCOPE_STAGE_ONLY = "STAGE_ONLY"
    const val SCOPE_FULL_CONFIRM_AND_EXPORT = "FULL_CONFIRM_AND_EXPORT"

    /**
     * 供隔离仪表测试使用：串联真实 ModelRegistry、HyMt3Engine、EngineExclusiveArbiter 与 SessionSummaryStore，
     * 同时允许通过只读回调注入测试会话数据，避免污染日常 Room 数据库。
     */
    fun createCoordinator(
        registry: ModelRegistry,
        mtEngine: HyMt3Engine,
        engineArbiter: EngineExclusiveArbiter,
        summaryStore: SessionSummaryStore,
        loadSessionData: suspend (String) -> Triple<SessionEntity, List<UtteranceEntity>, List<SpeakerEntity>>?,
        releaseLiveEngines: suspend () -> Unit = {},
        threadsProvider: () -> Int = { 4 },
        nCtx: Int = 4096,
        maxTokens: Int = 1024
    ): OfflineMeetingSummaryCoordinator = OfflineMeetingSummaryCoordinator(
        mtEngine = mtEngine,
        engineArbiter = engineArbiter,
        summaryStore = summaryStore,
        releaseLiveEngines = releaseLiveEngines,
        loadSessionData = loadSessionData,
        discoverVariants = { registry.discoverAllRefine7bGgufVariants() },
        computeSha256 = { f -> registry.computeSha256(f) },
        threadsProvider = threadsProvider,
        nCtx = nCtx,
        maxTokens = maxTokens
    )

    suspend fun runPinnedVerification(
        coordinator: OfflineMeetingSummaryCoordinator,
        request: PlanBPinnedVerificationRequest
    ): PlanBPinnedVerificationOutcome {
        val verificationScope = if (request.confirmAndExportIfPassed) {
            SCOPE_FULL_CONFIRM_AND_EXPORT
        } else {
            SCOPE_STAGE_ONLY
        }
        val approvedSha = request.approvedSha256.trim()
        val expectedSlot = request.expectedSlot.trim()
        val expectedQuant = request.expectedQuantTag.trim()

        // Mandatory independent approval record check (loadCalls == 0 on failure)
        val record = request.approvedModelRecord
        if (record == null) {
            val fail = OfflineSummaryResult.Failed(
                code = "PINNED_APPROVAL_RECORD_MISSING",
                message = "必须提供独立且已核准的 ApprovedModelIdentityRecord（status=APPROVED），禁止跳过核准检查。"
            )
            return PlanBPinnedVerificationOutcome(
                passed = false,
                result = fail,
                failureCode = fail.code,
                failureMessage = fail.message,
                confirmAndExportRequested = request.confirmAndExportIfPassed,
                verificationScope = verificationScope,
                failureSite = SummaryFailureSite(
                    stage = "APPROVAL_RECORD_CHECK",
                    failureCode = fail.code,
                    failureMessage = fail.message
                )
            )
        }
        val validationError = record.validate()
        if (validationError != null) {
            val fail = OfflineSummaryResult.Failed(
                code = "PINNED_APPROVAL_RECORD_INVALID",
                message = validationError
            )
            return PlanBPinnedVerificationOutcome(
                passed = false,
                result = fail,
                failureCode = fail.code,
                failureMessage = fail.message,
                confirmAndExportRequested = request.confirmAndExportIfPassed,
                verificationScope = verificationScope,
                failureSite = SummaryFailureSite(
                    stage = "APPROVAL_RECORD_CHECK",
                    failureCode = fail.code,
                    failureMessage = fail.message
                )
            )
        }

        if (!OfflineMeetingSummaryCoordinator.SHA256_HEX_REGEX.matches(approvedSha)) {
            val fail = OfflineSummaryResult.Failed(
                code = "PINNED_APPROVED_SHA_MISSING_OR_INVALID",
                message = "必须提供独立核准的 64 位十六进制 SHA-256（拒绝缺失、空白或非 hex 输入）。"
            )
            return PlanBPinnedVerificationOutcome(
                passed = false,
                result = fail,
                failureCode = fail.code,
                failureMessage = fail.message,
                confirmAndExportRequested = request.confirmAndExportIfPassed,
                verificationScope = verificationScope,
                failureSite = SummaryFailureSite(
                    stage = "PRECHECK",
                    failureCode = fail.code,
                    failureMessage = fail.message
                )
            )
        }

        if (expectedSlot != EXPECTED_PINNED_SLOT) {
            val fail = OfflineSummaryResult.Failed(
                code = "PINNED_SLOT_MISMATCH",
                message = "指定模型验证入口仅接受槽位 $EXPECTED_PINNED_SLOT，收到 '$expectedSlot'。",
                expectedSha256 = approvedSha
            )
            return PlanBPinnedVerificationOutcome(
                passed = false,
                result = fail,
                failureCode = fail.code,
                failureMessage = fail.message,
                confirmAndExportRequested = request.confirmAndExportIfPassed,
                verificationScope = verificationScope,
                failureSite = SummaryFailureSite(
                    stage = "PRECHECK",
                    failureCode = fail.code,
                    failureMessage = fail.message
                )
            )
        }

        if (expectedQuant != EXPECTED_PINNED_QUANT_TAG) {
            val fail = OfflineSummaryResult.Failed(
                code = "PINNED_QUANT_MISMATCH",
                message = "指定模型验证入口仅接受量化标签 $EXPECTED_PINNED_QUANT_TAG，收到 '$expectedQuant'。",
                expectedSha256 = approvedSha
            )
            return PlanBPinnedVerificationOutcome(
                passed = false,
                result = fail,
                failureCode = fail.code,
                failureMessage = fail.message,
                confirmAndExportRequested = request.confirmAndExportIfPassed,
                verificationScope = verificationScope,
                failureSite = SummaryFailureSite(
                    stage = "PRECHECK",
                    failureCode = fail.code,
                    failureMessage = fail.message
                )
            )
        }

        if (record.slot.trim() != expectedSlot ||
            record.quantTag.trim() != expectedQuant ||
            !record.approvedSha256.trim().equals(approvedSha, ignoreCase = true)
        ) {
            val fail = OfflineSummaryResult.Failed(
                code = "PINNED_APPROVAL_RECORD_MISMATCH",
                message = "独立核准记录与请求参数不一致（slot/quantTag/approvedSha256）。",
                expectedSha256 = record.approvedSha256.trim(),
                actualSha256 = approvedSha
            )
            return PlanBPinnedVerificationOutcome(
                passed = false,
                result = fail,
                failureCode = fail.code,
                failureMessage = fail.message,
                confirmAndExportRequested = request.confirmAndExportIfPassed,
                verificationScope = verificationScope,
                failureSite = SummaryFailureSite(
                    stage = "APPROVAL_RECORD_CHECK",
                    failureCode = fail.code,
                    failureMessage = fail.message
                )
            )
        }

        val policy = StrictPinnedSummaryModelPolicy(
            expectedSlot = expectedSlot,
            expectedQuantTag = expectedQuant,
            expectedSha256 = approvedSha
        )

        val stageResult = coordinator.generateForPinnedModelVerification(
            sessionId = request.sessionId,
            policy = policy,
            config = request.config,
            generatedAtMs = request.generatedAtMs
        )

        return when (stageResult) {
            is OfflineSummaryResult.Failed -> {
                val tel = stageResult.telemetry
                PlanBPinnedVerificationOutcome(
                    passed = false,
                    result = stageResult,
                    failureCode = stageResult.code,
                    failureMessage = stageResult.message,
                    sourceSlot = stageResult.failureSite?.sourceSlot,
                    fileName = stageResult.failureSite?.fileName,
                    quantTag = stageResult.failureSite?.quantTag,
                    sha256 = stageResult.failureSite?.sha256,
                    tokenEstimateMethod = tel?.tokenEstimateMethod,
                    estimatedMaxChunkTokens = tel?.estimatedMaxChunkTokens,
                    truncationOccurred = tel?.truncationOccurred,
                    chunkCount = tel?.chunkCount,
                    confirmAndExportRequested = request.confirmAndExportIfPassed,
                    verificationScope = verificationScope,
                    actualInputTokens = tel?.actualInputTokens,
                    actualOutputTokens = tel?.actualOutputTokens,
                    tokenCountStatus = tel?.tokenCountStatus,
                    perCallTelemetry = tel?.perCallTelemetry.orEmpty(),
                    rawGeneratedOutputs = tel?.rawGeneratedOutputs.orEmpty(),
                    failureSite = stageResult.failureSite ?: SummaryFailureSite(
                        stage = "COORDINATOR",
                        failureCode = stageResult.code,
                        failureMessage = stageResult.message
                    )
                )
            }
            is OfflineSummaryResult.NeedsReview -> {
                val doc = stageResult.draft
                val tel = stageResult.telemetry
                PlanBPinnedVerificationOutcome(
                    passed = false,
                    result = stageResult,
                    failureCode = "NEEDS_REVIEW",
                    failureMessage = stageResult.reason,
                    sourceSlot = stageResult.model.sourceSlot,
                    fileName = stageResult.model.fileName,
                    quantTag = stageResult.model.quantTag,
                    sha256 = stageResult.model.sha256,
                    pendingDigest = stageResult.pendingDigest,
                    tokenEstimateMethod = doc.tokenEstimateMethod,
                    estimatedMaxChunkTokens = doc.estimatedMaxChunkTokens,
                    truncationOccurred = tel?.truncationOccurred ?: doc.truncationOccurred,
                    chunkCount = doc.chunkCount,
                    generationMode = doc.generationMode,
                    pendingStagedOk = true,
                    confirmAndExportRequested = request.confirmAndExportIfPassed,
                    verificationScope = verificationScope,
                    actualInputTokens = tel?.actualInputTokens,
                    actualOutputTokens = tel?.actualOutputTokens,
                    tokenCountStatus = tel?.tokenCountStatus ?: TOKEN_COUNT_STATUS_UNAVAILABLE,
                    perCallTelemetry = tel?.perCallTelemetry.orEmpty(),
                    rawGeneratedOutputs = tel?.rawGeneratedOutputs.orEmpty(),
                    failureSite = stageResult.failureSite
                )
            }
            is OfflineSummaryResult.Success -> {
                val doc = stageResult.document
                val tel = stageResult.telemetry
                PlanBPinnedVerificationOutcome(
                    passed = true,
                    result = stageResult,
                    sourceSlot = stageResult.model?.sourceSlot,
                    fileName = stageResult.model?.fileName,
                    quantTag = stageResult.model?.quantTag,
                    sha256 = stageResult.model?.sha256,
                    confirmedDigest = stageResult.confirmedDigest,
                    tokenEstimateMethod = doc.tokenEstimateMethod,
                    estimatedMaxChunkTokens = doc.estimatedMaxChunkTokens,
                    truncationOccurred = tel?.truncationOccurred ?: doc.truncationOccurred,
                    chunkCount = doc.chunkCount,
                    generationMode = doc.generationMode,
                    confirmed = true,
                    pendingStagedOk = true,
                    confirmedOk = true,
                    confirmAndExportRequested = request.confirmAndExportIfPassed,
                    verificationScope = verificationScope,
                    actualInputTokens = tel?.actualInputTokens,
                    actualOutputTokens = tel?.actualOutputTokens,
                    tokenCountStatus = tel?.tokenCountStatus ?: TOKEN_COUNT_STATUS_UNAVAILABLE,
                    perCallTelemetry = tel?.perCallTelemetry.orEmpty(),
                    rawGeneratedOutputs = tel?.rawGeneratedOutputs.orEmpty()
                )
            }
            is OfflineSummaryResult.PendingConfirmation -> {
                val draft: MeetingSummaryDocument = stageResult.draft
                val tel = stageResult.telemetry
                if (!request.confirmAndExportIfPassed) {
                    return PlanBPinnedVerificationOutcome(
                        passed = true,
                        result = stageResult,
                        sourceSlot = stageResult.model.sourceSlot,
                        fileName = stageResult.model.fileName,
                        quantTag = stageResult.model.quantTag,
                        sha256 = stageResult.model.sha256,
                        pendingDigest = stageResult.pendingDigest,
                        tokenEstimateMethod = draft.tokenEstimateMethod,
                        estimatedMaxChunkTokens = draft.estimatedMaxChunkTokens,
                        truncationOccurred = tel?.truncationOccurred ?: draft.truncationOccurred,
                        chunkCount = draft.chunkCount,
                        generationMode = draft.generationMode,
                        confirmed = false,
                        diskReadBackMatched = false,
                        pendingStagedOk = true,
                        confirmedOk = false,
                        diskReadBackOk = false,
                        exportOk = false,
                        confirmAndExportRequested = false,
                        verificationScope = SCOPE_STAGE_ONLY,
                        fullLifecyclePassed = false,
                        actualInputTokens = tel?.actualInputTokens,
                        actualOutputTokens = tel?.actualOutputTokens,
                        tokenCountStatus = tel?.tokenCountStatus ?: TOKEN_COUNT_STATUS_UNAVAILABLE,
                        perCallTelemetry = tel?.perCallTelemetry.orEmpty(),
                        rawGeneratedOutputs = tel?.rawGeneratedOutputs.orEmpty()
                    )
                }

                val confirmRes = coordinator.confirmPendingSummary(
                    sessionId = request.sessionId,
                    expectedPendingDigest = stageResult.pendingDigest,
                    expectedExistingDigest = stageResult.existingConfirmedDigest
                )
                if (confirmRes !is OfflineSummaryResult.Success) {
                    val fail = confirmRes as? OfflineSummaryResult.Failed
                        ?: OfflineSummaryResult.Failed("CONFIRM_FAILED", "确认晋升未返回 Success")
                    return PlanBPinnedVerificationOutcome(
                        passed = false,
                        result = confirmRes,
                        failureCode = fail.code,
                        failureMessage = fail.message,
                        sourceSlot = stageResult.model.sourceSlot,
                        fileName = stageResult.model.fileName,
                        quantTag = stageResult.model.quantTag,
                        sha256 = stageResult.model.sha256,
                        pendingDigest = stageResult.pendingDigest,
                        tokenEstimateMethod = draft.tokenEstimateMethod,
                        estimatedMaxChunkTokens = draft.estimatedMaxChunkTokens,
                        truncationOccurred = tel?.truncationOccurred ?: draft.truncationOccurred,
                        chunkCount = draft.chunkCount,
                        generationMode = draft.generationMode,
                        pendingStagedOk = true,
                        confirmedOk = false,
                        diskReadBackOk = false,
                        exportOk = false,
                        confirmAndExportRequested = true,
                        verificationScope = SCOPE_FULL_CONFIRM_AND_EXPORT,
                        fullLifecyclePassed = false,
                        actualInputTokens = tel?.actualInputTokens,
                        actualOutputTokens = tel?.actualOutputTokens,
                        tokenCountStatus = tel?.tokenCountStatus ?: TOKEN_COUNT_STATUS_UNAVAILABLE,
                        perCallTelemetry = tel?.perCallTelemetry.orEmpty(),
                        rawGeneratedOutputs = tel?.rawGeneratedOutputs.orEmpty(),
                        failureSite = SummaryFailureSite(
                            stage = "CONFIRM_PROMOTE",
                            failureCode = fail.code,
                            failureMessage = fail.message,
                            rawGeneratedOutputs = tel?.rawGeneratedOutputs.orEmpty(),
                            sourceSlot = stageResult.model.sourceSlot,
                            fileName = stageResult.model.fileName,
                            quantTag = stageResult.model.quantTag,
                            sha256 = stageResult.model.sha256
                        )
                    )
                }

                val reloaded = coordinator.loadSummary(request.sessionId)
                val readBackOk = reloaded != null &&
                    OfflineMeetingSummaryCoordinator.matchesDocumentContent(confirmRes.document, reloaded)
                if (!readBackOk) {
                    return PlanBPinnedVerificationOutcome(
                        passed = false,
                        result = confirmRes,
                        failureCode = "CONFIRMED_DISK_READBACK_MISMATCH",
                        failureMessage = "已确认摘要落盘后磁盘回读内容不一致。",
                        sourceSlot = stageResult.model.sourceSlot,
                        fileName = stageResult.model.fileName,
                        quantTag = stageResult.model.quantTag,
                        sha256 = stageResult.model.sha256,
                        pendingDigest = stageResult.pendingDigest,
                        confirmedDigest = confirmRes.confirmedDigest,
                        tokenEstimateMethod = draft.tokenEstimateMethod,
                        estimatedMaxChunkTokens = draft.estimatedMaxChunkTokens,
                        truncationOccurred = tel?.truncationOccurred ?: draft.truncationOccurred,
                        chunkCount = draft.chunkCount,
                        generationMode = draft.generationMode,
                        confirmed = true,
                        diskReadBackMatched = false,
                        pendingStagedOk = true,
                        confirmedOk = true,
                        diskReadBackOk = false,
                        exportOk = false,
                        confirmAndExportRequested = true,
                        verificationScope = SCOPE_FULL_CONFIRM_AND_EXPORT,
                        fullLifecyclePassed = false,
                        actualInputTokens = tel?.actualInputTokens,
                        actualOutputTokens = tel?.actualOutputTokens,
                        tokenCountStatus = tel?.tokenCountStatus ?: TOKEN_COUNT_STATUS_UNAVAILABLE,
                        perCallTelemetry = tel?.perCallTelemetry.orEmpty(),
                        rawGeneratedOutputs = tel?.rawGeneratedOutputs.orEmpty(),
                        failureSite = SummaryFailureSite(
                            stage = "DISK_READBACK",
                            failureCode = "CONFIRMED_DISK_READBACK_MISMATCH",
                            failureMessage = "已确认摘要落盘后磁盘回读内容不一致。",
                            rawGeneratedOutputs = tel?.rawGeneratedOutputs.orEmpty(),
                            sourceSlot = stageResult.model.sourceSlot,
                            fileName = stageResult.model.fileName,
                            quantTag = stageResult.model.quantTag,
                            sha256 = stageResult.model.sha256
                        )
                    )
                }

                val exportDir = request.exportDir
                var exportedFile: File? = null
                var exportedSha: String? = null
                var exportOk = false
                if (exportDir != null) {
                    val mdFile = coordinator.exportSummaryMarkdown(
                        sessionId = request.sessionId,
                        exportDir = exportDir,
                        prefix = request.exportPrefix
                    )
                    if (!mdFile.isFile || !mdFile.canRead() || mdFile.length() <= 0L) {
                        return PlanBPinnedVerificationOutcome(
                            passed = false,
                            result = confirmRes,
                            failureCode = "EXPORT_SUMMARY_MD_INVALID",
                            failureMessage = "导出的 summary.md 不可读或为空: ${mdFile.absolutePath}",
                            sourceSlot = stageResult.model.sourceSlot,
                            fileName = stageResult.model.fileName,
                            quantTag = stageResult.model.quantTag,
                            sha256 = stageResult.model.sha256,
                            pendingDigest = stageResult.pendingDigest,
                            confirmedDigest = confirmRes.confirmedDigest,
                            tokenEstimateMethod = draft.tokenEstimateMethod,
                            estimatedMaxChunkTokens = draft.estimatedMaxChunkTokens,
                            truncationOccurred = tel?.truncationOccurred ?: draft.truncationOccurred,
                            chunkCount = draft.chunkCount,
                            generationMode = draft.generationMode,
                            confirmed = true,
                            diskReadBackMatched = true,
                            pendingStagedOk = true,
                            confirmedOk = true,
                            diskReadBackOk = true,
                            exportOk = false,
                            confirmAndExportRequested = true,
                            verificationScope = SCOPE_FULL_CONFIRM_AND_EXPORT,
                            fullLifecyclePassed = false,
                            actualInputTokens = tel?.actualInputTokens,
                            actualOutputTokens = tel?.actualOutputTokens,
                            tokenCountStatus = tel?.tokenCountStatus ?: TOKEN_COUNT_STATUS_UNAVAILABLE,
                            perCallTelemetry = tel?.perCallTelemetry.orEmpty(),
                            rawGeneratedOutputs = tel?.rawGeneratedOutputs.orEmpty(),
                            failureSite = SummaryFailureSite(
                                stage = "EXPORT_SUMMARY_MD",
                                failureCode = "EXPORT_SUMMARY_MD_INVALID",
                                failureMessage = "导出的 summary.md 不可读或为空: ${mdFile.absolutePath}",
                                rawGeneratedOutputs = tel?.rawGeneratedOutputs.orEmpty(),
                                sourceSlot = stageResult.model.sourceSlot,
                                fileName = stageResult.model.fileName,
                                quantTag = stageResult.model.quantTag,
                                sha256 = stageResult.model.sha256
                            )
                        )
                    }
                    exportedFile = mdFile
                    exportedSha = SessionSummaryStore.sha256Hex(mdFile.readBytes())
                    exportOk = true
                }

                val fullPassed = exportDir == null || exportOk
                PlanBPinnedVerificationOutcome(
                    passed = fullPassed,
                    result = confirmRes,
                    sourceSlot = stageResult.model.sourceSlot,
                    fileName = stageResult.model.fileName,
                    quantTag = stageResult.model.quantTag,
                    sha256 = stageResult.model.sha256,
                    pendingDigest = stageResult.pendingDigest,
                    confirmedDigest = confirmRes.confirmedDigest,
                    tokenEstimateMethod = draft.tokenEstimateMethod,
                    estimatedMaxChunkTokens = draft.estimatedMaxChunkTokens,
                    truncationOccurred = tel?.truncationOccurred ?: draft.truncationOccurred,
                    chunkCount = draft.chunkCount,
                    generationMode = draft.generationMode,
                    confirmed = true,
                    diskReadBackMatched = true,
                    exportedSummaryFile = exportedFile,
                    exportedSummarySha256 = exportedSha,
                    pendingStagedOk = true,
                    confirmedOk = true,
                    diskReadBackOk = true,
                    exportOk = exportOk,
                    confirmAndExportRequested = true,
                    verificationScope = SCOPE_FULL_CONFIRM_AND_EXPORT,
                    fullLifecyclePassed = fullPassed,
                    actualInputTokens = tel?.actualInputTokens,
                    actualOutputTokens = tel?.actualOutputTokens,
                    tokenCountStatus = tel?.tokenCountStatus ?: TOKEN_COUNT_STATUS_UNAVAILABLE,
                    perCallTelemetry = tel?.perCallTelemetry.orEmpty(),
                    rawGeneratedOutputs = tel?.rawGeneratedOutputs.orEmpty()
                )
            }
        }
    }
}
