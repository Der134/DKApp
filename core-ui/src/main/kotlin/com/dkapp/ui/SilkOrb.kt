package com.dkapp.ui

import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Shader
import android.graphics.SweepGradient
import androidx.compose.ui.graphics.toArgb
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

private const val TAU_F = (Math.PI * 2.0).toFloat()

enum class SilkOrbMode {
    IDLE,
    LISTENING,
    PAUSED
}

/**
 * 零位图、零 RenderEffect 模糊、零每帧分配的丝光主控球：
 * - 单一闭环 SweepGradient + Matrix.setRotate 在 draw 阶段旋转，Recomposition = 0；
 * - rms() 仅在 onDrawBehind 读取，绝不订阅音频高频帧到 Compose 组合树；
 * - frozen == true（息屏或页面非 RESUMED）时帧循环协程直接退出，零 GPU 功耗。
 */
@Composable
fun SilkOrb(
    mode: SilkOrbMode,
    frozen: Boolean,
    rms: () -> Float,
    palette: SilkPalette,
    contentDescriptionText: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier
) {
    val angle = remember { mutableFloatStateOf(0f) }
    val breath = remember { mutableFloatStateOf(0f) }
    val silkAlpha = remember { Animatable(if (mode == SilkOrbMode.LISTENING) 1f else 0.56f) }
    val pressScale = remember { Animatable(1f) }
    val minFrameIntervalMs = LocalRenderThrottlePolicy.current.minFrameIntervalMs

    LaunchedEffect(mode) {
        val target = when (mode) {
            SilkOrbMode.LISTENING -> 1f
            SilkOrbMode.PAUSED -> 0.42f
            SilkOrbMode.IDLE -> 0.58f
        }
        silkAlpha.animateTo(target, tween(durationMillis = 850))
    }

    LaunchedEffect(mode, frozen, minFrameIntervalMs) {
        if (frozen) return@LaunchedEffect
        val degPerMs = when (mode) {
            SilkOrbMode.LISTENING -> 360f / 6_500f
            SilkOrbMode.PAUSED -> 360f / 64_000f
            SilkOrbMode.IDLE -> 360f / 42_000f
        }
        var last = withFrameMillis { it }
        val maxDt = maxOf(128L, minFrameIntervalMs * 2L)
        while (true) {
            if (minFrameIntervalMs > 0L) {
                delay(minFrameIntervalMs)
            }
            withFrameMillis { now ->
                val dt = (now - last).coerceIn(0L, maxDt)
                angle.floatValue = (angle.floatValue + dt * degPerMs) % 360f
                breath.floatValue = (now % 5_200L) / 5_200f
                last = now
            }
        }
    }

    Box(
        modifier = modifier
            .size(78.dp)
            .graphicsLayer {
                val b = if (mode == SilkOrbMode.LISTENING || frozen) {
                    0f
                } else {
                    0.5f - 0.5f * cos(breath.floatValue * TAU_F)
                }
                val s = pressScale.value * (1f + 0.024f * b)
                scaleX = s
                scaleY = s
            }
            .drawWithCache {
                val c = Offset(size.width / 2f, size.height / 2f)
                val r = size.minDimension / 2f
                val sweep = SweepGradient(c.x, c.y, palette.argb, palette.stops)
                val rotMatrix = Matrix()
                val silkBrush = ShaderBrush(sweep)
                val haloBrush = Brush.radialGradient(
                    colors = palette.haloColors,
                    center = c,
                    radius = r * 1.85f
                )
                val coreBackdrop = Brush.radialGradient(
                    colorStops = arrayOf(
                        0f to Color(palette.baseArgb).copy(alpha = 0.78f),
                        0.68f to Color(palette.baseArgb).copy(alpha = 0.42f),
                        1f to Color.Transparent
                    ),
                    center = c,
                    radius = r * 0.62f
                )
                val vignetteBrush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0.38f to Color.Transparent,
                        0.84f to Color.Black.copy(alpha = 0.36f),
                        1f to Color.Black.copy(alpha = 0.62f)
                    ),
                    center = c.copy(y = c.y * 0.78f),
                    radius = r
                )
                val outerRingRadius = r + 5.dp.toPx()
                val strokeThin = Stroke(width = 1.25.dp.toPx(), cap = StrokeCap.Round)
                val strokeIcon = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                val strokeRim = Stroke(width = 1.dp.toPx())
                val rimColor = Color.White.copy(alpha = 0.14f)
                val baseColor = Color(palette.baseArgb)
                val micW = 9.5.dp.toPx()
                val micH = 15.dp.toPx()
                val barW = 3.dp.toPx()
                val barGap = 3.5.dp.toPx()
                val pauseBarW = 4.dp.toPx()
                val pauseBarH = 16.dp.toPx()
                val pauseGap = 6.dp.toPx()
                val cornerSm = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                val cornerMic = CornerRadius(micW / 2f, micW / 2f)

                onDrawBehind {
                    val lv = if (mode == SilkOrbMode.LISTENING) rms().coerceIn(0f, 1f) else 0f
                    val haloScale = when (mode) {
                        SilkOrbMode.LISTENING -> 1f + 0.36f * lv
                        SilkOrbMode.PAUSED -> 0.94f
                        SilkOrbMode.IDLE -> 0.96f + 0.06f * (0.5f - 0.5f * cos(breath.floatValue * TAU_F))
                    }
                    val haloAlpha = when (mode) {
                        SilkOrbMode.LISTENING -> 0.38f + 0.54f * lv
                        SilkOrbMode.PAUSED -> 0.22f
                        SilkOrbMode.IDLE -> 0.34f
                    }
                    scale(scale = haloScale, pivot = c) {
                        drawCircle(brush = haloBrush, radius = r * 1.85f, alpha = haloAlpha)
                    }

                    if (mode == SilkOrbMode.LISTENING) {
                        drawArc(
                            color = palette.ringTint.copy(alpha = 0.72f),
                            startAngle = angle.floatValue,
                            sweepAngle = 76f,
                            useCenter = false,
                            topLeft = Offset(c.x - outerRingRadius, c.y - outerRingRadius),
                            size = Size(outerRingRadius * 2f, outerRingRadius * 2f),
                            style = strokeThin
                        )
                        drawArc(
                            color = Color.White.copy(alpha = 0.28f),
                            startAngle = (angle.floatValue + 185f) % 360f,
                            sweepAngle = 48f,
                            useCenter = false,
                            topLeft = Offset(c.x - outerRingRadius, c.y - outerRingRadius),
                            size = Size(outerRingRadius * 2f, outerRingRadius * 2f),
                            style = strokeThin
                        )
                    } else if (mode == SilkOrbMode.PAUSED) {
                        drawCircle(
                            color = palette.pauseGlyph.copy(alpha = 0.38f),
                            radius = outerRingRadius,
                            style = strokeThin
                        )
                    }

                    rotMatrix.setRotate(angle.floatValue, c.x, c.y)
                    sweep.setLocalMatrix(rotMatrix)
                    drawCircle(color = baseColor, radius = r)
                    drawCircle(brush = silkBrush, radius = r, alpha = silkAlpha.value)
                    drawCircle(brush = vignetteBrush, radius = r)
                    drawCircle(color = rimColor, radius = r - 0.5f, style = strokeRim)
                    drawCircle(brush = coreBackdrop, radius = r * 0.62f)

                    when (mode) {
                        SilkOrbMode.IDLE -> {
                            val top = c.y - micH * 0.62f
                            drawRoundRect(
                                color = palette.glyphOnOrb,
                                topLeft = Offset(c.x - micW / 2f, top),
                                size = Size(micW, micH),
                                cornerRadius = cornerMic,
                                style = strokeIcon
                            )
                            val arcPad = 3.5.dp.toPx()
                            val cradleRadius = micW / 2f + arcPad
                            drawArc(
                                color = palette.glyphOnOrb,
                                startAngle = 15f,
                                sweepAngle = 150f,
                                useCenter = false,
                                topLeft = Offset(c.x - cradleRadius, top + micH - cradleRadius * 1.45f),
                                size = Size(cradleRadius * 2f, cradleRadius * 2f),
                                style = strokeIcon
                            )
                            val stemTop = top + micH + 2.5.dp.toPx()
                            val stemBottom = stemTop + 5.dp.toPx()
                            drawLine(
                                color = palette.glyphOnOrb,
                                start = Offset(c.x, stemTop),
                                end = Offset(c.x, stemBottom),
                                strokeWidth = strokeIcon.width,
                                cap = StrokeCap.Round
                            )
                            drawLine(
                                color = palette.glyphOnOrb,
                                start = Offset(c.x - 5.dp.toPx(), stemBottom),
                                end = Offset(c.x + 5.dp.toPx(), stemBottom),
                                strokeWidth = strokeIcon.width,
                                cap = StrokeCap.Round
                            )
                        }

                        SilkOrbMode.LISTENING -> {
                            val totalW = barW * 4f + barGap * 3f
                            val startX = c.x - totalW / 2f
                            val phase = angle.floatValue * 0.08f
                            val minBar = 6.dp.toPx()
                            val maxDelta = 17.dp.toPx()
                            for (i in 0 until 4) {
                                val factor = 0.45f + 0.55f * abs(sin(phase + i * 1.05f))
                                val h = minBar + maxDelta * (0.18f + 0.82f * lv) * factor
                                val x = startX + i * (barW + barGap)
                                drawRoundRect(
                                    color = palette.glyphOnOrb,
                                    topLeft = Offset(x, c.y - h / 2f),
                                    size = Size(barW, h),
                                    cornerRadius = cornerSm
                                )
                            }
                        }

                        SilkOrbMode.PAUSED -> {
                            val leftX = c.x - pauseGap / 2f - pauseBarW
                            val rightX = c.x + pauseGap / 2f
                            val topY = c.y - pauseBarH / 2f
                            drawRoundRect(
                                color = palette.pauseGlyph,
                                topLeft = Offset(leftX, topY),
                                size = Size(pauseBarW, pauseBarH),
                                cornerRadius = cornerSm
                            )
                            drawRoundRect(
                                color = palette.pauseGlyph,
                                topLeft = Offset(rightX, topY),
                                size = Size(pauseBarW, pauseBarH),
                                cornerRadius = cornerSm
                            )
                        }
                    }
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(
                    onPress = {
                        coroutineScope {
                            launch { pressScale.animateTo(0.90f, spring(stiffness = 1400f)) }
                        }
                        val released = tryAwaitRelease()
                        pressScale.animateTo(
                            targetValue = 1f,
                            animationSpec = spring(
                                dampingRatio = 0.36f,
                                stiffness = Spring.StiffnessMediumLow
                            )
                        )
                        if (released) {
                            onClick()
                        }
                    }
                )
            }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = contentDescriptionText
            }
    )
}

