package com.dkapp.mt

import java.util.Locale

/**
 * 丹麦语常见假朋友/高频歧义词保守提示（仅 DA -> ZH / EN，且用户术语表未覆盖该词时追加）。
 * 不占用 GlossaryHitFilter.MAX_TERMS 的 4 个用户/外名术语槽位。
 */
object DanishFalseFriendHints {

    private val TOKEN_REGEX = Regex("""[\p{L}\p{N}]+(?:-[\p{L}\p{N}]+)*""")

    private val BOLLE_EXCLUDED_CONTEXT = Regex(
        """(?iu)\b(?:(?:at|vil|skal|kan|må|bør|har|havde|gerne)\s+bolle|(?:jeg|du|han|hun|vi|i|de|man)\s+boller|(?:skal|vil|kan|må|bør)\s+(?:jeg|du|han|hun|vi|i|de|man)\s+(?:gerne\s+)?bolle|boller?\s+i\s+(?:karry|selleri)|(?:kød|fiske|suppe)[\s-]*boller(?:ne)?|frikadeller(?:ne)?)\b"""
    )

    private data class Rule(
        val canonical: String,
        val forms: Set<String>,
        val zh: String,
        val en: String,
        val blockedBy: Regex? = null
    )

    private val RULES = listOf(
        Rule(
            canonical = "frokost",
            forms = setOf("frokost", "frokosten", "frokoster", "frokosterne", "frokosts"),
            zh = "午餐",
            en = "lunch"
        ),
        Rule(
            canonical = "bolle",
            forms = setOf("bolle", "bollen", "boller", "bollerne"),
            zh = "小圆面包",
            en = "bread roll",
            blockedBy = BOLLE_EXCLUDED_CONTEXT
        ),
        Rule(
            canonical = "færge",
            forms = setOf("færge", "færgen", "færger", "færgerne", "færges"),
            zh = "渡轮",
            en = "ferry"
        ),
        Rule(
            canonical = "morgenmad",
            forms = setOf("morgenmad", "morgenmaden"),
            zh = "早餐",
            en = "breakfast"
        ),
        Rule(
            canonical = "aftensmad",
            forms = setOf("aftensmad", "aftensmaden"),
            zh = "晚餐",
            en = "dinner"
        )
    )

    fun select(
        source: String,
        targetLang: String,
        userDefinedTerms: List<MtGlossaryPair>
    ): List<MtGlossaryPair> {
        val isEnglish = when (targetLang) {
            HyMt3PromptBuilder.TARGET_CHINESE, "Chinese" -> false
            HyMt3PromptBuilder.TARGET_ENGLISH, "English" -> true
            else -> return emptyList()
        }
        if (source.isBlank()) return emptyList()
        val tokens = TOKEN_REGEX.findAll(source)
            .map { it.value.lowercase(Locale.ROOT) }
            .toSet()
        if (tokens.isEmpty()) return emptyList()

        val coveredCanonicals = userDefinedTerms
            .filter { it.sourceDanish.isNotBlank() && it.targetChinese.isNotBlank() }
            .map { it.sourceDanish.trim().lowercase(Locale.ROOT) }
            .toSet()

        val out = ArrayList<MtGlossaryPair>()
        for (rule in RULES) {
            if (rule.canonical in coveredCanonicals) continue
            if (rule.forms.any { it in coveredCanonicals }) continue
            if (rule.forms.none { it in tokens }) continue
            if (rule.blockedBy?.containsMatchIn(source) == true) continue
            out.add(MtGlossaryPair(rule.canonical, if (isEnglish) rule.en else rule.zh))
        }
        return out
    }
}
