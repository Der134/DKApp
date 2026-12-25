package com.dkapp.session

import android.content.Context
import android.net.Uri
import com.dkapp.asr.AsrDecodeResult
import com.dkapp.asr.CamppSpeakerEngine
import com.dkapp.asr.Parakeet110mFp32AsrEngine
import com.dkapp.asr.PianissimoAsrEngine
import com.dkapp.asr.SenseVoiceAsrEngine
import com.dkapp.asr.SileroVadEngine
import com.dkapp.asr.SpeakerClusteringEngine
import com.dkapp.asr.VadSegment
import com.dkapp.asr.XAsrStreamingEngine
import com.dkapp.audio.AudioFileImportDecoder
import com.dkapp.audio.ImportedAudioAsset
import com.dkapp.data.db.RecoveryStates
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.model.ModelSlot
import com.dkapp.data.prefs.AppPreferences
import com.dkapp.data.repo.SessionRepository
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.ClockReviewRequired
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.EngineOwner
import com.dkapp.mt.HyMt3Engine
import com.dkapp.mt.MtGlossaryPair
import com.dkapp.mt.MtTranslationResult
import com.dkapp.mt.NumberReviewRequired
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.TranslationReviewRequired
import com.dkapp.mt.TrilingualLanguageRouter
import com.dkapp.mt.WeekReviewRequired
import com.dkapp.nlp.DanishEntity
import com.dkapp.nlp.DanishEntityEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.util.UUID

data class AudioImportProgress(
    val isRunning: Boolean = false,
    val sessionId: String? = null,
    val completedSegments: Int = 0,
    val totalSegments: Int = 0,
    val statusMessage: String = "",
    val errorMessage: String? = null,
    val lastResult: AudioFileImportResult? = null
)

data class AudioFileImportResult(
    val sessionId: String,
    val title: String,
    val audioPath: String,
    val audioSha256: String,
    val durationMs: Long,
    val asrEngine: String,
    val segmentCount: Int,
    val utteranceCount: Int,
    val translatedOkCount: Int,
    val reviewRequiredCount: Int,
    val failedCount: Int,
    val emptyAsrCount: Int
)

interface AudioImportVadSegmenter {
    suspend fun detect(samples: FloatArray, sampleRate: Int): List<VadSegment>
}

interface AudioImportAsrDecoder {
    suspend fun decode(kind: ActiveAsrKind, samples: FloatArray, sampleRate: Int, threads: Int): AsrDecodeResult
}

interface AudioImportMtTranslator {
    suspend fun translate(
        sourceText: String,
        targetLang: String,
        sourceLang: SpokenLanguage,
        glossary: List<MtGlossaryPair>,
        cacheSessionId: String
    ): MtTranslationResult
}

interface AudioImportSpeakerExtractor {
    suspend fun extractEmbedding(samples: FloatArray, sampleRate: Int): FloatArray?
}

interface AudioImportPersistence {
    suspend fun createImportedSession(
        sessionId: String,
        audioFile: File,
        audioSha256Hex: String,
        durationMs: Long,
        title: String,
        sourceLang: String,
        targetLang: String,
        glossarySnapshotJson: String,
        originalFileName: String
    )
    suspend fun upsertSpeaker(speaker: SpeakerEntity)
    suspend fun upsertUtterance(utterance: UtteranceEntity)
    suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>)
    suspend fun listDefaultGlossaryPairs(): List<MtGlossaryPair>
    suspend fun finishImportedSession(sessionId: String, durationMs: Long)
}

internal fun safeDeleteUnreferencedCopy(file: File, recordingsDir: File): Boolean {
    return runCatching {
        if (!file.name.startsWith("imported_")) return false
        val path = file.toPath()
        if (Files.isSymbolicLink(path)) return false
        val expectedDir = recordingsDir.canonicalFile
        val actualParent = file.canonicalFile.parentFile ?: return false
        if (actualParent != expectedDir) return false
        if (!file.exists() || !file.isFile) return false
        file.delete()
    }.getOrDefault(false)
}

