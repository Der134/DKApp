package com.dkapp.benchmark

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.dkapp.asr.CamppSpeakerEngine
import com.dkapp.asr.Parakeet110mFp32AsrEngine
import com.dkapp.asr.PianissimoAsrEngine
import com.dkapp.asr.PiperTtsEngine
import com.dkapp.asr.SenseVoiceAsrEngine
import com.dkapp.asr.SileroVadEngine
import com.dkapp.asr.XAsrStreamingEngine
import com.dkapp.audio.M4aMediaCodecEncoder
import com.dkapp.audio.WavAudioLoader
import com.dkapp.data.export.MemorySnapshot
import com.dkapp.data.export.StressMinuteSnapshot
import com.dkapp.data.export.StressTestConfig
import com.dkapp.data.export.ThermalSnapshot
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.model.ModelSlot
import com.dkapp.dictionary.DanishVlmOcrPipeline
import com.dkapp.dictionary.SqliteLexiconEngine
import com.dkapp.mt.ClockReviewRequired
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.EngineLease
import com.dkapp.mt.EngineOwner
import com.dkapp.mt.GemmaEmbeddingEngine
import com.dkapp.mt.HyMt3Engine
import com.dkapp.mt.HyMt3PromptBuilder
import com.dkapp.mt.MtGlossaryPair
import com.dkapp.mt.NumberReviewRequired
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.TranslationReviewRequired
import com.dkapp.mt.WeekReviewRequired
import com.dkapp.mt.XiaomiOcrEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.ceil

data class BenchmarkDependencies(
    val registry: ModelRegistry,
    val vadEngine: SileroVadEngine,
    val asrEngine: PianissimoAsrEngine,
    val xAsrEngine: XAsrStreamingEngine,
    val senseVoiceEngine: SenseVoiceAsrEngine,
    val camppEngine: CamppSpeakerEngine,
    val mtEngine: HyMt3Engine,
    val piperEngine: PiperTtsEngine,
    val gemmaEmbeddingEngine: GemmaEmbeddingEngine? = null,
    val lexiconEngine: SqliteLexiconEngine? = null,
    val xiaomiOcrEngine: XiaomiOcrEngine? = null,
    val vlmOcrPipeline: DanishVlmOcrPipeline? = null,
    val engineArbiter: EngineExclusiveArbiter = EngineExclusiveArbiter(),
    val parakeet110mEngine: Parakeet110mFp32AsrEngine = Parakeet110mFp32AsrEngine(),
    val isMicCaptureDisabled: Boolean = false
)

interface BenchmarkDependenciesProvider {
    val benchmarkDependencies: BenchmarkDependencies
}

data class StressLiveState(
    val isRunning: Boolean = false,
    val statusMessage: String = "待机（建议先跑完单体体检）",
    val config: StressTestConfig = StressTestConfig(),
    val selectedGgufPath: String? = null,
    val customAudioUri: Uri? = null,
    val customZhEnAudioUri: Uri? = null,
    val elapsedSec: Long = 0L,
    val roundsCompleted: Int = 0,
    val latestMemory: MemorySnapshot? = null,
    val latestThermal: ThermalSnapshot? = null,
    val peakTotalPssKb: Int = 0,
    val peakNativeRssKb: Int = 0,
    val lastAsrMs: Double = 0.0,
    val lastMtTtftMs: Double = 0.0,
    val lastMtTps: Double = 0.0,
    val totalM4aBytes: Long = 0L,
    val minuteSnapshots: List<StressMinuteSnapshot> = emptyList(),
    val errorMessage: String? = null,
    val emptyVadCount: Int = 0,
    val emptyAsrCount: Int = 0,
    val emptyMtCount: Int = 0,
    val mtCompletedCount: Int = 0,
    val encodedAudioMs: Long = 0L,
    val isSyntheticSampleLoop: Boolean = true
)

object StressTestCoordinator {
    private val _state = MutableStateFlow(StressLiveState())
    val state: StateFlow<StressLiveState> = _state.asStateFlow()

    fun updateConfig(transform: (StressTestConfig) -> StressTestConfig) {
        _state.update { it.copy(config = transform(it.config)) }
    }

    fun setSelectedGgufPath(path: String?) {
        _state.update { it.copy(selectedGgufPath = path) }
    }

    fun setCustomAudioUri(uri: Uri?) {
        _state.update { it.copy(customAudioUri = uri) }
    }

    fun setCustomZhEnAudioUri(uri: Uri?) {
        _state.update { it.copy(customZhEnAudioUri = uri) }
    }

