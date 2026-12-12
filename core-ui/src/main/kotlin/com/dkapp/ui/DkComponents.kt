package com.dkapp.ui

import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Shader
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dkapp.nlp.EntityType
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/**
 * 统一三档单色系实体胶囊：
 * - TIME / DATE：墨色描边 + 等宽 tabular numerals；
 * - WEEK_UGE：强调色描边 + Monospace + tnum；
 * - AMOUNT / PERCENT / NUMBER_UNIT：强调色填充 + tnum。
 */
@Composable
fun DkEntityPill(
    type: EntityType,
    primaryText: String,
    secondaryText: String? = null,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null
) {
    val c = DkTheme.colors
    val isFilledTier = type == EntityType.AMOUNT || type == EntityType.PERCENT || type == EntityType.NUMBER_UNIT
    val isMonoWeek = type == EntityType.WEEK_UGE

    val containerColor = when {
        isFilledTier -> c.accent.copy(alpha = if (c.variant.isDark) 0.14f else 0.10f)
        isMonoWeek -> Color.Transparent
        else -> c.pillBg
    }
    val borderStroke = when {
        isFilledTier -> BorderStroke(1.dp, c.accent.copy(alpha = 0.28f))
        isMonoWeek -> BorderStroke(1.dp, c.accent.copy(alpha = 0.38f))
        else -> BorderStroke(1.dp, c.ink.copy(alpha = 0.18f))
    }
    val contentColor = when {
        isFilledTier || isMonoWeek -> c.accent
        else -> c.ink
    }
    val textFamily = if (isMonoWeek) FontFamily.Monospace else FontFamily.SansSerif

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = containerColor,
        border = borderStroke,
        modifier = if (onClick != null) modifier.clickable(onClick = onClick) else modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = primaryText,
                fontFamily = textFamily,
                fontSize = 12.5.sp,
                fontWeight = if (isFilledTier) FontWeight.Medium else FontWeight.Normal,
                color = contentColor,
                maxLines = 1,
                style = DkType.monoMeta.copy(fontFamily = textFamily, fontSize = 12.5.sp)
            )
            if (!secondaryText.isNullOrBlank()) {
                Spacer(Modifier.width(5.dp))
                Text(
                    text = secondaryText,
                    fontFamily = textFamily,
                    fontSize = 11.sp,
                    color = contentColor.copy(alpha = 0.78f),
                    maxLines = 1,
                    style = DkType.monoMeta.copy(fontFamily = textFamily, fontSize = 11.sp)
                )
            }
        }
    }
}

@Composable
fun DkEntityPill(
    entityTypeName: String,
    primaryText: String,
    secondaryText: String? = null,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null
) {
    val parsed = runCatching { EntityType.valueOf(entityTypeName) }.getOrDefault(EntityType.NUMBER_UNIT)
    DkEntityPill(
        type = parsed,
        primaryText = primaryText,
        secondaryText = secondaryText,
        modifier = modifier,
        onClick = onClick
    )
}

/**
 * Hy-MT3-7B 离线精校零分配流光进度条（frozen 时挂起帧循环）。
 */
