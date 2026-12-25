package com.dkapp

import android.content.Context
import com.dkapp.asr.CamppSpeakerEngine
import com.dkapp.asr.GtcrnDenoiserEngine
import com.dkapp.asr.Parakeet110mFp32AsrEngine
import com.dkapp.asr.PianissimoAsrEngine
import com.dkapp.asr.PiperTtsEngine
import com.dkapp.asr.SenseVoiceAsrEngine
import com.dkapp.asr.SileroVadEngine
import com.dkapp.asr.XAsrStreamingEngine
import com.dkapp.audio.AudioRoutePlaybackManager
import com.dkapp.audio.SessionAudioPlayer
import com.dkapp.benchmark.BenchmarkDependencies
import com.dkapp.data.db.DkAppDatabase
import com.dkapp.data.device.DeviceProfile
import com.dkapp.data.device.DeviceProfileResolver
import com.dkapp.data.device.SystemMemoryProbe
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.prefs.AppPreferences
import com.dkapp.data.repo.SessionRepository
import com.dkapp.data.summary.SessionSummaryStore
import com.dkapp.dictionary.DanishOcrAuxLexicon
import com.dkapp.dictionary.DanishOcrLexiconSnapper
import com.dkapp.dictionary.DanishProperNounSidecar
import com.dkapp.dictionary.DanishVlmOcrPipeline
import com.dkapp.dictionary.DictionaryAiHelper
import com.dkapp.dictionary.DictionaryAudioController
import com.dkapp.dictionary.LexiconImporter
import com.dkapp.dictionary.OfflineEnglishTtsPlayer
import com.dkapp.dictionary.SqliteDanishLexiconLookup
import com.dkapp.dictionary.SqliteLexiconEngine
import com.dkapp.dictionary.WordbookRepository
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.GemmaEmbeddingEngine
import com.dkapp.mt.GlossaryHitFilter
import com.dkapp.mt.HyMt3Engine
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.XiaomiOcrEngine
import com.dkapp.review.SessionSemanticSearchManager
import com.dkapp.review.summary.OfflineMeetingSummaryCoordinator
import com.dkapp.session.AndroidAudioFileImportRunner
import com.dkapp.session.DailySessionCoordinator
import com.dkapp.session.SessionEngineDependencies
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * 轻量纯 Kotlin 手动依赖容器（零 Hilt/KSP 注解摩擦，所有重型 C++ 模型均按需/懒加载）。
 */
