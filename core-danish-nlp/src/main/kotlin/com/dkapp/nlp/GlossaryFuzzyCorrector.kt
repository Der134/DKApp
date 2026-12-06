package com.dkapp.nlp

import kotlin.math.min

data class GlossaryEntry(
    val danishTerm: String,
    val preferredChinese: String? = null,
    val aliases: List<String> = emptyList()
)

data class CorrectionResult(
    val correctedText: String,
    val appliedTerms: List<GlossaryEntry>
)

/**
 * 丹麦语专有名词后置保守模糊纠偏器：
 * 因 FastConformer-TDT 不支持 WFST 声学热词，在 ASR 输出后基于别名表与丹麦近音加权编辑距离进行保守修正。
 */
object GlossaryFuzzyCorrector {

    private val wordRegex = Regex("""[\p{L}\p{N}-]+""")

    fun correct(text: String, glossary: List<GlossaryEntry>): CorrectionResult {
        if (text.isBlank() || glossary.isEmpty()) {
            return CorrectionResult(text, emptyList())
        }

        // 先保留已精确命中的词条记录，再对单项别名/近音误拼做保守替换
        val applied = linkedSetOf<GlossaryEntry>()
        var working = text

        // 1. 优先精确命中 alias（不区分大小写）
        for (entry in glossary) {
            if (Regex("""\b${Regex.escape(entry.danishTerm)}\b""", RegexOption.IGNORE_CASE).containsMatchIn(working)) {
                applied += entry
            }
            for (alias in entry.aliases) {
                if (alias.isBlank()) continue
                val aliasRegex = Regex("""\b${Regex.escape(alias)}\b""", RegexOption.IGNORE_CASE)
                if (aliasRegex.containsMatchIn(working)) {
                    working = aliasRegex.replace(working, entry.danishTerm)
                    applied += entry
                }
            }
        }

        // 2. 对单词长度 >= 4 的术语执行保守近音模糊纠偏
        val singleWordEntries = glossary.filter { !it.danishTerm.contains(' ') && it.danishTerm.length >= 4 }
        if (singleWordEntries.isNotEmpty()) {
            val sb = StringBuilder()
            var lastIdx = 0
            for (match in wordRegex.findAll(working)) {
                sb.append(working, lastIdx, match.range.first)
                val token = match.value
                val replacement = findConservativeMatch(token, singleWordEntries)
                if (replacement != null) {
                    sb.append(replacement.danishTerm)
                    applied += replacement
                } else {
                    sb.append(token)
                }
                lastIdx = match.range.last + 1
            }
            sb.append(working, lastIdx, working.length)
            working = sb.toString()
        }

        return CorrectionResult(working, applied.toList())
    }

    private fun findConservativeMatch(token: String, entries: List<GlossaryEntry>): GlossaryEntry? {
        if (token.length < 4) return null
        val normToken = normalizeDanishPhonetic(token)
        var bestEntry: GlossaryEntry? = null
        var bestScore = Double.MAX_VALUE

        for (entry in entries) {
            if (token.equals(entry.danishTerm, ignoreCase = true)) {
                return entry
            }
            val normTerm = normalizeDanishPhonetic(entry.danishTerm)
            val dist = weightedLevenshtein(normToken, normTerm)
            val maxAllowed = when {
                normTerm.length <= 5 -> 0.8
                normTerm.length <= 8 -> 1.4
                else -> 2.0
            }
            if (dist <= maxAllowed && dist < bestScore) {
                bestScore = dist
                bestEntry = entry
            }
        }
        return bestEntry
    }

    private fun normalizeDanishPhonetic(s: String): String {
        return s.lowercase()
            .replace("aa", "å")
            .replace("ae", "æ")
            .replace("oe", "ø")
            .replace("ph", "f")
            .replace("dt", "t")
    }

    private fun weightedLevenshtein(a: String, b: String): Double {
        val m = a.length
        val n = b.length
        val dp = Array(m + 1) { DoubleArray(n + 1) }
        for (i in 0..m) dp[i][0] = i.toDouble()
        for (j in 0..n) dp[0][j] = j.toDouble()

        for (i in 1..m) {
            for (j in 1..n) {
                val c1 = a[i - 1]
                val c2 = b[j - 1]
                val subCost = when {
                    c1 == c2 -> 0.0
                    isConfusablePair(c1, c2) -> 0.35
                    else -> 1.0
                }
                val delCost = if (i == m && c1 in charArrayOf('d', 't', 'e')) 0.5 else 1.0
                val insCost = if (j == n && c2 in charArrayOf('d', 't', 'e')) 0.5 else 1.0

                dp[i][j] = min(
                    min(dp[i - 1][j] + delCost, dp[i][j - 1] + insCost),
                    dp[i - 1][j - 1] + subCost
                )
            }
        }
        return dp[m][n]
    }

    private fun isConfusablePair(c1: Char, c2: Char): Boolean {
        val pairs = listOf(
            'd' to 't', 'g' to 'k', 'b' to 'p', 'v' to 'f',
            'æ' to 'e', 'ø' to 'o', 'å' to 'o', 'y' to 'i',
            'c' to 'k', 'c' to 's', 'j' to 'y'
        )
        return pairs.any { (x, y) -> (c1 == x && c2 == y) || (c1 == y && c2 == x) }
    }
}