@Composable
fun DkShimmerProgressBar(
    progress: Float?,
    frozen: Boolean,
    accent: Color,
    track: Color,
    modifier: Modifier = Modifier
) {
    val sweepPhase = remember { mutableFloatStateOf(0f) }
    val minFrameIntervalMs = LocalRenderThrottlePolicy.current.minFrameIntervalMs
    LaunchedEffect(frozen, minFrameIntervalMs) {
        if (frozen) return@LaunchedEffect
        var last = withFrameMillis { it }
        val maxDt = maxOf(128L, minFrameIntervalMs * 2L)
        while (true) {
            if (minFrameIntervalMs > 0L) {
                delay(minFrameIntervalMs)
            }
            withFrameMillis { now ->
                val dt = (now - last).coerceIn(0L, maxDt)
                sweepPhase.floatValue = (sweepPhase.floatValue + dt / 1_450f) % 1f
                last = now
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(3.dp)
            .drawWithCache {
                val radius = CornerRadius(size.height / 2f, size.height / 2f)
                val highlightWidth = (size.width * 0.28f).coerceAtLeast(36.dp.toPx())
                val shimmerShader = LinearGradient(
                    0f,
                    0f,
                    highlightWidth,
                    0f,
                    intArrayOf(0x00FFFFFF, 0x8CFFFFFF.toInt(), 0x00FFFFFF),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
                val shimmerBrush = ShaderBrush(shimmerShader)
                val shimmerMatrix = Matrix()
                onDrawBehind {
                    drawRoundRect(color = track, size = size, cornerRadius = radius)
                    val fillFraction = progress?.coerceIn(0.04f, 1f)
                    if (fillFraction != null) {
                        val fillW = size.width * fillFraction
                        drawRoundRect(
                            color = accent,
                            size = Size(fillW, size.height),
                            cornerRadius = radius
                        )
                        if (!frozen && fillW > 12f) {
                            val travel = fillW + highlightWidth
                            val xOffset = -highlightWidth + travel * sweepPhase.floatValue
                            val clipRight = xOffset + highlightWidth
                            val drawLeft = xOffset.coerceAtLeast(0f)
                            val drawRight = clipRight.coerceAtMost(fillW)
                            if (drawRight > drawLeft) {
                                shimmerMatrix.setTranslate(xOffset, 0f)
                                shimmerShader.setLocalMatrix(shimmerMatrix)
                                drawRoundRect(
                                    brush = shimmerBrush,
                                    topLeft = Offset(drawLeft, 0f),
                                    size = Size(drawRight - drawLeft, size.height),
                                    cornerRadius = radius
                                )
                            }
                        }
                    } else {
                        val travel = size.width + highlightWidth
                        val x = -highlightWidth + travel * sweepPhase.floatValue
                        val drawLeft = x.coerceAtLeast(0f)
                        val drawRight = (x + highlightWidth).coerceAtMost(size.width)
                        if (drawRight > drawLeft) {
                            drawRoundRect(
                                color = accent,
                                topLeft = Offset(drawLeft, 0f),
                                size = Size(drawRight - drawLeft, size.height),
                                cornerRadius = radius
                            )
                            shimmerMatrix.setTranslate(x, 0f)
                            shimmerShader.setLocalMatrix(shimmerMatrix)
                            drawRoundRect(
                                brush = shimmerBrush,
                                topLeft = Offset(drawLeft, 0f),
                                size = Size(drawRight - drawLeft, size.height),
                                cornerRadius = radius
                            )
                        }
                    }
                }
            }
    )
}

/**
 * 设置页「5 秒本人声纹校准」零分配 72 根径向声波环（precomputed cos/sin + drawWithCache）。
 */
@Composable
fun VoiceprintCalibrationRing(
    isRecording: Boolean,
    isEnrolled: Boolean,
    frozen: Boolean,
    rms: () -> Float,
    modifier: Modifier = Modifier
) {
    val c = DkTheme.colors
    val progress = remember { mutableFloatStateOf(0f) }
    val animClock = remember { mutableFloatStateOf(0f) }
    val countdownSec = remember { mutableIntStateOf(5) }

    LaunchedEffect(isRecording, frozen) {
        if (!isRecording) {
            progress.floatValue = if (isEnrolled) 1f else 0f
            countdownSec.intValue = 5
            if (frozen || isEnrolled) return@LaunchedEffect
            var last = withFrameMillis { it }
            while (true) {
                withFrameMillis { now ->
                    val dt = (now - last).coerceIn(0L, 64L)
                    animClock.floatValue = (animClock.floatValue + dt / 1_000f) % 60f
                    last = now
                }
            }
        } else {
            progress.floatValue = 0f
            countdownSec.intValue = 5
            val start = withFrameMillis { it }
            while (true) {
                withFrameMillis { now ->
                    val elapsed = (now - start).coerceAtLeast(0L)
                    val p = (elapsed / 4_500f).coerceIn(0f, 1f)
                    progress.floatValue = p
                    animClock.floatValue = elapsed / 1_000f
                    val nextSec = ceil(5f * (1f - p)).toInt().coerceIn(1, 5)
                    if (nextSec != countdownSec.intValue) {
                        countdownSec.intValue = nextSec
                    }
                }
            }
        }
    }

    Box(
        modifier = modifier.size(188.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(188.dp)
                .drawWithCache {
                    val count = 72
                    val cosArr = FloatArray(count)
                    val sinArr = FloatArray(count)
                    val enrolledAmps = FloatArray(count)
                    for (i in 0 until count) {
                        val a = -Math.PI / 2.0 + (i.toDouble() / count) * Math.PI * 2.0
                        cosArr[i] = cos(a).toFloat()
                        sinArr[i] = sin(a).toFloat()
                        enrolledAmps[i] = 0.25f + 0.75f * abs(sin(i * 0.37f) * cos(i * 0.11f + 1f))
                    }
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val r0 = 60.dp.toPx()
                    val strokePx = 2.dp.toPx()
                    val activeColor = c.ink.copy(alpha = 0.92f)
                    val inactiveColor = c.ink.copy(alpha = 0.22f)
                    val accentColor = c.accent
                    val idleColor = c.ink.copy(alpha = 0.22f)
                    val checkStroke = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round)

                    onDrawBehind {
                        val p = progress.floatValue
                        val t = animClock.floatValue
                        val lv = if (isRecording) rms().coerceIn(0.08f, 1f) else 0f

                        for (i in 0 until count) {
                            val lenDp = when {
                                isRecording -> {
                                    val passed = (i.toFloat() / count) <= p
                                    if (passed) {
                                        val amp = 0.25f + 0.75f * abs(sin(t * 5.8f + i * 0.85f) * sin(t * 2.4f + i * 0.23f))
                                        5f + (amp * (0.35f + 0.65f * lv) * 22f)
                                    } else {
                                        4.5f
                                    }
                                }
                                isEnrolled -> 5f + enrolledAmps[i] * 20f
                                else -> 4f + 2f * sin(t * 1.1f + i * 0.35f) + 2f
                            }
                            val col = when {
                                isRecording -> if ((i.toFloat() / count) <= p) activeColor else inactiveColor
                                isEnrolled -> accentColor.copy(alpha = 0.92f)
                                else -> idleColor
                            }
                            val lenPx = lenDp.dp.toPx()
                            val x1 = cx + cosArr[i] * r0
                            val y1 = cy + sinArr[i] * r0
                            val x2 = cx + cosArr[i] * (r0 + lenPx)
                            val y2 = cy + sinArr[i] * (r0 + lenPx)
                            drawLine(
                                color = col,
                                start = Offset(x1, y1),
                                end = Offset(x2, y2),
                                strokeWidth = strokePx,
                                cap = StrokeCap.Round
                            )
                        }

                        if (!isRecording && isEnrolled) {
                            drawLine(
                                color = accentColor,
                                start = Offset(cx - 12.dp.toPx(), cy + 1.dp.toPx()),
                                end = Offset(cx - 3.dp.toPx(), cy + 10.dp.toPx()),
                                strokeWidth = checkStroke.width,
                                cap = StrokeCap.Round
                            )
                            drawLine(
                                color = accentColor,
                                start = Offset(cx - 3.dp.toPx(), cy + 10.dp.toPx()),
                                end = Offset(cx + 14.dp.toPx(), cy - 9.dp.toPx()),
                                strokeWidth = checkStroke.width,
                                cap = StrokeCap.Round
                            )
                        }
                    }
                }
        )

        if (isRecording) {
            Text(
                text = countdownSec.intValue.toString(),
                style = DkType.timer.copy(fontSize = 32.sp, fontWeight = FontWeight.Medium),
                color = c.ink
            )
        } else if (!isEnrolled) {
            Text(
                text = DkTheme.strings.voiceprintFiveSec,
                style = DkType.meta.copy(fontSize = 13.sp),
                color = c.inkMuted
            )
        }
    }
}

/**
 * 全局三套外观配色一键切换条（北极冷钛 / 曜石暖金 / 户外日光）：
 * - 零位图纯代码色块圆点预览 + ≥ 40.dp 触控热区，支持设置页 / 词典工作台 / Live「⋯」抽屉零重启秒切。
 */
@Composable
fun DkThemeQuickSwitcher(
    currentVariant: DkThemeVariant,
    onSelectTheme: (DkThemeVariant) -> Unit,
    modifier: Modifier = Modifier
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = c.s1,
        border = BorderStroke(1.dp, c.pillBorder),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            DkThemeVariant.entries.forEach { variant ->
                val selected = (currentVariant == variant)
                val (swatchFill, swatchRing) = when (variant) {
                    DkThemeVariant.TITANIUM -> Color(0xFFB2C0CC) to Color(0xFF28313A)
                    DkThemeVariant.OBSIDIAN_GOLD -> Color(0xFFC9A96E) to Color(0xFF3A2D1A)
                    DkThemeVariant.DAYLIGHT -> Color(0xFFF5F7FB) to Color(0xFF1D4ED8)
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (selected) c.accent.copy(alpha = 0.20f) else Color.Transparent,
                    border = if (selected) BorderStroke(1.dp, c.accent) else null,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 40.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable { onSelectTheme(variant) }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(swatchFill)
                                .border(1.2.dp, swatchRing, CircleShape)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = s.themeShortLabel(variant),
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) c.ink else c.inkSecondary,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}
