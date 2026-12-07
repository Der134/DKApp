package com.dkapp.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlin.math.max

enum class OutputRoute {
    HEADSET,
    EARPIECE,
    SPEAKER
}

/**
 * 防串扰声学路由与变速回放管理器：
 * - 已连蓝牙/有线耳机 -> 直走耳机，前台录音不中断；
 * - 未连耳机 -> 8 秒慢放与「耳听跟读」默认走手机听筒（贴耳低声防串入麦克风）；
 * - 显式切至扬声器外放 / 「放给对方听」 -> 自动静音 ASR 输入门控，播完保留 250ms 残响保护后恢复收音。
 */
class AudioRoutePlaybackManager(context: Context) {

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val activeJob = AtomicReference<Job?>(null)
    private val routingModified = AtomicBoolean(false)

    fun isHeadsetConnected(): Boolean {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { dev ->
            when (dev.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET -> true
                else -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                            dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                    } else {
                        false
                    }
                }
            }
        }
    }

    fun resolveRoute(forceSpeaker: Boolean): OutputRoute {
        return when {
            isHeadsetConnected() && !forceSpeaker -> OutputRoute.HEADSET
            forceSpeaker -> OutputRoute.SPEAKER
            else -> OutputRoute.EARPIECE
        }
    }

    fun stopCurrentPlayback() {
        activeJob.getAndSet(null)?.cancel()
        restoreAudioRouting()
    }

    /** 供外部播放器（如 M4A 原声切片与离线英语 TTS）复用统一的听筒/耳机/外放声学路由。 */
    fun applyExternalOutputRoute(route: OutputRoute) {
        applyOutputRouting(route)
    }

    fun restoreExternalOutputRoute() {
        restoreAudioRouting()
    }

    /**
     * 播放「8 秒慢放救急」或任意 16kHz Float 片段（变速不变调，支持实时门控）。
     */
    suspend fun playSlowReplay(
        samples: FloatArray,
        sampleRate: Int = 16_000,
        speed: Float = 0.78f,
        forceSpeaker: Boolean = false,
        onMuteAsrChanged: (Boolean) -> Unit,
        onFinished: () -> Unit = {}
    ): OutputRoute = playInternal(
        samples = samples,
        sampleRate = sampleRate,
        speed = speed.coerceIn(0.65f, 1.25f),
        route = resolveRoute(forceSpeaker),
        onMuteAsrChanged = onMuteAsrChanged,
        onFinished = onFinished
    )

    /**
     * 播放 Piper 丹麦语 TTS 音频：
     * - [playToOtherPerson] == false -> 有耳机走耳机，无耳机走听筒；
     * - [playToOtherPerson] == true -> 强制外放并静音 ASR 输入门控；
     * - [speed] 支持 1.0f 常规与 0.72f 慢速清晰切换。
     */
    suspend fun playTtsAudio(
        samples: FloatArray,
        sampleRate: Int,
        playToOtherPerson: Boolean,
        speed: Float = 1.0f,
        onMuteAsrChanged: (Boolean) -> Unit,
        onFinished: () -> Unit = {}
    ): OutputRoute {
        val route = if (playToOtherPerson) {
            OutputRoute.SPEAKER
        } else if (isHeadsetConnected()) {
            OutputRoute.HEADSET
        } else {
            OutputRoute.EARPIECE
        }
        return playInternal(
            samples = samples,
            sampleRate = sampleRate,
            speed = speed.coerceIn(0.65f, 1.25f),
            route = route,
            onMuteAsrChanged = onMuteAsrChanged,
            onFinished = onFinished
        )
    }

    private suspend fun playInternal(
        samples: FloatArray,
        sampleRate: Int,
        speed: Float,
        route: OutputRoute,
        onMuteAsrChanged: (Boolean) -> Unit,
        onFinished: () -> Unit
    ): OutputRoute = withContext(Dispatchers.IO) {
        if (samples.isEmpty()) {
            onFinished()
            return@withContext route
        }
        val myJob = coroutineContext[Job]
        activeJob.getAndSet(myJob)?.cancel()

        val shouldMuteAsr = (route == OutputRoute.SPEAKER)
        val pcmBytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            pcmBytes[i * 2] = (s.toInt() and 0xFF).toByte()
            pcmBytes[i * 2 + 1] = ((s.toInt() ushr 8) and 0xFF).toByte()
        }

        val attrs = when (route) {
            OutputRoute.EARPIECE -> AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            OutputRoute.HEADSET,
            OutputRoute.SPEAKER -> AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        }
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(pcmBytes.size.coerceAtLeast(4096))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()

        var didMute = false
        try {
            applyOutputRouting(route)
            if (shouldMuteAsr) {
                onMuteAsrChanged(true)
                didMute = true
            }

            val written = track.write(pcmBytes, 0, pcmBytes.size)
            check(written > 0) { "AudioTrack write 失败 ($written)" }

            if (speed != 1.0f) {
                runCatching {
                    track.playbackParams = PlaybackParams().setSpeed(speed).setPitch(1.0f)
                }
            }

            track.play()

            val expectedDurationMs = ((samples.size * 1000.0 / sampleRate) / speed).toLong()
            val deadlineMs = System.currentTimeMillis() + expectedDurationMs + 1500L
            while (coroutineContext.isActive) {
                val head = runCatching { track.playbackHeadPosition }.getOrDefault(samples.size)
                if (head >= samples.size || System.currentTimeMillis() >= deadlineMs) {
                    break
                }
                delay(35)
            }
            // 最后留一小段尾缓冲让 HAL 播完最后几毫秒音频
            if (coroutineContext.isActive) {
                delay(80)
            }
            route
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.stop()
                }
            }
            runCatching { track.release() }
            restoreAudioRouting()
            if (didMute) {
                // 等待扬声器物理残响消散后再解除 ASR 输入静音，防止尾音被麦克风自录
                delay(max(250L, 0L))
                onMuteAsrChanged(false)
            }
            activeJob.compareAndSet(myJob, null)
            onFinished()
        }
    }

    private fun applyOutputRouting(route: OutputRoute) {
        routingModified.set(true)
        when (route) {
            OutputRoute.EARPIECE -> {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val earpiece = audioManager.availableCommunicationDevices
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                    if (earpiece != null) {
                        audioManager.setCommunicationDevice(earpiece)
                    }
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = false
                }
            }
            OutputRoute.SPEAKER -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching { audioManager.clearCommunicationDevice() }
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = true
                }
                audioManager.mode = AudioManager.MODE_NORMAL
            }
            OutputRoute.HEADSET -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching { audioManager.clearCommunicationDevice() }
                }
                audioManager.mode = AudioManager.MODE_NORMAL
            }
        }
    }

    private fun restoreAudioRouting() {
        if (!routingModified.compareAndSet(true, false)) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        }
    }
}
