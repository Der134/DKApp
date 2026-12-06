package com.dkapp.audio

import android.media.MediaPlayer
import android.media.PlaybackParams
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
        tickerJob?.cancel()
        releaseInternal()
        _state.value = AudioPlaybackState(speed = _state.value.speed)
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
