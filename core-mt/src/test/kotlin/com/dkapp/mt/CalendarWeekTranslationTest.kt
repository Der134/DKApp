package com.dkapp.mt

import org.junit.Assert.assertEquals
import org.junit.Test

class CalendarWeekTranslationTest {

    @Test
    fun week42OriginalMistranslationsAreBlocked() {
        assertReview {
            HyMt3Engine.verifyRefinedWeek(MEETING_W42_WORDS, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, "14 号下午 3:30，我们在厄勒海峡大桥上集合，费用为 94 克朗。", GLOSSARY)
        }
        assertReview {
            HyMt3Engine.verifyRefinedWeek(MEETING_W42_WORDS, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, "4月24日03:30，我们在厄勒海峡大桥集合，费用为94克朗。", GLOSSARY)
        }
        assertReview {
            HyMt3Engine.verifyRefinedWeek(SIMPLE_W42_WORDS, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, "我们在 24 号见面。", emptyList())
        }
        assertReview {
            HyMt3Engine.verifyRefinedWeek(SIMPLE_W42_WORDS, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, "我们会在 24 号见面。", emptyList())
        }
    }

    @Test
    fun normalizedWeek42ChineseAndEnglishOutputsAreAccepted() {
        val expectedZh = "Vi mødes kl. 03:30 i 第42周 ved Øresundsbroen og prisen er 94 kroner."
        val expectedEn = "Vi mødes kl. 03:30 i week 42 ved Øresundsbroen og prisen er 94 kroner."

        assertEquals(
            expectedZh,
            HyMt3Engine.prepareMtSource(MEETING_W42_WORDS, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA)
        )
        assertEquals(
            expectedZh,
            HyMt3Engine.prepareMtSource(MEETING_W42_DIGITS, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA)
        )
        assertEquals(
            expectedEn,
            HyMt3Engine.prepareMtSource(MEETING_W42_WORDS, HyMt3PromptBuilder.TARGET_ENGLISH, SpokenLanguage.DA)
        )

        HyMt3Engine.verifyRefinedWeek(MEETING_W42_WORDS, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, "我们将于 03:30 在第 42 周在厄勒海峡大桥处集合，费用为 94 克朗。", GLOSSARY)
        HyMt3Engine.verifyRefinedWeek(MEETING_W42_WORDS, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, "我们将于 03:30 在第 42 周在厄勒海峡大桥集合，费用为 94 克朗。", GLOSSARY)
        HyMt3Engine.verifyRefinedWeek(SIMPLE_W42_WORDS, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, "我们在第 42 周见面。", emptyList())
        HyMt3Engine.verifyRefinedWeek(MEETING_W42_WORDS, HyMt3PromptBuilder.TARGET_ENGLISH, SpokenLanguage.DA, "We meet at 03:30 in Week 42 at the Øresund Bridge, and the price is 94 kroner.", GLOSSARY)
        HyMt3Engine.verifyRefinedWeek(MEETING_W42_WORDS, HyMt3PromptBuilder.TARGET_ENGLISH, SpokenLanguage.DA, "We meet at 03:30 in Week 42 at the Öresund Bridge, and the price is 94 kroner.", GLOSSARY)
    }

    @Test
    fun weekOneChineseNumeralEquivalentIsAccepted() {
        assertEquals(
            "Vi mødes kl. 03:30 i 第1周 ved Øresundsbroen og prisen er 94 kroner.",
            HyMt3Engine.prepareMtSource(MEETING_W01_WORDS, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA)
        )
        HyMt3Engine.verifyRefinedWeek(MEETING_W01_WORDS, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, "我们将于 03:30 在第 1 周在厄勒海峡大桥集合，费用为 94 克朗。", GLOSSARY)
        HyMt3Engine.verifyRefinedWeek(MEETING_W01_WORDS, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, "我们将于 03:30 在第一周在厄勒海峡大桥集合，费用为 94 克朗。", GLOSSARY)
    }

