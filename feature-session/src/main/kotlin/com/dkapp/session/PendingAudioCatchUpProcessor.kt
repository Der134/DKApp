package com.dkapp.session

import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.TrilingualLanguageRouter
import com.dkapp.nlp.DanishEntity

internal sealed class LoadedRangeAudio {
    data class Ready(val samples: FloatArray) : LoadedRangeAudio()
    data object PendingFinalization : LoadedRangeAudio()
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
    suspend fun upsertUtterance(utterance: UtteranceEntity)
    suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>)
    suspend fun updatePendingCatchUpCount(sessionId: String, count: Int)
}

internal interface PendingAudioLoader {
    suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio
}

internal interface PendingAudioDecoder {
    fun canDecodeNow(asrKind: ActiveAsrKind): Boolean
    suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput
}

internal interface PendingTextTranslator {
    suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String?
}

internal data class PendingCatchUpSummary(
    val decodedRanges: Int = 0,
    val blankOrFailedRanges: Int = 0,
    val deferredRanges: Int = 0,
    val translatedUtterances: Int = 0,
    val remainingPending: Int = 0,
    val pausedForThermal: Boolean = false
)

/**
 * 统一待处理音频区间（`THERMAL_L3` / `RECOVERY` / `STOP_BACKLOG` / `FRAME_QUEUE_DROP` / `ENGINE_SWITCH_DEFERRED`）
 * 与待译语句的幂等、限速、温控可中断补处理引擎（纯 Kotlin，JVM 可测）。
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
        var translatedUtterances = 0
        var pausedForThermal = false

        // 阶段 A：补识别待处理音频区间
        val pendingRanges = store.listPendingAudioRanges(sessionId)
        for (range in pendingRanges) {
            if (!shouldContinue() || currentTier() == ThermalTier.L3_SEVERE) {
                pausedForThermal = true
                break
            }

            // D04：缺失可靠语向的恢复区间必须保持 PENDING 等待用户明确指定，严禁臆断为 DA
            val segSrc = overrideSourceLang ?: SpokenLanguage.fromCodeOrNull(range.sourceLang)
            if (segSrc == null) {
                store.updatePendingAudioRangeState(
                    id = range.id,
                    state = ProcessingStates.PENDING_AUDIO,
                    failureReason = UNKNOWN_SOURCE_LANG_REASON
                )
                deferredRanges++
                continue
            }
            val segDst = overrideTargetLang ?: SpokenLanguage.fromCodeOrNull(range.targetLang) ?: fallbackTarget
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

            when (val loaded = loader.loadRangeAudio(sessionId, range)) {
                LoadedRangeAudio.PendingFinalization -> {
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

                        val end = minOf(samples.size, offset + chunkSize)
                        val chunk = if (offset == 0 && end == samples.size) {
                            samples
                        } else {
                            samples.copyOfRange(offset, end)
                        }
                        val out = runCatching {
                            decoder.decode(asrKind, segSrc, chunk)
                        }.getOrElse { t ->
                            decodeError = t.message ?: t.javaClass.simpleName
                            break
                        }
                        rateLimiter.recordDispatch(nowMs())

                        val rawText = out.text.trim()
                        if (rawText.isNotEmpty()) {
                            val corrText = if (segSrc == SpokenLanguage.DA) correctDanish(rawText) else rawText
                            val entities = if (segSrc == SpokenLanguage.DA) extractDanishEntities(corrText) else emptyList()
                            val route = TrilingualLanguageRouter.resolveTranslationDecision(corrText, segSrc, segDst)
                            val uttId = "utt_rng_${range.id}_$chunkIdx"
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

        // 阶段 B：补译待译语句（含阶段 A 新产出的 PENDING 语句）
        if (!pausedForThermal) {
            val pendingUtts = store.listPendingUtterances(sessionId)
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

                // D04：严格读取逐句语向，缺失语向保留 null，不猜测为 DA
                val segSrc = overrideSourceLang ?: SpokenLanguage.fromCodeOrNull(u.sourceLang)
                val segDst = overrideTargetLang ?: SpokenLanguage.fromCodeOrNull(u.targetLang) ?: fallbackTarget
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
                    store.upsertUtterance(u.copy(translationState = TranslationStates.SAME_LANG))
                    translatedUtterances++
                    rateLimiter.recordDispatch(nowMs())
                } else {
                    val translated = translator.translate(u.danishCorrected, segSrc, effectiveTarget)
                    rateLimiter.recordDispatch(nowMs())
                    if (!translated.isNullOrBlank()) {
                        store.upsertUtterance(
                            u.copy(
                                chineseTranslation = translated,
                                translationState = TranslationStates.DONE
                            )
                        )
                        translatedUtterances++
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
            translatedUtterances = translatedUtterances,
            remainingPending = remaining,
            pausedForThermal = pausedForThermal
        )
    }

    companion object {
        const val UNKNOWN_SOURCE_LANG_REASON = "UNKNOWN_SOURCE_LANG_REQUIRES_USER"
        const val PAUSED_FOR_THERMAL_REASON = "PAUSED_FOR_THERMAL"
    }
}
