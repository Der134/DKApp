package com.dkapp.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import kotlin.math.sqrt

/**
 * 低延迟高优先级麦克风采集器：
 * - 运行在 URGENT_AUDIO 线程，仅做 32ms PCM 读取、可选 80Hz 防风高通与电平计算；
 * - 支持常规麦克风 (MIC) 与免提通话模式 (CALL_SPEAKER，辅助路由免提扬声器并于停止时恢复)；
 * - 通过 [asrInputMuted] 门控在扬声器外放慢放/TTS 期间阻止回声进入识别管线。
 */
class MicAudioCapturer(
    private val sampleRate: Int = 16_000,
    private val frameSize: Int = 512,
    context: Context? = null,
    private val speakerphoneMode: Boolean = false,
    private val audioSource: Int = MediaRecorder.AudioSource.VOICE_RECOGNITION,
    private val attributionContext: Context? = null,
    private val touchAudioRouting: Boolean = speakerphoneMode
) : AudioCaptureSource {

    private val appContext = context?.applicationContext

    override val sourceType: String
        get() = if (speakerphoneMode) "CALL_SPEAKER" else "MIC"

    override val audioSessionId: Int
        get() = audioRecord?.audioSessionId ?: -1

    override val hardwareAudioSource: Int
        get() = audioSource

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

    private var savedAudioMode: Int? = null
    @Suppress("DEPRECATION")
    private var savedSpeakerphoneOn: Boolean? = null

    @SuppressLint("MissingPermission")
    override fun start(
        onFrame: (samples: FloatArray, rms: Float, inputMuted: Boolean) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        if (isCapturing) return
        if (touchAudioRouting) {
            enableSpeakerphoneRouting()
        }

        val minBufBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(frameSize * 4 * 2)

        val bufferBytes = maxOf(minBufBytes, sampleRate / 2 * 2) // 至少 500ms 硬件缓冲防抖
        val builder = AudioRecord.Builder()
            .setAudioSource(audioSource)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufferBytes)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && attributionContext != null) {
            builder.setContext(attributionContext)
        }
        val ar = builder.build()
        check(ar.state == AudioRecord.STATE_INITIALIZED) {
            ar.release()
            if (touchAudioRouting) {
                restoreAudioRouting()
            }
            "AudioRecord 初始化失败 (state=${ar.state})"
        }

        audioRecord = ar
        highPassFilter.reset()
        isCapturing = true
        isPaused = false
        asrInputMuted = false

        ar.startRecording()

        val t = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val shortBuf = ShortArray(frameSize)
            try {
                while (isCapturing) {
                    val read = ar.read(shortBuf, 0, shortBuf.size, AudioRecord.READ_BLOCKING)
                    if (read <= 0) {
                        if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_DEAD_OBJECT) {
                            throw IllegalStateException("AudioRecord read 异常 ($read)")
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
                if (touchAudioRouting) {
                    restoreAudioRouting()
                }
            }
        }, if (speakerphoneMode) "dkapp-speaker-call-capture" else "dkapp-audio-capture")
        recordThread = t
        t.start()
    }

    override fun stop() {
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
        if (touchAudioRouting) {
            restoreAudioRouting()
        }
    }

    private fun enableSpeakerphoneRouting() {
        val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            savedAudioMode = am.mode
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = am.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) {
                    am.setCommunicationDevice(speaker)
                    return
                }
            }
            @Suppress("DEPRECATION")
            savedSpeakerphoneOn = am.isSpeakerphoneOn
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = true
        }
    }

    private fun restoreAudioRouting() {
        val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                savedSpeakerphoneOn?.let { prev ->
                    @Suppress("DEPRECATION")
                    am.isSpeakerphoneOn = prev
                }
            }
            savedAudioMode?.let { am.mode = it }
        }
        savedSpeakerphoneOn = null
        savedAudioMode = null
    }
}
