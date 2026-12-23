package com.dkapp.nlp

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.WeekFields
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

enum class EntityType {
    WEEK_UGE,
    TIME,
    DATE,
    AMOUNT,
    PERCENT,
    NUMBER_UNIT
}

data class DanishEntity(
    val type: EntityType,
    val rawDanish: String,
    val normalizedDisplay: String,
    val cnyApprox: String? = null,
    val numericValue: Double? = null,
    val startIndex: Int,
    val endIndex: Int,
    val shouldPin: Boolean,
    val isClockTrap: Boolean = false
)

/**
 * 确定性丹麦语实体解析引擎（< 1ms，零 LLM 幻觉）：
 * 覆盖二十进制数词、halv 时钟陷阱、ISO uge 周数换算、DKK 离线汇率参考与会议顶部钉选过滤。
 */
object DanishEntityEngine {

    private val shortDateFmt = DateTimeFormatter.ofPattern("MM/dd", Locale.US)

    private val hourWords = mapOf(
        "et" to 1, "ét" to 1, "1" to 1,
        "to" to 2, "2" to 2,
        "tre" to 3, "3" to 3,
        "fire" to 4, "4" to 4,
        "fem" to 5, "5" to 5,
        "seks" to 6, "6" to 6,
        "syv" to 7, "7" to 7,
        "otte" to 8, "8" to 8,
        "ni" to 9, "9" to 9,
        "ti" to 10, "10" to 10,
        "elleve" to 11, "11" to 11,
        "tolv" to 12, "12" to 12
    )

    private val danishMonths = mapOf(
        "januar" to 1, "jan" to 1,
        "februar" to 2, "feb" to 2,
        "marts" to 3, "mar" to 3,
        "april" to 4, "apr" to 4,
        "maj" to 5,
        "juni" to 6, "jun" to 6,
        "juli" to 7, "jul" to 7,
        "august" to 8, "aug" to 8,
        "september" to 9, "sep" to 9, "sept" to 9,
        "oktober" to 10, "okt" to 10,
        "november" to 11, "nov" to 11,
        "december" to 12, "dec" to 12
    )

    private val unitSuffixes = setOf(
        "dag", "dage", "uge", "uger", "måned", "måneder", "år",
        "time", "timer", "minut", "minutter", "sekund", "sekunder",
        "person", "personer", "medarbejder", "medarbejdere",
        "stk", "styk", "stykker", "kg", "g", "km", "m", "cm", "mm", "m2", "m²",
        "grader", "grad", "sal", "etage"
    )

    // 仅匹配水平空白（空格、Tab、U+00A0 NBSP），防止跨换行误合
    private const val HWS = "[ \\t\\u00A0]"

    private val nonClockUnitSuffixes = setOf(
        "procent", "liter", "l", "ml", "dl", "cl",
        "kg", "g", "mg", "meter", "m", "cm", "mm", "km",
        "kr", "kroner", "dkk", "øre", "euro", "stk", "styk", "stykker",
        "gang", "gange", "år", "måned", "måneder", "uge", "uger", "dag", "dage",
        "time", "timer", "minut", "minutter", "sekund", "sekunder",
        "flaske", "flasker", "glas", "kop", "kopper", "pose", "poser",
        "pakke", "pakker", "kasse", "kasser", "værelses", "værelse",
        "side", "sider", "person", "personer", "point", "grader", "grad"
    )

