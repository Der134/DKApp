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
        // mitid at pos 2, cpr-nummer at pos 4, egen læge (len 2) covers [6, 8) so overlapping "egen" is deduplicated
        assertEquals(
            listOf(
                MtGlossaryPair("MitID", "丹麦电子身份认证"),
                MtGlossaryPair("CPR-nummer", "个人身份证号"),
                MtGlossaryPair("egen læge", "家庭医生")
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

    @Test
    fun `matches exonyms even when user glossary is empty and supports genitive -s`() {
        val exonymLookup = GlossaryHitFilter.ExonymLookup { ngrams ->
            buildMap {
                if ("øresund" in ngrams) put("øresund", MtGlossaryPair("Øresund", "厄勒海峡"))
                if ("amager" in ngrams) put("amager", MtGlossaryPair("Amager", "阿迈厄"))
            }
        }
        val selected = GlossaryHitFilter.select(
            source = "Toget krydser Øresunds kyst mod Amager.",
            glossary = emptyList(),
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            resolver = null,
            exonymLookup = exonymLookup
        )
        assertEquals(
            listOf(
                MtGlossaryPair("Øresund", "厄勒海峡"),
                MtGlossaryPair("Amager", "阿迈厄")
            ),
            selected
        )
    }

    @Test
    fun `user glossary has exclusive priority over earlier exonyms within 4-slot cap`() {
        val exonymLookup = GlossaryHitFilter.ExonymLookup {
            mapOf(
                "rødovre" to MtGlossaryPair("Rødovre", "勒藻厄"),
                "amager" to MtGlossaryPair("Amager", "阿迈厄")
            )
        }
        val userGlossary = listOf(
            MtGlossaryPair("en", "一"),
            MtGlossaryPair("to", "二"),
            MtGlossaryPair("tre", "三"),
            MtGlossaryPair("fire", "四")
        )
        val selected = GlossaryHitFilter.select(
            source = "Rødovre og Amager har en to tre fire stationer.",
            glossary = userGlossary,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            resolver = null,
            exonymLookup = exonymLookup
        )
        assertEquals(4, selected.size)
        assertEquals(listOf("en", "to", "tre", "fire"), selected.map { it.sourceDanish })
    }

    @Test
    fun `overlapping exonym spans keep longer phrase and zero hits return empty`() {
        val exonymLookup = GlossaryHitFilter.ExonymLookup { ngrams ->
            buildMap {
                if ("nyhavn" in ngrams) put("nyhavn", MtGlossaryPair("Nyhavn", "新港"))
                if ("nyhavn færge" in ngrams) put("nyhavn færge", MtGlossaryPair("Nyhavn Færge", "新港渡轮"))
            }
        }
        val selected = GlossaryHitFilter.select(
            source = "Vi tager Nyhavn Færge i dag.",
            glossary = emptyList(),
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            resolver = null,
            exonymLookup = exonymLookup
        )
        assertEquals(listOf(MtGlossaryPair("Nyhavn Færge", "新港渡轮")), selected)

        val empty = GlossaryHitFilter.select(
            source = "God morgen i dag.",
            glossary = emptyList(),
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            resolver = null,
            exonymLookup = exonymLookup
        )
        assertTrue(empty.isEmpty())
    }

    @Test
    fun `conservative Danish suffix fallback matches inflections and compounds without resolver`() {
        val cases = listOf(
            "Kommunen fremsendte afgørelsen." to MtGlossaryPair("fremsende", "寄送"),
            "Butikken tilbagekaldte partiet." to MtGlossaryPair("tilbagekalde", "召回"),
            "Foreningen indkaldte medlemmerne." to MtGlossaryPair("indkalde", "召集"),
            "Passagererne blev ombooket til næste tog." to MtGlossaryPair("ombooke", "改签"),
            "Vær opmærksom på parkeringsforbuddet i gaden." to MtGlossaryPair("parkeringsforbud", "禁止停车规定"),
            "Brevet ligger i postkassen." to MtGlossaryPair("postkasse", "信箱"),
            "Aflever paraply i garderoben." to MtGlossaryPair("garderobe", "衣帽间"),
            "Prisen inkluderer reservedele." to MtGlossaryPair("reservedel", "零配件"),
            "Meld flytning til Folkeregisteret." to MtGlossaryPair("Folkeregister", "户籍登记处")
        )
        for ((src, pair) in cases) {
            val selected = GlossaryHitFilter.select(
                source = src,
                glossary = listOf(pair),
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                resolver = null
            )
            assertEquals("Failed for source: $src", listOf(pair), selected)
        }
    }

    @Test
    fun `exonym phase 2 requires capitalized initial token and blocks lowercase common words`() {
        val exonymLookup = GlossaryHitFilter.ExonymLookup { ngrams ->
            buildMap {
                if ("hovedstaden" in ngrams) put("hovedstaden", MtGlossaryPair("Hovedstaden", "首都大区"))
                if ("rødovre" in ngrams) put("rødovre", MtGlossaryPair("Rødovre", "勒藻厄"))
                if ("øresund" in ngrams) put("øresund", MtGlossaryPair("Øresund", "厄勒海峡"))
            }
        }
        val lowercaseBlocked = GlossaryHitFilter.select(
            source = "Jerusalem er hovedstaden i Israel og jeg så rødovre.",
            glossary = emptyList(),
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            resolver = null,
            exonymLookup = exonymLookup
        )
        assertTrue(lowercaseBlocked.isEmpty())

        val upperAllowed = GlossaryHitFilter.select(
            source = "Toget kører fra RØDOVRE over Øresunds kyst.",
            glossary = emptyList(),
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            resolver = null,
            exonymLookup = exonymLookup
        )
        assertEquals(
            listOf(
                MtGlossaryPair("Rødovre", "勒藻厄"),
                MtGlossaryPair("Øresund", "厄勒海峡")
            ),
            upperAllowed
        )
    }

    @Test
    fun `matches extended Danish definite plural genitive and 3-letter noun inflections`() {
        val cases = listOf(
            "Aftalernes vilkår skal bevares." to MtGlossaryPair("aftale", "协议"),
            "Forbuddets tekst hænger ved indgangen." to MtGlossaryPair("forbud", "禁令"),
            "Medlemmernes forslag blev vedtaget." to MtGlossaryPair("medlem", "成员"),
            "Dokumenternes bilag mangler." to MtGlossaryPair("dokument", "文件"),
            "Kontrakten gennemførtes i går." to MtGlossaryPair("gennemføre", "执行"),
            "Togets afgang blev ændret." to MtGlossaryPair("tog", "列车"),
            "Husene ligger mod syd." to MtGlossaryPair("hus", "房屋"),
            "Broens vognbane er spærret." to MtGlossaryPair("bro", "桥梁"),
            "Den afgørende beslutning følger." to MtGlossaryPair("afgøre", "决定"),
            "Vi går langs molen ved solnedgang." to MtGlossaryPair("mole", "防波堤"),
            "Katten gemmer sig bag hækken." to MtGlossaryPair("hæk", "树篱"),
            "Jeg venter på bussen i gaden." to MtGlossaryPair("bus", "公交车"),
            "Stil koppen på bordet." to MtGlossaryPair("kop", "杯子"),
            "Bilen drejer ind i gaden." to MtGlossaryPair("gade", "街道"),
            "Timen starter præcis." to MtGlossaryPair("time", "课程")
        )
        for ((src, pair) in cases) {
            val selected = GlossaryHitFilter.select(
                source = src,
                glossary = listOf(pair),
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                resolver = null
            )
            assertEquals("Failed for source: $src", listOf(pair), selected)
        }
    }
}
