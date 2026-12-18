package com.dkapp.audio

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

data class AudioPlaybackState(
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val speed: Float = 1.0f,
    val activeFilePath: String? = null,
    val errorMessage: String? = null
)

/**
 * 会后点句回听原声播放器：
 * - 基于 MediaPlayer + PlaybackParams(0.75x / 1.0x / 1.25x) 与 API 29+ SEEK_CLOSEST 毫秒级定位；
 * - 若特定 OEM/低码率容器不支持 SEEK_CLOSEST，自动回退至 SEEK_PREVIOUS_SYNC。
 */
class SessionAudioPlayer {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(AudioPlaybackState())
    val state: StateFlow<AudioPlaybackState> = _state.asStateFlow()

    private var player: MediaPlayer? = null
    private var loadedPath: String? = null
    private var tickerJob: Job? = null
    private var unmuteDelayJob: Job? = null
    private var muteGeneration: Long = 0L
    private var segmentJob: Job? = null
    private var activeSegmentMuteCallback: ((Boolean) -> Unit)? = null
    private var activeSegmentRouteManager: AudioRoutePlaybackManager? = null
    private var activeSegmentDidMute: Boolean = false
    private var activeSegmentFinishCallback: (() -> Unit)? = null

    /**
     * 句子级 M4A 原声时间片精准起止播放（用于词典/SRS 闪卡回听原句）：
     * - 自动前伸 120ms / 后延 180ms 补偿 AAC-LC 帧边界；
     * - 录音进行中未戴耳机且未强制外放时默认走听筒私密播报；外放时自动置位 ASR 静音门控并保留 250ms 残响保护。
     */
    fun playSegment(
        file: File,
        startMs: Long,
        endMs: Long,
        speed: Float = 1.0f,
        routeManager: AudioRoutePlaybackManager,
        isRecordingActive: Boolean,
        forceSpeaker: Boolean = false,
        onMuteAsrChanged: (Boolean) -> Unit = {},
        onFinished: () -> Unit = {}
    ): OutputRoute {
        val route = routeManager.resolveRoute(
            forceSpeaker = forceSpeaker,
            isRecordingActive = isRecordingActive
        )
        if (!file.exists() || file.length() <= 0L) {
            _state.update { it.copy(errorMessage = "录音文件不存在或为空: ${file.name}") }
            onFinished()
            return route
        }
        val targetSpeed = speed.coerceIn(0.65f, 1.5f)
        unmuteDelayJob?.cancel()
        unmuteDelayJob = null
        muteGeneration++
        stopSegmentInternal(waitTail = false)
        tickerJob?.cancel()
        releaseInternal()

        val attrs = AudioAttributes.Builder()
            .setUsage(
                if (route == OutputRoute.EARPIECE) {
                    AudioAttributes.USAGE_VOICE_COMMUNICATION
                } else {
                    AudioAttributes.USAGE_MEDIA
                }
            )
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        var didMute = false
        try {
            routeManager.applyExternalOutputRoute(route)
            val mp = MediaPlayer().apply {
                setAudioAttributes(attrs)
                setDataSource(file.absolutePath)
                prepare()
            }
            val dur = mp.duration.toLong().coerceAtLeast(1L)
            val effStart = (startMs - 120L).coerceIn(0L, dur)
            var effEnd = (endMs + 180L).coerceIn(0L, dur)
            if (effEnd <= effStart + 250L) {
                effEnd = (effStart + 1500L).coerceAtMost(dur)
            }
            player = mp
            loadedPath = file.absolutePath

            mp.setOnCompletionListener {
                cleanupAfterSegment(waitTail = true)
            }

            runCatching {
                mp.seekTo(effStart, MediaPlayer.SEEK_CLOSEST)
            }.onFailure {
                runCatching { mp.seekTo(effStart, MediaPlayer.SEEK_PREVIOUS_SYNC) }
                    .onFailure { mp.seekTo(effStart.toInt()) }
            }
            runCatching {
                mp.playbackParams = PlaybackParams().setSpeed(targetSpeed).setPitch(1.0f)
            }

            if (route == OutputRoute.SPEAKER && isRecordingActive) {
                onMuteAsrChanged(true)
                didMute = true
            }
            activeSegmentRouteManager = routeManager
            activeSegmentMuteCallback = onMuteAsrChanged
            activeSegmentDidMute = didMute
            activeSegmentFinishCallback = onFinished

            mp.start()
            _state.update {
                it.copy(
                    isPlaying = true,
                    positionMs = effStart,
                    durationMs = dur,
                    speed = targetSpeed,
                    activeFilePath = file.absolutePath,
                    errorMessage = null
                )
            }

            val expectedSpanMs = ((effEnd - effStart) / targetSpeed).toLong().coerceAtLeast(250L)
            val wallDeadline = SystemClock.elapsedRealtime() + expectedSpanMs + 450L
            segmentJob = scope.launch {
                while (isActive) {
                    val curPlayer = player ?: break
                    val curPos = runCatching { curPlayer.currentPosition.toLong() }.getOrDefault(effEnd)
                    _state.update { st -> st.copy(positionMs = curPos) }
                    if (!curPlayer.isPlaying || curPos >= effEnd || SystemClock.elapsedRealtime() >= wallDeadline) {
                        break
                    }
                    delay(25L)
                }
                cleanupAfterSegment(waitTail = true)
            }
        } catch (t: Throwable) {
            if (didMute) {
                onMuteAsrChanged(false)
            }
            routeManager.restoreExternalOutputRoute()
            releaseInternal()
            _state.update { it.copy(isPlaying = false, errorMessage = "原声切片播放失败: ${t.message}") }
            onFinished()
        }
        return route
    }

