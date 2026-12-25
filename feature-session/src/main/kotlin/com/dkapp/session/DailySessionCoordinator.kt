package com.dkapp.session

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.content.ContextCompat
import com.dkapp.asr.Parakeet110mFp32AsrEngine
import com.dkapp.asr.SenseVoiceAsrEngine
import com.dkapp.asr.SpeakerClusterInput
import com.dkapp.asr.SpeakerClusteringEngine
import com.dkapp.asr.SpeakerMeta
import com.dkapp.asr.VadSegment
import com.dkapp.asr.XAsrStreamingEngine
import com.dkapp.audio.AudioCaptureSource
import com.dkapp.audio.MicAudioCapturer
import com.dkapp.audio.OutputRoute
import com.dkapp.audio.PcmRingBuffer
import com.dkapp.audio.PlaybackAudioCapturer
import com.dkapp.audio.SegmentedM4aRecorder
import com.dkapp.audio.VoiceprintAudioTrimmer
import com.dkapp.audio.WavAudioLoader
import com.dkapp.data.db.AudioSegmentEntity
import com.dkapp.data.db.AudioSegmentStates
import com.dkapp.data.db.AudioSources
import com.dkapp.data.db.GlossaryTermEntity
import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.PendingDeletionKinds
import com.dkapp.data.db.RecoveryStates
import com.dkapp.data.db.PendingFileDeletionEntity
import com.dkapp.data.db.PinnedEntityRecord
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.QuickPhraseEntity
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SessionModes
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.model.ModelSlot
import com.dkapp.data.ocr.OfflineGlossaryOcr
import com.dkapp.data.ocr.OfflineOcrExtraction
import com.dkapp.data.prefs.AppSettings
import com.dkapp.data.repo.AndroidSegmentFileOps
import com.dkapp.data.repo.DefaultFileOps
import com.dkapp.data.repo.M4aMergeSegment
import com.dkapp.data.repo.M4aProbeResult
import com.dkapp.data.repo.PendingRangePersistResult
import com.dkapp.data.repo.QuickPhraseCachePolicy
import com.dkapp.data.repo.RecordingSegmentAuditor
import com.dkapp.data.repo.SampleSpan
import com.dkapp.data.repo.SampleSpanOps
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.EngineLease
import com.dkapp.mt.EngineOwner
import com.dkapp.mt.HyMt3PromptBuilder
import com.dkapp.mt.LiveAcquireResult
import com.dkapp.mt.LiveReservation
import com.dkapp.mt.LiveTranslationText
import com.dkapp.mt.MtGlossaryPair
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.TrilingualLanguageRouter
import com.dkapp.nlp.DanishEntity
import com.dkapp.nlp.DanishEntityEngine
import com.dkapp.nlp.GlossaryEntry
import com.dkapp.nlp.GlossaryFuzzyCorrector
import com.dkapp.nlp.KeywordAlertMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class LiveUtteranceItem(
    val entity: UtteranceEntity,
    val entities: List<DanishEntity>
)

data class LiveDraftState(
    val startMs: Long,
    val danishPreview: String,
    val chinesePreview: String,
    val isTranslating: Boolean = false,
    val fixedPreview: String = "",
    val provisionalSuffix: String = "",
    val partialText: StateFlow<String>? = null
)

data class PendingTranslationText(
    val sessionId: String,
    val utteranceId: String,
    val text: StateFlow<String>
)

data class SlowReplayState(
    val isVisible: Boolean = false,
    val isPlaying: Boolean = false,
    val speed: Float = 0.78f,
    val forceSpeaker: Boolean = false,
    val headsetConnected: Boolean = false,
    val hasEarpiece: Boolean = true,
    val activeRoute: OutputRoute = OutputRoute.SPEAKER,
    val durationMs: Long = 0L,
    val pairedDanishText: String = "",
    val pairedChineseText: String = "",
    val samples: FloatArray = FloatArray(0)
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SlowReplayState) return false
        return isVisible == other.isVisible &&
            isPlaying == other.isPlaying &&
            speed == other.speed &&
            forceSpeaker == other.forceSpeaker &&
            headsetConnected == other.headsetConnected &&
            hasEarpiece == other.hasEarpiece &&
            activeRoute == other.activeRoute &&
            durationMs == other.durationMs &&
            pairedDanishText == other.pairedDanishText &&
            pairedChineseText == other.pairedChineseText &&
            samples.contentEquals(other.samples)
    }

    override fun hashCode(): Int = samples.contentHashCode() + durationMs.hashCode()
}

enum class PromptTtsRouteHint {
    HEADSET,
    EARPIECE,
    SPEAKER_MUTED,
    SPEAKER_IDLE
}

data class PromptSpeakState(
    val isVisible: Boolean = false,
    val chineseInput: String = "",
    val danishOutput: String = "",
    val targetLang: SpokenLanguage = SpokenLanguage.DA,
    val isTranslating: Boolean = false,
    val isFlipped180: Boolean = false,
    val isTtsAvailable: Boolean = false,
    val isSynthesizingOrPlaying: Boolean = false,
    val hasEarpiece: Boolean = true,
    val headsetConnected: Boolean = false,
    val ttsRouteHint: PromptTtsRouteHint? = null,
    val ttsRouteNote: String = "",
    val selectedCategory: String = "全部",
    val errorMessage: String? = null,
    val outputLang: SpokenLanguage? = null
)

data class DailySessionUiState(
    val sessionId: String? = null,
    val sessionTitle: String = "",
    val isSessionRunning: Boolean = false,
    val isRecordingActive: Boolean = false,
    val isPaused: Boolean = false,
    val isAsrInputMuted: Boolean = false,
    val captureBlockReason: CaptureBlockReason = CaptureBlockReason.NONE,
    val isMeetingUpgraded: Boolean = false,
    val isStarred: Boolean = false,
    val outdoorNoiseReduction: Boolean = false,
    val isScreenOff: Boolean = false,
    val isThermalMtPaused: Boolean = false,
    val isThermalAsrPaused: Boolean = false,
    val needsAudioSourceSelection: Boolean = false,
    val pendingCatchUpCount: Int = 0,
    val activeAudioSource: String = AudioSources.MIC,
    val selfVoiceEnrolled: Boolean = false,
    val isEnrollingSelfVoice: Boolean = false,
    val selfVoiceEnrollStatus: String? = null,
    val sourceLang: SpokenLanguage = SpokenLanguage.DA,
    val targetLang: SpokenLanguage = SpokenLanguage.ZH,
    val activeAsrKind: ActiveAsrKind = ActiveAsrKind.PIANISSIMO_DA,
    val elapsedMs: Long = 0L,
    val waveformRms: Float = 0f,
    val engineReadyStatus: String = "待机",
    val activeQuantTag: String = "Q8_0",
    val isWarmingModels: Boolean = false,
    val isCamppLoaded: Boolean = false,
    val isRefiningSpeakers: Boolean = false,
    val utterances: List<LiveUtteranceItem> = emptyList(),
    val speakers: Map<String, SpeakerEntity> = emptyMap(),
    val pinnedEntities: List<PinnedEntityRecord> = emptyList(),
    val permanentGlossary: List<GlossaryTermEntity> = emptyList(),
    val alertKeywords: List<String> = emptyList(),
    val latestKeywordAlert: String? = null,
    val liveDraft: LiveDraftState? = null,
    val pendingText: PendingTranslationText? = null,
    val redecodingUtteranceId: String? = null,
    val slowReplay: SlowReplayState = SlowReplayState(),
    val promptSpeak: PromptSpeakState = PromptSpeakState(),
    val quickPhrases: List<QuickPhraseEntity> = emptyList(),
    val settings: AppSettings = AppSettings(),
    val errorMessage: String? = null
)

private data class AudioFrameEvent(
    val samples: FloatArray,
    val rms: Float,
    val inputMuted: Boolean,
    val startSample: Long,
    val endSample: Long,
    val pauseBoundary: Boolean = false
)

private data class CommittedAudioSegment(
    val seqIndex: Int,
    val startMs: Long,
    val endMs: Long,
    val archiveStartSample: Long,
    val archiveEndSample: Long,
    val sourceLang: SpokenLanguage,
    val targetLang: SpokenLanguage,
    val asrEngine: ActiveAsrKind,
    val samples: FloatArray
)

/**
 * 日常聊天 / 出行模式核心会话协调器：
 * - 实现冷启动 < 1.0s 开录、15s 慢放环形缓冲、60s ±2s 扩窗精解缓冲与 M4A 实时录盘；
 * - 串联 Silero VAD 双态状态机（1.5s 灰字预览 / >4s 临时中译 / 500ms 停顿或 6.5s 上限定稿）；
 * - 集成 DanishEntityEngine 时钟陷阱零延迟预归一化与 Hy-MT3 Q8_0 优先加载；
 * - 实现「8 秒慢放救急」耳机/听筒/外放防回录与手动「中译丹麦语大字提词」插队 + Piper TTS 懒加载 5 分钟释放。
 */
