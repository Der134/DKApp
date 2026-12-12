package com.dkapp.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class VoiceprintAudioTrimmerTest {

    private fun sineSegment(durationMs: Long, amp: Float, freqHz: Float = 220f, sampleRate: Int = 16_000): FloatArray {
        val n = (sampleRate * durationMs / 1000L).toInt()
        return FloatArray(n) { i ->
            (amp * sin(2.0 * PI * freqHz * i / sampleRate)).toFloat()
        }
    }

    @Test
    fun `strips head and tail VAD silence while keeping pure active speech`() {
        val sr = 16_000
        val headSilence = FloatArray((sr * 0.70f).toInt()) { i -> if (i % 2 == 0) 0.001f else -0.001f }
        val speech = sineSegment(durationMs = 1_700L, amp = 0.25f)
        val tailSilence = FloatArray((sr * 0.70f).toInt()) { 0.0005f }

        val full = FloatArray(headSilence.size + speech.size + tailSilence.size)
        headSilence.copyInto(full, 0)
        speech.copyInto(full, headSilence.size)
        tailSilence.copyInto(full, headSilence.size + speech.size)

        val trimmed = VoiceprintAudioTrimmer.trimLeadingTrailingSilence(full, sampleRate = sr)

        assertTrue("Expected eligible voiceprint", trimmed.eligibleForVoiceprint)
        assertTrue("Expected netSpeechMs ~ 1700ms, got ${trimmed.netSpeechMs}", trimmed.netSpeechMs in 1_640L..1_820L)
        assertTrue(
            "Expected sliced samples << full (${trimmed.samples.size} vs ${full.size})",
            trimmed.samples.size < (sr * 2.0f).toInt()
        )
    }

    @Test
    fun `rejects short utterance under 1_25s even when padded with VAD silence`() {
        val sr = 16_000
        val headSilence = FloatArray((sr * 0.70f).toInt())
        val shortSpeech = sineSegment(durationMs = 820L, amp = 0.22f)
        val tailSilence = FloatArray((sr * 0.70f).toInt())

        val full = FloatArray(headSilence.size + shortSpeech.size + tailSilence.size)
        headSilence.copyInto(full, 0)
        shortSpeech.copyInto(full, headSilence.size)
        tailSilence.copyInto(full, headSilence.size + shortSpeech.size)

        val trimmed = VoiceprintAudioTrimmer.trimLeadingTrailingSilence(full, sampleRate = sr)

        assertFalse("Short 820ms speech must not trigger voiceprint extraction", trimmed.eligibleForVoiceprint)
        assertTrue("netSpeechMs should stay under 1250ms, got ${trimmed.netSpeechMs}", trimmed.netSpeechMs < 1_250L)
    }

    @Test
    fun `rejects pure low-level room noise or silence`() {
        val sr = 16_000
        val hum = FloatArray(sr * 2) { i -> if (i % 3 == 0) 0.002f else -0.002f }
        val trimmed = VoiceprintAudioTrimmer.trimLeadingTrailingSilence(hum, sampleRate = sr)

        assertFalse(trimmed.eligibleForVoiceprint)
        assertEquals(0L, trimmed.netSpeechMs)
        assertEquals(0, trimmed.samples.size)
    }
}
