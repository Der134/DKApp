package com.dkapp.mt

import java.util.Locale

/**
 * 动态术语注入过滤器（P19 两阶段优先权 + 非重叠 Span 去重）：
 * - 仅在中文翻译目标且原句实际命中（含丹麦语屈折词形还原 lemma 命中或精选 exonym 命中）时注入至多 [MAX_TERMS] 条；
 * - 阶段 1 独占选取用户自建术语表命中项，仅剩余槽位由阶段 2 精选 exonym（1–3 gram + 属格 `-s` 回退）补足；
 * - 对命中 Span 执行非重叠去重（同区间保留更长词条），最终按原文出现顺序排列；无命中时返回空表以保护 KV 前缀缓存。
 */
object GlossaryHitFilter {
    const val MAX_TERMS = 4

    fun interface LemmaResolver {
        fun lemmasFor(formsLower: Set<String>): Map<String, Set<String>>
    }

    fun interface ExonymLookup {
        fun findExonyms(ngramsLower: Set<String>): Map<String, MtGlossaryPair>
    }

    private val TOKEN_REGEX = Regex("""[\p{L}\p{N}]+(?:-[\p{L}\p{N}]+)*""")

    private val INFLECTION_SUFFIXES = listOf(
        "ernes", "enes", "edes", "erne", "ende", "ene", "ede", "ere",
        "ets", "ens", "ers", "tes", "des",
        "et", "en", "er", "es", "te", "de", "e", "r", "s"
    )
    private val LONG_UNAMBIGUOUS_SUFFIXES = setOf(
        "ernes", "enes", "edes", "erne", "ene", "ets", "ens"
    )
    private val DOUBLE_CONS_SUFFIXES = setOf(
        "ernes", "enes", "edes", "erne", "ene", "ets", "ens", "et", "en", "er", "e", "ede"
    )
    private val NOMINAL_APPEND_E_SUFFIXES = setOf(
        "en", "et", "er", "es", "ene", "erne"
    )
    private val APPEND_E_SUFFIXES = setOf(
        "ernes", "enes", "edes", "erne", "ende", "ene", "en", "te", "de", "tes", "des", "et", "er", "es", "ets", "ens", "s"
    )

    private data class Hit(
        val firstPos: Int,
        val termLen: Int,
        val priorityTier: Int, // 0 = user glossary, 1 = exonym
        val originalIdx: Int,
        val pair: MtGlossaryPair
    ) {
        val endPos: Int get() = firstPos + termLen

        fun overlaps(other: Hit): Boolean =
            firstPos < other.endPos && other.firstPos < endPos
    }

