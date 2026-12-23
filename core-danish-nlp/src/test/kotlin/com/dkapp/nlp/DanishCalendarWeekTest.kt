package com.dkapp.nlp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DanishCalendarWeekTest {

    private val danishWeekWords = listOf(
        "en", "to", "tre", "fire", "fem", "seks", "syv", "otte", "ni", "ti",
        "elleve", "tolv", "tretten", "fjorten", "femten", "seksten", "sytten", "atten", "nitten", "tyve",
        "enogtyve", "toogtyve", "treogtyve", "fireogtyve", "femogtyve",
        "seksogtyve", "syvogtyve", "otteogtyve", "niogtyve", "tredive",
        "enogtredive", "toogtredive", "treogtredive", "fireogtredive", "femogtredive",
        "seksogtredive", "syvogtredive", "otteogtredive", "niogtredive", "fyrre",
        "enogfyrre", "toogfyrre", "treogfyrre", "fireogfyrre", "femogfyrre",
        "seksogfyrre", "syvogfyrre", "otteogfyrre", "niogfyrre", "halvtreds",
        "enoghalvtreds", "tooghalvtreds", "treoghalvtreds"
    )

    @Test
    fun `matches and replaces all weeks 1 to 53 from cases csv templates`() {
        assertEquals(53, danishWeekWords.size)
        for (week in 1..53) {
            val word = danishWeekWords[week - 1]
            val samples = listOf(
                "Vi mødes i uge $week." to "uge $week",
                "Vi mødes i uge $word." to "uge $word",
                "Vi mødes klokken halv fire i uge $week ved Øresundsbroen og prisen er fireoghalvfems kroner." to "uge $week",
                "Vi mødes klokken halv fire i uge $word ved Øresundsbroen og prisen er fireoghalvfems kroner." to "uge $word"
            )
            for ((source, expectedRaw) in samples) {
                val found = DanishCalendarWeek.find(source)
                assertEquals("Unexpected matches for: $source", 1, found.size)
                assertEquals(week, found[0].number)
                assertTrue("Expected valid for: $source", found[0].valid)
                assertEquals(expectedRaw, source.substring(found[0].range))
                assertEquals(
                    source.replace(expectedRaw, "第${week}周"),
                    DanishCalendarWeek.replace(source) { "第${it}周" }
                )
            }
        }
    }

    @Test
    fun `matches varied csv sentences and preserves surrounding content`() {
        val varied = listOf(
            "Vi sender kontrakten i uge to." to 2,
            "Kan I levere varerne i uge 14?" to 14,
            "Uge 4 passer mig bedst." to 4,
            "Uge fire passer mig bedst." to 4,
            "Vi har et budget på 3500 kroner i uge 41." to 41,
            "Vi aftaler et møde i uge syvogfyrre klokken kvart over ni." to 47,
            "Rapporten skal være klar inden uge toogfyrre." to 42,
            "Vi ses i uge 42 klokken halv fire om eftermiddagen." to 42
        )
        for ((source, expectedWeek) in varied) {
            val found = DanishCalendarWeek.find(source)
            assertEquals("Expected 1 match for: $source", 1, found.size)
            assertEquals(expectedWeek, found[0].number)
            assertTrue(found[0].valid)
        }
        assertEquals(
            "Vi mødes i 第42周.",
            DanishCalendarWeek.replace("Vi mødes i uge toogfyrre.") { "第${it}周" }
        )
        assertEquals(
            "Vi har et budget på 3500 kroner i 第41周.",
            DanishCalendarWeek.replace("Vi har et budget på 3500 kroner i uge 41.") { "第${it}周" }
        )
    }

    @Test
    fun `preserves order and replaces two weeks in one sentence`() {
        val cases = listOf(
            Triple(
                "Vi flytter mødet fra uge 14 til uge 42.",
                listOf(14, 42),
                "Vi flytter mødet fra 第14周 til 第42周."
            ),
            Triple(
                "Vi flytter mødet fra uge 42 til uge 14.",
                listOf(42, 14),
                "Vi flytter mødet fra 第42周 til 第14周."
            ),
            Triple(
                "I uge 42 betaler vi 94 kroner, og i uge 43 betaler vi 49 kroner.",
                listOf(42, 43),
                "I 第42周 betaler vi 94 kroner, og i 第43周 betaler vi 49 kroner."
            ),
            Triple(
                "Vi ses i uge 42, ikke i uge 24.",
                listOf(42, 24),
                "Vi ses i 第42周, ikke i 第24周."
            ),
            Triple(
                "Fra uge toogfyrre til uge 53 i 2026.",
                listOf(42, 53),
                "Fra 第42周 til 第53周 i 2026."
            )
        )
        for ((source, expectedWeeks, expectedReplaced) in cases) {
            val found = DanishCalendarWeek.find(source)
            assertEquals(expectedWeeks, found.map { it.number })
            assertTrue(found.all { it.valid })
            assertEquals(expectedReplaced, DanishCalendarWeek.replace(source) { "第${it}周" })
        }
    }

    @Test
    fun `marks 0 and 54 invalid and leaves them unchanged`() {
        val invalidSamples = listOf(
            "Vi mødes i uge 0." to 0,
            "Vi mødes i uge 54." to 54,
            "Vi mødes i uge nul." to 0,
            "Vi mødes i uge fireoghalvtreds." to 54,
            "Vi mødes i uge halvfems." to 90
        )
        for ((source, expectedNumber) in invalidSamples) {
            val found = DanishCalendarWeek.find(source)
            assertEquals("Expected 1 match for: $source", 1, found.size)
            assertEquals(expectedNumber, found[0].number)
            assertFalse("Expected invalid for: $source", found[0].valid)
            assertEquals(source, DanishCalendarWeek.replace(source) { "第${it}周" })
        }

        val mixed = "Vi mødes i uge 0 og uge 42 og uge 54."
        val mixedFound = DanishCalendarWeek.find(mixed)
        assertEquals(listOf(0, 42, 54), mixedFound.map { it.number })
        assertEquals(listOf(false, true, false), mixedFound.map { it.valid })
        assertEquals(
            "Vi mødes i uge 0 og 第42周 og uge 54.",
            DanishCalendarWeek.replace(mixed) { "第${it}周" }
        )
    }

    @Test
    fun `validates iso week 53 only when truly bound to a year`() {
        val validWeek53 = listOf(
            "Vi mødes i uge 53.",
            "Vi mødes i uge treoghalvtreds.",
            "Mødet er i uge 53 i 2026.",
            "Mødet er i uge 53 i 2020.",
            "Mødet er i uge 53, 2026.",
            "2026 uge 53",
            "uge 53 (2026)",
            "uge 53/2026",
            "Mødet er i uge treoghalvtreds i 2026.",
            "I uge 53 betaler vi 2021 kr.",
            "Pris i uge 53, 2021 kroner.",
            "Pris i uge 53, 2021 kr.",
            "Konferencen i 2021 er slut. Vi mødes i uge 53.",
            "I 2021 betalte vi 94 kroner, og mødet er i uge 53.",
            "DKK 2021 uge 53",
            "Vi solgte 2021 i uge 53.",
            "uge 53\ni 2021",
            "2021\nuge 53"
        )
        for (source in validWeek53) {
            val found = DanishCalendarWeek.find(source)
            assertEquals("Expected 1 match for: $source", 1, found.size)
            assertEquals(53, found[0].number)
            assertTrue("Expected valid week 53 for: $source", found[0].valid)
        }

        val invalidWeek53 = listOf(
            "uge 53 i 2021",
            "uge 53, 2021",
            "2021 uge 53",
            "2021, uge 53",
            "I 2021 i uge 53",
            "uge 53 (2021)",
            "uge 53/2021",
            "uge 53 2021",
            "uge 53 i 2024",
            "uge 53 i 2025",
            "uge 53 i 2027",
            "uge treoghalvtreds i 2021"
        )
        for (source in invalidWeek53) {
            val found = DanishCalendarWeek.find(source)
            assertEquals("Expected 1 match for: $source", 1, found.size)
            assertEquals(53, found[0].number)
            assertFalse("Expected invalid week 53 for: $source", found[0].valid)
            assertEquals(source, DanishCalendarWeek.replace(source) { "第${it}周" })
        }

        val mixedYears = "Mødet er i uge 53 i 2021 og i uge 53 i 2026."
        val mixedMatches = DanishCalendarWeek.find(mixedYears)
        assertEquals(listOf(false, true), mixedMatches.map { it.valid })
        assertEquals(
            "Mødet er i uge 53 i 2021 og i 第53周 i 2026.",
            DanishCalendarWeek.replace(mixedYears) { "第${it}周" }
        )

        val separateEvents = "2021 uge 53 og 2026 uge 53"
        assertEquals(listOf(false, true), DanishCalendarWeek.find(separateEvents).map { it.valid })
        assertEquals(
            "2021 uge 53 og 2026 第53周",
            DanishCalendarWeek.replace(separateEvents) { "第${it}周" }
        )

        val noStealRight = DanishCalendarWeek.find("Mødet i uge 53, 2021 uge 42")
        assertEquals(listOf(53, 42), noStealRight.map { it.number })
        assertEquals(listOf(true, true), noStealRight.map { it.valid })

        val noStealLeft = DanishCalendarWeek.find("Mødet i uge 10 i 2021, uge 53")
        assertEquals(listOf(10, 53), noStealLeft.map { it.number })
        assertEquals(listOf(true, true), noStealLeft.map { it.valid })
    }

    @Test
    fun `ignores durations floors bare numbers decimals boundaries and multiline splits`() {
        val ignored = listOf(
            "Mødet varer i to uger.",
            "Projektet tager 42 uger.",
            "Vi ses om en uge.",
            "Vi ses næste uge.",
            "Vi betaler 94 kroner om ugen.",
            "Vi ses den 14. april.",
            "Vi ses den 24. april klokken halv fire.",
            "Vi mødes i lokale 42.",
            "Bussen kører hvert 42. minut.",
            "Vi bestiller toogfyrre billetter.",
            "Vi mødes klokken halv fire ved Øresundsbroen og prisen er fireoghalvfems kroner.",
            "Vi ses om halvanden uge.",
            "Vi bor på 1. sal.",
            "Mødet er på 2. sal.",
            "Vi mødes i stuen.",
            "Depositum udgør 3500 kroner.",
            "42",
            "3,5",
            "uge 42.5",
            "uge 42,5",
            "uge 1.250",
            "uge 1/2",
            "uge halvanden",
            "uge en halv",
            "uge 42-43",
            "uge to-og-fyrre",
            "uge 100",
            "uge 2026",
            "skoleuge 42",
            "ferieuge 42",
            "Øuge 42",
            "bruge 42",
            "sommer-uge 42",
            "uge toogfyrreø",
            "uge 42ä",
            "uge 42Å",
            "uge 42a",
            "uge 42_x",
            "Vi har næste uge et møde.",
            "uge\n42",
            "uge\r\n42"
        )
        for (source in ignored) {
            assertTrue("Expected no match for: $source", DanishCalendarWeek.find(source).isEmpty())
            assertEquals(source, DanishCalendarWeek.replace(source) { "第${it}周" })
        }

        val nbsp = DanishCalendarWeek.find("Vi mødes i uge\u00A042.")
        assertEquals(listOf(42), nbsp.map { it.number })
        assertEquals("Vi mødes i 第42周.", DanishCalendarWeek.replace("Vi mødes i uge\u00A042.") { "第${it}周" })

        assertEquals(listOf(42), DanishCalendarWeek.find("Vi mødes i uge\t42.").map { it.number })
        assertEquals(listOf(42), DanishCalendarWeek.find("Vi mødes i uge 42 halv fire.").map { it.number })
        assertEquals(listOf(1), DanishCalendarWeek.find("Vi mødes i uge et.").map { it.number })
        assertEquals(listOf(1), DanishCalendarWeek.find("Vi mødes i uge en.").map { it.number })
        assertEquals(listOf(42), DanishCalendarWeek.find("UGE TOOGFYRRE").map { it.number })
    }
}
