package com.dkapp.ui

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle

data class WordTapEvent(
    val tappedWord: String,
    val lineTokens: List<String>,
    val tokenIndex: Int,
    val fullText: String,
    val isCjk: Boolean
)

/**
 * 字幕单击选词组件：
 * - 基于 [TextLayoutResult.getOffsetForPosition] 精确定位点按的丹麦语/英语/中文片段；
 * - 仅使用 [detectTapGestures]，不抢占 LazyColumn 垂直滚动手势。
 */
@Composable
fun DkTappableWordText(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onWordTap: (WordTapEvent) -> Unit
) {
    var layoutResult by remember(text) { mutableStateOf<TextLayoutResult?>(null) }

    Text(
        text = text,
        style = style,
        color = color,
        onTextLayout = { layoutResult = it },
        modifier = if (enabled && text.isNotBlank()) {
            modifier.pointerInput(text) {
                detectTapGestures { offset ->
                    val layout = layoutResult ?: return@detectTapGestures
                    val charIndex = layout.getOffsetForPosition(offset)
                    extractWordTapEvent(text, charIndex)?.let(onWordTap)
                }
            }
        } else {
            modifier
        }
    )
}

internal fun extractWordTapEvent(fullText: String, charOffset: Int): WordTapEvent? {
    if (fullText.isBlank()) return null
    val safeOffset = charOffset.coerceIn(0, (fullText.length - 1).coerceAtLeast(0))
    val ch = fullText[safeOffset]

    if (ch in '\u4e00'..'\u9fff') {
        var start = safeOffset
        var end = safeOffset + 1
        while (start > 0 && fullText[start - 1] in '\u4e00'..'\u9fff') start--
        while (end < fullText.length && fullText[end] in '\u4e00'..'\u9fff') end++
        val cjkRun = fullText.substring(start, end)
        val rel = safeOffset - start
        val winStart = if (rel + 1 < cjkRun.length) rel else (rel - 1).coerceAtLeast(0)
        val winEnd = (winStart + 2).coerceAtMost(cjkRun.length)
        val tapped = cjkRun.substring(winStart, winEnd)
        val candidates = linkedSetOf(tapped)
        if (cjkRun.length >= 3) {
            val s3 = (rel - 1).coerceIn(0, cjkRun.length - 3)
            candidates += cjkRun.substring(s3, s3 + 3)
        }
        if (cjkRun.length >= 4) {
            val s4 = (rel - 1).coerceIn(0, cjkRun.length - 4)
            candidates += cjkRun.substring(s4, s4 + 4)
        }
        candidates += cjkRun.substring(rel, rel + 1)
        return WordTapEvent(
            tappedWord = tapped,
            lineTokens = candidates.toList(),
            tokenIndex = 0,
            fullText = fullText,
            isCjk = true
        )
    }

    var probe = safeOffset
    fun isLatinChar(c: Char): Boolean = c.isLetterOrDigit() || c in "æøåÆØÅ'-"
    if (!isLatinChar(fullText[probe])) {
        probe = when {
            probe + 1 < fullText.length && isLatinChar(fullText[probe + 1]) -> probe + 1
            probe > 0 && isLatinChar(fullText[probe - 1]) -> probe - 1
            else -> return null
        }
    }
    var wStart = probe
    var wEnd = probe + 1
    while (wStart > 0 && isLatinChar(fullText[wStart - 1])) wStart--
    while (wEnd < fullText.length && isLatinChar(fullText[wEnd])) wEnd++
    val tapped = fullText.substring(wStart, wEnd).trim('\'', '-')
    if (tapped.isEmpty()) return null

    val lineStart = fullText.lastIndexOf('\n', startIndex = wStart).let { if (it < 0) 0 else it + 1 }
    val lineEnd = fullText.indexOf('\n', startIndex = wStart).let { if (it < 0) fullText.length else it }
    val lineSlice = fullText.substring(lineStart, lineEnd)
    val tokens = mutableListOf<String>()
    var hitIdx = -1
    val regex = Regex("[\\p{L}\\p{N}æøåÆØÅ][\\p{L}\\p{N}æøåÆØÅ'-]*")
    for (m in regex.findAll(lineSlice)) {
        val clean = m.value.trim('\'', '-')
        if (clean.isEmpty()) continue
        val gs = lineStart + m.range.first
        val ge = lineStart + m.range.last + 1
        if (wStart >= gs - 1 && wEnd <= ge + 1 && hitIdx < 0) {
            hitIdx = tokens.size
        }
        tokens += clean
    }
    if (hitIdx < 0) {
        tokens += tapped
        hitIdx = tokens.lastIndex
    }
    return WordTapEvent(
        tappedWord = tapped,
        lineTokens = tokens,
        tokenIndex = hitIdx,
        fullText = fullText,
        isCjk = false
    )
}
