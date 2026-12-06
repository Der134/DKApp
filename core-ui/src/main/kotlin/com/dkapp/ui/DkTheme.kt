package com.dkapp.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * 三套零位图纯代码主题方案：
 * - TITANIUM（北极冷钛 · 默认）
 * - OBSIDIAN_GOLD（曜石暖金）
 * - DAYLIGHT（户外日光浅色）
 */
enum class DkThemeVariant(val key: String, val label: String) {
    TITANIUM("TITANIUM", "北极冷钛"),
    OBSIDIAN_GOLD("OBSIDIAN_GOLD", "曜石暖金"),
    DAYLIGHT("DAYLIGHT", "户外日光");

    val isDark: Boolean get() = this != DAYLIGHT

    companion object {
        fun fromKey(raw: String?): DkThemeVariant = when {
            raw.equals(OBSIDIAN_GOLD.key, ignoreCase = true) -> OBSIDIAN_GOLD
            raw.equals(DAYLIGHT.key, ignoreCase = true) -> DAYLIGHT
            else -> TITANIUM
        }
    }
}

@Immutable
data class SilkPalette(
    val baseArgb: Int,
    val argb: IntArray,
    val stops: FloatArray,
    val haloColors: List<Color>,
    val glyphOnOrb: Color,
    val pauseGlyph: Color,
    val ringTint: Color
)

@Immutable
data class DkColors(
    val variant: DkThemeVariant,
    val bg: Color,
    val bgTopGlow: Color,
    val s1: Color,
    val s2: Color,
    val s3: Color,
    val ink: Color,
    val inkSecondary: Color,
    val inkMuted: Color,
    val inkHistorySrc: Color,
    val inkHistoryTgt: Color,
    val accent: Color,
    val onAccent: Color,
    val warm: Color,
    val ok: Color,
    val divider: Color,
    val pillBg: Color,
    val pillBorder: Color,
    val silk: SilkPalette
)

private fun buildSilkPalette(
    baseArgb: Int,
    k2: Int,
    k3: Int,
    k4: Int,
    haloColor: Color,
    glyphOnOrb: Color,
    pauseGlyph: Color,
    ringTint: Color
): SilkPalette = SilkPalette(
    baseArgb = baseArgb,
    // 首尾同色 9 段闭环，彻底消除 SweepGradient 在 0°/360° 处的接缝
    argb = intArrayOf(baseArgb, k3, k2, k4, k2, k3, baseArgb, k3, baseArgb),
    stops = floatArrayOf(0f, 0.16f, 0.32f, 0.42f, 0.50f, 0.66f, 0.82f, 0.92f, 1.0f),
    haloColors = listOf(
        haloColor.copy(alpha = 0.34f),
        haloColor.copy(alpha = 0.10f),
        Color.Transparent
    ),
    glyphOnOrb = glyphOnOrb,
    pauseGlyph = pauseGlyph,
    ringTint = ringTint
)

fun colorsForTheme(variant: DkThemeVariant): DkColors = when (variant) {
    DkThemeVariant.TITANIUM -> {
        val ink = Color(0xFFECEFF2)
        val accent = Color(0xFFB2C0CC)
        val warm = Color(0xFFC4967E)
        DkColors(
            variant = variant,
            bg = Color(0xFF050607),
            bgTopGlow = Color(0xFF131619),
            s1 = Color(0xFF0C0E10),
            s2 = Color(0xFF131619),
            s3 = Color(0xFF1B1F23),
            ink = ink,
            inkSecondary = ink.copy(alpha = 0.72f),
            inkMuted = ink.copy(alpha = 0.56f),
            inkHistorySrc = ink.copy(alpha = 0.54f),
            inkHistoryTgt = ink.copy(alpha = 0.62f),
            accent = accent,
            onAccent = Color(0xFF0B0E11),
            warm = warm,
            ok = Color(0xFF8AB5A2),
            divider = ink.copy(alpha = 0.09f),
            pillBg = ink.copy(alpha = 0.06f),
            pillBorder = ink.copy(alpha = 0.12f),
            silk = buildSilkPalette(
                baseArgb = 0xFF171B1F.toInt(),
                k2 = 0xFFA9B6C0.toInt(),
                k3 = 0xFF46515A.toInt(),
                k4 = 0xFFEEF3F6.toInt(),
                haloColor = accent,
                glyphOnOrb = Color(0xFFF5F8FA),
                pauseGlyph = Color(0xFFE6BE94),
                ringTint = accent
            )
        )
    }

    DkThemeVariant.OBSIDIAN_GOLD -> {
        val ink = Color(0xFFF2ECE2)
        val accent = Color(0xFFC9A96E)
        val warm = Color(0xFFC88C70)
        DkColors(
            variant = variant,
            bg = Color(0xFF060504),
            bgTopGlow = Color(0xFF16130F),
            s1 = Color(0xFF0E0C0A),
            s2 = Color(0xFF16130F),
            s3 = Color(0xFF1E1A15),
            ink = ink,
            inkSecondary = ink.copy(alpha = 0.72f),
            inkMuted = ink.copy(alpha = 0.56f),
            inkHistorySrc = ink.copy(alpha = 0.54f),
            inkHistoryTgt = ink.copy(alpha = 0.62f),
            accent = accent,
            onAccent = Color(0xFF14100A),
            warm = warm,
            ok = Color(0xFFA3BE8C),
            divider = ink.copy(alpha = 0.09f),
            pillBg = ink.copy(alpha = 0.07f),
            pillBorder = ink.copy(alpha = 0.13f),
            silk = buildSilkPalette(
                baseArgb = 0xFF211A12.toInt(),
                k2 = 0xFFC4A36A.toInt(),
                k3 = 0xFF58472F.toInt(),
                k4 = 0xFFEFE1C2.toInt(),
                haloColor = accent,
                glyphOnOrb = Color(0xFFFFF8ED),
                pauseGlyph = Color(0xFFF0C78E),
                ringTint = accent
            )
        )
    }

    DkThemeVariant.DAYLIGHT -> {
        val ink = Color(0xFF0F172A)
        val accent = Color(0xFF1D4ED8)
        val warm = Color(0xFFB45309)
        DkColors(
            variant = variant,
            bg = Color(0xFFF5F7FB),
            bgTopGlow = Color(0xFFE9EFF8),
            s1 = Color(0xFFFFFFFF),
            s2 = Color(0xFFEDF1F7),
            s3 = Color(0xFFE2E8F0),
            ink = ink,
            inkSecondary = ink.copy(alpha = 0.76f),
            inkMuted = ink.copy(alpha = 0.64f),
            inkHistorySrc = ink.copy(alpha = 0.60f),
            inkHistoryTgt = ink.copy(alpha = 0.70f),
            accent = accent,
            onAccent = Color(0xFFFFFFFF),
            warm = warm,
            ok = Color(0xFF047857),
            divider = ink.copy(alpha = 0.10f),
            pillBg = ink.copy(alpha = 0.05f),
            pillBorder = ink.copy(alpha = 0.12f),
            silk = buildSilkPalette(
                baseArgb = 0xFF17253B.toInt(),
                k2 = 0xFF60A5FA.toInt(),
                k3 = 0xFF334E7B.toInt(),
                k4 = 0xFFE0F2FE.toInt(),
                haloColor = Color(0xFF2563EB),
                glyphOnOrb = Color(0xFFFFFFFF),
                pauseGlyph = Color(0xFFFBBF24),
                ringTint = accent
            )
        )
    }
}

