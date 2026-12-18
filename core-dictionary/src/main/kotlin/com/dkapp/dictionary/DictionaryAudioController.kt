package com.dkapp.dictionary

import com.dkapp.asr.PiperTtsEngine
import com.dkapp.audio.AudioRoutePlaybackManager
import com.dkapp.audio.OutputRoute
import com.dkapp.audio.SessionAudioPlayer
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.model.ModelSlot
import com.dkapp.data.prefs.AppPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

data class DictAudioUiState(
    val isSpeaking: Boolean = false,
    val activeTag: String? = null,
    val slowMode: Boolean = false,
    val englishAccent: EnglishAccent = EnglishAccent.UK,
    val lastOutputRoute: OutputRoute? = null,
    val showEarpiecePrivacyNotice: Boolean = false,
    val noticeMessage: String? = null
)

/**
 * 词典统一离线发音控制器：
 * - 丹麦语：复用懒加载 [PiperTtsEngine]（支持 1.0x / 0.72x 双速，遵循 5 分钟空闲自动 release() 释放 185MB C++ 内存）；
 * - 英语：复用 [OfflineEnglishTtsPlayer]（零权限离线 UK/US 双音与 1.0x / 0.72x 双速）；
 * - 原声切片：调用 [SessionAudioPlayer.playSegment] 精准播放历史 M4A 中的原句片段；
 * - 防社死 & 防回录：后台开会录音且未戴耳机时默认走手机听筒，显式外放则自动置位 ASR 输入静音并延时 250ms 恢复。
 */