    fun select(
        source: String,
        glossary: List<MtGlossaryPair>,
        targetLang: String,
        resolver: LemmaResolver?,
        maxTerms: Int = MAX_TERMS,
        exonymLookup: ExonymLookup? = null
    ): List<MtGlossaryPair> {
        if (targetLang != HyMt3PromptBuilder.TARGET_CHINESE ||
            (glossary.isEmpty() && exonymLookup == null) ||
            source.isBlank() ||
            maxTerms <= 0
        ) {
            return emptyList()
        }

        val srcRawTokens = tokenizeRaw(source)
        if (srcRawTokens.isEmpty()) return emptyList()
        val srcTokens = srcRawTokens.map { it.lowercase(Locale.ROOT) }

        // Phase 1: User Glossary (exclusive priority)
        val userAccepted = ArrayList<Hit>()
        if (glossary.isNotEmpty()) {
            val formsForLookup = srcTokens.asSequence().filter { it.length >= 3 }.toSet()
            val lemmas: Map<String, Set<String>> = if (formsForLookup.isEmpty() || resolver == null) {
                emptyMap()
            } else {
                runCatching { resolver.lemmasFor(formsForLookup) }.getOrNull() ?: emptyMap()
            }
            val ruleCandsByToken = HashMap<String, Set<String>>()
            for (tok in srcTokens) {
                if (tok.length >= 4 && tok !in ruleCandsByToken) {
                    ruleCandsByToken[tok] = ruleInflectionCandidates(tok)
                }
            }

            val rawUserHits = ArrayList<Hit>()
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
                        if (termTok != srcTok &&
                            lemmas[srcTok]?.contains(termTok) != true &&
                            ruleCandsByToken[srcTok]?.contains(termTok) != true
                        ) {
                            matched = false
                            break
                        }
                    }
                    if (matched) {
                        rawUserHits += Hit(
                            firstPos = i,
                            termLen = termTokens.size,
                            priorityTier = 0,
                            originalIdx = idx,
                            pair = pair
                        )
                        break
                    }
                }
            }
            // Prefer longer terms first on overlapping spans, then earlier position
            val bySpanPref = rawUserHits.sortedWith(
                compareByDescending<Hit> { it.termLen }
                    .thenBy { it.firstPos }
                    .thenBy { it.originalIdx }
            )
            val seenKeys = HashSet<String>()
            for (h in bySpanPref) {
                val key = h.pair.sourceDanish.trim().lowercase(Locale.ROOT)
                if (key in seenKeys) continue
                if (userAccepted.any { it.overlaps(h) }) continue
                seenKeys.add(key)
                userAccepted.add(h)
                if (userAccepted.size >= maxTerms) break
            }
        }

        // Phase 2: Curated Exonyms (only remaining slots)
        val exonymAccepted = ArrayList<Hit>()
        val remainingSlots = maxTerms - userAccepted.size
        if (remainingSlots > 0 && exonymLookup != null) {
            val ngramCands = LinkedHashSet<String>()
            val maxN = minOf(3, srcTokens.size)
            for (n in 1..maxN) {
                for (i in 0..(srcTokens.size - n)) {
                    if (!startsWithUpper(srcRawTokens[i])) continue
                    val sub = srcTokens.subList(i, i + n)
                    ngramCands.add(sub.joinToString(" "))
                    val last = sub.last()
                    if (last.length >= 4 && last.endsWith("s") && !last.endsWith("ss")) {
                        val stemmed = sub.dropLast(1) + last.dropLast(1)
                        ngramCands.add(stemmed.joinToString(" "))
                    }
                }
            }
            val exonymMap = if (ngramCands.isEmpty()) {
                emptyMap()
            } else {
                runCatching { exonymLookup.findExonyms(ngramCands) }.getOrNull() ?: emptyMap()
            }

            if (exonymMap.isNotEmpty()) {
                val rawExoHits = ArrayList<Hit>()
                var exoIdx = 0
                for (n in maxN downTo 1) {
                    for (i in 0..(srcTokens.size - n)) {
                        if (!startsWithUpper(srcRawTokens[i])) continue
                        val sub = srcTokens.subList(i, i + n)
                        val exactKey = sub.joinToString(" ")
                        val last = sub.last()
                        val stemKey = if (last.length >= 4 && last.endsWith("s") && !last.endsWith("ss")) {
                            (sub.dropLast(1) + last.dropLast(1)).joinToString(" ")
                        } else {
                            null
                        }
                        val pair = exonymMap[exactKey] ?: stemKey?.let { exonymMap[it] } ?: continue
                        if (pair.sourceDanish.isBlank() || pair.targetChinese.isBlank()) continue
                        rawExoHits += Hit(
                            firstPos = i,
                            termLen = n,
                            priorityTier = 1,
                            originalIdx = exoIdx++,
                            pair = pair
                        )
                    }
                }
                val byExoPref = rawExoHits.sortedWith(
                    compareByDescending<Hit> { it.termLen }
                        .thenBy { it.firstPos }
                        .thenBy { it.originalIdx }
                )
                val seenKeys = userAccepted.mapTo(HashSet()) { it.pair.sourceDanish.trim().lowercase(Locale.ROOT) }
                for (h in byExoPref) {
                    val key = h.pair.sourceDanish.trim().lowercase(Locale.ROOT)
                    if (key in seenKeys) continue
                    if (userAccepted.any { it.overlaps(h) }) continue
                    if (exonymAccepted.any { it.overlaps(h) }) continue
                    seenKeys.add(key)
                    exonymAccepted.add(h)
                    if (exonymAccepted.size >= remainingSlots) break
                }
            }
        }

        val combined = ArrayList<Hit>(userAccepted.size + exonymAccepted.size)
        combined.addAll(userAccepted)
        combined.addAll(exonymAccepted)
        if (combined.isEmpty()) return emptyList()

        combined.sortWith(compareBy<Hit> { it.firstPos }.thenBy { it.priorityTier }.thenBy { it.originalIdx })
        return combined.map { it.pair }
    }

    private fun tokenizeRaw(text: String): List<String> =
        TOKEN_REGEX.findAll(text)
            .map { it.value }
            .toList()

    private fun tokenizeLower(text: String): List<String> =
        tokenizeRaw(text).map { it.lowercase(Locale.ROOT) }

    private fun startsWithUpper(tok: String): Boolean =
        tok.firstOrNull()?.isUpperCase() == true

    internal fun ruleInflectionCandidates(tokLower: String): Set<String> {
        if (tokLower.length < 4) return emptySet()
        val cands = HashSet<String>()
        for (suf in INFLECTION_SUFFIXES) {
            if (tokLower.endsWith(suf)) {
                val stem = tokLower.substring(0, tokLower.length - suf.length)
                val minStem = if (suf in LONG_UNAMBIGUOUS_SUFFIXES) 3 else 4
                if (stem.length >= minStem) {
                    cands.add(stem)
                    if (suf in DOUBLE_CONS_SUFFIXES &&
                        stem.length >= 4 &&
                        stem[stem.length - 1] == stem[stem.length - 2] &&
                        stem[stem.length - 1].isLetter()
                    ) {
                        cands.add(stem.substring(0, stem.length - 1))
                    }
                    if (suf in APPEND_E_SUFFIXES && !stem.endsWith("e")) {
                        cands.add(stem + "e")
                    }
                } else if (stem.length == 3 &&
                    suf in NOMINAL_APPEND_E_SUFFIXES &&
                    !stem.endsWith("e")
                ) {
                    // 仅恢复 +e 词尾（如 molen -> mole, gaden -> gade, timen -> time），不放宽裸 3 字母词干
                    cands.add(stem + "e")
                }
            }
        }
        return cands
    }
}
