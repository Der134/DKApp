package com.dkapp.dictionary

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.dkapp.ui.AppUiLanguage
import com.dkapp.ui.DkTheme
import com.dkapp.ui.DkThemeVariant

/**
 * 系统全局划词菜单 (`ACTION_PROCESS_TEXT`) 透明半屏查词窗口：
 * - 从微信、浏览器、PDF、DSB 等任意 App 选中丹麦/英语词点击「DKApp 查词」直接浮起；
 * - excludeFromRecents=true + 独立 taskAffinity，用完关闭不抢占桌面图标或原任务栈；
 * - 严禁调用 OverlaySubtitleService.stop()，后台录音与悬浮字幕 100% 持续运行。
 */
class ProcessTextLookupActivity : ComponentActivity() {

    companion object {
        const val EXTRA_OPEN_DICT_QUERY = "com.dkapp.extra.OPEN_DICT_QUERY"
    }

    private var selectedQueryState = mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val deps = (applicationContext as? DictionaryHostBridge)?.dictionaryHostDependencies
        if (deps == null) {
            finish()
            return
        }
        val query = extractProcessText(intent)
        if (query.isBlank()) {
            finish()
            return
        }
        selectedQueryState.value = query

        setContent {
            val appSettings by deps.appPreferences.settings.collectAsState()
            val themeVariant = DkThemeVariant.fromKey(appSettings.uiTheme)
            val uiLanguage = AppUiLanguage.fromCode(appSettings.uiLanguage)
            var currentQuery by selectedQueryState

            DkTheme(variant = themeVariant, language = uiLanguage) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.28f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { finish() }
                ) {
                    val isCjk = LexiconQueryNormalizer.containsCjk(currentQuery)
                    DictionaryQuickLookupSheet(
                        initialQuery = currentQuery,
                        initialContext = LookupContext(sourceSentence = currentQuery),
                        isCjkTap = isCjk,
                        lexiconEngine = deps.lexiconEngine,
                        wordbookRepository = deps.wordbookRepository,
                        audioController = deps.dictionaryAudioController,
                        aiHelper = deps.dictionaryAiHelper,
                        sessionRepository = deps.sessionRepository,
                        properNounSidecar = deps.danishProperNounSidecar,
                        onExpandToFullDict = { fullQuery ->
                            val openMain = Intent().apply {
                                setClassName(packageName, deps.mainActivityClassName)
                                putExtra(EXTRA_OPEN_DICT_QUERY, fullQuery)
                                addFlags(
                                    Intent.FLAG_ACTIVITY_NEW_TASK or
                                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                                )
                            }
                            startActivity(openMain)
                            finish()
                        },
                        onNotifyGlossaryUpdated = { deps.notifyGlossaryUpdated() },
                        onDismiss = { finish() }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val q = extractProcessText(intent)
        if (q.isNotBlank()) {
            selectedQueryState.value = q
        }
    }

    private fun extractProcessText(i: Intent?): String {
        if (i == null) return ""
        return i.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
            ?.toString()
            ?.trim()
            ?: i.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
    }
}
