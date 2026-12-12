package com.dkapp.mt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class XiaomiOcrPromptAndLoopBreakerTest {

    @Test
    fun `cleanVlmOcrText strips think blocks and joins Danish hyphenation`() {
        val raw = "<think>\nreasoning step\n</think>\n\nFriskbagt gule-\nrødder & økolo-\ngisk rugbrød.\n"
        val cleaned = XiaomiOcrEngine.cleanVlmOcrText(raw)
        assertEquals("Friskbagt gulerødder & økologisk rugbrød.", cleaned)
    }

    @Test
    fun `trimRepetitiveNgramTail keeps valid nutrition and price lists untouched`() {
        // Legitimate tokens simulating multiple "75,00 kr." and "0,46 g" lines separated by different tokens
        val valid = intArrayOf(
            10, 11, 12, 13, 14,
            20, 11, 12, 13, 14,
            30, 11, 12, 13, 14,
            40, 11, 12, 13, 14,
            50, 11, 12, 13, 14,
            60, 11, 12, 13, 14
        )
        assertEquals(valid.size, XiaomiOcrEngine.trimRepetitiveNgramTail(valid))
    }

    @Test
    fun `trimRepetitiveNgramTail breaks single-token loop at 16 repeats`() {
        val prefix = intArrayOf(1, 2, 3)
        val stuck = IntArray(16) { 99 }
        val combined = prefix + stuck
        val newLen = XiaomiOcrEngine.trimRepetitiveNgramTail(combined)
        assertEquals(4, newLen)
        assertArrayEquals(intArrayOf(1, 2, 3, 99), combined.copyOf(newLen))
    }

    @Test
    fun `trimRepetitiveNgramTail breaks 4-gram infinite loop after 6 consecutive repeats`() {
        val prefix = intArrayOf(7, 8, 9)
        val pattern = intArrayOf(101, 29, 117, 49)
        val loop = IntArray(pattern.size * 6) { idx -> pattern[idx % pattern.size] }
        val combined = prefix + loop
        val newLen = XiaomiOcrEngine.trimRepetitiveNgramTail(combined)
        // Keeps prefix + 1 copy of pattern, trims 5 * 4 = 20 trailing tokens
        assertEquals(prefix.size + pattern.size, newLen)
        assertArrayEquals(prefix + pattern, combined.copyOf(newLen))
    }
}
