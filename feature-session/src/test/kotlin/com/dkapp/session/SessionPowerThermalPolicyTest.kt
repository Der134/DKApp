package com.dkapp.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 温控保护状态机单测（严格使用原始整数等级 0..6 与 0.1°C 字面量，禁止复用策略自身常量）。
 */
class SessionPowerThermalPolicyTest {

    @Test
    fun `android thermal status levels 0 through 6 map to Q3 tiers accurately`() {
        // 0 = NONE -> L0_NORMAL
        val s0 = SessionPowerThermalPolicy.evaluate(isScreenOff = false, thermalStatus = 0, configuredMtThreads = 4, batteryTempTenthsC = 350)
        assertEquals(ThermalTier.L0_NORMAL, s0.tier)
        assertTrue(s0.allowLivePreview)
        assertTrue(s0.allowVoiceprint)
        assertFalse(s0.pauseLiveMt)
        assertFalse(s0.pauseLiveAsr)
        assertEquals(4, s0.effectiveMtThreads)

        // 1 = LIGHT, 2 = MODERATE -> Q3 均纳入 L2_LIGHT_MODERATE（关闭预览、限核、暂缓声纹）
        for (status in listOf(1, 2)) {
            val dec = SessionPowerThermalPolicy.evaluate(isScreenOff = false, thermalStatus = status, configuredMtThreads = 4, batteryTempTenthsC = 350)
            assertEquals("status=$status should be L2", ThermalTier.L2_LIGHT_MODERATE, dec.tier)
            assertFalse("status=$status must close preview", dec.allowLivePreview)
            assertFalse("status=$status must defer voiceprint", dec.allowVoiceprint)
            assertFalse("status=$status keeps live MT capped", dec.pauseLiveMt)
            assertFalse("status=$status keeps live ASR", dec.pauseLiveAsr)
            assertEquals(3, dec.effectiveMtThreads)
        }

        // 3 = SEVERE, 4 = CRITICAL, 5 = EMERGENCY, 6 = SHUTDOWN -> 均纳入 L3_SEVERE
        for (status in listOf(3, 4, 5, 6)) {
            val dec = SessionPowerThermalPolicy.evaluate(isScreenOff = false, thermalStatus = status, configuredMtThreads = 4, batteryTempTenthsC = 350)
            assertEquals("status=$status should be L3", ThermalTier.L3_SEVERE, dec.tier)
            assertFalse(dec.allowLivePreview)
            assertFalse(dec.allowVoiceprint)
            assertTrue(dec.pauseLiveMt)
            assertTrue(dec.pauseLiveAsr)
            assertEquals(2, dec.effectiveMtThreads)
        }
    }

    @Test
    fun `battery temperature boundaries 389 390 429 430 tenths C take stricter signal`() {
        val t389 = SessionPowerThermalPolicy.evaluate(isScreenOff = false, thermalStatus = 0, configuredMtThreads = 4, batteryTempTenthsC = 389)
        assertEquals(ThermalTier.L0_NORMAL, t389.tier)
        assertTrue(t389.allowLivePreview)

        val t390 = SessionPowerThermalPolicy.evaluate(isScreenOff = false, thermalStatus = 0, configuredMtThreads = 4, batteryTempTenthsC = 390)
        assertEquals(ThermalTier.L2_LIGHT_MODERATE, t390.tier)
        assertFalse(t390.allowLivePreview)
        assertFalse(t390.allowVoiceprint)
        assertFalse(t390.pauseLiveAsr)

        val t429 = SessionPowerThermalPolicy.evaluate(isScreenOff = false, thermalStatus = 0, configuredMtThreads = 4, batteryTempTenthsC = 429)
        assertEquals(ThermalTier.L2_LIGHT_MODERATE, t429.tier)
        assertFalse(t429.pauseLiveMt)

        val t430 = SessionPowerThermalPolicy.evaluate(isScreenOff = false, thermalStatus = 0, configuredMtThreads = 4, batteryTempTenthsC = 430)
        assertEquals(ThermalTier.L3_SEVERE, t430.tier)
        assertTrue(t430.pauseLiveMt)
        assertTrue(t430.pauseLiveAsr)

        // 冲突信号取更严格：系统 NONE + 电池 43.0°C -> L3；系统 SEVERE(3) + 电池 35.0°C -> L3
        val conflict1 = SessionPowerThermalPolicy.evaluate(isScreenOff = false, thermalStatus = 0, configuredMtThreads = 4, batteryTempTenthsC = 430)
        val conflict2 = SessionPowerThermalPolicy.evaluate(isScreenOff = false, thermalStatus = 3, configuredMtThreads = 4, batteryTempTenthsC = 350)
        assertEquals(ThermalTier.L3_SEVERE, conflict1.tier)
        assertEquals(ThermalTier.L3_SEVERE, conflict2.tier)
    }

