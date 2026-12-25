package com.dkapp.mt

/**
 * 确定性中文 → 丹麦语 MT 预归一化器（零硬编码，< 1ms，仅作用于送入 Hy-MT3 的源文本副本）。
 *
 * 严格仅在 `sourceLang == ZH && targetLang == 丹麦语/Danish` 时调用：
 *   1. 将中文 ISO 周次表达 `第<1..53>周` 转为阿拉伯数字 `第<N>周`（如 `第四十二周` → `第42周`），消除模型误译为序数周。
 *   2. 将显式中文基数词（`0..99999`）在以下两种条件下转为阿拉伯数字：
 *      - 紧跟显式货币/度量/量词单位（`丹麦克朗/克朗/欧元/元/块/公里/米/厘米/公斤/千克/克/升/毫升/度/小时/分钟/秒/天/周/月/年/岁/人/名/个/号/层/楼/折/倍/%/百分比`）；或
 *      - 独立多字基数词且数值 `>= 10`（如 `九十四` → `94`、`二百七十` → `270`、`一千五百` → `1500`）。
 *   3. 严格保护高频固定词、成语、星期、钟点表达及非周次序数（如 `一定/一起/一下/一样/一些/一直/一点/一般/一共/统一/唯一/十分/千万/一切/万一/万岁/百货/百年/千方百计/第一/一次/一遍/一会儿/一天/一路/一生/一时/一度/一再/一向/一贯/一举`、`三点半` 等）。
 */
object ChineseMtPreNormalizer {

    private const val MAX_CARDINAL = 99_999

    private val activeTargetLangs = setOf(HyMt3PromptBuilder.TARGET_DANISH, "Danish")

    private val digitValues = mapOf(
        '零' to 0, '〇' to 0,
        '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
        '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9
    )

    private val unitValues = mapOf(
        '十' to 10, '百' to 100, '千' to 1_000, '万' to 10_000
    )

    // 按长度降序排列，避免短单位（如 "克" / "米" / "%"）抢先截断长单位（"丹麦克朗" / "厘米" / "百分比"）
    private val explicitUnits = listOf(
        "丹麦克朗", "百分比", "克朗", "欧元", "公里", "厘米", "公斤", "千克", "毫升", "小时", "分钟",
        "元", "块", "米", "克", "升", "度", "秒", "天", "周", "月", "年", "岁", "人", "名", "个", "号", "层", "楼", "折", "倍", "%"
    )

    // 以中文数词字符开头的单位，需在切分数词串时提前保留边界，避免 "五千克"→"5000克" 或 "二十五百分比" 吞并 "百"
    private val numeralPrefixedUnits = explicitUnits.filter { it[0] in digitValues || it[0] in unitValues }

    private val isoWeekRegex = Regex("""第([零〇一二两三四五六七八九十]{1,4})周""")

    private val protectedSpanRegex = Regex(
        listOf(
            // 保护已数字化或非周次序数
            """第\d+周""",
            """第[零〇一二两三四五六七八九十百千]+""",
            // 保护百分比前缀与钟点表达（如 "三点半" / "十二点一刻" / "一点"）
            """百分之""",
            """[零〇一二两三四五六七八九十]{1,3}点(?:半|一刻|三刻|钟|整|[零〇一二三四五六七八九十]{1,3}分)?""",
            // 保护星期/礼拜
            """星期[一二三四五六日天]""",
            """礼拜[一二三四五六日天]""",
            """周[一二三四五六日天](?![年月日])""",
            // 特殊语境：十分钟需转为 10分钟；"十分" 其他场景保护
            """十分(?!钟)""",
            // 特殊语境：一块钱/一块元/一块币需转为 1块*；"一块" 作 "一起" 保护
            """一块(?!钱|币|元)""",
            // 高频固定词与成语
            """千方百计""", """千真万确""", """千言万语""",
            """一会儿""",
            """一定""", """一起""", """一下""", """一样""", """一些""", """一直""",
            """一点""", """一般""", """一共""", """统一""", """唯一""", """千万""",
            """一切""", """万一""", """万岁""", """万分""", """百货""", """百年""",
            """百万""", """十万""", """一次""", """一遍""", """一天""", """一路""",
            """一生""", """一时""", """一度""", """一再""", """一向""", """一贯""", """一举"""
        ).joinToString("|")
    )

