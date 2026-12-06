package com.dkapp.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.prefs.AppPreferences
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.TrilingualLanguageRouter
import com.dkapp.ui.DkTheme
import com.dkapp.ui.DkThemeVariant
import com.dkapp.ui.DkType
import com.dkapp.ui.VoiceprintCalibrationRing
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    registry: ModelRegistry,
    preferences: AppPreferences,
    coordinator: DailySessionCoordinator,
    onBack: () -> Unit,
    onOpenBenchmarkLab: () -> Unit
) {
    val c = DkTheme.colors
    val settings by preferences.settings.collectAsState()
    val state by remember(coordinator) {
        coordinator.uiState
            .map { it.copy(waveformRms = 0f, elapsedMs = 0L) }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        initialValue = remember { coordinator.uiState.value.copy(waveformRms = 0f, elapsedMs = 0L) }
    )
    val rmsState = remember(coordinator) {
        coordinator.uiState
            .map { it.waveformRms }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = 0f)
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isFrozen = !lifecycleState.isAtLeast(Lifecycle.State.RESUMED)

    val overview = remember(settings.preferredMtQuant, settings.preferredZhEnAsr) { registry.scanOverview() }
    var rateDraft by remember(settings.dkkToCnyRate) {
        mutableStateOf(String.format(java.util.Locale.US, "%.2f", settings.dkkToCnyRate))
    }

    Scaffold(
        containerColor = c.bg,
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(c.s1)
                    .statusBarsPadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "← 日常听译",
                        style = DkType.meta.copy(fontSize = 13.sp),
                        color = c.inkSecondary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(onClick = onBack)
                            .padding(horizontal = 6.dp, vertical = 6.dp)
                    )
                    Text(
                        text = "设置与端侧引擎",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.ink
                    )
                    Spacer(Modifier.weight(0.15f))
                }
                HorizontalDivider(thickness = 0.5.dp, color = c.divider)
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(c.bg)
                .padding(innerPadding)
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 0. 视觉与配色主题（北极冷钛 / 曜石暖金 / 户外日光）
            SettingsGroupCard(title = "外观气质与室外可读性（零位图纯代码渲染）") {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    DkThemeVariant.entries.forEach { variant ->
                        FilterChip(
                            selected = DkThemeVariant.fromKey(settings.uiTheme) == variant,
                            onClick = { preferences.setUiTheme(variant.key) },
                            modifier = Modifier.heightIn(min = 40.dp),
                            label = { Text(variant.label, fontSize = 13.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = c.accent.copy(alpha = 0.22f),
                                selectedLabelColor = c.ink
                            )
                        )
                    }
                }
            }

            // 1. 本人声纹校准（免提通话弱化自声 · 72 根零分配声波环）
            SettingsGroupCard(title = "本人声纹 · 免提通话") {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    VoiceprintCalibrationRing(
                        isRecording = state.isEnrollingSelfVoice,
                        isEnrolled = state.selfVoiceEnrolled,
                        frozen = isFrozen,
                        rms = { rmsState.value }
                    )
                    Text(
                        text = when {
                            state.isEnrollingSelfVoice -> "正在采集 · 请以自然音量朗读 5 秒"
                            state.selfVoiceEnrolled -> "已校准本人声纹（CAM++ 余弦 ≥ 0.72 跳过自声译文与穿透占位）"
                            else -> "尚未录入（仅在「免提通话」模式下弱化本机发言）"
                        },
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        color = if (state.selfVoiceEnrolled) c.accent else c.inkMuted,
                        textAlign = TextAlign.Center
                    )
                    state.selfVoiceEnrollStatus?.let { msg ->
                        Text(msg, fontSize = 12.sp, color = c.accent, textAlign = TextAlign.Center)
                    }
                    if (state.isSessionRunning) {
                        Text(
                            text = "当前正在实时听译中，请先返回主界面点击「结束本场」后再录入 5 秒本人声纹。",
                            fontSize = 11.5.sp,
                            color = c.warm,
                            textAlign = TextAlign.Center
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Button(
                            onClick = { coordinator.enrollSelfVoiceprint() },
                            enabled = !state.isEnrollingSelfVoice && !state.isSessionRunning,
                            colors = ButtonDefaults.buttonColors(containerColor = c.ink, contentColor = c.bg),
                            modifier = Modifier.heightIn(min = 42.dp)
                        ) {
                            Text(
                                text = when {
                                    state.isEnrollingSelfVoice -> "采集中..."
                                    state.selfVoiceEnrolled -> "重新录制 5 秒声纹"
                                    else -> "录制 5 秒本人声纹"
                                },
                                fontSize = 13.sp
                            )
                        }
                        if (state.selfVoiceEnrolled) {
                            OutlinedButton(
                                onClick = { coordinator.clearSelfVoiceprint() },
                                enabled = !state.isEnrollingSelfVoice,
                                border = BorderStroke(1.dp, c.warm.copy(alpha = 0.4f)),
                                modifier = Modifier.heightIn(min = 42.dp)
                            ) {
                                Text("清除", fontSize = 13.sp, color = c.warm)
                            }
                        }
                    }
                }
            }

            // 2. Hy-MT3 量化切换
            SettingsGroupCard(title = "Hy-MT3-1.8B 默认量化权重") {
                Text(
                    "OPPO Find X9 Ultra 真机实测 Q8_0 首字更低、生成更快；缺失时自动回退至 Q4_K_M。",
                    fontSize = 12.sp,
                    color = c.inkMuted
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("Q8_0" to "Q8_0 (推荐优先)", "Q4_K_M" to "Q4_K_M (省内存)").forEach { (tag, label) ->
                        val hasFile = overview.ggufVariants.any { it.quantizationTag == tag }
                        FilterChip(
                            selected = settings.preferredMtQuant == tag,
                            onClick = { coordinator.updatePreferredMtQuant(tag) },
                            enabled = hasFile || settings.preferredMtQuant == tag,
                            modifier = Modifier.heightIn(min = 40.dp),
                            label = { Text(label, fontSize = 12.5.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = c.accent.copy(alpha = 0.22f),
                                selectedLabelColor = c.ink
                            )
                        )
                    }
                }
            }

            // 3. 中英 ASR 首选与三语方向
            SettingsGroupCard(title = "中英听写默认引擎（与丹麦语严格互斥）") {
                Text(
                    "X-ASR 480ms 为真流式边说边出字（RTF ~0.06）；SenseVoice 为整段离线高精版（RTF ~0.03）。",
                    fontSize = 12.sp,
                    color = c.inkMuted
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "XASR" to "X-ASR 480ms 真流式",
                        "SENSEVOICE" to "SenseVoice INT8 高精"
                    ).forEach { (key, label) ->
                        FilterChip(
                            selected = settings.preferredZhEnAsr.equals(key, ignoreCase = true),
                            onClick = { coordinator.setPreferredZhEnAsr(key) },
                            modifier = Modifier.heightIn(min = 40.dp),
                            label = { Text(label, fontSize = 12.5.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = c.accent.copy(alpha = 0.22f),
                                selectedLabelColor = c.ink
                            )
                        )
                    }
                }
                val curPair = TrilingualLanguageRouter.pairBadge(
                    SpokenLanguage.fromCode(settings.sourceLangCode, SpokenLanguage.DA),
                    SpokenLanguage.fromCode(settings.targetLangCode, SpokenLanguage.ZH)
                )
                Text("当前默认听译方向：$curPair", fontSize = 12.sp, color = c.accent)
            }

            // 4. 日常偏好
            SettingsGroupCard(title = "日常换算与启动偏好") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = rateDraft,
                        onValueChange = { rateDraft = it },
                        label = { Text("1 DKK 折合 CNY") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = { rateDraft.toDoubleOrNull()?.let { preferences.setDkkToCnyRate(it) } },
                        colors = ButtonDefaults.buttonColors(containerColor = c.ink, contentColor = c.bg),
                        modifier = Modifier.heightIn(min = 42.dp)
                    ) {
                        Text("保存")
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("冷启动直进日常即开即录", fontSize = 14.5.sp, color = c.ink)
                        Text("跳过首屏菜单，1 秒内开始采集与识别", fontSize = 12.sp, color = c.inkMuted)
                    }
                    Switch(
                        checked = settings.autoStartRecording,
                        onCheckedChange = { preferences.setAutoStartRecording(it) }
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("默认启用「户外抗噪」", fontSize = 14.5.sp, color = c.ink)
                        Text("80Hz 高通防风滤波 + 抬高 VAD 门限", fontSize = 12.sp, color = c.inkMuted)
                    }
                    Switch(
                        checked = settings.outdoorNoiseReduction,
                        onCheckedChange = { preferences.setOutdoorNoiseReduction(it) }
                    )
                }
            }

            // 5. 端侧离线模型清单（精简点 + 等宽右对齐容量）
            SettingsGroupCard(title = "端侧离线模型状态（100% 物理零联网）") {
                ModelStatusLine(
                    name = "Silero VAD v5",
                    ready = overview.sileroVadBuiltIn,
                    detail = if (overview.sileroVadBuiltIn) "已内置" else "缺失"
                )
                overview.slotStatuses.forEach { slot ->
                    val detail = when {
                        slot.ready -> "就绪 · ${slot.detailText}"
                        slot.detailText.startsWith("未导入") -> slot.detailText
                        else -> "未导入 · ${slot.detailText}"
                    }
                    ModelStatusLine(
                        name = slot.slot.displayName,
                        ready = slot.ready,
                        detail = detail
                    )
                }
            }

            // 6. Benchmark Lab 永久保留入口
            SettingsGroupCard(title = "性能体检与压测实验室（Benchmark Lab）") {
                Text(
                    "完整保留 M1 单体体检、Q4/Q8 同屏对比、SAF 模型导入、15 分钟模拟会议温控压测与报告导出功能。",
                    fontSize = 12.sp,
                    color = c.inkMuted
                )
                Button(
                    onClick = onOpenBenchmarkLab,
                    colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                ) {
                    Text("进入性能体检（Benchmark Lab）", fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}

@Composable
private fun SettingsGroupCard(
    title: String,
    content: @Composable () -> Unit
) {
    val c = DkTheme.colors
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = c.s1,
        border = BorderStroke(0.5.dp, c.divider)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = title,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Medium,
                color = c.ink
            )
            content()
        }
    }
}