class DailySessionCoordinator(
    private val context: Context,
    private val deps: SessionEngineDependencies
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _uiState = MutableStateFlow(DailySessionUiState(settings = deps.preferences.current()))
    val uiState: StateFlow<DailySessionUiState> = _uiState.asStateFlow()

    val overlayState: StateFlow<OverlaySubtitleState> = _uiState
        .map { buildOverlayState(it) }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, buildOverlayState(_uiState.value))

    // 15 秒 8s 慢放零 IO 环形缓冲 + 60 秒扩窗重译辅助环形缓冲（约 3.8MB）
    private val replayRingBuffer = PcmRingBuffer(sampleRate = 16_000, capacitySeconds = 15)
    private val archiveRingBuffer = PcmRingBuffer(sampleRate = 16_000, capacitySeconds = 60)
    private val audioTimeline = AudioTimelineTracker(sampleRate = 16_000)
    private val segmentReconciler = SegmentReconciler()
    private val languageTimeline = LanguageTimelineRegistry()
    private val utteranceEntityCache = UtteranceEntityCache()
    private val utteranceSampleMap = ConcurrentHashMap<String, Pair<Long, Long>>()

    private var activeCapturer: AudioCaptureSource? = null
    private var currentAudioSource: String = AudioSources.MIC
    private var segmentedRecorder: SegmentedM4aRecorder? = null
    @Volatile
    private var activeSession: SessionEntity? = null
    @Volatile
    private var activeEngineLease: EngineLease? = null
    @Volatile
    private var pendingLiveReservation: LiveReservation? = null
    private val isStoppingSession = AtomicBoolean(false)

    private fun releaseLiveArbiterHold() {
        val res = pendingLiveReservation
        pendingLiveReservation = null
        val lease = activeEngineLease
        activeEngineLease = null
        deps.engineArbiter.cancelLiveReservation(res)
        deps.engineArbiter.release(lease)
    }

    private val selfVoiceFile: File = File(appContext.filesDir, "self_voiceprint.bin")
    @Volatile
    private var selfVoiceVector: FloatArray? = null

    private var audioFrameChannel: Channel<AudioFrameEvent>? = null
    private var encodeChannel: Channel<AudioFrameEvent>? = null
    private var commitChannel: Channel<CommittedAudioSegment>? = null
    private var xAsrLiveChannel: Channel<Pair<Long, FloatArray>?>? = null

    private var frameLoopJob: Job? = null
    private var encodeLoopJob: Job? = null
    private var commitLoopJob: Job? = null
    private var xAsrLiveJob: Job? = null
    private var previewJob: Job? = null
    private var warmupJob: Job? = null
    private var promptTranslateJob: Job? = null
    private var timerJob: Job? = null
    private var ttsAutoUnloadJob: Job? = null
    private var utterancesCollectJob: Job? = null
    private var speakersCollectJob: Job? = null
    private var pinnedCollectJob: Job? = null

    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var screenReceiver: BroadcastReceiver? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null
    private val consecutiveZeroFrames = AtomicInteger(0)

    @Volatile
    private var isMicSilencedBySystem: Boolean = false

    @Volatile
    private var isScreenOffState: Boolean = !powerManager.isInteractive

    @Volatile
    private var currentThermalStatus: Int = powerManager.currentThermalStatus

    @Volatile
    private var currentBatteryTempTenthsC: Int? = null

    @Volatile
    private var currentThermalTier: ThermalTier = ThermalTier.L0_NORMAL

    @Volatile
    private var allowLivePreview: Boolean = true

    @Volatile
    private var pauseLiveMt: Boolean = false

    @Volatile
    private var pauseLiveAsr: Boolean = false

    @Volatile
    private var allowVoiceprint: Boolean = true

    private val thermalHysteresis = ThermalHysteresisTracker()
    private val catchUpRateLimiter = CatchUpRateLimiter()
    private var thermalDebounceJob: Job? = null
    private val l3RangeTracker = ThermalL3RangeTracker()
    private val encodeFaulted = AtomicBoolean(false)
    private val encodeDroppedSamples = AtomicLong(0L)
    private val vadDroppedSamples = AtomicLong(0L)
    private val lastEncodedEndSampleAtomic = AtomicLong(0L)
    private val encodeLossGaps = CopyOnWriteArrayList<SampleSpan>()
    private val vadLossGaps = CopyOnWriteArrayList<SampleSpan>()
    private val sessionGenerationGuard = SessionGenerationGuard()
    private val pendingMetadataJobs = CopyOnWriteArrayList<Job>()
    private val metadataPersistFailures = AtomicInteger(0)
    private val pendingRangePersistFailures = AtomicInteger(0)
    private val catchUpScheduler: CatchUpScheduler by lazy {
        CatchUpScheduler(
            scope = scope,
            dispatcher = Dispatchers.IO,
            canRunAny = {
                !pauseLiveMt &&
                    currentThermalTier != ThermalTier.L3_SEVERE &&
                    !isStoppingSession.get() &&
                    !deps.engineArbiter.isExclusiveNonLiveActive() &&
                    (activeSession != null || !deps.engineArbiter.hasLiveReservation())
            },
            isEligible = { req ->
                val act = activeSession?.id
                act == null || act == req.sessionId
            },
            runRequest = { token, req ->
                runCatchUpRequest(token, req)
            },
            onError = { sid, token, t ->
                if (!catchUpScheduler.isTokenDetached(token) &&
                    (activeSession == null || activeSession?.id == sid)
                ) {
                    _uiState.update { it.copy(errorMessage = "待处理音频补识别中断: ${t.message}") }
                }
            },
            onDetachedDrained = {
                if (!pauseLiveMt && currentThermalTier != ThermalTier.L3_SEVERE && !isStoppingSession.get()) {
                    if (activeSession == null || engineReadiness.isAsrReady()) {
                        catchUpScheduler.kickIfEligible()
                    }
                }
            },
            acquireLease = { req ->
                val act = activeSession?.id
                when {
                    isStoppingSession.get() -> CatchUpLeaseAttempt.Busy
                    act != null && act == req.sessionId -> {
                        if (deps.engineArbiter.isHeldBy(activeEngineLease)) {
                            CatchUpLeaseAttempt.Acquired(null)
                        } else {
                            CatchUpLeaseAttempt.Busy
                        }
                    }
                    act == null -> {
                        deps.engineArbiter.tryAcquire(EngineOwner.CATCH_UP)
                            ?.let { CatchUpLeaseAttempt.Acquired(it) }
                            ?: CatchUpLeaseAttempt.Busy
                    }
                    else -> CatchUpLeaseAttempt.Busy
                }
            },
            releaseLease = { lease ->
                deps.engineArbiter.release(lease)
            }
        )
    }

    private val engineLifecycleMutex = Mutex()
    private val liveAsrDecodeMutex = Mutex()
    private val stopMutex = Mutex()
    private val vadMutex = Mutex()
    private val captureSwitchMutex = Mutex()
    private val startupRecoveryDone = CompletableDeferred<Unit>()
    private val diagInFlight = AtomicBoolean(false)
    private val consentSeq = AtomicLong(0L)
    @Volatile
    private var pendingConsentRequestId: Long? = null
    private val encodeDroppedFrames = AtomicLong(0L)
    private val vadDroppedFrames = AtomicLong(0L)

    private val engineReadiness = EngineReadinessCoordinator()
    private val gtcrnReady = AtomicBoolean(false)
    private val camppReady = AtomicBoolean(false)
    private val sessionStart = SessionStartGuard()
    private val expandAfterStart = AtomicBoolean(false)
    private val sessionStartedAtElapsedMs = AtomicLong(0L)
    private val playbackGeneration = AtomicLong(0L)
    private val promptTranslateGeneration = AtomicLong(0L)
    private val vadEpochArchiveSample = AtomicLong(0L)
    private val xAsrResetSeq = AtomicLong(0L)
    private val previewFloor = AtomicLong(0L)
    @Volatile
    private var activeTempMtPreviewJob: Job? = null

    private fun requestXAsrReset() {
        xAsrResetSeq.incrementAndGet()
        xAsrLiveChannel?.trySend(null)
    }
    private val lastKeywordAlertAtMs = AtomicLong(0L)
    private val onlineSpeakerTracker = SpeakerClusteringEngine.OnlineTracker(
        similarityThreshold = SpeakerClusteringEngine.DEFAULT_ONLINE_ATTACH_THRESHOLD,
        probationAttachThreshold = SpeakerClusteringEngine.DEFAULT_PROBATION_ATTACH_THRESHOLD,
        probationConfirmCount = SpeakerClusteringEngine.DEFAULT_PROBATION_CONFIRM_COUNT
    )

    @Volatile
    private var sessionExtraGlossary: List<GlossaryEntry> = emptyList()

    @Volatile
    private var activeGlossaryEntries: List<GlossaryEntry> = emptyList()

    @Volatile
    private var activeMtGlossary: List<MtGlossaryPair> = emptyList()

    private val currentUtteranceSeq = AtomicInteger(0)

    @Volatile
    private var sessionAudioSamplesWritten = 0L

    fun activeSessionId(): String? = activeSession?.id ?: _uiState.value.sessionId

    init {
        val initSettings = deps.preferences.current()
        val (initSrc, initDst) = TrilingualLanguageRouter.normalizePair(
            SpokenLanguage.fromCode(initSettings.sourceLangCode, SpokenLanguage.DA),
            SpokenLanguage.fromCode(initSettings.targetLangCode, SpokenLanguage.ZH)
        )
        val initAsr = resolveCurrentAsrKind(initSrc, initSettings.preferredZhEnAsr, initSettings.preferredDaAsr)
        val initPromptTgt = if (initSrc == SpokenLanguage.ZH && initDst == SpokenLanguage.EN) {
            SpokenLanguage.EN
        } else {
            SpokenLanguage.DA
        }
        val loadedSelfVoice = loadSelfVoiceprintFromDisk()
        selfVoiceVector = loadedSelfVoice
        deps.preferences.setSelfVoiceEnrolled(loadedSelfVoice != null)
        engineReadiness.invalidateAll(initSrc, initDst, initAsr)
        _uiState.update {
            it.copy(
                sourceLang = initSrc,
                targetLang = initDst,
                activeAsrKind = initAsr,
                selfVoiceEnrolled = loadedSelfVoice != null,
                promptSpeak = it.promptSpeak.copy(targetLang = initPromptTgt)
            )
        }
        scope.launch {
            try {
                deps.repository.ensureDefaultQuickPhrases()
                // 冷启动严格先恢复孤儿会话再执行自动清理（§6.4）
                val recoveryReport = runCatching { deps.repository.recoverOrphanSessions() }.getOrNull()
                runCatching { deps.repository.cleanupExpiredDailyAudio(retentionDays = 7) }
                // 若存在带可靠语向且待处理的恢复区间，在非 L3 温控且无活跃会话时触发限速补处理
                if (activeSession == null && currentThermalTier != ThermalTier.L3_SEVERE) {
                    val pendingSids = linkedSetOf<String>()
                    recoveryReport?.outcomes
                        ?.filter { it.recovered && it.pendingRangeCount > 0 }
                        ?.forEach { pendingSids += it.sessionId }
                    runCatching { deps.repository.listPendingAudioSessionIds() }
                        .getOrNull()?.let { pendingSids.addAll(it) }
                    if (pendingSids.isNotEmpty()) {
                        launchPendingCatchUp(targetSessionIds = pendingSids.toList())
                    }
                }
            } finally {
                startupRecoveryDone.complete(Unit)
            }
        }
        deps.engineArbiter.addOnAvailableListener {
            if (!pauseLiveMt && currentThermalTier != ThermalTier.L3_SEVERE && !isStoppingSession.get()) {
                catchUpScheduler.kickIfEligible()
            }
        }
        scope.launch {
            deps.repository.observeQuickPhrases().collectLatest { list ->
                _uiState.update { it.copy(quickPhrases = list) }
            }
        }
        scope.launch {
            deps.repository.observeAllGlossaryTerms().collectLatest { list ->
                _uiState.update { it.copy(permanentGlossary = list) }
            }
        }
        scope.launch {
            deps.preferences.settings.collectLatest { settings ->
                activeCapturer?.highPassEnabled = settings.outdoorNoiseReduction
                _uiState.update {
                    it.copy(
                        settings = settings,
                        outdoorNoiseReduction = settings.outdoorNoiseReduction,
                        alertKeywords = KeywordAlertMatcher.parseKeywords(settings.alertKeywordsRaw)
                    )
                }
            }
        }
    }

    fun hasMicPermission(): Boolean {
        if (deps.isMicCaptureDisabled) return false
        return ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun isCoreModelsReady(): Boolean = deps.registry.scanOverview().coreReady

    private fun resolveCurrentAsrKind(
        source: SpokenLanguage,
        preferredZhEn: String,
        preferredDa: String = deps.preferences.current().preferredDaAsr
    ): ActiveAsrKind {
        val hasX = XAsrStreamingEngine.resolveModelFiles(deps.registry.resolveSlotDir(ModelSlot.ASR_XASR)) != null
        val hasSv = SenseVoiceAsrEngine.resolveModelFiles(deps.registry.resolveSlotDir(ModelSlot.ASR_SENSEVOICE)) != null
        val has110m = Parakeet110mFp32AsrEngine.resolveModelFiles(
            deps.registry.resolveSlotDir(ModelSlot.ASR_PARAKEET_110M_FP32)
        ) != null
        return TrilingualLanguageRouter.resolveAsrKind(
            source = source,
            preferredZhEn = preferredZhEn,
            hasXAsr = hasX,
            hasSenseVoice = hasSv,
            preferredDa = preferredDa,
            hasParakeet110m = has110m
        )
    }

    fun setLanguagePair(source: SpokenLanguage, target: SpokenLanguage) {
        val (normSrc, normDst) = TrilingualLanguageRouter.normalizePair(source, target)
        val settings = deps.preferences.current()
        val nextAsr = resolveCurrentAsrKind(normSrc, settings.preferredZhEnAsr, settings.preferredDaAsr)
        deps.preferences.setLanguagePair(normSrc.code, normDst.code)

        val defaultPromptTgt = when {
            normDst == SpokenLanguage.EN -> SpokenLanguage.EN
            normSrc == SpokenLanguage.EN && normDst == SpokenLanguage.ZH -> SpokenLanguage.EN
            else -> SpokenLanguage.DA
        }
        val wasRunning = _uiState.value.isSessionRunning
        val sid = activeSession?.id ?: _uiState.value.sessionId
        val switchSample = if (sid != null) audioTimeline.totalSamplesWritten() else 0L
        if (sid != null) {
            // D04：按当前采样点记录语向切换边界，保持 sessionId 不变、录音不断流
            previewFloor.set(switchSample)
            languageTimeline.recordSwitch(switchSample, normSrc, normDst, nextAsr)
        }
        // C07：先同步推进代际并撤销旧引擎就绪态，再公布新语向，避免旧就绪态与新语向并存
        val switchTicket = engineReadiness.beginSwitch(
            source = normSrc,
            target = normDst,
            desiredAsr = nextAsr,
            preserveLoadedAsrIfMatching = wasRunning
        )
        val badge = TrilingualLanguageRouter.pairBadge(normSrc, normDst)
        if (wasRunning) {
            previewJob?.cancel()
        }
        val promptTargetChanged = _uiState.value.promptSpeak.targetLang != defaultPromptTgt
        val stopPromptTts = promptTargetChanged && _uiState.value.promptSpeak.isSynthesizingOrPlaying
        if (promptTargetChanged) {
            promptTranslateGeneration.incrementAndGet()
            promptTranslateJob?.cancel()
            promptTranslateJob = null
            if (stopPromptTts) {
                playbackGeneration.incrementAndGet()
                deps.playbackManager.stopCurrentPlayback()
                activeCapturer?.asrInputMuted = false
            }
        }
        _uiState.update {
            val needSwitch = it.isSessionRunning && (switchTicket.needReloadAsr || switchTicket.needConfirmMt)
            it.copy(
                sourceLang = normSrc,
                targetLang = normDst,
                activeAsrKind = nextAsr,
                liveDraft = null,
                pendingText = null,
                isAsrInputMuted = if (stopPromptTts) false else it.isAsrInputMuted,
                isWarmingModels = if (needSwitch) true else it.isWarmingModels,
                engineReadyStatus = if (needSwitch) "正在切换至 $badge 引擎..." else it.engineReadyStatus,
                errorMessage = null,
                promptSpeak = if (it.promptSpeak.targetLang != defaultPromptTgt) {
                    it.promptSpeak.copy(
                        targetLang = defaultPromptTgt,
                        danishOutput = "",
                        outputLang = null,
                        isTranslating = false,
                        isSynthesizingOrPlaying = false,
                        errorMessage = null
                    )
                } else {
                    it.promptSpeak
                }
            )
        }
        if (wasRunning) requestXAsrReset()

        if (sid != null) {
            if (pauseLiveAsr) {
                val stCur = _uiState.value
                val keepOpen = ThermalPureRecordGuard.shouldRecordPureAudio(
                    tier = currentThermalTier,
                    isSessionRunning = stCur.isSessionRunning,
                    isPaused = stCur.isPaused,
                    needsAudioSourceSelection = stCur.needsAudioSourceSelection
                )
                splitAndFlushThermalL3Range(switchSample, keepOpen = keepOpen)
            }
            scope.launch {
                runCatching { deps.repository.updateSessionLanguagePair(sid, normSrc.code, normDst.code) }
            }
        }
        if (_uiState.value.isSessionRunning && (switchTicket.needReloadAsr || switchTicket.needConfirmMt)) {
            warmupJob?.cancel()
            warmupJob = scope.launch {
                engineLifecycleMutex.withLock {
                    applyTrilingualEngineStateLocked(
                        settings = deps.preferences.current(),
                        source = normSrc,
                        target = normDst,
                        asrKind = nextAsr,
                        loadCampp = _uiState.value.isMeetingUpgraded,
                        forceReloadAsr = switchTicket.needReloadAsr,
                        expectedEpoch = switchTicket.epoch
                    )
                }
            }
        }
    }

    fun setUiLanguage(lang: String) {
        deps.preferences.setUiLanguage(lang)
    }

    fun setUiTheme(themeKey: String) {
        deps.preferences.setUiTheme(themeKey)
    }

    fun setPreferredDaAsr(engineName: String) {
        deps.preferences.setPreferredDaAsr(engineName)
        applyPreferredAsrRefresh()
    }

    fun setPreferredZhEnAsr(engineName: String) {
        deps.preferences.setPreferredZhEnAsr(engineName)
        applyPreferredAsrRefresh()
    }

    private fun applyPreferredAsrRefresh() {
        val st = _uiState.value
        val settings = deps.preferences.current()
        val nextAsr = resolveCurrentAsrKind(st.sourceLang, settings.preferredZhEnAsr, settings.preferredDaAsr)
        val changed = st.activeAsrKind != nextAsr
        val switchSample = if (st.isSessionRunning && changed) audioTimeline.totalSamplesWritten() else 0L
        if (st.isSessionRunning && changed) {
            previewFloor.set(switchSample)
            languageTimeline.recordSwitch(switchSample, st.sourceLang, st.targetLang, nextAsr)
        }
        val switchTicket = if (changed || (st.isSessionRunning && !engineReadiness.isAsrReadyFor(nextAsr))) {
            engineReadiness.beginSwitch(
                source = st.sourceLang,
                target = st.targetLang,
                desiredAsr = nextAsr,
                preserveLoadedAsrIfMatching = st.isSessionRunning
            )
        } else {
            null
        }
        val needWarmup = st.isSessionRunning && switchTicket != null &&
            (switchTicket.needReloadAsr || switchTicket.needConfirmMt)
        if (needWarmup) {
            previewJob?.cancel()
        }
        _uiState.update {
            it.copy(
                activeAsrKind = nextAsr,
                liveDraft = if (needWarmup) null else it.liveDraft,
                isWarmingModels = if (needWarmup) true else it.isWarmingModels,
                engineReadyStatus = if (needWarmup) "正在切换识别引擎..." else it.engineReadyStatus
            )
        }
        if (needWarmup && switchTicket != null) {
            requestXAsrReset()
            if (pauseLiveAsr) {
                val keepOpen = ThermalPureRecordGuard.shouldRecordPureAudio(
                    tier = currentThermalTier,
                    isSessionRunning = st.isSessionRunning,
                    isPaused = st.isPaused,
                    needsAudioSourceSelection = st.needsAudioSourceSelection
                )
                splitAndFlushThermalL3Range(switchSample, keepOpen = keepOpen)
            }
            warmupJob?.cancel()
            warmupJob = scope.launch {
                engineLifecycleMutex.withLock {
                    val curSt = _uiState.value
                    applyTrilingualEngineStateLocked(
                        settings = settings,
                        source = curSt.sourceLang,
                        target = curSt.targetLang,
                        asrKind = nextAsr,
                        loadCampp = curSt.isMeetingUpgraded,
                        forceReloadAsr = switchTicket.needReloadAsr,
                        expectedEpoch = switchTicket.epoch
                    )
                }
            }
        }
    }

    /**
     * 释放全套端侧常驻模型（供会后进入 Hy-MT3-7B 离线精校前腾出完整物理内存）。
     */
    suspend fun releaseAllResidentEngines() {
        if (_uiState.value.isSessionRunning || activeSession != null) {
            stopSessionAndAwait(statusMessage = "已释放实时引擎（为 Hy-MT3-7B 让出内存）")
        }
        catchUpScheduler.cancelAndAwait(timeoutMs = 3_000L)
        catchUpScheduler.awaitAllDetached()
        engineLifecycleMutex.withLock {
            val st = _uiState.value
            engineReadiness.invalidateAll(st.sourceLang, st.targetLang, st.activeAsrKind)
            gtcrnReady.set(false)
            camppReady.set(false)
            runCatching { deps.asrEngine.release() }
            runCatching { deps.parakeet110mEngine.release() }
            runCatching { deps.xAsrEngine.release() }
            runCatching { deps.senseVoiceEngine.release() }
            runCatching { deps.camppEngine.release() }
            runCatching { deps.piperEngine.release() }
            runCatching { deps.gtcrnEngine.release() }
            runCatching { deps.mtEngine.release() }
            runCatching { deps.onReleaseAuxiliaryEngines() }
            System.gc()
            runCatching { deps.mtEngine.trimNativeMemory() }
        }
    }

    fun refreshTtsAvailability() {
        val ttsAvailable = deps.registry.scanOverview().slotStatuses
            .firstOrNull { it.slot == ModelSlot.TTS }?.ready == true
        _uiState.update { it.copy(promptSpeak = it.promptSpeak.copy(isTtsAvailable = ttsAvailable)) }
    }

    fun startNewDailySession(forceRestart: Boolean = false) {
        startSessionInternal(
            mode = SessionModes.DAILY,
            customTitle = null,
            explicitTerms = null,
            alertKeywordsRaw = null,
            forceRestart = forceRestart
        )
    }

    fun startNewMeetingSession(
        title: String,
        selectedPersistentTerms: List<GlossaryTermEntity>,
        tempSessionTerms: List<GlossaryEntry>,
        alertKeywordsRaw: String,
        preMeetingAttachments: List<File> = emptyList(),
        forceRestart: Boolean = true
    ) {
        deps.preferences.setAlertKeywordsRaw(alertKeywordsRaw)
        val combined = buildList {
            for (t in selectedPersistentTerms) {
                add(
                    GlossaryEntry(
                        danishTerm = t.danishTerm,
                        preferredChinese = t.preferredChinese.takeIf { it.isNotBlank() },
                        aliases = parseJsonArray(t.aliasesJson)
                    )
                )
            }
            addAll(tempSessionTerms)
        }
        startSessionInternal(
            mode = SessionModes.MEETING,
            customTitle = title,
            explicitTerms = combined,
            alertKeywordsRaw = alertKeywordsRaw,
            preMeetingAttachments = preMeetingAttachments,
            forceRestart = forceRestart
        )
    }

    fun isSessionStarting(): Boolean = sessionStart.isStarting()

    internal fun expireIdleStart(): Boolean {
        if (!sessionStart.expireIdle()) return false
        _uiState.update { it.copy(errorMessage = "会话启动超时，请重试") }
        return true
    }

    fun expandOverlayWhenRunning() {
        expandAfterStart.set(true)
        if (!sessionStart.isStarting()) consumeOverlayRequest()
    }

    private fun consumeOverlayRequest() {
        if (expandAfterStart.getAndSet(false) && _uiState.value.isSessionRunning) {
            try {
                OverlayControlBridge.requestStartOrLaunchOverlay(appContext)
            } catch (e: RuntimeException) {
                _uiState.update { it.copy(errorMessage = "无法显示悬浮窗: ${e.message}") }
            }
        }
    }

    fun isStartBlockedByExclusiveTask(): Boolean = deps.engineArbiter.isExclusiveNonLiveActive()

    fun canStartOrIsStarting(): Boolean {
        if (deps.isMicCaptureDisabled) return false
        return sessionStart.isStarting() ||
            (hasMicPermission() && isCoreModelsReady() && !deps.engineArbiter.isExclusiveNonLiveActive())
    }

    private fun startSessionInternal(
        mode: String,
        customTitle: String?,
        explicitTerms: List<GlossaryEntry>?,
        alertKeywordsRaw: String?,
        preMeetingAttachments: List<File> = emptyList(),
        forceRestart: Boolean
    ) {
        if (deps.isMicCaptureDisabled) {
            _uiState.update { it.copy(errorMessage = "当前为离线无麦克风构建，已硬禁用录音与实时采集") }
            return
        }
        if (!hasMicPermission()) {
            if (!_uiState.value.isSessionRunning) {
                AudioSessionService.stopService(appContext)
            }
            _uiState.update { it.copy(errorMessage = "尚未授予麦克风权限，无法开始听译") }
            return
        }
        if (!isCoreModelsReady()) {
            if (!_uiState.value.isSessionRunning) {
                AudioSessionService.stopService(appContext)
            }
            _uiState.update { it.copy(errorMessage = "离线核心模型尚未齐备，请先导入模型") }
            return
        }
        if (isStoppingSession.get() || (encodeFaulted.get() && _uiState.value.isSessionRunning)) return
        if (_uiState.value.isSessionRunning && !forceRestart) {
            if (_uiState.value.isPaused) {
                togglePauseResume()
            }
            return
        }
        if (!sessionStart.begin()) {
            return
        }

        val previousSession = if (forceRestart) activeSession else null

        scope.launch {
            var acquiredInThisLaunch = false
            try {
                try {
                    if (forceRestart) {
                        if (previousSession != null) {
                            stopMatchingSession("正在切换至新会话...", previousSession.id)
                        } else {
                            stopMutex.withLock { check(activeSession == null) }
                        }
                    }
                    startupRecoveryDone.await()
                    check(!sessionStart.expired()) { "会话启动超时" }
                    when (val acq = deps.engineArbiter.tryAcquireOrReserveLive()) {
                        is LiveAcquireResult.Blocked -> {
                            if (!_uiState.value.isSessionRunning) {
                                AudioSessionService.stopService(appContext)
                            }
                            _uiState.update {
                                it.copy(errorMessage = "当前有 7B 精校或压测等独占任务运行中，请稍后再开始听译")
                            }
                            return@launch
                        }
                        is LiveAcquireResult.Acquired -> {
                            activeEngineLease = acq.lease
                            pendingLiveReservation = null
                            acquiredInThisLaunch = true
                        }
                        is LiveAcquireResult.ReservedAwaitingCatchUp -> {
                            activeEngineLease = null
                            pendingLiveReservation = acq.reservation
                            acquiredInThisLaunch = true
                        }
                    }
                    val cancelRes = catchUpScheduler.cancelAndAwait(timeoutMs = 150L)
                    val liveRes = pendingLiveReservation
                    if (liveRes != null &&
                        cancelRes !is CatchUpCancelResult.TimedOutStillBusy &&
                        !catchUpScheduler.hasDetachedBusy()
                    ) {
                        val claimed = deps.engineArbiter.claimReservedLive(liveRes)
                        if (claimed != null) {
                            activeEngineLease = claimed
                            pendingLiveReservation = null
                        }
                    }
                    if (activeEngineLease == null ||
                        cancelRes is CatchUpCancelResult.TimedOutStillBusy ||
                        catchUpScheduler.hasDetachedBusy()
                    ) {
                        // 旧补处理仍在原生调用中：绝不阻塞正式开录，但保留 liveReservation 阻断 7B/Benchmark 并禁止无保护释放/重载
                        engineReadiness.clearAsrReady()
                        engineReadiness.clearMtReady()
                    }
                    runCatching { deps.onReleaseOcrEngine() }
                } catch (t: Throwable) {
                    if (acquiredInThisLaunch) {
                        releaseLiveArbiterHold()
                    }
                    if (!_uiState.value.isSessionRunning) {
                        AudioSessionService.stopService(appContext)
                    }
                    if (t is CancellationException) throw t
                    _uiState.update {
                        it.copy(
                            isWarmingModels = false,
                            errorMessage = "启动会话失败: ${t.message}"
                        )
                    }
                    return@launch
                }
                try {
                if (_uiState.value.isSessionRunning && !forceRestart) {
                    releaseLiveArbiterHold()
                    return@launch
                }
                val isMeeting = (mode == SessionModes.MEETING)
                val settings = deps.preferences.current()
                val rawKeywords = alertKeywordsRaw ?: settings.alertKeywordsRaw
                sessionExtraGlossary = explicitTerms ?: emptyList()
                loadGlossaryFromDb(overrideExplicit = explicitTerms)
                val glossarySnapshotJson = serializeGlossarySnapshot(activeGlossaryEntries)

                val sessionLangPair = TrilingualLanguageRouter.normalizePair(
                    _uiState.value.sourceLang,
                    _uiState.value.targetLang
                )
                val initAsr = resolveCurrentAsrKind(sessionLangPair.first, settings.preferredZhEnAsr, settings.preferredDaAsr)
                check(!sessionStart.expired()) { "会话启动超时" }
                val session = deps.repository.createSession(
                    mode = mode,
                    audioSource = AudioSources.MIC,
                    customTitle = customTitle,
                    glossarySnapshotJson = glossarySnapshotJson,
                    sourceLang = sessionLangPair.first.code,
                    targetLang = sessionLangPair.second.code
                )
                if (preMeetingAttachments.isNotEmpty()) {
                    deps.repository.commitStagedAttachmentsToSession(preMeetingAttachments, session.id)
                }
                activeSession = session
                val sessionGen = sessionGenerationGuard.nextSessionGeneration()
                pendingMetadataJobs.clear()
                metadataPersistFailures.set(0)
                pendingRangePersistFailures.set(0)
                lastEncodedEndSampleAtomic.set(0L)
                encodeLossGaps.clear()
                vadLossGaps.clear()
                deps.onActiveSessionChanged(session.id)
                currentUtteranceSeq.set(0)
                sessionAudioSamplesWritten = 0L
                encodeDroppedFrames.set(0L)
                vadDroppedFrames.set(0L)
                encodeDroppedSamples.set(0L)
                vadDroppedSamples.set(0L)
                encodeFaulted.set(false)
                thermalHysteresis.reset()
                catchUpRateLimiter.reset()
                l3RangeTracker.reset()
                pendingConsentRequestId = null
                replayRingBuffer.clear()
                archiveRingBuffer.clear()
                audioTimeline.reset()
                previewFloor.set(0L)
                languageTimeline.reset(sessionLangPair.first, sessionLangPair.second, initAsr)
                segmentReconciler.clearSession(session.id)
                utteranceEntityCache.clear()
                vadEpochArchiveSample.set(0L)
                utteranceSampleMap.clear()
                engineReadiness.invalidateAll(sessionLangPair.first, sessionLangPair.second, initAsr)
                gtcrnReady.set(false)
                camppReady.set(false)
                lastKeywordAlertAtMs.set(0L)
                onlineSpeakerTracker.seedFromUtterances(emptyList())

                if (isMeeting) {
                    deps.repository.upsertSpeaker(
                        SpeakerEntity(
                            sessionId = session.id,
                            clusterId = "A",
                            displayName = SpeakerClusteringEngine.defaultDisplayName("A"),
                            colorHex = SpeakerClusteringEngine.colorForClusterId("A")
                        )
                    )
                }

                // 2 秒独立分段安全封装录盘器（理论未持久化预算 = 4024 ms，待双机实测标定）
                val segDir = deps.repository.sessionSegmentsDir(session.id)
                val rec = SegmentedM4aRecorder(
                    segmentsDir = segDir,
                    sampleRate = 16_000,
                    bitRate = 32_000,
                    segmentDurationMs = SegmentedM4aRecorder.DEFAULT_SEGMENT_DURATION_MS,
                    fileOps = AndroidSegmentFileOps,
                    onSegmentFinalized = { meta ->
                        if (!sessionGenerationGuard.isCurrent(sessionGen)) return@SegmentedM4aRecorder
                        val segEntity = AudioSegmentEntity(
                            id = "seg_${session.id}_${meta.segmentIndex}",
                            sessionId = session.id,
                            segmentIndex = meta.segmentIndex,
                            filePath = meta.file.absolutePath,
                            startSample = meta.startSample,
                            endSample = meta.endSample,
                            startMs = meta.startMs,
                            endMs = meta.endMs,
                            state = AudioSegmentStates.FINALIZED,
                            createdAt = System.currentTimeMillis()
                        )
                        val job = scope.launch(Dispatchers.IO) {
                            try {
                                deps.repository.upsertAudioSegment(segEntity)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                metadataPersistFailures.incrementAndGet()
                                _uiState.update { it.copy(errorMessage = "分段元数据落盘失败: ${t.message}") }
                            }
                        }
                        pendingMetadataJobs.add(job)
                        job.invokeOnCompletion { pendingMetadataJobs.remove(job) }
                    },
                    onSegmentAborted = { info ->
                        if (!sessionGenerationGuard.isCurrent(sessionGen)) return@SegmentedM4aRecorder
                        // R05：在回调当下同步快照语向与序号，严禁异步读取下一会话状态
                        val snapSt = _uiState.value
                        val endSampleSafe = info.attemptedEndSample.coerceAtLeast(info.startSample + 1L)
                        val slices = languageTimeline.sliceRanges(
                            startSample = info.startSample,
                            endSample = endSampleSafe,
                            fallbackSource = snapSt.sourceLang,
                            fallbackTarget = snapSt.targetLang,
                            fallbackAsr = snapSt.activeAsrKind
                        )
                        val reasonTag = "SEGMENT_ABORT:${info.reason.take(80)}"
                        val snapSeqs = slices.map { r ->
                            val startMs = audioTimeline.sampleToMs(r.startSample)
                            val endMs = AudioSegmentBounds.safeEndMs(
                                startMs,
                                audioTimeline.sampleToMs(r.endSample),
                                minDurationMs = 1L
                            )
                            Triple(currentUtteranceSeq.incrementAndGet(), r, startMs to endMs)
                        }
                        val job = scope.launch(Dispatchers.IO) {
                            for ((seq, r, msPair) in snapSeqs) {
                                if (!sessionGenerationGuard.isCurrent(sessionGen)) break
                                val pr = persistPendingAudioRange(
                                    sessionId = session.id,
                                    seqIndex = seq,
                                    startSample = r.startSample,
                                    endSample = r.endSample,
                                    startMs = msPair.first,
                                    endMs = msPair.second,
                                    sourceLang = r.sourceLang.code,
                                    targetLang = r.targetLang.code,
                                    asrEngine = r.asrEngine.name,
                                    reason = reasonTag
                                )
                                if (!pr.isPersisted) {
                                    metadataPersistFailures.incrementAndGet()
                                }
                            }
                        }
                        pendingMetadataJobs.add(job)
                        job.invokeOnCompletion { pendingMetadataJobs.remove(job) }
                    }
                ).apply { start() }
                segmentedRecorder = rec

                // 立即配置内置 2MB Silero VAD，抢在 1.0 秒内开启物理录音与 VAD 分段
                configureVadForCurrentState(settings.outdoorNoiseReduction, isMeeting = isMeeting)

                // 解耦独立编码队列 (32 槽 = 1.024s) 与 VAD 队列 (128 槽)
                val encodeCh = Channel<AudioFrameEvent>(capacity = SegmentedM4aRecorder.DEFAULT_ENCODE_QUEUE_FRAMES)
                val frameCh = Channel<AudioFrameEvent>(capacity = 128)
                val commitCh = Channel<CommittedAudioSegment>(capacity = Channel.UNLIMITED)
                val xLiveCh = Channel<Pair<Long, FloatArray>?>(capacity = 64)
                encodeChannel = encodeCh
                audioFrameChannel = frameCh
                commitChannel = commitCh
                xAsrLiveChannel = xLiveCh

                check(sessionStart.claimCapture()) { "会话启动超时" }
                val cap = createLocalCapturer(currentAudioSource)
                cap.highPassEnabled = settings.outdoorNoiseReduction
                cap.asrInputMuted = false
                cap.start(
                    onFrame = { floats, rms, inputMuted ->
                        dispatchCapturedAudioFrame(floats, rms, inputMuted, encodeCh, frameCh)
                    },
                    onError = { err ->
                        _uiState.update { it.copy(errorMessage = "录音采集异常: ${err.message}") }
                    }
                )
                activeCapturer = cap

                AudioSessionService.startService(appContext)
                sessionStartedAtElapsedMs.set(System.currentTimeMillis())

                val ttsReady = deps.registry.scanOverview().slotStatuses
                    .firstOrNull { it.slot == ModelSlot.TTS }?.ready == true
                val preferredGguf = deps.registry.resolvePreferredGguf(settings.preferredMtQuant)

                _uiState.update {
                    it.copy(
                        sessionId = session.id,
                        sessionTitle = session.title,
                        isSessionRunning = true,
                        isRecordingActive = true,
                        isPaused = false,
                        needsAudioSourceSelection = false,
                        isThermalAsrPaused = false,
                        isMeetingUpgraded = isMeeting,
                        isStarred = false,
                        elapsedMs = 0L,
                        activeQuantTag = preferredGguf?.quantizationTag ?: settings.preferredMtQuant,
                        isWarmingModels = true,
                        isCamppLoaded = false,
                        isRefiningSpeakers = false,
                        engineReadyStatus = if (isMeeting) "会议模式已开录 · 正在加载 ASR / MT / CAM++..." else "麦克风已开录 · 正在热身端侧模型...",
                        utterances = emptyList(),
                        speakers = emptyMap(),
                        pinnedEntities = emptyList(),
                        alertKeywords = KeywordAlertMatcher.parseKeywords(rawKeywords),
                        latestKeywordAlert = null,
                        liveDraft = null,
                        pendingText = null,
                        errorMessage = null,
                        promptSpeak = it.promptSpeak.copy(isTtsAvailable = ttsReady)
                    )
                }

                val nextCamppNeeded = isMeeting || (currentAudioSource == AudioSources.CALL_SPEAKER && selfVoiceVector != null)
                observeSessionUtterances(session.id)
                observeSessionSpeakers(session.id)
                observeSessionPinnedEntities(session.id)
                registerPowerAndThermalMonitors()
                startTimerLoop()
                startEncodeLoop(encodeCh, rec)
                startXAsrLiveStreamLoop(xLiveCh)
                startAudioFrameLoop(frameCh, commitCh, xLiveCh)
                startCommitPipelineLoop(commitCh)
                startModelWarmupAsync(settings, loadCampp = nextCamppNeeded)
                } catch (t: Throwable) {
                    runCatching { activeCapturer?.stop() }
                    activeCapturer = null
                    runCatching { segmentedRecorder?.close() }
                    segmentedRecorder = null
                    activeSession = null
                    deps.onActiveSessionChanged(null)
                    releaseLiveArbiterHold()
                    AudioSessionService.stopService(appContext)
                    _uiState.update {
                        it.copy(
                            isSessionRunning = false,
                            isRecordingActive = false,
                            isWarmingModels = false,
                            errorMessage = "启动会话失败: ${t.message}"
                        )
                    }
                    if (t is CancellationException) throw t
                }
            } finally {
                sessionStart.finish()
                consumeOverlayRequest()
            }
        }
    }

    fun togglePauseResume() {
        val st = _uiState.value
        if (isStoppingSession.get() || (st.isSessionRunning && encodeFaulted.get())) return
        if (!st.isSessionRunning) {
            startNewDailySession()
            return
        }
        if (st.isPaused && st.needsAudioSourceSelection) {
            _uiState.update {
                it.copy(engineReadyStatus = "内录授权不可用，请先手动选择音源（麦克风 / 重新授权内录）")
            }
            return
        }
        val nextPaused = !st.isPaused
        activeCapturer?.isPaused = nextPaused
        consecutiveZeroFrames.set(0)
        if (nextPaused) previewJob?.cancel()
        _uiState.update {
            it.copy(
                isPaused = nextPaused,
                liveDraft = if (nextPaused) null else it.liveDraft,
                pendingText = if (nextPaused) null else it.pendingText,
                isRecordingActive = !nextPaused,
                captureBlockReason = CaptureBlockReason.NONE,
                waveformRms = if (nextPaused) 0f else it.waveformRms,
                engineReadyStatus = if (nextPaused) "已暂停收音（点击中间键继续）" else "正在聆听${it.sourceLang.displayName}..."
            )
        }
        if (!nextPaused) {
            scope.launch { runCatching { deps.onReleaseOcrEngine() } }
            if (!pauseLiveMt && currentThermalTier != ThermalTier.L3_SEVERE) {
                catchUpScheduler.kickIfEligible()
            }
        } else {
            requestXAsrReset()
            val boundary = audioTimeline.totalSamplesWritten()
            previewFloor.set(boundary)
            flushOpenThermalL3Range(boundary)
            // 让该会话的帧循环在已入队音频之后刷尾，避免抢先读取采集游标。
            val ch = audioFrameChannel ?: return
            val marker = AudioFrameEvent(FloatArray(0), 0f, false, boundary, boundary, pauseBoundary = true)
            scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                try {
                    ch.send(marker)
                } catch (_: kotlinx.coroutines.channels.ClosedSendChannelException) {
                    // 已停录，停录流程负责最后一次刷尾。
                }
            }
        }
    }

    private suspend fun drainAndFinalizePipelineLocked(
        currentSession: SessionEntity?,
        elapsedMs: Long
    ): String? {
        isStoppingSession.set(true)
        try {
        unregisterPowerAndThermalMonitors()
        captureSwitchMutex.withLock {
            pendingConsentRequestId = null
            activeCapturer?.stop()
            activeCapturer = null
            if (currentAudioSource == AudioSources.PLAYBACK) {
                currentAudioSource = AudioSources.MIC
                _uiState.update { it.copy(activeAudioSource = AudioSources.MIC) }
            }
        }
        playbackGeneration.incrementAndGet()
        deps.playbackManager.stopCurrentPlayback()
        _uiState.update { st ->
            if (st.promptSpeak.isSynthesizingOrPlaying) {
                st.copy(promptSpeak = st.promptSpeak.copy(isSynthesizingOrPlaying = false))
            } else st
        }
        previewJob?.cancel()
        warmupJob?.cancel()
        timerJob?.cancel()
        xAsrLiveJob?.cancel()

        // 1. 先关闭采集出口并排空独立编码队列，记录超时结果（绝不忽略 withTimeoutOrNull 返回）
        val encCh = encodeChannel
        encodeChannel = null
        encCh?.close()
        val encodeDrained = withTimeoutOrNull(5_000L) {
            encodeLoopJob?.join()
            true
        } ?: false
        if (!encodeDrained) {
            encodeLoopJob?.cancel()
            _uiState.update { it.copy(errorMessage = "停录等待编码队列排空超时，保留分段待恢复") }
        }
        encodeLoopJob = null
        // 末尾丢帧检查：若生产者端已推进超过编码队列最后处理采样点，显式记录并异步落盘缺口
        val totalProducedSamples = audioTimeline.totalSamplesWritten()
        val lastEncodedSample = lastEncodedEndSampleAtomic.get()
        if (totalProducedSamples > lastEncodedSample) {
            encodeLossGaps += SampleSpan(lastEncodedSample, totalProducedSamples, PendingAudioReasons.ENCODE_QUEUE_DROP)
            persistRecordingLossGapAsync(
                sessionId = currentSession?.id,
                sessionGen = sessionGenerationGuard.current(),
                startSample = lastEncodedSample,
                endSample = totalProducedSamples,
                reason = PendingAudioReasons.ENCODE_QUEUE_DROP
            )
        }
        val rec = segmentedRecorder
        segmentedRecorder = null
        var recCloseFailure: String? = null
        if (rec != null) {
            runCatching { rec.close() }.onFailure { t ->
                recCloseFailure = t.message ?: t.javaClass.simpleName
                _uiState.update { it.copy(errorMessage = "末段录音封口失败: $recCloseFailure") }
            }
        }
        val recordedMetas = rec?.getFinalizedSegments().orEmpty()
        val abortedMetas = rec?.getAbortedSegments().orEmpty()

        // 2. 等待 VAD 帧循环消费完剩余音频
        val frmCh = audioFrameChannel
        audioFrameChannel = null
        frmCh?.close()
        val frameDrained = withTimeoutOrNull(3_000L) {
            frameLoopJob?.join()
            true
        } ?: false
        if (!frameDrained) {
            frameLoopJob?.cancel()
            _uiState.update { it.copy(errorMessage = "停录等待音频帧循环排空超时") }
        }
        frameLoopJob = null

        // 3. 在 vadMutex 内排空 VAD 尾帧并按采样边界切分入队（此时 activeSession 仍非空！）
        val cCh = commitChannel
        val stNow = _uiState.value
        val flushed = vadMutex.withLock {
            runCatching { deps.vadEngine.flushStreaming(16_000) }.getOrDefault(emptyList())
        }
        if (cCh != null && flushed.isNotEmpty()) {
            val endArch = archiveRingBuffer.totalSamplesWritten()
            for (seg in flushed) {
                val startArch = vadEpochArchiveSample.get() + seg.startSample
                val count = minOf(seg.samples.size.toLong(), endArch - startArch)
                if (count <= 0L) continue
                val alignedSamples = if (count == seg.samples.size.toLong()) seg.samples else seg.samples.copyOf(count.toInt())
                val slices = languageTimeline.sliceByBoundaries(
                    startSample = startArch,
                    endSample = startArch + count,
                    samples = alignedSamples,
                    fallbackSource = stNow.sourceLang,
                    fallbackTarget = stNow.targetLang,
                    fallbackAsr = stNow.activeAsrKind
                )
                for (slice in slices) {
                    val seq = currentUtteranceSeq.incrementAndGet()
                    currentSession?.id?.let { segmentReconciler.recordReceived(it, seq) }
                    cCh.trySend(
                        CommittedAudioSegment(
                            seqIndex = seq,
                            startMs = audioTimeline.sampleToMs(slice.startSample),
                            endMs = audioTimeline.sampleToMs(slice.endSample).coerceAtLeast(audioTimeline.sampleToMs(slice.startSample) + 50L),
                            archiveStartSample = slice.startSample,
                            archiveEndSample = slice.endSample,
                            sourceLang = slice.sourceLang,
                            targetLang = slice.targetLang,
                            asrEngine = slice.asrEngine,
                            samples = slice.samples
                        )
                    )
                }
            }
        }

        // 4. 关闭提交通道并有限期等待提交循环排空；超时残余转为 PendingAudioRangeEntity
        cCh?.close()
        val drained = withTimeoutOrNull(5_000L) {
            commitLoopJob?.join()
            true
        } ?: false
        if (!drained) {
            commitLoopJob?.cancel()
        }
        commitLoopJob = null
        if (cCh != null && currentSession != null) {
            while (true) {
                val leftover = cCh.tryReceive().getOrNull() ?: break
                val pr = persistPendingAudioRange(
                    sessionId = currentSession.id,
                    seqIndex = leftover.seqIndex,
                    startSample = leftover.archiveStartSample,
                    endSample = leftover.archiveEndSample,
                    startMs = leftover.startMs,
                    endMs = leftover.endMs,
                    sourceLang = leftover.sourceLang.code,
                    targetLang = leftover.targetLang.code,
                    asrEngine = leftover.asrEngine.name,
                    reason = PendingAudioReasons.STOP_BACKLOG
                )
                if (pr.isPersisted) {
                    segmentReconciler.markPendingAudio(currentSession.id, leftover.seqIndex, PendingAudioReasons.STOP_BACKLOG)
                } else {
                    segmentReconciler.markBlankOrFailed(currentSession.id, leftover.seqIndex, "PERSIST_FAILED:${pr.rangeId}")
                }
            }
        }
        commitChannel = null
        xAsrLiveChannel?.close()
        xAsrLiveChannel = null

        utterancesCollectJob?.cancelAndJoin()
        speakersCollectJob?.cancel()
        pinnedCollectJob?.cancel()

        // 5. 同步刷盘 L3 温控纯录待处理区间，等待异步分段元数据落盘，再持合并锁核对完整性
        flushOpenThermalL3RangeSync(audioTimeline.totalSamplesWritten(), currentSession?.id)
        val metaDrained = withTimeoutOrNull(5_000L) {
            pendingMetadataJobs.toList().forEach { it.join() }
            true
        } ?: false
        val finalDurationMs = maxOf(elapsedMs, audioTimeline.sampleToMs(audioTimeline.totalSamplesWritten()))
        var mergeFailureReason: String? = null
        if (currentSession != null) {
            _uiState.update { st ->
                if (st.sessionId == currentSession.id && finalDurationMs > st.elapsedMs) {
                    st.copy(elapsedMs = finalDurationMs)
                } else {
                    st
                }
            }
            val mergeOutcome = deps.repository.withSessionMergeLock(currentSession.id) {
                mergeFinalizedSegmentsOnStop(
                    session = currentSession,
                    recordedMetas = recordedMetas,
                    abortedMetas = abortedMetas,
                    recCloseFailure = recCloseFailure,
                    hadStopTimeout = !encodeDrained || !frameDrained || !drained,
                    hadMetadataFailure = !metaDrained || metadataPersistFailures.get() > 0,
                    hadPersistFailure = pendingRangePersistFailures.get() > 0
                )
            }
            when (mergeOutcome) {
                is MergeStopResult.PendingRecovery -> {
                    mergeFailureReason = mergeOutcome.reason
                    runCatching {
                        deps.repository.updateRecoveryState(currentSession.id, RecoveryStates.PENDING_RECOVERY)
                    }
                    runCatching {
                        deps.vadEngine.resetStreaming()
                        vadEpochArchiveSample.set(audioTimeline.totalSamplesWritten())
                    }
                }
                is MergeStopResult.Complete -> {
                    val closedOk = finalizeClosedSession(currentSession, maxOf(finalDurationMs, mergeOutcome.durationMs))
                    if (closedOk) {
                        deleteMergedSegmentsSafely(currentSession.id)
                    } else {
                        mergeFailureReason = "会话结束状态写入数据库失败，分段已保留待恢复"
                        runCatching {
                            deps.repository.updateRecoveryState(currentSession.id, RecoveryStates.PENDING_RECOVERY)
                        }
                    }
                }
                is MergeStopResult.Partial -> {
                    val partialDur = RecordingSegmentAuditor.resolvePartialStopDurationMs(
                        timelineSamplesWritten = audioTimeline.totalSamplesWritten(),
                        sampleRate = 16_000
                    )
                    val txOk = try {
                        deps.repository.runInTransaction {
                            for (g in mergeOutcome.gaps) {
                                deps.repository.insertPendingAudioRangeIgnore(
                                    PendingAudioRangeEntity(
                                        id = "gap_${currentSession.id}_${g.startSample}_${g.endSample}",
                                        sessionId = currentSession.id,
                                        seqIndex = currentUtteranceSeq.incrementAndGet(),
                                        startSample = g.startSample,
                                        endSample = g.endSample,
                                        startMs = audioTimeline.sampleToMs(g.startSample),
                                        endMs = AudioSegmentBounds.safeEndMs(
                                            audioTimeline.sampleToMs(g.startSample),
                                            audioTimeline.sampleToMs(g.endSample),
                                            minDurationMs = 1L
                                        ),
                                        sourceLang = null,
                                        targetLang = null,
                                        asrEngine = null,
                                        reason = g.reason,
                                        processingState = ProcessingStates.BLANK_OR_FAILED,
                                        failureReason = "RECORDING_GAP_DETECTED",
                                        createdAt = System.currentTimeMillis(),
                                        updatedAt = System.currentTimeMillis()
                                    )
                                )
                            }
                            deps.repository.markSessionRecoveredWithState(
                                sessionId = currentSession.id,
                                endedAt = System.currentTimeMillis(),
                                durationMs = partialDur,
                                audioPath = currentSession.audioPath,
                                recoveryState = RecoveryStates.RECOVERED_PARTIAL,
                                isRecovered = 0
                            )
                            val rem = deps.repository.countPendingAudioRanges(currentSession.id) +
                                deps.repository.listPendingUtterances(currentSession.id).size
                            deps.repository.updatePendingCatchUpCount(currentSession.id, rem)
                        }
                        true
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        mergeFailureReason = "部分恢复结果落盘失败: ${t.message}"
                        runCatching {
                            deps.repository.updateRecoveryState(currentSession.id, RecoveryStates.PENDING_RECOVERY)
                        }
                        false
                    }
                    if (txOk) {
                        val statusText = if ("MERGED_COVERAGE_UNVERIFIED" in mergeOutcome.anomalies) {
                            if (mergeOutcome.gaps.isEmpty()) {
                                "主文件为未核实播放副本，封口原段已保留（导出 ZIP 将附带原段）"
                            } else {
                                "部分录音已保存（${mergeOutcome.gaps.size} 处已知缺口；主文件覆盖未核实，封口原段已保留）"
                            }
                        } else {
                            "部分录音已保存（存在 ${mergeOutcome.gaps.size} 处缺口 / ${mergeOutcome.anomalies.size} 项异常，分段已保留）"
                        }
                        _uiState.update {
                            it.copy(errorMessage = statusText)
                        }
                    }
                    runCatching {
                        deps.vadEngine.resetStreaming()
                        vadEpochArchiveSample.set(audioTimeline.totalSamplesWritten())
                    }
                }
                MergeStopResult.NoAudio -> {
                    val closedOk = finalizeClosedSession(currentSession, finalDurationMs)
                    if (!closedOk) {
                        mergeFailureReason = "空会话结束状态写入失败"
                        runCatching {
                            deps.repository.updateRecoveryState(currentSession.id, RecoveryStates.PENDING_RECOVERY)
                        }
                    }
                }
            }
        } else {
            runCatching {
                deps.vadEngine.resetStreaming()
                vadEpochArchiveSample.set(audioTimeline.totalSamplesWritten())
            }
        }

        // 6. 清空活动会话引用；若仍有 detached 原生补处理在途，原子转移至 CATCH_UP 租约防止 7B/Benchmark 抢占
        activeSession = null
        deps.onActiveSessionChanged(null)
        val stopCancelRes = catchUpScheduler.cancelAndAwait(timeoutMs = 150L)
        val resToCancel = pendingLiveReservation
        pendingLiveReservation = null
        deps.engineArbiter.cancelLiveReservation(resToCancel)
        val liveLease = activeEngineLease
        activeEngineLease = null
        if (liveLease != null &&
            (stopCancelRes is CatchUpCancelResult.TimedOutStillBusy || catchUpScheduler.hasDetachedBusy())
        ) {
            val transferred = deps.engineArbiter.tryTransferToCatchUp(liveLease)
            if (transferred != null && !catchUpScheduler.attachLeaseToDetachedOrKeep(transferred)) {
                deps.engineArbiter.release(transferred)
            }
        } else {
            deps.engineArbiter.release(liveLease)
        }
        return mergeFailureReason
        } finally {
            isStoppingSession.set(false)
        }
    }

    private suspend fun mergeFinalizedSegmentsOnStop(
        session: SessionEntity,
        recordedMetas: List<com.dkapp.audio.SegmentMeta> = emptyList(),
        abortedMetas: List<com.dkapp.audio.SegmentAbortInfo> = emptyList(),
        recCloseFailure: String? = null,
        hadStopTimeout: Boolean = false,
        hadMetadataFailure: Boolean = false,
        hadPersistFailure: Boolean = false
    ): MergeStopResult {
        val dbSegs = try {
            deps.repository.listAudioSegments(session.id)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return MergeStopResult.PendingRecovery("读取分段元数据失败: ${t.message}", recordedMetas.size)
        }
        val byIndex = linkedMapOf<Int, AudioSegmentEntity>()
        for (s in dbSegs) {
            byIndex[s.segmentIndex] = s
        }
        var metaWriteFailed = hadMetadataFailure
        // 补齐异步回调尚未落盘的已定稿分段，避免停录竞态漏合
        for (meta in recordedMetas) {
            if (meta.segmentIndex !in byIndex) {
                val entity = AudioSegmentEntity(
                    id = "seg_${session.id}_${meta.segmentIndex}",
                    sessionId = session.id,
                    segmentIndex = meta.segmentIndex,
                    filePath = meta.file.absolutePath,
                    startSample = meta.startSample,
                    endSample = meta.endSample,
                    startMs = meta.startMs,
                    endMs = meta.endMs,
                    state = AudioSegmentStates.FINALIZED,
                    createdAt = System.currentTimeMillis()
                )
                runCatching { deps.repository.upsertAudioSegment(entity) }
                    .onFailure { metaWriteFailed = true }
                byIndex[meta.segmentIndex] = entity
            }
        }
        val allSegs = byIndex.values.sortedBy { it.segmentIndex }
        if (hadPersistFailure) {
            return MergeStopResult.PendingRecovery(
                reason = "待处理区间落盘失败，已保留分段待恢复",
                retainedSegmentCount = allSegs.size
            )
        }
        val validIds = allSegs
            .filter { File(it.filePath).let { f -> f.exists() && f.length() > 0L } && it.state != AudioSegmentStates.CORRUPT }
            .map { it.id }
            .toSet()
        val lossGaps = buildList {
            addAll(encodeLossGaps)
            for (ab in abortedMetas) {
                add(SampleSpan(ab.startSample, ab.attemptedEndSample.coerceAtLeast(ab.startSample + 1L), PendingAudioReasons.SEGMENT_ABORT))
            }
        }
        val audit = RecordingSegmentAuditor.audit(
            allSegments = allSegs,
            validSegmentIds = validIds,
            explicitExpectedEndSample = audioTimeline.totalSamplesWritten(),
            recordedLossGaps = lossGaps,
            hadEncoderFault = encodeFaulted.get(),
            hadCloseFailure = recCloseFailure != null,
            hadStopTimeout = hadStopTimeout,
            hadMetadataFailure = metaWriteFailed,
            hadPersistFailure = hadPersistFailure,
            sampleRate = 16_000
        )

        val targetPath = session.audioPath
            ?: return if (allSegs.isNotEmpty() || audioTimeline.totalSamplesWritten() > 0L) {
                MergeStopResult.PendingRecovery("会话缺少目标录音路径", allSegs.size)
            } else {
                MergeStopResult.NoAudio
            }
        if (audit.validSegments.isEmpty()) {
            val expectedAudio = audioTimeline.totalSamplesWritten() > 0L ||
                encodeFaulted.get() ||
                encodeDroppedFrames.get() > 0L ||
                recCloseFailure != null ||
                hadStopTimeout ||
                lossGaps.isNotEmpty()
            return if (expectedAudio) {
                MergeStopResult.PendingRecovery(
                    reason = recCloseFailure ?: if (encodeFaulted.get()) "编码器已熔断，无有效分段" else "无有效已定稿音频分段",
                    retainedSegmentCount = allSegs.size
                )
            } else {
                MergeStopResult.NoAudio
            }
        }

        val mergeInputs = audit.validSegments.map {
            M4aMergeSegment(
                file = File(it.filePath),
                startSample = it.startSample,
                endSample = it.endSample,
                startMs = it.startMs,
                endMs = it.endMs
            )
        }
        val targetFile = File(targetPath)
        if (targetFile.exists()) {
            // 已有旧主音频：严禁用未证明有效覆盖的新合并文件覆盖或删除旧主
            val existingProbe = withContext(Dispatchers.IO) { deps.repository.probeM4a(targetFile) }
            return if (existingProbe.valid && existingProbe.seekable && existingProbe.durationMs > 0L) {
                val anomalies = (audit.anomalies + if (!existingProbe.coverageVerified) listOf("MERGED_COVERAGE_UNVERIFIED") else emptyList()).distinct()
                MergeStopResult.Partial(
                    durationMs = existingProbe.durationMs,
                    segmentCount = audit.validSegments.size,
                    gaps = audit.gaps,
                    anomalies = anomalies
                )
            } else {
                MergeStopResult.PendingRecovery(
                    reason = "已存在旧主音频但不可播放，新合并输出覆盖未核实，已保留旧主与封口原段",
                    retainedSegmentCount = audit.validSegments.size
                )
            }
        }
        val tmpFile = File(targetFile.parentFile ?: appContext.filesDir, "${targetFile.name}.merge.tmp")
        var mergeError: String? = null
        val mergeRes = withContext(Dispatchers.IO) {
            val res = try {
                deps.repository.probeAndMergeSegmentsTimeline(mergeInputs, tmpFile)
            } catch (ce: CancellationException) {
                DefaultFileOps.deleteFile(tmpFile)
                throw ce
            } catch (t: Throwable) {
                DefaultFileOps.deleteFile(tmpFile)
                return@withContext M4aProbeResult(
                    valid = false,
                    error = "分段合并异常: ${t.message ?: t.javaClass.simpleName}"
                )
            }
            if (res.valid && res.seekable && res.durationMs > 0L) {
                val synced = DefaultFileOps.fsync(tmpFile)
                if (!synced) {
                    mergeError = "合并临时文件 fsync 失败"
                    DefaultFileOps.deleteFile(tmpFile)
                    return@withContext res.copy(valid = false, error = mergeError)
                }
                val moved = DefaultFileOps.renameIfAbsent(tmpFile, targetFile)
                if (!moved) {
                    mergeError = "合并文件发布失败（目标已存在或当前存储不支持无覆盖原子发布），已保留原段待恢复"
                    DefaultFileOps.deleteFile(tmpFile)
                    res.copy(valid = false, error = mergeError)
                } else {
                    res.copy(valid = true)
                }
            } else {
                DefaultFileOps.deleteFile(tmpFile)
                res.copy(
                    valid = false,
                    error = res.error ?: if (res.durationMs <= 0L) "合并输出时长无效（<= 0 ms）" else "合并输出无效或不可定位"
                )
            }
        }
        if (mergeRes.valid && mergeRes.seekable && mergeRes.durationMs > 0L) {
            return if (mergeRes.coverageVerified && audit.isComplete) {
                val effectiveDur = maxOf(mergeRes.durationMs, audit.validSegments.maxOf { it.endMs })
                MergeStopResult.Complete(durationMs = effectiveDur, segmentCount = audit.validSegments.size)
            } else {
                // 未证明有效覆盖或存在缺口/异常：严禁标记 COMPLETE/MERGED 或删除任何已定稿分段文件
                val anomalies = (audit.anomalies + if (!mergeRes.coverageVerified) listOf("MERGED_COVERAGE_UNVERIFIED") else emptyList()).distinct()
                MergeStopResult.Partial(
                    durationMs = mergeRes.durationMs,
                    segmentCount = audit.validSegments.size,
                    gaps = audit.gaps,
                    anomalies = anomalies
                )
            }
        }
        // 合并失败：严禁删除任何已定稿分段文件，留待恢复流程处理
        return MergeStopResult.PendingRecovery(
            reason = mergeRes.error ?: recCloseFailure ?: "分段合并验证失败",
            retainedSegmentCount = audit.validSegments.size
        )
    }

    private suspend fun deleteMergedSegmentsSafely(sessionId: String) {
        val segs = runCatching { deps.repository.listAudioSegments(sessionId) }.getOrDefault(emptyList())
        for (seg in segs) {
            runCatching { deps.repository.updateAudioSegmentState(seg.id, AudioSegmentStates.MERGED) }
            val f = File(seg.filePath)
            if (f.exists() && !f.delete()) {
                runCatching {
                    deps.repository.enqueueTempDeletion(
                        PendingFileDeletionEntity(
                            id = "tmp_${seg.id}",
                            sessionId = sessionId,
                            targetPath = f.absolutePath,
                            isDirectory = false,
                            kind = PendingDeletionKinds.SEGMENT_TEMP,
                            createdAt = System.currentTimeMillis(),
                            retryCount = 0,
                            lastError = "停录清理临时分段失败"
                        )
                    )
                }
            }
        }
    }

    private suspend fun persistPendingAudioRange(
        sessionId: String,
        seqIndex: Int,
        startSample: Long,
        endSample: Long,
        startMs: Long,
        endMs: Long,
        sourceLang: String?,
        targetLang: String?,
        asrEngine: String?,
        reason: String,
        countFailure: Boolean = true
    ): PendingRangePersistResult {
        val now = System.currentTimeMillis()
        val entity = PendingAudioRangeEntity(
            id = "rng_${sessionId}_${seqIndex}_${startSample}_${endSample}",
            sessionId = sessionId,
            seqIndex = seqIndex,
            startSample = startSample,
            endSample = endSample,
            startMs = startMs,
            endMs = endMs,
            sourceLang = sourceLang,
            targetLang = targetLang,
            asrEngine = asrEngine,
            reason = reason,
            processingState = ProcessingStates.PENDING_AUDIO,
            failureReason = null,
            createdAt = now,
            updatedAt = now
        )
        val result = deps.repository.persistPendingAudioRangeChecked(entity)
        when (result) {
            is PendingRangePersistResult.Inserted -> {
                if (result.countSynced) {
                    val cnt = runCatching {
                        deps.repository.countPendingAudioRanges(sessionId) +
                            deps.repository.listPendingUtterances(sessionId).size
                    }.getOrNull()
                    if (cnt != null && (activeSession?.id == sessionId || _uiState.value.sessionId == sessionId)) {
                        _uiState.update { it.copy(pendingCatchUpCount = cnt) }
                    }
                } else {
                    _uiState.update { it.copy(errorMessage = "待处理计数同步失败: ${result.countError}") }
                }
            }
            is PendingRangePersistResult.AlreadyExistsIdentical -> {
                if (!result.countSynced) {
                    _uiState.update { it.copy(errorMessage = "待处理计数同步失败: ${result.countError}") }
                }
            }
            is PendingRangePersistResult.Conflict -> {
                if (countFailure) pendingRangePersistFailures.incrementAndGet()
                _uiState.update { it.copy(errorMessage = "待处理区间ID冲突: ${result.reason}") }
            }
            is PendingRangePersistResult.RetryableFailure -> {
                if (countFailure) pendingRangePersistFailures.incrementAndGet()
                _uiState.update { it.copy(errorMessage = "待处理区间暂存失败（可重试）: ${result.reason}") }
            }
            is PendingRangePersistResult.FatalFailure -> {
                if (countFailure) pendingRangePersistFailures.incrementAndGet()
                _uiState.update { it.copy(errorMessage = "待处理区间持久化失败: ${result.reason}") }
            }
        }
        return result
    }

    private suspend fun finalizeClosedSession(closedSession: SessionEntity?, elapsedMs: Long): Boolean {
        var ok = true
        if (closedSession != null) {
            ok = try {
                // 严禁因 0 句删除音频文件（留存可回听/可恢复证据，统一由 7 天清理或用户显式删除）
                deps.repository.finishSession(closedSession.id, elapsedMs)
                true
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update { it.copy(errorMessage = "会话结束状态写入失败: ${t.message}") }
                false
            }
        }
        runCatching {
            deps.vadEngine.resetStreaming()
            vadEpochArchiveSample.set(audioTimeline.totalSamplesWritten())
        }
        return ok
    }

    suspend fun stopSessionAndAwait(statusMessage: String = "会话已结束并归档至本地数据库"): String? {
        return stopMatchingSession(statusMessage, activeSession?.id)
    }

    private suspend fun stopMatchingSession(statusMessage: String, expectedId: String?): String? {
        return stopMutex.withLock {
            val currentSession = activeSession
            if (currentSession?.id != expectedId) return@withLock null
            val elapsed = _uiState.value.elapsedMs
            val mergeFailure = drainAndFinalizePipelineLocked(currentSession, elapsed)
            if (deps.mtEngine.isLoaded()) {
                runCatching { deps.mtEngine.setThreads(deps.preferences.current().idleMtThreads) }
            }
            AudioSessionService.stopService(appContext)
            // Room 的最终通知可能晚于收尾取消订阅，归档完成后按落库状态刷新一次。
            if (currentSession != null && _uiState.value.sessionId == currentSession.id) {
                try {
                    val rows = deps.repository.listUtterances(currentSession.id)
                    publishUtterances(currentSession.id, sessionGenerationGuard.current(), rows)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Exception) {
                    _uiState.update { it.copy(errorMessage = "末句状态刷新失败，请在复盘中核对：${err.message}") }
                }
            }
            if (mergeFailure != null) {
                _uiState.update {
                    it.copy(
                        isSessionRunning = false,
                        isRecordingActive = false,
                        isPaused = false,
                        isAsrInputMuted = false,
                        needsAudioSourceSelection = false,
                        isThermalAsrPaused = false,
                        captureBlockReason = CaptureBlockReason.NONE,
                        isWarmingModels = false,
                        isCamppLoaded = false,
                        waveformRms = 0f,
                        liveDraft = null,
                        pendingText = null,
                        errorMessage = "录音合并失败，分段已保留待恢复：$mergeFailure",
                        engineReadyStatus = "录音合并失败，分段已保留待恢复：$mergeFailure"
                    )
                }
                if (!pauseLiveMt && currentThermalTier != ThermalTier.L3_SEVERE) {
                    runCatching { deps.repository.listPendingAudioSessionIds() }.getOrNull()?.forEach { sid ->
                        if (sid != currentSession?.id) {
                            catchUpScheduler.enqueue(sid, rescan = true)
                        }
                    }
                    catchUpScheduler.kickIfEligible()
                }
                return@withLock null
            }
            _uiState.update {
                it.copy(
                    isSessionRunning = false,
                    isRecordingActive = false,
                    isPaused = false,
                    isAsrInputMuted = false,
                    needsAudioSourceSelection = false,
                    isThermalAsrPaused = false,
                    captureBlockReason = CaptureBlockReason.NONE,
                    isWarmingModels = false,
                    isCamppLoaded = false,
                    waveformRms = 0f,
                    liveDraft = null,
                    pendingText = null,
                    engineReadyStatus = statusMessage
                )
            }
            currentSession?.id?.let { finishedId ->
                runCatching { deps.onSessionStoppedForIndexing(finishedId) }
                val pending = runCatching {
                    deps.repository.countPendingAudioRanges(finishedId) +
                        deps.repository.listPendingUtterances(finishedId).size
                }.getOrDefault(0)
                if (pending > 0) {
                    catchUpScheduler.enqueue(finishedId, rescan = true)
                }
            }
            runCatching { deps.repository.listPendingAudioSessionIds() }.getOrNull()?.forEach { sid ->
                catchUpScheduler.enqueue(sid, rescan = true)
            }
            if (!pauseLiveMt && currentThermalTier != ThermalTier.L3_SEVERE) {
                catchUpScheduler.kickIfEligible()
            }
            currentSession?.id
        }
    }

    fun stopSession() {
        val expectedId = activeSession?.id
        scope.launch {
            stopMatchingSession("会话已结束并归档至本地数据库", expectedId)
        }
    }

    /**
     * 停止会议录音，等待最后片段入库后执行 <0.5s 会后 HAC 全局声纹精修，并回调跳转复盘详情页。
     */
    fun stopSessionAndRefineForReview(onReady: (String) -> Unit) {
        val sid = activeSession?.id ?: _uiState.value.sessionId ?: return

        scope.launch {
            _uiState.update {
                it.copy(
                    isRefiningSpeakers = true,
                    engineReadyStatus = "正在收尾录音并执行全局声纹精修..."
                )
            }
            val stoppedId = stopSessionAndAwait(statusMessage = "正在执行全局声纹聚类...")
            if (stoppedId == null) {
                _uiState.update {
                    it.copy(
                        isRefiningSpeakers = false,
                        engineReadyStatus = it.errorMessage ?: "录音合并失败，已保留分段待恢复"
                    )
                }
                return@launch
            }
            val hasUtts = deps.repository.listUtterances(sid).isNotEmpty()
            if (hasUtts) {
                runCatching { deps.repository.refineSessionSpeakersWithHac(sid) }
            }
            runCatching { deps.onSessionStoppedForIndexing(sid) }

            _uiState.update {
                it.copy(
                    isSessionRunning = false,
                    isRecordingActive = false,
                    isPaused = false,
                    isAsrInputMuted = false,
                    captureBlockReason = CaptureBlockReason.NONE,
                    isRefiningSpeakers = false,
                    waveformRms = 0f,
                    liveDraft = null,
                    pendingText = null,
                    engineReadyStatus = "会议已归档并完成全局声纹聚类"
                )
            }
            withContext(Dispatchers.Main) {
                onReady(sid)
            }
        }
    }

    /**
     * 录音中途无损升级为会议模式：不停麦、不断 M4A、保留同一个 sessionId，并按需懒挂载 CAM++ 声纹引擎。
     */
    fun upgradeToMeeting() {
        val sid = _uiState.value.sessionId ?: return
        if (_uiState.value.isMeetingUpgraded) return
        scope.launch {
            deps.repository.upgradeSessionToMeeting(sid)
            configureVadForCurrentState(_uiState.value.outdoorNoiseReduction, isMeeting = true)
            val existingSpeakers = deps.repository.listSpeakers(sid)
            if (existingSpeakers.isEmpty()) {
                deps.repository.upsertSpeaker(
                    SpeakerEntity(
                        sessionId = sid,
                        clusterId = "A",
                        displayName = SpeakerClusteringEngine.defaultDisplayName("A"),
                        colorHex = SpeakerClusteringEngine.colorForClusterId("A")
                    )
                )
            }
            val prevUtts = deps.repository.listUtterances(sid)
            onlineSpeakerTracker.seedFromUtterances(
                prevUtts.map {
                    SpeakerClusterInput(
                        utteranceId = it.id,
                        seqIndex = it.seqIndex,
                        currentClusterId = it.speakerClusterId,
                        embedding = SpeakerClusteringEngine.bytesToFloatArray(it.embeddingBlob),
                        durationMs = (it.endMs - it.startMs).coerceAtLeast(0L)
                    )
                }
            )
            observeSessionSpeakers(sid)
            observeSessionPinnedEntities(sid)
            _uiState.update {
                it.copy(
                    isMeetingUpgraded = true,
                    engineReadyStatus = "已无缝升级为会议模式（正在挂载 CAM++ 声纹）"
                )
            }
            ensureCamppLoadedAsync()
        }
    }

    fun renameSpeaker(clusterId: String, newName: String) {
        val sid = _uiState.value.sessionId ?: return
        val clean = newName.trim()
        if (clean.isEmpty()) return
        scope.launch {
            deps.repository.renameSpeakerAndLock(sid, clusterId, clean)
        }
    }

    fun dismissPinnedEntity(entityId: String) {
        scope.launch {
            deps.repository.dismissPinnedEntity(entityId)
        }
    }

    suspend fun recognizeGlossaryImage(uri: Uri): OfflineOcrExtraction =
        deps.onRecognizeGlossaryImage?.let { recognizer ->
            runCatching { recognizer(uri) }.getOrNull()
        } ?: OfflineGlossaryOcr.extractFromImageUri(appContext, uri)

    suspend fun stagePreMeetingAttachment(uri: Uri): File? =
        deps.repository.stagePreMeetingAttachmentFromUri(uri)

    fun archiveOcrAttachmentForCurrentSession(uri: Uri) {
        val sid = activeSession?.id ?: _uiState.value.sessionId ?: return
        scope.launch {
            deps.repository.saveSessionAttachmentFromUri(sid, uri)
        }
    }

    fun saveGlossaryTerm(
        danish: String,
        chinese: String,
        aliasesCsv: String,
        persistent: Boolean,
        groupName: String = "会议术语"
    ) {
        val cleanDa = danish.trim()
        if (cleanDa.isEmpty()) return
        val cleanZh = chinese.trim()
        val aliases = aliasesCsv.split(",", "，", "\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(cleanDa, ignoreCase = true) }

        scope.launch {
            if (persistent) {
                val aliasesArr = JSONArray().apply { aliases.forEach { put(it) } }.toString()
                deps.repository.upsertGlossaryTerm(
                    GlossaryTermEntity(
                        id = "gt_${cleanDa.lowercase().hashCode()}_${UUID.randomUUID().toString().take(4)}",
                        groupName = groupName,
                        danishTerm = cleanDa,
                        preferredChinese = cleanZh,
                        aliasesJson = aliasesArr,
                        isPersistent = true,
                        enabledByDefault = true
                    )
                )
            }
            val newEntry = GlossaryEntry(
                danishTerm = cleanDa,
                preferredChinese = cleanZh.ifBlank { null },
                aliases = aliases
            )
            injectSessionGlossaryTerms(listOf(newEntry))
        }
    }

    fun setGlossaryTermEnabled(id: String, enabled: Boolean) {
        scope.launch {
            deps.repository.setGlossaryTermEnabled(id, enabled)
            loadGlossaryFromDb()
        }
    }

    fun deleteGlossaryTerm(id: String) {
        scope.launch {
            deps.repository.deleteGlossaryTerm(id)
            loadGlossaryFromDb()
        }
    }

    fun injectSessionGlossaryTerms(entries: List<GlossaryEntry>) {
        if (entries.isEmpty()) return
        val mergedExtra = linkedMapOf<String, GlossaryEntry>()
        for (e in sessionExtraGlossary) mergedExtra[e.danishTerm.lowercase()] = e
        for (e in entries) mergedExtra[e.danishTerm.lowercase()] = e
        sessionExtraGlossary = mergedExtra.values.toList()
        refreshActiveGlossaryFromDb()
    }

    /**
     * 供外部词典/生词本注入新术语后立即重载 DB 术语表，下一句按实际命中词决定是否重建前缀。
     */
    fun refreshActiveGlossaryFromDb() {
        scope.launch {
            loadGlossaryFromDb()
        }
    }

    /**
     * 供词典离线发音与原声切片播报在扬声器外放期同步置位/恢复 ASR 静音门控，严禁自录进字幕。
     */
    fun setExternalAsrInputMuted(muted: Boolean) {
        activeCapturer?.asrInputMuted = muted
        _uiState.update { it.copy(isAsrInputMuted = muted) }
    }

    fun updateAlertKeywords(raw: String) {
        deps.preferences.setAlertKeywordsRaw(raw)
        _uiState.update { it.copy(alertKeywords = KeywordAlertMatcher.parseKeywords(raw)) }
    }

    fun clearLatestKeywordAlert() {
        _uiState.update { it.copy(latestKeywordAlert = null) }
    }

    fun testKeywordHapticAlert() {
        triggerKeywordHaptics(matchedKeyword = "测试点名", bypassCooldown = true)
    }

    private fun triggerKeywordHaptics(matchedKeyword: String, bypassCooldown: Boolean = false) {
        val now = System.currentTimeMillis()
        val prev = lastKeywordAlertAtMs.get()
        if (!bypassCooldown && now - prev < 8_000L) return
        if (!bypassCooldown && !lastKeywordAlertAtMs.compareAndSet(prev, now)) return

        _uiState.update { it.copy(latestKeywordAlert = matchedKeyword) }
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return@runCatching

            if (!vibrator.hasVibrator()) return@runCatching
            val effect = if (vibrator.hasAmplitudeControl()) {
                VibrationEffect.createWaveform(longArrayOf(0L, 45L, 70L, 65L), intArrayOf(0, 180, 0, 255), -1)
            } else {
                VibrationEffect.createOneShot(80L, VibrationEffect.DEFAULT_AMPLITUDE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val attrs = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION)
                vibrator.vibrate(effect, attrs)
            } else {
                @Suppress("DEPRECATION")
                val audioAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect, audioAttrs)
            }
        }
    }

    fun toggleOutdoorNoiseReduction() {
        val next = !_uiState.value.outdoorNoiseReduction
        deps.preferences.setOutdoorNoiseReduction(next)
        activeCapturer?.highPassEnabled = next
        scope.launch {
            configureVadForCurrentState(next, _uiState.value.isMeetingUpgraded)
            if (next && !gtcrnReady.get()) {
                val gtcrnFile = deps.registry.resolveGtcrnModelFile()
                if (gtcrnFile != null) {
                    runCatching {
                        deps.gtcrnEngine.load(gtcrnFile, 1)
                        gtcrnReady.set(true)
                    }
                }
            }
        }
    }

    fun toggleStarred() {
        val sid = _uiState.value.sessionId ?: return
        val next = !_uiState.value.isStarred
        activeSession = activeSession?.takeIf { it.id == sid }?.copy(isStarred = next)
        scope.launch {
            deps.repository.toggleStarred(sid, next)
            _uiState.update { it.copy(isStarred = next) }
        }
    }

    fun updatePreferredMtQuant(quant: String) {
        deps.preferences.setPreferredMtQuant(quant)
        val settings = deps.preferences.current()
        if (_uiState.value.isSessionRunning) {
            scope.launch {
                val targetGguf = deps.registry.resolvePreferredGguf(settings.preferredMtQuant) ?: return@launch
                if (deps.mtEngine.currentModelPath() != targetGguf.file.absolutePath) {
                    _uiState.update { it.copy(engineReadyStatus = "正在热切换 Hy-MT3 ${targetGguf.quantizationTag}...") }
                    runCatching {
                        deps.mtEngine.load(targetGguf.file, nCtx = 2048, nThreads = settings.mtThreads)
                        _uiState.update {
                            it.copy(
                                activeQuantTag = targetGguf.quantizationTag,
                                engineReadyStatus = "已切换为 ${targetGguf.quantizationTag}"
                            )
                        }
                    }.onFailure { err ->
                        _uiState.update { it.copy(errorMessage = "切换量化失败: ${err.message}") }
                    }
                }
            }
        }
    }

    // ==================== 8 秒慢放救急 ====================

    fun openSlowReplay() {
        val samples = replayRingBuffer.readLastSeconds(8.0f)
        if (samples.isEmpty()) {
            _uiState.update { it.copy(errorMessage = "暂无可回放的最近语音（请先录制几秒丹麦语）") }
            return
        }
        val durationMs = (samples.size * 1000L) / 16_000L
        val currentElapsed = _uiState.value.elapsedMs
        val windowStart = (currentElapsed - 8_500L).coerceAtLeast(0L)
        val recentUtterances = _uiState.value.utterances.filter {
            it.entity.endMs >= windowStart
        }.takeLast(3)

        val pairedDa = buildString {
            recentUtterances.forEach { append(it.entity.danishCorrected).append(" ") }
            _uiState.value.liveDraft?.danishPreview?.takeIf { it.isNotBlank() }?.let { append(it) }
        }.trim().ifBlank { "（最近 8 秒原始声波缓冲）" }

        val pairedZh = buildString {
            recentUtterances.forEach {
                if (it.entity.chineseTranslation.isNotBlank()) append(it.entity.chineseTranslation).append(" ")
            }
            _uiState.value.liveDraft?.chinesePreview?.takeIf { it.isNotBlank() }?.let { append(it) }
        }.trim()

        val headset = deps.playbackManager.isHeadsetConnected()
        val hasEarpiece = deps.playbackManager.hasEarpiece()
        val isRecActive = _uiState.value.isRecordingActive && !_uiState.value.isPaused
        val forceSpk = _uiState.value.slowReplay.forceSpeaker
        val route = deps.playbackManager.resolveRoute(
            forceSpeaker = forceSpk,
            isRecordingActive = isRecActive
        )
        val speed = _uiState.value.slowReplay.speed

        _uiState.update {
            it.copy(
                slowReplay = SlowReplayState(
                    isVisible = true,
                    isPlaying = true,
                    speed = speed,
                    forceSpeaker = forceSpk,
                    headsetConnected = headset,
                    hasEarpiece = hasEarpiece,
                    activeRoute = route,
                    durationMs = durationMs,
                    pairedDanishText = pairedDa,
                    pairedChineseText = pairedZh,
                    samples = samples
                )
            )
        }
        playSlowSamples(samples, speed, forceSpk)
    }

    fun replaySlowAgain(speed: Float? = null, forceSpeaker: Boolean? = null) {
        val cur = _uiState.value.slowReplay
        val targetSpeed = speed ?: cur.speed
        val targetForceSpeaker = forceSpeaker ?: cur.forceSpeaker
        val headset = deps.playbackManager.isHeadsetConnected()
        val hasEarpiece = deps.playbackManager.hasEarpiece()
        val isRecActive = _uiState.value.isRecordingActive && !_uiState.value.isPaused
        val route = deps.playbackManager.resolveRoute(
            forceSpeaker = targetForceSpeaker,
            isRecordingActive = isRecActive
        )
        _uiState.update {
            it.copy(
                slowReplay = it.slowReplay.copy(
                    speed = targetSpeed,
                    forceSpeaker = targetForceSpeaker,
                    headsetConnected = headset,
                    hasEarpiece = hasEarpiece,
                    activeRoute = route,
                    isPlaying = true
                )
            )
        }
        if (cur.samples.isNotEmpty()) {
            playSlowSamples(cur.samples, targetSpeed, targetForceSpeaker)
        }
    }

    fun closeSlowReplay() {
        deps.playbackManager.stopCurrentPlayback()
        activeCapturer?.asrInputMuted = false
        _uiState.update {
            it.copy(
                isAsrInputMuted = false,
                slowReplay = it.slowReplay.copy(isVisible = false, isPlaying = false)
            )
        }
    }

    private fun playSlowSamples(samples: FloatArray, speed: Float, forceSpeaker: Boolean) {
        val gen = playbackGeneration.incrementAndGet()
        val isRecActive = _uiState.value.isRecordingActive && !_uiState.value.isPaused
        scope.launch {
            try {
                deps.playbackManager.playSlowReplay(
                    samples = samples,
                    sampleRate = 16_000,
                    speed = speed,
                    forceSpeaker = forceSpeaker,
                    isRecordingActive = isRecActive,
                    onMuteAsrChanged = { muted ->
                        if (playbackGeneration.get() == gen || !muted) {
                            activeCapturer?.asrInputMuted = muted
                            _uiState.update { it.copy(isAsrInputMuted = muted) }
                        }
                    },
                    onFinished = {
                        if (playbackGeneration.get() == gen) {
                            _uiState.update { it.copy(slowReplay = it.slowReplay.copy(isPlaying = false)) }
                        }
                    }
                )
            } catch (_: CancellationException) {
                // 用户切外放/重放/收起主动取消上一条音轨属于正常流程，不提示报错
            } catch (err: Throwable) {
                if (playbackGeneration.get() == gen) {
                    activeCapturer?.asrInputMuted = false
                    _uiState.update {
                        it.copy(
                            isAsrInputMuted = false,
                            slowReplay = it.slowReplay.copy(isPlaying = false),
                            errorMessage = "慢放回放失败: ${err.message}"
                        )
                    }
                }
            }
        }
    }

    // ==================== 手动中译丹麦语大字提词 + Piper TTS 懒加载 ====================

    fun openPromptSpeak() {
        refreshTtsAvailability()
        val hasEarpiece = deps.playbackManager.hasEarpiece()
        val headset = deps.playbackManager.isHeadsetConnected()
        _uiState.update {
            it.copy(
                promptSpeak = it.promptSpeak.copy(
                    isVisible = true,
                    hasEarpiece = hasEarpiece,
                    headsetConnected = headset,
                    errorMessage = null
                )
            )
        }
    }

    fun closePromptSpeak() {
        playbackGeneration.incrementAndGet()
        deps.playbackManager.stopCurrentPlayback()
        activeCapturer?.asrInputMuted = false
        _uiState.update {
            it.copy(
                isAsrInputMuted = false,
                promptSpeak = it.promptSpeak.copy(isVisible = false, isSynthesizingOrPlaying = false)
            )
        }
    }

    fun updatePromptChineseInput(text: String) {
        val cur = _uiState.value.promptSpeak
        if (cur.chineseInput.trim() == text.trim()) {
            _uiState.update { it.copy(promptSpeak = it.promptSpeak.copy(chineseInput = text, errorMessage = null)) }
            return
        }
        promptTranslateGeneration.incrementAndGet()
        promptTranslateJob?.cancel()
        promptTranslateJob = null
        val stopTts = cur.isSynthesizingOrPlaying
        if (stopTts) {
            playbackGeneration.incrementAndGet()
            deps.playbackManager.stopCurrentPlayback()
            activeCapturer?.asrInputMuted = false
        }
        _uiState.update {
            it.copy(
                isAsrInputMuted = if (stopTts) false else it.isAsrInputMuted,
                promptSpeak = it.promptSpeak.copy(
                    chineseInput = text,
                    danishOutput = "",
                    outputLang = null,
                    isTranslating = false,
                    isSynthesizingOrPlaying = false,
                    errorMessage = null
                )
            )
        }
    }

    fun selectPromptCategory(cat: String) {
        _uiState.update { it.copy(promptSpeak = it.promptSpeak.copy(selectedCategory = cat)) }
    }

    fun setPromptTargetLang(target: SpokenLanguage) {
        val safeTarget = if (target == SpokenLanguage.EN) SpokenLanguage.EN else SpokenLanguage.DA
        val curPrompt = _uiState.value.promptSpeak
        if (curPrompt.targetLang == safeTarget && curPrompt.errorMessage == null) return
        promptTranslateGeneration.incrementAndGet()
        promptTranslateJob?.cancel()
        promptTranslateJob = null
        val stopTts = curPrompt.isSynthesizingOrPlaying
        if (stopTts) {
            playbackGeneration.incrementAndGet()
            deps.playbackManager.stopCurrentPlayback()
            activeCapturer?.asrInputMuted = false
        }
        _uiState.update {
            it.copy(
                isAsrInputMuted = if (stopTts) false else it.isAsrInputMuted,
                promptSpeak = it.promptSpeak.copy(
                    targetLang = safeTarget,
                    danishOutput = "",
                    outputLang = null,
                    isTranslating = false,
                    isSynthesizingOrPlaying = false,
                    errorMessage = null
                )
            )
        }
    }

    fun togglePromptFlip180() {
        _uiState.update { it.copy(promptSpeak = it.promptSpeak.copy(isFlipped180 = !it.promptSpeak.isFlipped180)) }
    }

    fun applyQuickPhrase(phrase: QuickPhraseEntity) {
        val cachedLang = SpokenLanguage.fromCodeOrNull(QuickPhraseCachePolicy.resolveCachedLanguageCode(phrase))
        val targetLang = _uiState.value.promptSpeak.targetLang
        val decision = decideQuickPhraseApply(
            phraseChinese = phrase.chineseText,
            phraseCachedText = phrase.cachedDanishText,
            cachedLang = cachedLang,
            targetLang = targetLang
        )
        promptTranslateGeneration.incrementAndGet()
        promptTranslateJob?.cancel()
        promptTranslateJob = null
        val stopTts = _uiState.value.promptSpeak.isSynthesizingOrPlaying
        if (stopTts) {
            playbackGeneration.incrementAndGet()
            deps.playbackManager.stopCurrentPlayback()
            activeCapturer?.asrInputMuted = false
        }
        _uiState.update {
            it.copy(
                isAsrInputMuted = if (stopTts) false else it.isAsrInputMuted,
                promptSpeak = it.promptSpeak.copy(
                    chineseInput = decision.chineseInput,
                    danishOutput = decision.outputText,
                    outputLang = decision.outputLang,
                    isTranslating = false,
                    isSynthesizingOrPlaying = false,
                    errorMessage = decision.errorMessage
                )
            )
        }
    }

    fun saveCurrentPromptAsQuickPhrase(category: String = "日常") {
        val prompt = _uiState.value.promptSpeak
        val zh = prompt.chineseInput.trim()
        val outText = prompt.danishOutput.trim()
        if (!canSavePromptPhrase(zh, outText, prompt.targetLang, prompt.outputLang, isTranslating = prompt.isTranslating)) {
            if (zh.isNotBlank() && outText.isNotBlank()) {
                val msg = if (prompt.isTranslating) {
                    "正在生成译文，请完成后再收藏"
                } else {
                    "当前译文语种未确认，请先翻译后再收藏"
                }
                _uiState.update {
                    it.copy(promptSpeak = it.promptSpeak.copy(errorMessage = msg))
                }
            }
            return
        }
        val outLang = prompt.outputLang ?: return
        scope.launch {
            deps.repository.saveCustomQuickPhrase(category, zh, outText, outLang.code)
        }
    }

    /**
     * 高优先级插队翻译「中 -> 丹」大字提词（清空并抢占排队中的日常/会议丹->中句）。
     */
    fun translatePromptChineseToDanish() {
        val zh = _uiState.value.promptSpeak.chineseInput.trim()
        if (zh.isEmpty()) return
        val promptTargetLang = _uiState.value.promptSpeak.targetLang
        val reqGen = promptTranslateGeneration.incrementAndGet()
        promptTranslateJob?.cancel()
        promptTranslateJob = scope.launch {
            _uiState.update {
                it.copy(
                    promptSpeak = it.promptSpeak.copy(
                        isTranslating = true,
                        danishOutput = "",
                        outputLang = null,
                        errorMessage = null
                    )
                )
            }
            try {
                var cancelledBeforeTranslate = false
                engineLifecycleMutex.withLock {
                    if (promptTranslateGeneration.get() != reqGen) {
                        cancelledBeforeTranslate = true
                        return@withLock
                    }
                    ensureMtEngineLoaded(
                        updateUiState = false,
                        overrideTargetLang = promptTargetLang,
                        overrideMtGlossary = emptyList()
                    )
                }
                if (cancelledBeforeTranslate || promptTranslateGeneration.get() != reqGen) return@launch
                val res = deps.mtEngine.translate(
                    sourceText = zh,
                    targetLang = promptTargetLang.mtTargetName,
                    sourceLang = SpokenLanguage.ZH,
                    glossary = emptyList(),
                    usePrefixCache = false,
                    maxTokens = 128,
                    priorityHigh = true,
                    onTokenStream = { piece ->
                        _uiState.update { st ->
                            if (promptTranslateGeneration.get() != reqGen || st.promptSpeak.targetLang != promptTargetLang) {
                                st
                            } else {
                                st.copy(
                                    promptSpeak = st.promptSpeak.copy(
                                        danishOutput = st.promptSpeak.danishOutput + piece
                                    )
                                )
                            }
                        }
                    }
                )
                if (promptTranslateGeneration.get() != reqGen) return@launch
                if (res.translatedText.isBlank()) {
                    _uiState.update { st ->
                        if (st.promptSpeak.targetLang != promptTargetLang) st
                        else st.copy(
                            promptSpeak = st.promptSpeak.copy(
                                danishOutput = "",
                                outputLang = null,
                                isTranslating = false,
                                errorMessage = "提词翻译结果为空，请重试"
                            )
                        )
                    }
                    return@launch
                }
                _uiState.update { st ->
                    if (st.promptSpeak.targetLang != promptTargetLang) st
                    else st.copy(
                        promptSpeak = st.promptSpeak.copy(
                            danishOutput = res.translatedText,
                            outputLang = promptTargetLang,
                            isTranslating = false
                        )
                    )
                }
            } catch (ce: CancellationException) {
                if (promptTranslateGeneration.get() == reqGen) {
                    _uiState.update { st ->
                        st.copy(
                            promptSpeak = st.promptSpeak.copy(
                                danishOutput = "",
                                outputLang = null,
                                isTranslating = false
                            )
                        )
                    }
                }
                throw ce
            } catch (err: Throwable) {
                if (promptTranslateGeneration.get() == reqGen) {
                    _uiState.update { st ->
                        st.copy(
                            promptSpeak = st.promptSpeak.copy(
                                danishOutput = "",
                                outputLang = null,
                                isTranslating = false,
                                errorMessage = "提词翻译失败: ${err.message}"
                            )
                        )
                    }
                }
            }
        }
    }

    /**
     * 按需懒加载 Piper TTS 合成并朗读丹麦语；空闲 5 分钟后自动释放 C++ 内存。
     */
    fun playPromptTts(playToOtherPerson: Boolean) {
        val prompt = _uiState.value.promptSpeak
        if (!canPlayDanishPromptTts(prompt.targetLang, prompt.outputLang, prompt.danishOutput, isTranslating = prompt.isTranslating)) {
            if (prompt.danishOutput.isNotBlank()) {
                val msg = if (prompt.isTranslating) {
                    "正在生成译文，请完成后再朗读"
                } else {
                    "当前文本不是已确认的丹麦语，已阻止使用丹麦语语音朗读"
                }
                _uiState.update {
                    it.copy(promptSpeak = it.promptSpeak.copy(errorMessage = msg))
                }
            }
            return
        }
        val danish = prompt.danishOutput.trim()
        ttsAutoUnloadJob?.cancel()
        val gen = playbackGeneration.incrementAndGet()
        val isRecActive = _uiState.value.isRecordingActive && !_uiState.value.isPaused
        val hasEarpiece = deps.playbackManager.hasEarpiece()
        val headsetConnected = deps.playbackManager.isHeadsetConnected()
        val resolvedRoute = deps.playbackManager.resolveRoute(
            forceSpeaker = playToOtherPerson,
            isRecordingActive = isRecActive
        )
        val routeHint = when (resolvedRoute) {
            OutputRoute.HEADSET -> PromptTtsRouteHint.HEADSET
            OutputRoute.EARPIECE -> PromptTtsRouteHint.EARPIECE
            OutputRoute.SPEAKER -> if (isRecActive) {
                PromptTtsRouteHint.SPEAKER_MUTED
            } else {
                PromptTtsRouteHint.SPEAKER_IDLE
            }
        }
        val routeNote = when (routeHint) {
            PromptTtsRouteHint.HEADSET -> "耳机跟读中（前台收音保持不断）"
            PromptTtsRouteHint.EARPIECE -> "听筒贴耳跟读中（防串入麦克风）"
            PromptTtsRouteHint.SPEAKER_MUTED -> "外放朗读中（实时收音已自动静音防回录）"
            PromptTtsRouteHint.SPEAKER_IDLE -> "外放朗读中"
        }
        _uiState.update {
            it.copy(
                promptSpeak = it.promptSpeak.copy(
                    isSynthesizingOrPlaying = true,
                    hasEarpiece = hasEarpiece,
                    headsetConnected = headsetConnected,
                    errorMessage = null,
                    ttsRouteHint = routeHint,
                    ttsRouteNote = routeNote
                )
            )
        }
        scope.launch {
            try {
                if (playbackGeneration.get() != gen) return@launch
                val ttsDir = deps.registry.resolveSlotDir(ModelSlot.TTS)
                if (!deps.piperEngine.isLoaded()) {
                    deps.piperEngine.load(ttsDir, numThreads = 2)
                }
                if (playbackGeneration.get() != gen) {
                    scheduleTtsAutoUnload()
                    return@launch
                }
                val syn = deps.piperEngine.synthesize(danish, speed = 0.96f)
                if (playbackGeneration.get() != gen) {
                    scheduleTtsAutoUnload()
                    return@launch
                }
                deps.playbackManager.playTtsAudio(
                    samples = syn.samples,
                    sampleRate = syn.sampleRate,
                    playToOtherPerson = playToOtherPerson,
                    isRecordingActive = isRecActive,
                    onMuteAsrChanged = { muted ->
                        if (playbackGeneration.get() == gen || !muted) {
                            activeCapturer?.asrInputMuted = muted
                            _uiState.update { st -> st.copy(isAsrInputMuted = muted) }
                        }
                    },
                    onFinished = {
                        if (playbackGeneration.get() == gen) {
                            _uiState.update { st ->
                                st.copy(promptSpeak = st.promptSpeak.copy(isSynthesizingOrPlaying = false))
                            }
                        }
                    }
                )
                scheduleTtsAutoUnload()
            } catch (_: CancellationException) {
                // 正常取消不报错
            } catch (err: Throwable) {
                if (playbackGeneration.get() == gen) {
                    activeCapturer?.asrInputMuted = false
                    _uiState.update { st ->
                        st.copy(
                            isAsrInputMuted = false,
                            promptSpeak = st.promptSpeak.copy(
                                isSynthesizingOrPlaying = false,
                                errorMessage = "Piper 朗读失败: ${err.message}"
                            )
                        )
                    }
                }
            }
        }
    }

    private fun scheduleTtsAutoUnload() {
        ttsAutoUnloadJob?.cancel()
        val idleMinutes = deps.preferences.current().ttsAutoUnloadMinutes
        ttsAutoUnloadJob = scope.launch {
            delay(idleMinutes * 60_000L)
            deps.piperEngine.release()
            deps.mtEngine.trimNativeMemory()
        }
    }

    // ==================== 低置信度 ±2s 扩窗重新精解 ====================

    fun redecodeUtterance(utteranceId: String) {
        val currentItem = _uiState.value.utterances.firstOrNull { it.entity.id == utteranceId } ?: return
        val session = activeSession ?: return
        val sessionId = session.id
        if (currentItem.entity.sessionId != sessionId) return
        val sessionGen = sessionGenerationGuard.current()
        fun isSameSession(): Boolean =
            sessionGenerationGuard.isCurrent(sessionGen) && activeSession?.id == sessionId

        scope.launch {
            if (!isSameSession()) return@launch
            _uiState.update {
                if (it.sessionId == sessionId) it.copy(redecodingUtteranceId = utteranceId) else it
            }
            try {
                runCatching {
                    // D04/C06：严格使用该句落库时的语向与引擎归属，禁止在切语后退回当前语言或引擎
                    val segSrc = SpokenLanguage.fromCodeOrNull(currentItem.entity.sourceLang)
                    if (segSrc == null) {
                        if (isSameSession()) {
                            _uiState.update { it.copy(errorMessage = "该句原语向未知，未执行重解以保留原文与实体") }
                        }
                        return@launch
                    }
                    val segDst = SpokenLanguage.fromCodeOrNull(currentItem.entity.targetLang)
                    if (segDst == null) {
                        if (isSameSession()) {
                            _uiState.update { it.copy(errorMessage = "该句目标语向缺失，未执行重解以保留原文与实体") }
                        }
                        return@launch
                    }
                    val decodeAsr = currentItem.entity.asrEngine
                        ?.let { runCatching { ActiveAsrKind.valueOf(it) }.getOrNull() }
                    if (decodeAsr == null) {
                        if (isSameSession()) {
                            _uiState.update { it.copy(errorMessage = "该句识别引擎归属缺失，未执行重解以保留原文与实体") }
                        }
                        return@launch
                    }

                    val stBeforeRead = _uiState.value
                    val range = utteranceSampleMap[utteranceId]
                    val boundariesSnap = languageTimeline.snapshotBoundaries()
                    val utterancesSnap = stBeforeRead.utterances.map { it.entity }
                    val paddingSamples = 2 * 16_000L

                    val ringWindow = if (range != null) {
                        RedecodeWindowPlanner.resolve(
                            targetStartSample = range.first,
                            targetEndSample = range.second,
                            targetSourceLang = segSrc,
                            targetUtteranceId = utteranceId,
                            paddingSamples = paddingSamples,
                            boundaries = boundariesSnap,
                            utterances = utterancesSnap,
                            lossGaps = vadLossGaps.toList(),
                            sampleRate = 16_000,
                            readExact = { s, e -> archiveRingBuffer.readExactRangeByAbsoluteSamples(s, e) }
                        )
                    } else {
                        RedecodeWindowResult.Unavailable("MISSING_SAMPLE_RANGE")
                    }

                    val sessionAudioPath = session.audioPath
                    val resolvedWindow: RedecodeWindowResult = when {
                        ringWindow is RedecodeWindowResult.Ready -> ringWindow
                        !_uiState.value.isSessionRunning && !sessionAudioPath.isNullOrBlank() -> {
                            val targetStart = range?.first ?: ((currentItem.entity.startMs.coerceAtLeast(0L) * 16_000L) / 1_000L)
                            val targetEnd = range?.second ?: ((currentItem.entity.endMs.coerceAtLeast(0L) * 16_000L) / 1_000L)
                            val dbLossGaps = deps.repository.listAllPendingAudioRanges(sessionId)
                                .filter { RecordingSegmentAuditor.isLossGapReason(it.reason) }
                                .map { SampleSpan(it.startSample, it.endSample, it.reason) }
                            val fileLossGaps = dbLossGaps + encodeLossGaps.toList()
                            val audioFile = File(sessionAudioPath)
                            RedecodeWindowPlanner.resolve(
                                targetStartSample = targetStart,
                                targetEndSample = targetEnd,
                                targetSourceLang = segSrc,
                                targetUtteranceId = utteranceId,
                                paddingSamples = paddingSamples,
                                boundaries = boundariesSnap,
                                utterances = utterancesSnap,
                                lossGaps = fileLossGaps,
                                sampleRate = 16_000,
                                readExact = { s, e ->
                                    val w = WavAudioLoader.decodeFileSampleWindowTo16kMono(audioFile, s, e)
                                    if (w.isComplete &&
                                        w.coveredStartSample == s &&
                                        w.coveredEndSample == e &&
                                        w.samples.size.toLong() == e - s
                                    ) {
                                        w.samples
                                    } else {
                                        null
                                    }
                                }
                            )
                        }
                        else -> ringWindow
                    }

                    if (!isSameSession()) return@launch
                    if (resolvedWindow !is RedecodeWindowResult.Ready || resolvedWindow.samples.isEmpty()) {
                        val reasonMsg = if ((resolvedWindow as? RedecodeWindowResult.Unavailable)?.reason == "TARGET_LANGUAGE_CONFLICT") {
                            "该句音频区间与语向切换边界冲突，未执行重解以保留原文与实体"
                        } else {
                            "该句目标音频不完整、存在丢帧或已滚出内存缓冲，未执行重解以保留原文"
                        }
                        _uiState.update {
                            it.copy(errorMessage = reasonMsg)
                        }
                        return@launch
                    }

                    val settings = deps.preferences.current()
                    val decodeRes = liveAsrDecodeMutex.withLock {
                        if (!isSameSession() ||
                            decodeAsr != _uiState.value.activeAsrKind ||
                            !engineReadiness.isAsrReadyFor(decodeAsr)
                        ) {
                            null
                        } else {
                            decodeWithActiveAsr(decodeAsr, segSrc, resolvedWindow.samples, settings.asrThreads)
                        }
                    }
                    if (decodeRes == null) {
                        if (isSameSession()) {
                            _uiState.update { it.copy(errorMessage = "当前识别引擎已切换或未就绪，已中断重识别并保留原文与实体") }
                        }
                        return@launch
                    }
                    if (!isSameSession()) return@launch
                    if (decodeRes.text.isBlank()) {
                        _uiState.update { it.copy(errorMessage = "重识别结果为空，已保留原文与实体") }
                        return@launch
                    }
                    val rawText = decodeRes.text
                    val corrText = if (segSrc == SpokenLanguage.DA) {
                        GlossaryFuzzyCorrector.correct(rawText, activeGlossaryEntries).correctedText
                    } else {
                        rawText
                    }
                    val entities = if (segSrc == SpokenLanguage.DA) {
                        DanishEntityEngine.extractEntities(
                            corrText,
                            dkkToCnyRate = settings.dkkToCnyRate,
                            includeCnyApprox = true
                        )
                    } else {
                        emptyList()
                    }
                    if (segSrc == SpokenLanguage.DA && hasRedecodeClockConflict(currentItem.entity.danishCorrected, corrText, entities)) {
                        if (isSameSession()) {
                            _uiState.update { it.copy(errorMessage = "两次识别的钟点不一致，已保留原文，请回听核对") }
                        }
                        return@launch
                    }
                    val route = TrilingualLanguageRouter.resolveTranslationDecision(corrText, segSrc, segDst)
                    val finalState: String
                    val finalTranslation: String
                    if (route.shouldSkipSameLang) {
                        finalState = TranslationStates.SAME_LANG
                        finalTranslation = ""
                    } else {
                        val activeGlossary = if (route.effectiveTarget == SpokenLanguage.ZH) {
                            activeMtGlossary
                        } else emptyList()
                        var abortedBeforeMt = false
                        engineLifecycleMutex.withLock {
                            if (!isSameSession()) {
                                abortedBeforeMt = true
                                return@withLock
                            }
                            ensureMtEngineLoaded(
                                updateUiState = false,
                                overrideTargetLang = route.effectiveTarget,
                                overrideMtGlossary = activeGlossary
                            )
                        }
                        if (abortedBeforeMt || !isSameSession()) return@launch
                        val mtRes = deps.mtEngine.translate(
                            sourceText = corrText,
                            targetLang = route.effectiveTarget.mtTargetName,
                            sourceLang = segSrc,
                            glossary = activeGlossary,
                            usePrefixCache = true,
                            cacheSessionId = sessionId,
                            maxTokens = 320,
                            priorityHigh = true
                        )
                        if (!isSameSession()) return@launch
                        if (mtRes.translatedText.isBlank()) {
                            _uiState.update { it.copy(errorMessage = "重翻译结果为空，已保留原文与实体") }
                            return@launch
                        }
                        finalState = TranslationStates.DONE
                        finalTranslation = mtRes.translatedText
                    }

                    if (!isSameSession()) return@launch
                    val updatedEntity = currentItem.entity.copy(
                        danishRaw = rawText,
                        danishCorrected = corrText,
                        chineseTranslation = finalTranslation,
                        translationState = finalState,
                        avgConfidence = decodeRes.estimatedConfidence,
                        isLowConfidence = decodeRes.estimatedConfidence < LOW_CONFIDENCE_THRESHOLD,
                        failureReason = null
                    )
                    deps.repository.runInTransaction {
                        deps.repository.upsertUtterance(updatedEntity)
                        deps.repository.replacePinnedEntitiesForUtterance(sessionId, updatedEntity.id, entities)
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    if (isSameSession()) {
                        _uiState.update { it.copy(errorMessage = "扩窗重解失败: ${err.message}") }
                    }
                }
            } finally {
                if (sessionGenerationGuard.isCurrent(sessionGen)) {
                    _uiState.update {
                        if (it.redecodingUtteranceId == utteranceId && it.sessionId == sessionId) {
                            it.copy(redecodingUtteranceId = null)
                        } else it
                    }
                }
            }
        }
    }

    // ==================== 内部实时管线：音频采集 / VAD 双态 / 定稿翻译 ====================

    private fun startXAsrLiveStreamLoop(xLiveCh: Channel<Pair<Long, FloatArray>?>) {
        val loopSessionId = activeSession?.id
        xAsrLiveJob?.cancel()
        xAsrLiveJob = scope.launch {
            var handledResetSeq = xAsrResetSeq.get()
            var activeStreamStartMs = -1L
            for (msg in xLiveCh) {
                if (!isActive) break
                val startMs = msg?.first ?: -1L
                val chunk = msg?.second
                val needReset = chunk == null || handledResetSeq != xAsrResetSeq.get()
                val feedEpoch = if (chunk == null) null else engineReadiness.currentEpochForReadyAsr(ActiveAsrKind.XASR_ZH_EN)
                val stSnap = _uiState.value
                val validPre = chunk != null && feedEpoch != null && loopSessionId != null && !stSnap.isPaused &&
                    activeSession?.id == loopSessionId && stSnap.sessionId == loopSessionId &&
                    stSnap.liveDraft?.startMs == startMs && stSnap.activeAsrKind == ActiveAsrKind.XASR_ZH_EN
                if (!validPre && !needReset) continue
                runCatching {
                    var feedResetSeq = -1L
                    val step = liveAsrDecodeMutex.withLock {
                        if (chunk == null || handledResetSeq != xAsrResetSeq.get() ||
                            (activeStreamStartMs != -1L && activeStreamStartMs != startMs)
                        ) {
                            val seqAtReset = xAsrResetSeq.get()
                            if (activeSession?.id == loopSessionId && engineReadiness.isAsrReadyFor(ActiveAsrKind.XASR_ZH_EN)) {
                                deps.xAsrEngine.resetStream()
                            }
                            handledResetSeq = seqAtReset
                            activeStreamStartMs = -1L
                        }
                        val curSt = _uiState.value
                        if (!validPre || chunk == null || feedEpoch == null || curSt.isPaused ||
                            activeSession?.id != loopSessionId || curSt.sessionId != loopSessionId ||
                            curSt.liveDraft?.startMs != startMs || curSt.activeAsrKind != ActiveAsrKind.XASR_ZH_EN ||
                            xAsrResetSeq.get() != handledResetSeq ||
                            !engineReadiness.isEpochCurrent(feedEpoch) ||
                            !engineReadiness.isAsrReadyFor(ActiveAsrKind.XASR_ZH_EN)
                        ) return@withLock null
                        feedResetSeq = handledResetSeq
                        activeStreamStartMs = startMs
                        deps.xAsrEngine.feedChunk(chunk, 16_000)
                    } ?: return@runCatching
                    if (!isActive || feedEpoch == null || xAsrResetSeq.get() != feedResetSeq ||
                        !engineReadiness.isEpochCurrent(feedEpoch)
                    ) return@runCatching
                    if (step.fixedText.isNotEmpty() || step.provisionalSuffix.isNotEmpty()) {
                        _uiState.update { st ->
                            if (st.isPaused || activeSession?.id != loopSessionId ||
                                st.sessionId != loopSessionId || st.liveDraft == null ||
                                st.liveDraft.startMs != startMs || st.activeAsrKind != ActiveAsrKind.XASR_ZH_EN ||
                                xAsrResetSeq.get() != feedResetSeq || !engineReadiness.isEpochCurrent(feedEpoch)
                            ) st
                            else st.copy(
                                liveDraft = st.liveDraft.copy(
                                    startMs = startMs,
                                    danishPreview = step.fullText,
                                    chinesePreview = if (st.liveDraft.danishPreview != step.fullText) "" else st.liveDraft.chinesePreview,
                                    partialText = null,
                                    fixedPreview = step.fixedText,
                                    provisionalSuffix = step.provisionalSuffix
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    private fun startEncodeLoop(
        encodeCh: Channel<AudioFrameEvent>,
        recorder: SegmentedM4aRecorder
    ) {
        val loopSessionId = activeSession?.id
        val loopSessionGen = sessionGenerationGuard.current()
        encodeLoopJob?.cancel()
        encodeLoopJob = scope.launch(Dispatchers.IO) {
            var lastEncodedEndSample = 0L
            for (frame in encodeCh) {
                if (!isActive) break
                try {
                    // 按生产者端采样戳记检测队列丢帧：显式记录与落盘缺口，超 60s 直接推进游标保持真实时间轴
                    // 注：encodeDroppedSamples 已在采集生产者端按真实丢帧累加，此处不再重复累加
                    val gap = frame.startSample - lastEncodedEndSample
                    if (gap > 0L) {
                        val gapStart = lastEncodedEndSample
                        val gapEnd = frame.startSample
                        // R01/S01：显式记录并持久化丢帧缺口，静音填充仅用于保留时间轴，不得当作原始语音完整成功
                        encodeLossGaps += SampleSpan(gapStart, gapEnd, PendingAudioReasons.ENCODE_QUEUE_DROP)
                        persistRecordingLossGapAsync(
                            sessionId = loopSessionId,
                            sessionGen = loopSessionGen,
                            startSample = gapStart,
                            endSample = gapEnd,
                            reason = PendingAudioReasons.ENCODE_QUEUE_DROP
                        )
                        val effectiveGap = gapEnd - maxOf(gapStart, recorder.getTimelineSampleCursor())
                        if (effectiveGap > 0L) {
                            if (effectiveGap <= 16_000L * 60L) {
                                var rem = effectiveGap
                                val chunk = FloatArray(1_600)
                                while (rem > 0L) {
                                    val n = minOf(rem, chunk.size.toLong()).toInt()
                                    val pad = if (n == chunk.size) chunk else FloatArray(n)
                                    recorder.writeFloatSamples(pad)
                                    rem -= n
                                }
                            } else {
                                // 超长缺口（> 60s）：保持真实采样起点，拒绝截断或写入巨量静音
                                recorder.advanceTimelineTo(gapEnd)
                                _uiState.update {
                                    it.copy(errorMessage = "录音编码超长丢帧缺口（${effectiveGap * 1000L / 16_000L} ms），已保持采样时间轴对齐")
                                }
                            }
                        }
                    }
                    val toWrite = if (frame.inputMuted) FloatArray(frame.samples.size) else frame.samples
                    recorder.writeFloatSamples(toWrite)
                    lastEncodedEndSample = maxOf(lastEncodedEndSample, frame.endSample)
                    lastEncodedEndSampleAtomic.set(lastEncodedEndSample)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    val dropped = encodeDroppedFrames.incrementAndGet()
                    if (recorder.isFaulted()) {
                        encodeFaulted.set(true)
                        val faultMsg = "录音编码器已熔断停止（${recorder.lastFaultReason()}）"
                        val faultSid = activeSession?.id ?: break
                        _uiState.update {
                            it.copy(
                                isRecordingActive = false,
                                errorMessage = faultMsg,
                                engineReadyStatus = faultMsg
                            )
                        }
                        // R01：立即触发有序停录与部分分段保留，避免界面长期显示正常录音
                        scope.launch {
                            stopMatchingSession(faultMsg, faultSid)
                        }
                        break
                    } else {
                        _uiState.update {
                            it.copy(errorMessage = "录音分段编码异常 (第 $dropped 次): ${t.message}")
                        }
                    }
                }
            }
        }
    }

    private fun startAudioFrameLoop(
        frameCh: Channel<AudioFrameEvent>,
        commitCh: Channel<CommittedAudioSegment>,
        xLiveCh: Channel<Pair<Long, FloatArray>?>
    ) {
        frameLoopJob?.cancel()
        frameLoopJob = scope.launch {
            val activeSpeechChunks = mutableListOf<FloatArray>()
            val xAsrChunkBuf = mutableListOf<Float>()
            var speechStartSessionMs = -1L
            var speechOnsetMs = -1L
            var speechStartArchiveSample = -1L
            var lastCommittedEndArchiveSample = 0L
            var lastPreviewLaunchMs = 0L
            var lastTempMtLaunchMs = 0L
            var wasSpeaking = false
            var expectedNextSample = 0L
            var observedXAsrResetSeq = xAsrResetSeq.get()

            fun enqueueCommittedSegments(segments: List<VadSegment>, endArchSample: Long, epochSample: Long) {
                val preRollSamples = 5_120L  // 320ms @ 16kHz，救回句首弱读词 Jeg / Hvor / Hun
                val tailPadSamples = 1_920L  // 120ms @ 16kHz，防止句尾轻音被截断
                val stNow = _uiState.value
                val sidNow = activeSession?.id
                val lossGapsSnap = vadLossGaps.toList()
                val boundaries = languageTimeline.snapshotBoundaries()
                for (seg in segments) {
                    val resolved = resolveCommitAudioRange(
                        epochSample = epochSample,
                        segStartSample = seg.startSample.toLong(),
                        segSamples = seg.samples,
                        endArchSample = endArchSample,
                        lastCommittedEndSample = lastCommittedEndArchiveSample,
                        preRollSamples = preRollSamples,
                        tailPadSamples = tailPadSamples,
                        lossGaps = lossGapsSnap,
                        languageBoundaries = boundaries,
                        readExact = { s, e -> archiveRingBuffer.readExactRangeByAbsoluteSamples(s, e) }
                    ) ?: continue
                    lastCommittedEndArchiveSample = maxOf(lastCommittedEndArchiveSample, resolved.exactEndClamped)

                    val slices = languageTimeline.sliceByBoundaries(
                        startSample = resolved.startSample,
                        endSample = resolved.endSample,
                        samples = resolved.samples,
                        fallbackSource = stNow.sourceLang,
                        fallbackTarget = stNow.targetLang,
                        fallbackAsr = stNow.activeAsrKind,
                        snap = boundaries
                    )
                    for (slice in slices) {
                        val startMs = audioTimeline.sampleToMs(slice.startSample)
                        val endMs = audioTimeline.sampleToMs(slice.endSample).coerceAtLeast(startMs + 50L)
                        val seq = currentUtteranceSeq.incrementAndGet()
                        if (sidNow != null) segmentReconciler.recordReceived(sidNow, seq)
                        commitCh.trySend(
                            CommittedAudioSegment(
                                seqIndex = seq,
                                startMs = startMs,
                                endMs = endMs,
                                archiveStartSample = slice.startSample,
                                archiveEndSample = slice.endSample,
                                sourceLang = slice.sourceLang,
                                targetLang = slice.targetLang,
                                asrEngine = slice.asrEngine,
                                samples = slice.samples
                            )
                        )
                    }
                }
                activeSpeechChunks.clear()
                xAsrChunkBuf.clear()
                previewJob?.cancel()
                wasSpeaking = false
                speechStartSessionMs = -1L
                speechStartArchiveSample = -1L
                lastPreviewLaunchMs = 0L
                lastTempMtLaunchMs = 0L
                _uiState.update { it.copy(liveDraft = null) }
                if (_uiState.value.activeAsrKind == ActiveAsrKind.XASR_ZH_EN) {
                    requestXAsrReset()
                    observedXAsrResetSeq = xAsrResetSeq.get()
                }
            }

            for (frame in frameCh) {
                if (!isActive) break
                if (frame.pauseBoundary) {
                    val end = archiveRingBuffer.totalSamplesWritten()
                    val epoch = vadEpochArchiveSample.get()
                    try {
                        val tail = vadMutex.withLock {
                            val segments = deps.vadEngine.flushStreaming(16_000)
                            deps.vadEngine.resetStreaming()
                            vadEpochArchiveSample.set(end)
                            segments
                        }
                        enqueueCommittedSegments(tail, end, epoch)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (err: Exception) {
                        _uiState.update { it.copy(errorMessage = "暂停时收尾失败，请在复盘中核对录音：${err.message}") }
                    }
                    continue
                }
                try {
                    val samples = frame.samples
                    val curXReset = xAsrResetSeq.get()
                    if (curXReset != observedXAsrResetSeq) {
                        observedXAsrResetSeq = curXReset
                        xAsrChunkBuf.clear()
                    }
                    // 检测采集生产者与 VAD 消费端间的真实丢帧区间，保持时间轴零漂移并落盘待补识别区间
                    // 注：vadDroppedSamples 已在采集生产者端按真实丢帧累加，此处不再重复累加
                    val gap = frame.startSample - expectedNextSample
                    if (gap > 0L) {
                        val gapStart = expectedNextSample
                        val gapEnd = frame.startSample
                        // S01：先记录环缓丢帧缺口再零分配推进静音，确保 > 60s 缺口绝对采样对齐且不误读合成静音
                        vadLossGaps += SampleSpan(gapStart, gapEnd, PendingAudioReasons.FRAME_QUEUE_DROP)
                        replayRingBuffer.advanceSilence(gap)
                        archiveRingBuffer.advanceSilence(gap)
                        if (wasSpeaking) {
                            activeSpeechChunks.clear()
                            xAsrChunkBuf.clear()
                            previewJob?.cancel()
                            wasSpeaking = false
                            speechStartSessionMs = -1L
                            speechStartArchiveSample = -1L
                            _uiState.update { it.copy(liveDraft = null) }
                            requestXAsrReset()
                            observedXAsrResetSeq = xAsrResetSeq.get()
                        }
                        // 无条件重置流式 VAD 并同步 epoch，防止 !wasSpeaking 期间发生丢帧导致时间轴偏移
                        vadMutex.withLock { deps.vadEngine.resetStreaming() }
                        vadEpochArchiveSample.set(archiveRingBuffer.totalSamplesWritten())
                        // L3 纯录期间已由 THERMAL_L3 覆盖区间，避免重复登记重叠的 FRAME_QUEUE_DROP
                        if (!pauseLiveAsr) {
                            activeSession?.id?.let { sid ->
                                val stSnap = _uiState.value
                                val slices = languageTimeline.sliceRanges(
                                    startSample = gapStart,
                                    endSample = gapEnd,
                                    fallbackSource = stSnap.sourceLang,
                                    fallbackTarget = stSnap.targetLang,
                                    fallbackAsr = stSnap.activeAsrKind
                                )
                                for (r in slices) {
                                    persistPendingAudioRange(
                                        sessionId = sid,
                                        seqIndex = currentUtteranceSeq.incrementAndGet(),
                                        startSample = r.startSample,
                                        endSample = r.endSample,
                                        startMs = audioTimeline.sampleToMs(r.startSample),
                                        endMs = AudioSegmentBounds.safeEndMs(
                                            audioTimeline.sampleToMs(r.startSample),
                                            audioTimeline.sampleToMs(r.endSample),
                                            minDurationMs = 1L
                                        ),
                                        sourceLang = r.sourceLang.code,
                                        targetLang = r.targetLang.code,
                                        asrEngine = r.asrEngine.name,
                                        reason = PendingAudioReasons.FRAME_QUEUE_DROP
                                    )
                                }
                            }
                        }
                    }
                    expectedNextSample = maxOf(expectedNextSample, frame.endSample)
                    val totalArchNow = frame.endSample
                    sessionAudioSamplesWritten = totalArchNow
                    val currentSessionMs = audioTimeline.sampleToMs(totalArchNow)

                    if (frame.inputMuted) {
                        // 统一采样时间基（修复静音期跳过 archiveRingBuffer 导致的累计提前漂移）：
                        // 写入等长静音保持时间基一致；仅在 resetStreaming 后重置 epoch，否则增量推进避免双重计数
                        xAsrChunkBuf.clear()
                        val silence = FloatArray(samples.size)
                        replayRingBuffer.write(silence)
                        archiveRingBuffer.write(silence)
                        if (wasSpeaking) {
                            activeSpeechChunks.clear()
                            previewJob?.cancel()
                            wasSpeaking = false
                            speechStartSessionMs = -1L
                            speechStartArchiveSample = -1L
                            vadMutex.withLock {
                                deps.vadEngine.resetStreaming()
                            }
                            vadEpochArchiveSample.set(archiveRingBuffer.totalSamplesWritten())
                            _uiState.update { it.copy(liveDraft = null) }
                            requestXAsrReset()
                            observedXAsrResetSeq = xAsrResetSeq.get()
                        } else {
                            vadEpochArchiveSample.addAndGet(samples.size.toLong())
                        }
                        continue
                    }

                    // 正常未静音帧：写入 15s 慢放 RingBuffer 与 60s 扩窗缓存（编码已解耦到 encodeLoopJob）
                    replayRingBuffer.write(samples)
                    archiveRingBuffer.write(samples)

                    // 阶段 2 L3 温控纯录保底：保持 M4A 持续录盘，跳过实时 VAD/ASR/预览并记录待处理音频区间
                    if (pauseLiveAsr) {
                        val stL3 = _uiState.value
                        if (ThermalPureRecordGuard.shouldRecordPureAudio(
                                tier = ThermalTier.L3_SEVERE,
                                isSessionRunning = stL3.isSessionRunning,
                                isPaused = stL3.isPaused,
                                needsAudioSourceSelection = stL3.needsAudioSourceSelection
                            )
                        ) {
                            openThermalL3RangeIfNeeded(
                                startSample = (totalArchNow - samples.size).coerceAtLeast(0L),
                                sourceLang = stL3.sourceLang,
                                targetLang = stL3.targetLang,
                                asrEngine = stL3.activeAsrKind
                            )
                        }
                        if (wasSpeaking) {
                            activeSpeechChunks.clear()
                            xAsrChunkBuf.clear()
                            previewJob?.cancel()
                            wasSpeaking = false
                            speechStartSessionMs = -1L
                            speechStartArchiveSample = -1L
                            vadMutex.withLock {
                                deps.vadEngine.resetStreaming()
                            }
                            vadEpochArchiveSample.set(archiveRingBuffer.totalSamplesWritten())
                            _uiState.update { it.copy(liveDraft = null) }
                            requestXAsrReset()
                            observedXAsrResetSeq = xAsrResetSeq.get()
                        } else {
                            vadEpochArchiveSample.addAndGet(samples.size.toLong())
                        }
                        continue
                    }

                    val vadRes = vadMutex.withLock {
                        deps.vadEngine.acceptStreamingChunk(samples, 16_000)
                    }

                    if (vadRes.completedSegments.isNotEmpty()) {
                        enqueueCommittedSegments(
                            segments = vadRes.completedSegments,
                            endArchSample = archiveRingBuffer.totalSamplesWritten(),
                            epochSample = vadEpochArchiveSample.get()
                        )
                    }

                    val curAsrKind = _uiState.value.activeAsrKind
                    val previewEnabled = allowLivePreview && !_uiState.value.isPaused &&
                        !isStoppingSession.get() && frame.startSample >= previewFloor.get()
                    if (vadRes.isSpeechActive) {
                        if (!wasSpeaking) speechOnsetMs = currentSessionMs
                        if (!wasSpeaking || (previewEnabled && _uiState.value.liveDraft == null)) {
                            activeSpeechChunks.clear()
                            xAsrChunkBuf.clear()
                            wasSpeaking = true
                            previewJob?.cancel()
                            speechStartSessionMs = currentSessionMs
                            speechStartArchiveSample = (archiveRingBuffer.totalSamplesWritten() - samples.size).coerceAtLeast(0L)
                            lastPreviewLaunchMs = System.currentTimeMillis()
                            lastTempMtLaunchMs = System.currentTimeMillis()
                            _uiState.update {
                                if (previewEnabled && !it.isPaused && it.liveDraft == null && frame.startSample >= previewFloor.get()) {
                                    it.copy(liveDraft = LiveDraftState(speechStartSessionMs, "...", "", false))
                                } else it
                            }
                        }
                        activeSpeechChunks.add(samples)

                        if (previewEnabled &&
                            curAsrKind == ActiveAsrKind.XASR_ZH_EN &&
                            engineReadiness.isAsrReadyFor(ActiveAsrKind.XASR_ZH_EN)
                        ) {
                            for (s in samples) xAsrChunkBuf.add(s)
                            if (xAsrChunkBuf.size >= 2560) {
                                val slice = xAsrChunkBuf.toFloatArray()
                                xAsrChunkBuf.clear()
                                xLiveCh.trySend(speechStartSessionMs to slice)
                            }
                        }

                        val now = System.currentTimeMillis()
                        val speechElapsedMs = currentSessionMs - speechStartSessionMs
                        // 会议模式 10 秒长独白强制软切，防止持续发言无限积压拖垮端侧延迟
                        if (_uiState.value.isMeetingUpgraded && currentSessionMs - speechOnsetMs >= 10_000L) {
                            val endArch = archiveRingBuffer.totalSamplesWritten()
                            val epochNow = vadEpochArchiveSample.get()
                            val flushed = vadMutex.withLock {
                                deps.vadEngine.flushStreaming(16_000)
                            }
                            if (flushed.isNotEmpty()) {
                                enqueueCommittedSegments(flushed, endArch, epochNow)
                                vadMutex.withLock {
                                    deps.vadEngine.resetStreaming()
                                }
                                vadEpochArchiveSample.set(archiveRingBuffer.totalSamplesWritten())
                            }
                        } else if (previewEnabled &&
                            curAsrKind != ActiveAsrKind.XASR_ZH_EN &&
                            now - lastPreviewLaunchMs >= 1_500L &&
                            engineReadiness.isAsrReadyFor(curAsrKind)
                        ) {
                            // SPEC 4.1：每 ~1.5 秒触发一次 conflated 灰色实时预览；日常 >4.0s 附带临时灰字译文
                            val shouldTempMt = !_uiState.value.isMeetingUpgraded &&
                                speechElapsedMs >= 4_000L &&
                                (now - lastTempMtLaunchMs >= 4_000L) &&
                                engineReadiness.isMtReadyFor(_uiState.value.targetLang) &&
                                !pauseLiveMt
                            if (shouldTempMt || (activeTempMtPreviewJob?.isActive != true && _uiState.value.liveDraft?.isTranslating != true)) {
                                lastPreviewLaunchMs = now
                                if (shouldTempMt) lastTempMtLaunchMs = now
                                val previewStart = maxOf(lastCommittedEndArchiveSample, speechStartArchiveSample - 5_120L, previewFloor.get())
                                val snapshot = archiveRingBuffer.readRangeByAbsoluteSamples(
                                    previewStart,
                                    archiveRingBuffer.totalSamplesWritten()
                                ) ?: if (speechStartArchiveSample >= previewFloor.get()) concatChunks(activeSpeechChunks) else continue
                                launchConflatedPreview(speechStartSessionMs, snapshot, shouldTempMt)
                            }
                        }
                    } else if (wasSpeaking && vadRes.completedSegments.isEmpty()) {
                        // VAD 等待尾停顿中
                        activeSpeechChunks.add(samples)
                        if (previewEnabled &&
                            curAsrKind == ActiveAsrKind.XASR_ZH_EN &&
                            engineReadiness.isAsrReadyFor(ActiveAsrKind.XASR_ZH_EN)
                        ) {
                            for (s in samples) xAsrChunkBuf.add(s)
                            if (xAsrChunkBuf.size >= 2560) {
                                val slice = xAsrChunkBuf.toFloatArray()
                                xAsrChunkBuf.clear()
                                xLiveCh.trySend(speechStartSessionMs to slice)
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    val stSnap = _uiState.value
                    val slices = resolveVadErrorSlices(
                        frameStartSample = frame.startSample,
                        frameEndSample = frame.endSample,
                        languageTimeline = languageTimeline,
                        fallbackSource = stSnap.sourceLang,
                        fallbackTarget = stSnap.targetLang,
                        fallbackAsr = stSnap.activeAsrKind
                    )
                    activeSession?.id?.let { sid ->
                        for (r in slices) {
                            val startMs = audioTimeline.sampleToMs(r.startSample)
                            val endMs = AudioSegmentBounds.safeEndMs(
                                startMs,
                                audioTimeline.sampleToMs(r.endSample),
                                minDurationMs = 1L
                            )
                            persistPendingAudioRange(
                                sessionId = sid,
                                seqIndex = currentUtteranceSeq.incrementAndGet(),
                                startSample = r.startSample,
                                endSample = r.endSample,
                                startMs = startMs,
                                endMs = endMs,
                                sourceLang = r.sourceLang.code,
                                targetLang = r.targetLang.code,
                                asrEngine = r.asrEngine.name,
                                reason = PendingAudioReasons.VAD_ERROR
                            )
                        }
                    }
                    _uiState.update { it.copy(errorMessage = "VAD 帧处理异常: ${t.message}") }
                }
            }
        }
    }

    private fun launchConflatedPreview(startMs: Long, snapshot: FloatArray, triggerTempMt: Boolean) {
        if (snapshot.size < 4_000) return
        val stAtLaunch = _uiState.value
        if (stAtLaunch.isPaused || !allowLivePreview) return
        if (!triggerTempMt && (activeTempMtPreviewJob?.isActive == true || stAtLaunch.liveDraft?.isTranslating == true)) return
        val srcLang = stAtLaunch.sourceLang
        val dstLang = stAtLaunch.targetLang
        val asrKind = stAtLaunch.activeAsrKind
        val previewEpoch = engineReadiness.currentEpochForReadyAsr(asrKind) ?: return
        previewJob?.cancel()
        val job = scope.launch {
            var stream: LiveTranslationText? = null
            try {
                if (_uiState.value.isPaused || !allowLivePreview ||
                    !engineReadiness.isEpochCurrent(previewEpoch) || !engineReadiness.isAsrReadyFor(asrKind)
                ) {
                    return@launch
                }
                val settings = deps.preferences.current()
                val stSnap = _uiState.value
                val asrInput = if (stSnap.outdoorNoiseReduction && gtcrnReady.get()) {
                    deps.gtcrnEngine.denoise(snapshot, 16_000)
                } else snapshot
                val res = liveAsrDecodeMutex.withLock {
                    if (!engineReadiness.isEpochCurrent(previewEpoch) || !engineReadiness.isAsrReadyFor(asrKind)) {
                        return@withLock null
                    }
                    decodeWithActiveAsr(asrKind, srcLang, asrInput, settings.asrThreads)
                } ?: return@launch
                if (!isActive || _uiState.value.isPaused || !allowLivePreview ||
                    !engineReadiness.isEpochCurrent(previewEpoch) || res.text.isBlank()
                ) return@launch
                val corrText = if (srcLang == SpokenLanguage.DA) {
                    GlossaryFuzzyCorrector.correct(res.text, activeGlossaryEntries).correctedText
                } else {
                    res.text
                }
                val route = TrilingualLanguageRouter.resolveTranslationDecision(corrText, srcLang, dstLang)
                val doTempMt = triggerTempMt &&
                    !route.shouldSkipSameLang &&
                    engineReadiness.isMtReadyFor(dstLang)
                val output = if (doTempMt) LiveTranslationText() else null
                stream = output
                _uiState.update { st ->
                    if (!isActive || st.isPaused || !allowLivePreview ||
                        !engineReadiness.isEpochCurrent(previewEpoch) ||
                        st.sessionId != stAtLaunch.sessionId || st.liveDraft?.startMs != startMs ||
                        st.sourceLang != srcLang ||
                        st.targetLang != dstLang ||
                        st.activeAsrKind != asrKind
                    ) st
                    else st.copy(
                        liveDraft = st.liveDraft.copy(
                            startMs = startMs,
                            danishPreview = corrText,
                            fixedPreview = "",
                            provisionalSuffix = corrText,
                            chinesePreview = if (doTempMt || route.shouldSkipSameLang || st.liveDraft.danishPreview != corrText) "" else st.liveDraft.chinesePreview,
                            partialText = output?.text,
                            isTranslating = doTempMt
                        )
                    )
                }
                if (output != null && _uiState.value.liveDraft?.partialText === output.text &&
                    isActive && !_uiState.value.isPaused && allowLivePreview &&
                    engineReadiness.isEpochCurrent(previewEpoch) && engineReadiness.isMtReadyFor(dstLang)
                ) {
                    val g = if (route.effectiveTarget == SpokenLanguage.ZH) {
                        activeMtGlossary
                    } else emptyList()
                    val mtRes = deps.mtEngine.translate(
                        sourceText = corrText,
                        targetLang = route.effectiveTarget.mtTargetName,
                        sourceLang = srcLang,
                        glossary = g,
                        usePrefixCache = true,
                        cacheSessionId = stAtLaunch.sessionId,
                        reuseLiveInput = true,
                        maxTokens = 160,
                        priorityHigh = false,
                        onTokenStream = output
                    )
                    if (isActive && engineReadiness.isEpochCurrent(previewEpoch)) {
                        _uiState.update { st ->
                            if (!isActive || st.isPaused || !allowLivePreview ||
                                st.sessionId != stAtLaunch.sessionId ||
                                st.liveDraft?.startMs != startMs ||
                                st.liveDraft.danishPreview != corrText ||
                                st.liveDraft.partialText !== output.text ||
                                !engineReadiness.isEpochCurrent(previewEpoch) ||
                                st.sourceLang != srcLang ||
                                st.targetLang != dstLang ||
                                st.activeAsrKind != asrKind
                            ) st
                            else st.copy(
                                liveDraft = st.liveDraft.copy(
                                    chinesePreview = mtRes.translatedText,
                                    partialText = null,
                                    isTranslating = false
                                )
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // 实时预览失败不影响主定稿与录音
            } finally {
                stream?.let { owner ->
                    _uiState.update { st ->
                        if (st.liveDraft?.partialText !== owner.text) st
                        else st.copy(liveDraft = st.liveDraft.copy(partialText = null, isTranslating = false))
                    }
                }
            }
        }
        previewJob = job
        if (triggerTempMt) activeTempMtPreviewJob = job
    }

    private fun startCommitPipelineLoop(commitCh: Channel<CommittedAudioSegment>) {
        commitLoopJob?.cancel()
        commitLoopJob = scope.launch {
            val spkDir = deps.registry.resolveSlotDir(ModelSlot.SPEAKER)
            for (seg in commitCh) {
                if (!isActive) break
                val session = activeSession ?: run {
                    break
                }
                // D04：严格读取逐段冻结的语言与引擎归属，而非实时 UI 状态
                val srcLang = seg.sourceLang
                val dstLang = seg.targetLang
                val asrKind = seg.asrEngine
                var handled = false
                var pendingText: PendingTranslationText? = null
                var savedUtterance: UtteranceEntity? = null
                var pinnedErrorForUtt: String? = null
                suspend fun handleUncommittedFailure(reasonTag: String): PreUpsertFailureResult =
                    withContext(NonCancellable) {
                        persistUncommittedSegmentFailure(
                            sessionId = session.id,
                            seqIndex = seg.seqIndex,
                            reasonTag = reasonTag,
                            reconciler = segmentReconciler,
                            persistRange = { r ->
                                persistPendingAudioRange(
                                    sessionId = session.id,
                                    seqIndex = seg.seqIndex,
                                    startSample = seg.archiveStartSample,
                                    endSample = seg.archiveEndSample,
                                    startMs = seg.startMs,
                                    endMs = seg.endMs,
                                    sourceLang = srcLang.code,
                                    targetLang = dstLang.code,
                                    asrEngine = asrKind.name,
                                    reason = r,
                                    countFailure = false
                                )
                            },
                            onPersistFailure = {
                                pendingRangePersistFailures.incrementAndGet()
                                runCatching {
                                    deps.repository.updateRecoveryState(session.id, RecoveryStates.PENDING_RECOVERY)
                                }
                            }
                        )
                    }
                try {
                    if (pauseLiveAsr) {
                        val pr = persistPendingAudioRange(
                            sessionId = session.id,
                            seqIndex = seg.seqIndex,
                            startSample = seg.archiveStartSample,
                            endSample = seg.archiveEndSample,
                            startMs = seg.startMs,
                            endMs = seg.endMs,
                            sourceLang = srcLang.code,
                            targetLang = dstLang.code,
                            asrEngine = asrKind.name,
                            reason = PendingAudioReasons.THERMAL_L3
                        )
                        if (pr.isPersisted) {
                            segmentReconciler.markPendingAudio(session.id, seg.seqIndex, PendingAudioReasons.THERMAL_L3)
                        } else {
                            segmentReconciler.markBlankOrFailed(session.id, seg.seqIndex, "PERSIST_FAILED:${pr.rangeId}")
                        }
                        handled = true
                        continue
                    }
                    // 积压切语保护：若当前激活 ASR 引擎与该片段冻结引擎不一致，转入待补识别队列避免错配或重载抖动
                    if (asrKind != _uiState.value.activeAsrKind) {
                        val pr = persistPendingAudioRange(
                            sessionId = session.id,
                            seqIndex = seg.seqIndex,
                            startSample = seg.archiveStartSample,
                            endSample = seg.archiveEndSample,
                            startMs = seg.startMs,
                            endMs = seg.endMs,
                            sourceLang = srcLang.code,
                            targetLang = dstLang.code,
                            asrEngine = asrKind.name,
                            reason = PendingAudioReasons.ENGINE_SWITCH_DEFERRED
                        )
                        if (pr.isPersisted) {
                            segmentReconciler.markPendingAudio(session.id, seg.seqIndex, PendingAudioReasons.ENGINE_SWITCH_DEFERRED)
                        } else {
                            segmentReconciler.markBlankOrFailed(session.id, seg.seqIndex, "PERSIST_FAILED:${pr.rangeId}")
                        }
                        handled = true
                        continue
                    }
                    // 有界等待 ASR 就绪（若旧补识别原生调用未退出则缩短至 1.5s，优先持久化待处理保录音）
                    val asrWaitMs = if (catchUpScheduler.hasDetachedBusy()) 1_500L else 15_000L
                    val asrWaitOk = withTimeoutOrNull(asrWaitMs) {
                        while (!engineReadiness.isAsrReadyFor(asrKind) &&
                            asrKind == _uiState.value.activeAsrKind &&
                            isActive
                        ) {
                            delay(50)
                        }
                        engineReadiness.isAsrReadyFor(asrKind) && asrKind == _uiState.value.activeAsrKind
                    } ?: false
                    if (!isActive) {
                        if (!handled) {
                            withContext(NonCancellable) {
                                val pr = persistPendingAudioRange(
                                    sessionId = session.id,
                                    seqIndex = seg.seqIndex,
                                    startSample = seg.archiveStartSample,
                                    endSample = seg.archiveEndSample,
                                    startMs = seg.startMs,
                                    endMs = seg.endMs,
                                    sourceLang = srcLang.code,
                                    targetLang = dstLang.code,
                                    asrEngine = asrKind.name,
                                    reason = PendingAudioReasons.STOP_BACKLOG
                                )
                                if (pr.isPersisted) {
                                    segmentReconciler.markPendingAudio(session.id, seg.seqIndex, PendingAudioReasons.STOP_BACKLOG)
                                } else {
                                    segmentReconciler.markBlankOrFailed(session.id, seg.seqIndex, "PERSIST_FAILED:${pr.rangeId}")
                                }
                            }
                        }
                        break
                    }
                    if (asrKind != _uiState.value.activeAsrKind) {
                        val pr = persistPendingAudioRange(
                            sessionId = session.id,
                            seqIndex = seg.seqIndex,
                            startSample = seg.archiveStartSample,
                            endSample = seg.archiveEndSample,
                            startMs = seg.startMs,
                            endMs = seg.endMs,
                            sourceLang = srcLang.code,
                            targetLang = dstLang.code,
                            asrEngine = asrKind.name,
                            reason = PendingAudioReasons.ENGINE_SWITCH_DEFERRED
                        )
                        if (pr.isPersisted) {
                            segmentReconciler.markPendingAudio(session.id, seg.seqIndex, PendingAudioReasons.ENGINE_SWITCH_DEFERRED)
                        } else {
                            segmentReconciler.markBlankOrFailed(session.id, seg.seqIndex, "PERSIST_FAILED:${pr.rangeId}")
                        }
                        handled = true
                        continue
                    }
                    if (!asrWaitOk) {
                        val pr = persistPendingAudioRange(
                            sessionId = session.id,
                            seqIndex = seg.seqIndex,
                            startSample = seg.archiveStartSample,
                            endSample = seg.archiveEndSample,
                            startMs = seg.startMs,
                            endMs = seg.endMs,
                            sourceLang = srcLang.code,
                            targetLang = dstLang.code,
                            asrEngine = asrKind.name,
                            reason = PendingAudioReasons.ENGINE_NOT_READY
                        )
                        if (pr.isPersisted) {
                            segmentReconciler.markPendingAudio(session.id, seg.seqIndex, PendingAudioReasons.ENGINE_NOT_READY)
                        } else {
                            segmentReconciler.markBlankOrFailed(session.id, seg.seqIndex, "PERSIST_FAILED:${pr.rangeId}")
                        }
                        handled = true
                        continue
                    }

                    val settings = deps.preferences.current()
                    val stSnapshot = _uiState.value
                    val audioForAsr = if (stSnapshot.outdoorNoiseReduction && gtcrnReady.get()) {
                        deps.gtcrnEngine.denoise(seg.samples, 16_000)
                    } else seg.samples

                    val decodeRes = liveAsrDecodeMutex.withLock {
                        if (asrKind != _uiState.value.activeAsrKind || !engineReadiness.isAsrReadyFor(asrKind)) {
                            null
                        } else {
                            decodeWithActiveAsr(asrKind, srcLang, audioForAsr, settings.asrThreads)
                        }
                    }
                    if (decodeRes == null) {
                        val pr = persistPendingAudioRange(
                            sessionId = session.id,
                            seqIndex = seg.seqIndex,
                            startSample = seg.archiveStartSample,
                            endSample = seg.archiveEndSample,
                            startMs = seg.startMs,
                            endMs = seg.endMs,
                            sourceLang = srcLang.code,
                            targetLang = dstLang.code,
                            asrEngine = asrKind.name,
                            reason = PendingAudioReasons.ENGINE_SWITCH_DEFERRED
                        )
                        if (pr.isPersisted) {
                            segmentReconciler.markPendingAudio(session.id, seg.seqIndex, PendingAudioReasons.ENGINE_SWITCH_DEFERRED)
                        } else {
                            segmentReconciler.markBlankOrFailed(session.id, seg.seqIndex, "PERSIST_FAILED:${pr.rangeId}")
                        }
                        handled = true
                        continue
                    }
                    if (decodeRes.text.isBlank()) {
                        segmentReconciler.markBlankOrFailed(session.id, seg.seqIndex, "BLANK_ASR")
                        handled = true
                        continue
                    }

                    val corrText = if (srcLang == SpokenLanguage.DA) {
                        GlossaryFuzzyCorrector.correct(decodeRes.text, activeGlossaryEntries).correctedText
                    } else {
                        decodeRes.text
                    }
                    val entities = if (srcLang == SpokenLanguage.DA) {
                        DanishEntityEngine.extractEntities(
                            corrText,
                            dkkToCnyRate = settings.dkkToCnyRate,
                            includeCnyApprox = true
                        )
                    } else {
                        emptyList()
                    }

                    var clusterId = "A"
                    var embBlob: ByteArray? = null
                    var matchedSelfVoice = false
                    val activeSrcSnapshot = currentAudioSource
                    val selfVec = selfVoiceVector
                    val needCampp = stSnapshot.isMeetingUpgraded ||
                        (activeSrcSnapshot == AudioSources.CALL_SPEAKER && selfVec != null)
                    if (allowVoiceprint && needCampp && camppReady.get()) {
                        // P13: 绕过 GTCRN 降噪直喂原始未降噪语音，并经 20ms 帧能量剥离首尾静音且过滤 <1.25s 短句
                        val trimmed = VoiceprintAudioTrimmer.trimLeadingTrailingSilence(
                            samples = seg.samples,
                            sampleRate = 16_000
                        )
                        val spkRes = if (trimmed.eligibleForVoiceprint) {
                            runCatching {
                                deps.camppEngine.extractEmbedding(spkDir, trimmed.samples, 16_000, numThreads = 2)
                            }.getOrNull()
                        } else {
                            null
                        }
                        val vec = spkRes?.embedding
                        val normVec = vec?.let { SpeakerClusteringEngine.l2Normalize(it) }
                        if (activeSrcSnapshot == AudioSources.CALL_SPEAKER && selfVec != null && normVec != null) {
                            val selfSim = SpeakerClusteringEngine.dotNormalized(normVec, selfVec)
                            if (selfSim >= 0.56f) {
                                matchedSelfVoice = true
                                clusterId = "SELF"
                                embBlob = SpeakerClusteringEngine.floatArrayToBytes(vec)
                                if ("SELF" !in _uiState.value.speakers) {
                                    deps.repository.upsertSpeaker(
                                        SpeakerEntity(
                                            sessionId = session.id,
                                            clusterId = "SELF",
                                            displayName = "我 (本人)",
                                            colorHex = "#64748B",
                                            isUserLocked = true,
                                            isSelfVoice = true
                                        )
                                    )
                                }
                            }
                        }
                        if (!matchedSelfVoice && stSnapshot.isMeetingUpgraded) {
                            val assign = onlineSpeakerTracker.assign(vec, durationMs = trimmed.netSpeechMs)
                            clusterId = assign.clusterId
                            embBlob = if (trimmed.eligibleForVoiceprint && vec != null) {
                                SpeakerClusteringEngine.floatArrayToBytes(vec)
                            } else {
                                null
                            }
                            if (assign.isNewCluster || clusterId !in _uiState.value.speakers) {
                                deps.repository.upsertSpeaker(
                                    SpeakerEntity(
                                        sessionId = session.id,
                                        clusterId = clusterId,
                                        displayName = SpeakerClusteringEngine.defaultDisplayName(clusterId),
                                        colorHex = SpeakerClusteringEngine.colorForClusterId(clusterId)
                                    )
                                )
                            }
                        }
                    }

                    val keywords = _uiState.value.alertKeywords
                    var matchedKeyword = KeywordAlertMatcher.findFirstMatch(corrText, "", keywords)
                    if (matchedKeyword != null) {
                        triggerKeywordHaptics(matchedKeyword)
                    }

                    val isLowConf = decodeRes.estimatedConfidence < LOW_CONFIDENCE_THRESHOLD
                    val uttId = "u_${session.id.take(6)}_${seg.seqIndex}_${UUID.randomUUID().toString().take(4)}"

                    val route = TrilingualLanguageRouter.resolveTranslationDecision(corrText, srcLang, dstLang)
                    val skipMtForSelfOrSameLang = matchedSelfVoice || route.shouldSkipSameLang
                    val pendingEntity = UtteranceEntity(
                        id = uttId,
                        sessionId = session.id,
                        seqIndex = seg.seqIndex,
                        startMs = seg.startMs,
                        endMs = seg.endMs,
                        speakerClusterId = clusterId,
                        danishRaw = decodeRes.text,
                        danishCorrected = corrText,
                        chineseTranslation = "",
                        translationState = if (skipMtForSelfOrSameLang) TranslationStates.SAME_LANG else TranslationStates.PENDING,
                        avgConfidence = decodeRes.estimatedConfidence,
                        isLowConfidence = isLowConf,
                        isKeywordAlerted = matchedKeyword != null,
                        embeddingBlob = embBlob,
                        sourceLang = srcLang.code,
                        targetLang = dstLang.code,
                        asrEngine = asrKind.name,
                        processingState = ProcessingStates.COMMITTED,
                        failureReason = null
                    )
                    // 逐句先落盘定稿源语言（Room WAL），成功后立即标记已提交再单独执行实体钉选，防止钉选失败触发重复入队
                    val saveRes = saveUtteranceThenPinEntities(
                        utterance = pendingEntity,
                        reconciler = segmentReconciler,
                        upsertUtterance = { deps.repository.upsertUtterance(it) },
                        replacePinnedEntities = {
                            deps.repository.replacePinnedEntitiesForUtterance(session.id, uttId, entities)
                        },
                        onCommitted = { saved ->
                            utteranceSampleMap[uttId] = seg.archiveStartSample to seg.archiveEndSample
                            savedUtterance = saved
                            handled = true
                        }
                    )
                    val pinnedError = saveRes.pinnedError
                    pinnedErrorForUtt = pinnedError
                    if (pinnedError != null) {
                        _uiState.update { it.copy(errorMessage = "实体钉选落盘失败: $pinnedError") }
                    }

                    if (skipMtForSelfOrSameLang) {
                        continue
                    }

                    if (pauseLiveMt) {
                        val pendingTotal = deps.repository.listPendingUtterances(session.id).size +
                            deps.repository.countPendingAudioRanges(session.id)
                        deps.repository.updatePendingCatchUpCount(session.id, pendingTotal)
                        _uiState.update {
                            it.copy(
                                isThermalMtPaused = true,
                                pendingCatchUpCount = pendingTotal,
                                engineReadyStatus = "高温保护中：暂停实时翻译（待补译 $pendingTotal 句），M4A 录音持续保底"
                            )
                        }
                        continue
                    }

                    val mtWaitOk = withTimeoutOrNull(15_000L) {
                        while (!engineReadiness.isMtReady() && !pauseLiveMt && isActive) {
                            delay(50)
                        }
                        engineReadiness.isMtReady()
                    } ?: false
                    if (!isActive) break
                    if (!mtWaitOk || pauseLiveMt) {
                        val pendingTotal = runCatching {
                            deps.repository.listPendingUtterances(session.id).size +
                                deps.repository.countPendingAudioRanges(session.id)
                        }.getOrNull()
                        if (pendingTotal != null) {
                            runCatching { deps.repository.updatePendingCatchUpCount(session.id, pendingTotal) }
                            _uiState.update { it.copy(pendingCatchUpCount = pendingTotal) }
                        }
                        continue
                    }

                    // 由 HyMt3Engine 按 seg.sourceLang 统一执行至多一次丹麦语 MT 预归一化
                    val mtGlossary = if (route.effectiveTarget == SpokenLanguage.ZH) {
                        activeMtGlossary
                    } else {
                        emptyList()
                    }
                    val output = LiveTranslationText()
                    val owner = PendingTranslationText(session.id, uttId, output.text)
                    pendingText = owner
                    _uiState.update { st ->
                        if (st.sessionId == session.id && st.isSessionRunning && !st.isPaused &&
                            st.sourceLang == srcLang && st.targetLang == dstLang
                        ) st.copy(pendingText = owner) else st
                    }
                    val mtRes = deps.mtEngine.translate(
                        sourceText = corrText,
                        targetLang = route.effectiveTarget.mtTargetName,
                        sourceLang = srcLang,
                        glossary = mtGlossary,
                        usePrefixCache = true,
                        cacheSessionId = session.id,
                        reuseLiveInput = true,
                        maxTokens = 280,
                        priorityHigh = false,
                        onTokenStream = output
                    )
                    val mtOutcome = resolveLiveTranslationOutcome(
                        rawTranslation = mtRes.translatedText,
                        pinnedError = pinnedError
                    )
                    if (!mtOutcome.isBlankFailure && matchedKeyword == null) {
                        matchedKeyword = KeywordAlertMatcher.findFirstMatch(
                            corrText,
                            mtOutcome.chineseTranslation,
                            keywords
                        )
                        if (matchedKeyword != null) {
                            triggerKeywordHaptics(matchedKeyword)
                        }
                    }
                    val finalEntity = pendingEntity.copy(
                        chineseTranslation = mtOutcome.chineseTranslation,
                        translationState = mtOutcome.translationState,
                        isKeywordAlerted = pendingEntity.isKeywordAlerted || matchedKeyword != null,
                        failureReason = mtOutcome.failureReason
                    )
                    deps.repository.upsertUtterance(finalEntity)
                    _uiState.update { st ->
                        if (st.pendingText !== owner || st.sessionId != session.id) st
                        else st.copy(utterances = st.utterances.map { row ->
                            if (row.entity.id == pendingEntity.id && row.entity.translationState == TranslationStates.PENDING) {
                                row.copy(entity = row.entity.copy(
                                    chineseTranslation = finalEntity.chineseTranslation,
                                    translationState = finalEntity.translationState,
                                    failureReason = finalEntity.failureReason
                                ))
                            } else row
                        }, pendingText = null)
                    }
                    if (mtOutcome.isBlankFailure) {
                        _uiState.update { it.copy(errorMessage = "实时翻译结果为空，已标记失败（可点击重试）") }
                    }
                } catch (ce: CancellationException) {
                    if (!handled) {
                        handleUncommittedFailure(PendingAudioReasons.STOP_BACKLOG)
                    }
                    throw ce
                } catch (err: Throwable) {
                    val reason = err.message ?: err::class.java.simpleName
                    val existingSaved = savedUtterance
                    if (existingSaved != null) {
                        val combinedReason = combineFailureReasons(
                            pinnedErrorForUtt?.let { "$FAILURE_PREFIX_PINNED_ENTITIES$it" },
                            reason
                        )
                        runCatching {
                            deps.repository.upsertUtterance(
                                existingSaved.copy(
                                    translationState = TranslationStates.FAILED,
                                    failureReason = combinedReason
                                )
                            )
                        }
                        _uiState.update { it.copy(errorMessage = "听译处理异常（已标记失败，可点击重试）: $reason") }
                    } else if (!handled) {
                        val failRes = handleUncommittedFailure("COMMIT_ERROR")
                        if (failRes.persisted) {
                            handled = true
                            _uiState.update { it.copy(errorMessage = "听译处理异常（已入队待补识别）: $reason") }
                        } else {
                            _uiState.update {
                                it.copy(errorMessage = "听译处理异常且待处理区间落盘失败（已保留分段待恢复）: $reason / ${failRes.errorDetail}")
                            }
                        }
                    } else {
                        _uiState.update { it.copy(errorMessage = "听译处理异常: $reason") }
                    }
                } finally {
                    pendingText?.let { owner ->
                        _uiState.update { if (it.pendingText === owner) it.copy(pendingText = null) else it }
                    }
                }
            }
        }
    }

    private suspend fun decodeWithActiveAsr(
        asrKind: ActiveAsrKind,
        sourceLang: SpokenLanguage,
        samples: FloatArray,
        threads: Int
    ): com.dkapp.asr.AsrDecodeResult {
        return when (asrKind) {
            ActiveAsrKind.PIANISSIMO_DA -> {
                val asrDir = deps.registry.resolveSlotDir(ModelSlot.ASR)
                deps.asrEngine.decode(asrDir, samples, 16_000, threads)
            }
            ActiveAsrKind.PARAKEET_110M_DA_FP32 -> {
                val da110mDir = deps.registry.resolveSlotDir(ModelSlot.ASR_PARAKEET_110M_FP32)
                deps.parakeet110mEngine.decode(da110mDir, samples, 16_000, threads)
            }
            ActiveAsrKind.XASR_ZH_EN -> {
                val xDir = deps.registry.resolveSlotDir(ModelSlot.ASR_XASR)
                deps.xAsrEngine.load(xDir, threads)
                deps.xAsrEngine.decodeUtterance(samples, 16_000)
            }
            ActiveAsrKind.SENSEVOICE_ZH_EN -> {
                val svDir = deps.registry.resolveSlotDir(ModelSlot.ASR_SENSEVOICE)
                deps.senseVoiceEngine.decode(svDir, samples, senseVoiceLangFor(sourceLang), 16_000, threads)
            }
        }
    }

    private fun senseVoiceLangFor(source: SpokenLanguage): String = when (source) {
        SpokenLanguage.ZH -> "zh"
        SpokenLanguage.EN -> "en"
        else -> "auto"
    }

    private fun ensureCamppLoadedAsync() {
        if (camppReady.get()) {
            _uiState.update { it.copy(isCamppLoaded = true) }
            return
        }
        scope.launch {
            if (!deps.engineArbiter.isHeldBy(activeEngineLease)) return@launch
            runCatching {
                val spkDir = deps.registry.resolveSlotDir(ModelSlot.SPEAKER)
                deps.camppEngine.load(spkDir, numThreads = 2)
                camppReady.set(true)
                _uiState.update {
                    it.copy(
                        isCamppLoaded = true,
                        engineReadyStatus = if (engineReadiness.isReadyFor(it.sourceLang, it.targetLang, it.activeAsrKind)) {
                            "会议模式四引擎就绪 (ASR + Hy-MT3 + CAM++ + Silero)"
                        } else {
                            it.engineReadyStatus
                        }
                    )
                }
            }
        }
    }

    private fun startModelWarmupAsync(settings: AppSettings, loadCampp: Boolean = false) {
        val stAtStart = _uiState.value
        val ticket = engineReadiness.beginSwitch(
            source = stAtStart.sourceLang,
            target = stAtStart.targetLang,
            desiredAsr = stAtStart.activeAsrKind,
            preserveLoadedAsrIfMatching = false
        )
        warmupJob?.cancel()
        warmupJob = scope.launch {
            engineLifecycleMutex.withLock {
                applyTrilingualEngineStateLocked(
                    settings = settings,
                    source = stAtStart.sourceLang,
                    target = stAtStart.targetLang,
                    asrKind = stAtStart.activeAsrKind,
                    loadCampp = loadCampp || _uiState.value.isMeetingUpgraded,
                    forceReloadAsr = true,
                    expectedEpoch = ticket.epoch
                )
            }
        }
    }

    private suspend fun applyTrilingualEngineStateLocked(
        settings: AppSettings,
        source: SpokenLanguage,
        target: SpokenLanguage,
        asrKind: ActiveAsrKind,
        loadCampp: Boolean,
        forceReloadAsr: Boolean,
        expectedEpoch: Long = engineReadiness.currentEpoch()
    ) {
        runCatching {
            if (!engineReadiness.isEpochCurrent(expectedEpoch)) return@runCatching
            val badge = TrilingualLanguageRouter.pairBadge(source, target)
            val needReloadAsr = forceReloadAsr || !engineReadiness.isAsrReadyFor(asrKind)
            if (needReloadAsr) {
                engineReadiness.clearAsrReady()
                catchUpScheduler.cancelAndAwait(timeoutMs = 150L)
            }
            if (catchUpScheduler.hasDetachedBusy()) {
                engineReadiness.clearMtReady()
                _uiState.update {
                    it.copy(
                        isWarmingModels = true,
                        engineReadyStatus = "已开始录音 · 等待旧补识别安全退出后恢复实时识别..."
                    )
                }
                // S03：旧任务仍在原生推理中，严禁无保护 release/load/warmup 共享 ASR/MT 引擎
                catchUpScheduler.awaitAllDetached()
            }
            if (!engineReadiness.isEpochCurrent(expectedEpoch)) return@runCatching
            if (activeEngineLease == null) {
                val res = pendingLiveReservation
                if (res != null) {
                    catchUpScheduler.awaitAllDetached()
                    val claimed = deps.engineArbiter.claimReservedLive(res)
                    if (claimed != null) {
                        activeEngineLease = claimed
                        pendingLiveReservation = null
                    }
                }
            }
            if (!engineReadiness.isEpochCurrent(expectedEpoch)) return@runCatching
            if (!deps.engineArbiter.isHeldBy(activeEngineLease)) {
                if (engineReadiness.isEpochCurrent(expectedEpoch)) {
                    _uiState.update { it.copy(isWarmingModels = false) }
                }
                return@runCatching
            }
            if (needReloadAsr) {
                _uiState.update {
                    it.copy(
                        isWarmingModels = true,
                        engineReadyStatus = "正在按需切换 $badge 识别引擎..."
                    )
                }
                // 严格互斥：先卸载非当前使用的 2 个 ASR 引擎，避免双 ASR 常驻吃内存；持 liveAsrDecodeMutex 防止并发释放正在解码的引擎
                val loadedForCurrent = liveAsrDecodeMutex.withLock {
                    if (!engineReadiness.isEpochCurrent(expectedEpoch)) return@withLock false
                    when (asrKind) {
                        ActiveAsrKind.PIANISSIMO_DA -> {
                            deps.parakeet110mEngine.release()
                            deps.xAsrEngine.release()
                            deps.senseVoiceEngine.release()
                            deps.mtEngine.trimNativeMemory()
                            val asrDir = deps.registry.resolveSlotDir(ModelSlot.ASR)
                            deps.asrEngine.load(asrDir, settings.asrThreads)
                        }
                        ActiveAsrKind.PARAKEET_110M_DA_FP32 -> {
                            deps.asrEngine.release()
                            deps.xAsrEngine.release()
                            deps.senseVoiceEngine.release()
                            deps.mtEngine.trimNativeMemory()
                            val da110mDir = deps.registry.resolveSlotDir(ModelSlot.ASR_PARAKEET_110M_FP32)
                            deps.parakeet110mEngine.load(da110mDir, settings.asrThreads)
                        }
                        ActiveAsrKind.XASR_ZH_EN -> {
                            deps.asrEngine.release()
                            deps.parakeet110mEngine.release()
                            deps.senseVoiceEngine.release()
                            deps.mtEngine.trimNativeMemory()
                            val xDir = deps.registry.resolveSlotDir(ModelSlot.ASR_XASR)
                            deps.xAsrEngine.load(xDir, settings.asrThreads)
                            deps.xAsrEngine.startStream()
                        }
                        ActiveAsrKind.SENSEVOICE_ZH_EN -> {
                            deps.asrEngine.release()
                            deps.parakeet110mEngine.release()
                            deps.xAsrEngine.release()
                            deps.mtEngine.trimNativeMemory()
                            val svDir = deps.registry.resolveSlotDir(ModelSlot.ASR_SENSEVOICE)
                            deps.senseVoiceEngine.load(svDir, senseVoiceLangFor(source), settings.asrThreads)
                        }
                    }
                    if (engineReadiness.markAsrReady(expectedEpoch, asrKind)) {
                        true
                    } else {
                        engineReadiness.recordLoadedAsrStale(asrKind)
                        false
                    }
                }
                if (!loadedForCurrent || !engineReadiness.isEpochCurrent(expectedEpoch)) return@runCatching
            }

            _uiState.update { it.copy(engineReadyStatus = "$badge ASR 就绪 · 正在载入 Hy-MT3 ${settings.preferredMtQuant}...") }
            val mtGlossaryForTarget = if (target == SpokenLanguage.ZH) activeMtGlossary else emptyList()
            ensureMtEngineLoaded(
                updateUiState = true,
                overrideTargetLang = target,
                overrideMtGlossary = mtGlossaryForTarget,
                expectedEpoch = expectedEpoch
            )
            if (!engineReadiness.markMtReady(expectedEpoch, target)) return@runCatching

            if (loadCampp && !camppReady.get()) {
                val spkDir = deps.registry.resolveSlotDir(ModelSlot.SPEAKER)
                runCatching {
                    deps.camppEngine.load(spkDir, numThreads = 2)
                    camppReady.set(true)
                }
            }

            if (settings.outdoorNoiseReduction && !gtcrnReady.get()) {
                deps.registry.resolveGtcrnModelFile()?.let { f ->
                    runCatching {
                        deps.gtcrnEngine.load(f, 1)
                        gtcrnReady.set(true)
                    }
                }
            }
            if (!engineReadiness.isEpochCurrent(expectedEpoch)) return@runCatching
            val loadedName = File(deps.mtEngine.currentModelPath() ?: "").name
            val asrTag = when (asrKind) {
                ActiveAsrKind.PIANISSIMO_DA -> "pianissimo-da"
                ActiveAsrKind.PARAKEET_110M_DA_FP32 -> "Parakeet-110M FP32"
                ActiveAsrKind.XASR_ZH_EN -> "X-ASR流式"
                ActiveAsrKind.SENSEVOICE_ZH_EN -> "SenseVoice"
            }
            _uiState.update {
                it.copy(
                    isWarmingModels = false,
                    isCamppLoaded = camppReady.get(),
                    engineReadyStatus = if (camppReady.get()) {
                        "$badge 会议就绪 ($asrTag · $loadedName · CAM++)"
                    } else {
                        "$badge 离线就绪 ($asrTag · $loadedName)"
                    }
                )
            }
            activeSession?.id?.let { sid ->
                if (!pauseLiveMt && currentThermalTier != ThermalTier.L3_SEVERE) {
                    val hasPend = runCatching {
                        deps.repository.countPendingAudioRanges(sid) +
                            deps.repository.listPendingUtterances(sid).size
                    }.getOrDefault(0) > 0
                    if (hasPend) {
                        catchUpScheduler.enqueue(sid, rescan = true)
                    }
                    catchUpScheduler.kickIfEligible()
                }
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            if (engineReadiness.isEpochCurrent(expectedEpoch)) {
                _uiState.update {
                    it.copy(
                        isWarmingModels = false,
                        engineReadyStatus = "模型切换/预热失败",
                        errorMessage = "模型加载失败: ${err.message}"
                    )
                }
            }
        }
    }

    private suspend fun ensureMtEngineLoaded(
        updateUiState: Boolean = true,
        overrideTargetLang: SpokenLanguage? = null,
        overrideMtGlossary: List<MtGlossaryPair>? = null,
        expectedEpoch: Long? = null
    ) {
        val settings = deps.preferences.current()
        val gguf = deps.registry.resolvePreferredGguf(settings.preferredMtQuant)
            ?: error("未找到 Hy-MT3-1.8B *.gguf 模型")
        val st = _uiState.value
        val effectiveTarget = overrideTargetLang ?: st.targetLang
        val activeGlossary = overrideMtGlossary ?: if (effectiveTarget == SpokenLanguage.ZH) {
            activeMtGlossary
        } else {
            emptyList()
        }
        val decision = SessionPowerThermalPolicy.evaluate(
            isScreenOff = isScreenOffState,
            thermalStatus = currentThermalStatus,
            configuredMtThreads = settings.mtThreads,
            profile = thermalProfile(),
            batteryTempTenthsC = currentBatteryTempTenthsC
        )
        val targetLangName = effectiveTarget.mtTargetName
        val effectiveSource = if (overrideTargetLang == null) st.sourceLang else null
        if (!deps.mtEngine.isLoaded() || deps.mtEngine.currentModelPath() != gguf.file.absolutePath) {
            deps.mtEngine.load(gguf.file, nCtx = 2048, nThreads = decision.effectiveMtThreads)
            deps.mtEngine.warmupPrefix(targetLangName, activeGlossary, sourceLang = effectiveSource)
            if (updateUiState && expectedEpoch != null &&
                engineReadiness.markMtReady(expectedEpoch, effectiveTarget)
            ) {
                _uiState.update { it.copy(activeQuantTag = gguf.quantizationTag) }
            }
        } else {
            deps.mtEngine.setThreads(decision.effectiveMtThreads)
            if (updateUiState && expectedEpoch != null) {
                engineReadiness.markMtReady(expectedEpoch, effectiveTarget)
            }
        }
    }

    private fun registerPowerAndThermalMonitors() {
        unregisterPowerAndThermalMonitors()
        isScreenOffState = !powerManager.isInteractive
        currentThermalStatus = runCatching { powerManager.currentThermalStatus }
            .getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        currentBatteryTempTenthsC = runCatching {
            val sticky = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                ?.takeIf { it != Int.MIN_VALUE }
        }.getOrNull()

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        isScreenOffState = true
                        applyPowerThermalPolicy()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        isScreenOffState = false
                        applyPowerThermalPolicy()
                    }
                    Intent.ACTION_BATTERY_CHANGED -> {
                        val temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                        if (temp != Int.MIN_VALUE && temp != currentBatteryTempTenthsC) {
                            currentBatteryTempTenthsC = temp
                            applyPowerThermalPolicy()
                        }
                    }
                }
            }
        }
        screenReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                currentThermalStatus = status
                applyPowerThermalPolicy()
            }
            thermalListener = listener
            runCatching { powerManager.addThermalStatusListener(listener) }
        }
        consecutiveZeroFrames.set(0)
        isMicSilencedBySystem = false
        val recCb = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                val cap = activeCapturer
                val sid = cap?.audioSessionId ?: -1
                val mine = configs.orEmpty().firstOrNull { cfg ->
                    (sid > 0 && cfg.clientAudioSessionId == sid) ||
                        (cap?.sourceType != AudioSources.PLAYBACK &&
                            cfg.clientAudioSource == MediaRecorder.AudioSource.VOICE_RECOGNITION)
                }
                isMicSilencedBySystem = (mine?.isClientSilenced == true)
                evaluateCaptureSilenceDiagnostics()
            }
        }
        recordingCallback = recCb
        runCatching { audioManager.registerAudioRecordingCallback(recCb, Handler(Looper.getMainLooper())) }
        applyPowerThermalPolicy()
    }

    private fun unregisterPowerAndThermalMonitors() {
        catchUpScheduler.requestCancel()
        thermalDebounceJob?.cancel()
        thermalDebounceJob = null
        recordingCallback?.let { cb ->
            runCatching { audioManager.unregisterAudioRecordingCallback(cb) }
        }
        recordingCallback = null
        consecutiveZeroFrames.set(0)
        isMicSilencedBySystem = false
        _uiState.update {
            if (it.captureBlockReason != CaptureBlockReason.NONE) {
                it.copy(captureBlockReason = CaptureBlockReason.NONE)
            } else it
        }
        screenReceiver?.let { r ->
            runCatching { appContext.unregisterReceiver(r) }
        }
        screenReceiver = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            thermalListener?.let { l ->
                runCatching { powerManager.removeThermalStatusListener(l) }
            }
        }
        thermalListener = null
    }

    private fun thermalProfile(): ThermalPolicyProfile {
        val p = deps.deviceProfile ?: return SessionPowerThermalPolicy.DEFAULT_PHONE_PROFILE
        return ThermalPolicyProfile(
            moderateLiveCap = p.thermalModerateLiveMtThreads,
            moderateIdleCap = p.thermalModerateIdleMtThreads
        )
    }

    private fun openThermalL3RangeIfNeeded(
        startSample: Long,
        @Suppress("UNUSED_PARAMETER") sourceLang: SpokenLanguage,
        @Suppress("UNUSED_PARAMETER") targetLang: SpokenLanguage,
        @Suppress("UNUSED_PARAMETER") asrEngine: ActiveAsrKind
    ) {
        l3RangeTracker.open(startSample)
    }

    private suspend fun persistClosedL3Range(
        closed: ThermalL3RangeTracker.ClosedL3Range,
        sessionId: String?
    ) {
        val sid = sessionId ?: return
        val stSnap = _uiState.value
        val slices = languageTimeline.sliceRanges(
            startSample = closed.startSample,
            endSample = closed.endSample,
            fallbackSource = stSnap.sourceLang,
            fallbackTarget = stSnap.targetLang,
            fallbackAsr = stSnap.activeAsrKind
        )
        for (r in slices) {
            val startMs = audioTimeline.sampleToMs(r.startSample)
            val endMs = AudioSegmentBounds.safeEndMs(
                startMs,
                audioTimeline.sampleToMs(r.endSample),
                minDurationMs = 1L
            )
            persistPendingAudioRange(
                sessionId = sid,
                seqIndex = currentUtteranceSeq.incrementAndGet(),
                startSample = r.startSample,
                endSample = r.endSample,
                startMs = startMs,
                endMs = endMs,
                sourceLang = r.sourceLang.code,
                targetLang = r.targetLang.code,
                asrEngine = r.asrEngine.name,
                reason = PendingAudioReasons.THERMAL_L3
            )
        }
    }

    private fun splitAndFlushThermalL3Range(boundarySample: Long, keepOpen: Boolean) {
        val closed = l3RangeTracker.splitAt(boundarySample, keepOpen = keepOpen) ?: return
        val sid = activeSession?.id ?: return
        val gen = sessionGenerationGuard.current()
        val snapSt = _uiState.value
        val slices = languageTimeline.sliceRanges(
            startSample = closed.startSample,
            endSample = closed.endSample,
            fallbackSource = snapSt.sourceLang,
            fallbackTarget = snapSt.targetLang,
            fallbackAsr = snapSt.activeAsrKind
        )
        val snapSeqs = slices.map { r ->
            val startMs = audioTimeline.sampleToMs(r.startSample)
            val endMs = AudioSegmentBounds.safeEndMs(
                startMs,
                audioTimeline.sampleToMs(r.endSample),
                minDurationMs = 1L
            )
            Triple(currentUtteranceSeq.incrementAndGet(), r, startMs to endMs)
        }
        val job = scope.launch(Dispatchers.IO) {
            for ((seq, r, msPair) in snapSeqs) {
                if (!sessionGenerationGuard.isCurrent(gen)) break
                persistPendingAudioRange(
                    sessionId = sid,
                    seqIndex = seq,
                    startSample = r.startSample,
                    endSample = r.endSample,
                    startMs = msPair.first,
                    endMs = msPair.second,
                    sourceLang = r.sourceLang.code,
                    targetLang = r.targetLang.code,
                    asrEngine = r.asrEngine.name,
                    reason = PendingAudioReasons.THERMAL_L3
                )
            }
        }
        pendingMetadataJobs.add(job)
        job.invokeOnCompletion { pendingMetadataJobs.remove(job) }
    }

    private suspend fun flushOpenThermalL3RangeSync(
        endSample: Long,
        sessionId: String? = activeSession?.id
    ) {
        val closed = l3RangeTracker.close(endSample) ?: return
        persistClosedL3Range(closed, sessionId)
    }

    private fun flushOpenThermalL3Range(endSample: Long) {
        splitAndFlushThermalL3Range(endSample, keepOpen = false)
    }

    private fun applyPowerThermalPolicy() {
        val now = System.currentTimeMillis()
        val settings = deps.preferences.current()
        val dec = thermalHysteresis.evaluate(
            isScreenOff = isScreenOffState,
            thermalStatus = currentThermalStatus,
            configuredMtThreads = settings.mtThreads,
            nowMs = now,
            profile = thermalProfile(),
            batteryTempTenthsC = currentBatteryTempTenthsC
        )
        val remMs = thermalHysteresis.pendingDowngradeRemainingMs(now)
        if (remMs != null && remMs > 0L) {
            if (thermalDebounceJob?.isActive != true) {
                thermalDebounceJob = scope.launch {
                    delay(remMs + 50L)
                    applyPowerThermalPolicy()
                }
            }
        } else {
            thermalDebounceJob?.cancel()
            thermalDebounceJob = null
        }

        val wasPausedMt = pauseLiveMt
        val wasPausedAsr = pauseLiveAsr
        currentThermalTier = dec.tier
        allowLivePreview = dec.allowLivePreview
        allowVoiceprint = dec.allowVoiceprint
        pauseLiveMt = dec.pauseLiveMt
        pauseLiveAsr = dec.pauseLiveAsr

        if (!dec.allowLivePreview) {
            previewJob?.cancel()
        }

        val stBefore = _uiState.value
        val pureRecordActive = ThermalPureRecordGuard.shouldRecordPureAudio(
            tier = dec.tier,
            isSessionRunning = stBefore.isSessionRunning,
            isPaused = stBefore.isPaused,
            needsAudioSourceSelection = stBefore.needsAudioSourceSelection
        )
        if (!wasPausedAsr && dec.pauseLiveAsr && pureRecordActive) {
            openThermalL3RangeIfNeeded(
                startSample = audioTimeline.totalSamplesWritten(),
                sourceLang = stBefore.sourceLang,
                targetLang = stBefore.targetLang,
                asrEngine = stBefore.activeAsrKind
            )
        } else if (wasPausedAsr && (!dec.pauseLiveAsr || !pureRecordActive)) {
            flushOpenThermalL3Range(audioTimeline.totalSamplesWritten())
        }

        _uiState.update { st ->
            val userPausedOrConsentLost = st.isPaused || st.needsAudioSourceSelection
            val statusMsg = when {
                userPausedOrConsentLost -> st.engineReadyStatus
                pureRecordActive -> "温控纯录保底中（暂停实时识别与翻译，M4A 持续录音）"
                dec.tier == ThermalTier.L2_LIGHT_MODERATE && st.isSessionRunning ->
                    "轻中度温控保护：已关闭预览并限 ${dec.effectiveMtThreads} 核翻译，声纹暂缓"
                isScreenOffState && st.isSessionRunning ->
                    "息屏保录态：暂停灰字预览，Hy-MT3 降 ${dec.effectiveMtThreads} 核补译"
                wasPausedMt && !dec.pauseLiveMt && st.isSessionRunning ->
                    "温度回落：正在限速补处理高温期间待识别与待译内容..."
                else -> st.engineReadyStatus
            }
            st.copy(
                isScreenOff = isScreenOffState,
                isThermalMtPaused = dec.pauseLiveMt && st.isSessionRunning && !userPausedOrConsentLost,
                isThermalAsrPaused = pureRecordActive,
                liveDraft = if (!dec.allowLivePreview) null else st.liveDraft,
                engineReadyStatus = statusMsg
            )
        }
        if (!dec.allowLivePreview) requestXAsrReset()

        if (engineReadiness.isMtReady() || deps.mtEngine.isLoaded()) {
            scope.launch {
                runCatching { deps.mtEngine.setThreads(dec.effectiveMtThreads) }
            }
        }
        val stAfter = _uiState.value
        if (wasPausedMt && !dec.pauseLiveMt) {
            if (stAfter.isSessionRunning) {
                if (ThermalPureRecordGuard.shouldAllowCatchUp(
                        isSessionRunning = stAfter.isSessionRunning,
                        isPaused = stAfter.isPaused,
                        needsAudioSourceSelection = stAfter.needsAudioSourceSelection,
                        pauseLiveMt = dec.pauseLiveMt
                    )
                ) {
                    // 注意：降温仅恢复符合条件的限速补处理任务，绝不自动切回麦克风或自动恢复用户暂停的采集
                    launchPendingCatchUp()
                }
            } else {
                scope.launch(Dispatchers.IO) {
                    runCatching { deps.repository.listPendingAudioSessionIds() }.getOrNull()?.forEach { sid ->
                        catchUpScheduler.enqueue(sid, rescan = true)
                    }
                    catchUpScheduler.kickIfEligible()
                }
            }
        }
    }

    fun retryPendingCatchUp(
        sessionId: String,
        overrideSourceLang: SpokenLanguage? = null,
        overrideTargetLang: SpokenLanguage? = null
    ) {
        scope.launch(Dispatchers.IO) {
            val requeued = runCatching {
                deps.repository.requeueFailedUtterancesForRetry(sessionId)
            }.getOrDefault(0)
            if (requeued > 0 && (activeSession?.id == sessionId || _uiState.value.sessionId == sessionId)) {
                val rem = runCatching {
                    deps.repository.countPendingAudioRanges(sessionId) +
                        deps.repository.listPendingUtterances(sessionId).size
                }.getOrNull()
                if (rem != null) {
                    _uiState.update { it.copy(pendingCatchUpCount = rem) }
                }
            }
            launchPendingCatchUp(
                targetSessionId = sessionId,
                overrideSourceLang = overrideSourceLang,
                overrideTargetLang = overrideTargetLang
            )
        }
    }

    fun assignPendingRangeLanguageAndRetry(
        sessionId: String,
        rangeId: String,
        sourceLang: SpokenLanguage,
        targetLang: SpokenLanguage? = null
    ) {
        scope.launch(Dispatchers.IO) {
            val updated = runCatching {
                deps.repository.assignPendingAudioRangeLanguageIfUnknown(
                    id = rangeId,
                    sourceLang = sourceLang.code,
                    targetLang = targetLang?.code
                )
            }.getOrDefault(false)
            if (updated) {
                launchPendingCatchUp(
                    targetSessionId = sessionId,
                    explicitRangeOverrides = mapOf(rangeId to (sourceLang to targetLang))
                )
            }
        }
    }

    private fun persistRecordingLossGapAsync(
        sessionId: String?,
        sessionGen: Long,
        startSample: Long,
        endSample: Long,
        reason: String
    ) {
        val sid = sessionId ?: return
        if (endSample <= startSample) return
        val startMs = audioTimeline.sampleToMs(startSample)
        val endMs = AudioSegmentBounds.safeEndMs(startMs, audioTimeline.sampleToMs(endSample), minDurationMs = 1L)
        val now = System.currentTimeMillis()
        val entity = PendingAudioRangeEntity(
            id = "gap_${sid}_${startSample}_${endSample}",
            sessionId = sid,
            seqIndex = currentUtteranceSeq.incrementAndGet(),
            startSample = startSample,
            endSample = endSample,
            startMs = startMs,
            endMs = endMs,
            sourceLang = null,
            targetLang = null,
            asrEngine = null,
            reason = reason,
            processingState = ProcessingStates.BLANK_OR_FAILED,
            failureReason = "RECORDING_GAP_DETECTED",
            createdAt = now,
            updatedAt = now
        )
        val job = scope.launch(Dispatchers.IO) {
            if (!sessionGenerationGuard.isCurrent(sessionGen)) return@launch
            val pr = deps.repository.persistPendingAudioRangeChecked(entity)
            if (!pr.isPersisted) {
                pendingRangePersistFailures.incrementAndGet()
            }
        }
        pendingMetadataJobs.add(job)
        job.invokeOnCompletion { pendingMetadataJobs.remove(job) }
    }

    private fun launchPendingCatchUp(
        targetSessionId: String? = null,
        targetSessionIds: List<String>? = null,
        overrideSourceLang: SpokenLanguage? = null,
        overrideTargetLang: SpokenLanguage? = null,
        explicitRangeOverrides: Map<String, Pair<SpokenLanguage, SpokenLanguage?>> = emptyMap()
    ) {
        val sids = targetSessionIds?.filter { it.isNotBlank() }?.distinct()
            ?: listOfNotNull(targetSessionId ?: activeSession?.id ?: _uiState.value.sessionId)
        if (sids.isEmpty()) return
        for (sid in sids) {
            catchUpScheduler.enqueue(
                sessionId = sid,
                rangeOverrides = explicitRangeOverrides,
                rescan = true,
                overrideSourceLang = overrideSourceLang,
                overrideTargetLang = overrideTargetLang
            )
        }
        catchUpScheduler.kickIfEligible()
    }

    private suspend fun runCatchUpRequest(token: Long, req: CatchUpRequest): CatchUpRunOutcome {
        val sid = req.sessionId
        val session = deps.repository.getSession(sid)
        val processor = buildPendingAudioCatchUpProcessor(token, session)
        val sessionGlossary = if (session != null && activeSession?.id != session.id) {
            parseGlossarySnapshotForCatchUp(session.glossarySnapshotJson).entries
        } else {
            activeGlossaryEntries
        }
        val fallbackTarget = if (session != null && activeSession?.id != session.id) {
            SpokenLanguage.fromCodeOrNull(session.targetLang) ?: SpokenLanguage.ZH
        } else {
            _uiState.value.targetLang
        }
        val summary = processor.processSession(
            sessionId = sid,
            fallbackTarget = fallbackTarget,
            defaultAsrResolver = { src ->
                val cur = deps.preferences.current()
                resolveCurrentAsrKind(src, cur.preferredZhEnAsr, cur.preferredDaAsr)
            },
            overrideSourceLang = req.overrideSourceLang,
            overrideTargetLang = req.overrideTargetLang,
            explicitRangeOverrides = req.rangeOverrides,
            currentTier = { currentThermalTier },
            shouldContinue = {
                !catchUpScheduler.isTokenDetached(token) &&
                    !pauseLiveMt &&
                    currentThermalTier != ThermalTier.L3_SEVERE &&
                    !deps.engineArbiter.isExclusiveNonLiveActive() &&
                    (activeSession == null || activeSession?.id == sid)
            },
            rateLimiter = catchUpRateLimiter,
            nowMs = { System.currentTimeMillis() },
            delayFn = { ms -> delay(ms) },
            correctDanish = { text ->
                GlossaryFuzzyCorrector.correct(text, sessionGlossary).correctedText
            },
            extractDanishEntities = { text ->
                DanishEntityEngine.extractEntities(
                    text,
                    dkkToCnyRate = deps.preferences.current().dkkToCnyRate,
                    includeCnyApprox = true
                )
            }
        )
        val rem = runCatching {
            deps.repository.countPendingAudioRanges(sid) +
                deps.repository.listPendingUtterances(sid).size
        }.getOrDefault(0)
        if (!catchUpScheduler.isTokenDetached(token) &&
            (activeSession?.id == sid || _uiState.value.sessionId == sid)
        ) {
            _uiState.update { it.copy(pendingCatchUpCount = rem) }
        }
        return if (summary.pausedForThermal) {
            CatchUpRunOutcome.PAUSED_OR_DEFERRED
        } else {
            CatchUpRunOutcome.DONE
        }
    }

    private fun buildPendingAudioCatchUpProcessor(
        token: Long,
        targetSession: SessionEntity?
    ): PendingAudioCatchUpProcessor {
        val store = object : PendingAudioCatchUpStore {
            override suspend fun getSession(sessionId: String): SessionEntity? =
                deps.repository.getSession(sessionId)
            override suspend fun listPendingAudioRanges(sessionId: String): List<PendingAudioRangeEntity> =
                deps.repository.listPendingAudioRanges(sessionId)
            override suspend fun getPendingAudioRangeById(id: String): PendingAudioRangeEntity? =
                deps.repository.getPendingAudioRangeById(id)
            override suspend fun listAllPendingAudioRanges(sessionId: String): List<PendingAudioRangeEntity> =
                deps.repository.listAllPendingAudioRanges(sessionId)
            override suspend fun listUtterances(sessionId: String): List<UtteranceEntity> =
                deps.repository.listUtterances(sessionId)
            override suspend fun updatePendingAudioRangeState(id: String, state: String, failureReason: String?) =
                deps.repository.updatePendingAudioRangeState(id, state, failureReason)
            override suspend fun countPendingAudioRanges(sessionId: String): Int =
                deps.repository.countPendingAudioRanges(sessionId)
            override suspend fun listPendingUtterances(sessionId: String): List<UtteranceEntity> =
                deps.repository.listPendingUtterances(sessionId)
            override suspend fun getUtteranceById(id: String): UtteranceEntity? =
                deps.repository.getUtteranceById(id)
            override suspend fun upsertUtterance(utterance: UtteranceEntity) =
                deps.repository.upsertUtterance(utterance)
            override suspend fun insertChildRange(range: PendingAudioRangeEntity): PendingRangePersistResult =
                deps.repository.persistPendingAudioRangeChecked(range)
            override suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>) =
                deps.repository.replacePinnedEntitiesForUtterance(sessionId, utteranceId, entities)
            override suspend fun updatePendingCatchUpCount(sessionId: String, count: Int) =
                deps.repository.updatePendingCatchUpCount(sessionId, count)
        }
        val port = object : AudioRangeSourcePort {
            override fun isSessionActive(sessionId: String): Boolean = activeSession?.id == sessionId
            override fun isMergeInProgress(sessionId: String): Boolean = deps.repository.isSessionMerging(sessionId)
            override fun hasVadDroppedFrames(sessionId: String): Boolean =
                activeSession?.id == sessionId && vadDroppedSamples.get() > 0L
            override fun isRingBufferCleanForRange(sessionId: String, startSample: Long, endSample: Long): Boolean =
                activeSession?.id == sessionId &&
                    vadLossGaps.none { SampleSpanOps.overlaps(it.startSample, it.endSample, startSample, endSample) }
            override fun readExactRingBuffer(startSample: Long, endSample: Long): FloatArray? =
                archiveRingBuffer.readExactRangeByAbsoluteSamples(startSample, endSample)
            override suspend fun getSession(sessionId: String): SessionEntity? =
                deps.repository.getSession(sessionId)
            override suspend fun listAudioSegments(sessionId: String): List<AudioSegmentEntity> =
                deps.repository.listAudioSegments(sessionId)
            override suspend fun listRecordedLossGaps(sessionId: String): List<SampleSpan> {
                val dbGaps = deps.repository.listAllPendingAudioRanges(sessionId)
                    .filter { RecordingSegmentAuditor.isLossGapReason(it.reason) }
                    .map { SampleSpan(it.startSample, it.endSample, it.reason) }
                return if (activeSession?.id == sessionId) {
                    val liveAborts = segmentedRecorder?.getAbortedSegments().orEmpty().map {
                        SampleSpan(
                            it.startSample,
                            it.attemptedEndSample.coerceAtLeast(it.startSample + 1L),
                            PendingAudioReasons.SEGMENT_ABORT
                        )
                    }
                    dbGaps + encodeLossGaps.toList() + liveAborts
                } else {
                    dbGaps
                }
            }
            override fun fileExists(path: String): Boolean = File(path).let { it.exists() && it.length() > 0L }
            override fun decodeSampleWindow(path: String, startSample: Long, endSample: Long) =
                WavAudioLoader.decodeFileSampleWindowTo16kMono(File(path), startSample, endSample)
        }
        val loader = PendingAudioRangeLoader(port)
        val decoder = object : PendingAudioDecoder {
            override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean {
                // 活跃会话仅使用当前已加载且匹配的引擎，避免跨语种重载抢占实时流水线；非活跃会话按需解码
                if (activeSession == null) return true
                return engineReadiness.isAsrReadyFor(asrKind) && _uiState.value.activeAsrKind == asrKind
            }
            override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                catchUpScheduler.setActiveNativeEngine(token, asrKind, usingMt = false)
                try {
                    val res = decodeWithActiveAsr(asrKind, sourceLang, samples, deps.preferences.current().asrThreads)
                    return PendingDecodeOutput(text = res.text, confidence = res.estimatedConfidence)
                } finally {
                    catchUpScheduler.setActiveNativeEngine(token, null, usingMt = false)
                }
            }
            override suspend fun screenSpeech(samples: FloatArray): SpeechScreenResult {
                if (activeSession != null) return SpeechScreenResult.Unavailable("LIVE_SESSION_ACTIVE")
                if (catchUpScheduler.isTokenDetached(token)) return SpeechScreenResult.Unavailable("TOKEN_DETACHED")
                if (samples.size < com.dkapp.asr.SileroVadEngine.DEFAULT_WINDOW_SIZE_SAMPLES) {
                    return SpeechScreenResult.InsufficientCondition(ShortVadScreeningPolicy.REASON_BELOW_FRAME_SIZE)
                }
                return vadMutex.withLock {
                    if (activeSession != null) return@withLock SpeechScreenResult.Unavailable("LIVE_SESSION_ACTIVE")
                    if (catchUpScheduler.isTokenDetached(token)) return@withLock SpeechScreenResult.Unavailable("TOKEN_DETACHED")
                    try {
                        val res = deps.vadEngine.detectSegments(
                            appContext.assets,
                            samples,
                            com.dkapp.asr.SileroVadEngine.DEFAULT_SAMPLE_RATE
                        )
                        val cfg = deps.vadEngine.currentConfigSnapshot()
                        ShortVadScreeningPolicy.classifyVadSegments(
                            samples = samples,
                            hasSegments = res.segments.isNotEmpty(),
                            sampleRate = cfg.sampleRate,
                            windowSize = cfg.windowSize,
                            minSpeechDurationSec = cfg.minSpeechDuration,
                            minSilenceDurationSec = cfg.minSilenceDuration,
                            activeThreshold = cfg.threshold,
                            defaultThreshold = com.dkapp.asr.SileroVadEngine.DEFAULT_THRESHOLD
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        SpeechScreenResult.Error(t.message?.take(120) ?: t.javaClass.simpleName)
                    }
                }
            }
            override suspend fun containsSpeech(samples: FloatArray): Boolean? = when (screenSpeech(samples)) {
                SpeechScreenResult.SpeechDetected -> true
                SpeechScreenResult.ConfirmedSilence -> false
                else -> null
            }
        }
        val sessionMtGlossary = if (targetSession != null && activeSession?.id != targetSession.id) {
            parseGlossarySnapshotForCatchUp(targetSession.glossarySnapshotJson).mtPairs
        } else {
            activeMtGlossary
        }
        val translator = object : PendingTextTranslator {
            override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String? {
                catchUpScheduler.setActiveNativeEngine(token, null, usingMt = true)
                try {
                    val g = if (targetLang == SpokenLanguage.ZH) sessionMtGlossary else emptyList()
                    ensureMtEngineLoaded(
                        updateUiState = false,
                        overrideTargetLang = targetLang,
                        overrideMtGlossary = g
                    )
                    val res = deps.mtEngine.translate(
                        sourceText = text,
                        targetLang = targetLang.mtTargetName,
                        sourceLang = sourceLang,
                        glossary = g,
                        usePrefixCache = true,
                        cacheSessionId = targetSession?.id,
                        maxTokens = 280,
                        priorityHigh = false
                    )
                    return res.translatedText
                } finally {
                    catchUpScheduler.setActiveNativeEngine(token, null, usingMt = false)
                }
            }
        }
        return PendingAudioCatchUpProcessor(store, loader, decoder, translator)
    }

    private suspend fun configureVadForCurrentState(outdoorNr: Boolean, isMeeting: Boolean) {
        deps.vadEngine.configureStreaming(
            assetManager = appContext.assets,
            threshold = if (outdoorNr) 0.58f else 0.35f,
            minSilenceDuration = if (outdoorNr) 0.55f else 0.70f,
            maxSpeechDuration = if (isMeeting) 10.0f else 8.0f,
            minSpeechDuration = 0.15f
        )
        vadEpochArchiveSample.set(archiveRingBuffer.totalSamplesWritten())
    }

    private fun observeSessionSpeakers(sessionId: String) {
        speakersCollectJob?.cancel()
        speakersCollectJob = scope.launch {
            deps.repository.observeSpeakers(sessionId).collectLatest { list ->
                _uiState.update { it.copy(speakers = list.associateBy { sp -> sp.clusterId }) }
            }
        }
    }

    private fun observeSessionPinnedEntities(sessionId: String) {
        pinnedCollectJob?.cancel()
        pinnedCollectJob = scope.launch {
            deps.repository.observePinnedEntities(sessionId).collectLatest { list ->
                _uiState.update { it.copy(pinnedEntities = list) }
            }
        }
    }

    private fun observeSessionUtterances(sessionId: String) {
        val gen = sessionGenerationGuard.current()
        utterancesCollectJob?.cancel()
        utterancesCollectJob = scope.launch {
            deps.repository.observeUtterances(sessionId).collectLatest { list ->
                if (!isActive || !sessionGenerationGuard.isCurrent(gen)) return@collectLatest
                publishUtterances(sessionId, gen, list)
            }
        }
    }

    private fun publishUtterances(sessionId: String, gen: Long, list: List<UtteranceEntity>) {
        val rate = deps.preferences.current().dkkToCnyRate
        val activeIds = HashSet<String>(list.size)
        val mapped = list.map { utt ->
            activeIds.add(utt.id)
            val entities = utteranceEntityCache.getOrCompute(
                utteranceId = utt.id,
                text = utt.danishCorrected,
                sourceLang = utt.sourceLang,
                dkkToCnyRate = rate
            ) { text, r ->
                DanishEntityEngine.extractEntities(
                    text,
                    dkkToCnyRate = r,
                    includeCnyApprox = true
                )
            }
            LiveUtteranceItem(utt, entities)
        }
        _uiState.update { st ->
            if (st.sessionId != sessionId || !sessionGenerationGuard.isCurrent(gen)) st
            else st.copy(utterances = mapped)
        }
        if (sessionGenerationGuard.isCurrent(gen)) utteranceEntityCache.retainOnly(activeIds)
    }

    private fun startTimerLoop() {
        timerJob?.cancel()
        timerJob = scope.launch {
            var lastTick = System.currentTimeMillis()
            while (isActive) {
                delay(250)
                val now = System.currentTimeMillis()
                val delta = now - lastTick
                lastTick = now
                if (_uiState.value.isSessionRunning && !_uiState.value.isPaused) {
                    _uiState.update { it.copy(elapsedMs = it.elapsedMs + delta) }
                }
            }
        }
    }

    private suspend fun loadGlossaryFromDb(overrideExplicit: List<GlossaryEntry>? = null) {
        val mergedMap = linkedMapOf<String, GlossaryEntry>()
        if (overrideExplicit != null) {
            for (g in overrideExplicit) {
                mergedMap[g.danishTerm.lowercase()] = g
            }
        } else {
            val dbTerms = deps.repository.listDefaultGlossaryTerms()
            val dbEntries = if (dbTerms.isNotEmpty()) {
                dbTerms.map {
                    GlossaryEntry(
                        danishTerm = it.danishTerm,
                        preferredChinese = it.preferredChinese.takeIf { zh -> zh.isNotBlank() },
                        aliases = parseJsonArray(it.aliasesJson)
                    )
                }
            } else {
                listOf(
                    GlossaryEntry("Øresundsbroen", "厄勒海峡大桥", listOf("ønsbruen", "Öresundsbroen")),
                    GlossaryEntry("MitID", "丹麦数字身份", listOf("NemID")),
                    GlossaryEntry("København", "哥本哈根", listOf("Kobenhavn"))
                )
            }
            for (g in dbEntries) mergedMap[g.danishTerm.lowercase()] = g
            for (g in sessionExtraGlossary) mergedMap[g.danishTerm.lowercase()] = g
        }
        val combined = mergedMap.values.toList()
        activeGlossaryEntries = combined
        activeMtGlossary = combined.mapNotNull { g ->
            g.preferredChinese?.takeIf { it.isNotBlank() }?.let { zh -> MtGlossaryPair(g.danishTerm, zh) }
        }
    }

    private fun serializeGlossarySnapshot(entries: List<GlossaryEntry>): String {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject().apply {
                    put("da", e.danishTerm)
                    put("zh", e.preferredChinese ?: "")
                }
            )
        }
        return arr.toString()
    }

    private fun parseJsonArray(raw: String): List<String> {
        val trimmed = raw.trim().removePrefix("[").removeSuffix("]")
        if (trimmed.isBlank()) return emptyList()
        return trimmed.split(",").map { it.trim().removeSurrounding("\"") }.filter { it.isNotBlank() }
    }

    private fun concatChunks(chunks: List<FloatArray>): FloatArray {
        val total = chunks.sumOf { it.size }
        val out = FloatArray(total)
        var pos = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, pos, c.size)
            pos += c.size
        }
        return out
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    // ==================== 三路音源切换 (MIC / PLAYBACK / CALL_SPEAKER) + 本人声纹 ====================

    private fun createLocalCapturer(source: String): AudioCaptureSource = MicAudioCapturer(
        sampleRate = 16_000,
        frameSize = 512,
        context = appContext,
        speakerphoneMode = (source == AudioSources.CALL_SPEAKER)
    )

    fun switchAudioSource(targetSource: String) {
        if (deps.isMicCaptureDisabled) {
            _uiState.update { it.copy(errorMessage = "当前为离线无麦克风构建，已硬禁用录音与内录采集") }
            return
        }
        val st = _uiState.value
        if (targetSource == AudioSources.PLAYBACK) {
            if (!st.isSessionRunning) {
                startNewDailySession()
            }
            scope.launch {
                captureSwitchMutex.withLock {
                    if (isStoppingSession.get() || (st.isSessionRunning && activeSession?.id != st.sessionId)) return@withLock
                    // Android 14-16 一次性令牌红线：切入/切回 PLAYBACK 时总是清空旧投影并发起全新授权，严禁复用旧令牌
                    if (currentAudioSource == AudioSources.PLAYBACK) {
                        activeCapturer?.stop()
                        activeCapturer = null
                        currentAudioSource = AudioSources.MIC
                        AudioSessionService.downgradeToMic(appContext)
                        _uiState.update { it.copy(activeAudioSource = AudioSources.MIC) }
                    }
                    val reqId = consentSeq.incrementAndGet()
                    pendingConsentRequestId = reqId
                    _uiState.update {
                        it.copy(
                            needsAudioSourceSelection = false,
                            engineReadyStatus = "等待系统内录授权（AudioPlaybackCapture）..."
                        )
                    }
                    MediaProjectionConsentActivity.launch(appContext)
                }
            }
            return
        }

        val normalized = if (targetSource == AudioSources.CALL_SPEAKER) AudioSources.CALL_SPEAKER else AudioSources.MIC
        scope.launch {
            captureSwitchMutex.withLock {
                if (isStoppingSession.get() || activeSession?.id != (if (st.isSessionRunning) st.sessionId else null)) return@withLock
                pendingConsentRequestId = null
                val wasPlayback = (currentAudioSource == AudioSources.PLAYBACK)
                currentAudioSource = normalized
                consecutiveZeroFrames.set(0)
                val curSt = _uiState.value
                _uiState.update {
                    it.copy(
                        needsAudioSourceSelection = false,
                        captureBlockReason = CaptureBlockReason.NONE
                    )
                }
                val sid = activeSession?.id ?: curSt.sessionId
                if (sid != null) {
                    runCatching { deps.repository.updateSessionAudioSource(sid, normalized) }
                }

                if (!curSt.isSessionRunning) {
                    _uiState.update { it.copy(activeAudioSource = normalized) }
                    return@withLock
                }

                val encCh = encodeChannel
                val frameCh = audioFrameChannel
                activeCapturer?.stop()
                activeCapturer = null
                if (wasPlayback) {
                    AudioSessionService.downgradeToMic(appContext)
                }
                val wasPaused = _uiState.value.isPaused
                val nextCap = createLocalCapturer(normalized)
                nextCap.highPassEnabled = deps.preferences.current().outdoorNoiseReduction
                nextCap.isPaused = wasPaused
                nextCap.asrInputMuted = false
                if (encCh != null && frameCh != null) {
                    nextCap.start(
                        onFrame = { floats, rms, inputMuted ->
                            dispatchCapturedAudioFrame(floats, rms, inputMuted, encCh, frameCh)
                        },
                        onError = { err ->
                            _uiState.update { it.copy(errorMessage = "录音采集异常: ${err.message}") }
                        }
                    )
                    // start() 后再次确保暂停态不被重置
                    nextCap.isPaused = wasPaused
                    activeCapturer = nextCap
                }
                if (normalized == AudioSources.CALL_SPEAKER && selfVoiceVector != null) {
                    ensureCamppLoadedAsync()
                }
                _uiState.update {
                    it.copy(
                        activeAudioSource = normalized,
                        isPaused = wasPaused,
                        isRecordingActive = !wasPaused,
                        engineReadyStatus = if (normalized == AudioSources.CALL_SPEAKER) {
                            if (selfVoiceVector != null) "已切至免提通话（已启用本人声纹弱化自声）" else "已切至免提通话采集"
                        } else {
                            if (wasPaused) "已切至本地麦克风（当前仍保持暂停）" else "已切至本地麦克风采集"
                        }
                    )
                }
            }
        }
    }

    fun attachMediaProjection(projection: MediaProjection) {
        val expectedId = activeSession?.id
        scope.launch {
            captureSwitchMutex.withLock {
                if (expectedId == null || activeSession?.id != expectedId || isStoppingSession.get() || !_uiState.value.isSessionRunning) {
                    runCatching { projection.stop() }
                    AudioSessionService.downgradeToMic(appContext)
                    return@withLock
                }
                val encCh = encodeChannel
                val frameCh = audioFrameChannel
                if (encCh == null || frameCh == null) {
                    runCatching { projection.stop() }
                    AudioSessionService.downgradeToMic(appContext)
                    return@withLock
                }
                val reqId = pendingConsentRequestId ?: run {
                    // 无对应待授权请求（例如期间已切回麦克风/免提），拒绝迟到回调劫持采集
                    runCatching { projection.stop() }
                    AudioSessionService.downgradeToMic(appContext)
                    return@withLock
                }
                val curPaused = _uiState.value.isPaused
                activeCapturer?.stop()
                activeCapturer = null

                lateinit var playbackCap: PlaybackAudioCapturer
                playbackCap = PlaybackAudioCapturer(
                    mediaProjection = projection,
                    sampleRate = 16_000,
                    frameSize = 512,
                    onProjectionRevoked = { onMediaProjectionRevokedBySystem(reqId, playbackCap) }
                ).apply {
                    highPassEnabled = deps.preferences.current().outdoorNoiseReduction
                    isPaused = curPaused
                    asrInputMuted = false
                }
                currentAudioSource = AudioSources.PLAYBACK
                pendingConsentRequestId = null
                consecutiveZeroFrames.set(0)
                activeSession?.id?.let { sid ->
                    runCatching { deps.repository.updateSessionAudioSource(sid, AudioSources.PLAYBACK) }
                }
                _uiState.update {
                    it.copy(
                        needsAudioSourceSelection = false,
                        captureBlockReason = CaptureBlockReason.NONE
                    )
                }
                playbackCap.start(
                    onFrame = { floats, rms, inputMuted ->
                        dispatchCapturedAudioFrame(floats, rms, inputMuted, encCh, frameCh)
                    },
                    onError = { err ->
                        // D05：内录错误严格暂停并提示用户选源，禁止自动切回麦克风
                        scope.launch {
                            captureSwitchMutex.withLock {
                                if (activeCapturer === playbackCap) {
                                    pauseAndPromptSourceSelection("系统内录异常（${err.message}），已暂停收音，请手动选择音源")
                                }
                            }
                        }
                    }
                )
                playbackCap.isPaused = curPaused
                activeCapturer = playbackCap
                _uiState.update {
                    it.copy(
                        activeAudioSource = AudioSources.PLAYBACK,
                        isPaused = curPaused,
                        isRecordingActive = !curPaused,
                        engineReadyStatus = if (curPaused) {
                            "系统内录已就绪（当前仍保持暂停）"
                        } else {
                            "系统内录已激活 (AudioPlaybackCapture · 捕获媒体/网页音轨)"
                        }
                    )
                }
            }
        }
    }

    private fun pauseAndPromptSourceSelection(reason: String) {
        flushOpenThermalL3Range(audioTimeline.totalSamplesWritten())
        activeCapturer?.stop()
        activeCapturer = null
        AudioSessionService.downgradeToMic(appContext)
        pendingConsentRequestId = null
        _uiState.update {
            it.copy(
                isPaused = true,
                isRecordingActive = false,
                isThermalAsrPaused = false,
                needsAudioSourceSelection = true,
                waveformRms = 0f,
                liveDraft = null,
                pendingText = null,
                engineReadyStatus = reason
            )
        }
    }

    fun onMediaProjectionConsentDenied() {
        scope.launch {
            captureSwitchMutex.withLock {
                // D05：拒绝内录授权必须明确暂停并提示用户选源，严禁自动切回麦克风
                pauseAndPromptSourceSelection("未授予系统内录权限，已暂停收音，请手动选择音源（麦克风 / 重试内录）")
            }
        }
    }

    private fun onMediaProjectionRevokedBySystem(
        requestId: Long? = null,
        sourceCapturer: AudioCaptureSource? = null
    ) {
        scope.launch {
            captureSwitchMutex.withLock {
                if (sourceCapturer != null && activeCapturer !== sourceCapturer) {
                    return@withLock
                }
                if (_uiState.value.isSessionRunning && currentAudioSource == AudioSources.PLAYBACK) {
                    if (requestId == null || pendingConsentRequestId == null || pendingConsentRequestId == requestId) {
                        // D05：系统撤销内录必须明确暂停并提示用户选源，严禁自动切回麦克风
                        pauseAndPromptSourceSelection("系统内录已被回收，已暂停收音，请手动选择音源（麦克风 / 重新授权内录）")
                    }
                }
            }
        }
    }

    fun enrollSelfVoiceprint() {
        val st = _uiState.value
        if (st.isEnrollingSelfVoice) return
        if (deps.isMicCaptureDisabled) {
            _uiState.update { it.copy(selfVoiceEnrollStatus = "当前为离线无麦克风构建，已硬禁用声纹录制") }
            return
        }
        if (!hasMicPermission()) {
            _uiState.update { it.copy(selfVoiceEnrollStatus = "缺少麦克风权限，无法录制声纹") }
            return
        }
        if (st.isSessionRunning) {
            _uiState.update { it.copy(selfVoiceEnrollStatus = "请先结束当前实时听译，再录制 5 秒本人声纹") }
            return
        }
        scope.launch {
            _uiState.update {
                it.copy(
                    isEnrollingSelfVoice = true,
                    selfVoiceEnrollStatus = "请用正常音量朗读约 5 秒（正在采集声纹）..."
                )
            }
            val collected = mutableListOf<Float>()
            val cap = MicAudioCapturer(sampleRate = 16_000, frameSize = 512)
            try {
                cap.start(
                    onFrame = { floats, _, _ ->
                        synchronized(collected) {
                            for (f in floats) collected.add(f)
                        }
                    }
                )
                delay(4_500L)
                cap.stop()

                val pcm = synchronized(collected) { collected.toFloatArray() }
                if (pcm.size < 16_000) {
                    _uiState.update {
                        it.copy(isEnrollingSelfVoice = false, selfVoiceEnrollStatus = "录音过短，请重试")
                    }
                    return@launch
                }
                val maxAmp = pcm.maxOfOrNull { kotlin.math.abs(it) } ?: 0f
                if (maxAmp < 0.01f) {
                    _uiState.update {
                        it.copy(isEnrollingSelfVoice = false, selfVoiceEnrollStatus = "未检测到有效人声，请靠近麦克风重试")
                    }
                    return@launch
                }

                val trimmedSelf = VoiceprintAudioTrimmer.trimLeadingTrailingSilence(pcm, sampleRate = 16_000)
                if (!trimmedSelf.eligibleForVoiceprint) {
                    _uiState.update {
                        it.copy(isEnrollingSelfVoice = false, selfVoiceEnrollStatus = "净人声不足 1.25 秒，请连续自然朗读重试")
                    }
                    return@launch
                }

                val spkDir = deps.registry.resolveSlotDir(ModelSlot.SPEAKER)
                deps.camppEngine.load(spkDir, numThreads = 2)
                val embRes = deps.camppEngine.extractEmbedding(spkDir, trimmedSelf.samples, 16_000, numThreads = 2)
                val rawVec = embRes.embedding
                if (rawVec == null || rawVec.isEmpty()) {
                    _uiState.update {
                        it.copy(isEnrollingSelfVoice = false, selfVoiceEnrollStatus = "CAM++ 声纹提取失败，请检查模型")
                    }
                    return@launch
                }
                val normVec = SpeakerClusteringEngine.l2Normalize(rawVec)
                withContext(Dispatchers.IO) {
                    selfVoiceFile.writeBytes(SpeakerClusteringEngine.floatArrayToBytes(normVec))
                }
                selfVoiceVector = normVec
                deps.preferences.setSelfVoiceEnrolled(true)
                deps.camppEngine.release()
                camppReady.set(false)
                deps.mtEngine.trimNativeMemory()

                _uiState.update {
                    it.copy(
                        isEnrollingSelfVoice = false,
                        selfVoiceEnrolled = true,
                        selfVoiceEnrollStatus = "本人声纹录入完成（免提通话时将自动识别并弱化自声）"
                    )
                }
            } catch (err: Throwable) {
                cap.stop()
                _uiState.update {
                    it.copy(
                        isEnrollingSelfVoice = false,
                        selfVoiceEnrollStatus = "录入失败: ${err.message}"
                    )
                }
            }
        }
    }

    fun clearSelfVoiceprint() {
        scope.launch(Dispatchers.IO) {
            runCatching { if (selfVoiceFile.exists()) selfVoiceFile.delete() }
            selfVoiceVector = null
            deps.preferences.setSelfVoiceEnrolled(false)
            _uiState.update {
                it.copy(
                    selfVoiceEnrolled = false,
                    selfVoiceEnrollStatus = "已清除本人声纹特征"
                )
            }
        }
    }

    private fun loadSelfVoiceprintFromDisk(): FloatArray? = runCatching {
        if (!selfVoiceFile.exists() || selfVoiceFile.length() < 16L) return@runCatching null
        SpeakerClusteringEngine.bytesToFloatArray(selfVoiceFile.readBytes())
            ?.takeIf { it.isNotEmpty() }
            ?.let { SpeakerClusteringEngine.l2Normalize(it) }
    }.getOrNull()

    private fun sourceDisplayName(source: String): String = when (source) {
        AudioSources.PLAYBACK -> "系统内录"
        AudioSources.CALL_SPEAKER -> "免提通话"
        else -> "麦克风"
    }

    private fun buildOverlayState(st: DailySessionUiState): OverlaySubtitleState {
        val recent = st.utterances.takeLast(4).map { item ->
            val spk = st.speakers[item.entity.speakerClusterId]
            val isSelf = spk?.isSelfVoice == true || item.entity.speakerClusterId == "SELF"
            OverlayUtteranceLine(
                id = item.entity.id,
                sourceText = item.entity.danishCorrected,
                targetText = item.entity.chineseTranslation,
                speakerLabel = spk?.displayName ?: "",
                isSelfVoice = isSelf,
                isSameLang = item.entity.translationState == TranslationStates.SAME_LANG
            )
        }
        val latest = st.utterances.lastOrNull()?.entity
        val draft = st.liveDraft
        val snippet = when {
            latest != null && latest.danishCorrected.isNotBlank() -> buildString {
                append(latest.danishCorrected)
                if (latest.chineseTranslation.isNotBlank()) {
                    append('\n').append(latest.chineseTranslation)
                }
            }
            draft != null && draft.danishPreview.isNotBlank() && draft.danishPreview != "..." -> buildString {
                append(draft.danishPreview)
                if (draft.chinesePreview.isNotBlank()) {
                    append('\n').append(draft.chinesePreview)
                }
            }
            else -> ""
        }
        val note = when {
            st.captureBlockReason == CaptureBlockReason.VOIP_PLAYBACK_BLOCKED ->
                "VoIP 通话受系统保护无法内录 · 建议换另一台外放+免提通话"
            st.captureBlockReason == CaptureBlockReason.MIC_SILENCED_BY_CALL ->
                "通话占用麦克风 · 系统已将采集静音"
            st.captureBlockReason == CaptureBlockReason.PLAYBACK_SILENT_DRM_OR_IDLE ->
                "内录 3s 无信号 · 目标应用可能防内录"
            st.isThermalMtPaused -> "高温暂停重译 · M4A 保底"
            st.isScreenOff -> "息屏保录 · 2核"
            st.isAsrInputMuted -> "外放防回声静音中"
            st.isWarmingModels -> "切换/预热模型中..."
            else -> ""
        }
        return OverlaySubtitleState(
            isSessionRunning = st.isSessionRunning,
            isPaused = st.isPaused,
            isAsrInputMuted = st.isAsrInputMuted,
            isThermalMtPaused = st.isThermalMtPaused,
            isScreenOff = st.isScreenOff,
            isStarred = st.isStarred,
            sourceLang = st.sourceLang,
            targetLang = st.targetLang,
            activeAudioSource = st.activeAudioSource,
            activeSourceLabel = sourceDisplayName(st.activeAudioSource),
            engineStatusNote = note,
            fixedSourceDraft = draft?.fixedPreview?.takeIf { it.isNotBlank() } ?: "",
            provisionalSourceDraft = draft?.provisionalSuffix?.takeIf { it.isNotBlank() }
                ?: (draft?.danishPreview?.takeIf { it.isNotBlank() && it != "..." } ?: ""),
            liveTargetText = draft?.chinesePreview ?: "",
            recentLines = recent,
            copySnippetText = snippet
        )
    }

    private fun dispatchCapturedAudioFrame(
        floats: FloatArray,
        rms: Float,
        inputMuted: Boolean,
        encodeCh: Channel<AudioFrameEvent>,
        frameCh: Channel<AudioFrameEvent>
    ) {
        val st = _uiState.value
        val nextZeroCount = if (inputMuted || st.isPaused || rms >= 1e-4f) {
            val prev = consecutiveZeroFrames.getAndSet(0)
            if (prev >= 16 || st.captureBlockReason != CaptureBlockReason.NONE) {
                scheduleCaptureSilenceDiagnostics()
            }
            0
        } else {
            val count = consecutiveZeroFrames.incrementAndGet()
            if (count == 1 || count % 16 == 0) {
                scheduleCaptureSilenceDiagnostics()
            }
            count
        }
        if (nextZeroCount == 0 && st.isPaused && st.captureBlockReason != CaptureBlockReason.NONE) {
            _uiState.update { it.copy(captureBlockReason = CaptureBlockReason.NONE) }
        }
        _uiState.update { state ->
            if (state.waveformRms != rms || state.isAsrInputMuted != inputMuted) {
                state.copy(waveformRms = rms, isAsrInputMuted = inputMuted)
            } else state
        }
        val pcm = floats.copyOf()
        val (startSample, endSample) = audioTimeline.advanceRange(pcm.size)
        val event = AudioFrameEvent(pcm, rms, inputMuted, startSample, endSample)
        if (encodeCh.trySend(event).isFailure) {
            val dropped = encodeDroppedFrames.incrementAndGet()
            encodeDroppedSamples.addAndGet(pcm.size.toLong())
            if (dropped == 1L || dropped % 32L == 0L) {
                reportQueueDrops()
            }
        }
        if (frameCh.trySend(event).isFailure) {
            val dropped = vadDroppedFrames.incrementAndGet()
            vadDroppedSamples.addAndGet(pcm.size.toLong())
            if (dropped == 1L || dropped % 32L == 0L) {
                reportQueueDrops()
            }
        }
    }

    private fun reportQueueDrops() {
        _uiState.update { state ->
            if (encodeFaulted.get() || state.errorMessage?.startsWith("录音分段编码异常") == true) state
            else state.copy(errorMessage = formatQueueDropErrorMessage(
                encodeDroppedSamples.get(), vadDroppedFrames.get()
            ))
        }
    }

    private fun scheduleCaptureSilenceDiagnostics() {
        if (!diagInFlight.compareAndSet(false, true)) return
        scope.launch(Dispatchers.Default) {
            try {
                evaluateCaptureSilenceDiagnostics()
            } finally {
                diagInFlight.set(false)
            }
        }
    }

    private fun evaluateCaptureSilenceDiagnostics() {
        val st = _uiState.value
        val zeroMs = consecutiveZeroFrames.get() * 32L
        val mode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        val inCommMode = (mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL)
        val playbacks = runCatching { audioManager.activePlaybackConfigurations }.getOrDefault(emptyList())
        val hasVoipPlayback = playbacks.any { cfg ->
            val u = cfg.audioAttributes.usage
            u == AudioAttributes.USAGE_VOICE_COMMUNICATION ||
                u == AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
        }
        val isMediaPlaying = runCatching { audioManager.isMusicActive }.getOrDefault(false) ||
            playbacks.any { cfg ->
                val u = cfg.audioAttributes.usage
                u == AudioAttributes.USAGE_MEDIA ||
                    u == AudioAttributes.USAGE_GAME ||
                    u == AudioAttributes.USAGE_UNKNOWN
            }
        val nextReason = CaptureSilenceDiagnostics.evaluateCaptureBlock(
            activeAudioSource = st.activeAudioSource,
            isRecordingActive = st.isRecordingActive,
            isPaused = st.isPaused,
            isAsrInputMuted = st.isAsrInputMuted,
            consecutiveZeroMs = zeroMs,
            inCommunicationMode = inCommMode,
            hasActiveVoipPlayback = hasVoipPlayback,
            isMediaPlaying = isMediaPlaying,
            isMicSilencedBySystem = isMicSilencedBySystem
        )
        if (nextReason != st.captureBlockReason) {
            _uiState.update { cur ->
                if (cur.captureBlockReason != nextReason) cur.copy(captureBlockReason = nextReason) else cur
            }
        }
    }
}

internal fun formatQueueDropErrorMessage(lostSamples: Long, skippedFrames: Long): String {
    val recognition = "实时识别队列已丢弃 $skippedFrames 帧"
    if (lostSamples == 0L) return "$recognition，请核对录音与识别结果"
    val recording = "录音已有缺口，编码队列已丢弃 ${lostSamples * 1000L / 16_000L} ms 音频"
    return if (skippedFrames > 0L) "$recording。$recognition" else recording
}
