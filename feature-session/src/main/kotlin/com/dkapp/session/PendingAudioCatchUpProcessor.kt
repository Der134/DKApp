package com.dkapp.session

import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.repo.PendingRangePersistResult
import com.dkapp.data.repo.SampleSpan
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

    fun hasEligible(predicate: (CatchUpRequest) -> Boolean): Boolean = synchronized(lock) {
        queue.values.any(predicate)
    }

    fun hasPending(sessionId: String): Boolean = synchronized(lock) { sessionId in queue }

    fun size(): Int = synchronized(lock) { queue.size }

    fun clear() {
        synchronized(lock) { queue.clear() }
    }
}

/**
 * 统一待处理音频区间（`THERMAL_L3` / `RECOVERY` / `STOP_BACKLOG` / `FRAME_QUEUE_DROP` / `ENGINE_SWITCH_DEFERRED`）
 * 与待译语句的幂等、限速、温控可中断、严格语言隔离补处理引擎（纯 Kotlin，JVM 可测）。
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

                // R04：严禁 override 覆盖已可靠保存的语向；仅对确实缺失语向的区间生效
                val storedSrc = SpokenLanguage.fromCodeOrNull(range.sourceLang)
                val segSrc = storedSrc ?: explicitRangeOverrides[range.id]?.first ?: overrideSourceLang
                val storedDst = SpokenLanguage.fromCodeOrNull(range.targetLang)
                val needsSpeechScreen = range.reason == PendingAudioReasons.RECOVERY_UNVERIFIED ||
                    range.failureReason == RECOVERY_NEEDS_VAD_SCREEN_REASON
                var preloaded: LoadedRangeAudio? = null

                if (segSrc == null) {
                    if (needsSpeechScreen) {
                        when (val loaded = loader.loadRangeAudio(sessionId, range)) {
                            LoadedRangeAudio.PendingFinalization -> {
                                deferredRanges++
                                continue
                            }
                            is LoadedRangeAudio.RetryableError -> {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.PENDING_AUDIO,
                                    failureReason = "RETRYABLE_READ_ERROR: ${loaded.reason}"
                                )
                                deferredRanges++
                                continue
                            }
                            is LoadedRangeAudio.Unavailable -> {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.BLANK_OR_FAILED,
                                    failureReason = loaded.reason
                                )
                                blankOrFailedRanges++
                                continue
                            }
                            is LoadedRangeAudio.Partial -> {
                                val splitOk = persistPartialSplit(
                                    sessionId = sessionId,
                                    range = range,
                                    loaded = loaded,
                                    segSrc = null,
                                    segDst = storedDst,
                                    asrKind = null,
                                    nowMs = nowMs
                                )
                                if (splitOk == true) partialSplitRanges++
                                else if (splitOk == null) blankOrFailedRanges++
                                else deferredRanges++
                                continue
                            }
                            is LoadedRangeAudio.Ready -> {
                                val hasSpeech = try {
                                    decoder.containsSpeech(loaded.samples)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    null
                                }
                                if (hasSpeech == false) {
                                    store.updatePendingAudioRangeState(
                                        id = range.id,
                                        state = ProcessingStates.BLANK_OR_FAILED,
                                        failureReason = SILENCE_NO_SPEECH_REASON
                                    )
                                    blankOrFailedRanges++
                                    continue
                                }
                                preloaded = loaded
                            }
                        }
                    }
                    store.updatePendingAudioRangeState(
                        id = range.id,
                        state = ProcessingStates.PENDING_AUDIO,
                        failureReason = UNKNOWN_SOURCE_LANG_REASON
                    )
                    deferredRanges++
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

                val loaded = preloaded ?: loader.loadRangeAudio(sessionId, range)
                when (loaded) {
                    LoadedRangeAudio.PendingFinalization -> {
                        deferredRanges++
                        continue
                    }
                    is LoadedRangeAudio.RetryableError -> {
                        store.updatePendingAudioRangeState(
                            id = range.id,
                            state = ProcessingStates.PENDING_AUDIO,
                            failureReason = "RETRYABLE_READ_ERROR: ${loaded.reason}"
                        )
                        deferredRanges++
                        continue
                    }
                    is LoadedRangeAudio.Unavailable -> {
                        store.updatePendingAudioRangeState(
                            id = range.id,
                            state = ProcessingStates.BLANK_OR_FAILED,
                            failureReason = loaded.reason
                        )
                        blankOrFailedRanges++
                        continue
                    }
                    is LoadedRangeAudio.Partial -> {
                        val splitOk = persistPartialSplit(
                            sessionId = sessionId,
                            range = range,
                            loaded = loaded,
                            segSrc = segSrc,
                            segDst = segDst,
                            asrKind = asrKind,
                            nowMs = nowMs
                        )
                        if (splitOk == true) partialSplitRanges++
                        else if (splitOk == null) blankOrFailedRanges++
                        else deferredRanges++
                        continue
                    }
                    is LoadedRangeAudio.Ready -> {
                        val samples = loaded.samples
                        if (samples.isEmpty()) {
                            store.updatePendingAudioRangeState(
                                id = range.id,
                                state = ProcessingStates.BLANK_OR_FAILED,
                                failureReason = "EMPTY_AUDIO"
                            )
                            blankOrFailedRanges++
                            continue
                        }
                        if (needsSpeechScreen) {
                            val hasSpeech = try {
                                decoder.containsSpeech(samples)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                null
                            }
                            if (hasSpeech == false) {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.BLANK_OR_FAILED,
                                    failureReason = SILENCE_NO_SPEECH_REASON
                                )
                                blankOrFailedRanges++
                                continue
                            }
                        }

                        val chunkSize = maxChunkSamples.coerceAtLeast(1_600)
                        var offset = 0
                        var chunkIdx = 0
                        var emittedCount = 0
                        var interrupted = false
                        var decodeError: String? = null

                        while (offset < samples.size) {
                            if (!shouldContinue() || currentTier() == ThermalTier.L3_SEVERE) {
                                interrupted = true
                                break
                            }
                            val uttId = "utt_rng_${range.id}_%04d".format(chunkIdx)
                            val end = minOf(samples.size, offset + chunkSize)
                            // R04 幂等保护：已完成/已修订的块绝不重复解码或覆盖用户修订
                            val existing = store.getUtteranceById(uttId)
                            if (existing != null && existing.sessionId == sessionId &&
                                existing.processingState == ProcessingStates.COMMITTED
                            ) {
                                emittedCount++
                                offset = end
                                chunkIdx++
                                continue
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

                            val chunk = if (offset == 0 && end == samples.size) {
                                samples
                            } else {
                                samples.copyOfRange(offset, end)
                            }
                            val out = try {
                                decoder.decode(asrKind, segSrc, chunk)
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
                            if (rawText.isNotEmpty()) {
                                val corrText = if (segSrc == SpokenLanguage.DA) correctDanish(rawText) else rawText
                                val entities = if (segSrc == SpokenLanguage.DA) extractDanishEntities(corrText) else emptyList()
                                val route = TrilingualLanguageRouter.resolveTranslationDecision(corrText, segSrc, segDst)
                                val chunkStartMs = range.startMs + (offset.toLong() * 1000L) / sampleRate
                                val chunkEndMs = AudioSegmentBounds.safeEndMs(
                                    chunkStartMs,
                                    range.startMs + (end.toLong() * 1000L) / sampleRate
                                )
                                store.upsertUtterance(
                                    UtteranceEntity(
                                        id = uttId,
                                        sessionId = sessionId,
                                        seqIndex = range.seqIndex,
                                        startMs = chunkStartMs,
                                        endMs = chunkEndMs,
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
                            offset = end
                            chunkIdx++
                        }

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
                            emittedCount > 0 -> {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.COMMITTED,
                                    failureReason = null
                                )
                                decodedRanges++
                            }
                            else -> {
                                store.updatePendingAudioRangeState(
                                    id = range.id,
                                    state = ProcessingStates.BLANK_OR_FAILED,
                                    failureReason = "BLANK_ASR"
                                )
                                blankOrFailedRanges++
                            }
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

    /**
     * S01 严格进展保护：返回 `true`（拆分成功）、`false`（持久化失败可重试）、`null`（无进展或达最大深度已终止）。
     */
    private suspend fun persistPartialSplit(
        sessionId: String,
        range: PendingAudioRangeEntity,
        loaded: LoadedRangeAudio.Partial,
        segSrc: SpokenLanguage?,
        segDst: SpokenLanguage?,
        asrKind: ActiveAsrKind?,
        nowMs: () -> Long
    ): Boolean? {
        val parentLen = range.endSample - range.startSample
        val splitDepth = range.id.split("rng_sub_").size - 1
        val validAvailable = loaded.available.filter {
            it.startSample >= range.startSample &&
                it.endSample <= range.endSample &&
                it.endSample > it.startSample &&
                (it.endSample - it.startSample) < parentLen
        }
        val validMissing = loaded.missing.mapNotNull { m ->
            val s = maxOf(m.startSample, range.startSample)
            val e = minOf(m.endSample, range.endSample)
            if (e > s) SampleSpan(s, e, m.reason) else null
        }
        if (splitDepth >= MAX_PARTIAL_SPLIT_DEPTH || (validAvailable.isEmpty() && validMissing.isEmpty())) {
            store.updatePendingAudioRangeState(
                id = range.id,
                state = ProcessingStates.BLANK_OR_FAILED,
                failureReason = PARTIAL_NO_PROGRESS_REASON
            )
            return null
        }
        var allPersisted = true
        var childIdx = 0
        for (slice in validAvailable) {
            val subId = "rng_sub_${range.id}_${slice.startSample}_${slice.endSample}"
            if (subId == range.id) {
                store.updatePendingAudioRangeState(
                    id = range.id,
                    state = ProcessingStates.BLANK_OR_FAILED,
                    failureReason = PARTIAL_NO_PROGRESS_REASON
                )
                return null
            }
            val pr = store.insertChildRange(
                PendingAudioRangeEntity(
                    id = subId,
                    sessionId = sessionId,
                    seqIndex = range.seqIndex,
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
                    reason = range.reason,
                    processingState = ProcessingStates.PENDING_AUDIO,
                    failureReason = null,
                    createdAt = nowMs() + childIdx,
                    updatedAt = nowMs() + childIdx
                )
            )
            if (!pr.isPersisted) {
                allPersisted = false
                break
            }
            childIdx++
        }
        if (allPersisted) {
            for (miss in validMissing) {
                val missId = "gap_sub_${range.id}_${miss.startSample}_${miss.endSample}"
                val pr = store.insertChildRange(
                    PendingAudioRangeEntity(
                        id = missId,
                        sessionId = sessionId,
                        seqIndex = range.seqIndex,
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
                if (!pr.isPersisted) {
                    allPersisted = false
                    break
                }
                childIdx++
            }
        }
        return if (allPersisted) {
            store.updatePendingAudioRangeState(
                id = range.id,
                state = ProcessingStates.BLANK_OR_FAILED,
                failureReason = SPLIT_PARTIAL_REASON
            )
            true
        } else {
            store.updatePendingAudioRangeState(
                id = range.id,
                state = ProcessingStates.PENDING_AUDIO,
                failureReason = PARTIAL_SPLIT_PERSIST_FAILED_REASON
            )
            false
        }
    }

    companion object {
        const val UNKNOWN_SOURCE_LANG_REASON = "UNKNOWN_SOURCE_LANG_REQUIRES_USER"
        const val PAUSED_FOR_THERMAL_REASON = "PAUSED_FOR_THERMAL"
        const val SPLIT_PARTIAL_REASON = "SPLIT_PARTIAL_COVERAGE"
        const val PARTIAL_SPLIT_PERSIST_FAILED_REASON = "PARTIAL_SPLIT_PERSIST_FAILED"
        const val PARTIAL_NO_PROGRESS_REASON = "PARTIAL_NO_PROGRESS"
        const val SILENCE_NO_SPEECH_REASON = "SILENCE_NO_SPEECH"
        const val RECOVERY_NEEDS_VAD_SCREEN_REASON = "RECOVERY_NEEDS_VAD_SCREEN"
        const val MAX_PARTIAL_SPLIT_DEPTH = 16
    }
}
