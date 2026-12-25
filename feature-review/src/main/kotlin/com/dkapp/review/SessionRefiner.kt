package com.dkapp.review

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.device.DeviceProfile
import com.dkapp.data.device.SystemMemoryProbe
import com.dkapp.data.model.GgufVariant
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.prefs.AppPreferences
import com.dkapp.data.repo.SessionRepository
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.EngineLease
import com.dkapp.mt.EngineOwner
import com.dkapp.mt.HyMt3Engine
import com.dkapp.mt.HyMt3PromptBuilder
import com.dkapp.mt.MtGlossaryPair
import com.dkapp.mt.ClockReviewRequired
import com.dkapp.mt.NumberReviewRequired
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.TranslationReviewRequired
import com.dkapp.mt.WeekReviewRequired
import com.dkapp.mt.TrilingualLanguageRouter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

data class LoadedRefineModelReceipt(
    val file: File,
    val fileName: String,
    val quantTag: String,
    val sizeBytes: Long,
    val sha256: String,
    val fellBackFromQuant: String? = null
)

/**
 * Hy-MT3-7B 会后上下文精校纯逻辑辅助器：构建前2句+后1句滑动背景窗与术语表快照解析。
 */
object RefinementContextBuilder {

    fun buildBackgroundWindow(
        utterances: List<UtteranceEntity>,
        targetIndex: Int,
        speakerNames: Map<String, String>,
        maxChars: Int = 450,
        requiredSourceLang: SpokenLanguage? = null,
        requiredTargetLang: SpokenLanguage? = null,
        requireKnownLanguage: Boolean = false
    ): String {
        if (targetIndex !in utterances.indices || maxChars <= 0) return ""
        val target = utterances[targetIndex]
        val targetSrc = requiredSourceLang ?: SpokenLanguage.fromCodeOrNull(target.sourceLang)
        val targetDst = requiredTargetLang ?: SpokenLanguage.fromCodeOrNull(target.targetLang)
        if (requireKnownLanguage && targetSrc == null) return ""

        val lines = mutableListOf<String>()
        val fromIdx = (targetIndex - 2).coerceAtLeast(0)
        val toIdx = (targetIndex + 1).coerceAtMost(utterances.lastIndex)
        for (i in fromIdx..toIdx) {
            if (i == targetIndex) continue
            val u = utterances[i]
            val src = u.danishCorrected.trim()
            if (src.isEmpty()) continue
            val neighborSrc = SpokenLanguage.fromCodeOrNull(u.sourceLang)
            val neighborDst = SpokenLanguage.fromCodeOrNull(u.targetLang)
            val srcMatches = if (targetSrc == null) {
                !requireKnownLanguage && neighborSrc == null
            } else {
                neighborSrc == targetSrc
            }
            val dstMatches = if (targetDst == null) {
                neighborDst == null
            } else {
                neighborDst == targetDst
            }
            if (!srcMatches || !dstMatches) continue
            val role = if (i < targetIndex) "前文" else "下文"
            val spk = speakerNames[u.speakerClusterId]?.takeIf { it.isNotBlank() } ?: "说话人${u.speakerClusterId}"
            lines += "[$role·$spk] $src"
        }
        val joined = lines.joinToString("\n")
        return if (joined.length <= maxChars) joined else joined.take(maxChars).trimEnd() + "..."
    }

    /**
     * 会话词表快照仅含丹中词条（"da" -> "zh"），只在 DA -> ZH 方向注入，
     * 避免跨语向误导其他五方向或未知语向片段（C08）。
     */
    fun selectGlossaryForDirection(
        glossary: List<MtGlossaryPair>,
        sourceLang: SpokenLanguage?,
        targetLang: SpokenLanguage
    ): List<MtGlossaryPair> {
        return if (sourceLang == SpokenLanguage.DA && targetLang == SpokenLanguage.ZH) {
            glossary
        } else {
            emptyList()
        }
    }

