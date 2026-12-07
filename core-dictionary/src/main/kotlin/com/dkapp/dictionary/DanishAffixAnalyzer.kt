package com.dkapp.dictionary

/**
 * 丹麦语高频词缀解析器（用于辅助长难词与复合词记忆，如 u- 否定、gen- 再次、-hed 抽象名词、-fri 无……）。
 */
object DanishAffixAnalyzer {

    private data class AffixSpec(
        val affix: String,
        val isPrefix: Boolean,
        val roleZh: String,
        val roleEn: String
    )

    private val PREFIXES = listOf(
        AffixSpec("over-", true, "超过/跨越（如 oversætte 翻译、overtid 加班）", "Over / cross / super-"),
        AffixSpec("gen-", true, "再次/重做（如 gentage 重复、genbrug 回收）", "Again / re- (repeat or reuse)"),
        AffixSpec("mis-", true, "错误/失误（如 misforstå 误解）", "Wrongly / mis-"),
        AffixSpec("for-", true, "改变/过度/前置（如 forsinket 延误、forbud 禁止）", "Change / intensive / for-"),
        AffixSpec("sam-", true, "共同/联合（如 samarbejde 合作）", "Together / co-"),
        AffixSpec("med-", true, "伴随/共同（如 medarbejder 同事）", "With / co-"),
        AffixSpec("mod-", true, "反对/逆向（如 modtage 接收、modstand 阻力）", "Against / counter-"),
        AffixSpec("ind-", true, "向内/进入（如 indgang 入口、indhold 内容）", "Inward / in-"),
        AffixSpec("ud-", true, "向外/出（如 udgang 出口、udsalg 清仓）", "Outward / out-"),
        AffixSpec("af-", true, "脱离/取消/完成（如 afgang 发车、aflyst 取消）", "Off / away / de-"),
        AffixSpec("u-", true, "否定前缀（不/无，如 ulovlig 不合法）", "Negative prefix (un-/in-/non-)")
    )

    private val SUFFIXES = listOf(
        AffixSpec("-skab", false, "抽象名词后缀（关系/性质，如 venskab 友谊，多为 et）", "Abstract noun (-ship / -hood, often et)"),
        AffixSpec("-hed", false, "抽象名词后缀（性质/状态，如 tryghed 安全感，多为 en）", "Abstract state noun (-ness / -ity, usually en)"),
        AffixSpec("-ning", false, "动作或结果名词（如 regning 账单、bygning 建筑，多为 en）", "Action/result noun (-ing / -tion, usually en)"),
        AffixSpec("-ing", false, "动作或状态名词（如 aflevering 交付、betaling 付款，多为 en）", "Action/state noun (-ing / -tion, usually en)"),
        AffixSpec("-else", false, "动作或经历名词（如 forsinkelse 延误、aftale，多为 en）", "Action/state noun (-tion / -ment)"),
        AffixSpec("-fri", false, "无……的（如 skattefri 免税、glutenfri 无麸质）", "Free of / without (-free)"),
        AffixSpec("-løs", false, "缺少/无……的（如 arbejdsløs 失业的）", "Without / -less"),
        AffixSpec("-fuld", false, "充满……的（如 værdifuld 有价值的）", "Full of (-ful)"),
        AffixSpec("-bar", false, "可……的（如 brugbar 可用的、betalbar）", "Capable of (-able / -ible)"),
        AffixSpec("-lig", false, "形容词后缀（……的，如 daglig 日常的、venlig 友好的）", "Adjectival suffix (-ly / -able)"),
        AffixSpec("-isk", false, "形容词后缀（……的/属性，如 dansk/økonomisk 经济的）", "Adjectival suffix (-ic / -ical)")
    )

    fun analyze(word: String): List<AffixAnnotation> {
        val clean = word.trim().lowercase()
        if (clean.length < 5) return emptyList()
        val found = mutableListOf<AffixAnnotation>()

        for (spec in PREFIXES) {
            val bare = spec.affix.trimEnd('-')
            if (clean.startsWith(bare) && clean.length - bare.length >= 3) {
                found += AffixAnnotation(spec.affix, true, spec.roleZh, spec.roleEn)
                break
            }
        }
        for (spec in SUFFIXES) {
            val bare = spec.affix.trimStart('-')
            if (clean.endsWith(bare) && clean.length - bare.length >= 3) {
                found += AffixAnnotation(spec.affix, false, spec.roleZh, spec.roleEn)
                break
            }
        }
        return found
    }
}
