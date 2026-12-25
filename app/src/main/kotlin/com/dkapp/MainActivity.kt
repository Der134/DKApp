package com.dkapp

import android.Manifest
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.dkapp.benchmark.BenchmarkLabController
import com.dkapp.benchmark.BenchmarkLabScreen
import com.dkapp.dictionary.DictionaryQuickLookupContent
import com.dkapp.dictionary.DictionaryQuickLookupSheet
import com.dkapp.dictionary.DictionaryScreen
import com.dkapp.dictionary.LookupContext
import com.dkapp.dictionary.ProcessTextLookupActivity
import com.dkapp.overlay.DkOverlayTileService
import com.dkapp.overlay.OverlaySubtitleService
import com.dkapp.review.SessionHistoryScreen
import com.dkapp.review.SessionReviewScreen
import com.dkapp.session.DailySessionCoordinator
import com.dkapp.session.DailySessionScreen
import com.dkapp.session.ModelOnboardingScreen
import com.dkapp.session.PreMeetingScreen
import com.dkapp.session.SettingsScreen
import com.dkapp.ui.AppUiLanguage
import com.dkapp.ui.DkRightSideSheet
import com.dkapp.ui.DkTheme
import com.dkapp.ui.DkThemeVariant
import com.dkapp.ui.DkType
import com.dkapp.ui.DkWindowWidthTier
import com.dkapp.ui.LocalRenderThrottlePolicy
import com.dkapp.ui.LocalTextInputFocusReporter
import com.dkapp.ui.LocalWindowWidthTier
import com.dkapp.ui.WordTapEvent
import com.dkapp.ui.classifyWindowWidthTier
import com.dkapp.ui.resolveRenderThrottlePolicy
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private enum class MainTab {
    LIVE,
    DICTIONARY,
    HISTORY
}

private enum class SubRoute {
    NONE,
    PRE_MEETING,
    REVIEW,
    MODEL_ONBOARDING,
    SETTINGS,
    BENCHMARK_LAB
}

private data class ActiveLookupRequest(
    val query: String,
    val context: LookupContext,
    val isCjkTap: Boolean
)

class MainActivity : ComponentActivity() {

