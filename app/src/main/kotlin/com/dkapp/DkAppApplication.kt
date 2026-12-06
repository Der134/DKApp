package com.dkapp

import android.app.Application
import com.dkapp.benchmark.BenchmarkDependencies
import com.dkapp.benchmark.BenchmarkDependenciesProvider
import com.dkapp.data.prefs.AppPreferences
import com.dkapp.overlay.OverlaySubtitleService
import com.dkapp.session.DailySessionCoordinator
import com.dkapp.session.DailySessionDependenciesProvider
import com.dkapp.session.OverlayControlBridge

class DkAppApplication : Application(), BenchmarkDependenciesProvider, DailySessionDependenciesProvider {

    lateinit var container: AppContainer
        private set

    override val benchmarkDependencies: BenchmarkDependencies
        get() = container.benchmarkDependencies

    override val dailySessionCoordinator: DailySessionCoordinator
        get() = container.dailySessionCoordinator

    override val appPreferences: AppPreferences
        get() = container.appPreferences

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        OverlayControlBridge.onExpandOverlayRequested = { ctx ->
            OverlaySubtitleService.expand(ctx)
        }
        OverlayControlBridge.onStartOrLaunchOverlayRequested = { ctx ->
            OverlaySubtitleService.startExpanded(ctx)
        }
    }
}
