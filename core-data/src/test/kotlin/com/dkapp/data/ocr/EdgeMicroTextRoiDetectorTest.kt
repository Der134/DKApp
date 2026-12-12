package com.dkapp.data.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class EdgeMicroTextRoiDetectorTest {

    private class RgbCanvas(val w: Int, val h: Int, bgAt: (Int, Int) -> Triple<Int, Int, Int>) {
        val rgb = ByteArray(w * h * 3)

        init {
            var p = 0
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val (r, g, b) = bgAt(x, y)
                    rgb[p++] = r.coerceIn(0, 255).toByte()
                    rgb[p++] = g.coerceIn(0, 255).toByte()
                    rgb[p++] = b.coerceIn(0, 255).toByte()
                }
            }
        }

        fun fillRect(x0: Int, y0: Int, rw: Int, rh: Int, r: Int, g: Int, b: Int) {
            val x1 = (x0 + rw).coerceAtMost(w)
            val y1 = (y0 + rh).coerceAtMost(h)
            for (y in y0.coerceAtLeast(0) until y1) {
                var p = (y * w + x0.coerceAtLeast(0)) * 3
                for (x in x0.coerceAtLeast(0) until x1) {
                    rgb[p++] = r.coerceIn(0, 255).toByte()
                    rgb[p++] = g.coerceIn(0, 255).toByte()
                    rgb[p++] = b.coerceIn(0, 255).toByte()
                }
            }
        }
    }

    @Test
    fun `uniform menu text produces zero extra micro ROI inference`() {
        val canvas = RgbCanvas(600, 600) { _, _ -> Triple(246, 244, 240) }
        // Draw 4 uniform rows of 22px tall glyphs (well below p92H=36px threshold)
        for (row in 0..3) {
            val y = 100 + row * 70
            for (col in 0..17) {
                canvas.fillRect(60 + col * 24, y, 12, 22, 25, 28, 32)
            }
        }
        val rois = EdgeMicroTextRoiDetector.detectMicroTextRoisFromRgb(canvas.rgb, canvas.w, canvas.h)
        assertTrue("Uniform 22px text should yield 0 ROIs, got $rois", rois.isEmpty())
    }

    @Test
    fun `vignetted overexposed sign detects header and footer micro ROIs and rejects QR square`() {
        val w = 700
        val h = 900
        // Bright flash yellow center -> dark yellow vignette at top & bottom (same normalized chromaticity!)
        val canvas = RgbCanvas(w, h) { x, y ->
            val dx = (x - w * 0.5f) / (w * 0.5f)
            val dy = (y - h * 0.45f) / (h * 0.55f)
            val dist = sqrt(dx * dx + dy * dy).coerceIn(0f, 1.3f)
            val factor = (1.0f - 0.36f * dist).coerceIn(0.54f, 1.0f)
            Triple((250f * factor).toInt(), (236f * factor).toInt(), (158f * factor).toInt())
        }

        // Top HEADER micro-text row (7px tall glyphs across width)
        for (i in 0..24) {
            canvas.fillRect(140 + i * 16, 86, 6, 7, 40, 38, 28)
        }

        // Central main headline & body block (46px tall glyphs -> alignedNorm >= 15 and p92H >= 36)
        for (row in 0..1) {
            val y = 270 + row * 120
            for (i in 0..15) {
                canvas.fillRect(100 + i * 32, y, 16, 46, 20, 20, 18)
            }
        }

        // Bottom FOOTER micro-text inside dark vignette (8px tall glyphs, 22 components -> >= 14)
        for (i in 0..23) {
            canvas.fillRect(120 + i * 16, 670, 7, 8, 22, 22, 18)
        }

        // Bottom-right 1:1 square checkerboard simulating a QR code (must NOT be classified as a micro-text ROI)
        for (ry in 0 until 8) {
            for (rx in 0 until 8) {
                if ((rx + ry) % 2 == 0) {
                    canvas.fillRect(540 + rx * 9, 730 + ry * 9, 9, 9, 12, 12, 12)
                }
            }
        }

        val rois = EdgeMicroTextRoiDetector.detectMicroTextRoisFromRgb(canvas.rgb, canvas.w, canvas.h)
        assertTrue("Expected HEADER ROI", rois.any { it.zone == RoiZone.HEADER })
        assertTrue("Expected FOOTER ROI across vignette", rois.any { it.zone == RoiZone.FOOTER })

        // Verify none of the detected ROIs matches the 1:1 QR box at bottom-right (x > 0.74, y > 0.78)
        for (roi in rois) {
            val isQrCenter = roi.leftNorm > 0.72f && roi.topNorm > 0.76f
            assertFalse("QR code square must be excluded: $roi", isQrCenter)
        }
    }

    @Test
    fun `mergeFullAndRoiTexts preserves order and deduplicates header overlap`() {
        val full = "NATUR OG MILJØ\nPas på hjortene i brunsttiden.\nHold mindst 50 meters afstand."
        val roiOutputs = listOf(
            RoiZone.HEADER to "NATUR OG MILJØ\nAarhus Kommune · Teknik og Miljø",
            RoiZone.FOOTER to "Hold mindst 50 meters afstand.\nTlf. 8940 2000 · naturogmiljo@aarhus.dk"
        )
        val merged = EdgeMicroTextRoiDetector.mergeFullAndRoiTexts(full, roiOutputs)
        assertEquals(
            "Aarhus Kommune · Teknik og Miljø\n" +
                "NATUR OG MILJØ\n" +
                "Pas på hjortene i brunsttiden.\n" +
                "Hold mindst 50 meters afstand.\n" +
                "Tlf. 8940 2000 · naturogmiljo@aarhus.dk",
            merged
        )
    }
}
