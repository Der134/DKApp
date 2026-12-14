package com.dkapp.dictionary

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

    @Test
    fun `snapper v2 matches shared golden fixture with and without aux sidecar`() {
        val stream = javaClass.classLoader!!.getResourceAsStream("p17_snapper_v2_golden.json")
        assertNotNull("Missing p17_snapper_v2_golden.json test resource", stream)
        val root = JSONObject(stream!!.bufferedReader(Charsets.UTF_8).use { it.readText() })

        val vocabJson = root.getJSONObject("vocab")
        val vocab = HashMap<String, Int>()
        for (k in vocabJson.keys()) {
            vocab[k] = vocabJson.getInt(k)
        }
        val zipfJson = root.getJSONObject("form_zipf")
        val zipfMap = HashMap<String, Double>()
        for (k in zipfJson.keys()) {
            zipfMap[k] = zipfJson.getDouble(k)
        }
        val guardArr = root.getJSONArray("en_guard")
        val enGuard = HashSet<String>()
        for (i in 0 until guardArr.length()) {
            enGuard += guardArr.getString(i)
        }

        fun makeLookup(useAux: Boolean): DanishLexiconLookup = object : DanishLexiconLookup {
            private fun asciiForms(word: String): List<String> = listOf(
                word.replace("æ", "a").replace("ø", "o").replace("å", "a"),
                word.replace("æ", "ae").replace("ø", "o").replace("å", "aa"),
                word.replace("æ", "ae").replace("ø", "o").replace("å", "a")
            )

            override fun findExactRanks(wordsLower: Set<String>): Map<String, Int> =
                wordsLower.mapNotNull { w -> vocab[w]?.let { w to it } }.toMap()

            override fun findDiacriticCandidatesByAscii(asciiKeys: Set<String>): List<Pair<String, Int>> =
                vocab.entries.mapNotNull { (w, rk) ->
                    if (w.any { it in "æøå" } && asciiForms(w).any { it in asciiKeys }) w to rk else null
                }

            override fun findFormZipf(wordsLower: Set<String>): Map<String, Double>? {
                if (!useAux) return null
                return wordsLower.mapNotNull { w -> zipfMap[w]?.let { w to it } }.toMap()
            }

            override fun findEnGuardWords(wordsLower: Set<String>): Set<String>? {
                if (!useAux) return null
                return wordsLower.filter { it in enGuard }.toSet()
            }
        }

        val snapperWithAux = DanishOcrLexiconSnapper(makeLookup(useAux = true))
        val snapperNoAux = DanishOcrLexiconSnapper(makeLookup(useAux = false))

        val cases = root.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val obj = cases.getJSONObject(i)
            val name = obj.getString("name")
            val input = obj.getString("input")
            val useAux = obj.getBoolean("aux")
            val expectedText = obj.getString("expected_text")
            val expectedChangesArr = obj.getJSONArray("expected_changes")
            val expectedChanges = (0 until expectedChangesArr.length()).map { expectedChangesArr.getString(it) }

            val res = (if (useAux) snapperWithAux else snapperNoAux).snapDocument(input)
            assertEquals("Golden text mismatch for $name", expectedText, res.snappedText)
            assertEquals("Golden changes mismatch for $name", expectedChanges, res.changes)
        }
    }

    @Test
    fun `proper noun whitelist protects brands while allowing high-freq ALL-CAPS æøå restoration`() {
        val vocab = mapOf(
            "tørt" to 400,
            "brød" to 250,
            "før" to 120,
            "vindskød" to 45_000,
            "århus" to 500
        )
        val zipfMap = mapOf(
            "tørt" to 4.5,
            "brød" to 5.1,
            "før" to 5.8,
            "vindskød" to 1.8
        )
        val pnHits = setOf("vindskud", "rema", "tort", "brod")
        val lookup = object : DanishLexiconLookup {
            private fun asciiForms(word: String): List<String> = listOf(
                word.replace("æ", "a").replace("ø", "o").replace("å", "a"),
                word.replace("æ", "ae").replace("ø", "o").replace("å", "aa")
            )

            override fun findExactRanks(wordsLower: Set<String>): Map<String, Int> =
                wordsLower.mapNotNull { w -> vocab[w]?.let { w to it } }.toMap()

            override fun findDiacriticCandidatesByAscii(asciiKeys: Set<String>): List<Pair<String, Int>> =
                vocab.entries.mapNotNull { (w, rk) ->
                    if (w.any { it in "æøå" } && asciiForms(w).any { it in asciiKeys }) w to rk else null
                }

            override fun findFormZipf(wordsLower: Set<String>): Map<String, Double>? =
                wordsLower.mapNotNull { w -> zipfMap[w]?.let { w to it } }.toMap()

            override fun findProperNounHits(keysLower: Set<String>): Set<String>? =
                keysLower.filter { it in pnHits }.toSet()
        }

        val snapper = DanishOcrLexiconSnapper(lookup)
        // Brand "Vindskud" has rare candidate zipf < 4.0 -> MUST be protected!
        // High-freq ALL-CAPS "TORT" (tørt, zipf=4.5) and "BROD" (brød, zipf=5.1) -> MUST still be restored!
        val res = snapper.snapDocument("Vinbar Vindskud.\nTORT og BROD")
        assertEquals("Vinbar Vindskud.\nTØRT og BRØD", res.snappedText)
        assertEquals(listOf("TORT -> TØRT", "BROD -> BRØD"), res.changes)
    }
}
