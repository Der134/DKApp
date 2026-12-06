package com.dkapp.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.View
import androidx.core.graphics.withSave

/**
 * 1:1 复刻图 2「4 行极简条带穿透态」纯原生渲染视图：
 * - 不借助高斯模糊、零嵌套子 View、零 Compose；
 * - 通过 StaticLayout 逐行测量最后 2 行源语言 + 间距 6dp + 最后 2 行译文的精确文字左右边界，
 *   为每一行单独绘制紧贴文字宽度的 10dp 圆角纯 Alpha 深色胶囊背景条，稳定前缀纯白、尾字半透明灰。
 */
class RowPillTextView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 20, 22, 26)
        style = Paint.Style.FILL
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16f, resources.displayMetrics)
    }

    private val pillRadiusPx = 10f * density
    private val pillPadHPx = 11f * density
    private val pillPadVPx = 4f * density
    private val lineExtraGapPx = 4f * density
    private val sectionGapPx = 6f * density
    private val pillRect = RectF()

    private var sourceSeg = StreamingTextSegments("", "")
    private var targetSeg = StreamingTextSegments("", "")
    private var showSource = true

    private var sourceLayout: StaticLayout? = null
    private var targetLayout: StaticLayout? = null
    private var lastLayoutWidth = -1

    fun setStyle(fontSizeSp: Int, alphaPercent: Int, uiTheme: String = "TITANIUM") {
        val nextPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            fontSizeSp.coerceIn(13, 22).toFloat(),
            resources.displayMetrics
        )
        val alphaInt = ((alphaPercent.coerceIn(65, 92) / 100f) * 235f).toInt().coerceIn(130, 240)
        val isGold = uiTheme.equals("OBSIDIAN_GOLD", ignoreCase = true)
        val nextColor = if (isGold) {
            Color.argb(alphaInt, 22, 19, 15)
        } else {
            Color.argb(alphaInt, 16, 18, 21)
        }
        var changed = false
        if (textPaint.textSize != nextPx) {
            textPaint.textSize = nextPx
            changed = true
        }
        if (pillPaint.color != nextColor) {
            pillPaint.color = nextColor
            changed = true
        }
        if (changed) {
            lastLayoutWidth = -1
            requestLayout()
            invalidate()
        }
    }

    fun updateContent(content: MinimalOverlayContent) {
        if (content.sourceSegments == sourceSeg &&
            content.targetSegments == targetSeg &&
            content.showSource == showSource
        ) {
            return
        }
        sourceSeg = content.sourceSegments
        targetSeg = content.targetSegments
        showSource = content.showSource
        lastLayoutWidth = -1
        requestLayout()
        invalidate()
    }

    private fun buildSpanned(seg: StreamingTextSegments): CharSequence {
        if (seg.fixedPrefix.isEmpty() && seg.provisionalTail.isEmpty()) return ""
        val sb = SpannableStringBuilder()
        if (seg.fixedPrefix.isNotEmpty()) {
            val s0 = sb.length
            sb.append(seg.fixedPrefix)
            sb.setSpan(ForegroundColorSpan(Color.WHITE), s0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (seg.provisionalTail.isNotEmpty()) {
            val s1 = sb.length
            sb.append(seg.provisionalTail)
            sb.setSpan(ForegroundColorSpan(0x88FFFFFF.toInt()), s1, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    private fun rebuildLayoutsIfNeeded(totalWidth: Int) {
        if (totalWidth <= 0 || totalWidth == lastLayoutWidth) return
        lastLayoutWidth = totalWidth
        val availTextW = (totalWidth - (pillPadHPx * 2).toInt()).coerceAtLeast(100)

        sourceLayout = if (showSource && sourceSeg.fullText.isNotBlank()) {
            StaticLayout.Builder.obtain(buildSpanned(sourceSeg), 0, sourceSeg.fullText.length, textPaint, availTextW)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .build()
        } else null

        targetLayout = if (targetSeg.fullText.isNotBlank()) {
            StaticLayout.Builder.obtain(buildSpanned(targetSeg), 0, targetSeg.fullText.length, textPaint, availTextW)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .build()
        } else null
    }

    private fun measureLayoutHeight(layout: StaticLayout?): Float {
        if (layout == null || layout.lineCount == 0) return 0f
        val visibleLines = visibleLineIndices(layout, maxLines = 2)
        if (visibleLines.isEmpty()) return 0f
        var h = 0f
        for ((idx, lineIdx) in visibleLines.withIndex()) {
            val lh = (layout.getLineBottom(lineIdx) - layout.getLineTop(lineIdx)).toFloat() + pillPadVPx * 2
            h += lh
            if (idx < visibleLines.lastIndex) h += lineExtraGapPx
        }
        return h
    }

    private fun visibleLineIndices(layout: StaticLayout, maxLines: Int = 2): List<Int> {
        val total = layout.lineCount
        if (total <= 0) return emptyList()
        val start = (total - maxLines).coerceAtLeast(0)
        return (start until total).filter { i ->
            layout.getLineRight(i) > layout.getLineLeft(i) + 0.5f
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(240)
        rebuildLayoutsIfNeeded(maxW)
        val srcH = measureLayoutHeight(sourceLayout)
        val tgtH = measureLayoutHeight(targetLayout)
        val totalH = buildFloatSum(srcH, tgtH).toInt().coerceAtLeast((8 * density).toInt())
        setMeasuredDimension(maxW, resolveSize(totalH, heightMeasureSpec))
    }

    private fun buildFloatSum(srcH: Float, tgtH: Float): Float {
        var total = 0f
        if (srcH > 0f) total += srcH
        if (srcH > 0f && tgtH > 0f) total += sectionGapPx
        if (tgtH > 0f) total += tgtH
        return total + paddingTop + paddingBottom
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        rebuildLayoutsIfNeeded(width)
        var cursorY = paddingTop.toFloat()

        sourceLayout?.let { sl ->
            val lines = visibleLineIndices(sl, maxLines = 2)
            for (lineIdx in lines) {
                cursorY = drawSingleLinePill(canvas, sl, lineIdx, cursorY)
                cursorY += lineExtraGapPx
            }
            if (lines.isNotEmpty() && targetLayout != null) {
                cursorY += (sectionGapPx - lineExtraGapPx).coerceAtLeast(0f)
            }
        }

        targetLayout?.let { tl ->
            val lines = visibleLineIndices(tl, maxLines = 2)
            for (lineIdx in lines) {
                cursorY = drawSingleLinePill(canvas, tl, lineIdx, cursorY)
                cursorY += lineExtraGapPx
            }
        }
    }

    private fun drawSingleLinePill(canvas: Canvas, layout: StaticLayout, lineIdx: Int, topY: Float): Float {
        val lineLeft = layout.getLineLeft(lineIdx)
        val lineRight = layout.getLineRight(lineIdx)
        val lineTop = layout.getLineTop(lineIdx)
        val lineBottom = layout.getLineBottom(lineIdx)
        val boxHeight = (lineBottom - lineTop).toFloat() + pillPadVPx * 2

        val pillW = (pillPadHPx + (lineRight - lineLeft) + pillPadHPx).coerceAtMost(width.toFloat())
        val drawLeft = ((width - pillW) / 2f).coerceAtLeast(0f)
        val drawRight = (drawLeft + pillW).coerceAtMost(width.toFloat())
        pillRect.set(drawLeft, topY, drawRight, topY + boxHeight)
        canvas.drawRoundRect(pillRect, pillRadiusPx, pillRadiusPx, pillPaint)

        canvas.withSave {
            val clipBottom = topY + boxHeight - pillPadVPx + 2f
            clipRect(drawLeft + pillPadHPx - 1f, topY + pillPadVPx - 2f, drawRight - pillPadHPx + 2f, clipBottom)
            translate(drawLeft + pillPadHPx - lineLeft, topY + pillPadVPx - lineTop)
            layout.draw(canvas)
        }
        return topY + boxHeight
    }
}
