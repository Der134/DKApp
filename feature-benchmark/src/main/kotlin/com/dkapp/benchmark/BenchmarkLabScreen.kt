package com.dkapp.benchmark

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dkapp.data.export.BenchStatus
import com.dkapp.data.export.MtComparisonResult
import com.dkapp.data.export.SingleModuleBenchResult
import com.dkapp.data.export.Sm8850AuditSummary
import com.dkapp.data.export.StressMinuteSnapshot
import com.dkapp.data.export.ZhEnAsrBenchDetail
import com.dkapp.data.export.ZhEnAsrComparisonResult
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.model.ModelSlot
import com.dkapp.ui.DkTheme
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BenchmarkLabScreen(
    controller: BenchmarkLabController,
    modifier: Modifier = Modifier,
    initialTab: Int = 0,
    onBack: (() -> Unit)? = null
) {
    val s = DkTheme.strings
    val uiState by controller.uiState.collectAsStateWithLifecycle()
    val stressState by StressTestCoordinator.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val micCaptureDisabled = controller.isMicCaptureDisabled
    val anyBenchRunning = uiState.isSingleRunning ||
        uiState.isComparisonRunning ||
        uiState.isRefine7bRunning ||
        uiState.isZhEnRunning ||
        uiState.isSm8850AuditRunning ||
        stressState.isRunning

    DisposableEffect(context, anyBenchRunning) {
        val window = context.findHostActivity()?.window
        if (anyBenchRunning) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    var selectedTab by remember(initialTab) { mutableIntStateOf(initialTab) }
    var pendingImportSlot by remember { androidx.compose.runtime.mutableStateOf(ModelSlot.ASR) }

    val slotFilesPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        controller.importFilesForSlot(pendingImportSlot, uris)
    }
    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) controller.importModelFolderTree(treeUri)
    }
    val audioPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) controller.setCustomAudioUri(uri)
    }
    val zhEnAudioPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) controller.setCustomZhEnAudioUri(uri)
    }
    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) controller.setCustomImageUri(uri)
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (!micCaptureDisabled && granted[Manifest.permission.RECORD_AUDIO] == true) {
            MeetingStressTestService.start(context)
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                navigationIcon = {
                    if (onBack != null) {
                        TextButton(onClick = onBack) {
                            Text(s.back)
                        }
                    }
                },
                title = {
                    Column {
                        Text(s.benchTitle, fontWeight = FontWeight.Bold)
                        val mem = stressState.latestMemory ?: uiState.currentMemory
                        val therm = stressState.latestThermal ?: uiState.currentThermal
                        val sub = buildString {
                            if (mem != null) {
                                append("PSS ${mem.totalPssKb / 1024}MB · VmRSS ${mem.vmRssKb / 1024}MB")
                            }
                            if (therm != null) {
                                append(" · ${"%.1f".format(therm.batteryTempC)}°C (${therm.thermalStatusLabel})")
                            }
                        }
                        Text(sub, style = MaterialTheme.typography.labelSmall)
                    }
                },
                actions = {
                    OutlinedButton(
                        onClick = {
                            controller.refreshModels()
                            controller.refreshTelemetry()
                        },
                        modifier = Modifier.padding(end = 8.dp)
                    ) {
                        Text(s.refresh)
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .fillMaxSize()
        ) {
            PrimaryTabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text(s.benchTabModels) }
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = { Text(s.benchTabSingle) }
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    text = { Text(s.benchTabStress) }
                )
            }

            when (selectedTab) {
                0 -> ModelsTab(
                    uiState = uiState,
                    selectedGgufPath = stressState.selectedGgufPath,
                    onSelectGguf = controller::selectGguf,
                    onImportSlotFiles = { slot ->
                        pendingImportSlot = slot
                        slotFilesPicker.launch(arrayOf("*/*"))
                    },
                    onImportFolder = { folderPicker.launch(null) },
                    onComputeSha = controller::computeSelectedGgufSha256
                )
                1 -> SingleSuiteTab(
                    uiState = uiState,
                    mtThreads = stressState.config.mtThreads,
                    asrThreads = stressState.config.asrThreads,
                    onPickAudio = { audioPicker.launch(arrayOf("audio/*")) },
                    onResetAudio = { controller.setCustomAudioUri(null) },
                    onPickZhEnAudio = { zhEnAudioPicker.launch(arrayOf("audio/*")) },
                    onResetZhEnAudio = { controller.setCustomZhEnAudioUri(null) },
                    onPickImage = { imagePicker.launch(arrayOf("image/*")) },
                    onResetImage = { controller.setCustomImageUri(null) },
                    onRunAll = controller::runSingleModelSuite,
                    onRunCompare = controller::runQ4VsQ8Comparison,
                    onRunRefine7b = controller::runRefine7bSingleBench,
                    onRunSm8850Audit = controller::runSm8850FullAudit,
                    onSetZhEnParams = controller::setZhEnParams,
                    onRunXAsrBench = controller::runXAsrStreamingBench,
                    onRunSenseVoiceBench = controller::runSenseVoiceBench,
                    onRunZhEnCompare = controller::runZhEnComparison,
                    onPlayPiper = controller::playLastPiperAudio
                )
                2 -> StressTab(
                    uiState = uiState,
                    stressState = stressState,
                    micCaptureDisabled = micCaptureDisabled,
                    onStartStress = {
                        if (micCaptureDisabled) return@StressTab
                        val perms = buildList {
                            add(Manifest.permission.RECORD_AUDIO)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                add(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
                        val hasMic = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        if (hasMic) {
                            MeetingStressTestService.start(context)
                        } else {
                            permissionLauncher.launch(perms.toTypedArray())
                        }
                    },
                    onStopStress = { MeetingStressTestService.stop(context) },
                    onExportJson = { controller.exportAndShareReport(shareAsJson = true) },
                    onExportMd = { controller.exportAndShareReport(shareAsJson = false) }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelsTab(
    uiState: BenchmarkUiState,
    selectedGgufPath: String?,
    onSelectGguf: (String) -> Unit,
    onImportSlotFiles: (ModelSlot) -> Unit,
    onImportFolder: () -> Unit,
    onComputeSha: () -> Unit
) {
    val s = DkTheme.strings
    val overview = uiState.overview
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(s.benchModelsCardTitle, fontWeight = FontWeight.SemiBold)
                    val vadLabel = if (overview?.sileroVadBuiltIn == true) s.benchVadBuiltIn else s.missing
                    Text("• Silero VAD v5: $vadLabel", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "• ADB Dir: ${overview?.externalModelsRoot?.absolutePath ?: "-"}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onImportFolder) {
                            Text(s.benchImportFolderBtn)
                        }
                    }
                    uiState.importStatusText?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    uiState.lastError?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }

        if (overview != null) {
            items(overview.slotStatuses) { st ->
                val bg = if (st.ready) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                }
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = bg)
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                st.slot.displayName,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                if (st.ready) s.okReady else if (st.slot.requiredForCore) s.missing else s.optional,
                                color = if (st.ready) Color(0xFF1B5E20) else MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Text(st.detailText, style = MaterialTheme.typography.bodySmall)
                        Text(
                            "${st.activeDir.absolutePath}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { onImportSlotFiles(st.slot) }) {
                                Text(s.benchImportFilesBtn)
                            }
                        }
                    }
                }
            }

            if (overview.ggufVariants.isNotEmpty()) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(s.benchQuantTitle, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                overview.ggufVariants.forEach { variant ->
                                    FilterChip(
                                        selected = variant.file.absolutePath == selectedGgufPath,
                                        onClick = { onSelectGguf(variant.file.absolutePath) },
                                        label = {
                                            Text("${variant.quantizationTag} (${ModelRegistry.formatBytes(variant.sizeBytes)})")
                                        }
                                    )
                                }
                            }
                            OutlinedButton(onClick = onComputeSha) {
                                Text(s.benchVerifyShaBtn)
                            }
                            uiState.sha256Preview?.let {
                                Text(it, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            }

        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SingleSuiteTab(
    uiState: BenchmarkUiState,
    asrThreads: Int,
    mtThreads: Int,
    onPickAudio: () -> Unit,
    onResetAudio: () -> Unit,
    onPickZhEnAudio: () -> Unit,
    onResetZhEnAudio: () -> Unit,
    onPickImage: () -> Unit,
    onResetImage: () -> Unit,
    onRunAll: () -> Unit,
    onRunCompare: () -> Unit,
    onRunRefine7b: () -> Unit,
    onRunSm8850Audit: () -> Unit,
    onSetZhEnParams: (Int?, String?) -> Unit,
    onRunXAsrBench: () -> Unit,
    onRunSenseVoiceBench: () -> Unit,
    onRunZhEnCompare: () -> Unit,
    onPlayPiper: () -> Unit
) {
    val s = DkTheme.strings
    val busy = uiState.isSingleRunning || uiState.isComparisonRunning || uiState.isRefine7bRunning || uiState.isZhEnRunning || uiState.isSm8850AuditRunning
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(s.benchSingleTitleFmt.format(asrThreads, mtThreads), fontWeight = FontWeight.SemiBold)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedButton(onClick = onPickAudio) {
                            Text(if (uiState.customAudioUri == null) s.benchPickDaAudio else s.benchPickedDaAudio)
                        }
                        if (uiState.customAudioUri != null) {
                            OutlinedButton(onClick = onResetAudio) { Text(s.benchResetDaAudio) }
                        }
                        OutlinedButton(onClick = onPickImage) {
                            Text(if (uiState.customImageUri == null) s.benchPickImage else s.benchPickedImage)
                        }
                        if (uiState.customImageUri != null) {
                            OutlinedButton(onClick = onResetImage) { Text(s.benchResetImage) }
                        }
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Button(
                            onClick = onRunAll,
                            enabled = !busy
                        ) {
                            Text(if (uiState.isSingleRunning) s.benchRunAllRunning else s.benchRunAllBtn)
                        }
                        OutlinedButton(
                            onClick = onRunCompare,
                            enabled = !busy
                        ) {
                            Text(if (uiState.isComparisonRunning) s.benchCompareRunning else s.benchCompareQ4Q8Btn)
                        }
                        OutlinedButton(
                            onClick = onRunRefine7b,
                            enabled = !busy
                        ) {
                            Text(if (uiState.isRefine7bRunning) s.benchRun7bRunning else s.benchRun7bBtn)
                        }
                        Button(
                            onClick = onRunSm8850Audit,
                            enabled = !busy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.secondary
                            )
                        ) {
                            Text(if (uiState.isSm8850AuditRunning) s.benchSm8850AuditRunning else s.benchRunSm8850AuditBtn)
                        }
                    }
                    if (uiState.isSingleRunning || uiState.isComparisonRunning || uiState.isRefine7bRunning || uiState.isSm8850AuditRunning) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    if (uiState.singleProgressText.isNotEmpty()) {
                        Text(uiState.singleProgressText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    uiState.lastError?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }

        item {
            ZhEnBenchmarkCard(
                uiState = uiState,
                asrThreads = asrThreads,
                busy = busy,
                onPickZhEnAudio = onPickZhEnAudio,
                onResetZhEnAudio = onResetZhEnAudio,
                onSetZhEnParams = onSetZhEnParams,
                onRunXAsrBench = onRunXAsrBench,
                onRunSenseVoiceBench = onRunSenseVoiceBench,
                onRunZhEnCompare = onRunZhEnCompare
            )
        }

        uiState.zhEnComparison?.let { zhCmp ->
            item {
                ZhEnComparisonCard(zhCmp)
            }
        }

        uiState.mtComparison?.let { cmp ->
            item {
                MtComparisonCard(cmp)
            }
        }

        uiState.sm8850AuditSummary?.let { audit ->
            item {
                Sm8850AuditSummaryCard(audit)
            }
        }

        items(uiState.singleResults) { res ->
            SingleResultCard(res = res, canPlayPiper = res.moduleId == "tts" && uiState.lastPiperAudio != null, onPlayPiper = onPlayPiper)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ZhEnBenchmarkCard(
    uiState: BenchmarkUiState,
    asrThreads: Int,
    busy: Boolean,
    onPickZhEnAudio: () -> Unit,
    onResetZhEnAudio: () -> Unit,
    onSetZhEnParams: (Int?, String?) -> Unit,
    onRunXAsrBench: () -> Unit,
    onRunSenseVoiceBench: () -> Unit,
    onRunZhEnCompare: () -> Unit
) {
    val s = DkTheme.strings
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(s.benchZhEnTitleFmt.format(asrThreads), fontWeight = FontWeight.Bold)
            Text(
                text = if (uiState.customZhEnAudioUri == null) {
                    "sample_r2t2_zh_en.m4a"
                } else {
                    s.benchPickedZhEnAudio
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedButton(onClick = onPickZhEnAudio, enabled = !busy) {
                    Text(if (uiState.customZhEnAudioUri == null) s.benchPickZhEnAudio else s.benchPickedZhEnAudio)
                }
                if (uiState.customZhEnAudioUri != null) {
                    OutlinedButton(onClick = onResetZhEnAudio, enabled = !busy) {
                        Text(s.benchResetZhEnAudio)
                    }
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                listOf(160, 320).forEach { ms ->
                    FilterChip(
                        selected = uiState.zhEnChunkSizeMs == ms,
                        onClick = { onSetZhEnParams(ms, null) },
                        enabled = !busy,
                        label = { Text("X-ASR ${ms}ms") }
                    )
                }
                listOf("auto" to "SenseVoice 自动", "zh" to "中文", "en" to "英语").forEach { (lang, label) ->
                    FilterChip(
                        selected = uiState.senseVoiceLang == lang,
                        onClick = { onSetZhEnParams(null, lang) },
                        enabled = !busy,
                        label = { Text(label) }
                    )
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val btnPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                Button(
                    onClick = onRunXAsrBench,
                    enabled = !busy,
                    contentPadding = btnPadding
                ) {
                    Text(if (uiState.activeZhEnAction == ZhEnBenchAction.XASR) "..." else s.benchRunXAsr)
                }
                OutlinedButton(
                    onClick = onRunSenseVoiceBench,
                    enabled = !busy,
                    contentPadding = btnPadding
                ) {
                    Text(if (uiState.activeZhEnAction == ZhEnBenchAction.SENSEVOICE) "..." else s.benchRunSenseVoice)
                }
                OutlinedButton(
                    onClick = onRunZhEnCompare,
                    enabled = !busy,
                    contentPadding = btnPadding
                ) {
                    Text(if (uiState.activeZhEnAction == ZhEnBenchAction.COMPARE) "..." else s.benchRunZhEnCompare)
                }
            }

            if (uiState.isZhEnRunning) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (uiState.zhEnStatusText.isNotEmpty()) {
                Text(
                    text = uiState.zhEnStatusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (uiState.zhEnStatusText.startsWith("❌")) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    }
                )
            }

            // 截图同款白字稳定前缀 + 半透明灰字临时尾字实时预览区（仅在 X-ASR 运行或有流式输出时展示）
            val preview = uiState.zhEnLivePreview
            if (uiState.activeZhEnAction == ZhEnBenchAction.XASR || preview.fixedText.isNotEmpty() || preview.provisionalSuffix.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xD4181A1E), MaterialTheme.shapes.medium)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        "X-ASR 实时流式预览 · 块#${preview.chunkIndex} · ${"%.1f".format(preview.lastChunkLatencyMs)}ms",
                        color = Color(0x99FFFFFF),
                        style = MaterialTheme.typography.labelSmall
                    )
                    Text(
                        text = buildAnnotatedString {
                            withStyle(SpanStyle(color = Color.White)) {
                                append(preview.fixedText)
                            }
                            withStyle(SpanStyle(color = Color(0x7AFFFFFF))) {
                                append(preview.provisionalSuffix)
                            }
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }

            uiState.zhEnLastResult?.let { r ->
                HorizontalDivider()
                Text(
                    "${r.engineName} (${r.modeLabel}) · 加载 ${"%.0f".format(r.loadMs)}ms · RTF ${"%.4f".format(r.rtf)} · " +
                        "块P50/P95 ${"%.1f".format(r.chunkLatencyP50Ms)}/${"%.1f".format(r.chunkLatencyP95Ms)}ms · " +
                        "VmRSS +${"%.1f".format(r.nativeRssDeltaKb / 1024.0)}MB · 卸载回落 ${"%.1f".format(r.unloadedNativeRssDropKb / 1024.0)}MB",
                    style = MaterialTheme.typography.bodySmall
                )
                if (r.outputText.isNotBlank()) {
                    Text("输出: ${r.outputText}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

@Composable
private fun ZhEnComparisonCard(cmp: ZhEnAsrComparisonResult) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("X-ASR 480ms 流式 vs SenseVoice INT8 同屏对比", fontWeight = FontWeight.Bold)
            listOfNotNull(cmp.xAsrStreaming, cmp.senseVoiceOffline).forEach { item: ZhEnAsrBenchDetail ->
                HorizontalDivider()
                Text("${item.engineName} (${item.modeLabel})", fontWeight = FontWeight.SemiBold)
                Text(
                    "加载 ${"%.0f".format(item.loadMs)}ms · RTF ${"%.4f".format(item.rtf)} · 延迟P50/P95 ${"%.1f".format(item.chunkLatencyP50Ms)}/${"%.1f".format(item.chunkLatencyP95Ms)}ms · VmRSS +${"%.1f".format(item.nativeRssDeltaKb / 1024.0)}MB · 卸载回落 ${"%.1f".format(item.unloadedNativeRssDropKb / 1024.0)}MB",
                    style = MaterialTheme.typography.bodySmall
                )
                Text("识别文本: ${item.outputText}", style = MaterialTheme.typography.bodySmall)
            }
            cmp.errorMessage?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun SingleResultCard(
    res: SingleModuleBenchResult,
    canPlayPiper: Boolean,
    onPlayPiper: () -> Unit
) {
    val badgeColor = when (res.status) {
        BenchStatus.PASSED -> Color(0xFF1B5E20)
        BenchStatus.FAILED -> MaterialTheme.colorScheme.error
        BenchStatus.SKIPPED -> Color(0xFF795548)
        else -> MaterialTheme.colorScheme.primary
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(res.moduleName, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Spacer(modifier = Modifier.width(8.dp))
                Text(res.status.name, color = badgeColor, fontWeight = FontWeight.Bold)
            }
            if (res.status == BenchStatus.PASSED) {
                Text(
                    "加载: ${"%.1f".format(res.loadMs)}ms · 推理: ${"%.1f".format(res.inferenceMs)}ms · ${res.primaryMetricLabel}",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "VmRSS增量: +${"%.1f".format(res.nativeRssDeltaKb / 1024.0)}MB · PSS增量: +${"%.1f".format(res.totalPssDeltaKb / 1024.0)}MB · 峰值VmRSS: ${res.peakNativeRssKb / 1024}MB",
                    style = MaterialTheme.typography.labelSmall
                )
            }
            if (res.extraNotes.isNotBlank()) {
                Text(res.extraNotes, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
            }
            if (res.outputText.isNotBlank()) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Text(res.outputText, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
            res.errorMessage?.let {
                Text("错误: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (canPlayPiper) {
                OutlinedButton(onClick = onPlayPiper) {
                    Text("试听 Piper 丹麦语合成音频")
                }
            }
        }
    }
}

@Composable
private fun MtComparisonCard(cmp: MtComparisonResult) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Hy-MT3-1.8B Q4_K_M vs Q8_0 同屏对比", fontWeight = FontWeight.Bold)
            listOfNotNull(cmp.q4, cmp.q8).forEach { q ->
                HorizontalDivider()
                Text("${q.variantTag} (${q.fileName})", fontWeight = FontWeight.SemiBold)
                Text(
                    "加载 ${"%.0f".format(q.loadMs)}ms · 冷TTFT ${"%.1f".format(q.coldTtftMs)}ms · 第二次TTFT ${"%.1f".format(q.warmTtftMs)}ms · ${"%.1f".format(q.tokensPerSec)} tok/s · VmRSS +${"%.1f".format(q.nativeRssDeltaKb / 1024.0)}MB",
                    style = MaterialTheme.typography.bodySmall
                )
                Text("首次丹→中: ${q.coldDaToZhOutput}", style = MaterialTheme.typography.bodySmall)
                Text("第二次丹→中（复用 ${q.cachedPrefixTokens} 词元）: ${q.daToZhOutput}", style = MaterialTheme.typography.bodySmall)
                Text("中→丹: ${q.zhToDaOutput}", style = MaterialTheme.typography.bodySmall)
            }
            cmp.errorMessage?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StressTab(
    uiState: BenchmarkUiState,
    stressState: StressLiveState,
    micCaptureDisabled: Boolean = false,
    onStartStress: () -> Unit,
    onStopStress: () -> Unit,
    onExportJson: () -> Unit,
    onExportMd: () -> Unit
) {
    val cfg = stressState.config
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("模拟会议并发与温控压测参数（支持运行中实时调核）", fontWeight = FontWeight.SemiBold)

                    Text("ASR 压测引擎路由（严格互斥，禁止双 ASR 同驻）", style = MaterialTheme.typography.labelMedium)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        listOf(
                            "PIANISSIMO_DA" to "丹麦语 pianissimo-da",
                            "PARAKEET_110M_DA_FP32" to "丹麦语 Parakeet-110M FP32",
                            "XASR_ZH_EN" to "中英 X-ASR 流式",
                            "SENSEVOICE_ZH_EN" to "中英 SenseVoice"
                        ).forEach { (mode, label) ->
                            FilterChip(
                                selected = cfg.asrEngineMode == mode,
                                onClick = {
                                    StressTestCoordinator.updateConfig { it.copy(asrEngineMode = mode) }
                                },
                                enabled = !stressState.isRunning,
                                label = { Text(label) }
                            )
                        }
                    }

                    Text("ASR (sherpa-onnx) 线程数: ${cfg.asrThreads} 核")
                    Slider(
                        value = cfg.asrThreads.toFloat(),
                        onValueChange = { v ->
                            StressTestCoordinator.updateConfig { it.copy(asrThreads = v.roundToInt().coerceIn(1, 6)) }
                        },
                        valueRange = 1f..6f,
                        steps = 4
                    )

                    Text("MT (llama.cpp Hy-MT3) 线程数: ${cfg.mtThreads} 核")
                    Slider(
                        value = cfg.mtThreads.toFloat(),
                        onValueChange = { v ->
                            StressTestCoordinator.updateConfig { it.copy(mtThreads = v.roundToInt().coerceIn(1, 8)) }
                        },
                        valueRange = 1f..8f,
                        steps = 6
                    )

                    Text("压测目标时长: ${cfg.targetMinutes} 分钟")
                    Slider(
                        value = cfg.targetMinutes.toFloat(),
                        onValueChange = { v ->
                            StressTestCoordinator.updateConfig { it.copy(targetMinutes = v.roundToInt().coerceIn(1, 30)) }
                        },
                        enabled = !stressState.isRunning,
                        valueRange = 1f..30f,
                        steps = 28
                    )

                    ToggleRow("叠加 CAM++ 声纹特征提取", cfg.enableSpeakerEmbedding) { checked ->
                        StressTestCoordinator.updateConfig { it.copy(enableSpeakerEmbedding = checked) }
                    }
                    ToggleRow("叠加 1.5s 灰字预览重解负载", cfg.enablePreviewReDecode) { checked ->
                        StressTestCoordinator.updateConfig { it.copy(enablePreviewReDecode = checked) }
                    }
                    ToggleRow("叠加硬件 MediaCodec M4A 编码落盘", cfg.enableM4aEncoding, enabled = !stressState.isRunning) { checked ->
                        StressTestCoordinator.updateConfig { it.copy(enableM4aEncoding = checked) }
                    }
                    ToggleRow("模拟息屏智能降频（停预览+MT限2核）", cfg.simulateScreenOffThrottle) { checked ->
                        StressTestCoordinator.updateConfig { it.copy(simulateScreenOffThrottle = checked) }
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                    if (micCaptureDisabled) {
                        Text(
                            text = if (DkTheme.strings.isEnglish) {
                                "Foreground stress service disabled in offline no-mic build."
                            } else {
                                "离线无麦克风隔离构建已禁用前台并发压测服务。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val s = DkTheme.strings
                        if (!stressState.isRunning) {
                            Button(onClick = onStartStress, enabled = !micCaptureDisabled) {
                                Text(s.benchStressStart)
                            }
                        } else {
                            Button(
                                onClick = onStopStress,
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                            ) {
                                Text(s.benchStressStop)
                            }
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("实时遥测状态", fontWeight = FontWeight.SemiBold)
                    Text(stressState.statusMessage, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    Text(
                        "轮次: ${stressState.roundsCompleted} · ASR延迟: ${"%.0f".format(stressState.lastAsrMs)}ms · MT TTFT: ${"%.0f".format(stressState.lastMtTtftMs)}ms (${"%.1f".format(stressState.lastMtTps)} tok/s)",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "峰值 PSS: ${stressState.peakTotalPssKb / 1024}MB · 峰值 VmRSS: ${stressState.peakNativeRssKb / 1024}MB · M4A: ${ModelRegistry.formatBytes(stressState.totalM4aBytes)}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    stressState.errorMessage?.let {
                        Text("错误: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    val s = DkTheme.strings
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedButton(onClick = onExportJson) { Text(s.benchExportJson) }
                        OutlinedButton(onClick = onExportMd) { Text(s.benchExportMd) }
                    }
                    uiState.exportedFiles?.let { files ->
                        Text(
                            "已保存:\n• ${files.jsonFile.absolutePath}\n• ${files.markdownFile.absolutePath}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }

        items(stressState.minuteSnapshots.reversed()) { snap ->
            MinuteSnapshotRow(snap)
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
private fun MinuteSnapshotRow(snap: StressMinuteSnapshot) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    "第 ${snap.minuteIndex} 分钟 (ASR/${snap.asrThreads}核 · MT/${snap.mtThreads}核)",
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("${"%.1f".format(snap.batteryTempC)}°C · ${snap.thermalStatusLabel}", fontWeight = FontWeight.Bold)
            }
            Text(
                "ASR P50/P95: ${"%.0f".format(snap.asrP50Ms)}/${"%.0f".format(snap.asrP95Ms)}ms (RTF ${"%.3f".format(snap.asrAvgRtf)}) · MT TTFT ${"%.0f".format(snap.mtAvgTtftMs)}ms (${"%.1f".format(snap.mtAvgTps)} tok/s)",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "峰值 VmRSS ${snap.nativeRssPeakKb / 1024}MB · PSS ${snap.totalPssPeakKb / 1024}MB · 电量 ${snap.batteryLevelPct}%${if (snap.thermalThrottled) " [L3高温降级]" else ""}",
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}

@Composable
private fun Sm8850AuditSummaryCard(audit: Sm8850AuditSummary) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "SM8850 线程梯度 & P9+P8 串联审计",
                fontWeight = FontWeight.Bold
            )
            Text(
                "建议默认核数：录音=${audit.recommendedRecordingThreads}核 / 空闲=${audit.recommendedIdleThreads}核",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
            if (audit.notes.isNotBlank()) {
                Text(audit.notes, style = MaterialTheme.typography.labelSmall)
            }
            audit.mtRows.forEach { r ->
                HorizontalDivider()
                Text(
                    "${r.quantTag} · ${r.threads}核 (${r.modelName})",
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "Prefill ${"%.1f".format(r.avgPrefillMs)}ms (${"%.1f".format(r.avgPrefillTps)} tok/s) · TTFT ${"%.1f".format(r.avgTtftMs)}ms · Decode P50/Min ${"%.1f".format(r.decodeTpsP50)}/${"%.1f".format(r.decodeTpsMin)} tok/s",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    "Δminflt=${r.deltaMinflt} Δmajflt=${r.deltaMajflt} · PSS=${"%.0f".format(r.totalPssMb)}MB · MemAvail=${"%.0f".format(r.memAvailableMb)}MB · SwapCached=${"%.1f".format(r.swapCachedMb)}MB",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace
                )
            }
            audit.e2eRows.forEach { e ->
                HorizontalDivider()
                Text(
                    "E2E [${e.clipLabel}] ASR ${"%.0f".format(e.asrMs)}ms (RTF ${"%.4f".format(e.asrRtf)}) · MT TTFT ${"%.0f".format(e.mtTtftMs)}ms (${"%.1f".format(e.mtTps)} tok/s) · 总延迟 ${"%.0f".format(e.totalE2eMs)}ms",
                    style = MaterialTheme.typography.bodySmall
                )
                Text("ASR: ${e.recognizedText}", style = MaterialTheme.typography.labelSmall)
                Text("MT: ${e.translatedText}", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}
