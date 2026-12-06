package com.dkapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppIconCatalogTest {

    @Test
    fun `catalog contains all 7 unique keys and alias suffixes`() {
        assertEquals(7, AppIconCatalog.entries.size)
        assertEquals(
            setOf("MERMAID", "GUARD", "ANDERSEN", "PH_LAMP", "NYHAVN", "SWAN", "VIKING"),
            AppIconCatalog.entries.map { it.key }.toSet()
        )
        assertEquals(7, AppIconCatalog.entries.map { it.aliasRelativeName }.toSet().size)
        assertTrue(AppIconCatalog.entries.all { it.aliasRelativeName.startsWith(".icon.Icon") })
    }

    @Test
    fun `normalizeKey falls back to MERMAID for null or invalid`() {
        assertEquals("MERMAID", AppIconCatalog.normalizeKey(null))
        assertEquals("MERMAID", AppIconCatalog.normalizeKey("unknown"))
        assertEquals("VIKING", AppIconCatalog.normalizeKey("viking"))
        assertEquals("PH_LAMP", AppIconCatalog.normalizeKey(" ph_lamp "))
    }

    @Test
    fun `buildSwitchPlan enables target first then disables remaining 6`() {
        AppIconCatalog.entries.forEach { target ->
            val plan = AppIconCatalog.buildSwitchPlan("com.dkapp", target.key)
            assertEquals(7, plan.size)
            assertTrue("First step must enable target ${target.key}", plan.first().second)
            assertEquals("com.dkapp${target.aliasRelativeName}", plan.first().first)
            plan.drop(1).forEach { (cls, enabled) ->
                assertFalse("Remaining alias $cls must be disabled", enabled)
            }
        }
    }
}
