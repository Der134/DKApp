package com.dkapp.benchmark

import android.content.Context
import android.net.Uri
import android.os.Build
import com.dkapp.asr.TtsSynthesisResult
import com.dkapp.data.export.BenchmarkReport
import com.dkapp.data.export.BenchmarkReportExporter
import com.dkapp.data.export.ExportedReportFiles
import com.dkapp.data.export.MemorySnapshot
import com.dkapp.data.export.MtComparisonResult
import com.dkapp.data.export.SingleModuleBenchResult
import com.dkapp.data.export.Sm8850AuditSummary
import com.dkapp.data.export.ThermalSnapshot
import com.dkapp.data.export.ZhEnAsrBenchDetail
import com.dkapp.data.export.ZhEnAsrComparisonResult
import com.dkapp.data.model.ModelSlot
import com.dkapp.data.model.ModelsOverview
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.EngineLease
import com.dkapp.mt.EngineOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

enum class ZhEnBenchAction {
    NONE,
    XASR,
    SENSEVOICE,
    COMPARE
}

data class ZhEnLivePreview(
    val fixedText: String = "",
    val provisionalSuffix: String = "",
    val chunkIndex: Int = 0,
    val lastChunkLatencyMs: Double = 0.0
)

data class BenchmarkUiState(
    val overview: ModelsOverview? = null,
    val importStatusText: String? = null,
    val sha256Preview: String? = null,
    val customAudioUri: Uri? = null,
    val customZhEnAudioUri: Uri? = null,
    val customImageUri: Uri? = null,
    val isSingleRunning: Boolean = false,
    val singleProgressText: String = "",
    val singleResults: List<SingleModuleBenchResult> = emptyList(),
    val lastPiperAudio: TtsSynthesisResult? = null,
    val isComparisonRunning: Boolean = false,
    val isRefine7bRunning: Boolean = false,
    val isSm8850AuditRunning: Boolean = false,
    val mtComparison: MtComparisonResult? = null,
    val sm8850AuditSummary: Sm8850AuditSummary? = null,
    val zhEnChunkSizeMs: Int = 160,
    val senseVoiceLang: String = "auto",
    val activeZhEnAction: ZhEnBenchAction = ZhEnBenchAction.NONE,
    val zhEnStatusText: String = "",
    val zhEnRunSeq: Int = 0,
    val zhEnLivePreview: ZhEnLivePreview = ZhEnLivePreview(),
    val zhEnLastResult: ZhEnAsrBenchDetail? = null,
    val zhEnComparison: ZhEnAsrComparisonResult? = null,
    val currentMemory: MemorySnapshot? = null,
    val currentThermal: ThermalSnapshot? = null,
    val exportedFiles: ExportedReportFiles? = null,
    val lastError: String? = null
) {
    val isZhEnRunning: Boolean get() = activeZhEnAction != ZhEnBenchAction.NONE
}

