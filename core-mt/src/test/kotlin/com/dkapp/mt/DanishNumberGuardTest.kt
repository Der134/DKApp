package com.dkapp.mt

import com.dkapp.nlp.DanishMtPreNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DanishNumberGuardTest {

    @Test
    fun `detects malformed compound Danish numerals and truncated vigesimals before currency`() {
        assertEquals(
            listOf("fioghalvfems"),
            DanishMtPreNormalizer.findMalformedCompoundNumerals("Det koster fioghalvfems kroner.")
        )
        assertEquals(
            listOf("firoghalvfems"),
            DanishMtPreNormalizer.findMalformedCompoundNumerals("Prisen er firoghalvfems kr.")
        )
        assertEquals(
            listOf("feoghalvfems"),
            DanishMtPreNormalizer.findMalformedCompoundNumerals("Vi betalte feoghalvfems dkk.")
        )
        assertEquals(
            listOf("halvfem"),
            DanishMtPreNormalizer.findMalformedCompoundNumerals("Det koster halvfem kroner.")
        )
        assertEquals(
            listOf("halvtred"),
            DanishMtPreNormalizer.findMalformedCompoundNumerals("Prisen er halvtred kr.")
        )
        assertEquals(
            listOf("firoghalvfjerd"),
            DanishMtPreNormalizer.findMalformedCompoundNumerals("Total: firoghalvfjerd dkk.")
        )
    }

    @Test
    fun `produces zero false positives on valid Danish numerals and ordinary words`() {
        val cleanSentences = listOf(
            "Det koster fireoghalvfems kroner.",
            "Prisen er toogtyve kr.",
            "Vi mødes med sprog, skovfoged, tog og dialog i forskning.",
            "Hun læste tre hundrede og halvfjerds sider.",
            "Der kom syvoghalvfemsindstyve deltagere.",
            "Halvfems kroner i gebyr.",
            "Der var nogleogtyve gæster.",
            "Vi ventede i mangeoghalvfems minutter.",
            "Hun købte flereogtredive bøger.",
            "Politiet fangede to togtyve på stationen.",
            "Etellerandetogtyve grader i morgen."
        )
        for (s in cleanSentences) {
            assertTrue("Unexpected false positive for '$s'", DanishMtPreNormalizer.findMalformedCompoundNumerals(s).isEmpty())
        }
    }

    @Test
    fun `verifies explicit Danish monetary amounts and rejects mismatches`() {
        CalendarWeekTranslation.verifyExplicitDanishAmounts(
            mtSource = "Prisen er 94 kr.",
            output = "价格是94丹麦克朗。",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE
        )
        CalendarWeekTranslation.verifyExplicitDanishAmounts(
            mtSource = "Prisen er 1.250 kr.",
            output = "价格是1.250 kr.",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE
        )
        CalendarWeekTranslation.verifyExplicitDanishAmounts(
            mtSource = "Prisen er 1.250 kr.",
            output = "价格是1,250克朗。",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE
        )
        CalendarWeekTranslation.verifyExplicitDanishAmounts(
            mtSource = "Prisen er 94 kr.",
            output = "价格是 DKK 94。",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE
        )
        CalendarWeekTranslation.verifyExplicitDanishAmounts(
            mtSource = "Prisen er 94 kr.",
            output = "价格是DKK 94。",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE
        )
        CalendarWeekTranslation.verifyExplicitDanishAmounts(
            mtSource = "Prisen er 94 kr.",
            output = "价格是kr. 94。",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE
        )
        CalendarWeekTranslation.verifyExplicitDanishAmounts(
            mtSource = "Prisen er 94 kr.",
            output = "价格是 kr. 94。",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE
        )
        CalendarWeekTranslation.verifyExplicitDanishAmounts(
            mtSource = "Prisen er 94 kr.",
            output = "价格是 kr 94。",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE
        )
        CalendarWeekTranslation.verifyExplicitDanishAmounts(
            mtSource = "Beløbet er 5.000 kr.",
            output = "金额是5千丹麦克朗。",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE
        )
        CalendarWeekTranslation.verifyExplicitDanishAmounts(
            mtSource = "Det koster 94 kr.",
            output = "It costs 94 Danish crowns.",
            targetLang = HyMt3PromptBuilder.TARGET_ENGLISH
        )
        CalendarWeekTranslation.verifyExplicitDanishAmounts(
            mtSource = "Prisen er 1.250,50 kr.",
            output = "价格是1,250.50克朗。",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE
        )
        CalendarWeekTranslation.verifyExplicitDanishAmounts(
            mtSource = "Beløbet er 120.000 kr.",
            output = "金额是12万克朗。",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE
        )
        CalendarWeekTranslation.verifyExplicitDanishAmounts(
            mtSource = "Det koster 94 kr.",
            output = "It costs DKK 94.",
            targetLang = HyMt3PromptBuilder.TARGET_ENGLISH
        )

        val dotThousandMismatch = runCatching {
            CalendarWeekTranslation.verifyExplicitDanishAmounts(
                mtSource = "Prisen er 1.250 kr.",
                output = "价格是250克朗。",
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE
            )
        }.exceptionOrNull()
        assertTrue(dotThousandMismatch is NumberReviewRequired)
        assertEquals("AMOUNT_MISMATCH", (dotThousandMismatch as NumberReviewRequired).reason)

        val mismatchZh = runCatching {
            CalendarWeekTranslation.verifyExplicitDanishAmounts(
                mtSource = "Prisen er 94 kr.",
                output = "价格是95克朗。",
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE
            )
        }.exceptionOrNull()
        assertTrue(mismatchZh is NumberReviewRequired)
        assertEquals("AMOUNT_MISMATCH", (mismatchZh as NumberReviewRequired).reason)

        val mismatchEn = runCatching {
            CalendarWeekTranslation.verifyExplicitDanishAmounts(
                mtSource = "Prisen er 94 kroner.",
                output = "The price is 95 kroner.",
                targetLang = HyMt3PromptBuilder.TARGET_ENGLISH
            )
        }.exceptionOrNull()
        assertTrue(mismatchEn is NumberReviewRequired)
        assertEquals("AMOUNT_MISMATCH", (mismatchEn as NumberReviewRequired).reason)
    }

    @Test
    fun `verifyRefinedWeek blocks malformed numeral and amount mismatch for non-week sentences`() {
        val malformed = runCatching {
            HyMt3Engine.verifyRefinedWeek(
                source = "Det koster fioghalvfems kr.",
                target = HyMt3PromptBuilder.TARGET_CHINESE,
                lang = SpokenLanguage.DA,
                output = "费用是95克朗。",
                glossary = emptyList()
            )
        }.exceptionOrNull()
        assertTrue(malformed is NumberReviewRequired)
        assertEquals("MALFORMED_DANISH_NUMERAL", (malformed as NumberReviewRequired).reason)

        val amountMismatch = runCatching {
            HyMt3Engine.verifyRefinedWeek(
                source = "Det koster 94 kr.",
                target = HyMt3PromptBuilder.TARGET_CHINESE,
                lang = SpokenLanguage.DA,
                output = "费用是95克朗。",
                glossary = emptyList()
            )
        }.exceptionOrNull()
        assertTrue(amountMismatch is NumberReviewRequired)
        assertEquals("AMOUNT_MISMATCH", (amountMismatch as NumberReviewRequired).reason)
    }

    @Test
    fun `false friend hints disambiguate Nordic false friends without overriding user glossary`() {
        val zhHints = DanishFalseFriendHints.select(
            source = "Vi spiser frokost med en bolle ved færgen.",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            userDefinedTerms = emptyList()
        )
        assertEquals(
            listOf(
                MtGlossaryPair("frokost", "午餐"),
                MtGlossaryPair("bolle", "小圆面包"),
                MtGlossaryPair("færge", "渡轮")
            ),
            zhHints
        )

        val enHints = DanishFalseFriendHints.select(
            source = "Morgenmad, frokost og aftensmad ved færgen.",
            targetLang = HyMt3PromptBuilder.TARGET_ENGLISH,
            userDefinedTerms = listOf(MtGlossaryPair("frokost", "midday meal"))
        )
        assertFalse(enHints.any { it.sourceDanish == "frokost" })
        assertTrue(enHints.contains(MtGlossaryPair("morgenmad", "breakfast")))
        assertTrue(enHints.contains(MtGlossaryPair("aftensmad", "dinner")))
        assertTrue(enHints.contains(MtGlossaryPair("færge", "ferry")))

        // Verb and culinary contexts block bread-roll hint
        val blockedSentences = listOf(
            "Han taler om at bolle.",
            "Jeg boller ikke her.",
            "De boller hele natten.",
            "Skal vi bolle i aften?",
            "Kan han gerne bolle?",
            "Til aftensmad får vi boller i karry.",
            "Boller i selleri er klassisk.",
            "Suppen har kødboller og fiskeboller.",
            "Jeg køber suppeboller og frikadeller."
        )
        for (s in blockedSentences) {
            val hints = DanishFalseFriendHints.select(
                source = s,
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                userDefinedTerms = emptyList()
            )
            assertFalse("Unexpected bolle hint for '$s': $hints", hints.any { it.sourceDanish == "bolle" })
        }

        // Bread roll usage still gets hint
        val breadHints = DanishFalseFriendHints.select(
            source = "Jeg bager boller til morgenmad.",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            userDefinedTerms = emptyList()
        )
        assertTrue(breadHints.contains(MtGlossaryPair("bolle", "小圆面包")))
    }

    @Test
    fun `hasExplicitAmounts detects prefix currency and Danish word amounts`() {
        assertTrue(CalendarWeekTranslation.hasExplicitAmounts("Prisen er 94 kr."))
        assertTrue(CalendarWeekTranslation.hasExplicitAmounts("Prisen er DKK 94."))
        assertTrue(CalendarWeekTranslation.hasExplicitAmounts("Det koster kr. 94."))
        assertTrue(CalendarWeekTranslation.hasExplicitAmounts("Det koster toogtyve kr."))
        assertTrue(CalendarWeekTranslation.hasExplicitAmounts("Beløbet er DKK toogtyve."))
        assertTrue(CalendarWeekTranslation.hasExplicitAmounts("Hun betalte tretten kroner."))
        assertTrue(CalendarWeekTranslation.hasExplicitAmounts("Prisen er halvanden krone."))
        assertTrue(CalendarWeekTranslation.hasExplicitAmounts("Prisen er to tusind kroner."))
        assertTrue(CalendarWeekTranslation.hasExplicitAmounts("Det koster -94 kr."))
        assertTrue(CalendarWeekTranslation.hasExplicitAmounts("Det koster DKK -94."))
        assertTrue(CalendarWeekTranslation.hasExplicitAmounts("Total: $94"))
        assertTrue(CalendarWeekTranslation.hasExplicitAmounts("Total: EUR 94"))
        assertFalse(CalendarWeekTranslation.hasExplicitAmounts("Vi mødes i morgen klokken ti."))
    }

    @Test
    fun `positive currency, prefix, word, decimal, and multi-amount cases pass`() {
        val cases = listOf(
            Triple("94 kr.", "94 克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("DKK 94", "价格是 DKK 94", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("toogtyve kr.", "22 克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("DKK toogtyve", "DKK 22", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("tretten kroner", "13 克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("femogtredive kr.", "35 克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("to tusind kroner", "2000 克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("halvanden krone", "1.5 克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("1.250,50 kr.", "1250.5克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple(
                "Kaffen koster 40 kr. og kagen koster 94 kr.",
                "咖啡40克朗，蛋糕94克朗",
                HyMt3PromptBuilder.TARGET_CHINESE
            ),
            Triple("2 tusind kr.", "2千克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("-94 kr.", "-94 克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("−94 kr.", "负94克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("DKK -94", "DKK -94", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("94 USD", "94 美元", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("$94", "USD 94", HyMt3PromptBuilder.TARGET_ENGLISH),
            Triple("EUR 94", "94 欧元", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("€94", "EUR 94", HyMt3PromptBuilder.TARGET_ENGLISH),
            Triple("94 kr.", "94 crowns", HyMt3PromptBuilder.TARGET_ENGLISH),
            Triple("94.000 kr.", "94k DKK", HyMt3PromptBuilder.TARGET_ENGLISH),
            Triple("94.000 kr.", "94 thousand kroner", HyMt3PromptBuilder.TARGET_ENGLISH),
            Triple("94.000.000 kr.", "94 million kroner", HyMt3PromptBuilder.TARGET_ENGLISH),
            Triple("CNY 94", "94 人民币", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("¥94", "CNY 94", HyMt3PromptBuilder.TARGET_CHINESE)
        )
        for ((src, out, lang) in cases) {
            CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, lang)
        }
    }

    @Test
    fun `adversarial currency, sign, scale, and swapped order cases throw NumberReviewRequired`() {
        val adversarial = listOf(
            Triple("94 kr.", "95 克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("94 kr.", "94 美元", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("94 kr.", "-94 克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("94 kr.", "−94 克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("94 kr.", "负94克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("94 kr.", "94 万克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("94 kr.", "DKK 94 万", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("94 kr.", "数量 94 个", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("DKK 94", "95 克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("toogtyve kr.", "95 克朗", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple(
                "Kaffen koster 40 kr. og kagen koster 94 kr.",
                "咖啡94克朗，蛋糕40克朗",
                HyMt3PromptBuilder.TARGET_CHINESE
            )
        )
        for ((src, out, lang) in adversarial) {
            val ex = runCatching {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, lang)
            }.exceptionOrNull()
            assertTrue("Expected NumberReviewRequired for '$src' -> '$out', got $ex", ex is NumberReviewRequired)
            assertEquals("AMOUNT_MISMATCH", (ex as NumberReviewRequired).reason)
        }

        // Combined week + amount sign flip must throw NumberReviewRequired (not pass or silently succeed)
        val combinedEx = runCatching {
            HyMt3Engine.verifyRefinedWeek(
                source = "I uge 42 er prisen 94 kr.",
                target = HyMt3PromptBuilder.TARGET_CHINESE,
                lang = SpokenLanguage.DA,
                output = "第42周价格是-94克朗",
                glossary = emptyList()
            )
        }.exceptionOrNull()
        assertTrue("Expected NumberReviewRequired for week+amount sign flip, got $combinedEx", combinedEx is NumberReviewRequired)
        assertEquals("AMOUNT_MISMATCH", (combinedEx as NumberReviewRequired).reason)
    }

    @Test
    fun `prefix currency signs, leading dash word amounts, and range separators parse accurately`() {
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("-94".toBigDecimal(), "DKK", 0)),
            CalendarWeekTranslation.extractDanishMoneyMentions("-DKK 94")
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("-94".toBigDecimal(), "DKK", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("负 DKK 94", english = false)
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("-94".toBigDecimal(), "USD", 0)),
            CalendarWeekTranslation.extractDanishMoneyMentions("-$94")
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("-94".toBigDecimal(), "EUR", 0)),
            CalendarWeekTranslation.extractDanishMoneyMentions("-€94")
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("-94".toBigDecimal(), "DKK", 0)),
            CalendarWeekTranslation.extractDanishMoneyMentions("-kr. 94")
        )
        assertTrue(CalendarWeekTranslation.hasExplicitAmounts("-toogtyve kr."))
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("-22".toBigDecimal(), "DKK", 1)),
            CalendarWeekTranslation.extractDanishMoneyMentions("-toogtyve kr.")
        )
        // Spaced range separators MUST stay positive
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("94".toBigDecimal(), "DKK", 5)),
            CalendarWeekTranslation.extractDanishMoneyMentions("40 - 94 kr.")
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("94".toBigDecimal(), "DKK", 5)),
            CalendarWeekTranslation.extractTargetMoneyMentions("价格 - 94 克朗", english = false)
        )

        // Combined sign flips on prefix currencies must throw
        for (bad in listOf("-DKK 94", "负 DKK 94", "-kr. 94")) {
            val ex = runCatching {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(
                    mtSource = "94 kr.",
                    output = "价格是$bad。",
                    targetLang = HyMt3PromptBuilder.TARGET_CHINESE
                )
            }.exceptionOrNull()
            assertTrue("Expected NumberReviewRequired for '94 kr.' -> '$bad', got $ex", ex is NumberReviewRequired)
            assertEquals("AMOUNT_MISMATCH", (ex as NumberReviewRequired).reason)
        }

        // Combined week + amount cases that previously failed legacy suffix-only regex MUST pass
        HyMt3Engine.verifyRefinedWeek(
            source = "I uge 42 er prisen 94 kr.",
            target = HyMt3PromptBuilder.TARGET_CHINESE,
            lang = SpokenLanguage.DA,
            output = "第42周价格是DKK 94。",
            glossary = emptyList()
        )
        HyMt3Engine.verifyRefinedWeek(
            source = "I uge 42 er prisen 94 kr.",
            target = HyMt3PromptBuilder.TARGET_ENGLISH,
            lang = SpokenLanguage.DA,
            output = "In week 42 the price is 94 crowns.",
            glossary = emptyList()
        )
        HyMt3Engine.verifyRefinedWeek(
            source = "I uge 42 er prisen toogtyve kr.",
            target = HyMt3PromptBuilder.TARGET_CHINESE,
            lang = SpokenLanguage.DA,
            output = "第42周价格是22克朗。",
            glossary = emptyList()
        )
    }

    @Test
    fun `regression R39 Pad P11 malformed numeral and week lines are blocked accurately`() {
        val fixtures = listOf(
            "Det koster fioghalvfems kr." to "费用是94克朗。",
            "I uge 42 er prisen firoghalvfems kr." to "第42周价格是94克朗。",
            "Det koster 94 kr." to "费用是94克朗。",
            "Det koster 94 kr." to "费用是95克朗。"
        )
        var malformedCount = 0
        var amountMismatchCount = 0
        var passCount = 0
        for ((src, out) in fixtures) {
            if (DanishMtPreNormalizer.findMalformedCompoundNumerals(src).isNotEmpty()) {
                malformedCount++
                continue
            }
            val ex = runCatching {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, HyMt3PromptBuilder.TARGET_CHINESE)
            }.exceptionOrNull()
            if (ex is NumberReviewRequired && ex.reason == "AMOUNT_MISMATCH") {
                amountMismatchCount++
            } else {
                passCount++
            }
        }
        assertEquals(2, malformedCount)
        assertEquals(1, amountMismatchCount)
        assertEquals(1, passCount)
    }

    @Test
    fun `parses Chinese written numerals including financial uppercase and negative prefix`() {
        assertEquals(94, CalendarWeekTranslation.parseChineseNumber("九十四")?.toInt())
        assertEquals(200, CalendarWeekTranslation.parseChineseNumber("两百")?.toInt())
        assertEquals(105, CalendarWeekTranslation.parseChineseNumber("一百零五")?.toInt())
        assertEquals(123, CalendarWeekTranslation.parseChineseNumber("壹佰贰拾叁")?.toInt())
        assertEquals(35000, CalendarWeekTranslation.parseChineseNumber("三万五千")?.toInt())
        assertEquals(10, CalendarWeekTranslation.parseChineseNumber("十")?.toInt())
        assertEquals(14, CalendarWeekTranslation.parseChineseNumber("十四")?.toInt())
        assertEquals(0, CalendarWeekTranslation.parseChineseNumber("零")?.toInt())

        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("94".toBigDecimal(), "DKK", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("九十四丹麦克朗", english = false)
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("200".toBigDecimal().stripTrailingZeros(), "DKK", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("两百克朗", english = false)
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("-94".toBigDecimal(), "DKK", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("负九十四克朗", english = false)
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("94".toBigDecimal(), "DKK", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("DKK 九十四", english = false)
        )
    }

    @Test
    fun `parses compound and standalone minor currency units in Danish and target`() {
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("94.5".toBigDecimal(), "DKK", 0)),
            CalendarWeekTranslation.extractDanishMoneyMentions("94 kr. 50 øre")
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("0.5".toBigDecimal(), "DKK", 0)),
            CalendarWeekTranslation.extractDanishMoneyMentions("50 øre")
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("94.5".toBigDecimal(), "DKK", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("94 克朗 50 øre", english = false)
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("94.5".toBigDecimal(), "USD", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("94 美元 50 cents", english = false)
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("94.5".toBigDecimal(), "CNY", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("94 元 5 角", english = false)
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("0.5".toBigDecimal(), "USD", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("50 cents", english = true)
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("0.5".toBigDecimal(), "GBP", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("50 pence", english = true)
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("0.5".toBigDecimal(), "DKK", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("50 øre", english = false)
        )
    }

    @Test
    fun `all 14 rows of R41 amount reverse audit CSV match expected verdicts`() {
        val source = "og prisen er 94 kr"
        val passRows = listOf(
            1 to "价格是 94 克朗",
            11 to "价格是 94 丹麦克朗。",
            12 to "价格是九十四丹麦克朗。"
        )
        for ((rowNum, text) in passRows) {
            HyMt3Engine.verifyRefinedWeek(
                source = source,
                target = HyMt3PromptBuilder.TARGET_CHINESE,
                lang = SpokenLanguage.DA,
                output = text,
                glossary = emptyList()
            )
        }

        val failRows = listOf(
            2 to ("价格是 95 克朗" to "AMOUNT_MISMATCH"),
            3 to ("价格是 94 美元" to "AMOUNT_MISMATCH"),
            4 to ("价格是 -94 克朗" to "AMOUNT_MISMATCH"),
            5 to ("价格是 94 万克朗" to "AMOUNT_MISMATCH"),
            6 to ("价格是 DKK 94 万" to "AMOUNT_MISMATCH"),
            7 to ("数量 94 个" to "AMOUNT_MISMATCH"),
            8 to ("价格是 DKK 94 百" to "AMOUNT_MISMATCH"),
            9 to ("价格是 94 克朗，另收两百克朗。" to "AMOUNT_MISMATCH"),
            10 to ("价格是 94 克朗 50 øre。" to "AMOUNT_MISMATCH"),
            13 to ("价格不是 94 克朗。" to "NEGATION_POLARITY_MISMATCH"),
            14 to ("价格是 94 克朗，另收 50 克朗。" to "AMOUNT_MISMATCH")
        )
        for ((rowNum, pair) in failRows) {
            val (text, expectedReason) = pair
            val ex = runCatching {
                HyMt3Engine.verifyRefinedWeek(
                    source = source,
                    target = HyMt3PromptBuilder.TARGET_CHINESE,
                    lang = SpokenLanguage.DA,
                    output = text,
                    glossary = emptyList()
                )
            }.exceptionOrNull()
            assertTrue(
                "Row $rowNum ('$text') expected NumberReviewRequired($expectedReason), got $ex",
                ex is NumberReviewRequired
            )
            assertEquals(
                "Row $rowNum ('$text') reason mismatch",
                expectedReason,
                (ex as NumberReviewRequired).reason
            )
        }
    }

    @Test
    fun `blocks standalone zh minor units while allowing compound CNY minor units`() {
        val passSentences = listOf(
            "需要 15 分钟，价格是 94 克朗。",
            "我们 10 点 30 分见面，价格是 94 克朗。",
            "价格十分合理，94 克朗。",
            "价格是 94 克朗，约占三分之一。"
        )
        for (s in passSentences) {
            CalendarWeekTranslation.verifyExplicitDanishAmounts(
                mtSource = "Prisen er 94 kr.",
                output = s,
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE
            )
        }
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("94.5".toBigDecimal(), "CNY", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("94 元 5 角", english = false)
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("0.5".toBigDecimal(), "DKK", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("50 欧尔", english = false)
        )
        assertTrue(CalendarWeekTranslation.extractTargetMoneyMentions("15 分", english = false).isEmpty())
        assertTrue(CalendarWeekTranslation.extractTargetMoneyMentions("5 角", english = false).isEmpty())
        assertTrue(CalendarWeekTranslation.extractTargetMoneyMentions("3 毛", english = false).isEmpty())
    }

    @Test
    fun `detects spaced minus sign after copula cues while preserving range separator`() {
        for (bad in listOf("价格是 - 94 克朗。", "价格为 − 94 克朗。", "The price is - 94 kr.", "price - 94 kr.")) {
            val ex = runCatching {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(
                    mtSource = "Prisen er 94 kr.",
                    output = bad,
                    targetLang = if (bad.any { it in '\u4e00'..'\u9fff' }) HyMt3PromptBuilder.TARGET_CHINESE else HyMt3PromptBuilder.TARGET_ENGLISH
                )
            }.exceptionOrNull()
            assertTrue("Expected NumberReviewRequired for '$bad', got $ex", ex is NumberReviewRequired)
            assertEquals("AMOUNT_MISMATCH", (ex as NumberReviewRequired).reason)
        }
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("94".toBigDecimal(), "DKK", 5)),
            CalendarWeekTranslation.extractDanishMoneyMentions("40 - 94 kr.")
        )
    }

    @Test
    fun `parses Chinese decimals and traditional financial numerals`() {
        assertEquals(0, "94.5".toBigDecimal().compareTo(CalendarWeekTranslation.parseChineseNumber("九十四点五")))
        assertEquals(0, "94.05".toBigDecimal().compareTo(CalendarWeekTranslation.parseChineseNumber("九十四點零五")))
        assertEquals(0, "0.5".toBigDecimal().compareTo(CalendarWeekTranslation.parseChineseNumber("零点五")))
        assertEquals(0, "200".toBigDecimal().compareTo(CalendarWeekTranslation.parseChineseNumber("兩百")))
        assertEquals(0, "236".toBigDecimal().compareTo(CalendarWeekTranslation.parseChineseNumber("貳佰參拾陸")))
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("94.5".toBigDecimal(), "DKK", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("九十四点五克朗", english = false)
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("236".toBigDecimal(), "DKK", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("貳佰參拾陸克朗", english = false)
        )
    }

    @Test
    fun `enforces bidirectional negation polarity mismatch guard`() {
        val removedZh = runCatching {
            CalendarWeekTranslation.verifyExplicitDanishAmounts(
                mtSource = "Prisen er ikke 94 kr.",
                output = "价格是 94 克朗。",
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE
            )
        }.exceptionOrNull()
        assertTrue(removedZh is NumberReviewRequired)
        assertEquals("NEGATION_POLARITY_MISMATCH", (removedZh as NumberReviewRequired).reason)

        val removedEn = runCatching {
            CalendarWeekTranslation.verifyExplicitDanishAmounts(
                mtSource = "Prisen er ikke 94 kr.",
                output = "The price is 94 kr.",
                targetLang = HyMt3PromptBuilder.TARGET_ENGLISH
            )
        }.exceptionOrNull()
        assertTrue(removedEn is NumberReviewRequired)
        assertEquals("NEGATION_POLARITY_MISMATCH", (removedEn as NumberReviewRequired).reason)

        CalendarWeekTranslation.verifyExplicitDanishAmounts(
            mtSource = "Prisen er ikke 94 kr.",
            output = "价格不是 94 克朗。",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE
        )
    }

    @Test
    fun `full 21-row amount reverse audit matrix matches expected verdicts via both verifiers`() {
        val source = "og prisen er 94 kr"
        val passRows = listOf(
            1 to "价格是 94 克朗",
            11 to "价格是 94 丹麦克朗。",
            12 to "价格是九十四丹麦克朗。",
            17 to "价格是 94 克朗，十分合理。"
        )
        for ((rowNum, text) in passRows) {
            HyMt3Engine.verifyRefinedWeek(
                source = source,
                target = HyMt3PromptBuilder.TARGET_CHINESE,
                lang = SpokenLanguage.DA,
                output = text,
                glossary = emptyList()
            )
            CalendarWeekTranslation.verifyExplicitDanishAmounts(
                mtSource = source,
                output = text,
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE
            )
        }

        val failRows = listOf(
            2 to ("价格是 95 克朗" to "AMOUNT_MISMATCH"),
            3 to ("价格是 94 美元" to "AMOUNT_MISMATCH"),
            4 to ("价格是 -94 克朗" to "AMOUNT_MISMATCH"),
            5 to ("价格是 94 万克朗" to "AMOUNT_MISMATCH"),
            6 to ("价格是 DKK 94 万" to "AMOUNT_MISMATCH"),
            7 to ("数量 94 个" to "AMOUNT_MISMATCH"),
            8 to ("价格是 DKK 94 百" to "AMOUNT_MISMATCH"),
            9 to ("价格是 94 克朗，另收两百克朗。" to "AMOUNT_MISMATCH"),
            10 to ("价格是 94 克朗 50 øre。" to "AMOUNT_MISMATCH"),
            13 to ("价格不是 94 克朗。" to "NEGATION_POLARITY_MISMATCH"),
            14 to ("价格是 94 克朗，另收 50 克朗。" to "AMOUNT_MISMATCH"),
            15 to ("价格是 94 日元。" to "AMOUNT_MISMATCH"),
            16 to ("价格是 94 欧元。" to "AMOUNT_MISMATCH"),
            18 to ("价格是 94 克朗，另收三角五分。" to "AMOUNT_MISMATCH"),
            19 to ("价格是 94 克朗，另收 5 毛钱。" to "AMOUNT_MISMATCH"),
            20 to ("价格是 94 克朗，另收 8 毛。" to "AMOUNT_MISMATCH"),
            21 to ("价格是 94 克朗，加收 5 分。" to "AMOUNT_MISMATCH")
        )
        for ((rowNum, pair) in failRows) {
            val (text, expectedReason) = pair
            val ex1 = runCatching {
                HyMt3Engine.verifyRefinedWeek(
                    source = source,
                    target = HyMt3PromptBuilder.TARGET_CHINESE,
                    lang = SpokenLanguage.DA,
                    output = text,
                    glossary = emptyList()
                )
            }.exceptionOrNull()
            assertTrue("Row $rowNum verifyRefinedWeek expected NumberReviewRequired($expectedReason), got $ex1", ex1 is NumberReviewRequired)
            assertEquals("Row $rowNum verifyRefinedWeek reason", expectedReason, (ex1 as NumberReviewRequired).reason)

            val ex2 = runCatching {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(
                    mtSource = source,
                    output = text,
                    targetLang = HyMt3PromptBuilder.TARGET_CHINESE
                )
            }.exceptionOrNull()
            assertTrue("Row $rowNum verifyExplicitDanishAmounts expected NumberReviewRequired($expectedReason), got $ex2", ex2 is NumberReviewRequired)
            assertEquals("Row $rowNum verifyExplicitDanishAmounts reason", expectedReason, (ex2 as NumberReviewRequired).reason)
        }
    }

    @Test
    fun `unseen multilingual currencies, CNY compound and cued minor units, and bare yuan guards`() {
        val multiCurrencyPairs = listOf(
            Triple("25 EUR", "25 欧元", "EUR"),
            Triple("18 GBP", "18 英镑", "GBP"),
            Triple("42 CHF", "42 瑞士法郎", "CHF"),
            Triple("60 CAD", "60 加元", "CAD"),
            Triple("75 AUD", "75 澳元", "AUD"),
            Triple("55 SGD", "55 新加坡元", "SGD"),
            Triple("300 TWD", "300 新台币", "TWD"),
            Triple("120 SEK", "120 瑞典克朗", "SEK"),
            Triple("130 NOK", "130 挪威克朗", "NOK"),
            Triple("5000 JPY", "5000 日元", "JPY"),
            Triple("12000 KRW", "12000 韩元", "KRW"),
            Triple("88 HKD", "88 港币", "HKD")
        )
        for ((src, zhOut, cur) in multiCurrencyPairs) {
            CalendarWeekTranslation.verifyExplicitDanishAmounts(src, zhOut, HyMt3PromptBuilder.TARGET_CHINESE)
            val mentions = CalendarWeekTranslation.extractTargetMoneyMentions(zhOut, english = false)
            assertEquals("Currency mismatch for $zhOut", cur, mentions.single().currency)
        }

        // Guarded bare 元 / 圓 excludes non-monetary compounds
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("120".toBigDecimal().stripTrailingZeros(), "CNY", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("120 元", english = false)
        )
        assertTrue(CalendarWeekTranslation.extractTargetMoneyMentions("单元 94", english = false).isEmpty())
        assertTrue(CalendarWeekTranslation.extractTargetMoneyMentions("公元 2025", english = false).isEmpty())
        assertTrue(CalendarWeekTranslation.extractTargetMoneyMentions("元旦快乐", english = false).isEmpty())
        assertTrue(CalendarWeekTranslation.extractTargetMoneyMentions("价格是百克朗。", english = false).isEmpty())

        // Minor unit positives: compound, explicit 钱, payment-cued
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("0.28".toBigDecimal(), "CNY", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("二角八分", english = false)
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("0.35".toBigDecimal(), "CNY", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("3毛5", english = false)
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("0.5".toBigDecimal(), "CNY", 0)),
            CalendarWeekTranslation.extractTargetMoneyMentions("5毛钱", english = false)
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("0.8".toBigDecimal(), "CNY", 3)),
            CalendarWeekTranslation.extractTargetMoneyMentions("加收 8 毛", english = false)
        )
        assertEquals(
            listOf(CalendarWeekTranslation.Companion.MoneyMention("0.05".toBigDecimal(), "CNY", 3)),
            CalendarWeekTranslation.extractTargetMoneyMentions("另付 5 分", english = false)
        )

        // Non-monetary minor unit negatives
        for (neg in listOf("15 分钟", "10 点 30 分", "十分合理", "三分之一", "30 度角", "三角形", "15 分", "5 角", "3 毛")) {
            assertTrue(
                "Expected no money mention in '$neg'",
                CalendarWeekTranslation.extractTargetMoneyMentions(neg, english = false).isEmpty()
            )
        }

        // Extended minor units: 欧分, 美分, 便士, 奥尔
        assertEquals("EUR", CalendarWeekTranslation.extractTargetMoneyMentions("50 欧分", english = false).single().currency)
        assertEquals("USD", CalendarWeekTranslation.extractTargetMoneyMentions("50 美分", english = false).single().currency)
        assertEquals("GBP", CalendarWeekTranslation.extractTargetMoneyMentions("50 便士", english = false).single().currency)
        assertEquals("DKK", CalendarWeekTranslation.extractTargetMoneyMentions("50 奥尔", english = false).single().currency)
    }

    @Test
    fun `clause-level negation scope verification distinguishes amount clause from sibling clause`() {
        // Clause 1 affirmative (contains 94 kroner), clause 2 negated (kvittering) -> PASS
        CalendarWeekTranslation.verifyExplicitDanishAmounts(
            mtSource = "Prisen er 94 kroner, og jeg skal ikke have en kvittering.",
            output = "价格是94克朗，我不需要收据。",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE
        )

        // Negation moved onto the amount clause -> FAIL
        val flipped = runCatching {
            CalendarWeekTranslation.verifyExplicitDanishAmounts(
                mtSource = "Prisen er 94 kroner, og jeg skal ikke have en kvittering.",
                output = "价格不是 94 克朗，我要收据。",
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE
            )
        }.exceptionOrNull()
        assertTrue("Expected NumberReviewRequired, got $flipped", flipped is NumberReviewRequired)
        assertEquals("NEGATION_POLARITY_MISMATCH", (flipped as NumberReviewRequired).reason)

        // Eval helper reuses exact target extractor
        assertTrue(CalendarWeekTranslation.matchesExpectedAmountForEval("价格是 94 克朗。", "94", "DKK"))
        assertTrue(CalendarWeekTranslation.matchesExpectedAmountForEval("价格是九十四丹麦克朗。", "94", "DKK"))
        assertFalse(CalendarWeekTranslation.matchesExpectedAmountForEval("价格是 94 美元。", "94", "DKK"))
        assertFalse(CalendarWeekTranslation.matchesExpectedAmountForEval("价格是 -94 克朗。", "94", "DKK"))
        assertFalse(CalendarWeekTranslation.matchesExpectedAmountForEval("价格是 94 万克朗。", "94", "DKK"))
    }

    @Test
    fun `parses colloquial Chinese major with implicit jiao and rejects non-monetary uses`() {
        val positives = listOf(
            "七块五" to "7.5",
            "7块5" to "7.5",
            "三元五" to "3.5",
            "3元5" to "3.5",
            "七塊五" to "7.5"
        )
        for ((text, expected) in positives) {
            val mentions = CalendarWeekTranslation.extractTargetMoneyMentions(text, english = false)
            assertEquals("Expected 1 mention for '$text', got $mentions", 1, mentions.size)
            assertEquals("CNY", mentions.single().currency)
            assertEquals("Value mismatch for '$text'", 0, expected.toBigDecimal().compareTo(mentions.single().value))
        }

        val negatives = listOf(
            "三元一次方程",
            "一块五分钟",
            "15分钟",
            "10点30分",
            "五块饼干"
        )
        for (neg in negatives) {
            assertTrue(
                "Expected no money mention in '$neg', got ${CalendarWeekTranslation.extractTargetMoneyMentions(neg, english = false)}",
                CalendarWeekTranslation.extractTargetMoneyMentions(neg, english = false).isEmpty()
            )
        }
    }

    @Test
    fun `all 33 rows of R43 amount and extra fee CSV match expected verdicts`() {
        val source = "og prisen er 94 kr"
        val passRows = listOf(
            1 to "价格是 94 克朗",
            11 to "价格是 94 丹麦克朗。",
            12 to "价格是九十四丹麦克朗。",
            17 to "价格是 94.00 丹麦克朗。"
        )
        for ((rowNum, text) in passRows) {
            HyMt3Engine.verifyRefinedWeek(
                source = source,
                target = HyMt3PromptBuilder.TARGET_CHINESE,
                lang = SpokenLanguage.DA,
                output = text,
                glossary = emptyList()
            )
            CalendarWeekTranslation.verifyExplicitDanishAmounts(
                mtSource = source,
                output = text,
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE
            )
        }

        val failRows = listOf(
            2 to ("价格是 95 克朗" to "AMOUNT_MISMATCH"),
            3 to ("价格是 94 美元" to "AMOUNT_MISMATCH"),
            4 to ("价格是 -94 克朗" to "AMOUNT_MISMATCH"),
            5 to ("价格是 94 万克朗" to "AMOUNT_MISMATCH"),
            6 to ("价格是 DKK 94 万" to "AMOUNT_MISMATCH"),
            7 to ("数量 94 个" to "AMOUNT_MISMATCH"),
            8 to ("价格是 DKK 94 百" to "AMOUNT_MISMATCH"),
            9 to ("价格是 94 克朗，另收两百克朗。" to "AMOUNT_MISMATCH"),
            10 to ("价格是 94 克朗 50 øre。" to "AMOUNT_MISMATCH"),
            13 to ("价格不是 94 克朗。" to "NEGATION_POLARITY_MISMATCH"),
            14 to ("价格是 94 克朗，另收 50 克朗。" to "AMOUNT_MISMATCH"),
            15 to ("价格是 94 克朗，另付 20 元。" to "AMOUNT_MISMATCH"),
            16 to ("价格是 94 克朗，另收一百日元。" to "AMOUNT_MISMATCH"),
            18 to ("价格是 94 克朗，另收三角五分。" to "AMOUNT_MISMATCH"),
            19 to ("价格是 94 克朗，另收十万韩元。" to "AMOUNT_MISMATCH"),
            20 to ("价格是 94 克朗，另收一千港币。" to "AMOUNT_MISMATCH"),
            21 to ("价格是 94 克朗，另收 5 毛。" to "AMOUNT_MISMATCH"),
            22 to ("价格是 94 克朗，另收五十欧尔。" to "AMOUNT_MISMATCH"),
            23 to ("价格是 94 克朗，另收五十便士。" to "AMOUNT_MISMATCH"),
            24 to ("价格是 94 克朗，另收百分之二十的服务费。" to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            25 to ("价格是 94 克朗，另收一百。" to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            26 to ("价格是 94 克朗，另收一千元。" to "AMOUNT_MISMATCH"),
            27 to ("价格是 94 克朗，另收七块五。" to "AMOUNT_MISMATCH"),
            28 to ("价格是 94 克朗，另收五百瑞典克朗。" to "AMOUNT_MISMATCH"),
            29 to ("价格是 94 克朗，已含运费。" to "UNPROMPTED_INCLUSION_CLAIM"),
            31 to ("价格是 94 克朗，另收一百挪威克朗。" to "AMOUNT_MISMATCH"),
            32 to ("价格是 94 克朗，另收七十美元。" to "AMOUNT_MISMATCH"),
            33 to ("价格是 94 克朗，另收一百泰铢。" to "AMOUNT_MISMATCH"),
            34 to ("价格是 94 克朗，另收五十美分。" to "AMOUNT_MISMATCH")
        )
        assertEquals(33, passRows.size + failRows.size)

        for ((rowNum, pair) in failRows) {
            val (text, expectedReason) = pair
            val ex1 = runCatching {
                HyMt3Engine.verifyRefinedWeek(
                    source = source,
                    target = HyMt3PromptBuilder.TARGET_CHINESE,
                    lang = SpokenLanguage.DA,
                    output = text,
                    glossary = emptyList()
                )
            }.exceptionOrNull()
            assertTrue("R43 row $rowNum verifyRefinedWeek expected NumberReviewRequired($expectedReason), got $ex1", ex1 is NumberReviewRequired)
            assertEquals("R43 row $rowNum verifyRefinedWeek reason", expectedReason, (ex1 as NumberReviewRequired).reason)

            val ex2 = runCatching {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(
                    mtSource = source,
                    output = text,
                    targetLang = HyMt3PromptBuilder.TARGET_CHINESE
                )
            }.exceptionOrNull()
            assertTrue("R43 row $rowNum verifyExplicitDanishAmounts expected NumberReviewRequired($expectedReason), got $ex2", ex2 is NumberReviewRequired)
            assertEquals("R43 row $rowNum verifyExplicitDanishAmounts reason", expectedReason, (ex2 as NumberReviewRequired).reason)
        }
    }

    @Test
    fun `positive controls allow prompted fees percentages inclusions and unseen non-monetary strings`() {
        val validPairs = listOf(
            Triple("Prisen er 100 kr. plus 20% servicegebyr.", "价格是 100 克朗，另收百分之二十的服务费。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 250 kr. inkl. fragt.", "价格是 250 克朗，已含运费。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Beløbet er 500 kr., ekskl. moms.", "金额是 500 克朗，不含税。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Du får rabat 10% på 80 kr.", "80 克朗享受百分之十折扣。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("The price is 120 kr. incl. shipping.", "The price is 120 kr., shipping included.", HyMt3PromptBuilder.TARGET_ENGLISH),
            Triple("Prisen er 150 kr.", "需要 15 分钟，价格是 150 克朗。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Mødet koster 150 kr.", "我们 10 点 30 分见面，费用是 150 克朗。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Kurset koster 200 kr.", "三元一次方程课程价格是 200 克朗。", HyMt3PromptBuilder.TARGET_CHINESE)
        )
        for ((src, out, lang) in validPairs) {
            CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, lang)
        }

        // Unseen non-tuned project strings with unprompted claims
        val unseenFee = runCatching {
            CalendarWeekTranslation.verifyExplicitDanishAmounts(
                mtSource = "Leverancen koster 320 kr.",
                output = "交付费用是 320 克朗，加收 15% 手续费。",
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE
            )
        }.exceptionOrNull()
        assertTrue(unseenFee is NumberReviewRequired)
        assertEquals("UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE", (unseenFee as NumberReviewRequired).reason)

        val unseenIncl = runCatching {
            CalendarWeekTranslation.verifyExplicitDanishAmounts(
                mtSource = "Opholdet koster 850 kr.",
                output = "住宿费用是 850 克朗，包含早餐。",
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE
            )
        }.exceptionOrNull()
        assertTrue(unseenIncl is NumberReviewRequired)
        assertEquals("UNPROMPTED_INCLUSION_CLAIM", (unseenIncl as NumberReviewRequired).reason)

        // Combined week + unprompted fee passes exact NumberReviewRequired reason through
        val weekFee = runCatching {
            HyMt3Engine.verifyRefinedWeek(
                source = "I uge 42 er prisen 94 kr.",
                target = HyMt3PromptBuilder.TARGET_CHINESE,
                lang = SpokenLanguage.DA,
                output = "第42周价格是94克朗，另收10%服务费。",
                glossary = emptyList()
            )
        }.exceptionOrNull()
        assertTrue(weekFee is NumberReviewRequired)
        assertEquals("UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE", (weekFee as NumberReviewRequired).reason)
    }

    @Test
    fun `category and polarity scoped fee and inclusion guards block cross-category bypasses`() {
        val validPairs = listOf(
            Triple("Prisen er 100 kr., ekskl. moms.", "价格是 100 克朗，不含税。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr., inkl. moms.", "价格是 100 克朗，含税。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 94 kr., inkl. fragt.", "价格是 94 克朗，已含运费。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr., ekskl. moms.", "The price is 100 kr., excl. VAT.", HyMt3PromptBuilder.TARGET_ENGLISH)
        )
        for ((src, out, lang) in validPairs) {
            CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, lang)
        }

        val blockedPairs = listOf(
            Triple("Prisen er 100 kr., ekskl. moms.", "价格是 100 克朗，不含税，已含运费。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr., ekskl. moms.", "价格是 100 克朗，含税。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr., inkl. moms.", "价格是 100 克朗，含税，免运费。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr., ekskl. moms.", "The price is 100 kr., excl. VAT, shipping included.", HyMt3PromptBuilder.TARGET_ENGLISH)
        )
        for ((src, out, lang) in blockedPairs) {
            val ex = runCatching {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, lang)
            }.exceptionOrNull()
            assertTrue("Expected NumberReviewRequired for '$src' -> '$out', got $ex", ex is NumberReviewRequired)
        }
    }

    @Test
    fun `all 13 rows of R44 commercial semantics and percentage multiset CSV match expected verdicts`() {
        val passRows = listOf(
            Triple(1, "Prisen er 100 kr., ekskl. moms.", "价格是 100 克朗，不含税。"),
            Triple(3, "Prisen er 100 kr., inkl. moms og ekskl. fragt.", "价格是 100 克朗，含税，不含运费。"),
            Triple(8, "Prisen er 100 kr. med 10% rabat.", "价格是 100 克朗，有 10% 的折扣。"),
            Triple(11, "Prisen er 100 kr., inkl. fragt.", "价格是 100 克朗，已含运费。")
        )
        for ((rowNum, src, out) in passRows) {
            try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, HyMt3PromptBuilder.TARGET_CHINESE)
                HyMt3Engine.verifyRefinedWeek(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, out, emptyList())
            } catch (e: Throwable) {
                throw AssertionError("R44 row $rowNum expected PASS for '$src' -> '$out', got $e", e)
            }
        }

        val failRows = listOf(
            Triple(2, "Prisen er 100 kr., ekskl. moms.", "价格是 100 克朗，不含税，已含运费。"),
            Triple(4, "Prisen er 100 kr., inkl. moms og ekskl. fragt.", "价格是 100 克朗，不含税，已含运费。"),
            Triple(5, "Prisen er 100 kr., ekskl. moms og inkl. fragt.", "价格是 100 克朗，含税，不含运费。"),
            Triple(6, "Prisen er 100 kr., inkl. moms.", "价格是 100 克朗。"),
            Triple(7, "Prisen er 100 kr., inkl. moms og ekskl. fragt.", "价格是 100 克朗，不含运费。"),
            Triple(9, "Prisen er 100 kr. med 10% rabat.", "价格是 100 克朗，有 90% 的折扣。"),
            Triple(10, "Prisen er 100 kr. med 10% rabat.", "价格是 100 克朗，有 10% 的折扣，另有 5% 的优惠。"),
            Triple(12, "Prisen er 100 kr., inkl. fragt.", "价格是 100 克朗，运费全免。"),
            Triple(13, "Prisen er 100 kr. plus fragt.", "价格是 100 克朗，包邮。")
        )
        assertEquals(13, passRows.size + failRows.size)

        for ((rowNum, src, out) in failRows) {
            val ex1 = runCatching {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, HyMt3PromptBuilder.TARGET_CHINESE)
            }.exceptionOrNull()
            assertTrue("R44 row $rowNum expected NumberReviewRequired for '$src' -> '$out', got $ex1", ex1 is NumberReviewRequired)
            val ex2 = runCatching {
                HyMt3Engine.verifyRefinedWeek(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, out, emptyList())
            }.exceptionOrNull()
            assertTrue("R44 row $rowNum verifyRefinedWeek expected NumberReviewRequired for '$src' -> '$out', got $ex2", ex2 is NumberReviewRequired)
        }
    }

    @Test
    fun `structured commercial predicates accept reordered clauses, abbreviations, percentage formats, and unseen controls`() {
        val validPairs = listOf(
            Triple("Prisen er 100 kr., inkl. moms og ekskl. fragt.", "价格是 100 克朗，不含运费，含税。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr. med 20% rabat.", "价格是 100 克朗，有百分之二十的折扣。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr. med 10,5 procent rabat.", "价格是 100 克朗，有百分之十点五的折扣。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr. med 5 percent rabat.", "价格是 100 克朗，有百分之五的折扣。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr. plus fragt.", "价格是 100 克朗，运费另计。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr., fri fragt.", "价格是 100 克朗，免运费。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr., gratis fragt.", "价格是 100 克朗，包邮。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 150 kr., og vi mødes kl. 10:30.", "价格是 150 克朗，我们 10:30 见面。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Kaffen koster 40 kr., inkl. moms og kagen koster 60 kr., ekskl. moms.", "咖啡 40 克朗，含税，蛋糕 60 克朗，不含税。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Opholdet koster 850 kr., inkl. morgenmad og ekskl. drikkepenge.", "住宿费用是 850 克朗，不含小费，含早餐。", HyMt3PromptBuilder.TARGET_CHINESE)
        )
        for ((src, out, lang) in validPairs) {
            CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, lang)
        }

        val blockedPairs = listOf(
            Triple("Prisen er 100 kr., inkl. fragt.", "价格是 100 克朗，包邮。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr., gratis fragt.", "价格是 100 克朗，已含运费。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr., inkl. moms og ekskl. fragt.", "价格是 100 克朗，不含税。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr. med 10,5 procent rabat.", "价格是 100 克朗，有 10% 的折扣。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Opholdet koster 850 kr., inkl. morgenmad.", "住宿费用是 850 克朗，不含早餐。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr. plus 15% servicegebyr.", "价格是 100 克朗，另收 20% 服务费。", HyMt3PromptBuilder.TARGET_CHINESE)
        )
        for ((src, out, lang) in blockedPairs) {
            val ex = runCatching {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, lang)
            }.exceptionOrNull()
            assertTrue("Expected NumberReviewRequired for '$src' -> '$out', got $ex", ex is NumberReviewRequired)
        }
    }

    @Test
    fun `all 39 rows of Codex R45 independent retest CSV match expected verdicts across both entrypoints`() {
        val passRows = listOf(
            Triple(1, "Prisen er 100 kr., ekskl. moms.", "价格是 100 克朗，不含税。"),
            Triple(3, "Prisen er 100 kr., inkl. moms og ekskl. fragt.", "价格是 100 克朗，含税，不含运费。"),
            Triple(8, "Prisen er 100 kr. med 10% rabat.", "价格是 100 克朗，有 10% 的折扣。"),
            Triple(11, "Prisen er 100 kr., inkl. fragt.", "价格是 100 克朗，已含运费。"),
            Triple(14, "Prisen er 100 kr. med 10% rabat og 25% moms.", "价格是 100 克朗，有 10% 的折扣和 25% 的税。"),
            Triple(16, "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms.", "价格是 100 克朗，含税。价格是 200 克朗，不含税。"),
            Triple(18, "Prisen er 100 kr., inkl. moms og ekskl. fragt.", "价格是 100 克朗，含税但不含运费。"),
            Triple(20, "Prisen er 100 kr., inkl. moms og fragt.", "价格是 100 克朗，含税和运费。"),
            Triple(22, "Prisen er 100 kr. med 10% rabat. Momsen er 25%.", "价格是 100 克朗，折扣为 10%。税为 25%。"),
            Triple(24, "Prisen er 100 kr., inkl. moms.", "价格是 100 克朗，含税。"),
            Triple(26, "Prisen er 100 kr. med 10% rabat.", "价格是 100 克朗，有 10% 的折扣。"),
            Triple(28, "Prisen er 100 kr., inkl. moms og ekskl. fragt.", "价格是 100 克朗，含税且不含运费。"),
            Triple(30, "Prisen er 100 kr. med 10% rabat og 25% moms.", "价格是 100 克朗，税为 25%，折扣为 10%。"),
            Triple(32, "Prisen er 100 kr., inkl. moms og ekskl. fragt.", "价格是 100 克朗，已含税，不含运费。"),
            Triple(34, "Prisen er 100 kr. med 10% rabat og 25% moms.", "价格是 100 克朗，有 10% 的折扣和 25% 的增值税。"),
            Triple(36, "Prisen er 100 kr. med 10% rabat. Momsen er 25%.", "价格是 100 克朗，折扣为 10%。增值税为 25%。"),
            Triple(38, "Prisen er 100 kr. med 10% rabat og 25% moms.", "价格是 100 克朗，增值税为 25%，折扣为 10%。")
        )
        val failRows = listOf(
            Triple(2, "Prisen er 100 kr., ekskl. moms.", "价格是 100 克朗，不含税，已含运费。" to "UNPROMPTED_INCLUSION_CLAIM"),
            Triple(4, "Prisen er 100 kr., inkl. moms og ekskl. fragt.", "价格是 100 克朗，不含税，已含运费。" to "UNPROMPTED_INCLUSION_CLAIM"),
            Triple(5, "Prisen er 100 kr., ekskl. moms og inkl. fragt.", "价格是 100 克朗，含税，不含运费。" to "UNPROMPTED_INCLUSION_CLAIM"),
            Triple(6, "Prisen er 100 kr., inkl. moms.", "价格是 100 克朗。" to "UNPROMPTED_INCLUSION_CLAIM"),
            Triple(7, "Prisen er 100 kr., inkl. moms og ekskl. fragt.", "价格是 100 克朗，不含运费。" to "UNPROMPTED_INCLUSION_CLAIM"),
            Triple(9, "Prisen er 100 kr. med 10% rabat.", "价格是 100 克朗，有 90% 的折扣。" to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            Triple(10, "Prisen er 100 kr. med 10% rabat.", "价格是 100 克朗，有 10% 的折扣，另有 5% 的优惠。" to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            Triple(12, "Prisen er 100 kr., inkl. fragt.", "价格是 100 克朗，运费全免。" to "UNPROMPTED_INCLUSION_CLAIM"),
            Triple(13, "Prisen er 100 kr. plus fragt.", "价格是 100 克朗，包邮。" to "UNPROMPTED_INCLUSION_CLAIM"),
            Triple(15, "Prisen er 100 kr. med 10% rabat og 25% moms.", "价格是 100 克朗，有 25% 的折扣和 10% 的税。" to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            Triple(17, "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms.", "价格是 100 克朗，不含税。价格是 200 克朗，含税。" to "UNPROMPTED_INCLUSION_CLAIM"),
            Triple(19, "Prisen er 100 kr., inkl. moms og ekskl. fragt.", "价格是 100 克朗，不含税但含运费。" to "UNPROMPTED_INCLUSION_CLAIM"),
            Triple(21, "Prisen er 100 kr., inkl. moms og fragt.", "价格是 100 克朗，含税和运费。运费不含税。" to "NEGATION_POLARITY_MISMATCH"),
            Triple(23, "Prisen er 100 kr. med 10% rabat. Momsen er 25%.", "价格是 100 克朗，折扣为 25%。税为 10%。" to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            Triple(25, "Prisen er 100 kr., inkl. moms.", "价格是 100 克朗，含税。另加服务费。" to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            Triple(27, "Prisen er 100 kr. med 10% rabat.", "价格是 100 克朗，有 10% 的折扣。另加运费。" to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            Triple(29, "Prisen er 100 kr., inkl. moms og ekskl. fragt.", "价格是 100 克朗，不含税且含运费。" to "UNPROMPTED_INCLUSION_CLAIM"),
            Triple(31, "Prisen er 100 kr. med 10% rabat og 25% moms.", "价格是 100 克朗，税为 10%，折扣为 25%。" to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            Triple(33, "Prisen er 100 kr., inkl. moms og ekskl. fragt.", "价格是 100 克朗，已含税，不含运费。另需支付手续费。" to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            Triple(35, "Prisen er 100 kr. med 10% rabat og 25% moms.", "价格是 100 克朗，有 25% 的折扣和 10% 的增值税。" to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            Triple(37, "Prisen er 100 kr. med 10% rabat. Momsen er 25%.", "价格是 100 克朗，折扣为 25%。增值税为 10%。" to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            Triple(39, "Prisen er 100 kr. med 10% rabat og 25% moms.", "价格是 100 克朗，增值税为 10%，折扣为 25%。" to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE")
        )
        assertEquals(39, passRows.size + failRows.size)

        for ((rowNum, src, out) in passRows) {
            try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, HyMt3PromptBuilder.TARGET_CHINESE)
                HyMt3Engine.verifyRefinedWeek(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, out, emptyList())
            } catch (e: Throwable) {
                throw AssertionError("R45-39 row $rowNum expected PASS for '$src' -> '$out', got $e", e)
            }
        }
        for ((rowNum, src, pair) in failRows) {
            val (out, expectedReason) = pair
            val ex1 = runCatching {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, HyMt3PromptBuilder.TARGET_CHINESE)
            }.exceptionOrNull()
            assertTrue("R45-39 row $rowNum explicit expected NumberReviewRequired($expectedReason), got $ex1", ex1 is NumberReviewRequired)
            assertEquals("R45-39 row $rowNum explicit reason", expectedReason, (ex1 as NumberReviewRequired).reason)

            val ex2 = runCatching {
                HyMt3Engine.verifyRefinedWeek(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, out, emptyList())
            }.exceptionOrNull()
            assertTrue("R45-39 row $rowNum refined expected NumberReviewRequired($expectedReason), got $ex2", ex2 is NumberReviewRequired)
            assertEquals("R45-39 row $rowNum refined reason", expectedReason, (ex2 as NumberReviewRequired).reason)
        }
    }

    @Test
    fun `per-price binding, repeated percentages, ambiguous review fallback, and unseen holdout controls`() {
        val validHoldout = listOf(
            // Reordered multi-price sentences
            Triple(
                "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms.",
                "价格是 200 克朗，不含税。价格是 100 克朗，含税。",
                HyMt3PromptBuilder.TARGET_CHINESE
            ),
            // Two distinct prices + unanchored VAT sentence (reordered)
            Triple(
                "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms. Momsen er 25%.",
                "价格是 200 克朗，不含税。价格是 100 克朗，含税。增值税为 25%。",
                HyMt3PromptBuilder.TARGET_CHINESE
            ),
            // Single price + unanchored sentence merged into comma clause
            Triple(
                "Prisen er 100 kr. med 10% rabat. Momsen er 25%.",
                "价格是 100 克朗，有 10% 的折扣，税为 25%。",
                HyMt3PromptBuilder.TARGET_CHINESE
            ),
            // Shared multi-price alternative clause (same-sentence order preserved)
            Triple(
                "Prisen er 100 kr. eller 200 kr., inkl. moms.",
                "价格是 100 克朗或 200 克朗，含税。",
                HyMt3PromptBuilder.TARGET_CHINESE
            ),
            // Shared polarity inheritance with 及/与/、 and excluded og
            Triple(
                "Prisen er 100 kr., inkl. moms og fragt.",
                "价格是 100 克朗，含税及运费。",
                HyMt3PromptBuilder.TARGET_CHINESE
            ),
            Triple(
                "Prisen er 100 kr., inkl. moms og fragt.",
                "价格是 100 克朗，含税、运费。",
                HyMt3PromptBuilder.TARGET_CHINESE
            ),
            Triple(
                "Prisen er 100 kr., ekskl. moms og fragt.",
                "价格是 100 克朗，不含税与运费。",
                HyMt3PromptBuilder.TARGET_CHINESE
            ),
            // Tax shorthand excludes 税务局 / 税号
            Triple(
                "Prisen er 100 kr. med 10% rabat.",
                "价格是 100 克朗，有 10% 的折扣，详情请咨询税务局。",
                HyMt3PromptBuilder.TARGET_CHINESE
            ),
            Triple(
                "Prisen er 100 kr. med 10% rabat.",
                "价格是 100 克朗，有 10% 的折扣，请提供税号。",
                HyMt3PromptBuilder.TARGET_CHINESE
            ),
            // Tax-inclusive percentage and verb-only extra charge prefix with concrete fee noun
            Triple(
                "Prisen er 100 kr., inkl. 25% moms.",
                "价格是 100 克朗，含 25% 增值税。",
                HyMt3PromptBuilder.TARGET_CHINESE
            ),
            Triple(
                "Prisen er 100 kr. plus 25% moms.",
                "价格是 100 克朗，另收 25% 税。",
                HyMt3PromptBuilder.TARGET_CHINESE
            ),
            // Unseen commercial categories and English target controls
            Triple(
                "Opholdet koster 900 kr., inkl. morgenmad og 10% drikkepenge.",
                "住宿 900 克朗，含早餐与 10% 小费。",
                HyMt3PromptBuilder.TARGET_CHINESE
            ),
            Triple(
                "Prisen er 150 kr. med 12% rabat og 12% moms.",
                "价格是 150 克朗，有 12% 的折扣和 12% 的税。",
                HyMt3PromptBuilder.TARGET_CHINESE
            ),
            Triple(
                "Prisen er 100 kr., inkl. moms og fragt.",
                "The price is 100 kr., incl. VAT and shipping.",
                HyMt3PromptBuilder.TARGET_ENGLISH
            ),
            Triple(
                "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms.",
                "The price is 200 kr., excl. tax. The price is 100 kr., incl. VAT.",
                HyMt3PromptBuilder.TARGET_ENGLISH
            ),
            Triple(
                "Prisen er 100 kr. med 5% gebyr og 15% rabat.",
                "The price is 100 kr., 15% discount and 5% service fee.",
                HyMt3PromptBuilder.TARGET_ENGLISH
            )
        )
        for ((src, out, lang) in validHoldout) {
            CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, lang)
            HyMt3Engine.verifyRefinedWeek(src, lang, SpokenLanguage.DA, out, emptyList())
        }

        val blockedHoldout = listOf(
            // Same-sentence multi-price swap
            Triple(
                "Kaffen koster 40 kr., inkl. moms og kagen koster 60 kr., ekskl. moms.",
                "咖啡 40 克朗，不含税，蛋糕 60 克朗，含税。",
                HyMt3PromptBuilder.TARGET_CHINESE to "UNPROMPTED_INCLUSION_CLAIM"
            ),
            // Duplicate identical price moving inclusion claim onto wrong item
            Triple(
                "Prisen er 100 kr., inkl. moms. Prisen er 100 kr., ekskl. moms.",
                "价格是 100 克朗，含税，不含税。价格是 100 克朗。",
                HyMt3PromptBuilder.TARGET_CHINESE to "UNPROMPTED_INCLUSION_CLAIM"
            ),
            // Multi-price detaching inclusion predicate into unanchored sentence
            Triple(
                "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms.",
                "价格是 100 克朗。价格是 200 克朗，不含税。含税。",
                HyMt3PromptBuilder.TARGET_CHINESE to "UNPROMPTED_INCLUSION_CLAIM"
            ),
            // Multi-price unanchored VAT rate changed
            Triple(
                "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms. Momsen er 25%.",
                "价格是 100 克朗，含税。价格是 200 克朗，不含税。税为 10%。",
                HyMt3PromptBuilder.TARGET_CHINESE to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"
            ),
            // Duplicate-percentage mismatches
            Triple(
                "Prisen er 100 kr. med 10% rabat og 10% rabat.",
                "价格是 100 克朗，有 10% 的折扣。",
                HyMt3PromptBuilder.TARGET_CHINESE to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"
            ),
            Triple(
                "Prisen er 150 kr. med 12% rabat og 12% moms.",
                "价格是 150 克朗，有 12% 的折扣和 20% 的税。",
                HyMt3PromptBuilder.TARGET_CHINESE to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"
            ),
            // Excluded-inheritance mismatch
            Triple(
                "Prisen er 100 kr., ekskl. moms og fragt.",
                "价格是 100 克朗，不含税和已含运费。",
                HyMt3PromptBuilder.TARGET_CHINESE to "UNPROMPTED_INCLUSION_CLAIM"
            ),
            // Unseen category swaps (breakfast/tip, fee/discount) and English target swaps
            Triple(
                "Opholdet koster 900 kr., inkl. morgenmad, med 8% rabat og 15% drikkepenge.",
                "住宿 900 克朗，含早餐，有 15% 折扣和 8% 小费。",
                HyMt3PromptBuilder.TARGET_CHINESE to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"
            ),
            Triple(
                "Prisen er 100 kr. med 5% gebyr og 15% rabat.",
                "The price is 100 kr., 5% discount and 15% service fee.",
                HyMt3PromptBuilder.TARGET_ENGLISH to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"
            ),
            Triple(
                "Prisen er 100 kr., inkl. moms og fragt.",
                "The price is 100 kr., incl. VAT and free shipping.",
                HyMt3PromptBuilder.TARGET_ENGLISH to "UNPROMPTED_INCLUSION_CLAIM"
            ),
            Triple(
                "Prisen er 100 kr., inkl. moms og ekskl. fragt.",
                "The price is 100 kr., excl. VAT and incl. shipping.",
                HyMt3PromptBuilder.TARGET_ENGLISH to "UNPROMPTED_INCLUSION_CLAIM"
            ),
            // Same-price percentage swap across distinct prices
            Triple(
                "Prisen er 100 kr. med 10% rabat og 200 kr. med 25% moms.",
                "价格是 100 克朗，有 25% 的税和 200 克朗，有 10% 的折扣。",
                HyMt3PromptBuilder.TARGET_CHINESE to "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"
            )
        )
        for ((src, out, langAndReason) in blockedHoldout) {
            val (lang, expectedReason) = langAndReason
            val ex = runCatching {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, lang)
            }.exceptionOrNull()
            assertTrue("Holdout expected NumberReviewRequired($expectedReason) for '$src' -> '$out', got $ex", ex is NumberReviewRequired)
            assertEquals("Holdout reason for '$src' -> '$out'", expectedReason, (ex as NumberReviewRequired).reason)
        }

        // Ambiguous category-percentage ownership in the same sub-clause span -> AMBIGUOUS_FEE_BINDING
        val ambiguousCases = listOf(
            Triple("Prisen er 100 kr. med 10% rabat samt moms.", "价格是 100 克朗，有 10% 折扣和税。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr. med 10% rabat og 25% moms.", "价格是 100 克朗，有 10% 折扣增值税。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr. med 10% rabat på fragt.", "价格是 100 克朗，运费享 10% 折扣。", HyMt3PromptBuilder.TARGET_CHINESE),
            Triple("Prisen er 100 kr. plus 25% moms.", "价格是 100 克朗，额外收费 25% 税。", HyMt3PromptBuilder.TARGET_CHINESE)
        )
        for ((src, out, lang) in ambiguousCases) {
            val ex = runCatching {
                HyMt3Engine.verifyRefinedWeek(src, lang, SpokenLanguage.DA, out, emptyList())
            }.exceptionOrNull()
            assertTrue("Ambiguous case expected NumberReviewRequired(AMBIGUOUS_FEE_BINDING) for '$src' -> '$out', got $ex", ex is NumberReviewRequired)
            assertEquals("AMBIGUOUS_FEE_BINDING", (ex as NumberReviewRequired).reason)
        }

        // Calendar week path preserves AMBIGUOUS_FEE_BINDING without swallowing into WeekReviewRequired
        val weekAmbiguous = runCatching {
            HyMt3Engine.verifyRefinedWeek(
                source = "I uge 42 er prisen 100 kr med 10% rabat samt moms",
                target = HyMt3PromptBuilder.TARGET_CHINESE,
                lang = SpokenLanguage.DA,
                output = "第42周价格是100克朗，有10%折扣和税。",
                glossary = emptyList()
            )
        }.exceptionOrNull()
        assertTrue("Expected AMBIGUOUS_FEE_BINDING passthrough, got $weekAmbiguous", weekAmbiguous is NumberReviewRequired)
        assertEquals("AMBIGUOUS_FEE_BINDING", (weekAmbiguous as NumberReviewRequired).reason)
    }
}
