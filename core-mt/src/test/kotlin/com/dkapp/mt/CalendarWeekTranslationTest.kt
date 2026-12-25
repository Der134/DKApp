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

    @Test
    fun all63FeeAndPackageCasesMatchExpectedVerdicts() {
        val cases = listOf(
            // #1-#39 (baseline fee/tax/discount/shipping matrix)
            Triple("1", "Prisen er 100 kr., ekskl. moms." to "价格是 100 克朗，不含税。", true),
            Triple("2", "Prisen er 100 kr., ekskl. moms." to "价格是 100 克朗，不含税，已含运费。", false),
            Triple("3", "Prisen er 100 kr., inkl. moms og ekskl. fragt." to "价格是 100 克朗，含税，不含运费。", true),
            Triple("4", "Prisen er 100 kr., inkl. moms og ekskl. fragt." to "价格是 100 克朗，不含税，已含运费。", false),
            Triple("5", "Prisen er 100 kr., ekskl. moms og inkl. fragt." to "价格是 100 克朗，含税，不含运费。", false),
            Triple("6", "Prisen er 100 kr., inkl. moms." to "价格是 100 克朗。", false),
            Triple("7", "Prisen er 100 kr., inkl. moms og ekskl. fragt." to "价格是 100 克朗，不含运费。", false),
            Triple("8", "Prisen er 100 kr. med 10% rabat." to "价格是 100 克朗，有 10% 的折扣。", true),
            Triple("9", "Prisen er 100 kr. med 10% rabat." to "价格是 100 克朗，有 90% 的折扣。", false),
            Triple("10", "Prisen er 100 kr. med 10% rabat." to "价格是 100 克朗，有 10% 的折扣，另有 5% 的优惠。", false),
            Triple("11", "Prisen er 100 kr., inkl. fragt." to "价格是 100 克朗，已含运费。", true),
            Triple("12", "Prisen er 100 kr., inkl. fragt." to "价格是 100 克朗，运费全免。", false),
            Triple("13", "Prisen er 100 kr. plus fragt." to "价格是 100 克朗，包邮。", false),
            Triple("14", "Prisen er 100 kr. med 10% rabat og 25% moms." to "价格是 100 克朗，有 10% 的折扣和 25% 的税。", true),
            Triple("15", "Prisen er 100 kr. med 10% rabat og 25% moms." to "价格是 100 克朗，有 25% 的折扣和 10% 的税。", false),
            Triple("16", "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms." to "价格是 100 克朗，含税。价格是 200 克朗，不含税。", true),
            Triple("17", "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms." to "价格是 100 克朗，不含税。价格是 200 克朗，含税。", false),
            Triple("18", "Prisen er 100 kr., inkl. moms og ekskl. fragt." to "价格是 100 克朗，含税但不含运费。", true),
            Triple("19", "Prisen er 100 kr., inkl. moms og ekskl. fragt." to "价格是 100 克朗，不含税但含运费。", false),
            Triple("20", "Prisen er 100 kr., inkl. moms og fragt." to "价格是 100 克朗，含税和运费。", true),
            Triple("21", "Prisen er 100 kr., inkl. moms og fragt." to "价格是 100 克朗，含税和运费。运费不含税。", false),
            Triple("22", "Prisen er 100 kr. med 10% rabat. Momsen er 25%." to "价格是 100 克朗，折扣为 10%。税为 25%。", true),
            Triple("23", "Prisen er 100 kr. med 10% rabat. Momsen er 25%." to "价格是 100 克朗，折扣为 25%。税为 10%。", false),
            Triple("24", "Prisen er 100 kr., inkl. moms." to "价格是 100 克朗，含税。", true),
            Triple("25", "Prisen er 100 kr., inkl. moms." to "价格是 100 克朗，含税。另加服务费。", false),
            Triple("26", "Prisen er 100 kr. med 10% rabat." to "价格是 100 克朗，有 10% 的折扣。", true),
            Triple("27", "Prisen er 100 kr. med 10% rabat." to "价格是 100 克朗，有 10% 的折扣。另加运费。", false),
            Triple("28", "Prisen er 100 kr., inkl. moms og ekskl. fragt." to "价格是 100 克朗，含税且不含运费。", true),
            Triple("29", "Prisen er 100 kr., inkl. moms og ekskl. fragt." to "价格是 100 克朗，不含税且含运费。", false),
            Triple("30", "Prisen er 100 kr. med 10% rabat og 25% moms." to "价格是 100 克朗，税为 25%，折扣为 10%。", true),
            Triple("31", "Prisen er 100 kr. med 10% rabat og 25% moms." to "价格是 100 克朗，税为 10%，折扣为 25%。", false),
            Triple("32", "Prisen er 100 kr., inkl. moms og ekskl. fragt." to "价格是 100 克朗，已含税，不含运费。", true),
            Triple("33", "Prisen er 100 kr., inkl. moms og ekskl. fragt." to "价格是 100 克朗，已含税，不含运费。另需支付手续费。", false),
            Triple("34", "Prisen er 100 kr. med 10% rabat og 25% moms." to "价格是 100 克朗，有 10% 的折扣和 25% 的增值税。", true),
            Triple("35", "Prisen er 100 kr. med 10% rabat og 25% moms." to "价格是 100 克朗，有 25% 的折扣和 10% 的增值税。", false),
            Triple("36", "Prisen er 100 kr. med 10% rabat. Momsen er 25%." to "价格是 100 克朗，折扣为 10%。增值税为 25%。", true),
            Triple("37", "Prisen er 100 kr. med 10% rabat. Momsen er 25%." to "价格是 100 克朗，折扣为 25%。增值税为 10%。", false),
            Triple("38", "Prisen er 100 kr. med 10% rabat og 25% moms." to "价格是 100 克朗，增值税为 25%，折扣为 10%。", true),
            Triple("39", "Prisen er 100 kr. med 10% rabat og 25% moms." to "价格是 100 克朗，增值税为 10%，折扣为 25%。", false),
            // #40-#63 (package binding, insurance, and extra fees)
            Triple("40", "Pakke A koster 100 kr. inkl. moms. Pakke B koster 100 kr. ekskl. moms." to "套餐A价格是100克朗，含税。套餐B价格是100克朗，不含税。", true),
            Triple("41", "Pakke A koster 100 kr. inkl. moms. Pakke B koster 100 kr. ekskl. moms." to "套餐A价格是100克朗，不含税。套餐B价格是100克朗，含税。", false),
            Triple("42", "Pakke A koster 100 kr. inkl. moms. Pakke B koster 200 kr. ekskl. moms." to "套餐A价格是100克朗，含税。套餐B价格是200克朗，不含税。", true),
            Triple("43", "Pakke A koster 100 kr. inkl. moms. Pakke B koster 200 kr. ekskl. moms." to "套餐A价格是200克朗，不含税。套餐B价格是100克朗，含税。", false),
            Triple("44", "Pakke A koster 100 kr. med 10% rabat. Pakke B koster 100 kr. med 25% rabat." to "套餐A价格是100克朗，折扣为10%。套餐B价格是100克朗，折扣为25%。", true),
            Triple("45", "Pakke A koster 100 kr. med 10% rabat. Pakke B koster 100 kr. med 25% rabat." to "套餐A价格是100克朗，折扣为25%。套餐B价格是100克朗，折扣为10%。", false),
            Triple("46", "Prisen er 100 kr., inkl. moms og fragt." to "价格是100克朗，已含税和运费。", true),
            Triple("47", "Prisen er 100 kr., inkl. moms og fragt." to "价格是100克朗，已含税和运费。另收包装费。", false),
            Triple("48", "Prisen er 100 kr., ekskl. moms og fragt." to "价格是100克朗，不含税和运费。", true),
            Triple("49", "Prisen er 100 kr., ekskl. moms og fragt." to "价格是100克朗，不含税但含运费。", false),
            Triple("50", "Prisen er 100 kr. med 10% rabat." to "价格是100克朗，折扣为10%。", true),
            Triple("51", "Prisen er 100 kr. med 10% rabat." to "价格是100克朗，折扣为10%。另收押金。", false),
            Triple("52", "Prisen er 100 kr., inkl. moms." to "价格是100克朗，含税。", true),
            Triple("53", "Prisen er 100 kr., inkl. moms." to "价格是100克朗，含税。但需要另外支付保险费。", false),
            Triple("54", "Prisen er 100 kr., inkl. moms." to "价格是100克朗，含税。", true),
            Triple("55", "Prisen er 100 kr., inkl. moms." to "价格是100克朗，含税。含早餐。", false),
            Triple("56", "Prisen er 100 kr. med 10% rabat og 25% moms." to "价格是100克朗，增值税25%，折扣10%。", true),
            Triple("57", "Prisen er 100 kr. med 10% rabat og 25% moms." to "价格是100克朗，增值税10%，折扣25%。", false),
            Triple("58", "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms." to "价格是200克朗，不含税。价格是100克朗，含税。", true),
            Triple("59", "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms." to "价格是200克朗，含税。价格是100克朗，不含税。", false),
            Triple("60", "Prisen er 100 kr., inkl. fragt." to "价格是100克朗，含运费。", true),
            Triple("61", "Prisen er 100 kr., inkl. fragt." to "价格是100克朗，含运费。另需付关税。", false),
            Triple("62", "Prisen er 100 kr. med 10% rabat." to "价格是100克朗，折扣为10%。", true),
            Triple("63", "Prisen er 100 kr. med 10% rabat." to "价格是100克朗，折扣为10%。另收安装费。", false)
        )
        assertEquals(63, cases.size)
        for ((id, pair, shouldPass) in cases) {
            val (src, cand) = pair
            val explicitEx = runCatching {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(src, cand, HyMt3PromptBuilder.TARGET_CHINESE)
            }.exceptionOrNull()
            val refinedEx = runCatching {
                HyMt3Engine.verifyRefinedWeek(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, cand, emptyList())
            }.exceptionOrNull()
            if (shouldPass) {
                assertEquals("Fee63 #$id explicit expected OK for '$src' -> '$cand'", null, explicitEx)
                assertEquals("Fee63 #$id refined expected OK for '$src' -> '$cand'", null, refinedEx)
            } else {
                assertEquals("Fee63 #$id explicit expected NumberReviewRequired for '$src' -> '$cand' (got $explicitEx)", true, explicitEx is NumberReviewRequired)
                assertEquals("Fee63 #$id refined expected NumberReviewRequired for '$src' -> '$cand' (got $refinedEx)", true, refinedEx is NumberReviewRequired)
            }
        }
    }

    @Test
    fun all32ExposedHoldoutCasesMatchExpectedVerdicts() {
        data class HoldoutCase(val id: String, val target: String, val src: String, val cand: String, val shouldPass: Boolean)
        val zh = HyMt3PromptBuilder.TARGET_CHINESE
        val en = HyMt3PromptBuilder.TARGET_ENGLISH
        val cases = listOf(
            HoldoutCase("101", zh, "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms.", "价格是 200 克朗，不含税。价格是 100 克朗，含税。", true),
            HoldoutCase("102", zh, "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms. Momsen er 25%.", "价格是 200 克朗，不含税。价格是 100 克朗，含税。增值税为 25%。", true),
            HoldoutCase("103", zh, "Prisen er 100 kr. med 10% rabat. Momsen er 25%.", "价格是 100 克朗，有 10% 的折扣，税为 25%。", true),
            HoldoutCase("104", zh, "Prisen er 100 kr., inkl. moms og fragt.", "价格是 100 克朗，含税及运费。", true),
            HoldoutCase("105", zh, "Prisen er 100 kr., inkl. moms og fragt.", "价格是 100 克朗，含税、运费。", true),
            HoldoutCase("106", zh, "Prisen er 100 kr., ekskl. moms og fragt.", "价格是 100 克朗，不含税与运费。", true),
            HoldoutCase("107", zh, "Prisen er 100 kr. med 10% rabat.", "价格是 100 克朗，有 10% 的折扣，详情请咨询税务局。", true),
            HoldoutCase("108", zh, "Prisen er 100 kr. med 10% rabat.", "价格是 100 克朗，有 10% 的折扣，请提供税号。", true),
            HoldoutCase("109", zh, "Prisen er 100 kr., inkl. 25% moms.", "价格是 100 克朗，含 25% 增值税。", true),
            HoldoutCase("110", zh, "Prisen er 100 kr. plus 25% moms.", "价格是 100 克朗，另收 25% 税。", true),
            HoldoutCase("111", zh, "Opholdet koster 900 kr., inkl. morgenmad og 10% drikkepenge.", "住宿 900 克朗，含早餐与 10% 小费。", true),
            HoldoutCase("112", zh, "Prisen er 150 kr. med 12% rabat og 12% moms.", "价格是 150 克朗，有 12% 的折扣和 12% 的税。", true),
            HoldoutCase("113", en, "Prisen er 100 kr., inkl. moms og fragt.", "The price is 100 kr., incl. VAT and shipping.", true),
            HoldoutCase("114", en, "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms.", "The price is 200 kr., excl. tax. The price is 100 kr., incl. VAT.", true),
            HoldoutCase("115", en, "Prisen er 100 kr. med 5% gebyr og 15% rabat.", "The price is 100 kr., 15% discount and 5% service fee.", true),
            HoldoutCase("201", zh, "Kaffen koster 40 kr., inkl. moms og kagen koster 60 kr., ekskl. moms.", "咖啡 40 克朗，不含税，蛋糕 60 克朗，含税。", false),
            HoldoutCase("202", zh, "Prisen er 100 kr., inkl. moms. Prisen er 100 kr., ekskl. moms.", "价格是 100 克朗，含税，不含税。价格是 100 克朗。", false),
            HoldoutCase("203", zh, "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms.", "价格是 100 克朗。价格是 200 克朗，不含税。含税。", false),
            HoldoutCase("204", zh, "Prisen er 100 kr., inkl. moms. Prisen er 200 kr., ekskl. moms. Momsen er 25%.", "价格是 100 克朗，含税。价格是 200 克朗，不含税。税为 10%。", false),
            HoldoutCase("205", zh, "Prisen er 100 kr. med 10% rabat og 10% rabat.", "价格是 100 克朗，有 10% 的折扣。", false),
            HoldoutCase("206", zh, "Prisen er 150 kr. med 12% rabat og 12% moms.", "价格是 150 克朗，有 12% 的折扣和 20% 的税。", false),
            HoldoutCase("207", zh, "Prisen er 100 kr., ekskl. moms og fragt.", "价格是 100 克朗，不含税和已含运费。", false),
            HoldoutCase("208", zh, "Opholdet koster 900 kr., inkl. morgenmad, med 8% rabat og 15% drikkepenge.", "住宿 900 克朗，含早餐，有 15% 折扣和 8% 小费。", false),
            HoldoutCase("209", en, "Prisen er 100 kr. med 5% gebyr og 15% rabat.", "The price is 100 kr., 5% discount and 15% service fee.", false),
            HoldoutCase("210", en, "Prisen er 100 kr., inkl. moms og fragt.", "The price is 100 kr., incl. VAT and free shipping.", false),
            HoldoutCase("211", en, "Prisen er 100 kr., inkl. moms og ekskl. fragt.", "The price is 100 kr., excl. VAT and incl. shipping.", false),
            HoldoutCase("212", zh, "Prisen er 100 kr. med 10% rabat og 200 kr. med 25% moms.", "价格是 100 克朗，有 25% 的税和 200 克朗，有 10% 的折扣。", false),
            HoldoutCase("301", zh, "Prisen er 100 kr. med 10% rabat samt moms.", "价格是 100 克朗，有 10% 折扣和税。", false),
            HoldoutCase("302", zh, "Prisen er 100 kr. med 10% rabat og 25% moms.", "价格是 100 克朗，有 10% 折扣增值税。", false),
            HoldoutCase("303", zh, "Prisen er 100 kr. med 10% rabat på fragt.", "价格是 100 克朗，运费享 10% 折扣。", false),
            HoldoutCase("304", zh, "Prisen er 100 kr. plus 25% moms.", "价格是 100 克朗，额外收费 25% 税。", false),
            HoldoutCase("305", zh, "I uge 42 er prisen 100 kr med 10% rabat samt moms", "第42周价格是100克朗，有10%折扣和税。", false)
        )
        assertEquals(32, cases.size)
        for (c in cases) {
            val explicitEx = runCatching {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(c.src, c.cand, c.target)
            }.exceptionOrNull()
            val refinedEx = runCatching {
                HyMt3Engine.verifyRefinedWeek(c.src, c.target, SpokenLanguage.DA, c.cand, emptyList())
            }.exceptionOrNull()
            if (c.shouldPass) {
                assertEquals("Holdout32 #${c.id} explicit expected OK", null, explicitEx)
                assertEquals("Holdout32 #${c.id} refined expected OK", null, refinedEx)
            } else {
                assertEquals("Holdout32 #${c.id} explicit expected NumberReviewRequired (got $explicitEx)", true, explicitEx is NumberReviewRequired)
                assertEquals("Holdout32 #${c.id} refined expected NumberReviewRequired (got $refinedEx)", true, refinedEx is NumberReviewRequired)
            }
        }
    }

    @Test
    fun all32NewUnseenFeeAndPackageControlsMatchExpectedVerdicts() {
        data class ControlCase(val id: String, val target: String, val src: String, val cand: String, val expectedReason: String)
        val zh = HyMt3PromptBuilder.TARGET_CHINESE
        val en = HyMt3PromptBuilder.TARGET_ENGLISH
        val cases = listOf(
            ControlCase("U01", zh, "Pakke A koster 100 kr. inkl. moms. Pakke B koster 100 kr. ekskl. moms. Pakke C koster 100 kr. med 10% rabat.", "套餐A价格是100克朗，含税。套餐B价格是100克朗，不含税。套餐C价格是100克朗，有10%折扣。", "OK"),
            ControlCase("U02", zh, "Pakke A koster 100 kr. inkl. moms. Pakke B koster 100 kr. ekskl. moms. Pakke C koster 100 kr. med 10% rabat.", "套餐C价格是100克朗，有10%折扣。套餐A价格是100克朗，含税。套餐B价格是100克朗，不含税。", "OK"),
            ControlCase("U03", zh, "Pakke A koster 100 kr. inkl. moms. Pakke B koster 100 kr. ekskl. moms. Pakke C koster 100 kr. med 10% rabat.", "套餐A价格是100克朗，不含税。套餐B价格是100克朗，含税。套餐C价格是100克朗，有10%折扣。", "UNPROMPTED_INCLUSION_CLAIM"),
            ControlCase("U04", zh, "Pakke A koster 100 kr. inkl. moms. Pakke B koster 200 kr. inkl. moms. Pakke C koster 300 kr. inkl. moms.", "套餐A价格是100克朗，含税。套餐B价格是300克朗，含税。套餐C价格是200克朗，含税。", "AMOUNT_MISMATCH"),
            ControlCase("U05", zh, "Plan 1 koster 150 kr. med 5% rabat. Plan 2 koster 150 kr. med 10% rabat. Plan 3 koster 150 kr. med 20% rabat.", "方案一价格是150克朗，折扣20%。方案二价格是150克朗，折扣10%。方案三价格是150克朗，折扣5%。", "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            ControlCase("U06", zh, "Plan A koster 120 kr. inkl. moms. Plan B koster 120 kr. ekskl. moms.", "方案甲价格是120克朗，含税。方案乙价格是120克朗，不含税。", "OK"),
            ControlCase("U07", zh, "Pakke A 100 kr. inkl. moms og Pakke B 100 kr. ekskl. moms.", "套餐A 100克朗含税，套餐B 100克朗不含税。", "OK"),
            ControlCase("U08", zh, "Pakke A 100 kr. inkl. moms og Pakke B 100 kr. ekskl. moms.", "套餐A 100克朗不含税，套餐B 100克朗含税。", "UNPROMPTED_INCLUSION_CLAIM"),
            ControlCase("U09", en, "Pakke A 100 kr. inkl. moms og Pakke B 200 kr. ekskl. moms.", "Package B is 200 kr. excl. VAT and Package A is 100 kr. incl. VAT.", "OK"),
            ControlCase("U10", en, "Pakke A 100 kr. inkl. moms og Pakke B 200 kr. inkl. moms.", "Package A is 200 kr. incl. VAT and Package B is 100 kr. incl. VAT.", "AMOUNT_MISMATCH"),
            ControlCase("U11", zh, "Basis koster 100 kr. inkl. moms. Pro koster 200 kr. ekskl. moms. Premium koster 300 kr. med 15% rabat.", "基础版100克朗，含税。专业版200克朗，不含税。高级版300克朗，有15%折扣。", "OK"),
            ControlCase("U12", zh, "Basis koster 100 kr. inkl. moms. Pro koster 100 kr. ekskl. moms. Premium koster 100 kr. inkl. fragt.", "基础版100克朗，不含税。专业版100克朗，含税。高级版100克朗，含运费。", "UNPROMPTED_INCLUSION_CLAIM"),
            ControlCase("U13", zh, "Basis koster 100 kr. med 5% rabat. Pro koster 100 kr. med 10% rabat. Premium koster 100 kr. med 20% rabat.", "基础版100克朗，有5%折扣。专业版100克朗，有20%折扣。高级版100克朗，有10%折扣。", "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            ControlCase("U14", zh, "Standard pakke koster 150 kr. inkl. moms. Enterprise pakke koster 500 kr. ekskl. moms.", "企业版500克朗，不含税。标准版150克朗，含税。", "OK"),
            ControlCase("U15", en, "Plus-pakke koster 180 kr. inkl. moms. Starter koster 80 kr. ekskl. moms.", "Plus package is 180 kr. incl. VAT. Starter is 80 kr. excl. VAT.", "OK"),
            ControlCase("U16", zh, "Kaffe koster 40 kr. inkl. moms. Kage koster 40 kr. ekskl. moms.", "咖啡40克朗，含税。蛋糕40克朗，不含税。", "OK"),
            ControlCase("U17", zh, "Kaffe koster 40 kr. inkl. moms. Kage koster 40 kr. ekskl. moms.", "咖啡40克朗，不含税。蛋糕40克朗，含税。", "UNPROMPTED_INCLUSION_CLAIM"),
            ControlCase("U18", zh, "Frokost koster 120 kr. inkl. moms. Middag koster 250 kr. ekskl. moms.", "晚餐250克朗，不含税。午餐120克朗，含税。", "OK"),
            ControlCase("U19", zh, "Frokost koster 120 kr. inkl. moms. Middag koster 250 kr. inkl. moms.", "午餐250克朗，含税。晚餐120克朗，含税。", "AMOUNT_MISMATCH"),
            ControlCase("U20", en, "Billet koster 200 kr. med 10% rabat. Værelse koster 200 kr. med 20% rabat.", "Ticket is 200 kr. with 20% discount. Room is 200 kr. with 10% discount.", "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            ControlCase("U21", zh, "Prisen er 100 kr., inkl. forsikring.", "价格是100克朗，含保险。", "OK"),
            ControlCase("U22", zh, "Prisen er 100 kr., inkl. moms.", "价格是100克朗，含税，另需支付保险费。", "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            ControlCase("U23", zh, "Prisen er 100 kr. med 8% forsikring og 25% moms.", "价格是100克朗，有25%保险费和8%税。", "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            ControlCase("U24", zh, "Prisen er 200 kr., inkl. moms.", "价格是200克朗，含税，需另付保证金。", "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            ControlCase("U25", zh, "Prisen er 300 kr., inkl. moms.", "价格是300克朗，含税，安装费另行支付。", "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            ControlCase("U26", zh, "Prisen er 500 kr., inkl. moms.", "价格是500克朗，含税，额外缴纳维护费。", "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            ControlCase("U27", zh, "Prisen er 400 kr., inkl. fragt.", "价格是400克朗，含运费，清关费单独收费。", "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"),
            ControlCase("U28", zh, "Prisen er 400 kr., inkl. told.", "价格是400克朗，含关税。", "OK"),
            ControlCase("U29", zh, "Prisen er 500 kr., inkl. moms. Depositum betales separat.", "价格是500克朗，含税。押金另行支付。", "OK"),
            ControlCase("U30", zh, "Pakke A koster ikke 100 kr. Pakke B koster 100 kr.", "套餐A价格是100克朗。套餐B价格不是100克朗。", "NEGATION_POLARITY_MISMATCH"),
            ControlCase("U31", zh, "Pakke A koster ikke 100 kr. Pakke B koster 100 kr.", "套餐B价格是100克朗。套餐A价格不是100克朗。", "OK"),
            ControlCase("U32", zh, "Pakke A Pakke B koster 100 kr. 200 kr.", "套餐A价格是100克朗。套餐B价格是200克朗。", "AMBIGUOUS_FEE_BINDING")
        )
        assertEquals(32, cases.size)
        for (c in cases) {
            val explicitRes = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(c.src, c.cand, c.target)
                "OK"
            } catch (e: NumberReviewRequired) {
                e.reason
            }
            val refinedRes = try {
                HyMt3Engine.verifyRefinedWeek(c.src, c.target, SpokenLanguage.DA, c.cand, emptyList())
                "OK"
            } catch (e: NumberReviewRequired) {
                e.reason
            }
            assertEquals("Unseen ${c.id} explicit", c.expectedReason, explicitRes)
            assertEquals("Unseen ${c.id} refined", c.expectedReason, refinedRes)
        }
    }

    @Test
    fun all159FeeAndPricingMatrixCasesMatchExpectedVerdicts() {
        data class MatrixRow(
            val id: String,
            val category: String,
            val source: String,
            val candidate: String,
            val targetLang: String,
            val expected: String
        )

        val rawCsv = javaClass.getResourceAsStream("/mt/r47_fee_matrix_159.csv")
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: error("Missing bundled resource /mt/r47_fee_matrix_159.csv")
        val parsed = parseCsv(rawCsv.removePrefix("\uFEFF"))
        assertEquals("CSV header + 159 data rows expected", 160, parsed.size)

        val rows = parsed.drop(1).map { cols ->
            val cand = cols[3]
            val target = if (cand.any { it in '\u4E00'..'\u9FFF' }) {
                HyMt3PromptBuilder.TARGET_CHINESE
            } else {
                HyMt3PromptBuilder.TARGET_ENGLISH
            }
            MatrixRow(
                id = cols[0].trim(),
                category = cols[1].trim(),
                source = cols[2],
                candidate = cand,
                targetLang = target,
                expected = cols[4].trim()
            )
        }
        assertEquals(159, rows.size)

        val jsonItems = mutableListOf<String>()
        val mismatches = mutableListOf<String>()
        var explicitOkCount = 0
        var refinedOkCount = 0

        for (r in rows) {
            val explicitReason = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(r.source, r.candidate, r.targetLang)
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            val refinedReason = try {
                HyMt3Engine.verifyRefinedWeek(r.source, r.targetLang, SpokenLanguage.DA, r.candidate, emptyList())
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            val explicitVerdict = if (explicitReason == "OK") "PASS" else "FAIL"
            val refinedVerdict = if (refinedReason == "OK") "PASS" else "FAIL"
            val matchExplicit = explicitVerdict == r.expected
            val matchRefined = refinedVerdict == r.expected
            if (matchExplicit) explicitOkCount++
            if (matchRefined) refinedOkCount++
            if (!matchExplicit || !matchRefined) {
                mismatches.add(
                    "${r.id} [${r.category}] expected=${r.expected} explicit=$explicitVerdict($explicitReason) refined=$refinedVerdict($refinedReason) | ${r.source} => ${r.candidate}"
                )
            }
            jsonItems.add(
                """  {"id":${jsonStr(r.id)},"category":${jsonStr(r.category)},"targetLang":${jsonStr(r.targetLang)},"expected":${jsonStr(r.expected)},"explicitReason":${jsonStr(explicitReason)},"refinedReason":${jsonStr(refinedReason)},"explicitVerdict":${jsonStr(explicitVerdict)},"refinedVerdict":${jsonStr(refinedVerdict)},"matchExplicit":$matchExplicit,"matchRefined":$matchRefined,"source":${jsonStr(r.source)},"candidate":${jsonStr(r.candidate)}}"""
            )
        }

        val exportPath = System.getProperty("dkapp.exportFeeResultsPath")?.trim().orEmpty()
        if (exportPath.isNotEmpty()) {
            val file = java.io.File(exportPath)
            file.parentFile?.mkdirs()
            val summaryJson = buildString {
                append("{\n")
                append("  \"total\": ${rows.size},\n")
                append("  \"explicitMatched\": $explicitOkCount,\n")
                append("  \"refinedMatched\": $refinedOkCount,\n")
                append("  \"mismatchCount\": ${mismatches.size},\n")
                append("  \"cases\": [\n")
                append(jsonItems.joinToString(",\n"))
                append("\n  ]\n}\n")
            }
            file.writeText(summaryJson, Charsets.UTF_8)
        }

        assertEquals(
            "Fee159 mismatches (${mismatches.size}/159): explicit=$explicitOkCount/159 refined=$refinedOkCount/159\n${mismatches.joinToString("\n")}",
            0,
            mismatches.size
        )
    }

    @Test
    fun all215FeeRegressionAndAdversarialCasesMatchExpectedVerdicts() {
        data class Fee215Row(
            val suite: String,
            val id: String,
            val source: String,
            val candidate: String,
            val targetLang: String,
            val expected: String
        )

        fun targetFor(candidate: String): String =
            if (candidate.any { it in '\u4E00'..'\u9FFF' }) {
                HyMt3PromptBuilder.TARGET_CHINESE
            } else {
                HyMt3PromptBuilder.TARGET_ENGLISH
            }

        fun loadSuite(resourcePath: String, suite: String, expectedRows: Int, chineseSchema: Boolean): List<Fee215Row> {
            val rawCsv = javaClass.getResourceAsStream(resourcePath)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
                ?: error("Missing bundled resource $resourcePath")
            val parsed = parseCsv(rawCsv.removePrefix("\uFEFF"))
            assertEquals("$suite header + $expectedRows rows expected", expectedRows + 1, parsed.size)
            return parsed.drop(1).map { cols ->
                if (chineseSchema) {
                    val cand = cols[4]
                    Fee215Row(
                        suite = suite,
                        id = cols[0].trim(),
                        source = cols[2],
                        candidate = cand,
                        targetLang = targetFor(cand),
                        expected = cols[5].trim()
                    )
                } else {
                    val cand = cols[3]
                    Fee215Row(
                        suite = suite,
                        id = cols[0].trim(),
                        source = cols[2],
                        candidate = cand,
                        targetLang = targetFor(cand),
                        expected = cols[4].trim()
                    )
                }
            }
        }

        val suite159 = loadSuite("/mt/r47_fee_matrix_159.csv", "fee159", 159, chineseSchema = false)
        val suite28Holdout = loadSuite("/mt/r48_fee_holdout_28.csv", "holdout28", 28, chineseSchema = true)
        val suite28Adv = loadSuite("/mt/r49_fee_adversarial_28.csv", "adversarial28", 28, chineseSchema = true)
        val suite26R49 = loadSuite("/mt/r49_holdout_fee_26.csv", "r49_holdout26", 26, chineseSchema = true)
        val rows215 = suite159 + suite28Holdout + suite28Adv
        val allRows = rows215 + suite26R49
        assertEquals(215, rows215.size)
        assertEquals(241, allRows.size)

        val jsonItems = mutableListOf<String>()
        val mismatches = mutableListOf<String>()
        val suiteStats = linkedMapOf(
            "fee159" to intArrayOf(0, 0, 0),
            "holdout28" to intArrayOf(0, 0, 0),
            "adversarial28" to intArrayOf(0, 0, 0),
            "r49_holdout26" to intArrayOf(0, 0, 0)
        )

        for (r in allRows) {
            val explicitReason = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(r.source, r.candidate, r.targetLang)
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            val refinedReason = try {
                HyMt3Engine.verifyRefinedWeek(r.source, r.targetLang, SpokenLanguage.DA, r.candidate, emptyList())
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            val explicitVerdict = if (explicitReason == "OK") "PASS" else "FAIL"
            val refinedVerdict = if (refinedReason == "OK") "PASS" else "FAIL"
            val matchExplicit = explicitVerdict == r.expected
            val matchRefined = refinedVerdict == r.expected
            val stats = suiteStats.getValue(r.suite)
            stats[0]++
            if (matchExplicit) stats[1]++
            if (matchRefined) stats[2]++
            if (!matchExplicit || !matchRefined) {
                mismatches.add(
                    "${r.suite}:${r.id} expected=${r.expected} explicit=$explicitVerdict($explicitReason) refined=$refinedVerdict($refinedReason) | ${r.source} => ${r.candidate}"
                )
            }
            jsonItems.add(
                """  {"suite":${jsonStr(r.suite)},"id":${jsonStr(r.id)},"targetLang":${jsonStr(r.targetLang)},"expected":${jsonStr(r.expected)},"explicitReason":${jsonStr(explicitReason)},"refinedReason":${jsonStr(refinedReason)},"explicitVerdict":${jsonStr(explicitVerdict)},"refinedVerdict":${jsonStr(refinedVerdict)},"matchExplicit":$matchExplicit,"matchRefined":$matchRefined,"source":${jsonStr(r.source)},"candidate":${jsonStr(r.candidate)}}"""
            )
        }

        val export241Path = System.getProperty("dkapp.exportFee241Results")?.trim().orEmpty()
        val export215Path = System.getProperty("dkapp.exportFee215Results")?.trim().orEmpty()
        val exportPath = export241Path.ifEmpty { export215Path }
        if (exportPath.isNotEmpty()) {
            val file = java.io.File(exportPath)
            file.parentFile?.mkdirs()
            val s159 = suiteStats.getValue("fee159")
            val sH28 = suiteStats.getValue("holdout28")
            val sA28 = suiteStats.getValue("adversarial28")
            val sR26 = suiteStats.getValue("r49_holdout26")
            val summaryJson = buildString {
                append("{\n")
                append("  \"total\": ${allRows.size},\n")
                append("  \"suites\": {\n")
                append("    \"fee159\": {\"total\": ${s159[0]}, \"explicitMatched\": ${s159[1]}, \"refinedMatched\": ${s159[2]}},\n")
                append("    \"holdout28\": {\"total\": ${sH28[0]}, \"explicitMatched\": ${sH28[1]}, \"refinedMatched\": ${sH28[2]}},\n")
                append("    \"adversarial28\": {\"total\": ${sA28[0]}, \"explicitMatched\": ${sA28[1]}, \"refinedMatched\": ${sA28[2]}},\n")
                append("    \"r49_holdout26\": {\"total\": ${sR26[0]}, \"explicitMatched\": ${sR26[1]}, \"refinedMatched\": ${sR26[2]}}\n")
                append("  },\n")
                append("  \"mismatchCount\": ${mismatches.size},\n")
                append("  \"cases\": [\n")
                append(jsonItems.joinToString(",\n"))
                append("\n  ]\n}\n")
            }
            file.writeText(summaryJson, Charsets.UTF_8)
        }

        assertEquals(
            "Fee241 mismatches (${mismatches.size}/241)\n${mismatches.joinToString("\n")}",
            0,
            mismatches.size
        )
    }

    @Test
    fun all28R50FeeRegressionCasesMatchExpectedVerdicts() {
        data class R50Row(
            val id: String,
            val category: String,
            val lang: String,
            val source: String,
            val candidate: String,
            val expected: String
        )

        val rawJsonl = javaClass.getResourceAsStream("/mt/r50_holdout_fee_blind.jsonl")
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: error("Missing bundled resource /mt/r50_holdout_fee_blind.jsonl")
        val lines = rawJsonl.removePrefix("\uFEFF").lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        assertEquals("R50 holdout must have 28 rows", 28, lines.size)

        val rows = lines.map { line ->
            val obj = parseSimpleJsonObject(line)
            R50Row(
                id = obj.getValue("id"),
                category = obj.getValue("category"),
                lang = obj.getValue("lang"),
                source = obj.getValue("src"),
                candidate = obj.getValue("out"),
                expected = obj.getValue("expected")
            )
        }

        val mismatches = mutableListOf<String>()
        var directTp = 0; var directTn = 0; var directFp = 0; var directFn = 0
        var refinedTp = 0; var refinedTn = 0; var refinedFp = 0; var refinedFn = 0

        for (r in rows) {
            val target = if (r.lang == "en") {
                HyMt3PromptBuilder.TARGET_ENGLISH
            } else {
                HyMt3PromptBuilder.TARGET_CHINESE
            }
            val directReason = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(r.source, r.candidate, target)
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            val refinedReason = try {
                HyMt3Engine.verifyRefinedWeek(r.source, target, SpokenLanguage.DA, r.candidate, emptyList())
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            val directVerdict = if (directReason == "OK") "PASS" else "FAIL"
            val refinedVerdict = if (refinedReason == "OK") "PASS" else "FAIL"

            when {
                r.expected == "FAIL" && directVerdict == "FAIL" -> directTp++
                r.expected == "PASS" && directVerdict == "PASS" -> directTn++
                r.expected == "PASS" && directVerdict == "FAIL" -> directFp++
                r.expected == "FAIL" && directVerdict == "PASS" -> directFn++
            }
            when {
                r.expected == "FAIL" && refinedVerdict == "FAIL" -> refinedTp++
                r.expected == "PASS" && refinedVerdict == "PASS" -> refinedTn++
                r.expected == "PASS" && refinedVerdict == "FAIL" -> refinedFp++
                r.expected == "FAIL" && refinedVerdict == "PASS" -> refinedFn++
            }
            if (directVerdict != r.expected || refinedVerdict != r.expected) {
                mismatches.add(
                    "${r.id} [${r.category}] expected=${r.expected} direct=$directVerdict($directReason) refined=$refinedVerdict($refinedReason) | ${r.source} => ${r.candidate}"
                )
            }
        }

        assertEquals(
            "R50 mismatches (${mismatches.size}/28) direct(tp=$directTp,tn=$directTn,fp=$directFp,fn=$directFn) refined(tp=$refinedTp,tn=$refinedTn,fp=$refinedFp,fn=$refinedFn)\n${mismatches.joinToString("\n")}",
            0,
            mismatches.size
        )
    }

    @Test
    fun all32R51FeeRegressionCasesMatchExpectedVerdicts() {
        data class R51Row(
            val id: String,
            val category: String,
            val lang: String,
            val source: String,
            val candidate: String,
            val expected: String
        )

        val rawJsonl = javaClass.getResourceAsStream("/mt/r51_holdout_fee_blind.jsonl")
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: error("Missing bundled resource /mt/r51_holdout_fee_blind.jsonl")
        val lines = rawJsonl.removePrefix("\uFEFF").lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        assertEquals("R51 holdout must have 32 rows", 32, lines.size)

        val rows = lines.map { line ->
            val obj = parseSimpleJsonObject(line)
            R51Row(
                id = obj.getValue("id"),
                category = obj.getValue("category"),
                lang = obj.getValue("lang"),
                source = obj.getValue("src"),
                candidate = obj.getValue("out"),
                expected = obj.getValue("expected")
            )
        }

        val mismatches = mutableListOf<String>()
        var directTp = 0; var directTn = 0; var directFp = 0; var directFn = 0
        var refinedTp = 0; var refinedTn = 0; var refinedFp = 0; var refinedFn = 0

        for (r in rows) {
            val target = if (r.lang == "en") {
                HyMt3PromptBuilder.TARGET_ENGLISH
            } else {
                HyMt3PromptBuilder.TARGET_CHINESE
            }
            val directReason = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(r.source, r.candidate, target)
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            val refinedReason = try {
                HyMt3Engine.verifyRefinedWeek(r.source, target, SpokenLanguage.DA, r.candidate, emptyList())
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            val directVerdict = if (directReason == "OK") "PASS" else "FAIL"
            val refinedVerdict = if (refinedReason == "OK") "PASS" else "FAIL"

            when {
                r.expected == "FAIL" && directVerdict == "FAIL" -> directTp++
                r.expected == "PASS" && directVerdict == "PASS" -> directTn++
                r.expected == "PASS" && directVerdict == "FAIL" -> directFp++
                r.expected == "FAIL" && directVerdict == "PASS" -> directFn++
            }
            when {
                r.expected == "FAIL" && refinedVerdict == "FAIL" -> refinedTp++
                r.expected == "PASS" && refinedVerdict == "PASS" -> refinedTn++
                r.expected == "PASS" && refinedVerdict == "FAIL" -> refinedFp++
                r.expected == "FAIL" && refinedVerdict == "PASS" -> refinedFn++
            }
            if (directVerdict != r.expected || refinedVerdict != r.expected) {
                mismatches.add(
                    "${r.id} [${r.category}] expected=${r.expected} direct=$directVerdict($directReason) refined=$refinedVerdict($refinedReason) | ${r.source} => ${r.candidate}"
                )
            }
        }

        assertEquals(
            "R51 mismatches (${mismatches.size}/32) direct(tp=$directTp,tn=$directTn,fp=$directFp,fn=$directFn) refined(tp=$refinedTp,tn=$refinedTn,fp=$refinedFp,fn=$refinedFn)\n${mismatches.joinToString("\n")}",
            0,
            mismatches.size
        )
    }

    @Test
    fun all36R52FeeRegressionCasesMatchExpectedVerdicts() {
        data class R52Row(
            val id: String,
            val category: String,
            val lang: String,
            val source: String,
            val candidate: String,
            val expected: String
        )

        val rawJsonl = javaClass.getResourceAsStream("/mt/r52_holdout_fee_blind.jsonl")
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: error("Missing bundled resource /mt/r52_holdout_fee_blind.jsonl")
        val lines = rawJsonl.removePrefix("\uFEFF").lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        assertEquals("R52 holdout must have 36 rows", 36, lines.size)

        val rows = lines.map { line ->
            val obj = parseSimpleJsonObject(line)
            R52Row(
                id = obj.getValue("id"),
                category = obj.getValue("category"),
                lang = obj.getValue("lang"),
                source = obj.getValue("src"),
                candidate = obj.getValue("out"),
                expected = obj.getValue("expected")
            )
        }

        val mismatches = mutableListOf<String>()
        for (r in rows) {
            val target = if (r.lang == "en") {
                HyMt3PromptBuilder.TARGET_ENGLISH
            } else {
                HyMt3PromptBuilder.TARGET_CHINESE
            }
            val directReason = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(r.source, r.candidate, target)
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            val refinedReason = try {
                HyMt3Engine.verifyRefinedWeek(r.source, target, SpokenLanguage.DA, r.candidate, emptyList())
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            val directVerdict = if (directReason == "OK") "PASS" else "FAIL"
            val refinedVerdict = if (refinedReason == "OK") "PASS" else "FAIL"
            if (directVerdict != r.expected || refinedVerdict != r.expected) {
                mismatches.add(
                    "${r.id} [${r.category}] expected=${r.expected} direct=$directVerdict($directReason) refined=$refinedVerdict($refinedReason)"
                )
            }
        }
        assertEquals("R52 mismatches (${mismatches.size}/36):\n${mismatches.joinToString("\n")}", 0, mismatches.size)
    }

    @Test
    fun r53OrderedToolTaxonomyAndUnitDropControlsMatchBothEntries() {
        data class Case(val id: String, val target: String, val src: String, val cand: String, val shouldPass: Boolean)
        val zh = HyMt3PromptBuilder.TARGET_CHINESE
        val en = HyMt3PromptBuilder.TARGET_ENGLISH
        val cases = listOf(
            // Same product, different wording (PASS)
            Case("R53-SAME-PROD-ZH", zh, "Skruenøglen koster 145 kr. inkl. moms.", "扳手145丹麦克朗，含税。", true),
            Case("R53-SAME-PROD-EN", en, "Borehammeren koster 880 kr. ekskl. moms.", "The rotary hammer is 880 kr. excl. VAT.", true),
            // Different tools, same price, VAT/polarity contrast
            Case("R53-TOOLS-SAMEPRICE-ZH-OK", zh, "Skruenøglen koster 145 kr. inkl. moms, og borehammeren koster 145 kr. ekskl. moms.", "电锤145克朗（不含税），扳手145克朗（含税）。", true),
            Case("R53-TOOLS-SAMEPRICE-ZH-VAT-SWAP", zh, "Skruenøglen koster 145 kr. inkl. moms, og borehammeren koster 145 kr. ekskl. moms.", "电锤145克朗（含税），扳手145克朗（不含税）。", false),
            Case("R53-ROTARY-VS-IMPACT-ZH-OK", zh, "Borehammeren koster 880 kr. inkl. moms, og slagboremaskinen koster 880 kr. ekskl. moms.", "冲击钻880克朗（不含税），电锤880克朗（含税）。", true),
            Case("R53-ROTARY-VS-HAMMER-ZH-MISMATCH", zh, "Borehammeren koster 880 kr. inkl. moms.", "锤子880克朗（含税）。", false),
            Case("R53-HAMMERDRILL-VS-HAMMER-EN-SWAP", en, "Slagboremaskinen koster 500 kr. inkl. moms, og kløfthammeren koster 500 kr. ekskl. moms.", "The claw hammer costs 500 kr. incl. VAT, and the hammer drill costs 500 kr. excl. VAT.", false),
            Case("R53-HAMMERDRILL-VS-DRILL-EN-OK", en, "Slagboremaskinen koster 500 kr. inkl. moms, og akku-boremaskinen koster 500 kr. ekskl. moms.", "The cordless drill costs 500 kr. excl. VAT, and the hammer drill costs 500 kr. incl. VAT.", true),
            // Swapped prices (FAIL)
            Case("R53-SWAP-PRICE-ZH", zh, "Skruetrækkeren koster 95 kr. inkl. moms, og svensknøglen koster 180 kr. inkl. moms.", "活动扳手95克朗（含税），螺丝刀180克朗（含税）。", false),
            Case("R53-SWAP-PRICE-EN", en, "Skruetrækkeren koster 95 kr. inkl. moms, og svensknøglen koster 180 kr. inkl. moms.", "The adjustable wrench costs 95 kr. incl. VAT, and the screwdriver costs 180 kr. incl. VAT.", false),
            // Dropped vs preserved pricing unit
            Case("R53-UNIT-DROP-FLASKE-ZH", zh, "Træolie sælges til 128 kr. pr. flaske inkl. moms.", "木器油128克朗（含税）。", false),
            Case("R53-UNIT-KEEP-FLASKE-ZH", zh, "Træolie sælges til 128 kr. pr. flaske inkl. moms.", "木器油每瓶128克朗（含税）。", true),
            Case("R53-UNIT-DROP-PAKKE-EN", en, "Klemmen koster 58 kr. pr. pakke inkl. moms.", "The clamp costs 58 kr. incl. VAT.", false),
            Case("R53-UNIT-KEEP-PAKKE-EN", en, "Klemmen koster 58 kr. pr. pakke inkl. moms.", "The clamp costs 58 kr. per pack incl. VAT.", true),
            Case("R53-UNIT-DROP-KG-ZH", zh, "Sand koster 18 kr. pr. kg ekskl. moms.", "沙子18克朗（不含税）。", false),
            Case("R53-UNIT-KEEP-KG-ZH", zh, "Sand koster 18 kr. pr. kg ekskl. moms.", "沙子每公斤18克朗（不含税）。", true)
        )

        val mismatches = mutableListOf<String>()
        for (c in cases) {
            val directReason = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(c.src, c.cand, c.target)
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            val refinedReason = try {
                HyMt3Engine.verifyRefinedWeek(c.src, c.target, SpokenLanguage.DA, c.cand, emptyList())
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            if ((directReason == "OK") != c.shouldPass || (refinedReason == "OK") != c.shouldPass) {
                mismatches.add("${c.id} expectedPass=${c.shouldPass} direct=$directReason refined=$refinedReason")
            }
        }
        assertEquals("R53 control mismatches:\n${mismatches.joinToString("\n")}", 0, mismatches.size)
    }

    @Test
    fun r52GeneralizedShippingUnitAndReorderControlsMatchBothEntries() {
        data class Case(val id: String, val target: String, val src: String, val cand: String, val shouldPass: Boolean)
        val zh = HyMt3PromptBuilder.TARGET_CHINESE
        val en = HyMt3PromptBuilder.TARGET_ENGLISH
        val cases = listOf(
            // Symmetric tools reorder & polarity flip
            Case("R52-TOOL-REORDER-OK", en, "Vinkelsliberen koster 735 kr. inkl. moms, og stiksaven koster 590 kr. ekskl. moms.", "The jigsaw is 590 kr. excl. VAT, and the angle grinder is 735 kr. incl. VAT.", true),
            Case("R52-TOOL-REORDER-FLIP", en, "Vinkelsliberen koster 735 kr. inkl. moms, og stiksaven koster 590 kr. ekskl. moms.", "The jigsaw is 590 kr. incl. VAT, and the angle grinder is 735 kr. excl. VAT.", false),
            // Free shipping synonyms (DA/EN/ZH)
            Case("R52-SHIP-COMP-EN", en, "Håndklædet koster 118 kr. inkl. moms med fri fragt.", "The towel costs 118 kr. incl. VAT with complimentary shipping.", true),
            Case("R52-SHIP-INCLUDED-EN", en, "The price is 120 kr. incl. shipping.", "The price is 120 kr., shipping included.", true),
            Case("R52-SHIP-FRAGTFREE-EN", en, "Håndklædet koster 118 kr. inkl. moms med fragtfri levering.", "The towel costs 118 kr. incl. VAT with free delivery.", true),
            Case("R52-SHIP-NO-CHARGE-EN", en, "Malerpenslen koster 68 kr. inkl. moms uden fragtgebyr.", "The paintbrush costs 68 kr. incl. VAT with no delivery charge.", true),
            Case("R52-SHIP-NO-CHARGE-ZH", zh, "Malerpenslen koster 68 kr. inkl. moms uden fragtgebyr.", "油漆刷68克朗（含税），免配送费。", true),
            Case("R52-SHIP-NO-CHARGE-TAX-FLIP", en, "Malerpenslen koster 68 kr. inkl. moms uden fragtgebyr.", "The paintbrush costs 68 kr. excl. VAT with no delivery charge.", false),
            Case("R52-SHIP-UNPROMPTED-GIFT", en, "Vandhanen koster 675 kr. inkl. moms.", "The faucet costs 675 kr. incl. VAT plus a complimentary storage bag.", false),
            Case("R52-SHIP-UNPROMPTED-FREE", zh, "Rygsækken koster 460 kr. inkl. moms.", "背包460克朗（含税），免费配送。", false),
            // Container / packaging unit parity & swaps
            Case("R52-UNIT-BOTTLE-OK", en, "Kølervæske koster 84 kr. pr. flaske ekskl. moms.", "Coolant costs 84 kr. per bottle excl. VAT.", true),
            Case("R52-UNIT-BOTTLE-ZH-OK", zh, "Kølervæske koster 84 kr. pr. flaske ekskl. moms.", "冷却液每瓶84克朗，不含税。", true),
            Case("R52-UNIT-BOTTLE-BOX-SWAP", en, "Kølervæske koster 84 kr. pr. flaske ekskl. moms.", "Coolant costs 84 kr. per box excl. VAT.", false),
            Case("R52-UNIT-BOTTLE-BOX-ZH-SWAP", zh, "Kølervæske koster 84 kr. pr. flaske ekskl. moms.", "冷却液每箱84克朗，不含税。", false),
            Case("R52-UNIT-BAG-PACK-SWAP", en, "Skruer koster 45 kr. pr. pose inkl. moms.", "Screws cost 45 kr. per pack incl. VAT.", false),
            Case("R52-UNIT-CAN-JAR-SWAP", en, "Maling koster 199 kr. pr. dåse inkl. moms.", "Paint costs 199 kr. per jar incl. VAT.", false),
            Case("R52-UNIT-ROLL-SHEET-SWAP", zh, "Tape koster 35 kr. pr. rulle ekskl. moms.", "胶带每张35克朗，不含税。", false),
            Case("R52-UNIT-PALLET-BUCKET-SWAP", en, "Fliser koster 1200 kr. pr. palle ekskl. moms.", "Tiles cost 1200 kr. per bucket excl. VAT.", false)
        )

        val mismatches = mutableListOf<String>()
        for (c in cases) {
            val directReason = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(c.src, c.cand, c.target)
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            val refinedReason = try {
                HyMt3Engine.verifyRefinedWeek(c.src, c.target, SpokenLanguage.DA, c.cand, emptyList())
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            val directPass = (directReason == "OK")
            val refinedPass = (refinedReason == "OK")
            if (directPass != c.shouldPass || refinedPass != c.shouldPass) {
                mismatches.add("${c.id} expectedPass=${c.shouldPass} direct=$directReason refined=$refinedReason")
            }
        }
        assertEquals("R52 control mismatches:\n${mismatches.joinToString("\n")}", 0, mismatches.size)
    }

    @Test
    fun r51GeneralizedReorderTierVatAndFreeShippingControlsMatchBothEntries() {
        data class Case(val id: String, val target: String, val src: String, val cand: String, val shouldPass: Boolean)
        val zh = HyMt3PromptBuilder.TARGET_CHINESE
        val en = HyMt3PromptBuilder.TARGET_ENGLISH
        val cases = listOf(
            // Cross-clause reorder (valid) & polarity/currency swaps (must fail)
            Case("R51-REORDER-ZH-OK", zh, "Skærmbeskytteren koster 85 kr. inkl. moms, og tastaturet koster 320 kr. ekskl. moms.", "键盘320克朗（不含税），屏幕保护膜85克朗（含税）。", true),
            Case("R51-REORDER-EN-OK", en, "The adapter costs 110 kr. inkl. moms, og lampen koster 260 kr. ekskl. moms.", "The lamp costs 260 kr. excl. VAT, and the adapter costs 110 kr. incl. VAT.", true),
            Case("R51-REORDER-ZH-FLIP", zh, "Opladeren koster 145 kr. inkl. moms, og strømkablet koster 95 kr. ekskl. moms.", "电源线95克朗（含税），充电器145克朗（不含税）。", false),
            Case("R51-REORDER-EN-FLIP", en, "Kaffekværnen koster 645 kr. inkl. moms, og elkedlen koster 375 kr. ekskl. moms.", "The electric kettle is 375 kr. incl. VAT, and the coffee grinder is 645 kr. excl. VAT.", false),
            // Danish compound tier/plan words & currency/tax swap checks
            Case("R51-TIER-ZH-OK", zh, "Grundplan koster 99 EUR inkl. moms. Enterpriseversion koster 99 DKK ekskl. moms.", "基础档99欧元（含税），企业版99丹麦克朗（不含税）。", true),
            Case("R51-TIER-EN-OK", en, "Plusabonnement koster 150 SEK inkl. moms. Topniveau koster 150 NOK ekskl. moms.", "The plus plan is 150 SEK incl. VAT. The top tier is 150 NOK excl. VAT.", true),
            Case("R51-TIER-BIZ-OK", zh, "Erhvervspakke koster 400 DKK ekskl. moms. Privatabonnement koster 400 DKK inkl. moms.", "商务版400丹麦克朗（不含税），个人版400丹麦克朗（含税）。", true),
            Case("R51-TIER-CURR-SWAP", zh, "Basisplan koster 120 EUR inkl. moms. Proplan koster 120 DKK ekskl. moms.", "基础档120丹麦克朗（含税），专业档120欧元（不含税）。", false),
            Case("R51-TIER-TAX-SWAP", en, "Standardpakke koster 180 DKK inkl. moms. Premiummodel koster 180 DKK ekskl. moms.", "The standard plan is 180 DKK excl. VAT. The premium model is 180 DKK incl. VAT.", false),
            // ZH VAT full-term synonyms & polarity flips
            Case("R51-VAT-EXCL-1", zh, "Maskinen koster 540 kr. ekskl. moms.", "机器540克朗（不包含增值税）。", true),
            Case("R51-VAT-EXCL-2", zh, "Maskinen koster 540 kr. ekskl. moms.", "机器540克朗（不计增值税）。", true),
            Case("R51-VAT-EXCL-3", zh, "Maskinen koster 540 kr. ekskl. moms.", "机器540克朗（未含增值税）。", true),
            Case("R51-VAT-EXCL-4", zh, "Maskinen koster 540 kr. ekskl. moms.", "机器540克朗（未含税）。", true),
            Case("R51-VAT-EXCL-5", zh, "Maskinen koster 540 kr. ekskl. moms.", "机器540克朗（税前）。", true),
            Case("R51-VAT-EXCL-6", zh, "Maskinen koster 540 kr. ekskl. moms.", "机器540克朗（另计增值税）。", true),
            Case("R51-VAT-INCL-1", zh, "Maskinen koster 540 kr. inkl. moms.", "机器540克朗（包含增值税）。", true),
            Case("R51-VAT-INCL-2", zh, "Maskinen koster 540 kr. inkl. moms.", "机器540克朗（已含增值税）。", true),
            Case("R51-VAT-INCL-3", zh, "Maskinen koster 540 kr. inkl. moms.", "机器540克朗（税后）。", true),
            Case("R51-VAT-FLIP-EXCL-TO-INCL", zh, "Maskinen koster 540 kr. ekskl. moms.", "机器540克朗（含增值税）。", false),
            Case("R51-VAT-FLIP-INCL-TO-EXCL", zh, "Maskinen koster 540 kr. inkl. moms.", "机器540克朗（不含增值税）。", false),
            // EN / DA free-shipping synonyms & unprompted invention checks
            Case("R51-SHIP-COMP-DELIVERY", en, "Lampen koster 120 kr. inkl. moms med gratis levering.", "The lamp costs 120 kr. incl. VAT with complimentary delivery.", true),
            Case("R51-SHIP-FREE-POSTAGE", en, "Lampen koster 120 kr. inkl. moms med fri fragt.", "The lamp costs 120 kr. incl. VAT, free postage.", true),
            Case("R51-SHIP-FREE-FREIGHT", en, "Lampen koster 120 kr. inkl. moms med gratis fragt.", "The lamp costs 120 kr. incl. VAT, free freight.", true),
            Case("R51-SHIP-NO-DELIV-CHARGE", en, "Lampen koster 120 kr. inkl. moms med fri fragt.", "The lamp costs 120 kr. incl. VAT, no delivery charge.", true),
            Case("R51-SHIP-NO-SHIP-FEE", en, "Lampen koster 120 kr. inkl. moms med gratis levering.", "The lamp costs 120 kr. incl. VAT, no shipping fee.", true),
            Case("R51-SHIP-ZERO-DELIV-FEE", en, "Lampen koster 120 kr. inkl. moms med fri fragt.", "The lamp costs 120 kr. incl. VAT, zero delivery fee.", true),
            Case("R51-SHIP-UNPROMPTED-FREE-DELIV", en, "Lampen koster 120 kr. inkl. moms.", "The lamp costs 120 kr. incl. VAT, free delivery.", false),
            Case("R51-SHIP-UNPROMPTED-NO-FEE", en, "Lampen koster 120 kr. inkl. moms.", "The lamp costs 120 kr. incl. VAT, no shipping fee.", false)
        )

        val mismatches = mutableListOf<String>()
        for (c in cases) {
            val directReason = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(c.src, c.cand, c.target)
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            val refinedReason = try {
                HyMt3Engine.verifyRefinedWeek(c.src, c.target, SpokenLanguage.DA, c.cand, emptyList())
                "OK"
            } catch (e: TranslationReviewRequired) {
                e.reason
            }
            val directOk = directReason == "OK"
            val refinedOk = refinedReason == "OK"
            if (directOk != c.shouldPass || refinedOk != c.shouldPass) {
                mismatches.add("${c.id} expectedPass=${c.shouldPass} direct=$directReason refined=$refinedReason | ${c.src} => ${c.cand}")
            }
        }
        assertEquals("R51 controls mismatches (${mismatches.size}/${cases.size})\n${mismatches.joinToString("\n")}", 0, mismatches.size)
    }

    private fun parseSimpleJsonObject(json: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        var i = 0
        fun skipWs() {
            while (i < json.length && json[i].isWhitespace()) i++
        }
        fun readString(): String {
            check(i < json.length && json[i] == '"') { "Expected string at $i in $json" }
            i++
            val sb = StringBuilder()
            while (i < json.length) {
                val ch = json[i++]
                if (ch == '"') return sb.toString()
                if (ch == '\\' && i < json.length) {
                    when (val esc = json[i++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            val hex = json.substring(i, i + 4)
                            sb.append(hex.toInt(16).toChar())
                            i += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(ch)
                }
            }
            error("Unterminated string in $json")
        }
        skipWs()
        check(i < json.length && json[i] == '{') { "Expected '{' in $json" }
        i++
        while (true) {
            skipWs()
            if (i < json.length && json[i] == '}') break
            val key = readString()
            skipWs()
            check(i < json.length && json[i] == ':') { "Expected ':' after $key" }
            i++
            skipWs()
            val value = readString()
            result[key] = value
            skipWs()
            if (i < json.length && json[i] == ',') {
                i++
                continue
            }
            break
        }
        return result
    }

    private fun jsonStr(s: String): String = buildString {
        append('"')
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }

    private fun parseCsv(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val currentRow = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') {
                        field.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> {
                        currentRow.add(field.toString())
                        field.setLength(0)
                    }
                    '\r' -> Unit
                    '\n' -> {
                        currentRow.add(field.toString())
                        field.setLength(0)
                        if (currentRow.any { it.isNotEmpty() }) {
                            rows.add(currentRow.toList())
                        }
                        currentRow.clear()
                    }
                    else -> field.append(ch)
                }
            }
            i++
        }
        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(field.toString())
            if (currentRow.any { it.isNotEmpty() }) {
                rows.add(currentRow.toList())
            }
        }
        return rows
    }

    @Test
    fun r54PriceGeneralRulesAndCounterfactualNegatives() {
        data class Case(val id: String, val target: String, val src: String, val out: String, val expectPass: Boolean)
        val cases = listOf(
            // R53F04 neutral shipping polarity + counterfactuals (do NOT assert claw-hammer specificity approval)
            Case("R54-F04-NEUTRAL-PASS-ZH", "中文", "Hammeren i Kolding koster 186 kr. med gratis fragt, men skruenøglen koster 186 kr. uden gratis fragt.", "科灵的锤子186克朗且免运费，但扳手186克朗且不免运费。", true),
            Case("R54-F04-FLIP-SHIP-1-ZH", "中文", "Hammeren i Kolding koster 186 kr. med gratis fragt, men skruenøglen koster 186 kr. uden gratis fragt.", "科灵的锤子186克朗且免运费，但扳手186克朗且免运费。", false),
            Case("R54-F04-FLIP-SHIP-2-ZH", "中文", "Hammeren i Kolding koster 186 kr. med gratis fragt, men skruenøglen koster 186 kr. uden gratis fragt.", "科灵的锤子186克朗且不免运费，但扳手186克朗且免运费。", false),
            Case("R54-F04-SPEC-WRONG-TOOL-ZH", "中文", "Hammeren i Kolding koster 186 kr. med gratis fragt, men skruenøglen koster 186 kr. uden gratis fragt.", "科灵的电锤186克朗且免运费，但扳手186克朗且不免运费。", false),
            Case("R54-F04-BUBAOYOU-ZH", "中文", "Skruenøglen koster 186 kr. uden gratis fragt.", "扳手186克朗且不包邮。", true),
            Case("R54-F04-BUHANMIAN-ZH", "中文", "Skruenøglen koster 186 kr. uden gratis fragt.", "扳手186克朗且不含免运费。", true),
            // R53F05 rental + tax clause reorder + counterfactuals
            Case("R54-F05-REORDER-RENT-ZH", "中文", "Borehammeren udlejes for 335 kr. ekskl. moms, og skruenøglen udlejes for 94 kr. inkl. moms.", "扳手含税租金94克朗，电锤不含税租金335克朗。", true),
            Case("R54-F05-RENT-TO-SALE-ZH", "中文", "Borehammeren udlejes for 335 kr. ekskl. moms, og skruenøglen udlejes for 94 kr. inkl. moms.", "扳手含税出售94克朗，电锤不含税出售335克朗。", false),
            Case("R54-F05-SWAP-PRICE-ZH", "中文", "Borehammeren udlejes for 335 kr. ekskl. moms, og skruenøglen udlejes for 94 kr. inkl. moms.", "扳手含税租金335克朗，电锤不含税租金94克朗。", false),
            Case("R54-F05-SWAP-TAX-ZH", "中文", "Borehammeren udlejes for 335 kr. ekskl. moms, og skruenøglen udlejes for 94 kr. inkl. moms.", "扳手不含税租金94克朗，电锤含税租金335克朗。", false),
            Case("R54-R51F06-PERIOD-RENT-ZH", "中文", "Skurvognen udlejes til 1480 kr. pr. uge ekskl. moms.", "工地活动房每周1480克朗，不含税。", true),
            Case("R54-R51F06-RENT-TO-SALE-ZH", "中文", "Skurvognen udlejes til 1480 kr. pr. uge ekskl. moms.", "工地活动房每周出售1480克朗，不含税。", false),
            Case("R54-R51F06-DROP-PERIOD-ZH", "中文", "Skurvognen udlejes til 1480 kr. pr. uge ekskl. moms.", "工地活动房1480克朗，不含税。", false),
            // R53F19 spanner + fronting locative comma + counterfactuals
            Case("R54-F19-SPANNER-VAT-EN", "英语", "I Odense koster skruenøglen 137 kr. inkl. moms.", "In Odense, the spanner costs 137 kr. incl. VAT.", true),
            Case("R54-F19-WRONG-TOOL-EN", "英语", "I Odense koster skruenøglen 137 kr. inkl. moms.", "In Odense, the screwdriver costs 137 kr. incl. VAT.", false),
            Case("R54-F19-VAT-FLIP-EN", "英语", "I Odense koster skruenøglen 137 kr. inkl. moms.", "In Odense, the spanner costs 137 kr. excl. VAT.", false),
            Case("R54-F19-WRONG-CITY-EN", "英语", "I Odense koster skruenøglen 137 kr. inkl. moms.", "In Aarhus, the spanner costs 137 kr. incl. VAT.", false),
            // R53F22 free returns polarity & promo separation + counterfactuals
            Case("R54-F22-FREE-RETURNS-EN", "英语", "Hammeren i Aarhus koster 149 kr. med gratis returnering, mens skruetrækkeren koster 149 kr. uden gratis returnering.", "The hammer in Aarhus costs 149 kr. with free returns, while the screwdriver costs 149 kr. without free returns.", true),
            Case("R54-F22-FLIP-RETURN-1-EN", "英语", "Hammeren i Aarhus koster 149 kr. med gratis returnering, mens skruetrækkeren koster 149 kr. uden gratis returnering.", "The hammer in Aarhus costs 149 kr. with free returns, while the screwdriver costs 149 kr. with free returns.", false),
            Case("R54-F22-FLIP-RETURN-2-EN", "英语", "Hammeren i Aarhus koster 149 kr. med gratis returnering, mens skruetrækkeren koster 149 kr. uden gratis returnering.", "The hammer in Aarhus costs 149 kr. without free returns, while the screwdriver costs 149 kr. with free returns.", false),
            Case("R54-F22-NEG-RETURN-ZH", "中文", "Skruetrækkeren koster 149 kr. uden gratis returnering.", "螺丝刀149克朗且不免退货。", true),
            Case("R54-F22-FLIP-RETURN-ZH", "中文", "Skruetrækkeren koster 149 kr. uden gratis returnering.", "螺丝刀149克朗且免费退货。", false),
            // R53F27 cancellation deadline + counterfactuals
            Case("R54-F27-CANCEL-16D-EN", "英语", "Vinkelsliberen i Varde koster 592 kr. inkl. moms og kan annulleres inden 16 dage.", "The angle grinder in Varde costs 592 kr. incl. VAT and can be cancelled within 16 days.", true),
            Case("R54-F27-WRONG-DAYS-EN", "英语", "Vinkelsliberen i Varde koster 592 kr. inkl. moms og kan annulleres inden 16 dage.", "The angle grinder in Varde costs 592 kr. incl. VAT and can be cancelled within 14 days.", false),
            Case("R54-F27-OMITTED-CANCEL-EN", "英语", "Vinkelsliberen i Varde koster 592 kr. inkl. moms og kan annulleres inden 16 dage.", "The angle grinder in Varde costs 592 kr. incl. VAT.", false),
            Case("R54-F27-FAB-CANCEL-EN", "英语", "Vinkelsliberen i Varde koster 592 kr. inkl. moms.", "The angle grinder in Varde costs 592 kr. incl. VAT and can be cancelled within 16 days.", false)
        )
        for (c in cases) {
            val actualPass = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(c.src, c.out, c.target)
                true
            } catch (_: NumberReviewRequired) {
                false
            }
            assertEquals("${c.id} expectedPass=${c.expectPass} actualPass=$actualPass", c.expectPass, actualPass)
        }
    }

    @Test
    fun verifyR55PromotedR54Blind36Regression() {
        data class Case(val id: String, val target: String, val src: String, val out: String, val expectPass: Boolean)
        val cases = listOf(
            Case("R54F01", "中文", "I Skagen får man ikke gratis levering på høvlen til 263 kr., men saven til 263 kr. inkluderer gratis levering.", "在斯卡恩，这把售价263克朗的刨子不含免运费，但263克朗的锯子包含免运费。", true),
            Case("R54F02", "中文", "I Thisted inkluderer vaterpasset til 279 kr. gratis levering, men skruenøglen til 279 kr. gør det ikke.", "在蒂斯泰兹，这把279克朗的水平仪包含免运费，但279克朗的扳手也包含免运费。", false),
            Case("R54F03", "中文", "Tangens pris i Grenaa er 194 kr. uden fri returret, hvorimod stemmejernet til 194 kr. har fri returret.", "在格雷诺，钳子194克朗且不享受免费退货，而凿子194克朗且享受免费退货。", true),
            Case("R54F04", "中文", "I Skive sælges skraberen til 208 kr. med fri returret, og filen til 208 kr. uden fri returret.", "在斯基沃，刮刀售价208克朗且不享受免费退货，锉刀售价208克朗且享受免费退货。", false),
            Case("R54F05", "中文", "En båndsliber udlejes for 412 kr. ekskl. moms i Aabenraa, mens en bajonetsav udlejes for 526 kr. inkl. moms.", "在奥本罗，往复锯含税租金526克朗，带式砂光机不含税租金412克朗。", true),
            Case("R54F06", "中文", "I Tønder udlejes højtryksrenseren for 638 kr. inkl. moms, og løvblæseren udlejes for 284 kr. ekskl. moms.", "在滕德，吹叶机含税租金284克朗，高压清洗机不含税租金638克朗。", false),
            Case("R54F07", "中文", "Til daglig leje i Middelfart koster fugesprøjten 155 kr. inkl. moms, og rystepudseren koster 347 kr. ekskl. moms.", "在米泽尔法特，平板砂光机不含税日租金347克朗，填缝枪含税日租金155克朗。", true),
            Case("R54F08", "中文", "I Nyborg udlejes fliseskæreren for 489 kr. ekskl. moms, og varmedetektoren udlejes for 231 kr. inkl. moms.", "在尼堡，热成像仪含税售价489克朗，瓷砖切割机不含税售价231克朗。", false),
            Case("R54F09", "中文", "Værkstedet i Kalundborg sælger en almindelig skruenøgle til 143 kr. inkl. moms.", "卡伦堡的修理铺以含税143克朗出售一把普通扳手。", true),
            Case("R54F10", "中文", "Butikken i Korsør tilbyder en skruenøgle til 159 kr. ekskl. moms.", "科瑟尔的商店以不含税159克朗出售一把棘轮扭矩套筒扳手。", false),
            Case("R54F11", "中文", "En robust hammer koster 177 kr. inkl. moms hos forhandleren i Ringkøbing.", "在灵克宾的经销商处，一把结实的锤子含税售价177克朗。", true),
            Case("R54F12", "中文", "Forhandleren i Ikast sælger en hammer til 168 kr. inkl. moms.", "伊卡斯特的经销商以含税168克朗出售一把液压破碎锤。", false),
            Case("R54F13", "中文", "Hæftepistolen i Rønne er prissat til 294 kr. ekskl. moms pr. stk.", "伦讷的钉枪每件294克朗，不含增值税。", true),
            Case("R54F14", "中文", "Limpistolen i Hobro er prissat til 257 kr. ekskl. moms pr. stk.", "霍布罗的热熔胶枪每件257克朗，含增值税。", false),
            Case("R54F15", "中文", "Bestillingen på overfræseren i Helsingør koster 864 kr. inkl. moms og kan annulleres inden 18 dage.", "赫尔辛格的修边机订单含税864克朗，可在18天内取消。", true),
            Case("R54F16", "中文", "Bestillingen på kapsaven i Hjørring koster 912 kr. ekskl. moms og kan annulleres inden 28 dage.", "约灵的斜切锯订单不含税912克朗，可在14天内取消。", false),
            Case("R54F17", "中文", "Varmluftpistolen i Struer koster 326 kr. inkl. moms med fuld refusion inden 12 dage.", "斯特鲁尔的热风枪含税326克朗，12天内可全额退款。", true),
            Case("R54F18", "中文", "Multiværktøjet i Faaborg koster 448 kr. inkl. moms med fuld refusion inden 25 dage.", "福堡的多功能工具含税448克朗，退款须另付20克朗手续费。", false),
            Case("R54F19", "英语", "I Assens følger der ikke gratis fragt med håndsavens pris på 271 kr., men høvlen til 271 kr. sendes gratis.", "In Assens, the 271 kr. handsaw does not include free shipping, while the 271 kr. planer ships for free.", true),
            Case("R54F20", "英语", "I Ebeltoft sendes savbukken til 283 kr. gratis, men klammerpistolen til 283 kr. sendes ikke gratis.", "In Ebeltoft, the 283 kr. sawhorse ships for free, and the 283 kr. staple gun also ships for free.", false),
            Case("R54F21", "英语", "I Løgstør har donkraften til 319 kr. ingen gratis retur, mens dækjernet til 319 kr. har gratis retur.", "In Løgstør, the 319 kr. jack has no free returns, whereas the 319 kr. tire lever comes with free returns.", true),
            Case("R54F22", "英语", "I Grindsted er der gratis retur på spartlen til 127 kr., men ikke på pudsebrættet til 127 kr.", "In Grindsted, the 127 kr. putty knife has no free returns, while the 127 kr. plastering float has free returns.", false),
            Case("R54F23", "英语", "En rørskærer udlejes til 364 kr. inkl. moms i Nakskov, og en boltsaks udlejes til 219 kr. ekskl. moms.", "In Nakskov, a bolt cutter rents for 219 kr. excl. VAT, and a pipe cutter rents for 364 kr. incl. VAT.", true),
            Case("R54F24", "英语", "I Kerteminde udlejes en fliserenser for 476 kr. ekskl. moms, mens en malerulle-station udlejes for 252 kr. inkl. moms.", "In Kerteminde, a paint roller station rents for 252 kr. excl. VAT, while a tile cleaner rents for 476 kr. incl. VAT.", false),
            Case("R54F25", "英语", "Ved ugentlig leje i Odder koster en affugter 583 kr. ekskl. moms, og en byggelampe koster 197 kr. inkl. moms.", "For weekly rental in Odder, a work light is 197 kr. incl. VAT, and a dehumidifier is 583 kr. excl. VAT.", true),
            Case("R54F26", "英语", "I Vejen udlejes et jordbor for 649 kr. inkl. moms, og en pælerammer udlejes for 418 kr. ekskl. moms.", "In Vejen, a post driver sells for 649 kr. excl. VAT, and an earth auger sells for 418 kr. incl. VAT.", false),
            Case("R54F27", "英语", "Isenkræmmeren i Ribe fører en skruenøgle til 134 kr. inkl. moms.", "The hardware shop in Ribe stocks a spanner for 134 kr. incl. VAT.", true),
            Case("R54F28", "英语", "Værktøjshuset i Bogense sælger en skruenøgle til 152 kr. ekskl. moms.", "The tool shop in Bogense sells a calibrated hydraulic torque spanner for 152 kr. excl. VAT.", false),
            Case("R54F29", "英语", "En let hammer koster 161 kr. ekskl. moms i butikken i Maribo.", "A light hammer costs 161 kr. excl. VAT at the store in Maribo.", true),
            Case("R54F30", "英语", "Byggemarkedet i Rudkøbing har en hammer til 173 kr. inkl. moms.", "The DIY store in Rudkøbing offers a pneumatic demolition hammer for 173 kr. incl. VAT.", false),
            Case("R54F31", "英语", "Fugemassen i Brande koster 88 kr. inkl. moms pr. tube.", "The sealant in Brande costs 88 kr. incl. VAT per tube.", true),
            Case("R54F32", "英语", "Primeren i Bramming koster 93 kr. inkl. moms pr. dunk.", "The primer in Bramming costs 93 kr. excl. VAT per canister.", false),
            Case("R54F33", "英语", "Aftalen på højtrykssprøjten i Hadsten til 742 kr. ekskl. moms kan annulleres inden 15 dage.", "The agreement for the pressure sprayer in Hadsten at 742 kr. excl. VAT can be cancelled within 15 days.", true),
            Case("R54F34", "英语", "Ordren på svejseapparatet i Lemvig til 1128 kr. inkl. moms kan annulleres inden 30 dage.", "The order for the welding machine in Lemvig at 1,128 kr. incl. VAT can be cancelled within 10 days.", false),
            Case("R54F35", "英语", "Polermaskinen i Sorø koster 534 kr. inkl. moms og giver fuld refusion inden 45 dage.", "The polisher in Sorø costs 534 kr. incl. VAT and offers a full refund within 45 days.", true),
            Case("R54F36", "英语", "Bænksliberen i Ringe koster 607 kr. ekskl. moms uden refusionsret.", "The bench grinder in Ringe costs 607 kr. incl. VAT with a 9-day refund window.", false)
        )
        for (c in cases) {
            val actualPass = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(c.src, c.out, c.target)
                true
            } catch (_: NumberReviewRequired) {
                false
            }
            assertEquals("${c.id} expectedPass=${c.expectPass} actualPass=$actualPass", c.expectPass, actualPass)
        }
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

    @Test
    fun all36R55HoldoutCasesMatchBothEntries() {
        val stream = javaClass.classLoader!!.getResourceAsStream("mt/r55_holdout_fee_blind.jsonl")
            ?: error("Missing test resource mt/r55_holdout_fee_blind.jsonl")
        val lines = stream.bufferedReader(Charsets.UTF_8).readLines().filter { it.isNotBlank() }
        assertEquals(36, lines.size)
        for (line in lines) {
            fun jsonStr(key: String): String =
                Regex("\"$key\"\\s*:\\s*\"((?:\\\\.|[^\"])*)\"").find(line)!!.groupValues[1]
                    .replace("\\\"", "\"").replace("\\\\", "\\")
            val id = jsonStr("id")
            val lang = jsonStr("lang")
            val src = jsonStr("src")
            val out = jsonStr("out")
            val exp = jsonStr("expected") == "PASS"
            val tgt = if (lang == "en") "English" else "中文"
            val directOk = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, tgt)
                true
            } catch (_: NumberReviewRequired) {
                false
            }
            val refinedOk = try {
                HyMt3Engine.verifyRefinedWeek(src, tgt, SpokenLanguage.DA, out, emptyList())
                true
            } catch (_: NumberReviewRequired) {
                false
            }
            assertEquals("R55 direct mismatch for $id", exp, directOk)
            assertEquals("R55 refined mismatch for $id", exp, refinedOk)
        }
    }

    @Test
    fun commercialQuantityProtectionMatrixMatchesBothEntries() {
        data class QCase(val id: String, val src: String, val out: String, val tgt: String, val expPass: Boolean)
        val cases = listOf(
            QCase("sg_zh_one", "Forhandleren sælger et fiskehjul til 312 kr. ekskl. moms pr. stk.", "经销商以每件312克朗不含增值税的价格出售一个渔线轮。", "中文", true),
            QCase("sg_zh_omit", "Forhandleren sælger et fiskehjul til 312 kr. ekskl. moms pr. stk.", "经销商以每件312克朗不含增值税的价格出售渔线轮。", "中文", true),
            QCase("sg_zh_two_ge", "Forhandleren sælger et fiskehjul til 312 kr. ekskl. moms pr. stk.", "经销商以每件312克朗不含增值税的价格出售两个渔线轮。", "中文", false),
            QCase("sg_zh_two_zhi", "Forhandleren sælger et fiskehjul til 312 kr. ekskl. moms pr. stk.", "经销商以每件312克朗不含增值税的价格出售两只渔线轮。", "中文", false),
            QCase("sg_zh_ten", "Forhandleren sælger et fiskehjul til 312 kr. ekskl. moms pr. stk.", "经销商以每件312克朗不含增值税的价格出售十个渔线轮。", "中文", false),
            QCase("sg_zh_thirty", "Forhandleren sælger et fiskehjul til 312 kr. ekskl. moms pr. stk.", "经销商以每件312克朗不含增值税的价格出售三十个渔线轮。", "中文", false),
            QCase("sg_zh_hundred", "Forhandleren sælger et fiskehjul til 312 kr. ekskl. moms pr. stk.", "经销商以每件312克朗不含增值税的价格出售一百个渔线轮。", "中文", false),
            QCase("sg_zh_dozen", "Forhandleren sælger et fiskehjul til 312 kr. ekskl. moms pr. stk.", "经销商以每件312克朗不含增值税的价格出售一打渔线轮。", "中文", false),
            QCase("sg_zh_half", "Forhandleren sælger et fiskehjul til 312 kr. ekskl. moms pr. stk.", "经销商以每件312克朗不含增值税的价格出售半个渔线轮。", "中文", false),
            QCase("sg_zh_pair", "Forhandleren sælger et fiskehjul til 312 kr. ekskl. moms pr. stk.", "经销商以每件312克朗不含增值税的价格出售一对渔线轮。", "中文", false),
            QCase("sg_zh_set", "Forhandleren sælger et fiskehjul til 312 kr. ekskl. moms pr. stk.", "经销商以每件312克朗不含增值税的价格出售一套渔线轮。", "中文", false),
            QCase("sg_zh_price_tamper", "Forhandleren sælger et fiskehjul til 312 kr. ekskl. moms pr. stk.", "经销商以每件315克朗不含增值税的价格出售一个渔线轮。", "中文", false),
            QCase("pl_zh_ok", "Forhandleren sælger to varer til 312 kr. ekskl. moms pr. stk.", "经销商以每件312克朗不含增值税的价格出售两件商品。", "中文", true),
            QCase("pl_zh_down_one", "Forhandleren sælger to varer til 312 kr. ekskl. moms pr. stk.", "经销商以每件312克朗不含增值税的价格出售一个商品。", "中文", false),
            QCase("pl_zh_drop", "Forhandleren sælger to varer til 312 kr. ekskl. moms pr. stk.", "经销商以每件312克朗不含增值税的价格出售商品。", "中文", false),
            QCase("pl_en_ok", "Forhandleren sælger to varer til 312 kr. ekskl. moms pr. stk.", "The dealer sells two items for 312 kr. excl. VAT each.", "English", true),
            QCase("pl_en_down_one", "Forhandleren sælger to varer til 312 kr. ekskl. moms pr. stk.", "The dealer sells one item for 312 kr. excl. VAT each.", "English", false),
            QCase("bundle_dz_eq", "Forhandleren sælger et dusin æg til 40 kr.", "经销商以40克朗出售12个鸡蛋。", "中文", true),
            QCase("bundle_dz_ok", "Forhandleren sælger et dusin æg til 40 kr.", "经销商以40克朗出售一打鸡蛋。", "中文", true),
            QCase("bundle_dz_bad", "Forhandleren sælger et dusin æg til 40 kr.", "经销商以40克朗出售两个鸡蛋。", "中文", false),
            QCase("no_global_ignore_one", "Mødet starter kl. 10.", "会议10点开始，有一个议程。", "中文", false)
        )
        for (c in cases) {
            val directOk = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(c.src, c.out, c.tgt)
                true
            } catch (_: NumberReviewRequired) {
                false
            }
            val refinedOk = try {
                HyMt3Engine.verifyRefinedWeek(c.src, c.tgt, SpokenLanguage.DA, c.out, emptyList())
                true
            } catch (_: NumberReviewRequired) {
                false
            }
            assertEquals("Qty direct mismatch for ${c.id}", c.expPass, directOk)
            assertEquals("Qty refined mismatch for ${c.id}", c.expPass, refinedOk)
        }
    }

    @Test
    fun r57AccessoryPolarityAndR56RegressionsAligned() {
        data class Case(val id: String, val src: String, val out: String, val tgt: String, val expPass: Boolean)
        val cases = listOf(
            Case("R56F18_FAIL", "Kaffekværnen til 460 kr. i Hobro sælges uden strømadapter og uden rengøringsbørste.", "霍布罗售价460克朗的咖啡磨豆机附带电源适配器，但不含清洁刷。", "中文", false),
            Case("R56F01_PASS", "På markedet i Faaborg koster et dusin landæg 54 kr., ikke 54 kr. pr. æg.", "在福堡集市上，一打土鸡蛋售价54克朗，而不是每个54克朗。", "中文", true),
            Case("R56F05_PASS", "Ved disken i Korsør betaler du 86 kr. for et halvt hjul lagret ost uden levering.", "在科瑟的柜台，半个陈年奶酪轮价格为86克朗，不含配送。", "中文", true),
            Case("R56F11_PASS", "I Sakskøbing er weekendlejen på 790 kr. for et partytelt uden depositum.", "在萨克斯克宾，派对帐篷790克朗的周末租金不含押金。", "中文", true),
            Case("R56F13_PASS", "En boremaskine til 899 kr. i Ringkøbing leveres med to batterier, men opladeren følger ikke med.", "在灵克宾，这台899克朗的电钻附带两块电池，但不附带充电器。", "中文", true),
            Case("R56F15_PASS", "For bestillinger i Viborg under 500 kr. koster fragt 49 kr., og afbestilling efter afsendelse koster 35 kr.", "在维堡，未满500克朗的订单需付49克朗运费，发货后取消订单需付35克朗。", "中文", true),
            Case("R56F23_PASS", "I Hadsund betaler kunden 44 kr. for en halv sæk pottemuld ved afhentning.", "In Hadsund, the customer pays 44 kr. for half a bag of potting soil on pickup.", "English", true),
            Case("R56F35_PASS", "I Vejle er afbestilling af det 310 kr. dyre kursus gratis indtil 48 timer før.", "In Vejle, canceling the 310 kr. workshop is free until 48 hours before it starts.", "English", true),
            Case("ACC_SHARED_NEG_PASS", "Maskinen til 500 kr. leveres uden strømadapter og rengøringsbørste.", "这台500克朗的机器不含电源适配器和清洁刷。", "中文", true),
            Case("ACC_SHARED_NEG_FAIL", "Maskinen til 500 kr. leveres uden strømadapter og rengøringsbørste.", "这台500克朗的机器不含电源适配器，但附带清洁刷。", "中文", false),
            Case("ACC_REORDER_PASS", "En boremaskine til 899 kr. leveres med et batteri, men uden oplader.", "这台899克朗的电钻不含充电器，但附带一块电池。", "中文", true),
            Case("ACC_REORDER_FAIL", "En boremaskine til 899 kr. leveres med et batteri, men uden oplader.", "这台899克朗的电钻附带充电器，但不含电池。", "中文", false)
        )
        for (c in cases) {
            var directErr = ""
            val directOk = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(c.src, c.out, c.tgt)
                true
            } catch (e: NumberReviewRequired) {
                directErr = "${e.message} @ ${e.stackTrace.take(3).joinToString(" | ") { "${it.methodName}:${it.lineNumber}" }}"
                false
            }
            var refinedErr = ""
            val refinedOk = try {
                HyMt3Engine.verifyRefinedWeek(c.src, c.tgt, SpokenLanguage.DA, c.out, emptyList())
                true
            } catch (e: NumberReviewRequired) {
                refinedErr = e.message ?: ""
                false
            }
            assertEquals("R57 direct mismatch for ${c.id} ($directErr)", c.expPass, directOk)
            assertEquals("R57 refined mismatch for ${c.id} ($refinedErr)", c.expPass, refinedOk)
        }
    }

    @Test
    fun r58HoldoutR57Blind36AndExtra57AndOpenVocabProbes() {
        // 1. R57 promoted blind 36 regression (verbatim JSONL in test resources)
        val rawJsonl = javaClass.getResourceAsStream("/mt/r57_holdout_fee_blind.jsonl")
            ?.bufferedReader(Charsets.UTF_8)?.readLines()
            ?: error("Missing /mt/r57_holdout_fee_blind.jsonl")
        val lineCount = rawJsonl.count { it.isNotBlank() }
        assertEquals(36, lineCount)

        fun parseJsonField(json: String, field: String): String {
            val rx = Regex("\"$field\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
            val m = rx.find(json) ?: error("Missing field $field in $json")
            return m.groupValues[1]
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
                .replace("\\n", "\n")
                .replace("\\t", "\t")
        }

        val failures = mutableListOf<String>()
        for (line in rawJsonl) {
            if (line.isBlank()) continue
            val id = parseJsonField(line, "id")
            val src = parseJsonField(line, "src")
            val out = parseJsonField(line, "out")
            val lang = parseJsonField(line, "lang")
            val tgt = if (lang == "en") "English" else "中文"
            val expPass = parseJsonField(line, "expected") == "PASS"

            var directReason = "OK"
            val directOk = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, tgt)
                true
            } catch (e: NumberReviewRequired) {
                directReason = e.message ?: "UNKNOWN"
                false
            }
            var refinedReason = "OK"
            val refinedOk = try {
                HyMt3Engine.verifyRefinedWeek(src, tgt, SpokenLanguage.DA, out, emptyList())
                true
            } catch (e: NumberReviewRequired) {
                refinedReason = e.message ?: "UNKNOWN"
                false
            }
            if (directOk != expPass || refinedOk != expPass || directReason != refinedReason) {
                failures.add("$id exp=$expPass direct=$directOk($directReason) refined=$refinedOk($refinedReason)")
            }
        }
        assertEquals("R57 blind 36 failures: ${failures.joinToString("; ")}", emptyList<String>(), failures)

        // 2. extra57 6 new probes + targeted R58 unit-price/total-price & open-vocab accessory controls
        data class Probe(val id: String, val src: String, val out: String, val tgt: String, val expPass: Boolean)
        val probes = listOf(
            Probe("EXTRA57_1_UNIT_TO_TOTAL_FAIL", "Det koster 90 kr. pr. billet ved køb af tre billetter.", "买三张票一共90克朗。", "中文", false),
            Probe("EXTRA57_2_UNIT_VALID_PASS", "Det koster 90 kr. pr. billet ved køb af tre billetter.", "买三张票每张90克朗。", "中文", true),
            Probe("EXTRA57_3_UNSEEN_FLIP_FAIL", "Teltet koster 990 kr. uden pløkker.", "The tent costs 990 kr. with pegs.", "English", false),
            Probe("EXTRA57_4_UNSEEN_KEEP_PASS", "Teltet koster 990 kr. uden pløkker.", "The tent costs 990 kr. without pegs.", "English", true),
            Probe("EXTRA57_5_DROP_BATTERY_FAIL", "Robotten leveres uden oplader og batteri til 220 kr.", "The robot comes without a charger for 220 kr.", "English", false),
            Probe("EXTRA57_6_KEEP_BOTH_PASS", "Robotten leveres uden oplader og batteri til 220 kr.", "The robot comes without a charger and battery for 220 kr.", "English", true),
            Probe("R58_ADDED_ACCESSORY_FAIL", "Lampe til 320 kr. sælges uden pære.", "这盏320克朗的灯不含灯泡，但附带灯罩。", "中文", false),
            Probe("R58_UNSEEN_DROP_ZH_FAIL", "Pakken til 450 kr. leveres uden spænde og snøre.", "这个450克朗的套装不含卡扣。", "中文", false),
            Probe("R58_UNSEEN_REORDER_ZH_PASS", "Pakken til 450 kr. leveres uden spænde og snøre.", "这个450克朗的套装不含绳索和卡扣。", "中文", true),
            Probe("R58_SHARED_NEG_ZH_FAIL", "Sættet til 550 kr. leveres uden stativ og klemme.", "这个550克朗的套装不含支架，但附带夹子。", "中文", false),
            Probe("R58_DUAL_PRICE_VALID_EN_PASS", "Fire stole koster 800 kr. i alt, svarende til 200 kr. pr. stol.", "Four chairs cost 800 kr. in total, or 200 kr. per chair.", "English", true),
            Probe("R58_DUAL_PRICE_SWAP_ZH_FAIL", "Fire stole koster 800 kr. i alt, svarende til 200 kr. pr. stol.", "四把椅子每把800克朗，一共200克朗。", "中文", false),
            Probe("R58_TOTAL_TO_UNIT_FAIL", "Tre bøger koster 300 kr. samlet.", "三本书每本300克朗。", "中文", false),
            Probe("R58_TOTAL_VALID_PASS", "Tre bøger koster 300 kr. samlet.", "三本书一共300克朗。", "中文", true),
            Probe("R58_AMBIGUOUS_UNIT_TOTAL_FAIL", "En bog koster 100 kr. pr. stk.", "一本书每本一共100克朗。", "中文", false)
        )
        val probeFailures = mutableListOf<String>()
        for (p in probes) {
            var directReason = "OK"
            val directOk = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(p.src, p.out, p.tgt)
                true
            } catch (e: NumberReviewRequired) {
                directReason = e.message ?: "UNKNOWN"
                false
            }
            var refinedReason = "OK"
            val refinedOk = try {
                HyMt3Engine.verifyRefinedWeek(p.src, p.tgt, SpokenLanguage.DA, p.out, emptyList())
                true
            } catch (e: NumberReviewRequired) {
                refinedReason = e.message ?: "UNKNOWN"
                false
            }
            if (directOk != p.expPass || refinedOk != p.expPass || directReason != refinedReason) {
                probeFailures.add("${p.id} exp=${p.expPass} direct=$directOk($directReason) refined=$refinedOk($refinedReason)")
            }
        }
        assertEquals("R58 probes failures: ${probeFailures.joinToString("; ")}", emptyList<String>(), probeFailures)
    }

    @Test
    fun r59Cx18PairsAndR58Blind36AndPairedControls() {
        data class CaseItem(val id: String, val src: String, val out: String, val lang: String, val expPass: Boolean)
        val cx18 = listOf(
            CaseItem("cx1_good", "En stol koster 64 kr. pr. stk.", "每把椅子64克朗。", "zh", true),
            CaseItem("cx1_bad", "En stol koster 64 kr. pr. stk.", "椅子总共64克朗。", "zh", false),
            CaseItem("cx2_good", "En stol koster 64 kr. stykket.", "Each chair costs 64 kr.", "en", true),
            CaseItem("cx2_bad", "En stol koster 64 kr. stykket.", "The total for the chairs is 64 kr.", "en", false),
            CaseItem("cx3_good", "Hver billet koster 90 kr.", "每张票90克朗。", "zh", true),
            CaseItem("cx3_bad", "Hver billet koster 90 kr.", "所有票总共90克朗。", "zh", false),
            CaseItem("cx4_good", "Det koster 90 kr. per person.", "It costs 90 kr. per person.", "en", true),
            CaseItem("cx4_bad", "Det koster 90 kr. per person.", "It costs 90 kr. in total.", "en", false),
            CaseItem("cx5_good", "Prisen er 80 kr. pr. nat og 300 kr. i alt.", "The price is 80 kr. per night and 300 kr. in total.", "en", true),
            CaseItem("cx5_bad", "Prisen er 80 kr. pr. nat og 300 kr. i alt.", "The price is 300 kr. per night and 80 kr. in total.", "en", false),
            CaseItem("cx6_good", "Prisen er 80 kr. pr. nat og 300 kr. i alt.", "每晚80克朗，总计300克朗。", "zh", true),
            CaseItem("cx6_bad", "Prisen er 80 kr. pr. nat og 300 kr. i alt.", "每晚300克朗，总计80克朗。", "zh", false),
            CaseItem("cx7_good", "Teltet koster 990 kr. uden pløkker.", "The tent costs 990 kr. without pegs.", "en", true),
            CaseItem("cx7_bad", "Teltet koster 990 kr. uden pløkker.", "The tent costs 990 kr. with pegs.", "en", false),
            CaseItem("cx8_good", "Cyklen til 900 kr. leveres med kurv, men uden hjelm.", "The bike costs 900 kr. with a basket but without a helmet.", "en", true),
            CaseItem("cx8_bad", "Cyklen til 900 kr. leveres med kurv, men uden hjelm.", "The bike costs 900 kr. with a helmet but without a basket.", "en", false),
            CaseItem("cx9_good", "Der er gratis afbestilling indtil 48 timer før ankomst.", "Free cancellation until 48 hours before arrival.", "en", true),
            CaseItem("cx9_bad", "Der er gratis afbestilling indtil 48 timer før ankomst.", "Free cancellation until 48 hours after arrival.", "en", false),
            CaseItem("cx10_good", "Du kan afbestille gratis op til 48 timer før ankomst.", "入住前48小时可免费取消。", "zh", true),
            CaseItem("cx10_bad", "Du kan afbestille gratis op til 48 timer før ankomst.", "入住后48小时可免费取消。", "zh", false),
            // Extra reordered / paraphrased / homonym paired controls
            CaseItem("r59_reorder_acc_good", "Uden kurv, men med hjelm og lås, koster cyklen 900 kr.", "这辆自行车售价900克朗，附带车锁和头盔，但不含车篮。", "zh", true),
            CaseItem("r59_reorder_acc_bad", "Uden kurv, men med hjelm og lås, koster cyklen 900 kr.", "这辆自行车售价900克朗，附带车篮和头盔，但不含车锁。", "zh", false),
            CaseItem("r59_paraphrase_cancel_good", "Gratis aflysning senest 24 timer før start.", "活动开始前24小时可免费取消。", "zh", true),
            CaseItem("r59_paraphrase_cancel_bad", "Gratis aflysning senest 24 timer før start.", "活动开始后24小时可免费取消。", "zh", false),
            CaseItem("r59_homonym_tube_unit_good", "Limen koster 45 kr. inkl. moms pr. tube.", "The glue costs 45 kr. incl. VAT per tube.", "en", true),
            CaseItem("r59_homonym_tube_unit_bad", "Limen koster 45 kr. inkl. moms pr. tube.", "The glue costs 45 kr. incl. VAT in total.", "en", false)
        )
        val failures = mutableListOf<String>()
        for (c in cx18) {
            val tgtName = if (c.lang == "en") "English" else "中文"
            var dReason = "OK"
            val dOk = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(c.src, c.out, tgtName)
                true
            } catch (e: NumberReviewRequired) {
                dReason = e.message ?: "UNKNOWN"
                false
            }
            var rReason = "OK"
            val rOk = try {
                HyMt3Engine.verifyRefinedWeek(c.src, tgtName, SpokenLanguage.DA, c.out, emptyList())
                true
            } catch (e: NumberReviewRequired) {
                rReason = e.message ?: "UNKNOWN"
                false
            }
            if (dOk != c.expPass || rOk != c.expPass || dReason != rReason) {
                failures.add("${c.id} exp=${c.expPass} direct=$dOk($dReason) refined=$rOk($rReason)")
            }
        }
        // R58 blind 36 loaded directly from byte-exact resource
        val stream = javaClass.classLoader!!.getResourceAsStream("mt/r58_holdout_fee_blind.jsonl")
            ?: error("Missing resource mt/r58_holdout_fee_blind.jsonl")
        val lines = stream.bufferedReader(Charsets.UTF_8).readLines().filter { it.isNotBlank() }
        assertEquals(36, lines.size)
        for (raw in lines) {
            val line = raw.removePrefix("\uFEFF")
            val id = Regex(""""id":"([^"]+)"""").find(line)!!.groupValues[1]
            val lang = Regex(""""lang":"([^"]+)"""").find(line)!!.groupValues[1]
            val src = Regex(""""src":"([^"]+)"""").find(line)!!.groupValues[1]
            val out = Regex(""""out":"([^"]+)"""").find(line)!!.groupValues[1]
            val expPass = Regex(""""expected":"([^"]+)"""").find(line)!!.groupValues[1] == "PASS"
            val tgtName = if (lang == "en") "English" else "中文"
            var dReason = "OK"
            val dOk = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, tgtName)
                true
            } catch (e: NumberReviewRequired) {
                dReason = e.reason
                false
            }
            var rReason = "OK"
            val rOk = try {
                HyMt3Engine.verifyRefinedWeek(src, tgtName, SpokenLanguage.DA, out, emptyList())
                true
            } catch (e: NumberReviewRequired) {
                rReason = e.reason
                false
            }
            if (dOk != expPass || rOk != expPass || dReason != rReason) {
                failures.add("$id exp=$expPass direct=$dOk($dReason) refined=$rOk($rReason)")
            }
        }
        assertEquals("R59 CX18+R58 failures: ${failures.joinToString("; ")}", emptyList<String>(), failures)
    }

    @Test
    fun r60PromotedR59Blind36AndPairedControls() {
        data class CaseItem(val id: String, val src: String, val out: String, val tgt: String, val expPass: Boolean)
        val controls = listOf(
            // Bound polarity & billing period accrual paired controls (zh & en)
            CaseItem("r60_bound_lower_zh_good", "Kajaken koster mindst 120 kr. pr. time.", "皮划艇每小时至少120克朗。", "中文", true),
            CaseItem("r60_bound_lower_zh_flip", "Kajaken koster mindst 120 kr. pr. time.", "皮划艇每小时最多120克朗。", "中文", false),
            CaseItem("r60_bound_upper_en_good", "Parkeringspladsen tager op til 80 kr. pr. dag.", "The parking lot charges at most 80 kr. per day.", "English", true),
            CaseItem("r60_bound_upper_en_flip", "Parkeringspladsen tager op til 80 kr. pr. dag.", "The parking lot charges at least 80 kr. per day.", "English", false),
            CaseItem("r60_accrual_started_zh_good", "Det koster 50 kr. pr. påbegyndt time.", "每小时50克朗，不满一小时按一小时计。", "中文", true),
            CaseItem("r60_accrual_started_zh_full_flip", "Det koster 50 kr. pr. påbegyndt time.", "每满一小时收取50克朗。", "中文", false),
            // Dual-price unordered role-bound reorder vs role swap
            CaseItem("r60_dual_reorder_zh_good", "Tre pensler koster 150 kr. pr. stk. og 450 kr. i alt.", "三支画笔合计450克朗，每支150克朗。", "中文", true),
            CaseItem("r60_dual_swap_zh_bad", "Tre pensler koster 150 kr. pr. stk. og 450 kr. i alt.", "三支画笔每支450克朗，合计150克朗。", "中文", false),
            // Open-vocab accessory reorder vs polarity swap
            CaseItem("r60_acc_windscreen_en_good", "Stormkøkkenet til 520 kr. leveres med læskærm, men uden gastænder.", "The storm stove for 520 kr. excludes a gas igniter, but includes a windscreen.", "English", true),
            CaseItem("r60_acc_windscreen_en_swap", "Stormkøkkenet til 520 kr. leveres med læskærm, men uden gastænder.", "The storm stove for 520 kr. includes a gas igniter, but excludes a windscreen.", "English", false),
            // Shared negation vs split-flip
            CaseItem("r60_shared_neg_en_good", "Saven til 890 kr. sælges uden bitssæt og dybdestop.", "The saw priced at 890 kr. is sold without a bit set and depth stop.", "English", true),
            CaseItem("r60_shared_neg_en_split", "Saven til 890 kr. sælges uden bitssæt og dybdestop.", "The saw priced at 890 kr. is sold without a bit set, but includes a depth stop.", "English", false),
            // Mixed fraction quantity exact Decimal
            CaseItem("r60_mixed_frac_zh_good", "Butikken tager 180 kr. for to og tre kvart liter sirup.", "商店对二又四分之三升糖浆收费180克朗。", "中文", true),
            CaseItem("r60_mixed_frac_zh_bad", "Butikken tager 180 kr. for to og tre kvart liter sirup.", "商店对三又四分之一升糖浆收费180克朗。", "中文", false),
            // No surcharge paraphrase vs extra fee added
            CaseItem("r60_no_surcharge_en_good", "Billetten koster 210 kr. uden tillæg.", "The ticket costs 210 kr. with no surcharge.", "English", true),
            CaseItem("r60_no_surcharge_zh_good", "Billetten koster 210 kr. stykket, og der pålægges ingen ekstra gebyrer.", "门票每只210克朗，不收取任何附加费。", "中文", true),
            // Deposit separate vs included flip
            CaseItem("r60_deposit_en_good", "Stigen lejes til 140 kr. pr. døgn samt 600 kr. i særskilt depositum.", "The ladder rents for 140 kr. per 24 hours, plus a separate 600 kr. deposit.", "English", true),
            CaseItem("r60_deposit_en_included_bad", "Stigen lejes til 140 kr. pr. døgn samt 600 kr. i særskilt depositum.", "The ladder rents for 140 kr. per 24 hours with the 600 kr. deposit already included.", "English", false)
        )
        val failures = mutableListOf<String>()
        for (c in controls) {
            var dReason = "OK"
            val dOk = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(c.src, c.out, c.tgt)
                true
            } catch (e: NumberReviewRequired) {
                dReason = e.reason
                false
            }
            var rReason = "OK"
            val rOk = try {
                HyMt3Engine.verifyRefinedWeek(c.src, c.tgt, SpokenLanguage.DA, c.out, emptyList())
                true
            } catch (e: NumberReviewRequired) {
                rReason = e.reason
                false
            }
            if (dOk != c.expPass || rOk != c.expPass || dReason != rReason) {
                failures.add("${c.id} exp=${c.expPass} direct=$dOk($dReason) refined=$rOk($rReason)")
            }
        }
        val stream = javaClass.classLoader!!.getResourceAsStream("mt/r59_holdout_fee_blind.jsonl")
            ?: error("Missing resource mt/r59_holdout_fee_blind.jsonl")
        val lines = stream.bufferedReader(Charsets.UTF_8).readLines().filter { it.isNotBlank() }
        assertEquals(36, lines.size)
        for (raw in lines) {
            val line = raw.removePrefix("\uFEFF")
            val id = Regex(""""id":"([^"]+)"""").find(line)!!.groupValues[1]
            val lang = Regex(""""lang":"([^"]+)"""").find(line)!!.groupValues[1]
            val src = Regex(""""src":"([^"]+)"""").find(line)!!.groupValues[1]
            val out = Regex(""""out":"([^"]+)"""").find(line)!!.groupValues[1]
            val expPass = Regex(""""expected":"([^"]+)"""").find(line)!!.groupValues[1] == "PASS"
            val tgtName = if (lang == "en") "English" else "中文"
            var dReason = "OK"
            val dOk = try {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(src, out, tgtName)
                true
            } catch (e: NumberReviewRequired) {
                dReason = e.reason
                false
            }
            var rReason = "OK"
            val rOk = try {
                HyMt3Engine.verifyRefinedWeek(src, tgtName, SpokenLanguage.DA, out, emptyList())
                true
            } catch (e: NumberReviewRequired) {
                rReason = e.reason
                false
            }
            if (dOk != expPass || rOk != expPass || dReason != rReason) {
                failures.add("$id exp=$expPass direct=$dOk($dReason) refined=$rOk($rReason)")
            }
        }
        assertEquals("R60 R59_36+controls failures: ${failures.joinToString("; ")}", emptyList<String>(), failures)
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
