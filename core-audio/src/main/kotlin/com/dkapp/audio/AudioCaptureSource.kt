package com.dkapp.audio

/**
 * 统一 16kHz 单声道 Float PCM 采集抽象：
 * 屏蔽本地麦克风 (MIC)、通话免提 (CALL_SPEAKER) 与系统内录 (PLAYBACK / MediaProjection) 差异，
 * 向会话引擎统一输出 512-sample (32ms) Float 帧与静音门控状态。
 */
interface AudioCaptureSource {
    val sourceType: String
    val isCapturing: Boolean
    val audioSessionId: Int get() = -1
    val hardwareAudioSource: Int get() = -1
    var isPaused: Boolean
    var highPassEnabled: Boolean
    var asrInputMuted: Boolean

    fun start(
        onFrame: (samples: FloatArray, rms: Float, inputMuted: Boolean) -> Unit,
        onError: (Throwable) -> Unit = {}
    )

    fun stop()
}
