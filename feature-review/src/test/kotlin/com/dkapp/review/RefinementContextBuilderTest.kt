package com.dkapp.review

import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.device.DeviceFormFactor
import com.dkapp.data.device.DeviceHardwareSnapshot
import com.dkapp.data.device.DeviceProfileResolver
import com.dkapp.mt.HyMt3PromptBuilder
import com.dkapp.mt.SpokenLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RefinementContextBuilderTest {

    private fun makeUtt(seq: Int, cluster: String, text: String) = UtteranceEntity(
        id = "u$seq",
        sessionId = "s1",
        seqIndex = seq,
        startMs = seq * 2000L,
        endMs = (seq + 1) * 2000L,
        speakerClusterId = cluster,
        danishRaw = text,
        danishCorrected = text
    )

    @Test
    fun `buildBackgroundWindow includes prev2 prev1 and next1 while skipping target`() {
        val list = listOf(
            makeUtt(1, "A", "First sentence."),
            makeUtt(2, "B", "Second sentence."),
            makeUtt(3, "A", "Third sentence."),
            makeUtt(4, "B", "Target sentence."),
            makeUtt(5, "A", "Fifth sentence."),
            makeUtt(6, "B", "Sixth sentence.")
        )
        val speakers = mapOf("A" to "Lars", "B" to "Maja")

        val bg = RefinementContextBuilder.buildBackgroundWindow(list, targetIndex = 3, speakerNames = speakers)
        assertFalse(bg.contains("First sentence"))
        assertTrue(bg.contains("[前文·Maja] Second sentence."))
        assertTrue(bg.contains("[前文·Lars] Third sentence."))
        assertFalse(bg.contains("Target sentence"))
        assertTrue(bg.contains("[下文·Lars] Fifth sentence."))
        assertFalse(bg.contains("Sixth sentence"))
    }

    @Test
    fun `buildBackgroundWindow handles boundaries and enforces maxChars`() {
        val list = listOf(
            makeUtt(1, "A", "Alpha ".repeat(30).trim()),
            makeUtt(2, "B", "Beta ".repeat(30).trim())
        )
        val truncated = RefinementContextBuilder.buildBackgroundWindow(
            utterances = list,
            targetIndex = 0,
            speakerNames = emptyMap(),
            maxChars = 60
        )
        assertTrue(truncated.length <= 63)
        assertTrue(truncated.endsWith("..."))
        assertEquals("", RefinementContextBuilder.buildBackgroundWindow(list, targetIndex = 99, speakerNames = emptyMap()))
    }

    @Test
    fun `parseGlossarySnapshot parses valid json and ignores malformed input`() {
        val pairs = RefinementContextBuilder.parseGlossarySnapshot(
            """[{"da":"Øresundsbroen","zh":"厄勒海峡大桥"},{"da":"MitID","zh":""}]"""
        )
        assertEquals(1, pairs.size)
        assertEquals("Øresundsbroen", pairs[0].sourceDanish)
        assertEquals("厄勒海峡大桥", pairs[0].targetChinese)
        assertEquals(0, RefinementContextBuilder.parseGlossarySnapshot("not-json").size)
    }

    @Test
    fun `glossary snapshot injects into multilingual 7b refinement prompt`() {
        val pairs = RefinementContextBuilder.parseGlossarySnapshot(
            """[{"da":"Kubernetes","zh":"K8s 集群"},{"da":"Novo Nordisk","zh":"诺和诺德"}]"""
        )
        assertEquals(2, pairs.size)
        val prompt = HyMt3PromptBuilder.buildContextRefinementPrompt(
            sourceText = "Novo Nordisk will deploy the billing service to Kubernetes next sprint.",
            backgroundContext = "[前文·Alice] Let's align the release schedule for EU clusters.",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            glossary = pairs
        )
        assertTrue(prompt.contains("Novo Nordisk 翻译成 诺和诺德"))
        assertTrue(prompt.contains("Kubernetes 翻译成 K8s 集群"))
        assertTrue(prompt.contains("【背景信息】"))
        assertTrue(prompt.contains("翻译为中文"))
    }

    @Test
    fun `resolveRefineThreads clamps XRING O1 to 6 cores while allowing up to 8 otherwise`() {
        val xringProfile = DeviceProfileResolver.resolve(
            DeviceHardwareSnapshot(
                model = "25053RP5CC",
                manufacturer = "Xiaomi",
                socModel = "O1",
                smallestScreenWidthDp = 854,
                hasEarpiece = false,
                cpuCoreCount = 10
            )
        )
        val phoneProfile = DeviceProfileResolver.resolve(
            DeviceHardwareSnapshot(
                model = "OPPO Find X9 Ultra",
                manufacturer = "OPPO",
                socModel = "SM8850",
                smallestScreenWidthDp = 411,
                hasEarpiece = true,
                cpuCoreCount = 8
            )
        )
        assertEquals(DeviceFormFactor.TABLET, xringProfile.formFactor)
        assertEquals(6, OfflineSessionRefiner.resolveRefineThreads(8, xringProfile))
        assertEquals(4, OfflineSessionRefiner.resolveRefineThreads(4, xringProfile))
        assertEquals(2, OfflineSessionRefiner.resolveRefineThreads(1, xringProfile))
        assertEquals(8, OfflineSessionRefiner.resolveRefineThreads(8, phoneProfile))
        assertEquals(8, OfflineSessionRefiner.resolveRefineThreads(8, null))
    }

    private fun makeLangUtt(
        seq: Int,
        cluster: String,
        text: String,
        sourceLang: String,
        targetLang: String
    ) = UtteranceEntity(
        id = "lu$seq",
        sessionId = "s_mix",
        seqIndex = seq,
        startMs = seq * 2000L,
        endMs = (seq + 1) * 2000L,
        speakerClusterId = cluster,
        danishRaw = text,
        danishCorrected = text,
        sourceLang = sourceLang,
        targetLang = targetLang
    )

    @Test
    fun `glossary selection isolates da-zh snapshot across six directions and unknown source`() {
        val glossary = RefinementContextBuilder.parseGlossarySnapshot(
            """[{"da":"Øresundsbroen","zh":"厄勒海峡大桥"},{"da":"stuen","zh":"1楼"}]"""
        )
        assertEquals(2, glossary.size)
        assertEquals(
            2,
            RefinementContextBuilder.selectGlossaryForDirection(glossary, SpokenLanguage.DA, SpokenLanguage.ZH).size
        )
        assertTrue(RefinementContextBuilder.selectGlossaryForDirection(glossary, SpokenLanguage.DA, SpokenLanguage.EN).isEmpty())
        assertTrue(RefinementContextBuilder.selectGlossaryForDirection(glossary, SpokenLanguage.EN, SpokenLanguage.ZH).isEmpty())
        assertTrue(RefinementContextBuilder.selectGlossaryForDirection(glossary, SpokenLanguage.EN, SpokenLanguage.DA).isEmpty())
        assertTrue(RefinementContextBuilder.selectGlossaryForDirection(glossary, SpokenLanguage.ZH, SpokenLanguage.DA).isEmpty())
        assertTrue(RefinementContextBuilder.selectGlossaryForDirection(glossary, SpokenLanguage.ZH, SpokenLanguage.EN).isEmpty())
        assertTrue(RefinementContextBuilder.selectGlossaryForDirection(glossary, null, SpokenLanguage.ZH).isEmpty())
    }

    @Test
    fun `background window and prompt isolate neighbors across six directions without mutating utterance languages`() {
        val glossary = RefinementContextBuilder.parseGlossarySnapshot(
            """[{"da":"Øresundsbroen","zh":"厄勒海峡大桥"},{"da":"stuen","zh":"1楼"}]"""
        )
        val utterances = listOf(
            makeLangUtt(1, "A", "Tandlægen ligger ikke i stuen.", "da", "zh"),
            makeLangUtt(2, "B", "Mødet er i uge 42 på 1. sal.", "da", "en"),
            makeLangUtt(3, "A", "Vi kører over Øresundsbroen.", "da", "zh"),
            makeLangUtt(4, "B", "Please confirm the week 42 dentist room.", "en", "zh"),
            makeLangUtt(5, "A", "Let us check stuen after lunch.", "en", "da"),
            makeLangUtt(6, "B", "请在周四确认牙科在二楼。", "zh", "da"),
            makeLangUtt(7, "A", "会议地点改在 304 室。", "zh", "en"),
            makeLangUtt(8, "B", "Lokale 304 i stuen.", "", "zh")
        )
        val speakers = mapOf("A" to "Lars", "B" to "Maja")

        // Target index 2 (da->zh): includes prev2 index 0 (da->zh), excludes index 1 (da->en) and index 3 (en->zh)
        val daZhBg = RefinementContextBuilder.buildBackgroundWindow(
            utterances = utterances,
            targetIndex = 2,
            speakerNames = speakers,
            requiredSourceLang = SpokenLanguage.DA,
            requiredTargetLang = SpokenLanguage.ZH,
            requireKnownLanguage = true
        )
        assertTrue(daZhBg.contains("Tandlægen ligger ikke i stuen."))
        assertFalse(daZhBg.contains("på 1. sal."))
        assertFalse(daZhBg.contains("Please confirm the week 42"))
        val daZhPrompt = HyMt3PromptBuilder.buildContextRefinementPrompt(
            sourceText = utterances[2].danishCorrected,
            backgroundContext = daZhBg,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            glossary = RefinementContextBuilder.selectGlossaryForDirection(glossary, SpokenLanguage.DA, SpokenLanguage.ZH)
        )
        assertTrue(daZhPrompt.contains("Øresundsbroen 翻译成 厄勒海峡大桥"))
        assertTrue(daZhPrompt.contains("【背景信息】"))

        // Check the other 5 directions have neither cross-direction neighbors nor DA->ZH glossary
        val otherTargets = listOf(
            Triple(1, SpokenLanguage.DA, SpokenLanguage.EN),
            Triple(3, SpokenLanguage.EN, SpokenLanguage.ZH),
            Triple(4, SpokenLanguage.EN, SpokenLanguage.DA),
            Triple(5, SpokenLanguage.ZH, SpokenLanguage.DA),
            Triple(6, SpokenLanguage.ZH, SpokenLanguage.EN)
        )
        for ((idx, src, dst) in otherTargets) {
            val bg = RefinementContextBuilder.buildBackgroundWindow(
                utterances = utterances,
                targetIndex = idx,
                speakerNames = speakers,
                requiredSourceLang = src,
                requiredTargetLang = dst,
                requireKnownLanguage = true
            )
            assertEquals("", bg)
            val prompt = HyMt3PromptBuilder.buildContextRefinementPrompt(
                sourceText = utterances[idx].danishCorrected,
                backgroundContext = bg,
                targetLang = dst.mtTargetName,
                glossary = RefinementContextBuilder.selectGlossaryForDirection(glossary, src, dst)
            )
            assertFalse(prompt.contains("厄勒海峡大桥"))
            assertFalse(prompt.contains("stuen 翻译成 1楼"))
            assertFalse(prompt.contains("【背景信息】"))
        }

        // Legacy unknown sourceLang utterance must not receive neighbors or DA->ZH glossary
        assertEquals(
            "",
            RefinementContextBuilder.buildBackgroundWindow(
                utterances = utterances,
                targetIndex = 7,
                speakerNames = speakers,
                requiredSourceLang = null,
                requiredTargetLang = SpokenLanguage.ZH,
                requireKnownLanguage = true
            )
        )
        // Original per-utterance source/target languages remain intact
        assertEquals(listOf("da", "da", "da", "en", "en", "zh", "zh", ""), utterances.map { it.sourceLang })
        assertEquals(listOf("zh", "en", "zh", "zh", "da", "da", "en", "zh"), utterances.map { it.targetLang })
    }

    @Test
    fun `refinement tally isolates empty outputs skips failures thermal abort and zero-write completion`() {
        val mixed = RefinementTally()
            .record(RefinementSegmentOutcome.WRITTEN)
            .record(RefinementSegmentOutcome.SKIPPED_SAME_LANG)
            .record(RefinementSegmentOutcome.SKIPPED_EMPTY_SOURCE)
            .record(RefinementSegmentOutcome.FAILED_EMPTY_OUTPUT)
        assertEquals(4, mixed.processedCount)
        assertEquals(1, mixed.writtenCount)
        assertEquals(2, mixed.skippedCount)
        assertEquals(1, mixed.failedCount)
        assertEquals(0, mixed.reviewCount)
        assertFalse(mixed.canMarkSessionRefined(totalCount = 4, isFullSession = true, abortedForThermal = false, isActive = true))
        val (mixedMsg, mixedErr) = mixed.buildTerminalStatus(totalCount = 4, isFullSession = true, abortedForThermal = false, tempC = 36.0f)
        assertNull(mixedErr)
        assertTrue(mixedMsg.contains("处理 4"))
        assertTrue(mixedMsg.contains("写入 1"))
        assertTrue(mixedMsg.contains("跳过 2"))
        assertTrue(mixedMsg.contains("失败 1"))
        assertFalse(mixedMsg.contains("离线精校完成"))

        val allEmpty = RefinementTally()
            .record(RefinementSegmentOutcome.FAILED_EMPTY_OUTPUT)
            .record(RefinementSegmentOutcome.FAILED_EMPTY_OUTPUT)
        assertFalse(allEmpty.canMarkSessionRefined(totalCount = 2, isFullSession = true, abortedForThermal = false, isActive = true))
        val (emptyMsg, emptyErr) = allEmpty.buildTerminalStatus(totalCount = 2, isFullSession = true, abortedForThermal = false, tempC = 36.0f)
        assertNotNull(emptyErr)
        assertTrue(emptyMsg.contains("未写入任何译文"))
        assertFalse(emptyMsg.contains("离线精校完成"))

        val allSkipped = RefinementTally()
            .record(RefinementSegmentOutcome.SKIPPED_SAME_LANG)
            .record(RefinementSegmentOutcome.SKIPPED_SAME_LANG)
            .record(RefinementSegmentOutcome.SKIPPED_EMPTY_SOURCE)
        assertFalse(allSkipped.canMarkSessionRefined(totalCount = 3, isFullSession = true, abortedForThermal = false, isActive = true))
        val (skipMsg, skipErr) = allSkipped.buildTerminalStatus(totalCount = 3, isFullSession = true, abortedForThermal = false, tempC = 35.0f)
        assertNull(skipErr)
        assertTrue(skipMsg.contains("未写入任何译文"))
        assertTrue(skipMsg.contains("未标记整场已精校"))

        val thermal = RefinementTally()
            .record(RefinementSegmentOutcome.WRITTEN)
            .record(RefinementSegmentOutcome.SKIPPED_SAME_LANG)
        assertFalse(thermal.canMarkSessionRefined(totalCount = 4, isFullSession = true, abortedForThermal = true, isActive = true))
        val (thermalMsg, _) = thermal.buildTerminalStatus(totalCount = 4, isFullSession = true, abortedForThermal = true, tempC = 43.5f)
        assertTrue(thermalMsg.contains("43.5°C"))
        assertTrue(thermalMsg.contains("处理 2/4"))
        assertTrue(thermalMsg.contains("写入 1"))
        assertTrue(thermalMsg.contains("跳过 1"))
        assertTrue(thermalMsg.contains("失败 0"))

        val weekReview = RefinementTally()
            .record(RefinementSegmentOutcome.WRITTEN)
            .record(RefinementSegmentOutcome.NEEDS_WEEK_REVIEW)
        assertFalse(weekReview.canMarkSessionRefined(totalCount = 2, isFullSession = true, abortedForThermal = false, isActive = true))
        val (weekMsg, _) = weekReview.buildTerminalStatus(totalCount = 2, isFullSession = true, abortedForThermal = false, tempC = 36.0f)
        assertTrue(weekMsg.contains("周次待核 1"))
        assertFalse(weekMsg.contains("离线精校完成"))

        val fullOk = RefinementTally()
            .record(RefinementSegmentOutcome.WRITTEN)
            .record(RefinementSegmentOutcome.WRITTEN)
            .record(RefinementSegmentOutcome.SKIPPED_SAME_LANG)
        assertTrue(fullOk.canMarkSessionRefined(totalCount = 3, isFullSession = true, abortedForThermal = false, isActive = true))
        val (okMsg, okErr) = fullOk.buildTerminalStatus(totalCount = 3, isFullSession = true, abortedForThermal = false, tempC = 36.0f)
        assertNull(okErr)
        assertTrue(okMsg.contains("离线精校完成"))
        assertTrue(okMsg.contains("处理 3，写入 2，跳过 1，失败 0"))

        val singleOk = RefinementTally().record(RefinementSegmentOutcome.WRITTEN)
        assertFalse(singleOk.canMarkSessionRefined(totalCount = 1, isFullSession = false, abortedForThermal = false, isActive = true))
        val (singleMsg, _) = singleOk.buildTerminalStatus(totalCount = 1, isFullSession = false, abortedForThermal = false, tempC = 36.0f)
        assertTrue(singleMsg.contains("单句精校完成"))
    }

    @Test
    fun `refinement tally distinguishes clock review from week review and blocks completion`() {
        val clockReview = RefinementTally()
            .record(RefinementSegmentOutcome.WRITTEN)
            .record(RefinementSegmentOutcome.NEEDS_CLOCK_REVIEW)
        assertEquals(2, clockReview.processedCount)
        assertEquals(1, clockReview.writtenCount)
        assertEquals(0, clockReview.skippedCount)
        assertEquals(0, clockReview.failedCount)
        assertEquals(1, clockReview.reviewCount)
        assertEquals(1, clockReview.clockReviewCount)
        assertFalse(clockReview.canMarkSessionRefined(totalCount = 2, isFullSession = true, abortedForThermal = false, isActive = true))
        val (clockMsg, clockErr) = clockReview.buildTerminalStatus(totalCount = 2, isFullSession = true, abortedForThermal = false, tempC = 36.0f)
        assertNull(clockErr)
        assertTrue(clockMsg.contains("钟点待核 1"))
        assertFalse(clockMsg.contains("周次待核"))
        assertFalse(clockMsg.contains("离线精校完成"))
        assertTrue(clockMsg.contains("未标记整场已精校"))

        val bothReviews = RefinementTally()
            .record(RefinementSegmentOutcome.WRITTEN)
            .record(RefinementSegmentOutcome.NEEDS_WEEK_REVIEW)
            .record(RefinementSegmentOutcome.NEEDS_CLOCK_REVIEW)
        assertEquals(3, bothReviews.processedCount)
        assertEquals(2, bothReviews.reviewCount)
        assertEquals(1, bothReviews.clockReviewCount)
        assertFalse(bothReviews.canMarkSessionRefined(totalCount = 3, isFullSession = true, abortedForThermal = false, isActive = true))
        val (bothMsg, bothErr) = bothReviews.buildTerminalStatus(totalCount = 3, isFullSession = true, abortedForThermal = false, tempC = 36.0f)
        assertNull(bothErr)
        assertTrue(bothMsg.contains("周次待核 1"))
        assertTrue(bothMsg.contains("钟点待核 1"))
        assertFalse(bothMsg.contains("离线精校完成"))

        val clockOnly = RefinementTally().record(RefinementSegmentOutcome.NEEDS_CLOCK_REVIEW)
        assertFalse(clockOnly.canMarkSessionRefined(totalCount = 1, isFullSession = true, abortedForThermal = false, isActive = true))
        val (clockOnlyMsg, clockOnlyErr) = clockOnly.buildTerminalStatus(totalCount = 1, isFullSession = true, abortedForThermal = false, tempC = 36.0f)
        assertNull(clockOnlyErr)
        assertTrue(clockOnlyMsg.contains("未写入任何译文"))
        assertTrue(clockOnlyMsg.contains("钟点待核 1"))
        assertFalse(clockOnlyMsg.contains("周次待核"))
        assertTrue(clockOnlyMsg.contains("已保留原文和原译"))
        assertTrue(clockOnlyMsg.contains("未标记整场已精校"))
    }

    @Test
    fun `review display helper tracks per-utterance languages and exposes sixth unknown item when expanded`() {
        val daUtt = makeLangUtt(1, "A", "Tandlægen på 1. sal i uge 42.", "da", "zh")
        val enUtt = makeLangUtt(2, "B", "Please bring the report on Friday.", "en", "da")
        val zhUtt = makeLangUtt(3, "A", "药剂师确认需要皮疹说明。", "zh", "en")
        val unknownUtt = makeLangUtt(4, "B", "Lokale 304", "", "zh")

        assertTrue(ReviewSegmentDisplayHelper.shouldExtractDanishEntities(daUtt))
        assertFalse(ReviewSegmentDisplayHelper.shouldExtractDanishEntities(enUtt))
        assertFalse(ReviewSegmentDisplayHelper.shouldExtractDanishEntities(zhUtt))
        assertFalse(ReviewSegmentDisplayHelper.shouldExtractDanishEntities(unknownUtt))

        assertEquals("DA→ZH", ReviewSegmentDisplayHelper.formatUtteranceLangLabel("da", "zh", isSameLang = false, isEnglish = false))
        assertEquals("EN→DA", ReviewSegmentDisplayHelper.formatUtteranceLangLabel("en", "da", isSameLang = false, isEnglish = false))
        assertEquals("ZH→EN", ReviewSegmentDisplayHelper.formatUtteranceLangLabel("zh", "en", isSameLang = false, isEnglish = false))
        assertEquals("DA", ReviewSegmentDisplayHelper.formatUtteranceLangLabel("da", "da", isSameLang = true, isEnglish = false))
        assertEquals("DA", ReviewSegmentDisplayHelper.formatUtteranceLangLabel("da", "", isSameLang = false, isEnglish = false))
        assertEquals("未知→ZH", ReviewSegmentDisplayHelper.formatUtteranceLangLabel("", "zh", isSameLang = false, isEnglish = false))
        assertEquals("Unknown→ZH", ReviewSegmentDisplayHelper.formatUtteranceLangLabel("", "zh", isSameLang = false, isEnglish = true))
        assertEquals("未知", ReviewSegmentDisplayHelper.formatUtteranceLangLabel("", "", isSameLang = false, isEnglish = false))

        assertTrue(ReviewSegmentDisplayHelper.resolveUtteranceIsLatin("Please check 北京烤鸭", "en", "zh"))
        assertFalse(ReviewSegmentDisplayHelper.resolveUtteranceIsLatin("OK", "zh", "da"))
        assertTrue(ReviewSegmentDisplayHelper.resolveUtteranceIsLatin("Vi ses", "da", "zh"))

        val sixUnknown = listOf("r1", "r2", "r3", "r4", "r5", "r6")
        assertEquals(
            listOf("r1", "r2", "r3", "r4", "r5"),
            ReviewSegmentDisplayHelper.selectVisibleUnknownLangItems(sixUnknown, expanded = false)
        )
        assertEquals(
            sixUnknown,
            ReviewSegmentDisplayHelper.selectVisibleUnknownLangItems(sixUnknown, expanded = true)
        )
        assertEquals(
            listOf("r1", "r2", "r3", "r4", "r5"),
            ReviewSegmentDisplayHelper.selectVisibleUnknownLangItems(sixUnknown.take(5), expanded = false)
        )
    }
}
