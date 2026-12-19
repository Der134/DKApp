package com.dkapp.session

import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.repo.PendingRangePersistResult
import com.dkapp.data.repo.RecordingSegmentAuditor
import com.dkapp.data.repo.SampleSpan
import com.dkapp.data.repo.SampleSpanOps
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.TrilingualLanguageRouter
import com.dkapp.nlp.DanishEntity
import kotlinx.coroutines.CancellationException

internal data class CoveredAudioSlice(
    val startSample: Long,
    val endSample: Long,
    val samples: FloatArray
)

internal sealed class LoadedRangeAudio {
    data class Ready(val samples: FloatArray) : LoadedRangeAudio()
    data class Partial(
        val available: List<CoveredAudioSlice>,
        val missing: List<SampleSpan>
    ) : LoadedRangeAudio()
    data object PendingFinalization : LoadedRangeAudio()
    data class RetryableError(val reason: String) : LoadedRangeAudio()
    data class Unavailable(val reason: String) : LoadedRangeAudio()
}

internal data class PendingDecodeOutput(
    val text: String,
    val confidence: Float = 0.88f
)

internal interface PendingAudioCatchUpStore {
    suspend fun getSession(sessionId: String): SessionEntity?
    suspend fun listPendingAudioRanges(sessionId: String): List<PendingAudioRangeEntity>
    suspend fun getPendingAudioRangeById(id: String): PendingAudioRangeEntity? = null
    suspend fun listAllPendingAudioRanges(sessionId: String): List<PendingAudioRangeEntity> = listPendingAudioRanges(sessionId)
    suspend fun listUtterances(sessionId: String): List<UtteranceEntity> = emptyList()
    suspend fun updatePendingAudioRangeState(id: String, state: String, failureReason: String?)
    suspend fun countPendingAudioRanges(sessionId: String): Int
    suspend fun listPendingUtterances(sessionId: String): List<UtteranceEntity>
    suspend fun getUtteranceById(id: String): UtteranceEntity? = null
    suspend fun upsertUtterance(utterance: UtteranceEntity)
    suspend fun insertChildRange(range: PendingAudioRangeEntity): PendingRangePersistResult =
        PendingRangePersistResult.Inserted(range.id, countSynced = true)
    suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>)
    suspend fun updatePendingCatchUpCount(sessionId: String, count: Int)
}

internal interface PendingAudioLoader {
    suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio
}

internal interface PendingAudioDecoder {
    fun canDecodeNow(asrKind: ActiveAsrKind): Boolean
    suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput
    /** S04：可选空闲 VAD 语音活动筛查。返回 false 确认纯静音、true 有语音、null 不可判定。 */
    suspend fun containsSpeech(samples: FloatArray): Boolean? = null
}

internal interface PendingTextTranslator {
    suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String?
}

internal data class PendingCatchUpSummary(
    val decodedRanges: Int = 0,
    val blankOrFailedRanges: Int = 0,
    val deferredRanges: Int = 0,
    val partialSplitRanges: Int = 0,
    val translatedUtterances: Int = 0,
    val failedTranslations: Int = 0,
    val remainingPending: Int = 0,
    val pausedForThermal: Boolean = false
)

/**
 * 线程安全的补处理请求登记队列（R04）：
 * 确保任务正在运行时新增请求不会静默丢失，且同会话重复触发可合并显式语向覆盖与重新扫描标记。
 */
internal data class CatchUpRequest(
    val sessionId: String,
    val rangeOverrides: Map<String, Pair<SpokenLanguage, SpokenLanguage?>> = emptyMap(),
    val rescanRequested: Boolean = false,
    val overrideSourceLang: SpokenLanguage? = null,
    val overrideTargetLang: SpokenLanguage? = null
)

internal class CatchUpRequestQueue {
    private val lock = Any()
    private val queue = LinkedHashMap<String, CatchUpRequest>()

    fun enqueue(
        sessionId: String,
        rangeOverrides: Map<String, Pair<SpokenLanguage, SpokenLanguage?>> = emptyMap(),
        rescan: Boolean = true,
        overrideSourceLang: SpokenLanguage? = null,
        overrideTargetLang: SpokenLanguage? = null
    ) {
        if (sessionId.isBlank()) return
        synchronized(lock) {
            val existing = queue[sessionId]
            if (existing == null) {
                queue[sessionId] = CatchUpRequest(
                    sessionId = sessionId,
                    rangeOverrides = rangeOverrides.toMap(),
                    rescanRequested = rescan,
                    overrideSourceLang = overrideSourceLang,
                    overrideTargetLang = overrideTargetLang
                )
            } else {
                queue[sessionId] = existing.copy(
                    rangeOverrides = existing.rangeOverrides + rangeOverrides,
                    rescanRequested = existing.rescanRequested || rescan,
                    overrideSourceLang = overrideSourceLang ?: existing.overrideSourceLang,
                    overrideTargetLang = overrideTargetLang ?: existing.overrideTargetLang
                )
            }
        }
    }

    fun pollNext(excludeSessionId: String? = null): CatchUpRequest? {
        synchronized(lock) {
            val key = queue.keys.firstOrNull { it != excludeSessionId } ?: return null
            return queue.remove(key)
        }
    }

    fun pollNextEligible(predicate: (CatchUpRequest) -> Boolean): CatchUpRequest? {
        synchronized(lock) {
            val entry = queue.entries.firstOrNull { predicate(it.value) } ?: return null
            queue.remove(entry.key)
            return entry.value
        }
    }

    fun peekNextEligible(predicate: (CatchUpRequest) -> Boolean): CatchUpRequest? {
        synchronized(lock) {
            return queue.entries.firstOrNull { predicate(it.value) }?.value
        }
    }

