package com.dkapp.dictionary

import com.dkapp.data.prefs.AppPreferences
import com.dkapp.data.repo.SessionRepository

/**
 * 宿主进程依赖注入接口（由 DkAppApplication 实现），供跨应用拉起的 [ProcessTextLookupActivity]
 * 访问同一组常驻词典引擎、生词本、发音器与 Hy-MT3 AI 助手，彻底避免模块循环依赖。
 */
interface DictionaryHostDependencies {
    val lexiconEngine: SqliteLexiconEngine
    val wordbookRepository: WordbookRepository
    val lexiconImporter: LexiconImporter
    val dictionaryAudioController: DictionaryAudioController
    val dictionaryAiHelper: DictionaryAiHelper
    val sessionRepository: SessionRepository
    val appPreferences: AppPreferences
    val mainActivityClassName: String
    val danishProperNounSidecar: DanishProperNounSidecar?
        get() = null
    fun notifyGlossaryUpdated()
}

interface DictionaryHostBridge {
    val dictionaryHostDependencies: DictionaryHostDependencies
}