    @Test
    fun nonDanishSourceOrUnsupportedTargetIsUntouched() {
        val mistranslated = "4月24日03:30，我们在厄勒海峡大桥集合，费用为94克朗。"
        for (lang in listOf(SpokenLanguage.EN, SpokenLanguage.ZH, null)) {
            assertEquals(
                MEETING_W42_WORDS,
                HyMt3Engine.prepareMtSource(MEETING_W42_WORDS, HyMt3PromptBuilder.TARGET_CHINESE, lang)
            )
            HyMt3Engine.verifyRefinedWeek(MEETING_W42_WORDS, HyMt3PromptBuilder.TARGET_CHINESE, lang, mistranslated, GLOSSARY)
        }
        assertEquals(
            MEETING_W42_WORDS,
            HyMt3Engine.prepareMtSource(MEETING_W42_WORDS, HyMt3PromptBuilder.TARGET_DANISH, SpokenLanguage.DA)
        )
        HyMt3Engine.verifyRefinedWeek(MEETING_W42_WORDS, HyMt3PromptBuilder.TARGET_DANISH, SpokenLanguage.DA, mistranslated, GLOSSARY)
        HyMt3Engine.verifyRefinedWeek(MEETING_W42_WORDS, "法语", SpokenLanguage.DA, mistranslated, GLOSSARY)
    }

    @Test
    fun multipleWeeksAndSwappedWeekAmountAreBlocked() {
        val movedWeeks = "Vi flytter mødet fra uge 14 til uge 42."
        val twoWeeksAndAmounts = "I uge 42 betaler vi 94 kroner, og i uge 43 betaler vi 49 kroner."

        assertReview {
            HyMt3Engine.prepareMtSource(movedWeeks, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA)
        }
        assertReview {
            HyMt3Engine.verifyRefinedWeek(movedWeeks, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, "我们将会议从第 14 周改到第 42 周。", emptyList())
        }
        assertReview {
            HyMt3Engine.prepareMtSource(twoWeeksAndAmounts, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA)
        }
        assertReview {
            HyMt3Engine.verifyRefinedWeek(twoWeeksAndAmounts, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, "第 42 周我们支付 94 克朗，第 43 周我们支付 49 克朗。", emptyList())
        }
        assertReview {
            HyMt3Engine.verifyRefinedWeek(MEETING_W42_WORDS, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, "我们将于 03:30 在第 94 周在厄勒海峡大桥集合，费用为 42 克朗。", GLOSSARY)
        }
        assertReview {
            HyMt3Engine.verifyRefinedWeek(MEETING_W42_WORDS, HyMt3PromptBuilder.TARGET_ENGLISH, SpokenLanguage.DA, "We meet at 03:30 in Week 94 at the Øresund Bridge, and the price is 42 kroner.", GLOSSARY)
        }
    }

    @Test
    fun fabricatedDateAndTimeOfDayAreBlocked() {
        val invalidOutputs = listOf(
            HyMt3PromptBuilder.TARGET_CHINESE to "我们将于下午 03:30 在第 42 周在厄勒海峡大桥集合，费用为 94 克朗。",
            HyMt3PromptBuilder.TARGET_CHINESE to "我们将于十月 03:30 在第 42 周在厄勒海峡大桥集合，费用为 94 克朗。",
            HyMt3PromptBuilder.TARGET_ENGLISH to "We meet at 03:30 in the afternoon in Week 42 at the Øresund Bridge, and the price is 94 kroner.",
            HyMt3PromptBuilder.TARGET_ENGLISH to "We meet at 03:30 in October in Week 42 at the Øresund Bridge, and the price is 94 kroner.",
            HyMt3PromptBuilder.TARGET_ENGLISH to "We meet at 03:30 p.m. in Week 42 at the Øresund Bridge, and the price is 94 kroner."
        )
        for ((target, output) in invalidOutputs) {
            assertReview {
                HyMt3Engine.verifyRefinedWeek(MEETING_W42_WORDS, target, SpokenLanguage.DA, output, GLOSSARY)
            }
        }
    }

