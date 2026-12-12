package com.dkapp.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 窗口宽度三档分类（严格由实时 WindowMetrics 窗口宽度驱动，而非物理屏幕对角线）：
 * - COMPACT (< 680dp)：手机竖屏 / 平板 1/2 分屏 / 自由小窗，保持零回归单栏与底抽屉；
 * - MEDIUM (680..959dp)：平板竖屏，居中可读宽度 (720dp) + 右侧 SideSheet；
 * - EXPANDED (>= 960dp)：平板横屏 / 外接 DP 显示器，左侧 NavigationRail + 双栏工作台。
 */
enum class DkWindowWidthTier {
    COMPACT,
    MEDIUM,
    EXPANDED
}

fun classifyWindowWidthTier(widthDp: Int): DkWindowWidthTier = when {
    widthDp >= 960 -> DkWindowWidthTier.EXPANDED
    widthDp >= 680 -> DkWindowWidthTier.MEDIUM
    else -> DkWindowWidthTier.COMPACT
}

/**
 * 144Hz / 无片上 SLC 设备的动画限帧护栏策略：
 * - `minFrameIntervalMs == 0L`：不限帧（手机单栏默认）；
 * - `minFrameIntervalMs == 33L`：~30fps（平板双栏实时听译 / 7B 离线精校期，避免 144Hz 空转争抢 LPDDR5T 带宽）；
 * - `minFrameIntervalMs == 66L`：~15fps（平板暂停 / 待机态）。
 */
@Immutable
data class DkRenderThrottlePolicy(
    val minFrameIntervalMs: Long = 0L
)

fun resolveRenderThrottlePolicy(
    tier: DkWindowWidthTier,
    isHeavyWorkloadOrDualPane: Boolean,
    isIdleOrPaused: Boolean
): DkRenderThrottlePolicy {
    if (tier == DkWindowWidthTier.COMPACT && !isHeavyWorkloadOrDualPane) {
        return DkRenderThrottlePolicy(minFrameIntervalMs = 0L)
    }
    val intervalMs = when {
        isHeavyWorkloadOrDualPane -> 33L
        tier != DkWindowWidthTier.COMPACT && isIdleOrPaused -> 66L
        tier != DkWindowWidthTier.COMPACT -> 33L
        else -> 0L
    }
    return DkRenderThrottlePolicy(minFrameIntervalMs = intervalMs)
}

val LocalWindowWidthTier = staticCompositionLocalOf { DkWindowWidthTier.COMPACT }
val LocalRenderThrottlePolicy = staticCompositionLocalOf { DkRenderThrottlePolicy(0L) }
val LocalTextInputFocusReporter = staticCompositionLocalOf<(Boolean) -> Unit> { {} }

/**
 * MEDIUM 档位（平板竖屏）右侧锚定 SideSheet 容器：
 * 替代横跨全屏的 ModalBottomSheet，保持单手/笔/键鼠在右侧舒适操作。
 */
@Composable
fun DkRightSideSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    sheetWidth: DkAdaptiveSideSheetWidth = DkAdaptiveSideSheetWidth.STANDARD,
    content: @Composable ColumnScope.() -> Unit
) {
    val c = DkTheme.colors
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut()
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.42f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss
                    )
            )
            AnimatedVisibility(
                visible = visible,
                enter = slideInHorizontally(initialOffsetX = { it }),
                exit = slideOutHorizontally(targetOffsetX = { it }),
                modifier = Modifier.align(Alignment.CenterEnd)
            ) {
                Surface(
                    color = c.s1,
                    contentColor = c.ink,
                    shape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp),
                    border = BorderStroke(1.dp, c.pillBorder),
                    tonalElevation = 6.dp,
                    modifier = Modifier
                        .width(sheetWidth.dp)
                        .fillMaxHeight()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .navigationBarsPadding(),
                        content = content
                    )
                }
            }
        }
    }
}

enum class DkAdaptiveSideSheetWidth(val dp: Dp) {
    STANDARD(400.dp),
    WIDE(440.dp)
}
