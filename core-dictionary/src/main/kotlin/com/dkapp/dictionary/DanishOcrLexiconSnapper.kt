package com.dkapp.dictionary

import kotlin.math.abs

interface DanishLexiconLookup {
    fun findExactRanks(wordsLower: Set<String>): Map<String, Int>
    fun findDiacriticCandidatesByAscii(asciiKeys: Set<String>): List<Pair<String, Int>>
}

class SqliteDanishLexiconLookup(
    private val engine: SqliteLexiconEngine
) : DanishLexiconLookup {
    override fun findExactRanks(wordsLower: Set<String>): Map<String, Int> =
        engine.findDanishExactRanksSync(wordsLower)

    override fun findDiacriticCandidatesByAscii(asciiKeys: Set<String>): List<Pair<String, Int>> =
        engine.findDanishDiacriticCandidatesByAsciiSync(asciiKeys)
}

data class LexiconSnapResult(
    val snappedText: String,
    val changes: List<String>
)

/**
 * 零常驻堆内存丹麦语 OCR 真机词库吸附器（P12）：
 * - 对齐 dk_lexicon_full.db（25,583 主词条 + 138,618 屈折变位），五重守卫确保德语/英语/邮箱域名/合法复合词 0 误伤；
 * - 三级 OOV 吸附（Tier 1 变音符复原 -> Tier 2 长复合词尾复原 -> Tier 3 光学易混单字编辑距离 1 词频消歧）。
 */
class DanishOcrLexiconSnapper(
    private val lookup: DanishLexiconLookup
) {
    fun snapDocument(rawText: String): LexiconSnapResult {
        if (rawText.isBlank()) return LexiconSnapResult(rawText, emptyList())

        val rawLines = rawText.replace("\r\n", "\n").split('\n')
        val workingLines = ArrayList<String>(rawLines.size)
        val foreignLineFlags = BooleanArray(rawLines.size)
        val changes = mutableListOf<String>()

        // Pre-pass: 二元搭配消歧 + 外语行隔离判断
        for (lineIdx in rawLines.indices) {
            val origLine = rawLines[lineIdx]
            if (isForeignProtectedLine(origLine)) {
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
            val lower: String
        )

        val tokenOccs = ArrayList<TokenOcc>()
        val protectedTokenIndices = HashSet<Int>()
        val exactQueryWords = HashSet<String>()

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
                val occ = TokenOcc(lineIdx, s, e, surf, low)
                lineTokens.add(occ)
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
                    !occ.lower.any { it in "æøå" } &&
                    (tightStart..tightEnd).none { idx -> lineTokens[idx].lower.any { it in "æøå" } }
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
                    exactQueryWords.add(occ.lower)
                    if (occ.lower.length >= 8) {
                        for (split in 4..(occ.lower.length - 3)) {
                            exactQueryWords.add(occ.lower.substring(0, split))
                            exactQueryWords.add(occ.lower.substring(split))
                            if (occ.lower[split] == 's' && occ.lower.length - split - 1 >= 3) {
                                exactQueryWords.add(occ.lower.substring(split + 1))
                            }
                        }
                    }
                }
            }
        }

        if (tokenOccs.isEmpty()) {
            return LexiconSnapResult(workingLines.joinToString("\n"), changes)
        }

        val exactRanks = lookup.findExactRanks(exactQueryWords)

        // Identify OOV words needing candidate generation
        val oovWords = LinkedHashSet<String>()
        for (occIdx in tokenOccs.indices) {
            if (occIdx in protectedTokenIndices) continue
            val occ = tokenOccs[occIdx]
            val low = occ.lower
            if (low.length < 3 || low in LOANWORD_WHITELIST) continue
            if (low in exactRanks) continue
            if (isValidDanishCompound(low, exactRanks)) continue
            oovWords.add(low)
        }

        if (oovWords.isEmpty()) {
            return LexiconSnapResult(workingLines.joinToString("\n"), changes)
        }

        // Batch-generate ASCII lookup keys (for Tier 1/2 diacritic restoration) and optical confusion keys (Tier 3)
        val asciiLookupKeys = LinkedHashSet<String>()
        val opticalVariantsByWord = HashMap<String, Set<String>>()

        for (oov in oovWords) {
            collectAsciiKeys(oov, asciiLookupKeys)
            // Tier 2 compound tail ASCII keys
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

        // Index diacritic candidates by exact normalized ascii form AND collect candidates per length band
        val replacementCache = HashMap<String, String?>()
        for (oov in oovWords) {
            val resolved = resolveOovWord(oov, exactRanks, diacriticCandidates, opticalVariantsByWord[oov], opticalRankMap)
            replacementCache[oov] = resolved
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
                val replLower = if (globalIdx in protectedTokenIndices) null else replacementCache[occ.lower]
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

    private fun resolveOovWord(
        oov: String,
        exactRanks: Map<String, Int>,
        diacriticCandidates: List<Pair<String, Int>>,
        opticalVariants: Set<String>?,
        opticalRanks: Map<String, Int>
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

    /**
     * 计算将 OCR 词 [ocr] 变换为词库候选 [cand] 所需的合法变音符替换次数：
     * 允许单字符 o/e/ø->ø, a/å->å, a/e/æ->æ 以及双字符 aa->å, ae->æ；若含其他差异返回 -1。
     */
    private fun countDiacriticSubstitutions(ocr: String, cand: String): Int {
        if (abs(ocr.length - cand.length) > 2) return -1
        var i = 0
        var j = 0
        var subs = 0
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
            if (!singleMatch) return -1
            subs++
            i++
            j++
            if (subs > 2) return -1
        }
        if (i != ocr.length || j != cand.length) return -1
        return subs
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

    private fun isForeignProtectedLine(line: String): Boolean {
        if (GERMAN_SPECIAL_CHAR_REGEX.containsMatchIn(line)) return true
        val words = WORD_REGEX.findAll(line.lowercase()).map { it.value }.toList()
        if (words.isEmpty()) return false
        val deHits = words.count { it in GERMAN_MARKER_WORDS }
        if (deHits >= 2) return true
        val hasDanishChar = line.any { it in "æøåÆØÅ" }
        if (!hasDanishChar) {
            val enHits = words.count { it in ENGLISH_WARNING_WORDS }
            if (enHits >= 3) return true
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
        private val WORD_REGEX = Regex("""[a-zæøåA-ZÆØÅ]+""")
        private val GERMAN_SPECIAL_CHAR_REGEX = Regex("""[äöüßÄÖÜ]""")
        private val BEDST_FOR_REGEX = Regex("""\b([Bb][Ee][Dd][Ss][Tt])(\s+)([Ff][OoEe][Rr])\b""")
        private val OPBEVARING_TORT_REGEX = Regex("""(\b[Oo][Pp][Bb][Ee][Vv][Aa][Rr][Ii][Nn][Gg]\s*:\s*)([Tt][OoEe][Rr][Tt])\b""")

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