    fun hasEligible(predicate: (CatchUpRequest) -> Boolean): Boolean = synchronized(lock) {
        queue.values.any(predicate)
    }

    fun hasPending(sessionId: String): Boolean = synchronized(lock) { sessionId in queue }

    fun size(): Int = synchronized(lock) { queue.size }

    fun clear() {
        synchronized(lock) { queue.clear() }
    }
}

internal data class ShortContextWindow(
    val startSample: Long,
    val endSample: Long,
    val expanded: Boolean
)

/**
 * 纯 Kotlin 短未对账区间安全上下文扩窗规划器（T03）：
 * 仅在已确认同一语种、非丢失缺口、非未知语向边界内提供最多 250 ms 的相邻音频上下文。
 */
internal object ShortIntervalContextPlanner {
    fun computeSafeWindow(
        targetStart: Long,
        targetEnd: Long,
        confirmedSourceLang: SpokenLanguage,
        utterances: List<UtteranceEntity>,
        allRanges: List<PendingAudioRangeEntity>,
        sampleRate: Int = 16_000,
        padSamples: Long = PendingAudioCatchUpProcessor.DEFAULT_SHORT_CONTEXT_PAD_SAMPLES
    ): ShortContextWindow {
        val safePad = padSamples.coerceAtLeast(0L)
        var left = (targetStart - safePad).coerceAtLeast(0L)
        var right = targetEnd + safePad

        for (r in allRanges) {
            if (r.endSample <= r.startSample) continue
            if (r.startSample == targetStart && r.endSample == targetEnd) continue
            if (r.failureReason == PendingAudioCatchUpProcessor.SPLIT_PARTIAL_REASON) continue
            val isLoss = RecordingSegmentAuditor.isLossGapReason(r.reason)
            val rl = SpokenLanguage.fromCodeOrNull(r.sourceLang)
            val isDiffLang = rl != null && rl != confirmedSourceLang
            val isUnknownPending = r.processingState == ProcessingStates.PENDING_AUDIO && rl == null
            if (!isLoss && !isDiffLang && !isUnknownPending) continue
            if (r.endSample <= targetStart) {
                left = maxOf(left, r.endSample)
            } else if (r.startSample >= targetEnd) {
                right = minOf(right, r.startSample)
            }
        }

        for (u in utterances) {
            if (u.processingState != ProcessingStates.COMMITTED || u.endMs <= u.startMs) continue
            val ul = SpokenLanguage.fromCodeOrNull(u.sourceLang)
            if (ul == confirmedSourceLang) continue
            val us = (u.startMs * sampleRate.toLong()) / 1_000L
            val ue = (u.endMs * sampleRate.toLong()) / 1_000L
            if (ue <= targetStart) {
                left = maxOf(left, ue)
            } else if (us >= targetEnd) {
                right = minOf(right, us)
            }
        }

        left = minOf(left, targetStart)
        right = maxOf(right, targetEnd)
        return ShortContextWindow(
            startSample = left,
            endSample = right,
            expanded = left < targetStart || right > targetEnd
        )
    }
}

/**
 * 统一待处理音频区间（`THERMAL_L3` / `RECOVERY` / `STOP_BACKLOG` / `FRAME_QUEUE_DROP` / `ENGINE_SWITCH_DEFERRED`）
 * 与待译语句的幂等、限速、温控可中断、有界窗口加载、严格语言隔离补处理引擎（纯 Kotlin，JVM 可测）。
 */
