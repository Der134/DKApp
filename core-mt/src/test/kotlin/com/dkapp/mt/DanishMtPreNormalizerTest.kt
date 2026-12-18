package com.dkapp.mt

import com.dkapp.nlp.DanishMtPreNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DanishMtPreNormalizerTest {

    @Test
    fun `matches shared P19 DanishMtPreNormalizer golden parity cases`() {
        verifyFixture("p19_danish_mt_prenorm_cases.json", minCases = 20)
    }

    @Test
    fun `matches v13 boundary DanishMtPreNormalizer parity cases`() {
        verifyFixture("p19_danish_mt_prenorm_cases_v13.json", minCases = 15)
    }

    private fun verifyFixture(resourceName: String, minCases: Int) {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream(resourceName)) {
            "Missing shared fixture $resourceName"
        }
        val jsonText = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val cases = parseJsonCases(jsonText)
        assertTrue("Expected >= $minCases parity cases in $resourceName", cases.size >= minCases)
        for (c in cases) {
            val actual = DanishMtPreNormalizer.normalizeForMt(c.raw, c.targetLang)
            assertEquals("PreNormalizer parity failed for '$resourceName:${c.name}'", c.expected, actual)
        }
    }

    private data class ParityCase(
        val name: String,
        val targetLang: String,
        val raw: String,
        val expected: String
    )

    private fun parseJsonCases(jsonText: String): List<ParityCase> {
        val out = ArrayList<ParityCase>()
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
                out.add(
                    ParityCase(
                        name = fields.getValue("name"),
                        targetLang = fields.getValue("target_lang"),
                        raw = fields.getValue("raw"),
                        expected = fields.getValue("expected")
                    )
                )
            } else {
                i++
            }
        }
        return out
    }
}