    @Test
    fun `screen off combines safely with normal L2 and L3 transitions`() {
        val l1 = SessionPowerThermalPolicy.evaluate(isScreenOff = true, thermalStatus = 0, configuredMtThreads = 4, batteryTempTenthsC = 360)
        assertEquals(ThermalTier.L1_SCREEN_OFF, l1.tier)
        assertFalse(l1.allowLivePreview)
        assertTrue(l1.allowVoiceprint)
        assertEquals(2, l1.effectiveMtThreads)

        // 等级 2 -> 3 -> 4 -> 2 往返切换
        val seq = listOf(2, 3, 4, 2).map { status ->
            SessionPowerThermalPolicy.evaluate(isScreenOff = true, thermalStatus = status, configuredMtThreads = 4, batteryTempTenthsC = 370)
        }
        assertEquals(
            listOf(
                ThermalTier.L2_LIGHT_MODERATE,
                ThermalTier.L3_SEVERE,
                ThermalTier.L3_SEVERE,
                ThermalTier.L2_LIGHT_MODERATE
            ),
            seq.map { it.tier }
        )
        assertEquals(listOf(2, 2, 2, 2), seq.map { it.effectiveMtThreads })
        assertEquals(listOf(false, true, true, false), seq.map { it.pauseLiveAsr })
    }

    @Test
    fun `idle tier respects Q3 status codes and battery thresholds`() {
        assertEquals(8, SessionPowerThermalPolicy.resolveIdleMtThreads(10, isScreenOff = false, thermalStatus = 0, batteryTempTenthsC = 350))
        assertEquals(4, SessionPowerThermalPolicy.resolveIdleMtThreads(6, isScreenOff = false, thermalStatus = 1, batteryTempTenthsC = 350))
        assertEquals(4, SessionPowerThermalPolicy.resolveIdleMtThreads(6, isScreenOff = false, thermalStatus = 2, batteryTempTenthsC = 350))
        assertEquals(4, SessionPowerThermalPolicy.resolveIdleMtThreads(6, isScreenOff = false, thermalStatus = 0, batteryTempTenthsC = 390))
        assertEquals(2, SessionPowerThermalPolicy.resolveIdleMtThreads(6, isScreenOff = false, thermalStatus = 3, batteryTempTenthsC = 350))
        assertEquals(2, SessionPowerThermalPolicy.resolveIdleMtThreads(6, isScreenOff = false, thermalStatus = 0, batteryTempTenthsC = 430))
    }

    @Test
    fun `tablet profile preserves higher moderate cap while honoring L2 preview off and L3 cap`() {
        val tabletProfile = ThermalPolicyProfile(moderateLiveCap = 4, moderateIdleCap = 6)
        val moderateLive = SessionPowerThermalPolicy.evaluate(isScreenOff = false, thermalStatus = 2, configuredMtThreads = 4, profile = tabletProfile)
        assertEquals(ThermalTier.L2_LIGHT_MODERATE, moderateLive.tier)
        assertEquals(4, moderateLive.effectiveMtThreads)
        assertFalse(moderateLive.allowLivePreview)
        assertFalse(moderateLive.pauseLiveMt)

        assertEquals(6, SessionPowerThermalPolicy.resolveIdleMtThreads(6, isScreenOff = false, thermalStatus = 2, profile = tabletProfile))
        assertEquals(2, SessionPowerThermalPolicy.resolveIdleMtThreads(6, isScreenOff = false, thermalStatus = 3, profile = tabletProfile))
    }

    @Test
    fun `pure record guard honors user pause stop and consent loss priorities`() {
        assertTrue(
            ThermalPureRecordGuard.shouldRecordPureAudio(
                tier = ThermalTier.L3_SEVERE,
                isSessionRunning = true,
                isPaused = false,
                needsAudioSourceSelection = false
            )
        )
        assertFalse(
            ThermalPureRecordGuard.shouldRecordPureAudio(
                tier = ThermalTier.L3_SEVERE,
                isSessionRunning = true,
                isPaused = true,
                needsAudioSourceSelection = false
            )
        )
        assertFalse(
            ThermalPureRecordGuard.shouldRecordPureAudio(
                tier = ThermalTier.L3_SEVERE,
                isSessionRunning = true,
                isPaused = false,
                needsAudioSourceSelection = true
            )
        )
        assertFalse(
            ThermalPureRecordGuard.shouldRecordPureAudio(
                tier = ThermalTier.L3_SEVERE,
                isSessionRunning = false,
                isPaused = false,
                needsAudioSourceSelection = false
            )
        )
        assertFalse(ThermalPureRecordGuard.shouldAutoResumeCaptureOnCooldown())
        assertFalse(
            ThermalPureRecordGuard.shouldAllowCatchUp(
                isSessionRunning = true,
                isPaused = true,
                needsAudioSourceSelection = false,
                pauseLiveMt = false
            )
        )
        assertFalse(
            ThermalPureRecordGuard.shouldAllowCatchUp(
                isSessionRunning = true,
                isPaused = false,
                needsAudioSourceSelection = true,
                pauseLiveMt = false
            )
        )
        assertTrue(
            ThermalPureRecordGuard.shouldAllowCatchUp(
                isSessionRunning = true,
                isPaused = false,
                needsAudioSourceSelection = false,
                pauseLiveMt = false
            )
        )
    }
}
