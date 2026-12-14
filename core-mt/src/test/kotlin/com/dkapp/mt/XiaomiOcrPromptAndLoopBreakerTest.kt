package com.dkapp.mt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    @Test
    fun `detectLongPeriodLoopTrim triggers on 30-token alpha block repeated 3 times`() {
        val prefix = intArrayOf(1, 2, 3, 4)
        val prefixAlpha = BooleanArray(prefix.size) { true }
        val block = IntArray(30) { idx -> 200 + idx }
        val blockAlpha = BooleanArray(30) { idx -> idx < 3 }
        val tokens = prefix + block + block + block
        val alpha = prefixAlpha + blockAlpha + blockAlpha + blockAlpha

        val trim = XiaomiOcrEngine.detectLongPeriodLoopTrim(tokens, alpha)
        assertEquals(60, trim)
        assertEquals(prefix.size + block.size, XiaomiOcrEngine.computeLoopEscapeCut(tokens.size, trim))
    }

    @Test
    fun `detectLongPeriodLoopTrim ignores non-alpha numeric-or-pipe blocks`() {
        val block = IntArray(30) { idx -> 300 + idx }
        val alpha = BooleanArray(30) { false }
        val tokens = block + block + block
        val flags = alpha + alpha + alpha
        assertEquals(0, XiaomiOcrEngine.detectLongPeriodLoopTrim(tokens, flags))
    }

    @Test
    fun `detectLongPeriodLoopTrim preserves legitimate table rows with changing numbers`() {
        val row1 = IntArray(28) { idx -> 400 + idx }
        val row2 = row1.copyOf().also { it[20] = 999 }
        val row3 = row1.copyOf().also { it[20] = 1000 }
        val rowAlpha = BooleanArray(28) { idx -> idx < 5 }
        val tokens = row1 + row2 + row3
        val flags = rowAlpha + rowAlpha + rowAlpha
        assertEquals(0, XiaomiOcrEngine.detectLongPeriodLoopTrim(tokens, flags))
    }

    @Test
    fun `detectLongPeriodLoopTrim requires at least 3 repeats and width at least 25`() {
        val block30 = IntArray(30) { idx -> 500 + idx }
        val alpha30 = BooleanArray(30) { true }
        assertEquals(0, XiaomiOcrEngine.detectLongPeriodLoopTrim(block30 + block30, alpha30 + alpha30))

        val block24 = IntArray(24) { idx -> 600 + idx }
        val alpha24 = BooleanArray(24) { true }
        assertEquals(0, XiaomiOcrEngine.detectLongPeriodLoopTrim(block24 + block24 + block24, alpha24 + alpha24 + alpha24))
    }

    @Test
    fun `cleanVlmOcrText matches shared P19 OTSL fixture cases`() {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream("p19_otsl_cleaning_cases.json")) {
            "Missing shared fixture p19_otsl_cleaning_cases.json"
        }
        val jsonText = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val cases = parseSimpleJsonCases(jsonText)
        assertTrue(cases.size >= 8)
        for ((name, raw, expected) in cases) {
            assertEquals("OTSL case failed: $name", expected, XiaomiOcrEngine.cleanVlmOcrText(raw))
        }
    }

    private fun parseSimpleJsonCases(jsonText: String): List<Triple<String, String, String>> {
        val out = ArrayList<Triple<String, String, String>>()
        var i = 0
        fun skipWs() {
            while (i < jsonText.length && jsonText[i].isWhitespace()) i++
        }
        fun readStr(): String {
            i++ // skip '"'
            val sb = StringBuilder()
            while (i < jsonText.length) {
                val c = jsonText[i++]
                if (c == '"') return sb.toString()
                if (c == '\\' && i < jsonText.length) {
                    when (val e = jsonText[i++]) {
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'u' -> {
                            val hex = jsonText.substring(i, i + 4)
                            sb.append(hex.toInt(16).toChar())
                            i += 4
                        }
                        else -> sb.append(e)
                    }
                } else {
                    sb.append(c)
                }
            }
            error("Unterminated JSON string")
        }
        while (i < jsonText.length) {
            skipWs()
            if (i >= jsonText.length) break
            if (jsonText[i] == '{') {
                i++
                val fields = HashMap<String, String>()
                while (i < jsonText.length) {
                    skipWs()
                    if (jsonText[i] == '}') { i++; break }
                    if (jsonText[i] == ',') { i++; continue }
                    val key = readStr()
                    skipWs()
                    i++ // ':'
                    skipWs()
                    fields[key] = readStr()
                }
                out.add(Triple(fields.getValue("name"), fields.getValue("raw"), fields.getValue("expected")))
            } else {
                i++
            }
        }
        return out
    }
}
