package com.dkapp.nlp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class DanishEntityEngineTest {

    @Test
    fun `parses danish vigesimal and inverted compound numbers`() {
        assertEquals(50.0, DanishNumberParser.parsePhrase("halvtreds")!!, 1e-6)
        assertEquals(60.0, DanishNumberParser.parsePhrase("tres")!!, 1e-6)
        assertEquals(70.0, DanishNumberParser.parsePhrase("halvfjerds")!!, 1e-6)
        assertEquals(80.0, DanishNumberParser.parsePhrase("firs")!!, 1e-6)
        assertEquals(90.0, DanishNumberParser.parsePhrase("halvfems")!!, 1e-6)
        assertEquals(94.0, DanishNumberParser.parsePhrase("fireoghalvfems")!!, 1e-6)
        assertEquals(42.0, DanishNumberParser.parsePhrase("toogfyrre")!!, 1e-6)
        assertEquals(1.5, DanishNumberParser.parsePhrase("halvanden")!!, 1e-6)
        assertEquals(0.25, DanishNumberParser.parsePhrase("en kvart")!!, 1e-6)
        assertEquals(2500.0, DanishNumberParser.parsePhrase("to tusind fem hundrede")!!, 1e-6)
        assertEquals(120000.5, DanishNumberParser.parsePhrase("120.000,50")!!, 1e-6)
    }

    @Test
    fun `resolves danish clock traps accurately`() {
        val text = "Vi mødes halv fire, ringer kvart i tre, tager toget kvart over to og spiser fem i halv fem, kl. 14.30."
        val entities = DanishEntityEngine.extractEntities(text)
        val times = entities.filter { it.type == EntityType.TIME }.map { it.normalizedDisplay }
        assertEquals(listOf("03:30", "02:45", "02:15", "04:25", "14:30"), times)
        assertTrue(entities.filter { it.type == EntityType.TIME }.all { it.shouldPin })
    }

    @Test
    fun `converts ISO uge numbers including spoken words and year rollover`() {
        val refOct = LocalDate.of(2026, 10, 1)
        val entities = DanishEntityEngine.extractEntities("Levering i uge 42 eller uge toogfyrre", referenceDate = refOct)
        val weeks = entities.filter { it.type == EntityType.WEEK_UGE }
        assertEquals(2, weeks.size)
        assertEquals("uge 42 (10/12–10/18)", weeks[0].normalizedDisplay)
        assertEquals("uge 42 (10/12–10/18)", weeks[1].normalizedDisplay)

        // 年末提及来年 uge 2 自动推算至 2027-01
        val refDec = LocalDate.of(2026, 12, 20)
        val janEntities = DanishEntityEngine.extractEntities("Vi starter i uge 2", referenceDate = refDec)
        val week2 = janEntities.first { it.type == EntityType.WEEK_UGE }
        assertEquals("uge 2 (01/11–01/17)", week2.normalizedDisplay)
    }

    @Test
    fun `parses amounts with offline DKK to CNY conversion`() {
        val text = "Regningen er på 350 kr og vi betalte halvfems kroner i gebyr samt 120.000 DKK."
        val entities = DanishEntityEngine.extractEntities(text, dkkToCnyRate = 1.05, includeCnyApprox = true)
        val amounts = entities.filter { it.type == EntityType.AMOUNT }
        assertEquals(3, amounts.size)
        assertEquals("350 kr", amounts[0].normalizedDisplay)
        assertEquals("≈ ¥367.50", amounts[0].cnyApprox)
        assertEquals("90 kr", amounts[1].normalizedDisplay)
        assertEquals("≈ ¥94.50", amounts[1].cnyApprox)
        assertEquals("120,000 kr", amounts[2].normalizedDisplay)
        assertEquals("≈ ¥126,000", amounts[2].cnyApprox)
    }

    @Test
    fun `filters isolated small numbers from meeting top pin bar`() {
        val text = "Vi har 2 spørgsmål og 5 ideer, men det tager 3 dage med 15% rabat og 120 deltagere."
        val entities = DanishEntityEngine.extractEntities(text)
        val pinned = entities.filter { it.shouldPin }.map { it.normalizedDisplay }
        assertFalse(pinned.contains("2"))
        assertFalse(pinned.contains("5"))
        assertTrue(pinned.contains("3 dage"))
        assertTrue(pinned.contains("15%"))
        assertTrue(pinned.contains("120"))
    }

    @Test
    fun `corrects danish proper nouns conservatively via aliases and phonetic rules`() {
        val glossary = listOf(
            GlossaryEntry(
                danishTerm = "Øresundsbroen",
                preferredChinese = "厄勒海峡大桥",
                aliases = listOf("Öresundsbroen")
            ),
            GlossaryEntry(
                danishTerm = "København",
                preferredChinese = "哥本哈根"
            ),
            GlossaryEntry(
                danishTerm = "MitID",
                preferredChinese = "丹麦数字身份"
            )
        )
        val raw = "Vi kører over Øresundsbro til Kobenhavn og logger ind med MitID."
        val res = GlossaryFuzzyCorrector.correct(raw, glossary)
        assertTrue(res.correctedText.contains("København"))
        assertTrue(res.correctedText.contains("MitID"))
        assertNotNull(res.appliedTerms.find { it.danishTerm == "København" })
    }

    @Test
    fun `normalizes danish clock traps for MT without mutating explicit clocks`() {
        val sample = "Vi mødes klokken halv 4 i uge 42 ved Øresundsbroen, og prisen er 94 kr."
        assertEquals(
            "Vi mødes kl. 03:30 i uge 42 ved Øresundsbroen, og prisen er 94 kr.",
            DanishEntityEngine.normalizeClockTrapsForMt(sample)
        )

        val multi = "Vi ses halv fire, ringer kvart i tre, tager toget kvart over to og spiser fem i halv fem, kl. 14:30."
        assertEquals(
            "Vi ses kl. 03:30, ringer kl. 02:45, tager toget kl. 02:15 og spiser kl. 04:25, kl. 14:30.",
            DanishEntityEngine.normalizeClockTrapsForMt(multi)
        )

        val explicitOnly = "Mødet starter kl. 14:30 sharp."
        assertEquals(explicitOnly, DanishEntityEngine.normalizeClockTrapsForMt(explicitOnly))
    }

    @Test
    fun `matches meeting alert keywords across danish, chinese, and near-spelling`() {
        val kws = KeywordAlertMatcher.parseKeywords("Berggren, 预算，MitID\nDeadline")
        assertEquals(listOf("Berggren", "预算", "MitID", "Deadline"), kws)

        // 中文精确命中
        assertEquals("预算", KeywordAlertMatcher.findFirstMatch("Vi taler om penge", "我们讨论一下明年的预算", kws))
        // 大小写无关精确命中
        assertEquals("Deadline", KeywordAlertMatcher.findFirstMatch("Hvad er vores deadline?", "", kws))
        // 1 字符近拼（ASR 输出 Bjerggren 命中 Berggren）
        assertEquals("Berggren", KeywordAlertMatcher.findFirstMatch("Direktør Niels Bjerggren", "", kws))
        // 无关句不误触发
        assertEquals(null, KeywordAlertMatcher.findFirstMatch("Godmorgen alle sammen", "大家早上好", kws))
    }
}
