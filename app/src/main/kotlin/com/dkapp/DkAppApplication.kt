package com.dkapp

import android.app.Application
import com.dkapp.benchmark.BenchmarkDependencies
import com.dkapp.benchmark.BenchmarkDependenciesProvider
import com.dkapp.data.prefs.AppPreferences
import com.dkapp.data.repo.SessionRepository
import com.dkapp.dictionary.DictionaryAiHelper
import com.dkapp.dictionary.DictionaryAudioController
import com.dkapp.dictionary.DictionaryHostBridge
import com.dkapp.dictionary.DictionaryHostDependencies
import com.dkapp.dictionary.LexiconImporter
import com.dkapp.dictionary.SqliteLexiconEngine
import com.dkapp.dictionary.WordbookRepository
import com.dkapp.overlay.OverlaySubtitleService
import com.dkapp.session.DailySessionCoordinator
import com.dkapp.session.DailySessionDependenciesProvider
import com.dkapp.session.OverlayControlBridge

class DkAppApplication :
    Application(),
    BenchmarkDependenciesProvider,
    DailySessionDependenciesProvider,
    DictionaryHostBridge {

    lateinit var container: AppContainer
        private set

    override val benchmarkDependencies: BenchmarkDependencies
        get() = container.benchmarkDependencies

    override val dailySessionCoordinator: DailySessionCoordinator
        get() = container.dailySessionCoordinator

    override val appPreferences: AppPreferences
        get() = container.appPreferences

    override val isMicCaptureDisabled: Boolean
        get() = container.isMicCaptureDisabled

    override val dictionaryHostDependencies: DictionaryHostDependencies by lazy {
        object : DictionaryHostDependencies {
            override val lexiconEngine: SqliteLexiconEngine
                get() = container.lexiconEngine
            override val wordbookRepository: WordbookRepository
                get() = container.wordbookRepository
            override val lexiconImporter: LexiconImporter
                get() = container.lexiconImporter
            override val dictionaryAudioController: DictionaryAudioController
                get() = container.dictionaryAudioController
            override val dictionaryAiHelper: DictionaryAiHelper
                get() = container.dictionaryAiHelper
            override val sessionRepository: SessionRepository
                get() = container.sessionRepository
            override val appPreferences: AppPreferences
                get() = container.appPreferences
            override val mainActivityClassName: String = MainActivity::class.java.name
            override val danishProperNounSidecar
                get() = container.danishProperNounSidecar
            override fun notifyGlossaryUpdated() {
                container.dailySessionCoordinator.refreshActiveGlossaryFromDb()
            }
        }
    }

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
