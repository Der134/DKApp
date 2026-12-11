package com.dkapp.session

import android.media.MediaRecorder
import com.dkapp.data.db.AudioSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureSilenceDiagnosticsTest {

    @Test
    fun `playback mode detects VoIP call blocking after 1500ms of zero frames`() {
        val early = CaptureSilenceDiagnostics.evaluateCaptureBlock(
            activeAudioSource = AudioSources.PLAYBACK,
            isRecordingActive = true,
            isPaused = false,
            isAsrInputMuted = false,
            consecutiveZeroMs = 960L,
            inCommunicationMode = true,
            hasActiveVoipPlayback = true,
            isMediaPlaying = false,
            isMicSilencedBySystem = false
        )
        assertEquals(CaptureBlockReason.NONE, early)

        val blocked = CaptureSilenceDiagnostics.evaluateCaptureBlock(
            activeAudioSource = AudioSources.PLAYBACK,
            isRecordingActive = true,
            isPaused = false,
            isAsrInputMuted = false,
            consecutiveZeroMs = 1_600L,
            inCommunicationMode = true,
            hasActiveVoipPlayback = true,
            isMediaPlaying = false,
            isMicSilencedBySystem = false
        )
        assertEquals(CaptureBlockReason.VOIP_PLAYBACK_BLOCKED, blocked)
    }

    @Test
    fun `playback mode detects protected media after 3s but ignores idle quiet state`() {
        val idle = CaptureSilenceDiagnostics.evaluateCaptureBlock(
            activeAudioSource = AudioSources.PLAYBACK,
            isRecordingActive = true,
            isPaused = false,
            isAsrInputMuted = false,
            consecutiveZeroMs = 5_000L,
            inCommunicationMode = false,
            hasActiveVoipPlayback = false,
            isMediaPlaying = false,
            isMicSilencedBySystem = false
        )
        assertEquals(CaptureBlockReason.NONE, idle)

        val protectedApp = CaptureSilenceDiagnostics.evaluateCaptureBlock(
            activeAudioSource = AudioSources.PLAYBACK,
            isRecordingActive = true,
            isPaused = false,
            isAsrInputMuted = false,
            consecutiveZeroMs = 3_100L,
            inCommunicationMode = false,
            hasActiveVoipPlayback = false,
            isMediaPlaying = true,
            isMicSilencedBySystem = false
        )
        assertEquals(CaptureBlockReason.PLAYBACK_SILENT_DRM_OR_IDLE, protectedApp)
    }

    @Test
    fun `mic and speakerphone modes report OS mic silencing immediately and clear on pause or audio`() {
        val silenced = CaptureSilenceDiagnostics.evaluateCaptureBlock(
            activeAudioSource = AudioSources.MIC,
            isRecordingActive = true,
            isPaused = false,
            isAsrInputMuted = false,
            consecutiveZeroMs = 0L,
            inCommunicationMode = true,
            hasActiveVoipPlayback = false,
            isMediaPlaying = false,
            isMicSilencedBySystem = true
        )
        assertEquals(CaptureBlockReason.MIC_SILENCED_BY_CALL, silenced)

        val commSilence = CaptureSilenceDiagnostics.evaluateCaptureBlock(
            activeAudioSource = AudioSources.CALL_SPEAKER,
            isRecordingActive = true,
            isPaused = false,
            isAsrInputMuted = false,
            consecutiveZeroMs = 2_600L,
            inCommunicationMode = true,
            hasActiveVoipPlayback = false,
            isMediaPlaying = false,
            isMicSilencedBySystem = false
        )
        assertEquals(CaptureBlockReason.MIC_SILENCED_BY_CALL, commSilence)

        val clearedPaused = CaptureSilenceDiagnostics.evaluateCaptureBlock(
            activeAudioSource = AudioSources.MIC,
            isRecordingActive = true,
            isPaused = true,
            isAsrInputMuted = false,
            consecutiveZeroMs = 3_000L,
            inCommunicationMode = true,
            hasActiveVoipPlayback = true,
            isMediaPlaying = true,
            isMicSilencedBySystem = true
        )
        assertEquals(CaptureBlockReason.NONE, clearedPaused)

        val clearedMuted = CaptureSilenceDiagnostics.evaluateCaptureBlock(
            activeAudioSource = AudioSources.PLAYBACK,
            isRecordingActive = true,
            isPaused = false,
            isAsrInputMuted = true,
            consecutiveZeroMs = 3_000L,
            inCommunicationMode = true,
            hasActiveVoipPlayback = true,
            isMediaPlaying = true,
            isMicSilencedBySystem = false
        )
        assertEquals(CaptureBlockReason.NONE, clearedMuted)
    }

    @Test
    fun `auto engage accessibility concurrent capture triggers only when connected active and blocked or in call`() {
        assertTrue(
            CaptureSilenceDiagnostics.shouldAutoEngageVoipAccessibility(
                isRecordingActive = true,
                isPaused = false,
                isAccessibilityConnected = true,
                isVoipConcurrentCaptureActive = false,
                inCommunicationMode = true,
                captureBlockReason = CaptureBlockReason.NONE
            )
        )
        assertTrue(
            CaptureSilenceDiagnostics.shouldAutoEngageVoipAccessibility(
                isRecordingActive = true,
                isPaused = false,
                isAccessibilityConnected = true,
                isVoipConcurrentCaptureActive = false,
                inCommunicationMode = false,
                captureBlockReason = CaptureBlockReason.VOIP_PLAYBACK_BLOCKED
            )
        )
        assertTrue(
            CaptureSilenceDiagnostics.shouldAutoEngageVoipAccessibility(
                isRecordingActive = true,
                isPaused = false,
                isAccessibilityConnected = true,
                isVoipConcurrentCaptureActive = false,
                inCommunicationMode = false,
                captureBlockReason = CaptureBlockReason.MIC_SILENCED_BY_CALL
            )
        )
        // Must not re-engage if already active, paused, disconnected, or idle
        assertFalse(
            CaptureSilenceDiagnostics.shouldAutoEngageVoipAccessibility(
                isRecordingActive = true,
                isPaused = false,
                isAccessibilityConnected = true,
                isVoipConcurrentCaptureActive = true,
                inCommunicationMode = true,
                captureBlockReason = CaptureBlockReason.MIC_SILENCED_BY_CALL
            )
        )
        assertFalse(
            CaptureSilenceDiagnostics.shouldAutoEngageVoipAccessibility(
                isRecordingActive = true,
                isPaused = false,
                isAccessibilityConnected = false,
                isVoipConcurrentCaptureActive = false,
                inCommunicationMode = true,
                captureBlockReason = CaptureBlockReason.MIC_SILENCED_BY_CALL
            )
        )
        assertFalse(
            CaptureSilenceDiagnostics.shouldAutoEngageVoipAccessibility(
                isRecordingActive = true,
                isPaused = true,
                isAccessibilityConnected = true,
                isVoipConcurrentCaptureActive = false,
                inCommunicationMode = true,
                captureBlockReason = CaptureBlockReason.NONE
            )
        )
        assertFalse(
            CaptureSilenceDiagnostics.shouldAutoEngageVoipAccessibility(
                isRecordingActive = false,
                isPaused = false,
                isAccessibilityConnected = true,
                isVoipConcurrentCaptureActive = false,
                inCommunicationMode = true,
                captureBlockReason = CaptureBlockReason.NONE
            )
        )
    }

    @Test
    fun `accessibility guide shows only for VoIP or mic silence and enum constants map cleanly`() {
        assertTrue(CaptureSilenceDiagnostics.shouldShowVoipAccessibilityGuide(CaptureBlockReason.VOIP_PLAYBACK_BLOCKED))
        assertTrue(CaptureSilenceDiagnostics.shouldShowVoipAccessibilityGuide(CaptureBlockReason.MIC_SILENCED_BY_CALL))
        assertFalse(CaptureSilenceDiagnostics.shouldShowVoipAccessibilityGuide(CaptureBlockReason.NONE))
        assertFalse(CaptureSilenceDiagnostics.shouldShowVoipAccessibilityGuide(CaptureBlockReason.PLAYBACK_SILENT_DRM_OR_IDLE))

        assertEquals(MediaRecorder.AudioSource.VOICE_RECOGNITION, VoipCaptureAudioSource.VOICE_RECOGNITION.androidAudioSource)
        assertEquals(MediaRecorder.AudioSource.UNPROCESSED, VoipCaptureAudioSource.UNPROCESSED.androidAudioSource)
        assertEquals(6, VoipCaptureAudioSource.VOICE_RECOGNITION.androidAudioSource)
        assertEquals(9, VoipCaptureAudioSource.UNPROCESSED.androidAudioSource)
    }
}
