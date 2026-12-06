package com.dkapp

import android.app.Application
import com.dkapp.benchmark.BenchmarkDependencies
import com.dkapp.benchmark.BenchmarkDependenciesProvider
import com.dkapp.session.DailySessionCoordinator
import com.dkapp.session.DailySessionDependenciesProvider

class DkAppApplication : Application(), BenchmarkDependenciesProvider, DailySessionDependenciesProvider {

    lateinit var container: AppContainer
        private set

    override val benchmarkDependencies: BenchmarkDependencies
        get() = container.benchmarkDependencies

    override val dailySessionCoordinator: DailySessionCoordinator
        get() = container.dailySessionCoordinator

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
