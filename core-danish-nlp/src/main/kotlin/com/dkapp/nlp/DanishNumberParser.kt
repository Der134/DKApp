package com.dkapp.nlp

/**
 * 确定性丹麦语数词解析器（支持基数词、二十进制、倒装复合词、分数及丹麦格式阿拉伯数字）。
 * 严禁使用 LLM 猜测或生成数字。
 */
object DanishNumberParser {

    private val smallWords = mapOf(
        "nul" to 0.0,
        "en" to 1.0, "én" to 1.0, "et" to 1.0, "ét" to 1.0,
        "to" to 2.0,
        "tre" to 3.0,
        "fire" to 4.0,
        "fem" to 5.0,
        "seks" to 6.0,
        "syv" to 7.0,
        "otte" to 8.0,
        "ni" to 9.0,
        "ti" to 10.0,
        "elleve" to 11.0,
        "tolv" to 12.0,
        "tretten" to 13.0,
        "fjorten" to 14.0,
        "femten" to 15.0,
        "seksten" to 16.0,
        "sytten" to 17.0,
        "atten" to 18.0,
        "nitten" to 19.0
    )

    private val tensWords = mapOf(
        "tyve" to 20.0,
        "tredive" to 30.0,
        "fyrre" to 40.0,
        "fyrretyve" to 40.0,
        "halvtreds" to 50.0,
        "halvtredsindstyve" to 50.0,
        "tres" to 60.0,
        "tresindstyve" to 60.0,
        "halvfjerds" to 70.0,
        "halvfjerdsindstyve" to 70.0,
        "firs" to 80.0,
        "firsindstyve" to 80.0,
        "halvfems" to 90.0,
        "halvfemsindstyve" to 90.0
    )

    private val unitDigits = mapOf(
        "en" to 1, "én" to 1, "et" to 1, "ét" to 1,
        "to" to 2, "tre" to 3, "fire" to 4, "fem" to 5,
        "seks" to 6, "syv" to 7, "otte" to 8, "ni" to 9
    )

    private val fractionWords = mapOf(
        "halv" to 0.5,
        "halvt" to 0.5,
        "halve" to 0.5,
        "halvanden" to 1.5,
        "halvtredje" to 2.5,
        "halvfjerde" to 3.5,
        "halvfemte" to 4.5,
        "kvart" to 0.25
    )

    private val compoundRegex = Regex("""^([a-zæøåé]+)og([a-zæøå]+)$""")