    private val numeralRunRegex = Regex("""[零〇一二两三四五六七八九十百千万]+""")

    private const val STREET_CLASSIFIER_PATTERN = "(?:大道|大街|广场|胡同|路|街|巷|弄)"
    private const val HOUSE_NUMBER_PATTERN = """([0-9]{1,4}[A-Za-z]?|[零〇一二两三四五六七八九十百千]{1,6})"""
    private const val STREET_NAME_CHAR = """[^\s，。；：、！？,.!?;:"'()（）0-9号改换变成到去在从往离经沿向至是住位于和与跟或的了着过把被给让叫也都不没]"""
    private val leadingPrepositionRegex = Regex("""^(?:地址是|地址为|位于|前往|抵达|经过|住在|在|到|去|从|往|离|经|沿|向|至|是|住)+""")
    private val floorOrUnitAheadRegex = Regex("""^[ \t]*(?:\d+|[一二两三四五六七八九十]+)[ \t]*(?:层|楼|室|单元|座|栋)""")
    private val nonStreetNouns = setOf(
        "马路", "公路", "铁路", "电路", "水路", "线路", "道路", "思路", "套路", "出路", "退路", "门路", "管路", "网路",
        "一路", "大路", "小路", "老路", "新路", "长路", "短路", "主路", "辅路", "死路", "活路", "活街", "大街", "小巷", "广场"
    )
    private val reversedStreetAddressRegex = Regex(
        """(?<![0-9A-Za-z第])${HOUSE_NUMBER_PATTERN}号[ \t]*(${STREET_NAME_CHAR}{1,12}${STREET_CLASSIFIER_PATTERN})"""
    )
    private val forwardStreetAddressRegex = Regex(
        """([\u4e00-\u9fffA-Za-z·]{1,12}${STREET_CLASSIFIER_PATTERN})[ \t]*${HOUSE_NUMBER_PATTERN}号"""
    )

    private fun parseHouseNumber(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (Regex("""^\d{1,4}[A-Za-z]?$""").matches(trimmed)) {
            val digitsPart = trimmed.takeWhile { it.isDigit() }.toIntOrNull() ?: return null
            if (digitsPart in 1..9999) return trimmed.uppercase()
            return null
        }
        val zhVal = parseChineseCardinal(trimmed) ?: return null
        return if (zhVal in 1..9999) zhVal.toString() else null
    }

    private fun isValidStreetName(street: String): Boolean {
        if (street.isEmpty() || street in nonStreetNouns) return false
        val core = street.removeSuffix("大道").removeSuffix("大街").removeSuffix("广场")
            .removeSuffix("胡同").removeSuffix("路").removeSuffix("街").removeSuffix("巷").removeSuffix("弄")
        return core.isNotEmpty()
    }

    private fun addressSuffixAfterNumber(tail: String): String {
        if (floorOrUnitAheadRegex.containsMatchIn(tail)) return "号"
        val next = tail.firstOrNull()
        return if (next != null && next in '\u4e00'..'\u9fff') " " else ""
    }

    private fun normalizeStreetAddresses(input: String): String {
        val afterReversed = reversedStreetAddressRegex.replace(input) { m ->
            val house = parseHouseNumber(m.groupValues[1]) ?: return@replace m.value
            val street = m.groupValues[2]
            if (!isValidStreetName(street)) return@replace m.value
            val tail = input.substring(m.range.last + 1)
            val suffix = addressSuffixAfterNumber(tail)
            "$street $house$suffix"
        }
        return forwardStreetAddressRegex.replace(afterReversed) { m ->
            val rawStreetSpan = m.groupValues[1]
            val prepMatch = leadingPrepositionRegex.find(rawStreetSpan)
            val prep = prepMatch?.value.orEmpty()
            val street = rawStreetSpan.substring(prep.length)
            val house = parseHouseNumber(m.groupValues[2]) ?: return@replace m.value
            if (!isValidStreetName(street)) return@replace m.value
            val tail = afterReversed.substring(m.range.last + 1)
            val suffix = addressSuffixAfterNumber(tail)
            "$prep$street $house$suffix"
        }
    }