    fun parseGlossarySnapshot(json: String?): List<MtGlossaryPair> {
        val trimmed = json?.trim() ?: return emptyList()
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return emptyList()
        val objRegex = Regex("""\{([^{}]*)\}""")
        val daRegex = Regex(""""da"\s*:\s*"((?:[^"\\]|\\.)*)"""")
        val zhRegex = Regex(""""zh"\s*:\s*"((?:[^"\\]|\\.)*)"""")
        fun unescapeJson(s: String): String =
            s.replace("\\\"", "\"").replace("\\\\", "\\").trim()
        return buildList {
            for (m in objRegex.findAll(trimmed)) {
                val body = m.groupValues[1]
                val da = daRegex.find(body)?.groupValues?.get(1)?.let(::unescapeJson).orEmpty()
                val zh = zhRegex.find(body)?.groupValues?.get(1)?.let(::unescapeJson).orEmpty()
                if (da.isNotEmpty() && zh.isNotEmpty()) {
                    add(MtGlossaryPair(da, zh))
                }
            }
        }
    }

    /**
     * 按片段自身语向预处理 7B 精校源句副本（D04）：
     * 仅明确为丹麦语（DA）且目标为中文/英语时执行唯一一次统一预处理（时钟、二十进制与百位）；
     * 背景窗口、术语表及 UI 原文均保持原样。
     */
    fun prepareSourceForRefinement(
        sourceText: String,
        sourceLang: SpokenLanguage?,
        targetLang: SpokenLanguage
    ): String {
        return if (sourceLang == SpokenLanguage.DA &&
            (targetLang == SpokenLanguage.ZH || targetLang == SpokenLanguage.EN)
        ) {
            HyMt3Engine.prepareMtSource(sourceText, targetLang.mtTargetName, sourceLang)
        } else {
            sourceText
        }
    }
}

enum class RefinementSegmentOutcome {
    WRITTEN,
    SKIPPED_EMPTY_SOURCE,
    SKIPPED_SAME_LANG,
    FAILED_EMPTY_OUTPUT,
    NEEDS_WEEK_REVIEW,
    NEEDS_CLOCK_REVIEW,
    NEEDS_NUMBER_REVIEW
}

/**
 * 7B 精校逐句结果统计（C09）：严格区分处理、写入、跳过、失败与待核（区分周次、钟点与数字/金额），
 * 避免空输出或同语跳过虚增完成数并将零写入会话标为已精校。
 */
data class RefinementTally(
    val processedCount: Int = 0,
    val writtenCount: Int = 0,
    val skippedCount: Int = 0,
    val failedCount: Int = 0,
    val reviewCount: Int = 0,
    val clockReviewCount: Int = 0,
    val numberReviewCount: Int = 0,
    val loadedModelFile: String? = null,
    val loadedModelQuant: String? = null,
    val loadedModelSha256: String? = null
) {
    fun record(outcome: RefinementSegmentOutcome): RefinementTally = when (outcome) {
        RefinementSegmentOutcome.WRITTEN -> copy(
            processedCount = processedCount + 1,
            writtenCount = writtenCount + 1
        )
        RefinementSegmentOutcome.SKIPPED_EMPTY_SOURCE,
        RefinementSegmentOutcome.SKIPPED_SAME_LANG -> copy(
            processedCount = processedCount + 1,
            skippedCount = skippedCount + 1
        )
        RefinementSegmentOutcome.FAILED_EMPTY_OUTPUT -> copy(
            processedCount = processedCount + 1,
            failedCount = failedCount + 1
        )
        RefinementSegmentOutcome.NEEDS_WEEK_REVIEW -> copy(
            processedCount = processedCount + 1,
            reviewCount = reviewCount + 1
        )
        RefinementSegmentOutcome.NEEDS_CLOCK_REVIEW -> copy(
            processedCount = processedCount + 1,
            reviewCount = reviewCount + 1,
            clockReviewCount = clockReviewCount + 1
        )
        RefinementSegmentOutcome.NEEDS_NUMBER_REVIEW -> copy(
            processedCount = processedCount + 1,
            reviewCount = reviewCount + 1,
            numberReviewCount = numberReviewCount + 1
        )
    }

    fun canMarkSessionRefined(
        totalCount: Int,
        isFullSession: Boolean,
        abortedForThermal: Boolean,
        isActive: Boolean
    ): Boolean = isFullSession &&
        !abortedForThermal &&
        isActive &&
        totalCount > 0 &&
        processedCount == totalCount &&
        writtenCount > 0 &&
        failedCount == 0 &&
        reviewCount == 0

    private fun formatReviewSuffix(): String {
        val weekReviewCount = (reviewCount - clockReviewCount - numberReviewCount).coerceAtLeast(0)
        return buildString {
            if (weekReviewCount > 0) append("，周次待核 $weekReviewCount")
            if (clockReviewCount > 0) append("，钟点待核 $clockReviewCount")
            if (numberReviewCount > 0) append("，数字待核 $numberReviewCount")
        }
    }

    fun formatBreakdown(): String =
        "处理 $processedCount，写入 $writtenCount，跳过 $skippedCount，失败 $failedCount${formatReviewSuffix()}"

    fun buildTerminalStatus(
        totalCount: Int,
        isFullSession: Boolean,
        abortedForThermal: Boolean,
        tempC: Float?
    ): Pair<String, String?> {
        val unrefinedSuffix = if (isFullSession) "，未标记整场已精校" else ""
        val reviewSuffix = formatReviewSuffix()
        val hasReview = reviewCount > 0
        return when {
            abortedForThermal -> {
                val tempLabel = tempC?.let { "%.1f°C".format(it) } ?: "SEVERE"
                "检测到设备高温 ($tempLabel)，已暂停精校（处理 $processedCount/$totalCount，写入 $writtenCount，跳过 $skippedCount，失败 $failedCount$reviewSuffix）" to null
            }
            writtenCount == 0 && failedCount > 0 -> {
                val msg = "7B 精校未写入任何译文（${formatBreakdown()}）$unrefinedSuffix"
                msg to msg
            }
            writtenCount == 0 -> {
                val tail = if (hasReview) "，已保留原文和原译$unrefinedSuffix" else unrefinedSuffix
                "7B 精校未写入任何译文（${formatBreakdown()}）$tail" to null
            }
            processedCount < totalCount -> {
                "7B 精校未完成（处理 $processedCount/$totalCount，写入 $writtenCount，跳过 $skippedCount，失败 $failedCount$reviewSuffix）$unrefinedSuffix" to null
            }
            failedCount > 0 || hasReview -> {
                "7B 精校部分完成（${formatBreakdown()}），已保留未写入句原文和原译$unrefinedSuffix" to null
            }
            isFullSession -> {
                "Hy-MT3-7B 离线精校完成（${formatBreakdown()}，已释放内存）" to null
            }
            else -> {
                "Hy-MT3-7B 单句精校完成（${formatBreakdown()}，已释放内存）" to null
            }
        }
    }
}

data class Refine7bItemAccounting(
    val refinedTranslation: String,
    val isRefined: Boolean,
    val itemStatus: String,
    val incompleteReason: String?
)

data class Refine7bReceiptSummary(
    val status: String,
    val totalItems: Int,
    val refinedCount: Int,
    val writtenCount: Int,
    val reviewCount: Int,
    val skippedCount: Int,
    val failedCount: Int
)

/**
 * Pure accounting helper for 7B refinement receipts.
 * Never backfills initial translation into refinedTranslation when refinement did not produce output.
 */
object Refine7bReceiptAccounting {
    fun evaluateItem(
        refinedTranslationRaw: String?,
        sourceText: String,
        sourceLang: String?,
        targetLang: String?,
        hadReviewOnly: Boolean = false
    ): Refine7bItemAccounting {
        val refined = refinedTranslationRaw?.trim() ?: ""
        if (refined.isNotEmpty()) {
            return Refine7bItemAccounting(
                refinedTranslation = refined,
                isRefined = true,
                itemStatus = "REFINED",
                incompleteReason = null
            )
        }
        val cleanSource = sourceText.trim()
        if (cleanSource.isEmpty()) {
            return Refine7bItemAccounting(
                refinedTranslation = "",
                isRefined = false,
                itemStatus = "SKIPPED",
                incompleteReason = "EMPTY_SOURCE"
            )
        }
        if (!sourceLang.isNullOrBlank() && sourceLang.equals(targetLang, ignoreCase = true)) {
            return Refine7bItemAccounting(
                refinedTranslation = "",
                isRefined = false,
                itemStatus = "SKIPPED",
                incompleteReason = "SAME_LANGUAGE"
            )
        }
        if (hadReviewOnly) {
            return Refine7bItemAccounting(
                refinedTranslation = "",
                isRefined = false,
                itemStatus = "REVIEW_REQUIRED",
                incompleteReason = "REVIEW_REQUIRED"
            )
        }
        return Refine7bItemAccounting(
            refinedTranslation = "",
            isRefined = false,
            itemStatus = "FAILED",
            incompleteReason = "NOT_REFINED"
        )
    }

    fun computeSummary(
        totalItems: Int,
        refinedCount: Int,
        writtenCount: Int,
        reviewCount: Int,
        skippedCount: Int,
        failedCount: Int
    ): Refine7bReceiptSummary {
        val status = when {
            writtenCount == 0 -> "FAIL"
            totalItems > 0 && writtenCount == totalItems && refinedCount == totalItems && failedCount == 0 -> "PASS"
            else -> "INCOMPLETE"
        }
        return Refine7bReceiptSummary(
            status = status,
            totalItems = totalItems,
            refinedCount = refinedCount,
            writtenCount = writtenCount,
            reviewCount = reviewCount,
            skippedCount = skippedCount,
            failedCount = failedCount
        )
    }
}

data class RefinementProgress(
    val isRunning: Boolean = false,
    val currentIndex: Int = 0,
    val totalCount: Int = 0,
    val lastTokensPerSec: Double = 0.0,
    val batteryTempC: Float? = null,
    val statusMessage: String = "",
    val errorMessage: String? = null,
    val processedCount: Int = 0,
    val writtenCount: Int = 0,
    val skippedCount: Int = 0,
    val failedCount: Int = 0,
    val reviewCount: Int = 0,
    val clockReviewCount: Int = 0,
    val numberReviewCount: Int = 0,
    val loadedModelFile: String? = null,
    val loadedModelQuant: String? = null,
    val loadedModelSha256: String? = null
)

/**
 * 会后 / 日常对话后 Hy-MT3-7B 离线精校执行器：
 * - 执行前强制释放一切在线驻留模型（ASR / CAM++ / 1.8B MT / TTS），为 7B 让出完整物理内存；
 * - 逐句带前2后1滑动窗口与术语表执行官方【背景信息】指令精校，每完成一句即写入 Room WAL；
 * - `finally` 块无条件释放 7B 句柄并执行 Scudo `M_PURGE` 物理内存归还。
 */
class OfflineSessionRefiner(
    private val context: Context,
    private val repository: SessionRepository,
    private val registry: ModelRegistry,
    private val preferences: AppPreferences,
    private val mtEngine: HyMt3Engine,
    private val releaseLiveEngines: suspend () -> Unit,
    private val deviceProfile: DeviceProfile? = null,
    private val onRefinementCompleted: (String) -> Unit = {},
    private val engineArbiter: EngineExclusiveArbiter? = null
) {
    private val appContext = context.applicationContext

    suspend fun refineSession(
        sessionId: String,
        targetUtteranceId: String? = null,
        strictEvalQuant: String? = null,
        strictEvalExpectedSha256: String? = null,
        onModelLoaded: ((LoadedRefineModelReceipt) -> Unit)? = null,
        onProgress: (RefinementProgress) -> Unit
    ) = withContext(Dispatchers.Default) {
        val strictMode = !strictEvalQuant.isNullOrBlank()
        val allVariants = registry.discoverAllRefine7bGgufVariants()
        val selection = resolveModelForRefinement(
            variants = allVariants,
            preferredQuantPref = preferences.current().preferredRefine7bQuant,
            deviceDefaultQuant = deviceProfile?.defaultRefine7bQuant,
            strictEvalQuant = strictEvalQuant,
            strictEvalExpectedSha256 = strictEvalExpectedSha256
        )
        var gguf = when (selection) {
            is ModelSelectionOutcome.Selected -> selection.variant
            is ModelSelectionOutcome.Failed -> {
                onProgress(
                    RefinementProgress(
                        isRunning = false,
                        errorMessage = selection.message
                    )
                )
                return@withContext
            }
        }
        var fellBackFromQuant: String? = null
        var loadedReceipt: LoadedRefineModelReceipt? = null

        val session = repository.getSession(sessionId)
        if (session == null) {
            onProgress(RefinementProgress(isRunning = false, errorMessage = "未找到对应会话记录"))
            return@withContext
        }

        val allUtterances = repository.listUtterances(sessionId)
            .sortedWith(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs }.thenBy { it.id })
        if (allUtterances.isEmpty()) {
            onProgress(RefinementProgress(isRunning = false, statusMessage = "当前会话暂无可精校语句"))
            return@withContext
        }

        val targetIndices = if (targetUtteranceId != null) {
            val idx = allUtterances.indexOfFirst { it.id == targetUtteranceId }
            if (idx < 0) emptyList() else listOf(idx)
        } else {
            allUtterances.indices.toList()
        }
        if (targetIndices.isEmpty()) {
            onProgress(RefinementProgress(isRunning = false, errorMessage = "未定位到目标语句"))
            return@withContext
        }

        val speakerNames = repository.listSpeakers(sessionId).associate { it.clusterId to it.displayName }
        val srcLang = SpokenLanguage.fromCode(session.sourceLang, SpokenLanguage.DA)
        val rawDstLang = SpokenLanguage.fromCode(session.targetLang, SpokenLanguage.ZH)
        val (_, dstLang) = TrilingualLanguageRouter.normalizePair(srcLang, rawDstLang)
        val glossary = RefinementContextBuilder.parseGlossarySnapshot(session.glossarySnapshotJson)

        var abortedForThermal = false
        var tally = RefinementTally()
        var shouldNotifyCompleted = false
        var lease: EngineLease? = null

        if (engineArbiter != null) {
            lease = engineArbiter.tryAcquire(EngineOwner.REFINE_7B)
            if (lease == null) {
                onProgress(
                    RefinementProgress(
                        isRunning = false,
                        errorMessage = "当前有实时录音、后台补识别、压测或其他独占任务运行中，请先停止后再执行 7B 会后精校"
                    )
                )
                return@withContext
            }
        }

        try {
            onProgress(
                RefinementProgress(
                    isRunning = true,
                    currentIndex = 0,
                    totalCount = targetIndices.size,
                    statusMessage = "正在释放常驻引擎并为 Hy-MT3-7B 腾出物理内存..."
                )
            )
            releaseLiveEngines()
            mtEngine.release()
            System.gc()
            mtEngine.trimNativeMemory()
            delay(250)

            // 主动物理内存水线门控：7B 独占前检查 MemAvailable，防止强行加载撞入 Swap/LMKD
            val headroomBytes = deviceProfile?.refine7bHeadroomBufferBytes ?: 1_500_000_000L
            val availBytes = SystemMemoryProbe.readAvailablePhysicalBytes(appContext)
            when (val memOutcome = evaluateMemoryGateForRefinement(
                selected = gguf,
                allVariants = allVariants,
                availableBytes = availBytes,
                headroomBytes = headroomBytes,
                strictEvalMode = strictMode
            )) {
                is MemoryGateOutcome.Proceed -> {
                    gguf = memOutcome.variant
                    fellBackFromQuant = memOutcome.fellBackFromQuant
                }
                is MemoryGateOutcome.Failed -> {
                    onProgress(
                        RefinementProgress(
                            isRunning = false,
                            errorMessage = memOutcome.message
                        )
                    )
                    return@withContext
                }
            }

            val actualSha256 = registry.computeSha256(gguf.file)
            if (strictMode && !strictEvalExpectedSha256.isNullOrBlank() &&
                !actualSha256.equals(strictEvalExpectedSha256.trim(), ignoreCase = true)
            ) {
                onProgress(
                    RefinementProgress(
                        isRunning = false,
                        errorMessage = "STRICT_EVAL_SHA256_MISMATCH: ${gguf.file.name} actual=$actualSha256 expected=${strictEvalExpectedSha256.trim()}"
                    )
                )
                return@withContext
            }

            val (initTempC, _) = sampleThermal()
            val threads = resolveRefineThreads(preferences.current().idleMtThreads, deviceProfile)
            onProgress(
                RefinementProgress(
                    isRunning = true,
                    currentIndex = 0,
                    totalCount = targetIndices.size,
                    batteryTempC = initTempC,
                    statusMessage = "正在加载 ${gguf.file.name} (${ModelRegistry.formatBytes(gguf.sizeBytes)}, ${threads}核)..."
                )
            )
            mtEngine.load(gguf.file, nCtx = 2048, nThreads = threads)
            val receipt = LoadedRefineModelReceipt(
                file = gguf.file,
                fileName = gguf.file.name,
                quantTag = gguf.quantizationTag,
                sizeBytes = gguf.sizeBytes,
                sha256 = actualSha256,
                fellBackFromQuant = fellBackFromQuant
            )
            loadedReceipt = receipt
            onModelLoaded?.invoke(receipt)

            for ((pos, uttIdx) in targetIndices.withIndex()) {
                if (!coroutineContext.isActive) break

                val (tempC, isSevereThermal) = sampleThermal()
                if (isSevereThermal) {
                    abortedForThermal = true
                    val (thermalStatus, thermalError) = tally.buildTerminalStatus(
                        totalCount = targetIndices.size,
                        isFullSession = targetUtteranceId == null,
                        abortedForThermal = true,
                        tempC = tempC
                    )
                    onProgress(
                        RefinementProgress(
                            isRunning = false,
                            currentIndex = pos,
                            totalCount = targetIndices.size,
                            batteryTempC = tempC,
                            statusMessage = thermalStatus,
                            errorMessage = thermalError,
                            processedCount = tally.processedCount,
                            writtenCount = tally.writtenCount,
                            skippedCount = tally.skippedCount,
                            failedCount = tally.failedCount,
                            reviewCount = tally.reviewCount,
                            clockReviewCount = tally.clockReviewCount,
                            numberReviewCount = tally.numberReviewCount,
                            loadedModelFile = loadedReceipt?.fileName,
                            loadedModelQuant = loadedReceipt?.quantTag,
                            loadedModelSha256 = loadedReceipt?.sha256
                        )
                    )
                    break
                }

                val u = allUtterances[uttIdx]
                val cleanText = u.danishCorrected.trim()
                val segSrc = SpokenLanguage.fromCodeOrNull(u.sourceLang)
                val segDst = SpokenLanguage.fromCodeOrNull(u.targetLang) ?: dstLang
                val shouldSkipSameLang: Boolean
                val effectiveTarget: SpokenLanguage
                if (segSrc != null) {
                    val route = TrilingualLanguageRouter.resolveTranslationDecision(cleanText, segSrc, segDst)
                    shouldSkipSameLang = route.shouldSkipSameLang
                    effectiveTarget = route.effectiveTarget
                } else {
                    // D04：历史旧记录缺少可靠语向时保留未知状态，不猜测为丹麦语
                    shouldSkipSameLang = false
                    effectiveTarget = segDst
                }
                if (cleanText.isNotEmpty() && !shouldSkipSameLang) {
                    val effectiveGlossary = RefinementContextBuilder.selectGlossaryForDirection(
                        glossary = glossary,
                        sourceLang = segSrc,
                        targetLang = effectiveTarget
                    )
                    val res = try {
                        val preparedSource = RefinementContextBuilder.prepareSourceForRefinement(
                            sourceText = cleanText,
                            sourceLang = segSrc,
                            targetLang = effectiveTarget
                        )
                        val bgWindow = RefinementContextBuilder.buildBackgroundWindow(
                            utterances = allUtterances,
                            targetIndex = uttIdx,
                            speakerNames = speakerNames,
                            maxChars = 450,
                            requiredSourceLang = segSrc,
                            requiredTargetLang = effectiveTarget,
                            requireKnownLanguage = true
                        )
                        val prompt = HyMt3PromptBuilder.buildContextRefinementPrompt(
                            sourceText = preparedSource,
                            backgroundContext = bgWindow,
                            targetLang = effectiveTarget.mtTargetName,
                            glossary = effectiveGlossary
                        )
                        val candidate = mtEngine.translateWithRawPrompt(
                            fullPrompt = prompt,
                            maxTokens = 320,
                            priorityHigh = true
                        )
                        HyMt3Engine.verifyRefinedWeek(cleanText, effectiveTarget.mtTargetName, segSrc, candidate.translatedText, effectiveGlossary)
                        candidate
                    } catch (e: TranslationReviewRequired) {
                        val outcome = when (e) {
                            is ClockReviewRequired -> RefinementSegmentOutcome.NEEDS_CLOCK_REVIEW
                            is WeekReviewRequired -> RefinementSegmentOutcome.NEEDS_WEEK_REVIEW
                            is NumberReviewRequired -> RefinementSegmentOutcome.NEEDS_NUMBER_REVIEW
                        }
                        tally = tally.record(outcome)
                        onProgress(
                            RefinementProgress(
                                isRunning = true,
                                currentIndex = pos + 1,
                                totalCount = targetIndices.size,
                                batteryTempC = tempC,
                                statusMessage = "第 ${uttIdx + 1} 段未覆盖 · ${e.message}（${tally.formatBreakdown()}）",
                                processedCount = tally.processedCount,
                                writtenCount = tally.writtenCount,
                                skippedCount = tally.skippedCount,
                                failedCount = tally.failedCount,
                                reviewCount = tally.reviewCount,
                                clockReviewCount = tally.clockReviewCount,
                                numberReviewCount = tally.numberReviewCount,
                                loadedModelFile = loadedReceipt?.fileName,
                                loadedModelQuant = loadedReceipt?.quantTag,
                                loadedModelSha256 = loadedReceipt?.sha256
                            )
                        )
                        continue
                    }
                    if (res.translatedText.isNotBlank()) {
                        repository.updateUtteranceRefinedTranslation(u.id, res.translatedText)
                        tally = tally.record(RefinementSegmentOutcome.WRITTEN)
                        onProgress(
                            RefinementProgress(
                                isRunning = true,
                                currentIndex = pos + 1,
                                totalCount = targetIndices.size,
                                lastTokensPerSec = res.tokensPerSec,
                                batteryTempC = tempC,
                                statusMessage = "7B 精校进度 ${pos + 1}/${targetIndices.size} · ${"%.1f".format(res.tokensPerSec)} tok/s（${tally.formatBreakdown()}）",
                                processedCount = tally.processedCount,
                                writtenCount = tally.writtenCount,
                                skippedCount = tally.skippedCount,
                                failedCount = tally.failedCount,
                                reviewCount = tally.reviewCount,
                                clockReviewCount = tally.clockReviewCount,
                                numberReviewCount = tally.numberReviewCount,
                                loadedModelFile = loadedReceipt?.fileName,
                                loadedModelQuant = loadedReceipt?.quantTag,
                                loadedModelSha256 = loadedReceipt?.sha256
                            )
                        )
                    } else {
                        tally = tally.record(RefinementSegmentOutcome.FAILED_EMPTY_OUTPUT)
                        onProgress(
                            RefinementProgress(
                                isRunning = true,
                                currentIndex = pos + 1,
                                totalCount = targetIndices.size,
                                lastTokensPerSec = res.tokensPerSec,
                                batteryTempC = tempC,
                                statusMessage = "7B 精校进度 ${pos + 1}/${targetIndices.size}（空输出未写入，${tally.formatBreakdown()}）",
                                processedCount = tally.processedCount,
                                writtenCount = tally.writtenCount,
                                skippedCount = tally.skippedCount,
                                failedCount = tally.failedCount,
                                reviewCount = tally.reviewCount,
                                clockReviewCount = tally.clockReviewCount,
                                numberReviewCount = tally.numberReviewCount,
                                loadedModelFile = loadedReceipt?.fileName,
                                loadedModelQuant = loadedReceipt?.quantTag,
                                loadedModelSha256 = loadedReceipt?.sha256
                            )
                        )
                    }
                } else {
                    val outcome = if (cleanText.isEmpty()) {
                        RefinementSegmentOutcome.SKIPPED_EMPTY_SOURCE
                    } else {
                        RefinementSegmentOutcome.SKIPPED_SAME_LANG
                    }
                    val skipReason = if (cleanText.isEmpty()) "空原文跳过" else "同语跳过"
                    tally = tally.record(outcome)
                    onProgress(
                        RefinementProgress(
                            isRunning = true,
                            currentIndex = pos + 1,
                            totalCount = targetIndices.size,
                            batteryTempC = tempC,
                            statusMessage = "7B 精校进度 ${pos + 1}/${targetIndices.size}（$skipReason，${tally.formatBreakdown()}）",
                            processedCount = tally.processedCount,
                            writtenCount = tally.writtenCount,
                            skippedCount = tally.skippedCount,
                            failedCount = tally.failedCount,
                            reviewCount = tally.reviewCount,
                            clockReviewCount = tally.clockReviewCount,
                            numberReviewCount = tally.numberReviewCount,
                            loadedModelFile = loadedReceipt?.fileName,
                            loadedModelQuant = loadedReceipt?.quantTag,
                            loadedModelSha256 = loadedReceipt?.sha256
                        )
                    )
                }
            }

            if (tally.canMarkSessionRefined(
                    totalCount = targetIndices.size,
                    isFullSession = targetUtteranceId == null,
                    abortedForThermal = abortedForThermal,
                    isActive = coroutineContext.isActive
                )
            ) {
                repository.markSessionRefinedBy7b(sessionId, true)
            }
            if (tally.writtenCount > 0 && coroutineContext.isActive) {
                shouldNotifyCompleted = true
            }
            if (!abortedForThermal && coroutineContext.isActive) {
                val (endTempC, _) = sampleThermal()
                val (terminalStatus, terminalError) = tally.buildTerminalStatus(
                    totalCount = targetIndices.size,
                    isFullSession = targetUtteranceId == null,
                    abortedForThermal = false,
                    tempC = endTempC
                )
                onProgress(
                    RefinementProgress(
                        isRunning = false,
                        currentIndex = tally.processedCount,
                        totalCount = targetIndices.size,
                        batteryTempC = endTempC,
                        statusMessage = terminalStatus,
                        errorMessage = terminalError,
                        processedCount = tally.processedCount,
                        writtenCount = tally.writtenCount,
                        skippedCount = tally.skippedCount,
                        failedCount = tally.failedCount,
                        reviewCount = tally.reviewCount,
                        clockReviewCount = tally.clockReviewCount,
                        numberReviewCount = tally.numberReviewCount,
                        loadedModelFile = loadedReceipt?.fileName,
                        loadedModelQuant = loadedReceipt?.quantTag,
                        loadedModelSha256 = loadedReceipt?.sha256
                    )
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            onProgress(
                RefinementProgress(
                    isRunning = false,
                    currentIndex = tally.processedCount,
                    totalCount = targetIndices.size,
                    statusMessage = "7B 精校异常中断（${tally.formatBreakdown()}）",
                    errorMessage = "7B 精校异常: ${t.message ?: t::class.java.simpleName}",
                    processedCount = tally.processedCount,
                    writtenCount = tally.writtenCount,
                    skippedCount = tally.skippedCount,
                    failedCount = tally.failedCount,
                    reviewCount = tally.reviewCount,
                    clockReviewCount = tally.clockReviewCount,
                    numberReviewCount = tally.numberReviewCount,
                    loadedModelFile = loadedReceipt?.fileName,
                    loadedModelQuant = loadedReceipt?.quantTag,
                    loadedModelSha256 = loadedReceipt?.sha256
                )
            )
        } finally {
            withContext(NonCancellable) {
                runCatching { mtEngine.release() }
                System.gc()
                runCatching { mtEngine.trimNativeMemory() }
                engineArbiter?.release(lease)
            }
        }
        // 严格在 7B 卸载与租约释放完成后再触发语义索引回调，防止竞态复用 7B 句柄
        if (shouldNotifyCompleted && coroutineContext.isActive) {
            runCatching { onRefinementCompleted(sessionId) }
        }
    }

    private fun sampleThermal(): Pair<Float?, Boolean> {
        val batteryIntent = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val rawTemp = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val tempC = if (rawTemp != Int.MIN_VALUE) rawTemp / 10.0f else null
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val severe = (pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE) >= PowerManager.THERMAL_STATUS_SEVERE
        return tempC to severe
    }

    companion object {
        sealed class ModelSelectionOutcome {
            data class Selected(val variant: GgufVariant) : ModelSelectionOutcome()
            data class Failed(val code: String, val message: String) : ModelSelectionOutcome()
        }

        sealed class MemoryGateOutcome {
            data class Proceed(val variant: GgufVariant, val fellBackFromQuant: String? = null) : MemoryGateOutcome()
            data class Failed(val code: String, val message: String) : MemoryGateOutcome()
        }

        fun resolveModelForRefinement(
            variants: List<GgufVariant>,
            preferredQuantPref: String?,
            deviceDefaultQuant: String?,
            strictEvalQuant: String? = null,
            strictEvalExpectedSha256: String? = null
        ): ModelSelectionOutcome {
            if (!strictEvalQuant.isNullOrBlank()) {
                val reqQuant = strictEvalQuant.trim()
                val userPref = preferredQuantPref?.trim().orEmpty()
                if (userPref.isNotEmpty() && !userPref.equals("AUTO", ignoreCase = true) &&
                    !userPref.equals(reqQuant, ignoreCase = true)
                ) {
                    return ModelSelectionOutcome.Failed(
                        code = "STRICT_EVAL_PREFERENCE_CONFLICT",
                        message = "STRICT_EVAL_PREFERENCE_CONFLICT: user pref=$userPref conflicts with required strict quant=$reqQuant"
                    )
                }
                val exact = try {
                    ModelRegistry.pickExactRefine7bGguf(variants, reqQuant, strictEvalExpectedSha256)
                } catch (e: IllegalStateException) {
                    val code = if (e.message?.contains("SHA-256 mismatch", ignoreCase = true) == true) {
                        "STRICT_EVAL_SHA256_MISMATCH"
                    } else {
                        "STRICT_EVAL_AMBIGUOUS_MODEL"
                    }
                    return ModelSelectionOutcome.Failed(
                        code = code,
                        message = "$code: ${e.message ?: "strict selection failed"}"
                    )
                }
                return if (exact != null) {
                    ModelSelectionOutcome.Selected(exact)
                } else {
                    ModelSelectionOutcome.Failed(
                        code = "STRICT_EVAL_EXACT_MODEL_MISSING",
                        message = "STRICT_EVAL_EXACT_MODEL_MISSING: required quant=$reqQuant (cross-quant fallback disabled)"
                    )
                }
            }

            val prefQuant = preferredQuantPref
                ?.takeIf { !it.isBlank() && !it.equals("AUTO", ignoreCase = true) }
                ?: deviceDefaultQuant
            val picked = ModelRegistry.pickPreferredRefine7bGguf(variants, prefQuant)
            return if (picked != null) {
                ModelSelectionOutcome.Selected(picked)
            } else {
                ModelSelectionOutcome.Failed(
                    code = "MODEL_MISSING",
                    message = "未检测到 Hy-MT3-7B GGUF，请运行 scripts/download_and_push_hymt3_7b.ps1 拉取 Q4_K_M 权重并推送至 mt_hymt3_7b/"
                )
            }
        }

        fun evaluateMemoryGateForRefinement(
            selected: GgufVariant,
            allVariants: List<GgufVariant>,
            availableBytes: Long,
            headroomBytes: Long,
            strictEvalMode: Boolean
        ): MemoryGateOutcome {
            if (availableBytes <= 0L || availableBytes >= selected.sizeBytes + headroomBytes) {
                return MemoryGateOutcome.Proceed(selected)
            }
            val availMb = availableBytes / (1024 * 1024)
            val needMb = (selected.sizeBytes + headroomBytes) / (1024 * 1024)
            if (strictEvalMode) {
                return MemoryGateOutcome.Failed(
                    code = "STRICT_EVAL_LOW_MEMORY_NO_FALLBACK",
                    message = "STRICT_EVAL_LOW_MEMORY_NO_FALLBACK: available=${availMb}MB < required=${needMb}MB for ${selected.file.name}"
                )
            }
            val safeFallback: GgufVariant? = allVariants
                .filter { it.file.absolutePath != selected.file.absolutePath }
                .sortedBy { it.sizeBytes }
                .firstOrNull { availableBytes >= it.sizeBytes + headroomBytes }
            return if (safeFallback != null) {
                MemoryGateOutcome.Proceed(safeFallback, fellBackFromQuant = selected.quantizationTag)
            } else {
                MemoryGateOutcome.Failed(
                    code = "LOW_MEMORY",
                    message = "当前可用物理内存不足 (${availMb} MB < 所需 ${needMb} MB)，已中止 7B 加载以避免系统 Swap 抖动或强杀，请先关闭后台占内存应用后重试。"
                )
            }
        }

        fun resolveRefineThreads(configuredIdleThreads: Int, deviceProfile: DeviceProfile?): Int {
            val maxThreads = if (deviceProfile?.isXringO1 == true) {
                deviceProfile.maxAuxiliaryThreads.coerceAtMost(6)
            } else {
                8
            }
            return configuredIdleThreads.coerceIn(2, maxThreads)
        }
    }
}