    private val precedingWordRegex = Regex("""(?<![a-zæøåé0-9_])([a-zæøåé]+)${HWS}+$""", RegexOption.IGNORE_CASE)
    private val trailingWordRegex = Regex("""^${HWS}+([a-zæøåé%]+)(?![a-zæøåé0-9_])""", RegexOption.IGNORE_CASE)
    private val trailingFractionRegex = Regex("""^/\d+""")
    private val ambiguousHalvCoordAfterRegex = Regex("""^${HWS}+og${HWS}+halv${HWS}+\d+(?![a-zæøåé0-9_])""", RegexOption.IGNORE_CASE)
    private val ambiguousHalvCoordBeforeRegex = Regex("""(?<![a-zæøåé0-9_])halv${HWS}+\d+${HWS}+og${HWS}+$""", RegexOption.IGNORE_CASE)
    private val klPrefixBoundaryRegex = Regex("""(?<![a-zæøåé0-9_])(?:kl\.?|klokken)$""", RegexOption.IGNORE_CASE)

    // 1. ISO 周数：uge 42 / uge toogfyrre / uge 53 i 2026
    private val ugeRegex = Regex(
        """(?<![a-zæøåé0-9_])uge${HWS}+(\d{1,2}|[a-zæøåé]+(?:og[a-zæøå]+)?)(?:${HWS}+i${HWS}+(\d{4}))?(?![a-zæøåé0-9_])""",
        RegexOption.IGNORE_CASE
    )

    // 2. 丹麦式时钟陷阱：fem i halv fem / fem over halv fire / halv fire / halvotte / kvart i tre / kvart over to / kl. 14.30
    private val minuteAroundHalfRegex = Regex(
        """(?<![a-zæøåé0-9_])(?:(kl\.?|klokken)${HWS}+)?(fem|ti|5|10)${HWS}+(i|over)${HWS}+halv(?:${HWS}+(et|ét|1[0-2]|[1-9])|${HWS}*(to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv))(?![a-zæøåé0-9_])""",
        RegexOption.IGNORE_CASE
    )
    private val halvClockRegex = Regex(
        """(?<![a-zæøåé0-9_])(?:(kl\.?|klokken)${HWS}+)?halv(?:${HWS}+(et|ét|1[0-2]|[1-9])|${HWS}*(to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv))(?![a-zæøåé0-9_])""",
        RegexOption.IGNORE_CASE
    )
    private val kvartClockRegex = Regex(
        """(?<![a-zæøåé0-9_])(?:(kl\.?|klokken|en|et|én|ét)${HWS}+)?kvart${HWS}+(i|over)${HWS}+(et|ét|to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv|1[0-2]|[1-9])(?![a-zæøåé0-9_])""",
        RegexOption.IGNORE_CASE
    )
    private val explicitClockRegex = Regex(
        """(?<![a-zæøåé0-9_])(?:kl\.?|klokken)${HWS}*(\d{1,2})[:.](\d{2})(?![a-zæøåé0-9_]|[.:：]\d(?!\d))|(?<![a-zæøåé0-9_])(?<!\d[:：])([01]?\d|2[0-3]):([0-5]\d)(?![a-zæøåé0-9_]|[.:：]\d(?!\d))""",
        RegexOption.IGNORE_CASE
    )

    // 3. 金额：数字或丹麦数词 + kr / kroner / DKK / øre
    private val amountRegex = Regex(
        """\b(\d[\d.,]*(?:\s+(?:tusind|tusinde|million|millioner|mio\.?|milliard|milliarder|mia\.?))?|[a-zæøåé]+(?:\s+[a-zæøåé]+){0,5})\s+(kr\.?(?!\p{L})|kroner\b|dkk\b|øre\b)""",
        RegexOption.IGNORE_CASE
    )

    // 4. 百分比：15% / 15 procent / femten procent
    private val percentRegex = Regex(
        """\b(\d[\d.,]*)\s*(?:%|procent\b)|\b([a-zæøåé]+(?:og[a-zæøå]+)?)\s+procent\b""",
        RegexOption.IGNORE_CASE
    )

