package com.dkapp.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DkTappableWordTextTest {

    @Test
    fun `extractWordTapEvent isolates Danish word with special letters and preserves line tokens`() {
        val text = "Vi tager Øresundsbroen mod Århus, ikke?"
        // offset 12 sits inside "Øresundsbroen"
        val ev = extractWordTapEvent(text, 12)
        assertNotNull(ev)
        assertEquals("Øresundsbroen", ev!!.tappedWord)
        assertFalse(ev.isCjk)
        assertEquals(listOf("Vi", "tager", "Øresundsbroen", "mod", "Århus", "ikke"), ev.lineTokens)
        assertEquals(2, ev.tokenIndex)
    }

    @Test
    fun `extractWordTapEvent handles trailing punctuation and apostrophes gracefully`() {
        val text = "Hvad koster smørrebrød?"
        val onPunct = extractWordTapEvent(text, text.length - 1)
        assertNotNull(onPunct)
        assertEquals("smørrebrød", onPunct!!.tappedWord)
        assertNull(extractWordTapEvent("   ...   ", 4))
    }

    @Test
    fun `extractWordTapEvent extracts CJK span candidates around tap offset`() {
        val text = "我们去吃开放式三明治。"
        // offset 7 is '三' inside "开放式三明治"
        val ev = extractWordTapEvent(text, 7)
        assertNotNull(ev)
        assertTrue(ev!!.isCjk)
        assertTrue(ev.tappedWord.length in 1..2)
        assertTrue(ev.lineTokens.any { it.contains("三明") || it.contains("明治") || it == "三" })
    }

    @Test
    fun `extractWordTapEvent handles multiline text isolating tapped line tokens only`() {
        val multiline = "Første linje tog\nAnden linje metroen i København"
        val metroOffset = multiline.indexOf("metroen") + 2
        val ev = extractWordTapEvent(multiline, metroOffset)
        assertNotNull(ev)
        assertEquals("metroen", ev!!.tappedWord)
        assertEquals(listOf("Anden", "linje", "metroen", "i", "København"), ev.lineTokens)
        assertEquals(2, ev.tokenIndex)
    }

    @Test
    fun `extractWordTapEvent handles single-char CJK run cleanly`() {
        val text = "在桥上见面"
        val bridgeIdx = text.indexOf('桥')
        val ev = extractWordTapEvent(text, bridgeIdx)
        assertNotNull(ev)
        assertTrue(ev!!.isCjk)
        assertTrue(ev.tappedWord.contains("桥"))
        assertTrue("桥上" in ev.lineTokens || "桥" in ev.lineTokens)
    }
}
