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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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

        /**
         * 纯逻辑离线语音选型校验（fail-closed）：
         * 严格排除 isNetworkConnectionRequired == true 或未知离线状态的候选。
         */
        data class VoiceCandidate(
            val id: String,
            val language: String,
            val country: String,
            val isNetworkConnectionRequired: Boolean
        )

        fun pickStrictOfflineEnglishVoiceId(
            voices: List<VoiceCandidate>,
            targetCountry: String
        ): String? {
            if (voices.isEmpty()) return null
            val offlineEn = voices.filter {
                !it.isNetworkConnectionRequired && it.language.equals("en", ignoreCase = true)
            }
            if (offlineEn.isEmpty()) return null
            return offlineEn.firstOrNull { it.country.equals(targetCountry, ignoreCase = true) }?.id
                ?: offlineEn.first().id
        }

        fun resolveTimeoutOutcome(): EnglishTtsOutcome = EnglishTtsOutcome.Error("TTS timeout")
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
    private var delayedUnmuteJob: Job? = null
    private val muteGeneration = AtomicLong(0L)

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
        val voices = runCatching { engine.voices.orEmpty().toList() }.getOrDefault(emptyList())
        if (voices.isEmpty()) {
            // fail-closed：无法确认存在离线语音包时拒绝播放，严防静默走云端合成
            return false to false
        }
        val fallbackOrder = buildLocaleFallbackOrder(accent)
        var targetCountry = accent.locale.country
        for (loc in fallbackOrder) {
            val avail = runCatching { engine.isLanguageAvailable(loc) }.getOrDefault(TextToSpeech.LANG_MISSING_DATA)
            if (avail >= TextToSpeech.LANG_AVAILABLE) {
                targetCountry = loc.country.ifBlank { accent.locale.country }
                break
            }
        }

        val candidates = voices.map { v ->
            VoiceCandidate(
                id = v.name,
                language = v.locale?.language.orEmpty(),
                country = v.locale?.country.orEmpty(),
                isNetworkConnectionRequired = v.isNetworkConnectionRequired
            )
        }
        val chosenId = pickStrictOfflineEnglishVoiceId(candidates, targetCountry)
            ?: return false to false
        val chosenVoice = voices.firstOrNull { it.name == chosenId && !it.isNetworkConnectionRequired }
            ?: return false to false

        val setVoiceRc = runCatching { engine.setVoice(chosenVoice) }.getOrDefault(TextToSpeech.ERROR)
        if (setVoiceRc != TextToSpeech.SUCCESS) {
            return false to false
        }
        val actualVoice = runCatching { engine.voice }.getOrNull()
        if (actualVoice == null || actualVoice.isNetworkConnectionRequired) {
            return false to false
        }
        return true to true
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
        if (!localeOk || !usedOfflineVoice) {
            return EnglishTtsOutcome.MissingVoicePack(
                messageZh = "未检测到确认离线的英语语音包（${accent.name}），已拦截在线回退；请在系统 TTS 设置中下载离线英语语音包",
                messageEn = "Verified offline English TTS pack (${accent.name}) missing. Network fallback blocked; install offline voice in Android TTS settings."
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
                val finished = AtomicBoolean(false)

                fun finishOnce(outcome: EnglishTtsOutcome, immediateUnmute: Boolean = false) {
                    if (!finished.compareAndSet(false, true)) return
                    routeManager.restoreExternalOutputRoute()
                    val cb = activeMuteCallback
                    val wasMuted = activeMuted
                    activeMuteCallback = null
                    activeMuted = false
                    if (wasMuted && cb != null) {
                        delayedUnmuteJob?.cancel()
                        val gen = muteGeneration.incrementAndGet()
                        if (immediateUnmute) {
                            cb(false)
                        } else {
                            val guardMs = routeManager.speakerEchoGuardMs.coerceAtLeast(250L)
                            delayedUnmuteJob = scope.launch {
                                delay(guardMs)
                                if (muteGeneration.get() == gen) {
                                    cb(false)
                                }
                            }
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

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        if (utteranceId == uttId) {
                            finishOnce(EnglishTtsOutcome.Error("Cancelled"), immediateUnmute = true)
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId == uttId) {
                            finishOnce(EnglishTtsOutcome.Error("TTS error"), immediateUnmute = true)
                        }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (utteranceId == uttId) {
                            finishOnce(EnglishTtsOutcome.Error("TTS error ($errorCode)"), immediateUnmute = true)
                        }
                    }
                })

                try {
                    routeManager.applyExternalOutputRoute(route)
                    if (shouldMute) {
                        delayedUnmuteJob?.cancel()
                        delayedUnmuteJob = null
                        muteGeneration.incrementAndGet()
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
                        finishOnce(EnglishTtsOutcome.Error("TTS speak rejected ($rc)"), immediateUnmute = true)
                    }
                } catch (ce: CancellationException) {
                    finishOnce(EnglishTtsOutcome.Error("Cancelled"), immediateUnmute = true)
                    throw ce
                } catch (t: Throwable) {
                    finishOnce(EnglishTtsOutcome.Error(t.message ?: "TTS exception"), immediateUnmute = true)
                }

                cont.invokeOnCancellation {
                    runCatching { engine.stop() }
                    finishOnce(EnglishTtsOutcome.Error("Cancelled"), immediateUnmute = true)
                }
            }
        }
        return speakResult ?: resolveTimeoutOutcome()
    }

    fun stop() {
        delayedUnmuteJob?.cancel()
        delayedUnmuteJob = null
        muteGeneration.incrementAndGet()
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