    // 5. 日期：12. oktober / d. 15/11 / 15. november 2026
    private val dateMonthNameRegex = Regex(
        """\b(?:d\.\s*|den\s+)?(\d{1,2})\.?\s+(januar|jan|februar|feb|marts|mar|april|apr|maj|juni|jun|juli|jul|august|aug|september|sept?|oktober|okt|november|nov|december|dec)(?:\s+(\d{4}))?\b""",
        RegexOption.IGNORE_CASE
    )
    private val dateSlashRegex = Regex(
        """\b(?:d\.\s*|den\s+)?(\d{1,2})/(\d{1,2})(?:/(\d{2,4}))?\b""",
        RegexOption.IGNORE_CASE
    )

    // 6. 大额或带单位数字 + 孤立小数字 / 丹麦二十进制词
    private val numberUnitRegex = Regex(
        """\b(\d[\d.,]*)\s+([a-zæøå²]+)(?!\p{L})""",
        RegexOption.IGNORE_CASE
    )
    private val vigesimalWordRegex = Regex(
        """\b(?:(?:[a-zæøåé]+og)?(?:halvtreds|tres|halvfjerds|firs|halvfems)(?:indstyve)?|halvanden|halvtredje|trekvart|toogfyrre|toogtyve)\b""",
        RegexOption.IGNORE_CASE
    )
    private val standaloneArabicRegex = Regex("""\b\d[\d.,]*\b""")