    fun normalizeForMt(sourceText: String, targetLang: String): String {
        if (sourceText.isEmpty() || targetLang !in activeTargetLangs) return sourceText

        // Step 1: ISO week normalization `第<1..53>周` -> `第<N>周`
        val afterWeek = isoWeekRegex.replace(sourceText) { m ->
            val value = parseChineseCardinal(m.groupValues[1])
            if (value != null && value in 1..53) "第${value}周" else m.value
        }

        // Step 1.5: General street address ordering `XX路YY号` / `YY号XX路` -> `XX路 YY` (Danish order)
        val afterAddress = normalizeStreetAddresses(afterWeek)

        // Step 2: Collect protected spans so fixed words/idioms/clocks are never corrupted
        val protectedRanges = protectedSpanRegex.findAll(afterAddress).map { it.range }.toList()
        fun overlapsProtected(range: IntRange): Boolean =
            protectedRanges.any { it.first <= range.last && range.first <= it.last }

        // Step 3: Replace qualifying Chinese cardinal runs in a single pass
        val sb = StringBuilder(afterAddress.length)
        var cursor = 0
        for (match in numeralRunRegex.findAll(afterAddress)) {
            val fullRange = match.range
            if (fullRange.first < cursor) continue
            sb.append(afterAddress, cursor, fullRange.first)

            // 若数词串内部紧接以数词字开头的显式单位（如 "千克" / "百分比"），在单位起点截断
            var effectiveEnd = fullRange.last
            for (cut in (fullRange.first + 1)..fullRange.last) {
                val sliceFromCut = afterAddress.substring(cut)
                if (numeralPrefixedUnits.any { sliceFromCut.startsWith(it) }) {
                    effectiveEnd = cut - 1
                    break
                }
            }
            val range = fullRange.first..effectiveEnd
            val raw = afterAddress.substring(range.first, range.last + 1)
            if (overlapsProtected(range)) {
                sb.append(raw)
                cursor = range.last + 1
                continue
            }

            val parsed = parseChineseCardinal(raw)
            val tail = afterAddress.substring(range.last + 1)
            val hasUnit = explicitUnits.any { tail.startsWith(it) }
            val qualifies = parsed != null &&
                parsed in 0..MAX_CARDINAL &&
                (hasUnit || (raw.length >= 2 && parsed >= 10))

            if (qualifies) {
                sb.append(parsed)
            } else {
                sb.append(raw)
            }
            cursor = range.last + 1
        }
        sb.append(afterAddress, cursor, afterAddress.length)
        return sb.toString()
    }

    /**
     * 严格按位值递减解析中文基数词 `0..99999`；拒绝非法重复位值（如 `十十`）、串读数字（如 `二三四`）及越界数值。
     */
    internal fun parseChineseCardinal(raw: String): Int? {
        if (raw.isEmpty()) return null
        if (raw.length == 1) {
            digitValues[raw[0]]?.let { return it }
            return if (raw[0] == '十') 10 else null
        }

        var total = 0
        var pendingDigit: Int? = null
        var lastUnit = Int.MAX_VALUE
        var sawZero = false
        var sawAnyUnit = false

        for (ch in raw) {
            val d = digitValues[ch]
            if (d != null) {
                if (d == 0) {
                    if (pendingDigit != null || !sawAnyUnit || sawZero) return null
                    sawZero = true
                } else {
                    if (pendingDigit != null) return null // Reject bare digit sequences like 二三四
                    pendingDigit = d
                }
                continue
            }

            val u = unitValues[ch] ?: return null
            if (u >= lastUnit) return null // Reject repeated/ascending units like 十十 or 百千
            val mult = when {
                pendingDigit != null -> pendingDigit
                u == 10 && !sawAnyUnit -> 1 // Leading "十" => 10, "十二" => 12
                else -> return null // Reject bare "百"/"千"/"万" without multiplier
            }
            total += mult * u
            pendingDigit = null
            lastUnit = u
            sawZero = false
            sawAnyUnit = true
        }

        if (pendingDigit != null) {
            if (!sawAnyUnit) return null
            total += pendingDigit
        }
        return if (total in 0..MAX_CARDINAL) total else null
    }
}
