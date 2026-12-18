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
class AudioRoutePlaybackManager(
    context: Context,
    val speakerEchoGuardMs: Long = 250L
) {

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val activeJob = AtomicReference<Job?>(null)
    private val routingModified = AtomicBoolean(false)
    private val muteGuard = AtomicReference<PlaybackMuteGuard?>(null)

    fun hasEarpiece(): Boolean {
        val outputs = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
        if (outputs != null && outputs.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val comm = runCatching { audioManager.availableCommunicationDevices }.getOrNull()
            if (comm != null && comm.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }) {
                return true
            }
        }
        return false
    }

    fun isHeadsetConnected(): Boolean {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { dev -> isFullDuplexHeadsetDeviceType(dev.type, Build.VERSION.SDK_INT) }
    }

    fun resolveRoute(
        forceSpeaker: Boolean = false,
        isRecordingActive: Boolean = true
    ): OutputRoute = resolveOutputRoute(
        headsetConnected = isHeadsetConnected(),
        hasEarpiece = hasEarpiece(),
        isRecordingActive = isRecordingActive,
        forceSpeaker = forceSpeaker
    )

    fun stopCurrentPlayback() {
        activeJob.getAndSet(null)?.cancel()
        muteGuard.getAndSet(null)?.forceReleaseAll()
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
        isRecordingActive: Boolean = true,
        onMuteAsrChanged: (Boolean) -> Unit,
        onFinished: () -> Unit = {}
    ): OutputRoute = playInternal(
        samples = samples,
        sampleRate = sampleRate,
        speed = speed.coerceIn(0.65f, 1.25f),
        route = resolveRoute(forceSpeaker = forceSpeaker, isRecordingActive = isRecordingActive),
        isRecordingActive = isRecordingActive,
        onMuteAsrChanged = onMuteAsrChanged,
        onFinished = onFinished
    )

    /**
     * 播放 Piper 丹麦语 TTS 音频：
     * - 统一委托 [resolveRoute]：有耳机走耳机；无耳机且录音中且有听筒走听筒；其余走外放并在录音期自动静音 ASR；
     * - [speed] 支持 1.0f 常规与 0.72f 慢速清晰切换。
     */
    suspend fun playTtsAudio(
        samples: FloatArray,
        sampleRate: Int,
        playToOtherPerson: Boolean,
        speed: Float = 1.0f,
        isRecordingActive: Boolean = true,
        onMuteAsrChanged: (Boolean) -> Unit,
        onFinished: () -> Unit = {}
    ): OutputRoute {
        val route = resolveRoute(forceSpeaker = playToOtherPerson, isRecordingActive = isRecordingActive)
        return playInternal(
            samples = samples,
            sampleRate = sampleRate,
            speed = speed.coerceIn(0.65f, 1.25f),
            route = route,
            isRecordingActive = isRecordingActive,
            onMuteAsrChanged = onMuteAsrChanged,
            onFinished = onFinished
        )
    }

    private suspend fun playInternal(
        samples: FloatArray,
        sampleRate: Int,
        speed: Float,
        route: OutputRoute,
        isRecordingActive: Boolean,
        onMuteAsrChanged: (Boolean) -> Unit,
        onFinished: () -> Unit
    ): OutputRoute = withContext(Dispatchers.IO) {
        if (samples.isEmpty()) {
            onFinished()
            return@withContext route
        }
        val myJob = coroutineContext[Job]
        activeJob.getAndSet(myJob)?.cancel()

        val shouldMuteAsr = (route == OutputRoute.SPEAKER && isRecordingActive)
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

        var localGuard: PlaybackMuteGuard? = null
        var muteToken = 0L
        try {
            applyOutputRouting(route)
            if (shouldMuteAsr) {
                val guard = PlaybackMuteGuard(onMuteAsrChanged)
                localGuard = guard
                muteGuard.set(guard)
                muteToken = guard.acquireMute()
            } else {
                muteGuard.getAndSet(null)?.forceReleaseAll()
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
            if (localGuard != null && coroutineContext.isActive && activeJob.get() === myJob) {
                // 正常结束路径保留扬声器残响保护，使用 NonCancellable 确保不会跳过解除静音
                withContext(kotlinx.coroutines.NonCancellable) {
                    delay(speakerEchoGuardMs.coerceAtLeast(250L))
                }
                if (activeJob.get() === myJob) {
                    localGuard.releaseMute(muteToken)
                    muteGuard.compareAndSet(localGuard, null)
                }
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
            val isStillActive = activeJob.get() === myJob
            if (isStillActive) {
                restoreAudioRouting()
            }
            if (localGuard != null) {
                // 取消或异常路径：严禁在 finally 内挂起 delay（DK-V2-01），仅当仍是当前任务时同步解除静音
                if (isStillActive) {
                    localGuard.releaseMute(muteToken)
                    muteGuard.compareAndSet(localGuard, null)
                } else {
                    muteGuard.compareAndSet(localGuard, null)
                }
            }
            activeJob.compareAndSet(myJob, null)
            runCatching { onFinished() }
        }
    }

    private fun applyOutputRouting(route: OutputRoute) {
        routingModified.set(true)
        when (route) {
            OutputRoute.EARPIECE -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val earpiece = audioManager.availableCommunicationDevices
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                    if (earpiece != null) {
                        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                        audioManager.setCommunicationDevice(earpiece)
                    } else {
                        runCatching { audioManager.clearCommunicationDevice() }
                        audioManager.mode = AudioManager.MODE_NORMAL
                    }
                } else if (hasEarpiece()) {
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = false
                } else {
                    audioManager.mode = AudioManager.MODE_NORMAL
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

    companion object {
        private const val TYPE_BLE_HEADSET_INT = 26
        // Android 官方 AudioDeviceInfo 中 29 为 TYPE_HDMI_EARC（API 31，外放），33 才是 Android 17 (API 37) TYPE_BLE_HEARING_AID
        private const val TYPE_BLE_HEARING_AID_INT = 33

        /**
         * 严格区分「全双工可同时收音的耳机/助听器」与「外放音箱/HDMI/线路输出」。
         * 严禁将 `TYPE_BLE_SPEAKER` 判为耳机，避免蓝牙音箱外放时跳过 ASR 静音门控导致回录。
         */
        fun isFullDuplexHeadsetDeviceType(type: Int, sdkInt: Int): Boolean {
            return when (type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_HEARING_AID -> true
                TYPE_BLE_HEADSET_INT -> sdkInt >= Build.VERSION_CODES.S
                TYPE_BLE_HEARING_AID_INT -> sdkInt >= 37
                else -> false
            }
        }

        /**
         * 统一声学输出路由决策：
         * 1. 已连接全双工耳机且未强制外放 -> HEADSET（全双工不断流）；
         * 2. 正在录音、未强制外放且设备具备物理听筒 -> EARPIECE（贴耳防回录）；
         * 3. 其余（非录音态 / 无听筒平板 / 强制外放） -> SPEAKER（录音态触发 ASR 静音门控 + 残响保护）。
         */
        fun resolveOutputRoute(
            headsetConnected: Boolean,
            hasEarpiece: Boolean,
            isRecordingActive: Boolean,
            forceSpeaker: Boolean
        ): OutputRoute = when {
            headsetConnected && !forceSpeaker -> OutputRoute.HEADSET
            isRecordingActive && !forceSpeaker && hasEarpiece -> OutputRoute.EARPIECE
            else -> OutputRoute.SPEAKER
        }
    }
}
