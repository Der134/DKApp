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

    private val activeTargetLangs = setOf("中文", "英语", "Chinese", "English")

    private val hundredMultiplierWords = mapOf(
        "et" to 1, "ét" to 1, "to" to 2, "tre" to 3, "fire" to 4, "fem" to 5,
        "seks" to 6, "syv" to 7, "otte" to 8, "ni" to 9
    )

    private val hundredeOgRegex = Regex(
        """(?<![a-zæøåé0-9_])(?:(et|ét|to|tre|fire|fem|seks|syv|otte|ni)\s+)?hundrede\s+og\s+([a-zæøåé]+)(?![a-zæøåé0-9_])(?!\s+(?:halv|kvart)(?![a-zæøåé0-9_]))""",
        RegexOption.IGNORE_CASE
    )

    private val vigesimalWordRegex = Regex(
        """(?<![a-zæøåé0-9_])((?:(?:en|én|et|ét|to|tre|fire|fem|seks|syv|otte|ni)og)?(?:halvtreds|tres|halvfjerds|firs|halvfems)(?:indstyve)?)(?![a-zæøåé0-9_])""",
        RegexOption.IGNORE_CASE
    )

    fun normalizeForMt(sourceText: String, targetLang: String): String {
        if (sourceText.isEmpty() || targetLang !in activeTargetLangs) return sourceText

        var out = DanishEntityEngine.normalizeClockTrapsForMt(sourceText)

        out = hundredeOgRegex.replace(out) { m ->
            val multWord = m.groupValues[1].lowercase()
            val tailWord = m.groupValues[2].lowercase()
            val multVal = if (multWord.isEmpty()) 1 else hundredMultiplierWords[multWord]
            val tailVal = DanishNumberParser.parseSingleDanishWord(tailWord)
            if (multVal != null && tailVal != null && tailVal >= 1.0 && tailVal <= 99.0 && tailVal % 1.0 == 0.0) {
                (multVal * 100 + tailVal.toInt()).toString()
            } else {
                m.value
            }
        }

        out = vigesimalWordRegex.replace(out) { m ->
            val v = DanishNumberParser.parseSingleDanishWord(m.groupValues[1])
            if (v != null && v in 50.0..99.0 && v % 1.0 == 0.0) {
                v.toInt().toString()
            } else {
                m.value
            }
        }

        return out
    }
}
