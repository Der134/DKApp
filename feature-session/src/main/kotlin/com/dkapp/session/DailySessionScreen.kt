package com.dkapp.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dkapp.asr.SpeakerClusteringEngine
import com.dkapp.data.db.PinnedEntityRecord
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.TrilingualLanguageRouter
import com.dkapp.nlp.DanishEntity
import com.dkapp.nlp.EntityType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun DailySessionScreen(
    coordinator: DailySessionCoordinator,
    hasMicPermission: Boolean,
    onRequestMicPermission: () -> Unit,
    onOpenPreMeeting: () -> Unit,
    onOpenHistory: () -> Unit,
    onFinishedToReview: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onLaunchOverlay: () -> Unit = {}
) {
    val state by coordinator.uiState.collectAsState()
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    var autoStickToBottom by remember { mutableStateOf(true) }
    var lastSeenItemCount by remember { mutableIntStateOf(0) }
    var inspectedEntity by remember { mutableStateOf<DanishEntity?>(null) }
    var showRuntimeOcrSheet by remember { mutableStateOf(false) }
    var renamingSpeaker by remember { mutableStateOf<Pair<String, String>?>(null) }
    var highlightedUtteranceId by remember { mutableStateOf<String?>(null) }
    var isPinnedBarExpanded by remember { mutableStateOf(true) }
    var showLanguagePicker by remember { mutableStateOf(false) }

    LaunchedEffect(highlightedUtteranceId) {
        if (highlightedUtteranceId != null) {
            delay(2_200L)
            highlightedUtteranceId = null
        }
    }

    val totalDisplayCount = state.utterances.size + if (state.liveDraft != null) 1 else 0

    // 用户是否接近底部（距最后一项 <= 1 项视为处于底部，允许继续自动滚屏）
    val isAtBottom by remember(totalDisplayCount) {
        derivedStateOf {
            if (totalDisplayCount == 0) true
            else {
                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                lastVisible >= totalDisplayCount - 2
            }
        }
    }

    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress && !isAtBottom) {
            autoStickToBottom = false
        } else if (!listState.isScrollInProgress && isAtBottom) {
            autoStickToBottom = true
            lastSeenItemCount = totalDisplayCount
        }
    }

    LaunchedEffect(totalDisplayCount, state.liveDraft?.danishPreview) {
        if (totalDisplayCount > 0 && autoStickToBottom) {
            listState.animateScrollToItem((totalDisplayCount - 1).coerceAtLeast(0))
            lastSeenItemCount = totalDisplayCount
        }
    }

    val unseenCount = (totalDisplayCount - lastSeenItemCount).coerceAtLeast(0)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            DailyTopBar(
                state = state,
                onOpenLanguagePicker = { showLanguagePicker = true },
                onUpgradeMeeting = { coordinator.upgradeToMeeting() },
                onToggleOutdoorNr = { coordinator.toggleOutdoorNoiseReduction() },
                onToggleStar = { coordinator.toggleStarred() },
                onStopSession = { coordinator.stopSession() },
                onStopAndRefine = { coordinator.stopSessionAndRefineForReview(onFinishedToReview) },
                onOpenPreMeeting = onOpenPreMeeting,
                onOpenHistory = onOpenHistory,
                onOpenPromptSpeak = { coordinator.openPromptSpeak() },
                onOpenSettings = onOpenSettings,
                onLaunchOverlay = onLaunchOverlay
            )
        },
        bottomBar = {
            DailyBottomDock(
                state = state,
                hasMicPermission = hasMicPermission,
                onSlowReplay = { coordinator.openSlowReplay() },
                onCenterAction = {
                    if (!hasMicPermission) {
                        onRequestMicPermission()
                    } else {
                        coordinator.togglePauseResume()
                    }
                },
                onOpenPromptSpeak = { coordinator.openPromptSpeak() },
                onOpenRuntimeOcr = { showRuntimeOcrSheet = true },
                onStopAndRefine = { coordinator.stopSessionAndRefineForReview(onFinishedToReview) }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // 极简状态条（不遮挡主双语字幕舞台）
                CompactEngineStatusStrip(
                    statusText = state.engineReadyStatus,
                    quantTag = state.activeQuantTag,
                    isAsrMuted = state.isAsrInputMuted,
                    isWarming = state.isWarmingModels,
                    errorMessage = state.errorMessage,
                    onDismissError = { coordinator.clearError() }
                )

                // 点名轻震横幅提醒
                AnimatedVisibility(visible = !state.latestKeywordAlert.isNullOrBlank()) {
                    KeywordAlertBanner(
                        keyword = state.latestKeywordAlert ?: "",
                        onDismiss = { coordinator.clearLatestKeywordAlert() }
                    )
                }

                // 顶部 42dp 可折叠重点实参条（时间/周数/金额），点击跳转、长按消隐
                if (state.pinnedEntities.isNotEmpty()) {
                    PinnedEntitiesBar(
                        pinned = state.pinnedEntities,
                        expanded = isPinnedBarExpanded,
                        onToggleExpand = { isPinnedBarExpanded = !isPinnedBarExpanded },
                        onJumpToUtterance = { uttId ->
                            val idx = state.utterances.indexOfFirst { it.entity.id == uttId }
                            if (idx >= 0) {
                                autoStickToBottom = false
                                highlightedUtteranceId = uttId
                                coroutineScope.launch {
                                    listState.animateScrollToItem(idx)
                                }
                            }
                        },
                        onDismissEntity = { entityId -> coordinator.dismissPinnedEntity(entityId) }
                    )
                }

                // 主内容区（占屏 ≥ 75%）：自动滚动双语对照气泡流
                if (state.utterances.isEmpty() && state.liveDraft == null) {
                    EmptyBilingualStage(
                        sourceLang = state.sourceLang,
                        hasMicPermission = hasMicPermission,
                        isRecording = state.isRecordingActive,
                        onGrantPermission = onRequestMicPermission,
                        onStartDaily = { coordinator.startNewDailySession() },
                        onOpenPreMeeting = onOpenPreMeeting
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(state.utterances, key = { it.entity.id }) { item ->
                            BilingualUtteranceCard(
                                item = item,
                                speaker = state.speakers[item.entity.speakerClusterId],
                                isMeetingMode = state.isMeetingUpgraded,
                                isHighlighted = highlightedUtteranceId == item.entity.id,
                                isRedecoding = state.redecodingUtteranceId == item.entity.id,
                                onSpeakerClick = { clusterId, name ->
                                    renamingSpeaker = clusterId to name
                                },
                                onEntityClick = { ent -> inspectedEntity = ent },
                                onRedecodeClick = { coordinator.redecodeUtterance(item.entity.id) }
                            )
                        }
                        val draft = state.liveDraft
                        if (draft != null) {
                            item(key = "live_draft") {
                                LiveDraftCard(draft = draft)
                            }
                        }
                    }
                }
            }

            // 手动翻阅历史后显示「回到底部 (N 条新内容)」浮标
            AnimatedVisibility(
                visible = !autoStickToBottom && totalDisplayCount > 0,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
            ) {
                FloatingActionButton(
                    onClick = {
                        autoStickToBottom = true
                        lastSeenItemCount = totalDisplayCount
                        coroutineScope.launch {
                            listState.animateScrollToItem((totalDisplayCount - 1).coerceAtLeast(0))
                        }
                    },
                    containerColor = MaterialTheme.colorScheme.primary
                ) {
                    Text(
                        text = if (unseenCount > 0) "回到底部 ($unseenCount)" else "回到底部",
                        modifier = Modifier.padding(horizontal = 14.dp),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                }
            }
        }
    }

    if (state.slowReplay.isVisible) {
        SlowReplaySheet(
            replay = state.slowReplay,
            onSpeedSelected = { speed -> coordinator.replaySlowAgain(speed = speed) },
            onToggleSpeaker = { coordinator.replaySlowAgain(forceSpeaker = !state.slowReplay.forceSpeaker) },
            onReplayAgain = { coordinator.replaySlowAgain() },
            onDismiss = { coordinator.closeSlowReplay() }
        )
    }

    if (state.promptSpeak.isVisible) {
        PromptSpeakSheet(
            prompt = state.promptSpeak,
            quickPhrases = state.quickPhrases,
            onChineseChange = { coordinator.updatePromptChineseInput(it) },
            onTargetLangSelected = { lang -> coordinator.setPromptTargetLang(lang) },
            onTranslate = { coordinator.translatePromptChineseToDanish() },
            onToggleFlip180 = { coordinator.togglePromptFlip180() },
            onCategorySelected = { coordinator.selectPromptCategory(it) },
            onQuickPhraseSelected = { coordinator.applyQuickPhrase(it) },
            onSaveCustomPhrase = { coordinator.saveCurrentPromptAsQuickPhrase() },
            onPlayTts = { toOther -> coordinator.playPromptTts(toOther) },
            onDismiss = { coordinator.closePromptSpeak() }
        )
    }

    inspectedEntity?.let { ent ->
        AlertDialog(
            onDismissRequest = { inspectedEntity = null },
            title = { Text("丹麦语确定性解析 (${ent.type.name})") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("原始识别表达: ${ent.rawDanish}")
                    Text(
                        "标准换算结果: ${ent.normalizedDisplay}",
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (!ent.cnyApprox.isNullOrBlank()) {
                        Text("离线参考折算: ${ent.cnyApprox}（1 DKK ≈ ${state.settings.dkkToCnyRate} CNY）")
                    }
                    if (ent.isClockTrap) {
                        Text(
                            "时钟规则提示：丹麦语 halv <N> 指「(N-1):30」，送入 Hy-MT3 前已在内部副本自动预归一化以防直译偏差。",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { inspectedEntity = null }) { Text("知道了") }
            }
        )
    }

    if (showRuntimeOcrSheet) {
        GlossaryOcrSheet(
            title = "会中补拍白板 / 注入新词",
            defaultSavePersistent = false,
            onRecognizeUri = { uri -> coordinator.recognizeGlossaryImage(uri) },
            onImageCaptured = { uri -> coordinator.archiveOcrAttachmentForCurrentSession(uri) },
            onConfirmTerms = { entries, savePersistent ->
                coordinator.injectSessionGlossaryTerms(entries)
                if (savePersistent) {
                    entries.forEach { e ->
                        coordinator.saveGlossaryTerm(
                            danish = e.danishTerm,
                            chinese = e.preferredChinese ?: "",
                            aliasesCsv = e.aliases.joinToString(","),
                            persistent = true
                        )
                    }
                }
            },
            onDismiss = { showRuntimeOcrSheet = false }
        )
    }

    renamingSpeaker?.let { (clusterId, currentName) ->
        SpeakerRenameDialog(
            clusterId = clusterId,
            currentName = currentName,
            onConfirm = { newName ->
                coordinator.renameSpeaker(clusterId, newName)
                renamingSpeaker = null
            },
            onDismiss = { renamingSpeaker = null }
        )
    }

    if (showLanguagePicker) {
        LanguagePairPickerDialog(
            currentSource = state.sourceLang,
            currentTarget = state.targetLang,
            onApplyPair = { src, dst ->
                coordinator.setLanguagePair(src, dst)
                showLanguagePicker = false
            },
            onDismiss = { showLanguagePicker = false }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DailyTopBar(
    state: DailySessionUiState,
    onOpenLanguagePicker: () -> Unit,
    onUpgradeMeeting: () -> Unit,
    onToggleOutdoorNr: () -> Unit,
    onToggleStar: () -> Unit,
    onStopSession: () -> Unit,
    onStopAndRefine: () -> Unit,
    onOpenPreMeeting: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenPromptSpeak: () -> Unit,
    onOpenSettings: () -> Unit,
    onLaunchOverlay: () -> Unit
) {
    Surface(
        tonalElevation = 2.dp,
        color = MaterialTheme.colorScheme.surface
    ) {
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                    shape = RoundedCornerShape(50),
                    color = if (state.isMeetingUpgraded) Color(0xFF0F766E).copy(alpha = 0.18f)
                    else MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = if (state.isMeetingUpgraded) {
                            if (state.isCamppLoaded) "会议·CAM++" else "会议·挂载中"
                        } else "麦克风·日常",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (state.isMeetingUpgraded) Color(0xFF0F766E)
                        else MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }

                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                    modifier = Modifier.clickable(onClick = onOpenLanguagePicker)
                ) {
                    Text(
                        text = "${TrilingualLanguageRouter.pairBadge(state.sourceLang, state.targetLang)} ▾",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }

                OutlinedButton(
                    onClick = onLaunchOverlay,
                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp),
                    modifier = Modifier.height(30.dp)
                ) {
                    Text("悬浮窗", fontSize = 11.sp)
                }

                if (!state.isSessionRunning) {
                    OutlinedButton(
                        onClick = onOpenPreMeeting,
                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp),
                        modifier = Modifier.height(30.dp)
                    ) {
                        Text("新建会议", fontSize = 11.sp)
                    }
                } else if (!state.isMeetingUpgraded) {
                    OutlinedButton(
                        onClick = onUpgradeMeeting,
                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp),
                        modifier = Modifier.height(30.dp)
                    ) {
                        Text("转为会议", fontSize = 11.sp)
                    }
                } else {
                    OutlinedButton(
                        onClick = onOpenPromptSpeak,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.height(30.dp)
                    ) {
                        Text("提词", fontSize = 11.sp)
                    }
                }

                FilterChip(
                    selected = state.outdoorNoiseReduction,
                    onClick = onToggleOutdoorNr,
                    label = { Text("抗噪", fontSize = 11.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Color(0xFF0F766E).copy(alpha = 0.2f)
                    )
                )

                if (state.isSessionRunning) {
                    FilterChip(
                        selected = state.isStarred,
                        onClick = onToggleStar,
                        label = { Text(if (state.isStarred) "已星标" else "星标", fontSize = 11.sp) }
                    )
                }

            if (state.isSessionRunning) {
                OutlinedButton(
                    onClick = if (state.isMeetingUpgraded) onStopAndRefine else onStopSession,
                    enabled = !state.isRefiningSpeakers,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.height(30.dp),
                    border = BorderStroke(1.dp, Color(0xFFDC2626).copy(alpha = 0.6f))
                ) {
                    Text(
                        text = if (state.isMeetingUpgraded) "完成复盘" else "结束",
                        fontSize = 11.sp,
                        color = Color(0xFFDC2626)
                    )
                }
            }

            OutlinedButton(
                onClick = onOpenHistory,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.height(30.dp)
            ) {
                Text("历史", fontSize = 11.sp)
            }

            OutlinedButton(
                onClick = onOpenSettings,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.height(30.dp)
            ) {
                Text("设置", fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun CompactEngineStatusStrip(
    statusText: String,
    quantTag: String,
    isAsrMuted: Boolean,
    isWarming: Boolean,
    errorMessage: String?,
    onDismissError: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    if (isAsrMuted) Color(0xFFF59E0B).copy(alpha = 0.18f)
                    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                )
                .padding(horizontal = 14.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                if (isWarming) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(12.dp),
                        strokeWidth = 2.dp
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = if (isAsrMuted) "外放播放中 · 实时识别已自动静音防回录" else statusText,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = "Hy-MT3 $quantTag",
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
        }
        if (!errorMessage.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = errorMessage,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onDismissError) {
                        Text("关闭", fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyBilingualStage(
    sourceLang: SpokenLanguage,
    hasMicPermission: Boolean,
    isRecording: Boolean,
    onGrantPermission: () -> Unit,
    onStartDaily: () -> Unit,
    onOpenPreMeeting: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = if (!hasMicPermission) "需要麦克风权限以开启日常听译"
                else if (isRecording) "正在聆听${sourceLang.displayName}..."
                else "选择日常聊天或会前准备启动听译",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "100% 纯离线端侧推理 · 支持中/英/丹三语实时互译、halv 时钟陷阱、uge 周数与 DKK 折算，会后可选 Hy-MT3-7B 上下文精校",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!hasMicPermission) {
                Button(onClick = onGrantPermission) { Text("授予麦克风权限并开录") }
            } else if (!isRecording) {
                Button(onClick = onStartDaily) { Text("立即开始日常听译") }
                OutlinedButton(onClick = onOpenPreMeeting) { Text("会前准备 · 新建会议") }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PinnedEntitiesBar(
    pinned: List<PinnedEntityRecord>,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onJumpToUtterance: (String) -> Unit,
    onDismissEntity: (String) -> Unit
) {
    Surface(
        tonalElevation = 1.dp,
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                modifier = Modifier.clickable { onToggleExpand() }
            ) {
                Text(
                    text = if (expanded) "重点(${pinned.size}) ▾" else "重点(${pinned.size}) ▸",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
            if (expanded) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    pinned.forEach { rec ->
                        val chipColor = when (rec.entityType) {
                            EntityType.TIME.name -> Color(0xFF0284C7)
                            EntityType.WEEK_UGE.name -> Color(0xFF7C3AED)
                            EntityType.AMOUNT.name -> Color(0xFF059669)
                            EntityType.DATE.name -> Color(0xFF2563EB)
                            else -> Color(0xFF475569)
                        }
                        val label = buildString {
                            append(rec.normalizedDisplay)
                            if (!rec.cnyApprox.isNullOrBlank()) {
                                append(" ").append(rec.cnyApprox)
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = chipColor.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, chipColor.copy(alpha = 0.45f)),
                            modifier = Modifier.combinedClickable(
                                onClick = { onJumpToUtterance(rec.utteranceId) },
                                onLongClick = { onDismissEntity(rec.id) }
                            )
                        ) {
                            Text(
                                text = label,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = chipColor,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            } else {
                Text(
                    text = "已折叠 ${pinned.size} 条会议实参（点左侧展开）",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun KeywordAlertBanner(keyword: String, onDismiss: () -> Unit) {
    Surface(
        color = Color(0xFFDC2626).copy(alpha = 0.14f),
        border = BorderStroke(1.dp, Color(0xFFDC2626).copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "触发点名提醒词：「$keyword」",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFFB91C1C),
                modifier = Modifier.weight(1f)
            )
            TextButton(
                onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text("知道了", fontSize = 11.sp, color = Color(0xFFB91C1C))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BilingualUtteranceCard(
    item: LiveUtteranceItem,
    speaker: SpeakerEntity?,
    isMeetingMode: Boolean,
    isHighlighted: Boolean,
    isRedecoding: Boolean,
    onSpeakerClick: (clusterId: String, currentName: String) -> Unit,
    onEntityClick: (DanishEntity) -> Unit,
    onRedecodeClick: () -> Unit
) {
    val utt = item.entity
    val amberStroke = Color(0xFFD97706)
    val alertColor = Color(0xFFDC2626)
    val cardBorder = when {
        isHighlighted -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        utt.isKeywordAlerted -> BorderStroke(1.5.dp, alertColor.copy(alpha = 0.75f))
        utt.isLowConfidence -> BorderStroke(1.dp, amberStroke.copy(alpha = 0.55f))
        else -> null
    }
    val spkColorHex = speaker?.colorHex ?: SpeakerClusteringEngine.colorForClusterId(utt.speakerClusterId)
    val spkColor = remember(spkColorHex) {
        runCatching { Color(android.graphics.Color.parseColor(spkColorHex)) }.getOrDefault(Color(0xFF0284C7))
    }
    val spkName = speaker?.displayName ?: SpeakerClusteringEngine.defaultDisplayName(utt.speakerClusterId)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isHighlighted) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
        ),
        border = cardBorder
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (isMeetingMode || speaker != null) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = spkColor.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, spkColor.copy(alpha = 0.5f)),
                            modifier = Modifier.clickable { onSpeakerClick(utt.speakerClusterId, spkName) }
                        ) {
                            Text(
                                text = spkName,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = spkColor,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        text = formatTimestampRange(utt.startMs, utt.endMs),
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (utt.isKeywordAlerted) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = alertColor.copy(alpha = 0.14f)
                        ) {
                            Text(
                                text = "点名提醒",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = alertColor,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                if (utt.isLowConfidence) {
                    Text(
                        text = if (isRedecoding) "扩窗精解中..." else "疑有吞音 · 点重新精解",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = amberStroke,
                        modifier = Modifier.clickable(enabled = !isRedecoding) { onRedecodeClick() }
                    )
                }
            }

            // 上方：丹麦语原文（吞音句附淡琥珀虚线下划线）
            Text(
                text = utt.danishCorrected,
                fontSize = 15.sp,
                lineHeight = 21.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.90f),
                modifier = if (utt.isLowConfidence) {
                    Modifier.drawBehind {
                        drawLine(
                            color = amberStroke,
                            start = Offset(0f, size.height),
                            end = Offset(size.width, size.height),
                            strokeWidth = 3f,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
                        )
                    }
                } else Modifier
            )

            // 下方：高对比度译文
            when (utt.translationState) {
                TranslationStates.PENDING -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "离线翻译中...",
                            fontSize = 16.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                TranslationStates.SAME_LANG -> {
                    Text(
                        text = "（原文即目标语 · 免译）",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                else -> {
                    Text(
                        text = utt.chineseTranslation.ifBlank { "（无文本输出）" },
                        fontSize = 18.sp,
                        lineHeight = 25.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            // 确定性实体高亮胶囊（可点击查看规则明细）
            if (item.entities.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    item.entities.forEach { ent ->
                        val chipColor = when (ent.type) {
                            EntityType.TIME -> Color(0xFF0284C7)
                            EntityType.WEEK_UGE -> Color(0xFF7C3AED)
                            EntityType.AMOUNT -> Color(0xFF059669)
                            EntityType.DATE -> Color(0xFF2563EB)
                            EntityType.PERCENT -> Color(0xFFD97706)
                            EntityType.NUMBER_UNIT -> Color(0xFF475569)
                        }
                        val label = buildString {
                            append(ent.normalizedDisplay)
                            if (!ent.cnyApprox.isNullOrBlank()) {
                                append(" ")
                                append(ent.cnyApprox)
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = chipColor.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, chipColor.copy(alpha = 0.45f)),
                            modifier = Modifier.clickable { onEntityClick(ent) }
                        ) {
                            Text(
                                text = label,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = chipColor
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveDraftCard(draft: LiveDraftState) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.30f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "实时预览 · 进行中",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.primary
            )
            if (draft.fixedPreview.isNotEmpty() || draft.provisionalSuffix.isNotEmpty()) {
                val fixedColor = MaterialTheme.colorScheme.onSurface
                val suffixColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.58f)
                Text(
                    text = buildAnnotatedString {
                        withStyle(SpanStyle(color = fixedColor, fontWeight = FontWeight.Medium)) {
                            append(draft.fixedPreview)
                        }
                        withStyle(SpanStyle(color = suffixColor)) {
                            append(draft.provisionalSuffix)
                        }
                    },
                    fontSize = 15.sp
                )
            } else {
                Text(
                    text = draft.danishPreview,
                    fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (draft.chinesePreview.isNotBlank()) {
                Text(
                    text = draft.chinesePreview,
                    fontSize = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                )
            }
        }
    }
}

@Composable
private fun SpeakerRenameDialog(
    clusterId: String,
    currentName: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var input by remember { mutableStateOf(currentName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("标记说话人真实姓名 ($clusterId)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "改名后将锁定该声纹簇与全部历史句归属，会后 HAC 全局声纹精修亦不会覆盖。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("发言人名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(input) },
                enabled = input.isNotBlank()
            ) {
                Text("确认并锁定")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LanguagePairPickerDialog(
    currentSource: SpokenLanguage,
    currentTarget: SpokenLanguage,
    onApplyPair: (SpokenLanguage, SpokenLanguage) -> Unit,
    onDismiss: () -> Unit
) {
    var selectedSrc by remember { mutableStateOf(currentSource) }
    var selectedDst by remember { mutableStateOf(currentTarget) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("三语听译方向路由（中 · 英 · 丹）") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "源语言 (听写引擎将自动互斥切换，严禁双 ASR 同驻)",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    SpokenLanguage.sourceOptions.forEach { src ->
                        FilterChip(
                            selected = selectedSrc == src,
                            onClick = {
                                val (nSrc, nDst) = TrilingualLanguageRouter.normalizePair(src, selectedDst)
                                selectedSrc = nSrc
                                selectedDst = nDst
                            },
                            label = { Text(src.displayName, fontSize = 12.sp) }
                        )
                    }
                }
                Text(
                    "目标语言 (Hy-MT3 实时输出；与检测原语一致时自动跳过 MT)",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    SpokenLanguage.targetOptions.forEach { dst ->
                        FilterChip(
                            selected = selectedDst == dst,
                            onClick = {
                                val (nSrc, nDst) = TrilingualLanguageRouter.normalizePair(selectedSrc, dst)
                                selectedSrc = nSrc
                                selectedDst = nDst
                            },
                            label = { Text(dst.displayName, fontSize = 12.sp) }
                        )
                    }
                }
                if (selectedSrc != SpokenLanguage.ZH_EN_AUTO && selectedDst != selectedSrc) {
                    OutlinedButton(
                        onClick = {
                            val (nSrc, nDst) = TrilingualLanguageRouter.normalizePair(selectedDst, selectedSrc)
                            selectedSrc = nSrc
                            selectedDst = nDst
                        }
                    ) {
                        Text("⇄ 互换方向 (${selectedDst.shortLabel} → ${selectedSrc.shortLabel})", fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onApplyPair(selectedSrc, selectedDst) }) {
                Text("确认切换 (${TrilingualLanguageRouter.pairBadge(selectedSrc, selectedDst)})")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun DailyBottomDock(
    state: DailySessionUiState,
    hasMicPermission: Boolean,
    onSlowReplay: () -> Unit,
    onCenterAction: () -> Unit,
    onOpenPromptSpeak: () -> Unit,
    onOpenRuntimeOcr: () -> Unit,
    onStopAndRefine: () -> Unit
) {
    val isMeetingBar = state.isMeetingUpgraded && state.isSessionRunning
    Surface(
        tonalElevation = 6.dp,
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
        ) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // 左：日常「8秒慢放救急」 / 会议「补拍术语」
                Button(
                    onClick = if (isMeetingBar) onOpenRuntimeOcr else onSlowReplay,
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                ) {
                    Text(
                        text = if (isMeetingBar) "补拍术语\nOCR" else "8秒慢放\n救急",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = 16.sp
                    )
                }

                // 中：录制/暂停主控键 + 声波指示 + 计时
                Button(
                    onClick = onCenterAction,
                    enabled = !state.isRefiningSpeakers,
                    modifier = Modifier
                        .weight(1.1f)
                        .height(54.dp),
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = when {
                            !hasMicPermission -> MaterialTheme.colorScheme.primary
                            state.isRecordingActive && !state.isPaused -> Color(0xFFDC2626)
                            else -> MaterialTheme.colorScheme.primary
                        }
                    )
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LiveRmsWaveformIndicator(
                            rms = state.waveformRms,
                            active = state.isRecordingActive && !state.isPaused
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = when {
                                !hasMicPermission -> "授权开录"
                                !state.isSessionRunning -> "开始"
                                state.isPaused -> "继续 ${formatMmSs(state.elapsedMs)}"
                                else -> "暂停 ${formatMmSs(state.elapsedMs)}"
                            },
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // 右：日常「说丹麦语大字提词」 / 会议「停止并复盘」
                Button(
                    onClick = if (isMeetingBar) onStopAndRefine else onOpenPromptSpeak,
                    enabled = !state.isRefiningSpeakers,
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isMeetingBar) Color(0xFFB91C1C) else Color(0xFF0F766E),
                        contentColor = Color.White
                    )
                ) {
                    Text(
                        text = when {
                            state.isRefiningSpeakers -> "聚类\n精修中"
                            isMeetingBar -> "停止并\n复盘"
                            state.promptSpeak.targetLang == SpokenLanguage.EN -> "说英语\n大字提词"
                            else -> "说丹麦语\n大字提词"
                        },
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = 16.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveRmsWaveformIndicator(rms: Float, active: Boolean) {
    Canvas(modifier = Modifier.size(width = 18.dp, height = 18.dp)) {
        val bars = 3
        val barWidth = size.width / (bars * 2f)
        val norm = (rms * 5.5f).coerceIn(0.2f, 1.0f)
        val factors = floatArrayOf(0.55f, 1.0f, 0.65f)
        for (i in 0 until bars) {
            val h = if (active) size.height * (0.25f + 0.75f * norm * factors[i]) else size.height * 0.25f
            val x = i * barWidth * 2f + barWidth * 0.5f
            val yTop = (size.height - h) / 2f
            drawLine(
                color = Color.White,
                start = Offset(x, yTop),
                end = Offset(x, yTop + h),
                strokeWidth = barWidth
            )
        }
    }
}

private fun formatTimestampRange(startMs: Long, endMs: Long): String {
    return "${formatMmSs(startMs)} – ${formatMmSs(endMs)}"
}

private fun formatMmSs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    return "%02d:%02d".format(totalSec / 60L, totalSec % 60L)
}