class DictionaryAudioController(
    private val registry: ModelRegistry,
    private val preferences: AppPreferences,
    private val piperEngine: PiperTtsEngine,
    private val englishPlayer: OfflineEnglishTtsPlayer,
    private val routeManager: AudioRoutePlaybackManager,
    private val sessionAudioPlayer: SessionAudioPlayer,
    private val isRecordingProvider: () -> Boolean,
    private val onMuteAsrChanged: (Boolean) -> Unit,
    private val isExclusive7bActive: () -> Boolean = { false }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _uiState = MutableStateFlow(DictAudioUiState())
    val uiState: StateFlow<DictAudioUiState> = _uiState.asStateFlow()

    private var playJob: Job? = null
    private var idleUnloadJob: Job? = null

    fun toggleSlowMode() {
        _uiState.update { it.copy(slowMode = !it.slowMode) }
    }

    fun toggleEnglishAccent() {
        _uiState.update {
            it.copy(englishAccent = if (it.englishAccent == EnglishAccent.UK) EnglishAccent.US else EnglishAccent.UK)
        }
    }

    fun clearNotice() {
        _uiState.update { it.copy(noticeMessage = null) }
    }

    fun isHeadsetConnected(): Boolean = routeManager.isHeadsetConnected()

    fun hasEarpiece(): Boolean = routeManager.hasEarpiece()

    fun speakWordOrSentence(
        text: String,
        lang: String,
        tag: String = text,
        forceSpeaker: Boolean = false
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        stopAll()

        val slow = _uiState.value.slowMode
        val speed = if (slow) 0.72f else 1.0f
        val recording = isRecordingProvider()
        val isDanish = lang.equals("da", ignoreCase = true)

        playJob = scope.launch {
            val expectedRoute = routeManager.resolveRoute(
                forceSpeaker = forceSpeaker,
                isRecordingActive = recording
            )
            _uiState.update {
                it.copy(
                    isSpeaking = true,
                    activeTag = tag,
                    lastOutputRoute = expectedRoute,
                    showEarpiecePrivacyNotice = (expectedRoute == OutputRoute.EARPIECE),
                    noticeMessage = null
                )
            }

            if (isDanish) {
                runCatching {
                    val ttsDir = registry.resolveSlotDir(ModelSlot.TTS)
                    if (PiperTtsEngine.resolveModelFiles(ttsDir) == null) {
                        val fallbackOutcome = englishPlayer.speak(
                            text = clean,
                            accent = _uiState.value.englishAccent,
                            speechRate = speed,
                            isRecordingActive = recording,
                            forceSpeaker = forceSpeaker,
                            onMuteAsrChanged = onMuteAsrChanged
                        )
                        if (fallbackOutcome is EnglishTtsOutcome.MissingVoicePack) {
                            val isEn = preferences.current().uiLanguage.equals("en", ignoreCase = true)
                            _uiState.update {
                                it.copy(noticeMessage = if (isEn) fallbackOutcome.messageEn else fallbackOutcome.messageZh)
                            }
                        }
                        return@runCatching
                    }
                    if (isExclusive7bActive()) {
                        _uiState.update { it.copy(noticeMessage = "会后精校/独占任务运行中，暂不合成 Piper 语音") }
                        return@runCatching
                    }
                    if (!piperEngine.isLoaded()) {
                        piperEngine.load(ttsDir, numThreads = 2)
                    }
                    val syn = piperEngine.synthesize(clean, speed = speed)
                    val playToOther = (expectedRoute == OutputRoute.SPEAKER)
                    routeManager.playTtsAudio(
                        samples = syn.samples,
                        sampleRate = syn.sampleRate,
                        playToOtherPerson = playToOther,
                        speed = 1.0f,
                        isRecordingActive = recording,
                        onMuteAsrChanged = { muted ->
                            if (recording || !muted) {
                                onMuteAsrChanged(muted)
                            }
                        }
                    )
                    schedulePiperAutoUnload()
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    _uiState.update { it.copy(noticeMessage = err.message ?: "Piper TTS failed") }
                }
            } else {
                val outcome = englishPlayer.speak(
                    text = clean,
                    accent = _uiState.value.englishAccent,
                    speechRate = speed,
                    isRecordingActive = recording,
                    forceSpeaker = forceSpeaker,
                    onMuteAsrChanged = onMuteAsrChanged
                )
                if (outcome is EnglishTtsOutcome.MissingVoicePack) {
                    val isEn = preferences.current().uiLanguage.equals("en", ignoreCase = true)
                    _uiState.update {
                        it.copy(noticeMessage = if (isEn) outcome.messageEn else outcome.messageZh)
                    }
                } else if (outcome is EnglishTtsOutcome.Error && outcome.reason != "Cancelled") {
                    _uiState.update { it.copy(noticeMessage = outcome.reason) }
                }
            }

            _uiState.update { it.copy(isSpeaking = false, activeTag = null) }
        }
    }

    fun playOriginalSnippet(
        audioFile: File,
        startMs: Long,
        endMs: Long,
        tag: String = "snippet",
        forceSpeaker: Boolean = false
    ) {
        stopAll()
        val recording = isRecordingProvider()
        val speed = if (_uiState.value.slowMode) 0.72f else 1.0f
        val route = sessionAudioPlayer.playSegment(
            file = audioFile,
            startMs = startMs,
            endMs = endMs,
            speed = speed,
            routeManager = routeManager,
            isRecordingActive = recording,
            forceSpeaker = forceSpeaker,
            onMuteAsrChanged = onMuteAsrChanged,
            onFinished = {
                _uiState.update { it.copy(isSpeaking = false, activeTag = null) }
            }
        )
        _uiState.update {
            it.copy(
                isSpeaking = true,
                activeTag = tag,
                lastOutputRoute = route,
                showEarpiecePrivacyNotice = (route == OutputRoute.EARPIECE),
                noticeMessage = null
            )
        }
    }

    fun stopAll() {
        playJob?.cancel()
        playJob = null
        routeManager.stopCurrentPlayback()
        englishPlayer.stop()
        sessionAudioPlayer.stop()
        runCatching { onMuteAsrChanged(false) }
        _uiState.update { it.copy(isSpeaking = false, activeTag = null) }
    }

    private fun schedulePiperAutoUnload() {
        idleUnloadJob?.cancel()
        val idleMinutes = preferences.current().ttsAutoUnloadMinutes.coerceAtLeast(1)
        idleUnloadJob = scope.launch {
            delay(idleMinutes * 60_000L)
            runCatching { piperEngine.release() }
        }
    }
}
