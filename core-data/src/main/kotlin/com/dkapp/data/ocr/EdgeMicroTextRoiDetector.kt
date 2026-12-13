package com.dkapp.data.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class RoiZone { HEADER, FOOTER }

data class MicroTextRoiBox(
    val leftNorm: Float,
    val topNorm: Float,
    val rightNorm: Float,
    val bottomNorm: Float,
    val zone: RoiZone,
    val componentCount: Int,
    val medianBgStd: Float
)

private data class CcBox(
    val x0: Int,
    val y0: Int,
    val x1: Int,
    val y1: Int
) {
    val w: Int get() = x1 - x0 + 1
    val h: Int get() = y1 - y0 + 1
    val cy: Float get() = (y0 + y1) * 0.5f
    val cx: Float get() = (x0 + x1) * 0.5f
}

/**
 * 纯离线 `1008px`（`28px` ViT Patch 对齐）预处理与光照不变归一化色度边缘微字 ROI 分块器：
 * - 零 OpenCV / 第三方视觉依赖，完全基于一维数组积分图与轻量四连通 BFS，真机耗时 < 120 ms；
 * - 针对主图中心亮/暗过曝、渐变阴影及铁锈搪瓷/二维码干扰场景，仅在确认存在明显字号层级与同底色头尾微字块时才切出放大 ROI。
 */
object EdgeMicroTextRoiDetector {

    const val DEFAULT_FULL_MAX_EDGE = 1008
    const val DEFAULT_ROI_MAX_EDGE = 896
    const val DEFAULT_ALIGN_MULTIPLE = 28
    const val MAX_ROIS = 4
    const val ROI_GATE_MAX_FULL_ALNUM = 120

    fun alignToPatchMultiple(value: Int, multiple: Int = DEFAULT_ALIGN_MULTIPLE, maxBound: Int): Int {
        val step = multiple.coerceAtLeast(1)
        val minSize = (step * 2).coerceAtMost(maxBound)
        val rounded = ((value + step / 2) / step) * step
        val cappedMax = (maxBound / step) * step
        return rounded.coerceIn(minSize, cappedMax.coerceAtLeast(minSize))
    }

    fun decodeUprightBitmap(context: Context, uri: Uri, maxLongEdge: Int = 1600): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        val longSide = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
        while (longSide / (sample * 2) >= maxLongEdge) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: error("Unable to decode image: $uri")