    @Test
    fun timeAmountAndBridgeErrorsAreBlocked() {
        val invalidOutputs = listOf(
            "我们将于 15:30 在第 42 周在厄勒海峡大桥集合，费用为 94 克朗。",
            "我们将于 03:30 在第 42 周在厄勒海峡大桥集合，费用为 49 克朗。",
            "我们将于 03:30 在第 42 周在厄勒海峡大桥集合，费用为 94。",
            "我们将于 03:30 在第 42 周在厄勒海峡桥集合，费用为 94 克朗。"
        )
        for (output in invalidOutputs) {
            assertReview {
                HyMt3Engine.verifyRefinedWeek(MEETING_W42_WORDS, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, output, GLOSSARY)
            }
        }
    }

    @Test
    fun verifyProjectBudgetAndProtectAmbiguousSources() {
        val sample = "Vi mødes klokken halv fire i uge 42 ved Øresundsbroen, budgettet er halvfems tusind kroner."
        for (amount in listOf("9 万", "90,000", "90000")) {
            HyMt3Engine.verifyRefinedWeek(sample, "中文", SpokenLanguage.DA,
                "第42周 03:30 在厄勒海峡大桥见面，预算为 $amount 克朗。", GLOSSARY)
        }
        assertReview {
            HyMt3Engine.verifyRefinedWeek(sample, "中文", SpokenLanguage.DA,
                "第42周 03:30 在厄勒海峡大桥见面，预算为 90 克朗。", GLOSSARY)
        }
        for (source in listOf("Vi ses ikke i uge 24.", "uge 53 i 2021", "uge 54", "Vi ses i uge 42 og uge 43.")) {
            assertReview { HyMt3Engine.prepareMtSource(source, "中文", SpokenLanguage.DA) }
        }
    }

    @Test
    fun onlyUnambiguousWeekExpressionsCanBeRephrased() {
        fun correct(source: String, out: String) =
            CalendarWeekTranslation.from(source, "中文", SpokenLanguage.DA)!!.canonicalOutput(out)
        val sample = "Vi mødes i uge halvtreds."
        assertEquals("我们将在第50周见面。", correct(sample, "我们将在 50 周见面。"))
        assertEquals("我们将在第33周见面。", correct("Vi mødes i uge treogtredive.", "我们将在第三十三个星期见面。"))
        for (out in listOf("我们将在 50 周后见面。", "在50周以内见面。", "我们在 5 周见面。", "在50周内交付。",
            "在50周见面，持续两周。", "在50周岁退休。", "在50周年纪念日。", "在50周末见面。",
            "在50周见面，费用是94克朗。", "在50周前付款。", "4月24日见面。", "50 周见面。")) {
            assertEquals(out, correct(sample, out))
        }
        assertReview { HyMt3Engine.prepareMtSource("Vi mødes i uge 50 og venter to uger.", "中文", SpokenLanguage.DA) }
        assertReview { HyMt3Engine.prepareMtSource("Vi mødes i uge 42 den 14. april.", "中文", SpokenLanguage.DA) }
        for (bad in listOf("在第42周后见面", "第42周以内", "在第42周见面，持续两周", "第42周礼拜一")) {
            assertReview { HyMt3Engine.verifyRefinedWeek(SIMPLE_W42_WORDS, "中文", SpokenLanguage.DA, bad, emptyList()) }
        }
        val thirtyThree = "Vi mødes i uge treogtredive."
        for (bad in listOf("第三十三个星期后", "第三十三个星期以内", "三十三个星期")) {
            assertEquals(bad, correct(thirtyThree, bad))
            assertReview { HyMt3Engine.verifyRefinedWeek(thirtyThree, "中文", SpokenLanguage.DA, bad, emptyList()) }
        }
    }