    internal fun updateLive(transform: (StressLiveState) -> StressLiveState) {
        _state.update(transform)
    }
}

/**
 * 15 分钟模拟会议并发与温控压测前台服务：
 * - Android 14/15/16 红线：启动时仅传入 FOREGROUND_SERVICE_TYPE_MICROPHONE，严禁传入 MEDIA_PROJECTION。
 * - 串联 VAD -> pianissimo-da ASR -> CAM++ -> Hy-MT3 -> M4A MediaCodec 编码。
 * - 支持运行中动态调节 1-6 核线程数与三级温控降级（SEVERE 时停翻译保 M4A 录盘）。
 */
class MeetingStressTestService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var stressJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopStressAndSelf("已手动停止并发压测")
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val micCaptureDisabled = (application as? BenchmarkDependenciesProvider)
                    ?.benchmarkDependencies?.isMicCaptureDisabled == true
                if (!shouldAllowStressServiceStart(intent.action, micCaptureDisabled)) {
                    StressTestCoordinator.updateLive {
                        it.copy(
                            isRunning = false,
                            errorMessage = "离线无麦克风隔离构建已禁用并发压测服务"
                        )
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
                ensureNotificationChannel()
                val hasMicPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                val notification = buildNotification(
                    if (hasMicPerm) "准备启动 15 分钟模拟会议压测..." else "缺少录音权限，正在停止压测服务"
                )
                if (!hasMicPerm) {
                    runCatching {
                        ServiceCompat.startForeground(
                            this,
                            NOTIFICATION_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                        )
                    }
                    StressTestCoordinator.updateLive {
                        it.copy(isRunning = false, errorMessage = "缺少 RECORD_AUDIO 权限，无法启动麦克风类型前台服务")
                    }
                    runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
                    stopSelf()
                    return START_NOT_STICKY
                }
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
                acquireWakeLock()
                startLoop()
            }
        }
        return START_NOT_STICKY
    }

    private fun startLoop() {
        if (stressJob?.isActive == true) return
        val provider = application as? BenchmarkDependenciesProvider
        if (provider == null) {
            stopStressAndSelf("Application 未实现 BenchmarkDependenciesProvider")
            return
        }
        val deps = provider.benchmarkDependencies
        val lease: EngineLease? = deps.engineArbiter.tryAcquire(EngineOwner.BENCHMARK)
        if (lease == null) {
            StressTestCoordinator.updateLive {
                it.copy(
                    isRunning = false,
                    errorMessage = "实时录音/后台补识别/精校或其他独占任务运行中，拒绝启动并发压测"
                )
            }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        stressJob = serviceScope.launch {
            var encoder: M4aMediaCodecEncoder? = null
            val outM4a = File(cacheDir, "m1_stress_meeting.m4a").apply {
                if (exists()) delete()
            }
            try {
                val initState = StressTestCoordinator.state.value
                val overview = deps.registry.scanOverview(
                    selectedGgufPath = initState.selectedGgufPath
                )
                val asrMode = initState.config.asrEngineMode
                val isZhEnMode = asrMode == "XASR_ZH_EN" || asrMode == "SENSEVOICE_ZH_EN"
                val asrDir = deps.registry.resolveSlotDir(ModelSlot.ASR)
                val da110mDir = deps.registry.resolveSlotDir(ModelSlot.ASR_PARAKEET_110M_FP32)
                val xAsrDir = deps.registry.resolveSlotDir(ModelSlot.ASR_XASR)
                val senseVoiceDir = deps.registry.resolveSlotDir(ModelSlot.ASR_SENSEVOICE)
                val spkDir = deps.registry.resolveSlotDir(ModelSlot.SPEAKER)
                val ggufPath = initState.selectedGgufPath ?: overview.selectedGgufPath
                    ?: error("缺少 Hy-MT3-1.8B GGUF 模型")
                val ggufFile = File(ggufPath)

                val decoded = if (isZhEnMode) {
                    if (initState.customZhEnAudioUri != null) {
                        WavAudioLoader.decodeUriTo16kMono(this@MeetingStressTestService, initState.customZhEnAudioUri)
                    } else {
                        WavAudioLoader.loadMediaFromAsset(this@MeetingStressTestService, "benchmark/sample_r2t2_zh_en.m4a")
                    }
                } else {
                    if (initState.customAudioUri != null) {
                        WavAudioLoader.decodeUriTo16kMono(this@MeetingStressTestService, initState.customAudioUri)
                    } else {
                        WavAudioLoader.loadFromAsset(this@MeetingStressTestService, "benchmark/sample_da_speech.wav")
                    }
                }

                // 强制卸载懒加载的 Piper TTS 与非当前激活的 ASR 引擎（严格四选一互斥，严禁双 ASR 同驻）
                deps.piperEngine.release()
                when (asrMode) {
                    "PARAKEET_110M_DA_FP32" -> {
                        deps.asrEngine.release()
                        deps.xAsrEngine.release()
                        deps.senseVoiceEngine.release()
                    }
                    "XASR_ZH_EN" -> {
                        deps.asrEngine.release()
                        deps.parakeet110mEngine.release()
                        deps.senseVoiceEngine.release()
                    }
                    "SENSEVOICE_ZH_EN" -> {
                        deps.asrEngine.release()
                        deps.parakeet110mEngine.release()
                        deps.xAsrEngine.release()
                    }
                    else -> {
                        deps.parakeet110mEngine.release()
                        deps.xAsrEngine.release()
                        deps.senseVoiceEngine.release()
                    }
                }

                StressTestCoordinator.updateLive {
                    it.copy(
                        isRunning = true,
                        errorMessage = null,
                        elapsedSec = 0L,
                        roundsCompleted = 0,
                        peakTotalPssKb = 0,
                        peakNativeRssKb = 0,
                        totalM4aBytes = 0L,
                        minuteSnapshots = emptyList(),
                        emptyVadCount = 0,
                        emptyAsrCount = 0,
                        emptyMtCount = 0,
                        mtCompletedCount = 0,
                        encodedAudioMs = 0L,
                        isSyntheticSampleLoop = true,
                        statusMessage = when (asrMode) {
                            "PARAKEET_110M_DA_FP32" -> "循环样本压测(非真采集)：加载 VAD / Parakeet-110M FP32 / CAM++ / Hy-MT3 引擎中..."
                            "XASR_ZH_EN" -> "循环样本压测(非真采集)：加载 VAD / X-ASR 480ms / Hy-MT3 引擎中..."
                            "SENSEVOICE_ZH_EN" -> "循环样本压测(非真采集)：加载 VAD / SenseVoice INT8 / Hy-MT3 引擎中..."
                            else -> "循环样本压测(非真采集)：加载 VAD / pianissimo-da / CAM++ / Hy-MT3 引擎中..."
                        }
                    )
                }

                deps.vadEngine.load(assets)
                when (asrMode) {
                    "PARAKEET_110M_DA_FP32" -> deps.parakeet110mEngine.load(da110mDir, initState.config.asrThreads)
                    "XASR_ZH_EN" -> deps.xAsrEngine.load(xAsrDir, initState.config.asrThreads)
                    "SENSEVOICE_ZH_EN" -> deps.senseVoiceEngine.load(senseVoiceDir, "auto", initState.config.asrThreads)
                    else -> deps.asrEngine.load(asrDir, initState.config.asrThreads)
                }
                if (initState.config.enableSpeakerEmbedding && deps.registry.scanOverview().slotStatuses.first { it.slot == ModelSlot.SPEAKER }.ready) {
                    deps.camppEngine.load(spkDir, initState.config.camppThreads)
                }
                deps.mtEngine.load(ggufFile, nCtx = 2048, nThreads = initState.config.mtThreads)
                val glossary = if (isZhEnMode) {
                    emptyList()
                } else {
                    listOf(
                        MtGlossaryPair("Øresundsbroen", "厄勒海峡大桥"),
                        MtGlossaryPair("København", "哥本哈根")
                    )
                }
                if (StressTestCoordinator.state.value.config.enableM4aEncoding) {
                    encoder = M4aMediaCodecEncoder(outM4a, sampleRate = 16_000, bitRate = 32_000).apply {
                        start()
                    }
                }

                val targetSec = (initState.config.targetMinutes.coerceIn(1, 30)) * 60L
                val tStartMs = System.currentTimeMillis()
                val sampleRateHz = decoded.sampleRate.coerceAtLeast(1)
                var lastMinuteCommitted = 0
                var rounds = 0
                var lastEffectiveAsrThreads = initState.config.asrThreads
                var lastEffectiveMtThreads = initState.config.mtThreads
                var encodedSamplesTotal = 0L
                var totalVadSegments = 0
                var totalEmptyVad = 0
                var totalEmptyAsr = 0
                var totalEmptyMt = 0
                var totalMtOk = 0
                var totalWeekReviews = 0
                var totalNumberReviews = 0
                var totalClockReviews = 0
                var totalThermalThrottled = 0
                var sawSevereThermal = false
                var recoveredFromSevereThermal = false

                val minuteAsrMs = mutableListOf<Double>()
                val minuteAsrRtf = mutableListOf<Double>()
                val minuteMtTtft = mutableListOf<Double>()
                val minuteCallbacks = mutableListOf<Double>()
                var minuteCacheHits = 0
                val minuteMtTps = mutableListOf<Double>()
                var minPeakPss = 0
                var minPeakRss = 0
                var minThrottled = false
                var minuteWeekReviews = 0
                var minuteClockReviews = 0
                var minuteMtOk = 0
                var minuteEmptyVad = 0
                var minuteEmptyAsr = 0
                var minuteEmptyMt = 0
                var minuteVadSegments = 0

                while (true) {
                    ensureActive()
                    val live = StressTestCoordinator.state.value
                    val cfg = live.config
                    val elapsedSec = (System.currentTimeMillis() - tStartMs) / 1000L
                    if (elapsedSec >= targetSec) break

                    val thermal = SystemTelemetryCollector.sampleThermal(this@MeetingStressTestService)
                    val isSevereThermal = SystemTelemetryCollector.isThermalSevereOrAbove(thermal.thermalStatus)
                    if (isSevereThermal) {
                        sawSevereThermal = true
                    } else if (sawSevereThermal) {
                        recoveredFromSevereThermal = true
                    }

                    // 动态应用 MT 核数（息屏模拟或温度 >= LIGHT 降核保护）
                    val effectiveMtThreads = when {
                        cfg.simulateScreenOffThrottle -> cfg.mtThreads.coerceAtMost(2)
                        else -> cfg.mtThreads
                    }
                    lastEffectiveAsrThreads = cfg.asrThreads
                    lastEffectiveMtThreads = effectiveMtThreads
                    deps.mtEngine.setThreads(effectiveMtThreads)

                    // 1. M4A 实时硬件编码写入（仅循环样本写入，不等同连续真实采集）
                    encoder?.let {
                        it.writeFloatSamples(decoded.samples)
                        encodedSamplesTotal += decoded.samples.size.toLong()
                    }

                    // 2. Silero VAD 切分：保留全部人声分段（含尾段）；空检时不回退整段冒充语音
                    val vadOut = deps.vadEngine.detectSegments(assets, decoded.samples, sampleRateHz)
                    val speechSegments = selectStressSpeechSegments(vadOut.segments.map { it.samples })
                    var roundAsrMs = 0.0
                    var roundSpeechDurMs = 0L
                    var mtTtft = 0.0
                    var mtTps = 0.0
                    val activeAsrThreads = cfg.asrThreads

                    if (speechSegments.isEmpty()) {
                        minuteEmptyVad++
                        totalEmptyVad++
                        if (isSevereThermal) {
                            minThrottled = true
                            totalThermalThrottled++
                        }
                    } else {
                        minuteVadSegments += speechSegments.size
                        totalVadSegments += speechSegments.size
                        for (speechSamples in speechSegments) {
                            // 3 & 4. 按选定 ASR 引擎逐段执行识别（严格三选一互斥执行，覆盖尾段）
                            val segDurMs = (speechSamples.size * 1000L) / sampleRateHz.toLong()
                            var segAsrMs = 0.0
                            var recognizedText = ""

                            when (asrMode) {
                                "XASR_ZH_EN" -> {
                                    val tAsr0 = System.nanoTime()
                                    deps.xAsrEngine.startStream()
                                    val stepSamples = ((160 * sampleRateHz) / 1000).coerceAtLeast(1280)
                                    var offset = 0
                                    var lastFull = ""
                                    while (offset < speechSamples.size) {
                                        val end = (offset + stepSamples).coerceAtMost(speechSamples.size)
                                        val slice = speechSamples.copyOfRange(offset, end)
                                        val step = deps.xAsrEngine.feedChunk(slice, sampleRateHz)
                                        if (step.fullText.isNotBlank()) lastFull = step.fullText
                                        offset = end
                                    }
                                    val fin = deps.xAsrEngine.finishStream(sampleRateHz)
                                    if (fin.fullText.isNotBlank()) lastFull = fin.fullText
                                    segAsrMs = (System.nanoTime() - tAsr0) / 1_000_000.0
                                    recognizedText = lastFull
                                }
                                "PARAKEET_110M_DA_FP32" -> {
                                    if (cfg.enablePreviewReDecode && !cfg.simulateScreenOffThrottle && speechSamples.size > 24_000) {
                                        deps.parakeet110mEngine.decode(da110mDir, speechSamples.copyOf(24_000), sampleRateHz, cfg.asrThreads)
                                    }
                                    val asrOut = deps.parakeet110mEngine.decode(da110mDir, speechSamples, sampleRateHz, cfg.asrThreads)
                                    segAsrMs = asrOut.decodeMs
                                    recognizedText = asrOut.text
                                }
                                "SENSEVOICE_ZH_EN" -> {
                                    if (cfg.enablePreviewReDecode && !cfg.simulateScreenOffThrottle && speechSamples.size > 24_000) {
                                        deps.senseVoiceEngine.decode(senseVoiceDir, speechSamples.copyOf(24_000), "auto", sampleRateHz, cfg.asrThreads)
                                    }
                                    val asrOut = deps.senseVoiceEngine.decode(senseVoiceDir, speechSamples, "auto", sampleRateHz, cfg.asrThreads)
                                    segAsrMs = asrOut.decodeMs
                                    recognizedText = asrOut.text
                                }
                                else -> {
                                    if (cfg.enablePreviewReDecode && !cfg.simulateScreenOffThrottle && speechSamples.size > 24_000) {
                                        deps.asrEngine.decode(asrDir, speechSamples.copyOf(24_000), sampleRateHz, cfg.asrThreads)
                                    }
                                    val asrOut = deps.asrEngine.decode(asrDir, speechSamples, sampleRateHz, cfg.asrThreads)
                                    segAsrMs = asrOut.decodeMs
                                    recognizedText = asrOut.text
                                }
                            }
                            roundAsrMs += segAsrMs
                            roundSpeechDurMs += segDurMs

                            // 5. CAM++ 声纹特征提取（非息屏模拟态）
                            if (cfg.enableSpeakerEmbedding && !cfg.simulateScreenOffThrottle &&
                                CamppSpeakerEngine.resolveModelFile(spkDir) != null
                            ) {
                                deps.camppEngine.extractEmbedding(spkDir, speechSamples, sampleRateHz, cfg.camppThreads)
                            }

                            // 6. Hy-MT3 翻译（禁止备用句代填；空识别或严重温控时显式跳过并计数）
                            when (decideStressMtAction(recognizedText, isSevereThermal)) {
                                StressMtAction.SKIP_THERMAL_SEVERE -> {
                                    minThrottled = true
                                    totalThermalThrottled++
                                }
                                StressMtAction.SKIP_EMPTY_ASR -> {
                                    minuteEmptyAsr++
                                    totalEmptyAsr++
                                }
                                StressMtAction.RUN -> {
                                    val src = recognizedText.trim()
                                    val sourceLangForRound: SpokenLanguage
                                    val targetLangForRound: String
                                    val useWarmCache: Boolean
                                    if (isZhEnMode) {
                                        val hasCjk = src.any { it.code in 0x4E00..0x9FFF }
                                        if (hasCjk) {
                                            sourceLangForRound = SpokenLanguage.ZH
                                            targetLangForRound = HyMt3PromptBuilder.TARGET_ENGLISH
                                            useWarmCache = true
                                        } else {
                                            sourceLangForRound = SpokenLanguage.EN
                                            targetLangForRound = HyMt3PromptBuilder.TARGET_CHINESE
                                            useWarmCache = false
                                        }
                                    } else {
                                        sourceLangForRound = SpokenLanguage.DA
                                        targetLangForRound = HyMt3PromptBuilder.TARGET_CHINESE
                                        useWarmCache = true
                                    }
                                    try {
                                        val mtOut = deps.mtEngine.translate(
                                            sourceText = src,
                                            targetLang = targetLangForRound,
                                            sourceLang = sourceLangForRound,
                                            glossary = glossary,
                                            usePrefixCache = useWarmCache,
                                            cacheSessionId = "stress:$tStartMs",
                                                onTokenStream = {},
                                            maxTokens = 160
                                        )
                                        if (mtOut.translatedText.isBlank()) {
                                            minuteEmptyMt++
                                            totalEmptyMt++
                                        } else {
                                            mtTtft = mtOut.ttftMs
                                            mtTps = mtOut.tokensPerSec
                                            mtOut.firstCallbackMs?.let { minuteCallbacks.add(it) }
                                        if (mtOut.usedPrefixCache) minuteCacheHits++
                                        minuteMtTtft += mtTtft
                                            minuteMtTps += mtTps
                                            minuteMtOk++
                                            totalMtOk++
                                        }
                                    } catch (e: TranslationReviewRequired) {
                                        when (e) {
                                            is ClockReviewRequired -> {
                                                minuteClockReviews++
                                                totalClockReviews++
                                            }
                                            is WeekReviewRequired -> {
                                                minuteWeekReviews++
                                                totalWeekReviews++
                                            }
                                            is NumberReviewRequired -> {
                                                totalNumberReviews++
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        val roundAsrRtf = if (roundSpeechDurMs > 0L) roundAsrMs / roundSpeechDurMs.toDouble() else 0.0
                        minuteAsrMs += roundAsrMs
                        minuteAsrRtf += roundAsrRtf
                    }

                    rounds++
                    val mem = SystemTelemetryCollector.sampleMemory()
                    minPeakPss = maxOf(minPeakPss, mem.totalPssKb)
                    minPeakRss = maxOf(minPeakRss, mem.vmRssKb)

                    val curElapsed = (System.currentTimeMillis() - tStartMs) / 1000L
                    val curMin = (curElapsed / 60L).toInt()
                    val m4aSize = if (encoder != null && outM4a.exists()) outM4a.length() else 0L
                    val encodedAudioMs = (encodedSamplesTotal * 1000L) / sampleRateHz.toLong()

                    val newSnapshots = if (curMin > lastMinuteCommitted && (minuteAsrMs.isNotEmpty() || minuteEmptyVad > 0)) {
                        lastMinuteCommitted = curMin
                        val snap = StressMinuteSnapshot(
                            minuteIndex = curMin,
                            elapsedSec = curElapsed,
                            roundsCompleted = rounds,
                            asrThreads = activeAsrThreads,
                            mtThreads = effectiveMtThreads,
                            asrP50Ms = percentile(minuteAsrMs, 0.50),
                            asrP95Ms = percentile(minuteAsrMs, 0.95),
                            asrAvgRtf = if (minuteAsrRtf.isEmpty()) 0.0 else minuteAsrRtf.average(),
                            mtAvgTtftMs = if (minuteMtTtft.isEmpty()) 0.0 else minuteMtTtft.average(),
                            mtAvgTps = if (minuteMtTps.isEmpty()) 0.0 else minuteMtTps.average(),
                            totalPssPeakKb = minPeakPss,
                            nativeRssPeakKb = minPeakRss,
                            batteryTempC = thermal.batteryTempC,
                            thermalStatusLabel = thermal.thermalStatusLabel,
                            batteryLevelPct = thermal.batteryLevelPct,
                            weekReviewCount = minuteWeekReviews,
                            clockReviewCount = minuteClockReviews,
                            thermalThrottled = minThrottled,
                            simulatedScreenOff = cfg.simulateScreenOffThrottle,
                            mtCompletedCount = minuteMtOk,
                            mtAvgFirstCallbackMs = minuteCallbacks.takeIf { it.isNotEmpty() }?.average(),
                            mtCacheHitCount = minuteCacheHits,
                            emptyVadCount = minuteEmptyVad,
                            emptyAsrCount = minuteEmptyAsr,
                            emptyMtCount = minuteEmptyMt,
                            vadSegmentCount = minuteVadSegments,
                            isSyntheticSampleLoop = true
                        )
                        minuteAsrMs.clear()
                        minuteAsrRtf.clear()
                        minuteMtTtft.clear()
                        minuteCallbacks.clear()
                        minuteCacheHits = 0
                        minuteMtTps.clear()
                        minuteWeekReviews = 0
                        minuteClockReviews = 0
                        minuteMtOk = 0
                        minuteEmptyVad = 0
                        minuteEmptyAsr = 0
                        minuteEmptyMt = 0
                        minuteVadSegments = 0
                        minPeakPss = 0
                        minPeakRss = 0
                        minThrottled = false
                        live.minuteSnapshots + snap
                    } else {
                        live.minuteSnapshots
                    }

                    val engineTag = when (asrMode) {
                        "PARAKEET_110M_DA_FP32" -> "DA-110M"
                        "XASR_ZH_EN" -> "X-ASR"
                        "SENSEVOICE_ZH_EN" -> "SenseVoice"
                        else -> "DA"
                    }
                    val statusText = buildString {
                        append("循环样本压测(非真采集) ${curElapsed / 60}m${curElapsed % 60}s / ${cfg.targetMinutes}m")
                        append(" · $engineTag/MT=${activeAsrThreads}/${effectiveMtThreads}核")
                        append(" · 有效译文$totalMtOk/空VAD$totalEmptyVad/空ASR$totalEmptyAsr/空MT$totalEmptyMt")
                        append(" · 温度 ${"%.1f".format(thermal.batteryTempC)}°C (${thermal.thermalStatusLabel})")
                    }

                    StressTestCoordinator.updateLive { state ->
                        state.copy(
                            elapsedSec = curElapsed,
                            roundsCompleted = rounds,
                            latestMemory = mem,
                            latestThermal = thermal,
                            peakTotalPssKb = maxOf(state.peakTotalPssKb, mem.totalPssKb),
                            peakNativeRssKb = maxOf(state.peakNativeRssKb, mem.vmRssKb),
                            lastAsrMs = roundAsrMs,
                            lastMtTtftMs = mtTtft,
                            lastMtTps = mtTps,
                            totalM4aBytes = m4aSize,
                            minuteSnapshots = newSnapshots,
                            emptyVadCount = totalEmptyVad,
                            emptyAsrCount = totalEmptyAsr,
                            emptyMtCount = totalEmptyMt,
                            mtCompletedCount = totalMtOk,
                            encodedAudioMs = encodedAudioMs,
                            isSyntheticSampleLoop = true,
                            statusMessage = statusText
                        )
                    }
                    updateNotification(statusText)

                    // 模拟真实会议句间呼吸间隙，避免无意义空转 100% CPU
                    delay(350L)
                }

                // 结束前若最后一分钟不足 60s 但有采集数据（含空 VAD），补记末条快照
                val finalState = StressTestCoordinator.state.value
                if (minuteAsrMs.isNotEmpty() || minuteEmptyVad > 0) {
                    val thermal = SystemTelemetryCollector.sampleThermal(this@MeetingStressTestService)
                    val finalSnap = StressMinuteSnapshot(
                        minuteIndex = finalState.minuteSnapshots.size + 1,
                        elapsedSec = (System.currentTimeMillis() - tStartMs) / 1000L,
                        roundsCompleted = rounds,
                        asrThreads = lastEffectiveAsrThreads,
                        mtThreads = lastEffectiveMtThreads,
                        asrP50Ms = percentile(minuteAsrMs, 0.50),
                        asrP95Ms = percentile(minuteAsrMs, 0.95),
                        asrAvgRtf = if (minuteAsrRtf.isEmpty()) 0.0 else minuteAsrRtf.average(),
                        mtAvgTtftMs = if (minuteMtTtft.isEmpty()) 0.0 else minuteMtTtft.average(),
                        mtAvgTps = if (minuteMtTps.isEmpty()) 0.0 else minuteMtTps.average(),
                        totalPssPeakKb = minPeakPss,
                        nativeRssPeakKb = minPeakRss,
                        batteryTempC = thermal.batteryTempC,
                        thermalStatusLabel = thermal.thermalStatusLabel,
                        batteryLevelPct = thermal.batteryLevelPct,
                        weekReviewCount = minuteWeekReviews,
                        clockReviewCount = minuteClockReviews,
                        thermalThrottled = minThrottled,
                        simulatedScreenOff = finalState.config.simulateScreenOffThrottle,
                        mtCompletedCount = minuteMtOk,
                            mtAvgFirstCallbackMs = minuteCallbacks.takeIf { it.isNotEmpty() }?.average(),
                            mtCacheHitCount = minuteCacheHits,
                        emptyVadCount = minuteEmptyVad,
                        emptyAsrCount = minuteEmptyAsr,
                        emptyMtCount = minuteEmptyMt,
                        vadSegmentCount = minuteVadSegments,
                        isSyntheticSampleLoop = true
                    )
                    StressTestCoordinator.updateLive {
                        it.copy(minuteSnapshots = it.minuteSnapshots + finalSnap)
                    }
                }

                val completedEncoder = encoder
                encoder = null
                completedEncoder?.close()
                ensureActive()
                val finalM4aBytes = if (completedEncoder != null) outM4a.length() else 0L
                val totalElapsedSec = (System.currentTimeMillis() - tStartMs) / 1000L
                val finalEncodedAudioMs = (encodedSamplesTotal * 1000L) / sampleRateHz.toLong()
                val thermalNote = if (sawSevereThermal) {
                    "温控SEVERE触发=${totalThermalThrottled}段/恢复=${recoveredFromSevereThermal}"
                } else {
                    "温控SEVERE未触发(恢复路径未实测)"
                }
                val noValidOutput = totalMtOk == 0
                StressTestCoordinator.updateLive {
                    it.copy(
                        isRunning = false,
                        totalM4aBytes = finalM4aBytes,
                        emptyVadCount = totalEmptyVad,
                        emptyAsrCount = totalEmptyAsr,
                        emptyMtCount = totalEmptyMt,
                        mtCompletedCount = totalMtOk,
                        encodedAudioMs = finalEncodedAudioMs,
                        isSyntheticSampleLoop = true,
                        errorMessage = if (noValidOutput) {
                            "循环样本压测未产出有效译文（空VAD=$totalEmptyVad, 空ASR=$totalEmptyAsr, 空MT=$totalEmptyMt, 热降级=$totalThermalThrottled, 周次待核=$totalWeekReviews, 钟点待核=$totalClockReviews, 数字待核=$totalNumberReviews）"
                        } else {
                            null
                        },
                        statusMessage = "循环样本压测结束(非连续真录音): 耗时 ${totalElapsedSec}s · 轮次 $rounds · 分段 $totalVadSegments · 有效译文 $totalMtOk · 空VAD $totalEmptyVad · 空ASR $totalEmptyAsr · 空MT $totalEmptyMt · 周次待核 $totalWeekReviews · 钟点待核 $totalClockReviews · 数字待核 $totalNumberReviews · 编码音频 ${finalEncodedAudioMs / 1000}s · $thermalNote"
                    )
                }
            } catch (t: Throwable) {
                val closeError = runCatching { encoder?.close() }.exceptionOrNull()
                closeError?.let(t::addSuppressed)
                val failure = if (t is CancellationException) closeError else t
                if (failure != null) android.util.Log.e("MeetingStress", "并发压测中断", t)
                StressTestCoordinator.updateLive {
                    it.copy(
                        isRunning = false,
                        totalM4aBytes = 0L,
                        errorMessage = failure?.let { err -> err.message ?: err.javaClass.simpleName },
                        statusMessage = if (failure == null) "并发压测已取消" else "并发压测中断"
                    )
                }
                if (t is CancellationException) throw t
            } finally {
                withContext(NonCancellable) {
                    deps.engineArbiter.release(lease)
                }
                releaseWakeLock()
                ServiceCompat.stopForeground(this@MeetingStressTestService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }.also { j -> j.invokeOnCompletion { deps.engineArbiter.release(lease) } }
    }

    private fun stopStressAndSelf(reason: String) {
        stressJob?.cancel()
        stressJob = null
        releaseWakeLock()
        StressTestCoordinator.updateLive {
            it.copy(isRunning = false, totalM4aBytes = 0L, statusMessage = reason)
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun percentile(values: List<Double>, q: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val idx = (ceil(q * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DKApp:M1StressWakeLock").apply {
            acquire(45 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "DKApp M1 并发跑分压测",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
    }

    private fun buildNotification(content: String): Notification {
        val stopIntent = Intent(this, MeetingStressTestService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("DKApp Benchmark Lab 压测运行中")
            .setContentText(content)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "停止压测", stopPi)
            .build()
    }

    private fun updateNotification(content: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(content))
    }

    override fun onDestroy() {
        stressJob?.cancel()
        serviceScope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.dkapp.benchmark.ACTION_START_STRESS"
        const val ACTION_STOP = "com.dkapp.benchmark.ACTION_STOP_STRESS"
        private const val CHANNEL_ID = "dkapp_m1_stress_channel"
        private const val NOTIFICATION_ID = 9001

        fun start(context: Context) {
            val micCaptureDisabled = (context.applicationContext as? BenchmarkDependenciesProvider)
                ?.benchmarkDependencies?.isMicCaptureDisabled == true
            if (!shouldAllowStressServiceStart(ACTION_START, micCaptureDisabled)) return
            val intent = Intent(context, MeetingStressTestService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, MeetingStressTestService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}

internal enum class StressMtAction {
    RUN,
    SKIP_EMPTY_ASR,
    SKIP_THERMAL_SEVERE
}

internal fun decideStressMtAction(
    recognizedText: String,
    isSevereThermal: Boolean
): StressMtAction = when {
    isSevereThermal -> StressMtAction.SKIP_THERMAL_SEVERE
    recognizedText.isBlank() -> StressMtAction.SKIP_EMPTY_ASR
    else -> StressMtAction.RUN
}

internal fun selectStressSpeechSegments(vadSegments: List<FloatArray>): List<FloatArray> =
    vadSegments.filter { it.isNotEmpty() }

internal fun shouldAllowStressServiceStart(
    action: String?,
    micCaptureDisabled: Boolean
): Boolean = action == MeetingStressTestService.ACTION_START && !micCaptureDisabled
