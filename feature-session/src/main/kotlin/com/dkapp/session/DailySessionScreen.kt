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
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.dkapp.asr.SpeakerClusteringEngine
import com.dkapp.data.db.AudioSources
import com.dkapp.data.db.PinnedEntityRecord
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.TrilingualLanguageRouter
import com.dkapp.mt.ClockReviewRequired
import com.dkapp.mt.NumberReviewRequired
import com.dkapp.mt.WeekReviewRequired
import com.dkapp.nlp.DanishEntity
import com.dkapp.ui.AcousticLevelHairline
import com.dkapp.ui.AppUiLanguage
import com.dkapp.ui.DkEntityPill
import com.dkapp.ui.DkRightSideSheet
import com.dkapp.ui.DkStrings
import com.dkapp.ui.DkStringsZh
import com.dkapp.ui.DkTappableWordText
import com.dkapp.ui.DkTheme
import com.dkapp.ui.DkThemeQuickSwitcher
import com.dkapp.ui.DkThemeVariant
import com.dkapp.ui.DkType
import com.dkapp.ui.DkWindowWidthTier
import com.dkapp.ui.LocalWindowWidthTier
import com.dkapp.ui.SilkOrb
import com.dkapp.ui.SilkOrbMode
import com.dkapp.ui.WordTapEvent
import com.dkapp.ui.consumeUpwardSheetOverscroll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private enum class LiveToolPaneTab {
    LOOKUP,
    PROMPT,
    OCR
}

internal data class PromptDockSpec(
    val targetLang: SpokenLanguage,
    val glyphText: String,
    val labelText: String
)

internal fun resolvePromptDockAction(
    sourceLang: SpokenLanguage,
    targetLang: SpokenLanguage,
    strings: DkStrings = DkStringsZh
): PromptDockSpec {
    return if (sourceLang == SpokenLanguage.DA || targetLang == SpokenLanguage.DA) {
        PromptDockSpec(
            targetLang = SpokenLanguage.DA,
            glyphText = "Da",
            labelText = strings.dockPromptDaLabel
        )
    } else {
        PromptDockSpec(
            targetLang = SpokenLanguage.EN,
            glyphText = "En",
            labelText = strings.dockPromptEnLabel
        )
    }
}

