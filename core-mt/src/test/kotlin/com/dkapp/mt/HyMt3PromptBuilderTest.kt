package com.dkapp.mt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HyMt3PromptBuilderTest {

    @Test
    fun `builds exact official Hy-MT3 Chinese prompt without English system prompt`() {
        val standard = HyMt3PromptBuilder.buildFullPrompt("Vi mødes i uge 42.")
        assertEquals(
            "将以下文本翻译为中文，注意只需要输出翻译后的结果，不要额外解释：\n\nVi mødes i uge 42.",
            standard
        )

        val withGlossary = HyMt3PromptBuilder.buildFullPrompt(
            sourceText = "Øresundsbroen åbner kl. 14.",
            glossary = listOf(MtGlossaryPair("Øresundsbroen", "厄勒海峡大桥"))
        )
        assertTrue(withGlossary.startsWith("参考下面的翻译：\nØresundsbroen 翻译成 厄勒海峡大桥\n将以下文本翻译为中文"))
        assertTrue(withGlossary.contains("必须原样使用上面指定的译名"))
        assertTrue(withGlossary.endsWith("Øresundsbroen åbner kl. 14."))

        val zhToDaNoGlossary = HyMt3PromptBuilder.buildFullPrompt("我们在北星路12号见面。", HyMt3PromptBuilder.TARGET_DANISH)
        assertTrue(zhToDaNoGlossary.contains("路名 门牌号"))
        assertTrue(zhToDaNoGlossary.contains("出发/到达方向"))

        val zhToDaWithGlossary = HyMt3PromptBuilder.buildFullPrompt(
            sourceText = "请去中心广场8号。",
            targetLang = HyMt3PromptBuilder.TARGET_DANISH,
            glossary = listOf(MtGlossaryPair("Centrum", "中心"))
        )
        assertTrue(zhToDaWithGlossary.contains("必须原样使用上面指定的译名"))
        assertTrue(zhToDaWithGlossary.contains("路名 门牌号"))
        assertTrue(zhToDaWithGlossary.contains("陈述句"))

        val daToZh = HyMt3PromptBuilder.buildFullPrompt(
            sourceText = "Vi mødes kl. 09:00.",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA
        )
        assertTrue(daToZh.contains("勿臆造上午/下午/晚上"))
        assertTrue(daToZh.contains("出发/到达方向"))
        assertTrue(daToZh.contains("否定及事实确定性"))
    }

    @Test
    fun `priority engine gate schedules high priority prompt ahead of queued normal tasks`() = runBlocking {
        val gate = PriorityEngineGate()
        val order = mutableListOf<String>()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()

        val j1 = launch {
            gate.withGate(highPriority = false) {
                order += "normal-running"
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
        }
        firstEntered.await()

        val jNormalQueued = launch {
            gate.withGate(highPriority = false) {
                order += "normal-queued"
            }
        }
        delay(20)
        val jHigh = launch {
            gate.withGate(highPriority = true) {
                order += "high-priority"
            }
        }
        delay(20)
        releaseFirst.complete(Unit)

        j1.join()
        jNormalQueued.join()
        jHigh.join()

        assertEquals(listOf("normal-running", "high-priority", "normal-queued"), order)
    }

    @Test
    fun `builds official context refinement prompt with background and glossary`() {
        val noCtx = HyMt3PromptBuilder.buildContextRefinementPrompt(
            sourceText = "Hello world",
            backgroundContext = "  ",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE
        )
        assertEquals(
            HyMt3PromptBuilder.buildFullPrompt("Hello world", HyMt3PromptBuilder.TARGET_CHINESE),
            noCtx
        )

        val withCtx = HyMt3PromptBuilder.buildContextRefinementPrompt(
            sourceText = "Vi rykker det til uge 43.",
            backgroundContext = "[A] Kan vi mødes i uge 42?",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            glossary = listOf(MtGlossaryPair("København", "哥本哈根"))
        )
        assertTrue(withCtx.startsWith("参考下面的翻译：\nKøbenhavn 翻译成 哥本哈根\n【背景信息】"))
        assertTrue(withCtx.contains("请结合背景信息将以下文本翻译为中文，注意必须原样使用上面指定的译名"))
        assertTrue(withCtx.endsWith("【待翻译文本】\nVi rykker det til uge 43."))
    }

    @Test
    fun `trilingual router handles normalization asr selection and same language skip`() {
        assertEquals(
            SpokenLanguage.ZH to SpokenLanguage.EN,
            TrilingualLanguageRouter.normalizePair(SpokenLanguage.ZH, SpokenLanguage.ZH)
        )
        assertEquals(
            SpokenLanguage.DA to SpokenLanguage.ZH,
            TrilingualLanguageRouter.normalizePair(SpokenLanguage.DA, SpokenLanguage.ZH_EN_AUTO)
        )
        assertEquals("中/英→中", TrilingualLanguageRouter.pairBadge(SpokenLanguage.ZH_EN_AUTO, SpokenLanguage.ZH))

        assertEquals(
            ActiveAsrKind.PIANISSIMO_DA,
            TrilingualLanguageRouter.resolveAsrKind(SpokenLanguage.DA, "SENSEVOICE", true, true)
        )
        assertEquals(
            ActiveAsrKind.SENSEVOICE_ZH_EN,
            TrilingualLanguageRouter.resolveAsrKind(SpokenLanguage.ZH_EN_AUTO, "XASR", hasXAsr = false, hasSenseVoice = true)
        )

        val skipZh = TrilingualLanguageRouter.resolveTranslationDecision(
            text = "之前有顾客自己带酒水",
            configuredSource = SpokenLanguage.ZH_EN_AUTO,
            configuredTarget = SpokenLanguage.ZH
        )
        assertTrue(skipZh.shouldSkipSameLang)
        assertEquals(SpokenLanguage.ZH, skipZh.detectedLanguage)

        val transEn = TrilingualLanguageRouter.resolveTranslationDecision(
            text = "We will ship the release on Friday.",
            configuredSource = SpokenLanguage.ZH_EN_AUTO,
            configuredTarget = SpokenLanguage.ZH
        )
        assertEquals(false, transEn.shouldSkipSameLang)
        assertEquals(SpokenLanguage.EN, transEn.detectedLanguage)
        assertEquals(SpokenLanguage.ZH, transEn.effectiveTarget)
    }
}
