package com.dkapp.nlp

/**
 * 确定性丹麦语 MT 预归一化器（< 1ms，零 KV 缓存击穿，不占 MAX_TERMS=4 术语槽位）。
 *
 * 仅作用于送入 Hy-MT3 推理的源文本副本（绝不修改 UI 原文，也不注入 GlossaryHitFilter）：
 *   1. 调用 `DanishEntityEngine.normalizeClockTrapsForMt` 处理 halv / halvotte / kvart / fem i halv 等相对时钟。
 *   2. 规范 `<数词?> hundrede og <1..99>` 复合百位数（如 `tre hundrede og halvfjerds` -> `370`）。
 *   3. 规范独立二十进制口语数词 `50..99`（如 `tres` -> `60`、`halvfems` -> `90`）。
 *   4. 刻意**不**改写 `stuen` / `st.` / `1. sal` 楼层（保护 "stuen=客厅" 语义，楼层继续由微调模型处理）。
 */
object DanishMtPreNormalizer {

    private const val HWS = "[ \\t\\u00A0]"

    private val activeTargetLangs = setOf("中文", "英语", "Chinese", "English")

    private val hundredMultiplierWords = mapOf(
        "et" to 1, "ét" to 1, "to" to 2, "tre" to 3, "fire" to 4, "fem" to 5,
        "seks" to 6, "syv" to 7, "otte" to 8, "ni" to 9
    )

    private val teenMultiplierWords = setOf(
        "elleve", "tolv", "tretten", "fjorten", "femten", "seksten", "sytten", "atten", "nitten"
    )

    private val hundredeOgRegex = Regex(
        """(?<![a-zæøåé0-9_])(?:(et|ét|to|tre|fire|fem|seks|syv|otte|ni)${HWS}+)?hundrede${HWS}+og${HWS}+([a-zæøåé]+)(?![a-zæøåé0-9_])(?!${HWS}+(?:halv|halvt|halve|kvart)(?![a-zæøåé0-9_]))""",
        RegexOption.IGNORE_CASE
    )

    private val vigesimalWordRegex = Regex(
        """(?<![a-zæøåé0-9_])((?:(?:en|én|et|ét|to|tre|fire|fem|seks|syv|otte|ni)og)?(?:halvtreds|tres|halvfjerds|firs|halvfems)(?:indstyve)?)(?![a-zæøåé0-9_])""",
        RegexOption.IGNORE_CASE
    )

    private val prevWordRegex = Regex("""([a-zæøåé]+)${HWS}+$""", RegexOption.IGNORE_CASE)
    private val teenHundredYearPrefixRegex = Regex(
        """(?<![a-zæøåé0-9_])(?:elleve|tolv|tretten|fjorten|femten|seksten|sytten|atten|nitten)${HWS}+hundrede${HWS}+og${HWS}+$""",
        RegexOption.IGNORE_CASE
    )

    private val compoundCandidateRegex = Regex(
        """(?iu)(?<![\p{L}\p{N}_])([a-zæøåé]{1,6})og(tyve|tredive|fyrre|halvtreds|tres|halvfjerds|firs|halvfems)(?:indstyve)?(?![\p{L}\p{N}_])"""
    )

    private val truncatedVigesimalCurrencyRegex = Regex(
        """(?iu)(?<![\p{L}\p{N}_])((?:[a-zæøåé]{1,5}og)?(?:halvtred|halvfjerd|halvfem|fyrretyv))${HWS}+(?:kr\.?(?![\p{L}\p{N}_])|kroner\b|dkk\b)"""
    )

    private val legitimateCompoundWords = setOf(
        "togtyve", "togtyven", "togtyvene", "togtyves"
    )
    private val legitimateApproxPrefixes = setOf(
        "nogle", "mange", "flere"
    )

    /**
     * 检测畸形或截断的丹麦语复合/二十进制数词（如 ASR 漏音导致的 `fioghalvfems`、`firoghalvfems` 或货币前截断词干）。
     * 绝不做猜测式修复，由上层强制转入人工核对（PENDING）。
     */
    fun findMalformedCompoundNumerals(sourceText: String): List<String> {
        if (sourceText.isEmpty()) return emptyList()
        val found = LinkedHashSet<String>()
        for (m in compoundCandidateRegex.findAll(sourceText)) {
            val lower = m.value.lowercase()
            val prefix = m.groupValues[1].lowercase()
            if (lower in legitimateCompoundWords || lower.startsWith("etellerandet")) continue
            if (prefix in legitimateApproxPrefixes) continue
            if (!DanishNumberParser.isValidUnitDigitWord(prefix)) {
                found.add(m.value)
            }
        }
        for (m in truncatedVigesimalCurrencyRegex.findAll(sourceText)) {
            found.add(m.groupValues[1])
        }
        return found.toList()
    }

    fun normalizeForMt(sourceText: String, targetLang: String): String {
        if (sourceText.isEmpty() || targetLang !in activeTargetLangs) return sourceText

        var out = DanishEntityEngine.normalizeClockTrapsForMt(sourceText)

        out = hundredeOgRegex.replace(out) { m ->
            val multWord = m.groupValues[1].lowercase()
            val tailWord = m.groupValues[2].lowercase()
            // 保护年份表达（如 "i nitten hundrede og treogfirs"），避免截断为 "i nitten 183"
            if (multWord.isEmpty()) {
                val prefix = out.substring(0, m.range.first)
                val prevWord = prevWordRegex.find(prefix)?.groupValues?.get(1)?.lowercase()
                if (prevWord != null && prevWord in teenMultiplierWords) {
                    return@replace m.value
                }
            }
            val multVal = if (multWord.isEmpty()) 1 else hundredMultiplierWords[multWord]
            val tailVal = DanishNumberParser.parseSingleDanishWord(tailWord)
            if (multVal != null && tailVal != null && tailVal >= 1.0 && tailVal <= 99.0 && tailVal % 1.0 == 0.0) {
                (multVal * 100 + tailVal.toInt()).toString()
            } else {
                m.value
            }
        }

        out = vigesimalWordRegex.replace(out) { m ->
            val word = m.groupValues[1]
            val prefix = out.substring(0, m.range.first)
            // 保护完整年份表达（如 "i nitten hundrede og treogfirs"），禁止尾词单独变为 "83"
            if (teenHundredYearPrefixRegex.containsMatchIn(prefix)) {
                return@replace m.value
            }
            // 保护英语树种名 "Douglas firs"
            if (word.equals("firs", ignoreCase = true)) {
                val prevWord = prevWordRegex.find(prefix)?.groupValues?.get(1)?.lowercase()
                if (prevWord == "douglas") {
                    return@replace m.value
                }
            }
            val v = DanishNumberParser.parseSingleDanishWord(word)
            if (v != null && v in 50.0..99.0 && v % 1.0 == 0.0) {
                v.toInt().toString()
            } else {
                m.value
            }
        }

        return out
    }
}
