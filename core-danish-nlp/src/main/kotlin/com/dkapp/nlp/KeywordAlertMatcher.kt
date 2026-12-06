package com.dkapp.nlp

import kotlin.math.abs
import kotlin.math.min

/**
 * 会议点名与重点业务词匹配器：
 * - 对实时预览 / 定稿丹麦语 / 定稿中文执行大小写无关匹配；
 * - 对长度 >= 5 的拉丁词额外支持 1 个编辑距离内的轻度近音模糊命中（如 Berggren 命中 Bjerggren）。
 */
object KeywordAlertMatcher {

    private val wordRegex = Regex("""[\p{L}\p{N}-]+""")
    private val latinRegex = Regex("""^[a-zæøåäöüéA-ZÆØÅÄÖÜÉ-]+$""")

    fun parseKeywords(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val seen = linkedSetOf<String>()
        val result = mutableListOf<String>()
        raw.split(Regex("[,，;；\\n\\r]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { kw ->
                val key = kw.lowercase()
                if (seen.add(key)) {
                    result += kw
                }
            }
        return result
    }

    fun findFirstMatch(
        danishText: String,
        chineseText: String,
        keywords: List<String>
    ): String? {
        if (keywords.isEmpty()) return null
        val daLower = danishText.lowercase()
        val zhLower = chineseText.lowercase()

        // 1. 精确大小写无关包含匹配（优先响应中文与准确丹麦语/英文词）
        for (kw in keywords) {
            val kwLower = kw.lowercase()
            if (kwLower.isEmpty()) continue
            if (daLower.contains(kwLower) || zhLower.contains(kwLower)) {
                return kw
            }
        }

        // 2. 拉丁单词 Levenshtein <= 1 轻度模糊兜底（如 ASR 拼成 Bjerggren 仍可命中 Berggren）
        val words = wordRegex.findAll(danishText)
            .map { it.value.lowercase() }
            .filter { it.length >= 4 }
            .toList()
        if (words.isEmpty()) return null

        for (kw in keywords) {
            if (kw.length < 5 || !latinRegex.matches(kw)) continue
            val kwLower = kw.lowercase()
            for (w in words) {
                if (abs(w.length - kwLower.length) <= 1 && levenshtein(w, kwLower) <= 1) {
                    return kw
                }
            }
        }
        return null
    }

    private fun levenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        if (m == 0) return n
        if (n == 0) return m
        val prev = IntArray(n + 1) { it }
        val curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(
                    min(curr[j - 1] + 1, prev[j] + 1),
                    prev[j - 1] + cost
                )
            }
            System.arraycopy(curr, 0, prev, 0, n + 1)
        }
        return prev[n]
    }
}
