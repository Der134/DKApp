package com.dkapp.mt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlossaryHitFilterTest {

    @Test
    fun `matches inflected source word via lemma resolver`() {
        val resolver = GlossaryHitFilter.LemmaResolver { forms ->
            if ("benægtede" in forms) mapOf("benægtede" to setOf("benægte")) else emptyMap()
        }
        val glossary = listOf(
            MtGlossaryPair("sundhedskort", "医保卡"),
            MtGlossaryPair("benægte", "否认")
        )
        val selected = GlossaryHitFilter.select(
            source = "Vidnet benægtede enhver kendskab til sagen.",
            glossary = glossary,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            resolver = resolver
        )
        assertEquals(listOf(MtGlossaryPair("benægte", "否认")), selected)
    }

    @Test
    fun `returns empty list when no glossary terms appear in source`() {
        val glossary = listOf(
            MtGlossaryPair("MitID", "丹麦电子身份认证"),
            MtGlossaryPair("sundhedskort", "医保卡")
        )
        val selected = GlossaryHitFilter.select(
            source = "Det regner i København i dag.",
            glossary = glossary,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            resolver = null
        )
        assertTrue(selected.isEmpty())
    }

    @Test
    fun `returns empty list for non-Chinese target languages`() {
        val glossary = listOf(MtGlossaryPair("MitID", "丹麦电子身份认证"))
        val selected = GlossaryHitFilter.select(
            source = "Log ind med MitID nu.",
            glossary = glossary,
            targetLang = HyMt3PromptBuilder.TARGET_ENGLISH,
            resolver = null
        )
        assertTrue(selected.isEmpty())
    }

    @Test
    fun `caps injected terms to 4 ordered by first occurrence in source`() {
        val glossary = listOf(
            MtGlossaryPair("fem", "五"),
            MtGlossaryPair("fire", "四"),
            MtGlossaryPair("tre", "三"),
            MtGlossaryPair("to", "二"),
            MtGlossaryPair("en", "一")
        )
        val selected = GlossaryHitFilter.select(
            source = "Her står en to tre fire fem i rækkefølge.",
            glossary = glossary,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            resolver = null
        )
        assertEquals(
            listOf(
                MtGlossaryPair("en", "一"),
                MtGlossaryPair("to", "二"),
                MtGlossaryPair("tre", "三"),
                MtGlossaryPair("fire", "四")
            ),
            selected
        )
    }

    @Test
    fun `handles hyphenated terms case folding and multi-word phrases`() {
        val glossary = listOf(
            MtGlossaryPair("egen læge", "家庭医生"),
            MtGlossaryPair("CPR-nummer", "个人身份证号"),
            MtGlossaryPair("MitID", "丹麦电子身份认证"),
            MtGlossaryPair("egen", "自己的")
        )
        val selected = GlossaryHitFilter.select(
            source = "Brug dit mitid og cpr-nummer hos Egen Læge.",
            glossary = glossary,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            resolver = null
        )
        // mitid at pos 2, cpr-nummer at pos 4, egen læge (len 2 > egen len 1) at pos 6, egen at pos 6
        assertEquals(
            listOf(
                MtGlossaryPair("MitID", "丹麦电子身份认证"),
                MtGlossaryPair("CPR-nummer", "个人身份证号"),
                MtGlossaryPair("egen læge", "家庭医生"),
                MtGlossaryPair("egen", "自己的")
            ),
            selected
        )
    }

    @Test
    fun `falls back to surface match when resolver throws`() {
        val failingResolver = GlossaryHitFilter.LemmaResolver { _ ->
            throw IllegalStateException("DB busy")
        }
        val glossary = listOf(
            MtGlossaryPair("MitID", "丹麦电子身份认证"),
            MtGlossaryPair("ikke", "不")
        )
        val selected = GlossaryHitFilter.select(
            source = "Husk MitID ved login.",
            glossary = glossary,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            resolver = failingResolver
        )
        assertEquals(listOf(MtGlossaryPair("MitID", "丹麦电子身份认证")), selected)
    }
}