    fun seekAndPlay(file: File, positionMs: Long, speed: Float = _state.value.speed) {
        if (!file.exists() || file.length() <= 0L) {
            _state.update { it.copy(errorMessage = "录音文件不存在或为空: ${file.name}") }
            return
        }
        val targetSpeed = speed.coerceIn(0.65f, 1.5f)
        val safePos = positionMs.coerceAtLeast(0L)

        try {
            if (loadedPath != file.absolutePath || player == null) {
                releaseInternal()
                val mp = MediaPlayer().apply {
                    setDataSource(file.absolutePath)
                    prepare()
                    setOnCompletionListener {
                        tickerJob?.cancel()
                        _state.update {
                            it.copy(
                                isPlaying = false,
                                positionMs = it.durationMs
                            )
                        }
                    }
                }
                player = mp
                loadedPath = file.absolutePath
            }
            val mp = player ?: return
            val dur = mp.duration.toLong().coerceAtLeast(0L)
            val clampedPos = safePos.coerceIn(0L, dur)

            runCatching {
                mp.seekTo(clampedPos, MediaPlayer.SEEK_CLOSEST)
            }.onFailure {
                runCatching { mp.seekTo(clampedPos, MediaPlayer.SEEK_PREVIOUS_SYNC) }
                    .onFailure { mp.seekTo(clampedPos.toInt()) }
            }

            runCatching {
                mp.playbackParams = PlaybackParams().setSpeed(targetSpeed).setPitch(1.0f)
            }
            if (!mp.isPlaying) {
                mp.start()
            }
            _state.update {
                it.copy(
                    isPlaying = true,
                    positionMs = clampedPos,
                    durationMs = dur,
                    speed = targetSpeed,
                    activeFilePath = file.absolutePath,
                    errorMessage = null
                )
            }
            startTicker()
        } catch (t: Throwable) {
            _state.update { it.copy(isPlaying = false, errorMessage = "原声播放失败: ${t.message}") }
        }
    }

    fun togglePauseResume() {
        val mp = player ?: return
        runCatching {
            if (mp.isPlaying) {
                mp.pause()
                tickerJob?.cancel()
                _state.update { it.copy(isPlaying = false, positionMs = mp.currentPosition.toLong()) }
            } else {
                runCatching {
                    mp.playbackParams = PlaybackParams().setSpeed(_state.value.speed).setPitch(1.0f)
                }
                mp.start()
                _state.update { it.copy(isPlaying = true) }
                startTicker()
            }
        }
    }

    fun setSpeed(speed: Float) {
        val target = speed.coerceIn(0.65f, 1.5f)
        _state.update { it.copy(speed = target) }
        val mp = player ?: return
        if (mp.isPlaying) {
            runCatching {
                mp.playbackParams = PlaybackParams().setSpeed(target).setPitch(1.0f)
            }
        }
    }

    fun seekTo(positionMs: Long) {
        val mp = player ?: return
        val dur = mp.duration.toLong().coerceAtLeast(0L)
        val clamped = positionMs.coerceIn(0L, dur)
        runCatching {
            mp.seekTo(clamped, MediaPlayer.SEEK_CLOSEST)
        }.onFailure {
            mp.seekTo(clamped.toInt())
        }
        _state.update { it.copy(positionMs = clamped) }
    }

    fun stop() {
        unmuteDelayJob?.cancel()
        unmuteDelayJob = null
        muteGeneration++
        stopSegmentInternal(waitTail = false)
        tickerJob?.cancel()
        releaseInternal()
        _state.value = AudioPlaybackState(speed = _state.value.speed)
    }

    private fun stopSegmentInternal(waitTail: Boolean) {
        segmentJob?.cancel()
        segmentJob = null
        cleanupAfterSegment(waitTail = waitTail)
    }

    private fun cleanupAfterSegment(waitTail: Boolean) {
        val mp = player
        if (mp != null) {
            runCatching {
                if (mp.isPlaying) {
                    mp.pause()
                }
            }
        }
        val rm = activeSegmentRouteManager
        val muteCb = activeSegmentMuteCallback
        val didMute = activeSegmentDidMute
        val finishCb = activeSegmentFinishCallback
        activeSegmentRouteManager = null
        activeSegmentMuteCallback = null
        activeSegmentDidMute = false
        activeSegmentFinishCallback = null

        rm?.restoreExternalOutputRoute()
        _state.update { it.copy(isPlaying = false) }
        finishCb?.invoke()
        if (didMute && muteCb != null) {
            unmuteDelayJob?.cancel()
            val gen = ++muteGeneration
            if (waitTail) {
                val guardMs = (rm?.speakerEchoGuardMs ?: 250L).coerceAtLeast(250L)
                unmuteDelayJob = scope.launch {
                    delay(guardMs)
                    if (gen == muteGeneration) {
                        muteCb(false)
                    }
                }
            } else {
                muteCb(false)
            }
        }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                val mp = player ?: break
                if (!mp.isPlaying) break
                val pos = runCatching { mp.currentPosition.toLong() }.getOrNull()
                if (pos != null) {
                    _state.update { it.copy(positionMs = pos) }
                }
                delay(100)
            }
        }
    }

    private fun releaseInternal() {
        player?.let { mp ->
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.release() }
        }
        player = null
        loadedPath = null
    }
}