    /**
     * 提取丹麦语文本中的全部结构化实体（按文本出现顺序排列且不重叠）。
     */
    fun extractEntities(
        danishText: String,
        referenceDate: LocalDate = LocalDate.now(),
        dkkToCnyRate: Double = 1.05,
        includeCnyApprox: Boolean = true
    ): List<DanishEntity> {
        if (danishText.isBlank()) return emptyList()
        val found = mutableListOf<DanishEntity>()
        val occupied = mutableListOf<IntRange>()

        fun overlaps(range: IntRange): Boolean =
            occupied.any { it.first <= range.last && range.first <= it.last }

        fun addEntity(entity: DanishEntity) {
            val r = entity.startIndex until entity.endIndex
            if (!overlaps(r)) {
                occupied += r
                found += entity
            }
        }

        // A. ISO 周数（拒绝小数截断如 uge halvanden；支持显式年份 uge 53 i 2026，非法周返回 null）
        ugeRegex.findAll(danishText).forEach { m ->
            val rawNum = m.groupValues[1]
            val explicitYear = m.groupValues[2].toIntOrNull()
            val parsedDouble = DanishNumberParser.parsePhrase(rawNum)
            if (parsedDouble != null && parsedDouble % 1.0 == 0.0) {
                val parsed = parsedDouble.toInt()
                if (parsed in 1..53) {
                    val range = resolveIsoWeekRange(parsed, referenceDate, explicitYear)
                    if (range != null) {
                        val (monday, sunday) = range
                        val display = if (explicitYear != null) {
                            "uge $parsed ($explicitYear ${monday.format(shortDateFmt)}–${sunday.format(shortDateFmt)})"
                        } else {
                            "uge $parsed (${monday.format(shortDateFmt)}–${sunday.format(shortDateFmt)})"
                        }
                        addEntity(
                            DanishEntity(
                                type = EntityType.WEEK_UGE,
                                rawDanish = m.value,
                                normalizedDisplay = display,
                                numericValue = parsed.toDouble(),
                                startIndex = m.range.first,
                                endIndex = m.range.last + 1,
                                shouldPin = true
                            )
                        )
                    }
                }
            }
        }

        // B. 时钟陷阱（按精确度从长到短匹配）
        minuteAroundHalfRegex.findAll(danishText).forEach { m ->
            val hasKlPrefix = m.groupValues[1].isNotEmpty()
            val minWord = m.groupValues[2].lowercase()
            val dir = m.groupValues[3].lowercase()
            val hourToken = m.groupValues[4].ifEmpty { m.groupValues[5] }.lowercase()
            val minVal = when (minWord) {
                "fem", "5" -> 5
                "ti", "10" -> 10
                else -> null
            }
            val hour = hourWords[hourToken]
            if (minVal != null && hour != null) {
                if (!hasKlPrefix && isNonClockHalvMatch(danishText, m.range.first, m.range.last + 1)) {
                    return@forEach
                }
                val prevHour = if (hour == 1) 12 else hour - 1
                val minute = if (dir == "i") 30 - minVal else 30 + minVal
                val display = String.format(Locale.US, "%02d:%02d", prevHour, minute)
                addEntity(
                    DanishEntity(
                        type = EntityType.TIME,
                        rawDanish = m.value,
                        normalizedDisplay = display,
                        startIndex = m.range.first,
                        endIndex = m.range.last + 1,
                        shouldPin = true,
                        isClockTrap = true
                    )
                )
            }
        }

        halvClockRegex.findAll(danishText).forEach { m ->
            val hasKlPrefix = m.groupValues[1].isNotEmpty()
            val hourToken = m.groupValues[2].ifEmpty { m.groupValues[3] }.lowercase()
            val hour = hourWords[hourToken]
            if (hour != null) {
                if (!hasKlPrefix && isNonClockHalvMatch(danishText, m.range.first, m.range.last + 1)) {
                    return@forEach
                }
                val prevHour = if (hour == 1) 12 else hour - 1
                val display = String.format(Locale.US, "%02d:30", prevHour)
                addEntity(
                    DanishEntity(
                        type = EntityType.TIME,
                        rawDanish = m.value,
                        normalizedDisplay = display,
                        startIndex = m.range.first,
                        endIndex = m.range.last + 1,
                        shouldPin = true,
                        isClockTrap = true
                    )
                )
            }
        }

        kvartClockRegex.findAll(danishText).forEach { m ->
            val dir = m.groupValues[2].lowercase()
            val hour = hourWords[m.groupValues[3].lowercase()]
            if (hour != null) {
                val (h, min) = if (dir == "i") {
                    (if (hour == 1) 12 else hour - 1) to 45
                } else {
                    hour to 15
                }
                val display = String.format(Locale.US, "%02d:%02d", h, min)
                addEntity(
                    DanishEntity(
                        type = EntityType.TIME,
                        rawDanish = m.value,
                        normalizedDisplay = display,
                        startIndex = m.range.first,
                        endIndex = m.range.last + 1,
                        shouldPin = true,
                        isClockTrap = true
                    )
                )
            }
        }

        explicitClockRegex.findAll(danishText).forEach { m ->
            val h = (m.groupValues[1].ifEmpty { m.groupValues[3] }).toIntOrNull()
            val min = (m.groupValues[2].ifEmpty { m.groupValues[4] }).toIntOrNull()
            if (h != null && min != null && h in 0..23 && min in 0..59) {
                val display = String.format(Locale.US, "%02d:%02d", h, min)
                addEntity(
                    DanishEntity(
                        type = EntityType.TIME,
                        rawDanish = m.value,
                        normalizedDisplay = display,
                        startIndex = m.range.first,
                        endIndex = m.range.last + 1,
                        shouldPin = true
                    )
                )
            }
        }

        // C. 日期
        dateMonthNameRegex.findAll(danishText).forEach { m ->
            val day = m.groupValues[1].toIntOrNull()
            val month = danishMonths[m.groupValues[2].lowercase()]
            val year = m.groupValues[3].toIntOrNull()
            if (day != null && month != null && day in 1..31) {
                val display = if (year != null) {
                    String.format(Locale.US, "%04d-%02d-%02d", year, month, day)
                } else {
                    String.format(Locale.US, "%02d/%02d", month, day)
                }
                addEntity(
                    DanishEntity(
                        type = EntityType.DATE,
                        rawDanish = m.value,
                        normalizedDisplay = display,
                        startIndex = m.range.first,
                        endIndex = m.range.last + 1,
                        shouldPin = true
                    )
                )
            }
        }

        dateSlashRegex.findAll(danishText).forEach { m ->
            val day = m.groupValues[1].toIntOrNull()
            val month = m.groupValues[2].toIntOrNull()
            if (day != null && month != null && day in 1..31 && month in 1..12) {
                val display = String.format(Locale.US, "%02d/%02d", month, day)
                addEntity(
                    DanishEntity(
                        type = EntityType.DATE,
                        rawDanish = m.value,
                        normalizedDisplay = display,
                        startIndex = m.range.first,
                        endIndex = m.range.last + 1,
                        shouldPin = true
                    )
                )
            }
        }

        // D. 货币金额
        amountRegex.findAll(danishText).forEach { m ->
            val rawNumPart = m.groupValues[1].trim()
            val unitPart = m.groupValues[2].lowercase()
            // 从右侧提取最长合法丹麦语数词或阿拉伯数词，避免前面普通词混入
            val parsedPair = extractTrailingNumber(rawNumPart)
            if (parsedPair != null) {
                val (numSubstring, value, startOffsetInGroup1) = parsedPair
                val dkkVal = if (unitPart == "øre") value / 100.0 else value
                val formattedVal = formatNumber(value)
                val unitLabel = if (unitPart == "øre") "øre" else "kr"
                val cny = if (includeCnyApprox && dkkToCnyRate > 0.0) {
                    "≈ ¥${formatNumber(dkkVal * dkkToCnyRate)}"
                } else null
                val actualStart = m.range.first + startOffsetInGroup1
                addEntity(
                    DanishEntity(
                        type = EntityType.AMOUNT,
                        rawDanish = "$numSubstring ${m.groupValues[2]}",
                        normalizedDisplay = "$formattedVal $unitLabel",
                        cnyApprox = cny,
                        numericValue = dkkVal,
                        startIndex = actualStart,
                        endIndex = m.range.last + 1,
                        shouldPin = true
                    )
                )
            }
        }

        // E. 百分比
        percentRegex.findAll(danishText).forEach { m ->
            val rawNum = m.groupValues[1].ifEmpty { m.groupValues[2] }
            val value = DanishNumberParser.parsePhrase(rawNum)
            if (value != null) {
                addEntity(
                    DanishEntity(
                        type = EntityType.PERCENT,
                        rawDanish = m.value,
                        normalizedDisplay = "${formatNumber(value)}%",
                        numericValue = value,
                        startIndex = m.range.first,
                        endIndex = m.range.last + 1,
                        shouldPin = true
                    )
                )
            }
        }

        // F. 带单位数值与大额数字
        numberUnitRegex.findAll(danishText).forEach { m ->
            val range = m.range
            if (!overlaps(range)) {
                val value = DanishNumberParser.parseArabicDanish(m.groupValues[1])
                val unit = m.groupValues[2].lowercase()
                if (value != null && unit in unitSuffixes) {
                    val pin = shouldPinToTopBar(EntityType.NUMBER_UNIT, value, hasExplicitUnit = true)
                    addEntity(
                        DanishEntity(
                            type = EntityType.NUMBER_UNIT,
                            rawDanish = m.value,
                            normalizedDisplay = "${formatNumber(value)} $unit",
                            numericValue = value,
                            startIndex = range.first,
                            endIndex = range.last + 1,
                            shouldPin = pin
                        )
                    )
                }
            }
        }

        // G. 口语二十进制数词（如单独出现的 "halvfems"、"fireoghalvfems"）
        vigesimalWordRegex.findAll(danishText).forEach { m ->
            val range = m.range
            if (!overlaps(range)) {
                val value = DanishNumberParser.parseSingleDanishWord(m.value)
                if (value != null) {
                    val pin = shouldPinToTopBar(EntityType.NUMBER_UNIT, value, hasExplicitUnit = false)
                    addEntity(
                        DanishEntity(
                            type = EntityType.NUMBER_UNIT,
                            rawDanish = m.value,
                            normalizedDisplay = "${formatNumber(value)} (${m.value})",
                            numericValue = value,
                            startIndex = range.first,
                            endIndex = range.last + 1,
                            shouldPin = pin
                        )
                    )
                }
            }
        }

        // H. 孤立阿拉伯数字（按过滤规则决定是否钉选）
        standaloneArabicRegex.findAll(danishText).forEach { m ->
            val range = m.range
            if (!overlaps(range)) {
                val value = DanishNumberParser.parseArabicDanish(m.value)
                if (value != null) {
                    val pin = shouldPinToTopBar(EntityType.NUMBER_UNIT, value, hasExplicitUnit = false)
                    addEntity(
                        DanishEntity(
                            type = EntityType.NUMBER_UNIT,
                            rawDanish = m.value,
                            normalizedDisplay = formatNumber(value),
                            numericValue = value,
                            startIndex = range.first,
                            endIndex = range.last + 1,
                            shouldPin = pin
                        )
                    )
                }
            }
        }

        return found.sortedBy { it.startIndex }
    }

