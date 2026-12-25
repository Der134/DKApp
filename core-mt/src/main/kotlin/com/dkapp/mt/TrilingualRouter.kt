package com.dkapp.mt

/**
 * 三语支持矩阵：丹麦语 (da) / 中文 (zh) / 英语 (en) / 中英混说 (zh_en)。
 */
enum class SpokenLanguage(
    val code: String,
    val shortLabel: String,
    val displayName: String,
    val mtTargetName: String,
    val validAsTarget: Boolean
) {
    DA("da", "丹", "丹麦语", HyMt3PromptBuilder.TARGET_DANISH, true),
    ZH("zh", "中", "中文", HyMt3PromptBuilder.TARGET_CHINESE, true),
    EN("en", "英", "英语", HyMt3PromptBuilder.TARGET_ENGLISH, true),
    ZH_EN_AUTO("zh_en", "中/英", "中英混说", HyMt3PromptBuilder.TARGET_CHINESE, false);

    companion object {
        val sourceOptions: List<SpokenLanguage> = listOf(DA, ZH_EN_AUTO, ZH, EN)
        val targetOptions: List<SpokenLanguage> = listOf(ZH, EN, DA)

        fun fromCode(code: String?, fallback: SpokenLanguage = DA): SpokenLanguage {
            return fromCodeOrNull(code) ?: fallback
        }

        /**
         * 严格解析语种代码；缺失或未知返回 null（旧记录不得臆断为丹麦语，见 D04）。
         */
        fun fromCodeOrNull(code: String?): SpokenLanguage? {
            if (code.isNullOrBlank()) return null
            return entries.firstOrNull { it.code.equals(code.trim(), ignoreCase = true) }
        }
    }
}

enum class ActiveAsrKind {
    PIANISSIMO_DA,
    PARAKEET_110M_DA_FP32,
    XASR_ZH_EN,
    SENSEVOICE_ZH_EN
}

data class TranslationRouteDecision(
    val shouldSkipSameLang: Boolean,
    val detectedLanguage: SpokenLanguage,
    val effectiveTarget: SpokenLanguage
)

/**
 * 三语路由与同语免译决策器：
 * - 按源语种在丹麦语 ASR（pianissimo-da）与中英 ASR（X-ASR / SenseVoice）间严格互斥路由；
 * - 中英混说模式下按汉字与拉丁字母比例识别主导语种，与目标语一致时跳过 MT 节省功耗与延迟。
 */
object TrilingualLanguageRouter {

    fun normalizePair(
        source: SpokenLanguage,
        target: SpokenLanguage
    ): Pair<SpokenLanguage, SpokenLanguage> {
        val safeTarget = if (target.validAsTarget) target else SpokenLanguage.ZH
        if (source != safeTarget) {
            return source to safeTarget
        }
        val autoAdjustedTarget = when (source) {
            SpokenLanguage.DA -> SpokenLanguage.ZH
            SpokenLanguage.ZH -> SpokenLanguage.EN
            SpokenLanguage.EN -> SpokenLanguage.ZH
            SpokenLanguage.ZH_EN_AUTO -> SpokenLanguage.ZH
        }
        return source to autoAdjustedTarget
    }

    fun resolveAsrKind(
        source: SpokenLanguage,
        preferredZhEn: String,
        hasXAsr: Boolean,
        hasSenseVoice: Boolean,
        preferredDa: String = "PIANISSIMO_DA",
        hasParakeet110m: Boolean = false
    ): ActiveAsrKind {
        if (source == SpokenLanguage.DA) {
            return if (preferredDa.equals("PARAKEET_110M_FP32", ignoreCase = true) && hasParakeet110m) {
                ActiveAsrKind.PARAKEET_110M_DA_FP32
            } else {
                ActiveAsrKind.PIANISSIMO_DA
            }
        }
        val wantSenseVoice = preferredZhEn.equals("SENSEVOICE", ignoreCase = true)
        return when {
            wantSenseVoice && hasSenseVoice -> ActiveAsrKind.SENSEVOICE_ZH_EN
            !wantSenseVoice && hasXAsr -> ActiveAsrKind.XASR_ZH_EN
            hasXAsr -> ActiveAsrKind.XASR_ZH_EN
            hasSenseVoice -> ActiveAsrKind.SENSEVOICE_ZH_EN
            else -> if (wantSenseVoice) ActiveAsrKind.SENSEVOICE_ZH_EN else ActiveAsrKind.XASR_ZH_EN
        }
    }

    fun detectDominantLanguage(text: String, configuredSource: SpokenLanguage): SpokenLanguage {
        var cjkCount = 0
        var latinCount = 0
        for (ch in text) {
            when {
                ch.code in 0x4E00..0x9FFF -> cjkCount++
                ch in 'a'..'z' || ch in 'A'..'Z' || ch in '\u00C0'..'\u024F' -> latinCount++
            }
        }
        if (configuredSource == SpokenLanguage.DA) {
            return if (cjkCount >= 2 && cjkCount >= latinCount) {
                SpokenLanguage.ZH
            } else {
                SpokenLanguage.DA
            }
        }
        if (cjkCount >= 1 && (latinCount == 0 || cjkCount * 4 >= latinCount)) {
            return SpokenLanguage.ZH
        }
        if (latinCount > 0) {
            return SpokenLanguage.EN
        }
        return configuredSource
    }

    fun resolveTranslationDecision(
        text: String,
        configuredSource: SpokenLanguage,
        configuredTarget: SpokenLanguage
    ): TranslationRouteDecision {
        val (_, safeTarget) = normalizePair(configuredSource, configuredTarget)
        val detected = detectDominantLanguage(text, configuredSource)
        if (detected == safeTarget) {
            return TranslationRouteDecision(
                shouldSkipSameLang = true,
                detectedLanguage = detected,
                effectiveTarget = safeTarget
            )
        }
        return TranslationRouteDecision(
            shouldSkipSameLang = false,
            detectedLanguage = detected,
            effectiveTarget = safeTarget
        )
    }

    fun pairBadge(source: SpokenLanguage, target: SpokenLanguage): String {
        val (s, t) = normalizePair(source, target)
        return "${s.shortLabel}→${t.shortLabel}"
    }
}
