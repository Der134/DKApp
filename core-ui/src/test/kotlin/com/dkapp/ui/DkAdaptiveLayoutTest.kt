package com.dkapp.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class DkAdaptiveLayoutTest {

    @Test
    fun `classifyWindowWidthTier respects exact breakpoints`() {
        assertEquals(DkWindowWidthTier.COMPACT, classifyWindowWidthTier(411))
        assertEquals(DkWindowWidthTier.COMPACT, classifyWindowWidthTier(630))
        assertEquals(DkWindowWidthTier.COMPACT, classifyWindowWidthTier(679))
        assertEquals(DkWindowWidthTier.MEDIUM, classifyWindowWidthTier(680))
        assertEquals(DkWindowWidthTier.MEDIUM, classifyWindowWidthTier(854))
        assertEquals(DkWindowWidthTier.MEDIUM, classifyWindowWidthTier(959))
        assertEquals(DkWindowWidthTier.EXPANDED, classifyWindowWidthTier(960))
        assertEquals(DkWindowWidthTier.EXPANDED, classifyWindowWidthTier(1280))
    }

    @Test
    fun `resolveRenderThrottlePolicy throttles tablet 144Hz workloads without altering phone compact`() {
        assertEquals(
            0L,
            resolveRenderThrottlePolicy(
                tier = DkWindowWidthTier.COMPACT,
                isHeavyWorkloadOrDualPane = false,
                isIdleOrPaused = false
            ).minFrameIntervalMs
        )
        assertEquals(
            33L,
            resolveRenderThrottlePolicy(
                tier = DkWindowWidthTier.EXPANDED,
                isHeavyWorkloadOrDualPane = true,
                isIdleOrPaused = false
            ).minFrameIntervalMs
        )
        assertEquals(
            66L,
            resolveRenderThrottlePolicy(
                tier = DkWindowWidthTier.MEDIUM,
                isHeavyWorkloadOrDualPane = false,
                isIdleOrPaused = true
            ).minFrameIntervalMs
        )
        assertEquals(
            33L,
            resolveRenderThrottlePolicy(
                tier = DkWindowWidthTier.MEDIUM,
                isHeavyWorkloadOrDualPane = false,
                isIdleOrPaused = false
            ).minFrameIntervalMs
        )
    }
}