    /**
     * 零延迟丹麦式时钟陷阱 MT 预归一化：
     * UI 保持丹麦语原文不变，仅在构造送入 Hy-MT3 的源文本副本时，
     * 将 halv/kvart 相对时钟表达替换为明确时间（如 `kl. 03:30`），从源头消除“四点半”直译陷阱。
     */
    fun normalizeClockTrapsForMt(
        danishText: String,
        entities: List<DanishEntity> = extractEntities(danishText, includeCnyApprox = false)
    ): String {
        val clockTraps = entities.filter { it.type == EntityType.TIME && it.isClockTrap }
        if (clockTraps.isEmpty()) return danishText

        val sb = StringBuilder(danishText)
        for (entity in clockTraps.sortedByDescending { it.startIndex }) {
            val start = entity.startIndex.coerceIn(0, sb.length)
            val end = entity.endIndex.coerceIn(start, sb.length)
            val prefixBeforeMatch = sb.substring(0, start).trimEnd { it == ' ' || it == '\t' || it == '\u00A0' }
            val alreadyHasKlPrefix = klPrefixBoundaryRegex.containsMatchIn(prefixBeforeMatch)
            val replacement = if (alreadyHasKlPrefix) {
                entity.normalizedDisplay
            } else {
                "kl. ${entity.normalizedDisplay}"
            }
            sb.replace(start, end, replacement)
        }
        return sb.toString()
    }

