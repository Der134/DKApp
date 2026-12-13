package com.dkapp.mt

import java.util.Locale

/**
 * 动态术语注入过滤器：
 * - 仅在中文翻译目标且原句实际命中（含丹麦语屈折词形还原 lemma 命中）时按出现顺序注入至多 [MAX_TERMS] 条术语；
 * - 避免将无关术语塞入 Hy-MT3 前缀而稀释遵从度或诱发 KV 前缀缓存失效。
 */
object GlossaryHitFilter {
    const val MAX_TERMS = 4

    fun interface LemmaResolver {
        fun lemmasFor(formsLower: Set<String>): Map<String, Set<String>>
    }

    private val TOKEN_REGEX = Regex("""[\p{L}\p{N}]+(?:-[\p{L}\p{N}]+)*""")

    private data class Hit(
        val firstPos: Int,
        val termLen: Int,
        val originalIdx: Int,
        val pair: MtGlossaryPair
    )

    fun select(
        source: String,
        glossary: List<MtGlossaryPair>,
        targetLang: String,
        resolver: LemmaResolver?,
        maxTerms: Int = MAX_TERMS
    ): List<MtGlossaryPair> {
        if (targetLang != HyMt3PromptBuilder.TARGET_CHINESE || glossary.isEmpty() || source.isBlank() || maxTerms <= 0) {
            return emptyList()
        }

        val srcTokens = tokenizeLower(source)
        if (srcTokens.isEmpty()) return emptyList()

        val formsForLookup = srcTokens.asSequence().filter { it.length >= 3 }.toSet()
        val lemmas: Map<String, Set<String>> = if (formsForLookup.isEmpty() || resolver == null) {
            emptyMap()
        } else {
            runCatching { resolver.lemmasFor(formsForLookup) }.getOrNull() ?: emptyMap()
        }

        val hits = ArrayList<Hit>()
        glossary.forEachIndexed { idx, pair ->
            if (pair.sourceDanish.isBlank() || pair.targetChinese.isBlank()) return@forEachIndexed
            val termTokens = tokenizeLower(pair.sourceDanish)
            if (termTokens.isEmpty() || termTokens.size > srcTokens.size) return@forEachIndexed

            val limit = srcTokens.size - termTokens.size
            for (i in 0..limit) {
                var matched = true
                for (k in termTokens.indices) {
                    val srcTok = srcTokens[i + k]
                    val termTok = termTokens[k]
                    if (termTok != srcTok && lemmas[srcTok]?.contains(termTok) != true) {
                        matched = false
                        break
                    }
                }
                if (matched) {
                    hits += Hit(firstPos = i, termLen = termTokens.size, originalIdx = idx, pair = pair)
                    break
                }
            }
        }

        if (hits.isEmpty()) return emptyList()
        hits.sortWith(
            compareBy<Hit> { it.firstPos }
                .thenByDescending { it.termLen }
                .thenBy { it.originalIdx }
        )

        val out = ArrayList<MtGlossaryPair>(minOf(maxTerms, hits.size))
        val seenKeys = HashSet<String>()
        for (h in hits) {
            val key = h.pair.sourceDanish.trim().lowercase(Locale.ROOT)
            if (seenKeys.add(key)) {
                out += h.pair
                if (out.size >= maxTerms) break
            }
        }
        return out
    }

    private fun tokenizeLower(text: String): List<String> =
        TOKEN_REGEX.findAll(text)
            .map { it.value.lowercase(Locale.ROOT) }
            .toList()
}
