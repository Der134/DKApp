package com.dkapp.dictionary

/**
 * 严格对齐 Colab v2 (polish_lexicon_db.py / colab_a100_run_all.py) 查询标准化与 CJK 分词规则。
 */
object LexiconQueryNormalizer {

    private val CJK_RUN_REGEX = Regex("[\\u4e00-\\u9fff]+")
    private val LATIN_WORD_CHAR_REGEX = Regex("[\\p{L}\\p{N}æøåÆØÅ'-]")

    /**
     * 对齐 fold_ascii_btree：用于 B-Tree search_ascii 与 inflections.form_ascii 精确/区间检索。
     */
    fun foldAsciiBtree(raw: String): String {
        return raw.trim()
            .lowercase()
            .replace("æ", "a")
            .replace("ø", "o")
            .replace("å", "a")
            .replace("é", "e")
            .replace("ä", "a")
            .replace("ö", "o")
            .replace("ü", "u")
    }

    /**
     * 对齐 fold_ascii_fts：用于单元测试建库验证与 FTS5 双变体键生成。
     */
    fun foldAsciiFts(raw: String): String {
        val low = raw.trim().lowercase()
        val b1 = foldAsciiBtree(low)
        val b2 = low
            .replace("æ", "ae")
            .replace("ø", "oe")
            .replace("å", "aa")
            .replace("é", "e")
        return if (b1 == b2) b1 else "$b1 $b2"
    }

    /**
     * 对齐 polish_lexicon_db.py::cjk_index_tokens（入库 1-gram + 2-gram）。
     */
    fun cjkIndexTokens(text: String): String {
        if (text.isBlank()) return ""
        val out = LinkedHashSet<String>()
        CJK_RUN_REGEX.findAll(text).forEach { m ->
            val run = m.value
            for (ch in run) {
                out += ch.toString()
            }
            for (i in 0 until run.length - 1) {
                out += run.substring(i, i + 2)
            }
        }
        return out.joinToString(" ")
    }

    /**
     * 对齐 cjk_query_tokens：
     * - 单字汉字段 -> 1-gram（如 "桥" -> ["桥"]）
     * - >=2 字汉字段 -> 仅输出连续 2-gram（如 "三明治" -> ["三明", "明治"]，绝不输出整串！）
     */
    fun cjkQueryTokens(query: String): List<String> {
        val out = LinkedHashSet<String>()
        CJK_RUN_REGEX.findAll(query).forEach { m ->
            val run = m.value
            if (run.length == 1) {
                out += run
            } else {
                for (i in 0 until run.length - 1) {
                    out += run.substring(i, i + 2)
                }
            }
        }
        return out.toList()
    }

    fun containsCjk(text: String): Boolean = CJK_RUN_REGEX.containsMatchIn(text)

    fun hasDigraphTransliteration(raw: String): Boolean {
        val low = raw.trim().lowercase()
        return low.contains("ae") || low.contains("oe") || low.contains("aa")
    }

    /**
     * 构造 SQLite FTS4/FTS5 兼容列过滤表达式：`zh_tokens:三明 zh_tokens:明治`（配合 `WHERE entries_fts MATCH ?`）。
     * 注：Android 系统自带 SQLite 默认编入 FTS4 (`unicode61`) 而非 FTS5，显式列前缀语法同时兼容 FTS4 与 FTS5。
     */
    fun buildCjkFtsMatchExpr(query: String): String? {
        val tokens = cjkQueryTokens(query)
        if (tokens.isEmpty()) return null
        return tokens.joinToString(" ") { t -> "zh_tokens:$t" }
    }

    fun buildAsciiPrefixFtsMatchExpr(raw: String): String? {
        val clean = raw.trim().lowercase().replace(Regex("[^a-z0-9]"), "")
        if (clean.length < 2) return null
        return "search_ascii:${clean}*"
    }