    /**
     * 会议顶部「关键数字/日期钉选栏」过滤规则：
     * 自动过滤无量纲小数字（1..9），仅保留日期/uge周数/时刻/金额/百分比、≥100 或带明确单位的数值。
     */
    fun shouldPinToTopBar(
        type: EntityType,
        numericValue: Double?,
        hasExplicitUnit: Boolean
    ): Boolean {
        return when (type) {
            EntityType.WEEK_UGE,
            EntityType.TIME,
            EntityType.DATE,
            EntityType.AMOUNT,
            EntityType.PERCENT -> true
            EntityType.NUMBER_UNIT -> {
                if (hasExplicitUnit) return true
                val v = numericValue ?: return false
                v >= 100.0 || (v >= 10.0 && v % 1.0 == 0.0 && v >= 20.0)
            }
        }
    }

    /**
     * 基于 ISO-8601 周规则计算周一至周日区间。
     * - 指定 [explicitYear] 时仅校验该年份（无合法 ISO 53 周时返回 null，严禁回落为 referenceDate..referenceDate+6）。
     * - 未指定年份时，在 referenceDate 所在周历年 ±1 年范围内选取最近合法候选，无候选返回 null。
     */
    fun resolveIsoWeekRange(
        isoWeek: Int,
        referenceDate: LocalDate = LocalDate.now(),
        explicitYear: Int? = null
    ): Pair<LocalDate, LocalDate>? {
        if (isoWeek !in 1..53) return null
        val weekFields = WeekFields.ISO
        if (explicitYear != null) {
            return runCatching {
                val jan4 = LocalDate.of(explicitYear, 1, 4)
                val maxWeeks = jan4.range(weekFields.weekOfWeekBasedYear()).maximum.toInt()
                if (isoWeek > maxWeeks) return@runCatching null
                val monday = jan4
                    .with(weekFields.weekOfWeekBasedYear(), isoWeek.toLong())
                    .with(weekFields.dayOfWeek(), 1L)
                monday to monday.plusDays(6)
            }.getOrNull()
        }
        val baseYear = referenceDate.get(weekFields.weekBasedYear())
        val candidates = (-1..1).mapNotNull { yearOffset ->
            val targetYear = baseYear + yearOffset
            runCatching {
                val jan4 = LocalDate.of(targetYear, 1, 4)
                val maxWeeks = jan4.range(weekFields.weekOfWeekBasedYear()).maximum.toInt()
                if (isoWeek > maxWeeks) return@runCatching null
                val monday = jan4
                    .with(weekFields.weekOfWeekBasedYear(), isoWeek.toLong())
                    .with(weekFields.dayOfWeek(), 1L)
                val sunday = monday.plusDays(6)
                monday to sunday
            }.getOrNull()
        }
        return candidates.minByOrNull { (mon, _) ->
            abs(java.time.temporal.ChronoUnit.DAYS.between(referenceDate, mon))
        }
    }

