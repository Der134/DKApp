package com.dkapp.dictionary

import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.dkapp.audio.AudioRoutePlaybackManager
import com.dkapp.audio.OutputRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

enum class EnglishAccent(val locale: Locale) {
    UK(Locale.UK),
    US(Locale.US)
}

sealed class EnglishTtsOutcome {
    data class Played(val route: OutputRoute, val usedOfflineVoice: Boolean) : EnglishTtsOutcome()
    data class MissingVoicePack(val messageZh: String, val messageEn: String) : EnglishTtsOutcome()
    data class Error(val reason: String) : EnglishTtsOutcome()
}

/**
 * 零权限系统离线英语 TTS 播放器：
 * - 支持 Locale.UK / Locale.US 与 1.0x / 0.72x 语速切换；
 * - 优先筛选 isNetworkConnectionRequired == false 的本地离线语音包，无离线包时优雅降级提示不崩溃；
 * - 接入 [AudioRoutePlaybackManager] 听筒防社死路由与 ASR 静音门控（播完延时 250ms 释放）。
 */
class OfflineEnglishTtsPlayer(
    context: Context,
    private val routeManager: AudioRoutePlaybackManager
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var tts: TextToSpeech? = null
    private val isInitializing = AtomicBoolean(false)
    @Volatile
    private var initSuccess = false
    private val pendingWaiters = mutableListOf<(Boolean) -> Unit>()
    private val lock = Any()

    @Volatile
    private var activeMuted = false
    @Volatile
    private var activeMuteCallback: ((Boolean) -> Unit)? = null

    private suspend fun ensureReady(): Boolean {
        if (tts != null && initSuccess) return true
        return suspendCancellableCoroutine { cont ->
            synchronized(lock) {
                if (tts != null && initSuccess) {
                    if (cont.isActive) cont.resume(true)
                    return@suspendCancellableCoroutine
                }
                pendingWaiters += { ok ->
                    if (cont.isActive) cont.resume(ok)
                }
                if (isInitializing.compareAndSet(false, true)) {
                    scope.launch(Dispatchers.Main.immediate) {
                        var engine: TextToSpeech? = null
                        engine = TextToSpeech(appContext) { status ->
                            val ok = (status == TextToSpeech.SUCCESS)
                            val waiters: List<(Boolean) -> Unit>
                            synchronized(lock) {
                                initSuccess = ok
                                if (!ok) {
                                    runCatching { engine?.shutdown() }
                                    tts = null
                                } else {
                                    tts = engine
                                }
                                isInitializing.set(false)
                                waiters = pendingWaiters.toList()
                                pendingWaiters.clear()
                            }
                            waiters.forEach { it(ok) }
                        }
                    }
                }
            }
        }
    }

    suspend fun speak(
        text: String,
        accent: EnglishAccent = EnglishAccent.UK,
        speechRate: Float = 1.0f,
        isRecordingActive: Boolean = false,
        forceSpeaker: Boolean = false,
        onMuteAsrChanged: (Boolean) -> Unit = {}
    ): EnglishTtsOutcome {
        val clean = text.trim()
        if (clean.isEmpty()) return EnglishTtsOutcome.Error("Empty text")
        if (!ensureReady()) {
            return EnglishTtsOutcome.MissingVoicePack(
                messageZh = "当前设备未初始化系统英语语音引擎，请检查系统文字转语音设置",
                messageEn = "System TextToSpeech unavailable. Please check device TTS settings."
            )
        }
        val engine = tts ?: return EnglishTtsOutcome.Error("TTS uninitialized")

        val avail = runCatching { engine.isLanguageAvailable(accent.locale) }.getOrDefault(TextToSpeech.LANG_MISSING_DATA)
        if (avail < TextToSpeech.LANG_AVAILABLE) {
            // 若首选英音/美音缺失，尝试互为降级 Locale.US/Locale.UK
            val altLocale = if (accent == EnglishAccent.UK) Locale.US else Locale.UK
            val altAvail = runCatching { engine.isLanguageAvailable(altLocale) }.getOrDefault(TextToSpeech.LANG_MISSING_DATA)
            if (altAvail < TextToSpeech.LANG_AVAILABLE) {
                return EnglishTtsOutcome.MissingVoicePack(
                    messageZh = "系统尚未下载离线英语语音包（${accent.name}），请前往系统设置下载",
                    messageEn = "Offline English TTS pack (${accent.name}) missing. Install in Android TTS settings."
                )
            }
            engine.language = altLocale
        } else {
            engine.language = accent.locale
        }

        // 优先挑选纯离线 Voice（isNetworkConnectionRequired == false）
        var usedOfflineVoice = true
        runCatching {
            val targetLocale = engine.voice?.locale ?: accent.locale
            val voices = engine.voices.orEmpty()
            val offlineMatch = voices.firstOrNull { v: Voice ->
                !v.isNetworkConnectionRequired &&
                    v.locale.language.equals("en", ignoreCase = true) &&
                    v.locale.country.equals(targetLocale.country, ignoreCase = true)
            } ?: voices.firstOrNull { v: Voice ->
                !v.isNetworkConnectionRequired && v.locale.language.equals("en", ignoreCase = true)
            }
            if (offlineMatch != null) {
                engine.voice = offlineMatch
                usedOfflineVoice = true
            } else {
                usedOfflineVoice = false
            }
        }

        val route = when {
            routeManager.isHeadsetConnected() && !forceSpeaker -> OutputRoute.HEADSET
            isRecordingActive && !forceSpeaker -> OutputRoute.EARPIECE
            else -> OutputRoute.SPEAKER
        }
        val shouldMute = (route == OutputRoute.SPEAKER && isRecordingActive)

        return suspendCancellableCoroutine { cont ->
            val uttId = "dk_en_${UUID.randomUUID().toString().take(8)}"
            var finished = false

            fun finishOnce(outcome: EnglishTtsOutcome) {
                if (finished) return
                finished = true
                routeManager.restoreExternalOutputRoute()
                val cb = activeMuteCallback
                val wasMuted = activeMuted
                activeMuteCallback = null
                activeMuted = false
                if (wasMuted && cb != null) {
                    scope.launch {
                        delay(250L)
                        cb(false)
                    }
                }
                if (cont.isActive) cont.resume(outcome)
            }

            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == uttId) {
                        finishOnce(EnglishTtsOutcome.Played(route, usedOfflineVoice))
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == uttId) {
                        finishOnce(EnglishTtsOutcome.Error("TTS error"))
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId == uttId) {
                        finishOnce(EnglishTtsOutcome.Error("TTS error ($errorCode)"))
                    }
                }
            })

            try {
                routeManager.applyExternalOutputRoute(route)
                if (shouldMute) {
                    onMuteAsrChanged(true)
                    activeMuted = true
                    activeMuteCallback = onMuteAsrChanged
                }
                engine.setSpeechRate(speechRate.coerceIn(0.65f, 1.25f))
                engine.setPitch(1.0f)

                val params = Bundle().apply {
                    if (route == OutputRoute.EARPIECE) {
                        putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_VOICE_CALL)
                    } else {
                        putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
                    }
                }
                val rc = engine.speak(clean, TextToSpeech.QUEUE_FLUSH, params, uttId)
                if (rc != TextToSpeech.SUCCESS) {
                    finishOnce(EnglishTtsOutcome.Error("TTS speak rejected ($rc)"))
                }
            } catch (t: Throwable) {
                finishOnce(EnglishTtsOutcome.Error(t.message ?: "TTS exception"))
            }

            cont.invokeOnCancellation {
                runCatching { engine.stop() }
                finishOnce(EnglishTtsOutcome.Error("Cancelled"))
            }
        }
    }

    fun stop() {
        runCatching { tts?.stop() }
        routeManager.restoreExternalOutputRoute()
        if (activeMuted) {
            val cb = activeMuteCallback
            activeMuted = false
            activeMuteCallback = null
            cb?.invoke(false)
        }
    }

    fun release() {
        stop()
        synchronized(lock) {
            runCatching { tts?.shutdown() }
            tts = null
            initSuccess = false
        }
    }
}
