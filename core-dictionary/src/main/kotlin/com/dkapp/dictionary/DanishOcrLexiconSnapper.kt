package com.dkapp.dictionary

import kotlin.math.abs

interface DanishLexiconLookup {
    fun findExactRanks(wordsLower: Set<String>): Map<String, Int>
    fun findDiacriticCandidatesByAscii(asciiKeys: Set<String>): List<Pair<String, Int>>
    fun findFormZipf(wordsLower: Set<String>): Map<String, Double>? = null
    fun findEnGuardWords(wordsLower: Set<String>): Set<String>? = null
    fun findProperNounHits(keysLower: Set<String>): Set<String>? = null
}

class SqliteDanishLexiconLookup(
    private val engine: SqliteLexiconEngine,
    private val aux: DanishOcrAuxLexicon? = null,
    private val properNouns: DanishProperNounSidecar? = null
) : DanishLexiconLookup {
    override fun findExactRanks(wordsLower: Set<String>): Map<String, Int> =
        engine.findDanishExactRanksSync(wordsLower)

    override fun findDiacriticCandidatesByAscii(asciiKeys: Set<String>): List<Pair<String, Int>> =
        engine.findDanishDiacriticCandidatesByAsciiSync(asciiKeys)

    override fun findFormZipf(wordsLower: Set<String>): Map<String, Double>? =
        aux?.findFormZipfSync(wordsLower)

    override fun findEnGuardWords(wordsLower: Set<String>): Set<String>? =
        aux?.findEnGuardSync(wordsLower)

    override fun findProperNounHits(keysLower: Set<String>): Set<String>? =
        properNouns?.findWhitelistHitsSync(keysLower)
}

data class LexiconSnapResult(
    val snappedText: String,
    val changes: List<String>
)

/**
 * 零常驻堆内存丹麦语 OCR 真机词库吸附器（P12 + P17 v2）：
 * - 对齐 dk_lexicon_full.db（主词条 + 屈折变位），多语段头状态机 + 强德语/英语护栏避免外语段落误伤；
 * - 支持 ö->ø / ä->æ 低代价双点音标信道，并在可选边车 `dk_ocr_aux.db` 存在时启用词形级 Zipf 竞争弃权与英语高频词弱 e 信道拦截。
 */
