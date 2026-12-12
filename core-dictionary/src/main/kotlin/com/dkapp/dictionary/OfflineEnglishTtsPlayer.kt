package com.dkapp.dictionary

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.dkapp.audio.AudioRoutePlaybackManager
import com.dkapp.audio.OutputRoute
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID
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
 * 零权限系统离线英语 TTS 播放器（适配 Android 11–16 `<queries> TTS_SERVICE` 包可见性与国产双语 OEM 引擎）：
 * - 先尝试默认构造初始化，失败时主动枚举 `INTENT_ACTION_TTS_SERVICE` 显式绑定已安装语音引擎（如 ColorOS 小布引擎）；
 * - 消除了 `TextToSpeech(...)` 构造函数同步回调时的变量赋值竞态，附带 4.5s 初始化与 12s 播报超时保护；
 * - 优先筛选 `isNetworkConnectionRequired == false` 的本地离线英语发音人，同时兼容双语 OEM 引擎回退。
 */
class OfflineEnglishTtsPlayer(
    context: Context,
    private val routeManager: AudioRoutePlaybackManager
) {
    companion object {
        private const val TAG = "OfflineEnglishTts"
        private const val INIT_TIMEOUT_MS = 4_500L
        private const val SPEAK_TIMEOUT_MS = 12_000L

        fun buildLocaleFallbackOrder(accent: EnglishAccent): List<Locale> {
            val secondary = if (accent == EnglishAccent.UK) Locale.US else Locale.UK
            return listOf(accent.locale, secondary, Locale.ENGLISH)
        }
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val initMutex = Mutex()

    @Volatile
    private var tts: TextToSpeech? = null
    @Volatile
    private var initSuccess = false
    @Volatile
    private var activeEnginePkg: String? = null

    @Volatile
    private var activeMuted = false
    @Volatile
    private var activeMuteCallback: ((Boolean) -> Unit)? = null

    private suspend fun ensureReady(): Boolean {
        if (tts != null && initSuccess) return true
        return initMutex.withLock {
            if (tts != null && initSuccess) return@withLock true

            val discoveredPackages = queryInstalledTtsPackages()
            val candidates = buildList<String?> {
                add(null)
                discoveredPackages.forEach { pkg -> add(pkg) }
            }.distinct()

            for (pkg in candidates) {
                val engine = initSingleEngine(pkg)
                if (engine != null) {
                    tts = engine
                    initSuccess = true
                    activeEnginePkg = pkg ?: runCatching { engine.defaultEngine }.getOrNull()
                    Log.i(TAG, "TTS initialized cleanly with engine=${activeEnginePkg ?: "default"}")
                    return@withLock true
                }
            }
            Log.w(TAG, "All TTS engines failed to initialize; discovered=$discoveredPackages")
            false
        }
    }

    private fun queryInstalledTtsPackages(): List<String> = runCatching {
        val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
        appContext.packageManager
            .queryIntentServices(intent, 0)
            .mapNotNull { it.serviceInfo?.packageName }
            .filter { it.isNotBlank() }
            .distinct()
    }.getOrDefault(emptyList())

    private suspend fun initSingleEngine(enginePkg: String?): TextToSpeech? {
        val statusDeferred = CompletableDeferred<Int>()
        val created = withContext(Dispatchers.Main.immediate) {
            runCatching {
                val listener = TextToSpeech.OnInitListener { status ->
                    statusDeferred.complete(status)
                }
                if (enginePkg.isNullOrBlank()) {
                    TextToSpeech(appContext, listener)
                } else {
                    TextToSpeech(appContext, listener, enginePkg)
                }
            }.onFailure { err ->
                Log.w(TAG, "TextToSpeech ctor threw for engine=$enginePkg: ${err.message}")
            }.getOrNull()
        } ?: return null

        val status = withTimeoutOrNull(INIT_TIMEOUT_MS) { statusDeferred.await() }
        if (status == TextToSpeech.SUCCESS) {
            return created
        }
        Log.w(TAG, "TextToSpeech init failed for engine=$enginePkg status=$status")
        withContext(Dispatchers.Main.immediate) {
            runCatching { created.shutdown() }
        }
        return null
    }

    private fun configureEnglishLocaleAndVoice(engine: TextToSpeech, accent: EnglishAccent): Pair<Boolean, Boolean> {
        val voices = runCatching { engine.voices.orEmpty() }.getOrDefault(emptyList())
        val fallbackOrder = buildLocaleFallbackOrder(accent)

        var selectedLocale: Locale? = null
        for (loc in fallbackOrder) {
            val avail = runCatching { engine.isLanguageAvailable(loc) }.getOrDefault(TextToSpeech.LANG_MISSING_DATA)
            if (avail >= TextToSpeech.LANG_AVAILABLE) {
                selectedLocale = loc
                break
            }
        }

        if (selectedLocale != null) {
            runCatching { engine.language = selectedLocale }
        } else {
            val enVoice = voices.firstOrNull { !it.isNetworkConnectionRequired && it.locale.language.equals("en", true) }
                ?: voices.firstOrNull { it.locale.language.equals("en", true) }
            if (enVoice != null) {
                runCatching { engine.voice = enVoice }
                selectedLocale = enVoice.locale
            } else {
                // 国产双语 TTS 引擎（如 ColorOS 小布语音）在英文 locale 报未安装时，通常可通过 defaultVoice/中文引擎直接读英文单词
                val hasDefaultVoice = runCatching { engine.defaultVoice != null }.getOrDefault(false)
                val zhAvail = runCatching { engine.isLanguageAvailable(Locale.CHINA) }
                    .getOrDefault(TextToSpeech.LANG_MISSING_DATA) >= TextToSpeech.LANG_AVAILABLE
                if (hasDefaultVoice || zhAvail || voices.isNotEmpty()) {
                    runCatching {
                        val fallbackVoice = engine.defaultVoice ?: voices.firstOrNull()
                        if (fallbackVoice != null) engine.voice = fallbackVoice else engine.language = Locale.CHINA
                    }
                    Log.i(TAG, "Using bilingual OEM fallback voice=${runCatching { engine.voice?.name }.getOrNull()}")
                    val offline = runCatching { engine.voice?.isNetworkConnectionRequired == false }.getOrDefault(true)
                    return true to offline
                }
                return false to false
            }
        }

        val targetCountry = selectedLocale?.country ?: accent.locale.country
        val offlineMatch = voices.firstOrNull { v: Voice ->
            !v.isNetworkConnectionRequired &&
                v.locale.language.equals("en", ignoreCase = true) &&
                v.locale.country.equals(targetCountry, ignoreCase = true)
        } ?: voices.firstOrNull { v: Voice ->
            !v.isNetworkConnectionRequired && v.locale.language.equals("en", ignoreCase = true)
        }
        val anyEnMatch = offlineMatch ?: voices.firstOrNull { v: Voice ->
            v.locale.language.equals("en", ignoreCase = true)
        }

        val usedOfflineVoice = if (offlineMatch != null) {
            runCatching { engine.voice = offlineMatch }
            true
        } else if (anyEnMatch != null) {
            runCatching { engine.voice = anyEnMatch }
            !anyEnMatch.isNetworkConnectionRequired
        } else {
            runCatching { engine.voice?.isNetworkConnectionRequired == false }.getOrDefault(true)
        }
        return true to usedOfflineVoice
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

        val (localeOk, usedOfflineVoice) = withContext(Dispatchers.Main.immediate) {
            configureEnglishLocaleAndVoice(engine, accent)
        }
        if (!localeOk) {
            return EnglishTtsOutcome.MissingVoicePack(
                messageZh = "系统尚未下载离线英语语音包（${accent.name}），请前往系统设置下载",
                messageEn = "Offline English TTS pack (${accent.name}) missing. Install in Android TTS settings."
            )
        }

        val route = routeManager.resolveRoute(
            forceSpeaker = forceSpeaker,
            isRecordingActive = isRecordingActive
        )
        val shouldMute = (route == OutputRoute.SPEAKER && isRecordingActive)

        val speakResult = withTimeoutOrNull(SPEAK_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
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
                        val guardMs = routeManager.speakerEchoGuardMs.coerceAtLeast(250L)
                        scope.launch {
                            delay(guardMs)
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
        return speakResult ?: EnglishTtsOutcome.Played(route, usedOfflineVoice)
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
        runCatching { tts?.shutdown() }
        tts = null
        initSuccess = false
        activeEnginePkg = null
    }
}