    @Test
    fun projectWeekControlsKeepDatesDurationsAndOtherNumbersSeparate() {
        val unrelated = listOf(
            "Mødet varer i to uger.", "Projektet tager 42 uger.", "Vi ses om en uge.", "Vi ses næste uge.",
            "Vi betaler 94 kroner om ugen.", "Vi ses den 14. april.", "Vi ses den 24. april klokken halv fire.",
            "Vi mødes i lokale 42.", "Bussen kører hvert 42. minut.", "Vi bestiller toogfyrre billetter.",
            "Vi mødes klokken halv fire ved Øresundsbroen og prisen er fireoghalvfems kroner.", "Vi ses om halvanden uge."
        )
        for (target in listOf("中文", "英语")) {
            for (source in unrelated) assertEquals(null, CalendarWeekTranslation.from(source, target, SpokenLanguage.DA))
            for (source in listOf("Vi flytter mødet fra uge 42 til uge 14.", "Vi ses mandag i uge 42 klokken halv fire.",
                "Vi ses i uge 42 klokken halv fire om eftermiddagen.", "Vi ses i uge 42, ikke i uge 24.",
                "Om mandagen i uge seksten tager vi toget til Aarhus.")) {
                assertReview { HyMt3Engine.prepareMtSource(source, target, SpokenLanguage.DA) }
            }
        }
        HyMt3Engine.verifyRefinedWeek("Mødet er i uge 53 i 2026.", "中文", SpokenLanguage.DA, "会议在2026年第53周。", emptyList())
    }

    @Test
    fun failClosedWeekMarkersAndRangesAreBlocked() {
        val blocked = listOf(
            "Vi mødes i uge 42-43.",
            "Vi mødes i uge 42/43.",
            "Vi mødes i uge 42–43.",
            "Vi mødes i uge 42 – 43.",
            "Vi mødes i uge 42 - 43.",
            "Vi mødes i uge 42 / 43.",
            "Vi mødes i uge 42 og 43.",
            "Vi mødes i uge 42 til 43.",
            "Vi mødes i uge 42, 43.",
            "Vi mødes i ugerne 42 og 43.",
            "Vi mødes i uge 100.",
            "Vi mødes i uge 42.5.",
            "Vi mødes i uge 42a.",
            "Vi mødes i uge42.",
            "Vi mødes i uge-42.",
            "Vi mødes i uge nr. 42.",
            "Vi mødes i uge: 42.",
            "Vi mødes i uge toogfyrre-treogfyrre.",
            "Vi mødes i uge toogfyrre/treogfyrre.",
            "Vi mødes i uge toogfyrre–treogfyrre.",
            "Vi mødes i for-uge 42.",
            "Vi mødes i 42–uge 43.",
            "Vi mødes i uge 42 og uge 100."
        )
        for (target in listOf("中文", "英语")) {
            for (source in blocked) {
                assertReview { HyMt3Engine.prepareMtSource(source, target, SpokenLanguage.DA) }
            }
            for (unrelated in listOf(
                "Vi bruger 42 kroner.",
                "Det tager 2 uger og 3 dage.",
                "Det tager 2 uger 3 dage.",
                "Det tager 2 uger - 3 dage.",
                "Vi ses om en uge - måske to."
            )) {
                assertEquals(null, CalendarWeekTranslation.from(unrelated, target, SpokenLanguage.DA))
            }
        }
        HyMt3Engine.verifyRefinedWeek("Vi mødes i uge 42/2026.", "中文", SpokenLanguage.DA, "我们在2026年第42周见面。", emptyList())
        HyMt3Engine.verifyRefinedWeek("Mødet er i uge 53/2026.", "中文", SpokenLanguage.DA, "会议在2026年第53周。", emptyList())
        HyMt3Engine.verifyRefinedWeek("Vi mødes i uge 42, 2026.", "中文", SpokenLanguage.DA, "我们在2026年第42周见面。", emptyList())
        HyMt3Engine.verifyRefinedWeek("Vi mødes i uge 42 og prisen er 94 kroner.", "中文", SpokenLanguage.DA, "我们在第42周见面，费用为 94 克朗。", emptyList())
        HyMt3Engine.verifyRefinedWeek("Det er vigtigt, at vi får svar i uge 40, så vi kan bestille materialerne.", "中文", SpokenLanguage.DA, "重要的是我们在第40周收到回复，以便订购材料。", emptyList())
        HyMt3Engine.verifyRefinedWeek("Vi aftaler et møde i uge 47 klokken kvart over ni.", "中文", SpokenLanguage.DA, "我们约定在第47周09:15开会。", emptyList())
    }

