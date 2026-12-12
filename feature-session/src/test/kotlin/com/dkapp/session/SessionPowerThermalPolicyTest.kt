package com.dkapp.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionPowerThermalPolicyTest {

    @Test
    fun `screen on normal thermal keeps live preview and configured threads`() {
        val dec = SessionPowerThermalPolicy.evaluate(
            isScreenOff = false,
            thermalStatus = 0,
            configuredMtThreads = 4
        )
        assertTrue(dec.allowLivePreview)
        assertEquals(4, dec.effectiveMtThreads)
        assertFalse(dec.pauseLiveMt)
    }

    @Test
    fun `screen off disables live preview and throttles mt to 2 threads`() {
        val dec = SessionPowerThermalPolicy.evaluate(
            isScreenOff = true,
            thermalStatus = 0,
            configuredMtThreads = 4
        )
        assertFalse(dec.allowLivePreview)
        assertEquals(2, dec.effectiveMtThreads)
        assertFalse(dec.pauseLiveMt)
    }

    @Test
    fun `severe thermal pauses live mt while keeping audio and pending queue`() {
        val dec = SessionPowerThermalPolicy.evaluate(
            isScreenOff = false,
            thermalStatus = SessionPowerThermalPolicy.THERMAL_STATUS_SEVERE,
            configuredMtThreads = 4
        )
        assertFalse(dec.allowLivePreview)
        assertEquals(2, dec.effectiveMtThreads)
        assertTrue(dec.pauseLiveMt)
    }

    @Test
    fun `cooling down from severe resumes mt while respecting screen off`() {
        val offAfterCool = SessionPowerThermalPolicy.evaluate(
            isScreenOff = true,
            thermalStatus = 1,
            configuredMtThreads = 3
        )
        assertFalse(offAfterCool.pauseLiveMt)
        assertFalse(offAfterCool.allowLivePreview)
        assertEquals(2, offAfterCool.effectiveMtThreads)

        val onAfterCool = SessionPowerThermalPolicy.evaluate(
            isScreenOff = false,
            thermalStatus = 1,
            configuredMtThreads = 3
        )
        assertFalse(onAfterCool.pauseLiveMt)
        assertTrue(onAfterCool.allowLivePreview)
        assertEquals(3, onAfterCool.effectiveMtThreads)
    }

    @Test
    fun `moderate thermal softens to 3 threads and idle tier unlocks up to 8`() {
        val moderate = SessionPowerThermalPolicy.evaluate(
            isScreenOff = false,
            thermalStatus = SessionPowerThermalPolicy.THERMAL_STATUS_MODERATE,
            configuredMtThreads = 4
        )
        assertTrue(moderate.allowLivePreview)
        assertFalse(moderate.pauseLiveMt)
        assertEquals(3, moderate.effectiveMtThreads)

        assertEquals(8, SessionPowerThermalPolicy.resolveIdleMtThreads(10, isScreenOff = false, thermalStatus = 0))
        assertEquals(6, SessionPowerThermalPolicy.resolveIdleMtThreads(6, isScreenOff = false, thermalStatus = 0))
        assertEquals(4, SessionPowerThermalPolicy.resolveIdleMtThreads(6, isScreenOff = false, thermalStatus = 3))
        assertEquals(2, SessionPowerThermalPolicy.resolveIdleMtThreads(6, isScreenOff = false, thermalStatus = 4))
    }

    @Test
    fun `tablet thermal profile preserves higher moderate headroom while honoring severe cap`() {
        val tabletProfile = ThermalPolicyProfile(moderateLiveCap = 4, moderateIdleCap = 6)
        val moderateLive = SessionPowerThermalPolicy.evaluate(
            isScreenOff = false,
            thermalStatus = SessionPowerThermalPolicy.THERMAL_STATUS_MODERATE,
            configuredMtThreads = 4,
            profile = tabletProfile
        )
        assertEquals(4, moderateLive.effectiveMtThreads)
        assertFalse(moderateLive.pauseLiveMt)

        assertEquals(
            6,
            SessionPowerThermalPolicy.resolveIdleMtThreads(
                configuredIdleThreads = 6,
                isScreenOff = false,
                thermalStatus = SessionPowerThermalPolicy.THERMAL_STATUS_MODERATE,
                profile = tabletProfile
            )
        )
        assertEquals(
            2,
            SessionPowerThermalPolicy.resolveIdleMtThreads(
                configuredIdleThreads = 6,
                isScreenOff = false,
                thermalStatus = SessionPowerThermalPolicy.THERMAL_STATUS_SEVERE,
                profile = tabletProfile
            )
        )
    }
}
