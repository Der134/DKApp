package com.dkapp

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.dkapp.benchmark.BenchmarkLabController
import com.dkapp.benchmark.BenchmarkLabScreen
import com.dkapp.review.SessionHistoryScreen
import com.dkapp.review.SessionReviewScreen
import com.dkapp.session.DailySessionScreen
import com.dkapp.session.ModelOnboardingScreen
import com.dkapp.session.PreMeetingScreen
import com.dkapp.session.SettingsScreen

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as DkAppApplication
        val container = app.container
        val coordinator = container.dailySessionCoordinator

        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            var hasMicPerm by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                )
            }
            var route by remember {
                mutableStateOf(
                    if (coordinator.isCoreModelsReady()) AppRoute.DAILY_SESSION else AppRoute.MODEL_ONBOARDING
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
                if (granted && route == AppRoute.DAILY_SESSION) {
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

            // 冷启动直进日常模式且 1 秒内自动开录
            LaunchedEffect(Unit) {
                if (route == AppRoute.DAILY_SESSION) {
                    if (hasMicPerm) {
                        if (container.appPreferences.current().autoStartRecording) {
                            coordinator.startNewDailySession()
                        }
                    } else {
                        requestAudioPermissions()
                    }
                }
            }

            MaterialTheme(colorScheme = colors) {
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
                            onOpenSettings = { route = AppRoute.SETTINGS }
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
