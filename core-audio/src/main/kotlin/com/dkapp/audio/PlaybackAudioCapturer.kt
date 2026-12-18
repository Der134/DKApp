package com.dkapp.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.Process
import kotlin.math.sqrt

/**
 * 系统媒体/视频/会议客户端内录采集器（Android 10+ `AudioPlaybackCapture`）：
 * - 严格遵守一次性 MediaProjection 令牌约定：`stop()` 时销毁 projection，绝不跨切换复用旧令牌；
 * - 仅捕获 `USAGE_MEDIA | USAGE_GAME | USAGE_UNKNOWN`，输出 16kHz 单声道 512-sample 帧。
 */
class PlaybackAudioCapturer(
    private val mediaProjection: MediaProjection,
    private val sampleRate: Int = 16_000,
    private val frameSize: Int = 512,
    private val onProjectionRevoked: () -> Unit = {}
) : AudioCaptureSource {

    override val sourceType: String = "PLAYBACK"

    override val audioSessionId: Int
        get() = audioRecord?.audioSessionId ?: -1

    @Volatile
    override var isCapturing: Boolean = false
        private set

    @Volatile
    override var isPaused: Boolean = false

    @Volatile
    override var highPassEnabled: Boolean = false

    @Volatile
    override var asrInputMuted: Boolean = false

    private var recordThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private val highPassFilter = HighPassFilter80Hz(sampleRate = sampleRate, cutoffHz = 80.0)
    @Volatile
    private var projectionStoppedBySelf = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (!projectionStoppedBySelf) {
                isCapturing = false
                runCatching {
                    audioRecord?.let { ar ->
                        if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            ar.stop()
                        }
                    }
                }
                onProjectionRevoked()
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun start(
        onFrame: (samples: FloatArray, rms: Float, inputMuted: Boolean) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        if (isCapturing) return
        projectionStoppedBySelf = false
        mediaProjection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBufBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(frameSize * 4 * 2)
        val bufferBytes = maxOf(minBufBytes, sampleRate / 2 * 2)

        val ar = try {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
        } catch (t: Throwable) {
            runCatching { mediaProjection.unregisterCallback(projectionCallback) }
            throw t
        }

        check(ar.state == AudioRecord.STATE_INITIALIZED) {
            ar.release()
            runCatching { mediaProjection.unregisterCallback(projectionCallback) }
            "AudioPlaybackCapture AudioRecord 初始化失败 (state=${ar.state})"
        }

        audioRecord = ar
        highPassFilter.reset()
        // 保留调用方在 start() 前设置的 isPaused / asrInputMuted（DK-V2-05）
        isCapturing = true
        try {
            ar.startRecording()
        } catch (t: Throwable) {
            isCapturing = false
            audioRecord = null
            runCatching { ar.release() }
            runCatching { mediaProjection.unregisterCallback(projectionCallback) }
            throw t
        }

        val t = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val shortBuf = ShortArray(frameSize)
            try {
                while (isCapturing) {
                    val read = ar.read(shortBuf, 0, shortBuf.size, AudioRecord.READ_BLOCKING)
                    if (read <= 0) {
                        if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_DEAD_OBJECT) {
                            throw IllegalStateException("AudioPlaybackCapture read 异常 ($read)")
                        }
                        continue
                    }
                    if (isPaused) continue

                    val floats = FloatArray(read)
                    for (i in 0 until read) {
                        floats[i] = shortBuf[i] / 32768f
                    }
                    if (highPassEnabled) {
                        highPassFilter.processInPlace(floats, read)
                    }
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val v = floats[i]
                        sumSq += v * v
                    }
                    val rms = sqrt(sumSq / read).toFloat().coerceIn(0f, 1f)
                    onFrame(floats, rms, asrInputMuted)
                }
            } catch (t: Throwable) {
                if (isCapturing) {
                    onError(t)
                }
            } finally {
                runCatching {
                    if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        ar.stop()
                    }
                }
                runCatching { ar.release() }
            }
        }, "dkapp-playback-capture")
        recordThread = t
        try {
            t.start()
        } catch (err: Throwable) {
            isCapturing = false
            recordThread = null
            audioRecord = null
            runCatching {
                if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) ar.stop()
            }
            runCatching { ar.release() }
            runCatching { mediaProjection.unregisterCallback(projectionCallback) }
            throw err
        }
    }

    override fun stop() {
        projectionStoppedBySelf = true
        isCapturing = false
        val t = recordThread
        recordThread = null
        audioRecord?.let { ar ->
            runCatching {
                if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    ar.stop()
                }
            }
        }
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(500) }
        }
        audioRecord = null
        runCatching { mediaProjection.unregisterCallback(projectionCallback) }
        runCatching { mediaProjection.stop() }
    }
}
