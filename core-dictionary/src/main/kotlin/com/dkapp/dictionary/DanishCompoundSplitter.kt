package com.dkapp.dictionary

/**
 * 丹麦语复合词双向最长词元切分器：
 * - 自动探测直接拼接 (`togbillet = tog + billet`) 与 `-s-` / `-e-` 连接音 (`lufthavnsbus = lufthavn + s + bus`)；
 * - 联合 [DanishAffixAnalyzer] 输出可点击词根拆解卡片，全纯 Kotlin 在 2ms 内完成。
 */
object DanishCompoundSplitter {

    private data class SplitScore(
        val segments: List<CompoundSegment>,
        val connectorCount: Int,
        val minSegLen: Int,
        val rankSum: Int
    )

    fun analyze(
        rawWord: String,
        lookupDanishLemma: (String) -> LexiconEntry?
    ): CompoundAnalysis? {
        val word = rawWord.trim()
        val low = word.lowercase()
        val affixes = DanishAffixAnalyzer.analyze(low)

        // 若单字词太短或含空格，仅当存在显著词缀时返回词缀提示
        if (low.length < 5 || low.contains(' ') || !low.all { it.isLetter() || it in "æøå" }) {
            return if (affixes.isNotEmpty()) CompoundAnalysis(word, emptyList(), affixes) else null
        }

        val twoPart = findBestTwoPartSplit(low, lookupDanishLemma)
        if (twoPart != null) {
            // 若右半部或左半部本身仍较长（如 >= 7），尝试 3 词切分（如 "jernbane" + "s" + "station"）
            val refined = tryThreePartRefinement(twoPart, lookupDanishLemma) ?: twoPart.segments
            return CompoundAnalysis(word, refined, affixes)
        }

        val threePart = findThreePartSplit(low, lookupDanishLemma)
        if (threePart != null) {
            return CompoundAnalysis(word, threePart.segments, affixes)
        }

        return if (affixes.isNotEmpty()) {
            CompoundAnalysis(word, emptyList(), affixes)
        } else {
            null
        }
    }

    private fun findBestTwoPartSplit(
        low: String,
        lookupDanishLemma: (String) -> LexiconEntry?
    ): SplitScore? {
        val n = low.length
        if (n < 6) return null
        val lemmaCache = HashMap<String, LexiconEntry?>()
        fun lookup(part: String): LexiconEntry? = lemmaCache.getOrPut(part) { lookupDanishLemma(part) }

        var best: SplitScore? = null

        for (splitIdx in 3..(n - 3)) {
            val left = low.substring(0, splitIdx)
            val leftEntry = lookup(left) ?: continue

            // 1. 直接拼接：left + right
            val directRight = low.substring(splitIdx)
            if (directRight.length >= 3) {
                lookup(directRight)?.let { rightEntry ->
                    val candidate = SplitScore(
                        segments = listOf(
                            CompoundSegment(left, false, leftEntry),
                            CompoundSegment(directRight, false, rightEntry)
                        ),
                        connectorCount = 0,
                        minSegLen = minOf(left.length, directRight.length),
                        rankSum = leftEntry.freqRank + rightEntry.freqRank
                    )
                    best = pickBetter(best, candidate)
                }
            }

            // 2. 连接音拼接：left + ('s' | 'e') + right
            val conn = low[splitIdx]
            if ((conn == 's' || conn == 'e') && splitIdx + 1 <= n - 3) {
                val connRight = low.substring(splitIdx + 1)
                lookup(connRight)?.let { rightEntry ->
                    val candidate = SplitScore(
                        segments = listOf(
                            CompoundSegment(left, false, leftEntry),
                            CompoundSegment(conn.toString(), true, null),
                            CompoundSegment(connRight, false, rightEntry)
                        ),
                        connectorCount = 1,
                        minSegLen = minOf(left.length, connRight.length),
                        rankSum = leftEntry.freqRank + rightEntry.freqRank
                    )
                    best = pickBetter(best, candidate)
                }
            }
        }
        return best
    }

    private fun tryThreePartRefinement(
        twoPart: SplitScore,
        lookupDanishLemma: (String) -> LexiconEntry?
    ): List<CompoundSegment>? {
        val segs = twoPart.segments
        val first = segs.firstOrNull() ?: return null
        val last = segs.lastOrNull() ?: return null
        if (last.text.length >= 9 && (last.entry == null || last.entry.freqRank > 3000)) {
            val subRight = findBestTwoPartSplit(last.text, lookupDanishLemma)
            if (subRight != null) {
                return segs.dropLast(1) + subRight.segments
            }
        }
        if (first.text.length >= 9 && (first.entry == null || first.entry.freqRank > 3000)) {
            val subLeft = findBestTwoPartSplit(first.text, lookupDanishLemma)
            if (subLeft != null) {
                return subLeft.segments + segs.drop(1)
            }
        }
        return null
    }

    private fun findThreePartSplit(
        low: String,
        lookupDanishLemma: (String) -> LexiconEntry?
    ): SplitScore? {
        val n = low.length
        if (n < 9) return null
        val lemmaCache = HashMap<String, LexiconEntry?>()
        fun lookup(part: String): LexiconEntry? = lemmaCache.getOrPut(part) { lookupDanishLemma(part) }

        var best: SplitScore? = null
        for (i in 3..(n - 6)) {
            val w1 = low.substring(0, i)
            val e1 = lookup(w1) ?: continue
            val rest = low.substring(i)
            val sub = findBestTwoPartSplit(rest, lookupDanishLemma)
            if (sub != null) {
                val candidate = SplitScore(
                    segments = listOf(CompoundSegment(w1, false, e1)) + sub.segments,
                    connectorCount = sub.connectorCount,
                    minSegLen = minOf(w1.length, sub.minSegLen),
                    rankSum = e1.freqRank + sub.rankSum
                )
                best = pickBetter(best, candidate)
            }
        }
        return best
    }

    private fun pickBetter(current: SplitScore?, candidate: SplitScore): SplitScore {
        if (current == null) return candidate
        // 优先无连接音、词根更长更均衡、高频词靠前
        if (candidate.connectorCount != current.connectorCount) {
            return if (candidate.connectorCount < current.connectorCount) candidate else current
        }
        if (candidate.minSegLen != current.minSegLen) {
            return if (candidate.minSegLen > current.minSegLen) candidate else current
        }
        return if (candidate.rankSum < current.rankSum) candidate else current
    }
}