    @Test
    fun extraQualifiersNegationsAndRelativeTimesAreBlocked() {
        val blockedSources = listOf(
            "Vi bliver færdige ved udgangen af uge 45.",
            "Vi leverer inden uge 42.",
            "Vi venter indtil uge 42.",
            "Vi leverer senest i uge 42.",
            "Vi mødes omkring uge 42.",
            "Vi har ventet siden uge 42.",
            "Vi leverer til uge 42.",
            "Vi ses i slutningen af uge 42.",
            "Vi ses i løbet af uge 42.",
            "Vi ses om formiddagen i uge 42.",
            "Vi ses om natten i uge 42.",
            "Vi ses i weekenden i uge 42.",
            "Vi ses i morgen i uge 42.",
            "Vi ses i går i uge 42.",
            "Vi ses i dag i uge 42.",
            "Vi ses forrige uge 42.",
            "Vi ses kommende uge 42.",
            "Vi ses uden uge 42.",
            "Vi mødes næppe i uge 42.",
            "Vi mødes ej i uge 42.",
            "Hverken i uge 42."
        )
        for (target in listOf("中文", "英语")) {
            for (source in blockedSources) {
                assertReview { HyMt3Engine.prepareMtSource(source, target, SpokenLanguage.DA) }
            }
        }
        val simpleDigits = "Vi mødes i uge 42."
        for (output in listOf(
            "我们不在第42周见面，费用九十四克朗。",
            "我们不在第42周见面。",
            "我们不会在第42周见面。",
            "我们不能在第42周见面。",
            "我们没有在第42周见面。",
            "我们在第42周不开会。",
            "我们在第42周见面，费用九十四克朗。",
            "今天我们在第42周见面。",
            "我们将在第42周之前见面。",
            "我们将在第42周周末见面。"
        )) {
            assertReview { HyMt3Engine.verifyRefinedWeek(simpleDigits, "中文", SpokenLanguage.DA, output, emptyList()) }
        }
        for (output in listOf(
            "We won't meet in Week 42.",
            "We never meet in Week 42.",
            "We meet today in Week 42.",
            "We meet at the end of Week 42.",
            "We meet until Week 42."
        )) {
            assertReview { HyMt3Engine.verifyRefinedWeek(simpleDigits, "英语", SpokenLanguage.DA, output, emptyList()) }
        }
        HyMt3Engine.verifyRefinedWeek(simpleDigits, "中文", SpokenLanguage.DA, "我们在第42周见面。", emptyList())
        HyMt3Engine.verifyRefinedWeek(
            "Vi mødes klokken halv fire i uge 42 ved Aarhus Universitet, og budgettet er halvfems tusind kroner.",
            "中文", SpokenLanguage.DA, "第42周 03:30 在奥胡斯大学见面，预算为 9 万 克朗。", GLOSSARY
        )
    }

    @Test
    fun unboundExtraNumberTranspositionIsBlocked() {
        val twoNumbers = "Vi mødes i uge 42 i lokale 12 med 30 deltagere."
        assertReview {
            HyMt3Engine.verifyRefinedWeek(twoNumbers, "中文", SpokenLanguage.DA, "我们在第42周见面，房间 30，共 12 人。", emptyList())
        }
        assertReview {
            HyMt3Engine.verifyRefinedWeek(twoNumbers, "英语", SpokenLanguage.DA, "We meet in Week 42 in room 30 with 12 participants.", emptyList())
        }
        HyMt3Engine.verifyRefinedWeek(twoNumbers, "中文", SpokenLanguage.DA, "我们在第42周见面，房间 12，共 30 人。", emptyList())
        HyMt3Engine.verifyRefinedWeek(twoNumbers, "英语", SpokenLanguage.DA, "We meet in Week 42 in room 12 with 30 participants.", emptyList())
        HyMt3Engine.verifyRefinedWeek(
            "Vi mødes i uge 42 i 2026 i lokale 12.",
            "中文", SpokenLanguage.DA, "我们2026年第42周在房间 12 见面。", emptyList()
        )
    }