/**
 * 底部交互区顶缘 1dp 实时声压指示细线（仅 draw 阶段读 RMS，零重组）。
 */
@Composable
fun AcousticLevelHairline(
    active: Boolean,
    rms: () -> Float,
    accent: Color,
    track: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxWidth(0.58f)
            .height(2.dp)
            .drawWithCache {
                val h = size.height
                val w = size.width
                val accentArgb = accent.copy(alpha = 0.92f).toArgb()
                val activeShader = LinearGradient(
                    0f,
                    0f,
                    1f,
                    0f,
                    intArrayOf(0x00000000, accentArgb, 0x00000000),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
                val activeBrush = ShaderBrush(activeShader)
                val activeMatrix = Matrix()
                onDrawBehind {
                    drawRect(color = track, size = Size(w, 1.dp.toPx()))
                    val lv = if (active) rms().coerceIn(0.05f, 1f) else 0.06f
                    val segW = w * (0.08f + 0.86f * lv)
                    val left = (w - segW) / 2f
                    activeMatrix.setScale(segW.coerceAtLeast(1f), 1f)
                    activeMatrix.postTranslate(left, 0f)
                    activeShader.setLocalMatrix(activeMatrix)
                    drawRect(
                        brush = activeBrush,
                        topLeft = Offset(left, 0f),
                        size = Size(segW, h)
                    )
                }
            }
    )
}
