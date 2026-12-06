package com.dkapp.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.prefs.AppPreferences
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.TrilingualLanguageRouter

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    registry: ModelRegistry,
    preferences: AppPreferences,
    coordinator: DailySessionCoordinator,
    onBack: () -> Unit,
    onOpenBenchmarkLab: () -> Unit
) {
    val settings by preferences.settings.collectAsState()
    val state by coordinator.uiState.collectAsState()
    val overview = remember(settings.preferredMtQuant, settings.preferredZhEnAsr) { registry.scanOverview() }
    var rateDraft by remember(settings.dkkToCnyRate) {
        mutableStateOf(String.format(java.util.Locale.US, "%.2f", settings.dkkToCnyRate))
    }

    Scaffold(
        topBar = {
            Surface(tonalElevation = 2.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    TextButton(onClick = onBack) { Text("← 返回日常听译") }
                    Text("设置与端侧引擎", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                    Spacer(Modifier.weight(0.2f))
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Hy-MT3 量化切换（Q8_0 默认优先）
            Card(shape = RoundedCornerShape(14.dp)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Hy-MT3-1.8B 默认量化权重", fontWeight = FontWeight.Bold)
                    Text(
                        "OPPO Find X9 Ultra 真机实测 Q8_0 首字更低、生成更快；缺失时自动回退至 Q4_K_M。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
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
                                label = { Text(label) }
                            )
                        }
                    }
                }
            }

            // 1.5 中英 ASR 首选与当前三语路由
            Card(shape = RoundedCornerShape(14.dp)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("中英听写默认引擎（与丹麦语严格互斥）", fontWeight = FontWeight.Bold)
                    Text(
                        "X-ASR 480ms 为真流式边说边出字（RTF ~0.06）；SenseVoice 为整段离线高精版（RTF ~0.03）。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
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
                                label = { Text(label) }
                            )
                        }
                    }
                    val curPair = TrilingualLanguageRouter.pairBadge(
                        SpokenLanguage.fromCode(settings.sourceLangCode, SpokenLanguage.DA),
                        SpokenLanguage.fromCode(settings.targetLangCode, SpokenLanguage.ZH)
                    )
                    Text("当前默认听译方向：$curPair（可在主界面顶部语种胶囊随时一键切换）", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                }
            }

            // 2. 离线固定汇率与启动行为
            Card(shape = RoundedCornerShape(14.dp)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("日常换算与启动偏好", fontWeight = FontWeight.Bold)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = rateDraft,
                            onValueChange = { rateDraft = it },
                            label = { Text("1 DKK 折合人民币 (CNY)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(onClick = {
                            rateDraft.toDoubleOrNull()?.let { preferences.setDkkToCnyRate(it) }
                        }) {
                            Text("保存")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("冷启动直进日常即开即录", fontWeight = FontWeight.Medium)
                            Text("跳过首屏菜单，1 秒内开始采集与识别", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = settings.autoStartRecording,
                            onCheckedChange = { preferences.setAutoStartRecording(it) }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("默认启用「户外抗噪」", fontWeight = FontWeight.Medium)
                            Text("80Hz 高通防风滤波 + 抬高 VAD 门限", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = settings.outdoorNoiseReduction,
                            onCheckedChange = { preferences.setOutdoorNoiseReduction(it) }
                        )
                    }
                }
            }

            // 2.5 本人声纹校准（免提通话弱化自声）
            Card(shape = RoundedCornerShape(14.dp)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("免提通话本人声纹校准（弱化自声）", fontWeight = FontWeight.Bold)
                    Text(
                        text = "切至「免提通话」模式时，若识别到本人声音（CAM++ 余弦 ≥ 0.72），将标记为「我 (本人)」并自动跳过翻译与 4 行穿透条带占位。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (state.selfVoiceEnrolled) "状态：已录入本人声纹" else "状态：未录入",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (state.selfVoiceEnrolled) Color(0xFF059669) else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (state.isSessionRunning) {
                        Text(
                            text = "当前正在实时听译中，请先返回主界面点击「结束」后再录入 5 秒本人声纹。",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    state.selfVoiceEnrollStatus?.let { msg ->
                        Text(msg, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Button(
                            onClick = { coordinator.enrollSelfVoiceprint() },
                            enabled = !state.isEnrollingSelfVoice && !state.isSessionRunning
                        ) {
                            Text(if (state.isEnrollingSelfVoice) "正在采集 5 秒..." else "录制 5 秒本人声纹")
                        }
                        if (state.selfVoiceEnrolled) {
                            OutlinedButton(
                                onClick = { coordinator.clearSelfVoiceprint() },
                                enabled = !state.isEnrollingSelfVoice
                            ) {
                                Text("清除本人声纹")
                            }
                        }
                    }
                }
            }

            // 3. 本地离线模型状态概览
            Card(shape = RoundedCornerShape(14.dp)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("本地模型就绪状态（100% 物理零联网）", fontWeight = FontWeight.Bold)
                    Text(
                        text = if (overview.sileroVadBuiltIn) "· Silero VAD v5：已内置" else "· Silero VAD v5：缺失",
                        fontSize = 13.sp
                    )
                    overview.slotStatuses.forEach { slot ->
                        val statusLine = if (slot.ready) {
                            "· ${slot.slot.displayName}：就绪（${slot.detailText}）"
                        } else if (slot.detailText.startsWith("未导入")) {
                            "· ${slot.slot.displayName}：${slot.detailText}"
                        } else {
                            "· ${slot.slot.displayName}：未导入（${slot.detailText}）"
                        }
                        Text(
                            text = statusLine,
                            fontSize = 12.sp,
                            color = if (slot.ready) Color(0xFF059669) else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // 4. M1 Benchmark Lab 永久保留入口
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("性能体检与压测实验室（Benchmark Lab）", fontWeight = FontWeight.Bold)
                    Text(
                        "完整保留 M1 单体体检、Q4/Q8 同屏对比、SAF 模型导入、15 分钟模拟会议温控压测与报告导出功能。",
                        fontSize = 12.sp
                    )
                    Button(
                        onClick = onOpenBenchmarkLab,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("进入性能体检（Benchmark Lab）")
                    }
                }
            }
        }
    }
}

@Composable
fun ModelOnboardingScreen(
    registry: ModelRegistry,
    onRefreshCheck: () -> Unit,
    onOpenBenchmarkModels: () -> Unit
) {
    val overview = remember(registry) { registry.scanOverview() }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("欢迎使用 DKApp 纯离线丹麦语听译", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))
        Text(
            "本应用严守零联网隐私红线，核心大模型需先存放至本机专属目录或通过 SAF 导入（ASR INT8、Hy-MT3 GGUF、CAM++）。",
            fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(16.dp))
        Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                overview.slotStatuses.forEach { s ->
                    Text(
                        text = "${if (s.ready) "[就绪]" else "[缺失]"} ${s.slot.displayName}",
                        fontWeight = if (s.ready) FontWeight.Normal else FontWeight.SemiBold,
                        color = if (s.ready) Color(0xFF059669) else MaterialTheme.colorScheme.error
                    )
                }
            }
        }
        Spacer(Modifier.height(18.dp))
        Button(onClick = onOpenBenchmarkModels, modifier = Modifier.fillMaxWidth()) {
            Text("前往模型管理（SAF 一键导入模型）")
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onRefreshCheck, modifier = Modifier.fillMaxWidth()) {
            Text("已完成 ADB 推送 · 立即校验并进入日常模式")
        }
    }
}
