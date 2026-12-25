package com.dkapp.review

import com.dkapp.data.db.UtteranceEntity
import com.dkapp.mt.HyMt3PromptBuilder
import com.dkapp.mt.MtGlossaryPair
import com.dkapp.mt.SpokenLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRefinerLanguageIsolationTest {

    @Test
    fun `prepareSourceForRefinement normalizes only DA to ZH or EN and keeps background and glossary untouched`() {
        val daRaw = "Vi mødes halv otte og betaler tre hundrede og halvfjerds kr. (tres kroner i gebyr)."
        val daNorm = RefinementContextBuilder.prepareSourceForRefinement(daRaw, SpokenLanguage.DA, SpokenLanguage.ZH)
        assertEquals("Vi mødes kl. 07:30 og betaler 370 kr. (60 kroner i gebyr).", daNorm)

        val daToEn = RefinementContextBuilder.prepareSourceForRefinement(daRaw, SpokenLanguage.DA, SpokenLanguage.EN)
        assertEquals("Vi mødes kl. 07:30 og betaler 370 kr. (60 kroner i gebyr).", daToEn)

        // DA -> DA, EN -> ZH, ZH -> EN, null -> ZH 全部原样保留
        assertEquals(daRaw, RefinementContextBuilder.prepareSourceForRefinement(daRaw, SpokenLanguage.DA, SpokenLanguage.DA))
        assertEquals("Douglas firs halv otte", RefinementContextBuilder.prepareSourceForRefinement("Douglas firs halv otte", SpokenLanguage.EN, SpokenLanguage.ZH))
        assertEquals("halv otte 下午", RefinementContextBuilder.prepareSourceForRefinement("halv otte 下午", SpokenLanguage.ZH, SpokenLanguage.EN))
        assertEquals(daRaw, RefinementContextBuilder.prepareSourceForRefinement(daRaw, null, SpokenLanguage.ZH))

        // 背景窗口与术语表必须原样保留（不得改写背景句中的 halv otte / tres）
        val utterances = listOf(
            UtteranceEntity(
                id = "u1",
                sessionId = "s1",
                seqIndex = 1,
                startMs = 0L,
                endMs = 1000L,
                speakerClusterId = "A",
                danishRaw = "Vi ses halv otte for tres kroner.",
                danishCorrected = "Vi ses halv otte for tres kroner.",
                sourceLang = "da",
                targetLang = "zh"
            ),
            UtteranceEntity(
                id = "u2",
                sessionId = "s1",
                seqIndex = 2,
                startMs = 1000L,
                endMs = 2000L,
                speakerClusterId = "B",
                danishRaw = daRaw,
                danishCorrected = daRaw,
                sourceLang = "da",
                targetLang = "zh"
            )
        )
        val bg = RefinementContextBuilder.buildBackgroundWindow(utterances, targetIndex = 1, speakerNames = mapOf("A" to "Lars"))
        val glossary = listOf(MtGlossaryPair("halv otte", "七点半"))
        val prompt = HyMt3PromptBuilder.buildContextRefinementPrompt(
            sourceText = daNorm,
            backgroundContext = bg,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            glossary = glossary
        )
        assertTrue(prompt.contains("Vi ses halv otte for tres kroner."))
        assertTrue(prompt.contains("halv otte 翻译成 七点半"))
        assertTrue(prompt.contains("【待翻译文本】\nVi mødes kl. 07:30 og betaler 370 kr. (60 kroner i gebyr)."))
        assertFalse(bg.contains("kl. 07:30"))
    }

    @Test
    fun `refinement tally tracks NEEDS_NUMBER_REVIEW separately and blocks marking session refined`() {
        val tally = RefinementTally()
            .record(RefinementSegmentOutcome.WRITTEN)
            .record(RefinementSegmentOutcome.NEEDS_NUMBER_REVIEW)
        assertEquals(2, tally.processedCount)
        assertEquals(1, tally.writtenCount)
        assertEquals(1, tally.reviewCount)
        assertEquals(1, tally.numberReviewCount)
        assertFalse(
            tally.canMarkSessionRefined(
                totalCount = 2,
                isFullSession = true,
                abortedForThermal = false,
                isActive = true
            )
        )
        assertTrue(tally.formatBreakdown().contains("数字待核 1"))
        val prog = RefinementProgress(numberReviewCount = tally.numberReviewCount)
        assertEquals(1, prog.numberReviewCount)
    }
}
