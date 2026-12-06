package com.dkapp.review

import com.dkapp.data.db.UtteranceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RefinementContextBuilderTest {

    private fun makeUtt(seq: Int, cluster: String, text: String) = UtteranceEntity(
        id = "u$seq",
        sessionId = "s1",
        seqIndex = seq,
        startMs = seq * 2000L,
        endMs = (seq + 1) * 2000L,
        speakerClusterId = cluster,
        danishRaw = text,
        danishCorrected = text
    )

    @Test
    fun `buildBackgroundWindow includes prev2 prev1 and next1 while skipping target`() {
        val list = listOf(
            makeUtt(1, "A", "First sentence."),
            makeUtt(2, "B", "Second sentence."),
            makeUtt(3, "A", "Third sentence."),
            makeUtt(4, "B", "Target sentence."),
            makeUtt(5, "A", "Fifth sentence."),
            makeUtt(6, "B", "Sixth sentence.")
        )
        val speakers = mapOf("A" to "Lars", "B" to "Maja")

        val bg = RefinementContextBuilder.buildBackgroundWindow(list, targetIndex = 3, speakerNames = speakers)
        assertFalse(bg.contains("First sentence"))
        assertTrue(bg.contains("[前文·Maja] Second sentence."))
        assertTrue(bg.contains("[前文·Lars] Third sentence."))
        assertFalse(bg.contains("Target sentence"))
        assertTrue(bg.contains("[下文·Lars] Fifth sentence."))
        assertFalse(bg.contains("Sixth sentence"))
    }

    @Test
    fun `buildBackgroundWindow handles boundaries and enforces maxChars`() {
        val list = listOf(
            makeUtt(1, "A", "Alpha ".repeat(30).trim()),
            makeUtt(2, "B", "Beta ".repeat(30).trim())
        )
        val truncated = RefinementContextBuilder.buildBackgroundWindow(
            utterances = list,
            targetIndex = 0,
            speakerNames = emptyMap(),
            maxChars = 60
        )
        assertTrue(truncated.length <= 63)
        assertTrue(truncated.endsWith("..."))
        assertEquals("", RefinementContextBuilder.buildBackgroundWindow(list, targetIndex = 99, speakerNames = emptyMap()))
    }

    @Test
    fun `parseGlossarySnapshot parses valid json and ignores malformed input`() {
        val pairs = RefinementContextBuilder.parseGlossarySnapshot(
            """[{"da":"Øresundsbroen","zh":"厄勒海峡大桥"},{"da":"MitID","zh":""}]"""
        )
        assertEquals(1, pairs.size)
        assertEquals("Øresundsbroen", pairs[0].sourceDanish)
        assertEquals("厄勒海峡大桥", pairs[0].targetChinese)
        assertEquals(0, RefinementContextBuilder.parseGlossarySnapshot("not-json").size)
    }
}
