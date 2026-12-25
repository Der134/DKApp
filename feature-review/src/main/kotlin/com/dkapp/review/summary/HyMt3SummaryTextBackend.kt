package com.dkapp.review.summary

import com.dkapp.mt.HyMt3Engine

/**
 * 真实离线 Hy-MT3 摘要后端（Plan B）：
 * - 直接复用 [HyMt3Engine.translateWithRawPrompt]，零新依赖、零网络调用；
 * - 仅当整段输出是单一 Markdown ```json 代码块且内部为合法 JSON 对象时剥离围栏；
 * - 严禁补齐或伪造缺失字段，解析失败交由严格 RFC-8259 解析器拒绝。
 */
class HyMt3SummaryTextBackend(
    private val mtEngine: HyMt3Engine,
    val modelFileName: String,
    val quantTag: String,
    val modelSha256: String,
    private val maxTokens: Int = 1024
) : SuspendSummaryTextBackend {

    override val backendId: String = "hymt3-offline:$quantTag:$modelFileName"

    override suspend fun generateSummaryJson(prompt: String, sessionId: String): String =
        generateSummaryJsonWithTelemetry(prompt, sessionId).text

    override suspend fun generateSummaryJsonWithTelemetry(
        prompt: String,
        sessionId: String
    ): SummaryBackendCallResult {
        val result = mtEngine.translateWithRawPrompt(
            fullPrompt = prompt,
            maxTokens = maxTokens,
            priorityHigh = false
        )
        val cleaned = stripSingleJsonFenceIfValid(result.translatedText)
        return SummaryBackendCallResult(
            text = cleaned,
            rawText = result.translatedText,
            actualInputTokens = result.promptTokens,
            actualOutputTokens = result.generatedTokens,
            tokenCountStatus = TOKEN_COUNT_STATUS_ACTUAL_LLAMA,
            prefillMs = result.prefillMs,
            decodeMs = result.decodeMs,
            tokensPerSec = result.tokensPerSec,
            truncationLikely = result.generatedTokens >= maxTokens
        )
    }

    companion object {
        private val singleFenceRegex = Regex("""^```(?:json|JSON)?\s*\r?\n([\s\S]*?)\r?\n```\s*$""")

        internal fun stripSingleJsonFenceIfValid(raw: String): String {
            val trimmed = raw.trim()
            val match = singleFenceRegex.matchEntire(trimmed) ?: return raw
            val inner = match.groupValues[1].trim()
            // Reject multiple nested fences or non-object payloads
            if (inner.contains("```")) return raw
            val parsed = runCatching { StrictSummaryJsonParser.parse(inner) }.getOrNull()
            return if (parsed is Map<*, *>) inner else raw
        }
    }
}