@Composable
private fun ModelStatusLine(
    name: String,
    ready: Boolean,
    detail: String
) {
    val c = DkTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(if (ready) c.accent else c.warm)
        )
        Text(
            text = name,
            fontSize = 13.sp,
            color = c.ink,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = detail,
            style = DkType.monoMeta.copy(fontSize = 11.5.sp),
            color = if (ready) c.inkSecondary else c.warm,
            textAlign = TextAlign.End
        )
    }
}

@Composable
fun ModelOnboardingScreen(
    registry: ModelRegistry,
    onRefreshCheck: () -> Unit,
    onOpenBenchmarkModels: () -> Unit
) {
    val c = DkTheme.colors
    val overview = remember(registry) { registry.scanOverview() }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "欢迎使用 DKApp 纯离线丹麦语听译",
            fontSize = 20.sp,
            fontWeight = FontWeight.Medium,
            color = c.ink,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = "本应用严守零联网隐私红线，核心大模型需先存放至本机专属目录或通过 SAF 导入（ASR INT8、Hy-MT3 GGUF、CAM++）。",
            fontSize = 14.sp,
            color = c.inkMuted,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(16.dp))
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = c.s1,
            border = BorderStroke(0.5.dp, c.divider)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                overview.slotStatuses.forEach { s ->
                    ModelStatusLine(
                        name = s.slot.displayName,
                        ready = s.ready,
                        detail = if (s.ready) "就绪" else "缺失"
                    )
                }
            }
        }
        Spacer(Modifier.height(18.dp))
        Button(
            onClick = onOpenBenchmarkModels,
            colors = ButtonDefaults.buttonColors(containerColor = c.ink, contentColor = c.bg),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 46.dp)
        ) {
            Text("前往模型管理（SAF 一键导入模型）")
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = onRefreshCheck,
            contentPadding = PaddingValues(vertical = 10.dp),
            border = BorderStroke(1.dp, c.pillBorder),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
        ) {
            Text("已放好模型 · 重新检测进入", color = c.ink)
        }
    }
}
