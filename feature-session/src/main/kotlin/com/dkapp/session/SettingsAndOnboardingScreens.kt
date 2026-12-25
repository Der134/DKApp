package com.dkapp.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.model.ModelSlot
import com.dkapp.data.prefs.AppPreferences
import com.dkapp.mt.SpokenLanguage
import com.dkapp.ui.AppIconPreview
import com.dkapp.ui.AppUiLanguage
import com.dkapp.ui.DkTheme
import com.dkapp.ui.DkThemeQuickSwitcher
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
    appIcons: List<AppIconPreview> = emptyList(),
    onSelectAppIcon: (String) -> Unit = {},
    onBack: () -> Unit,
    onOpenBenchmarkLab: () -> Unit
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val currentLanguage = DkTheme.language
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

    val overview = remember(settings.preferredMtQuant, settings.preferredDaAsr, settings.preferredZhEnAsr) {
        registry.scanOverview()
    }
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
                        text = s.settingsBackDaily,
                        style = DkType.meta.copy(fontSize = 13.sp),
                        color = c.inkSecondary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(onClick = onBack)
                            .padding(horizontal = 6.dp, vertical = 6.dp)
                    )
                    Text(
                        text = s.settingsTitle,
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
            // 0.0 界面语言零重启切换（中文 / English）
            SettingsGroupCard(title = s.settingsLangCardTitle) {
                Text(
                    text = s.settingsLangCardSub,
                    fontSize = 12.sp,
                    color = c.inkMuted
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    listOf(
                        AppUiLanguage.ZH to "中文界面",
                        AppUiLanguage.EN to "English"
                    ).forEach { (lang, label) ->
                        val selected = currentLanguage == lang
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (selected) c.accent.copy(alpha = 0.20f) else c.s2,
                            border = BorderStroke(1.dp, if (selected) c.accent else c.pillBorder),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 44.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { preferences.setUiLanguage(lang.code) }
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp)) {
                                Text(
                                    text = label,
                                    fontSize = 13.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) c.ink else c.inkSecondary,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }

            // 0.1 视觉与配色主题（北极冷钛 / 曜石暖金 / 户外日光）
            SettingsGroupCard(title = s.settingsThemeCardTitle) {
                DkThemeQuickSwitcher(
                    currentVariant = DkThemeVariant.fromKey(settings.uiTheme),
                    onSelectTheme = { preferences.setUiTheme(it.key) }
                )
            }

            // 0.2 打开应用时默认状态（自动开始聆听 | 自动待机 · 纯查词省电）
            val autoStartLockedOff = preferences.isAutoStartRecordingLockedOff
            SettingsGroupCard(title = s.settingsLaunchModeTitle) {
                Text(
                    text = if (autoStartLockedOff) {
                        if (s.isEnglish) {
                            "Offline no-mic build locks auto-start recording off."
                        } else {
                            "当前离线无麦克风构建已硬锁定为「自动待机」（不可开启自动录音）。"
                        }
                    } else {
                        s.settingsLaunchModeSub
                    },
                    fontSize = 12.sp,
                    color = if (autoStartLockedOff) c.warm else c.inkMuted
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    listOf(
                        Triple(true, s.settingsLaunchAutoTitle, s.settingsLaunchAutoSub),
                        Triple(false, s.settingsLaunchStandbyTitle, s.settingsLaunchStandbySub)
                    ).forEach { (isAuto, optionTitle, optionSub) ->
                        val selected = (settings.autoStartRecording == isAuto)
                        val optionEnabled = !autoStartLockedOff
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (selected) c.accent.copy(alpha = 0.20f) else c.s2,
                            border = BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) c.accent else c.pillBorder),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 66.dp)
                                .graphicsLayer { alpha = if (optionEnabled || !isAuto) 1f else 0.45f }
                                .clip(RoundedCornerShape(14.dp))
                                .clickable(enabled = optionEnabled) { preferences.setAutoStartRecording(isAuto) }
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = optionTitle,
                                    fontSize = 13.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) c.ink else c.inkSecondary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = optionSub,
                                    fontSize = 11.sp,
                                    lineHeight = 14.sp,
                                    color = if (selected) c.inkSecondary else c.inkMuted,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // 0.3 7 款丹麦风动态桌面图标网格预览卡
            if (appIcons.isNotEmpty()) {
                SettingsGroupCard(title = s.settingsIconsCardTitle) {
                    Text(
                        text = s.settingsIconsCardSub,
                        fontSize = 12.sp,
                        color = c.inkMuted
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        appIcons.forEach { icon ->
                            val selected = settings.appIcon.equals(icon.key, ignoreCase = true)
                            Column(
                                modifier = Modifier
                                    .width(86.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(if (selected) c.accent.copy(alpha = 0.14f) else c.s2)
                                    .border(
                                        width = if (selected) 1.5.dp else 0.75.dp,
                                        color = if (selected) c.accent else c.divider,
                                        shape = RoundedCornerShape(16.dp)
                                    )
                                    .clickable { onSelectAppIcon(icon.key) }
                                    .padding(horizontal = 6.dp, vertical = 10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(7.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(54.dp)
                                        .clip(RoundedCornerShape(14.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Image(
                                        painter = painterResource(icon.bgResId),
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                    Image(
                                        painter = painterResource(icon.fgResId),
                                        contentDescription = if (s.isEnglish) icon.enName else icon.zhName,
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .graphicsLayer {
                                                scaleX = 1.38f
                                                scaleY = 1.38f
                                            }
                                    )
                                }
                                Text(
                                    text = if (s.isEnglish) icon.enName else icon.zhName,
                                    fontSize = 11.5.sp,
                                    lineHeight = 14.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) c.ink else c.inkSecondary,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // 1. 本人声纹校准（免提通话弱化自声 · 72 根零分配声波环）
            SettingsGroupCard(title = s.settingsVoiceprintTitle) {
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
                            state.isEnrollingSelfVoice -> s.voiceprintRecordingHint
                            state.selfVoiceEnrolled -> s.voiceprintEnrolledHint
                            else -> s.voiceprintIdleHint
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
                            text = s.voiceprintBusySessionHint,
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
                                    state.isEnrollingSelfVoice -> s.voiceprintBtnRecording
                                    state.selfVoiceEnrolled -> s.voiceprintBtnReenroll
                                    else -> s.voiceprintBtnStart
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
                                Text(s.voiceprintBtnClear, fontSize = 13.sp, color = c.warm)
                            }
                        }
                    }
                }
            }

            // 2. Hy-MT3 量化切换
            SettingsGroupCard(title = s.settingsQuantTitle) {
                Text(
                    s.settingsQuantSub,
                    fontSize = 12.sp,
                    color = c.inkMuted
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "Q8_0" to s.settingsQuantQ8,
                        "Q4_K_M" to s.settingsQuantQ4,
                        "IQ4_XS" to s.settingsQuantIq4
                    ).forEach { (tag, label) ->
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

            // 3. 丹麦语听写默认引擎（与中英严格互斥）
            SettingsGroupCard(
                title = if (s.isEnglish) {
                    "Danish ASR Engine (Exclusive with ZH/EN)"
                } else {
                    "丹麦语听写默认引擎（与中英严格互斥）"
                }
            ) {
                val hasParakeet110m = overview.slotStatuses
                    .firstOrNull { it.slot == ModelSlot.ASR_PARAKEET_110M_FP32 }
                    ?.ready == true
                Text(
                    if (s.isEnglish) {
                        "pianissimo-da INT8 is the default baseline; Parakeet-110M FP32 (Path B) enforces 1-step decoder SHA-256 verification before load."
                    } else {
                        "pianissimo-da INT8 为默认基线；Parakeet-110M FP32（Path B）加载前强制校验 1-step 解码器指纹。"
                    },
                    fontSize = 12.sp,
                    color = c.inkMuted
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "PIANISSIMO_DA" to "pianissimo-da INT8 (P11)",
                        "PARAKEET_110M_FP32" to "Parakeet-110M FP32 (Path B)"
                    ).forEach { (key, label) ->
                        val enabled = key == "PIANISSIMO_DA" ||
                            hasParakeet110m ||
                            settings.preferredDaAsr.equals(key, ignoreCase = true)
                        FilterChip(
                            selected = settings.preferredDaAsr.equals(key, ignoreCase = true),
                            onClick = { coordinator.setPreferredDaAsr(key) },
                            enabled = enabled,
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

            // 4. 中英 ASR 首选与三语方向
            SettingsGroupCard(title = s.settingsAsrTitle) {
                Text(
                    s.settingsAsrSub,
                    fontSize = 12.sp,
                    color = c.inkMuted
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "XASR" to s.settingsAsrXasr,
                        "SENSEVOICE" to s.settingsAsrSenseVoice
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
                val curPair = s.langPairBadge(
                    SpokenLanguage.fromCode(settings.sourceLangCode, SpokenLanguage.DA).code,
                    SpokenLanguage.fromCode(settings.targetLangCode, SpokenLanguage.ZH).code
                )
                Text("${s.settingsCurrentPairPrefix}$curPair", fontSize = 12.sp, color = c.accent)
            }

            // 4. 日常偏好
            SettingsGroupCard(title = s.settingsPrefsTitle) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = rateDraft,
                        onValueChange = { rateDraft = it },
                        label = { Text(s.settingsRateLabel) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = { rateDraft.toDoubleOrNull()?.let { preferences.setDkkToCnyRate(it) } },
                        colors = ButtonDefaults.buttonColors(containerColor = c.ink, contentColor = c.bg),
                        modifier = Modifier.heightIn(min = 42.dp)
                    ) {
                        Text(s.save)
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
                        Text(s.settingsDefaultNrTitle, fontSize = 14.5.sp, color = c.ink)
                        Text(s.settingsDefaultNrSub, fontSize = 12.sp, color = c.inkMuted)
                    }
                    Switch(
                        checked = settings.outdoorNoiseReduction,
                        onCheckedChange = { preferences.setOutdoorNoiseReduction(it) }
                    )
                }
            }

            // 5. 端侧离线模型清单（双行结构：标题 + 右侧短状态胶囊 + 换行完整元信息）
            SettingsGroupCard(title = s.settingsModelsTitle) {
                ModelStatusLine(
                    name = "Silero VAD v5",
                    ready = overview.sileroVadBuiltIn,
                    statusLabel = if (overview.sileroVadBuiltIn) s.builtIn else s.missing
                )
                overview.slotStatuses.forEach { slot ->
                    val detailText = when {
                        slot.ready -> slot.detailText
                        slot.detailText.startsWith("未导入") && s.isEnglish -> null
                        else -> slot.detailText
                    }
                    ModelStatusLine(
                        name = slot.slot.displayName,
                        ready = slot.ready,
                        statusLabel = if (slot.ready) s.okReady else s.notImported,
                        detail = detailText
                    )
                }
            }

            // 6. Benchmark Lab 永久保留入口
            SettingsGroupCard(title = s.settingsBenchmarkTitle) {
                Text(
                    s.settingsBenchmarkSub,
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
                    Text(s.settingsBenchmarkBtn, fontWeight = FontWeight.Medium)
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
    statusLabel: String,
    detail: String? = null
) {
    val c = DkTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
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
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                color = c.ink,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = statusLabel,
                style = DkType.monoMeta.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                color = if (ready) c.accent else c.warm,
                maxLines = 1,
                softWrap = false
            )
        }
        if (!detail.isNullOrBlank()) {
            Text(
                text = detail,
                style = DkType.monoMeta.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                color = if (ready) c.inkSecondary else c.inkMuted,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp)
            )
        }
    }
}

@Composable
fun ModelOnboardingScreen(
    registry: ModelRegistry,
    onRefreshCheck: () -> Unit,
    onOpenBenchmarkModels: () -> Unit
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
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
            text = s.onboardingTitle,
            fontSize = 20.sp,
            fontWeight = FontWeight.Medium,
            color = c.ink,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = s.onboardingSub,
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
                overview.slotStatuses.forEach { slotSt ->
                    ModelStatusLine(
                        name = slotSt.slot.displayName,
                        ready = slotSt.ready,
                        statusLabel = if (slotSt.ready) s.okReady else s.missing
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
            Text(s.onboardingImportBtn)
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
            Text(s.onboardingRecheckBtn, color = c.ink)
        }
    }
}