class BenchmarkLabController(
    private val context: Context,
    private val deps: BenchmarkDependencies
) {
    val isMicCaptureDisabled: Boolean get() = deps.isMicCaptureDisabled
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeBenchJob: Job? = null

    fun cancelAll() {
        activeBenchJob?.cancel()
        activeBenchJob = null
        scope.cancel()
    }

    private fun isAnyBenchmarkBusy(): Boolean {
        val st = _uiState.value
        return st.isSingleRunning ||
            st.isComparisonRunning ||
            st.isRefine7bRunning ||
            st.isZhEnRunning ||
            st.isSm8850AuditRunning ||
            StressTestCoordinator.state.value.isRunning
    }

    private fun acquireBenchmarkLeaseOrReport(): EngineLease? {
        val lease = deps.engineArbiter.tryAcquire(EngineOwner.BENCHMARK)
        if (lease == null) {
            _uiState.update {
                it.copy(lastError = "当前有实时录音、后台补识别、7B 精校或其他独占任务运行中，请先停止后再运行跑分")
            }
        }
        return lease
    }

    private val suite = SingleModelBenchmarkSuite(
        context = context,
        registry = deps.registry,
        vadEngine = deps.vadEngine,
        asrEngine = deps.asrEngine,
        xAsrEngine = deps.xAsrEngine,
        senseVoiceEngine = deps.senseVoiceEngine,
        camppEngine = deps.camppEngine,
        mtEngine = deps.mtEngine,
        piperEngine = deps.piperEngine,
        gemmaEmbeddingEngine = deps.gemmaEmbeddingEngine,
        lexiconEngine = deps.lexiconEngine,
        xiaomiOcrEngine = deps.xiaomiOcrEngine,
        vlmOcrPipeline = deps.vlmOcrPipeline,
        parakeet110mEngine = deps.parakeet110mEngine
    )

    private val _uiState = MutableStateFlow(BenchmarkUiState())
    val uiState: StateFlow<BenchmarkUiState> = _uiState.asStateFlow()

    init {
        refreshModels()
        refreshTelemetry()
    }

    fun refreshModels() {
        scope.launch(Dispatchers.IO) {
            val st = StressTestCoordinator.state.value
            val overview = deps.registry.scanOverview(
                selectedGgufPath = st.selectedGgufPath
            )
            StressTestCoordinator.setSelectedGgufPath(overview.selectedGgufPath)
            _uiState.update { it.copy(overview = overview) }
        }
    }

    fun refreshTelemetry() {
        scope.launch(Dispatchers.Default) {
            val mem = SystemTelemetryCollector.sampleMemory()
            val thermal = SystemTelemetryCollector.sampleThermal(context)
            _uiState.update { it.copy(currentMemory = mem, currentThermal = thermal) }
        }
    }

    fun selectGguf(path: String) {
        StressTestCoordinator.setSelectedGgufPath(path)
        refreshModels()
    }

    fun setZhEnParams(chunkSizeMs: Int? = null, senseVoiceLang: String? = null) {
        _uiState.update {
            it.copy(
                zhEnChunkSizeMs = chunkSizeMs ?: it.zhEnChunkSizeMs,
                senseVoiceLang = senseVoiceLang ?: it.senseVoiceLang
            )
        }
    }

    fun setCustomAudioUri(uri: Uri?) {
        StressTestCoordinator.setCustomAudioUri(uri)
        _uiState.update { it.copy(customAudioUri = uri) }
    }

    fun setCustomZhEnAudioUri(uri: Uri?) {
        StressTestCoordinator.setCustomZhEnAudioUri(uri)
        _uiState.update { it.copy(customZhEnAudioUri = uri) }
    }

    fun setCustomImageUri(uri: Uri?) {
        _uiState.update { it.copy(customImageUri = uri) }
    }

    fun importFilesForSlot(slot: ModelSlot, uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            _uiState.update { it.copy(importStatusText = "准备导入到 ${slot.dirName}...", lastError = null) }
            runCatching {
                val count = deps.registry.importFilesToSlot(slot, uris) { msg ->
                    _uiState.update { it.copy(importStatusText = msg) }
                }
                _uiState.update { it.copy(importStatusText = "已成功导入 $count 个文件到 ${slot.dirName}") }
                refreshModels()
            }.onFailure { err ->
                _uiState.update { it.copy(lastError = "导入失败: ${err.message}", importStatusText = null) }
            }
        }
    }

    fun importModelFolderTree(treeUri: Uri) {
        scope.launch {
            _uiState.update { it.copy(importStatusText = "正在扫描并导入目录...", lastError = null) }
            runCatching {
                val count = deps.registry.importFolderTree(treeUri) { msg ->
                    _uiState.update { it.copy(importStatusText = msg) }
                }
                _uiState.update { it.copy(importStatusText = "目录导入完成，共 $count 个文件") }
                refreshModels()
            }.onFailure { err ->
                _uiState.update { it.copy(lastError = "目录导入失败: ${err.message}", importStatusText = null) }
            }
        }
    }

    fun computeSelectedGgufSha256() {
        val path = StressTestCoordinator.state.value.selectedGgufPath ?: return
        scope.launch {
            _uiState.update { it.copy(sha256Preview = "正在计算 SHA-256...") }
            val hash = deps.registry.computeSha256(File(path))
            _uiState.update { it.copy(sha256Preview = "${File(path).name}: $hash") }
        }
    }

    fun runSingleModelSuite() {
        if (isAnyBenchmarkBusy()) return
        val lease = acquireBenchmarkLeaseOrReport() ?: return
        val stressCfg = StressTestCoordinator.state.value.config
        val selectedGguf = StressTestCoordinator.state.value.selectedGgufPath?.let { File(it) }
        activeBenchJob = launchWithBenchmarkLease(scope, deps.engineArbiter, lease) { activeLease ->
            _uiState.update {
                it.copy(
                    isSingleRunning = true,
                    singleProgressText = "正在初始化 9 模块体检...",
                    lastError = null
                )
            }
            try {
                val output = suite.runAll(
                    customAudioUri = _uiState.value.customAudioUri,
                    customImageUri = _uiState.value.customImageUri,
                    selectedGgufFile = selectedGguf,
                    asrThreads = stressCfg.asrThreads,
                    mtThreads = stressCfg.mtThreads,
                    camppThreads = stressCfg.camppThreads,
                    customZhEnAudioUri = _uiState.value.customZhEnAudioUri,
                    benchmarkLease = activeLease
                ) { msg, list ->
                    _uiState.update {
                        it.copy(
                            singleProgressText = msg,
                            singleResults = list,
                            currentMemory = SystemTelemetryCollector.sampleMemory(),
                            currentThermal = SystemTelemetryCollector.sampleThermal(context)
                        )
                    }
                }
                val (memAfter, thermAfter) = withContext(Dispatchers.Default) {
                    SystemTelemetryCollector.sampleMemory() to SystemTelemetryCollector.sampleThermal(context)
                }
                _uiState.update {
                    it.copy(
                        isSingleRunning = false,
                        singleProgressText = "全量 9 模块体检完成",
                        singleResults = output.results,
                        lastPiperAudio = output.lastPiperAudio,
                        currentMemory = memAfter,
                        currentThermal = thermAfter
                    )
                }
            } catch (ce: CancellationException) {
                _uiState.update { it.copy(isSingleRunning = false, singleProgressText = "体检已取消") }
                throw ce
            } catch (err: Throwable) {
                _uiState.update {
                    it.copy(
                        isSingleRunning = false,
                        lastError = "单体体检出错: ${err.message}",
                        singleProgressText = "体检异常结束"
                    )
                }
            }
        }
    }

    fun runXAsrStreamingBench() {
        if (isAnyBenchmarkBusy()) return
        val lease = acquireBenchmarkLeaseOrReport() ?: return
        val st = StressTestCoordinator.state.value
        val ui = _uiState.value
        activeBenchJob = scope.launch {
            _uiState.update {
                it.copy(
                    activeZhEnAction = ZhEnBenchAction.XASR,
                    zhEnStatusText = "⏳ 正在运行 X-ASR 480ms 真流式...",
                    zhEnLivePreview = ZhEnLivePreview(),
                    singleProgressText = "正在运行 X-ASR 480ms 真流式跑分...",
                    lastError = null
                )
            }
            try {
                val detail = suite.runXAsrStreamingBenchmark(
                    customZhEnAudioUri = ui.customZhEnAudioUri,
                    threads = st.config.asrThreads,
                    chunkSizeMs = ui.zhEnChunkSizeMs
                ) { fixed, suffix, chunkIdx, chunkMs ->
                    _uiState.update {
                        it.copy(
                            zhEnLivePreview = ZhEnLivePreview(
                                fixedText = fixed,
                                provisionalSuffix = suffix,
                                chunkIndex = chunkIdx,
                                lastChunkLatencyMs = chunkMs
                            )
                        )
                    }
                }
                val (memAfter, thermAfter) = withContext(Dispatchers.Default) {
                    SystemTelemetryCollector.sampleMemory() to SystemTelemetryCollector.sampleThermal(context)
                }
                _uiState.update {
                    val seq = it.zhEnRunSeq + 1
                    it.copy(
                        activeZhEnAction = ZhEnBenchAction.NONE,
                        zhEnRunSeq = seq,
                        zhEnLastResult = detail,
                        zhEnStatusText = "✅ [#${seq}] X-ASR 完成 · 加载 ${"%.0f".format(detail.loadMs)}ms · 推理 ${"%.0f".format(detail.totalInferMs)}ms · RTF ${"%.4f".format(detail.rtf)}",
                        singleProgressText = "X-ASR 流式跑分完成 (RTF ${"%.4f".format(detail.rtf)})",
                        currentMemory = memAfter,
                        currentThermal = thermAfter
                    )
                }
            } catch (ce: CancellationException) {
                _uiState.update { it.copy(activeZhEnAction = ZhEnBenchAction.NONE, zhEnStatusText = "X-ASR 跑分已取消") }
                throw ce
            } catch (err: Throwable) {
                _uiState.update {
                    it.copy(
                        activeZhEnAction = ZhEnBenchAction.NONE,
                        zhEnStatusText = "❌ X-ASR 跑分失败: ${err.message}",
                        singleProgressText = "X-ASR 流式跑分失败",
                        lastError = err.message
                    )
                }
            } finally {
                withContext(NonCancellable) { deps.engineArbiter.release(lease) }
            }
        }.also { j -> j.invokeOnCompletion { deps.engineArbiter.release(lease) } }
    }

    fun runSenseVoiceBench() {
        if (isAnyBenchmarkBusy()) return
        val lease = acquireBenchmarkLeaseOrReport() ?: return
        val st = StressTestCoordinator.state.value
        val ui = _uiState.value
        activeBenchJob = scope.launch {
            _uiState.update {
                it.copy(
                    activeZhEnAction = ZhEnBenchAction.SENSEVOICE,
                    zhEnStatusText = "⏳ 正在运行 SenseVoice INT8 (lang=${ui.senseVoiceLang})...",
                    zhEnLivePreview = ZhEnLivePreview(),
                    singleProgressText = "正在运行 SenseVoice INT8 离线/分段跑分...",
                    lastError = null
                )
            }
            try {
                val detail = suite.runSenseVoiceBenchmark(
                    customZhEnAudioUri = ui.customZhEnAudioUri,
                    threads = st.config.asrThreads,
                    language = ui.senseVoiceLang
                )
                val (memAfter, thermAfter) = withContext(Dispatchers.Default) {
                    SystemTelemetryCollector.sampleMemory() to SystemTelemetryCollector.sampleThermal(context)
                }
                _uiState.update {
                    val seq = it.zhEnRunSeq + 1
                    it.copy(
                        activeZhEnAction = ZhEnBenchAction.NONE,
                        zhEnRunSeq = seq,
                        zhEnLastResult = detail,
                        zhEnStatusText = "✅ [#${seq}] SenseVoice 完成 · 加载 ${"%.0f".format(detail.loadMs)}ms · 推理 ${"%.0f".format(detail.totalInferMs)}ms · RTF ${"%.4f".format(detail.rtf)}",
                        singleProgressText = "SenseVoice 跑分完成 (RTF ${"%.4f".format(detail.rtf)})",
                        currentMemory = memAfter,
                        currentThermal = thermAfter
                    )
                }
            } catch (ce: CancellationException) {
                _uiState.update { it.copy(activeZhEnAction = ZhEnBenchAction.NONE, zhEnStatusText = "SenseVoice 跑分已取消") }
                throw ce
            } catch (err: Throwable) {
                _uiState.update {
                    it.copy(
                        activeZhEnAction = ZhEnBenchAction.NONE,
                        zhEnStatusText = "❌ SenseVoice 跑分失败: ${err.message}",
                        singleProgressText = "SenseVoice 跑分失败",
                        lastError = err.message
                    )
                }
            } finally {
                withContext(NonCancellable) { deps.engineArbiter.release(lease) }
            }
        }.also { j -> j.invokeOnCompletion { deps.engineArbiter.release(lease) } }
    }

    fun runZhEnComparison() {
        if (isAnyBenchmarkBusy()) return
        val lease = acquireBenchmarkLeaseOrReport() ?: return
        val st = StressTestCoordinator.state.value
        val ui = _uiState.value
        activeBenchJob = scope.launch {
            _uiState.update {
                it.copy(
                    activeZhEnAction = ZhEnBenchAction.COMPARE,
                    zhEnStatusText = "⏳ 正在运行 X-ASR ↔ SenseVoice 同屏对比...",
                    zhEnLivePreview = ZhEnLivePreview(),
                    singleProgressText = "正在执行 X-ASR ↔ SenseVoice 同屏对比...",
                    lastError = null
                )
            }
            try {
                val cmp = suite.runZhEnComparison(
                    customZhEnAudioUri = ui.customZhEnAudioUri,
                    threads = st.config.asrThreads,
                    chunkSizeMs = ui.zhEnChunkSizeMs,
                    senseVoiceLanguage = ui.senseVoiceLang
                )
                val (memAfter, thermAfter) = withContext(Dispatchers.Default) {
                    SystemTelemetryCollector.sampleMemory() to SystemTelemetryCollector.sampleThermal(context)
                }
                _uiState.update {
                    val seq = it.zhEnRunSeq + 1
                    it.copy(
                        activeZhEnAction = ZhEnBenchAction.NONE,
                        zhEnRunSeq = seq,
                        zhEnComparison = cmp,
                        zhEnStatusText = if (cmp.errorMessage == null) {
                            "✅ [#${seq}] X-ASR vs SenseVoice 同屏对比完成"
                        } else {
                            "❌ 对比失败: ${cmp.errorMessage}"
                        },
                        singleProgressText = if (cmp.errorMessage == null) "X-ASR vs SenseVoice 对比完成" else "中英 ASR 对比失败",
                        lastError = cmp.errorMessage,
                        currentMemory = memAfter,
                        currentThermal = thermAfter
                    )
                }
            } finally {
                _uiState.update { it.copy(activeZhEnAction = if (it.activeZhEnAction == ZhEnBenchAction.COMPARE) ZhEnBenchAction.NONE else it.activeZhEnAction) }
                withContext(NonCancellable) { deps.engineArbiter.release(lease) }
            }
        }.also { j -> j.invokeOnCompletion { deps.engineArbiter.release(lease) } }
    }

    private fun resolveSharedDanishBenchInput(): Pair<String, String> {
        val asrResult = _uiState.value.singleResults.firstOrNull { it.moduleId == "asr" }
        val extracted = asrResult
            ?.takeIf { it.status == com.dkapp.data.export.BenchStatus.PASSED }
            ?.outputText
            ?.lineSequence()
            ?.firstOrNull { it.startsWith("丹麦语转写: \"") && it.endsWith("\"") }
            ?.removePrefix("丹麦语转写: \"")
            ?.removeSuffix("\"")
            ?.trim()
            ?.takeIf { it.isNotBlank() && !it.startsWith("<空输出") }
        return if (extracted != null) {
            extracted to "ASR实际转写"
        } else {
            SingleModelBenchmarkSuite.CANONICAL_WEEK42_SAMPLE_DA to "内置第42周基准句"
        }
    }

    fun runQ4VsQ8Comparison() {
        if (isAnyBenchmarkBusy()) return
        val lease = acquireBenchmarkLeaseOrReport() ?: return
        val mtThreads = StressTestCoordinator.state.value.config.mtThreads
        val (sampleText, sourceLabel) = resolveSharedDanishBenchInput()

        activeBenchJob = scope.launch {
            _uiState.update {
                it.copy(
                    isComparisonRunning = true,
                    singleProgressText = "正在执行 Q4_K_M ↔ Q8_0 并排对比...",
                    lastError = null
                )
            }
            try {
                val cmp = suite.runQ4VsQ8Comparison(
                    sampleDanishText = sampleText,
                    mtThreads = mtThreads,
                    inputSourceLabel = sourceLabel
                )
                val (memAfter, thermAfter) = withContext(Dispatchers.Default) {
                    SystemTelemetryCollector.sampleMemory() to SystemTelemetryCollector.sampleThermal(context)
                }
                _uiState.update {
                    it.copy(
                        isComparisonRunning = false,
                        mtComparison = cmp,
                        singleProgressText = if (cmp.errorMessage == null) "Q4 vs Q8 对比完成" else "对比存在未通过项",
                        lastError = cmp.errorMessage,
                        currentMemory = memAfter,
                        currentThermal = thermAfter
                    )
                }
            } finally {
                _uiState.update { it.copy(isComparisonRunning = false) }
                withContext(NonCancellable) { deps.engineArbiter.release(lease) }
            }
        }.also { j -> j.invokeOnCompletion { deps.engineArbiter.release(lease) } }
    }

    fun playLastPiperAudio() {
        val audio = _uiState.value.lastPiperAudio ?: return
        scope.launch {
            AudioPreviewPlayer.playBlocking(audio.samples, audio.sampleRate)
        }
    }

    fun runRefine7bSingleBench() {
        if (isAnyBenchmarkBusy()) return
        val lease = acquireBenchmarkLeaseOrReport() ?: return
        val mtThreads = StressTestCoordinator.state.value.config.mtThreads
        val (sampleText, sourceLabel) = resolveSharedDanishBenchInput()
        activeBenchJob = scope.launch {
            _uiState.update {
                it.copy(
                    isRefine7bRunning = true,
                    singleProgressText = "正在单测 Hy-MT3-7B 会后上下文精校...",
                    lastError = null
                )
            }
            try {
                val result = suite.runRefine7bSingleBench(
                    mtThreads = mtThreads,
                    sampleDanishText = sampleText,
                    inputSourceLabel = sourceLabel
                )
                val (memAfter, thermAfter) = withContext(Dispatchers.Default) {
                    SystemTelemetryCollector.sampleMemory() to SystemTelemetryCollector.sampleThermal(context)
                }
                _uiState.update { st ->
                    val filtered = st.singleResults.filterNot { it.moduleId == "mt_7b" }
                    st.copy(
                        isRefine7bRunning = false,
                        singleResults = listOf(result) + filtered,
                        singleProgressText = when (result.status) {
                            com.dkapp.data.export.BenchStatus.PASSED -> "Hy-MT3-7B 单测完成 (${result.primaryMetricLabel})"
                            com.dkapp.data.export.BenchStatus.SKIPPED -> result.extraNotes.ifBlank { result.errorMessage ?: "Hy-MT3-7B 已跳过" }
                            else -> "Hy-MT3-7B 单测失败"
                        },
                        lastError = result.errorMessage,
                        currentMemory = memAfter,
                        currentThermal = thermAfter
                    )
                }
            } finally {
                _uiState.update { it.copy(isRefine7bRunning = false) }
                withContext(NonCancellable) { deps.engineArbiter.release(lease) }
            }
        }.also { j -> j.invokeOnCompletion { deps.engineArbiter.release(lease) } }
    }

    fun runSm8850FullAudit() {
        if (isAnyBenchmarkBusy()) return
        val lease = acquireBenchmarkLeaseOrReport() ?: return
        val customAudio = _uiState.value.customAudioUri
        activeBenchJob = scope.launch {
            _uiState.update {
                it.copy(
                    isSm8850AuditRunning = true,
                    singleProgressText = "正在运行 SM8850 线程梯度 + P9/P8 串联审计...",
                    lastError = null
                )
            }
            try {
                val summary = suite.runSm8850FullAuditSuite(
                    customAudioUri = customAudio,
                    preferredPrimaryQuant = "Q8_0"
                ) { msg ->
                    _uiState.update { cur -> cur.copy(singleProgressText = msg) }
                }
                val (memAfter, thermAfter) = withContext(Dispatchers.Default) {
                    SystemTelemetryCollector.sampleMemory() to SystemTelemetryCollector.sampleThermal(context)
                }
                _uiState.update { cur ->
                    cur.copy(
                        isSm8850AuditRunning = false,
                        sm8850AuditSummary = summary,
                        singleProgressText = "SM8850 审计完成：录音=${summary.recommendedRecordingThreads}核 / 空闲=${summary.recommendedIdleThreads}核",
                        currentMemory = memAfter,
                        currentThermal = thermAfter
                    )
                }
                exportAndShareReport(shareAsJson = null)
            } catch (ce: CancellationException) {
                _uiState.update { it.copy(isSm8850AuditRunning = false, singleProgressText = "SM8850 审计已取消") }
                throw ce
            } catch (err: Throwable) {
                _uiState.update { cur ->
                    cur.copy(
                        isSm8850AuditRunning = false,
                        singleProgressText = "SM8850 审计异常",
                        lastError = err.message ?: err::class.java.simpleName
                    )
                }
            } finally {
                withContext(NonCancellable) { deps.engineArbiter.release(lease) }
            }
        }.also { j -> j.invokeOnCompletion { deps.engineArbiter.release(lease) } }
    }

    fun exportAndShareReport(shareAsJson: Boolean? = null) {
        scope.launch(Dispatchers.IO) {
            val stress = StressTestCoordinator.state.value
            val ui = _uiState.value
            val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}".trim()
            } else {
                Build.HARDWARE
            }
            val report = BenchmarkReport(
                deviceManufacturer = Build.MANUFACTURER,
                deviceModel = Build.MODEL,
                socHardware = soc,
                androidVersion = Build.VERSION.RELEASE,
                sdkInt = Build.VERSION.SDK_INT,
                generatedAtIso = Instant.now().toString(),
                singleResults = ui.singleResults,
                mtComparison = ui.mtComparison,
                stressConfig = stress.config,
                stressMinutes = stress.minuteSnapshots,
                stressTotalM4aBytes = if (stress.isRunning) 0L else stress.totalM4aBytes,
                stressErrorMessage = stress.errorMessage,
                zhEnComparison = ui.zhEnComparison,
                sm8850Audit = ui.sm8850AuditSummary
            )
            val exported = BenchmarkReportExporter.export(context, report)
            android.util.Log.i(SingleModelBenchmarkSuite.AUDIT_LOG_TAG, "AUDIT_DONE md=${exported.markdownFile.absolutePath} json=${exported.jsonFile.absolutePath}")
            _uiState.update { it.copy(exportedFiles = exported) }
            if (shareAsJson != null) {
                val file = if (shareAsJson) exported.jsonFile else exported.markdownFile
                val mime = if (shareAsJson) "application/json" else "text/markdown"
                val intent = BenchmarkReportExporter.buildShareIntent(context, file, mime).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(android.content.Intent.createChooser(intent, "分享 M1 跑分报告").apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            }
        }
    }
}

internal fun launchWithBenchmarkLease(
    scope: CoroutineScope,
    arbiter: EngineExclusiveArbiter,
    lease: EngineLease,
    block: suspend (EngineLease) -> Unit
): Job = scope.launch {
    try {
        block(lease)
    } finally {
        withContext(NonCancellable) { arbiter.release(lease) }
    }
}.also { j -> j.invokeOnCompletion { arbiter.release(lease) } }