    @Test
    fun weekWithExtraOrdinalBeforeGlossaryNameNeedsReview() {
        val source = "Vi mødes klokken halv fire i uge 15 ved Øresundsbroen og prisen er fireoghalvfems kroner."
        assertReview {
            HyMt3Engine.verifyRefinedWeek(source, "中文", SpokenLanguage.DA, "我们将于第 15 周的 03:30 在第厄勒海峡大桥集合，费用为 94 克朗。", GLOSSARY)
        }
        HyMt3Engine.verifyRefinedWeek(source, "中文", SpokenLanguage.DA, "我们将于 03:30 在第 15 周在厄勒海峡大桥处集合，费用为 94 克朗。", GLOSSARY)
    }

    @Test
    fun clockAnchoredWeeksFromDeviceRequireAlignedValues() {
        val cases = listOf(
            Triple("Vi mødes klokken halv fire i uge 12 ved Øresundsbroen og prisen er fireoghalvfems kroner.",
                "12 周于 03:30 在厄勒海峡大桥集合，费用为 94 克朗。",
                "第12周于 03:30 在厄勒海峡大桥集合，费用为 94 克朗。"),
            Triple("Vi mødes klokken halv fire i uge 17 ved Øresundsbroen og prisen er fireoghalvfems kroner.",
                "17 周 03:30 在厄勒海峡大桥集合，费用为 94 克朗。",
                "第17周 03:30 在厄勒海峡大桥集合，费用为 94 克朗。"),
            Triple("Vi mødes klokken halv fire i uge 26 ved Øresundsbroen og prisen er fireoghalvfems kroner.",
                "我们将在26周于厄勒海峡大桥处于03:30相聚，费用为94克朗。",
                "我们将在第26周于厄勒海峡大桥处于03:30相聚，费用为94克朗。"),
            Triple("Vi mødes klokken halv fire i uge 12 ved Øresundsbroen og prisen er fireoghalvfems kroner.",
                "12 周的第 3 天，我们在厄勒海峡大桥见面，费用为 94 克朗。",
                "12 周的第 3 天，我们在厄勒海峡大桥见面，费用为 94 克朗。"),
            Triple("Vi mødes klokken halv fire i uge 8 ved Øresundsbroen og prisen er fireoghalvfems kroner.",
                "8 周时，我们在厄勒海峡大桥 03:30 集合，费用为 94 克朗。",
                "8 周时，我们在厄勒海峡大桥 03:30 集合，费用为 94 克朗。"),
            Triple("Vi mødes klokken halv fire i uge 15 ved Øresundsbroen og prisen er fireoghalvfems kroner.",
                "我们将于第 15 周的 03:30 在第厄勒海峡大桥集合，费用为 94 克朗。",
                "我们将于第 15 周的 03:30 在第厄勒海峡大桥集合，费用为 94 克朗。")
        )
        for ((source, raw, expected) in cases) {
            val week = CalendarWeekTranslation.from(source, "中文", SpokenLanguage.DA)!!
            val input = HyMt3Engine.prepareMtSource(source, "中文", SpokenLanguage.DA)
            val result = week.canonicalOutput(raw, input)
            assertEquals(expected, result)
            if (expected == raw) assertReview { week.verify(input, result, GLOSSARY) }
            else week.verify(input, result, GLOSSARY)
        }
    }

