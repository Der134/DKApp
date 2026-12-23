package com.dkapp.audio

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.SystemClock
import android.util.Log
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

private const val TAG = "SessionAudioPlayer"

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
    private var activeTimeMapper: M4aPlaybackTimeMapper = M4aPlaybackTimeMapper.IDENTITY
    private var activeMediaDurationMs: Long = 0L
    private var tickerJob: Job? = null
    private var unmuteDelayJob: Job? = null
    private var pendingUnmuteCallback: ((Boolean) -> Unit)? = null
    private var muteGeneration: Long = 0L
    private var segmentJob: Job? = null
    private var activeSegmentMuteCallback: ((Boolean) -> Unit)? = null
    private var activeSegmentRouteManager: AudioRoutePlaybackManager? = null
    private var activeSegmentDidMute: Boolean = false
    private var activeSegmentFinishCallback: (() -> Unit)? = null
    private var isSegmentMode: Boolean = false
    private var activeSegmentToken: Long = 0L
    private var segmentCleanedUp: Boolean = true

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
        flushPendingUnmute()
        stopSegmentInternal(waitTail = false)
        tickerJob?.cancel()
        tickerJob = null
        releaseInternal()
        _state.update { it.copy(isPlaying = false) }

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
        var registeredCallbacks = false
        try {
            routeManager.applyExternalOutputRoute(route)
            val mp = MediaPlayer().apply {
                setAudioAttributes(attrs)
                setDataSource(file.absolutePath)
                prepare()
            }
            val mapper = M4aPlaybackTimeMapper.fromFile(file)
            val mediaDur = mp.duration.toLong().coerceAtLeast(1L)
            val logicalDur = mapper.effectiveLogicalDurationMs(mediaDur).coerceAtLeast(1L)
            val effStart = (startMs - 120L).coerceIn(0L, logicalDur)
            var effEnd = (endMs + 180L).coerceIn(0L, logicalDur)
            if (effEnd <= effStart + 250L) {
                effEnd = (effStart + 1500L).coerceAtMost(logicalDur)
            }
            val mediaStart = mapper.logicalToMediaMs(effStart, mediaDur)
            val mediaEnd = mapper.logicalToMediaMs(effEnd, mediaDur)
            val segToken = ++activeSegmentToken
            player = mp
            loadedPath = file.absolutePath
            activeTimeMapper = mapper
            activeMediaDurationMs = mediaDur
            isSegmentMode = true
            segmentCleanedUp = false

            mp.setOnCompletionListener {
                if (player === mp && isSegmentMode) {
                    cleanupAfterSegment(expectedToken = segToken, waitTail = true)
                }
            }

            runCatching {
                mp.seekTo(mediaStart, MediaPlayer.SEEK_CLOSEST)
            }.onFailure {
                runCatching { mp.seekTo(mediaStart, MediaPlayer.SEEK_PREVIOUS_SYNC) }
                    .onFailure { mp.seekTo(mediaStart.toInt()) }
            }

            // 先注册回调并开启外放 ASR 静音门控，再写入可能隐式起播的 playbackParams
            val shouldMute = route == OutputRoute.SPEAKER && isRecordingActive
            activeSegmentRouteManager = routeManager
            activeSegmentMuteCallback = onMuteAsrChanged
            activeSegmentDidMute = shouldMute
            activeSegmentFinishCallback = onFinished
            registeredCallbacks = true

            if (shouldMute) {
                didMute = true
                onMuteAsrChanged(true)
            }
            if (segmentCleanedUp || activeSegmentToken != segToken || player !== mp) {
                return route
            }

            runCatching {
                mp.playbackParams = PlaybackParams().setSpeed(targetSpeed).setPitch(1.0f).allowDefaults()
            }.onFailure { t ->
                Log.w(TAG, "playSegment setPlaybackParams failed: speed=$targetSpeed", t)
            }

            if (!mp.isPlaying) {
                mp.start()
            }
            _state.update {
                it.copy(
                    isPlaying = true,
                    positionMs = effStart,
                    durationMs = logicalDur,
                    speed = targetSpeed,
                    activeFilePath = file.absolutePath,
                    errorMessage = null
                )
            }

            val expectedSpanMs = ((mediaEnd - mediaStart) / targetSpeed).toLong().coerceAtLeast(250L)
            val wallDeadline = SystemClock.elapsedRealtime() + expectedSpanMs + 450L
            segmentJob = scope.launch {
                while (isActive) {
                    val curPlayer = player ?: break
                    val curMediaPos = runCatching { curPlayer.currentPosition.toLong() }.getOrDefault(mediaEnd)
                    val curLogicalPos = mapper.mediaToLogicalMs(curMediaPos, mediaDur)
                    _state.update { st -> st.copy(positionMs = curLogicalPos) }
                    if (!curPlayer.isPlaying || curMediaPos >= mediaEnd || SystemClock.elapsedRealtime() >= wallDeadline) {
                        break
                    }
                    delay(25L)
                }
                cleanupAfterSegment(expectedToken = segToken, waitTail = true)
            }
        } catch (t: Throwable) {
            activeSegmentToken++
            val hadCleanup = !segmentCleanedUp
            val needsCleanup = !registeredCallbacks || hadCleanup
            segmentCleanedUp = true
            activeSegmentRouteManager = null
            activeSegmentMuteCallback = null
            activeSegmentDidMute = false
            activeSegmentFinishCallback = null
            if (needsCleanup) {
                if (didMute) {
                    runCatching { onMuteAsrChanged(false) }
                        .onFailure { Log.w(TAG, "playSegment unmute on failure threw", it) }
                }
                runCatching { routeManager.restoreExternalOutputRoute() }
                    .onFailure { Log.w(TAG, "playSegment restore route on failure threw", it) }
            }
            releaseInternal()
            _state.update { it.copy(isPlaying = false, errorMessage = "原声切片播放失败: ${t.message}") }
            if (needsCleanup) {
                onFinished()
            }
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
            // 从切片模式切换全文回放（即使同一路径）时，必须先安全清理一次旧切片并重建全文播放器，
            // 避免旧 segmentJob / 路由 / 完成回调 / 听筒属性污染全文播放
            if (isSegmentMode || segmentJob != null || !segmentCleanedUp) {
                stopSegmentInternal(waitTail = false)
                tickerJob?.cancel()
                tickerJob = null
                releaseInternal()
            }
            if (loadedPath != file.absolutePath || player == null) {
                releaseInternal()
                val mapper = M4aPlaybackTimeMapper.fromFile(file)
                val mp = MediaPlayer().apply {
                    setDataSource(file.absolutePath)
                    prepare()
                    setOnCompletionListener { completed ->
                        // 逻辑尾停后系统完成通知可能晚于下一次起播。
                        if (completed !== player || isSegmentMode || !_state.value.isPlaying || completed.isPlaying) {
                            return@setOnCompletionListener
                        }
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
                activeTimeMapper = mapper
                activeMediaDurationMs = mp.duration.toLong().coerceAtLeast(0L)
            }
            val mp = player ?: return
            val mediaDur = activeMediaDurationMs.takeIf { it > 0L } ?: mp.duration.toLong().coerceAtLeast(0L)
            activeMediaDurationMs = mediaDur
            val logicalDur = activeTimeMapper.effectiveLogicalDurationMs(mediaDur)
            val clampedLogicalPos = safePos.coerceIn(0L, logicalDur)
            val mediaPos = activeTimeMapper.logicalToMediaMs(clampedLogicalPos, mediaDur)

            runCatching {
                mp.seekTo(mediaPos, MediaPlayer.SEEK_CLOSEST)
            }.onFailure {
                runCatching { mp.seekTo(mediaPos, MediaPlayer.SEEK_PREVIOUS_SYNC) }
                    .onFailure { mp.seekTo(mediaPos.toInt()) }
            }

            runCatching {
                mp.playbackParams = PlaybackParams().setSpeed(targetSpeed).setPitch(1.0f).allowDefaults()
            }.onFailure { Log.w(TAG, "seekAndPlay setPlaybackParams failed: speed=$targetSpeed", it) }
            if (!mp.isPlaying) {
                mp.start()
            }
            _state.update {
                it.copy(
                    isPlaying = true,
                    positionMs = clampedLogicalPos,
                    durationMs = logicalDur,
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
        if (isSegmentMode) return
        val mp = player ?: return
        runCatching {
            val mediaDur = activeMediaDurationMs.takeIf { it > 0L } ?: mp.duration.toLong().coerceAtLeast(0L)
            val logicalDur = activeTimeMapper.effectiveLogicalDurationMs(mediaDur)
            if (mp.isPlaying) {
                mp.pause()
                tickerJob?.cancel()
                val logicalPos = activeTimeMapper.mediaToLogicalMs(mp.currentPosition.toLong(), mediaDur)
                _state.update { it.copy(isPlaying = false, positionMs = logicalPos) }
            } else {
                val mediaStart = activeTimeMapper.logicalToMediaMs(0L, mediaDur)
                val mediaEnd = activeTimeMapper.logicalToMediaMs(logicalDur, mediaDur)
                val curMedia = mp.currentPosition.toLong()
                val shouldRewind = curMedia < mediaStart || curMedia >= mediaEnd ||
                    (logicalDur > 0L && _state.value.positionMs >= logicalDur)
                if (shouldRewind) {
                    runCatching { mp.seekTo(mediaStart, MediaPlayer.SEEK_CLOSEST) }
                        .onFailure { mp.seekTo(mediaStart.toInt()) }
                }
                val targetSpeed = _state.value.speed
                runCatching {
                    mp.playbackParams = PlaybackParams().setSpeed(targetSpeed).setPitch(1.0f).allowDefaults()
                }.onFailure { t ->
                    Log.w(TAG, "togglePauseResume setPlaybackParams failed: speed=$targetSpeed", t)
                }
                if (!mp.isPlaying) {
                    mp.start()
                }
                _state.update {
                    it.copy(
                        isPlaying = true,
                        positionMs = if (shouldRewind) 0L else it.positionMs,
                        durationMs = logicalDur
                    )
                }
                startTicker()
            }
        }.onFailure { t ->
            Log.w(TAG, "togglePauseResume failed", t)
        }
    }

    fun setSpeed(speed: Float) {
        if (isSegmentMode) return
        val target = speed.coerceIn(0.65f, 1.5f)
        _state.update { it.copy(speed = target) }
        val mp = player ?: return
        if (mp.isPlaying) {
            runCatching {
                mp.playbackParams = PlaybackParams().setSpeed(target).setPitch(1.0f).allowDefaults()
            }.onFailure { t ->
                Log.w(TAG, "setSpeed setPlaybackParams failed: speed=$target", t)
            }
        }
    }

    fun seekTo(positionMs: Long) {
        if (isSegmentMode) return
        val mp = player ?: return
        val mediaDur = activeMediaDurationMs.takeIf { it > 0L } ?: mp.duration.toLong().coerceAtLeast(0L)
        val logicalDur = activeTimeMapper.effectiveLogicalDurationMs(mediaDur)
        val clampedLogical = positionMs.coerceIn(0L, logicalDur)
        val mediaPos = activeTimeMapper.logicalToMediaMs(clampedLogical, mediaDur)
        runCatching {
            mp.seekTo(mediaPos, MediaPlayer.SEEK_CLOSEST)
        }.onFailure {
            mp.seekTo(mediaPos.toInt())
        }
        _state.update { it.copy(positionMs = clampedLogical, durationMs = logicalDur) }
    }

    fun stop() {
        flushPendingUnmute()
        stopSegmentInternal(waitTail = false)
        tickerJob?.cancel()
        releaseInternal()
        _state.value = AudioPlaybackState(speed = _state.value.speed)
    }

    private fun flushPendingUnmute() {
        unmuteDelayJob?.cancel()
        unmuteDelayJob = null
        muteGeneration++
        val cb = pendingUnmuteCallback
        pendingUnmuteCallback = null
        if (cb != null) {
            runCatching { cb(false) }
        }
    }

    private fun stopSegmentInternal(waitTail: Boolean) {
        val job = segmentJob
        segmentJob = null
        job?.cancel()
        cleanupAfterSegment(expectedToken = activeSegmentToken, waitTail = waitTail)
    }

    private fun cleanupAfterSegment(expectedToken: Long? = null, waitTail: Boolean) {
        if (expectedToken != null && expectedToken != activeSegmentToken) return
        if (segmentCleanedUp) return
        segmentCleanedUp = true
        segmentJob?.cancel()
        segmentJob = null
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
        if (didMute && muteCb != null) {
            flushPendingUnmute()
            val gen = muteGeneration
            if (waitTail) {
                pendingUnmuteCallback = muteCb
                val guardMs = (rm?.speakerEchoGuardMs ?: 250L).coerceAtLeast(250L)
                unmuteDelayJob = scope.launch {
                    delay(guardMs)
                    if (gen == muteGeneration) {
                        val cb = pendingUnmuteCallback
                        pendingUnmuteCallback = null
                        unmuteDelayJob = null
                        if (cb != null) {
                            runCatching { cb(false) }
                        }
                    }
                }
            } else {
                runCatching { muteCb(false) }
            }
        }
        finishCb?.invoke()
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                // 异步定位后先保留请求位置，避免首拍把旧尾帧当作本次播放结束。
                delay(100)
                val mp = player ?: break
                if (!mp.isPlaying) break
                val mediaPos = runCatching { mp.currentPosition.toLong() }.getOrNull()
                if (mediaPos != null) {
                    val mediaDur = activeMediaDurationMs.takeIf { it > 0L }
                        ?: runCatching { mp.duration.toLong().coerceAtLeast(0L) }.getOrDefault(0L)
                    val logicalDur = activeTimeMapper.effectiveLogicalDurationMs(mediaDur)
                    val mediaEnd = activeTimeMapper.logicalToMediaMs(logicalDur, mediaDur)
                    if (activeTimeMapper.primingOffsetMs > 0L && mediaEnd < mediaDur && mediaPos >= mediaEnd) {
                        runCatching { mp.pause() }
                        _state.update { it.copy(isPlaying = false, positionMs = logicalDur) }
                        break
                    }
                    val logicalPos = activeTimeMapper.mediaToLogicalMs(mediaPos, mediaDur)
                    _state.update { it.copy(positionMs = logicalPos) }
                }
            }
        }
    }

    private fun releaseInternal() {
        player?.let { mp ->
            runCatching { mp.setOnCompletionListener(null) }
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.release() }
        }
        player = null
        loadedPath = null
        isSegmentMode = false
        activeTimeMapper = M4aPlaybackTimeMapper.IDENTITY
        activeMediaDurationMs = 0L
    }
}
