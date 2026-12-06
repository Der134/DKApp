package com.dkapp.overlay

import com.dkapp.session.OverlaySubtitleState

data class StreamingTextSegments(
    val fixedPrefix: String,
    val provisionalTail: String
) {
    val fullText: String get() = fixedPrefix + provisionalTail
}

data class MinimalOverlayContent(
    val sourceSegments: StreamingTextSegments,
    val targetSegments: StreamingTextSegments,
    val showSource: Boolean
)

/**
 * 纯 Kotlin 悬浮字幕流式前后缀切分与 4 行穿透窗裁切逻辑：
 * - 对接图 1/图 2「纯白已稳定前缀 + 半透明灰未定稿/流式尾字」渲染需求；
 * - 支持 `TARGET_ONLY` 仅译文模式与免提本人声纹 `isSelfVoice` 跳过占位规则。
 */
object OverlayStreamFormatter {

    /**
     * 基于最长公共前缀（LCP）切分稳定前缀与临时流式尾字：
     * - 当同一活跃句正在流式生成中（`isFinalized == false`）且当前文本长于上轮文本时，
     *   至少保留末尾 [tailBufferChars]（且不劈断英文单词或 UTF-16 代理对）为半透明灰尾字。
     */
    fun splitStableAndStreamingTail(
        previousText: String,
        currentText: String,
        isFinalized: Boolean,
        tailBufferChars: Int = 2
    ): StreamingTextSegments {
        if (currentText.isEmpty()) return StreamingTextSegments("", "")
        if (isFinalized) return StreamingTextSegments(currentText, "")

        var lcp = 0
        val minLen = minOf(previousText.length, currentText.length)
        while (lcp < minLen && previousText[lcp] == currentText[lcp]) {
            lcp++
        }
        val maxStable = (currentText.length - tailBufferChars.coerceAtLeast(1)).coerceAtLeast(0)
        var splitAt = if (previousText.isEmpty()) {
            0
        } else {
            minOf(lcp, maxStable)
        }
        // 不拆分 UTF-16 代理对，不切断正在拼写的连续拉丁词
        if (splitAt > 0 && splitAt < currentText.length && Character.isLowSurrogate(currentText[splitAt])) {
            splitAt--
        }
        while (splitAt > 0 && splitAt < currentText.length &&
            isLatinLetter(currentText[splitAt - 1]) &&
            isLatinLetter(currentText[splitAt])
        ) {
            splitAt--
        }
        while (splitAt in 1 until maxStable && currentText[splitAt].isWhitespace()) {
            splitAt++
        }
        return StreamingTextSegments(
            fixedPrefix = currentText.substring(0, splitAt),
            provisionalTail = currentText.substring(splitAt)
        )
    }

    /**
     * 构建 4 行极简穿透态的源文/译文展示内容（自动过滤免提本人 `isSelfVoice` 段落，优先展示活跃流式尾段或最新已提交句）。
     */
    fun buildMinimalContent(
        state: OverlaySubtitleState,
        displayMode: String,
        previousLiveTarget: String,
        maxSourceChars: Int = 110,
        maxTargetChars: Int = 90,
        isEnglish: Boolean = false
    ): MinimalOverlayContent {
        val showSource = !displayMode.equals("TARGET_ONLY", ignoreCase = true)
        val nonSelfUtterances = state.recentLines.filterNot { it.isSelfVoice }

        val activeSrcFull = (state.fixedSourceDraft + state.provisionalSourceDraft).trim()
        val sourceSegments = if (activeSrcFull.isNotEmpty()) {
            val hasProvisionalSrc = state.provisionalSourceDraft.isNotEmpty()
            val clippedFixed = clipTailKeepWord(
                text = state.fixedSourceDraft,
                maxChars = maxSourceChars,
                preserveTrailingSpace = hasProvisionalSrc
            )
            val remain = (maxSourceChars - clippedFixed.length).coerceAtLeast(12)
            StreamingTextSegments(
                fixedPrefix = clippedFixed,
                provisionalTail = state.provisionalSourceDraft.take(remain)
            )
        } else {
            val lastSrc = nonSelfUtterances.lastOrNull()?.sourceText?.trim().orEmpty()
            StreamingTextSegments(clipTailKeepWord(lastSrc, maxSourceChars), "")
        }

        val liveTgt = state.liveTargetText.trim()
        val targetSegments = if (liveTgt.isNotEmpty()) {
            val seg = splitStableAndStreamingTail(previousLiveTarget, liveTgt, isFinalized = false)
            StreamingTextSegments(
                fixedPrefix = clipTailKeepWord(
                    text = seg.fixedPrefix,
                    maxChars = maxTargetChars,
                    preserveTrailingSpace = seg.provisionalTail.isNotEmpty()
                ),
                provisionalTail = seg.provisionalTail
            )
        } else {
            val lastDone = nonSelfUtterances.lastOrNull {
                !it.isSameLang && it.targetText.isNotBlank()
            }?.targetText?.trim().orEmpty()
            val fallbackText = if (lastDone.isNotEmpty()) {
                lastDone
            } else if (state.isThermalMtPaused) {
                if (isEnglish) "Thermal pause (recording active)" else "高温暂停翻译（录音保底中）"
            } else {
                ""
            }
            StreamingTextSegments(clipTailKeepWord(fallbackText, maxTargetChars), "")
        }

        return MinimalOverlayContent(
            sourceSegments = if (showSource) sourceSegments else StreamingTextSegments("", ""),
            targetSegments = targetSegments,
            showSource = showSource
        )
    }