    private var pendingOverlayAfterConsent = false
    private val externalDictQueryState = mutableStateOf<String?>(null)
    private var previewKeyHandler: ((android.view.KeyEvent) -> Boolean)? = null
    private var bubbledKeyHandler: ((android.view.KeyEvent) -> Boolean)? = null

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (previewKeyHandler?.invoke(event) == true) return true
        val consumed = super.dispatchKeyEvent(event)
        if (consumed) return true
        if (bubbledKeyHandler?.invoke(event) == true) return true
        return false
    }

    override fun onDestroy() {
        previewKeyHandler = null
        bubbledKeyHandler = null
        super.onDestroy()
    }

    private val overlayPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(this)) {
            if (pendingOverlayAfterConsent) {
                pendingOverlayAfterConsent = false
                launchFloatingOverlayAndTrimUi()
            }
        } else {
            pendingOverlayAfterConsent = false
        }
    }

    private fun launchFloatingOverlayAndTrimUi() {
        val app = application as DkAppApplication
        if (app.container.isMicCaptureDisabled) {
            pendingOverlayAfterConsent = false
            return
        }
        val coordinator = app.container.dailySessionCoordinator
        if (!Settings.canDrawOverlays(this)) {
            pendingOverlayAfterConsent = true
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermLauncher.launch(intent)
            return
        }
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (hasMic && !coordinator.uiState.value.isSessionRunning) {
            coordinator.startNewDailySession()
        }
        OverlaySubtitleService.startExpanded(this)
        // Android 16 省内存红线：仅调用 finish() 释放 2K Compose/HWUI 缓冲，同时保留多任务卡片与 ColorOS 后台锁
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(DkOverlayTileService.EXTRA_LAUNCH_OVERLAY, false)) {
            if ((application as DkAppApplication).container.isMicCaptureDisabled) {
                return
            }
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (hasMic && Settings.canDrawOverlays(this)) {
                launchFloatingOverlayAndTrimUi()
            }
            return
        }
        val extDictQ = intent.getStringExtra(ProcessTextLookupActivity.EXTRA_OPEN_DICT_QUERY)?.trim()
        if (!extDictQ.isNullOrEmpty()) {
            externalDictQueryState.value = extDictQ
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            val container = (application as? DkAppApplication)?.container ?: return
            container.releaseInactiveAuxiliaryEnginesOnBackground()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as DkAppApplication
        val container = app.container
        val coordinator = container.dailySessionCoordinator

        // 重回主界面时主动停止浮层视图，但保持活跃 sessionId 与录音服务无缝接管
        OverlaySubtitleService.stop(this)
        val launchedFromTileOverlay = intent?.getBooleanExtra(DkOverlayTileService.EXTRA_LAUNCH_OVERLAY, false) == true
        val initialExtDictQ = intent?.getStringExtra(ProcessTextLookupActivity.EXTRA_OPEN_DICT_QUERY)?.trim()
        if (!initialExtDictQ.isNullOrEmpty()) {
            externalDictQueryState.value = initialExtDictQ
        }

        setContent {
            val appSettings by container.appPreferences.settings.collectAsState()
            val themeVariant = DkThemeVariant.fromKey(appSettings.uiTheme)
            val uiLanguage = AppUiLanguage.fromCode(appSettings.uiLanguage)
            val view = LocalView.current
            SideEffect {
                val controller = WindowCompat.getInsetsController(window, view)
                val useLightBars = !themeVariant.isDark
                controller.isAppearanceLightStatusBars = useLightBars
                controller.isAppearanceLightNavigationBars = useLightBars
            }
            val micCaptureDisabled = container.isMicCaptureDisabled
            var hasMicPerm by remember {
                mutableStateOf(
                    if (micCaptureDisabled) {
                        false
                    } else {
                        ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) ==
                            PackageManager.PERMISSION_GRANTED
                    }
                )
            }
            val modelsReadyOrRunning = coordinator.uiState.value.isSessionRunning || coordinator.isCoreModelsReady()
            var activeTab by remember {
                mutableStateOf(if (!initialExtDictQ.isNullOrEmpty()) MainTab.DICTIONARY else MainTab.LIVE)
            }
            var subRoute by remember {
                mutableStateOf(if (modelsReadyOrRunning) SubRoute.NONE else SubRoute.MODEL_ONBOARDING)
            }
            var settingsReturnTab by remember { mutableStateOf(MainTab.LIVE) }
            var benchmarkReturnSubRoute by remember { mutableStateOf(SubRoute.SETTINGS) }
            var benchmarkInitialTab by remember { mutableIntStateOf(0) }
            var reviewSessionId by remember { mutableStateOf<String?>(null) }
            var reviewInitialUtteranceId by remember { mutableStateOf<String?>(null) }
            var reviewReturnTab by remember { mutableStateOf(MainTab.HISTORY) }
            var activeLookupRequest by remember { mutableStateOf<ActiveLookupRequest?>(null) }
            var liveInlineLookupRequest by remember { mutableStateOf<ActiveLookupRequest?>(null) }
            var pendingStartDailyAfterConsent by remember { mutableStateOf(false) }
            var liveExternalToolTab by remember { mutableStateOf<String?>(null) }
            var liveLookupFocusSignal by remember { mutableIntStateOf(0) }
            var liveCollapseToolSignal by remember { mutableIntStateOf(0) }
            var liveHasBlockingModal by remember { mutableStateOf(false) }
            var selectedHistorySessionId by remember { mutableStateOf<String?>(null) }
            var selectedHistoryUtteranceId by remember { mutableStateOf<String?>(null) }
            val allHistorySessions by container.sessionRepository.observeAllSessions().collectAsState(initial = emptyList())
            val liveRecFlag by remember(coordinator) {
                coordinator.uiState
                    .map { (it.isRecordingActive && !it.isPaused) to it.isSessionRunning }
                    .distinctUntilChanged()
            }.collectAsStateWithLifecycle(initialValue = false to false)
            val isLiveRecActive = liveRecFlag.first
            val isLiveSessionRunning = liveRecFlag.second

            val extDictQuery by externalDictQueryState
            LaunchedEffect(extDictQuery) {
                if (!extDictQuery.isNullOrBlank()) {
                    subRoute = SubRoute.NONE
                    activeTab = MainTab.DICTIONARY
                }
            }

            val rootCoroutineScope = rememberCoroutineScope()
            val saveableStateHolder = rememberSaveableStateHolder()
            val importState by container.audioFileImportRunner.state.collectAsStateWithLifecycle()
            var localImportStatus by remember { mutableStateOf<String?>(null) }
            val latestIsExpandedRef = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
            val importAudioLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument()
            ) { uri: Uri? ->
                if (uri != null) {
                    localImportStatus = null
                    rootCoroutineScope.launch {
                        runCatching {
                            container.audioFileImportRunner.importFromUri(uri)
                        }.onSuccess { res ->
                            localImportStatus = "已导入：${res.utteranceCount} 句（指纹 ${res.audioSha256.take(12)}）"
                            if (latestIsExpandedRef.get()) {
                                selectedHistorySessionId = res.sessionId
                                selectedHistoryUtteranceId = null
                            } else {
                                reviewSessionId = res.sessionId
                                reviewInitialUtteranceId = null
                                reviewReturnTab = MainTab.HISTORY
                                subRoute = SubRoute.REVIEW
                            }
                        }.onFailure { err ->
                            localImportStatus = "音频导入失败：${err.message ?: err.javaClass.simpleName}"
                        }
                    }
                }
            }
            val effectiveImportStatus = if (importState.isRunning) {
                importState.statusMessage
            } else {
                localImportStatus ?: importState.errorMessage?.let { "音频导入失败：$it" }
            }

            val permLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { result ->
                if (micCaptureDisabled) {
                    hasMicPerm = false
                    pendingStartDailyAfterConsent = false
                    pendingOverlayAfterConsent = false
                    return@rememberLauncherForActivityResult
                }
                val granted = result[Manifest.permission.RECORD_AUDIO] == true ||
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                hasMicPerm = granted
                val userRequestedStart = pendingStartDailyAfterConsent
                pendingStartDailyAfterConsent = false
                if (!granted) {
                    pendingOverlayAfterConsent = false
                }
                if (granted && pendingOverlayAfterConsent) {
                    launchFloatingOverlayAndTrimUi()
                } else if (
                    StartupLaunchPolicy.shouldStartDailyAfterMicConsent(
                        granted = granted,
                        pendingOverlayAfterConsent = pendingOverlayAfterConsent,
                        inMainLiveTab = (subRoute == SubRoute.NONE && activeTab == MainTab.LIVE),
                        isSessionRunning = coordinator.uiState.value.isSessionRunning,
                        autoStartRecording = container.appPreferences.current().autoStartRecording,
                        userInitiatedStartFromOrb = userRequestedStart,
                        micCaptureDisabled = micCaptureDisabled
                    )
                ) {
                    coordinator.startNewDailySession()
                }
            }

            fun requestAudioPermissions() {
                if (micCaptureDisabled) return
                val perms = buildList {
                    add(Manifest.permission.RECORD_AUDIO)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }.toTypedArray()
                permLauncher.launch(perms)
            }

            // 冷启动策略：严格遵循「自动开始聆听 | 自动待机」偏好与外部查词跳入保护（自动待机不强弹录音权限、不预热模型）
            LaunchedEffect(Unit) {
                when (
                    StartupLaunchPolicy.decideColdLaunch(
                        launchedFromTileOverlay = launchedFromTileOverlay,
                        hasExternalDictQuery = !initialExtDictQ.isNullOrEmpty(),
                        isModelOnboarding = (subRoute == SubRoute.MODEL_ONBOARDING),
                        isSessionRunning = coordinator.uiState.value.isSessionRunning,
                        autoStartRecording = container.appPreferences.current().autoStartRecording,
                        hasMicPermission = hasMicPerm,
                        micCaptureDisabled = micCaptureDisabled
                    )
                ) {
                    StartupLaunchPolicy.ColdLaunchAction.LAUNCH_OVERLAY -> launchFloatingOverlayAndTrimUi()
                    StartupLaunchPolicy.ColdLaunchAction.REQUEST_MIC_FOR_OVERLAY -> {
                        pendingOverlayAfterConsent = true
                        requestAudioPermissions()
                    }
                    StartupLaunchPolicy.ColdLaunchAction.START_DAILY_SESSION -> coordinator.startNewDailySession()
                    StartupLaunchPolicy.ColdLaunchAction.REQUEST_MIC_FOR_DAILY -> requestAudioPermissions()
                    StartupLaunchPolicy.ColdLaunchAction.STANDBY -> Unit
                }
            }

            DkTheme(variant = themeVariant, language = uiLanguage) {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val widthTier = classifyWindowWidthTier(maxWidth.value.toInt())
                    latestIsExpandedRef.set(widthTier == DkWindowWidthTier.EXPANDED)
                    val throttlePolicy = resolveRenderThrottlePolicy(
                        tier = widthTier,
                        isHeavyWorkloadOrDualPane = (widthTier == DkWindowWidthTier.EXPANDED && activeTab == MainTab.LIVE),
                        isIdleOrPaused = !isLiveRecActive
                    )
                    val focusManager = LocalFocusManager.current
                    val inputModeManager = LocalInputModeManager.current
                    val keyboardController = LocalSoftwareKeyboardController.current
                    var composeTextInputFocused by remember { mutableStateOf(false) }

                    fun isTextInputOrImeActive(): Boolean {
                        val nativeEdit = window?.currentFocus is android.widget.EditText
                        val imeVisible = ViewCompat.getRootWindowInsets(window.decorView)
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                        return nativeEdit || imeVisible || composeTextInputFocused
                    }

                    fun executeToggleRecordingShortcut() {
                        if (micCaptureDisabled) return
                        if (coordinator.uiState.value.isSessionRunning) {
                            coordinator.togglePauseResume()
                        } else if (hasMicPerm) {
                            coordinator.startNewDailySession()
                        } else {
                            pendingStartDailyAfterConsent = true
                            requestAudioPermissions()
                        }
                    }

                    fun handleShortcutAction(action: DkShortcutAction): Boolean {
                        return when (action) {
                            DkShortcutAction.NONE -> false
                            DkShortcutAction.TOGGLE_RECORDING -> {
                                executeToggleRecordingShortcut()
                                true
                            }
                            DkShortcutAction.OPEN_LOOKUP -> {
                                if (subRoute == SubRoute.NONE && activeTab == MainTab.LIVE && widthTier == DkWindowWidthTier.EXPANDED) {
                                    liveExternalToolTab = "LOOKUP"
                                    liveLookupFocusSignal++
                                } else {
                                    activeLookupRequest = ActiveLookupRequest(
                                        query = "",
                                        context = LookupContext(),
                                        isCjkTap = false
                                    )
                                }
                                true
                            }
                            DkShortcutAction.OPEN_PROMPT -> {
                                subRoute = SubRoute.NONE
                                activeTab = MainTab.LIVE
                                if (widthTier == DkWindowWidthTier.EXPANDED) {
                                    liveExternalToolTab = "PROMPT"
                                } else {
                                    coordinator.openPromptSpeak()
                                }
                                true
                            }
                            DkShortcutAction.HANDLE_ESCAPE -> {
                                when {
                                    isTextInputOrImeActive() -> {
                                        composeTextInputFocused = false
                                        focusManager.clearFocus(force = true)
                                        keyboardController?.hide()
                                        true
                                    }
                                    activeLookupRequest != null -> {
                                        activeLookupRequest = null
                                        true
                                    }
                                    subRoute == SubRoute.REVIEW -> {
                                        reviewInitialUtteranceId = null
                                        subRoute = SubRoute.NONE
                                        activeTab = reviewReturnTab
                                        true
                                    }
                                    subRoute == SubRoute.SETTINGS -> {
                                        subRoute = SubRoute.NONE
                                        activeTab = settingsReturnTab
                                        true
                                    }
                                    subRoute == SubRoute.PRE_MEETING -> {
                                        subRoute = SubRoute.NONE
                                        activeTab = MainTab.LIVE
                                        true
                                    }
                                    subRoute == SubRoute.BENCHMARK_LAB -> {
                                        subRoute = benchmarkReturnSubRoute
                                        true
                                    }
                                    subRoute == SubRoute.NONE && activeTab == MainTab.LIVE -> {
                                        liveCollapseToolSignal++
                                        true
                                    }
                                    else -> {
                                        if (activeTab != MainTab.LIVE) {
                                            activeTab = MainTab.LIVE
                                        }
                                        // 顶层主界面按 Esc 严禁退出 Activity
                                        true
                                    }
                                }
                            }
                        }
                    }

                    SideEffect {
                        previewKeyHandler = { ev ->
                            val previewAction = KeyboardShortcutPolicy.resolvePreviewShortcut(
                                keyCode = ev.keyCode,
                                isActionDown = (ev.action == android.view.KeyEvent.ACTION_DOWN),
                                repeatCount = ev.repeatCount,
                                isCtrlPressed = ev.isCtrlPressed,
                                isShiftPressed = ev.isShiftPressed,
                                isAltPressed = ev.isAltPressed,
                                isMetaPressed = ev.isMetaPressed
                            )
                            if (previewAction != DkShortcutAction.NONE) {
                                handleShortcutAction(previewAction)
                            } else {
                                val hasBlocking = liveHasBlockingModal || activeLookupRequest != null
                                val inTouchMode = (inputModeManager.inputMode == InputMode.Touch) &&
                                    window.decorView.isInTouchMode
                                val spaceAction = KeyboardShortcutPolicy.resolveBubbledBareSpace(
                                    keyCode = ev.keyCode,
                                    isActionDown = (ev.action == android.view.KeyEvent.ACTION_DOWN),
                                    repeatCount = ev.repeatCount,
                                    isCtrlPressed = ev.isCtrlPressed,
                                    isShiftPressed = ev.isShiftPressed,
                                    isAltPressed = ev.isAltPressed,
                                    isMetaPressed = ev.isMetaPressed,
                                    inLiveMainTab = (subRoute == SubRoute.NONE && activeTab == MainTab.LIVE),
                                    hasBlockingOverlay = hasBlocking,
                                    isTextInputFocused = isTextInputOrImeActive() || !inTouchMode
                                )
                                handleShortcutAction(spaceAction)
                            }
                        }
                        bubbledKeyHandler = { ev ->
                            val hasBlocking = liveHasBlockingModal || activeLookupRequest != null
                            val spaceAction = KeyboardShortcutPolicy.resolveBubbledBareSpace(
                                keyCode = ev.keyCode,
                                isActionDown = (ev.action == android.view.KeyEvent.ACTION_DOWN),
                                repeatCount = ev.repeatCount,
                                isCtrlPressed = ev.isCtrlPressed,
                                isShiftPressed = ev.isShiftPressed,
                                isAltPressed = ev.isAltPressed,
                                isMetaPressed = ev.isMetaPressed,
                                inLiveMainTab = (subRoute == SubRoute.NONE && activeTab == MainTab.LIVE),
                                hasBlockingOverlay = hasBlocking,
                                isTextInputFocused = isTextInputOrImeActive()
                            )
                            handleShortcutAction(spaceAction)
                        }
                    }

                    CompositionLocalProvider(
                        LocalWindowWidthTier provides widthTier,
                        LocalRenderThrottlePolicy provides throttlePolicy,
                        LocalTextInputFocusReporter provides { composeTextInputFocused = it }
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .onKeyEvent { keyEvent ->
                                    val native = keyEvent.nativeKeyEvent
                                    val hasBlocking = liveHasBlockingModal || activeLookupRequest != null
                                    val spaceAction = KeyboardShortcutPolicy.resolveBubbledBareSpace(
                                        keyCode = native.keyCode,
                                        isActionDown = (native.action == android.view.KeyEvent.ACTION_DOWN),
                                        repeatCount = native.repeatCount,
                                        isCtrlPressed = native.isCtrlPressed,
                                        isShiftPressed = native.isShiftPressed,
                                        isAltPressed = native.isAltPressed,
                                        isMetaPressed = native.isMetaPressed,
                                        inLiveMainTab = (subRoute == SubRoute.NONE && activeTab == MainTab.LIVE),
                                        hasBlockingOverlay = hasBlocking,
                                        isTextInputFocused = isTextInputOrImeActive()
                                    )
                                    handleShortcutAction(spaceAction)
                                }
                        ) {
                when (subRoute) {
                    SubRoute.MODEL_ONBOARDING -> {
                        ModelOnboardingScreen(
                            registry = container.modelRegistry,
                            onRefreshCheck = {
                                if (coordinator.isCoreModelsReady()) {
                                    subRoute = SubRoute.NONE
                                    activeTab = MainTab.LIVE
                                    val autoStart = !micCaptureDisabled && container.appPreferences.current().autoStartRecording
                                    if (!micCaptureDisabled && hasMicPerm && autoStart) {
                                        coordinator.startNewDailySession()
                                    } else if (!micCaptureDisabled && !hasMicPerm && autoStart) {
                                        requestAudioPermissions()
                                    }
                                }
                            },
                            onOpenBenchmarkModels = {
                                benchmarkReturnSubRoute = SubRoute.MODEL_ONBOARDING
                                benchmarkInitialTab = 0
                                subRoute = SubRoute.BENCHMARK_LAB
                            }
                        )
                    }

                    SubRoute.PRE_MEETING -> {
                        BackHandler {
                            subRoute = SubRoute.NONE
                            activeTab = MainTab.LIVE
                        }
                        PreMeetingScreen(
                            coordinator = coordinator,
                            hasMicPermission = hasMicPerm,
                            onRequestMicPermission = { if (!micCaptureDisabled) requestAudioPermissions() },
                            onBack = {
                                subRoute = SubRoute.NONE
                                activeTab = MainTab.LIVE
                            },
                            onMeetingStarted = {
                                subRoute = SubRoute.NONE
                                activeTab = MainTab.LIVE
                            },
                            deviceProfile = container.deviceProfile
                        )
                    }

                    SubRoute.REVIEW -> {
                        val sid = reviewSessionId
                        BackHandler {
                            reviewInitialUtteranceId = null
                            subRoute = SubRoute.NONE
                            activeTab = reviewReturnTab
                        }
                        if (sid == null) {
                            subRoute = SubRoute.NONE
                            activeTab = reviewReturnTab
                        } else {
                            SessionReviewScreen(
                                sessionId = sid,
                                repository = container.sessionRepository,
                                audioPlayer = container.sessionAudioPlayer,
                                registry = container.modelRegistry,
                                camppEngine = container.camppEngine,
                                mtEngine = container.mtEngine,
                                preferences = container.appPreferences,
                                onReleaseLiveEngines = { coordinator.releaseAllResidentEngines() },
                                onBack = {
                                    reviewInitialUtteranceId = null
                                    subRoute = SubRoute.NONE
                                    activeTab = reviewReturnTab
                                },
                                initialUtteranceId = reviewInitialUtteranceId,
                                deviceProfile = container.deviceProfile,
                                onRefinementCompleted = { sid ->
                                    container.sessionSemanticSearchManager.triggerBackgroundIndexing(sid)
                                },
                                onRetryPendingCatchUp = { targetSid ->
                                    coordinator.retryPendingCatchUp(targetSid)
                                },
                                onAssignPendingRangeLanguage = { targetSid, rangeId, lang ->
                                    coordinator.assignPendingRangeLanguageAndRetry(targetSid, rangeId, lang)
                                },
                                engineArbiter = container.engineArbiter,
                                summaryStore = container.sessionSummaryStore,
                                summaryCoordinator = container.offlineMeetingSummaryCoordinator,
                                onLookupWord = { ev: WordTapEvent, srcSid, uttId, startMs, endMs, sentence ->
                                    activeLookupRequest = ActiveLookupRequest(
                                        query = ev.tappedWord,
                                        context = LookupContext(
                                            sourceSessionId = srcSid,
                                            sourceUtteranceId = uttId,
                                            sourceStartMs = startMs,
                                            sourceEndMs = endMs,
                                            sourceSentence = sentence,
                                            lineTokens = ev.lineTokens,
                                            tokenIndex = ev.tokenIndex
                                        ),
                                        isCjkTap = ev.isCjk
                                    )
                                }
                            )
                        }
                    }

                    SubRoute.SETTINGS -> {
                        BackHandler {
                            subRoute = SubRoute.NONE
                            activeTab = settingsReturnTab
                        }
                        SettingsScreen(
                            registry = container.modelRegistry,
                            preferences = container.appPreferences,
                            coordinator = coordinator,
                            appIcons = AppIconManager.previews,
                            onSelectAppIcon = { key ->
                                val applied = AppIconManager.applyIcon(this@MainActivity, key)
                                container.appPreferences.setAppIcon(applied)
                            },
                            onBack = {
                                subRoute = SubRoute.NONE
                                activeTab = settingsReturnTab
                            },
                            onOpenBenchmarkLab = {
                                if (coordinator.uiState.value.isSessionRunning) {
                                    coordinator.stopSession()
                                }
                                benchmarkReturnSubRoute = SubRoute.SETTINGS
                                benchmarkInitialTab = 1
                                subRoute = SubRoute.BENCHMARK_LAB
                            }
                        )
                    }

                    SubRoute.BENCHMARK_LAB -> {
                        val controller = remember {
                            BenchmarkLabController(applicationContext, app.benchmarkDependencies)
                        }
                        DisposableEffect(controller) {
                            onDispose { controller.cancelAll() }
                        }
                        val goBack: () -> Unit = {
                            if (benchmarkReturnSubRoute == SubRoute.MODEL_ONBOARDING && coordinator.isCoreModelsReady()) {
                                subRoute = SubRoute.NONE
                                activeTab = MainTab.LIVE
                            } else {
                                subRoute = benchmarkReturnSubRoute
                            }
                        }
                        BackHandler(onBack = goBack)
                        BenchmarkLabScreen(
                            controller = controller,
                            initialTab = benchmarkInitialTab,
                            onBack = goBack
                        )
                    }

                    SubRoute.NONE -> {
                        BackHandler(enabled = activeTab != MainTab.LIVE) {
                            activeTab = MainTab.LIVE
                        }
                        DkMainTabScaffold(
                            activeTab = activeTab,
                            coordinator = coordinator,
                            onSelectTab = { activeTab = it },
                            onOpenSpotlight = {
                                if (widthTier == DkWindowWidthTier.EXPANDED && activeTab == MainTab.LIVE) {
                                    liveExternalToolTab = "LOOKUP"
                                    liveLookupFocusSignal++
                                } else {
                                    activeLookupRequest = ActiveLookupRequest(
                                        query = "",
                                        context = LookupContext(),
                                        isCjkTap = false
                                    )
                                }
                            },
                            onOpenSettings = {
                                settingsReturnTab = activeTab
                                subRoute = SubRoute.SETTINGS
                            }
                        ) {
                            saveableStateHolder.SaveableStateProvider(key = activeTab.name) {
                                when (activeTab) {
                                    MainTab.LIVE -> {
                                        DailySessionScreen(
                                            coordinator = coordinator,
                                            hasMicPermission = hasMicPerm,
                                            onRequestMicPermission = { if (!micCaptureDisabled) requestAudioPermissions() },
                                            onRequestMicPermissionAndStart = {
                                                if (!micCaptureDisabled) {
                                                    pendingStartDailyAfterConsent = true
                                                    requestAudioPermissions()
                                                }
                                            },
                                            onOpenPreMeeting = { subRoute = SubRoute.PRE_MEETING },
                                            onOpenHistory = { activeTab = MainTab.HISTORY },
                                            onFinishedToReview = { sid ->
                                                reviewSessionId = sid
                                                reviewInitialUtteranceId = null
                                                reviewReturnTab = MainTab.LIVE
                                                subRoute = SubRoute.REVIEW
                                            },
                                            onOpenSettings = {
                                                settingsReturnTab = MainTab.LIVE
                                                subRoute = SubRoute.SETTINGS
                                            },
                                            onLaunchOverlay = {
                                                if (!micCaptureDisabled) {
                                                    if (!hasMicPerm) {
                                                        pendingOverlayAfterConsent = true
                                                        requestAudioPermissions()
                                                    } else {
                                                        launchFloatingOverlayAndTrimUi()
                                                    }
                                                }
                                            },
                                            embeddedInMainTabs = true,
                                            onLookupWord = { ev, srcSid, uttId, startMs, endMs, sentence ->
                                                val req = ActiveLookupRequest(
                                                    query = ev.tappedWord,
                                                    context = LookupContext(
                                                        sourceSessionId = srcSid,
                                                        sourceUtteranceId = uttId,
                                                        sourceStartMs = startMs,
                                                        sourceEndMs = endMs,
                                                        sourceSentence = sentence,
                                                        lineTokens = ev.lineTokens,
                                                        tokenIndex = ev.tokenIndex
                                                    ),
                                                    isCjkTap = ev.isCjk
                                                )
                                                if (widthTier == DkWindowWidthTier.EXPANDED) {
                                                    liveInlineLookupRequest = req
                                                    liveExternalToolTab = "LOOKUP"
                                                } else {
                                                    activeLookupRequest = req
                                                }
                                            },
                                            onSaveOcrTermToWordbook = { da, zh ->
                                                rootCoroutineScope.launch {
                                                    container.wordbookRepository.saveOcrTermToWordbook(
                                                        danishTerm = da,
                                                        chineseMeaning = zh,
                                                        sourceSessionId = coordinator.uiState.value.sessionId
                                                    )
                                                }
                                            },
                                            quickLookupContent = { paneMod ->
                                                val req = liveInlineLookupRequest ?: ActiveLookupRequest(
                                                    query = "",
                                                    context = LookupContext(),
                                                    isCjkTap = false
                                                )
                                                DictionaryQuickLookupContent(
                                                    initialQuery = req.query,
                                                    initialContext = req.context,
                                                    isCjkTap = req.isCjkTap,
                                                    lexiconEngine = container.lexiconEngine,
                                                    wordbookRepository = container.wordbookRepository,
                                                    audioController = container.dictionaryAudioController,
                                                    aiHelper = container.dictionaryAiHelper,
                                                    sessionRepository = container.sessionRepository,
                                                    properNounSidecar = container.danishProperNounSidecar,
                                                    onExpandToFullDict = { fullQuery ->
                                                        liveInlineLookupRequest = null
                                                        externalDictQueryState.value = fullQuery
                                                        subRoute = SubRoute.NONE
                                                        activeTab = MainTab.DICTIONARY
                                                    },
                                                    onNotifyGlossaryUpdated = {
                                                        coordinator.refreshActiveGlossaryFromDb()
                                                    },
                                                    onDismiss = { liveInlineLookupRequest = null },
                                                    embeddedInSidePane = true,
                                                    requestFocusSignal = liveLookupFocusSignal,
                                                    modifier = paneMod
                                                        .verticalScroll(rememberScrollState())
                                                        .padding(horizontal = 4.dp, vertical = 4.dp)
                                                )
                                            },
                                            externalToolPaneTab = liveExternalToolTab,
                                            onExternalToolPaneTabConsumed = { liveExternalToolTab = null },
                                            collapseToolPaneSignal = liveCollapseToolSignal,
                                            onBlockingModalStateChanged = { liveHasBlockingModal = it }
                                        )
                                    }

                                    MainTab.DICTIONARY -> {
                                        DictionaryScreen(
                                            lexiconEngine = container.lexiconEngine,
                                            wordbookRepository = container.wordbookRepository,
                                            lexiconImporter = container.lexiconImporter,
                                            audioController = container.dictionaryAudioController,
                                            aiHelper = container.dictionaryAiHelper,
                                            sessionRepository = container.sessionRepository,
                                            embeddingEngine = container.gemmaEmbeddingEngine,
                                            vlmOcrPipeline = container.danishVlmOcrPipeline,
                                            properNounSidecar = container.danishProperNounSidecar,
                                            isRecordingActiveProvider = {
                                                val st = coordinator.uiState.value
                                                st.isRecordingActive && !st.isPaused
                                            },
                                            externalQueryRequest = extDictQuery,
                                            onConsumeExternalQueryRequest = {
                                                externalDictQueryState.value = null
                                            },
                                            onSelectTheme = { variant ->
                                                container.appPreferences.setUiTheme(variant.key)
                                            },
                                            onJumpToSessionReview = { sid, uid ->
                                                reviewSessionId = sid
                                                reviewInitialUtteranceId = uid
                                                reviewReturnTab = MainTab.DICTIONARY
                                                subRoute = SubRoute.REVIEW
                                            },
                                            onNotifyGlossaryUpdated = {
                                                coordinator.refreshActiveGlossaryFromDb()
                                            }
                                        )
                                    }

                                    MainTab.HISTORY -> {
                                        if (widthTier == DkWindowWidthTier.EXPANDED) {
                                            LaunchedEffect(allHistorySessions) {
                                                val cur = selectedHistorySessionId
                                                if (cur == null || allHistorySessions.none { it.id == cur }) {
                                                    selectedHistorySessionId = allHistorySessions.firstOrNull()?.id
                                                    selectedHistoryUtteranceId = null
                                                }
                                            }
                                            val cDual = DkTheme.colors
                                            val sDual = DkTheme.strings
                                            Row(modifier = Modifier.fillMaxSize().background(cDual.bg)) {
                                                Box(modifier = Modifier.width(380.dp).fillMaxHeight()) {
                                                    SessionHistoryScreen(
                                                        repository = container.sessionRepository,
                                                        onBack = { activeTab = MainTab.LIVE },
                                                        onOpenSession = { sid ->
                                                            selectedHistorySessionId = sid
                                                            selectedHistoryUtteranceId = null
                                                        },
                                                        onOpenPreMeeting = { subRoute = SubRoute.PRE_MEETING },
                                                        embeddedInMainTabs = true,
                                                        semanticSearchManager = container.sessionSemanticSearchManager,
                                                        selectedSessionId = selectedHistorySessionId,
                                                        onSessionDeleted = { deletedId ->
                                                            if (selectedHistorySessionId == deletedId) {
                                                                container.sessionAudioPlayer.stop()
                                                                val remaining = allHistorySessions.filter { it.id != deletedId }
                                                                selectedHistorySessionId = remaining.firstOrNull()?.id
                                                                selectedHistoryUtteranceId = null
                                                            }
                                                        },
                                                        onOpenSessionAtUtterance = { sid, uid ->
                                                            selectedHistorySessionId = sid
                                                            selectedHistoryUtteranceId = uid
                                                        },
                                                        onImportAudioClick = {
                                                            importAudioLauncher.launch(arrayOf("audio/*"))
                                                        },
                                                        isImportingAudio = importState.isRunning,
                                                        importStatusMessage = effectiveImportStatus
                                                    )
                                                }
                                                VerticalDivider(thickness = 0.5.dp, color = cDual.divider)
                                                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                                                    val activeSid = selectedHistorySessionId
                                                    if (activeSid != null) {
                                                        key(activeSid) {
                                                            SessionReviewScreen(
                                                                sessionId = activeSid,
                                                                repository = container.sessionRepository,
                                                                audioPlayer = container.sessionAudioPlayer,
                                                                registry = container.modelRegistry,
                                                                camppEngine = container.camppEngine,
                                                                mtEngine = container.mtEngine,
                                                                preferences = container.appPreferences,
                                                                onReleaseLiveEngines = {
                                                                    if (coordinator.uiState.value.isSessionRunning) {
                                                                        coordinator.stopSessionAndAwait()
                                                                    }
                                                                    coordinator.releaseAllResidentEngines()
                                                                },
                                                                onBack = { selectedHistorySessionId = null },
                                                                initialUtteranceId = selectedHistoryUtteranceId,
                                                                deviceProfile = container.deviceProfile,
                                                                embeddedInDualPane = true,
                                                                isLiveRecordingActive = isLiveSessionRunning,
                                                                onRefinementCompleted = { sid ->
                                                                    container.sessionSemanticSearchManager.triggerBackgroundIndexing(sid)
                                                                },
                                                                onRetryPendingCatchUp = { targetSid ->
                                                                    coordinator.retryPendingCatchUp(targetSid)
                                                                },
                                                                onAssignPendingRangeLanguage = { targetSid, rangeId, lang ->
                                                                    coordinator.assignPendingRangeLanguageAndRetry(targetSid, rangeId, lang)
                                                                },
                                                                engineArbiter = container.engineArbiter,
                                                                summaryStore = container.sessionSummaryStore,
                                                                summaryCoordinator = container.offlineMeetingSummaryCoordinator,
                                                                onLookupWord = { ev: WordTapEvent, srcSid, uttId, startMs, endMs, sentence ->
                                                                    activeLookupRequest = ActiveLookupRequest(
                                                                        query = ev.tappedWord,
                                                                        context = LookupContext(
                                                                            sourceSessionId = srcSid,
                                                                            sourceUtteranceId = uttId,
                                                                            sourceStartMs = startMs,
                                                                            sourceEndMs = endMs,
                                                                            sourceSentence = sentence,
                                                                            lineTokens = ev.lineTokens,
                                                                            tokenIndex = ev.tokenIndex
                                                                        ),
                                                                        isCjkTap = ev.isCjk
                                                                    )
                                                                }
                                                            )
                                                        }
                                                    } else {
                                                        Box(
                                                            modifier = Modifier.fillMaxSize().padding(32.dp),
                                                            contentAlignment = Alignment.Center
                                                        ) {
                                                            Column(
                                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                                verticalArrangement = Arrangement.spacedBy(8.dp)
                                                            ) {
                                                                Text(
                                                                    text = sDual.historyEmptyDetailTitle,
                                                                    fontSize = 17.sp,
                                                                    fontWeight = FontWeight.Medium,
                                                                    color = cDual.ink
                                                                )
                                                                Text(
                                                                    text = sDual.historySelectSessionHint,
                                                                    fontSize = 13.5.sp,
                                                                    color = cDual.inkMuted
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        } else {
                                            SessionHistoryScreen(
                                                repository = container.sessionRepository,
                                                onBack = { activeTab = MainTab.LIVE },
                                                onOpenSession = { sid ->
                                                    reviewSessionId = sid
                                                    reviewInitialUtteranceId = null
                                                    reviewReturnTab = MainTab.HISTORY
                                                    subRoute = SubRoute.REVIEW
                                                },
                                                onOpenPreMeeting = { subRoute = SubRoute.PRE_MEETING },
                                                embeddedInMainTabs = true,
                                                semanticSearchManager = container.sessionSemanticSearchManager,
                                                onOpenSessionAtUtterance = { sid, uid ->
                                                    reviewSessionId = sid
                                                    reviewInitialUtteranceId = uid
                                                    reviewReturnTab = MainTab.HISTORY
                                                    subRoute = SubRoute.REVIEW
                                                },
                                                onImportAudioClick = {
                                                    importAudioLauncher.launch(arrayOf("audio/*"))
                                                },
                                                isImportingAudio = importState.isRunning,
                                                importStatusMessage = effectiveImportStatus
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 全局半屏速查抽屉（Spotlight 🔍 / 非 EXPANDED 字幕点击 / 复盘字幕点击；与 EXPANDED 内嵌查词解耦）
                activeLookupRequest?.let { req ->
                        if (widthTier == DkWindowWidthTier.MEDIUM || widthTier == DkWindowWidthTier.EXPANDED) {
                            DkRightSideSheet(
                                visible = true,
                                onDismiss = { activeLookupRequest = null }
                            ) {
                                DictionaryQuickLookupContent(
                                    initialQuery = req.query,
                                    initialContext = req.context,
                                    isCjkTap = req.isCjkTap,
                                    lexiconEngine = container.lexiconEngine,
                                    wordbookRepository = container.wordbookRepository,
                                    audioController = container.dictionaryAudioController,
                                    aiHelper = container.dictionaryAiHelper,
                                    sessionRepository = container.sessionRepository,
                                    properNounSidecar = container.danishProperNounSidecar,
                                    onExpandToFullDict = { fullQuery ->
                                        activeLookupRequest = null
                                        externalDictQueryState.value = fullQuery
                                        subRoute = SubRoute.NONE
                                        activeTab = MainTab.DICTIONARY
                                    },
                                    onNotifyGlossaryUpdated = {
                                        coordinator.refreshActiveGlossaryFromDb()
                                    },
                                    onDismiss = { activeLookupRequest = null },
                                    embeddedInSidePane = false,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .verticalScroll(rememberScrollState())
                                        .padding(horizontal = 16.dp, vertical = 12.dp)
                                )
                            }
                        } else {
                            DictionaryQuickLookupSheet(
                                initialQuery = req.query,
                                initialContext = req.context,
                                isCjkTap = req.isCjkTap,
                                lexiconEngine = container.lexiconEngine,
                                wordbookRepository = container.wordbookRepository,
                                audioController = container.dictionaryAudioController,
                                aiHelper = container.dictionaryAiHelper,
                                sessionRepository = container.sessionRepository,
                                properNounSidecar = container.danishProperNounSidecar,
                                onExpandToFullDict = { fullQuery ->
                                    activeLookupRequest = null
                                    externalDictQueryState.value = fullQuery
                                    subRoute = SubRoute.NONE
                                    activeTab = MainTab.DICTIONARY
                                },
                                onNotifyGlossaryUpdated = {
                                    coordinator.refreshActiveGlossaryFromDb()
                                },
                                onDismiss = { activeLookupRequest = null }
                            )
                        }
                    }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 第一层超薄分段导航壳（听译 | 词典 | 历史 + 右侧单图标 🔍/⚙）：
 * - 通过 distinctUntilChanged 屏蔽 waveformRms 与 elapsedMs，避免切页心跳引发整页重组；
 * - 切去词典或历史页且后台正在收音时，Live 分段内仅叶子 Composable [LiveTabTimerText] 读取每秒计时与呼吸圆点。
 */
@Composable
private fun DkMainTabScaffold(
    activeTab: MainTab,
    coordinator: DailySessionCoordinator,
    onSelectTab: (MainTab) -> Unit,
    onOpenSpotlight: () -> Unit,
    onOpenSettings: () -> Unit,
    content: @Composable () -> Unit
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val recordingFlag by remember(coordinator) {
        coordinator.uiState
            .map { (it.isRecordingActive && !it.isPaused) to it.isScreenOff }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false to false)
    val isLiveRecording = recordingFlag.first
    val isScreenOff = recordingFlag.second
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isFrozen = isScreenOff || !lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val widthTier = LocalWindowWidthTier.current

    if (widthTier == DkWindowWidthTier.EXPANDED) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .background(c.bg)
        ) {
            Column(
                modifier = Modifier
                    .width(80.dp)
                    .fillMaxHeight()
                    .background(c.s1)
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(vertical = 12.dp, horizontal = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val tabs = listOf(
                    Triple(MainTab.LIVE, s.navTabLive, "◉"),
                    Triple(MainTab.DICTIONARY, s.navTabDict, "Aa"),
                    Triple(MainTab.HISTORY, s.navTabHistory, "◷")
                )
                tabs.forEach { (tab, label, glyph) ->
                    val selected = (activeTab == tab)
                    val liveBadgeVisible = (tab == MainTab.LIVE && !selected && isLiveRecording)
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (selected) c.s3 else Color.Transparent,
                        border = if (selected) BorderStroke(1.dp, c.pillBorder) else null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { onSelectTab(tab) }
                    ) {
                        Column(
                            modifier = Modifier.padding(vertical = 10.dp, horizontal = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = glyph,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (selected) c.accent else c.inkSecondary
                            )
                            Text(
                                text = label,
                                fontSize = 11.5.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (selected) c.ink else c.inkSecondary,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (liveBadgeVisible) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    BreathingLiveDot(frozen = isFrozen, color = c.warm)
                                    LiveTabTimerText(coordinator = coordinator, color = c.warm)
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                Surface(
                    shape = CircleShape,
                    color = c.pillBg,
                    border = BorderStroke(1.dp, c.pillBorder),
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onOpenSpotlight)
                        .semantics {
                            role = Role.Button
                            contentDescription = s.cdQuickLookup
                        }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Canvas(modifier = Modifier.size(18.dp)) {
                            val r = size.minDimension * 0.31f
                            val cx = size.width * 0.42f
                            val cy = size.height * 0.42f
                            val strokeW = 1.7.dp.toPx()
                            drawCircle(color = c.ink, radius = r, center = Offset(cx, cy), style = Stroke(width = strokeW))
                            drawLine(
                                color = c.ink,
                                start = Offset(cx + r * 0.72f, cy + r * 0.72f),
                                end = Offset(size.width * 0.86f, size.height * 0.86f),
                                strokeWidth = strokeW,
                                cap = StrokeCap.Round
                            )
                        }
                    }
                }
                Surface(
                    shape = CircleShape,
                    color = c.pillBg,
                    border = BorderStroke(1.dp, c.pillBorder),
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onOpenSettings)
                        .semantics {
                            role = Role.Button
                            contentDescription = s.cdOpenSettings
                        }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(text = "⚙", fontSize = 17.sp, color = c.inkSecondary)
                    }
                }
            }
            VerticalDivider(thickness = 0.5.dp, color = c.divider)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .statusBarsPadding()
            ) {
                content()
            }
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(c.bgTopGlow),
            contentAlignment = Alignment.Center
        ) {
        Row(
            modifier = Modifier
                .then(if (widthTier == DkWindowWidthTier.MEDIUM) Modifier.widthIn(max = 720.dp) else Modifier.fillMaxWidth())
                .statusBarsPadding()
                .padding(horizontal = 14.dp, vertical = 6.dp)
                .heightIn(min = 42.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = c.s1,
                border = BorderStroke(1.dp, c.pillBorder),
                modifier = Modifier.weight(1f)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    val tabs = listOf(
                        MainTab.LIVE to s.navTabLive,
                        MainTab.DICTIONARY to s.navTabDict,
                        MainTab.HISTORY to s.navTabHistory
                    )
                    tabs.forEach { (tab, label) ->
                        val selected = (activeTab == tab)
                        val liveBadgeVisible = (tab == MainTab.LIVE && !selected && isLiveRecording)
                        val anyLiveBadge = (!selected || activeTab != MainTab.LIVE) && isLiveRecording
                        val tabWeight = when {
                            liveBadgeVisible -> 1.42f
                            anyLiveBadge -> 0.89f
                            else -> 1f
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (selected) c.s3 else Color.Transparent,
                            modifier = Modifier
                                .weight(tabWeight)
                                .heightIn(min = 36.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .clickable { onSelectTab(tab) }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 4.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                if (liveBadgeVisible) {
                                    BreathingLiveDot(frozen = isFrozen, color = c.warm)
                                    LiveTabTimerText(coordinator = coordinator, color = c.warm)
                                }
                                Text(
                                    text = label,
                                    fontSize = 13.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) c.ink else c.inkSecondary,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // 右侧单图标位：LIVE 显示放大镜速查，DICT / HISTORY 显示设置齿轮（适配 1.3x 英文绝不拥挤）
            val isLiveTab = (activeTab == MainTab.LIVE)
            Box(
                modifier = Modifier
                    .sizeIn(minWidth = 40.dp, minHeight = 40.dp)
                    .clip(CircleShape)
                    .background(c.pillBg)
                    .clickable(onClick = if (isLiveTab) onOpenSpotlight else onOpenSettings)
                    .semantics {
                        role = Role.Button
                        contentDescription = if (isLiveTab) s.cdQuickLookup else s.cdOpenSettings
                    },
                contentAlignment = Alignment.Center
            ) {
                if (isLiveTab) {
                    // 纯 Canvas 极简放大镜矢量图标
                    Canvas(modifier = Modifier.size(18.dp)) {
                        val r = size.minDimension * 0.31f
                        val cx = size.width * 0.42f
                        val cy = size.height * 0.42f
                        val strokeW = 1.7.dp.toPx()
                        drawCircle(
                            color = c.ink,
                            radius = r,
                            center = Offset(cx, cy),
                            style = Stroke(width = strokeW)
                        )
                        drawLine(
                            color = c.ink,
                            start = Offset(cx + r * 0.72f, cy + r * 0.72f),
                            end = Offset(size.width * 0.86f, size.height * 0.86f),
                            strokeWidth = strokeW,
                            cap = StrokeCap.Round
                        )
                    }
                } else {
                    Text(
                        text = "⚙",
                        fontSize = 17.sp,
                        color = c.inkSecondary
                    )
                }
            }
        }
        }
        HorizontalDivider(thickness = 0.5.dp, color = c.divider)

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            content()
        }
    }
}

@Composable
private fun BreathingLiveDot(frozen: Boolean, color: Color) {
    val minFrameIntervalMs = LocalRenderThrottlePolicy.current.minFrameIntervalMs
    val alphaVal = if (frozen) {
        1f
    } else if (minFrameIntervalMs > 0L) {
        val throttledAlpha = remember { mutableStateOf(0.45f) }
        LaunchedEffect(frozen, minFrameIntervalMs) {
            var bright = true
            while (true) {
                throttledAlpha.value = if (bright) 1f else 0.42f
                bright = !bright
                delay(maxOf(minFrameIntervalMs, 550L))
            }
        }
        throttledAlpha.value
    } else {
        val inf = rememberInfiniteTransition(label = "live_tab_breath")
        val a by inf.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(900),
                repeatMode = RepeatMode.Reverse
            ),
            label = "dot_alpha"
        )
        a
    }
    Box(
        modifier = Modifier
            .padding(end = 4.dp)
            .size(6.dp)
            .graphicsLayer { alpha = alphaVal }
            .clip(CircleShape)
            .background(color)
    )
}

@Composable
private fun LiveTabTimerText(coordinator: DailySessionCoordinator, color: Color) {
    val sec by remember(coordinator) {
        coordinator.uiState
            .map { (it.elapsedMs / 1000L).toInt().coerceAtLeast(0) }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = 0)

    val mm = sec / 60
    val ss = sec % 60
    Text(
        text = "%02d:%02d ".format(mm, ss),
        style = DkType.monoMeta.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
        color = color,
        maxLines = 1,
        softWrap = false
    )
}