class AppContainer(
    context: Context,
    val isMicCaptureDisabled: Boolean = BuildConfig.OFFLINE_NO_MIC_BUILD
) {
    private val appContext = context.applicationContext

    val containerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val deviceProfile: DeviceProfile by lazy { DeviceProfileResolver.fromContext(appContext) }

    val engineArbiter: EngineExclusiveArbiter = EngineExclusiveArbiter()
    val activeSessionIdRef: AtomicReference<String?> = AtomicReference(null)

    val modelRegistry: ModelRegistry by lazy { ModelRegistry(appContext) }
    val appPreferences: AppPreferences by lazy {
        AppPreferences(appContext, forceDisableAutoStartRecording = isMicCaptureDisabled)
    }
    val database: DkAppDatabase by lazy { DkAppDatabase.getInstance(appContext) }
    val sessionRepository: SessionRepository by lazy {
        SessionRepository(appContext, database).apply {
            activeSessionIdsProvider = {
                activeSessionIdRef.get()?.let { setOf(it) }.orEmpty()
            }
        }
    }

    val vadEngine: SileroVadEngine by lazy { SileroVadEngine() }
    val asrEngine: PianissimoAsrEngine by lazy { PianissimoAsrEngine() }
    val parakeet110mEngine: Parakeet110mFp32AsrEngine by lazy { Parakeet110mFp32AsrEngine() }
    val camppEngine: CamppSpeakerEngine by lazy { CamppSpeakerEngine() }
    val mtEngine: HyMt3Engine by lazy {
        HyMt3Engine().apply {
            glossaryLemmaResolver = GlossaryHitFilter.LemmaResolver { forms ->
                lexiconEngine.findDanishLemmasForFormsSync(forms)
            }
            exonymLookup = GlossaryHitFilter.ExonymLookup { ngrams ->
                danishProperNounSidecar.findMtExonymsSync(ngrams)
            }
        }
    }
    val gtcrnEngine: GtcrnDenoiserEngine by lazy { GtcrnDenoiserEngine() }
    val playbackManager: AudioRoutePlaybackManager by lazy {
        AudioRoutePlaybackManager(
            context = appContext,
            speakerEchoGuardMs = deviceProfile.speakerEchoGuardMs
        )
    }
    val sessionAudioPlayer: SessionAudioPlayer by lazy { SessionAudioPlayer() }

    // Piper TTS 绝不随冷启动加载模型，仅保留懒加载控制器实例
    val piperEngine: PiperTtsEngine by lazy { PiperTtsEngine() }

    // 中英轻量化 ASR 引擎（X-ASR 480ms 流式 + SenseVoice INT8，与丹麦语 ASR 严格互斥懒加载）
    val xAsrEngine: XAsrStreamingEngine by lazy { XAsrStreamingEngine() }
    val senseVoiceEngine: SenseVoiceAsrEngine by lazy { SenseVoiceAsrEngine() }

    // P7 离线多语语义向量引擎（EmbeddingGemma 2 270M Q8_0，冷启动 0 加载，录音切 2 核）
    val gemmaEmbeddingEngine: GemmaEmbeddingEngine by lazy {
        GemmaEmbeddingEngine(
            modelFileProvider = { modelRegistry.resolveEmbeddingGgufFile() },
            isRecordingActiveProvider = {
                val st = dailySessionCoordinator.uiState.value
                st.isRecordingActive && !st.isPaused
            },
            idleThreadsProvider = {
                appPreferences.current().idleMtThreads.coerceIn(2, deviceProfile.maxAuxiliaryThreads)
            },
            idleUnloadMs = deviceProfile.embeddingIdleUnloadMs,
            maxIdleThreads = deviceProfile.maxAuxiliaryThreads,
            onBeforeLoadGuard = {
                val avail = SystemMemoryProbe.readAvailablePhysicalBytes(appContext)
                if (avail in 1L until deviceProfile.embeddingLoadSafeAvailMemBytes) {
                    runCatching { xiaomiOcrEngine.unload() }
                    releaseInactivePiperIfIdle()
                }
            },
            isAllowedToRunProvider = { lease -> engineArbiter.isAllowedForAuxiliary(lease) }
        )
    }

    // P12 离线高精度视觉 OCR 引擎（Xiaomi-OCR-0 0.8B Q5_K_M + libmtmd JNI，冷启动 0 加载，录音互斥）
    val xiaomiOcrEngine: XiaomiOcrEngine by lazy {
        XiaomiOcrEngine(
            modelFileProvider = { modelRegistry.resolveOcrModelFile() },
            mmprojFileProvider = { modelRegistry.resolveOcrMmprojFile() },
            isRecordingActiveProvider = {
                val st = dailySessionCoordinator.uiState.value
                st.isRecordingActive && !st.isPaused
            },
            idleThreadsProvider = {
                appPreferences.current().idleMtThreads.coerceIn(4, deviceProfile.maxAuxiliaryThreads)
            },
            idleUnloadMs = deviceProfile.ocrIdleUnloadMs,
            maxIdleThreads = deviceProfile.maxAuxiliaryThreads,
            onBeforeLoadGuard = {
                val avail = SystemMemoryProbe.readAvailablePhysicalBytes(appContext)
                if (avail in 1L until deviceProfile.ocrLoadSafeAvailMemBytes) {
                    runCatching { gemmaEmbeddingEngine.unload() }
                    releaseInactivePiperIfIdle()
                }
            },
            isAllowedToRunExtraProvider = { lease -> engineArbiter.isAllowedForAuxiliary(lease) }
        )
    }

    private suspend fun releaseInactivePiperIfIdle() {
        val dictSpeaking = dictionaryAudioController.uiState.value.isSpeaking
        val promptSpeaking = dailySessionCoordinator.uiState.value.promptSpeak.isSynthesizingOrPlaying
        if (!dictSpeaking && !promptSpeaking && piperEngine.isLoaded()) {
            runCatching { piperEngine.release() }
        }
    }

    /**
     * 退后台内存回收（仅释放非活跃辅助引擎，绝不中断正在运行的前台录音/听译管线）。
     */
    fun releaseInactiveAuxiliaryEnginesOnBackground() {
        containerScope.launch {
            runCatching { gemmaEmbeddingEngine.unload() }
            runCatching { xiaomiOcrEngine.unload() }
            releaseInactivePiperIfIdle()
        }
    }

    val danishOcrAuxLexicon: DanishOcrAuxLexicon by lazy {
        DanishOcrAuxLexicon(
            fileProvider = { modelRegistry.resolveDictionaryOcrAuxFile() }
        )
    }

    val danishProperNounSidecar: DanishProperNounSidecar by lazy {
        DanishProperNounSidecar(
            coreFileProvider = { modelRegistry.resolveDictionaryProperNounsCoreFile() },
            offAuxFileProvider = { modelRegistry.resolveDictionaryProperNounsOffAuxFile() }
        )
    }

    val danishOcrLexiconSnapper: DanishOcrLexiconSnapper by lazy {
        DanishOcrLexiconSnapper(
            SqliteDanishLexiconLookup(
                engine = lexiconEngine,
                aux = danishOcrAuxLexicon,
                properNouns = danishProperNounSidecar
            )
        )
    }

    val danishVlmOcrPipeline: DanishVlmOcrPipeline by lazy {
        DanishVlmOcrPipeline(
            xiaomiOcrEngine = xiaomiOcrEngine,
            lexiconSnapper = danishOcrLexiconSnapper
        )
    }

    val benchmarkDependencies: BenchmarkDependencies by lazy {
        BenchmarkDependencies(
            registry = modelRegistry,
            vadEngine = vadEngine,
            asrEngine = asrEngine,
            xAsrEngine = xAsrEngine,
            senseVoiceEngine = senseVoiceEngine,
            camppEngine = camppEngine,
            mtEngine = mtEngine,
            piperEngine = piperEngine,
            gemmaEmbeddingEngine = gemmaEmbeddingEngine,
            lexiconEngine = lexiconEngine,
            xiaomiOcrEngine = xiaomiOcrEngine,
            vlmOcrPipeline = danishVlmOcrPipeline,
            engineArbiter = engineArbiter,
            parakeet110mEngine = parakeet110mEngine,
            isMicCaptureDisabled = isMicCaptureDisabled
        )
    }

    val dailySessionCoordinator: DailySessionCoordinator by lazy {
        DailySessionCoordinator(
            context = appContext,
            deps = SessionEngineDependencies(
                registry = modelRegistry,
                preferences = appPreferences,
                repository = sessionRepository,
                vadEngine = vadEngine,
                asrEngine = asrEngine,
                xAsrEngine = xAsrEngine,
                senseVoiceEngine = senseVoiceEngine,
                camppEngine = camppEngine,
                mtEngine = mtEngine,
                piperEngine = piperEngine,
                gtcrnEngine = gtcrnEngine,
                playbackManager = playbackManager,
                deviceProfile = deviceProfile,
                onReleaseAuxiliaryEngines = {
                    gemmaEmbeddingEngine.unload()
                    xiaomiOcrEngine.unload()
                },
                onReleaseOcrEngine = { xiaomiOcrEngine.unload() },
                onRecognizeGlossaryImage = { uri ->
                    danishVlmOcrPipeline.recognizeForGlossary(appContext, uri)
                },
                onSessionStoppedForIndexing = { sid ->
                    sessionSemanticSearchManager.triggerBackgroundIndexing(sid)
                },
                engineArbiter = engineArbiter,
                onActiveSessionChanged = { sid -> activeSessionIdRef.set(sid) },
                parakeet110mEngine = parakeet110mEngine,
                isMicCaptureDisabled = isMicCaptureDisabled
            )
        )
    }

    val audioFileImportRunner: AndroidAudioFileImportRunner by lazy {
        AndroidAudioFileImportRunner(
            context = appContext,
            registry = modelRegistry,
            preferences = appPreferences,
            repository = sessionRepository,
            vadEngine = vadEngine,
            asrEngine = asrEngine,
            parakeet110mEngine = parakeet110mEngine,
            xAsrEngine = xAsrEngine,
            senseVoiceEngine = senseVoiceEngine,
            camppEngine = camppEngine,
            mtEngine = mtEngine,
            engineArbiter = engineArbiter,
            onReleaseAuxiliaryEngines = {
                gemmaEmbeddingEngine.unload()
                xiaomiOcrEngine.unload()
                releaseInactivePiperIfIdle()
            },
            onSessionImported = { sid ->
                sessionSemanticSearchManager.triggerBackgroundIndexing(sid)
            }
        )
    }

    val lexiconEngine: SqliteLexiconEngine by lazy {
        SqliteLexiconEngine(
            context = appContext,
            dbFileProvider = { modelRegistry.resolveDictionaryDbFile() },
            embFileProvider = { modelRegistry.resolveDictionaryEmbeddingFile() }
        )
    }
    val sessionSemanticSearchManager: SessionSemanticSearchManager by lazy {
        SessionSemanticSearchManager(
            repository = sessionRepository,
            embeddingEngine = gemmaEmbeddingEngine,
            isRecordingActiveProvider = {
                val st = dailySessionCoordinator.uiState.value
                st.isRecordingActive && !st.isPaused
            },
            isExclusiveTaskActiveProvider = { engineArbiter.isExclusiveNonLiveActive() }
        )
    }
    val sessionSummaryStore: SessionSummaryStore by lazy {
        SessionSummaryStore(appContext.filesDir)
    }
    val offlineMeetingSummaryCoordinator: OfflineMeetingSummaryCoordinator by lazy {
        OfflineMeetingSummaryCoordinator(
            repository = sessionRepository,
            registry = modelRegistry,
            mtEngine = mtEngine,
            engineArbiter = engineArbiter,
            summaryStore = sessionSummaryStore,
            releaseLiveEngines = { dailySessionCoordinator.releaseAllResidentEngines() },
            threadsProvider = {
                appPreferences.current().idleMtThreads.coerceIn(2, deviceProfile.maxAuxiliaryThreads)
            }
        )
    }
    val wordbookRepository: WordbookRepository by lazy { WordbookRepository(database) }
    val lexiconImporter: LexiconImporter by lazy {
        LexiconImporter(appContext, modelRegistry, lexiconEngine)
    }
    val offlineEnglishTtsPlayer: OfflineEnglishTtsPlayer by lazy {
        OfflineEnglishTtsPlayer(appContext, playbackManager)
    }
    val dictionaryAudioController: DictionaryAudioController by lazy {
        DictionaryAudioController(
            registry = modelRegistry,
            preferences = appPreferences,
            piperEngine = piperEngine,
            englishPlayer = offlineEnglishTtsPlayer,
            routeManager = playbackManager,
            sessionAudioPlayer = sessionAudioPlayer,
            isRecordingProvider = {
                val st = dailySessionCoordinator.uiState.value
                st.isRecordingActive && !st.isPaused
            },
            onMuteAsrChanged = { muted ->
                dailySessionCoordinator.setExternalAsrInputMuted(muted)
            },
            isExclusive7bActive = { engineArbiter.isExclusiveNonLiveActive() }
        )
    }
    val dictionaryAiHelper: DictionaryAiHelper by lazy {
        DictionaryAiHelper(
            mtEngine = mtEngine,
            registry = modelRegistry,
            preferences = appPreferences,
            glossaryDao = database.glossaryDao(),
            isLiveChineseTargetActive = {
                val st = dailySessionCoordinator.uiState.value
                st.isSessionRunning && st.targetLang == SpokenLanguage.ZH
            },
            isRecordingActive = {
                val st = dailySessionCoordinator.uiState.value
                st.isRecordingActive && !st.isPaused
            },
            isExclusiveBlocked = { engineArbiter.isExclusiveNonLiveActive() }
        )
    }
}