    private fun isNonClockHalvMatch(text: String, start: Int, end: Int): Boolean {
        val before = text.substring(0, start)
        val after = text.substring(end)
        // 连字符复合词（如 "en halv tre-værelses lejlighed"）
        if (after.startsWith("-")) return true
        // 分数（如 "halv 1/2 liter"）
        if (trailingFractionRegex.containsMatchIn(after)) return true
        // 前置冠词（如 "en halv ..." / "et halv ..."）
        val prevWord = precedingWordRegex.find(before)?.groupValues?.get(1)?.lowercase()
        if (prevWord == "en" || prevWord == "et" || prevWord == "én" || prevWord == "ét") return true
        // 紧跟百分比或度量单位（如 "halv fem procent" / "halv to liter"）
        val nextWord = trailingWordRegex.find(after)?.groupValues?.get(1)?.lowercase()
        if (nextWord == "%" || (nextWord != null && nextWord in nonClockUnitSuffixes)) return true
        // 孤立歧义并列数字（如 "halv 1 og halv 2"）
        if (ambiguousHalvCoordAfterRegex.containsMatchIn(after) ||
            ambiguousHalvCoordBeforeRegex.containsMatchIn(before)
        ) return true
        return false
    }

    private data class TrailingNumber(val raw: String, val value: Double, val startOffset: Int)

    private fun extractTrailingNumber(segment: String): TrailingNumber? {
        DanishNumberParser.parseArabicDanish(segment)?.let {
            return TrailingNumber(segment, it, 0)
        }
        val words = Regex("""\S+""").findAll(segment).toList()
        if (words.isEmpty()) return null

        // 从左向右找最长合法后缀组合
        for (startIdx in words.indices) {
            val sliceStart = words[startIdx].range.first
            val sub = segment.substring(sliceStart)
            // 如果全是阿拉伯数字开头如 "350" 或 "2 mio."
            val parsed = DanishNumberParser.parsePhrase(sub)
            if (parsed != null) {
                return TrailingNumber(sub, parsed, sliceStart)
            }
        }
        return null
    }

    private fun formatNumber(value: Double): String {
        val rounded = value.roundToLong()
        return if (abs(value - rounded.toDouble()) < 1e-6) {
            String.format(Locale.US, "%,d", rounded)
        } else {
            String.format(Locale.US, "%,.2f", value)
        }
    }
}
