package com.dkapp.nlp

import java.time.LocalDate
import java.time.temporal.WeekFields

/**
 * 确定性丹麦语 ISO 日历周（uge）识别与送模替换工具。
 *
 * 仅处理独立的 `uge <1..53 或单个拼写数词>`，复用 [DanishNumberParser.parseSingleDanishWord]，
 * 不猜当前年份，不修改调用方原文或其他未命中/无效片段。
 */
object DanishCalendarWeek {

    data class Match(
        val range: IntRange,
        val number: Int,
        val valid: Boolean
    )

    private const val HWS = "[ \\t\\u00A0]"
    private const val YEAR_DIGITS = """(?:19|2\d)\d{2}"""

    private const val NON_YEAR_SUFFIX =
        """(?![.,]\d)(?!${HWS}*(?:kr\.?|kroner?|dkk|øre|eur|euro|usd|%|procent|stk\.?|kg|km|liter|deltagere|personer|kasser|sider|stole|billetter|minutter|timer|dage|uger|måneder|år|meter|kvadratmeter)(?![\p{L}\p{M}\p{N}_]))"""

    private val ugeRegex = Regex(
        """(?iu)(?<![\p{L}\p{M}\p{N}_\-\u2010\u2011])uge${HWS}+(\d{1,2}|[a-zæøåé]+)(?![\p{L}\p{M}\p{N}_])(?![.,]\d)(?![\-\u2010\u2011])(?!/(?!${YEAR_DIGITS}(?![\p{L}\p{M}\p{N}_]))\d)"""
    )

    private val prevWordRegex = Regex("""(?<![\p{L}\p{M}\p{N}_])([\p{L}\p{M}]+)${HWS}+$""")
    private val nextWordRegex = Regex("""^${HWS}+([\p{L}\p{M}]+)(?![\p{L}\p{M}\p{N}_])""")

    private val rightYearRegex = Regex(
        """(?iu)^(?:${HWS}+i${HWS}+(?:år(?:et)?${HWS}+)?|${HWS}+år(?:et)?${HWS}+|${HWS}*\((?=${YEAR_DIGITS}\)))(${YEAR_DIGITS})(?![\p{L}\p{M}\p{N}_])${NON_YEAR_SUFFIX}""" +
            """|^/(${YEAR_DIGITS})(?![\p{L}\p{M}\p{N}_])${NON_YEAR_SUFFIX}""" +
            """|^(?:,${HWS}+|${HWS}+)(${YEAR_DIGITS})(?![\p{L}\p{M}\p{N}_])${NON_YEAR_SUFFIX}(?!${HWS}+uge(?![\p{L}\p{M}\p{N}_]))"""
    )

    private val leftDirectYearRegex = Regex(
        """(?<![\p{L}\p{M}\p{N}_.,])($YEAR_DIGITS)(?![.,]\d)(?:[,:]${HWS}+|${HWS}+)$"""
    )

    private val leftPrepYearRegex = Regex(
        """(?iu)(?<![\p{L}\p{M}\p{N}_])(?:i|år|året)${HWS}+($YEAR_DIGITS)(?![.,]\d)(?:[,:]${HWS}+|${HWS}+)i${HWS}+$"""
    )

    private val leftNonYearPrefixRegex = Regex(
        """(?iu)(?<![\p{L}\p{M}\p{N}_])(?:kr\.?|dkk|nok|sek|eur|euro|usd|nr\.?|nummer|ordre|ordrenummer|faktura|fakturanummer|lokale|rum|pris|beløb|id|ref\.?|kode)(?:[:=]${HWS}*|${HWS}+)$|[€$£¥]${HWS}*$"""
    )

    private val oneWords = setOf("en", "én", "et", "ét")
    private val oneDeterminers = setOf("næste", "sidste", "forrige", "denne", "hver", "en", "et")
    private val fractionFollowers = setOf("halv", "halvt", "halve", "kvart")

    fun find(text: String): List<Match> {
        if (text.isEmpty()) return emptyList()
        val matches = mutableListOf<Match>()
        var claimedYearEnd = -1

        for (m in ugeRegex.findAll(text)) {
            val rawToken = m.groupValues[1]
            val number = parseWeekToken(text, m.range.first, m.range.last + 1, rawToken) ?: continue
            val boundYear = resolveBoundYear(text, m.range.first, m.range.last + 1, claimedYearEnd) { yearEnd ->
                claimedYearEnd = yearEnd
            }
            val valid = when {
                number in 1..52 -> true
                number == 53 -> boundYear == null || hasIsoWeek53(boundYear)
                else -> false
            }
            matches += Match(range = m.range, number = number, valid = valid)
        }
        return matches
    }

    fun replace(text: String, render: (Int) -> String): String {
        val matches = find(text)
        if (matches.none { it.valid }) return text
        val out = StringBuilder(text.length)
        var cursor = 0
        for (match in matches) {
            if (!match.valid) continue
            out.append(text, cursor, match.range.first)
            out.append(render(match.number))
            cursor = match.range.last + 1
        }
        out.append(text, cursor, text.length)
        return out.toString()
    }

    private fun parseWeekToken(text: String, start: Int, end: Int, rawToken: String): Int? {
        if (rawToken.all { it in '0'..'9' }) {
            return rawToken.toIntOrNull()
        }
        val lower = rawToken.lowercase()
        if (lower in oneWords) {
            val prevWord = prevWordRegex.find(text.substring(0, start))?.groupValues?.get(1)?.lowercase()
            if (prevWord in oneDeterminers) return null
            val nextWord = nextWordRegex.find(text.substring(end))?.groupValues?.get(1)?.lowercase()
            if (nextWord in fractionFollowers) return null
        }
        val parsed = DanishNumberParser.parseSingleDanishWord(rawToken) ?: return null
        if (parsed % 1.0 != 0.0 || parsed !in 0.0..99.0) return null
        return parsed.toInt()
    }

    private fun resolveBoundYear(
        text: String,
        start: Int,
        end: Int,
        claimedYearEnd: Int,
        onRightYearClaimed: (Int) -> Unit
    ): Int? {
        val after = text.substring(end)
        rightYearRegex.find(after)?.let { rm ->
            val yearText = rm.groupValues[1].ifEmpty { rm.groupValues[2] }.ifEmpty { rm.groupValues[3] }
            onRightYearClaimed(end + rm.range.last + 1)
            return yearText.toIntOrNull()
        }

        val before = text.substring(0, start)
        val lm = leftDirectYearRegex.find(before) ?: leftPrepYearRegex.find(before) ?: return null
        val yearGroup = lm.groups[1] ?: return null
        if (yearGroup.range.first < claimedYearEnd) return null
        if (leftNonYearPrefixRegex.containsMatchIn(before.substring(0, yearGroup.range.first))) return null
        return yearGroup.value.toIntOrNull()
    }

    private fun hasIsoWeek53(year: Int): Boolean =
        LocalDate.of(year, 12, 28).get(WeekFields.ISO.weekOfWeekBasedYear()) == 53
}