        val orientation = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        val upright = if (degrees == 0f) {
            raw
        } else {
            val matrix = Matrix().apply { postRotate(degrees) }
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true).also { rotated ->
                if (rotated != raw) raw.recycle()
            }
        }
        if (upright.config == Bitmap.Config.ARGB_8888) return upright
        return upright.copy(Bitmap.Config.ARGB_8888, false).also { copied ->
            if (copied != upright) upright.recycle()
        }
    }

    fun scaleAndAlignBitmap(
        source: Bitmap,
        maxLongEdge: Int = DEFAULT_FULL_MAX_EDGE,
        alignMultiple: Int = DEFAULT_ALIGN_MULTIPLE
    ): Bitmap {
        val w = source.width.coerceAtLeast(1)
        val h = source.height.coerceAtLeast(1)
        val scale = if (max(w, h) > maxLongEdge) maxLongEdge.toFloat() / max(w, h).toFloat() else 1f
        val targetW = alignToPatchMultiple((w * scale).roundToInt(), alignMultiple, maxLongEdge)
        val targetH = alignToPatchMultiple((h * scale).roundToInt(), alignMultiple, maxLongEdge)
        if (w == targetW && h == targetH && source.config == Bitmap.Config.ARGB_8888) {
            return source
        }
        return Bitmap.createScaledBitmap(source, targetW, targetH, true)
    }

    fun decodeUprightScaledBitmap(
        context: Context,
        uri: Uri,
        maxLongEdge: Int = DEFAULT_FULL_MAX_EDGE,
        alignMultiple: Int = DEFAULT_ALIGN_MULTIPLE
    ): Bitmap {
        val upright = decodeUprightBitmap(context, uri, maxLongEdge = max(maxLongEdge, 1400))
        val scaled = scaleAndAlignBitmap(upright, maxLongEdge = maxLongEdge, alignMultiple = alignMultiple)
        if (scaled !== upright) upright.recycle()
        return scaled
    }

    fun bitmapToRgb888Bytes(bitmap: Bitmap): ByteArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val rgb = ByteArray(w * h * 3)
        var j = 0
        for (i in pixels.indices) {
            val px = pixels[i]
            rgb[j] = ((px ushr 16) and 0xFF).toByte()
            rgb[j + 1] = ((px ushr 8) and 0xFF).toByte()
            rgb[j + 2] = (px and 0xFF).toByte()
            j += 3
        }
        return rgb
    }

    fun detectMicroTextRois(uprightBitmap: Bitmap): List<MicroTextRoiBox> {
        val w = uprightBitmap.width
        val h = uprightBitmap.height
        val analysisBmp = if (max(w, h) > 1280) {
            val scale = 1280f / max(w, h).toFloat()
            Bitmap.createScaledBitmap(
                uprightBitmap,
                (w * scale).roundToInt().coerceAtLeast(64),
                (h * scale).roundToInt().coerceAtLeast(64),
                true
            )
        } else {
            uprightBitmap
        }
        val rgb = bitmapToRgb888Bytes(analysisBmp)
        val aw = analysisBmp.width
        val ah = analysisBmp.height
        if (analysisBmp !== uprightBitmap) analysisBmp.recycle()
        return detectMicroTextRoisFromRgb(rgb, aw, ah)
    }

    /**
     * 纯 Kotlin/JVM 算法核心（不依赖 android.graphics，可在 JVM 单测直接实测）：
     * 从 RGB888 字节数组检出同底色头/尾边缘微字 ROI 归一化边框。
     */
    fun detectMicroTextRoisFromRgb(
        rgb: ByteArray,
        width: Int,
        height: Int
    ): List<MicroTextRoiBox> {
        if (width < 120 || height < 120 || rgb.size < width * height * 3) {
            return emptyList()
        }
        val total = width * height
        val stride = width + 1
        val intSize = (width + 1) * (height + 1)

        val grayArr = IntArray(total)
        val sumG = LongArray(intSize)
        val sumG2 = LongArray(intSize)
        val sumR = LongArray(intSize)
        val sumGr = LongArray(intSize)
        val sumB = LongArray(intSize)

        var idxRgb = 0
        for (y in 0 until height) {
            var rowG = 0L
            var rowG2 = 0L
            var rowR = 0L
            var rowGr = 0L
            var rowB = 0L
            val rowOff = y * width
            val curIntRow = (y + 1) * stride
            val prevIntRow = y * stride
            for (x in 0 until width) {
                val r = rgb[idxRgb].toInt() and 0xFF
                val g = rgb[idxRgb + 1].toInt() and 0xFF
                val b = rgb[idxRgb + 2].toInt() and 0xFF
                idxRgb += 3

                val gray = (299 * r + 587 * g + 114 * b + 500) / 1000
                grayArr[rowOff + x] = gray
                rowG += gray
                rowG2 += gray.toLong() * gray.toLong()
                rowR += r
                rowGr += g
                rowB += b

                val pos = curIntRow + x + 1
                val up = prevIntRow + x + 1
                sumG[pos] = sumG[up] + rowG
                sumG2[pos] = sumG2[up] + rowG2
                sumR[pos] = sumR[up] + rowR
                sumGr[pos] = sumGr[up] + rowGr
                sumB[pos] = sumB[up] + rowB
            }
        }

        val bgMeanArr = FloatArray(total)
        val bgStdArr = FloatArray(total)
        val inkStrong = BooleanArray(total)
        val inkFaint = BooleanArray(total)

        val marginX = (width * 0.04f).toInt()
        val marginY = (height * 0.04f).toInt()

        for (y in 0 until height) {
            val gy0 = max(0, y - 10)
            val gy1 = min(height - 1, y + 10)
            val rowOff = y * width
            for (x in 0 until width) {
                val gx0 = max(0, x - 10)
                val gx1 = min(width - 1, x + 10)
                val area = (gx1 - gx0 + 1) * (gy1 - gy0 + 1)
                val p11 = (gy1 + 1) * stride + (gx1 + 1)
                val p01 = (gy1 + 1) * stride + gx0
                val p10 = gy0 * stride + (gx1 + 1)
                val p00 = gy0 * stride + gx0

                val sg = (sumG[p11] - sumG[p01] - sumG[p10] + sumG[p00]).toFloat()
                val sg2 = (sumG2[p11] - sumG2[p01] - sumG2[p10] + sumG2[p00]).toDouble()
                val mean = sg / area
                val variance = max(0.0, sg2 / area - mean.toDouble() * mean.toDouble())
                val std = sqrt(variance).toFloat()

                val pIdx = rowOff + x
                bgMeanArr[pIdx] = mean
                bgStdArr[pIdx] = std

                val inInner = x >= marginX && x < width - marginX && y >= marginY && y < height - marginY
                if (inInner && mean > 85f) {
                    val diff = mean - grayArr[pIdx]
                    if (diff > max(15f, 0.50f * std)) {
                        inkStrong[pIdx] = true
                    }
                    if (diff > max(6.0f, 0.34f * std)) {
                        inkFaint[pIdx] = true
                    }
                }
            }
        }

        // Step 1: anchor strong main text lines
        val queue = IntArray(total)
        val strongBoxes = extractConnectedBoxes(inkStrong, width, height, queue)
        val normCandidates = strongBoxes.filter { b ->
            val gw = b.w
            val gh = b.h
            val ar = gw.toFloat() / gh.coerceAtLeast(1).toFloat()
            gh in 16..85 && gw in 3..140 && ar in 0.12f..6.0f
        }

        val alignedNorm = ArrayList<CcBox>()
        for (i in normCandidates.indices) {
            val c = normCandidates[i]
            var lineMinX = c.x0
            var lineMaxX = c.x1
            var partners = 0
            for (j in normCandidates.indices) {
                val o = normCandidates[j]
                val maxH = max(c.h, o.h)
                if (abs(o.cy - c.cy) <= 0.65f * maxH &&
                    abs(o.h - c.h).toFloat() / maxH.toFloat() <= 0.55f
                ) {
                    partners++
                    if (o.x0 < lineMinX) lineMinX = o.x0
                    if (o.x1 > lineMaxX) lineMaxX = o.x1
                }
            }
            if (partners >= 7 && (lineMaxX - lineMinX + 1) >= width * 0.18f) {
                alignedNorm.add(c)
            }
        }

        if (alignedNorm.size < 15) return emptyList()
        val sortedHeights = alignedNorm.map { it.h }.sorted()
        val p92Idx = ((sortedHeights.size - 1) * 0.92f).roundToInt().coerceIn(0, sortedHeights.lastIndex)
        val p92H = sortedHeights[p92Idx].toFloat()
        if (p92H < 36f) return emptyList()

        val bx0 = alignedNorm.minOf { it.x0 }
        val by0 = alignedNorm.minOf { it.y0 }
        val bx1 = alignedNorm.maxOf { it.x1 }
        val by1 = alignedNorm.maxOf { it.y1 }

        // Median non-ink background RGB inside main block
        val step = if ((bx1 - bx0 + 1) * (by1 - by0 + 1) > 120_000) 2 else 1
        val refRs = ArrayList<Int>(1024)
        val refGs = ArrayList<Int>(1024)
        val refBs = ArrayList<Int>(1024)
        var sy = by0
        while (sy <= by1) {
            val rBase = sy * width
            var sx = bx0
            while (sx <= bx1) {
                val pIdx = rBase + sx
                if (!inkStrong[pIdx]) {
                    val ro = pIdx * 3
                    refRs.add(rgb[ro].toInt() and 0xFF)
                    refGs.add(rgb[ro + 1].toInt() and 0xFF)
                    refBs.add(rgb[ro + 2].toInt() and 0xFF)
                }
                sx += step
            }
            sy += step
        }
        if (refRs.isEmpty()) return emptyList()
        val medR = medianInt(refRs).toFloat()
        val medG = medianInt(refGs).toFloat()
        val medB = medianInt(refBs).toFloat()
        val refSum = (medR + medG + medB).coerceAtLeast(1f)
        val refCr = medR / refSum
        val refCg = medG / refSum
        val refCb = medB / refSum
        val refLum = (0.299f * medR + 0.587f * medG + 0.114f * medB).coerceAtLeast(1f)

        // Step 2: same-surface micro-text mask using 35x35 illumination-invariant chromaticity
        val microMask = BooleanArray(total)
        val hMinX = (bx0 - 45).coerceAtLeast(0)
        val hMaxX = (bx1 + 45).coerceAtMost(width - 1)
        val headerMaxY = by0 - 8
        val footerMinY = by1 + 28

        for (y in 0 until height) {
            if (y > headerMaxY && y < footerMinY) continue
            val cy0 = max(0, y - 17)
            val cy1 = min(height - 1, y + 17)
            val rowOff = y * width
            for (x in hMinX..hMaxX) {
                val pIdx = rowOff + x
                if (!inkFaint[pIdx]) continue
                val cx0 = max(0, x - 17)
                val cx1 = min(width - 1, x + 17)
                val area = ((cx1 - cx0 + 1) * (cy1 - cy0 + 1)).toFloat()
                val p11 = (cy1 + 1) * stride + (cx1 + 1)
                val p01 = (cy1 + 1) * stride + cx0
                val p10 = cy0 * stride + (cx1 + 1)
                val p00 = cy0 * stride + cx0

                val br = (sumR[p11] - sumR[p01] - sumR[p10] + sumR[p00]) / area
                val bg = (sumGr[p11] - sumGr[p01] - sumGr[p10] + sumGr[p00]) / area
                val bb = (sumB[p11] - sumB[p01] - sumB[p10] + sumB[p00]) / area
                val bSum = (br + bg + bb).coerceAtLeast(1f)
                val dr = br / bSum - refCr
                val dg = bg / bSum - refCg
                val db = bb / bSum - refCb
                val chromDist = sqrt(dr * dr + dg * dg + db * db)
                val lumRatio = (0.299f * br + 0.587f * bg + 0.114f * bb) / refLum
                if (chromDist < 0.095f && lumRatio in 0.40f..1.65f) {
                    microMask[pIdx] = true
                }
            }
        }

        val maxMicroH = max(5, min((p92H / 2.5f).toInt(), 14))
        val rawMicro = extractConnectedBoxes(microMask, width, height, queue).filter { b ->
            b.h in 4..maxMicroH &&
                b.w in 2..95 &&
                (b.y1 <= by0 - 8 || b.y0 >= by1 + 28) &&
                b.cx >= bx0 - 45 && b.cx <= bx1 + 45
        }

        // Require horizontal line companion so isolated specks are discarded
        val pairedMicro = rawMicro.filterIndexed { idx, c ->
            var hasPartner = false
            for (j in rawMicro.indices) {
                if (idx == j) continue
                val o = rawMicro[j]
                val hGap = max(0, max(c.x0 - o.x1, o.x0 - c.x1))
                if (abs(c.cy - o.cy) <= 10f && hGap <= 36) {
                    hasPartner = true
                    break
                }
            }
            hasPartner
        }
        if (pairedMicro.isEmpty()) return emptyList()

        // Cluster paired micro-glyphs with dilation dx=12, dy=10 (merge gap <= 24x, <= 20y) within same zone
        val visitedCluster = BooleanArray(pairedMicro.size)
        val rois = ArrayList<MicroTextRoiBox>()

        for (i in pairedMicro.indices) {
            if (visitedCluster[i]) continue
            val seed = pairedMicro[i]
            val zone = if (seed.y1 <= by0 - 8) RoiZone.HEADER else RoiZone.FOOTER
            val members = ArrayList<CcBox>()
            val cQueue = ArrayDeque<Int>()
            visitedCluster[i] = true
            cQueue.add(i)
            while (cQueue.isNotEmpty()) {
                val curIdx = cQueue.removeFirst()
                val cur = pairedMicro[curIdx]
                members.add(cur)
                for (j in pairedMicro.indices) {
                    if (visitedCluster[j]) continue
                    val o = pairedMicro[j]
                    val oZone = if (o.y1 <= by0 - 8) RoiZone.HEADER else RoiZone.FOOTER
                    if (oZone != zone) continue
                    if (o.x0 <= cur.x1 + 24 && cur.x0 <= o.x1 + 24 &&
                        o.y0 <= cur.y1 + 20 && cur.y0 <= o.y1 + 20
                    ) {
                        visitedCluster[j] = true
                        cQueue.add(j)
                    }
                }
            }

            val compCount = members.size
            val totalWidthSum = members.sumOf { it.w }
            if (compCount < 14 && totalWidthSum < 180) continue

            val cx0 = members.minOf { it.x0 }
            val cy0 = members.minOf { it.y0 }
            val cx1 = members.maxOf { it.x1 }
            val cy1 = members.maxOf { it.y1 }
            val cw = cx1 - cx0 + 1
            val ch = cy1 - cy0 + 1
            val aspect = cw.toFloat() / ch.coerceAtLeast(1).toFloat()
            if (cw < 65 || aspect < 1.25f) continue

            val tileStds = ArrayList<Float>(16)
            var tx = cx0
            while (tx <= cx1) {
                val txEnd = min(cx1, tx + 31)
                var sum = 0.0
                var sumSq = 0.0
                var cnt = 0
                for (yy in cy0..cy1) {
                    val rOff = yy * width
                    for (xx in tx..txEnd) {
                        val pIdx = rOff + xx
                        if (!inkFaint[pIdx]) {
                            val gv = grayArr[pIdx].toDouble()
                            sum += gv
                            sumSq += gv * gv
                            cnt++
                        }
                    }
                }
                if (cnt >= 16) {
                    val m = sum / cnt
                    val v = max(0.0, sumSq / cnt - m * m)
                    tileStds.add(sqrt(v).toFloat())
                }
                tx += 32
            }
            if (tileStds.isEmpty()) continue
            val medStd = medianFloat(tileStds)
            if (medStd >= 28f) continue

            val padX = 16
            val padY = 12
            val lPx = (cx0 - padX).coerceIn(0, width - 1)
            val tPx = (cy0 - padY).coerceIn(0, height - 1)
            val rPx = (cx1 + padX).coerceIn(lPx + 1, width)
            val bPx = (cy1 + padY).coerceIn(tPx + 1, height)

            rois.add(
                MicroTextRoiBox(
                    leftNorm = lPx.toFloat() / width.toFloat(),
                    topNorm = tPx.toFloat() / height.toFloat(),
                    rightNorm = rPx.toFloat() / width.toFloat(),
                    bottomNorm = bPx.toFloat() / height.toFloat(),
                    zone = zone,
                    componentCount = compCount,
                    medianBgStd = medStd
                )
            )
        }

        return rois
            .sortedWith(compareBy<MicroTextRoiBox> { it.zone.ordinal }.thenBy { it.topNorm })
            .take(MAX_ROIS)
    }

    /**
     * 从高清原图按归一化边框裁切并执行 3x 放大（长边封顶 896px，28px 对齐）+ 0.4% 直方图对比度拉伸。
     */
    fun cropUpscaleAndStretchRoi(
        sourceUpright: Bitmap,
        roi: MicroTextRoiBox,
        maxLongEdge: Int = DEFAULT_ROI_MAX_EDGE,
        alignMultiple: Int = DEFAULT_ALIGN_MULTIPLE
    ): Bitmap {
        val sw = sourceUpright.width.coerceAtLeast(1)
        val sh = sourceUpright.height.coerceAtLeast(1)
        val l = (roi.leftNorm * sw).toInt().coerceIn(0, sw - 2)
        val t = (roi.topNorm * sh).toInt().coerceIn(0, sh - 2)
        val r = (roi.rightNorm * sw).roundToInt().coerceIn(l + 2, sw)
        val b = (roi.bottomNorm * sh).roundToInt().coerceIn(t + 2, sh)

        val crop = Bitmap.createBitmap(sourceUpright, l, t, r - l, b - t)
        val desiredLong = max(crop.width, crop.height) * 3
        val cappedLong = min(maxLongEdge, max(desiredLong, 168))
        val scaled = scaleAndAlignBitmap(crop, maxLongEdge = cappedLong, alignMultiple = alignMultiple)
        if (scaled !== crop) crop.recycle()

        applyPercentileContrastStretch(scaled, clipFraction = 0.004f)
        return scaled
    }

    /**
     * 用于模糊去重与 ROI 门控的 ASCII 折叠规范化：
     * lowercase -> æ/ø/å 折叠 -> 仅保留显式 ASCII [a-z0-9] 并折叠连续空白。
     */
    fun foldForDedup(s: String): String {
        if (s.isEmpty()) return ""
        val sb = StringBuilder(s.length + 8)
        var pendingSpace = false
        for (ch in s.lowercase()) {
            when (ch) {
                'æ' -> {
                    if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                    pendingSpace = false
                    sb.append("ae")
                }
                'ø' -> {
                    if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                    pendingSpace = false
                    sb.append('o')
                }
                'å' -> {
                    if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                    pendingSpace = false
                    sb.append("aa")
                }
                in 'a'..'z', in '0'..'9' -> {
                    if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                    pendingSpace = false
                    sb.append(ch)
                }
                else -> pendingSpace = true
            }
        }
        return sb.toString()
    }

    /**
     * Sellers 半全局近似子串覆盖率：`1.0 - min_j D[m][j] / m`，用于跨换行与单字符差异去重。
     */
    fun semiGlobalCoverage(pattern: String, text: String): Double {
        val m = pattern.length
        if (m == 0) return 0.0
        val n = text.length
        if (n == 0) return 0.0

        var prev = IntArray(n + 1)
        var cur = IntArray(n + 1)
        for (i in 1..m) {
            cur[0] = i
            val pi = pattern[i - 1]
            for (j in 1..n) {
                val cost = if (pi == text[j - 1]) 0 else 1
                cur[j] = minOf(
                    prev[j] + 1,
                    cur[j - 1] + 1,
                    prev[j - 1] + cost
                )
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        var best = prev[0]
        for (j in 1..n) {
            if (prev[j] < best) best = prev[j]
        }
        return (1.0 - best.toDouble() / m.toDouble()).coerceAtLeast(0.0)
    }

    fun isCovered(foldedLine: String, foldedCorpus: String): Boolean {
        val m = foldedLine.length
        if (m == 0 || foldedCorpus.isEmpty()) return false
        if (m < 6) return foldedCorpus.contains(foldedLine)
        val cov = semiGlobalCoverage(foldedLine, foldedCorpus)
        return if (m >= 12) cov >= 0.80 else cov >= 0.90
    }

    fun hasNovelContent(foldedLine: String, foldedFullTokens: Set<String>): Boolean {
        if (foldedLine.isEmpty()) return false
        val candidateTokens = LinkedHashSet<String>()
        for (tok in foldedLine.split(' ')) {
            if (tok.length >= 3) {
                candidateTokens.add(tok)
            }
        }
        if (candidateTokens.isEmpty()) return false

        var novelCount = 0
        for (tok in candidateTokens) {
            val hasDigit = tok.any { it in '0'..'9' }
            val known = if (hasDigit || tok.length <= 4) {
                tok in foldedFullTokens
            } else {
                tok in foldedFullTokens || foldedFullTokens.any { levenshteinAtMost1(tok, it) }
            }
            if (!known) novelCount++
        }
        return novelCount >= 2 && novelCount * 2 >= candidateTokens.size
    }

    fun shouldRunRoiPass(fullText: String?): Boolean =
        fullText != null && foldForDedup(fullText).count { it != ' ' } < ROI_GATE_MAX_FULL_ALNUM

    private fun levenshteinAtMost1(a: String, b: String): Boolean {
        if (a == b) return true
        val la = a.length
        val lb = b.length
        if (abs(la - lb) > 1) return false
        if (la == lb) {
            var diffs = 0
            for (i in 0 until la) {
                if (a[i] != b[i]) {
                    diffs++
                    if (diffs > 1) return false
                }
            }
            return true
        }
        val shorter = if (la < lb) a else b
        val longer = if (la < lb) b else a
        var i = 0
        var j = 0
        var skipped = false
        while (i < shorter.length && j < longer.length) {
            if (shorter[i] == longer[j]) {
                i++
                j++
            } else {
                if (skipped) return false
                skipped = true
                j++
            }
        }
        return true
    }

    /**
     * 按阅读顺序（HEADER -> 主图 -> FOOTER）拼接结果，并基于折叠半全局覆盖率与新词元门控去重。
     */
    fun mergeFullAndRoiTexts(
        fullText: String,
        roiOutputs: List<Pair<RoiZone, String>>
    ): String {
        val fullLines = fullText.replace("\r\n", "\n")
            .split('\n')
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }
        val normalizedFull = fullLines.map { normalizeForDedup(it) }
        val foldedFullLines = fullLines.map { foldForDedup(it) }.filter { it.isNotEmpty() }
        val fullCorpus = foldedFullLines.joinToString(" ")
        val fullTokens = if (fullCorpus.isEmpty()) {
            emptySet()
        } else {
            fullCorpus.split(' ').filter { it.isNotEmpty() }.toSet()
        }

        val headerLines = ArrayList<String>()
        val footerLines = ArrayList<String>()
        val addedFoldedLines = ArrayList<String>()

        for ((zone, text) in roiOutputs) {
            val rawLines = text.replace("\r\n", "\n")
                .split('\n')
                .map { it.trim() }
                .filter { it.isNotBlank() }
            for (ln in rawLines) {
                val folded = foldForDedup(ln)
                if (folded.isEmpty()) {
                    val norm = normalizeForDedup(ln)
                    if (norm.isEmpty()) continue
                    val alreadyExists = normalizedFull.any { existing ->
                        existing == norm ||
                            (norm.length >= 4 && existing.contains(norm)) ||
                            (existing.length >= 6 && norm.contains(existing))
                    }
                    if (alreadyExists) continue
                    if (zone == RoiZone.HEADER) {
                        if (headerLines.none { normalizeForDedup(it) == norm }) headerLines.add(ln)
                    } else {
                        if (footerLines.none { normalizeForDedup(it) == norm }) footerLines.add(ln)
                    }
                    continue
                }

                if (isCovered(folded, fullCorpus)) continue
                val addedCorpus = addedFoldedLines.joinToString(" ")
                if (addedCorpus.isNotEmpty() && isCovered(folded, addedCorpus)) continue
                if (!hasNovelContent(folded, fullTokens)) continue

                addedFoldedLines.add(folded)
                if (zone == RoiZone.HEADER) {
                    headerLines.add(ln)
                } else {
                    footerLines.add(ln)
                }
            }
        }

        return buildList {
            addAll(headerLines)
            addAll(fullLines)
            addAll(footerLines)
        }.joinToString("\n")
    }

    private fun applyPercentileContrastStretch(bitmap: Bitmap, clipFraction: Float) {
        if (!bitmap.isMutable) return
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val hist = IntArray(256)
        for (px in pixels) {
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            val lum = (299 * r + 587 * g + 114 * b + 500) / 1000
            hist[lum.coerceIn(0, 255)]++
        }
        val clipCount = (pixels.size * clipFraction).toInt().coerceAtLeast(1)
        var acc = 0
        var lo = 0
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= clipCount) {
                lo = v
                break
            }
        }
        acc = 0
        var hi = 255
        for (v in 255 downTo 0) {
            acc += hist[v]
            if (acc >= clipCount) {
                hi = v
                break
            }
        }
        if (hi - lo < 16) return
        val scale = 255f / (hi - lo).toFloat()
        for (i in pixels.indices) {
            val px = pixels[i]
            val a = px ushr 24
            val r = (((((px ushr 16) and 0xFF) - lo) * scale).roundToInt()).coerceIn(0, 255)
            val g = (((((px ushr 8) and 0xFF) - lo) * scale).roundToInt()).coerceIn(0, 255)
            val b = ((((px and 0xFF) - lo) * scale).roundToInt()).coerceIn(0, 255)
            pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    private fun extractConnectedBoxes(
        mask: BooleanArray,
        width: Int,
        height: Int,
        queue: IntArray
    ): List<CcBox> {
        val visited = BooleanArray(mask.size)
        val out = ArrayList<CcBox>()
        for (start in mask.indices) {
            if (!mask[start] || visited[start]) continue
            var head = 0
            var tail = 0
            visited[start] = true
            queue[tail++] = start

            var minX = start % width
            var maxX = minX
            var minY = start / width
            var maxY = minY

            while (head < tail) {
                val p = queue[head++]
                val py = p / width
                val px = p % width
                if (px < minX) minX = px
                if (px > maxX) maxX = px
                if (py < minY) minY = py
                if (py > maxY) maxY = py

                if (px > 0) {
                    val left = p - 1
                    if (mask[left] && !visited[left]) {
                        visited[left] = true
                        queue[tail++] = left
                    }
                }
                if (px + 1 < width) {
                    val right = p + 1
                    if (mask[right] && !visited[right]) {
                        visited[right] = true
                        queue[tail++] = right
                    }
                }
                if (py > 0) {
                    val up = p - width
                    if (mask[up] && !visited[up]) {
                        visited[up] = true
                        queue[tail++] = up
                    }
                }
                if (py + 1 < height) {
                    val down = p + width
                    if (mask[down] && !visited[down]) {
                        visited[down] = true
                        queue[tail++] = down
                    }
                }
            }
            out.add(CcBox(minX, minY, maxX, maxY))
        }
        return out
    }

    private fun normalizeForDedup(line: String): String =
        line.lowercase().replace(Regex("""\s+"""), " ").trim()

    private fun medianInt(values: MutableList<Int>): Int {
        values.sort()
        return values[values.size / 2]
    }

    private fun medianFloat(values: MutableList<Float>): Float {
        values.sort()
        return values[values.size / 2]
    }
}
