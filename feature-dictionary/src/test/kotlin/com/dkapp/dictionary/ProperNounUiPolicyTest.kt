package com.dkapp.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProperNounUiPolicyTest {

    @Test
    fun `shouldPinAboveCommonEntry pins capitalized and ALL-CAPS queries while keeping lowercase common words first`() {
        assertTrue(ProperNounUiPolicy.shouldPinAboveCommonEntry("Netto"))
        assertTrue(ProperNounUiPolicy.shouldPinAboveCommonEntry("REMA 1000"))
        assertTrue(ProperNounUiPolicy.shouldPinAboveCommonEntry("Øresunds"))
        assertTrue(ProperNounUiPolicy.shouldPinAboveCommonEntry("  Fakta  "))

        assertFalse(ProperNounUiPolicy.shouldPinAboveCommonEntry("netto"))
        assertFalse(ProperNounUiPolicy.shouldPinAboveCommonEntry("fakta"))
        assertFalse(ProperNounUiPolicy.shouldPinAboveCommonEntry("1000"))
        assertFalse(ProperNounUiPolicy.shouldPinAboveCommonEntry(""))
    }

    @Test
    fun `formatLicenseBadge preserves license label and defaults empty to CC0`() {
        assertEquals("Wikidata·CC0", ProperNounUiPolicy.formatLicenseBadge("Wikidata·CC0"))
        assertEquals("OFF·ODbL", ProperNounUiPolicy.formatLicenseBadge("OFF·ODbL"))
        assertEquals("CC0", ProperNounUiPolicy.formatLicenseBadge("  "))
    }
}
