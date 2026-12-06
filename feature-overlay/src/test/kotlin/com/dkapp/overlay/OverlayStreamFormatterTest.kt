package com.dkapp.overlay

import com.dkapp.mt.SpokenLanguage
import com.dkapp.session.OverlaySubtitleState
import com.dkapp.session.OverlayUtteranceLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayStreamFormatterTest {

    @Test
    fun `splitStableAndStreamingTail keeps whole Latin words intact and marks tail`() {
        val seg = OverlayStreamFormatter.splitStableAndStreamingTail(
            previousText = "We are going to Copenhagen tomorrow",
            currentText = "We are going to Copenhagen tomorrow morning",
            isFinalized = false
        )
        assertEquals("We are going to Copenhagen tomorrow ", seg.fixedPrefix)
        assertEquals("morning", seg.provisionalTail)

        val finalized = OverlayStreamFormatter.splitStableAndStreamingTail(
            previousText = "morning",
            currentText = "We are going to Copenhagen tomorrow morning.",
            isFinalized = true
        )
        assertEquals("We are going to Copenhagen tomorrow morning.", finalized.fixedPrefix)
        assertEquals("", finalized.provisionalTail)
    }

    @Test
    fun `buildMinimalContent skips self-voice utterances and supports TARGET_ONLY mode`() {
        val state = OverlaySubtitleState(
            isSessionRunning = true,
            sourceLang = SpokenLanguage.DA,
            targetLang = SpokenLanguage.ZH,
            recentLines = listOf(
                OverlayUtteranceLine(
                    id = "1",
                    sourceText = "Vi mødes ved Øresundsbroen kl halv fire.",
                    targetText = "我们三点半在厄勒海峡大桥见面。",
                    speakerLabel = "对方",
                    isSelfVoice = false,
                    isSameLang = false
                ),
                OverlayUtteranceLine(
                    id = "2",
                    sourceText = "好的没问题，我这就过去。",
                    targetText = "",
                    speakerLabel = "我 (本人)",
                    isSelfVoice = true,
                    isSameLang = true
                )
            )
        )

        val bilingual = OverlayStreamFormatter.buildMinimalContent(
            state = state,
            displayMode = "BILINGUAL",
            previousLiveTarget = ""
        )
        assertTrue(bilingual.showSource)
        assertEquals("Vi mødes ved Øresundsbroen kl halv fire.", bilingual.sourceSegments.fixedPrefix)
        assertEquals("我们三点半在厄勒海峡大桥见面。", bilingual.targetSegments.fixedPrefix)

        val targetOnly = OverlayStreamFormatter.buildMinimalContent(
            state = state,
            displayMode = "TARGET_ONLY",
            previousLiveTarget = ""
        )
        assertFalse(targetOnly.showSource)
        assertEquals("", targetOnly.sourceSegments.fullText)
        assertEquals("我们三点半在厄勒海峡大桥见面。", targetOnly.targetSegments.fixedPrefix)
    }

    @Test
    fun `buildMinimalContent handles live streaming Chinese draft cleanly`() {
        val state = OverlaySubtitleState(
            isSessionRunning = true,
            fixedSourceDraft = "And what is the role of humans ",
            provisionalSourceDraft = "in AI",
            liveTargetText = "人类又扮演着怎样"
        )
        val minimal = OverlayStreamFormatter.buildMinimalContent(
            state = state,
            displayMode = "BILINGUAL",
            previousLiveTarget = "人类又扮演着"
        )
        assertEquals("And what is the role of humans ", minimal.sourceSegments.fixedPrefix)
        assertEquals("in AI", minimal.sourceSegments.provisionalTail)
        assertEquals("人类又扮演着", minimal.targetSegments.fixedPrefix)
        assertEquals("怎样", minimal.targetSegments.provisionalTail)
    }

    @Test
    fun `buildExpandedContent does not duplicate same-language lines`() {
        val state = OverlaySubtitleState(
            isSessionRunning = true,
            sourceLang = SpokenLanguage.ZH_EN_AUTO,
            targetLang = SpokenLanguage.ZH,
            recentLines = listOf(
                OverlayUtteranceLine(
                    id = "1",
                    sourceText = "什么东西",
                    targetText = "",
                    speakerLabel = "对方",
                    isSelfVoice = false,
                    isSameLang = true
                )
            )
        )
        val (srcSeg, tgtSeg) = OverlayStreamFormatter.buildExpandedContent(state, "")
        assertEquals("什么东西", srcSeg.fixedPrefix)
        assertEquals("", srcSeg.provisionalTail)
        assertEquals("", tgtSeg.fullText)
    }

    @Test
    fun `english overlay mode formats self tag and thermal fallback in English`() {
        val state = OverlaySubtitleState(
            isSessionRunning = true,
            isThermalMtPaused = true,
            recentLines = listOf(
                OverlayUtteranceLine(
                    id = "s1",
                    sourceText = "Hej alle sammen",
                    targetText = "",
                    speakerLabel = "Me",
                    isSelfVoice = true,
                    isSameLang = false
                )
            )
        )
        val (srcSeg, _) = OverlayStreamFormatter.buildExpandedContent(state, "", isEnglish = true)
        assertEquals("[Me] Hej alle sammen", srcSeg.fixedPrefix)

        val minimal = OverlayStreamFormatter.buildMinimalContent(
            state = state,
            displayMode = "BILINGUAL",
            previousLiveTarget = "",
            isEnglish = true
        )
        assertEquals("Thermal pause (recording active)", minimal.targetSegments.fixedPrefix)
    }
}