/**
 * 日常聊天 / 轻量化会议统一主舞台（P4 零高频重组架构）：
 * - 根视图通过 map(waveformRms=0f, elapsedMs=0L).distinctUntilChanged() 屏蔽音频帧/计时心跳，
 *   RMS 仅在 SilkOrb / AcousticLevelHairline draw 阶段读取，计时仅在叶子 Text 中收集；
 * - 单行 4 元素顶栏 + ⋯ 控制抽屉（含三路音源切换）+ 编辑式无卡片双语字幕流。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DailySessionScreen(
    coordinator: DailySessionCoordinator,
    hasMicPermission: Boolean,
    onRequestMicPermission: () -> Unit,
    onRequestMicPermissionAndStart: () -> Unit = onRequestMicPermission,
    onOpenPreMeeting: () -> Unit,
    onOpenHistory: () -> Unit,
    onFinishedToReview: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onLaunchOverlay: () -> Unit = {},
    embeddedInMainTabs: Boolean = false,
    onLookupWord: (
        event: WordTapEvent,
        sessionId: String?,
        utteranceId: String,
        startMs: Long,
        endMs: Long,
        sourceSentence: String
    ) -> Unit = { _, _, _, _, _, _ -> },
    onSaveOcrTermToWordbook: ((danish: String, chinese: String) -> Unit)? = null,
    quickLookupContent: (@Composable (Modifier) -> Unit)? = null,
    externalToolPaneTab: String? = null,
    onExternalToolPaneTabConsumed: () -> Unit = {},
    collapseToolPaneSignal: Int = 0,
    onBlockingModalStateChanged: (Boolean) -> Unit = {}
) {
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
    val isAnimFrozen = state.isScreenOff || !lifecycleState.isAtLeast(Lifecycle.State.RESUMED)

    val c = DkTheme.colors
    val s = DkTheme.strings
    val widthTier = LocalWindowWidthTier.current
    val isExpandedTier = widthTier == DkWindowWidthTier.EXPANDED
    val isMediumTier = widthTier == DkWindowWidthTier.MEDIUM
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
    var showControlDrawer by remember { mutableStateOf(false) }
    var isToolPaneExpanded by remember { mutableStateOf(true) }
    var activeToolTab by remember { mutableStateOf(LiveToolPaneTab.LOOKUP) }

    LaunchedEffect(externalToolPaneTab, isExpandedTier) {
        when (externalToolPaneTab?.uppercase()) {
            "LOOKUP" -> {
                if (isExpandedTier) {
                    isToolPaneExpanded = true
                    activeToolTab = LiveToolPaneTab.LOOKUP
                }
                onExternalToolPaneTabConsumed()
            }
            "PROMPT" -> {
                if (isExpandedTier) {
                    isToolPaneExpanded = true
                    activeToolTab = LiveToolPaneTab.PROMPT
                } else {
                    coordinator.openPromptSpeak()
                }
                onExternalToolPaneTabConsumed()
            }
            "OCR" -> {
                if (isExpandedTier) {
                    isToolPaneExpanded = true
                    activeToolTab = LiveToolPaneTab.OCR
                } else {
                    showRuntimeOcrSheet = true
                }
                onExternalToolPaneTabConsumed()
            }
        }
    }

    LaunchedEffect(collapseToolPaneSignal) {
        if (collapseToolPaneSignal > 0) {
            when {
                showControlDrawer -> showControlDrawer = false
                showLanguagePicker -> showLanguagePicker = false
                state.slowReplay.isVisible -> coordinator.closeSlowReplay()
                state.promptSpeak.isVisible -> coordinator.closePromptSpeak()
                showRuntimeOcrSheet -> showRuntimeOcrSheet = false
                inspectedEntity != null -> inspectedEntity = null
                renamingSpeaker != null -> renamingSpeaker = null
                isExpandedTier && isToolPaneExpanded -> isToolPaneExpanded = false
            }
        }
    }

    val hasAnyBlockingModal = showControlDrawer ||
        showLanguagePicker ||
        state.slowReplay.isVisible ||
        state.promptSpeak.isVisible ||
        showRuntimeOcrSheet ||
        inspectedEntity != null ||
        renamingSpeaker != null

    LaunchedEffect(hasAnyBlockingModal) {
        onBlockingModalStateChanged(hasAnyBlockingModal)
    }

    LaunchedEffect(highlightedUtteranceId) {
        if (highlightedUtteranceId != null) {
            delay(2_200L)
            highlightedUtteranceId = null
        }
    }

    val totalDisplayCount = state.utterances.size + if (state.liveDraft != null) 1 else 0
    val historyScroll = remember(listState) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f && listState.canScrollBackward) {
                    autoStickToBottom = false
                }
                return Offset.Zero
            }
        }
    }

    LaunchedEffect(totalDisplayCount, autoStickToBottom) {
        if (autoStickToBottom) lastSeenItemCount = totalDisplayCount
    }

    // 订阅实际滚动边界，覆盖译文换行、前句异步回填和警示条改变视口的情况。
    LaunchedEffect(listState) {
        snapshotFlow {
            Triple(autoStickToBottom, listState.isScrollInProgress, listState.canScrollForward)
        }.collect { (follow, moving, hasMore) ->
            if (!moving && !hasMore) {
                autoStickToBottom = true
            } else if (!moving && follow && hasMore) {
                launch {
                    val last = listState.layoutInfo.totalItemsCount - 1
                    if (last < 0 || !autoStickToBottom || listState.isScrollInProgress) return@launch
                    if (listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index != last) {
                        listState.scrollToItem(last)
                    }
                    val info = listState.layoutInfo
                    val tail = info.visibleItemsInfo.lastOrNull() ?: return@launch
                    val distance = tail.offset + tail.size + info.afterContentPadding - info.viewportEndOffset
                    if (autoStickToBottom && tail.index == last && distance > 0) {
                        listState.scrollBy(distance.toFloat())
                    }
                }
            }
        }
    }

    val unseenCount = (totalDisplayCount - lastSeenItemCount).coerceAtLeast(0)
    val bgBrush = remember(c.bgTopGlow, c.bg) {
        Brush.verticalGradient(colors = listOf(c.bgTopGlow, c.bg, c.bg))
    }

    val mainStageContent: @Composable (Modifier) -> Unit = { stageModifier ->
        Scaffold(
            modifier = stageModifier,
            containerColor = c.bg,
            topBar = {
                DailyTopBar(
                    state = state,
                    applyStatusBarPadding = !embeddedInMainTabs,
                    showFocusToggle = isExpandedTier,
                    isToolPaneExpanded = isToolPaneExpanded,
                    onToggleToolPane = { isToolPaneExpanded = !isToolPaneExpanded },
                    onOpenLanguagePicker = { showLanguagePicker = true },
                    onLaunchOverlay = onLaunchOverlay,
                    onOpenDrawer = { showControlDrawer = true }
                )
            },
            bottomBar = {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    DailyBottomDock(
                        coordinator = coordinator,
                        state = state,
                        rmsProvider = { rmsState.value },
                        frozen = isAnimFrozen,
                        hasMicPermission = hasMicPermission,
                        onSlowReplay = { coordinator.openSlowReplay() },
                        onCenterAction = {
                            if (!hasMicPermission) {
                                onRequestMicPermissionAndStart()
                            } else {
                                coordinator.togglePauseResume()
                            }
                        },
                        onOpenPromptSpeak = { targetLang ->
                            coordinator.setPromptTargetLang(targetLang)
                            if (isExpandedTier) {
                                isToolPaneExpanded = true
                                activeToolTab = LiveToolPaneTab.PROMPT
                            } else {
                                coordinator.openPromptSpeak()
                            }
                        },
                        onOpenRuntimeOcr = {
                            if (isExpandedTier) {
                                isToolPaneExpanded = true
                                activeToolTab = LiveToolPaneTab.OCR
                            } else {
                                showRuntimeOcrSheet = true
                            }
                        },
                        onStopOrFinish = {
                            if (state.isMeetingUpgraded) {
                                coordinator.stopSessionAndRefineForReview(onFinishedToReview)
                            } else {
                                coordinator.stopSession()
                            }
                        },
                        modifier = if (isMediumTier || (isExpandedTier && !isToolPaneExpanded)) {
                            Modifier.widthIn(max = if (isExpandedTier) 840.dp else 720.dp)
                        } else {
                            Modifier
                        }
                    )
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bgBrush)
                    .padding(innerPadding),
                contentAlignment = Alignment.TopCenter
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(
                            if (isMediumTier || (isExpandedTier && !isToolPaneExpanded)) {
                                Modifier.widthIn(max = if (isExpandedTier) 840.dp else 720.dp)
                            } else {
                                Modifier
                            }
                        )
                ) {
                TransientStatusNotice(
                    isAsrMuted = state.isAsrInputMuted,
                    captureBlockReason = state.captureBlockReason,
                    isWarming = state.isWarmingModels,
                    isThermalMtPaused = state.isThermalMtPaused,
                    pendingCatchUpCount = state.pendingCatchUpCount,
                    errorMessage = state.errorMessage,
                    onDismissError = { coordinator.clearError() }
                )

                AnimatedVisibility(visible = !state.latestKeywordAlert.isNullOrBlank()) {
                    KeywordAlertBanner(
                        keyword = state.latestKeywordAlert ?: "",
                        onDismiss = { coordinator.clearLatestKeywordAlert() }
                    )
                }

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
                                coroutineScope.launch { listState.animateScrollToItem(idx) }
                            }
                        },
                        onDismissEntity = { entityId -> coordinator.dismissPinnedEntity(entityId) }
                    )
                }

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
                            .fillMaxWidth()
                            .nestedScroll(historyScroll),
                        contentPadding = PaddingValues(
                            start = 22.dp, end = 20.dp, top = 8.dp,
                            bottom = if (state.errorMessage.isNullOrBlank()) 18.dp else 0.dp
                        ),
                        verticalArrangement = Arrangement.spacedBy(18.dp)
                    ) {
                        val lastIndex = state.utterances.lastIndex
                        itemsIndexed(state.utterances, key = { _, it -> it.entity.id }) { index, item ->
                            val isCurrent = (index == lastIndex && state.liveDraft == null)
                            BilingualUtteranceRow(
                                item = item,
                                partialText = state.pendingText?.takeIf {
                                    state.isSessionRunning && !state.isPaused && it.sessionId == state.sessionId &&
                                        it.sessionId == item.entity.sessionId && it.utteranceId == item.entity.id
                                }?.text,
                                speaker = state.speakers[item.entity.speakerClusterId],
                                defaultSourceLang = state.sourceLang,
                                isMeetingMode = state.isMeetingUpgraded,
                                isCurrentFocus = isCurrent,
                                isHighlighted = highlightedUtteranceId == item.entity.id,
                                isRedecoding = state.redecodingUtteranceId == item.entity.id,
                                onSpeakerClick = { clusterId, name ->
                                    renamingSpeaker = clusterId to name
                                },
                                onEntityClick = { ent -> inspectedEntity = ent },
                                onRedecodeClick = { coordinator.redecodeUtterance(item.entity.id) },
                                onWordTap = { ev ->
                                    onLookupWord(
                                        ev,
                                        state.sessionId,
                                        item.entity.id,
                                        item.entity.startMs,
                                        item.entity.endMs,
                                        item.entity.danishCorrected
                                    )
                                }
                            )
                            if (index < lastIndex || state.liveDraft != null) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(top = 14.dp),
                                    thickness = 0.5.dp,
                                    color = c.divider
                                )
                            }
                        }
                        val draft = state.liveDraft
                        if (draft != null) {
                            item(key = "live_draft") {
                                LiveDraftRow(draft = draft, sourceLang = state.sourceLang)
                            }
                        }
                    }
                }
            }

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
                        coroutineScope.launch {
                            listState.stopScroll(MutatePriority.UserInput)
                            autoStickToBottom = true
                        }
                    },
                    containerColor = c.s3,
                    contentColor = c.ink
                ) {
                    Text(
                        text = if (unseenCount > 0) s.scrollToBottomUnseen.format(unseenCount) else s.scrollToBottom,
                        modifier = Modifier.padding(horizontal = 14.dp),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
    }

    if (isExpandedTier && isToolPaneExpanded) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .background(c.bg)
        ) {
            mainStageContent(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )
            VerticalDivider(thickness = 0.5.dp, color = c.divider)
            LiveRightToolPane(
                activeTab = activeToolTab,
                onSelectTab = { activeToolTab = it },
                onCollapse = { isToolPaneExpanded = false },
                prompt = state.promptSpeak,
                quickPhrases = state.quickPhrases,
                coordinator = coordinator,
                quickLookupContent = quickLookupContent,
                onSaveOcrTermToWordbook = onSaveOcrTermToWordbook,
                modifier = Modifier
                    .width(380.dp)
                    .fillMaxHeight()
            )
        }
    } else {
        mainStageContent(Modifier.fillMaxSize())
    }

    if (showControlDrawer) {
        SessionControlDrawerSheet(
            state = state,
            currentLanguage = DkTheme.language,
            currentTheme = DkTheme.colors.variant,
            onSelectLanguage = { lang -> coordinator.setUiLanguage(lang.code) },
            onSelectTheme = { variant -> coordinator.setUiTheme(variant.key) },
            onSelectAudioSource = { src ->
                showControlDrawer = false
                coordinator.switchAudioSource(src)
            },
            onUpgradeMeeting = {
                showControlDrawer = false
                coordinator.upgradeToMeeting()
            },
            onOpenPreMeeting = {
                showControlDrawer = false
                onOpenPreMeeting()
            },
            onToggleStar = { coordinator.toggleStarred() },
            onToggleOutdoorNr = { coordinator.toggleOutdoorNoiseReduction() },
            onOpenHistory = {
                showControlDrawer = false
                onOpenHistory()
            },
            onOpenSettings = {
                showControlDrawer = false
                onOpenSettings()
            },
            onEndSession = {
                showControlDrawer = false
                if (state.isMeetingUpgraded) {
                    coordinator.stopSessionAndRefineForReview(onFinishedToReview)
                } else {
                    coordinator.stopSession()
                }
            },
            onDismiss = { showControlDrawer = false }
        )
    }

    if (showLanguagePicker) {
        LanguagePairBottomSheet(
            currentSource = state.sourceLang,
            currentTarget = state.targetLang,
            onApplyPair = { src, dst ->
                coordinator.setLanguagePair(src, dst)
                showLanguagePicker = false
            },
            onDismiss = { showLanguagePicker = false }
        )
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
        if (isMediumTier) {
            DkRightSideSheet(
                visible = true,
                onDismiss = { coordinator.closePromptSpeak() }
            ) {
                PromptSpeakPanelContent(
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
                    onDismiss = { coordinator.closePromptSpeak() },
                    showDismissButton = true,
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                )
            }
        } else {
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
    }

    inspectedEntity?.let { ent ->
        AlertDialog(
            onDismissRequest = { inspectedEntity = null },
            title = { Text(s.entityDialogTitlePrefix.format(ent.type.name)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(s.entityRawLabel.format(ent.rawDanish))
                    Text(
                        s.entityNormalizedLabel.format(ent.normalizedDisplay),
                        fontWeight = FontWeight.Bold,
                        color = c.accent
                    )
                    if (!ent.cnyApprox.isNullOrBlank()) {
                        Text(s.entityCnyApproxLabel.format(ent.cnyApprox, state.settings.dkkToCnyRate.toString()))
                    }
                    if (ent.isClockTrap) {
                        Text(
                            s.entityClockTrapHint,
                            fontSize = 12.sp,
                            color = c.inkMuted
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { inspectedEntity = null }) { Text(s.gotIt) }
            }
        )
    }

    if (showRuntimeOcrSheet) {
        if (isMediumTier) {
            DkRightSideSheet(
                visible = true,
                onDismiss = { showRuntimeOcrSheet = false }
            ) {
                GlossaryOcrPanelContent(
                    title = s.runtimeOcrTitle,
                    defaultSavePersistent = false,
                    onRecognizeUri = { uri -> coordinator.recognizeGlossaryImage(uri) },
                    onImageCaptured = { uri -> coordinator.archiveOcrAttachmentForCurrentSession(uri) },
                    onSaveTermToWordbook = onSaveOcrTermToWordbook,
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
                    onDismiss = { showRuntimeOcrSheet = false },
                    showDismissButton = true,
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                )
            }
        } else {
            GlossaryOcrSheet(
                title = s.runtimeOcrTitle,
                defaultSavePersistent = false,
                onRecognizeUri = { uri -> coordinator.recognizeGlossaryImage(uri) },
                onImageCaptured = { uri -> coordinator.archiveOcrAttachmentForCurrentSession(uri) },
                onSaveTermToWordbook = onSaveOcrTermToWordbook,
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
}

@Composable
private fun LiveRightToolPane(
    activeTab: LiveToolPaneTab,
    onSelectTab: (LiveToolPaneTab) -> Unit,
    onCollapse: () -> Unit,
    prompt: PromptSpeakState,
    quickPhrases: List<com.dkapp.data.db.QuickPhraseEntity>,
    coordinator: DailySessionCoordinator,
    quickLookupContent: (@Composable (Modifier) -> Unit)?,
    onSaveOcrTermToWordbook: ((danish: String, chinese: String) -> Unit)?,
    modifier: Modifier = Modifier
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    Column(
        modifier = modifier
            .background(c.s1)
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(
                LiveToolPaneTab.LOOKUP to s.liveToolTabLookup,
                LiveToolPaneTab.PROMPT to s.liveToolTabPrompt,
                LiveToolPaneTab.OCR to s.liveToolTabOcr
            ).forEach { (tab, label) ->
                FilterChip(
                    selected = activeTab == tab,
                    onClick = { onSelectTab(tab) },
                    label = { Text(label, fontSize = 12.sp, maxLines = 1, softWrap = false) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = c.accent.copy(alpha = 0.18f),
                        selectedLabelColor = c.accent
                    )
                )
            }
            Spacer(Modifier.weight(1f))
            TextButton(
                onClick = onCollapse,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(s.collapseBtn, fontSize = 12.sp, color = c.inkMuted)
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = c.divider)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            when (activeTab) {
                LiveToolPaneTab.LOOKUP -> {
                    if (quickLookupContent != null) {
                        quickLookupContent(Modifier.fillMaxSize())
                    }
                }
                LiveToolPaneTab.PROMPT -> {
                    PromptSpeakPanelContent(
                        prompt = prompt,
                        quickPhrases = quickPhrases,
                        onChineseChange = { coordinator.updatePromptChineseInput(it) },
                        onTargetLangSelected = { lang -> coordinator.setPromptTargetLang(lang) },
                        onTranslate = { coordinator.translatePromptChineseToDanish() },
                        onToggleFlip180 = { coordinator.togglePromptFlip180() },
                        onCategorySelected = { coordinator.selectPromptCategory(it) },
                        onQuickPhraseSelected = { coordinator.applyQuickPhrase(it) },
                        onSaveCustomPhrase = { coordinator.saveCurrentPromptAsQuickPhrase() },
                        onPlayTts = { toOther -> coordinator.playPromptTts(toOther) },
                        onDismiss = onCollapse,
                        showDismissButton = false,
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                    )
                }
                LiveToolPaneTab.OCR -> {
                    GlossaryOcrPanelContent(
                        title = s.runtimeOcrTitle,
                        defaultSavePersistent = false,
                        onRecognizeUri = { uri -> coordinator.recognizeGlossaryImage(uri) },
                        onImageCaptured = { uri -> coordinator.archiveOcrAttachmentForCurrentSession(uri) },
                        onSaveTermToWordbook = onSaveOcrTermToWordbook,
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
                        onDismiss = onCollapse,
                        showDismissButton = false,
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                    )
                }
            }
        }
    }
}

@Composable
private fun DailyTopBar(
    state: DailySessionUiState,
    applyStatusBarPadding: Boolean,
    showFocusToggle: Boolean = false,
    isToolPaneExpanded: Boolean = true,
    onToggleToolPane: () -> Unit = {},
    onOpenLanguagePicker: () -> Unit,
    onLaunchOverlay: () -> Unit,
    onOpenDrawer: () -> Unit
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val sourceShort = s.audioSourceLabel(state.activeAudioSource)
    val modeShort = when {
        state.isMeetingUpgraded -> if (state.isCamppLoaded) s.modeMeetingCampp else s.modeMeetingLoading
        else -> s.modeDailyShort
    }
    val statusDotColor = when {
        state.isRecordingActive && !state.isPaused -> c.accent
        state.isPaused -> c.warm
        else -> c.inkMuted
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (applyStatusBarPadding) Modifier.statusBarsPadding() else Modifier)
            .padding(horizontal = 16.dp, vertical = if (applyStatusBarPadding) 8.dp else 4.dp)
            .heightIn(min = if (applyStatusBarPadding) 44.dp else 38.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 1. 状态点 + 音源/模式文案（点击亦可唤出控制抽屉）
        Row(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 40.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onOpenDrawer)
                .padding(end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(statusDotColor)
            )
            Text(
                text = "$sourceShort · $modeShort",
                style = DkType.meta.copy(fontSize = 13.sp, letterSpacing = 0.4.sp),
                color = c.inkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (state.outdoorNoiseReduction) {
                Text(
                    text = s.nrShortBadge,
                    fontSize = 11.sp,
                    color = c.accent,
                    maxLines = 1
                )
            }
            if (state.isStarred) {
                Text(
                    text = "✦",
                    fontSize = 12.sp,
                    color = c.accent,
                    maxLines = 1
                )
            }
        }

        // 2. 三语方向胶囊
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = c.pillBg,
            border = BorderStroke(1.dp, c.pillBorder),
            modifier = Modifier
                .heightIn(min = 40.dp)
                .clip(RoundedCornerShape(999.dp))
                .clickable(onClick = onOpenLanguagePicker)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    text = s.langPairBadge(state.sourceLang.code, state.targetLang.code),
                    style = DkType.meta.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                    color = c.ink,
                    maxLines = 1
                )
                Text(
                    text = "▾",
                    fontSize = 11.sp,
                    color = c.inkMuted,
                    maxLines = 1
                )
            }
        }

        // 3. 悬浮窗入口（PiP 图标）
        Box(
            modifier = Modifier
                .sizeIn(minWidth = 40.dp, minHeight = 40.dp)
                .clip(CircleShape)
                .background(c.pillBg)
                .clickable(onClick = onLaunchOverlay)
                .semantics {
                    role = Role.Button
                    contentDescription = s.cdOverlayButton
                },
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.size(18.dp)) {
                val strokePx = 1.5.dp.toPx()
                val cr = CornerRadius(3.dp.toPx(), 3.dp.toPx())
                drawRoundRect(
                    color = c.inkSecondary,
                    topLeft = Offset(1.dp.toPx(), 2.5.dp.toPx()),
                    size = Size(size.width - 2.dp.toPx(), size.height - 5.dp.toPx()),
                    cornerRadius = cr,
                    style = Stroke(width = strokePx)
                )
                drawRoundRect(
                    color = c.inkSecondary,
                    topLeft = Offset(size.width * 0.45f, size.height * 0.48f),
                    size = Size(size.width * 0.40f, size.height * 0.28f),
                    cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx())
                )
            }
        }

        // 4. 控制抽屉 ⋯ 入口
        if (showFocusToggle) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = if (isToolPaneExpanded) c.accent.copy(alpha = 0.14f) else c.pillBg,
                border = BorderStroke(1.dp, if (isToolPaneExpanded) c.accent.copy(alpha = 0.35f) else c.pillBorder),
                modifier = Modifier
                    .heightIn(min = 38.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(onClick = onToggleToolPane)
            ) {
                Text(
                    text = if (isToolPaneExpanded) s.liveFocusModeToggle else s.liveSplitPaneToggle,
                    fontSize = 12.sp,
                    color = if (isToolPaneExpanded) c.accent else c.inkSecondary,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                )
            }
        }

        Box(
            modifier = Modifier
                .sizeIn(minWidth = 40.dp, minHeight = 40.dp)
                .clip(CircleShape)
                .background(c.pillBg)
                .clickable(onClick = onOpenDrawer)
                .semantics {
                    role = Role.Button
                    contentDescription = s.cdMoreControls
                },
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.size(16.dp)) {
                val r = 1.6.dp.toPx()
                val cy = size.height / 2f
                val gap = 4.6.dp.toPx()
                drawCircle(color = c.inkSecondary, radius = r, center = Offset(size.width / 2f - gap, cy))
                drawCircle(color = c.inkSecondary, radius = r, center = Offset(size.width / 2f, cy))
                drawCircle(color = c.inkSecondary, radius = r, center = Offset(size.width / 2f + gap, cy))
            }
        }
    }
}

@Composable
private fun TransientStatusNotice(
    isAsrMuted: Boolean,
    captureBlockReason: CaptureBlockReason,
    isWarming: Boolean,
    isThermalMtPaused: Boolean,
    pendingCatchUpCount: Int,
    errorMessage: String?,
    onDismissError: () -> Unit
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val noticeText = when {
        !errorMessage.isNullOrBlank() -> errorMessage
        captureBlockReason == CaptureBlockReason.VOIP_PLAYBACK_BLOCKED -> s.captureBlockVoipPlayback
        captureBlockReason == CaptureBlockReason.MIC_SILENCED_BY_CALL -> s.captureBlockMicSilenced
        captureBlockReason == CaptureBlockReason.PLAYBACK_SILENT_DRM_OR_IDLE -> s.captureBlockMediaProtected
        isAsrMuted -> s.noticeAsrMuted
        isThermalMtPaused -> "${s.thermalPausePrefix}$pendingCatchUpCount${s.thermalPauseSuffix}"
        isWarming -> s.noticeWarmingModels
        else -> null
    } ?: return

    val hasDismissButton = !errorMessage.isNullOrBlank()
    val isError = hasDismissButton || isThermalMtPaused || captureBlockReason != CaptureBlockReason.NONE
    Surface(
        color = if (isError) c.warm.copy(alpha = 0.14f) else c.s2,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = if (hasDismissButton) 2.dp else 4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = if (hasDismissButton) 2.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (isWarming && !isError) {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 1.5.dp,
                    color = c.accent
                )
            }
            Text(
                text = noticeText,
                fontSize = 12.sp,
                color = if (isError) c.warm else c.inkSecondary,
                modifier = Modifier.weight(1f)
            )
            if (hasDismissButton) {
                TextButton(
                    onClick = onDismissError,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(s.close, fontSize = 12.sp, color = c.ink)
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
    val c = DkTheme.colors
    val s = DkTheme.strings
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = when {
                    !hasMicPermission -> s.emptyNeedMicTitle
                    isRecording -> s.emptyListeningPrefix.format(s.langName(sourceLang.code))
                    else -> s.emptyIdleReady
                },
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium,
                color = c.ink,
                textAlign = TextAlign.Center
            )
            Text(
                text = s.emptySubtitleOffline,
                fontSize = 13.sp,
                lineHeight = 20.sp,
                color = c.inkMuted,
                textAlign = TextAlign.Center
            )
            if (!hasMicPermission) {
                Button(
                    onClick = onGrantPermission,
                    modifier = Modifier.heightIn(min = 44.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent)
                ) {
                    Text(s.emptyGrantMicButton)
                }
            } else if (!isRecording) {
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onStartDaily,
                        modifier = Modifier.heightIn(min = 42.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent)
                    ) {
                        Text(s.emptyStartDailyButton, fontSize = 13.sp)
                    }
                    OutlinedButton(
                        onClick = onOpenPreMeeting,
                        modifier = Modifier.heightIn(min = 42.dp),
                        border = BorderStroke(1.dp, c.pillBorder)
                    ) {
                        Text(s.emptyPreMeetingButton, fontSize = 13.sp, color = c.inkSecondary)
                    }
                }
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
    val c = DkTheme.colors
    val s = DkTheme.strings
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 4.dp)
            .heightIn(min = 38.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = c.accent.copy(alpha = 0.14f),
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .clickable(onClick = onToggleExpand)
        ) {
            Text(
                text = if (expanded) "${s.pinnedBarLabel} ${pinned.size} ▾" else "${s.pinnedBarLabel} ${pinned.size} ▸",
                style = DkType.monoMeta.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                color = c.accent,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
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
                    DkEntityPill(
                        entityTypeName = rec.entityType,
                        primaryText = rec.normalizedDisplay,
                        secondaryText = rec.cnyApprox,
                        modifier = Modifier.combinedClickable(
                            onClick = { onJumpToUtterance(rec.utteranceId) },
                            onLongClick = { onDismissEntity(rec.id) }
                        )
                    )
                }
            }
        } else {
            Text(
                text = s.pinnedFoldedSuffix.format(pinned.size),
                fontSize = 12.sp,
                color = c.inkMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun KeywordAlertBanner(keyword: String, onDismiss: () -> Unit) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    Surface(
        color = c.warm.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, c.warm.copy(alpha = 0.45f)),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = s.keywordAlertPrefix.format(keyword),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = c.warm,
                modifier = Modifier.weight(1f)
            )
            TextButton(
                onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text(s.gotIt, fontSize = 12.sp, color = c.warm)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BilingualUtteranceRow(
    item: LiveUtteranceItem,
    partialText: StateFlow<String>?,
    speaker: SpeakerEntity?,
    defaultSourceLang: SpokenLanguage,
    isMeetingMode: Boolean,
    isCurrentFocus: Boolean,
    isHighlighted: Boolean,
    isRedecoding: Boolean,
    onSpeakerClick: (clusterId: String, currentName: String) -> Unit,
    onEntityClick: (DanishEntity) -> Unit,
    onRedecodeClick: () -> Unit,
    onWordTap: (WordTapEvent) -> Unit
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val utt = item.entity
    val spkName = speaker?.displayName ?: SpeakerClusteringEngine.defaultDisplayName(utt.speakerClusterId)
    val isSameLang = utt.translationState == TranslationStates.SAME_LANG
    val isLatinSrc = remember(utt.danishCorrected, defaultSourceLang) {
        TrilingualLanguageRouter.detectDominantLanguage(utt.danishCorrected, defaultSourceLang) != SpokenLanguage.ZH
    }
    val warmColor = c.warm
    val accentColor = c.accent

    val rowModifier = Modifier
        .fillMaxWidth()
        .then(
            if (isHighlighted) {
                Modifier
                    .background(accentColor.copy(alpha = 0.10f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 8.dp, vertical = 6.dp)
            } else Modifier
        )
        .drawBehind {
            if (utt.isKeywordAlerted) {
                drawLine(
                    color = warmColor,
                    start = Offset(-10.dp.toPx(), 2.dp.toPx()),
                    end = Offset(-10.dp.toPx(), size.height - 2.dp.toPx()),
                    strokeWidth = 2.dp.toPx()
                )
            }
        }

    Column(
        modifier = rowModifier,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (isMeetingMode || speaker != null) {
                Text(
                    text = spkName,
                    style = DkType.meta.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                    color = if (isCurrentFocus) c.accent else c.inkMuted,
                    modifier = Modifier.clickable { onSpeakerClick(utt.speakerClusterId, spkName) }
                )
            }
            Text(
                text = formatTimestampRange(utt.startMs, utt.endMs),
                style = DkType.monoMeta.copy(fontSize = 11.5.sp),
                color = c.inkMuted
            )
            if (isSameLang) {
                Text(
                    text = s.sameLangBadge,
                    style = DkType.meta.copy(fontSize = 11.sp),
                    color = c.inkMuted
                )
            }
            if (utt.isKeywordAlerted) {
                Text(
                    text = s.keywordBadge,
                    style = DkType.meta.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                    color = c.warm
                )
            }
            Spacer(Modifier.weight(1f))
            if (utt.isLowConfidence) {
                Text(
                    text = if (isRedecoding) s.redecodingLabel else s.redecodeLabel,
                    fontSize = 11.5.sp,
                    color = c.warm,
                    modifier = Modifier.clickable(enabled = !isRedecoding, onClick = onRedecodeClick)
                )
            }
        }

        // 原文层：拉丁文采用 Serif，同语/当前/历史分层不透明度保证 >= 4.5:1
        val srcColor = when {
            isSameLang && isCurrentFocus -> c.ink
            isSameLang -> c.inkHistoryTgt
            isCurrentFocus -> c.ink.copy(alpha = 0.88f)
            else -> c.inkHistorySrc
        }
        val srcStyle = when {
            isCurrentFocus && isLatinSrc -> DkType.sourceLatin
            isCurrentFocus -> DkType.sourceCjk
            isLatinSrc -> DkType.sourceHistoryLatin
            else -> DkType.sourceHistoryCjk
        }
        DkTappableWordText(
            text = utt.danishCorrected,
            style = srcStyle,
            color = srcColor,
            onWordTap = onWordTap,
            modifier = if (utt.isLowConfidence) {
                Modifier.drawBehind {
                    drawLine(
                        color = warmColor.copy(alpha = 0.72f),
                        start = Offset(0f, size.height),
                        end = Offset(size.width, size.height),
                        strokeWidth = 2.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f)
                    )
                }
            } else Modifier
        )

        // 译文层（同语免译干净单行，不再重复占位；已定稿译文亦支持点击反查；人工待核句直接提示而非无限转圈）
        val reviewPrompt = if (!isSameLang && utt.chineseTranslation.isBlank()) {
            resolveReviewPrompt(utt.failureReason, s)
        } else {
            null
        }
        when {
            isSameLang -> Unit
            reviewPrompt != null -> {
                Text(
                    text = reviewPrompt,
                    style = if (isCurrentFocus) DkType.targetPrimary else DkType.targetHistory,
                    color = c.warm,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            utt.translationState == TranslationStates.PENDING -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 2.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(12.dp),
                        strokeWidth = 1.5.dp,
                        color = c.accent
                    )
                    Text(
                        text = utt.chineseTranslation.ifBlank { subtitleText(partialText).ifBlank { s.pendingTranslation } },
                        style = if (isCurrentFocus) DkType.targetPrimary else DkType.targetHistory,
                        color = c.inkMuted
                    )
                }
            }
            else -> {
                val targetText = utt.chineseTranslation.ifBlank { s.emptyTranslationPlaceholder }
                DkTappableWordText(
                    text = targetText,
                    style = if (isCurrentFocus) DkType.targetPrimary else DkType.targetHistory,
                    color = if (isCurrentFocus) c.ink else c.inkHistoryTgt,
                    enabled = utt.chineseTranslation.isNotBlank(),
                    onWordTap = onWordTap,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }

        if (item.entities.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(top = 3.dp)
            ) {
                item.entities.forEach { ent ->
                    DkEntityPill(
                        type = ent.type,
                        primaryText = ent.normalizedDisplay,
                        secondaryText = ent.cnyApprox,
                        onClick = { onEntityClick(ent) }
                    )
                }
            }
        }
    }
}

@Composable
private fun subtitleText(stream: StateFlow<String>?): String {
    if (stream == null) return ""
    return androidx.compose.runtime.key(stream) { stream.collectAsStateWithLifecycle().value }
}

internal fun resolveReviewPrompt(
    failureReason: String?,
    strings: com.dkapp.ui.DkStrings
): String? {
    val reasons = failureReason?.split(';')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
    if (reasons.isEmpty()) return null
    return when {
        reasons.any { it == ClockReviewRequired.MESSAGE || it == "INCOMPLETE_CLOCK" } ->
            strings.checkClockInSource
        reasons.any {
            it == WeekReviewRequired.MESSAGE ||
                it in WEEK_REVIEW_REASON_CODES
        } -> strings.checkWeekInSource
        reasons.any {
            it == NumberReviewRequired.MESSAGE ||
                it in NUMBER_REVIEW_REASON_CODES
        } -> strings.checkNumberInSource
        else -> null
    }
}

private val WEEK_REVIEW_REASON_CODES = setOf(
    "WEEK_LABEL",
    "WEEK_NUMBER",
    "WEEK_SCOPE",
    "UNSUPPORTED_OUTPUT",
    "NUMBERS",
    "TIME",
    "AMOUNT",
    "GLOSSARY",
    "AMBIGUOUS_SOURCE"
)

private val NUMBER_REVIEW_REASON_CODES = setOf(
    "AMOUNT_MISMATCH",
    "MALFORMED_DANISH_NUMERAL"
)

@Composable
private fun LiveDraftRow(
    draft: LiveDraftState,
    sourceLang: SpokenLanguage
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val fullSrc = (draft.fixedPreview + draft.provisionalSuffix).ifBlank { draft.danishPreview }
    val isLatinSrc = remember(fullSrc, sourceLang) {
        TrilingualLanguageRouter.detectDominantLanguage(fullSrc, sourceLang) != SpokenLanguage.ZH
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = s.liveDraftBadge,
                style = DkType.meta.copy(fontSize = 11.5.sp),
                color = c.accent
            )
            Text(
                text = formatMmSs(draft.startMs),
                style = DkType.monoMeta.copy(fontSize = 11.5.sp),
                color = c.inkMuted
            )
        }
        val srcStyle = if (isLatinSrc) DkType.sourceLatin else DkType.sourceCjk
        if (draft.fixedPreview.isNotEmpty() || draft.provisionalSuffix.isNotEmpty()) {
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = c.ink.copy(alpha = 0.90f), fontWeight = FontWeight.Normal)) {
                        append(draft.fixedPreview)
                    }
                    withStyle(SpanStyle(color = c.inkMuted)) {
                        append(draft.provisionalSuffix)
                    }
                },
                style = srcStyle
            )
        } else {
            Text(
                text = draft.danishPreview,
                style = srcStyle,
                color = c.inkSecondary
            )
        }
        val translated = draft.chinesePreview.ifBlank { subtitleText(draft.partialText) }
        if (translated.isNotBlank()) {
            Text(
                text = translated,
                style = DkType.targetPrimary,
                color = c.ink.copy(alpha = 0.88f)
            )
        }
    }
}

@Composable
private fun DailyBottomDock(
    coordinator: DailySessionCoordinator,
    state: DailySessionUiState,
    rmsProvider: () -> Float,
    frozen: Boolean,
    hasMicPermission: Boolean,
    onSlowReplay: () -> Unit,
    onCenterAction: () -> Unit,
    onOpenPromptSpeak: (SpokenLanguage) -> Unit,
    onOpenRuntimeOcr: () -> Unit,
    onStopOrFinish: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val isMeetingBar = state.isMeetingUpgraded && state.isSessionRunning
    val isListening = hasMicPermission && state.isRecordingActive && !state.isPaused
    val orbMode = when {
        !hasMicPermission || !state.isSessionRunning -> SilkOrbMode.IDLE
        state.isPaused || !state.isRecordingActive -> SilkOrbMode.PAUSED
        else -> SilkOrbMode.LISTENING
    }
    val orbDesc = when (orbMode) {
        SilkOrbMode.IDLE -> if (!hasMicPermission) s.orbCdGrantStart else s.orbCdStart
        SilkOrbMode.LISTENING -> s.orbCdPause
        SilkOrbMode.PAUSED -> s.orbCdResume
    }
    val promptDock = remember(state.sourceLang, state.targetLang, s) {
        resolvePromptDockAction(state.sourceLang, state.targetLang, s)
    }

    Surface(modifier = modifier, color = c.bg) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(top = 6.dp, bottom = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            AcousticLevelHairline(
                active = isListening,
                rms = rmsProvider,
                accent = c.accent,
                track = c.divider
            )
            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                DockSideActionButton(
                    glyph = if (isMeetingBar) s.dockOcrGlyph else s.dockSlowGlyph,
                    label = if (isMeetingBar) s.dockOcrLabel else s.dockSlowLabel,
                    onClick = if (isMeetingBar) onOpenRuntimeOcr else onSlowReplay,
                    modifier = Modifier.weight(1f)
                )

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(horizontal = 10.dp)
                ) {
                    SilkOrb(
                        mode = orbMode,
                        frozen = frozen,
                        rms = rmsProvider,
                        palette = c.silk,
                        contentDescriptionText = orbDesc,
                        enabled = !state.isRefiningSpeakers,
                        onClick = onCenterAction
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        SessionElapsedText(coordinator = coordinator, color = c.inkSecondary)
                        Text(
                            text = when (orbMode) {
                                SilkOrbMode.LISTENING -> s.statusListening
                                SilkOrbMode.PAUSED -> s.statusPaused
                                SilkOrbMode.IDLE -> if (!hasMicPermission) s.statusWaitPerm else s.statusStandby
                            },
                            style = DkType.meta.copy(fontSize = 12.sp),
                            color = if (orbMode == SilkOrbMode.PAUSED) c.warm else c.inkMuted
                        )
                    }

                    AnimatedVisibility(
                        visible = state.isSessionRunning && state.isPaused && !state.isRefiningSpeakers,
                        enter = fadeIn(),
                        exit = fadeOut()
                    ) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = c.warm.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, c.warm.copy(alpha = 0.34f)),
                            modifier = Modifier
                                .heightIn(min = 34.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .clickable(onClick = onStopOrFinish)
                        ) {
                            Text(
                                text = if (state.isMeetingUpgraded) s.endAndReviewBtn else s.endSessionBtn,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.warm,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                            )
                        }
                    }
                }

                DockSideActionButton(
                    glyph = if (isMeetingBar) s.dockFinishGlyph else promptDock.glyphText,
                    label = when {
                        state.isRefiningSpeakers -> s.dockClusteringLabel
                        isMeetingBar -> s.dockFinishLabel
                        else -> promptDock.labelText
                    },
                    enabled = !state.isRefiningSpeakers,
                    onClick = {
                        if (isMeetingBar) onStopOrFinish() else onOpenPromptSpeak(promptDock.targetLang)
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun DockSideActionButton(
    glyph: String,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = DkTheme.colors
    Column(
        modifier = modifier
            .heightIn(min = 52.dp)
            .clip(RoundedCornerShape(18.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = glyph,
            fontFamily = FontFamily.Serif,
            fontSize = 21.sp,
            color = if (enabled) c.ink.copy(alpha = 0.90f) else c.inkMuted
        )
        Text(
            text = label,
            fontSize = 11.5.sp,
            lineHeight = 15.sp,
            letterSpacing = 0.6.sp,
            color = c.inkMuted,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun SessionElapsedText(
    coordinator: DailySessionCoordinator,
    color: Color
) {
    val sec by remember(coordinator) {
        coordinator.uiState
            .map { it.elapsedMs / 1_000L }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = 0L)
    val formatted = remember(sec) { "%02d:%02d".format(sec / 60L, sec % 60L) }
    Text(
        text = formatted,
        style = DkType.timer,
        color = color
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionControlDrawerSheet(
    state: DailySessionUiState,
    currentLanguage: AppUiLanguage,
    currentTheme: DkThemeVariant,
    onSelectLanguage: (AppUiLanguage) -> Unit,
    onSelectTheme: (DkThemeVariant) -> Unit,
    onSelectAudioSource: (String) -> Unit,
    onUpgradeMeeting: () -> Unit,
    onOpenPreMeeting: () -> Unit,
    onToggleStar: () -> Unit,
    onToggleOutdoorNr: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenSettings: () -> Unit,
    onEndSession: () -> Unit,
    onDismiss: () -> Unit
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = c.s2,
        contentColor = c.ink,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = s.drawerLanguageSection,
                    style = DkType.meta.copy(fontSize = 12.sp, letterSpacing = 1.8.sp),
                    color = c.inkMuted,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                )
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = c.pillBg,
                    border = BorderStroke(1.dp, c.pillBorder)
                ) {
                    Row(
                        modifier = Modifier.padding(2.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        listOf(
                            AppUiLanguage.ZH to s.drawerLangZh,
                            AppUiLanguage.EN to s.drawerLangEn
                        ).forEach { (lang, label) ->
                            val selected = currentLanguage == lang
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 32.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (selected) c.accent.copy(alpha = 0.24f) else Color.Transparent)
                                    .clickable { onSelectLanguage(lang) }
                                    .padding(horizontal = 12.dp, vertical = 5.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = label,
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) c.ink else c.inkMuted,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }

            Text(
                text = s.drawerThemeSection,
                style = DkType.meta.copy(fontSize = 12.sp, letterSpacing = 1.8.sp),
                color = c.inkMuted,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
            )
            DkThemeQuickSwitcher(
                currentVariant = currentTheme,
                onSelectTheme = onSelectTheme
            )

            Text(
                text = s.drawerAudioSection,
                style = DkType.meta.copy(fontSize = 12.sp, letterSpacing = 1.8.sp),
                color = c.inkMuted,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
            )

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = c.pillBg
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    listOf(
                        AudioSources.MIC to s.sourceMic,
                        AudioSources.PLAYBACK to s.sourcePlayback,
                        AudioSources.CALL_SPEAKER to s.sourceCallSpeaker
                    ).forEach { (srcKey, label) ->
                        val selected = state.activeAudioSource == srcKey
                        Surface(
                            shape = RoundedCornerShape(11.dp),
                            color = if (selected) c.s3 else Color.Transparent,
                            border = if (selected) BorderStroke(1.dp, c.accent.copy(alpha = 0.40f)) else null,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 42.dp)
                                .clip(RoundedCornerShape(11.dp))
                                .clickable { onSelectAudioSource(srcKey) }
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp)) {
                                Text(
                                    text = label,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) c.ink else c.inkMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            Text(
                text = s.drawerSessionSection,
                style = DkType.meta.copy(fontSize = 12.sp, letterSpacing = 1.8.sp),
                color = c.inkMuted,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
            )

            if (!state.isSessionRunning) {
                DrawerRowItem(
                    title = s.drawerPreMeetingTitle,
                    subtitle = s.drawerPreMeetingSub,
                    trailing = "›",
                    onClick = onOpenPreMeeting
                )
            } else if (!state.isMeetingUpgraded) {
                DrawerRowItem(
                    title = s.drawerUpgradeMeetingTitle,
                    subtitle = s.drawerUpgradeMeetingSub,
                    trailing = "›",
                    onClick = onUpgradeMeeting
                )
            }

            if (state.isSessionRunning) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 50.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(onClick = onToggleStar)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(s.drawerStarSession, fontSize = 15.sp, color = c.ink, modifier = Modifier.weight(1f))
                    Switch(checked = state.isStarred, onCheckedChange = { onToggleStar() })
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 50.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .clickable(onClick = onToggleOutdoorNr)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(s.drawerOutdoorNrTitle, fontSize = 15.sp, color = c.ink)
                    Text(s.drawerOutdoorNrSub, fontSize = 12.sp, color = c.inkMuted)
                }
                Switch(checked = state.outdoorNoiseReduction, onCheckedChange = { onToggleOutdoorNr() })
            }

            Spacer(Modifier.height(4.dp))
            Text(
                text = s.drawerNavSection,
                style = DkType.meta.copy(fontSize = 12.sp, letterSpacing = 1.8.sp),
                color = c.inkMuted,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
            )
            DrawerRowItem(title = s.drawerHistoryRow, subtitle = null, trailing = "›", onClick = onOpenHistory)
            DrawerRowItem(title = s.drawerSettingsRow, subtitle = null, trailing = "›", onClick = onOpenSettings)

            Spacer(Modifier.height(4.dp))
            Text(
                text = s.drawerEngineSection,
                style = DkType.meta.copy(fontSize = 12.sp, letterSpacing = 1.8.sp),
                color = c.inkMuted,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
            )
            val asrDesc = when (state.activeAsrKind) {
                ActiveAsrKind.PIANISSIMO_DA -> "pianissimo-da INT8"
                ActiveAsrKind.PARAKEET_110M_DA_FP32 -> "Parakeet-110M FP32"
                ActiveAsrKind.SENSEVOICE_ZH_EN -> "SenseVoice INT8"
                ActiveAsrKind.XASR_ZH_EN -> s.xasrStreamLabel
            }
            val localizedStatus = if (s.isEnglish) {
                when {
                    state.isWarmingModels -> s.noticeWarmingModels
                    state.isThermalMtPaused -> s.statusPaused
                    state.isPaused -> s.statusPaused
                    state.isRecordingActive -> "${s.statusListening} · ${s.okReady}"
                    else -> s.statusStandby
                }
            } else {
                state.engineReadyStatus
            }
            Text(
                text = "$asrDesc · Hy-MT3-1.8B ${state.activeQuantTag}\n$localizedStatus · ${s.drawerZeroNetTag}",
                style = DkType.monoMeta.copy(fontSize = 12.sp, lineHeight = 18.sp),
                color = c.inkMuted,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
            )

            if (state.isSessionRunning) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = c.warm.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, c.warm.copy(alpha = 0.30f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(enabled = !state.isRefiningSpeakers, onClick = onEndSession)
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(vertical = 12.dp)) {
                        Text(
                            text = if (state.isMeetingUpgraded) s.drawerEndAndReview else s.drawerEndSession,
                            fontSize = 15.sp,
                            letterSpacing = if (s.isEnglish) 0.6.sp else 1.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = c.warm
                        )
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
        }
    }
}

@Composable
private fun DrawerRowItem(
    title: String,
    subtitle: String?,
    trailing: String,
    onClick: () -> Unit
) {
    val c = DkTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, color = c.ink)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, fontSize = 12.sp, color = c.inkMuted)
            }
        }
        Text(trailing, fontSize = 18.sp, color = c.inkMuted)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun LanguagePairBottomSheet(
    currentSource: SpokenLanguage,
    currentTarget: SpokenLanguage,
    onApplyPair: (SpokenLanguage, SpokenLanguage) -> Unit,
    onDismiss: () -> Unit
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedSrc by remember { mutableStateOf(currentSource) }
    var selectedDst by remember { mutableStateOf(currentTarget) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = c.s2,
        contentColor = c.ink,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(s.langSheetTitle, fontSize = 18.sp, fontWeight = FontWeight.Medium, color = c.ink)

            Text(s.langSheetSrcHeader, style = DkType.meta.copy(fontSize = 12.sp), color = c.inkMuted)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SpokenLanguage.sourceOptions.forEach { src ->
                    FilterChip(
                        selected = selectedSrc == src,
                        onClick = {
                            val (nSrc, nDst) = TrilingualLanguageRouter.normalizePair(src, selectedDst)
                            selectedSrc = nSrc
                            selectedDst = nDst
                        },
                        modifier = Modifier.heightIn(min = 40.dp),
                        label = { Text(s.langName(src.code), fontSize = 13.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = c.accent.copy(alpha = 0.22f),
                            selectedLabelColor = c.ink
                        )
                    )
                }
            }

            Text(s.langSheetDstHeader, style = DkType.meta.copy(fontSize = 12.sp), color = c.inkMuted)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SpokenLanguage.targetOptions.forEach { dst ->
                    FilterChip(
                        selected = selectedDst == dst,
                        onClick = {
                            val (nSrc, nDst) = TrilingualLanguageRouter.normalizePair(selectedSrc, dst)
                            selectedSrc = nSrc
                            selectedDst = nDst
                        },
                        modifier = Modifier.heightIn(min = 40.dp),
                        label = { Text(s.langName(dst.code), fontSize = 13.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = c.accent.copy(alpha = 0.22f),
                            selectedLabelColor = c.ink
                        )
                    )
                }
            }

            if (selectedSrc != SpokenLanguage.ZH_EN_AUTO && selectedDst != selectedSrc) {
                OutlinedButton(
                    onClick = {
                        val (nSrc, nDst) = TrilingualLanguageRouter.normalizePair(selectedDst, selectedSrc)
                        selectedSrc = nSrc
                        selectedDst = nDst
                    },
                    modifier = Modifier.heightIn(min = 40.dp),
                    border = BorderStroke(1.dp, c.pillBorder)
                ) {
                    Text(
                        s.langSheetSwapPrefix.format(s.langShort(selectedDst.code), s.langShort(selectedSrc.code)),
                        fontSize = 12.5.sp,
                        color = c.inkSecondary
                    )
                }
            }

            Spacer(Modifier.height(4.dp))
            Button(
                onClick = { onApplyPair(selectedSrc, selectedDst) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = c.ink, contentColor = c.bg)
            ) {
                Text(
                    text = s.langSheetApplyPrefix.format(s.langPairBadge(selectedSrc.code, selectedDst.code)),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            Spacer(Modifier.height(10.dp))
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
    val c = DkTheme.colors
    val s = DkTheme.strings
    var input by remember { mutableStateOf(currentName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.renameSpeakerTitlePrefix.format(clusterId)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    s.renameSpeakerHint,
                    fontSize = 12.sp,
                    color = c.inkMuted
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text(s.renameSpeakerLabel) },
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
                Text(s.renameSpeakerConfirm)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(s.cancel) }
        }
    )
}

private fun formatTimestampRange(startMs: Long, endMs: Long): String =
    "${formatMmSs(startMs)} – ${formatMmSs(endMs)}"

private fun formatMmSs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    return "%02d:%02d".format(totalSec / 60L, totalSec % 60L)
}