internal class PendingAudioCatchUpProcessor(
    private val store: PendingAudioCatchUpStore,
    private val loader: PendingAudioLoader,
    private val decoder: PendingAudioDecoder,
    private val translator: PendingTextTranslator,
    private val sampleRate: Int = 16_000,
    private val maxChunkSamples: Int = 16_000 * 15
) {
    suspend fun processSession(
        sessionId: String,
        fallbackTarget: SpokenLanguage,
        defaultAsrResolver: (SpokenLanguage) -> ActiveAsrKind,
        overrideSourceLang: SpokenLanguage? = null,
        overrideTargetLang: SpokenLanguage? = null,
        explicitRangeOverrides: Map<String, Pair<SpokenLanguage, SpokenLanguage?>> = emptyMap(),
        currentTier: () -> ThermalTier,
        shouldContinue: () -> Boolean,
        rateLimiter: CatchUpRateLimiter,
        nowMs: () -> Long,
        delayFn: suspend (Long) -> Unit,
        correctDanish: (String) -> String = { it },
        extractDanishEntities: (String) -> List<DanishEntity> = { emptyList() }
    ): PendingCatchUpSummary {
        var decodedRanges = 0
        var blankOrFailedRanges = 0
        var deferredRanges = 0
        var partialSplitRanges = 0
        var translatedUtterances = 0
        var failedTranslations = 0
        var pausedForThermal = false

        // 阶段 A：补识别待处理音频区间（支持 Partial 拆分出的子区间在同轮继续安全处理）
        val attemptedIds = mutableSetOf<String>()
        while (!pausedForThermal) {
            val pendingRanges = store.listPendingAudioRanges(sessionId)
                .filter { it.sessionId == sessionId && it.id !in attemptedIds }
            if (pendingRanges.isEmpty()) break

            for (range in pendingRanges) {
                attemptedIds += range.id
                if (!shouldContinue() || currentTier() == ThermalTier.L3_SEVERE) {
                    pausedForThermal = true
                    break
                }

                val totalLen = range.endSample - range.startSample
                if (totalLen <= 0L) {
                    store.updatePendingAudioRangeState(
                        id = range.id,
                        state = ProcessingStates.BLANK_OR_FAILED,
                        failureReason = "INVALID_SAMPLE_RANGE"
                    )
                    blankOrFailedRanges++
                    continue
                }

                val chunkSize = maxChunkSamples.coerceAtLeast(1_600).toLong()
                val isSingleWindow = totalLen <= chunkSize

                // R04：严禁 override 覆盖已可靠保存的语向；仅对确实缺失语向的区间生效
                val storedSrc = SpokenLanguage.fromCodeOrNull(range.sourceLang)
                val segSrc = storedSrc ?: explicitRangeOverrides[range.id]?.first ?: overrideSourceLang
                val storedDst = SpokenLanguage.fromCodeOrNull(range.targetLang)
                val isShortUnverified = range.reason == PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED ||
                    range.failureReason == RECOVERY_SHORT_NEEDS_VAD_SCREEN_REASON
                val needsSpeechScreen = range.reason == PendingAudioReasons.RECOVERY_UNVERIFIED ||
                    range.failureReason == RECOVERY_NEEDS_VAD_SCREEN_REASON ||
                    isShortUnverified

                if (segSrc == null) {
                    if (!needsSpeechScreen) {
                        store.updatePendingAudioRangeState(
                            id = range.id,
                            state = ProcessingStates.PENDING_AUDIO,
                            failureReason = UNKNOWN_SOURCE_LANG_REASON
                        )
                        deferredRanges++
                        continue
                    }

                    // T01：未知语向长区间按有界窗口逐块做 VAD 筛查，命中语音立即短路，绝不整段加载
                    var winStart = range.startSample
                    var allScreenedSilence = true
                    var sawAnyNonEmpty = false
                    var hadPartialOrMissing = false
                    var sawSpeech = false
                    var sawTooShortForVad = false
                    var sawUnavailableOnly = true
                    var lastUnavail = ""
                    var interrupted = false
                    var deferredNow = false
                    var singleWindowHandled = false

                    while (winStart < range.endSample) {
                        if (!shouldContinue() || currentTier() == ThermalTier.L3_SEVERE) {
                            interrupted = true
                            break
                        }
                        val winEnd = minOf(range.endSample, winStart + chunkSize)
                        val loaded = loader.loadRangeAudio(sessionId, makeWindowRange(range, winStart, winEnd))
                        when (loaded) {
                            LoadedRangeAudio.PendingFinalization -> {
                                deferredNow = true
                                deferredRanges++
                                break
                            }
                            is LoadedRangeAudio.RetryableError -> {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.PENDING_AUDIO,
                                    failureReason = "RETRYABLE_READ_ERROR: ${loaded.reason}"
                                )
                                deferredNow = true
                                deferredRanges++
                                break
                            }
                            is LoadedRangeAudio.Unavailable -> {
                                if (isSingleWindow) {
                                    store.updatePendingAudioRangeState(
                                        id = range.id,
                                        state = ProcessingStates.BLANK_OR_FAILED,
                                        failureReason = loaded.reason
                                    )
                                    blankOrFailedRanges++
                                    singleWindowHandled = true
                                    break
                                }
                                val gapOk = persistUnavailableWindowGap(
                                    sessionId = sessionId,
                                    parentRange = range,
                                    winStart = winStart,
                                    winEnd = winEnd,
                                    reasonStr = loaded.reason,
                                    segSrc = null,
                                    segDst = storedDst,
                                    asrKind = null,
                                    nowMs = nowMs
                                )
                                if (!gapOk) {
                                    store.updatePendingAudioRangeState(
                                        id = range.id,
                                        state = ProcessingStates.PENDING_AUDIO,
                                        failureReason = PARTIAL_SPLIT_PERSIST_FAILED_REASON
                                    )
                                    deferredNow = true
                                    deferredRanges++
                                    break
                                }
                                hadPartialOrMissing = true
                                allScreenedSilence = false
                                lastUnavail = loaded.reason
                                winStart = winEnd
                            }
                            is LoadedRangeAudio.Partial -> {
                                sawUnavailableOnly = false
                                val splitOk = persistPartialSplitForWindow(
                                    sessionId = sessionId,
                                    parentRange = range,
                                    winStart = winStart,
                                    winEnd = winEnd,
                                    loaded = loaded,
                                    segSrc = null,
                                    segDst = storedDst,
                                    asrKind = null,
                                    nowMs = nowMs,
                                    markParentIfSingleWindow = isSingleWindow
                                )
                                if (isSingleWindow) {
                                    if (splitOk == true) partialSplitRanges++
                                    else if (splitOk == null) blankOrFailedRanges++
                                    else deferredRanges++
                                    singleWindowHandled = true
                                    break
                                }
                                if (splitOk == false) {
                                    store.updatePendingAudioRangeState(
                                        id = range.id,
                                        state = ProcessingStates.PENDING_AUDIO,
                                        failureReason = PARTIAL_SPLIT_PERSIST_FAILED_REASON
                                    )
                                    deferredNow = true
                                    deferredRanges++
                                    break
                                }
                                hadPartialOrMissing = true
                                allScreenedSilence = false
                                winStart = winEnd
                            }
                            is LoadedRangeAudio.Ready -> {
                                sawUnavailableOnly = false
                                val samples = loaded.samples
                                if (samples.isEmpty()) {
                                    if (isSingleWindow) {
                                        store.updatePendingAudioRangeState(
                                            id = range.id,
                                            state = ProcessingStates.BLANK_OR_FAILED,
                                            failureReason = "EMPTY_AUDIO"
                                        )
                                        blankOrFailedRanges++
                                        singleWindowHandled = true
                                        break
                                    }
                                    allScreenedSilence = false
                                    winStart = winEnd
                                    continue
                                }
                                sawAnyNonEmpty = true
                                val hasSpeech = try {
                                    decoder.containsSpeech(samples)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    null
                                }
                                when (hasSpeech) {
                                    true -> {
                                        sawSpeech = true
                                        allScreenedSilence = false
                                        break
                                    }
                                    false -> {
                                        winStart = winEnd
                                    }
                                    null -> {
                                        allScreenedSilence = false
                                        if (isSingleWindow && isShortUnverified && samples.size < MIN_VAD_FRAME_SAMPLES) {
                                            sawTooShortForVad = true
                                        }
                                        break
                                    }
                                }
                            }
                        }
                    }

                    if (!singleWindowHandled && !deferredNow) {
                        when {
                            interrupted -> {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.PENDING_AUDIO,
                                    failureReason = PAUSED_FOR_THERMAL_REASON
                                )
                                pausedForThermal = true
                                break
                            }
                            sawTooShortForVad -> {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.BLANK_OR_FAILED,
                                    failureReason = SHORT_TOO_SHORT_FOR_STANDALONE_ASR_REASON
                                )
                                blankOrFailedRanges++
                            }
                            sawSpeech -> {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.PENDING_AUDIO,
                                    failureReason = UNKNOWN_SOURCE_LANG_REASON
                                )
                                deferredRanges++
                            }
                            hadPartialOrMissing && !sawUnavailableOnly -> {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.BLANK_OR_FAILED,
                                    failureReason = SPLIT_PARTIAL_REASON
                                )
                                partialSplitRanges++
                            }
                            hadPartialOrMissing && sawUnavailableOnly -> {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.BLANK_OR_FAILED,
                                    failureReason = lastUnavail.ifBlank { "SEGMENTS_UNREADABLE_OR_EMPTY" }
                                )
                                blankOrFailedRanges++
                            }
                            allScreenedSilence && sawAnyNonEmpty -> {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.BLANK_OR_FAILED,
                                    failureReason = SILENCE_NO_SPEECH_REASON
                                )
                                blankOrFailedRanges++
                            }
                            else -> {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.PENDING_AUDIO,
                                    failureReason = UNKNOWN_SOURCE_LANG_REASON
                                )
                                deferredRanges++
                            }
                        }
                    }
                    continue
                }

                val segDst = storedDst ?: explicitRangeOverrides[range.id]?.second ?: overrideTargetLang ?: fallbackTarget
                val asrKind = range.asrEngine
                    ?.let { runCatching { ActiveAsrKind.valueOf(it) }.getOrNull() }
                    ?: defaultAsrResolver(segSrc)

                if (!decoder.canDecodeNow(asrKind)) {
                    store.updatePendingAudioRangeState(
                        id = range.id,
                        state = ProcessingStates.PENDING_AUDIO,
                        failureReason = PendingAudioReasons.ENGINE_SWITCH_DEFERRED
                    )
                    deferredRanges++
                    continue
                }

                // T01：已确认语向区间按有界窗口逐块读取、筛查、识别并增量落盘，严禁整段加载 PCM
                var winStart = range.startSample
                var chunkIdx = 0
                var emittedCount = 0
                var duplicateShortSkipped = false
                var sawTooShortForVad = false
                var allScreenedSilence = needsSpeechScreen
                var sawAnyNonEmpty = false
                var hadPartialOrMissing = false
                var hadNoProgress = false
                var sawAnyReadyOrChild = false
                var lastUnavail = ""
                var interrupted = false
                var decodeError: String? = null
                var deferredNow = false
                var singleWindowHandled = false

                while (winStart < range.endSample) {
                    if (!shouldContinue() || currentTier() == ThermalTier.L3_SEVERE) {
                        interrupted = true
                        break
                    }
                    val winEnd = minOf(range.endSample, winStart + chunkSize)
                    val uttId = "utt_rng_${range.id}_%04d".format(chunkIdx)
                    // R04 / T01 幂等保护：在加载音频之前跳过已完成/已修订块，零重复读取或覆盖用户修订
                    val existing = store.getUtteranceById(uttId)
                    if (existing != null && existing.sessionId == sessionId &&
                        existing.processingState == ProcessingStates.COMMITTED
                    ) {
                        emittedCount++
                        sawAnyReadyOrChild = true
                        allScreenedSilence = false
                        winStart = winEnd
                        chunkIdx++
                        continue
                    }

                    val winRange = makeWindowRange(range, winStart, winEnd)
                    val loaded = loader.loadRangeAudio(sessionId, winRange)
                    when (loaded) {
                        LoadedRangeAudio.PendingFinalization -> {
                            deferredNow = true
                            deferredRanges++
                            break
                        }
                        is LoadedRangeAudio.RetryableError -> {
                            store.updatePendingAudioRangeState(
                                id = range.id,
                                state = ProcessingStates.PENDING_AUDIO,
                                failureReason = "RETRYABLE_READ_ERROR: ${loaded.reason}"
                            )
                            deferredNow = true
                            deferredRanges++
                            break
                        }
                        is LoadedRangeAudio.Unavailable -> {
                            if (isSingleWindow) {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.BLANK_OR_FAILED,
                                    failureReason = loaded.reason
                                )
                                blankOrFailedRanges++
                                singleWindowHandled = true
                                break
                            }
                            val gapOk = persistUnavailableWindowGap(
                                sessionId = sessionId,
                                parentRange = range,
                                winStart = winStart,
                                winEnd = winEnd,
                                reasonStr = loaded.reason,
                                segSrc = segSrc,
                                segDst = segDst,
                                asrKind = asrKind,
                                nowMs = nowMs
                            )
                            if (!gapOk) {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.PENDING_AUDIO,
                                    failureReason = PARTIAL_SPLIT_PERSIST_FAILED_REASON
                                )
                                deferredNow = true
                                deferredRanges++
                                break
                            }
                            hadPartialOrMissing = true
                            allScreenedSilence = false
                            lastUnavail = loaded.reason
                            winStart = winEnd
                            chunkIdx++
                        }
                        is LoadedRangeAudio.Partial -> {
                            val splitOk = persistPartialSplitForWindow(
                                sessionId = sessionId,
                                parentRange = range,
                                winStart = winStart,
                                winEnd = winEnd,
                                loaded = loaded,
                                segSrc = segSrc,
                                segDst = segDst,
                                asrKind = asrKind,
                                nowMs = nowMs,
                                markParentIfSingleWindow = isSingleWindow
                            )
                            if (isSingleWindow) {
                                if (splitOk == true) partialSplitRanges++
                                else if (splitOk == null) blankOrFailedRanges++
                                else deferredRanges++
                                singleWindowHandled = true
                                break
                            }
                            if (splitOk == false) {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.PENDING_AUDIO,
                                    failureReason = PARTIAL_SPLIT_PERSIST_FAILED_REASON
                                )
                                deferredNow = true
                                deferredRanges++
                                break
                            }
                            if (splitOk == null) {
                                hadNoProgress = true
                            } else {
                                sawAnyReadyOrChild = true
                            }
                            hadPartialOrMissing = true
                            allScreenedSilence = false
                            winStart = winEnd
                            chunkIdx++
                        }
                        is LoadedRangeAudio.Ready -> {
                            val targetSamples = loaded.samples
                            if (targetSamples.isEmpty()) {
                                if (isSingleWindow) {
                                    store.updatePendingAudioRangeState(
                                        id = range.id,
                                        state = ProcessingStates.BLANK_OR_FAILED,
                                        failureReason = "EMPTY_AUDIO"
                                    )
                                    blankOrFailedRanges++
                                    singleWindowHandled = true
                                    break
                                }
                                allScreenedSilence = false
                                winStart = winEnd
                                chunkIdx++
                                continue
                            }
                            sawAnyReadyOrChild = true
                            sawAnyNonEmpty = true

                            if (needsSpeechScreen) {
                                val hasSpeech = try {
                                    decoder.containsSpeech(targetSamples)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    null
                                }
                                if (hasSpeech == false) {
                                    winStart = winEnd
                                    chunkIdx++
                                    continue
                                }
                                allScreenedSilence = false
                                if (isSingleWindow && isShortUnverified && hasSpeech == null &&
                                    targetSamples.size < MIN_VAD_FRAME_SAMPLES
                                ) {
                                    sawTooShortForVad = true
                                    break
                                }
                            }

                            val waitMs = rateLimiter.computeDelayMs(nowMs(), currentTier())
                            if (waitMs == Long.MAX_VALUE) {
                                interrupted = true
                                break
                            }
                            if (waitMs > 0L) {
                                delayFn(waitMs)
                                if (!shouldContinue() || currentTier() == ThermalTier.L3_SEVERE) {
                                    interrupted = true
                                    break
                                }
                            }

                            // T03：短未对账区间仅在同语种无缺口边界内请求辅助上下文，防止跨语串词与重复字幕
                            var decodeSamples = targetSamples
                            var usedExpandedContext = false
                            var ctxWindow: ShortContextWindow? = null
                            var existingUttsForDedup: List<UtteranceEntity> = emptyList()
                            if (isSingleWindow && isShortUnverified) {
                                existingUttsForDedup = store.listUtterances(sessionId)
                                val allRanges = store.listAllPendingAudioRanges(sessionId)
                                val ctx = ShortIntervalContextPlanner.computeSafeWindow(
                                    targetStart = winStart,
                                    targetEnd = winEnd,
                                    confirmedSourceLang = segSrc,
                                    utterances = existingUttsForDedup,
                                    allRanges = allRanges,
                                    sampleRate = sampleRate
                                )
                                if (ctx.expanded) {
                                    val ctxLoaded = loader.loadRangeAudio(
                                        sessionId,
                                        makeWindowRange(range, ctx.startSample, ctx.endSample)
                                    )
                                    if (ctxLoaded is LoadedRangeAudio.Ready && ctxLoaded.samples.isNotEmpty()) {
                                        decodeSamples = ctxLoaded.samples
                                        usedExpandedContext = true
                                        ctxWindow = ctx
                                    }
                                }
                            }

                            val out = try {
                                decoder.decode(asrKind, segSrc, decodeSamples)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                decodeError = t.message ?: t.javaClass.simpleName
                                break
                            }
                            rateLimiter.recordDispatch(nowMs())

                            if (!shouldContinue()) {
                                interrupted = true
                                break
                            }

                            val rawText = out.text.trim()
                            if (rawText.isNotEmpty() && usedExpandedContext && ctxWindow != null) {
                                val norm = rawText.lowercase()
                                val isDup = existingUttsForDedup.any { u ->
                                    u.processingState == ProcessingStates.COMMITTED &&
                                        SampleSpanOps.overlaps(
                                            (u.startMs * sampleRate.toLong()) / 1_000L,
                                            (u.endMs * sampleRate.toLong()) / 1_000L,
                                            ctxWindow.startSample,
                                            ctxWindow.endSample
                                        ) &&
                                        (u.danishRaw.trim().lowercase() == norm ||
                                            u.danishCorrected.trim().lowercase() == norm)
                                }
                                if (isDup) {
                                    duplicateShortSkipped = true
                                    winStart = winEnd
                                    chunkIdx++
                                    continue
                                }
                            }
                            if (rawText.isNotEmpty()) {
                                val corrText = if (segSrc == SpokenLanguage.DA) correctDanish(rawText) else rawText
                                val entities = if (segSrc == SpokenLanguage.DA) extractDanishEntities(corrText) else emptyList()
                                val route = TrilingualLanguageRouter.resolveTranslationDecision(corrText, segSrc, segDst)
                                store.upsertUtterance(
                                    UtteranceEntity(
                                        id = uttId,
                                        sessionId = sessionId,
                                        seqIndex = range.seqIndex,
                                        startMs = winRange.startMs,
                                        endMs = winRange.endMs,
                                        speakerClusterId = "A",
                                        danishRaw = rawText,
                                        danishCorrected = corrText,
                                        chineseTranslation = "",
                                        translationState = if (route.shouldSkipSameLang) {
                                            TranslationStates.SAME_LANG
                                        } else {
                                            TranslationStates.PENDING
                                        },
                                        avgConfidence = out.confidence,
                                        isLowConfidence = out.confidence < 0.7f,
                                        isKeywordAlerted = false,
                                        embeddingBlob = null,
                                        sourceLang = segSrc.code,
                                        targetLang = segDst.code,
                                        asrEngine = asrKind.name,
                                        processingState = ProcessingStates.COMMITTED,
                                        failureReason = null
                                    )
                                )
                                if (entities.isNotEmpty()) {
                                    store.replacePinnedEntities(sessionId, uttId, entities)
                                }
                                emittedCount++
                            }
                            winStart = winEnd
                            chunkIdx++
                        }
                    }
                }

                if (!singleWindowHandled && !deferredNow) {
                    when {
                        interrupted -> {
                            store.updatePendingAudioRangeState(
                                id = range.id,
                                state = ProcessingStates.PENDING_AUDIO,
                                failureReason = PAUSED_FOR_THERMAL_REASON
                            )
                            pausedForThermal = true
                            break
                        }
                        decodeError != null -> {
                            store.updatePendingAudioRangeState(
                                id = range.id,
                                state = ProcessingStates.PENDING_AUDIO,
                                failureReason = "DECODE_ERROR: $decodeError"
                            )
                            deferredRanges++
                        }
                        sawTooShortForVad -> {
                            store.updatePendingAudioRangeState(
                                id = range.id,
                                state = ProcessingStates.BLANK_OR_FAILED,
                                failureReason = SHORT_TOO_SHORT_FOR_STANDALONE_ASR_REASON
                            )
                            blankOrFailedRanges++
                        }
                        hadPartialOrMissing && sawAnyReadyOrChild -> {
                            store.updatePendingAudioRangeState(
                                id = range.id,
                                state = ProcessingStates.BLANK_OR_FAILED,
                                failureReason = SPLIT_PARTIAL_REASON
                            )
                            partialSplitRanges++
                        }
                        hadPartialOrMissing && !sawAnyReadyOrChild -> {
                            store.updatePendingAudioRangeState(
                                id = range.id,
                                state = ProcessingStates.BLANK_OR_FAILED,
                                failureReason = if (hadNoProgress) PARTIAL_NO_PROGRESS_REASON else lastUnavail.ifBlank { "SEGMENTS_UNREADABLE_OR_EMPTY" }
                            )
                            blankOrFailedRanges++
                        }
                        emittedCount > 0 -> {
                            store.updatePendingAudioRangeState(
                                id = range.id,
                                state = ProcessingStates.COMMITTED,
                                failureReason = null
                            )
                            decodedRanges++
                        }
                        duplicateShortSkipped -> {
                            store.updatePendingAudioRangeState(
                                id = range.id,
                                state = ProcessingStates.BLANK_OR_FAILED,
                                failureReason = SHORT_DUPLICATE_ADJACENT_REASON
                            )
                            blankOrFailedRanges++
                        }
                        allScreenedSilence && sawAnyNonEmpty -> {
                            store.updatePendingAudioRangeState(
                                id = range.id,
                                state = ProcessingStates.BLANK_OR_FAILED,
                                failureReason = SILENCE_NO_SPEECH_REASON
                            )
                            blankOrFailedRanges++
                        }
                        else -> {
                            store.updatePendingAudioRangeState(
                                id = range.id,
                                state = ProcessingStates.BLANK_OR_FAILED,
                                failureReason = if (isShortUnverified) SHORT_BLANK_ASR_REASON else "BLANK_ASR"
                            )
                            blankOrFailedRanges++
                        }
                    }
                }
                if (pausedForThermal) break
            }
        }

        // 阶段 B：补译待译语句（含阶段 A 新产出的 PENDING 语句）
        if (!pausedForThermal) {
            val pendingUtts = store.listPendingUtterances(sessionId)
                .filter { it.sessionId == sessionId }
            for (u in pendingUtts) {
                if (!shouldContinue() || currentTier() == ThermalTier.L3_SEVERE) {
                    pausedForThermal = true
                    break
                }
                val waitMs = rateLimiter.computeDelayMs(nowMs(), currentTier())
                if (waitMs == Long.MAX_VALUE) {
                    pausedForThermal = true
                    break
                }
                if (waitMs > 0L) {
                    delayFn(waitMs)
                    if (!shouldContinue() || currentTier() == ThermalTier.L3_SEVERE) {
                        pausedForThermal = true
                        break
                    }
                }

                // D04/R04：严格优先保留既有可靠语向，仅缺失语向才参考外部 override
                val storedSrc = SpokenLanguage.fromCodeOrNull(u.sourceLang)
                val segSrc = storedSrc ?: overrideSourceLang
                val storedDst = SpokenLanguage.fromCodeOrNull(u.targetLang)
                val segDst = storedDst ?: overrideTargetLang ?: fallbackTarget
                val shouldSkipSameLang: Boolean
                val effectiveTarget: SpokenLanguage
                if (segSrc != null) {
                    val route = TrilingualLanguageRouter.resolveTranslationDecision(u.danishCorrected, segSrc, segDst)
                    shouldSkipSameLang = route.shouldSkipSameLang
                    effectiveTarget = route.effectiveTarget
                } else {
                    shouldSkipSameLang = false
                    effectiveTarget = segDst
                }

                if (shouldSkipSameLang) {
                    store.upsertUtterance(u.copy(translationState = TranslationStates.SAME_LANG, failureReason = null))
                    translatedUtterances++
                    rateLimiter.recordDispatch(nowMs())
                } else {
                    val translated = try {
                        translator.translate(u.danishCorrected, segSrc, effectiveTarget)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        failedTranslations++
                        store.upsertUtterance(
                            u.copy(
                                translationState = TranslationStates.PENDING,
                                failureReason = "TRANSLATE_FAILED: ${t.message ?: t.javaClass.simpleName}"
                            )
                        )
                        rateLimiter.recordDispatch(nowMs())
                        continue
                    }
                    rateLimiter.recordDispatch(nowMs())
                    if (!shouldContinue() || currentTier() == ThermalTier.L3_SEVERE) {
                        pausedForThermal = true
                        break
                    }
                    if (!translated.isNullOrBlank()) {
                        store.upsertUtterance(
                            u.copy(
                                chineseTranslation = translated,
                                translationState = TranslationStates.DONE,
                                failureReason = null
                            )
                        )
                        translatedUtterances++
                    } else {
                        failedTranslations++
                        store.upsertUtterance(
                            u.copy(
                                translationState = TranslationStates.PENDING,
                                failureReason = "TRANSLATE_EMPTY"
                            )
                        )
                    }
                }
            }
        }

        // 严格重算真实待处理总数（区间 + 语句），禁止在仍有未完成区间时清零
        val remaining = store.countPendingAudioRanges(sessionId) + store.listPendingUtterances(sessionId).size
        store.updatePendingCatchUpCount(sessionId, remaining)

        return PendingCatchUpSummary(
            decodedRanges = decodedRanges,
            blankOrFailedRanges = blankOrFailedRanges,
            deferredRanges = deferredRanges,
            partialSplitRanges = partialSplitRanges,
            translatedUtterances = translatedUtterances,
            failedTranslations = failedTranslations,
            remainingPending = remaining,
            pausedForThermal = pausedForThermal
        )
    }

    private fun makeWindowRange(
        range: PendingAudioRangeEntity,
        winStart: Long,
        winEnd: Long
    ): PendingAudioRangeEntity {
        val winStartMs = (range.startMs + ((winStart - range.startSample) * 1_000L) / sampleRate.toLong()).coerceAtLeast(0L)
        val winEndMs = AudioSegmentBounds.safeEndMs(
            winStartMs,
            (range.startMs + ((winEnd - range.startSample) * 1_000L) / sampleRate.toLong()).coerceAtLeast(0L),
            minDurationMs = 1L
        )
        return range.copy(
            startSample = winStart,
            endSample = winEnd,
            startMs = winStartMs,
            endMs = winEndMs
        )
    }

    private suspend fun persistChildRangeIdempotent(child: PendingAudioRangeEntity): Boolean {
        val existing = store.getPendingAudioRangeById(child.id)
        if (existing != null &&
            existing.sessionId == child.sessionId &&
            existing.startSample == child.startSample &&
            existing.endSample == child.endSample
        ) {
            return true
        }
        return store.insertChildRange(child).isPersisted
    }

    private suspend fun persistUnavailableWindowGap(
        sessionId: String,
        parentRange: PendingAudioRangeEntity,
        winStart: Long,
        winEnd: Long,
        reasonStr: String,
        segSrc: SpokenLanguage?,
        segDst: SpokenLanguage?,
        asrKind: ActiveAsrKind?,
        nowMs: () -> Long
    ): Boolean {
        val gapReason = if (reasonStr.startsWith("RECORDED_LOSS_GAP:")) {
            reasonStr.removePrefix("RECORDED_LOSS_GAP:").ifBlank { PendingAudioReasons.AUDIO_GAP_MISSING }
        } else {
            PendingAudioReasons.AUDIO_GAP_MISSING
        }
        val gapId = "gap_sub_${parentRange.id}_${winStart}_${winEnd}"
        val sMs = (winStart * 1_000L) / sampleRate.toLong()
        val eMs = (winEnd * 1_000L) / sampleRate.toLong()
        return persistChildRangeIdempotent(
            PendingAudioRangeEntity(
                id = gapId,
                sessionId = sessionId,
                seqIndex = parentRange.seqIndex,
                startSample = winStart,
                endSample = winEnd,
                startMs = sMs,
                endMs = eMs,
                sourceLang = segSrc?.code,
                targetLang = segDst?.code,
                asrEngine = asrKind?.name,
                reason = gapReason,
                processingState = ProcessingStates.BLANK_OR_FAILED,
                failureReason = reasonStr,
                createdAt = nowMs(),
                updatedAt = nowMs()
            )
        )
    }

    /**
     * S01 / T01 严格进展保护：返回 `true`（拆分成功）、`false`（持久化失败可重试）、`null`（无进展或达最大深度已终止）。
     */
    private suspend fun persistPartialSplitForWindow(
        sessionId: String,
        parentRange: PendingAudioRangeEntity,
        winStart: Long,
        winEnd: Long,
        loaded: LoadedRangeAudio.Partial,
        segSrc: SpokenLanguage?,
        segDst: SpokenLanguage?,
        asrKind: ActiveAsrKind?,
        nowMs: () -> Long,
        markParentIfSingleWindow: Boolean
    ): Boolean? {
        val parentLen = parentRange.endSample - parentRange.startSample
        val winLen = winEnd - winStart
        val splitDepth = parentRange.id.split("rng_sub_").size - 1
        val validMissing = loaded.missing.mapNotNull { m ->
            val s = maxOf(m.startSample, winStart)
            val e = minOf(m.endSample, winEnd)
            if (e > s) SampleSpan(s, e, m.reason) else null
        }
        val validAvailable = loaded.available.filter {
            it.startSample >= winStart &&
                it.endSample <= winEnd &&
                it.endSample > it.startSample &&
                (it.endSample - it.startSample) < parentLen &&
                (validMissing.isNotEmpty() || (it.endSample - it.startSample) < winLen)
        }
        if (splitDepth >= MAX_PARTIAL_SPLIT_DEPTH || (validAvailable.isEmpty() && validMissing.isEmpty())) {
            if (markParentIfSingleWindow) {
                store.updatePendingAudioRangeState(
                    id = parentRange.id,
                    state = ProcessingStates.BLANK_OR_FAILED,
                    failureReason = PARTIAL_NO_PROGRESS_REASON
                )
            }
            return null
        }
        var allPersisted = true
        var childIdx = 0
        for (slice in validAvailable) {
            val subId = "rng_sub_${parentRange.id}_${slice.startSample}_${slice.endSample}"
            if (subId == parentRange.id) {
                if (markParentIfSingleWindow) {
                    store.updatePendingAudioRangeState(
                        id = parentRange.id,
                        state = ProcessingStates.BLANK_OR_FAILED,
                        failureReason = PARTIAL_NO_PROGRESS_REASON
                    )
                }
                return null
            }
            val ok = persistChildRangeIdempotent(
                PendingAudioRangeEntity(
                    id = subId,
                    sessionId = sessionId,
                    seqIndex = parentRange.seqIndex,
                    startSample = slice.startSample,
                    endSample = slice.endSample,
                    startMs = (slice.startSample * 1000L) / sampleRate,
                    endMs = AudioSegmentBounds.safeEndMs(
                        (slice.startSample * 1000L) / sampleRate,
                        (slice.endSample * 1000L) / sampleRate,
                        minDurationMs = 1L
                    ),
                    sourceLang = segSrc?.code,
                    targetLang = segDst?.code,
                    asrEngine = asrKind?.name,
                    reason = parentRange.reason,
                    processingState = ProcessingStates.PENDING_AUDIO,
                    failureReason = null,
                    createdAt = nowMs() + childIdx,
                    updatedAt = nowMs() + childIdx
                )
            )
            if (!ok) {
                allPersisted = false
                break
            }
            childIdx++
        }
        if (allPersisted) {
            for (miss in validMissing) {
                val missId = "gap_sub_${parentRange.id}_${miss.startSample}_${miss.endSample}"
                val ok = persistChildRangeIdempotent(
                    PendingAudioRangeEntity(
                        id = missId,
                        sessionId = sessionId,
                        seqIndex = parentRange.seqIndex,
                        startSample = miss.startSample,
                        endSample = miss.endSample,
                        startMs = (miss.startSample * 1000L) / sampleRate,
                        endMs = (miss.endSample * 1000L) / sampleRate,
                        sourceLang = segSrc?.code,
                        targetLang = segDst?.code,
                        asrEngine = asrKind?.name,
                        reason = miss.reason,
                        processingState = ProcessingStates.BLANK_OR_FAILED,
                        failureReason = miss.reason,
                        createdAt = nowMs() + childIdx,
                        updatedAt = nowMs() + childIdx
                    )
                )
                if (!ok) {
                    allPersisted = false
                    break
                }
                childIdx++
            }
        }
        if (markParentIfSingleWindow) {
            if (allPersisted) {
                store.updatePendingAudioRangeState(
                    id = parentRange.id,
                    state = ProcessingStates.BLANK_OR_FAILED,
                    failureReason = SPLIT_PARTIAL_REASON
                )
            } else {
                store.updatePendingAudioRangeState(
                    id = parentRange.id,
                    state = ProcessingStates.PENDING_AUDIO,
                    failureReason = PARTIAL_SPLIT_PERSIST_FAILED_REASON
                )
            }
        }
        return allPersisted
    }

    companion object {
        const val UNKNOWN_SOURCE_LANG_REASON = "UNKNOWN_SOURCE_LANG_REQUIRES_USER"
        const val PAUSED_FOR_THERMAL_REASON = "PAUSED_FOR_THERMAL"
        const val SPLIT_PARTIAL_REASON = "SPLIT_PARTIAL_COVERAGE"
        const val PARTIAL_SPLIT_PERSIST_FAILED_REASON = "PARTIAL_SPLIT_PERSIST_FAILED"
        const val PARTIAL_NO_PROGRESS_REASON = "PARTIAL_NO_PROGRESS"
        const val SILENCE_NO_SPEECH_REASON = "SILENCE_NO_SPEECH"
        const val RECOVERY_NEEDS_VAD_SCREEN_REASON = "RECOVERY_NEEDS_VAD_SCREEN"
        const val RECOVERY_SHORT_NEEDS_VAD_SCREEN_REASON = "RECOVERY_SHORT_NEEDS_VAD_SCREEN"
        const val SHORT_TOO_SHORT_FOR_STANDALONE_ASR_REASON = "SHORT_TOO_SHORT_FOR_STANDALONE_ASR"
        const val SHORT_DUPLICATE_ADJACENT_REASON = "SHORT_DUPLICATE_ADJACENT_UTTERANCE"
        const val SHORT_BLANK_ASR_REASON = "SHORT_BELOW_STANDALONE_ASR_BLANK"
        const val SUB_MS_TIMESTAMP_ROUNDING_REASON = "SUB_MS_TIMESTAMP_ROUNDING"
        /** Silero VAD 固定单帧长度（512 样本 = 32 ms @ 16 kHz），非产品阈值。 */
        const val MIN_VAD_FRAME_SAMPLES = 512
        /** 短未对账区间（< 200 ms）在同语种无缺口相邻边界内允许的最大辅助上下文扩窗（工程实现参数，250 ms @ 16 kHz）。 */
        const val DEFAULT_SHORT_CONTEXT_PAD_SAMPLES = 4_000L
        const val MAX_PARTIAL_SPLIT_DEPTH = 16
    }
}
