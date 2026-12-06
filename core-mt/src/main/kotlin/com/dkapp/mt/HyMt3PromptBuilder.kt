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
        glossary: List<MtGlossaryPair> = emptyList()
    ): String {
        val sb = StringBuilder()
        if (glossary.isNotEmpty()) {
            sb.append("参考下面的翻译：\n")
            for (pair in glossary) {
                if (pair.sourceDanish.isNotBlank() && pair.targetChinese.isNotBlank()) {
                    sb.append("${pair.sourceDanish.trim()} 翻译成 ${pair.targetChinese.trim()}\n")
                }
            }
        }
        sb.append("将以下文本翻译为")
        sb.append(targetLang)
        sb.append("，注意只需要输出翻译后的结果，不要额外解释：\n\n")
        return sb.toString()
    }

    fun buildFullPrompt(
        sourceText: String,
        targetLang: String = TARGET_CHINESE,
        glossary: List<MtGlossaryPair> = emptyList()
    ): String {
        return buildStaticPrefix(targetLang, glossary) + sourceText.trim()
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
        val sb = StringBuilder()
        if (glossary.isNotEmpty()) {
            val validPairs = glossary.filter { it.sourceDanish.isNotBlank() && it.targetChinese.isNotBlank() }
            if (validPairs.isNotEmpty()) {
                sb.append("参考下面的翻译：\n")
                for (pair in validPairs) {
                    sb.append("${pair.sourceDanish.trim()} 翻译成 ${pair.targetChinese.trim()}\n")
                }
            }
        }
        sb.append("【背景信息】\n")
        sb.append(backgroundContext.trim())
        sb.append("\n\n请结合背景信息将以下文本翻译为")
        sb.append(targetLang)
        sb.append("，注意只需要输出翻译后的结果，不要额外解释：\n\n【待翻译文本】\n")
        sb.append(sourceText.trim())
        return sb.toString()
    }
}
