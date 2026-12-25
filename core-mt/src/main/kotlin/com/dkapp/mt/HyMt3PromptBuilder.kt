package com.dkapp.mt

data class MtGlossaryPair(
    val sourceDanish: String,
    val targetChinese: String
)

/**
 * 严格遵循腾讯混元 Hy-MT3-1.8B 官方中文翻译指令模板：
 * - 严禁改写为英文 System Prompt 或要求 JSON 输出。
 * - 支持 KV-Cache 前缀缓存（将指令头 + 术语表作为静态前缀预热，单句翻译仅增量计算源句）。
 */
object HyMt3PromptBuilder {

    const val TARGET_CHINESE = "中文"
    const val TARGET_ENGLISH = "英语"
    const val TARGET_DANISH = "丹麦语"

    fun buildStaticPrefix(
        targetLang: String = TARGET_CHINESE,
        glossary: List<MtGlossaryPair> = emptyList(),
        sourceLang: SpokenLanguage? = null
    ): String {
        val validPairs = glossary.filter { it.sourceDanish.isNotBlank() && it.targetChinese.isNotBlank() }
        val sb = StringBuilder()
        if (validPairs.isNotEmpty()) {
            sb.append("参考下面的翻译：\n")
            for (pair in validPairs) {
                sb.append("${pair.sourceDanish.trim()} 翻译成 ${pair.targetChinese.trim()}\n")
            }
        }
        sb.append("将以下文本翻译为")
        sb.append(targetLang)
        val isDanishToZhOrEn = sourceLang == SpokenLanguage.DA &&
            (targetLang == TARGET_CHINESE || targetLang == TARGET_ENGLISH || targetLang == "Chinese" || targetLang == "English")
        val isZhToDanish = (targetLang == TARGET_DANISH || targetLang == "Danish")
        when {
            validPairs.isNotEmpty() && isZhToDanish -> {
                sb.append("，注意必须原样使用上面指定的译名、不得改写或替换，并按丹麦语习惯保留地址“路名 门牌号”顺序（门牌号在路名后且不加序数点）及出发/到达方向，确定事实须译为陈述句（勿弱化为提议），只需要输出翻译后的结果，不要额外解释：\n\n")
            }
            validPairs.isNotEmpty() && isDanishToZhOrEn -> {
                sb.append("，注意必须原样使用上面指定的译名、不得改写或替换，并准确保留具体时间（勿臆造上午/下午/晚上）、出发/到达方向、否定及事实确定性，只需要输出翻译后的结果，不要额外解释：\n\n")
            }
            validPairs.isNotEmpty() -> {
                sb.append("，注意必须原样使用上面指定的译名、不得改写或替换，并准确保留出发/到达方向与原词本义，只需要输出翻译后的结果，不要额外解释：\n\n")
            }
            isZhToDanish -> {
                sb.append("，注意按丹麦语习惯保留地址“路名 门牌号”顺序（门牌号在路名后且不加序数点）及出发/到达方向，确定事实须译为陈述句（勿弱化为提议），只需要输出翻译后的结果，不要额外解释：\n\n")
            }
            isDanishToZhOrEn -> {
                sb.append("，注意准确保留具体时间（勿臆造上午/下午/晚上）、出发/到达方向、否定及事实确定性，只需要输出翻译后的结果，不要额外解释：\n\n")
            }
            else -> {
                sb.append("，注意只需要输出翻译后的结果，不要额外解释：\n\n")
            }
        }
        return sb.toString()
    }

    fun buildFullPrompt(
        sourceText: String,
        targetLang: String = TARGET_CHINESE,
        glossary: List<MtGlossaryPair> = emptyList(),
        sourceLang: SpokenLanguage? = null
    ): String {
        return buildStaticPrefix(targetLang, glossary, sourceLang) + sourceText.trim()
    }

    /**
     * 构造 Hy-MT3-7B 官方上下文背景精校指令（参考 HuggingFace Hy-MT3-7B Structured Data 2 模板）。
     */
    fun buildContextRefinementPrompt(
        sourceText: String,
        backgroundContext: String,
        targetLang: String = TARGET_CHINESE,
        glossary: List<MtGlossaryPair> = emptyList()
    ): String {
        if (backgroundContext.isBlank()) {
            return buildFullPrompt(sourceText, targetLang, glossary)
        }
        val validPairs = glossary.filter { it.sourceDanish.isNotBlank() && it.targetChinese.isNotBlank() }
        val sb = StringBuilder()
        if (validPairs.isNotEmpty()) {
            sb.append("参考下面的翻译：\n")
            for (pair in validPairs) {
                sb.append("${pair.sourceDanish.trim()} 翻译成 ${pair.targetChinese.trim()}\n")
            }
        }
        sb.append("【背景信息】\n")
        sb.append(backgroundContext.trim())
        sb.append("\n\n请结合背景信息将以下文本翻译为")
        sb.append(targetLang)
        if (validPairs.isNotEmpty()) {
            sb.append("，注意必须原样使用上面指定的译名、不得改写或替换，只需要输出翻译后的结果，不要额外解释：\n\n【待翻译文本】\n")
        } else {
            sb.append("，注意只需要输出翻译后的结果，不要额外解释：\n\n【待翻译文本】\n")
        }
        sb.append(sourceText.trim())
        return sb.toString()
    }
}
