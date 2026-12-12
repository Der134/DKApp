package com.dkapp.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayGeometryCalculatorTest {

    @Test
    fun `tablet width respects 520dp and 760dp presets and clamps to narrow split bounds`() {
        val density = 2.5f // Pad 7S Pro 400dpi
        val landscapeSafe = SafeOverlayBounds(left = 0, top = 80, right = 3200, bottom = 2000)
        assertEquals(
            (520 * density).toInt(),
            OverlayGeometryCalculator.resolveCardWidthPx(true, OverlayGeometryCalculator.PRESET_STANDARD, landscapeSafe, 3200, density)
        )
        assertEquals(
            (760 * density).toInt(),
            OverlayGeometryCalculator.resolveCardWidthPx(true, OverlayGeometryCalculator.PRESET_CINEMA, landscapeSafe, 3200, density)
        )

        // 1/2 分屏窄安全区时，760dp 必须被安全夹紧到 availableWidth - 24dp
        val splitSafe = SafeOverlayBounds(left = 0, top = 80, right = 1500, bottom = 2000)
        val clamped = OverlayGeometryCalculator.resolveCardWidthPx(
            true,
            OverlayGeometryCalculator.PRESET_CINEMA,
            splitSafe,
            1500,
            density
        )
        assertEquals(1500 - (24 * density).toInt(), clamped)
    }

    @Test
    fun `phone keeps 440dp cap regardless of cinema preset`() {
        val density = 3.0f
        val phoneSafe = SafeOverlayBounds(left = 0, top = 120, right = 1440, bottom = 3000)
        val w = OverlayGeometryCalculator.resolveCardWidthPx(false, OverlayGeometryCalculator.PRESET_CINEMA, phoneSafe, 1440, density)
        assertEquals((440 * density).toInt(), w)
    }

    @Test
    fun `resolveAndClampPosition defaults to horizontal center and clamps rotated out-of-bounds coords`() {
        val safePortrait = SafeOverlayBounds(left = 20, top = 90, right = 2116, bottom = 3060)
        val (cx, cy) = OverlayGeometryCalculator.resolveAndClampPosition(
            savedX = -1,
            savedY = -1,
            legacyY = -1,
            cardWidthPx = 1300,
            estimatedCardHeightPx = 560,
            safeBounds = safePortrait,
            bottomMarginPx = 60
        )
        assertEquals(20 + (2096 - 1300) / 2, cx)
        assertEquals(3060 - 560 - 60, cy)

        // 横屏保存的较大 X 坐标切回竖屏后，必须被安全夹紧防止卡片掉出右边界
        val (clampedX, clampedY) = OverlayGeometryCalculator.clampPosition(
            rawX = 2400,
            rawY = 2900,
            cardWidthPx = 1300,
            estimatedCardHeightPx = 560,
            safeBounds = safePortrait
        )
        assertEquals(2116 - 1300, clampedX)
        assertEquals(3060 - 560, clampedY)
        assertTrue(clampedX >= safePortrait.left && clampedY >= safePortrait.top)
    }
}