    @Test
    fun deviceClockAbbreviationKeepsOneWeekAndDoesNotOpenSentenceBoundary() {
        val spoken = "Vi mødes kl. halv fire i uge 42 ved Øresundsbroen, og prisen er 94 kr."
        val prepared = HyMt3Engine.prepareMtSource(spoken, "中文", SpokenLanguage.DA)
        assertEquals(true, prepared.contains("03:30") && prepared.contains("第42周"))
        for (cut in listOf(
            "Ifølge Vidner kørte bussen lørdag kl: over for grønt lys, da bilen lavede en drejning foran.",
            "Branden og redningspersonalet slukkede om side af branden kl:35 pm.",
            "Branden og redningspersonalet slukkede om side af branden kl: pm.",
            "kl. 9:30 lokal tid 0:2:30 UTC",
            "kl. lokal tid 02:30 UTC",
            "Vi mødes klokken hal i uge 42 ved Øresundsbroen, og prisen er 94 kr.",
            "Vi mødes klokken hal:3 i uge 42 ved Øresundsbroen, og prisen er 94 kr.",
            "Vi mødes klokken halv", "Vi mødes klokken halv i uge 42 ved",
            "Vi mødes klokken halv ved Øresundsbroen.",
            "Vi mødes kl. halv, og prisen er 94 kr.",
            "Vi mødes klokken halv på stationen.",
            "Vi mødes kl. halv 13.",
            "Vi mødes kl. 0.3 ved Øresundsbroen.",
            "Vi mødes kl. 0.3 i uge 42 ved Øresundsbroen, og prisen er 94 kr.",
            "Vi mødes kl. 0.3 i uge 42.",
            "Vi mødes kl. 3:5, og så går vi.",
            "Vi mødes kl. 14:3",
            "Vi mødes kl. 14：3 ved stationen.",
            "Vi mødes kl. halv:3 ved stationen.",
            "Vi mødes kl. 0.00.4 i uge 42 ved Øresundsbroen, og prisen er 94 kr.",
            "Vi mødes kl. 0.00.4 ved Øresundsbroen, og prisen er 94 kr.",
            "Vi mødes kl. 0:00:4 ved stationen.",
            "Vi mødes kl. 14：30：5 ved stationen.",
            "Vi mødes kl. 14.30:5 ved stationen.",
            "Vi mødes klokken 0.00.4 ved stationen."
        )) {
            for (target in listOf("中文", "English")) {
                val failure = runCatching { HyMt3Engine.prepareMtSource(cut, target, SpokenLanguage.DA) }.exceptionOrNull()
                assertEquals(ClockReviewRequired::class.java, failure?.javaClass)
                assertEquals(cut, HyMt3Engine.prepareMtSource(cut, target, SpokenLanguage.EN))
            }
        }
        val mixedCut = "Vi mødes kl. halv fire, og senere kl. halv ved stationen."
        for (target in listOf("中文", "English")) {
            val failure = runCatching { HyMt3Engine.prepareMtSource(mixedCut, target, SpokenLanguage.DA) }.exceptionOrNull()
            assertEquals(ClockReviewRequired::class.java, failure?.javaClass)
            assertEquals(null, CalendarWeekTranslation.from(mixedCut, target, SpokenLanguage.EN))
        }
        for ((valid, expectedTime) in listOf(
            "Vi mødes kl. halv fire" to "03:30",
            "Vi mødes klokken halvotte" to "07:30",
            "Vi mødes kl. halv 4" to "03:30",
            "Vi mødes klokken halv et" to "12:30",
            "Vi mødes kl. halv ét" to "12:30",
            "Vi mødes kl. halv 12" to "11:30"
        )) {
            assertEquals(true, HyMt3Engine.prepareMtSource(valid, "中文", SpokenLanguage.DA).contains(expectedTime))
        }
        for (valid in listOf(
            "Vi mødes kl. 14:30 ved stationen.",
            "Vi mødes kl. 14.30 ved stationen.",
            "Vi mødes kl. 09:05 ved stationen.",
            "Vi mødes kl. 14：30 ved stationen.",
            "Vi mødes klokken 14:30 ved stationen.",
            "Klokken er: 14 ved stationen.",
            "Klokken var: 3 ved stationen.",
            "Branden og redningspersonalet slukkede om side af branden kl. 11:35 pm.",
            "Vi ses i morgen kl. 9.",
            "kl. 9:30 lokal tid 02:30 UTC",
            "Vi mødes kl. 00.30 ved stationen.",
            "Vi mødes kl. 0.00.40 ved stationen.",
            "Vi mødes kl. 0:00:40 ved stationen.",
            "Vi mødes kl. 14.30.45 ved stationen.",
            "Vi mødes kl. 14:30:45 ved stationen.",
            "Vi mødes kl. 14：30：45 ved stationen.",
            "Vi mødes kl. 14.30.",
            "Vi mødes kl. 14.30. 4. april.",
            "Version 1.02.3 er klar."
        )) {
            assertEquals(valid, HyMt3Engine.prepareMtSource(valid, "中文", SpokenLanguage.DA))
        }
        assertReview { HyMt3Engine.prepareMtSource("Vi mødes kl. 00.30 i uge 42.", "中文", SpokenLanguage.DA) }
        assertReview { HyMt3Engine.prepareMtSource("Vi mødes kl. halv fire i uge 42 ved Øresundsbroen, og prisen er 94 kroner. Vi mødes igen.", "中文", SpokenLanguage.DA) }
    }