    /**
     * 构建展开操控卡的源文与译文段落（保留最近 1–2 句定稿为纯白前缀，叠加当前流式灰字后缀）。
     */
    fun buildExpandedContent(
        state: OverlaySubtitleState,
        previousLiveTarget: String,
        isEnglish: Boolean = false
    ): Pair<StreamingTextSegments, StreamingTextSegments> {
        val history = state.recentLines.takeLast(2)
        val activeSrc = (state.fixedSourceDraft + state.provisionalSourceDraft).trim()
        val selfTag = if (isEnglish) "[Me] " else "[本人] "
        val committedSrc = history.joinToString("\n") { line ->
            if (line.isSelfVoice) "$selfTag${line.sourceText}" else line.sourceText
        }
        val fixedSrc = buildString {
            if (committedSrc.isNotEmpty()) append(committedSrc)
            if (state.fixedSourceDraft.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append(state.fixedSourceDraft)
            }
        }
        val tailSrc = if (activeSrc.isNotEmpty() && state.fixedSourceDraft.isBlank()) {
            (if (fixedSrc.isNotEmpty()) "\n" else "") + state.provisionalSourceDraft
        } else {
            state.provisionalSourceDraft
        }

        val committedTgt = history.mapNotNull { line ->
            when {
                line.isSelfVoice || line.isSameLang -> null
                line.targetText.isNotBlank() -> line.targetText
                else -> null
            }
        }.joinToString("\n")

        val liveTgt = state.liveTargetText.trim()
        val liveTgtSeg = if (liveTgt.isNotEmpty()) {
            splitStableAndStreamingTail(previousLiveTarget, liveTgt, isFinalized = false)
        } else {
            StreamingTextSegments("", "")
        }
        val fixedTgt = buildString {
            if (committedTgt.isNotEmpty()) append(committedTgt)
            if (liveTgtSeg.fixedPrefix.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append(liveTgtSeg.fixedPrefix)
            }
        }
        val tailTgt = if (liveTgtSeg.fixedPrefix.isEmpty() && liveTgtSeg.provisionalTail.isNotEmpty()) {
            (if (fixedTgt.isNotEmpty()) "\n" else "") + liveTgtSeg.provisionalTail
        } else {
            liveTgtSeg.provisionalTail
        }

        return StreamingTextSegments(fixedSrc, tailSrc) to StreamingTextSegments(fixedTgt, tailTgt)
    }

    internal fun clipTailKeepWord(
        text: String,
        maxChars: Int,
        preserveTrailingSpace: Boolean = false
    ): String {
        val clean = if (preserveTrailingSpace) text.trimStart() else text.trim()
        if (clean.length <= maxChars || maxChars <= 0) return clean
        var start = clean.length - maxChars
        while (start < clean.length - 1 && isLatinLetter(clean[start])) {
            start++
        }
        if (start >= clean.length - 4) start = clean.length - maxChars
        return clean.substring(start).trimStart()
    }

    private fun isLatinLetter(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '\u00C0'..'\u024F'
}
