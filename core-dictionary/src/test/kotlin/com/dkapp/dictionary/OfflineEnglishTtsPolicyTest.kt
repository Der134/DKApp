package com.dkapp.dictionary

import com.dkapp.dictionary.OfflineEnglishTtsPlayer.Companion.VoiceCandidate
import com.dkapp.dictionary.OfflineEnglishTtsPlayer.Companion.pickStrictOfflineEnglishVoiceId
import com.dkapp.dictionary.OfflineEnglishTtsPlayer.Companion.resolveTimeoutOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineEnglishTtsPolicyTest {

    @Test
    fun `empty voices or network-only voices fail closed returning null`() {
        assertNull(pickStrictOfflineEnglishVoiceId(emptyList(), "GB"))

        val networkOnly = listOf(
            VoiceCandidate("en-gb-net", "en", "GB", isNetworkConnectionRequired = true),
            VoiceCandidate("en-us-net", "en", "US", isNetworkConnectionRequired = true)
        )
        assertNull(pickStrictOfflineEnglishVoiceId(networkOnly, "GB"))
    }

    @Test
    fun `mixed voices strictly select offline English matching preferred country first`() {
        val voices = listOf(
            VoiceCandidate("en-gb-net", "en", "GB", isNetworkConnectionRequired = true),
            VoiceCandidate("en-us-off", "en", "US", isNetworkConnectionRequired = false),
            VoiceCandidate("en-gb-off", "en", "GB", isNetworkConnectionRequired = false),
            VoiceCandidate("da-dk-off", "da", "DK", isNetworkConnectionRequired = false)
        )
        assertEquals("en-gb-off", pickStrictOfflineEnglishVoiceId(voices, "GB"))
        assertEquals("en-us-off", pickStrictOfflineEnglishVoiceId(voices, "US"))
    }

    @Test
    fun `timeout outcome returns Error instead of Played`() {
        val outcome = resolveTimeoutOutcome()
        assertTrue(outcome is EnglishTtsOutcome.Error)
        assertEquals("TTS timeout", (outcome as EnglishTtsOutcome.Error).reason)
    }
}
