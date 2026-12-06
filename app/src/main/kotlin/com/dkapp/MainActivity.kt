package com.dkapp

import android.Manifest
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.dkapp.benchmark.BenchmarkLabController
import com.dkapp.benchmark.BenchmarkLabScreen
import com.dkapp.overlay.DkOverlayTileService
import com.dkapp.overlay.OverlaySubtitleService
import com.dkapp.review.SessionHistoryScreen
import com.dkapp.review.SessionReviewScreen
import com.dkapp.session.DailySessionScreen
import com.dkapp.session.ModelOnboardingScreen
import com.dkapp.session.PreMeetingScreen
import com.dkapp.session.SettingsScreen
import com.dkapp.ui.AppUiLanguage
import com.dkapp.ui.DkTheme
import com.dkapp.ui.DkThemeVariant

private enum class AppRoute {
    DAILY_SESSION,
    PRE_MEETING,
    HISTORY,
    REVIEW,
    MODEL_ONBOARDING,
    SETTINGS,
    BENCHMARK_LAB
}

class MainActivity : ComponentActivity() {

    private var pendingOverlayAfterConsent = false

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
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (hasMic && Settings.canDrawOverlays(this)) {
                launchFloatingOverlayAndTrimUi()
            }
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
            var hasMicPerm by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                )
            }
            var route by remember {
                mutableStateOf(
                    if (coordinator.uiState.value.isSessionRunning || coordinator.isCoreModelsReady()) {
                        AppRoute.DAILY_SESSION
                    } else {
                        AppRoute.MODEL_ONBOARDING
                    }
                )
            }
            var benchmarkReturnRoute by remember { mutableStateOf(AppRoute.SETTINGS) }
            var benchmarkInitialTab by remember { mutableIntStateOf(0) }
            var reviewSessionId by remember { mutableStateOf<String?>(null) }
            var reviewReturnRoute by remember { mutableStateOf(AppRoute.HISTORY) }

            val permLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { result ->
                val granted = result[Manifest.permission.RECORD_AUDIO] == true ||
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                hasMicPerm = granted
                if (granted && pendingOverlayAfterConsent) {
                    launchFloatingOverlayAndTrimUi()
                } else if (granted && route == AppRoute.DAILY_SESSION && !coordinator.uiState.value.isSessionRunning) {
                    coordinator.startNewDailySession()
                }
            }

            fun requestAudioPermissions() {
                val perms = buildList {
                    add(Manifest.permission.RECORD_AUDIO)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }.toTypedArray()
                permLauncher.launch(perms)
            }

            // 冷启动直进日常模式且 1 秒内自动开录（若已有活跃会话则无缝接管同一 sessionId；来自快捷磁贴则直接转悬浮窗）
            LaunchedEffect(Unit) {
                if (launchedFromTileOverlay) {
                    if (hasMicPerm) {
                        launchFloatingOverlayAndTrimUi()
                    } else {
                        pendingOverlayAfterConsent = true
                        requestAudioPermissions()
                    }
                } else if (route == AppRoute.DAILY_SESSION && !coordinator.uiState.value.isSessionRunning) {
                    if (hasMicPerm) {
                        if (container.appPreferences.current().autoStartRecording) {
                            coordinator.startNewDailySession()
                        }
                    } else {
                        requestAudioPermissions()
                    }
                }
            }

            DkTheme(variant = themeVariant, language = uiLanguage) {
                when (route) {
                    AppRoute.MODEL_ONBOARDING -> {
                        ModelOnboardingScreen(
                            registry = container.modelRegistry,
                            onRefreshCheck = {
                                if (coordinator.isCoreModelsReady()) {
                                    route = AppRoute.DAILY_SESSION
                                    if (hasMicPerm && container.appPreferences.current().autoStartRecording) {
                                        coordinator.startNewDailySession()
                                    } else if (!hasMicPerm) {
                                        requestAudioPermissions()
                                    }
                                }
                            },
                            onOpenBenchmarkModels = {
                                benchmarkReturnRoute = AppRoute.MODEL_ONBOARDING
                                benchmarkInitialTab = 0
                                route = AppRoute.BENCHMARK_LAB
                            }
                        )
                    }

                    AppRoute.DAILY_SESSION -> {
                        DailySessionScreen(
                            coordinator = coordinator,
                            hasMicPermission = hasMicPerm,
                            onRequestMicPermission = { requestAudioPermissions() },
                            onOpenPreMeeting = { route = AppRoute.PRE_MEETING },
                            onOpenHistory = { route = AppRoute.HISTORY },
                            onFinishedToReview = { sid ->
                                reviewSessionId = sid
                                reviewReturnRoute = AppRoute.DAILY_SESSION
                                route = AppRoute.REVIEW
                            },
                            onOpenSettings = { route = AppRoute.SETTINGS },
                            onLaunchOverlay = {
                                if (!hasMicPerm) {
                                    pendingOverlayAfterConsent = true
                                    requestAudioPermissions()
                                } else {
                                    launchFloatingOverlayAndTrimUi()
                                }
                            }
                        )
                    }

                    AppRoute.PRE_MEETING -> {
                        BackHandler { route = AppRoute.DAILY_SESSION }
                        PreMeetingScreen(
                            coordinator = coordinator,
                            hasMicPermission = hasMicPerm,
                            onRequestMicPermission = { requestAudioPermissions() },
                            onBack = { route = AppRoute.DAILY_SESSION },
                            onMeetingStarted = { route = AppRoute.DAILY_SESSION }
                        )
                    }

                    AppRoute.HISTORY -> {
                        BackHandler { route = AppRoute.DAILY_SESSION }
                        SessionHistoryScreen(
                            repository = container.sessionRepository,
                            onBack = { route = AppRoute.DAILY_SESSION },
                            onOpenSession = { sid ->
                                reviewSessionId = sid
                                reviewReturnRoute = AppRoute.HISTORY
                                route = AppRoute.REVIEW
                            },
                            onOpenPreMeeting = { route = AppRoute.PRE_MEETING }
                        )
                    }

                    AppRoute.REVIEW -> {
                        val sid = reviewSessionId
                        BackHandler { route = reviewReturnRoute }
                        if (sid == null) {
                            route = reviewReturnRoute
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
                                onBack = { route = reviewReturnRoute }
                            )
                        }
                    }

                    AppRoute.SETTINGS -> {
                        BackHandler { route = AppRoute.DAILY_SESSION }
                        SettingsScreen(
                            registry = container.modelRegistry,
                            preferences = container.appPreferences,
                            coordinator = coordinator,
                            appIcons = AppIconManager.previews,
                            onSelectAppIcon = { key ->
                                val applied = AppIconManager.applyIcon(this@MainActivity, key)
                                container.appPreferences.setAppIcon(applied)
                            },
                            onBack = { route = AppRoute.DAILY_SESSION },
                            onOpenBenchmarkLab = {
                                if (coordinator.uiState.value.isSessionRunning) {
                                    coordinator.stopSession()
                                }
                                benchmarkReturnRoute = AppRoute.SETTINGS
                                benchmarkInitialTab = 1
                                route = AppRoute.BENCHMARK_LAB
                            }
                        )
                    }

                    AppRoute.BENCHMARK_LAB -> {
                        val controller = remember {
                            BenchmarkLabController(applicationContext, app.benchmarkDependencies)
                        }
                        val goBack: () -> Unit = {
                            if (benchmarkReturnRoute == AppRoute.MODEL_ONBOARDING && coordinator.isCoreModelsReady()) {
                                route = AppRoute.DAILY_SESSION
                            } else {
                                route = benchmarkReturnRoute
                            }
                        }
                        BackHandler(onBack = goBack)
                        BenchmarkLabScreen(
                            controller = controller,
                            initialTab = benchmarkInitialTab,
                            onBack = goBack
                        )
                    }
                }
            }
        }
    }
}