object DkType {
    val sourceLatin = TextStyle(
        fontFamily = FontFamily.Serif,
        fontSize = 18.sp,
        lineHeight = 25.sp
    )
    val sourceHistoryLatin = TextStyle(
        fontFamily = FontFamily.Serif,
        fontSize = 14.5.sp,
        lineHeight = 21.sp
    )
    val sourceCjk = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 18.sp,
        lineHeight = 25.sp
    )
    val sourceHistoryCjk = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 14.5.sp,
        lineHeight = 21.sp
    )
    val targetPrimary = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 19.sp,
        lineHeight = 30.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.25.sp
    )
    val targetHistory = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 14.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal
    )
    val timer = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        fontFeatureSettings = "tnum"
    )
    val monoMeta = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 12.sp,
        fontFeatureSettings = "tnum"
    )
    val meta = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 12.sp,
        letterSpacing = 0.8.sp
    )
}

private fun toMaterialColorScheme(c: DkColors): ColorScheme = if (c.variant.isDark) {
    darkColorScheme(
        primary = c.accent,
        onPrimary = c.onAccent,
        primaryContainer = c.s3,
        onPrimaryContainer = c.ink,
        secondary = c.accent,
        onSecondary = c.onAccent,
        secondaryContainer = c.s2,
        onSecondaryContainer = c.ink,
        background = c.bg,
        onBackground = c.ink,
        surface = c.s1,
        onSurface = c.ink,
        surfaceVariant = c.s2,
        onSurfaceVariant = c.inkMuted,
        outline = c.pillBorder,
        outlineVariant = c.divider,
        error = c.warm,
        errorContainer = c.warm.copy(alpha = 0.16f),
        onErrorContainer = c.ink
    )
} else {
    lightColorScheme(
        primary = c.accent,
        onPrimary = c.onAccent,
        primaryContainer = c.accent.copy(alpha = 0.12f),
        onPrimaryContainer = c.ink,
        secondary = c.accent,
        onSecondary = c.onAccent,
        secondaryContainer = c.s2,
        onSecondaryContainer = c.ink,
        background = c.bg,
        onBackground = c.ink,
        surface = c.s1,
        onSurface = c.ink,
        surfaceVariant = c.s2,
        onSurfaceVariant = c.inkMuted,
        outline = c.pillBorder,
        outlineVariant = c.divider,
        error = c.warm,
        errorContainer = c.warm.copy(alpha = 0.14f),
        onErrorContainer = c.ink
    )
}

val LocalDkColors = staticCompositionLocalOf { colorsForTheme(DkThemeVariant.TITANIUM) }
val LocalDkStrings = staticCompositionLocalOf<DkStrings> { DkStringsZh }
val LocalDkLanguage = staticCompositionLocalOf { AppUiLanguage.ZH }

object DkTheme {
    val colors: DkColors
        @Composable get() = LocalDkColors.current
    val strings: DkStrings
        @Composable get() = LocalDkStrings.current
    val language: AppUiLanguage
        @Composable get() = LocalDkLanguage.current
}

@Composable
fun DkTheme(
    variant: DkThemeVariant = DkThemeVariant.TITANIUM,
    language: AppUiLanguage = AppUiLanguage.ZH,
    content: @Composable () -> Unit
) {
    val dkColors = colorsForTheme(variant)
    val dkStrings = stringsForLanguage(language)
    CompositionLocalProvider(
        LocalDkColors provides dkColors,
        LocalDkStrings provides dkStrings,
        LocalDkLanguage provides language
    ) {
        MaterialTheme(
            colorScheme = toMaterialColorScheme(dkColors),
            typography = Typography(),
            content = content
        )
    }
}
