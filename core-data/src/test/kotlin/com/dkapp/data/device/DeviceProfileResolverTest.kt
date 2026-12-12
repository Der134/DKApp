package com.dkapp.data.device

import com.dkapp.data.model.GgufVariant
import com.dkapp.data.model.ModelRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DeviceProfileResolverTest {

    @Test
    fun `resolves Xiaomi Pad 7S Pro XRING O1 tablet profile`() {
        val profile = DeviceProfileResolver.resolve(
            DeviceHardwareSnapshot(
                model = "25053RP5CC",
                manufacturer = "Xiaomi",
                socModel = "O1",
                smallestScreenWidthDp = 854,
                hasEarpiece = false,
                cpuCoreCount = 10
            )
        )
        assertEquals(DeviceFormFactor.TABLET, profile.formFactor)
        assertEquals(OemRomFamily.HYPEROS, profile.oemRom)
        assertTrue(profile.isXringO1)
        assertFalse(profile.hasEarpiece)
        assertEquals(350L, profile.speakerEchoGuardMs)
        assertEquals(300_000L, profile.embeddingIdleUnloadMs)
        assertEquals(240_000L, profile.ocrIdleUnloadMs)
        assertEquals(6, profile.maxAuxiliaryThreads)
        assertEquals(4, profile.thermalModerateLiveMtThreads)
        assertEquals(6, profile.thermalModerateIdleMtThreads)
    }

    @Test
    fun `resolves OPPO Find X9 Ultra phone profile`() {
        val profile = DeviceProfileResolver.resolve(
            DeviceHardwareSnapshot(
                model = "OPPO Find X9 Ultra",
                manufacturer = "OPPO",
                socModel = "SM8850",
                smallestScreenWidthDp = 411,
                hasEarpiece = true,
                cpuCoreCount = 8
            )
        )
        assertEquals(DeviceFormFactor.PHONE, profile.formFactor)
        assertEquals(OemRomFamily.COLOROS, profile.oemRom)
        assertFalse(profile.isXringO1)
        assertTrue(profile.hasEarpiece)
        assertEquals(250L, profile.speakerEchoGuardMs)
        assertEquals(180_000L, profile.embeddingIdleUnloadMs)
        assertEquals(120_000L, profile.ocrIdleUnloadMs)
        assertEquals(6, profile.maxAuxiliaryThreads)
        assertEquals(3, profile.thermalModerateLiveMtThreads)
        assertEquals(4, profile.thermalModerateIdleMtThreads)
    }

    @Test
    fun `parses MemAvailable kB from proc meminfo`() {
        val sample = """
            MemTotal:       15958736 kB
            MemFree:          865420 kB
            MemAvailable:    6291980 kB
            Buffers:            3832 kB
        """.trimIndent()
        assertEquals(6291980L, SystemMemoryProbe.parseMemAvailableKb(sample))
        assertNull(SystemMemoryProbe.parseMemAvailableKb("MemTotal: 100 kB"))
    }

    @Test
    fun `7B variant sorting and preference resolution supports Q6_K and Q8_0`() {
        val vQ8 = GgufVariant(File("Hy-MT3-7B-Q8_0.gguf"), "Q8_0", 8_000_000_000L)
        val vQ6 = GgufVariant(File("Hy-MT3-7B-Q6_K.gguf"), "Q6_K", 6_500_000_000L)
        val vQ4 = GgufVariant(File("Hy-MT3-7B-Q4_K_M.gguf"), "Q4_K_M", 5_145_531_232L)
        val sorted = ModelRegistry.sortRefine7bVariants(listOf(vQ8, vQ4, vQ6))

        assertEquals(listOf("Q4_K_M", "Q6_K", "Q8_0"), sorted.map { it.quantizationTag })
        assertEquals("Q4_K_M", ModelRegistry.pickPreferredRefine7bGguf(sorted, null)?.quantizationTag)
        assertEquals("Q4_K_M", ModelRegistry.pickPreferredRefine7bGguf(sorted, "AUTO")?.quantizationTag)
        assertEquals("Q8_0", ModelRegistry.pickPreferredRefine7bGguf(sorted, "Q8_0")?.quantizationTag)
        assertEquals("Q6_K", ModelRegistry.pickPreferredRefine7bGguf(sorted, "Q6_K")?.quantizationTag)
    }
}