    @Test
    fun preserveWholeWeekAndAllowOrdinalTimeClause() {
        fun verify(source: String, output: String, target: String = "中文") =
            HyMt3Engine.verifyRefinedWeek(source, target, SpokenLanguage.DA, output, emptyList())
        for (s in listOf("Rapporten dækker hele uge 33.", "Rapporten dækker hele uge treogtredive.")) {
            verify(s, "这份报告涵盖了第 33 周的全部内容。")
            verify(s, "这份报告涵盖了整个第 33 周。")
            verify(s, "这份报告涵盖了整个第 33 周的全部内容。")
            verify(s, "这份报告涵盖了完整的第 33 周。")
            verify(s, "The report covers all of Week 33.", "English")
            verify(s, "The report covers the whole of Week 33.", "English")
            verify(s, "The report covers throughout Week 33.", "English")
            verify(s, "The report covers Week 33 in full.", "English")
            assertReview { verify(s, "这份报告涵盖了第 33 周的数据。") }
            assertReview { verify(s, "这份报告涵盖了几乎整个第 33 周。") }
            assertReview { verify(s, "这份报告涵盖了接近整个第 33 周。") }
            assertReview { verify(s, "这份报告涵盖了几乎第 33 周的全部内容。") }
            assertReview { verify(s, "这份报告涵盖了差不多第 33 周的全部内容。") }
            assertReview { verify(s, "这份报告涵盖了大部分第 33 周的全部内容。") }
            assertReview { verify(s, "这份报告涵盖了部分第 33 周的全部内容。") }
            assertReview { verify(s, "The report covers Week 33.", "English") }
            assertReview { verify(s, "The report covers almost all of Week 33.", "English") }
            assertReview { verify(s, "The report covers nearly all of Week 33.", "English") }
            assertReview { verify(s, "The report covers most of all of Week 33.", "English") }
            assertReview { verify(s, "The report covers almost the whole of Week 33.", "English") }
            assertReview { verify(s, "The report covers nearly throughout Week 33.", "English") }
            assertReview { verify(s, "The report covers almost Week 33 in full.", "English") }
        }
        val fare = "I uge 17 koster billetten 94 kroner."
        verify(fare, "第 17 周时，车票价格为 94 克朗。")
        assertReview { verify(fare, "17 周时，车票价格为 94 克朗。") }
        assertReview { verify(fare, "第 17 周时间，车票价格为 94 克朗。") }
        assertReview { verify(fare, "第 17 周时，车票价格为 49 克朗。") }
    }

    private fun assertReview(block: () -> Unit) {
        var caught: IllegalStateException? = null
        try {
            block()
        } catch (e: IllegalStateException) {
            caught = e
        }
        assertEquals(REVIEW, caught?.message)
    }

    companion object {
        private const val REVIEW = "周次需人工核对，请对照丹麦语原文"
        private const val MEETING_W42_WORDS =
            "Vi mødes klokken halv fire i uge toogfyrre ved Øresundsbroen og prisen er fireoghalvfems kroner."
        private const val MEETING_W42_DIGITS =
            "Vi mødes klokken halv fire i uge 42 ved Øresundsbroen og prisen er fireoghalvfems kroner."
        private const val SIMPLE_W42_WORDS = "Vi mødes i uge toogfyrre."
        private const val MEETING_W01_WORDS =
            "Vi mødes klokken halv fire i uge en ved Øresundsbroen og prisen er fireoghalvfems kroner."
        private val GLOSSARY = listOf(MtGlossaryPair("Øresundsbroen", "厄勒海峡大桥"))
    }
}