class DanishOcrLexiconSnapper(
    private val lookup: DanishLexiconLookup
) {
    private enum class SectionState { NEUTRAL, DANISH, FOREIGN }

    fun snapDocument(rawText: String): LexiconSnapResult {
        if (rawText.isBlank()) return LexiconSnapResult(rawText, emptyList())

        val rawLines = rawText.replace("\r\n", "\n").split('\n')
        val workingLines = ArrayList<String>(rawLines.size)
        val foreignLineFlags = BooleanArray(rawLines.size)
        val changes = mutableListOf<String>()

        // Pre-pass: 多语国家代码段头状态机 + 二元搭配消歧
        var sectionState = SectionState.NEUTRAL
        for (lineIdx in rawLines.indices) {
            val origLine = rawLines[lineIdx]
            parseSectionHeader(origLine)?.let { sectionState = it }
            if (isForeignProtectedLine(origLine, sectionState)) {
                foreignLineFlags[lineIdx] = true
                workingLines.add(origLine)
                continue
            }
            var line = origLine
            line = BEDST_FOR_REGEX.replace(line) { m ->
                val prefix = m.groupValues[1] + m.groupValues[2]
                val fixed = applyCaseStyle(m.groupValues[3], "før")
                if (m.groupValues[3] != fixed) changes.add("${m.groupValues[3]} -> $fixed")
                prefix + fixed
            }
            line = OPBEVARING_TORT_REGEX.replace(line) { m ->
                val prefix = m.groupValues[1]
                val fixed = applyCaseStyle(m.groupValues[2], "tørt")
                if (m.groupValues[2] != fixed) changes.add("${m.groupValues[2]} -> $fixed")
                prefix + fixed
            }
            workingLines.add(line)
        }

        // Collect all eligible tokens across non-foreign lines for batched DB lookups
        data class TokenOcc(
            val lineIdx: Int,
            val start: Int,
            val end: Int,
            val surface: String,
            val lower: String,
            val key: String
        )

        val tokenOccs = ArrayList<TokenOcc>()
        val protectedTokenIndices = HashSet<Int>()
        val exactQueryWords = HashSet<String>()
        val pnPhraseCands = LinkedHashSet<String>()
        val pnSingleCands = LinkedHashSet<String>()
        val lineTokenRanges = ArrayList<Triple<Int, List<TokenOcc>, Int>>() // (lineIdx, lineTokens, baseGlobalIdx)

        for (lineIdx in workingLines.indices) {
            if (foreignLineFlags[lineIdx]) continue
            val line = workingLines[lineIdx]
            val lineTokens = ArrayList<TokenOcc>()
            WORD_REGEX.findAll(line).forEach { m ->
                val s = m.range.first
                val e = m.range.last + 1
                if (isUrlOrEmailProtected(line, s, e)) return@forEach
                val surf = m.value
                val low = surf.lowercase()
                val key = foldUmlautToDanish(low)
                lineTokens.add(TokenOcc(lineIdx, s, e, surf, low, key))
            }
            val baseGlobalIdx = tokenOccs.size
            lineTokenRanges.add(Triple(lineIdx, lineTokens, baseGlobalIdx))
            // Collect 2..3-word capitalized proper noun phrases & single capitalized tokens for sidecar lookup
            for (k in lineTokens.indices) {
                val occ = lineTokens[k]
                if (occ.surface.any { it.isUpperCase() }) {
                    if (occ.lower.length >= 3) pnSingleCands.add(occ.lower)
                    for (n in 2..3) {
                        if (k + n <= lineTokens.size) {
                            val span = lineTokens.subList(k, k + n)
                            if (span.any { t -> t.surface.any { it.isUpperCase() } }) {
                                pnPhraseCands.add(span.joinToString(" ") { it.lower })
                            }
                        }
                    }
                }
            }
            // P13 local English sliding-window protection on mixed DA/EN lines (prevents e.g. 'are' -> 'åre')
            for (k in lineTokens.indices) {
                val occ = lineTokens[k]
                val wStart = (k - 3).coerceAtLeast(0)
                val wEnd = (k + 3).coerceAtMost(lineTokens.lastIndex)
                val tightStart = (k - 2).coerceAtLeast(0)
                val tightEnd = (k + 2).coerceAtMost(lineTokens.lastIndex)
                val isLocalEnglishPhrase = if (
                    occ.lower in ENGLISH_WINDOW_WORDS &&
                    !occ.lower.any { it in "æøåäö" } &&
                    (tightStart..tightEnd).none { idx -> lineTokens[idx].lower.any { it in "æøåäö" } }
                ) {
                    val otherEnglishHits = (wStart..wEnd).count { idx ->
                        idx != k && lineTokens[idx].lower in ENGLISH_WINDOW_WORDS
                    }
                    otherEnglishHits >= 2
                } else {
                    false
                }

                val globalIdx = tokenOccs.size
                tokenOccs.add(occ)
                if (isLocalEnglishPhrase) {
                    protectedTokenIndices.add(globalIdx)
                } else if (occ.lower.length >= 3 && occ.lower !in LOANWORD_WHITELIST) {
                    exactQueryWords.add(occ.key)
                    if (occ.key.length >= 8) {
                        for (split in 4..(occ.key.length - 3)) {
                            exactQueryWords.add(occ.key.substring(0, split))
                            exactQueryWords.add(occ.key.substring(split))
                            if (occ.key[split] == 's' && occ.key.length - split - 1 >= 3) {
                                exactQueryWords.add(occ.key.substring(split + 1))
                            }
                        }
                    }
                }
            }
        }

        if (tokenOccs.isEmpty()) {
            return LexiconSnapResult(workingLines.joinToString("\n"), changes)
        }

        val allPnQuery = LinkedHashSet<String>(pnPhraseCands.size + pnSingleCands.size).apply {
            addAll(pnPhraseCands)
            addAll(pnSingleCands)
        }
        val pnHits = if (allPnQuery.isNotEmpty()) {
            lookup.findProperNounHits(allPnQuery).orEmpty()
        } else {
            emptySet()
        }
        if (pnHits.isNotEmpty()) {
            for ((_, lineTokens, baseGlobalIdx) in lineTokenRanges) {
                for (k in lineTokens.indices) {
                    for (n in 3 downTo 2) {
                        if (k + n <= lineTokens.size) {
                            val span = lineTokens.subList(k, k + n)
                            if (span.any { t -> t.surface.any { it.isUpperCase() } }) {
                                val phraseKey = span.joinToString(" ") { it.lower }
                                if (phraseKey in pnHits) {
                                    for (j in 0 until n) {
                                        protectedTokenIndices.add(baseGlobalIdx + k + j)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val exactRanks = lookup.findExactRanks(exactQueryWords)
        val replacementCache = HashMap<String, String?>()
        val oovKeyToOrigLows = LinkedHashMap<String, MutableSet<String>>()
        val candidateZipfCache = HashMap<String, Double>()

        for (occIdx in tokenOccs.indices) {
            if (occIdx in protectedTokenIndices) continue
            val occ = tokenOccs[occIdx]
            val low = occ.lower
            if (low.length < 3 || low in LOANWORD_WHITELIST) continue
            val key = occ.key
            if (key != low) {
                if (key in exactRanks) {
                    replacementCache[low] = key
                } else {
                    oovKeyToOrigLows.getOrPut(key) { LinkedHashSet() }.add(low)
                }
            } else {
                if (low in exactRanks) continue
                if (isValidDanishCompound(low, exactRanks)) continue
                oovKeyToOrigLows.getOrPut(low) { LinkedHashSet() }.add(low)
            }
        }

        if (oovKeyToOrigLows.isNotEmpty()) {
            val oovKeys = oovKeyToOrigLows.keys
            val asciiLookupKeys = LinkedHashSet<String>()
            val opticalVariantsByWord = HashMap<String, Set<String>>()

            for (oov in oovKeys) {
                collectAsciiKeys(oov, asciiLookupKeys)
                if (oov.length >= 9) {
                    for (split in 4..(oov.length - 4)) {
                        val pref = oov.substring(0, split)
                        if (pref in exactRanks) {
                            val suff1 = oov.substring(split)
                            collectAsciiKeys(suff1, asciiLookupKeys)
                            if (oov[split] == 's' && oov.length - split - 1 >= 4) {
                                collectAsciiKeys(oov.substring(split + 1), asciiLookupKeys)
                            }
                        }
                    }
                }
                if (oov.length >= 4) {
                    val opts = generateOpticalSingleSubCandidates(oov)
                    if (opts.isNotEmpty()) {
                        opticalVariantsByWord[oov] = opts
                    }
                }
            }

            val diacriticCandidates = if (asciiLookupKeys.isNotEmpty()) {
                lookup.findDiacriticCandidatesByAscii(asciiLookupKeys)
            } else {
                emptyList()
            }
            val opticalRankMap = if (opticalVariantsByWord.isNotEmpty()) {
                val allOpts = HashSet<String>()
                opticalVariantsByWord.values.forEach { allOpts.addAll(it) }
                lookup.findExactRanks(allOpts)
            } else {
                emptyMap()
            }

            val tier12Cands = LinkedHashMap<String, String>()
            val tier3Repl = HashMap<String, String?>()
            for (oov in oovKeys) {
                val t12 = resolveTier12Oov(oov, exactRanks, diacriticCandidates)
                if (t12 != null && t12 != oov) {
                    tier12Cands[oov] = t12
                } else if (t12 == null) {
                    tier3Repl[oov] = resolveTier3Optical(oov, opticalVariantsByWord[oov], opticalRankMap)
                }
            }

            val replKey = HashMap<String, String?>()
            if (tier12Cands.isNotEmpty()) {
                val compSets = HashMap<String, Set<String>>(tier12Cands.size)
                val allZipfWords = LinkedHashSet<String>()
                for ((w, cand) in tier12Cands) {
                    val cset = buildCompetitorSet(w, cand)
                    compSets[w] = cset
                    allZipfWords.add(cand)
                    allZipfWords.addAll(cset)
                }
                val zipfMap = lookup.findFormZipf(allZipfWords)
                if (zipfMap != null) candidateZipfCache.putAll(zipfMap)
                val enGuardHits = lookup.findEnGuardWords(tier12Cands.keys.toSet())

                for ((w, cand) in tier12Cands) {
                    var blocked = false
                    if (zipfMap != null) {
                        val zipfC = zipfMap[cand] ?: 0.0
                        val maxComp = compSets[w]?.maxOfOrNull { zipfMap[it] ?: 0.0 } ?: 0.0
                        if (maxComp > 0.0 && maxComp >= zipfC) {
                            blocked = true
                        }
                    }
                    if (!blocked && enGuardHits != null && w in enGuardHits && hasWeakEDiacriticSub(w, cand)) {
                        blocked = true
                    }
                    replKey[w] = if (blocked) null else cand
                }
            }
            for ((w, optCand) in tier3Repl) {
                replKey[w] = optCand
            }
            val tier3Cands = tier3Repl.values.filterNotNull().toSet()
            if (tier3Cands.isNotEmpty() && pnHits.isNotEmpty()) {
                lookup.findFormZipf(tier3Cands)?.let { candidateZipfCache.putAll(it) }
            }

            for ((key, origLows) in oovKeyToOrigLows) {
                val resolved = replKey[key]
                for (origLow in origLows) {
                    replacementCache[origLow] = resolved
                }
            }
        }

        val outLines = ArrayList<String>(workingLines.size)
        for (lineIdx in workingLines.indices) {
            val line = workingLines[lineIdx]
            if (foreignLineFlags[lineIdx]) {
                outLines.add(line)
                continue
            }
            val lineOccs = tokenOccs.withIndex().filter { it.value.lineIdx == lineIdx }
            if (lineOccs.isEmpty()) {
                outLines.add(line)
                continue
            }
            val sb = StringBuilder(line.length + 16)
            var cursor = 0
            for ((globalIdx, occ) in lineOccs) {
                sb.append(line, cursor, occ.start)
                var replLower = if (globalIdx in protectedTokenIndices) null else replacementCache[occ.lower]
                if (replLower != null && replLower != occ.lower && pnHits.isNotEmpty() &&
                    occ.lower in pnHits && occ.surface.any { it.isUpperCase() }
                ) {
                    val candZipf = candidateZipfCache[replLower] ?: 0.0
                    val isAllCaps = occ.surface.all { !it.isLetter() || it.isUpperCase() }
                    val isLineInitial = occ.start == 0 || line.substring(0, occ.start).isBlank() ||
                        line.substring(0, occ.start).trimEnd().let { it.endsWith('.') || it.endsWith('!') || it.endsWith('?') || it.endsWith(':') }
                    val allowHighFreqRestore = candZipf >= 4.0 && (isAllCaps || isLineInitial)
                    if (!allowHighFreqRestore) {
                        replLower = null
                    }
                }
                if (replLower != null && replLower != occ.lower) {
                    val styled = applyCaseStyle(occ.surface, replLower)
                    sb.append(styled)
                    changes.add("${occ.surface} -> $styled")
                } else {
                    sb.append(occ.surface)
                }
                cursor = occ.end
            }
            sb.append(line, cursor, line.length)
            outLines.add(sb.toString())
        }

        return LexiconSnapResult(outLines.joinToString("\n"), changes)
    }

    private fun resolveTier12Oov(
        oov: String,
        exactRanks: Map<String, Int>,
        diacriticCandidates: List<Pair<String, Int>>
    ): String? {
        // Tier 1: pure diacritic restore (1..2 substitutions of o/e->ø, a/aa->å, a/e/ae->æ)
        findBestTier1DiacriticMatch(oov, diacriticCandidates)?.let { return it }

        // Tier 2: long compound (len >= 9) whose prefix is valid Danish and suffix matches Tier 1
        if (oov.length >= 9) {
            var bestCompound: Pair<String, Pair<Int, Int>>? = null // fullWord to (substitutions, rank)
            for (split in (oov.length - 4) downTo 4) {
                val pref = oov.substring(0, split)
                if (pref !in exactRanks) continue
                val suff = oov.substring(split)
                if (suff.length >= 4) {
                    findBestTier1DiacriticMatchWithCost(suff, diacriticCandidates)?.let { (fixedSuff, costRank) ->
                        val candFull = pref + fixedSuff
                        if (bestCompound == null || compareCostRank(costRank, bestCompound!!.second) < 0) {
                            bestCompound = candFull to costRank
                        }
                    }
                }
                if (oov[split] == 's' && oov.length - split - 1 >= 4) {
                    val suffAfterS = oov.substring(split + 1)
                    findBestTier1DiacriticMatchWithCost(suffAfterS, diacriticCandidates)?.let { (fixedSuff, costRank) ->
                        val candFull = pref + "s" + fixedSuff
                        if (bestCompound == null || compareCostRank(costRank, bestCompound!!.second) < 0) {
                            bestCompound = candFull to costRank
                        }
                    }
                }
            }
            if (bestCompound != null) return bestCompound!!.first
        }
        return null
    }

    private fun resolveTier3Optical(
        oov: String,
        opticalVariants: Set<String>?,
        opticalRanks: Map<String, Int>
    ): String? {
        // Tier 3: optical single-char confusion (len >= 6; plus w<->v at len >= 4 with strict rank <= 40,000) & 2-char ligatures (len >= 6)
        if (!opticalVariants.isNullOrEmpty() &&
            (oov.length >= 6 || (oov.length >= 4 && ('w' in oov || 'v' in oov)))
        ) {
            val optCands = ArrayList<Pair<Int, String>>()
            for (v in opticalVariants) {
                val rk = opticalRanks[v] ?: continue
                if (oov.length < 6 && rk > 40_000) continue
                optCands.add(rk to v)
            }
            if (optCands.isNotEmpty()) {
                optCands.sortBy { it.first }
                if (optCands.size == 1 || optCands[0].first * 4 < optCands[1].first) {
                    return optCands[0].second
                }
            }
        }
        return null
    }

    private fun findBestTier1DiacriticMatch(
        word: String,
        candidates: List<Pair<String, Int>>
    ): String? = findBestTier1DiacriticMatchWithCost(word, candidates)?.first

    private fun findBestTier1DiacriticMatchWithCost(
        word: String,
        candidates: List<Pair<String, Int>>
    ): Pair<String, Pair<Int, Int>>? {
        var bestWord: String? = null
        var bestSubs = Int.MAX_VALUE
        var bestRank = Int.MAX_VALUE

        for ((cand, rank) in candidates) {
            val subs = countDiacriticSubstitutions(word, cand)
            if (subs in 1..2) {
                if (subs < bestSubs || (subs == bestSubs && rank < bestRank)) {
                    bestWord = cand
                    bestSubs = subs
                    bestRank = rank
                }
            }
        }
        return if (bestWord != null) bestWord!! to (bestSubs to bestRank) else null
    }

    private fun countDiacriticSubstitutions(ocr: String, cand: String): Int =
        alignDiacriticSubstitutions(ocr, cand).first

    private fun hasWeakEDiacriticSub(ocr: String, cand: String): Boolean {
        val (subs, usedWeakE) = alignDiacriticSubstitutions(ocr, cand)
        return subs in 1..2 && usedWeakE
    }

    /**
     * 计算将 OCR 词 [ocr] 变换为词库候选 [cand] 所需的合法变音符替换次数及是否命中弱 e->ø/æ 单字符信道：
     * 允许单字符 o/e/ø->ø, a/å->å, a/e/æ->æ 以及双字符 aa->å, ae->æ；若含其他差异返回 (-1, false)。
     */
    private fun alignDiacriticSubstitutions(ocr: String, cand: String): Pair<Int, Boolean> {
        if (abs(ocr.length - cand.length) > 2) return -1 to false
        var i = 0
        var j = 0
        var subs = 0
        var usedWeakE = false
        while (i < ocr.length && j < cand.length) {
            val a = ocr[i]
            val b = cand[j]
            if (a == b) {
                i++
                j++
                continue
            }
            if (b == 'å' && i + 1 < ocr.length && ocr[i] == 'a' && ocr[i + 1] == 'a') {
                subs++
                i += 2
                j += 1
                continue
            }
            if (b == 'æ' && i + 1 < ocr.length && ocr[i] == 'a' && ocr[i + 1] == 'e') {
                subs++
                i += 2
                j += 1
                continue
            }
            val singleMatch = when (b) {
                'ø' -> a == 'o' || a == 'e' || a == 'ø'
                'å' -> a == 'a' || a == 'å'
                'æ' -> a == 'a' || a == 'e' || a == 'æ'
                else -> false
            }
            if (!singleMatch) return -1 to false
            if (a == 'e' && (b == 'ø' || b == 'æ')) {
                usedWeakE = true
            }
            subs++
            i++
            j++
            if (subs > 2) return -1 to false
        }
        if (i != ocr.length || j != cand.length) return -1 to false
        return subs to usedWeakE
    }

    private fun foldUmlautToDanish(word: String): String =
        if ('ö' in word || 'ä' in word) word.replace('ö', 'ø').replace('ä', 'æ') else word

    private fun buildCompetitorSet(word: String, candidate: String): Set<String> {
        val out = HashSet<String>(word.length * 60 + 32)
        out.add(word)
        for (i in word.indices) {
            out.add(word.substring(0, i) + word.substring(i + 1))
        }
        for (i in word.indices) {
            val orig = word[i]
            val left = word.substring(0, i)
            val right = word.substring(i + 1)
            for (ch in DANISH_EDIT1_ALPHABET) {
                if (ch != orig) out.add(left + ch + right)
            }
        }
        for (i in 0..word.length) {
            val left = word.substring(0, i)
            val right = word.substring(i)
            for (ch in DANISH_EDIT1_ALPHABET) {
                out.add(left + ch + right)
            }
        }
        out.remove(candidate)
        return out
    }

    private fun collectAsciiKeys(word: String, out: MutableSet<String>) {
        // Direct ASCII folding (æ->ae/a, ø->o, å->aa/a) + e->o / e->a & ae/aa->a collapsing (matching dk_lexicon_full search_ascii)
        val base = foldDanishToAscii(word, aForAa = false)
        out.add(base)
        out.add(foldDanishToAscii(word, aForAa = true))

        // Collapse up to 2 occurrences of 'ae'->'a' or 'aa'->'a' (e.g. vaere -> vare matching være.search_ascii)
        val collapsedQueue = ArrayDeque<String>()
        collapsedQueue.add(base)
        var emittedCollapsed = 0
        while (collapsedQueue.isNotEmpty() && emittedCollapsed < 16) {
            val cur = collapsedQueue.removeFirst()
            for (i in 0 until cur.length - 1) {
                val pair = cur.substring(i, i + 2)
                if (pair == "ae" || pair == "aa") {
                    val next = cur.substring(0, i) + "a" + cur.substring(i + 2)
                    if (out.add(next)) {
                        collapsedQueue.add(next)
                        emittedCollapsed++
                    }
                }
            }
        }

        // Identify positions where 'e' or 'o' or 'a' may originate from æ/ø/å in degraded OCR
        val eOrOPos = ArrayList<Int>()
        for (i in base.indices) {
            if (base[i] == 'e' || base[i] == 'o' || base[i] == 'a') {
                eOrOPos.add(i)
            }
        }
        val capped = eOrOPos.take(6)
        for (idx1 in capped) {
            addSubstitutedAsciiKeys(base, idx1, out)
            for (idx2 in capped) {
                if (idx2 > idx1) {
                    val ch1 = base[idx1]
                    val rep1List = asciiAltFor(ch1)
                    for (r1 in rep1List) {
                        val mid = base.substring(0, idx1) + r1 + base.substring(idx1 + 1)
                        val delta = r1.length - 1
                        addSubstitutedAsciiKeys(mid, idx2 + delta, out)
                    }
                }
            }
        }
    }

    private fun addSubstitutedAsciiKeys(s: String, idx: Int, out: MutableSet<String>) {
        if (idx !in s.indices) return
        for (alt in asciiAltFor(s[idx])) {
            out.add(s.substring(0, idx) + alt + s.substring(idx + 1))
        }
    }

    private fun asciiAltFor(ch: Char): List<String> = when (ch) {
        'e' -> listOf("o", "ae", "a")
        'a' -> listOf("aa", "ae", "a")
        else -> emptyList()
    }

    private fun foldDanishToAscii(word: String, aForAa: Boolean): String {
        val sb = StringBuilder(word.length + 2)
        for (ch in word) {
            when (ch) {
                'æ' -> sb.append("ae")
                'ø' -> sb.append('o')
                'å' -> sb.append(if (aForAa) "a" else "aa")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun generateOpticalSingleSubCandidates(word: String): Set<String> {
        val out = HashSet<String>()
        for (i in word.indices) {
            val ch = word[i]
            val replacements = when (ch) {
                'w' -> charArrayOf('v')
                'v' -> charArrayOf('w')
                'u' -> if (word.length >= 6) charArrayOf('y') else continue
                'y' -> if (word.length >= 6) charArrayOf('u') else continue
                'g' -> if (word.length >= 6) charArrayOf('c') else continue
                'c' -> if (word.length >= 6) charArrayOf('g') else continue
                'n' -> if (word.length >= 6) charArrayOf('h', 'm') else continue
                'h' -> if (word.length >= 6) charArrayOf('n') else continue
                'm' -> if (word.length >= 6) charArrayOf('n') else continue
                'z' -> if (word.length >= 6) charArrayOf('t') else continue
                't' -> if (word.length >= 6) charArrayOf('z') else continue
                'l' -> if (word.length >= 6) charArrayOf('f', 'i') else continue
                'f' -> if (word.length >= 6) charArrayOf('l') else continue
                'i' -> if (word.length >= 6) charArrayOf('l') else continue
                else -> continue
            }
            for (rep in replacements) {
                out.add(word.substring(0, i) + rep + word.substring(i + 1))
            }
        }
        // Safe 2-char optical ligature substitutions (len >= 6, validated against exact ranks)
        if (word.length >= 6) {
            for (i in 0 until word.length - 1) {
                val rep = when (word.substring(i, i + 2)) {
                    "ru" -> "o"   // Krummune -> Kommune
                    "rn" -> "m"
                    "vv" -> "w"
                    "cl" -> "d"
                    else -> continue
                }
                out.add(word.substring(0, i) + rep + word.substring(i + 2))
            }
        }
        return out
    }

    private fun isValidDanishCompound(word: String, exactRanks: Map<String, Int>): Boolean {
        if (word.length < 8) return false
        for (split in 4..(word.length - 3)) {
            val prefRank = exactRanks[word.substring(0, split)] ?: continue
            if (prefRank > 80_000) continue
            val suff1Rank = exactRanks[word.substring(split)]
            if (suff1Rank != null && suff1Rank <= 80_000) return true
            if (word[split] == 's' && word.length - split - 1 >= 3) {
                val suff2Rank = exactRanks[word.substring(split + 1)]
                if (suff2Rank != null && suff2Rank <= 80_000) return true
            }
        }
        return false
    }

    private fun isUrlOrEmailProtected(line: String, start: Int, end: Int): Boolean {
        val prevChar = if (start > 0) line[start - 1] else null
        val nextChar = if (end < line.length) line[end] else null
        if (prevChar == '@' || prevChar == '/' || prevChar == '_' ||
            nextChar == '@' || nextChar == '/' || nextChar == '_'
        ) {
            return true
        }
        if (prevChar == '.' && start >= 2 && line[start - 2].isLetterOrDigit()) {
            return true
        }
        if (nextChar == '.' && end + 1 < line.length && line[end + 1].isLetterOrDigit()) {
            return true
        }
        return false
    }

    private fun parseSectionHeader(line: String): SectionState? {
        val m = SECTION_HEADER_REGEX.matchEntire(line) ?: return null
        val rest = m.groupValues[2]
        if (!rest.any { it.isLowerCase() }) return null
        val codes = m.groupValues[1].trim().split(HEADER_SPLIT_REGEX).filter { it.isNotEmpty() }
        if (codes.isEmpty() || !codes.all { it in ALL_COUNTRY_CODES }) return null
        return if (codes.any { it in DANISH_CODES }) SectionState.DANISH else SectionState.FOREIGN
    }

    private fun isForeignProtectedLine(line: String, state: SectionState): Boolean {
        if (state == SectionState.FOREIGN) return true
        if (STRONG_GERMAN_REGEX.containsMatchIn(line)) return true
        val alphaWords = LETTER_WORD_REGEX.findAll(line.lowercase()).map { it.value }.toList()
        if (alphaWords.count { it in GERMAN_MARKER_WORDS } >= 2) return true
        val hasDanishChar = line.any { it in "æøåÆØÅ" }
        if (!hasDanishChar && alphaWords.count { it in ENGLISH_WARNING_WORDS } >= 3) return true
        if (state == SectionState.NEUTRAL &&
            UMLAUT_REGEX.containsMatchIn(line) &&
            alphaWords.none { it in DANISH_ANCHORS }
        ) {
            return true
        }
        return false
    }

    private fun applyCaseStyle(original: String, correctedLower: String): String {
        if (original.isEmpty()) return correctedLower
        if (original.all { !it.isLetter() || it.isUpperCase() } && original.any { it.isLetter() }) {
            return correctedLower.uppercase()
        }
        if (original.first().isUpperCase()) {
            return correctedLower.replaceFirstChar { it.uppercaseChar() }
        }
        return correctedLower
    }

    private fun compareCostRank(a: Pair<Int, Int>, b: Pair<Int, Int>): Int {
        if (a.first != b.first) return a.first.compareTo(b.first)
        return a.second.compareTo(b.second)
    }

    companion object {
        private val WORD_REGEX = Regex("""[a-zæøåäöA-ZÆØÅÄÖ]+""")
        private val LETTER_WORD_REGEX = Regex("""\p{L}+""")
        private val SECTION_HEADER_REGEX = Regex("""^\s*((?:[A-Z]{2}[\s/]+)+)(.*)$""")
        private val HEADER_SPLIT_REGEX = Regex("""[\s/]+""")
        private val STRONG_GERMAN_REGEX = Regex("""[üßÜ]""")
        private val UMLAUT_REGEX = Regex("""[äöÄÖ]""")
        private val BEDST_FOR_REGEX = Regex("""\b([Bb][Ee][Dd][Ss][Tt])(\s+)([Ff][OoEeÖö][Rr])\b""")
        private val OPBEVARING_TORT_REGEX = Regex("""(\b[Oo][Pp][Bb][Ee][Vv][Aa][Rr][Ii][Nn][Gg]\s*:\s*)([Tt][OoEeÖö][Rr][Tt])\b""")

        private val DANISH_CODES = setOf("DK", "DA")
        private val FOREIGN_CODES = setOf("FI", "SE", "NO", "DE", "NL", "PL", "CZ", "HR", "GB", "UK")
        private val ALL_COUNTRY_CODES = DANISH_CODES + FOREIGN_CODES
        private val DANISH_ANCHORS = setOf("opbevaring", "opbevares", "bedst")
        private const val DANISH_EDIT1_ALPHABET = "abcdefghijklmnopqrstuvwxyzæøå"

        private val LOANWORD_WHITELIST = setOf(
            "menu", "burger", "cheese", "bacon", "nuggets", "mix",
            "hotdog", "sandwich", "services", "corona", "virus",
            "video", "mail", "email"
        )

        private val GERMAN_MARKER_WORDS = setOf(
            "zutaten", "wasser", "roggenkörner", "roggenmehl", "saurteig", "sauerteig",
            "mindestens", "haltbar", "aufbewahrung", "trocken", "davon",
            "gesättigte", "kohlenhydrate", "ballaststoffe", "eiweiß", "nährwerte"
        )

        private val ENGLISH_WARNING_WORDS = setOf(
            "careful", "stags", "rutting", "aggressive", "distance",
            "keep", "the", "and", "are", "you", "during", "animals"
        )

        private val ENGLISH_WINDOW_WORDS = setOf(
            "be", "the", "and", "are", "is", "can", "you", "your", "this", "that",
            "with", "from", "keep", "careful", "stags", "rutting", "aggressive",
            "distance", "alert", "warning", "please", "not", "will", "animals"
        )
    }
}
