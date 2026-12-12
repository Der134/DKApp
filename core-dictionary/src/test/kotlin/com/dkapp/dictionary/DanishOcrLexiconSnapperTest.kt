package com.dkapp.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DanishOcrLexiconSnapperTest {

    private class StubDanishLexicon : DanishLexiconLookup {
        private val vocab = mapOf(
            "hørfrø" to 1200,
            "tørret" to 900,
            "før" to 80,
            "tørt" to 850,
            "får" to 420,
            "sukker" to 500,
            "arter" to 1800,
            "cykler" to 700,
            "forbyde" to 1100,
            "emballage" to 1500,
            "miljø" to 300,
            "tæt" to 350,
            "københavns" to 220,
            "søn" to 240,
            "gulerods" to 4200,
            "rugbrød" to 2100,
            "rugbrødet" to 2400,
            "bedst" to 160,
            "opbevaring" to 1900,
            "uåbnet" to 3100,
            "være" to 250,
            "hvor" to 26036,
            "kommune" to 29780,
            "åre" to 7253,
            "med" to 15,
            "og" to 10
        )

        private fun asciiForms(word: String): List<String> = listOf(
            word.replace("æ", "a").replace("ø", "o").replace("å", "a"),
            word.replace("æ", "ae").replace("ø", "o").replace("å", "aa"),
            word.replace("æ", "ae").replace("ø", "o").replace("å", "a")
        )

        override fun findExactRanks(wordsLower: Set<String>): Map<String, Int> {
            val out = HashMap<String, Int>()
            for (w in wordsLower) {
                vocab[w]?.let { out[w] = it }
                if (w.length >= 4 && w.endsWith('s')) {
                    val stem = w.dropLast(1)
                    if (stem == "forbyde") {
                        out[w] = vocab.getValue("forbyde") + 1500
                    }
                }
            }
            return out
        }

        override fun findDiacriticCandidatesByAscii(asciiKeys: Set<String>): List<Pair<String, Int>> {
            val out = ArrayList<Pair<String, Int>>()
            for ((w, rk) in vocab) {
                if (!w.any { it in "æøå" }) continue
                if (asciiForms(w).any { it in asciiKeys }) {
                    out.add(w to rk)
                }
            }
            return out
        }
    }

    @Test
    fun `snaps Danish diacritics compounds collocations and optical confusions cleanly`() {
        val snapper = DanishOcrLexiconSnapper(StubDanishLexicon())
        val input = """
            horfrø og herfre med terret Gulerodsrugbrodet
            Bedst for (uåbnet): se top
            Opbevaring: Tort
            Gykler og forbudes. Miljo!
        """.trimIndent()

        val result = snapper.snapDocument(input)
        val lines = result.snappedText.lines()
        assertEquals("hørfrø og hørfrø med tørret Gulerodsrugbrødet", lines[0])
        assertEquals("Bedst før (uåbnet): se top", lines[1])
        assertEquals("Opbevaring: Tørt", lines[2])
        assertEquals("Cykler og forbydes. Miljø!", lines[3])
    }

    @Test
    fun `protects compounds emails URLs English warnings and German ingredient lines`() {
        val snapper = DanishOcrLexiconSnapper(StubDanishLexicon())
        val protectedDoc = """
            sukkerarter og burger menu hotdog
            Kontakt naturogmiljo@aarhus.dk eller www.kohberg.dk
            BE CAREFUL! The stags are rutting and can be aggressive.
            Zutaten: Wasser, Roggenkörner 25%, Mindestens haltbar bis
        """.trimIndent()

        val result = snapper.snapDocument(protectedDoc)
        assertEquals(protectedDoc, result.snappedText)
        assertTrue("Expected 0 changes on protected doc, got ${result.changes}", result.changes.isEmpty())
    }

    @Test
    fun `fixes vaere Krummune hwor and protects mixed-line English words via sliding window`() {
        val snapper = DanishOcrLexiconSnapper(StubDanishLexicon())
        val doc = """
            Aarhus Krummune · hwor farlige hjortene kan vaere.
            Pas godt på børnene. BE CAREFUL The stags are rutting and can be aggressive.
        """.trimIndent()

        val result = snapper.snapDocument(doc)
        val lines = result.snappedText.lines()
        assertEquals("Aarhus Kommune · hvor farlige hjortene kan være.", lines[0])
        assertEquals("Pas godt på børnene. BE CAREFUL The stags are rutting and can be aggressive.", lines[1])
    }
}