    /**
     * 解析单个丹麦语数词（如 "halvfems"、"fireoghalvfems"、"halvanden"）或混合空格词组（如 "to tusind fem hundrede"）。
     */
    fun parsePhrase(raw: String): Double? {
        val cleaned = raw.trim().lowercase()
            .replace(Regex("""[,;!?]+$"""), "")
            .trim()
        if (cleaned.isEmpty()) return null

        // 1. 优先尝试丹麦格式阿拉伯数字（千分位 '.'，小数 ','）
        parseArabicDanish(cleaned)?.let { return it }

        // 2. 常见组合分数表达
        when (cleaned) {
            "en kvart", "et kvart", "én kvart" -> return 0.25
            "tre kvart", "trekvart" -> return 0.75
            "en halv", "et halvt" -> return 0.5
        }

        // 3. 逐词累加解析复合丹麦数词
        val tokens = cleaned.split(Regex("""[\s-]+""")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null

        if (tokens.size == 1) {
            return parseSingleDanishWord(tokens[0])
        }

        // 检查是否全为合法数词成分，防止将非数词误吞
        var total = 0.0
        var current = 0.0
        var parsedAny = false
        var idx = 0
        while (idx < tokens.size) {
            val tok = tokens[idx]
            if (tok == "og") {
                idx++
                continue
            }
            // 处理 "en halv" / "et halvt" 作为单一 0.5 消费（避免 "hundrede og en halv" 误累加为 101.5）
            if ((tok == "en" || tok == "én") && idx + 1 < tokens.size &&
                (tokens[idx + 1] == "halv" || tokens[idx + 1] == "halve") && parsedAny
            ) {
                current += 0.5
                idx += 2
                continue
            }
            if ((tok == "et" || tok == "ét") && idx + 1 < tokens.size &&
                tokens[idx + 1] == "halvt" && parsedAny
            ) {
                current += 0.5
                idx += 2
                continue
            }
            if ((tok == "halv" || tok == "halvt") && idx == tokens.lastIndex && parsedAny) {
                current += 0.5
                idx++
                continue
            }
            if ((tok == "kvart") && parsedAny) {
                current += 0.25
                idx++
                continue
            }

            when (tok) {
                "hundrede", "hundred" -> {
                    val mult = if (current == 0.0) 1.0 else current
                    current = mult * 100.0
                    parsedAny = true
                }
                "tusind", "tusinde" -> {
                    val mult = if (current == 0.0) 1.0 else current
                    total += mult * 1000.0
                    current = 0.0
                    parsedAny = true
                }
                "million", "millioner", "mio", "mio." -> {
                    val mult = if (current == 0.0) 1.0 else current
                    total += mult * 1_000_000.0
                    current = 0.0
                    parsedAny = true
                }
                "milliard", "milliarder", "mia", "mia." -> {
                    val mult = if (current == 0.0) 1.0 else current
                    total += mult * 1_000_000_000.0
                    current = 0.0
                    parsedAny = true
                }
                else -> {
                    val v = parseArabicDanish(tok) ?: parseSingleDanishWord(tok) ?: return null
                    current += v
                    parsedAny = true
                }
            }
            idx++
        }
        return if (parsedAny) total + current else null
    }

    internal fun isValidUnitDigitWord(word: String): Boolean =
        word.trim().lowercase() in unitDigits

    /**
     * 解析单个丹麦语数词（不含空格）。
     */
    fun parseSingleDanishWord(word: String): Double? {
        val w = word.trim().lowercase()
        smallWords[w]?.let { return it }
        tensWords[w]?.let { return it }
        fractionWords[w]?.let { return it }
        when (w) {
            "hundrede", "hundred" -> return 100.0
            "tusind", "tusinde" -> return 1000.0
            "trekvart" -> return 0.75
        }
        // 倒装二十进制/十位复合词：如 "toogfyrre" -> 42, "fireoghalvfems" -> 94
        compoundRegex.matchEntire(w)?.let { match ->
            val onesWord = match.groupValues[1]
            val tensWord = match.groupValues[2]
            val ones = unitDigits[onesWord] ?: return null
            val tens = tensWords[tensWord] ?: return null
            return tens + ones
        }
        return null
    }

    /**
     * 解析丹麦或通用阿拉伯数字文本：
     * - `120.000` -> 120000.0
     * - `120.000,50` -> 120000.5
     * - `350,25` -> 350.25
     * - `3.5` -> 3.5（非3位分组小数）
     */
    fun parseArabicDanish(raw: String): Double? {
        val s = raw.trim()
        if (s.isEmpty() || !s.any { it.isDigit() }) return null
        if (!s.all { it.isDigit() || it == '.' || it == ',' }) return null

        // 若同时存在 '.' 和 ','：丹麦标准为 '.' 作千分位，',' 作小数点
        val normalized = when {
            s.contains('.') && s.contains(',') -> {
                if (s.lastIndexOf(',') > s.lastIndexOf('.')) {
                    s.replace(".", "").replace(",", ".")
                } else {
                    s.replace(",", "")
                }
            }
            s.contains(',') -> {
                val parts = s.split(',')
                if (parts.size == 2 && parts[1].length <= 2) {
                    s.replace(",", ".")
                } else if (parts.all { it.isNotEmpty() } && parts.drop(1).all { it.length == 3 }) {
                    s.replace(",", "")
                } else {
                    s.replace(",", ".")
                }
            }
            s.contains('.') -> {
                val parts = s.split('.')
                // 如 120.000 或 1.250.000 视为丹麦千分位
                if (parts.size >= 2 && parts[0].length in 1..3 && parts.drop(1).all { it.length == 3 }) {
                    s.replace(".", "")
                } else {
                    s
                }
            }
            else -> s
        }
        return normalized.toDoubleOrNull()
    }

    /**
     * 判断一个 token 是否可作为丹麦语数词片段参与组合。
     */
    fun isDanishNumberToken(token: String): Boolean {
        val w = token.trim().lowercase()
        if (w == "og") return true
        if (w in setOf("hundrede", "hundred", "tusind", "tusinde", "million", "millioner", "mio", "milliard", "milliarder", "mia")) {
            return true
        }
        return parseSingleDanishWord(w) != null || parseArabicDanish(w) != null
    }
}