    fun buildEnSummaryFtsMatchExpr(raw: String): String? {
        val words = raw.trim()
            .lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 }
            .distinct()
            .take(4)
        if (words.isEmpty()) return null
        return words.joinToString(" ") { w -> "en_summary:${w}*" }
    }

    /**
     * 从文本点击字符偏移抽取点击词元及其所在整行 Token 列表与索引（同时兼容拉丁文与中文连续串）。
     */
    fun extractTapSelection(fullText: String, charOffset: Int): Triple<String, List<String>, Int>? {
        if (fullText.isBlank()) return null
        val safeOffset = charOffset.coerceIn(0, (fullText.length - 1).coerceAtLeast(0))
        val ch = fullText[safeOffset]

        // 1. 中文点击：围绕点击位置截取连续汉字子串，默认取 2 字词（可由 UI 胶囊微调为 1..4 字）
        if (ch in '\u4e00'..'\u9fff') {
            var start = safeOffset
            var end = safeOffset + 1
            while (start > 0 && fullText[start - 1] in '\u4e00'..'\u9fff') start--
            while (end < fullText.length && fullText[end] in '\u4e00'..'\u9fff') end++
            val cjkRun = fullText.substring(start, end)
            val rel = safeOffset - start
            val spanStart = (rel).coerceIn(0, (cjkRun.length - 1).coerceAtLeast(0))
            val winStart = if (spanStart + 1 < cjkRun.length) spanStart else (spanStart - 1).coerceAtLeast(0)
            val winEnd = (winStart + 2).coerceAtMost(cjkRun.length)
            val tapped = cjkRun.substring(winStart, winEnd)
            val candidates = linkedSetOf<String>()
            candidates += tapped
            if (cjkRun.length >= 3) {
                val s3 = (rel - 1).coerceIn(0, cjkRun.length - 3)
                candidates += cjkRun.substring(s3, s3 + 3)
            }
            if (cjkRun.length >= 4) {
                val s4 = (rel - 1).coerceIn(0, cjkRun.length - 4)
                candidates += cjkRun.substring(s4, s4 + 4)
            }
            candidates += cjkRun.substring(rel, rel + 1)
            return Triple(tapped, candidates.toList(), 0)
        }

        // 2. 拉丁文点击：定位单词边界与整行 Token 索引
        var probe = safeOffset
        if (!isWordChar(fullText[probe])) {
            val leftOk = probe > 0 && isWordChar(fullText[probe - 1])
            val rightOk = probe + 1 < fullText.length && isWordChar(fullText[probe + 1])
            probe = when {
                rightOk -> probe + 1
                leftOk -> probe - 1
                else -> return null
            }
        }
        var wStart = probe
        var wEnd = probe + 1
        while (wStart > 0 && isWordChar(fullText[wStart - 1])) wStart--
        while (wEnd < fullText.length && isWordChar(fullText[wEnd])) wEnd++
        val rawTapped = fullText.substring(wStart, wEnd).trim('\'', '-')
        if (rawTapped.isEmpty()) return null

        // 提取同行 tokens 并精确定位 tokenIndex
        val lineStart = fullText.lastIndexOf('\n', startIndex = wStart).let { if (it < 0) 0 else it + 1 }
        val lineEnd = fullText.indexOf('\n', startIndex = wStart).let { if (it < 0) fullText.length else it }
        val lineSlice = fullText.substring(lineStart, lineEnd)
        val tokens = mutableListOf<String>()
        var hitIndex = -1
        val matchSeq = Regex("[\\p{L}\\p{N}æøåÆØÅ][\\p{L}\\p{N}æøåÆØÅ'-]*").findAll(lineSlice)
        for (m in matchSeq) {
            val clean = m.value.trim('\'', '-')
            if (clean.isEmpty()) continue
            val globalStart = lineStart + m.range.first
            val globalEnd = lineStart + m.range.last + 1
            if (wStart >= globalStart - 1 && wEnd <= globalEnd + 1 && hitIndex < 0) {
                hitIndex = tokens.size
            }
            tokens += clean
        }
        if (hitIndex < 0) {
            tokens.add(rawTapped)
            hitIndex = tokens.lastIndex
        }
        return Triple(rawTapped, tokens, hitIndex)
    }

    private fun isWordChar(c: Char): Boolean =
        c.isLetterOrDigit() || c in "æøåÆØÅ'-"
}
