package com.dkapp.session

import android.content.Context
import com.dkapp.data.db.AudioSources
import com.dkapp.mt.SpokenLanguage

data class OverlayUtteranceLine(
    val id: String,
    val sourceText: String,
    val targetText: String,
    val speakerLabel: String,
    val isSelfVoice: Boolean,
    val isSameLang: Boolean
)

/**
 * 推送给纯原生 `:feature-overlay` 悬浮窗服务的精简视图投影：
 * 仅携带最近数条句子与实时流式前后缀，避免将完整历史表持有于悬浮层导致额外内存驻留。
 */
data class OverlaySubtitleState(
    val isSessionRunning: Boolean = false,
    val isPaused: Boolean = false,
    val isAsrInputMuted: Boolean = false,
    val isThermalMtPaused: Boolean = false,
    val isScreenOff: Boolean = false,
    val isStarred: Boolean = false,
    val sourceLang: SpokenLanguage = SpokenLanguage.DA,
    val targetLang: SpokenLanguage = SpokenLanguage.ZH,
    val activeAudioSource: String = AudioSources.MIC,
    val activeSourceLabel: String = "麦克风",
    val engineStatusNote: String = "",
    val fixedSourceDraft: String = "",
    val provisionalSourceDraft: String = "",
    val liveTargetText: String = "",
    val recentLines: List<OverlayUtteranceLine> = emptyList(),
    val copySnippetText: String = ""
)

/**
 * 轻量应用内事件桥，解耦 `:feature-session` 与 `:feature-overlay`（零双向模块依赖）。
 */
object OverlayControlBridge {
    @Volatile
    var onExpandOverlayRequested: ((Context) -> Unit)? = null

    @Volatile
    var onStartOrLaunchOverlayRequested: ((Context) -> Unit)? = null

    fun requestExpandOverlay(context: Context) {
        onExpandOverlayRequested?.invoke(context.applicationContext)
    }

    fun requestStartOrLaunchOverlay(context: Context) {
        onStartOrLaunchOverlayRequested?.invoke(context.applicationContext)
    }
}
