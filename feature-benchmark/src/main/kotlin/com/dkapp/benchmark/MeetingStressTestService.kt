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
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.EngineLease
import com.dkapp.mt.EngineOwner
import com.dkapp.mt.GemmaEmbeddingEngine
import com.dkapp.mt.HyMt3Engine
import com.dkapp.mt.HyMt3PromptBuilder
import com.dkapp.mt.MtGlossaryPair
import com.dkapp.mt.SpokenLanguage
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
import kotlinx.coroutines.isActive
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
    val engineArbiter: EngineExclusiveArbiter = EngineExclusiveArbiter()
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
    val errorMessage: String? = null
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

                // 强制卸载懒加载的 Piper TTS 与非当前激活的 ASR 引擎（严格三选一互斥，严禁双 ASR 同驻）
                deps.piperEngine.release()
                when (asrMode) {
                    "XASR_ZH_EN" -> {
                        deps.asrEngine.release()
                        deps.senseVoiceEngine.release()
                    }
                    "SENSEVOICE_ZH_EN" -> {
                        deps.asrEngine.release()
                        deps.xAsrEngine.release()
                    }
                    else -> {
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
                        statusMessage = when (asrMode) {
                            "XASR_ZH_EN" -> "加载 VAD / X-ASR 480ms / Hy-MT3 引擎中..."
                            "SENSEVOICE_ZH_EN" -> "加载 VAD / SenseVoice INT8 / Hy-MT3 引擎中..."
                            else -> "加载 VAD / pianissimo-da / CAM++ / Hy-MT3 引擎中..."
                        }
                    )
                }

                deps.vadEngine.load(assets)
                when (asrMode) {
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
                val stressWarmupTarget = if (isZhEnMode) {
                    HyMt3PromptBuilder.TARGET_ENGLISH
                } else {
                    HyMt3PromptBuilder.TARGET_CHINESE
                }
                deps.mtEngine.warmupPrefix(stressWarmupTarget, glossary)

                if (initState.config.enableM4aEncoding) {
                    encoder = M4aMediaCodecEncoder(outM4a, sampleRate = 16_000, bitRate = 32_000).apply {
                        start()
                    }
                }

                val targetSec = (initState.config.targetMinutes.coerceIn(1, 30)) * 60L
                val tStartMs = System.currentTimeMillis()
                var lastMinuteCommitted = 0
                var rounds = 0

                val minuteAsrMs = mutableListOf<Double>()
                val minuteAsrRtf = mutableListOf<Double>()
                val minuteMtTtft = mutableListOf<Double>()
                val minuteMtTps = mutableListOf<Double>()
                var minPeakPss = 0
                var minPeakRss = 0
                var minThrottled = false

                val fallbackSentences = listOf(
                    "Vi mødes klokken halv fire i uge 42 ved Øresundsbroen.",
                    "Budgettet er på halvfems tusind kroner for første fase i København.",
                    "Kan vi bekræfte levering fem i halv fem på torsdag?"
                )

                while (isActive) {
                    val live = StressTestCoordinator.state.value
                    val cfg = live.config
                    val elapsedSec = (System.currentTimeMillis() - tStartMs) / 1000L
                    if (elapsedSec >= targetSec) break

                    val thermal = SystemTelemetryCollector.sampleThermal(this@MeetingStressTestService)
                    val isSevereThermal = SystemTelemetryCollector.isThermalSevereOrAbove(thermal.thermalStatus)

                    // 动态应用 MT 核数（息屏模拟或温度 >= LIGHT 降核保护）
                    val effectiveMtThreads = when {
                        cfg.simulateScreenOffThrottle -> cfg.mtThreads.coerceAtMost(2)
                        else -> cfg.mtThreads
                    }
                    deps.mtEngine.setThreads(effectiveMtThreads)

                    // 1. M4A 实时硬件编码写入
                    if (cfg.enableM4aEncoding) {
                        encoder?.writeFloatSamples(decoded.samples)
                    }

                    // 2. Silero VAD 切分
                    val vadOut = deps.vadEngine.detectSegments(assets, decoded.samples, decoded.sampleRate)
                    val speechSamples = vadOut.segments.firstOrNull()?.samples ?: decoded.samples

                    // 3 & 4. 按选定 ASR 引擎执行识别（严格三选一互斥执行）
                    val speechDurMs = (speechSamples.size * 1000L) / 16_000L
                    var roundAsrMs = 0.0
                    var roundAsrRtf = 0.0
                    var recognizedText = ""
                    val activeAsrThreads = cfg.asrThreads

                    when (asrMode) {
                        "XASR_ZH_EN" -> {
                            val tAsr0 = System.nanoTime()
                            deps.xAsrEngine.startStream()
                            val stepSamples = 2560 // 160ms @ 16kHz
                            var offset = 0
                            var lastFull = ""
                            while (offset < speechSamples.size) {
                                val end = (offset + stepSamples).coerceAtMost(speechSamples.size)
                                val slice = speechSamples.copyOfRange(offset, end)
                                val step = deps.xAsrEngine.feedChunk(slice, 16_000)
                                if (step.fullText.isNotBlank()) lastFull = step.fullText
                                offset = end
                            }
                            val fin = deps.xAsrEngine.finishStream(16_000)
                            if (fin.fullText.isNotBlank()) lastFull = fin.fullText
                            roundAsrMs = (System.nanoTime() - tAsr0) / 1_000_000.0
                            roundAsrRtf = if (speechDurMs > 0L) roundAsrMs / speechDurMs.toDouble() else 0.0
                            recognizedText = lastFull
                        }
                        "SENSEVOICE_ZH_EN" -> {
                            if (cfg.enablePreviewReDecode && !cfg.simulateScreenOffThrottle && speechSamples.size > 24_000) {
                                deps.senseVoiceEngine.decode(senseVoiceDir, speechSamples.copyOf(24_000), "auto", 16_000, cfg.asrThreads)
                            }
                            val asrOut = deps.senseVoiceEngine.decode(senseVoiceDir, speechSamples, "auto", 16_000, cfg.asrThreads)
                            roundAsrMs = asrOut.decodeMs
                            roundAsrRtf = asrOut.rtf
                            recognizedText = asrOut.text
                        }
                        else -> {
                            if (cfg.enablePreviewReDecode && !cfg.simulateScreenOffThrottle && speechSamples.size > 24_000) {
                                deps.asrEngine.decode(asrDir, speechSamples.copyOf(24_000), 16_000, cfg.asrThreads)
                            }
                            val asrOut = deps.asrEngine.decode(asrDir, speechSamples, 16_000, cfg.asrThreads)
                            roundAsrMs = asrOut.decodeMs
                            roundAsrRtf = asrOut.rtf
                            recognizedText = asrOut.text
                        }
                    }
                    minuteAsrMs += roundAsrMs
                    minuteAsrRtf += roundAsrRtf

                    // 5. CAM++ 声纹特征提取（非息屏模拟态）
                    if (cfg.enableSpeakerEmbedding && !cfg.simulateScreenOffThrottle &&
                        CamppSpeakerEngine.resolveModelFile(spkDir) != null
                    ) {
                        deps.camppEngine.extractEmbedding(spkDir, speechSamples, 16_000, cfg.camppThreads)
                    }

                    // 6. Hy-MT3 翻译（THERMAL_STATUS_SEVERE 时三级温控降级：跳过翻译保底录音）
                    var mtTtft = 0.0
                    var mtTps = 0.0
                    if (!isSevereThermal) {
                        val fallbackText = if (isZhEnMode) {
                            "Hello everyone, today we are testing real-time bilingual speech recognition with Hy-MT3."
                        } else {
                            fallbackSentences[rounds % fallbackSentences.size]
                        }
                        val src = recognizedText.ifBlank { fallbackText }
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
                        val mtOut = deps.mtEngine.translate(
                            sourceText = src,
                            targetLang = targetLangForRound,
                            sourceLang = sourceLangForRound,
                            glossary = glossary,
                            usePrefixCache = useWarmCache,
                            maxTokens = 160
                        )
                        mtTtft = mtOut.ttftMs
                        mtTps = mtOut.tokensPerSec
                        minuteMtTtft += mtTtft
                        minuteMtTps += mtTps
                    } else {
                        minThrottled = true
                    }

                    rounds++
                    val mem = SystemTelemetryCollector.sampleMemory()
                    minPeakPss = maxOf(minPeakPss, mem.totalPssKb)
                    minPeakRss = maxOf(minPeakRss, mem.vmRssKb)

                    val curElapsed = (System.currentTimeMillis() - tStartMs) / 1000L
                    val curMin = (curElapsed / 60L).toInt()
                    val m4aSize = if (outM4a.exists()) outM4a.length() else 0L

                    val newSnapshots = if (curMin > lastMinuteCommitted && minuteAsrMs.isNotEmpty()) {
                        lastMinuteCommitted = curMin
                        val snap = StressMinuteSnapshot(
                            minuteIndex = curMin,
                            elapsedSec = curElapsed,
                            roundsCompleted = rounds,
                            asrThreads = activeAsrThreads,
                            mtThreads = effectiveMtThreads,
                            asrP50Ms = percentile(minuteAsrMs, 0.50),
                            asrP95Ms = percentile(minuteAsrMs, 0.95),
                            asrAvgRtf = minuteAsrRtf.average(),
                            mtAvgTtftMs = if (minuteMtTtft.isEmpty()) 0.0 else minuteMtTtft.average(),
                            mtAvgTps = if (minuteMtTps.isEmpty()) 0.0 else minuteMtTps.average(),
                            totalPssPeakKb = minPeakPss,
                            nativeRssPeakKb = minPeakRss,
                            batteryTempC = thermal.batteryTempC,
                            thermalStatusLabel = thermal.thermalStatusLabel,
                            batteryLevelPct = thermal.batteryLevelPct,
                            thermalThrottled = minThrottled,
                            simulatedScreenOff = cfg.simulateScreenOffThrottle
                        )
                        minuteAsrMs.clear()
                        minuteAsrRtf.clear()
                        minuteMtTtft.clear()
                        minuteMtTps.clear()
                        minPeakPss = 0
                        minPeakRss = 0
                        minThrottled = false
                        live.minuteSnapshots + snap
                    } else {
                        live.minuteSnapshots
                    }

                    val engineTag = when (asrMode) {
                        "XASR_ZH_EN" -> "X-ASR"
                        "SENSEVOICE_ZH_EN" -> "SenseVoice"
                        else -> "DA"
                    }
                    val statusText = buildString {
                        append("压测进行中 ${curElapsed / 60}m${curElapsed % 60}s / ${cfg.targetMinutes}m")
                        append(" · $engineTag/MT=${activeAsrThreads}/${effectiveMtThreads}核")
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
                            statusMessage = statusText
                        )
                    }
                    updateNotification(statusText)

                    // 模拟真实会议句间呼吸间隙，避免无意义空转 100% CPU
                    delay(350L)
                }

                // 结束前若最后一分钟不足 60s 但有采集数据，补记末条快照
                val finalState = StressTestCoordinator.state.value
                if (minuteAsrMs.isNotEmpty()) {
                    val thermal = SystemTelemetryCollector.sampleThermal(this@MeetingStressTestService)
                    val finalSnap = StressMinuteSnapshot(
                        minuteIndex = finalState.minuteSnapshots.size + 1,
                        elapsedSec = (System.currentTimeMillis() - tStartMs) / 1000L,
                        roundsCompleted = rounds,
                        asrThreads = finalState.config.asrThreads,
                        mtThreads = finalState.config.mtThreads,
                        asrP50Ms = percentile(minuteAsrMs, 0.50),
                        asrP95Ms = percentile(minuteAsrMs, 0.95),
                        asrAvgRtf = minuteAsrRtf.average(),
                        mtAvgTtftMs = if (minuteMtTtft.isEmpty()) 0.0 else minuteMtTtft.average(),
                        mtAvgTps = if (minuteMtTps.isEmpty()) 0.0 else minuteMtTps.average(),
                        totalPssPeakKb = maxOf(minPeakPss, finalState.peakTotalPssKb),
                        nativeRssPeakKb = maxOf(minPeakRss, finalState.peakNativeRssKb),
                        batteryTempC = thermal.batteryTempC,
                        thermalStatusLabel = thermal.thermalStatusLabel,
                        batteryLevelPct = thermal.batteryLevelPct,
                        thermalThrottled = minThrottled,
                        simulatedScreenOff = finalState.config.simulateScreenOffThrottle
                    )
                    StressTestCoordinator.updateLive {
                        it.copy(minuteSnapshots = it.minuteSnapshots + finalSnap)
                    }
                }

                runCatching { encoder?.close() }
                val finalM4aBytes = if (outM4a.exists()) outM4a.length() else 0L
                StressTestCoordinator.updateLive {
                    it.copy(
                        isRunning = false,
                        totalM4aBytes = finalM4aBytes,
                        statusMessage = "并发压测已完成（共 $rounds 轮，可导出报告）"
                    )
                }
            } catch (ce: CancellationException) {
                runCatching { encoder?.close() }
                StressTestCoordinator.updateLive {
                    it.copy(isRunning = false, statusMessage = "并发压测已取消")
                }
                throw ce
            } catch (t: Throwable) {
                runCatching { encoder?.close() }
                StressTestCoordinator.updateLive {
                    it.copy(
                        isRunning = false,
                        errorMessage = t.message ?: "压测异常中断",
                        statusMessage = "并发压测中断"
                    )
                }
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
            it.copy(isRunning = false, statusMessage = reason)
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
            val intent = Intent(context, MeetingStressTestService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, MeetingStressTestService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
