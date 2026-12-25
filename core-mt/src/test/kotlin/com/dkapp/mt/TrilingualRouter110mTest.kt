package com.dkapp.mt

import org.junit.Assert.assertEquals
import org.junit.Test

class TrilingualRouter110mTest {

    @Test
    fun `resolveAsrKind preserves P11 default and routes to 110M FP32 only when selected and ready`() {
        // Legacy 4-arg call stays P11
        assertEquals(
            ActiveAsrKind.PIANISSIMO_DA,
            TrilingualLanguageRouter.resolveAsrKind(SpokenLanguage.DA, "XASR", hasXAsr = true, hasSenseVoice = true)
        )
        // Explicit 110M preference without model falls back to P11
        assertEquals(
            ActiveAsrKind.PIANISSIMO_DA,
            TrilingualLanguageRouter.resolveAsrKind(
                SpokenLanguage.DA,
                "XASR",
                hasXAsr = true,
                hasSenseVoice = true,
                preferredDa = "PARAKEET_110M_FP32",
                hasParakeet110m = false
            )
        )
        // Explicit 110M preference with model routes to PARAKEET_110M_DA_FP32
        assertEquals(
            ActiveAsrKind.PARAKEET_110M_DA_FP32,
            TrilingualLanguageRouter.resolveAsrKind(
                SpokenLanguage.DA,
                "XASR",
                hasXAsr = true,
                hasSenseVoice = true,
                preferredDa = "PARAKEET_110M_FP32",
                hasParakeet110m = true
            )
        )
        // Non-Danish routes unaffected
        assertEquals(
            ActiveAsrKind.XASR_ZH_EN,
            TrilingualLanguageRouter.resolveAsrKind(
                SpokenLanguage.ZH_EN_AUTO,
                "XASR",
                hasXAsr = true,
                hasSenseVoice = true,
                preferredDa = "PARAKEET_110M_FP32",
                hasParakeet110m = true
            )
        )
    }
}