internal suspend fun ensureImportSessionIdAvailable(
    sessionId: String,
    hasOverride: Boolean,
    sessionExists: suspend (String) -> Boolean
) {
    if (hasOverride && sessionExists(sessionId)) {
        throw IllegalArgumentException("Session already exists: $sessionId")
    }
}

internal suspend fun handleImportedSessionAbort(
    sessionId: String,
    sessionCreated: Boolean,
    utteranceCount: Int,
    getSessionExists: suspend (String) -> Boolean,
    deleteSession: suspend (String) -> Unit,
    markRecoveryFailed: suspend (String) -> Unit,
    deleteUnreferencedCopy: () -> Boolean,
    getPersistedUtteranceCount: (suspend (String) -> Int)? = null,
    deleteImportMetadata: (() -> Boolean)? = null
) {
    val existsRes = runCatching { getSessionExists(sessionId) }
    if (existsRes.isFailure) return
    val exists = existsRes.getOrThrow()

    if (!sessionCreated && !exists) {
        deleteImportMetadata?.invoke()
        deleteUnreferencedCopy()
        return
    }

    if (utteranceCount > 0) {
        if (exists) {
            runCatching { markRecoveryFailed(sessionId) }
        }
        return
    }

    if (exists && getPersistedUtteranceCount != null) {
        val dbCountRes = runCatching { getPersistedUtteranceCount(sessionId) }
        if (dbCountRes.isFailure) {
            runCatching { markRecoveryFailed(sessionId) }
            return
        }
        if (dbCountRes.getOrThrow() > 0) {
            runCatching { markRecoveryFailed(sessionId) }
            return
        }
    }

    if (exists) {
        val deleteRes = runCatching { deleteSession(sessionId) }
        if (deleteRes.isFailure) {
            runCatching { markRecoveryFailed(sessionId) }
            return
        }
    }

    val postDeleteExistsRes = runCatching { getSessionExists(sessionId) }
    if (postDeleteExistsRes.isSuccess && postDeleteExistsRes.getOrThrow() == false) {
        deleteImportMetadata?.invoke()
        deleteUnreferencedCopy()
    }
}

/**
 * C14a 离线音频文件导入转写管线（纯可测核心）：
 * - 解码后音频 SHA-256 指纹 + Silero VAD 分段 + 当前激活丹麦语/三语 ASR（严格互斥）+ CAM++ 聚类 + 实体抽取 + Hy-MT3 翻译 + SQLite 全量落盘；
 * - 严格保留 ClockReviewRequired / WeekReviewRequired 守卫，绝不放宽歧义校验。
 */
