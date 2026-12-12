package com.dkapp.overlay

import kotlin.math.roundToInt

/**
 * 纯 Kotlin 悬浮窗安全区边界与几何计算器（零 Android UI 依赖）：
 * - 平板支持 STANDARD (520dp) 与 CINEMA (760dp) 双档，并严格夹紧在 `safeBounds.width - 24dp` 内；
 * - 手机保持 `(screenWidthPx * 0.92f).coerceAtMost(440dp)` 零回归；
 * - 统一使用物理左上原点 (Gravity.TOP or Gravity.LEFT) 坐标，确保展开卡与 4 行穿透条无缝同步。
 */
data class SafeOverlayBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(1)
    val height: Int get() = (bottom - top).coerceAtLeast(1)
}

object OverlayGeometryCalculator {

    const val PRESET_STANDARD = "STANDARD"
    const val PRESET_CINEMA = "CINEMA"

    fun resolveCardWidthPx(
        isTablet: Boolean,
        preset: String,
        safeBounds: SafeOverlayBounds,
        screenWidthPx: Int,
        density: Float
    ): Int {
        val marginPx = (24f * density).roundToInt()
        val maxAllowed = (safeBounds.width - marginPx).coerceAtLeast((240f * density).roundToInt())
        return if (isTablet) {
            val targetDp = if (preset.equals(PRESET_CINEMA, ignoreCase = true)) 760f else 520f
            val targetPx = (targetDp * density).roundToInt()
            targetPx.coerceAtMost(maxAllowed).coerceAtLeast((280f * density).roundToInt())
        } else {
            val phoneMax = (440f * density).roundToInt()
            (screenWidthPx * 0.92f).roundToInt().coerceAtMost(phoneMax).coerceAtMost(maxAllowed)
        }
    }

    fun computeBottomCenterPosition(
        cardWidthPx: Int,
        estimatedCardHeightPx: Int,
        safeBounds: SafeOverlayBounds,
        bottomMarginPx: Int
    ): Pair<Int, Int> {
        val x = safeBounds.left + ((safeBounds.width - cardWidthPx).coerceAtLeast(0) / 2)
        val rawY = safeBounds.bottom - estimatedCardHeightPx - bottomMarginPx
        return clampPosition(x, rawY, cardWidthPx, estimatedCardHeightPx, safeBounds)
    }

    fun resolveAndClampPosition(
        savedX: Int,
        savedY: Int,
        legacyY: Int,
        cardWidthPx: Int,
        estimatedCardHeightPx: Int,
        safeBounds: SafeOverlayBounds,
        bottomMarginPx: Int
    ): Pair<Int, Int> {
        val bottomCenter = computeBottomCenterPosition(cardWidthPx, estimatedCardHeightPx, safeBounds, bottomMarginPx)
        val rawX = if (savedX >= 0) savedX else bottomCenter.first
        val rawY = when {
            savedY >= 0 -> savedY
            legacyY > 0 -> legacyY
            else -> bottomCenter.second
        }
        return clampPosition(rawX, rawY, cardWidthPx, estimatedCardHeightPx, safeBounds)
    }

    fun clampPosition(
        rawX: Int,
        rawY: Int,
        cardWidthPx: Int,
        estimatedCardHeightPx: Int,
        safeBounds: SafeOverlayBounds
    ): Pair<Int, Int> {
        val maxX = (safeBounds.right - cardWidthPx).coerceAtLeast(safeBounds.left)
        val maxY = (safeBounds.bottom - estimatedCardHeightPx).coerceAtLeast(safeBounds.top)
        return rawX.coerceIn(safeBounds.left, maxX) to rawY.coerceIn(safeBounds.top, maxY)
    }
}
