package com.dkapp.mt

import com.dkapp.nlp.DanishCalendarWeek
import com.dkapp.nlp.DanishEntity
import com.dkapp.nlp.DanishEntityEngine
import com.dkapp.nlp.EntityType

sealed class TranslationReviewRequired(val reason: String, message: String) : IllegalStateException(message)

class ClockReviewRequired : TranslationReviewRequired("INCOMPLETE_CLOCK", MESSAGE) {
    companion object {
        const val MESSAGE = "钟点不完整，请核对丹麦语原文"
    }
}

class WeekReviewRequired(reason: String) : TranslationReviewRequired(reason, MESSAGE) {
    companion object {
        const val MESSAGE = "周次需人工核对，请对照丹麦语原文"
    }
}

/** Only a single unambiguous calendar week can be checked without event alignment. */
internal class CalendarWeekTranslation private constructor(
    private val source: String,
    private val english: Boolean,
    private val week: DanishCalendarWeek.Match
) {
    val prepared = source.replaceRange(week.range, if (english) "week " + week.number else "第" + week.number + "周")

    // Only recast an ordinal or an unambiguous "i uge N" time adjunct. Never replace a date.
    fun canonicalOutput(output: String, normalizedInput: String? = null): String {
        if (english || chineseWeek.containsMatchIn(output)) return output
        val n = week.number
        val token = weekWord.findAll(output).singleOrNull() ?: return output
        val ordinal = "第" + chineseNumber(n) + "个星期"
        if (output.contains(ordinal)) {
            val rewritten = output.replace(ordinal, "第" + n + "周")
            return if (duration.containsMatchIn(rewritten)) output else rewritten
        }
        if (!inWeek.containsMatchIn(source.take(week.range.first)) ||
            otherInterval.containsMatchIn(source.replaceRange(week.range, "")) ||
            duration.containsMatchIn(output)) return output
        val leading = leadingBareWeek.find(output)
        val anchor = leading ?: bareWeek.find(output) ?: return output
        if (anchor.groupValues[1].toInt() != n || anchor.range.last != token.range.last) return output
        val remaining = output.removeRange(anchor.range)
        val allowAligned = leading != null || weekPrep.containsMatchIn(output.substring(anchor.range.last + 1))
        if (!allowAligned) {
            return if (digits.containsMatchIn(time.replace(remaining, ""))) output
            else output.replaceRange(anchor.range, "在第" + n + "周")
        }
        if (normalizedInput == null || unsupportedOutput.containsMatchIn(output) || chineseAmount.containsMatchIn(output)) return output
        val original = expandMoney(normalizedInput)
        val expanded = expandMoney(remaining)
        val clocks = times(original)
        val amounts = money(original)
        if (clocks.size != 1 || clocks != times(expanded) || amounts.size > 1 || amounts != money(expanded)) return output
        if (digits.containsMatchIn(amount.replace(time.replace(expanded, " "), " "))) return output
        return output.replaceRange(anchor.range, if (leading != null) "第" + n + "周" else "在第" + n + "周")
    }

    fun verify(input: String, output: String, glossary: List<MtGlossaryPair>) {
        val label = if (english) englishWeek else chineseWeek
        val match = label.findAll(output).singleOrNull() ?: throw WeekReviewRequired("WEEK_LABEL")
        val actual = match.groupValues[1]
        val expected = week.number
        if (actual.toIntOrNull() != expected && (english || actual != chineseNumber(expected))) {
            throw WeekReviewRequired("WEEK_NUMBER")
        }
        val durationFound = duration.findAll(output).any {
            english || it.range.first != match.range.last || it.value != "周时" ||
                !clauseAfterWhen.containsMatchIn(output.substring(it.range.last + 1))
        }
        if (wholeWeekSource.containsMatchIn(source.take(week.range.first))) {
            val before = output.substring(0, match.range.first).trimEnd()
            val after = output.substring(match.range.last + 1).trimStart()
            val covered = if (english) {
                wholeWeekEn.containsMatchIn(before) || wholeWeekEnAfter.containsMatchIn(after)
            } else {
                wholeWeekZh.containsMatchIn(before) || wholeWeekAfter.containsMatchIn(after)
            }
            if (!covered || narrowed.containsMatchIn(before) || partialWeek.containsMatchIn(after)) {
                throw WeekReviewRequired("WEEK_SCOPE")
            }
        }
        if (unsupportedOutput.containsMatchIn(output) || durationFound ||
            (!english && weekWord.findAll(output).singleOrNull() == null)) {
            throw WeekReviewRequired("UNSUPPORTED_OUTPUT")
        }
        val numeric = output.replaceRange(match.range, if (english) "week $expected" else "第$expected 周")
        val original = expandMoney(input)
        val translated = expandMoney(numeric)
        if (!english && chineseAmount.containsMatchIn(translated)) throw WeekReviewRequired("UNSUPPORTED_OUTPUT")
        if (numbers(original) != numbers(translated)) throw WeekReviewRequired("NUMBERS")
        val clocks = times(original)
        if (clocks.size > 1 || clocks != times(translated)) throw WeekReviewRequired("TIME")
        val amounts = money(original)
        if (amounts.size > 1 || amounts != money(translated)) throw WeekReviewRequired("AMOUNT")
        if (unboundNumbers(original, label) != unboundNumbers(translated, label)) throw WeekReviewRequired("NUMBERS")
        if (!english) {
            for (term in glossary) {
                if (term.sourceDanish.isNotBlank() && source.contains(term.sourceDanish, ignoreCase = true)) {
                    val target = term.targetChinese.trim()
                    if (!output.contains(target)) throw WeekReviewRequired("GLOSSARY")
                    if (target.isNotEmpty() && target.first() in '一'..'鿿' &&
                        target.first() !in "零〇一二三四五六七八九十百千万几壹贰叁肆伍陆柒捌玖拾佰仟"
                    ) {
                        val extraOrdinal = Regex("""(?:^|[\s　，,。；;：:在位于到去从向往至为是对将把由沿经])第[\s　]*""" + Regex.escape(target))
                        if (extraOrdinal.containsMatchIn(output)) throw WeekReviewRequired("GLOSSARY")
                    }
                }
            }
        }
    }

    companion object {
        private val chineseWeek = Regex("""第\s*([0-9]{1,2}|[一二三四五六七八九十]{1,3})\s*周""")
        private val weekWord = Regex("周|星期|礼拜")
        private val clauseAfterWhen = Regex("""^[，,]\s*\S""")
        private const val WHOLE_WEEK_ZH_TERMS = """(?:整个|完整的)"""
        private const val WHOLE_WEEK_EN_TERMS = """(?:(?:whole|entire|all)(?:\s+of)?|full|throughout)"""
        private val wholeWeekSource = Regex("""(?iu)\bhele[\t \u00a0]+$""")
        private val wholeWeekZh = Regex("""${WHOLE_WEEK_ZH_TERMS}$""")
        private val wholeWeekAfter = Regex("""^(?:的)?(?:全部|完整)(?:内容|时间|范围)(?=$|[\s，。；,;.!！])""")
        private val wholeWeekEn = Regex("""(?i)\b${WHOLE_WEEK_EN_TERMS}$""")
        private val wholeWeekEnAfter = Regex("""(?i)^in\s+full\b""")
        private val narrowed = Regex(
            """(?iu)(?:几乎|差不多|接近|并非|部分|大部分|将近|不|未|非)(?:\s*${WHOLE_WEEK_ZH_TERMS})?$|\b(?:almost|nearly|most\s+of|part\s+of|not)(?:\s+(?:the\s+)?${WHOLE_WEEK_EN_TERMS})?$"""
        )
        private val partialWeek = Regex("""(?iu)^(?:的)?(?:一?部分|大部分|一半|其中|part\b|half\b)""")
        private val inWeek = Regex("""(?iu)\bi[ \t\u00a0]+$""")
        private val sourceDate = Regex("""(?iu)\b(?:januar|februar|marts|april|maj|juni|juli|august|september|oktober|november|december)\b|\d{1,2}[./-]\d{1,2}\b""")
        private val otherInterval = Regex("""(?iu)\b(?:uge\w*|varighed|varer|dage?|måneder?|tidsrum|ugers|dernæst|derefter)\b""")
        private val duration = Regex("""持续|为期|长达|历时|至少|大约|超过|左右|周\s*(?:以?[内前后]|之[内前后]|期间|时间|以来|末|左右|[岁年月天时长多半至到零又一二三四五六日])""")
        private val bareWeek = Regex("""在\s*(\d{1,2})\s*周(?=\s*(?:[\u4e00-\u9fff]|\d{1,2}[:：]\d{2}))""")
        private val leadingBareWeek = Regex("""^\s*(\d{1,2})\s*周(?=\s*(?:[于在]\s*)?\d{1,2}[:：]\d{2}(?!\d))""")
        private val weekPrep = Regex("""^\s*于""")
        private val englishWeek = Regex("""(?i)\bweek\s+([0-9]{1,2})\b""")
        private const val YEAR_DIGITS = """(?:19|2\d)\d{2}"""
        // Keep ordinary durations ("to uger") outside the calendar-week path.
        private val weekMarker = Regex(
            """(?iu)\buge(?:n|rne)?[\s\u00A0]*(?:[:#\-/\u2010-\u2015\u2212~]|nr\.?)?[\s\u00A0]*\d""" +
                """|\buge[\s\u00A0]+[a-zæøåé]+[\-/\u2010-\u2015\u2212][a-zæøåé\d]"""
        )
        private val ambiguousWeekBefore = Regex("""[\-\u2010-\u2015\u2212~+/][ \t\u00A0]*$""")
        private val ambiguousWeekAfter = Regex(
            """(?iu)^(?:[ \t\u00A0]*(?:[\-\u2010-\u2015\u2212~+]|/(?!${YEAR_DIGITS}(?![\p{L}\p{M}\p{N}_\-\u2010-\u2015\u2212])))|[ \t\u00A0]*,?[ \t\u00A0]*(?:(?:og|samt|eller|til)[ \t\u00A0]+)?(?!${YEAR_DIGITS}(?![\p{L}\p{M}\p{N}_]))\d+(?![\d:：]))"""
        )
        private val chineseAmount = Regex("""(?iu)[零一二三四五六七八九十百千]+\s*(?:万\s*)?(?:克朗|丹麦克朗|kroner?|kr\b|dkk)""")
        private val truncatedHalf = Regex("""(?iu)(?<![\p{L}\p{N}_])(?:klokken|kl[.:：]?)[\s\u00a0]+halv?(?![\p{L}\p{N}_])""")
        private val missingClockHour = Regex(
            """(?iu)(?<![\p{L}\p{N}_])kl\.?[ \t\u00a0]*[:：][ \t\u00a0]*+(?!(?:[01]?\d|2[0-4])(?!\d)|(?:halv|kvart|ca\.|cirka\b|(?:en|én|et|ét|to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv)\b))"""
        )
        private val incompleteZonedClock = Regex(
            """(?iu)(?<![\p{L}\p{N}_])(?:(?:kl\.?|klokken)[ \t\u00a0]+(?:lokal[ \t\u00a0]+tid|UTC|GMT)|\d{1,2}:\d:\d{2}[ \t\u00a0]*(?:UTC|GMT))\b"""
        )
        private val brokenClock = Regex(
            """(?iu)(?<![\p{L}\p{N}_])(?:klokken|kl[.:：]?)[\s\u00a0]+(?:(?!(?:er|var|blev|bliver)[:：])\p{L}+[:：]\s*\d|\d{1,2}[.:：]\d(?:\d[.:：]\d)?(?!\d))"""
        )

        private fun hasUnsupportedSource(source: String, entities: Lazy<List<DanishEntity>>): Boolean {
            if (!source.contains("kl.", ignoreCase = true)) return unsupportedSource.containsMatchIn(source)
            // 只有确认为口语钟点的 kl. 才能排除缩写句点，其他分句限制保持不变。
            val dots = entities.value.filter { it.isClockTrap && it.rawDanish.startsWith("kl.", ignoreCase = true) }
                .map { it.startIndex + 2 }
            return unsupportedSource.findAll(source).any { it.range.first !in dots }
        }

        private val unsupportedSource = Regex(
            """(?iu)\b(ikke|aldrig|ingen|intet|ingenting|hverken|næppe|ej|uden|fra|men|eller|før|efter|mellem|undtagen|inden|indtil|senest|siden|omkring|""" +
                """til\s+uge|(?:ved\s+)?udgangen\s+af|slutningen\s+af|begyndelsen\s+af|starten\s+af|midten\s+af|løbet\s+af|næste|sidste|forrige|kommende|denne|overmorgen|forgårs|i\s+morgen|i\s+går|i\s+dag|tidligere|""" +
                """senere|først|i\s+stedet|formiddagen|eftermiddagen|morgenen|aftenen|natten|midnat|weekenden|(?:mandag|tirsdag|onsdag|torsdag|fredag|lørdag|søndag)(?:en)?)\b|[;；\n]|[.?!]\s+\p{L}|[\u4e00-\u9fff]""")
        private val unsupportedOutput = Regex(
            """(?iu)上午|下午|早上|晚上|中午|凌晨|傍晚|夜间|深夜|明天|明日|昨天|昨日|今天|今日|后天|前天|今早|今晚|""" +
                """不是|并非|并未|不在|不会|不能|不于|不\s*第|不见|不召开|不举行|不安排|不开始|不结束|不交付|不支付|没有|没在|没于|未在|未于|未能|从未|从不|绝不|决不|不要|不用|不必|无需|无须|非第|周\s*(?:不|未[在将于能]|没[有在于])|下周|上周|本周|这周|每周|周末|""" +
                """本月|下月|上月|今年|去年|明年|午夜|半夜|月底|月末|月初|年底|年末|年初|之前|之后|以前|以后|此前|此后|截至|截止|直至|直到|星期|周[一二三四五六日天]|点钟|[0-9一二三四五六七八九十]\s*[月日号]|""" +
                """(?:\b(?:not|never|no|none|neither|without|cannot|before|after|during|within|until|till|weeks|today|tonight|night|midnight|weekend|tomorrow|yesterday|morning|afternoon|evening|earlier|later|except|unless|monday|tuesday|wednesday|thursday|friday|saturday|sunday|january|february|march|april|may|june|july|august|september|october|november|december)\b|\b(?:next|last|this|previous)\s+week\b|\b(?:by\s+the\s+|at\s+the\s+)?(?:end|beginning|start)\s+of\b|\b\w+n['\u2019]t\b|\b[ap]\.?m\b)""")
        private fun chineseNumber(n: Int): String {
            val digits = "零一二三四五六七八九"
            if (n < 10) return digits[n].toString()
            return (if (n < 20) "十" else digits[n / 10] + "十") +
                (if (n % 10 == 0) "" else digits[n % 10].toString())
        }

        private val digits = Regex("""\d+""")
        private val time = Regex("""(?<!\d)0?(\d{1,2})[:：](\d{2})(?!\d)""")
        private val scaledMoney = Regex("""(?iu)(?<![\d.,])(\d{1,6})\s*(tusind|万)(?=\s*(?:kroner?|克朗|丹麦克朗))""")
        private val groupedMoney = Regex("""(?<![\d.,])(\d{1,3})[,，](\d{3})(?=\s*(?:kroner?|克朗|丹麦克朗))""")
        private fun expandMoney(text: String): String {
            val grouped = groupedMoney.replace(text) { it.groupValues[1] + it.groupValues[2] }
            return scaledMoney.replace(grouped) {
                it.groupValues[1] + if (it.groupValues[2] == "万") "0000" else "000"
            }
        }
        private val amount = Regex("""(?iu)(\d+)\s*(?:kroner?|kr\b|dkk|克朗|丹麦克朗)""")
        private fun numbers(text: String) = digits.findAll(text).map { it.value.trimStart('0') }.sorted().toList()
        private fun unboundNumbers(text: String, label: Regex): List<String> {
            val weekMatch = label.findAll(text).singleOrNull() ?: throw WeekReviewRequired("NUMBERS")
            val withoutBound = amount.replace(time.replace(text.replaceRange(weekMatch.range, " "), " "), " ")
            return digits.findAll(withoutBound).map { it.value.trimStart('0') }.toList()
        }
        private fun times(text: String) = time.findAll(text).map { it.groupValues.drop(1) }.toList()
        private fun money(text: String) = amount.findAll(text).map { it.groupValues[1] }.toList()

        fun from(source: String, target: String, lang: SpokenLanguage?): CalendarWeekTranslation? {
            if (lang != SpokenLanguage.DA) return null
            val english = when (target) {
                "中文", "Chinese" -> false
                "英语", "English" -> true
                else -> return null
            }
            val entities = lazy(LazyThreadSafetyMode.NONE) { DanishEntityEngine.extractEntities(source, includeCnyApprox = false) }
            if (missingClockHour.containsMatchIn(source) || incompleteZonedClock.containsMatchIn(source) ||
                brokenClock.containsMatchIn(source) || truncatedHalf.findAll(source).any { m ->
                    entities.value.none {
                        it.type == EntityType.TIME && it.isClockTrap &&
                            m.range.last in it.startIndex until it.endIndex
                    }
                }) {
                throw ClockReviewRequired()
            }
            if (!source.contains("uge", ignoreCase = true)) return null
            val weeks = DanishCalendarWeek.find(source)
            if (weeks.isEmpty()) {
                if (weekMarker.containsMatchIn(source)) throw WeekReviewRequired("AMBIGUOUS_SOURCE")
                return null
            }
            val week = weeks.singleOrNull()
            if (week == null || !week.valid ||
                ambiguousWeekBefore.containsMatchIn(source.take(week.range.first)) ||
                ambiguousWeekAfter.containsMatchIn(source.substring(week.range.last + 1)) ||
                hasUnsupportedSource(source, entities) ||
                sourceDate.containsMatchIn(source) ||
                otherInterval.containsMatchIn(source.replaceRange(week.range, " "))) {
                throw WeekReviewRequired("AMBIGUOUS_SOURCE")
            }
            return CalendarWeekTranslation(source, english, week)
        }
    }
}