class AudioFileImportProcessor(
    private val arbiter: EngineExclusiveArbiter,
    private val vadSegmenter: AudioImportVadSegmenter,
    private val asrDecoder: AudioImportAsrDecoder,
    private val mtTranslator: AudioImportMtTranslator,
    private val speakerExtractor: AudioImportSpeakerExtractor?,
    private val persistence: AudioImportPersistence,
    private val entityExtractor: (String) -> List<DanishEntity> = { DanishEntityEngine.extractEntities(it) },
    private val prepareEngines: suspend (ActiveAsrKind) -> Unit = {},
    private val releaseEngines: suspend () -> Unit = {},
    private val onImportAborted: suspend (sessionId: String, sessionCreated: Boolean, utteranceCount: Int) -> Unit = { _, _, _ -> }
) {
    suspend fun processAsset(
        sessionId: String,
        asset: ImportedAudioAsset,
        activeAsrKind: ActiveAsrKind,
        sourceLang: SpokenLanguage,
        targetLang: SpokenLanguage,
        asrThreads: Int,
        title: String? = null,
        glossaryOverride: List<MtGlossaryPair>? = null,
        onProgress: (AudioImportProgress) -> Unit = {}
    ): AudioFileImportResult {
        val finalTitle: String
        val normSrc: SpokenLanguage
        val normDst: SpokenLanguage
        val glossary: List<MtGlossaryPair>
        val glossaryJson: String
        try {
            finalTitle = title?.trim()?.takeIf { it.isNotEmpty() }
                ?: asset.originalDisplayName.substringBeforeLast('.').ifBlank { "导入音频" }
            val normalizedPair = TrilingualLanguageRouter.normalizePair(sourceLang, targetLang)
            normSrc = normalizedPair.first
            normDst = normalizedPair.second
            glossary = glossaryOverride ?: persistence.listDefaultGlossaryPairs()
            glossaryJson = buildGlossarySnapshotJson(glossary)
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                runCatching { onImportAborted(sessionId, false, 0) }
            }
            throw t
        }

        val lease = arbiter.tryAcquire(EngineOwner.CATCH_UP)
        if (lease == null) {
            withContext(NonCancellable) {
                runCatching { onImportAborted(sessionId, false, 0) }
            }
            throw IllegalStateException("当前有录音、补处理、7B 精校或压测正在使用引擎，请稍后再导入音频")
        }

        var enginesPrepared = false
        var sessionCreated = false
        var utteranceCount = 0
        try {
            val tracker = SpeakerClusteringEngine.OnlineTracker()
            val seenSpeakers = linkedSetOf<String>()

            var translatedOk = 0
            var reviewRequired = 0
            var failedCount = 0
            var emptyAsrCount = 0
            var maxEndMs = asset.decodedAudio.durationMs
            var segmentCount = 0

            onProgress(
                AudioImportProgress(
                    isRunning = true,
                    sessionId = sessionId,
                    statusMessage = "准备离线引擎..."
                )
            )
            enginesPrepared = true
            prepareEngines(activeAsrKind)

            persistence.createImportedSession(
                sessionId = sessionId,
                audioFile = asset.file,
                audioSha256Hex = asset.sha256Hex,
                durationMs = asset.decodedAudio.durationMs,
                title = finalTitle,
                sourceLang = normSrc.code,
                targetLang = normDst.code,
                glossarySnapshotJson = glossaryJson,
                originalFileName = asset.originalDisplayName
            )
            sessionCreated = true

            val segments = vadSegmenter.detect(asset.decodedAudio.samples, asset.decodedAudio.sampleRate)
            segmentCount = segments.size
            onProgress(
                AudioImportProgress(
                    isRunning = true,
                    sessionId = sessionId,
                    completedSegments = 0,
                    totalSegments = segmentCount,
                    statusMessage = "检测到 $segmentCount 个语音段，开始离线转写..."
                )
            )

            for ((segIdx, seg) in segments.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (arbiter.hasLiveReservation()) {
                    throw CancellationException("实时录音已请求抢占，停止音频文件导入")
                }

                val asrRes = asrDecoder.decode(
                    kind = activeAsrKind,
                    samples = seg.samples,
                    sampleRate = asset.decodedAudio.sampleRate,
                    threads = asrThreads
                )
                val cleanText = asrRes.text.trim()
                if (cleanText.isEmpty()) {
                    emptyAsrCount++
                    onProgress(
                        AudioImportProgress(
                            isRunning = true,
                            sessionId = sessionId,
                            completedSegments = segIdx + 1,
                            totalSegments = segmentCount,
                            statusMessage = "已处理 ${segIdx + 1}/$segmentCount 段（静音跳过）"
                        )
                    )
                    continue
                }

                val segDurationMs = (seg.endMs - seg.startMs).coerceAtLeast(0L)
                val emb = speakerExtractor?.let { runCatching { it.extractEmbedding(seg.samples, asset.decodedAudio.sampleRate) }.getOrNull() }
                val assign = tracker.assign(emb, durationMs = segDurationMs.coerceAtLeast(800L))
                val clusterId = assign.clusterId
                if (seenSpeakers.add(clusterId)) {
                    persistence.upsertSpeaker(
                        SpeakerEntity(
                            sessionId = sessionId,
                            clusterId = clusterId,
                            displayName = SpeakerClusteringEngine.defaultDisplayName(clusterId),
                            colorHex = SpeakerClusteringEngine.colorForClusterId(clusterId)
                        )
                    )
                }

                val decision = TrilingualLanguageRouter.resolveTranslationDecision(cleanText, normSrc, normDst)
                val effectiveSrc = decision.detectedLanguage
                val effectiveDst = decision.effectiveTarget
                val entities = if (effectiveSrc == SpokenLanguage.DA) {
                    entityExtractor(cleanText)
                } else {
                    emptyList()
                }

                var translated = ""
                var txState: String
                var failureReason: String? = null
                if (decision.shouldSkipSameLang) {
                    txState = TranslationStates.SAME_LANG
                } else {
                    try {
                        val effectiveGlossary = if (effectiveSrc == SpokenLanguage.DA && effectiveDst == SpokenLanguage.ZH) {
                            glossary
                        } else {
                            emptyList()
                        }
                        val mtRes = mtTranslator.translate(
                            sourceText = cleanText,
                            targetLang = effectiveDst.mtTargetName,
                            sourceLang = effectiveSrc,
                            glossary = effectiveGlossary,
                            cacheSessionId = "c14a:$sessionId"
                        )
                        if (mtRes.translatedText.isBlank()) {
                            txState = TranslationStates.FAILED
                            failureReason = "MT_EMPTY"
                            failedCount++
                        } else {
                            translated = mtRes.translatedText
                            txState = TranslationStates.DONE
                            translatedOk++
                        }
                    } catch (rev: ClockReviewRequired) {
                        txState = TranslationStates.PENDING
                        failureReason = rev.reason
                        reviewRequired++
                    } catch (rev: WeekReviewRequired) {
                        txState = TranslationStates.PENDING
                        failureReason = rev.reason
                        reviewRequired++
                    } catch (rev: NumberReviewRequired) {
                        txState = TranslationStates.PENDING
                        failureReason = rev.reason
                        reviewRequired++
                    } catch (rev: TranslationReviewRequired) {
                        txState = TranslationStates.PENDING
                        failureReason = rev.reason
                        reviewRequired++
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        txState = TranslationStates.FAILED
                        failureReason = t.message ?: t.javaClass.simpleName
                        failedCount++
                    }
                }

                val uttId = "${sessionId}_u_${utteranceCount + 1}"
                val embBlob = emb?.takeIf { it.isNotEmpty() }?.let { SpeakerClusteringEngine.floatArrayToBytes(it) }
                persistence.upsertUtterance(
                    UtteranceEntity(
                        id = uttId,
                        sessionId = sessionId,
                        seqIndex = utteranceCount,
                        startMs = seg.startMs,
                        endMs = seg.endMs,
                        speakerClusterId = clusterId,
                        danishRaw = cleanText,
                        danishCorrected = cleanText,
                        chineseTranslation = translated,
                        translationState = txState,
                        avgConfidence = asrRes.estimatedConfidence,
                        isLowConfidence = asrRes.estimatedConfidence < 0.55f,
                        embeddingBlob = embBlob,
                        sourceLang = effectiveSrc.code,
                        targetLang = effectiveDst.code,
                        asrEngine = activeAsrKind.name,
                        failureReason = failureReason
                    )
                )
                utteranceCount++
                if (entities.isNotEmpty()) {
                    persistence.replacePinnedEntities(sessionId, uttId, entities)
                }
                if (seg.endMs > maxEndMs) maxEndMs = seg.endMs

                onProgress(
                    AudioImportProgress(
                        isRunning = true,
                        sessionId = sessionId,
                        completedSegments = segIdx + 1,
                        totalSegments = segmentCount,
                        statusMessage = "已离线转写 ${segIdx + 1}/$segmentCount 段"
                    )
                )
            }

            if (seenSpeakers.isEmpty()) {
                persistence.upsertSpeaker(
                    SpeakerEntity(
                        sessionId = sessionId,
                        clusterId = "A",
                        displayName = SpeakerClusteringEngine.defaultDisplayName("A"),
                        colorHex = SpeakerClusteringEngine.colorForClusterId("A")
                    )
                )
            }
            persistence.finishImportedSession(sessionId, maxEndMs)

            val result = AudioFileImportResult(
                sessionId = sessionId,
                title = finalTitle,
                audioPath = asset.file.absolutePath,
                audioSha256 = asset.sha256Hex,
                durationMs = maxEndMs,
                asrEngine = activeAsrKind.name,
                segmentCount = segmentCount,
                utteranceCount = utteranceCount,
                translatedOkCount = translatedOk,
                reviewRequiredCount = reviewRequired,
                failedCount = failedCount,
                emptyAsrCount = emptyAsrCount
            )
            onProgress(
                AudioImportProgress(
                    isRunning = false,
                    sessionId = sessionId,
                    completedSegments = segmentCount,
                    totalSegments = segmentCount,
                    statusMessage = "完成：$utteranceCount 句（译文 $translatedOk / 待核 $reviewRequired）",
                    lastResult = result
                )
            )
            return result
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                runCatching { onImportAborted(sessionId, sessionCreated, utteranceCount) }
            }
            throw t
        } finally {
            withContext(NonCancellable) {
                if (enginesPrepared) {
                    runCatching { releaseEngines() }
                }
                arbiter.release(lease)
            }
        }
    }

    private fun buildGlossarySnapshotJson(glossary: List<MtGlossaryPair>): String {
        fun escapeJson(s: String): String = buildString(s.length) {
            for (ch in s) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }
        return glossary
            .filter { it.sourceDanish.isNotBlank() && it.targetChinese.isNotBlank() }
            .joinToString(separator = ",", prefix = "[", postfix = "]") { pair ->
                """{"da":"${escapeJson(pair.sourceDanish.trim())}","zh":"${escapeJson(pair.targetChinese.trim())}"}"""
            }
    }
}

