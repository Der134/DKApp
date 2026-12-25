package com.dkapp.mt

import com.dkapp.nlp.DanishCalendarWeek
import com.dkapp.nlp.DanishEntity
import com.dkapp.nlp.DanishEntityEngine
import com.dkapp.nlp.DanishNumberParser
import com.dkapp.nlp.EntityType
import java.math.BigDecimal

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

class NumberReviewRequired(reason: String) : TranslationReviewRequired(reason, MESSAGE) {
    companion object {
        const val MESSAGE = "数字或金额需人工核对，请对照丹麦语原文"
    }
}

/** Only a single unambiguous calendar week can be checked without event alignment. */
class CalendarWeekTranslation private constructor(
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
        val clocks = times(original)
        if (clocks.size > 1 || clocks != times(translated)) throw WeekReviewRequired("TIME")
        val srcMoneySpans = extractDanishMoneySpans(input)
        val tgtMoneySpans = extractTargetMoneySpans(output, english)
        if (srcMoneySpans.isNotEmpty() || tgtMoneySpans.isNotEmpty()) {
            try {
                verifyExplicitDanishAmounts(input, output, if (english) "英语" else "中文")
            } catch (e: NumberReviewRequired) {
                val signFlipOnly = srcMoneySpans.size == tgtMoneySpans.size &&
                    srcMoneySpans.zip(tgtMoneySpans).all { (s, t) ->
                        s.mention.currency == t.mention.currency &&
                            s.mention.value.abs().compareTo(t.mention.value.abs()) == 0
                    }
                if (signFlipOnly ||
                    e.reason == "NEGATION_POLARITY_MISMATCH" ||
                    e.reason == "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE" ||
                    e.reason == "UNPROMPTED_INCLUSION_CLAIM" ||
                    e.reason == "AMBIGUOUS_FEE_BINDING" ||
                    e.reason == "REFUND_DEADLINE_MISMATCH" ||
                    e.reason == "UNPROMPTED_NEW_FACT"
                ) throw e
                throw WeekReviewRequired("AMOUNT")
            }
        }
        val origNoMoney = expandMoney(blankSpans(input, srcMoneySpans))
        val outNoMoney = blankSpans(output, tgtMoneySpans)
        val numericNoMoney = outNoMoney.replaceRange(match.range, if (english) "week $expected" else "第$expected 周")
        val transNoMoney = expandMoney(numericNoMoney)
        if (numbers(origNoMoney) != numbers(transNoMoney)) throw WeekReviewRequired("NUMBERS")
        if (unboundNumbers(origNoMoney, label) != unboundNumbers(transNoMoney, label)) throw WeekReviewRequired("NUMBERS")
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

        internal data class MoneyMention(
            val value: BigDecimal,
            val currency: String,
            val startIndex: Int
        )

        private data class SpanMoneyMention(
            val start: Int,
            val end: Int,
            val mention: MoneyMention
        )

        private const val TARGET_MONEY_NUMBER =
            """\d{1,3}(?:\.\d{3})+(?:,\d{1,2})?|\d{1,3}(?:,\d{3})+(?:\.\d{1,2})?|\d+(?:[.,]\d{1,2})?"""
        private const val DANISH_MONEY_NUMBER =
            """\d{1,3}(?:\.\d{3})*(?:,\d{1,2})?|\d+(?:,\d{1,2})?|\d+\.\d{1,2}"""

        private const val SIGN_PREFIX = """(?<![\p{N}])(?:(?:minus|负)[ \t\u00A0]*|[-−](?=\d))"""
        private const val SIGN_BEFORE_CURRENCY = """(?<![\p{N}])(?:(?:minus|负)[ \t\u00A0]*|[-−][ \t\u00A0]*)"""
        private const val SIGN_AFTER_CURRENCY = """(?:(?:minus|负)[ \t\u00A0]*|[-−][ \t\u00A0]*(?=\d))"""

        private const val DA_SCALE = """(?:milliarder|milliard|mia\.?|millioner|million|mio\.?|tusinde|tusind|k(?![\p{L}\p{N}_]))"""
        private const val ZH_SCALE = """(?:亿|万|千|百|k(?![A-Za-z\u00C0-\u024F\p{N}_]))"""
        private const val EN_SCALE = """(?:billion|bn|million|mn|thousand|k|m(?![A-Za-z\u00C0-\u024F\p{N}_]))"""

        private const val DA_CURRENCY =
            """svenske?[ \t\u00A0]+kroner?|norske?[ \t\u00A0]+kroner?|islandske?[ \t\u00A0]+kroner?|tjekkiske?[ \t\u00A0]+kroner?|danske?[ \t\u00A0]+kroner?|""" +
                """amerikanske?[ \t\u00A0]+dollars?|canadiske?[ \t\u00A0]+dollars?|australske?[ \t\u00A0]+dollars?|newzealandske?[ \t\u00A0]+dollars?|hongkongdollars?|taiwandollars?|singaporedollars?|""" +
                """britiske?[ \t\u00A0]+pund|schweizerfranc|schweiziske?[ \t\u00A0]+franc|polske?[ \t\u00A0]+złoty|polske?[ \t\u00A0]+zloty|ungarske?[ \t\u00A0]+forint|rumænske?[ \t\u00A0]+leu|""" +
                """russiske?[ \t\u00A0]+rubler?|japanske?[ \t\u00A0]+yen|sydkoreanske?[ \t\u00A0]+won|indiske?[ \t\u00A0]+rupees?|thailandske?[ \t\u00A0]+baht|malaysiske?[ \t\u00A0]+ringgit|""" +
                """vietnamesiske?[ \t\u00A0]+dong|filippinske?[ \t\u00A0]+pesos?|indonesiske?[ \t\u00A0]+rupiah|mexicanske?[ \t\u00A0]+pesos?|brasilianske?[ \t\u00A0]+real|""" +
                """tyrkiske?[ \t\u00A0]+lira|sydafrikanske?[ \t\u00A0]+rand|""" +
                """jp¥|hk\$|nt\$|us\$|ca\$|nz\$|mx\$|c\$|a\$|s\$|r\$|""" +
                """sek(?![\p{L}\p{N}_])|nok(?![\p{L}\p{N}_])|isk(?![\p{L}\p{N}_])|czk(?![\p{L}\p{N}_])|dkk(?![\p{L}\p{N}_])|kroner?|kr\.?(?![\p{L}\p{N}_])|""" +
                """eur(?![\p{L}\p{N}_])|euros?|€|gbp(?![\p{L}\p{N}_])|pund|pounds?|£|chf(?![\p{L}\p{N}_])|sfr\.?(?![\p{L}\p{N}_])|""" +
                """pln(?![\p{L}\p{N}_])|złoty|zloty|zł|huf(?![\p{L}\p{N}_])|forint|ron(?![\p{L}\p{N}_])|leu|lei(?![\p{L}\p{N}_])|rub(?![\p{L}\p{N}_])|rubel|₽|""" +
                """jpy(?![\p{L}\p{N}_])|yen|円|krw(?![\p{L}\p{N}_])|won|₩|hkd(?![\p{L}\p{N}_])|twd(?![\p{L}\p{N}_])|sgd(?![\p{L}\p{N}_])|aud(?![\p{L}\p{N}_])|nzd(?![\p{L}\p{N}_])|""" +
                """inr(?![\p{L}\p{N}_])|rupees?|₹|thb(?![\p{L}\p{N}_])|baht|฿|myr(?![\p{L}\p{N}_])|ringgit|vnd(?![\p{L}\p{N}_])|dong|₫|php(?![\p{L}\p{N}_])|pesos?|₱|idr(?![\p{L}\p{N}_])|rupiah|""" +
                """usd(?![\p{L}\p{N}_])|cad(?![\p{L}\p{N}_])|mxn(?![\p{L}\p{N}_])|brl(?![\p{L}\p{N}_])|reais|aed(?![\p{L}\p{N}_])|dirham|sar(?![\p{L}\p{N}_])|riyal|try(?![\p{L}\p{N}_])|lira|₺|zar(?![\p{L}\p{N}_])|rand|""" +
                """dollars?|\$|cny(?![\p{L}\p{N}_])|rmb(?![\p{L}\p{N}_])|yuan|¥|￥"""

        private const val ZH_CURRENCY =
            """元人民币|元人民幣|瑞典克朗|挪威克朗|冰岛克朗|冰島克朗|捷克克朗|丹麦克朗|丹麥克朗|丹麦元|克朗|""" +
                """新加坡元|新加坡币|新加坡幣|新西兰元|新西蘭元|澳大利亚元|加拿大元|新台币|新台幣|人民币|人民幣|块钱|塊錢|""" +
                """美元|美金|美刀|欧元|歐元|英镑|英鎊|瑞士法郎|法郎|波兰兹罗提|茲羅提|兹罗提|匈牙利福林|福林|罗马尼亚列伊|羅馬尼亞列伊|列伊|""" +
                """俄罗斯卢布|俄羅斯盧布|印度卢比|印度盧比|印尼卢比|印尼盾|卢布|盧布|卢比|盧比|""" +
                """日元|日圆|日圓|日币|日幣|円|韩元|韓元|韩圆|韓圓|韩币|韓幣|港币|港幣|港元|台币|臺幣|台元|""" +
                """新元|新币|新幣|澳元|澳币|澳幣|纽元|紐元|纽币|加元|加币|加幣|""" +
                """墨西哥比索|菲律宾比索|菲律賓比索|巴西雷亚尔|巴西雷亞爾|雷亚尔|泰铢|泰銖|""" +
                """马来西亚林吉特|馬來西亞林吉特|林吉特|马币|馬幣|越南盾|阿联酋迪拉姆|阿聯酋迪拉姆|迪拉姆|""" +
                """沙特里亚尔|沙特里亞爾|里亚尔|土耳其里拉|里拉|南非兰特|南非蘭特|兰特|""" +
                """jp¥|hk\$|nt\$|us\$|ca\$|nz\$|mx\$|c\$|a\$|s\$|r\$|""" +
                """sek(?![A-Za-z\u00C0-\u024F\p{N}_])|nok(?![A-Za-z\u00C0-\u024F\p{N}_])|isk(?![A-Za-z\u00C0-\u024F\p{N}_])|czk(?![A-Za-z\u00C0-\u024F\p{N}_])|dkk(?![A-Za-z\u00C0-\u024F\p{N}_])|kroner?|kr\.?(?![A-Za-z\u00C0-\u024F\p{N}_])|""" +
                """eur(?![A-Za-z\u00C0-\u024F\p{N}_])|euros?|€|gbp(?![A-Za-z\u00C0-\u024F\p{N}_])|pounds?|£|chf(?![A-Za-z\u00C0-\u024F\p{N}_])|sfr\.?(?![A-Za-z\u00C0-\u024F\p{N}_])|""" +
                """pln(?![A-Za-z\u00C0-\u024F\p{N}_])|złoty|zloty|zł|huf(?![A-Za-z\u00C0-\u024F\p{N}_])|forints?|ron(?![A-Za-z\u00C0-\u024F\p{N}_])|leu|lei(?![A-Za-z\u00C0-\u024F\p{N}_])|rub(?![A-Za-z\u00C0-\u024F\p{N}_])|rubles?|₽|""" +
                """jpy(?![A-Za-z\u00C0-\u024F\p{N}_])|yen|krw(?![A-Za-z\u00C0-\u024F\p{N}_])|won|₩|hkd(?![A-Za-z\u00C0-\u024F\p{N}_])|twd(?![A-Za-z\u00C0-\u024F\p{N}_])|sgd(?![A-Za-z\u00C0-\u024F\p{N}_])|aud(?![A-Za-z\u00C0-\u024F\p{N}_])|nzd(?![A-Za-z\u00C0-\u024F\p{N}_])|""" +
                """inr(?![A-Za-z\u00C0-\u024F\p{N}_])|rupees?|₹|thb(?![A-Za-z\u00C0-\u024F\p{N}_])|baht|฿|myr(?![A-Za-z\u00C0-\u024F\p{N}_])|ringgit|rm(?![A-Za-z\u00C0-\u024F\p{N}_])|vnd(?![A-Za-z\u00C0-\u024F\p{N}_])|dong|₫|php(?![A-Za-z\u00C0-\u024F\p{N}_])|pesos?|₱|idr(?![A-Za-z\u00C0-\u024F\p{N}_])|rupiah|""" +
                """usd(?![A-Za-z\u00C0-\u024F\p{N}_])|cad(?![A-Za-z\u00C0-\u024F\p{N}_])|mxn(?![A-Za-z\u00C0-\u024F\p{N}_])|brl(?![A-Za-z\u00C0-\u024F\p{N}_])|reais|aed(?![A-Za-z\u00C0-\u024F\p{N}_])|dirham|sar(?![A-Za-z\u00C0-\u024F\p{N}_])|riyal|try(?![A-Za-z\u00C0-\u024F\p{N}_])|lira|₺|zar(?![A-Za-z\u00C0-\u024F\p{N}_])|rand|""" +
                """dollars?|\$|cny(?![A-Za-z\u00C0-\u024F\p{N}_])|rmb(?![A-Za-z\u00C0-\u024F\p{N}_])|yuan|¥|￥|""" +
                """(?<![单單多公纪紀改元美欧歐日韩韓港加澳新纽紐台臺麦麥])(?:元|圓)(?![件素音旦老帅帥气氣首宵凶祖朝代曲勋勳宝寶神宇年]|人民币|人民幣|钱|錢|一次|二次|三次|方程|函数|代数)"""

        private const val EN_CURRENCY =
            """swedish[ \t\u00A0]+(?:kroner?|kronor|crowns?)|norwegian[ \t\u00A0]+(?:kroner?|crowns?)|icelandic[ \t\u00A0]+(?:kroner?|kronur|krónur|crowns?)|czech[ \t\u00A0]+(?:kroner?|koruna|crowns?)|danish[ \t\u00A0]+(?:kroner?|crowns?)|""" +
                """us[ \t\u00A0]+dollars?|canadian[ \t\u00A0]+dollars?|australian[ \t\u00A0]+dollars?|new[ \t\u00A0]+zealand[ \t\u00A0]+dollars?|hong[ \t\u00A0]+kong[ \t\u00A0]+dollars?|taiwan[ \t\u00A0]+dollars?|singapore[ \t\u00A0]+dollars?|""" +
                """british[ \t\u00A0]+pounds?|swiss[ \t\u00A0]+francs?|polish[ \t\u00A0]+z[lł]oty|hungarian[ \t\u00A0]+forints?|romanian[ \t\u00A0]+leu|russian[ \t\u00A0]+ro?ubles?|""" +
                """japanese[ \t\u00A0]+yen|korean[ \t\u00A0]+won|indian[ \t\u00A0]+rupees?|thai[ \t\u00A0]+baht|malaysian[ \t\u00A0]+ringgit|vietnamese[ \t\u00A0]+dong|""" +
                """philippine[ \t\u00A0]+pesos?|indonesian[ \t\u00A0]+rupiah|mexican[ \t\u00A0]+pesos?|brazilian[ \t\u00A0]+re(?:ais|al)|uae[ \t\u00A0]+dirhams?|saudi[ \t\u00A0]+riyals?|turkish[ \t\u00A0]+lira|south[ \t\u00A0]+african[ \t\u00A0]+rand|""" +
                """jp¥|hk\$|nt\$|us\$|ca\$|nz\$|mx\$|c\$|a\$|s\$|r\$|""" +
                """sek(?![A-Za-z\u00C0-\u024F\p{N}_])|nok(?![A-Za-z\u00C0-\u024F\p{N}_])|isk(?![A-Za-z\u00C0-\u024F\p{N}_])|czk(?![A-Za-z\u00C0-\u024F\p{N}_])|dkk(?![A-Za-z\u00C0-\u024F\p{N}_])|kroner?|kronor|crowns?|kr\.?(?![A-Za-z\u00C0-\u024F\p{N}_])|""" +
                """eur(?![A-Za-z\u00C0-\u024F\p{N}_])|euros?|€|gbp(?![A-Za-z\u00C0-\u024F\p{N}_])|pounds?|£|chf(?![A-Za-z\u00C0-\u024F\p{N}_])|sfr\.?(?![A-Za-z\u00C0-\u024F\p{N}_])|""" +
                """pln(?![A-Za-z\u00C0-\u024F\p{N}_])|z[lł]oty|zł|huf(?![A-Za-z\u00C0-\u024F\p{N}_])|forints?|ron(?![A-Za-z\u00C0-\u024F\p{N}_])|leu|lei(?![A-Za-z\u00C0-\u024F\p{N}_])|rub(?![A-Za-z\u00C0-\u024F\p{N}_])|ro?ubles?|₽|""" +
                """jpy(?![A-Za-z\u00C0-\u024F\p{N}_])|yen|krw(?![A-Za-z\u00C0-\u024F\p{N}_])|won|₩|hkd(?![A-Za-z\u00C0-\u024F\p{N}_])|twd(?![A-Za-z\u00C0-\u024F\p{N}_])|sgd(?![A-Za-z\u00C0-\u024F\p{N}_])|aud(?![A-Za-z\u00C0-\u024F\p{N}_])|nzd(?![A-Za-z\u00C0-\u024F\p{N}_])|""" +
                """inr(?![A-Za-z\u00C0-\u024F\p{N}_])|rupees?|₹|thb(?![A-Za-z\u00C0-\u024F\p{N}_])|baht|฿|myr(?![A-Za-z\u00C0-\u024F\p{N}_])|ringgit|vnd(?![A-Za-z\u00C0-\u024F\p{N}_])|dong|₫|php(?![A-Za-z\u00C0-\u024F\p{N}_])|pesos?|₱|idr(?![A-Za-z\u00C0-\u024F\p{N}_])|rupiah|""" +
                """usd(?![A-Za-z\u00C0-\u024F\p{N}_])|cad(?![A-Za-z\u00C0-\u024F\p{N}_])|mxn(?![A-Za-z\u00C0-\u024F\p{N}_])|brl(?![A-Za-z\u00C0-\u024F\p{N}_])|re(?:ais|al)|aed(?![A-Za-z\u00C0-\u024F\p{N}_])|dirhams?|sar(?![A-Za-z\u00C0-\u024F\p{N}_])|riyals?|try(?![A-Za-z\u00C0-\u024F\p{N}_])|lira|₺|zar(?![A-Za-z\u00C0-\u024F\p{N}_])|rand|""" +
                """dollars?|\$|cny(?![A-Za-z\u00C0-\u024F\p{N}_])|rmb(?![A-Za-z\u00C0-\u024F\p{N}_])|yuan|¥|￥"""

        private const val DA_MINOR_UNIT = """(?:øre|ore|eurocents?|cents?|pence)(?![\p{L}\p{N}_])"""
        private const val ZH_MINOR_UNIT = """(?:欧尔|奥尔|欧分|美分|便士|分|角|毛|øre|ore|eurocents?|cents?|pence)(?![A-Za-z\u00C0-\u024F\p{N}_])"""
        private const val EN_MINOR_UNIT = """(?:øre|ore|eurocents?|cents?|pence)(?![A-Za-z\u00C0-\u024F\p{N}_])"""
        private const val ZH_NUM_CHARS = "零〇一二两兩三四五六七八九十百千万亿壹贰貳叁參肆伍陆陸柒捌玖拾佰仟萬億点點"

        private val freeShippingNegPhraseRegex = Regex(
            """(?iu)(?:\b(?:uden|ingen|intet)\s+(?:(?:fragt|levering|leverings|forsendelse|forsendelses)(?:gebyr|omkostninger)|porto)\b|\b(?:no|zero|without)\s+(?:shipping|delivery|freight|postage)\s+(?:charge|fee|cost)s?\b|无运费|不收运费|(?<!不)(?<!不含)(?:免运费|免邮|免配送费))"""
        )
        private val negatedFreePhraseRegex = Regex(
            """(?iu)(?:\b(?:uden|ikke|ingen)\s+(?:gratis|fri)\s+(?:fragt\w*|levering\w*|porto\w*|forsendelse\w*|returner\w*|returret\w*|retur\w*)\b|\b(?:without|no|not(?:\s+(?:includ\w*|offer\w*|provid\w*|come\s+with|hav\w*))?|exclud(?:es?|ing|ed)|w/o)\s+(?:free|complimentary)\s+(?:shipping|delivery|postage|freight|returns?)\b|不免(?:运费|邮费|配送费|退货|退换货?)|不包邮|不(?:享受|享有)(?:免|免费)?(?:运费|邮费|配送费|送货|配送|退货|退换货?)|不含免(?:运费|邮费|配送费|费送货|费配送|费退货|费退换货?|退货)|不免费(?:送货|配送|退货|退换货?)|无免(?:运费|退货))"""
        )
        private val daNegationCueRegex = Regex(
            """(?iu)(?:\b(?:ikke|aldrig|ingen|intet|ingenting|uden|ej|næppe|hverken|receptfri\w*|afgiftsfri\w*|gebyrfri|eksklusiv\w*|ekskluderet)\b|\bekskl\.?(?=\s|$|[,;.)]))"""
        )
        private val zhThresholdComparatorRegex = Regex(
            """(?:未满|不满|不足)\s*(?=(?:\d|[零〇一二两兩三四五六七八九十百千万]))"""
        )
        private val zhNegationCueRegex = Regex(
            """(?:不是|并非|不需要|不需|不想|不愿|不会|不能|不要|不用|不必|无需|无须|不吃|不喝|不买|不免(?:运费|邮费|配送费|退货|退换货?)|不包邮|不(?:享受|享有)(?:免|免费)?(?:运费|邮费|配送费|送货|配送|退货|退换货?)|不免费(?:送货|配送|退货|退换货?)|不提供|不计增值税|不含增值税|不包含增值税|未含增值税|不含税|未含税|不附带|不附|不配备|不配|不含|不包括|不包含|没有|没|从未|从不|绝不|决不|否认|禁止|不得|免处方|非处方|税前|另计增值税|未(?![来必])|不收|不付)"""
        )
        private val enNegationCueRegex = Regex(
            """(?i)(?:\b(?:not|never|no(?!\.)|can['\u2019]t|don['\u2019]t|doesn['\u2019]t|didn['\u2019]t|won['\u2019]t|wouldn['\u2019]t|shouldn['\u2019]t|isn['\u2019]t|aren['\u2019]t|wasn['\u2019]t|weren['\u2019]t|haven['\u2019]t|hasn['\u2019]t|without|w/o|neither|nor|cannot|none|nothing|exclu(?:sive|ding|ded|des?))\b|\bexcl\.?(?=\s|$|[,;.)]))"""
        )
        private fun hasNegationCue(text: String, regex: Regex): Boolean =
            regex.containsMatchIn(
                zhThresholdComparatorRegex.replace(
                    freeShippingNegPhraseRegex.replace(text, " "),
                    " "
                )
            )
        private val clauseSplitRegex = Regex(
            """(?:,\s*(?:og|men|and|but)\b|，\s*(?:但|而|且)|[,，;；.。!！?？])""",
            RegexOption.IGNORE_CASE
        )

        private val zhPaymentCueRegex = Regex(
            """(?:另收|加收|再收|收费|收取|另付|支付|付款|多付|补交|补缴|找零|找回|便宜|贵了|差价|差额|优惠|扣除|补贴|退款|运费|税费|手续费|小费|单价|价格|费用|金额|总计|合计|花了|共付|共收|要付|要收|售价|标价|报价)"""
        )
        private val zhCompoundMinorJiaoFenRegex = Regex(
            """(?iu)(${SIGN_PREFIX})?(${TARGET_MONEY_NUMBER}|[${ZH_NUM_CHARS}]+)[ \t\u00A0]*([角毛])[ \t\u00A0]*(${TARGET_MONEY_NUMBER}|[${ZH_NUM_CHARS}]+)[ \t\u00A0]*分(?!钟|鐘|之|秒)"""
        )
        private val zhCompoundMinorJiaoTailRegex = Regex(
            """(?iu)(${SIGN_PREFIX})?(${TARGET_MONEY_NUMBER}|[${ZH_NUM_CHARS}]+)[ \t\u00A0]*([角毛])([一二两兩三四五六七八九1-9])(?!(?:形|度|星|洲|板|架|函数|关系|恋|衣|巾|线|发|笔|病|孔|皮|毯|球|虫|利|重|分))"""
        )
        private val zhExplicitMoneyMinorRegex = Regex(
            """(?iu)(${SIGN_PREFIX})?(${TARGET_MONEY_NUMBER}|[${ZH_NUM_CHARS}]+)[ \t\u00A0]*([角毛分])[ \t\u00A0]*[钱錢]"""
        )
        private val zhCuedMinorMoneyRegex = Regex(
            """(?iu)(${SIGN_PREFIX})?(${TARGET_MONEY_NUMBER}|[${ZH_NUM_CHARS}]+)[ \t\u00A0]*(角(?!度|形|落|色|标)|毛(?!衣|巾|线|发|笔|病|孔|皮|毯|球|虫|利|重)|分(?!钟|鐘|之|秒|裂|散|配|享|析|类|辨|别|开|离|数|值|率|比|点|段|支|部|期|批|区|组|级|层|项|种|卷|册))"""
        )
        private val zhShiFenAdverbGuardRegex = Regex("""^(?:[，,。；;！!？?\s]|$|[钱錢])""")

        private val daMinorMoneyRegex = Regex(
            """(?iu)(${SIGN_PREFIX})?(?<![\p{L}\p{N}.,])(${DANISH_MONEY_NUMBER})[ \t\u00A0]*(${DA_MINOR_UNIT})"""
        )
        private val zhSuffixChineseMoneyRegex = Regex(
            """(?iu)(${SIGN_PREFIX})?([${ZH_NUM_CHARS}]+)[ \t\u00A0]*(${ZH_CURRENCY})"""
        )
        private val zhPrefixChineseMoneyRegex = Regex(
            """(?iu)(${SIGN_BEFORE_CURRENCY})?(?<![A-Za-z\u00C0-\u024F\p{N}_])(${ZH_CURRENCY})[ \t\u00A0]*(${SIGN_AFTER_CURRENCY})?([${ZH_NUM_CHARS}]+)"""
        )
        private val zhMinorMoneyRegex = Regex(
            """(?iu)(${SIGN_PREFIX})?(${TARGET_MONEY_NUMBER}|[${ZH_NUM_CHARS}]+)[ \t\u00A0]*(${ZH_MINOR_UNIT})"""
        )
        private val zhYuanCompoundRegex = Regex(
            """(?iu)(${SIGN_PREFIX})?(${TARGET_MONEY_NUMBER}|[${ZH_NUM_CHARS}]+)[ \t\u00A0]*元(?:[ \t\u00A0]*(${TARGET_MONEY_NUMBER}|[${ZH_NUM_CHARS}]+)[ \t\u00A0]*([角毛]))?(?:[ \t\u00A0]*(${TARGET_MONEY_NUMBER}|[${ZH_NUM_CHARS}]+)[ \t\u00A0]*分)?"""
        )
        private val zhColloquialMajorImplicitJiaoRegex = Regex(
            """(?iu)(${SIGN_PREFIX})?(?<![单單多公纪紀改元美欧歐日韩韓港加澳新纽紐台臺麦麥])(${TARGET_MONEY_NUMBER}|[${ZH_NUM_CHARS}]+)[ \t\u00A0]*([块塊元圓])[ \t\u00A0]*([一二两兩三四五六七八九1-9])(?!(?:次|元|年|月|日|天|周|星期|礼拜|小[时時]|分[钟鐘]?|秒|点|點|个|個|位|名|人|只|隻|条|條|件|份|本|册|冊|张|張|页|頁|段|组|組|级|級|层|層|项|項|种|種|类|類|家|台|臺|部|辆|輛|瓶|杯|碗|盘|盤|盒|包|袋|箱|吨|噸|公?斤|公?里|克|毫?米|厘?米|寸|尺|度|倍|折|成|楼|樓|号|號|室|排|行|列|步|遍|回|趟|场|場|届|屆|批|队|隊|群|代|句|字|词|詞|首|篇|章|节|節|课|課|题|題|道|笔|筆|款|票|单|單|曲|集|期|季|版|卷|轮|輪|套|双|雙|对|對|副|匹|头|頭|棵|株|朵|片|粒|颗|顆|滴|把|支|枝|根|座|栋|棟|幢|间|間|所|处|處|扇|面|幅|块|塊|角|毛|币|幣|钱|錢))"""
        )
        private enum class CommercialPolarity {
            INCLUDED,
            EXCLUDED,
            FREE,
            EXTRA_CHARGE,
            MENTIONED
        }

        private val percentageValueRegex = Regex(
            """(?iu)(\d+(?:[.,]\d+)?)[ \t\u00A0]*(?:%|％|procent\b|percent\b)|百分之([零〇一二两兩三四五六七八九十百千万亿点點\d]+)"""
        )
        private val commercialProtectedDotRegex = Regex(
            """(?iu)(?:\b(?:inkl|ekskl|incl|excl|kl|ca|nr|mio|mia|sfr|pr|stk)\.|(?<=\d)[.,](?=\d))"""
        )
        private val krAbbrevDotRegex = Regex(
            """(?<![\p{L}\p{N}_])([kK][rR])\.(?![\s\u00A0]+(?!(?:[iI]nkl|[eE]kskl|[iI]ncl|[eE]xcl|DKK|EUR|USD|GBP)\b)\p{Lu})"""
        )
        private fun maskCommercialPunctuation(text: String): String =
            krAbbrevDotRegex.replace(
                commercialProtectedDotRegex.replace(text) {
                    it.value.replace('.', '\uE000').replace(',', '\uE001')
                }
            ) { it.groupValues[1] + '\uE000' }
        private fun unmaskCommercialPunctuation(text: String): String =
            text.replace('\uE000', '.').replace('\uE001', ',')
        private val commercialSentenceSplitRegex = Regex("""[.。!！?？\n]+""")
        private val commercialOuterSplitRegex = Regex(
            """(?:[,，;；.。!！?？]|\b(?:men|but|whereas|while)\b|\bplus\b(?=\s+(?:a\s+separate\s+)?\d+(?:[.,]\d+)?\s*(?:kr\.?|dkk|eur|usd|gbp|sek|nok|kroner?)\b)|\bsamt\b(?=\s+(?:\d+(?:[.,]\d+)?\s*(?:kr\.?|dkk|eur|usd|gbp|sek|nok|kroner?)\b|(?:en|et)\s+særskilt\b|depositum\b))|\b(?:med|with)\s+(?=(?:a\s+|an\s+|en\s+|et\s+)?(?:(?:fri|gratis|free|complimentary)\s+(?:fragt|levering|porto|forsendelse|shipping|delivery|postage|freight)|fragtfri\w*|(?:no|zero)\s+(?:shipping|delivery|freight|postage)\s+(?:charge|fee|cost)s?|\d+(?:[.,]\d+)?\s*(?:%|％|procent\b|percent\b)|mængderabat|forudbetalingsrabat|returret|return\b))|(?=\b(?:uden|ingen|intet)\s+(?:(?:fragt|levering|leverings|forsendelse|forsendelses)(?:gebyr|omkostninger)|porto)\b)|(?=\bwithout\s+(?:shipping|delivery|freight|postage)\s+(?:charge|fee|cost)s?\b)|(?=无运费|不收运费|(?<!不)(?<!不含)(?<!享受)(?<!享有)(?<!提供)(?<!支持)(?<!无)(?<!没)(?<!没有)(?<!未)(?:免运费|免邮|免配送费|免费配送|免费送货|包邮))|并且|但|而|并|且)""",
            RegexOption.IGNORE_CASE
        )
        private val commercialInnerSplitRegex = Regex(
            """(?:\b(?:og|and)\b|以及|[和及与、])""",
            RegexOption.IGNORE_CASE
        )
        private val srcServiceFeeNounRegex = Regex(
            """(?iu)\b(?:(?!gebyrfri\w*)gebyr\w*|tillæg\w*|ekstra(?:gebyr|omkostning|betaling|tillæg|afgift|pris)\w*|ekstra\s+(?:gebyr|omkostning|betaling|tillæg|afgift|pris)\w*|servicegebyr\w*|depositum|garanti\w*|oprettelsesgebyr\w*|installationsgebyr\w*|vedligeholdelsesgebyr\w*|medlemsgebyr\w*|abonnementsgebyr\w*|afbestillingsgebyr\w*|toldgebyr\w*|efterbetaling\w*|merbetaling\w*|surcharge|service\s+(?:fee|charge)|handling\s+fee|extra\s+(?:fee|charge)|additional\s+(?:fee|charge)|installation\s+fee|maintenance\s+fee|membership\s+fee|subscription\s+fee|setup\s+fee|cancellation\s+fee|registration\s+fee|customs\s+fee|security\s+deposit|deposit|penalty)\b"""
        )
        private val tgtServiceFeeNounRegex = Regex(
            """(?iu)(?:附加费|额外费用|额外收费|手续费|服务费|管理费|包装费|保证金|押金|安装费|维护费|保养费|会员费|订阅费|开户费|注册费|取消费|改签费|清关费|违约金|滞纳金|\b(?:extra\s+(?:fee|charge)|additional\s+(?:fee|charge)|surcharge|service\s+(?:fee|charge)|handling\s+fee|installation\s+fee|maintenance\s+fee|membership\s+fee|subscription\s+fee|setup\s+fee|cancellation\s+fee|registration\s+fee|customs\s+fee|security\s+deposit|deposit|penalty)\b)"""
        )
        private val commercialFeeCategories: List<Triple<String, Regex, Regex>> = listOf(
            Triple(
                "tax",
                Regex("""(?iu)(?:\b(?:moms\w*|skat\w*|afgift\w*|told(?!gebyr)\w*|vat|tax|duty|tariff)\b|税)"""),
                Regex("""(?iu)(?:不含税|含税|免税|税费|税金|增值税|消费税|关税|(?<![免含])税(?![务務局号號])|\b(?:vat|tax|duty|tariff)\b)""")
            ),
            Triple(
                "returns",
                Regex("""(?iu)(?:\b(?:(?:gratis|fri)\s+(?:retur(?:ret|retten|nering)?|tilbagelevering)|(?:uden|ikke|ingen)\s+(?:gratis|fri)\s+(?:retur(?:ret|retten|nering)?|returner\w*)|(?:free|complimentary)\s+returns?|(?:without|no|not|exclud(?:es?|ing|ed))\s+(?:free|complimentary)\s+returns?)\b|免费退货|免退货|不免退货|不(?:享受|享有)(?:免|免费)?退货|不含免(?:费)?退货)"""),
                Regex("""(?iu)(?:免费退货|免退货|不免退货|不(?:享受|享有)(?:免|免费)?退货|不含免(?:费)?退货|无免费?退货|不免费退货|\b(?:(?:free|complimentary)\s+returns?|(?:without|no|not|exclud(?:es?|ing|ed))\s+(?:free|complimentary)\s+returns?)\b)""")
            ),
            Triple(
                "shipping",
                Regex("""(?iu)(?:\b(?:fragtfri\w*|fragt\w*|porto\w*|levering\w*|forsendelse\w*|(?:sendes|leveres)\s+gratis|shipping|delivery|postage|freight|ships?\s+(?:for\s+)?free)\b|运费|邮费|送货|配送|快递|递送|包邮|免运费|免邮|免费配送|免费送货|无运费|不收运费|免配送费)"""),
                Regex("""(?iu)(?:运费|邮费|配送费|送货费|送货|配送|快递|递送|包邮|免运费|免邮|含运费|不含运费|免费配送|免费送货|无运费|不收运费|免配送费|\b(?:shipping|delivery|postage|freight|ships?\s+(?:for\s+)?free)\b)""")
            ),
            Triple(
                "discount",
                Regex("""(?iu)(?:\b(?:\p{L}*rabat\w*|discount|rebate)\b|折扣|打折|减免|优惠)"""),
                Regex("""(?iu)(?:折扣|打折|减免|优惠|返现|\b(?:discount|rebate)\b)""")
            ),
            Triple(
                "tip",
                Regex("""(?iu)(?:\b(?:drikkepenge|tip|gratuity)\b|小费)"""),
                Regex("""(?iu)(?:小费|\b(?:tip|gratuity)\b)""")
            ),
            Triple(
                "breakfast",
                Regex("""(?iu)(?:\b(?:morgenmad\w*|breakfast)\b|早餐)"""),
                Regex("""(?iu)(?:早餐|\bbreakfast\b)""")
            ),
            Triple(
                "insurance",
                Regex("""(?iu)(?:\b(?:forsikring\w*|insurance)\b|保险费?|保费)"""),
                Regex("""(?iu)(?:保险费?|保费|\binsurance\b)""")
            ),
            Triple(
                "service_or_extra_fee",
                Regex("""(?iu)(?:\b(?:(?!gebyrfri\w*)gebyr\w*|tillæg\w*|ekstra(?:gebyr|omkostning|betaling|tillæg|afgift|pris)\w*|ekstra\s+(?:gebyr|omkostning|betaling|tillæg|afgift|pris)\w*|servicegebyr\w*|depositum|garanti\w*|oprettelsesgebyr\w*|installationsgebyr\w*|vedligeholdelsesgebyr\w*|medlemsgebyr\w*|abonnementsgebyr\w*|afbestillingsgebyr\w*|toldgebyr\w*|efterbetaling\w*|merbetaling\w*|surcharge|service\s+fee|handling\s+fee|extra\s+(?:fee|charge)|additional\s+(?:fee|charge)|installation\s+fee|maintenance\s+fee|membership\s+fee|subscription\s+fee|setup\s+fee|cancellation\s+fee|registration\s+fee|customs\s+fee|security\s+deposit|deposit|penalty)\b|另收|加收|附加费|服务费|手续费|保证金|押金|安装费|维护费|保养费|会员费|订阅费|开户费|注册费|取消费|改签费|清关费|补交|补缴)"""),
                Regex("""(?iu)(?:另收|加收|再收|额外收|另付|加付|多收|再付|补交|补缴|加价|另加|附加费|额外费用|额外收费|手续费|服务费|管理费|包装费|保证金|押金|安装费|维护费|保养费|会员费|订阅费|开户费|注册费|取消费|改签费|清关费|违约金|滞纳金|\b(?:extra\s+(?:fee|charge)|additional\s+(?:fee|charge)|surcharge|service\s+(?:fee|charge)|handling\s+fee|installation\s+fee|maintenance\s+fee|membership\s+fee|subscription\s+fee|setup\s+fee|cancellation\s+fee|registration\s+fee|customs\s+fee|security\s+deposit|deposit|penalty)\b)""")
            )
        )
        private val srcIncludedCueRegex = Regex(
            """(?iu)(?:\b(?:inkl\.?|inkluderet|inklusive|med\s+moms|med\s+fragt|included|inclusive|including|incl\.?|all-inclusive)\b|(?<![不未])(?:已含|含在总价|包含|包括|内含|含税|含运费|含邮|含配送|含服务费|含手续费|含早餐|含保险|含保费))"""
        )
        private val tgtIncludedCueRegex = Regex(
            """(?iu)(?:(?<![不未])(?:已含|已包|含在总价|包含|包括|内含|税后)|(?<![不未包])含(?:(?:增值|消费|关)?税|运费|邮|配送|服务费|手续费|早餐|保险费?|保费|保证金|押金|安装费|维护费|保养费|会员费|订阅费|开户费|注册费|取消费|改签费|清关费|\s*(?:\d+(?:[.,]\d+)?\s*(?:%|％)|百分之))|\b(?:shipping\s+included|tax\s+included|all-inclusive|included|inclusive|including|incl\.?)\b)"""
        )
        private val srcExcludedCueRegex = Regex(
            """(?iu)(?:\b(?:ekskl\.?|eksklusiv\w*|ekskluderet|uden\s+(?:moms|fragt(?!gebyr|omkostninger)|levering(?!s?(?:gebyr|omkostninger))|forsendelse(?!s?(?:gebyr|omkostninger))|porto\b|depositum\b)|ikke\s+(?:inkl\w*|omfattet|medregnet)|excl\.?|exclu(?:des?|ded|sive|ding)|not\s+includ\w*|plus\s+(?:tax|shipping|fragt|moms))\b|不含增值税|不包含增值税|不计增值税|不含税|未含税|未含增值税|税前|另计增值税|不含|不包含|不包括|未含|未包含|未包括|另计|另算)"""
        )
        private val tgtExcludedCueRegex = Regex(
            """(?iu)(?:不含增值税|不包含增值税|不计增值税|不含税|未含税|未含增值税|税前|另计增值税|不含|不包含|不包括|未含|未包含|未包括|另计|另算|\b(?:excl\.?|exclu(?:des?|ded|sive|ding)|not\s+includ\w*|without\s+(?:vat|tax|moms|(?:shipping|delivery)(?!\s+(?:charge|fee|cost)s?\b))|w/o(?:\s+(?:vat|tax|moms|shipping|delivery))?|plus\s+(?:tax|shipping|fragt|moms))\b)"""
        )
        private val srcFreeCueRegex = Regex(
            """(?iu)(?:\b(?:fragtfri\w*|gratis\s+(?:fragt|levering|porto|forsendelse|retur(?:ret|retten|nering)?|tilbagelevering)|fri\s+(?:fragt|levering|porto|forsendelse|retur(?:ret|retten|nering)?|tilbagelevering)|(?:uden|ingen|intet)\s+(?:(?:fragt|levering|leverings|forsendelse|forsendelses)(?:gebyr|omkostninger)|porto)|sendes\s+gratis|gratis|free\s+(?:delivery|shipping|postage|freight|returns?)|complimentary\s+(?:delivery|shipping|postage|freight|returns?)|ships?\s+(?:for\s+)?free|(?:no|zero|without)\s+(?:shipping|delivery|freight|postage)\s+(?:charge|fee|cost)s?|free\s+of\s+charge)\b|免费(?:配送|送货|退货|退换货?)?|全免|包邮|免运费|免邮|无运费|不收运费|免配送费|免退货)"""
        )
        private val tgtFreeCueRegex = Regex(
            """(?iu)(?:免费(?:配送|送货|退货|退换货?)?|全免|包邮|免运费|免邮|无运费|不收运费|免配送费|免退货|\b(?:free\s+(?:delivery|shipping|postage|freight|returns?)|complimentary\s+(?:delivery|shipping|postage|freight|returns?)|ships?\s+(?:for\s+)?free|(?:no|zero|without)\s+(?:shipping|delivery|freight|postage)\s+(?:charge|fee|cost)s?|free\s+of\s+charge)\b)"""
        )
        private val excludedPlusPhraseRegex = Regex(
            """(?iu)\bplus\s+(?:tax|shipping|fragt|moms)\b"""
        )
        private val tierPlusPhraseRegex = Regex(
            """(?iu)(?<![\p{L}\p{N}_])(?:(?:pakke|plan|model|option|type|niveau|tier|variant|løsning|abonnement|package|bundle)[\s\u00A0\-]+plus|plus[\s\u00A0\-]+(?:pakke|plan|model|tier|version|edition|package|bundle|abonnement|koster|costs?))(?![\p{L}\p{N}_])"""
        )
        private val srcExtraChargeCueRegex = Regex(
            """(?iu)(?:另收|加收|再收|额外收|另付|加付|多收|再付|补交|补缴|加价|另加|附加费|额外费用|额外收费|\bplus\s+|\b(?:skal\s+betales?\s+(?:ekstra|separat)|betales?\s+separat|kommer\s+oveni|paid\s+separately|charged\s+separately|billed\s+separately|payable\s+separately|paid\s+extra|charged\s+extra|must\s+be\s+paid\s+(?:extra|separately)|extra\s+charge|additional\s+charge)\b)"""
        )
        private val tgtExtraChargeCueRegex = Regex(
            """(?iu)(?:另收|加收|再收|额外收|另付|加付|多收|再付|补交|补缴|加价|另加|另外支付|另行支付|额外支付|需要支付|须支付|需另付|另需支付|另需付|另行缴纳|额外缴纳|需要缴纳|单独收费|另行收费|(?<!不收取任何)(?<!不收取)(?<!不收)(?<!无)(?<!没有)(?<!免)(?:附加费|额外费用|额外收费)|需额外支付|需另行支付|另行收取|单独收取|\bplus\s+|\b(?:paid\s+separately|charged\s+separately|billed\s+separately|payable\s+separately|paid\s+extra|charged\s+extra|must\s+be\s+paid\s+(?:extra|separately)|extra\s+charge|additional\s+charge)\b)"""
        )
        private val zhSubjectCodeMap = mapOf(
            "甲" to "A", "乙" to "B", "丙" to "C", "丁" to "D",
            "一" to "1", "二" to "2", "三" to "3", "四" to "4", "五" to "5",
            "六" to "6", "七" to "7", "八" to "8", "九" to "9", "十" to "10"
        )
        private val namedTierRules: List<Pair<Regex, String>> = listOf(
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:(?:basis|grund)(?:plan|pakke|niveau|abonnement|medlemskab|model|version)?|basic(?:\s+(?:plan|tier|level|package|model|version|edition))?)(?![\p{L}\p{N}_])|(?:基础|基本)(?:版|订阅|套餐|方案|档|包)""") to "TIER:BASIC",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:standard(?:plan|pakke|niveau|abonnement|medlemskab|model|version)|standard(?![\s\u00A0]+(?:fragt|levering|porto|shipping|delivery|moms|tax|vat|gebyr|fee|vilkår|terms)))(?![\p{L}\p{N}_])|标准(?:版|订阅|套餐|方案|档|包)""") to "TIER:STANDARD",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:pro(?:plan|pakke|niveau|abonnement|medlemskab|model|version)?|professional)(?![\p{L}\p{N}_])|专业(?:版|订阅|套餐|方案|档|包)""") to "TIER:PRO",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:plus(?:plan|pakke|niveau|abonnement|medlemskab|model|version)|(?:pakke|plan|model|option|type|niveau|tier|variant|løsning|abonnement|package|bundle)[\s\u00A0\-]+plus|plus[\s\u00A0\-]+(?:pakke|plan|model|tier|version|edition|package|bundle|abonnement|koster|costs?))(?![\p{L}\p{N}_])|增强(?:版|订阅|套餐|方案|档|包)""") to "TIER:PLUS",
            Regex("""(?iu)(?<![\p{L}\p{N}_])premium(?:plan|pakke|niveau|abonnement|medlemskab|model|version)?(?![\p{L}\p{N}_])|(?:高级|旗舰)(?:版|订阅|套餐|方案|档|包)""") to "TIER:PREMIUM",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:top(?:plan|pakke|niveau|abonnement|medlemskab|model|version)|top[\s\u00A0\-]+(?:tier|plan|level|package|model|version|edition))(?![\p{L}\p{N}_])|顶级(?:版|订阅|套餐|方案|档|包)""") to "TIER:TOP",
            Regex("""(?iu)(?<![\p{L}\p{N}_])enterprise(?:plan|pakke|niveau|abonnement|medlemskab|model|version)?(?![\p{L}\p{N}_])|企业(?:版|订阅|套餐|方案|档|包)""") to "TIER:ENTERPRISE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:erhvervs?(?:plan|pakke|niveau|abonnement|medlemskab|model|version)|business[\s\u00A0\-]+(?:tier|plan|level|package|model|version|edition))(?![\p{L}\p{N}_])|商务(?:版|订阅|套餐|方案|档|包)""") to "TIER:BUSINESS",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:privat(?:plan|pakke|niveau|abonnement|medlemskab|model|version)|(?:private|personal)[\s\u00A0\-]+(?:tier|plan|level|package|model|version|edition))(?![\p{L}\p{N}_])|(?:个人|私人)(?:版|订阅|套餐|方案|档|包)""") to "TIER:PRIVATE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])mini(?![\p{L}\p{N}_])|迷你(?:版|订阅|套餐|方案|档|包)""") to "TIER:MINI",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:start(?:plan|pakke|niveau|abonnement|medlemskab|model|version)|(?:pakke|plan|model|option|type|niveau|tier|variant|løsning|abonnement|package|bundle)[\s\u00A0\-]+start|starter(?:\s+(?:plan|tier|level|package|model|version|edition))?|start(?=[\s\u00A0\-]+(?:pakke|plan|model|tier|version|edition|package|koster|costs?)(?![\p{L}\p{N}_])))(?![\p{L}\p{N}_])|入门(?:版|订阅|套餐|方案|档|包)""") to "TIER:STARTER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])bronze(?![\p{L}\p{N}_])|青铜(?:档|版)?""") to "TIER:BRONZE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:sølv|silver)(?![\p{L}\p{N}_])|白银(?:档|版)?|银档""") to "TIER:SILVER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:guld|gold)(?![\p{L}\p{N}_])|黄金(?:档|版)?|金档""") to "TIER:GOLD",
            Regex("""(?iu)(?<![\p{L}\p{N}_])platin(?:um)?(?![\p{L}\p{N}_])|白金(?:档|版)?|铂金(?:档|版)?""") to "TIER:PLATINUM"
        )
        private val latinPkgLabelRegex = Regex(
            """(?iu)(?<![\p{L}\p{N}_])(?:pakke|plan|model|option|type|niveau|tier|variant|løsning|abonnement|tilbud|package|bundle)[\s\u00A0\-]+([A-Za-z0-9]{1,6}|[一二三四五六七八九十甲乙丙丁])(?![A-Za-z0-9])"""
        )
        private val zhPkgLabelRegex = Regex(
            """(?iu)(?:套餐|方案|型号|版本|选项|档位|级别|计划)[\s\u00A0\-]*([A-Za-z](?=[0-9]+(?:[.,][0-9]{1,2})?[\s\u00A0]*(?:kr\.?|dkk|eur|usd|gbp|sek|nok|kroner?|øre|ore|%|％|procent\b|percent\b|克朗|元|美元|欧元|歐元|英镑|英鎊|欧尔|奥尔|欧分|美分|块钱|塊錢))|[A-Za-z][0-9]{0,3}(?![A-Za-z0-9])|[0-9]{1,3}[A-Za-z]?(?![A-Za-z0-9])|[一二三四五六七八九十甲乙丙丁](?![A-Za-z0-9]))"""
        )
        private val codeUnitSuffixRegex = Regex(
            """(?iu)^[\s\u00A0]*(?:kr\.?|dkk|eur|usd|gbp|sek|nok|kroner?|øre|ore|%|％|procent\b|percent\b|克朗|元|美元|欧元|英镑)"""
        )
        private val romanNumeralRegex = Regex("""^(?:II|III|IV|VI|VII|VIII|IX)$""")
        private val pkgStopWords = setOf(
            "er", "og", "i", "en", "et", "af", "til", "med", "på", "om", "fra", "for", "som", "der", "har",
            "kan", "vil", "skal", "eller", "men", "ikke", "ved", "den", "det", "de", "at", "av", "ud",
            "is", "of", "in", "or", "an", "by", "on", "to", "the", "and", "per", "with", "from",
            "koster", "costs", "cost", "pris", "price", "inkl", "ekskl", "incl", "excl", "plus", "gratis", "free",
            "basis", "basic", "standard", "pro", "professional", "premium", "enterprise", "mini", "starter", "start",
            "dk", "eu", "us", "ok"
        )
        private val pricingUnitRules: List<Pair<Regex, String>> = listOf(
            Regex("""(?iu)(?:\bpr\.?\s*person\b|\bper\s+person\b|每人|每位|按人)""") to "UNIT:PER_PERSON",
            Regex("""(?iu)(?:\bpr\.?\s*gruppe\b|\bper\s+group\b|每组|每团|按组)""") to "UNIT:PER_GROUP",
            Regex("""(?iu)(?:\bpr\.?\s*(?:stk\.?|styk|stykke|æg)(?![\p{L}\p{N}_])|\bstykket\b|\bper\s+(?:piece|item|unit|each|egg)\b|\beach\b|每(?:件|个|支|只|把|台|辆|块|条|根|碗|杯|颗|粒|片|枚|本|册|盘|席|座|课|道)|按(?:件|个|支|只|把|台|辆|块|条|根|碗|杯|颗|粒|片|枚|本|册|盘|席|座|课|道))""") to "UNIT:PER_UNIT",
            Regex("""(?iu)(?:\bpr\.?\s*hold\b|\bper\s+team\b|每队)""") to "UNIT:PER_TEAM",
            Regex("""(?iu)(?:\bpr\.?\s*(?:kubikmeter|m3|m³)\b|\bper\s+(?:cubic\s+met(?:er|re)s?|m3|m³)\b|立方米)""") to "UNIT:PER_CUBIC_METER",
            Regex("""(?iu)(?:\bpr\.?\s*(?:kvadratmeter|m2|m²|sqm)\b|\bper\s+(?:square\s+met(?:er|re)s?|m2|m²|sqm)\b|平方米)""") to "UNIT:PER_SQUARE_METER",
            Regex("""(?iu)(?:\bpr\.?\s*(?<!kubik|kvadrat|kilo)(?:meter|m)(?![\p{L}\p{N}_])|\bper\s+(?<!cubic\s|square\s)(?:met(?:er|re)s?|m)(?![\p{L}\p{N}_])|每米)""") to "UNIT:PER_METER",
            Regex("""(?iu)(?:\bpr\.?\s*(?:kilo(?:gram)?s?|kg)\b|\bper\s+(?:kilo(?:gram)?s?|kg)\b|每(?:公斤|千克)|按(?:公斤|千克)|公斤)""") to "UNIT:PER_KG",
            Regex("""(?iu)(?:\bpr\.?\s*(?:gram|g)(?![\p{L}\p{N}_])|\bper\s+(?:grams?|g)(?![\p{L}\p{N}_])|每克|按克)""") to "UNIT:PER_GRAM",
            Regex("""(?iu)(?:\bpr\.?\s*tons?\b|\bper\s+tons?\b|每吨|按吨)""") to "UNIT:PER_TON",
            Regex("""(?iu)(?:\bpr\.?\s*(?:lit(?:er|re)s?|l)(?![\p{L}\p{N}_])|\bper\s+(?:lit(?:er|re)s?|l)(?![\p{L}\p{N}_])|每升)""") to "UNIT:PER_LITER",
            Regex("""(?iu)(?:\bpr\.?\s*(?:kilomet(?:er|re)s?|km)\b|\bper\s+(?:kilomet(?:er|re)s?|km)\b|每公里|每千米)""") to "UNIT:PER_KM",
            Regex("""(?iu)(?:\bpr\.?\s*besøg\b|\bper\s+visits?\b|每次上门|每上门|每次)""") to "UNIT:PER_VISIT",
            Regex("""(?iu)(?:\bpr\.?\s*flaske[rn]?\b|\bper\s+bottles?\b|每瓶|按瓶)""") to "UNIT:PER_BOTTLE",
            Regex("""(?iu)(?:\bpr\.?\s*(?:kasse[rn]?|æske[rn]?)\b|\bper\s+(?:box(?:es)?|cartons?|crates?)\b|每(?:箱|盒)|按(?:箱|盒))""") to "UNIT:PER_BOX",
            Regex("""(?iu)(?:\bpr\.?\s*(?:pose[rn]?|sæk(?:ke)?)\b|\bper\s+(?:bags?|sacks?)\b|每袋|按袋)""") to "UNIT:PER_BAG",
            Regex("""(?iu)(?:\bpr\.?\s*dåse[rn]?\b|\bper\s+(?:cans?|tins?)\b|每听|按听)""") to "UNIT:PER_CAN",
            Regex("""(?iu)(?:\bpr\.?\s*pakke[rn]?\b|\bper\s+(?:packs?|packages?|packets?)\b|每包|按包)""") to "UNIT:PER_PACK",
            Regex("""(?iu)(?:\bpr\.?\s*rulle[rn]?\b|\bper\s+rolls?\b|每卷|按卷)""") to "UNIT:PER_ROLL",
            Regex("""(?iu)(?:\bpr\.?\s*sæt\b|\bper\s+sets?\b|每套|按套)""") to "UNIT:PER_SET",
            Regex("""(?iu)(?:\bpr\.?\s*par\b|\bper\s+pairs?\b|每(?:双|对)|按(?:双|对))""") to "UNIT:PER_PAIR",
            Regex("""(?iu)(?:\bpr\.?\s*palle[rn]?\b|\bper\s+pallets?\b|每托盘|按托盘)""") to "UNIT:PER_PALLET",
            Regex("""(?iu)(?:\bpr\.?\s*spand[e]?\b|\bper\s+buckets?\b|每桶|按桶)""") to "UNIT:PER_BUCKET",
            Regex("""(?iu)(?:\bpr\.?\s*glas\b|\bper\s+jars?\b|每玻璃瓶|按玻璃瓶|每罐|按罐)""") to "UNIT:PER_JAR",
            Regex("""(?iu)(?:\bpr\.?\s*tube[rn]?\b|\bper\s+tubes?\b|每管|按管)""") to "UNIT:PER_TUBE",
            Regex("""(?iu)(?:\bpr\.?\s*billet\w*\b|\bhver\s+billet\w*\b|\bper\s+tickets?\b|每张票|按张票|票[^。；;\n]{0,4}每张|票[^。；;\n]{0,4}按张)""") to "UNIT:PER_TICKET",
            Regex("""(?iu)(?:\bpr\.?\s*ark\b|\bper\s+sheets?\b|(?<!票)(?:每张|按张)(?!票))""") to "UNIT:PER_SHEET",
            Regex("""(?iu)(?:\bpr\.?\s*portion(?:er)?\b|\bper\s+(?:portions?|servings?)\b|每份|按份)""") to "UNIT:PER_PORTION"
        )
        private val billingPeriodRules: List<Pair<Regex, String>> = listOf(
            Regex("""(?iu)(?:\bpr\.?\s*kvartal\b|\bom\s+kvartalet\b|\bkvartalsvis\w*\b|\bper\s+quarter\b|\bquarterly\b|每季度|按季|季度)""") to "PERIOD:QUARTERLY",
            Regex("""(?iu)(?:\bpr\.?\s*måned\b|\bom\s+måneden\b|\bmånedlig\w*\b|\bper\s+month\b|\bmonthly\b|每月|月费|月租(?:金)?|按月)""") to "PERIOD:MONTHLY",
            Regex("""(?iu)(?:\bpr\.?\s*år\b|\bom\s+året\b|\bårlig\w*\b|\bper\s+year\b|\byearly\b|\bannual\w*\b|每年|年费|年租(?:金)?|按年)""") to "PERIOD:YEARLY",
            Regex("""(?iu)(?:\bpr\.?\s*uge\b|\bom\s+ugen\b|\bugentlig\w*\b|\bper\s+week\b|\bweekly\b|每周|周租(?:金)?|按周)""") to "PERIOD:WEEKLY",
            Regex("""(?iu)(?:\bpr\.?\s*(?:dag|døgn)\b|\bom\s+(?:dagen|døgnet)\b|\bdaglig\w*\b|\bper\s+(?:day|24\s*hours?)\b|\bdaily\b|每天|每日|日租(?:金)?|按天|按日|每\s*24\s*小时|每二十四小时)""") to "PERIOD:DAILY",
            Regex("""(?iu)(?:\bpr\.?\s*(?:påbegyndt\s+)?time\b|\bi\s+timen\b|\bper\s+hour\b|\bhourly\b|每小时|按小时)""") to "PERIOD:HOURLY"
        )
        private val demographicRules: List<Pair<Regex, String>> = listOf(
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:voksne?|adults?)(?![\p{L}\p{N}_])|成人|成年人""") to "GROUP:ADULT",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:børn\w*|barn\w*|child(?:ren)?)(?![\p{L}\p{N}_])|儿童|小孩""") to "GROUP:CHILD",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:studerende|students?)(?![\p{L}\p{N}_])|学生""") to "GROUP:STUDENT",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:pensionist\w*|senior\w*)(?![\p{L}\p{N}_])|老年人|老人|长者""") to "GROUP:SENIOR",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:medlem\w*|members?)(?![\p{L}\p{N}_])|会员""") to "GROUP:MEMBER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:gæst\w*|guests?)(?![\p{L}\p{N}_])|访客|来宾|客人|非会员""") to "GROUP:GUEST",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:unge|ungdom\w*|youths?|teens?)(?![\p{L}\p{N}_])|青年|青少年""") to "GROUP:YOUTH",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:familier?|families|family)(?![\p{L}\p{N}_])|家庭""") to "GROUP:FAMILY",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:virksomhed\w*|erhverv\w*|\p{L}*firma\w*|compan(?:y|ies)|business(?:es)?)(?![\p{L}\p{N}_])|企业|公司""") to "GROUP:COMPANY"
        )
        private val colorRules: List<Pair<Regex, String>> = listOf(
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:røde?|red)(?![\p{L}\p{N}_])|红色?""") to "COLOR:RED",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:blå|blue)(?![\p{L}\p{N}_])|蓝色|蓝(?![贻莓鲸])""") to "COLOR:BLUE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:grønne?|green)(?![\p{L}\p{N}_])|绿色|绿(?![色篱茶豆萝灯卡藻])""") to "COLOR:GREEN",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:sorte?|black)(?![\p{L}\p{N}_])|黑色?""") to "COLOR:BLACK",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:hvide?|white)(?![\p{L}\p{N}_])|白色?""") to "COLOR:WHITE"
        )
        private val locationRules: List<Pair<Regex, String>> = listOf(
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:aarhus|århus)(?![\p{L}\p{N}_])|奥胡斯""") to "LOC:AARHUS",
            Regex("""(?iu)(?<![\p{L}\p{N}_])odense(?![\p{L}\p{N}_])|欧登塞|奥登塞""") to "LOC:ODENSE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:københavn|copenhagen)(?![\p{L}\p{N}_])|哥本哈根""") to "LOC:COPENHAGEN",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:aalborg|ålborg)(?![\p{L}\p{N}_])|奥尔堡""") to "LOC:AALBORG",
            Regex("""(?iu)(?<![\p{L}\p{N}_])esbjerg(?![\p{L}\p{N}_])|埃斯比约""") to "LOC:ESBJERG"
        )
        // Case-sensitive payer detection strictly preceding a payment verb.
        private val namedPayerRegex = Regex(
            """(?<![\p{L}\p{N}_])([A-ZÆØÅ][a-zæøå]{1,20})\s*(?:betaler|pays?|支付|付)"""
        )
        private val payerStopWords = setOf(
            "prisen", "price", "pakke", "plan", "package", "bundle", "depositum", "deposit",
            "man", "vi", "de", "du", "han", "hun", "den", "det", "jeg",
            "we", "they", "you", "he", "she", "it",
            "voksne", "voksen", "børn", "barn", "adult", "adults", "child", "children",
            "studerende", "student", "students", "pensionist", "pensionister", "senior", "seniors", "seniorer", "senioren", "seniorerne",
            "kunde", "kunder", "kunden", "customer", "customers", "alle", "all",
            "deltager", "deltagere", "participant", "participants", "medlem", "medlemmer", "member", "members",
            "unge", "ungdom", "youth", "youths", "familie", "familier", "family", "families",
            "virksomhed", "virksomheden", "company", "firma", "firmaet", "organisation", "gæst", "gæster", "guest", "guests"
        )
        private val noRefundRegex = Regex(
            """(?iu)(?:\b(?:ikke\s+refunder\w*|ingen\s+refusion|non-?refundable|no\s+refund\w*)\b|不得退款|不可退款|不予退款|概不退换|不可取消|不得取消)"""
        )
        private val refundableRegex = Regex(
            """(?iu)(?:\b(?:refunder\w*|refundable)\b|可退款|可退还|支持退款)"""
        )
        private val directedFromDaRegex = Regex("""(?iu)(?<![\p{L}\p{N}_])fra[\s\u00A0]*$""")
        private val directedToDaRegex = Regex("""(?iu)^[\s\u00A0]*til[\s\u00A0]*$""")
        private val directedFromEnRegex = Regex("""(?iu)(?<![\p{L}\p{N}_])from[\s\u00A0]*$""")
        private val directedToEnRegex = Regex("""(?iu)^[\s\u00A0]*to[\s\u00A0]*$""")
        private val directedFromZhRegex = Regex("""从[\s\u00A0]*$""")
        private val directedToZhRegex = Regex("""^[\s\u00A0]*(?:改为|调整为|调整到|改到|变为|变成|调至|改至|变至)[\s\u00A0]*$""")
        private val bareFeeSubjectChangeRegex = Regex(
            """(?iu)^\s*gebyr(?:et|erne)?\s+(?:ændres|justeres|sættes|rettes|forhøjes|nedsættes|stiger|falder)\b"""
        )
        private val directionRules: List<Pair<Regex, String>> = listOf(
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:nord|north)(?![\p{L}\p{N}_])|北(?=模块|部|区|方|馆|门|翼|楼)""") to "DIR:NORTH",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:syd|south)(?![\p{L}\p{N}_])|南(?=模块|部|区|方|馆|门|翼|楼)""") to "DIR:SOUTH",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:øst|east)(?![\p{L}\p{N}_])|东(?=模块|部|区|方|馆|门|翼|楼)""") to "DIR:EAST",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:vest|west)(?![\p{L}\p{N}_])|西(?=模块|部|区|方|馆|门|翼|楼)""") to "DIR:WEST"
        )
        private val promoOfferRules: List<Pair<Regex, String>> = listOf(
            Regex("""(?iu)(?:\bkøb\s+(?:én|en|et|1)\s+få\s+(?:én|en|et|1)(?:\s+gratis)?\b|\b2\s+for\s+1\b|\bbuy\s+(?:one|1)\s+get\s+(?:one|1)(?:\s+free)?\b|\bbogo\b|买一送一|买1送1)""") to "PROMO:BOGO",
            Regex("""(?iu)(?:\bkøb\s+(?:to|2)\s+få\s+(?:én|en|et|1)(?:\s+gratis)?\b|\b3\s+for\s+2\b|\bbuy\s+(?:two|2)\s+get\s+(?:one|1)(?:\s+free)?\b|买二送一|买2送1)""") to "PROMO:B2G1",
            Regex("""(?iu)(?:\bkøb\s+\d+\s+få\s+\d+(?:\s+gratis)?\b|\bbuy\s+\d+\s+get\s+\d+(?:\s+free)?\b|买\d+送\d+|买赠|赠品|(?:附赠|附送|另赠|另送|免费送(?!货)|免费赠|赠送)(?!运费|邮费|送货|配送)|\btilgift\w*\b|\bgratis\s+gave\w*\b|\bmed\s+(?:en\s+|et\s+)?gratis\s+(?!(?:fragt|levering|porto|afbestilling|returnering\w*|returret\w*|retur|ombytning\w*|udskiftning\w*|reklamation\w*|bytte(?:ret|retten)?|reparation\w*)\b)\p{L}+|\b(?:comes?\s+with|includ(?:es?|ing)|plus|with)\s+(?:a\s+|an\s+|one\s+)?free\s+(?!(?:shipping|delivery|postage|freight|cancellation|returns?|exchange|replacement|repairs?|warranty|of\s+charge)\b)[a-z][a-z\s-]{1,30}|\bfree\s+gift\w*\b|\bbonus\s+item\w*\b|第二件半价|第二件免费)""") to "PROMO:OFFER"
        )
        private val refundBeforeDaRegex = Regex(
            """(?iu)(?:\b(?:indtil|op\s+til|senest|mindst|inden)\s+)?(\d+(?:[.,]\d+)?)\s*(time(?:r|n)?|dag(?:e|en)?|ug(?:e|er|en)|måned(?:er|en)?|mdr\.?)\s+(?:før|inden)\b"""
        )
        private val refundAfterRelDaRegex = Regex(
            """(?iu)(?:\b(?:indtil|op\s+til|senest|mindst)\s+)?(\d+(?:[.,]\d+)?)\s*(time(?:r|n)?|dag(?:e|en)?|ug(?:e|er|en)|måned(?:er|en)?|mdr\.?)\s+efter\b"""
        )
        private val refundBeforeEnRegex = Regex(
            """(?iu)(?:\b(?:until|up\s+to|at\s+least)\s+)?(\d+(?:[.,]\d+)?)\s*(hours?|hrs?|days?|weeks?|wks?|months?|mos?\.?)\s+(?:before|prior\s+to)\b"""
        )
        private val refundAfterRelEnRegex = Regex(
            """(?iu)(?:\b(?:until|up\s+to|at\s+least)\s+)?(\d+(?:[.,]\d+)?)\s*(hours?|hrs?|days?|weeks?|wks?|months?|mos?\.?)\s+after\b"""
        )
        private val refundBeforeZhRegex = Regex(
            """(?:(?:入住|抵达|到达|开始|出发|预约|活动|服务|使用|生效|签到|退房)?前|提前)\s*(\d+(?:[.,]\d+)?)\s*(?:个)?(小时|钟头|天|日|周|星期|礼拜|个月|月)|(\d+(?:[.,]\d+)?)\s*(?:个)?(小时|钟头|天|日|周|星期|礼拜|个月|月)\s*(?:以?前|之?前|前)"""
        )
        private val refundAfterRelZhRegex = Regex(
            """(?:(?:入住|抵达|到达|开始|出发|预约|活动|服务|使用|生效|签到|退房)?后)\s*(\d+(?:[.,]\d+)?)\s*(?:个)?(小时|钟头|天|日|周|星期|礼拜|个月|月)|(\d+(?:[.,]\d+)?)\s*(?:个)?(小时|钟头|天|日|周|星期|礼拜|个月|月)\s*(?:以?后|之?后|后)"""
        )
        private val refundWithinDaRegex = Regex(
            """(?iu)\b(?:inden(?:\s+for)?|i\s+løbet\s+af|op\s+til|indtil|senest)\s+(\d+(?:[.,]\d+)?)\s*(time(?:r|n)?|dag(?:e|en)?|ug(?:e|er|en)|måned(?:er|en)?|mdr\.?)\b"""
        )
        private val refundAfterDaRegex = Regex(
            """(?iu)\b(?:efter|tidligst\s+efter)\s+(\d+(?:[.,]\d+)?)\s*(time(?:r|n)?|dag(?:e|en)?|ug(?:e|er|en)|måned(?:er|en)?|mdr\.?)\b"""
        )
        private val refundWithinEnRegex = Regex(
            """(?iu)\b(?:within|up\s+to|until|in\s+less\s+than)\s+(\d+(?:[.,]\d+)?)\s*(hours?|hrs?|days?|weeks?|wks?|months?|mos?\.?)\b"""
        )
        private val refundAfterEnRegex = Regex(
            """(?iu)\b(?:after|more\s+than)\s+(\d+(?:[.,]\d+)?)\s*(hours?|hrs?|days?|weeks?|wks?|months?|mos?\.?)\b"""
        )
        private val refundWithinZhRegex = Regex(
            """(\d+(?:[.,]\d+)?)\s*(?:个)?(小时|钟头|天|日|周|星期|礼拜|个月|月)\s*(?:之?内|以?内)"""
        )
        private val refundAfterZhRegex = Regex(
            """(\d+(?:[.,]\d+)?)\s*(?:个)?(小时|钟头|天|日|周|星期|礼拜|个月|月)\s*(?:之?后|以?后|后)"""
        )
        private val returnPolicyCueRegex = Regex(
            """(?iu)(?:\b(?:returner\w*|returret\w*|tilbagelever\w*|return(?:s|ed|ing|able)?(?:\s+(?:policy|rights?|window))?)\b|退货|退换货?)"""
        )
        private val cancelPolicyCueRegex = Regex(
            """(?iu)(?:\b(?:afbestill\w*|aflys\w*|annuller\w*|cancel\w*)\b|取消)"""
        )
        private val contrastingItemRules: List<Pair<Regex, String>> = listOf(
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:(?:kaffemaskin|espressomaskin)\w*|(?:coffee|espresso)\s+(?:machines?|makers?))(?![\p{L}\p{N}_])|(?:意式)?咖啡机""") to "ITEM:COFFEE_MACHINE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:kaffekværn\p{L}*|coffee\s+grinders?)(?![\p{L}\p{N}_])|咖啡磨豆机|磨豆机""") to "ITEM:COFFEE_GRINDER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:kaffe\w*|coffee)(?![\p{L}\p{N}_])|咖啡""") to "ITEM:COFFEE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:kage\w*|cake)(?![\p{L}\p{N}_])|蛋糕""") to "ITEM:CAKE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:te(?:en|er)?|tea)(?![\p{L}\p{N}_])|茶""") to "ITEM:TEA",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:\p{L}*billet\w*|tickets?)(?![\p{L}\p{N}_])|门票|车票|(?<=[张买的单])票""") to "ITEM:TICKET",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:hotel\w*|hotels?)(?![\p{L}\p{N}_])|酒店|宾馆""") to "ITEM:HOTEL",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:værelse\w*|rooms?)(?![\p{L}\p{N}_])|房间|客房""") to "ITEM:ROOM",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:frokost\w*|lunch)(?![\p{L}\p{N}_])|午餐|午饭""") to "ITEM:LUNCH",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:middag\w*|dinner)(?![\p{L}\p{N}_])|晚餐|晚饭""") to "ITEM:DINNER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:morgenmad\w*|breakfast)(?![\p{L}\p{N}_])|早餐|早饭""") to "ITEM:BREAKFAST",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:kurs(?:us|et|er)\w*|courses?|(?<!carpentry\s)(?<!woodworking\s)(?<!metalworking\s)(?<!ceramic\s)(?<!pottery\s)(?<!repair\s)(?<!auto\s)(?<!service\s)(?<!craft\s)workshops?)(?![\p{L}\p{N}_])|课程|工作坊|研讨会""") to "ITEM:COURSE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:licens\w*|licenses?|licences?)(?![\p{L}\p{N}_])|许可(?:证)?""") to "ITEM:LICENSE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:\p{L}*(?:weekend|dags|uge|måneds|års)?(?:leje|udlej)\w*|rent\w*|rental\w*)(?![\p{L}\p{N}_])|租金|房租|出租|租赁|租借""") to "ITEM:RENT",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:rådgivning\w*|konsulent\w*|consult\w*|advisory)(?![\p{L}\p{N}_])|咨询|顾问""") to "ITEM:CONSULTING",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:deposit(?:um|et|er)?\w*|deposits?)(?![\p{L}\p{N}_])|押金|保证金""") to "ITEM:DEPOSIT",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:forsikring\w*|insurance)(?![\p{L}\p{N}_])|保险(?:费)?|保费""") to "ITEM:INSURANCE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:fragt\w*|freight|levering\w*|shipping|delivery)(?![\p{L}\p{N}_])|运费|配送费""") to "ITEM:SHIPPING",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:menu\w*|menus?)(?![\p{L}\p{N}_])|菜单""") to "ITEM:MENU",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:jakk(?:e|en|er|erne)?|jackets?)(?![\p{L}\p{N}_])|夹克|外套""") to "ITEM:JACKET",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:gummistøvl\w*|støvl(?:e|en|er|erne)?|boots?)(?![\p{L}\p{N}_])|雨鞋|雨靴|靴子""") to "ITEM:BOOTS",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:kontorstol\w*|office\s+chairs?)(?![\p{L}\p{N}_])|办公椅""") to "ITEM:OFFICE_CHAIR",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:skærmbeskytter\w*|screen\s+protectors?)(?![\p{L}\p{N}_])|屏幕保护膜|贴膜""") to "ITEM:SCREEN_PROTECTOR",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:skærmarm\w*|monitor\s+arms?)(?![\p{L}\p{N}_])|显示器支架|屏幕支架""") to "ITEM:MONITOR_ARM",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:skærm(?:e|en|erne)?|monitors?)(?![\p{L}\p{N}_])|显示器|屏幕(?!保护膜|贴膜|膜|支架)""") to "ITEM:MONITOR",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:værktøjssæt\w*|tool\s*(?:set|kit)s?)(?![\p{L}\p{N}_])|工具组|工具套装|工具箱""") to "ITEM:TOOL_SET",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:(?:bord|skrivebords?|gulv|loft|væg|nat|arbejds)?lamp(?:e|en|er|erne)?|(?:desk|table|floor|ceiling|wall|work)?\s*lamps?)(?![\p{L}\p{N}_])|台灯|灯具?""") to "ITEM:LAMP",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:borehammer\w*|borehamr\w*|kombihammer\w*|rotary\s+hammers?|sds(?:\s*(?:plus|max))?\s+hammers?)(?![\p{L}\p{N}_])|电锤|旋转锤|锤钻""") to "ITEM:ROTARY_HAMMER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:slagboremaskin\w*|slagbor(?:et|ene)?|impact\s+drills?|percussion\s+drills?|hammer\s+drills?)(?![\p{L}\p{N}_])|冲击钻|震动钻|振动钻""") to "ITEM:IMPACT_DRILL",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:(?:akku-?)?boremaskin\w*|(?:cordless\s+|electric\s+|power\s+|hand\s+)?drills?)(?![\p{L}\p{N}_])|(?:手)?电钻|手钻""") to "ITEM:DRILL",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:stamper(?:en|e|ne)?|coffee\s+tampers?|tampers?)(?![\p{L}\p{N}_])|压粉锤|咖啡锤""") to "ITEM:TAMPER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:(?:kløft|snedker|bænk|gummi)?hammer\w*|(?:kløft|snedker|bænk|gummi)?hamre(?:ne)?|(?:claw\s+|hand\s+|rubber\s+)?hammers?)(?![\p{L}\p{N}_])|(?<!压粉)(?<!咖啡)(?:普通|羊角|铁|木|橡胶|手)?锤子?""") to "ITEM:HAMMER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:(?:skrue|svensk|gaffel|ring|fast|top)nøgl\w*|(?:adjustable\s+|open-end\s+|ring\s+|socket\s+|box\s+)?(?:wrench(?:es)?|spanners?))(?![\p{L}\p{N}_])|(?:活动|开口|梅花|套筒|呆口|扭力|内六角|普通)?扳手""") to "ITEM:WRENCH",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:skruetrækker\w*|screwdrivers?)(?![\p{L}\p{N}_])|螺丝刀|改锥|起子""") to "ITEM:SCREWDRIVER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:vinkelsliber\w*|angle\s+grinders?)(?![\p{L}\p{N}_])|角磨机""") to "ITEM:ANGLE_GRINDER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:rundsav\w*|kædesav\w*|stiksav\w*|håndsav\w*|bajonetsav\w*|sav(?:e|en|er|erne)?|jigsaws?|handsaws?|hacksaws?|chainsaws?|reciprocating\s+saws?|saws?)(?![\p{L}\p{N}_])|电锯|曲线锯|手锯|往复锯|锯子?""") to "ITEM:SAW",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:høvl\w*|planers?)(?![\p{L}\p{N}_])|刨子?""") to "ITEM:PLANER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:stemmejern\w*|chisels?)(?![\p{L}\p{N}_])|凿子?""") to "ITEM:CHISEL",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:tang(?:en|ens|s)?|tænger\w*|pliers)(?![\p{L}\p{N}_])|钳子?""") to "ITEM:PLIERS",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:skrab(?:er|eren|erens|ere)?|scrapers?)(?![\p{L}\p{N}_])|刮刀""") to "ITEM:SCRAPER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:fil(?:en|ens|ene)|hand\s+files?|metal\s+files?)(?![\p{L}\p{N}_])|锉刀""") to "ITEM:FILE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:spart(?:el|len|ler)(?!mass)|putty\s+knives?|putty\s+knife)(?![\p{L}\p{N}_])|腻子刀|油灰刀""") to "ITEM:PUTTY_KNIFE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:pudsebræt\w*|plastering\s+floats?)(?![\p{L}\p{N}_])|抹子|抹泥板""") to "ITEM:FLOAT",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:rystepudser\w*|båndsliber\w*|slibemaskin\w*|orbital\s+sanders?|belt\s+sanders?|sanders?)(?![\p{L}\p{N}_])|平板砂光机|带式砂光机|砂光机""") to "ITEM:SANDER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:fugesprøjt\w*|caulk(?:ing)?\s+guns?)(?![\p{L}\p{N}_])|填缝枪""") to "ITEM:CAULK_GUN",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:affugter\w*|dehumidifiers?)(?![\p{L}\p{N}_])|除湿机""") to "ITEM:DEHUMIDIFIER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:byggelamp\w*|work\s+lights?)(?![\p{L}\p{N}_])|工作灯""") to "ITEM:WORK_LIGHT",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:stig(?:e|en|er|erne)?|ladders?)(?![\p{L}\p{N}_])|梯子?""") to "ITEM:LADDER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:printer\w*|printers?)(?![\p{L}\p{N}_])|打印机""") to "ITEM:PRINTER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:scanner\w*|scanners?)(?![\p{L}\p{N}_])|扫描仪""") to "ITEM:SCANNER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:fax(?:maskin\w*)?|fax\s+machines?)(?![\p{L}\p{N}_])|传真机""") to "ITEM:FAX_MACHINE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:tastatur\w*|keyboards?)(?![\p{L}\p{N}_])|键盘""") to "ITEM:KEYBOARD",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:bærbar\w*|laptops?)(?![\p{L}\p{N}_])|笔记本(?:电脑)?""") to "ITEM:LAPTOP",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:tablets?)(?![\p{L}\p{N}_])|平板电脑|平板(?![砂磨抛光锯剪板])""") to "ITEM:TABLET",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:projektor\w*|projectors?)(?![\p{L}\p{N}_])|投影仪""") to "ITEM:PROJECTOR",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:router\w*|routers?)(?![\p{L}\p{N}_])|路由器""") to "ITEM:ROUTER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:køleskab\w*|fridges?|refrigerators?)(?![\p{L}\p{N}_])|冰箱""") to "ITEM:FRIDGE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:opvaskemaskin\w*|dishwashers?)(?![\p{L}\p{N}_])|洗碗机""") to "ITEM:DISHWASHER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:vaskemaskin\w*|washing\s+machines?|(?<!pressure\s)(?<!high-pressure\s)(?<!power\s)(?<!flat\s)(?<!spring\s)(?<!lock\s)washers?)(?![\p{L}\p{N}_])|洗衣机""") to "ITEM:WASHING_MACHINE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:støvsuger\w*|vacuum(?:\s+cleaners?)?)(?![\p{L}\p{N}_])|吸尘器""") to "ITEM:VACUUM",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:mikro(?:bølge)?ovn\w*|microwaves?)(?![\p{L}\p{N}_])|微波炉""") to "ITEM:MICROWAVE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:luftrenser\w*|air\s+purifiers?)(?![\p{L}\p{N}_])|空气净化器""") to "ITEM:AIR_PURIFIER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:termostat\w*|thermostats?)(?![\p{L}\p{N}_])|温控器|恒温器""") to "ITEM:THERMOSTAT",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:cykelstativ\w*|bike\s+racks?|bicycle\s+racks?)(?![\p{L}\p{N}_])|自行车架""") to "ITEM:BIKE_RACK",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:solcelle(?:modul|panel)\w*|solar\s+(?:modules?|panels?))(?![\p{L}\p{N}_])|太阳能(?:组件|板)""") to "ITEM:SOLAR_MODULE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:batteripakk\w*|battery\s+packs?)(?![\p{L}\p{N}_])|电池组""") to "ITEM:BATTERY_PACK"
        )
        private val enMinorMoneyRegex = Regex(
            """(?iu)(${SIGN_PREFIX})?(?<![A-Za-z\u00C0-\u024F\p{N}.,])(${TARGET_MONEY_NUMBER})[ \t\u00A0]*(${EN_MINOR_UNIT})"""
        )

        private val daSuffixMoneyRegex = Regex(
            """(?iu)(${SIGN_PREFIX})?(?<![\p{L}\p{N}.,])(${DANISH_MONEY_NUMBER})(?:[ \t\u00A0]*(${DA_SCALE}))?[ \t\u00A0]*(${DA_CURRENCY})"""
        )
        private val daPrefixMoneyRegex = Regex(
            """(?iu)(${SIGN_BEFORE_CURRENCY})?(?<![\p{L}\p{N}_])(${DA_CURRENCY})[ \t\u00A0]*(${SIGN_AFTER_CURRENCY})?(${DANISH_MONEY_NUMBER})(?:[ \t\u00A0]*(${DA_SCALE}))?(?![\p{L}\p{N}_])"""
        )
        private val daCurrencyTokenRegex = Regex(
            """(?iu)(?<![\p{L}\p{N}_])(${DA_CURRENCY})"""
        )
        private val daWordTokenRegex = Regex("""[a-zæøåéA-ZÆØÅÉ]+(?:-[a-zæøåéA-ZÆØÅÉ]+)*""")

        private val zhSuffixMoneyRegex = Regex(
            """(?iu)(${SIGN_PREFIX})?(?:(?<![A-Za-z\u00C0-\u024F\p{N}.,])|(?<=[\u4E00-\u9FFF][A-Za-z]))(${TARGET_MONEY_NUMBER})(?:[ \t\u00A0]*(${ZH_SCALE}))?[ \t\u00A0]*(${ZH_CURRENCY})"""
        )
        private val zhPrefixMoneyRegex = Regex(
            """(?iu)(${SIGN_BEFORE_CURRENCY})?(?<![A-Za-z\u00C0-\u024F\p{N}_])(${ZH_CURRENCY})[ \t\u00A0]*(${SIGN_AFTER_CURRENCY})?(${TARGET_MONEY_NUMBER})(?:[ \t\u00A0]*(${ZH_SCALE}))?(?![A-Za-z\u00C0-\u024F\p{N}_])"""
        )

        private val enSuffixMoneyRegex = Regex(
            """(?iu)(${SIGN_PREFIX})?(?<![A-Za-z\u00C0-\u024F\p{N}.,])(${TARGET_MONEY_NUMBER})(?:[ \t\u00A0]*(${EN_SCALE}))?[ \t\u00A0]*(${EN_CURRENCY})"""
        )
        private val enPrefixMoneyRegex = Regex(
            """(?iu)(${SIGN_BEFORE_CURRENCY})?(?<![A-Za-z\u00C0-\u024F\p{N}_])(${EN_CURRENCY})[ \t\u00A0]*(${SIGN_AFTER_CURRENCY})?(${TARGET_MONEY_NUMBER})(?:[ \t\u00A0]*(${EN_SCALE}))?(?![A-Za-z\u00C0-\u024F\p{N}_])"""
        )

        private val trailingNegPrefixRegex = Regex("""(?iu)(?:^|(?<!\d))([-−]|minus|负)[ \t\u00A0]*$""")
        private val trailingNegCueWordRegex = Regex("""(?i)\b(?:is|was|are|be|price)$""")

        private fun zhDigitValue(ch: Char): Int? = when (ch) {
            '零', '〇' -> 0
            '一', '壹' -> 1
            '二', '两', '兩', '贰', '貳' -> 2
            '三', '叁', '參' -> 3
            '四', '肆' -> 4
            '五', '伍' -> 5
            '六', '陆', '陸' -> 6
            '七', '柒' -> 7
            '八', '捌' -> 8
            '九', '玖' -> 9
            else -> null
        }

        private fun zhSmallUnit(ch: Char): Long? = when (ch) {
            '十', '拾' -> 10L
            '百', '佰' -> 100L
            '千', '仟' -> 1000L
            else -> null
        }

        private fun zhLargeUnit(ch: Char): Long? = when (ch) {
            '万', '萬' -> 10_000L
            '亿', '億' -> 100_000_000L
            else -> null
        }

        internal fun parseChineseNumber(raw: String): BigDecimal? {
            val s = raw.trim()
            if (s.isEmpty()) return null
            val dotIdx = s.indexOfAny(charArrayOf('点', '點'))
            if (dotIdx >= 0) {
                if (s.indexOfAny(charArrayOf('点', '點'), dotIdx + 1) >= 0) return null
                val intPartStr = s.substring(0, dotIdx)
                val fracPartStr = s.substring(dotIdx + 1)
                if (intPartStr.isEmpty() || fracPartStr.isEmpty()) return null
                val intVal = parseChineseInteger(intPartStr) ?: return null
                val fracDigits = StringBuilder(fracPartStr.length)
                for (ch in fracPartStr) {
                    val d = zhDigitValue(ch) ?: return null
                    fracDigits.append(d)
                }
                val combined = "${intVal.toPlainString()}.$fracDigits"
                return combined.toBigDecimalOrNull()?.stripTrailingZeros()
            }
            return parseChineseInteger(s)
        }

        private fun parseChineseInteger(s: String): BigDecimal? {
            if (s.isEmpty()) return null
            var total = BigDecimal.ZERO
            var section = 0L
            var number = 0L
            var hasDigitOrUnit = false
            var lastUnit = 0L
            var seenZero = false
            for (ch in s) {
                val d = zhDigitValue(ch)
                if (d != null) {
                    hasDigitOrUnit = true
                    if (d == 0) {
                        seenZero = true
                        number = 0L
                    } else {
                        number = d.toLong()
                    }
                    continue
                }
                val su = zhSmallUnit(ch)
                if (su != null) {
                    hasDigitOrUnit = true
                    val factor = if (number == 0L && su == 10L && section == 0L && !seenZero) 1L else number
                    if (factor == 0L) return null
                    section += factor * su
                    number = 0L
                    lastUnit = su
                    seenZero = false
                    continue
                }
                val lu = zhLargeUnit(ch)
                if (lu != null) {
                    hasDigitOrUnit = true
                    section += number
                    if (section == 0L && total.compareTo(BigDecimal.ZERO) == 0) return null
                    total = if (section == 0L) {
                        total.multiply(BigDecimal.valueOf(lu))
                    } else {
                        total.add(BigDecimal.valueOf(section).multiply(BigDecimal.valueOf(lu)))
                    }
                    section = 0L
                    number = 0L
                    lastUnit = lu
                    seenZero = false
                    continue
                }
                return null
            }
            if (!hasDigitOrUnit) return null
            val tail = if (lastUnit >= 100L && !seenZero && number in 1L..9L) {
                number * (lastUnit / 10L)
            } else {
                number
            }
            return total.add(BigDecimal.valueOf(section + tail)).stripTrailingZeros()
        }

        private data class MinorUnitInfo(val defaultCurrency: String, val factor: BigDecimal)

        private fun normalizeMinorUnit(raw: String): MinorUnitInfo {
            val u = raw.trim().lowercase()
            return when (u) {
                "øre", "ore", "欧尔", "奥尔" -> MinorUnitInfo("DKK", BigDecimal("0.01"))
                "欧分", "eurocent", "eurocents" -> MinorUnitInfo("EUR", BigDecimal("0.01"))
                "美分" -> MinorUnitInfo("USD", BigDecimal("0.01"))
                "分" -> MinorUnitInfo("CNY", BigDecimal("0.01"))
                "角", "毛" -> MinorUnitInfo("CNY", BigDecimal("0.1"))
                "cent", "cents" -> MinorUnitInfo("USD", BigDecimal("0.01"))
                "pence", "便士" -> MinorUnitInfo("GBP", BigDecimal("0.01"))
                else -> MinorUnitInfo("DKK", BigDecimal("0.01"))
            }
        }

        private fun minorCompatibleWithMajor(majorCurrency: String, minorUnitRaw: String): Boolean {
            val u = minorUnitRaw.trim().lowercase()
            return when (u) {
                "øre", "ore", "欧尔", "奥尔" -> majorCurrency in setOf("DKK", "SEK", "NOK", "ISK")
                "分", "角", "毛" -> majorCurrency == "CNY"
                "欧分", "eurocent", "eurocents" -> majorCurrency == "EUR"
                "美分" -> majorCurrency == "USD"
                "cent", "cents" -> majorCurrency in setOf("USD", "EUR", "CAD", "AUD", "NZD", "SGD", "HKD")
                "pence", "便士" -> majorCurrency == "GBP"
                else -> false
            }
        }

        private data class RawMinorSpan(
            val start: Int,
            val end: Int,
            val rawValue: BigDecimal,
            val unitRaw: String,
            val info: MinorUnitInfo,
            val negative: Boolean
        )

        private val compoundGapRegex = Regex("""(?iu)^[ \t\u00A0]*(?:og[ \t\u00A0]+)?$""")

        private fun mergeMajorAndMinor(
            majors: List<SpanMoneyMention>,
            minors: List<RawMinorSpan>,
            text: String
        ): List<SpanMoneyMention> {
            val acceptedMajors = selectNonOverlappingSpans(majors).toMutableList()
            val consumedMinors = mutableSetOf<Int>()
            for (i in acceptedMajors.indices) {
                var current = acceptedMajors[i]
                while (true) {
                    val nextIdx = minors.indices.firstOrNull { idx ->
                        idx !in consumedMinors &&
                            minors[idx].start >= current.end &&
                            compoundGapRegex.matches(text.substring(current.end, minors[idx].start)) &&
                            minorCompatibleWithMajor(current.mention.currency, minors[idx].unitRaw)
                    } ?: break
                    val minor = minors[nextIdx]
                    consumedMinors.add(nextIdx)
                    val delta = minor.rawValue.multiply(minor.info.factor)
                    val combined = if (current.mention.value.signum() < 0) {
                        current.mention.value.subtract(delta)
                    } else {
                        current.mention.value.add(delta)
                    }.stripTrailingZeros()
                    current = SpanMoneyMention(
                        start = current.start,
                        end = minor.end,
                        mention = current.mention.copy(value = combined)
                    )
                }
                acceptedMajors[i] = current
            }
            val result = mutableListOf<SpanMoneyMention>()
            result.addAll(acceptedMajors)
            for (idx in minors.indices) {
                if (idx in consumedMinors) continue
                val minor = minors[idx]
                if (acceptedMajors.any { minor.start < it.end && minor.end > it.start }) continue
                val u = minor.unitRaw.trim().lowercase()
                if (u == "分" || u == "角" || u == "毛") continue
                val value = minor.rawValue.multiply(minor.info.factor)
                    .let { if (minor.negative) it.negate() else it }
                    .stripTrailingZeros()
                result.add(
                    SpanMoneyMention(
                        start = minor.start,
                        end = minor.end,
                        mention = MoneyMention(value, minor.info.defaultCurrency, minor.start)
                    )
                )
            }
            return selectNonOverlappingSpans(result)
        }

        private fun normalizeCurrency(raw: String): String {
            val c = raw.trim().lowercase().replace(Regex("""[ \t\u00A0]+"""), " ")
            return when {
                c.startsWith("svensk") || c.startsWith("swedish") || c == "瑞典克朗" || c == "sek" -> "SEK"
                c.startsWith("norsk") || c.startsWith("norwegian") || c == "挪威克朗" || c == "nok" -> "NOK"
                c.startsWith("island") || c.startsWith("iceland") || c == "冰岛克朗" || c == "冰島克朗" || c == "isk" -> "ISK"
                c.startsWith("tjekk") || c.startsWith("czech") || c == "捷克克朗" || c == "czk" -> "CZK"
                c == "dkk" || c == "kr" || c == "kr." || c == "krone" || c == "kroner" || c == "kronor" ||
                    c == "crown" || c == "crowns" || c.startsWith("danish") || c.startsWith("dansk") ||
                    c == "丹麦克朗" || c == "丹麥克朗" || c == "丹麦元" || c == "克朗" -> "DKK"
                c == "eur" || c == "€" || c.startsWith("euro") || c == "欧元" || c == "歐元" -> "EUR"
                c == "gbp" || c == "£" || c == "pund" || c.contains("pound") || c == "英镑" || c == "英鎊" -> "GBP"
                c == "chf" || c == "sfr" || c == "sfr." || c.contains("franc") || c == "瑞士法郎" || c == "法郎" -> "CHF"
                c == "pln" || c == "zł" || c.contains("zloty") || c.contains("złoty") || c == "波兰兹罗提" || c == "茲羅提" || c == "兹罗提" -> "PLN"
                c == "huf" || c.contains("forint") || c == "匈牙利福林" || c == "福林" -> "HUF"
                c == "ron" || c == "leu" || c == "lei" || c == "罗马尼亚列伊" || c == "羅馬尼亞列伊" || c == "列伊" -> "RON"
                c == "rub" || c == "₽" || c.contains("rubl") || c.contains("roubl") || c == "rubel" ||
                    c == "俄罗斯卢布" || c == "俄羅斯盧布" || c == "卢布" || c == "盧布" -> "RUB"
                c == "jpy" || c == "jp¥" || c.contains("yen") || c == "日元" || c == "日圆" || c == "日圓" || c == "日币" || c == "日幣" || c == "円" -> "JPY"
                c == "krw" || c == "₩" || c.contains("won") || c == "韩元" || c == "韓元" || c == "韩圆" || c == "韓圓" || c == "韩币" || c == "韓幣" -> "KRW"
                c == "hkd" || c == "hk$" || c.contains("hongkong") || c.contains("hong kong") || c == "港币" || c == "港幣" || c == "港元" -> "HKD"
                c == "twd" || c == "nt$" || c.contains("taiwan") || c == "新台币" || c == "新台幣" || c == "台币" || c == "臺幣" || c == "台元" -> "TWD"
                c == "sgd" || c == "s$" || c.contains("singapore") || c == "新加坡元" || c == "新加坡币" || c == "新加坡幣" || c == "新元" || c == "新币" || c == "新幣" -> "SGD"
                c == "aud" || c == "a$" || c.contains("austral") || c == "澳元" || c == "澳币" || c == "澳幣" || c == "澳大利亚元" -> "AUD"
                c == "nzd" || c == "nz$" || c.contains("zealand") || c == "新西兰元" || c == "新西蘭元" || c == "纽元" || c == "紐元" || c == "纽币" -> "NZD"
                c == "cad" || c == "c$" || c == "ca$" || c.contains("canad") || c == "加元" || c == "加币" || c == "加幣" || c == "加拿大元" -> "CAD"
                c == "mxn" || c == "mx$" || c.contains("mexic") || c == "墨西哥比索" -> "MXN"
                c == "brl" || c == "r$" || c.contains("reais") || c.contains("real") || c == "巴西雷亚尔" || c == "巴西雷亞爾" || c == "雷亚尔" -> "BRL"
                c == "inr" || c == "₹" || c.contains("rupee") || c == "印度卢比" || c == "印度盧比" || c == "卢比" || c == "盧比" -> "INR"
                c == "thb" || c == "฿" || c.contains("baht") || c == "泰铢" || c == "泰銖" -> "THB"
                c == "myr" || c == "rm" || c.contains("ringgit") || c == "马来西亚林吉特" || c == "馬來西亞林吉特" || c == "马币" || c == "馬幣" || c == "林吉特" -> "MYR"
                c == "vnd" || c == "₫" || c.contains("dong") || c == "越南盾" -> "VND"
                c == "php" || c == "₱" || c.contains("philip") || c == "菲律宾比索" || c == "菲律賓比索" -> "PHP"
                c == "idr" || c.contains("rupiah") || c == "印尼盾" || c == "印尼卢比" -> "IDR"
                c == "aed" || c.contains("dirham") || c == "阿联酋迪拉姆" || c == "阿聯酋迪拉姆" || c == "迪拉姆" -> "AED"
                c == "sar" || c.contains("riyal") || c == "沙特里亚尔" || c == "沙特里亞爾" || c == "里亚尔" -> "SAR"
                c == "try" || c == "₺" || c.contains("lira") || c == "土耳其里拉" || c == "里拉" -> "TRY"
                c == "zar" || c.contains("rand") || c == "南非兰特" || c == "南非蘭特" || c == "兰特" -> "ZAR"
                c == "usd" || c == "us$" || c == "$" || c.contains("dollar") || c == "美元" || c == "美金" || c == "美刀" -> "USD"
                c == "cny" || c == "rmb" || c == "¥" || c == "￥" || c == "yuan" ||
                    c == "人民币" || c == "人民幣" || c == "元人民币" || c == "元人民幣" ||
                    c == "块钱" || c == "塊錢" || c == "元" || c == "圓" -> "CNY"
                else -> c.uppercase()
            }
        }

        private fun scaleMultiplier(rawScale: String): BigDecimal {
            val s = rawScale.trim().lowercase().removeSuffix(".")
            return when (s) {
                "", " " -> BigDecimal.ONE
                "百" -> BigDecimal(100)
                "千", "k", "tusind", "tusinde", "thousand" -> BigDecimal(1_000)
                "万" -> BigDecimal(10_000)
                "mio", "million", "millioner", "mn", "m" -> BigDecimal(1_000_000)
                "亿" -> BigDecimal(100_000_000)
                "mia", "milliard", "milliarder", "billion", "bn" -> BigDecimal(1_000_000_000)
                else -> BigDecimal.ONE
            }
        }

        private fun isNegativePrefix(text: String, signGroup: String, numberStart: Int): Boolean {
            if (signGroup.isNotEmpty()) {
                return true
            }
            if (numberStart > 0) {
                val before = text.substring(0, numberStart)
                val negMatch = trailingNegPrefixRegex.find(before) ?: return false
                val sym = negMatch.groupValues[1].lowercase()
                if (sym == "minus" || sym == "负") return true
                val beforeSignIdx = negMatch.range.first - 1
                val prevChar = if (beforeSignIdx >= 0) text[beforeSignIdx] else null
                val betweenLen = before.length - (negMatch.range.first + negMatch.groupValues[1].length)
                if (betweenLen == 0) {
                    return prevChar == null || !prevChar.isDigit()
                }
                if (prevChar == null) return true
                val prevNonWsIdx = (beforeSignIdx downTo 0).firstOrNull { !text[it].isWhitespace() }
                    ?: return true
                val prevNonWs = text[prevNonWsIdx]
                if (prevNonWs in ":=,;([{" ||
                    prevNonWs in "：，；。、【（" ||
                    prevNonWs in "$€£¥" ||
                    prevNonWs in "是为"
                ) {
                    return true
                }
                return trailingNegCueWordRegex.containsMatchIn(text.substring(0, prevNonWsIdx + 1))
            }
            return false
        }

        private fun blankSpans(text: String, spans: List<SpanMoneyMention>): String {
            if (spans.isEmpty()) return text
            val chars = text.toCharArray()
            for (s in spans) {
                for (i in s.start.coerceAtLeast(0) until s.end.coerceAtMost(chars.size)) {
                    chars[i] = ' '
                }
            }
            return String(chars)
        }

        private fun selectNonOverlappingSpans(candidates: List<SpanMoneyMention>): List<SpanMoneyMention> {
            val ordered = candidates.sortedWith(
                compareBy<SpanMoneyMention> { it.start }
                    .thenByDescending { it.end - it.start }
            )
            val accepted = mutableListOf<SpanMoneyMention>()
            for (cand in ordered) {
                if (accepted.none { cand.start < it.end && cand.end > it.start }) {
                    accepted.add(cand)
                }
            }
            return accepted.sortedBy { it.mention.startIndex }
        }

        private fun selectNonOverlapping(candidates: List<SpanMoneyMention>): List<MoneyMention> =
            selectNonOverlappingSpans(candidates).map { it.mention }

        internal fun extractDanishMoneyMentions(mtSource: String): List<MoneyMention> =
            extractDanishMoneySpans(mtSource).map { it.mention }

        private fun extractDanishMoneySpans(mtSource: String): List<SpanMoneyMention> {
            val candidates = mutableListOf<SpanMoneyMention>()

            // 1. Arabic suffix: e.g. "94 kr.", "-1.250,50 kr.", "2 tusind kr."
            for (m in daSuffixMoneyRegex.findAll(mtSource)) {
                val signStr = m.groupValues[1]
                val numStr = m.groupValues[2]
                val scaleStr = m.groupValues[3]
                val curStr = m.groupValues[4]
                val numStart = m.groups[2]?.range?.first ?: m.range.first
                val base = parseTargetAmount(numStr, scaleStr, danishDefault = true) ?: continue
                val signed = if (isNegativePrefix(mtSource, signStr, numStart)) base.negate() else base
                candidates.add(
                    SpanMoneyMention(
                        start = m.range.first,
                        end = m.range.last + 1,
                        mention = MoneyMention(signed.stripTrailingZeros(), normalizeCurrency(curStr), m.range.first)
                    )
                )
            }

            // 2. Arabic prefix: e.g. "DKK 94", "-DKK 94", "负 DKK 94", "DKK -94", "-kr. 94", "-$94", "-€94"
            for (m in daPrefixMoneyRegex.findAll(mtSource)) {
                val signBefore = m.groupValues[1]
                val curStr = m.groupValues[2]
                val signAfter = m.groupValues[3]
                val numStr = m.groupValues[4]
                val scaleStr = m.groupValues[5]
                val curStart = m.groups[2]?.range?.first ?: m.range.first
                val numStart = m.groups[4]?.range?.first ?: m.range.first
                val base = parseTargetAmount(numStr, scaleStr, danishDefault = true) ?: continue
                val negBefore = signBefore.isNotEmpty() && isNegativePrefix(mtSource, "", curStart)
                val negAfter = signAfter.isNotEmpty()
                val negFallback = signBefore.isEmpty() && signAfter.isEmpty() && isNegativePrefix(mtSource, "", numStart)
                val signed = if (negBefore || negAfter || negFallback) base.negate() else base
                val spanStart = if (negBefore) m.range.first else curStart
                candidates.add(
                    SpanMoneyMention(
                        start = spanStart,
                        end = m.range.last + 1,
                        mention = MoneyMention(signed.stripTrailingZeros(), normalizeCurrency(curStr), spanStart)
                    )
                )
            }

            // 3. Danish written word amounts attached to currency tokens (suffix and prefix)
            for (curMatch in daCurrencyTokenRegex.findAll(mtSource)) {
                val cStart = curMatch.range.first
                val cEnd = curMatch.range.last + 1
                // Skip if already covered by an Arabic money match
                if (candidates.any { cStart < it.end && cEnd > it.start }) continue
                val currency = normalizeCurrency(curMatch.groupValues[1])

                // 3a. Suffix order: Danish words before currency ("toogtyve kr.", "-toogtyve kr.", "to tusind kroner")
                val before = mtSource.substring(0, cStart)
                val beforeWords = daWordTokenRegex.findAll(before).toList()
                val suffixTokens = mutableListOf<MatchResult>()
                var expectedEnd = cStart
                for (w in beforeWords.asReversed()) {
                    val gap = mtSource.substring(w.range.last + 1, expectedEnd)
                    if (gap.any { !it.isWhitespace() }) break
                    if (!DanishNumberParser.isDanishNumberToken(w.value)) break
                    suffixTokens.add(w)
                    expectedEnd = w.range.first
                }
                suffixTokens.reverse()
                // Drop leading conjunction "og" (e.g., "og toogtyve kr.")
                while (suffixTokens.isNotEmpty() && suffixTokens.first().value.equals("og", ignoreCase = true)) {
                    suffixTokens.removeAt(0)
                }
                // Drop trailing "og"
                while (suffixTokens.isNotEmpty() && suffixTokens.last().value.equals("og", ignoreCase = true)) {
                    suffixTokens.removeAt(suffixTokens.lastIndex)
                }
                if (suffixTokens.isNotEmpty()) {
                    val phrase = suffixTokens.joinToString(" ") { it.value }
                    val parsed = DanishNumberParser.parsePhrase(phrase)
                    if (parsed != null) {
                        val base = BigDecimal.valueOf(parsed).stripTrailingZeros()
                        val phraseStart = suffixTokens.first().range.first
                        val signed = if (isNegativePrefix(mtSource, "", phraseStart)) base.negate() else base
                        candidates.add(
                            SpanMoneyMention(
                                start = phraseStart,
                                end = cEnd,
                                mention = MoneyMention(signed.stripTrailingZeros(), currency, phraseStart)
                            )
                        )
                        continue
                    }
                }

                // 3b. Prefix order: currency before Danish words ("DKK toogtyve", "DKK minus toogtyve")
                val after = mtSource.substring(cEnd)
                val afterTrimStart = after.indexOfFirst { !it.isWhitespace() }
                if (afterTrimStart >= 0) {
                    var scanPos = cEnd + afterTrimStart
                    var negative = false
                    if (mtSource.startsWith("minus ", scanPos, ignoreCase = true)) {
                        negative = true
                        scanPos += 6
                        while (scanPos < mtSource.length && mtSource[scanPos].isWhitespace()) scanPos++
                    } else if (mtSource[scanPos] == '-' || mtSource[scanPos] == '−') {
                        negative = true
                        scanPos++
                        while (scanPos < mtSource.length && mtSource[scanPos].isWhitespace()) scanPos++
                    }
                    val afterWords = daWordTokenRegex.findAll(mtSource.substring(scanPos)).toList()
                    val prefixTokens = mutableListOf<MatchResult>()
                    var expectedStart = 0
                    for (w in afterWords) {
                        val gap = mtSource.substring(scanPos + expectedStart, scanPos + w.range.first)
                        if (gap.any { !it.isWhitespace() }) break
                        if (!DanishNumberParser.isDanishNumberToken(w.value)) break
                        prefixTokens.add(w)
                        expectedStart = w.range.last + 1
                    }
                    while (prefixTokens.isNotEmpty() && prefixTokens.last().value.equals("og", ignoreCase = true)) {
                        prefixTokens.removeAt(prefixTokens.lastIndex)
                    }
                    while (prefixTokens.isNotEmpty() && prefixTokens.first().value.equals("og", ignoreCase = true)) {
                        prefixTokens.removeAt(0)
                    }
                    if (prefixTokens.isNotEmpty()) {
                        val phrase = prefixTokens.joinToString(" ") { it.value }
                        val parsed = DanishNumberParser.parsePhrase(phrase)
                        if (parsed != null) {
                            val base = BigDecimal.valueOf(parsed).stripTrailingZeros()
                            val signed = if (negative || isNegativePrefix(mtSource, "", cStart)) base.negate() else base
                            val phraseEnd = scanPos + prefixTokens.last().range.last + 1
                            candidates.add(
                                SpanMoneyMention(
                                    start = cStart,
                                    end = phraseEnd,
                                    mention = MoneyMention(signed.stripTrailingZeros(), currency, cStart)
                                )
                            )
                        }
                    }
                }
            }

            val daMinors = daMinorMoneyRegex.findAll(mtSource).mapNotNull { m ->
                val signStr = m.groupValues[1]
                val numStr = m.groupValues[2]
                val unitStr = m.groupValues[3]
                val numStart = m.groups[2]?.range?.first ?: m.range.first
                val base = parseTargetAmount(numStr, danishDefault = true) ?: return@mapNotNull null
                RawMinorSpan(
                    start = m.range.first,
                    end = m.range.last + 1,
                    rawValue = base,
                    unitRaw = unitStr,
                    info = normalizeMinorUnit(unitStr),
                    negative = isNegativePrefix(mtSource, signStr, numStart)
                )
            }.toList()

            return mergeMajorAndMinor(candidates, daMinors, mtSource)
        }

        internal fun extractTargetMoneyMentions(output: String, english: Boolean): List<MoneyMention> =
            extractTargetMoneySpans(output, english).map { it.mention }

        private fun extractTargetMoneySpans(output: String, english: Boolean): List<SpanMoneyMention> {
            val suffixRegex = if (english) enSuffixMoneyRegex else zhSuffixMoneyRegex
            val prefixRegex = if (english) enPrefixMoneyRegex else zhPrefixMoneyRegex
            val candidates = mutableListOf<SpanMoneyMention>()

            for (m in suffixRegex.findAll(output)) {
                val signStr = m.groupValues[1]
                val numStr = m.groupValues[2]
                val scaleStr = m.groupValues[3]
                val curStr = m.groupValues[4]
                val numStart = m.groups[2]?.range?.first ?: m.range.first
                val base = parseTargetAmount(numStr, scaleStr, danishDefault = false) ?: continue
                val signed = if (isNegativePrefix(output, signStr, numStart)) base.negate() else base
                candidates.add(
                    SpanMoneyMention(
                        start = m.range.first,
                        end = m.range.last + 1,
                        mention = MoneyMention(signed.stripTrailingZeros(), normalizeCurrency(curStr), m.range.first)
                    )
                )
            }

            for (m in prefixRegex.findAll(output)) {
                val signBefore = m.groupValues[1]
                val curStr = m.groupValues[2]
                val signAfter = m.groupValues[3]
                val numStr = m.groupValues[4]
                val scaleStr = m.groupValues[5]
                val curStart = m.groups[2]?.range?.first ?: m.range.first
                val numStart = m.groups[4]?.range?.first ?: m.range.first
                val base = parseTargetAmount(numStr, scaleStr, danishDefault = false) ?: continue
                val negBefore = signBefore.isNotEmpty() && isNegativePrefix(output, "", curStart)
                val negAfter = signAfter.isNotEmpty()
                val negFallback = signBefore.isEmpty() && signAfter.isEmpty() && isNegativePrefix(output, "", numStart)
                val signed = if (negBefore || negAfter || negFallback) base.negate() else base
                val spanStart = if (negBefore) m.range.first else curStart
                candidates.add(
                    SpanMoneyMention(
                        start = spanStart,
                        end = m.range.last + 1,
                        mention = MoneyMention(signed.stripTrailingZeros(), normalizeCurrency(curStr), spanStart)
                    )
                )
            }

            if (!english) {
                // Colloquial CNY major + implicit-jiao shorthand: e.g. 七块五, 7块5, 三元五 -> 7.5 / 3.5 CNY
                // Run before zhSuffixChineseMoneyRegex so "三元五" is parsed as 3.5 CNY rather than "三元" (3 CNY).
                for (m in zhColloquialMajorImplicitJiaoRegex.findAll(output)) {
                    val signStr = m.groupValues[1]
                    val majorStr = m.groupValues[2]
                    val jiaoStr = m.groupValues[4]
                    val numStart = m.groups[2]?.range?.first ?: m.range.first
                    val major = parseTargetAmount(majorStr, danishDefault = false) ?: parseChineseNumber(majorStr) ?: continue
                    val jiao = parseTargetAmount(jiaoStr, danishDefault = false) ?: parseChineseNumber(jiaoStr) ?: continue
                    val total = major.add(jiao.multiply(BigDecimal("0.1")))
                    val signed = if (isNegativePrefix(output, signStr, numStart)) total.negate() else total
                    candidates.add(
                        SpanMoneyMention(
                            start = m.range.first,
                            end = m.range.last + 1,
                            mention = MoneyMention(signed.stripTrailingZeros(), "CNY", m.range.first)
                        )
                    )
                }

                for (m in zhSuffixChineseMoneyRegex.findAll(output)) {
                    val signStr = m.groupValues[1]
                    val numStr = m.groupValues[2]
                    val curStr = m.groupValues[3]
                    val numStart = m.groups[2]?.range?.first ?: m.range.first
                    val base = parseChineseNumber(numStr) ?: continue
                    val signed = if (isNegativePrefix(output, signStr, numStart)) base.negate() else base
                    candidates.add(
                        SpanMoneyMention(
                            start = m.range.first,
                            end = m.range.last + 1,
                            mention = MoneyMention(signed.stripTrailingZeros(), normalizeCurrency(curStr), m.range.first)
                        )
                    )
                }

                for (m in zhPrefixChineseMoneyRegex.findAll(output)) {
                    val signBefore = m.groupValues[1]
                    val curStr = m.groupValues[2]
                    val signAfter = m.groupValues[3]
                    val numStr = m.groupValues[4]
                    val curStart = m.groups[2]?.range?.first ?: m.range.first
                    val numStart = m.groups[4]?.range?.first ?: m.range.first
                    val base = parseChineseNumber(numStr) ?: continue
                    val negBefore = signBefore.isNotEmpty() && isNegativePrefix(output, "", curStart)
                    val negAfter = signAfter.isNotEmpty()
                    val negFallback = signBefore.isEmpty() && signAfter.isEmpty() && isNegativePrefix(output, "", numStart)
                    val signed = if (negBefore || negAfter || negFallback) base.negate() else base
                    val spanStart = if (negBefore) m.range.first else curStart
                    candidates.add(
                        SpanMoneyMention(
                            start = spanStart,
                            end = m.range.last + 1,
                            mention = MoneyMention(signed.stripTrailingZeros(), normalizeCurrency(curStr), spanStart)
                        )
                    )
                }

                for (m in zhYuanCompoundRegex.findAll(output)) {
                    val jiaoStr = m.groupValues[3]
                    val fenStr = m.groupValues[5]
                    if (jiaoStr.isEmpty() && fenStr.isEmpty()) continue
                    val signStr = m.groupValues[1]
                    val majorStr = m.groupValues[2]
                    val numStart = m.groups[2]?.range?.first ?: m.range.first
                    val major = parseTargetAmount(majorStr, danishDefault = false) ?: parseChineseNumber(majorStr) ?: continue
                    var total = major
                    if (jiaoStr.isNotEmpty()) {
                        val jiao = parseTargetAmount(jiaoStr, danishDefault = false) ?: parseChineseNumber(jiaoStr) ?: continue
                        total = total.add(jiao.multiply(BigDecimal("0.1")))
                    }
                    if (fenStr.isNotEmpty()) {
                        val fen = parseTargetAmount(fenStr, danishDefault = false) ?: parseChineseNumber(fenStr) ?: continue
                        total = total.add(fen.multiply(BigDecimal("0.01")))
                    }
                    val signed = if (isNegativePrefix(output, signStr, numStart)) total.negate() else total
                    candidates.add(
                        SpanMoneyMention(
                            start = m.range.first,
                            end = m.range.last + 1,
                            mention = MoneyMention(signed.stripTrailingZeros(), "CNY", m.range.first)
                        )
                    )
                }

                // Compound CNY minor-only: e.g. 三角五分, 3角5分, 三毛五分 -> 0.35 CNY
                for (m in zhCompoundMinorJiaoFenRegex.findAll(output)) {
                    val signStr = m.groupValues[1]
                    val jiaoStr = m.groupValues[2]
                    val fenStr = m.groupValues[4]
                    val numStart = m.groups[2]?.range?.first ?: m.range.first
                    val jiao = parseTargetAmount(jiaoStr, danishDefault = false) ?: parseChineseNumber(jiaoStr) ?: continue
                    val fen = parseTargetAmount(fenStr, danishDefault = false) ?: parseChineseNumber(fenStr) ?: continue
                    val total = jiao.multiply(BigDecimal("0.1")).add(fen.multiply(BigDecimal("0.01")))
                    val signed = if (isNegativePrefix(output, signStr, numStart)) total.negate() else total
                    candidates.add(
                        SpanMoneyMention(
                            start = m.range.first,
                            end = m.range.last + 1,
                            mention = MoneyMention(signed.stripTrailingZeros(), "CNY", m.range.first)
                        )
                    )
                }

                // Compound CNY minor-only: e.g. 3毛5, 三毛五 -> 0.35 CNY
                for (m in zhCompoundMinorJiaoTailRegex.findAll(output)) {
                    if (candidates.any { m.range.first < it.end && m.range.last + 1 > it.start }) continue
                    val signStr = m.groupValues[1]
                    val jiaoStr = m.groupValues[2]
                    val fenStr = m.groupValues[4]
                    val numStart = m.groups[2]?.range?.first ?: m.range.first
                    val jiao = parseTargetAmount(jiaoStr, danishDefault = false) ?: parseChineseNumber(jiaoStr) ?: continue
                    val fen = parseTargetAmount(fenStr, danishDefault = false) ?: parseChineseNumber(fenStr) ?: continue
                    val total = jiao.multiply(BigDecimal("0.1")).add(fen.multiply(BigDecimal("0.01")))
                    val signed = if (isNegativePrefix(output, signStr, numStart)) total.negate() else total
                    candidates.add(
                        SpanMoneyMention(
                            start = m.range.first,
                            end = m.range.last + 1,
                            mention = MoneyMention(signed.stripTrailingZeros(), "CNY", m.range.first)
                        )
                    )
                }

                // Explicit money suffix: e.g. 5毛钱, 五角钱, 三分钱 -> CNY
                for (m in zhExplicitMoneyMinorRegex.findAll(output)) {
                    if (candidates.any { m.range.first < it.end && m.range.last + 1 > it.start }) continue
                    val signStr = m.groupValues[1]
                    val numStr = m.groupValues[2]
                    val unitStr = m.groupValues[3]
                    val numStart = m.groups[2]?.range?.first ?: m.range.first
                    val base = parseTargetAmount(numStr, danishDefault = false) ?: parseChineseNumber(numStr) ?: continue
                    val info = normalizeMinorUnit(unitStr)
                    val total = base.multiply(info.factor)
                    val signed = if (isNegativePrefix(output, signStr, numStart)) total.negate() else total
                    candidates.add(
                        SpanMoneyMention(
                            start = m.range.first,
                            end = m.range.last + 1,
                            mention = MoneyMention(signed.stripTrailingZeros(), "CNY", m.range.first)
                        )
                    )
                }

                // Payment-cued CNY minor unit in the same clause (no 。！？；\n)
                for (m in zhCuedMinorMoneyRegex.findAll(output)) {
                    val mStart = m.range.first
                    val mEnd = m.range.last + 1
                    if (candidates.any { mStart < it.end && mEnd > it.start }) continue
                    val numStr = m.groupValues[2]
                    val unitStr = m.groupValues[3]
                    if (numStr == "十" && unitStr == "分") {
                        val after = output.substring(mEnd)
                        if (!zhShiFenAdverbGuardRegex.containsMatchIn(after)) continue
                    }
                    val sentenceStart = output.substring(0, mStart).lastIndexOfAny(charArrayOf('。', '！', '？', '；', '\n')) + 1
                    val beforeInClause = output.substring(sentenceStart, mStart)
                    if (!zhPaymentCueRegex.containsMatchIn(beforeInClause)) continue
                    val signStr = m.groupValues[1]
                    val numStart = m.groups[2]?.range?.first ?: mStart
                    val base = parseTargetAmount(numStr, danishDefault = false) ?: parseChineseNumber(numStr) ?: continue
                    val info = normalizeMinorUnit(unitStr)
                    val total = base.multiply(info.factor)
                    val signed = if (isNegativePrefix(output, signStr, numStart)) total.negate() else total
                    candidates.add(
                        SpanMoneyMention(
                            start = mStart,
                            end = mEnd,
                            mention = MoneyMention(signed.stripTrailingZeros(), "CNY", mStart)
                        )
                    )
                }
            }

            val minorRegex = if (english) enMinorMoneyRegex else zhMinorMoneyRegex
            val minors = minorRegex.findAll(output).mapNotNull { m ->
                val signStr = m.groupValues[1]
                val numStr = m.groupValues[2]
                val unitStr = m.groupValues[3]
                val numStart = m.groups[2]?.range?.first ?: m.range.first
                val base = parseTargetAmount(numStr, danishDefault = false)
                    ?: (if (!english) parseChineseNumber(numStr) else null)
                    ?: return@mapNotNull null
                RawMinorSpan(
                    start = m.range.first,
                    end = m.range.last + 1,
                    rawValue = base,
                    unitRaw = unitStr,
                    info = normalizeMinorUnit(unitStr),
                    negative = isNegativePrefix(output, signStr, numStart)
                )
            }.toList()

            return mergeMajorAndMinor(candidates, minors, output)
        }

        internal fun hasExplicitAmounts(mtSource: String): Boolean =
            extractDanishMoneyMentions(mtSource).isNotEmpty()

        private fun parseTargetAmount(
            raw: String,
            scaleUnit: String = "",
            danishDefault: Boolean = false
        ): BigDecimal? {
            val cleaned = raw.trim()
            if (cleaned.isEmpty()) return null
            val normalized = when {
                cleaned.contains(',') && cleaned.contains('.') -> {
                    if (cleaned.lastIndexOf(',') > cleaned.lastIndexOf('.')) {
                        cleaned.replace(".", "").replace(",", ".")
                    } else {
                        cleaned.replace(",", "")
                    }
                }
                cleaned.contains(',') -> {
                    val parts = cleaned.split(',')
                    if (parts.size == 2 && parts[1].length <= 2) {
                        cleaned.replace(",", ".")
                    } else {
                        cleaned.replace(",", "")
                    }
                }
                cleaned.contains('.') -> {
                    val parts = cleaned.split('.')
                    if (parts.size >= 2 && parts.first().length in 1..3 && parts.drop(1).all { it.length == 3 }) {
                        cleaned.replace(".", "")
                    } else if (danishDefault && parts.size == 2 && parts[1].length == 3 && parts[0].isNotEmpty()) {
                        cleaned.replace(".", "")
                    } else {
                        cleaned
                    }
                }
                else -> cleaned
            }
            val bd = normalized.toBigDecimalOrNull() ?: return null
            return bd.multiply(scaleMultiplier(scaleUnit)).stripTrailingZeros()
        }

        fun matchesExpectedAmountForEval(
            outputText: String,
            expectedRaw: String,
            expectedCurrency: String = "DKK"
        ): Boolean {
            val cleaned = expectedRaw.trim()
            if (cleaned.isEmpty()) return false
            val expected = extractDanishMoneyMentions(cleaned).singleOrNull()
                ?: run {
                    val value = parseTargetAmount(cleaned, danishDefault = true) ?: return false
                    MoneyMention(value, normalizeCurrency(expectedCurrency), 0)
                }
            val zhMentions = extractTargetMoneyMentions(outputText, english = false)
            val enMentions = extractTargetMoneyMentions(outputText, english = true)
            return (zhMentions + enMentions).any {
                it.currency == expected.currency && it.value.compareTo(expected.value) == 0
            }
        }

        private val trailingVatExclusionCommaRegex = Regex(
            """(?iu)([,，])\s*(?=(?:不含增值税|不包含增值税|不计增值税|未含增值税|不含税|未含税|税前|另计增值税|ekskl[.\uE000]?\s*moms|excl[.\uE000]?\s*(?:vat|tax|moms)|without\s+(?:vat|tax|moms)|w/o\s+(?:vat|tax|moms)))"""
        )

        private fun clauseBoundsFor(text: String, index: Int): IntRange {
            val masked = trailingVatExclusionCommaRegex.replace(maskCommercialPunctuation(text)) {
                "\uE001" + " ".repeat(it.value.length - 1)
            }
            var start = 0
            var end = text.length
            for (sep in clauseSplitRegex.findAll(masked)) {
                if (sep.range.last < index) {
                    start = sep.range.last + 1
                } else if (sep.range.first >= index) {
                    end = sep.range.first
                    break
                }
            }
            return start until end
        }

        private data class CommercialScopeData(
            val predicates: Set<Pair<String, CommercialPolarity>>,
            val categoryPercentages: List<Pair<String, String>>,
            val units: Set<String> = emptySet(),
            val periods: Set<String> = emptySet(),
            val refundPolicies: Set<String> = emptySet(),
            val promoOffers: Set<String> = emptySet()
        )

        private data class PriceCommercialGroup(
            val subjectKey: String,
            val priceKey: String,
            val data: CommercialScopeData
        )

        private data class CommercialAnalysis(
            val priceGroups: List<PriceCommercialGroup>,
            val unanchored: CommercialScopeData,
            val hasAmbiguousBinding: Boolean,
            val spanSubjects: Map<Int, String> = emptyMap(),
            val spanNegations: Map<Int, Boolean> = emptyMap()
        )

        private fun normalizeSubjectCode(raw: String): String {
            val compact = raw.replace(Regex("""[\s\u00A0]+"""), "")
            return zhSubjectCodeMap[compact] ?: compact.uppercase()
        }

        private fun isValidPkgCode(rawCode: String, afterText: String): Boolean {
            if (rawCode.isEmpty()) return false
            if (rawCode.length == 1 && rawCode[0] in zhSubjectCodeMap.keys.map { it[0] }) return true
            val isNumeric = rawCode.all { it in '0'..'9' }
            if (isNumeric) {
                return !codeUnitSuffixRegex.containsMatchIn(afterText)
            }
            if (rawCode.lowercase() in pkgStopWords) return false
            if (rawCode.length == 1) return rawCode[0].isLetter()
            if (rawCode.any { it.isDigit() }) return true
            if (romanNumeralRegex.matches(rawCode.uppercase())) return true
            if (rawCode.all { it in 'A'..'Z' }) return true
            return false
        }

        private fun extractSubClauseSubjects(
            subClause: String,
            subSpans: List<SpanMoneyMention>,
            subStart: Int,
            hasCommercialCue: Boolean
        ): List<Pair<Int, String>> {
            if (subSpans.isEmpty() && Regex("""(?iu)^\s*(?:uden|ekskl\.?|eksklusiv\w*|ikke\s+med|med|inkluderer|omfatter|indeholder|without|with|includ(?:es?|ing)|不含|不包含|不包括|不附带|附带|包含|包括)\b""").containsMatchIn(subClause)) {
                return emptyList()
            }
            val scanLimit = if (subSpans.isNotEmpty()) {
                val accTailIdx = Regex("""(?iu)(?:\b(?:leveres\s+med|leveres\s+uden|sælges\s+med|sælges\s+uden|uden|med|comes?\s+with|supplied\s+with|includ(?:es?|ing)|exclud(?:es?|ing)|without|with)\b|附带|自带|不附带|不含|不包含|不包括)""").find(subClause)?.range?.first
                val lastMoneyEnd = subSpans.maxOf { (it.end - subStart).coerceAtLeast(0) }
                if (accTailIdx != null && accTailIdx >= lastMoneyEnd) accTailIdx else subClause.length
            } else subClause.length
            val matches = mutableListOf<Triple<Int, Int, String>>()
            fun addIfFree(start: Int, end: Int, key: String) {
                if (matches.none { start < it.second && end > it.first }) {
                    matches.add(Triple(start, end, key))
                }
            }

            // 1. Named tiers (highest specificity)
            for ((regex, key) in namedTierRules) {
                for (m in regex.findAll(subClause)) {
                    addIfFree(m.range.first, m.range.last + 1, key)
                }
            }

            // 2. Labeled packages / plans / options / models / tiers
            for (regex in listOf(latinPkgLabelRegex, zhPkgLabelRegex)) {
                for (m in regex.findAll(subClause)) {
                    val codeGroup = m.groups[1] ?: continue
                    val rawCode = codeGroup.value
                    val absCodeStart = subStart + codeGroup.range.first
                    val absCodeEnd = subStart + codeGroup.range.last + 1
                    if (subSpans.any { absCodeStart < it.end && absCodeEnd > it.start }) continue
                    val afterText = subClause.substring(codeGroup.range.last + 1)
                    if (!isValidPkgCode(rawCode, afterText)) continue
                    addIfFree(m.range.first, m.range.last + 1, "PKG:${normalizeSubjectCode(rawCode)}")
                }
            }

            // 3. Named payers strictly preceding a payment verb (case-sensitive, excluding stopwords/demographics)
            for (m in namedPayerRegex.findAll(subClause)) {
                val nameGroup = m.groups[1] ?: continue
                val nameLower = nameGroup.value.lowercase()
                if (nameLower in payerStopWords) continue
                val prefixBeforePayer = subClause.substring(0, m.range.first)
                if (Regex("""(?iu)(?:^|\s)(?:i|ved|fra|til|på|in|at|from|to)\s+$""").containsMatchIn(prefixBeforePayer)) continue
                addIfFree(nameGroup.range.first, nameGroup.range.last + 1, "PAYER:$nameLower")
            }

            // 4. Demographics / Locations / Colors / Contrasting commercial items strictly in subject position
            val scanSlices = if (subSpans.isNotEmpty()) {
                val sortedSpans = subSpans.sortedBy { it.start }
                val slices = mutableListOf<IntRange>()
                var prevEnd = 0
                for (sp in sortedSpans) {
                    val relStart = (sp.start - subStart).coerceIn(prevEnd, subClause.length)
                    if (relStart > prevEnd) {
                        slices.add(prevEnd until relStart)
                    }
                    prevEnd = (sp.end - subStart).coerceIn(prevEnd, subClause.length)
                }
                if (prevEnd < scanLimit) {
                    slices.add(prevEnd until scanLimit)
                }
                slices
            } else if (!hasCommercialCue) {
                listOf(0 until subClause.length)
            } else {
                emptyList()
            }

            for (slice in scanSlices) {
                val sliceText = subClause.substring(slice.first, slice.last + 1)
                var maskedShip = negatedFreePhraseRegex.replace(sliceText) { " ".repeat(it.value.length) }
                maskedShip = srcFreeCueRegex.replace(maskedShip) { " ".repeat(it.value.length) }
                maskedShip = tgtFreeCueRegex.replace(maskedShip) { " ".repeat(it.value.length) }
                for (ctxRx in listOf(srcIncludedCueRegex, tgtIncludedCueRegex, srcExcludedCueRegex, tgtExcludedCueRegex)) {
                    maskedShip = ctxRx.replace(maskedShip) { " ".repeat(it.value.length) }
                }
                maskedShip = Regex("""(?iu)(?<=\s)(?:fragt\w*|levering\w*|shipping|delivery|postage|freight)(?=\b)|(?:运费|配送费|邮费)""")
                    .replace(maskedShip) { if (slice.first + it.range.first > 0) " ".repeat(it.value.length) else it.value }
                for (ruleSet in listOf(demographicRules, locationRules, colorRules, directionRules, contrastingItemRules)) {
                    for ((regex, key) in ruleSet) {
                        val targetSlice = if (key == "ITEM:SHIPPING") maskedShip else sliceText
                        for (m in regex.findAll(targetSlice)) {
                            addIfFree(slice.first + m.range.first, slice.first + m.range.last + 1, key)
                        }
                    }
                }
            }

            return matches.sortedBy { it.first }.map { it.first to it.third }
        }

        private fun canonicalDecimalKey(value: BigDecimal): String =
            if (value.compareTo(BigDecimal.ZERO) == 0) "0" else value.stripTrailingZeros().toPlainString()

        private fun moneyPriceKey(mention: MoneyMention): String =
            "${mention.currency}:${canonicalDecimalKey(mention.value)}"

        private fun splitRanges(text: String, start: Int, end: Int, delimiter: Regex): List<IntRange> {
            val result = mutableListOf<IntRange>()
            var cursor = start
            for (m in delimiter.findAll(text.substring(start, end))) {
                val sepStart = start + m.range.first
                val sepEnd = start + m.range.last + 1
                if (sepStart > cursor) {
                    result.add(cursor until sepStart)
                }
                cursor = sepEnd
            }
            if (cursor < end) {
                result.add(cursor until end)
            }
            return result
        }

        private fun extractNormalizedPercentages(text: String): List<BigDecimal> {
            val values = mutableListOf<BigDecimal>()
            for (m in percentageValueRegex.findAll(text)) {
                val arabic = m.groupValues[1]
                val zh = m.groupValues[2]
                val parsed = when {
                    arabic.isNotEmpty() -> arabic.replace(',', '.').toBigDecimalOrNull()?.stripTrailingZeros()
                    zh.isNotEmpty() -> {
                        if (zh.all { it in '0'..'9' }) {
                            zh.toBigDecimalOrNull()?.stripTrailingZeros()
                        } else {
                            parseChineseNumber(zh)?.stripTrailingZeros()
                        }
                    }
                    else -> null
                }
                if (parsed != null) {
                    values.add(parsed)
                }
            }
            return values.sorted()
        }

        private val genericPerUnitDaEnRegex = Regex(
            """(?iu)\b(?:pr\.?|per)\s+(?!(?:påbegyndt\w*|måned\w*|mdr\.?|ug(?:e|er|en)|dag(?:e|en)?|døgn\w*|nat|natten|nætt\w*|år(?:et|ene)?|time(?:r|n)?|minut(?:ter|tet)?|sekund(?:er|et)?|kvartal\w*|sæson\w*|month\w*|week\w*|day\w*|night\w*|year\w*|hour\w*|minute\w*|second\w*|quarter\w*|annum|afhentning\w*|levering\w*|ordre\w*|bestilling\w*|delivery|shipping|pickup|order|booking|session|visit)\b)[a-zæøå][a-zæøå-]*\b"""
        )

        private fun extractPricingUnits(subClause: String): Set<String> {
            val units = pricingUnitRules.mapNotNull { (regex, key) ->
                if (regex.containsMatchIn(subClause)) key else null
            }.toMutableSet()
            if (units.isEmpty() && genericPerUnitDaEnRegex.containsMatchIn(subClause)) {
                units.add("UNIT:PER_UNIT")
            }
            return units
        }

        private fun extractBillingPeriods(subClause: String): Set<String> =
            billingPeriodRules.mapNotNull { (regex, key) ->
                if (regex.containsMatchIn(subClause)) key else null
            }.toSet()

        private fun normalizeRefundUnit(raw: String): String {
            val u = raw.trim().lowercase().removeSuffix(".")
            return when {
                u in setOf("hour", "hours", "hr", "hrs", "time", "timer", "timen", "小时", "钟头") -> "HOUR"
                u in setOf("day", "days", "dag", "dage", "dagen", "天", "日") -> "DAY"
                u in setOf("week", "weeks", "wk", "wks", "uge", "uger", "ugen", "周", "星期", "礼拜") -> "WEEK"
                u in setOf("month", "months", "mo", "mos", "måned", "måneder", "måneden", "mdr", "个月", "月") -> "MONTH"
                else -> u.uppercase()
            }
        }

        private fun extractRefundPolicies(subClause: String): Set<String> {
            val out = mutableSetOf<String>()
            val stripped = if (noRefundRegex.containsMatchIn(subClause)) {
                out.add("NO_REFUND")
                noRefundRegex.replace(subClause, " ")
            } else {
                subClause
            }
            val isRefundable = refundableRegex.containsMatchIn(stripped)
            if (isRefundable) {
                out.add("REFUNDABLE")
            }
            val policyKind = when {
                isRefundable -> "REFUND"
                returnPolicyCueRegex.containsMatchIn(stripped) -> "RETURN"
                cancelPolicyCueRegex.containsMatchIn(stripped) -> "CANCEL"
                else -> null
            }
            if (policyKind != null) {
                val relPatterns = listOf(
                    refundBeforeDaRegex to "BEFORE",
                    refundAfterRelDaRegex to "AFTER",
                    refundBeforeEnRegex to "BEFORE",
                    refundAfterRelEnRegex to "AFTER",
                    refundBeforeZhRegex to "BEFORE",
                    refundAfterRelZhRegex to "AFTER"
                )
                var remaining = stripped
                for ((regex, dir) in relPatterns) {
                    val found = regex.findAll(remaining).toList()
                    if (found.isNotEmpty()) {
                        for (m in found) {
                            val rawNum = m.groupValues[1].ifEmpty { if (m.groupValues.size > 3) m.groupValues[3] else "" }
                            val rawUnit = m.groupValues[2].ifEmpty { if (m.groupValues.size > 4) m.groupValues[4] else "" }
                            val num = rawNum.replace(',', '.').toBigDecimalOrNull() ?: continue
                            val unit = normalizeRefundUnit(rawUnit)
                            val prefix = remaining.substring((m.range.first - 24).coerceAtLeast(0), m.range.first)
                            val qual = when {
                                dir == "BEFORE" && Regex("""(?iu)(?:\b(?:senere\s+end|mindre\s+end|under|less\s+than|later\s+than|fewer\s+than)\b|不到|不足|少于)\s*$""").containsMatchIn(prefix) -> "_LT"
                                dir == "BEFORE" && Regex("""(?iu)(?:\b(?:tidligere\s+end|mere\s+end|over|more\s+than|earlier\s+than)\b|超过|大于|多于)\s*$""").containsMatchIn(prefix) -> "_GT"
                                else -> ""
                            }
                            out.add("DEADLINE:$policyKind:$dir$qual:${canonicalDecimalKey(num)}:$unit")
                        }
                        remaining = regex.replace(remaining, " ")
                    }
                }
                val patterns = listOf(
                    refundWithinDaRegex to "WITHIN",
                    refundAfterDaRegex to "AFTER",
                    refundWithinEnRegex to "WITHIN",
                    refundAfterEnRegex to "AFTER",
                    refundWithinZhRegex to "WITHIN",
                    refundAfterZhRegex to "AFTER"
                )
                for ((regex, dir) in patterns) {
                    for (m in regex.findAll(remaining)) {
                        val num = m.groupValues[1].replace(',', '.').toBigDecimalOrNull() ?: continue
                        val unit = normalizeRefundUnit(m.groupValues[2])
                        out.add("DEADLINE:$policyKind:$dir:${canonicalDecimalKey(num)}:$unit")
                    }
                }
            }
            return out
        }

        private fun extractPromoOffers(subClause: String): Set<String> {
            val out = mutableSetOf<String>()
            for ((regex, key) in promoOfferRules) {
                if (regex.containsMatchIn(subClause)) {
                    out.add(key)
                    if (key == "PROMO:BOGO" || key == "PROMO:B2G1") break
                }
            }
            return out
        }

        private fun extractDirectedPriceChanges(
            text: String,
            moneySpans: List<SpanMoneyMention>,
            isSource: Boolean,
            english: Boolean
        ): List<Pair<String, String>> {
            if (moneySpans.size < 2) return emptyList()
            val sorted = moneySpans.sortedBy { it.start }
            val pairs = mutableListOf<Pair<String, String>>()
            val fromRegex = when {
                isSource -> directedFromDaRegex
                english -> directedFromEnRegex
                else -> directedFromZhRegex
            }
            val toRegex = when {
                isSource -> directedToDaRegex
                english -> directedToEnRegex
                else -> directedToZhRegex
            }
            for (i in 0 until sorted.size - 1) {
                val s1 = sorted[i]
                val s2 = sorted[i + 1]
                val beforeStart = (s1.start - 16).coerceAtLeast(0)
                val before = text.substring(beforeStart, s1.start)
                val between = text.substring(s1.end, s2.start)
                if (fromRegex.containsMatchIn(before) && toRegex.containsMatchIn(between)) {
                    pairs.add(moneyPriceKey(s1.mention) to moneyPriceKey(s2.mention))
                }
            }
            return pairs.sortedWith(compareBy({ it.first }, { it.second }))
        }

        private fun extractSubClauseCategories(subClause: String, isSource: Boolean): List<String> {
            val categories = commercialFeeCategories.mapNotNull { (name, srcRegex, tgtRegex) ->
                val regex = if (isSource) srcRegex else tgtRegex
                if (regex.containsMatchIn(subClause)) name else null
            }.toMutableList()
            if (isSource && categories == listOf("service_or_extra_fee") && bareFeeSubjectChangeRegex.containsMatchIn(subClause)) {
                categories.clear()
            }
            if (categories.size > 1 && "service_or_extra_fee" in categories) {
                val nounRegex = if (isSource) srcServiceFeeNounRegex else tgtServiceFeeNounRegex
                if (!nounRegex.containsMatchIn(subClause)) {
                    categories.remove("service_or_extra_fee")
                }
            }
            return categories
        }

        private fun extractCommercialAnalysis(
            text: String,
            moneySpans: List<SpanMoneyMention>,
            isSource: Boolean,
            english: Boolean = false
        ): CommercialAnalysis {
            val includedRegex = if (isSource) srcIncludedCueRegex else tgtIncludedCueRegex
            val excludedRegex = if (isSource) srcExcludedCueRegex else tgtExcludedCueRegex
            val freeRegex = if (isSource) srcFreeCueRegex else tgtFreeCueRegex
            val extraChargeRegex = if (isSource) srcExtraChargeCueRegex else tgtExtraChargeCueRegex
            val negCueRegex = when {
                isSource -> daNegationCueRegex
                english -> enNegationCueRegex
                else -> zhNegationCueRegex
            }

            val masked = maskCommercialPunctuation(text)
            val sentenceRanges = splitRanges(masked, 0, masked.length, commercialSentenceSplitRegex)
                .filter { masked.substring(it.first, it.last + 1).isNotBlank() }

            val groups = mutableListOf<PriceCommercialGroup>()
            val unanchoredPreds = mutableSetOf<Pair<String, CommercialPolarity>>()
            val unanchoredCatPcts = mutableListOf<Pair<String, String>>()
            val unanchoredUnits = mutableSetOf<String>()
            val unanchoredPeriods = mutableSetOf<String>()
            val unanchoredRefunds = mutableSetOf<String>()
            val unanchoredPromos = mutableSetOf<String>()
            val spanSubjects = mutableMapOf<Int, String>()
            val spanNegations = mutableMapOf<Int, Boolean>()
            var ambiguous = false

            fun mergeInto(
                preds: MutableSet<Pair<String, CommercialPolarity>>,
                catPcts: MutableList<Pair<String, String>>,
                newPreds: List<Pair<String, CommercialPolarity>>,
                newCatPcts: List<Pair<String, String>>
            ) {
                preds.addAll(newPreds)
                catPcts.addAll(newCatPcts)
            }

            for (sRange in sentenceRanges) {
                val sentSpans = moneySpans.filter { it.start >= sRange.first && it.start <= sRange.last }
                val sentKeyOrder = mutableListOf<Pair<String, String>>()
                val sentPredsByKey = mutableMapOf<Pair<String, String>, MutableSet<Pair<String, CommercialPolarity>>>()
                val sentCatPctsByKey = mutableMapOf<Pair<String, String>, MutableList<Pair<String, String>>>()
                val sentUnitsByKey = mutableMapOf<Pair<String, String>, MutableSet<String>>()
                val sentPeriodsByKey = mutableMapOf<Pair<String, String>, MutableSet<String>>()
                val sentRefundsByKey = mutableMapOf<Pair<String, String>, MutableSet<String>>()
                val sentPromosByKey = mutableMapOf<Pair<String, String>, MutableSet<String>>()
                val sentNegByKey = mutableMapOf<Pair<String, String>, Boolean>()
                val sentSpanStartsByKey = mutableMapOf<Pair<String, String>, MutableList<Int>>()
                val pendingPreds = mutableListOf<Pair<String, CommercialPolarity>>()
                val pendingCatPcts = mutableListOf<Pair<String, String>>()
                val pendingUnits = mutableSetOf<String>()
                val pendingPeriods = mutableSetOf<String>()
                val pendingRefunds = mutableSetOf<String>()
                val pendingPromos = mutableSetOf<String>()
                var pendingNeg = false
                var pendingSubjectKey: String? = null
                var activeGroupKey: Pair<String, String>? = null

                fun ensureBucket(key: Pair<String, String>) {
                    if (key !in sentPredsByKey) {
                        sentKeyOrder.add(key)
                        sentPredsByKey[key] = mutableSetOf()
                        sentCatPctsByKey[key] = mutableListOf()
                        sentUnitsByKey[key] = mutableSetOf()
                        sentPeriodsByKey[key] = mutableSetOf()
                        sentRefundsByKey[key] = mutableSetOf()
                        sentPromosByKey[key] = mutableSetOf()
                        sentNegByKey[key] = false
                        sentSpanStartsByKey[key] = mutableListOf()
                    }
                }

                val sentText = unmaskCommercialPunctuation(masked.substring(sRange.first, sRange.last + 1))
                val sentHasLeadingRent = leadingPeriodRentRegex.containsMatchIn(sentText) && !saleActionCueRegex.containsMatchIn(sentText)
                val sentSharedPeriods = if (sentHasLeadingRent) extractBillingPeriods(sentText) else emptySet()
                val outerRanges = splitRanges(masked, sRange.first, sRange.last + 1, commercialOuterSplitRegex)
                for (oRange in outerRanges) {
                    var inheritedPolarities: Set<CommercialPolarity> = emptySet()
                    val innerRanges = splitRanges(masked, oRange.first, oRange.last + 1, commercialInnerSplitRegex)
                    for (iRange in innerRanges) {
                        val rawSub = unmaskCommercialPunctuation(masked.substring(iRange.first, iRange.last + 1))
                        val trimLeading = rawSub.indexOfFirst { !it.isWhitespace() }
                        if (trimLeading < 0) continue
                        val sub = rawSub.trim()
                        val subStart = iRange.first + trimLeading

                        val subSpans = sentSpans.filter { it.start >= iRange.first && it.start <= iRange.last }
                        val subKeys = subSpans.map { moneyPriceKey(it.mention) }.distinct()
                        val hasNegFreeCue = negatedFreePhraseRegex.containsMatchIn(sub)
                        val subNoNegFree = if (hasNegFreeCue) negatedFreePhraseRegex.replace(sub, " ") else sub
                        val hasFreeCue = freeRegex.containsMatchIn(subNoNegFree)
                        val subNoFree = if (hasFreeCue) freeRegex.replace(subNoNegFree, " ") else subNoNegFree
                        val subNoNegInc = Regex("""(?iu)(?:\b(?:ikke\s+(?:inkl\.?|inkluderet|omfattet|medregnet)|not\s+includ(?:ed|ing))\b|不含|不包含|不包括|未含|未包含|未包括)""").replace(subNoFree, " ")
                        val hasIncCue = includedRegex.containsMatchIn(subNoNegInc)
                        val hasExcCue = hasNegFreeCue || excludedRegex.containsMatchIn(freeShippingNegPhraseRegex.replace(sub, " "))
                        val subForExtra = tierPlusPhraseRegex.replace(excludedPlusPhraseRegex.replace(sub, " "), " ")
                        val hasExtraCue = extraChargeRegex.containsMatchIn(subForExtra)
                        val hasNegCue = hasNegationCue(sub, negCueRegex)
                        val hasAnyCue = hasIncCue || hasExcCue || hasFreeCue || hasExtraCue

                        val subSubjectMatches = extractSubClauseSubjects(sub, subSpans, subStart, hasAnyCue)
                        val subDistinctSubjects = subSubjectMatches.map { it.second }.distinct()

                        if (subDistinctSubjects.size >= 2 && subKeys.size >= 2) {
                            ambiguous = true
                        }

                        if (subKeys.isEmpty() && subDistinctSubjects.size == 1) {
                            val newSubj = subDistinctSubjects.single()
                            if (activeGroupKey == null || activeGroupKey.first != newSubj) {
                                activeGroupKey = null
                                inheritedPolarities = emptySet()
                                pendingSubjectKey = newSubj
                                pendingNeg = hasNegCue
                            }
                        } else if (subKeys.size == 1) {
                            val priceKey = subKeys.single()
                            val rawCombinedSubjects = if (pendingSubjectKey != null &&
                                pendingSubjectKey!!.startsWith("LOC:") &&
                                subDistinctSubjects.isNotEmpty() &&
                                subDistinctSubjects.none { it.startsWith("LOC:") }
                            ) {
                                (subDistinctSubjects + pendingSubjectKey!!).distinct()
                            } else {
                                subDistinctSubjects
                            }
                            val combinedSubjects = if (sentHasLeadingRent && "ITEM:RENT" !in rawCombinedSubjects) {
                                (listOf("ITEM:RENT") + rawCombinedSubjects).distinct()
                            } else {
                                rawCombinedSubjects
                            }
                            val subjectKey = when {
                                combinedSubjects.size == 1 -> combinedSubjects.single()
                                combinedSubjects.size >= 2 -> "MULTI:" + combinedSubjects.sorted().joinToString("|")
                                pendingSubjectKey != null -> pendingSubjectKey!!
                                else -> ""
                            }
                            pendingSubjectKey = null
                            val newGroupKey = subjectKey to priceKey
                            if (activeGroupKey != null && activeGroupKey != newGroupKey) {
                                inheritedPolarities = emptySet()
                            }
                            activeGroupKey = newGroupKey
                            ensureBucket(newGroupKey)
                            if (sentSharedPeriods.isNotEmpty()) {
                                sentPeriodsByKey.getValue(newGroupKey).addAll(sentSharedPeriods)
                            }
                            for (sp in subSpans) {
                                spanSubjects[sp.mention.startIndex] = subjectKey
                                spanNegations[sp.mention.startIndex] = hasNegCue || pendingNeg
                                sentSpanStartsByKey.getValue(newGroupKey).add(sp.mention.startIndex)
                            }
                            if (hasNegCue) {
                                sentNegByKey[newGroupKey] = true
                            }
                            if (pendingPreds.isNotEmpty() || pendingCatPcts.isNotEmpty() ||
                                pendingUnits.isNotEmpty() || pendingPeriods.isNotEmpty() ||
                                pendingRefunds.isNotEmpty() || pendingPromos.isNotEmpty()
                            ) {
                                mergeInto(
                                    sentPredsByKey.getValue(newGroupKey),
                                    sentCatPctsByKey.getValue(newGroupKey),
                                    pendingPreds,
                                    pendingCatPcts
                                )
                                sentUnitsByKey.getValue(newGroupKey).addAll(pendingUnits)
                                sentPeriodsByKey.getValue(newGroupKey).addAll(pendingPeriods)
                                sentRefundsByKey.getValue(newGroupKey).addAll(pendingRefunds)
                                sentPromosByKey.getValue(newGroupKey).addAll(pendingPromos)
                                pendingPreds.clear()
                                pendingCatPcts.clear()
                                pendingUnits.clear()
                                pendingPeriods.clear()
                                pendingRefunds.clear()
                                pendingPromos.clear()
                            }
                            if (pendingNeg) {
                                sentNegByKey[newGroupKey] = true
                                pendingNeg = false
                            }
                        } else if (subKeys.size >= 2) {
                            val priceKey = "MULTI:" + subKeys.sorted().joinToString("|")
                            val subjectKey = when {
                                subDistinctSubjects.size == 1 -> subDistinctSubjects.single()
                                subDistinctSubjects.size >= 2 -> "MULTI:" + subDistinctSubjects.sorted().joinToString("|")
                                pendingSubjectKey != null -> pendingSubjectKey!!
                                else -> ""
                            }
                            pendingSubjectKey = null
                            val newGroupKey = subjectKey to priceKey
                            if (activeGroupKey != null && activeGroupKey != newGroupKey) {
                                inheritedPolarities = emptySet()
                            }
                            activeGroupKey = newGroupKey
                            ensureBucket(newGroupKey)
                            for (sp in subSpans) {
                                spanSubjects[sp.mention.startIndex] = subjectKey
                                sentSpanStartsByKey.getValue(newGroupKey).add(sp.mention.startIndex)
                            }
                            if (hasNegCue) {
                                sentNegByKey[newGroupKey] = true
                            }
                            if (pendingPreds.isNotEmpty() || pendingCatPcts.isNotEmpty() ||
                                pendingUnits.isNotEmpty() || pendingPeriods.isNotEmpty() ||
                                pendingRefunds.isNotEmpty() || pendingPromos.isNotEmpty()
                            ) {
                                mergeInto(
                                    sentPredsByKey.getValue(newGroupKey),
                                    sentCatPctsByKey.getValue(newGroupKey),
                                    pendingPreds,
                                    pendingCatPcts
                                )
                                sentUnitsByKey.getValue(newGroupKey).addAll(pendingUnits)
                                sentPeriodsByKey.getValue(newGroupKey).addAll(pendingPeriods)
                                sentRefundsByKey.getValue(newGroupKey).addAll(pendingRefunds)
                                sentPromosByKey.getValue(newGroupKey).addAll(pendingPromos)
                                pendingPreds.clear()
                                pendingCatPcts.clear()
                                pendingUnits.clear()
                                pendingPeriods.clear()
                                pendingRefunds.clear()
                                pendingPromos.clear()
                            }
                            if (pendingNeg) {
                                sentNegByKey[newGroupKey] = true
                                pendingNeg = false
                            }
                        } else if (hasNegCue) {
                            val targetKey = activeGroupKey
                            if (targetKey != null) {
                                sentNegByKey[targetKey] = true
                                for (startIdx in sentSpanStartsByKey.getValue(targetKey)) {
                                    spanNegations[startIdx] = true
                                }
                            } else {
                                pendingNeg = true
                            }
                        }

                        val explicitPolarities = mutableSetOf<CommercialPolarity>()
                        if (hasIncCue) explicitPolarities.add(CommercialPolarity.INCLUDED)
                        if (hasExcCue) explicitPolarities.add(CommercialPolarity.EXCLUDED)
                        if (hasFreeCue) explicitPolarities.add(CommercialPolarity.FREE)
                        if (hasExtraCue) explicitPolarities.add(CommercialPolarity.EXTRA_CHARGE)

                        val effectivePolarities = when {
                            explicitPolarities.isNotEmpty() -> {
                                inheritedPolarities = explicitPolarities.toSet()
                                explicitPolarities
                            }
                            inheritedPolarities.isNotEmpty() -> inheritedPolarities
                            else -> setOf(CommercialPolarity.MENTIONED)
                        }

                        val subUnits = extractPricingUnits(sub).let { raw ->
                            if ("UNIT:PER_SHEET" in raw && Regex("""(?iu)(?:billet\w*|tickets?|门票|车票)""").containsMatchIn(sentText) && !Regex("""(?iu)(?:\bark\b|\bsheets?\b|纸张)""").containsMatchIn(sentText)) {
                                (raw - "UNIT:PER_SHEET") + "UNIT:PER_TICKET"
                            } else {
                                raw
                            }
                        }
                        if ("UNIT:PER_TICKET" in subUnits && activeGroupKey != null && activeGroupKey.first.isEmpty()) {
                            val newKey = "ITEM:TICKET" to activeGroupKey.second
                            ensureBucket(newKey)
                            sentPredsByKey.getValue(newKey).addAll(sentPredsByKey.remove(activeGroupKey).orEmpty())
                            sentCatPctsByKey.getValue(newKey).addAll(sentCatPctsByKey.remove(activeGroupKey).orEmpty())
                            sentUnitsByKey.getValue(newKey).addAll(sentUnitsByKey.remove(activeGroupKey).orEmpty())
                            sentPeriodsByKey.getValue(newKey).addAll(sentPeriodsByKey.remove(activeGroupKey).orEmpty())
                            sentRefundsByKey.getValue(newKey).addAll(sentRefundsByKey.remove(activeGroupKey).orEmpty())
                            sentPromosByKey.getValue(newKey).addAll(sentPromosByKey.remove(activeGroupKey).orEmpty())
                            sentNegByKey[newKey] = (sentNegByKey[newKey] == true) || (sentNegByKey.remove(activeGroupKey) == true)
                            val movedStarts = sentSpanStartsByKey.remove(activeGroupKey).orEmpty()
                            sentSpanStartsByKey.getValue(newKey).addAll(movedStarts)
                            for (st in movedStarts) spanSubjects[st] = "ITEM:TICKET"
                            sentKeyOrder.remove(activeGroupKey)
                            activeGroupKey = newKey
                        }
                        val subPeriods = extractBillingPeriods(sub)
                        val subRefunds = extractRefundPolicies(sub)
                        val subPromos = extractPromoOffers(sub)
                        if (subUnits.isNotEmpty() || subPeriods.isNotEmpty() || subRefunds.isNotEmpty() || subPromos.isNotEmpty()) {
                            val targetKeyForMeta = activeGroupKey
                            if (targetKeyForMeta != null) {
                                sentUnitsByKey.getValue(targetKeyForMeta).addAll(subUnits)
                                sentPeriodsByKey.getValue(targetKeyForMeta).addAll(subPeriods)
                                sentRefundsByKey.getValue(targetKeyForMeta).addAll(subRefunds)
                                sentPromosByKey.getValue(targetKeyForMeta).addAll(subPromos)
                            } else {
                                pendingUnits.addAll(subUnits)
                                pendingPeriods.addAll(subPeriods)
                                pendingRefunds.addAll(subRefunds)
                                pendingPromos.addAll(subPromos)
                            }
                        }

                        val categories = extractSubClauseCategories(sub, isSource)
                        val pcts = extractNormalizedPercentages(sub)
                        if (categories.isEmpty() && pcts.isEmpty()) continue

                        val localPreds = mutableListOf<Pair<String, CommercialPolarity>>()
                        val localCatPcts = mutableListOf<Pair<String, String>>()
                        for (category in categories) {
                            for (polarity in effectivePolarities) {
                                localPreds.add(category to polarity)
                            }
                        }
                        if (pcts.isNotEmpty()) {
                            when (categories.size) {
                                0 -> for (p in pcts) {
                                    localCatPcts.add("__unscoped__" to canonicalDecimalKey(p))
                                }
                                1 -> {
                                    val owner = categories.single()
                                    for (p in pcts) {
                                        localCatPcts.add(owner to canonicalDecimalKey(p))
                                    }
                                }
                                else -> {
                                    ambiguous = true
                                }
                            }
                        }

                        val targetKey = activeGroupKey
                        if (targetKey != null) {
                            mergeInto(
                                sentPredsByKey.getValue(targetKey),
                                sentCatPctsByKey.getValue(targetKey),
                                localPreds,
                                localCatPcts
                            )
                        } else {
                            pendingPreds.addAll(localPreds)
                            pendingCatPcts.addAll(localCatPcts)
                        }
                    }
                }

                if (sentKeyOrder.isEmpty()) {
                    mergeInto(unanchoredPreds, unanchoredCatPcts, pendingPreds, pendingCatPcts)
                    unanchoredUnits.addAll(pendingUnits)
                    unanchoredPeriods.addAll(pendingPeriods)
                    unanchoredRefunds.addAll(pendingRefunds)
                    unanchoredPromos.addAll(pendingPromos)
                } else {
                    if (pendingPreds.isNotEmpty() || pendingCatPcts.isNotEmpty() ||
                        pendingUnits.isNotEmpty() || pendingPeriods.isNotEmpty() ||
                        pendingRefunds.isNotEmpty() || pendingPromos.isNotEmpty()
                    ) {
                        mergeInto(unanchoredPreds, unanchoredCatPcts, pendingPreds, pendingCatPcts)
                        unanchoredUnits.addAll(pendingUnits)
                        unanchoredPeriods.addAll(pendingPeriods)
                        unanchoredRefunds.addAll(pendingRefunds)
                        unanchoredPromos.addAll(pendingPromos)
                    }
                    for (key in sentKeyOrder) {
                        val neg = sentNegByKey.getValue(key)
                        for (startIdx in sentSpanStartsByKey.getValue(key)) {
                            if (startIdx !in spanNegations) {
                                spanNegations[startIdx] = neg
                            }
                        }
                        groups.add(
                            PriceCommercialGroup(
                                subjectKey = key.first,
                                priceKey = key.second,
                                data = CommercialScopeData(
                                    predicates = sentPredsByKey.getValue(key),
                                    categoryPercentages = sentCatPctsByKey.getValue(key)
                                        .sortedWith(compareBy({ it.first }, { it.second })),
                                    units = sentUnitsByKey.getValue(key),
                                    periods = sentPeriodsByKey.getValue(key),
                                    refundPolicies = sentRefundsByKey.getValue(key),
                                    promoOffers = sentPromosByKey.getValue(key)
                                )
                            )
                        )
                    }
                }
            }

            val sortedGroups = groups.sortedWith(
                compareBy<PriceCommercialGroup> { it.subjectKey }
                    .thenBy { it.priceKey }
                    .thenBy { it.data.predicates.map { (c, p) -> "$c:$p" }.sorted().joinToString(",") }
                    .thenBy { it.data.categoryPercentages.joinToString(",") { (c, v) -> "$c:$v" } }
                    .thenBy { it.data.units.sorted().joinToString(",") }
                    .thenBy { it.data.periods.sorted().joinToString(",") }
                    .thenBy { it.data.refundPolicies.sorted().joinToString(",") }
                    .thenBy { it.data.promoOffers.sorted().joinToString(",") }
            )
            return CommercialAnalysis(
                priceGroups = sortedGroups,
                unanchored = CommercialScopeData(
                    predicates = unanchoredPreds,
                    categoryPercentages = unanchoredCatPcts.sortedWith(compareBy({ it.first }, { it.second })),
                    units = unanchoredUnits,
                    periods = unanchoredPeriods,
                    refundPolicies = unanchoredRefunds,
                    promoOffers = unanchoredPromos
                ),
                hasAmbiguousBinding = ambiguous,
                spanSubjects = spanSubjects,
                spanNegations = spanNegations
            )
        }

        private fun hasInclusionOrFreeDiff(
            srcPreds: Set<Pair<String, CommercialPolarity>>,
            tgtPreds: Set<Pair<String, CommercialPolarity>>
        ): Boolean {
            val diff = (srcPreds - tgtPreds) + (tgtPreds - srcPreds)
            return diff.any { (_, polarity) ->
                polarity == CommercialPolarity.INCLUDED ||
                    polarity == CommercialPolarity.EXCLUDED ||
                    polarity == CommercialPolarity.FREE
            }
        }

        private fun verifyCommercialBindings(
            src: CommercialAnalysis,
            tgt: CommercialAnalysis
        ) {
            if (src.hasAmbiguousBinding || tgt.hasAmbiguousBinding) {
                throw NumberReviewRequired("AMBIGUOUS_FEE_BINDING")
            }

            val multiPriceGroups = src.priceGroups.size >= 2 || tgt.priceGroups.size >= 2
            if (!multiPriceGroups) {
                val srcPreds = mutableSetOf<Pair<String, CommercialPolarity>>().apply {
                    addAll(src.unanchored.predicates)
                    src.priceGroups.forEach { addAll(it.data.predicates) }
                }
                val tgtPreds = mutableSetOf<Pair<String, CommercialPolarity>>().apply {
                    addAll(tgt.unanchored.predicates)
                    tgt.priceGroups.forEach { addAll(it.data.predicates) }
                }
                val srcCatPcts = (src.unanchored.categoryPercentages + src.priceGroups.flatMap { it.data.categoryPercentages })
                    .sortedWith(compareBy({ it.first }, { it.second }))
                val tgtCatPcts = (tgt.unanchored.categoryPercentages + tgt.priceGroups.flatMap { it.data.categoryPercentages })
                    .sortedWith(compareBy({ it.first }, { it.second }))
                if (srcPreds != tgtPreds) {
                    throw NumberReviewRequired(
                        if (hasInclusionOrFreeDiff(srcPreds, tgtPreds)) "UNPROMPTED_INCLUSION_CLAIM"
                        else "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"
                    )
                }
                if (srcCatPcts != tgtCatPcts) {
                    throw NumberReviewRequired("UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE")
                }
                val srcUnits = src.unanchored.units + src.priceGroups.flatMap { it.data.units }
                val tgtUnits = tgt.unanchored.units + tgt.priceGroups.flatMap { it.data.units }
                val srcPeriods = src.unanchored.periods + src.priceGroups.flatMap { it.data.periods }
                val tgtPeriods = tgt.unanchored.periods + tgt.priceGroups.flatMap { it.data.periods }
                if (srcUnits != tgtUnits || srcPeriods != tgtPeriods) {
                    throw NumberReviewRequired("AMOUNT_MISMATCH")
                }
                val srcPromos = src.unanchored.promoOffers + src.priceGroups.flatMap { it.data.promoOffers }
                val tgtPromos = tgt.unanchored.promoOffers + tgt.priceGroups.flatMap { it.data.promoOffers }
                if (srcPromos != tgtPromos) {
                    throw NumberReviewRequired("UNPROMPTED_NEW_FACT")
                }
                val srcRefunds = src.unanchored.refundPolicies + src.priceGroups.flatMap { it.data.refundPolicies }
                val tgtRefunds = tgt.unanchored.refundPolicies + tgt.priceGroups.flatMap { it.data.refundPolicies }
                if (srcRefunds != tgtRefunds) {
                    val refundDiff = (srcRefunds - tgtRefunds) + (tgtRefunds - srcRefunds)
                    val deadlineOnly = refundDiff.isNotEmpty() && refundDiff.all { it.startsWith("DEADLINE:") }
                    throw NumberReviewRequired(
                        if (deadlineOnly) "REFUND_DEADLINE_MISMATCH"
                        else "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"
                    )
                }
                return
            }

            // Multiple distinct monetary prices: verify both unanchored sentences and per-(subject, price) groups.
            if (src.unanchored != tgt.unanchored) {
                val inclusionDiff = hasInclusionOrFreeDiff(src.unanchored.predicates, tgt.unanchored.predicates)
                val promoDiff = src.unanchored.promoOffers != tgt.unanchored.promoOffers
                val refundDiff = (src.unanchored.refundPolicies - tgt.unanchored.refundPolicies) +
                    (tgt.unanchored.refundPolicies - src.unanchored.refundPolicies)
                val deadlineDiff = refundDiff.any { it.startsWith("DEADLINE:") }
                throw NumberReviewRequired(
                    when {
                        inclusionDiff -> "UNPROMPTED_INCLUSION_CLAIM"
                        promoDiff -> "UNPROMPTED_NEW_FACT"
                        deadlineDiff -> "REFUND_DEADLINE_MISMATCH"
                        else -> "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"
                    }
                )
            }
            fun normPgPreds(subj: String, preds: Set<Pair<String, CommercialPolarity>>): Set<Pair<String, CommercialPolarity>> =
                if (subj == "ITEM:DEPOSIT") {
                    preds.map { (c, p) ->
                        if (c == "service_or_extra_fee" && p == CommercialPolarity.MENTIONED) c to CommercialPolarity.EXTRA_CHARGE
                        else c to p
                    }.toSet()
                } else {
                    preds
                }
            val srcNormGroups = src.priceGroups.map { it.copy(data = it.data.copy(predicates = normPgPreds(it.subjectKey, it.data.predicates))) }
            val tgtNormGroups = tgt.priceGroups.map { it.copy(data = it.data.copy(predicates = normPgPreds(it.subjectKey, it.data.predicates))) }
            if (srcNormGroups != tgtNormGroups) {
                val promoDiff = src.priceGroups.map { Triple(it.subjectKey, it.priceKey, it.data.promoOffers) } !=
                    tgt.priceGroups.map { Triple(it.subjectKey, it.priceKey, it.data.promoOffers) }
                val refundOnlyDiff = src.priceGroups.map { Triple(it.subjectKey, it.priceKey, it.data.refundPolicies) } !=
                    tgt.priceGroups.map { Triple(it.subjectKey, it.priceKey, it.data.refundPolicies) }
                val deadlineDiff = refundOnlyDiff && run {
                    val sAll = src.priceGroups.map { it.data.refundPolicies }
                    val tAll = tgt.priceGroups.map { it.data.refundPolicies }
                    val sDl = sAll.map { set -> set.filter { it.startsWith("DEADLINE:") }.toSet() }
                    val tDl = tAll.map { set -> set.filter { it.startsWith("DEADLINE:") }.toSet() }
                    sDl != tDl
                }
                val srcPredMultiset = src.priceGroups.map {
                    Triple(it.subjectKey, it.priceKey, it.data.predicates.map { (c, p) -> "$c:$p" }.sorted())
                }.sortedWith(compareBy({ it.first }, { it.second }, { it.third.joinToString(",") }))
                val tgtPredMultiset = tgt.priceGroups.map {
                    Triple(it.subjectKey, it.priceKey, it.data.predicates.map { (c, p) -> "$c:$p" }.sorted())
                }.sortedWith(compareBy({ it.first }, { it.second }, { it.third.joinToString(",") }))

                var inclusionDiff = false
                if (srcPredMultiset != tgtPredMultiset) {
                    val allKeys = (src.priceGroups.map { it.subjectKey to it.priceKey } +
                        tgt.priceGroups.map { it.subjectKey to it.priceKey }).toSet()
                    for (key in allKeys) {
                        val sList = src.priceGroups.filter { it.subjectKey == key.first && it.priceKey == key.second }
                            .map { it.data.predicates }
                        val tList = tgt.priceGroups.filter { it.subjectKey == key.first && it.priceKey == key.second }
                            .map { it.data.predicates }
                        if (sList == tList) continue
                        val sRem = sList.toMutableList()
                        val tRem = mutableListOf<Set<Pair<String, CommercialPolarity>>>()
                        for (tSet in tList) {
                            val idx = sRem.indexOf(tSet)
                            if (idx >= 0) sRem.removeAt(idx) else tRem.add(tSet)
                        }
                        val diffPolarities = (sRem.flatten() + tRem.flatten()).map { it.second }
                        if (diffPolarities.any {
                                it == CommercialPolarity.INCLUDED ||
                                    it == CommercialPolarity.EXCLUDED ||
                                    it == CommercialPolarity.FREE
                            }
                        ) {
                            inclusionDiff = true
                            break
                        }
                    }
                }
                throw NumberReviewRequired(
                    when {
                        inclusionDiff -> "UNPROMPTED_INCLUSION_CLAIM"
                        promoDiff -> "UNPROMPTED_NEW_FACT"
                        deadlineDiff -> "REFUND_DEADLINE_MISMATCH"
                        else -> "UNPROMPTED_EXTRA_FEE_OR_PERCENTAGE"
                    }
                )
            }
        }

        private fun countMoneySentences(text: String, spans: List<SpanMoneyMention>): Int {
            if (spans.isEmpty()) return 0
            val masked = maskCommercialPunctuation(text)
            val sentenceRanges = splitRanges(masked, 0, masked.length, commercialSentenceSplitRegex)
                .filter { masked.substring(it.first, it.last + 1).isNotBlank() }
            return sentenceRanges.count { sRange ->
                spans.any { it.start >= sRange.first && it.start <= sRange.last }
            }
        }

        private fun countMoneyClauses(text: String, spans: List<SpanMoneyMention>): Int {
            if (spans.isEmpty()) return 0
            return spans.map { clauseBoundsFor(text, it.mention.startIndex) }.distinct().size
        }

        private val leadingPeriodRentRegex = Regex(
            """(?iu)^\s*(?:(?:til|ved)\s+(?:daglig|ugentlig|månedlig|årlig)\s+leje\b|for\s+(?:daily|weekly|monthly|yearly|annual)\s+rental?\b)"""
        )

        private val saleActionCueRegex = Regex(
            """(?iu)(?:\b(?:sælg\w*|salg\w*|køb\w*|sold|sale|sell\w*|buy\w*|purchas\w*)\b|出售|售卖|销售|买断|购买)"""
        )

        private val toolSpecialtyModifiers: List<Pair<String, Regex>> = listOf(
            "hydraulic" to Regex("""(?iu)(?:\bhydraul\w*\b|液压)"""),
            "pneumatic" to Regex("""(?iu)(?:\bpneumat\w*\b|气动)"""),
            "electric" to Regex("""(?iu)(?:\b(?:elektr\w*|electric\w*|cordless|akku\w*)\b|电动|充电)"""),
            "demolition" to Regex("""(?iu)(?:\b(?:nedrivning\w*|demolition)\b|破碎)"""),
            "torque" to Regex("""(?iu)(?:\b(?:moment\w*|torque)\b|扭矩|扭力)"""),
            "ratchet" to Regex("""(?iu)(?:\b(?:skrald\w*|ratchet\w*)\b|棘轮)"""),
            "socket" to Regex("""(?iu)(?:\b(?:topnøgl\w*|socket)\b|套筒)"""),
            "calibrated" to Regex("""(?iu)(?:\b(?:kalibrer\w*|calibrat\w*)\b|校准)"""),
            "impact" to Regex("""(?iu)(?:\b(?:slag\w*|impact|percussion)\b|冲击)"""),
            "digital" to Regex("""(?iu)(?:\b(?:digital\w*)\b|数显)"""),
            "laser" to Regex("""(?iu)(?:\b(?:laser\w*)\b|激光)""")
        )

        private val genericHandToolCueRegex = Regex(
            """(?iu)(?:\b(?:skruenøgl\w*|wrench(?:es)?|spanners?|hammer\w*|hamre(?:ne)?)\b|扳手|锤子?)"""
        )


        private data class CommercialQuantities(
            val singularGrounded: Boolean,
            val hasExplicitOne: Boolean,
            val pluralCounts: List<BigDecimal>,
            val bundles: List<Pair<String, BigDecimal>>,
            val fractions: List<BigDecimal>,
            val unitPricing: Boolean
        )

        private val qtyPctStripRegex = Regex("""(?iu)(\d+(?:[.,]\d+)?)[ \t\u00A0]*(?:%|％|procent\b|percent\b)|百分之([零〇一二两兩三四五六七八九十百千万亿点點\d]+)""")
        private val qtyDaCardinals = mapOf(
            "en" to 1, "et" to 1, "én" to 1, "to" to 2, "tre" to 3, "fire" to 4, "fem" to 5, "seks" to 6,
            "syv" to 7, "otte" to 8, "ni" to 9, "ti" to 10, "elleve" to 11, "tolv" to 12, "tretten" to 13,
            "fjorten" to 14, "femten" to 15, "seksten" to 16, "sytten" to 17, "atten" to 18, "nitten" to 19,
            "tyve" to 20, "tredive" to 30, "fyrre" to 40, "halvtreds" to 50, "tres" to 60,
            "halvfjerds" to 70, "firs" to 80, "halvfems" to 90, "hundrede" to 100, "tusind" to 1000, "tusinde" to 1000
        )
        private val qtyEnCardinals = mapOf(
            "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6,
            "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12, "thirteen" to 13,
            "fourteen" to 14, "fifteen" to 15, "sixteen" to 16, "seventeen" to 17, "eighteen" to 18, "nineteen" to 19,
            "twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50, "sixty" to 60,
            "seventy" to 70, "eighty" to 80, "ninety" to 90, "hundred" to 100, "thousand" to 1000
        )
        private val qtyDaNonItem = setOf(
            "måned", "måneder", "uge", "uger", "dag", "dage", "år", "time", "timer", "minut", "minutter", "sekund", "sekunder",
            "kvartal", "rabat", "pris", "gebyr", "levering", "fragt", "porto", "retur", "returret", "returnering",
            "afbestilling", "annullering", "garanti", "forsikring", "moms", "skat", "afgift", "betaling", "mulighed",
            "del", "smule", "gang", "person", "gruppe", "hold", "ugeplan", "plan", "tilbud", "aftale", "ordning",
            "halv", "halvt", "halve", "lille", "stor", "stort", "ny", "nyt", "god", "godt", "hurtig", "gratis", "fri",
            "fast", "samlet", "faste", "andet", "anden", "enkel", "enkelt", "ekstra", "mindre", "større", "bedre",
            "forhandler", "kunde", "butik", "virksomhed", "afdeling", "månedlig", "årlig", "daglig"
        )
        private val qtyEnNonItem = setOf(
            "day", "days", "week", "weeks", "month", "months", "year", "years", "hour", "hours", "minute", "minutes",
            "second", "seconds", "discount", "price", "fee", "charge", "shipping", "delivery", "postage", "return",
            "returns", "cancellation", "warranty", "insurance", "tax", "vat", "payment", "option", "percent", "percentage",
            "deal", "offer", "plan", "package", "total", "fixed", "standard", "half", "quarter", "bit", "lot", "little",
            "great", "new", "good", "fast", "free", "full", "partial", "single", "monthly", "yearly", "daily", "weekly",
            "dealer", "customer", "shop", "store", "company", "business", "carrying", "extra", "additional", "spare",
            "refund", "deposit", "service", "surcharge"
        )
        private val qtyDaPlWords = "(?:(?:en|et|én|to|tre|fire|fem|seks|syv|otte|ni)og(?:tyve|tredive|fyrre|halvtreds|tres|halvfjerds|firs|halvfems)|halvtreds|halvfjerds|halvfems|hundrede|tretten|fjorten|femten|seksten|sytten|atten|nitten|tredive|tusinde|elleve|tusind|fyrre|syv|otte|fire|seks|tolv|tyve|tres|firs|fem|tre|to|ni|ti)"
        private val qtyEnPlWords = "(?:(?:twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)[-\\s](?:one|two|three|four|five|six|seven|eight|nine)|seventeen|thirteen|fourteen|eighteen|nineteen|thousand|fifteen|sixteen|seventy|hundred|eleven|twelve|twenty|thirty|eighty|ninety|three|seven|eight|forty|fifty|sixty|four|five|nine|two|six|ten)"

        private fun parseDaCardinal(tok: String): BigDecimal? {
            val t = tok.trim().lowercase()
            if (t.isEmpty()) return null
            if (t.all { it.isDigit() }) return t.toBigDecimalOrNull()
            qtyDaCardinals[t]?.let { return it.toBigDecimal() }
            if ("og" in t) {
                val parts = t.split("og", limit = 2)
                val a = qtyDaCardinals[parts[0]]
                val b = qtyDaCardinals[parts[1]]
                if (a != null && b != null) return (a + b).toBigDecimal()
            }
            return null
        }

        private fun parseEnCardinal(tok: String): BigDecimal? {
            val t = tok.trim().lowercase()
            if (t.isEmpty()) return null
            if (t.all { it.isDigit() }) return t.toBigDecimalOrNull()
            qtyEnCardinals[t]?.let { return it.toBigDecimal() }
            val parts = t.split(Regex("""[-\s]+"""), limit = 2)
            if (parts.size == 2) {
                val a = qtyEnCardinals[parts[0]]
                val b = qtyEnCardinals[parts[1]]
                if (a != null && b != null) return (a + b).toBigDecimal()
            }
            return null
        }

        private val qtyDaUnitPricingRe = Regex("""(?iu)\b(?:pr\.?\s*(?:stk\.?|styk|stykke)|stykket|per\s+(?:stk\.?|styk|piece|item|unit|each)|hvert?\s+(?!alle\b|alt\b)[a-zæøå][a-zæøå-]*)\b""")
        private val qtyDaPromoRe = Regex("""(?iu)\bkøb\s+(?:\d+|en|et|én|to|tre)\s+få\s+(?:\d+|en|et|én|to|tre)(?:\s+gratis)?\b""")
        private val qtyDaClockRe = Regex("""(?iu)\b(?:kl\.?\s*\d{1,2}(?:[:.]\d{2})?|halv\s+(?:et|to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv|\d{1,2})|kvart\s+(?:i|over)\s+(?:et|to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv|\d{1,2}))\b""")
        private val qtyDaDurationRe = Regex("""(?iu)\b(?:(?:uge|lokale|rum|sal|etage)\s+\d+|(?:\d+(?:[.,]\d+)?|en|et|én|to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv|halv(?:t|e)?)\s+(?:deltager\w*|time(?:r(?:s)?|n)?|dag(?:e(?:s)?|en)?|døgn|ug(?:e(?:s)?|er(?:s)?|en)|måned(?:er(?:s)?|en)?|mdr\.?|år(?:et|ene|s)?|minut(?:ter|tet)?|sekund(?:er|et)?|kvartal(?:et|er)?|gang(?:e)?|person(?:er)?|grupp(?:e|er)|hold))\b""")
        private val qtyDaOrdinalRe = Regex("""(?iu)\b(?:første|anden|andet|tredje|fjerde|femte|sjette|syvende|ottende|niende|tiende|\d+\.)\b""")
        private val qtyDaPackUnitRe = Regex("""(?iu)\bpr\.?\s*(?:stk\.?|styk|pakke\w*|kasse\w*|æske\w*|flaske\w*|pose\w*|dåse\w*|rulle\w*|sæt|par|dusin|palle\w*|spand\w*|glas|tube\w*|ark|portion\w*)\b""")
        private val qtyDaPackOfRe = Regex("""(?iu)\b(?:pakke\s+(?:med|à|a)\s+(\d+|$qtyDaPlWords)|(\d+)-pak)\b""")
        private val qtyDaBundleRe = Regex("""(?iu)\b(?:(en|et|én|halv(?:t|e)?|$qtyDaPlWords|\d+)\s+)?(dusin|par|sæt)\b""")
        private val qtyDaMixedFracRe = Regex(
            """(?iu)\b(\d+|en|et|én|to|tre|fire|fem|seks|syv|otte|ni|ti)\s+og\s+(tre\s+kvart|en\s+kvart|et\s+kvart|en\s+halv|et\s+halvt|3/4|1/4|1/2)\b"""
        )
        private val qtyDaThreeQuarterRe = Regex("""(?iu)\b(?:tre\s+kvart|3/4)\b""")
        private val qtyDaOneQuarterRe = Regex("""(?iu)\b(?:en\s+kvart|et\s+kvart|1/4)\b""")
        private val qtyDaOneAndHalfRe = Regex("""(?iu)\b(?:halvanden\w*|1[.,]5|1½)\b""")
        private val qtyDaHalfRe = Regex("""(?iu)\bhalv(?:t|e)?\s+(?!dusin\b|time\w*\b|dag\w*\b|ug\w*\b|måned\w*\b|år\w*\b|pris\b|et\b|to\b|tre\b|fire\b|fem\b|seks\b|syv\b|otte\b|ni\b|ti\b|elleve\b|tolv\b|\d)[a-zæøå][a-zæøå-]*\b""")
        private val qtyDaPluralRe = Regex("""(?iu)\b(?:($qtyDaPlWords)\s+(?!procent\b|pct\b|kr\.?\b|dkk\b|eur\b|usd\b|gbp\b|sek\b|nok\b|kroner?\b|øre\b|dage?\b|døgn\b|uger?\b|måneder?\b|år\b|timer?\b|minutter?\b|sekunder?\b|personer?\b|grupper?\b|hold\b|gange?\b|dusin\b|par\b|sæt\b|kg\b|g\b|m\b|cm\b|mm\b|km\b|l\b|liter\b|meter\b|kilo\b)[a-zæøå][a-zæøå-]*|(\d+)\s*(?:stk\.?|styk|varer?|kasser?|æsker?|flasker?|poser?|dåser?|pakker?|ruller?|spande?|glas|tuber?|ark|portioner?))\b""")
        private val qtyDaSingularRe = Regex("""(?iu)\b(?:(1)\s*(?:stk\.?|styk)|(?:en|et|én)\s+([a-zæøå][a-zæøå-]{1,}))\b""")

        private val qtyZhUnitPricingRe = Regex("""每(?:件|个|支|把|张|碗|瓶|台|份|位|名|人)|按(?:件|个|支|把|张|碗|瓶|台|份|位|名|人)""")
        private val qtyZhDurationOrPriceRe = Regex("""(?:(?:\d+(?:[.,]\d+)?|[零〇一二两兩三四五六七八九十百千半]+)\s*(?:个)?(?:小时|钟头|天|日|周|星期|礼拜|个月|月|年|季度|分钟|秒|人|名|位|次|届|步|倍)|第\s*(?:\d+|[一二三四五六七八九十百千万]+)\s*[个只件台把条张支块根盒箱包袋瓶罐桶卷套副双对打次届名项步天周月年]|每[个只件台把条张支块根盒箱包袋瓶罐桶卷套副双对打份次位名人天周月年]|按[个只件台把条张支块根盒箱包袋瓶罐桶卷套副双对打份次位名人天周月年]|买\s*(?:\d+|[一二两三四五六七八九十])\s*送\s*(?:\d+|[一二两三四五六七八九十])|第二件(?:半价|免费))""")
        private val qtyZhMixedFracRe = Regex(
            """([零〇一二两兩三四五六七八九十\d]+)\s*又\s*(四分之三|四分之一|二分之一|半|3/4|1/4|1/2)"""
        )
        private val qtyZhThreeQuarterRe = Regex("""(?:四分之三|3/4)""")
        private val qtyZhOneQuarterRe = Regex("""(?:四分之一|1/4)""")
        private val qtyZhOneAndHalfRe = Regex("""(?:一个半|一点五|一又二分之一|1[.,]5|1½)""")
        private val qtyZhHalfRe = Regex("""半\s*(打|双|对|套|副|个|只|件|台|把|条|张|支|块|根|盒|箱|包|袋|瓶|罐|桶|卷)""")
        private val qtyZhBundleRe = Regex("""([零〇一二两兩三四五六七八九十百千万\d]+)\s*(打|双|对|套|副)""")
        private val qtyZhCountRe = Regex("""([零〇一二两兩三四五六七八九十百千万\d]+)\s*(个|只|件|台|把|条|张|支|块|根|盒|箱|包|袋|瓶|罐|桶|卷|本|册|盘|份)""")

        private val qtyEnUnitPricingRe = Regex("""(?iu)\b(?:per\s+(?:piece|item|unit|each)|each)\b""")
        private val qtyEnPromoRe = Regex("""(?iu)\bbuy\s+(?:\d+|one|two|three)\s+get\s+(?:\d+|one|two|three)(?:\s+free)?\b""")
        private val qtyEnDurationRe = Regex("""(?iu)\b(?:(?:week|room|floor|page|section|item|no\.?)\s+\d+|(?:\d+(?:[.,]\d+)?|a|an|one|two|three|four|five|six|seven|eight|nine|ten|half(?:\s+an?)?)\s+(?:participants?|hours?|hrs?|days?|weeks?|wks?|months?|mos?\.?|years?|minutes?|mins?|seconds?|secs?|quarters?|people|persons?|adults?|children|students?|times?|per))\b""")
        private val qtyEnOrdinalRe = Regex("""(?iu)\b(?:first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth|\d+(?:st|nd|rd|th))\b""")
        private val qtyEnPackOfRe = Regex("""(?iu)\b(?:pack(?:age)?s?\s+of\s+(\d+|$qtyEnPlWords)|(\d+)-pack)\b""")
        private val qtyEnBundleRe = Regex("""(?iu)\b(?:(a|an|one|half\s+an?|$qtyEnPlWords|\d+)\s+)?(dozens?|pairs?\s+of|sets?\s+of)\b""")
        private val qtyEnMixedFracRe = Regex(
            """(?iu)\b(\d+|one|two|three|four|five|six|seven|eight|nine|ten)\s+and\s+(three[\s-]+quarters?|a\s+quarter|one[\s-]+quarter|a\s+half|3/4|1/4|1/2)\b"""
        )
        private val qtyEnThreeQuarterRe = Regex("""(?iu)\b(?:three[\s-]+quarters?|3/4)\b""")
        private val qtyEnOneQuarterRe = Regex("""(?iu)\b(?:(?:a|one)[\s-]+quarter|1/4)\b""")
        private val qtyEnOneAndHalfRe = Regex("""(?iu)\b(?:one\s+and\s+a\s+half|1\s+and\s+a\s+half|1[.,]5|1½)\b""")
        private val qtyEnHalfRe = Regex("""(?iu)\b(?:half\s+a(?:n)?|a\s+half)\s+(dozen|pair|set|[a-z][a-z-]*)\b""")
        private val qtyEnPluralRe = Regex("""(?iu)\b(?:(?:a|one)\s+(hundred|thousand)|($qtyEnPlWords)|(\d+))\s+(?!participants?\b|at\b|in\b|on\b|of\b|the\b|and\b|or\b|for\b|with\b|to\b|from\b|by\b|is\b|are\b|was\b|were\b|kr\.?\b|dkk\b|eur\b|usd\b|gbp\b|sek\b|nok\b|percent\b|%|days?\b|weeks?\b|months?\b|years?\b|hours?\b|minutes?\b|seconds?\b|people\b|persons?\b|adults?\b|children\b|students?\b|km\b|m\b|cm\b|mm\b|kg\b|g\b|l\b|liters?\b|litres?\b|meters?\b|metres?\b|dozens?\b|pairs?\b|sets?\b|times?\b)[a-z][a-z-]*\b""")
        private val qtyEnSingularRe = Regex("""(?iu)\b(?:(1)\s*(?:piece|item|unit)|(?:a|an|one)\s+([a-z][a-z-]{1,}))\b""")
        private val qtyCjkRegex = Regex("""[\u4E00-\u9FFF]""")

        private fun stripMoneyForQty(text: String, spans: List<SpanMoneyMention>): String {
            if (spans.isEmpty()) return text
            val chars = text.toCharArray()
            for (sp in spans) {
                val st = sp.start.coerceAtLeast(0)
                val en = sp.end.coerceAtMost(chars.size)
                for (i in st until en) chars[i] = ' '
            }
            return String(chars)
        }

        private fun parseQtyDecimal(raw: String): BigDecimal? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.all { it.isDigit() }) return trimmed.toBigDecimalOrNull()
            return parseChineseNumber(trimmed)
        }

        private fun extractCommercialQuantities(text: String, moneySpans: List<SpanMoneyMention>, isSource: Boolean): CommercialQuantities {
            if (text.isBlank()) return CommercialQuantities(false, false, emptyList(), emptyList(), emptyList(), false)
            var cleaned = qtyPctStripRegex.replace(stripMoneyForQty(text, moneySpans), " ")
            val pluralCounts = mutableListOf<BigDecimal>()
            val bundles = mutableListOf<Pair<String, BigDecimal>>()
            val fractions = mutableListOf<BigDecimal>()
            var hasExplicitOne = false
            var singularGrounded = false
            val unitPricing: Boolean
            val halfBd = BigDecimal("0.5")

            if (isSource) {
                unitPricing = qtyDaUnitPricingRe.containsMatchIn(cleaned)
                cleaned = qtyDaPromoRe.replace(cleaned, " ")
                cleaned = qtyDaClockRe.replace(cleaned, " ")
                cleaned = qtyDaDurationRe.replace(cleaned, " ")
                cleaned = qtyDaOrdinalRe.replace(cleaned, " ")
                cleaned = qtyDaPackUnitRe.replace(cleaned, " ")

                for (m in qtyDaPackOfRe.findAll(cleaned)) {
                    val tok = (m.groupValues[1].ifEmpty { m.groupValues[2] }).lowercase()
                    val v = parseDaCardinal(tok)
                    if (v != null && v >= BigDecimal(2)) pluralCounts.add(v.stripTrailingZeros())
                }
                cleaned = qtyDaPackOfRe.replace(cleaned, " ")

                for (m in qtyDaBundleRe.findAll(cleaned)) {
                    val qt = m.groupValues[1].ifEmpty { "en" }.lowercase()
                    val bt = m.groupValues[2].lowercase()
                    val bk = when (bt) { "dusin" -> "DOZEN"; "par" -> "PAIR"; else -> "SET" }
                    val qv = when {
                        qt.startsWith("halv") -> halfBd
                        qt.all { it.isDigit() } -> qt.toBigDecimal()
                        else -> (qtyDaCardinals[qt] ?: 1).toBigDecimal()
                    }
                    bundles.add(bk to qv.stripTrailingZeros())
                }
                cleaned = qtyDaBundleRe.replace(cleaned, " ")

                for (m in qtyDaMixedFracRe.findAll(cleaned)) {
                    val intVal = parseDaCardinal(m.groupValues[1].lowercase()) ?: continue
                    val ft = m.groupValues[2].lowercase().replace(Regex("""\s+"""), " ")
                    val fracVal = when {
                        ft == "tre kvart" || ft == "3/4" -> BigDecimal("0.75")
                        ft == "en kvart" || ft == "et kvart" || ft == "1/4" -> BigDecimal("0.25")
                        ft == "en halv" || ft == "et halvt" || ft == "1/2" -> halfBd
                        else -> continue
                    }
                    fractions.add(intVal.add(fracVal).stripTrailingZeros())
                }
                cleaned = qtyDaMixedFracRe.replace(cleaned, " ")

                for (m in qtyDaThreeQuarterRe.findAll(cleaned)) fractions.add(BigDecimal("0.75"))
                cleaned = qtyDaThreeQuarterRe.replace(cleaned, " ")
                for (m in qtyDaOneQuarterRe.findAll(cleaned)) fractions.add(BigDecimal("0.25"))
                cleaned = qtyDaOneQuarterRe.replace(cleaned, " ")
                for (m in qtyDaOneAndHalfRe.findAll(cleaned)) fractions.add(BigDecimal("1.5"))
                cleaned = qtyDaOneAndHalfRe.replace(cleaned, " ")

                for (m in qtyDaHalfRe.findAll(cleaned)) fractions.add(halfBd)
                cleaned = qtyDaHalfRe.replace(cleaned, " ")

                for (m in qtyDaPluralRe.findAll(cleaned)) {
                    val tok = (m.groupValues[1].ifEmpty { m.groupValues[2] }).lowercase()
                    val v = parseDaCardinal(tok)
                    if (v != null && v >= BigDecimal(2)) pluralCounts.add(v.stripTrailingZeros())
                }
                cleaned = qtyDaPluralRe.replace(cleaned, " ")

                for (m in qtyDaSingularRe.findAll(cleaned)) {
                    if (m.groupValues[1] == "1") {
                        hasExplicitOne = true
                        singularGrounded = true
                    } else {
                        val noun = m.groupValues[2].lowercase()
                        if (noun.isNotEmpty() && noun !in qtyDaNonItem) singularGrounded = true
                    }
                }
                if (unitPricing) singularGrounded = true
            } else if (qtyCjkRegex.containsMatchIn(cleaned)) {
                unitPricing = qtyZhUnitPricingRe.containsMatchIn(cleaned)
                cleaned = qtyZhDurationOrPriceRe.replace(cleaned, " ")
                for (m in qtyZhMixedFracRe.findAll(cleaned)) {
                    val intVal = parseQtyDecimal(m.groupValues[1]) ?: continue
                    val fracVal = when (m.groupValues[2]) {
                        "四分之三", "3/4" -> BigDecimal("0.75")
                        "四分之一", "1/4" -> BigDecimal("0.25")
                        "二分之一", "半", "1/2" -> halfBd
                        else -> continue
                    }
                    fractions.add(intVal.add(fracVal).stripTrailingZeros())
                }
                cleaned = qtyZhMixedFracRe.replace(cleaned, " ")

                for (m in qtyZhThreeQuarterRe.findAll(cleaned)) fractions.add(BigDecimal("0.75"))
                cleaned = qtyZhThreeQuarterRe.replace(cleaned, " ")
                for (m in qtyZhOneQuarterRe.findAll(cleaned)) fractions.add(BigDecimal("0.25"))
                cleaned = qtyZhOneQuarterRe.replace(cleaned, " ")
                for (m in qtyZhOneAndHalfRe.findAll(cleaned)) fractions.add(BigDecimal("1.5"))
                cleaned = qtyZhOneAndHalfRe.replace(cleaned, " ")

                for (m in qtyZhHalfRe.findAll(cleaned)) {
                    when (m.groupValues[1]) {
                        "打" -> bundles.add("DOZEN" to halfBd)
                        "双", "对" -> bundles.add("PAIR" to halfBd)
                        "套", "副" -> bundles.add("SET" to halfBd)
                        else -> fractions.add(halfBd)
                    }
                }
                cleaned = qtyZhHalfRe.replace(cleaned, " ")

                for (m in qtyZhBundleRe.findAll(cleaned)) {
                    val nv = parseQtyDecimal(m.groupValues[1])?.stripTrailingZeros() ?: continue
                    val bk = when (m.groupValues[2]) { "打" -> "DOZEN"; "双", "对" -> "PAIR"; else -> "SET" }
                    bundles.add(bk to nv)
                }
                cleaned = qtyZhBundleRe.replace(cleaned, " ")

                for (m in qtyZhCountRe.findAll(cleaned)) {
                    val nv = parseQtyDecimal(m.groupValues[1])?.stripTrailingZeros() ?: continue
                    when {
                        nv.compareTo(BigDecimal.ONE) == 0 -> hasExplicitOne = true
                        nv >= BigDecimal(2) -> pluralCounts.add(nv)
                        nv.compareTo(halfBd) == 0 -> fractions.add(halfBd)
                    }
                }
            } else {
                unitPricing = qtyEnUnitPricingRe.containsMatchIn(cleaned)
                cleaned = qtyEnPromoRe.replace(cleaned, " ")
                cleaned = qtyEnDurationRe.replace(cleaned, " ")
                cleaned = qtyEnOrdinalRe.replace(cleaned, " ")

                for (m in qtyEnPackOfRe.findAll(cleaned)) {
                    val tok = (m.groupValues[1].ifEmpty { m.groupValues[2] }).lowercase()
                    val v = parseEnCardinal(tok)
                    if (v != null && v >= BigDecimal(2)) pluralCounts.add(v.stripTrailingZeros())
                }
                cleaned = qtyEnPackOfRe.replace(cleaned, " ")

                for (m in qtyEnBundleRe.findAll(cleaned)) {
                    val qt = m.groupValues[1].ifEmpty { "a" }.lowercase()
                    val bt = m.groupValues[2].lowercase()
                    val bk = when { bt.contains("dozen") -> "DOZEN"; bt.contains("pair") -> "PAIR"; else -> "SET" }
                    val qv = when {
                        qt.startsWith("half") -> halfBd
                        qt.all { it.isDigit() } -> qt.toBigDecimal()
                        else -> (qtyEnCardinals[qt] ?: 1).toBigDecimal()
                    }
                    bundles.add(bk to qv.stripTrailingZeros())
                }
                cleaned = qtyEnBundleRe.replace(cleaned, " ")

                for (m in qtyEnMixedFracRe.findAll(cleaned)) {
                    val intVal = parseEnCardinal(m.groupValues[1].lowercase()) ?: continue
                    val ft = m.groupValues[2].lowercase().replace(Regex("""[-\s]+"""), " ")
                    val fracVal = when {
                        ft == "three quarters" || ft == "3/4" -> BigDecimal("0.75")
                        ft == "a quarter" || ft == "one quarter" || ft == "1/4" -> BigDecimal("0.25")
                        ft == "a half" || ft == "1/2" -> halfBd
                        else -> continue
                    }
                    fractions.add(intVal.add(fracVal).stripTrailingZeros())
                }
                cleaned = qtyEnMixedFracRe.replace(cleaned, " ")

                for (m in qtyEnThreeQuarterRe.findAll(cleaned)) fractions.add(BigDecimal("0.75"))
                cleaned = qtyEnThreeQuarterRe.replace(cleaned, " ")
                for (m in qtyEnOneQuarterRe.findAll(cleaned)) fractions.add(BigDecimal("0.25"))
                cleaned = qtyEnOneQuarterRe.replace(cleaned, " ")
                for (m in qtyEnOneAndHalfRe.findAll(cleaned)) fractions.add(BigDecimal("1.5"))
                cleaned = qtyEnOneAndHalfRe.replace(cleaned, " ")

                for (m in qtyEnHalfRe.findAll(cleaned)) {
                    when (m.groupValues[1].lowercase()) {
                        "dozen" -> bundles.add("DOZEN" to halfBd)
                        "pair" -> bundles.add("PAIR" to halfBd)
                        "set" -> bundles.add("SET" to halfBd)
                        else -> fractions.add(halfBd)
                    }
                }
                cleaned = qtyEnHalfRe.replace(cleaned, " ")

                for (m in qtyEnPluralRe.findAll(cleaned)) {
                    val tok = m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } }.lowercase()
                    val v = parseEnCardinal(tok)
                    if (v != null && v >= BigDecimal(2)) pluralCounts.add(v.stripTrailingZeros())
                }
                cleaned = qtyEnPluralRe.replace(cleaned, " ")

                for (m in qtyEnSingularRe.findAll(cleaned)) {
                    if (m.groupValues[1] == "1" || m.value.lowercase().startsWith("one ")) {
                        hasExplicitOne = true
                        singularGrounded = true
                    } else {
                        val noun = m.groupValues[2].lowercase()
                        if (noun.isNotEmpty() && noun !in qtyEnNonItem) singularGrounded = true
                    }
                }
            }
            return CommercialQuantities(
                singularGrounded = singularGrounded,
                hasExplicitOne = hasExplicitOne,
                pluralCounts = pluralCounts.sorted(),
                bundles = bundles.sortedWith(compareBy({ it.first }, { it.second })),
                fractions = fractions.sorted(),
                unitPricing = unitPricing
            )
        }

        private fun hasUnpromptedCommercialQuantities(
            srcText: String,
            srcSpans: List<SpanMoneyMention>,
            outText: String,
            outSpans: List<SpanMoneyMention>
        ): String? {
            val sq = extractCommercialQuantities(srcText, srcSpans, isSource = true)
            val oq = extractCommercialQuantities(outText, outSpans, isSource = false)

            fun eqSet(q: CommercialQuantities): Set<String> {
                val s = mutableSetOf<String>()
                q.pluralCounts.forEach { s.add(canonicalDecimalKey(it)) }
                q.bundles.forEach { (k, n) ->
                    when (k) {
                        "DOZEN" -> s.add(canonicalDecimalKey(n.multiply(BigDecimal(12))))
                        "PAIR" -> s.add(canonicalDecimalKey(n.multiply(BigDecimal(2))))
                    }
                }
                return s
            }
            val srcEq = eqSet(sq)
            val outEq = eqSet(oq)

            val srcB = sq.bundles.groupingBy { "${it.first}:${canonicalDecimalKey(it.second)}" }.eachCount()
            val outB = oq.bundles.groupingBy { "${it.first}:${canonicalDecimalKey(it.second)}" }.eachCount()
            for ((k, cnt) in outB) {
                if (cnt > (srcB[k] ?: 0)) {
                    val (bk, bnStr) = k.split(':')
                    val bn = bnStr.toBigDecimal()
                    val eq = when (bk) {
                        "DOZEN" -> canonicalDecimalKey(bn.multiply(BigDecimal(12)))
                        "PAIR" -> canonicalDecimalKey(bn.multiply(BigDecimal(2)))
                        else -> null
                    }
                    if (eq == null || eq !in srcEq) return "unprompted_new_fact:quantity_bundle:$k"
                }
            }
            for ((k, cnt) in srcB) {
                if (cnt > (outB[k] ?: 0)) {
                    val (bk, bnStr) = k.split(':')
                    val bn = bnStr.toBigDecimal()
                    val eq = when (bk) {
                        "DOZEN" -> canonicalDecimalKey(bn.multiply(BigDecimal(12)))
                        "PAIR" -> canonicalDecimalKey(bn.multiply(BigDecimal(2)))
                        else -> null
                    }
                    if (eq == null || eq !in outEq) return "unprompted_new_fact:quantity_bundle_missing:$k"
                }
            }

            if (sq.fractions.map { canonicalDecimalKey(it) } != oq.fractions.map { canonicalDecimalKey(it) }) {
                return "unprompted_new_fact:quantity_fraction_mismatch"
            }

            val srcP = sq.pluralCounts.groupingBy { canonicalDecimalKey(it) }.eachCount()
            val outP = oq.pluralCounts.groupingBy { canonicalDecimalKey(it) }.eachCount()
            for ((k, cnt) in outP) {
                if (cnt > (srcP[k] ?: 0) && k !in srcEq) return "unprompted_new_fact:quantity_plural_added:$k"
            }
            for ((k, cnt) in srcP) {
                if (cnt > (outP[k] ?: 0) && k !in outEq) return "unprompted_new_fact:quantity_plural_dropped:$k"
            }

            if (oq.hasExplicitOne && !sq.singularGrounded && !sq.hasExplicitOne) {
                return "unprompted_new_fact:quantity_ungrounded_one"
            }
            return null
        }

        private fun hasUnpromptedToolModifiers(srcText: String, outText: String): Boolean {
            if (!genericHandToolCueRegex.containsMatchIn(srcText) || !genericHandToolCueRegex.containsMatchIn(outText)) {
                return false
            }
            return toolSpecialtyModifiers.any { (_, rx) -> rx.containsMatchIn(outText) && !rx.containsMatchIn(srcText) }
        }

        private val accessoryConceptRules: List<Pair<Regex, String>> = listOf(
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:strømadapter\w*|strømforsyning\w*|power\s+(?:adapters?|supplies?|supply))(?![\p{L}\p{N}_])|电源适配器|适配器""") to "ACC:POWER_ADAPTER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:oplader\w*|lader(?:en|e|ne)?|chargers?)(?![\p{L}\p{N}_])|充电器""") to "ACC:CHARGER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:batteripakk\w*|batteri\w*|batter(?:y|ies)(?:\s+packs?)?)(?![\p{L}\p{N}_])|电池组|电池包|电池""") to "ACC:BATTERY",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:rengøringsbørste\w*|rensebørste\w*|børste\w*|cleaning\s+brush(?:es)?|brush(?:es)?)(?![\p{L}\p{N}_])|清洁刷|毛刷|刷子?""") to "ACC:CLEANING_BRUSH",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:strømkabel\w*|ladekabel\w*|usb-?kabel\w*|kabel\w*|kabler\w*|ledning\w*|power\s+cords?|charging\s+cables?|cables?|cords?)(?![\p{L}\p{N}_])|电源线|充电线|数据线|连接线|电线""") to "ACC:CABLE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:filterpos\w*|filter\s+bags?)(?![\p{L}\p{N}_])|过滤袋|滤袋|尘袋""") to "ACC:FILTER_BAG",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:\p{L}*filt(?:er|ret|re|rene)|(?:water\s+)?filters?)(?![\p{L}\p{N}_])|水过滤器|滤水器|滤水芯|过滤网|滤网|滤芯|过滤器""") to "ACC:FILTER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:støvpose\w*|opbevaringspose\w*|bæretaske\w*|pose(?:n|r|rne)?|dust\s+bags?|storage\s+bags?|bags?)(?![\p{L}\p{N}_])|集尘袋|收纳袋|防尘袋|袋子?""") to "ACC:BAG",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:\p{L}*(?:mundstykk|dyse)\w*|(?:soap\s+|spray\s+|foam\s+)?nozzles?)(?![\p{L}\p{N}_])|皂液喷嘴|喷嘴|吸嘴|吸头|风嘴""") to "ACC:NOZZLE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:\p{L}*låg(?:et|ene)?|lids?|covers?)(?![\p{L}\p{N}_])|防溅盖|盖子|杯盖|锅盖""") to "ACC:LID",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:opbevaringskuffert\w*|bærekuffert\w*|kuffert\w*|etui\w*|taske\w*|carrying\s+cases?|cases?)(?![\p{L}\p{N}_])|收纳盒|便携箱|便携包|保护壳|工具箱|盒子""") to "ACC:CASE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:bordstativ\w*|stander\w*|stativ\w*|holder\w*|stands?)(?![\p{L}\p{N}_])|支架|底座""") to "ACC:STAND",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:vægbeslag\w*|beslag\w*|brackets?|mounts?)(?![\p{L}\p{N}_])|挂架|壁挂架""") to "ACC:MOUNT",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:brugsanvisning\w*|vejledning\w*|manual\w*|user\s+manuals?|instructions?)(?![\p{L}\p{N}_])|说明书|使用手册|手册""") to "ACC:MANUAL",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:savklinge\w*|knivblad\w*|klinge\w*|blades?)(?![\p{L}\p{N}_])|锯片|刀片""") to "ACC:BLADE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:tilbehør\w*|forsats\w*|attachments?|accessor(?:y|ies))(?![\p{L}\p{N}_])|配件头|配件|附件""") to "ACC:ATTACHMENT",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:borebit\w*|bitssæt\w*|skruebit\w*|drill\s+bits?|bit\s+sets?|bits?)(?![\p{L}\p{N}_])|批头套装|批头组|螺丝批头|批头|钻头""") to "ACC:BIT",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:reservedel\w*|spare\s+parts?|replacement\s+parts?)(?![\p{L}\p{N}_])|备用零件|替换件|备件""") to "ACC:SPARE_PART",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:kurv(?:e|en|ene)?|baskets?)(?![\p{L}\p{N}_])|车篮|篮子|筐""") to "ACC:BASKET",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:hjelm(?:e|en|ene)?|helmets?)(?![\p{L}\p{N}_])|头盔|安全帽""") to "ACC:HELMET",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:lås(?:e|en|ene)?|locks?)(?![\p{L}\p{N}_])|车锁|锁具?""") to "ACC:LOCK",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:pløk(?:ker|ken|kerne)?|pegs?)(?![\p{L}\p{N}_])|地钉|帐篷钉""") to "ACC:PEGS",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:handsk\w*|gloves?)(?![\p{L}\p{N}_])|手套""") to "ACC:GLOVES",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:\p{L}*(?:sele\w*|rem(?:me|men)?)|shoulder\s+straps?|straps?)(?![\p{L}\p{N}_])|肩带|背带|绑带""") to "ACC:STRAP",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:teleskoprør\w*|forlængerrør\w*|telescopic\s+tubes?|extension\s+tubes?|suction\s+tubes?)(?![\p{L}\p{N}_])|伸缩管|延长管""") to "ACC:TUBE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:slang\w*|hoses?)(?![\p{L}\p{N}_])|软管|水管""") to "ACC:HOSE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:læskærm\w*|vindskærm\w*|windscreens?|windshields?)(?![\p{L}\p{N}_])|防风板|挡风板|防风罩|挡风罩""") to "ACC:WINDSCREEN",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:gastænder\w*|tænder\w*|gas\s+igniters?|igniters?|ignitors?)(?![\p{L}\p{N}_])|气体点火器|电子打火器|点火器""") to "ACC:IGNITER",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:\p{L}*lanse\w*|(?:angled\s+|spray\s+)?lances?|spray\s+wands?)(?![\p{L}\p{N}_])|弯头喷枪|弯杆|喷枪杆|喷杆""") to "ACC:LANCE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:dybdestop\w*|depth\s+stops?|depth\s+gauges?)(?![\p{L}\p{N}_])|深度限位器|限深器|深度尺""") to "ACC:DEPTH_STOP",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:spaltekniv\w*|riving\s+knives?|riving\s+knife)(?![\p{L}\p{N}_])|分料刀""") to "ACC:RIVING_KNIFE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:tragt\w*|funnels?)(?![\p{L}\p{N}_])|漏斗""") to "ACC:FUNNEL",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:si(?:en|er|erne)?|sigte\w*|sieves?|strainers?)(?![\p{L}\p{N}_])|滤网筛|筛网|筛子""") to "ACC:SIEVE",
            Regex("""(?iu)(?<![\p{L}\p{N}_])(?:(?:skrue|fast|svensk|gaffel|ring|top)nøgl\w*|wrench(?:es)?|spanners?)(?![\p{L}\p{N}_])|扳手""") to "ACC:WRENCH"
        )
        private val accClauseSplitRegex = Regex(
            """(?iu)(?:[.。!！?？,，;；]|\b(?:men|but|however|except|whereas|while)\b|但是|不过|然而|但|而|却|除了)"""
        )
        private val accCueRegex = Regex(
            """(?iu)(?<EXC>\b(?:uden|ekskl\.?|eksklusiv\w*|ikke\s+inkl\.?|ikke\s+inkluderet|ikke\s+med|ingen|intet|without|w/o|neither|nor|not\s+includ\w*|exclud(?:es?|ing|ed))\b|不附带|不附|不含|不包含|不包括|不带|不配备|不配|未含|未包含|未附带|没有|无(?=[\s\u4E00-\u9FFF]))|(?<INC>\b(?:leveres\s+med|inkl\.?|inkluderet|inkluderer|inklusive|omfatter|indeholder|med|comes?\s+with|supplied\s+with|includ(?:es?|ing|ed)|with)\b|附带|自带|配有|配备|配以|(?<!适)配(?!器|件|送|置|方)|包含|包括|内含|含(?!税|增值税|消费税)|(?<![不未皮表胶领宽磁])带(?!式|动|来|领|子))"""
        )
        private val accPostExcRegex = Regex(
            """(?iu)\b(?:følger\s+ikke\s+med|medfølger\s+ikke|er\s+ikke\s+inkluderet|is\s+not\s+included|are\s+not\s+included|not\s+included)\b"""
        )
        private val accPostIncRegex = Regex(
            """(?iu)\b(?:følger\s+med|medfølger|er\s+inkluderet|is\s+included|are\s+included)\b"""
        )

        private fun extractAccessoryPolarities(text: String): Map<String, Set<String>> {
            val result = mutableMapOf<String, MutableSet<String>>()
            val masked = maskCommercialPunctuation(text)
            for (rawClause in accClauseSplitRegex.split(masked)) {
                val clause = unmaskCommercialPunctuation(rawClause).trim()
                if (clause.isEmpty()) continue
                val cues = accCueRegex.findAll(clause).map { m ->
                    val pol = if (m.groups["EXC"] != null) "EXC" else "INC"
                    Triple(m.range.first, m.range.last + 1, pol)
                }.toList()
                val accHits = mutableListOf<Triple<Int, Int, String>>()
                for ((rx, key) in accessoryConceptRules) {
                    for (m in rx.findAll(clause)) {
                        val s = m.range.first
                        val e = m.range.last + 1
                        if (accHits.any { s < it.second && e > it.first }) continue
                        accHits.add(Triple(s, e, key))
                    }
                }
                if (accHits.isEmpty()) continue
                val postExc = accPostExcRegex.find(clause)
                val postInc = accPostIncRegex.find(clause)
                for ((s, e, key) in accHits.sortedBy { it.first }) {
                    val prevCue = cues.lastOrNull { it.second <= s }
                    val pol = when {
                        prevCue != null -> prevCue.third
                        postExc != null && postExc.range.first >= e -> "EXC"
                        postInc != null && postInc.range.first >= e -> "INC"
                        else -> continue
                    }
                    result.getOrPut(key) { mutableSetOf() }.add(pol)
                }
            }
            return result
        }

        private val accCoordSplitRegex = Regex(
            """(?iu)(?:\s+(?:og|eller|and|or)\s+|\s*&\s*|\s*[/、]\s*|和|及|以及|与|跟|或者|或)"""
        )
        private val accNonItemRegex = Regex(
            """(?iu)(?:\b(?:moms|\w*skat\w*|\w*afgift\w*|told\w*|varme|strøm|vand|levering\w*|forsendelse\w*|fragt\w*|porto|depositum|betaling\w*|garanti\w*|\w*rabat\w*|pris\w*|\w*gebyr\w*|\w*tillæg\w*|omkostning\w*|afhentning\w*|forsikring\w*|retur\w*|afbestilling\w*|annuller\w*|ombytning\w*|udskiftning\w*|refusion\w*|refunder\w*|gratis|morgenmad\w*|frokost\w*|middag\w*|drikkepenge|pakke\w*|opstilling\w*|installation\w*|vedligehold\w*|abonnement\w*|deltager\w*|person\w*|gæst\w*|medlem\w*|koster|sælges|betaler|udlejes|vat|\w*tax\w*|customs|dut(?:y|ies)|heat(?:ing)?|electric(?:ity)?|water(?!\s+(?:filter|pump|tank|hose|nozzle|pipe|heater))|shipping|delivery|freight|postage|deposit|payment|warrant\w*|\w*discount\w*|price|\w*fees?|charges?|pickup|returns?|refund\w*|cancel\w*|exchange\w*|replacement\w*|free|insurance|service|surcharges?|extra\s+cost|breakfast|lunch|dinner|tips?|gratuity|package|handling|installation|maintenance|subscription|participants?|persons?|guests?|members?|costs?|sells?|pays?|rents?)\b|取暖费|暖气费|电费|水费|配送|送货|运费|邮费|增值税|税费|关税|税|押金|保证金|安装|维护|保养|手续费|服务费|附加费|额外费用|退款|退货|退换|更换|换货|取消|自提|现金|折扣|优惠|保修|保险|另收|小费|免费|早餐|午餐|晚餐|套餐)"""
        )
        private val accTrailingNoiseRegex = Regex(
            """(?iu)\s*(?:\b(?:og|and)\s+(?:kan|må|skal|vil|er|var|bliver|har|får|can|may|will|must|should|is|are|was|were|has|have|be)\b.*|\b(?:og|and)\s+.*\b(?:koster|costs?|sælges|sells?|betaler|pays?|udlejes|rents?)\b.*|\b(?:til|for|at|på|in|ved|om|med|fra|der|som|hvis|when|if|that|which)\b.*|并(?:可|能|将|会|在|于|需|须|应|享受|支持|提供).*|售价.*|价格.*|共.*|总计.*|合计.*|自提.*|仅.*)$"""
        )
        private val accOnlyNumOrMoneyRegex = Regex(
            """(?iu)^[\s\d.,:/+-]*(?:kr\.?|dkk|eur|usd|gbp|sek|nok|kroner?|øre|元|克朗|欧元|美元|英镑|%|％|timer?|dage?|uger?|måneder?|år|hours?|days?|weeks?|months?|years?|小时|天|周|月|年|styk|stk\.?|pieces?|items?|个|件|张|箱|盒|瓶|罐|套|双|盘|袋)?[\s\d.,]*$"""
        )
        private val accLeadQuantifierDaEnRegex = Regex(
            """(?iu)^(?:en|et|én|den|det|de|to|tre|fire|fem|seks|syv|otte|ni|ti|a|an|the|one|two|three|four|five|six|seven|eight|nine|ten|any|some|no|neither|nor|both|either|\d+)\s+"""
        )
        private val accLeadQuantifierZhRegex = Regex(
            """^(?:一|二|两|三|四|五|六|七|八|九|十|\d+)[个只件台把条张支块根盒箱包袋瓶罐桶卷套副双对打份]\s*"""
        )
        private val accMedCueRegex = Regex("""(?iu)^med$""")
        private val accFolgerCueRegex = Regex("""(?iu)\bfølger\b""")

        private fun countOpenAccessoryItems(segment: String): Int {
            val seg = accTrailingNoiseRegex.replace(segment.trim(), "").trim()
            if (seg.isEmpty()) return 0
            var count = 0
            for (rawPart in accCoordSplitRegex.split(seg)) {
                val p = rawPart.trim()
                if (p.isEmpty()) continue
                var cleaned = accLeadQuantifierDaEnRegex.replace(p, "").trim()
                cleaned = accLeadQuantifierZhRegex.replace(cleaned, "").trim()
                cleaned = cleaned.trim(' ', '.', ',', ':', ';', '!', '?', '(', ')', '[', ']', '{', '}', '"', '\'', '`', '—', '–', '-')
                if (cleaned.isEmpty()) continue
                if (accNonItemRegex.containsMatchIn(cleaned)) continue
                if (accOnlyNumOrMoneyRegex.matches(cleaned)) continue
                count++
            }
            return count
        }

        private fun extractOpenAccessorySlots(text: String): Pair<Int, Int> {
            var incCount = 0
            var excCount = 0
            val masked = maskCommercialPunctuation(text)
            for (rawClause in accClauseSplitRegex.split(masked)) {
                val clause = unmaskCommercialPunctuation(rawClause).trim()
                if (clause.isEmpty()) continue
                val postExc = accPostExcRegex.find(clause)
                val postInc = accPostIncRegex.find(clause)
                val cues = accCueRegex.findAll(clause).map { m ->
                    val pol = if (m.groups["EXC"] != null) "EXC" else "INC"
                    Triple(m.range.first, m.range.last + 1, pol)
                }.filter { (cs, ce, _) ->
                    (postExc == null || cs < postExc.range.first || ce > postExc.range.last + 1) &&
                        (postInc == null || cs < postInc.range.first || ce > postInc.range.last + 1)
                }.toList()
                if (cues.isEmpty()) {
                    if (postExc != null) {
                        excCount += countOpenAccessoryItems(clause.substring(0, postExc.range.first))
                    } else if (postInc != null) {
                        incCount += countOpenAccessoryItems(clause.substring(0, postInc.range.first))
                    }
                    continue
                }
                for (i in cues.indices) {
                    val (cs, ce, pol) = cues[i]
                    if (pol == "INC" && accMedCueRegex.matches(clause.substring(cs, ce)) && accFolgerCueRegex.containsMatchIn(clause.substring(0, cs))) {
                        continue
                    }
                    val segEnd = if (i + 1 < cues.size) cues[i + 1].first else clause.length
                    val n = countOpenAccessoryItems(clause.substring(ce, segEnd))
                    if (pol == "EXC") excCount += n else incCount += n
                }
            }
            return incCount to excCount
        }

        private fun detectAccessoryPolarityMismatches(src: String, out: String): List<String> {
            val sp = extractAccessoryPolarities(src)
            val op = extractAccessoryPolarities(out)
            val issues = mutableListOf<String>()
            for (key in (sp.keys union op.keys).sorted()) {
                val sv = sp[key]
                val ov = op[key]
                when {
                    ov == null -> issues.add("accessory_missing:$key:src=${sv!!.sorted()}")
                    sv == null -> issues.add("accessory_added:$key:out=${ov.sorted()}")
                    sv != ov -> issues.add("accessory_polarity_mismatch:$key:src=${sv.sorted()}:out=${ov.sorted()}")
                }
            }
            if (issues.isNotEmpty()) return issues
            val sSlots = extractOpenAccessorySlots(src)
            val oSlots = extractOpenAccessorySlots(out)
            if (sSlots != oSlots && (sSlots.first + sSlots.second > 0 || oSlots.first + oSlots.second > 0)) {
                issues.add("accessory_slot_count_mismatch:src=$sSlots:out=$oSlots")
            }
            return issues
        }

        private val ratePeriodStop = """(?:måned\w*|mdr\.?|ug(?:e|er|en)|dag(?:e|en)?|døgn\w*|nat|natten|nætt\w*|år(?:et|ene)?|time(?:r|n)?|minut(?:ter|tet)?|sekund(?:er|et)?|kvartal\w*|sæson\w*|month\w*|week\w*|day\w*|night\w*|year\w*|hour\w*|minute\w*|second\w*|quarter\w*|annum|afhentning\w*|levering\w*|ordre\w*|bestilling\w*|hold|gruppe\w*|gang\w*|delivery|shipping|pickup|order|booking|session|visit)"""
        private val ratePerNightDaRegex = Regex("""(?iu)\b(?:pr\.?|per)\s+(?:nat|natten)\b|\bover\s+nat\b""")
        private val ratePerNightEnRegex = Regex("""(?iu)\b(?:per\s+night|a\s+night|nightly)\b""")
        private val ratePerNightZhRegex = Regex("""每晚|每夜|按晚|按夜""")
        private val ratePerDayDaRegex = Regex("""(?iu)\b(?:pr\.?|per)\s+(?:dag|døgn)\b|\bom\s+(?:dagen|døgnet)\b|\bdaglig\w*\b""")
        private val ratePerDayEnRegex = Regex("""(?iu)\b(?:per\s+(?:day|24\s*hours?)|daily)\b""")
        private val ratePerDayZhRegex = Regex("""每天|每日|按天|按日|每\s*24\s*小时|每二十四小时""")
        private val ratePerUnitDaRegex = Regex("""(?iu)\b(?:pr\.?|per)\s+(?!$ratePeriodStop\b)(?:stk\.?|styk|stykke|[a-zæøå][a-zæøå-]*)\b|\bstykket\b|\bhvert?\s+(?!alle\b|alt\b|dag\b|døgn\b|nat\b|uge\b|måned\b|år\b|time\b|gang\b)[a-zæøå][a-zæøå-]*\b""")
        private val ratePerUnitEnRegex = Regex("""(?iu)\b(?:per\s+(?!$ratePeriodStop\b)[a-z][a-z-]*|each(?:\s+[a-z][a-z-]*)?|apiece|unit\s+price)\b""")
        private val ratePerUnitZhRegex = Regex("""(?:每|按)(?:张|件|个|只|位|名|人|罐|瓶|盒|箱|包|袋|桶|卷|盘|份|套|副|双|对|打|支|把|条|根|块|台|本|册|页|颗|粒|片|枚|杯|碗|道|间|席|座|课|听|管|托盘|辆)|单价""")
        private val rateTotalDaRegex = Regex("""(?iu)\b(?:i\s+alt|samlet|tilsammen|totalt?|for\s+alle\b)""")
        private val rateTotalEnRegex = Regex("""(?iu)\b(?:in\s+total|total(?:ing|ling)?|altogether|combined|for\s+all\b)""")
        private val rateTotalZhRegex = Regex("""(?:一共|总共|共计|共收|共需|合计|总计|总价)""")
        private val rateSubSplitRegex = Regex("""(?iu)(?:[.。!！?？,，;；]|\b(?:men|but|however|whereas|while|og|and|samt|plus|svarende\s+til|hvilket\s+svarer\s+til|altså)\b|以及|同时|折合|相当于|另收|另外)""")

        private fun extractRateBasisForSpan(text: String, span: SpanMoneyMention, allSpans: List<SpanMoneyMention>, isSource: Boolean, english: Boolean): String? {
            val masked = maskCommercialPunctuation(text)
            var lo = 0
            var hi = text.length
            var idx = 0
            for (part in rateSubSplitRegex.split(masked)) {
                val end = idx + part.length
                if (span.start in idx..end) {
                    lo = idx
                    hi = end.coerceAtMost(text.length)
                    break
                }
                val nextMatch = rateSubSplitRegex.find(masked, end)
                idx = if (nextMatch != null && nextMatch.range.first == end) nextMatch.range.last + 1 else end + 1
            }
            val seg = text.substring(lo, hi)
            fun classify(s: String): String? {
                val bases = mutableSetOf<String>()
                if (when { isSource -> ratePerNightDaRegex.containsMatchIn(s); english -> ratePerNightEnRegex.containsMatchIn(s); else -> ratePerNightZhRegex.containsMatchIn(s) }) bases.add("PER_NIGHT")
                if (when { isSource -> ratePerDayDaRegex.containsMatchIn(s); english -> ratePerDayEnRegex.containsMatchIn(s); else -> ratePerDayZhRegex.containsMatchIn(s) }) bases.add("PER_DAY")
                if (when { isSource -> ratePerUnitDaRegex.containsMatchIn(s); english -> ratePerUnitEnRegex.containsMatchIn(s); else -> ratePerUnitZhRegex.containsMatchIn(s) }) bases.add("PER_UNIT")
                if (when { isSource -> rateTotalDaRegex.containsMatchIn(s); english -> rateTotalEnRegex.containsMatchIn(s); else -> rateTotalZhRegex.containsMatchIn(s) }) bases.add("TOTAL")
                return when (bases.size) {
                    1 -> bases.first()
                    0 -> null
                    else -> "AMBIGUOUS"
                }
            }
            val local = classify(seg)
            if (local != null && local != "AMBIGUOUS") return local
            if (local == "AMBIGUOUS") return "AMBIGUOUS"
            if (allSpans.size == 1) {
                val bounds = clauseBoundsFor(text, span.mention.startIndex)
                return classify(text.substring(bounds.first, (bounds.last + 1).coerceAtMost(text.length)))
            }
            return null
        }

        private fun detectRateBasisMismatches(
            src: String,
            srcSpans: List<SpanMoneyMention>,
            out: String,
            outSpans: List<SpanMoneyMention>,
            englishTgt: Boolean
        ): Boolean {
            if (srcSpans.isEmpty() || srcSpans.size != outSpans.size) return false
            val srcMap = srcSpans.map { moneyPriceKey(it.mention) to extractRateBasisForSpan(src, it, srcSpans, true, false) }
                .sortedWith(compareBy({ it.first }, { it.second ?: "" }))
            val outMap = outSpans.map { moneyPriceKey(it.mention) to extractRateBasisForSpan(out, it, outSpans, false, englishTgt) }
                .sortedWith(compareBy({ it.first }, { it.second ?: "" }))
            for ((sPair, oPair) in srcMap.zip(outMap)) {
                if (sPair.first != oPair.first) return true
                if (sPair.second == "AMBIGUOUS" || oPair.second == "AMBIGUOUS") return true
                if (sPair.second != null && oPair.second != null && sPair.second != oPair.second) return true
            }
            return false
        }

        private fun canElidePeriodRentalSubject(
            srcText: String,
            tgtText: String,
            srcAnalysis: CommercialAnalysis,
            tgtAnalysis: CommercialAnalysis,
            srcMoneySpans: List<SpanMoneyMention>,
            tgtMoneySpans: List<SpanMoneyMention>
        ): Boolean {
            if (srcMoneySpans.size != 1 || tgtMoneySpans.size != 1) return false
            if (saleActionCueRegex.containsMatchIn(srcText) || saleActionCueRegex.containsMatchIn(tgtText)) return false
            val sSubj = srcAnalysis.spanSubjects[srcMoneySpans[0].mention.startIndex] ?: ""
            val tSubj = tgtAnalysis.spanSubjects[tgtMoneySpans[0].mention.startIndex] ?: ""
            if (!((sSubj == "ITEM:RENT" && tSubj.isEmpty()) || (sSubj.isEmpty() && tSubj == "ITEM:RENT"))) return false
            val sPeriods = srcAnalysis.unanchored.periods + srcAnalysis.priceGroups.flatMap { it.data.periods }
            val tPeriods = tgtAnalysis.unanchored.periods + tgtAnalysis.priceGroups.flatMap { it.data.periods }
            return sPeriods.isNotEmpty() && sPeriods == tPeriods
        }

        private val boundLowerDaRegex = Regex("""(?iu)\b(?:mindst|minimum|min\.?|ikke\s+under|fra\s+mindst)\b""")
        private val boundLowerEnRegex = Regex("""(?iu)\b(?:at\s+least|minimum|min\.?|no\s+less\s+than|not\s+less\s+than)\b""")
        private val boundLowerZhRegex = Regex("""至少|不少于|最低|起码|不低于""")
        private val boundUpperDaRegex = Regex("""(?iu)\b(?:højst|maks\.?|max\.?|maksimum|ikke\s+over)\b|\b(?:op\s+til|indtil)\b(?!\s+\d+(?:[.,]\d+)?\s*(?:time|dag|uge|måned|mdr)\w*\s+(?:før|inden|efter)\b)""")
        private val boundUpperEnRegex = Regex("""(?iu)\b(?:at\s+most|maximum|max\.?|no\s+more\s+than|not\s+more\s+than)\b|\bup\s+to\b(?!\s+\d+(?:[.,]\d+)?\s*(?:hour|hr|day|week|wk|month|mo)\w*\s+(?:before|prior|after)\b)""")
        private val boundUpperZhRegex = Regex("""至多|最多|不超过|上限|封顶|不高于""")
        private val accrualStartedDaRegex = Regex("""(?iu)\bpåbegyndt\w*\b""")
        private val accrualStartedEnRegex = Regex("""(?iu)\b(?:commenced|started|partial)\s+(?:hour|day|week|month|period|24\s*hours?)\b""")
        private val accrualStartedZhRegex = Regex("""不满.{0,6}按|不足.{0,6}按|每不满|按开始""")
        private val accrualFullDaRegex = Regex("""(?iu)\bfuld(?:t|e)?\s+(?:dag|døgn|time|uge|måned)\b""")
        private val accrualFullEnRegex = Regex("""(?iu)\b(?:each|every)\s+full\s+(?:hour|day|week|month|24\s*hours?)\b""")
        private val accrualFullZhRegex = Regex("""每满""")

        private fun detectBoundOrAccrualMismatch(src: String, out: String, english: Boolean): Boolean {
            val sLower = boundLowerDaRegex.containsMatchIn(src)
            val sUpper = boundUpperDaRegex.containsMatchIn(src)
            val oLower = if (english) boundLowerEnRegex.containsMatchIn(out) else boundLowerZhRegex.containsMatchIn(out)
            val oUpper = if (english) boundUpperEnRegex.containsMatchIn(out) else boundUpperZhRegex.containsMatchIn(out)
            if (sLower != oLower || sUpper != oUpper) return true
            val sStart = accrualStartedDaRegex.containsMatchIn(src)
            val sFull = accrualFullDaRegex.containsMatchIn(src)
            val oStart = if (english) accrualStartedEnRegex.containsMatchIn(out) else accrualStartedZhRegex.containsMatchIn(out)
            val oFull = if (english) accrualFullEnRegex.containsMatchIn(out) else accrualFullZhRegex.containsMatchIn(out)
            if (sFull != oFull) return true
            if (sStart && oFull) return true
            return false
        }

        internal fun verifyExplicitDanishAmounts(mtSource: String, output: String, targetLang: String) {
            val english = when (targetLang) {
                "中文", "Chinese" -> false
                "英语", "English" -> true
                else -> return
            }

            val srcMoneySpans = extractDanishMoneySpans(mtSource)
            val tgtMoneySpans = extractTargetMoneySpans(output, english)
            val srcAnalysis = extractCommercialAnalysis(mtSource, srcMoneySpans, isSource = true, english = false)
            val tgtAnalysis = extractCommercialAnalysis(output, tgtMoneySpans, isSource = false, english = english)
            if (srcAnalysis.hasAmbiguousBinding || tgtAnalysis.hasAmbiguousBinding) {
                throw NumberReviewRequired("AMBIGUOUS_FEE_BINDING")
            }

            val elideRent = canElidePeriodRentalSubject(mtSource, output, srcAnalysis, tgtAnalysis, srcMoneySpans, tgtMoneySpans)
            val hasAnySubject = !elideRent && (
                srcAnalysis.spanSubjects.values.any { it.isNotEmpty() } ||
                    tgtAnalysis.spanSubjects.values.any { it.isNotEmpty() }
                )

            if (srcMoneySpans.isNotEmpty()) {
                val srcAmountKeys = srcMoneySpans.map { moneyPriceKey(it.mention) }
                val tgtAmountKeys = tgtMoneySpans.map { moneyPriceKey(it.mention) }
                val allowClauseReorder =
                    (countMoneySentences(mtSource, srcMoneySpans) >= 2 &&
                        countMoneySentences(output, tgtMoneySpans) >= 2) ||
                        (countMoneyClauses(mtSource, srcMoneySpans) >= 2 &&
                            countMoneyClauses(output, tgtMoneySpans) >= 2)
                val allowDualRoleReorder = !hasAnySubject &&
                    srcMoneySpans.size >= 2 &&
                    srcMoneySpans.size == tgtMoneySpans.size &&
                    srcAmountKeys.sorted() == tgtAmountKeys.sorted() &&
                    run {
                        val sRoles = srcMoneySpans.map { extractRateBasisForSpan(mtSource, it, srcMoneySpans, true, false) ?: "" }
                        val tRoles = tgtMoneySpans.map { extractRateBasisForSpan(output, it, tgtMoneySpans, false, english) ?: "" }
                        sRoles.any { it.isNotEmpty() } && sRoles.toSet().size == sRoles.size &&
                            srcMoneySpans.indices.map { srcAmountKeys[it] to sRoles[it] }.sortedWith(compareBy({ it.first }, { it.second })) ==
                            tgtMoneySpans.indices.map { tgtAmountKeys[it] to tRoles[it] }.sortedWith(compareBy({ it.first }, { it.second }))
                    }
                val allowReorder = allowClauseReorder || allowDualRoleReorder
                val amountsMatch = if (hasAnySubject) {
                    val srcSubjPrices = srcMoneySpans.map {
                        (srcAnalysis.spanSubjects[it.mention.startIndex] ?: "") to moneyPriceKey(it.mention)
                    }.sortedWith(compareBy({ it.first }, { it.second }))
                    val tgtSubjPrices = tgtMoneySpans.map {
                        (tgtAnalysis.spanSubjects[it.mention.startIndex] ?: "") to moneyPriceKey(it.mention)
                    }.sortedWith(compareBy({ it.first }, { it.second }))
                    srcSubjPrices == tgtSubjPrices
                } else if (allowReorder) {
                    srcAmountKeys.sorted() == tgtAmountKeys.sorted()
                } else {
                    srcAmountKeys == tgtAmountKeys
                }
                if (!amountsMatch) {
                    throw NumberReviewRequired("AMOUNT_MISMATCH")
                }

                if (detectRateBasisMismatches(mtSource, srcMoneySpans, output, tgtMoneySpans, english)) {
                    throw NumberReviewRequired("AMOUNT_MISMATCH")
                }

                if (detectBoundOrAccrualMismatch(mtSource, output, english)) {
                    throw NumberReviewRequired("AMOUNT_MISMATCH")
                }

                val srcDirected = extractDirectedPriceChanges(mtSource, srcMoneySpans, isSource = true, english = false)
                val tgtDirected = extractDirectedPriceChanges(output, tgtMoneySpans, isSource = false, english = english)
                if (srcDirected != tgtDirected) {
                    throw NumberReviewRequired("AMOUNT_MISMATCH")
                }

                val srcHasNegation = hasNegationCue(mtSource, daNegationCueRegex)
                val tgtNegRegex = if (english) enNegationCueRegex else zhNegationCueRegex
                val tgtHasNegation = hasNegationCue(output, tgtNegRegex)
                if (srcHasNegation != tgtHasNegation) {
                    throw NumberReviewRequired("NEGATION_POLARITY_MISMATCH")
                }

                verifyCommercialBindings(srcAnalysis, tgtAnalysis)

                if (!hasAnySubject) {
                    val srcClauseNegPairs = srcMoneySpans.map { span ->
                        val clause = mtSource.substring(clauseBoundsFor(mtSource, span.mention.startIndex))
                        moneyPriceKey(span.mention) to hasNegationCue(clause, daNegationCueRegex)
                    }
                    val tgtClauseNegPairs = tgtMoneySpans.map { span ->
                        val clause = output.substring(clauseBoundsFor(output, span.mention.startIndex))
                        moneyPriceKey(span.mention) to hasNegationCue(clause, tgtNegRegex)
                    }
                    val clauseNegMatch = if (allowReorder) {
                        srcClauseNegPairs.sortedWith(compareBy({ it.first }, { it.second })) ==
                            tgtClauseNegPairs.sortedWith(compareBy({ it.first }, { it.second }))
                    } else {
                        srcClauseNegPairs == tgtClauseNegPairs
                    }
                    if (!clauseNegMatch) {
                        val srcSpanNeg = srcMoneySpans.map { span ->
                            moneyPriceKey(span.mention) to (srcAnalysis.spanNegations[span.mention.startIndex] ?: false)
                        }
                        val tgtSpanNeg = tgtMoneySpans.map { span ->
                            moneyPriceKey(span.mention) to (tgtAnalysis.spanNegations[span.mention.startIndex] ?: false)
                        }
                        val spanNegMatch = if (allowClauseReorder) {
                            srcSpanNeg.sortedWith(compareBy({ it.first }, { it.second })) ==
                                tgtSpanNeg.sortedWith(compareBy({ it.first }, { it.second }))
                        } else {
                            srcSpanNeg == tgtSpanNeg
                        }
                        val srcHasExcludedPred = srcAnalysis.priceGroups.any { pg -> pg.data.predicates.any { it.second == CommercialPolarity.EXCLUDED } }
                        val tgtHasExcludedPred = tgtAnalysis.priceGroups.any { pg -> pg.data.predicates.any { it.second == CommercialPolarity.EXCLUDED } }
                        val accVerified = extractAccessoryPolarities(mtSource).values.any { "EXC" in it } &&
                            detectAccessoryPolarityMismatches(mtSource, output).isEmpty()
                        if (!(spanNegMatch && ((srcHasExcludedPred && tgtHasExcludedPred) || accVerified))) {
                            throw NumberReviewRequired("NEGATION_POLARITY_MISMATCH")
                        }
                    }
                }
            } else {
                verifyCommercialBindings(srcAnalysis, tgtAnalysis)
            }

            if (detectAccessoryPolarityMismatches(mtSource, output).isNotEmpty()) {
                throw NumberReviewRequired("NEGATION_POLARITY_MISMATCH")
            }

            if (srcMoneySpans.isNotEmpty() && hasAnySubject) {
                val srcSubjNegPairs = srcMoneySpans.map { span ->
                    Triple(
                        srcAnalysis.spanSubjects[span.mention.startIndex] ?: "",
                        moneyPriceKey(span.mention),
                        srcAnalysis.spanNegations[span.mention.startIndex] ?: false
                    )
                }.sortedWith(compareBy({ it.first }, { it.second }, { it.third }))
                val tgtSubjNegPairs = tgtMoneySpans.map { span ->
                    Triple(
                        tgtAnalysis.spanSubjects[span.mention.startIndex] ?: "",
                        moneyPriceKey(span.mention),
                        tgtAnalysis.spanNegations[span.mention.startIndex] ?: false
                    )
                }.sortedWith(compareBy({ it.first }, { it.second }, { it.third }))
                if (srcSubjNegPairs != tgtSubjNegPairs) {
                    throw NumberReviewRequired("NEGATION_POLARITY_MISMATCH")
                }
            }

            if (hasUnpromptedToolModifiers(mtSource, output)) {
                throw NumberReviewRequired("UNPROMPTED_NEW_FACT")
            }
            val qtyErr = hasUnpromptedCommercialQuantities(mtSource, srcMoneySpans, output, tgtMoneySpans)
            if (qtyErr != null) {
                throw NumberReviewRequired("UNPROMPTED_NEW_FACT: $qtyErr")
            }
        }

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
