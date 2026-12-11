package com.dkapp.session

import android.media.MediaRecorder
import com.dkapp.data.db.AudioSources

enum class VoipCaptureAudioSource(
    val androidAudioSource: Int,
    val shortLabel: String
) {
    VOICE_RECOGNITION(MediaRecorder.AudioSource.VOICE_RECOGNITION, "VOICE_REC"),
    UNPROCESSED(MediaRecorder.AudioSource.UNPROCESSED, "UNPROCESSED")
}

/**
 * 实时采集被 Android 音频策略阻断/静音的诊断状态（100% 基于公开 Android API）：
 * - [VOIP_PLAYBACK_BLOCKED]：对端软件（如 Discord / WhatsApp / 微信）处于 `USAGE_VOICE_COMMUNICATION` /
 *   `MODE_IN_COMMUNICATION` 通话通道，Android `AudioPlaybackCapture` 强制屏蔽第三方应用采集通话音频；
 * - [MIC_SILENCED_BY_CALL]：系统触发并发录音隔离策略，当前应用 `AudioRecord` 被系统静音（`isClientSilenced=true`）；
 * - [PLAYBACK_SILENT_DRM_OR_IDLE]：检测到媒体播放中但连续 3s 仅收到全零帧（可能为加密/禁止内录应用或播放静音）。
 */
enum class CaptureBlockReason {
    NONE,
    VOIP_PLAYBACK_BLOCKED,
    MIC_SILENCED_BY_CALL,
    PLAYBACK_SILENT_DRM_OR_IDLE
}

object CaptureSilenceDiagnostics {

    fun evaluateCaptureBlock(
        activeAudioSource: String,
        isRecordingActive: Boolean,
        isPaused: Boolean,
        isAsrInputMuted: Boolean,
        consecutiveZeroMs: Long,
        inCommunicationMode: Boolean,
        hasActiveVoipPlayback: Boolean,
        isMediaPlaying: Boolean,
        isMicSilencedBySystem: Boolean
    ): CaptureBlockReason {
        if (!isRecordingActive || isPaused || isAsrInputMuted) {
            return CaptureBlockReason.NONE
        }
        return when (activeAudioSource) {
            AudioSources.PLAYBACK -> when {
                (inCommunicationMode || hasActiveVoipPlayback) && consecutiveZeroMs >= 1_500L ->
                    CaptureBlockReason.VOIP_PLAYBACK_BLOCKED
                isMediaPlaying && consecutiveZeroMs >= 3_000L ->
                    CaptureBlockReason.PLAYBACK_SILENT_DRM_OR_IDLE
                else -> CaptureBlockReason.NONE
            }
            else -> {
                if (isMicSilencedBySystem || (inCommunicationMode && consecutiveZeroMs >= 2_500L)) {
                    CaptureBlockReason.MIC_SILENCED_BY_CALL
                } else {
                    CaptureBlockReason.NONE
                }
            }
        }
    }

    fun shouldAutoEngageVoipAccessibility(
        isRecordingActive: Boolean,
        isPaused: Boolean,
        isAccessibilityConnected: Boolean,
        isVoipConcurrentCaptureActive: Boolean,
        inCommunicationMode: Boolean,
        captureBlockReason: CaptureBlockReason
    ): Boolean {
        if (!isRecordingActive || isPaused || !isAccessibilityConnected || isVoipConcurrentCaptureActive) {
            return false
        }
        return inCommunicationMode ||
            captureBlockReason == CaptureBlockReason.MIC_SILENCED_BY_CALL ||
            captureBlockReason == CaptureBlockReason.VOIP_PLAYBACK_BLOCKED
    }

    fun shouldShowVoipAccessibilityGuide(captureBlockReason: CaptureBlockReason): Boolean =
        captureBlockReason == CaptureBlockReason.VOIP_PLAYBACK_BLOCKED ||
            captureBlockReason == CaptureBlockReason.MIC_SILENCED_BY_CALL
}