/**
 * Android 端 C14a 入口执行器：串联 SAF/本地文件复制解码、四选一 ASR 互斥、CAM++ 与 Hy-MT3。
 */
class AndroidAudioFileImportRunner(
    private val context: Context,
    private val registry: ModelRegistry,
    private val preferences: AppPreferences,
    private val repository: SessionRepository,
    private val vadEngine: SileroVadEngine,
    private val asrEngine: PianissimoAsrEngine,
    private val parakeet110mEngine: Parakeet110mFp32AsrEngine,
    private val xAsrEngine: XAsrStreamingEngine,
    private val senseVoiceEngine: SenseVoiceAsrEngine,
    private val camppEngine: CamppSpeakerEngine,
    private val mtEngine: HyMt3Engine,
    private val engineArbiter: EngineExclusiveArbiter,
    private val onReleaseAuxiliaryEngines: suspend () -> Unit = {},
    private val onSessionImported: (String) -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val _state = MutableStateFlow(AudioImportProgress())
    val state: StateFlow<AudioImportProgress> = _state.asStateFlow()

    suspend fun importFromUri(
        uri: Uri,
        overrideSourceLang: SpokenLanguage? = null,
        overrideTargetLang: SpokenLanguage? = null,
        overrideAsrKind: ActiveAsrKind? = null,
        overrideQuant: String? = null,
        customTitle: String? = null
    ): AudioFileImportResult = withContext(Dispatchers.IO) {
        val sessionId = "imp_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val asset = AudioFileImportDecoder.copyAndDecodeUri(
            context = appContext,
            uri = uri,
            destDir = repository.recordingsDir(),
            sessionId = sessionId
        )
        try {
            runAssetImport(sessionId, asset, overrideSourceLang, overrideTargetLang, overrideAsrKind, overrideQuant, customTitle)
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                cleanupIfUnreferenced(sessionId, asset)
            }
            throw t
        }
    }

    suspend fun importFromLocalFile(
        sourceFile: File,
        overrideSourceLang: SpokenLanguage? = null,
        overrideTargetLang: SpokenLanguage? = null,
        overrideAsrKind: ActiveAsrKind? = null,
        overrideQuant: String? = null,
        customTitle: String? = null,
        sessionIdOverride: String? = null,
        glossaryOverride: List<MtGlossaryPair>? = null
    ): AudioFileImportResult = withContext(Dispatchers.IO) {
        val sessionId = sessionIdOverride?.let(AudioFileImportDecoder::sanitizeSessionToken)
            ?: "imp_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        ensureImportSessionIdAvailable(
            sessionId = sessionId,
            hasOverride = sessionIdOverride != null,
            sessionExists = { id -> repository.getSession(id) != null }
        )
        val asset = AudioFileImportDecoder.copyAndDecodeLocalFile(
            sourceFile = sourceFile,
            destDir = repository.recordingsDir(),
            sessionId = sessionId
        )
        try {
            runAssetImport(
                sessionId = sessionId,
                asset = asset,
                overrideSourceLang = overrideSourceLang,
                overrideTargetLang = overrideTargetLang,
                overrideAsrKind = overrideAsrKind,
                overrideQuant = overrideQuant,
                customTitle = customTitle,
                glossaryOverride = glossaryOverride
            )
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                cleanupIfUnreferenced(sessionId, asset)
            }
            throw t
        }
    }

    private suspend fun cleanupIfUnreferenced(sessionId: String, asset: ImportedAudioAsset) {
        val res = runCatching { repository.getSession(sessionId) }
        if (res.isSuccess && res.getOrNull() == null) {
            safeDeleteUnreferencedCopy(asset.file, repository.recordingsDir())
        }
    }

    private suspend fun runAssetImport(
        sessionId: String,
        asset: ImportedAudioAsset,
        overrideSourceLang: SpokenLanguage?,
        overrideTargetLang: SpokenLanguage?,
        overrideAsrKind: ActiveAsrKind?,
        overrideQuant: String?,
        customTitle: String?,
        glossaryOverride: List<MtGlossaryPair>? = null
    ): AudioFileImportResult {
        return try {
            val settings = preferences.current()
            val srcLang = overrideSourceLang ?: SpokenLanguage.fromCode(settings.sourceLangCode, SpokenLanguage.DA)
            val dstLang = overrideTargetLang ?: SpokenLanguage.fromCode(settings.targetLangCode, SpokenLanguage.ZH)
            val (normSrc, normDst) = TrilingualLanguageRouter.normalizePair(srcLang, dstLang)
            val hasX = XAsrStreamingEngine.resolveModelFiles(registry.resolveSlotDir(ModelSlot.ASR_XASR)) != null
            val hasSv = SenseVoiceAsrEngine.resolveModelFiles(registry.resolveSlotDir(ModelSlot.ASR_SENSEVOICE)) != null
            val has110m = Parakeet110mFp32AsrEngine.resolveModelFiles(
                registry.resolveSlotDir(ModelSlot.ASR_PARAKEET_110M_FP32)
            ) != null
            val activeAsr = overrideAsrKind ?: TrilingualLanguageRouter.resolveAsrKind(
                source = normSrc,
                preferredZhEn = settings.preferredZhEnAsr,
                hasXAsr = hasX,
                hasSenseVoice = hasSv,
                preferredDa = settings.preferredDaAsr,
                hasParakeet110m = has110m
            )
            val quant = overrideQuant?.trim()?.ifEmpty { null } ?: settings.preferredMtQuant
            val mtGguf = registry.resolvePreferredGguf(quant)?.file
                ?: error("缺少翻译模型 GGUF（quant=$quant）")
            val camppDir = registry.resolveSlotDir(ModelSlot.SPEAKER)
            val hasCampp = CamppSpeakerEngine.resolveModelFile(camppDir) != null
            val asrThreads = settings.asrThreads.coerceIn(1, 6)
            val mtThreads = settings.mtThreads.coerceIn(1, 8)

            val processor = AudioFileImportProcessor(
                arbiter = engineArbiter,
                vadSegmenter = object : AudioImportVadSegmenter {
                    override suspend fun detect(samples: FloatArray, sampleRate: Int): List<VadSegment> =
                        vadEngine.detectSegments(appContext.assets, samples, sampleRate).segments
                },
                asrDecoder = object : AudioImportAsrDecoder {
                    override suspend fun decode(kind: ActiveAsrKind, samples: FloatArray, sampleRate: Int, threads: Int): AsrDecodeResult =
                        when (kind) {
                            ActiveAsrKind.PIANISSIMO_DA ->
                                asrEngine.decode(registry.resolveSlotDir(ModelSlot.ASR), samples, sampleRate, threads)
                            ActiveAsrKind.PARAKEET_110M_DA_FP32 ->
                                parakeet110mEngine.decode(registry.resolveSlotDir(ModelSlot.ASR_PARAKEET_110M_FP32), samples, sampleRate, threads)
                            ActiveAsrKind.XASR_ZH_EN ->
                                xAsrEngine.decodeUtterance(samples, sampleRate)
                            ActiveAsrKind.SENSEVOICE_ZH_EN ->
                                senseVoiceEngine.decode(registry.resolveSlotDir(ModelSlot.ASR_SENSEVOICE), samples, "auto", sampleRate, threads)
                        }
                },
                mtTranslator = object : AudioImportMtTranslator {
                    override suspend fun translate(
                        sourceText: String,
                        targetLang: String,
                        sourceLang: SpokenLanguage,
                        glossary: List<MtGlossaryPair>,
                        cacheSessionId: String
                    ): MtTranslationResult = mtEngine.translate(
                        sourceText = sourceText,
                        targetLang = targetLang,
                        sourceLang = sourceLang,
                        glossary = glossary,
                        usePrefixCache = true,
                        cacheSessionId = cacheSessionId,
                        maxTokens = 256,
                        priorityHigh = true
                    )
                },
                speakerExtractor = if (hasCampp) {
                    object : AudioImportSpeakerExtractor {
                        override suspend fun extractEmbedding(samples: FloatArray, sampleRate: Int): FloatArray? =
                            camppEngine.extractEmbedding(camppDir, samples, sampleRate, 2).embedding
                    }
                } else {
                    null
                },
                persistence = object : AudioImportPersistence {
                    override suspend fun createImportedSession(
                        sessionId: String,
                        audioFile: File,
                        audioSha256Hex: String,
                        durationMs: Long,
                        title: String,
                        sourceLang: String,
                        targetLang: String,
                        glossarySnapshotJson: String,
                        originalFileName: String
                    ) {
                        repository.createImportedSession(
                            sessionId = sessionId,
                            audioFile = audioFile,
                            audioSha256Hex = audioSha256Hex,
                            durationMs = durationMs,
                            title = title,
                            sourceLang = sourceLang,
                            targetLang = targetLang,
                            glossarySnapshotJson = glossarySnapshotJson,
                            originalFileName = originalFileName
                        )
                    }

                    override suspend fun upsertSpeaker(speaker: SpeakerEntity) = repository.upsertSpeaker(speaker)
                    override suspend fun upsertUtterance(utterance: UtteranceEntity) = repository.upsertUtterance(utterance)
                    override suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>) =
                        repository.replacePinnedEntitiesForUtterance(sessionId, utteranceId, entities)

                    override suspend fun listDefaultGlossaryPairs(): List<MtGlossaryPair> =
                        repository.listDefaultGlossaryTerms().map { MtGlossaryPair(it.danishTerm, it.preferredChinese) }

                    override suspend fun finishImportedSession(sessionId: String, durationMs: Long) =
                        repository.finishSession(sessionId, durationMs)
                },
                prepareEngines = { kind ->
                    onReleaseAuxiliaryEngines()
                    // 严格四选一互斥：先卸载非目标 ASR 引擎
                    if (kind != ActiveAsrKind.PIANISSIMO_DA) asrEngine.release()
                    if (kind != ActiveAsrKind.PARAKEET_110M_DA_FP32) parakeet110mEngine.release()
                    if (kind != ActiveAsrKind.XASR_ZH_EN) xAsrEngine.release()
                    if (kind != ActiveAsrKind.SENSEVOICE_ZH_EN) senseVoiceEngine.release()

                    vadEngine.load(appContext.assets)
                    when (kind) {
                        ActiveAsrKind.PIANISSIMO_DA ->
                            asrEngine.load(registry.resolveSlotDir(ModelSlot.ASR), asrThreads)
                        ActiveAsrKind.PARAKEET_110M_DA_FP32 ->
                            parakeet110mEngine.load(registry.resolveSlotDir(ModelSlot.ASR_PARAKEET_110M_FP32), asrThreads)
                        ActiveAsrKind.XASR_ZH_EN ->
                            xAsrEngine.load(registry.resolveSlotDir(ModelSlot.ASR_XASR), asrThreads)
                        ActiveAsrKind.SENSEVOICE_ZH_EN ->
                            senseVoiceEngine.load(registry.resolveSlotDir(ModelSlot.ASR_SENSEVOICE), "auto", asrThreads)
                    }
                    if (hasCampp) {
                        runCatching { camppEngine.load(camppDir, 2) }
                    }
                    mtEngine.load(mtGguf, nCtx = 2048, nThreads = mtThreads)
                },
                releaseEngines = {
                    runCatching { vadEngine.release() }
                    runCatching { asrEngine.release() }
                    runCatching { parakeet110mEngine.release() }
                    runCatching { xAsrEngine.release() }
                    runCatching { senseVoiceEngine.release() }
                    runCatching { camppEngine.release() }
                    runCatching { mtEngine.release() }
                    runCatching { mtEngine.trimNativeMemory() }
                },
                onImportAborted = { abortedSid, sessionCreated, uttCount ->
                    handleImportedSessionAbort(
                        sessionId = abortedSid,
                        sessionCreated = sessionCreated,
                        utteranceCount = uttCount,
                        getSessionExists = { id -> repository.getSession(id) != null },
                        deleteSession = { id -> repository.deleteSession(id) },
                        markRecoveryFailed = { id -> repository.updateRecoveryState(id, RecoveryStates.FAILED) },
                        deleteUnreferencedCopy = { safeDeleteUnreferencedCopy(asset.file, repository.recordingsDir()) },
                        getPersistedUtteranceCount = { id -> repository.countUtterances(id) },
                        deleteImportMetadata = { repository.deleteImportedSessionMetaIfExists(abortedSid) }
                    )
                }
            )

            val result = processor.processAsset(
                sessionId = sessionId,
                asset = asset,
                activeAsrKind = activeAsr,
                sourceLang = normSrc,
                targetLang = normDst,
                asrThreads = asrThreads,
                title = customTitle,
                glossaryOverride = glossaryOverride,
                onProgress = { _state.value = it }
            )
            runCatching { onSessionImported(result.sessionId) }
            result
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                cleanupIfUnreferenced(sessionId, asset)
            }
            _state.value = AudioImportProgress(
                isRunning = false,
                sessionId = sessionId,
                errorMessage = t.message ?: t.javaClass.simpleName,
                statusMessage = "音频导入失败: ${t.message ?: t.javaClass.simpleName}"
            )
            throw t
        }
    }
}
