package com.dkapp.data

import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.model.GgufVariant
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.prefs.AppPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.File

class CoreDataModelsTest {

    @Test
    fun `utterance entity equality compares embeddingBlob by content`() {
        val u1 = UtteranceEntity(
            id = "u1",
            sessionId = "s1",
            seqIndex = 1,
            startMs = 0L,
            endMs = 1500L,
            danishRaw = "halv fire",
            danishCorrected = "halv fire",
            embeddingBlob = byteArrayOf(1, 2, 3, 4)
        )
        val u2 = u1.copy(embeddingBlob = byteArrayOf(1, 2, 3, 4))
        val u3 = u1.copy(embeddingBlob = byteArrayOf(1, 2, 3, 5))

        assertEquals(u1, u2)
        assertEquals(u1.hashCode(), u2.hashCode())
        assertNotEquals(u1, u3)
    }

    @Test
    fun `gguf variant sorting prioritizes DKApp distilled weights and supports IQ4_XS`() {
        val legacyQ8 = GgufVariant(File("Hy-MT3-1.8B-Q8_0.gguf"), ModelRegistry.inferQuantizationTag("Hy-MT3-1.8B-Q8_0.gguf"), 100L)
        val dkappQ8 = GgufVariant(File("Hy-MT3-1.8B-DKApp-Q8_0.gguf"), ModelRegistry.inferQuantizationTag("Hy-MT3-1.8B-DKApp-Q8_0.gguf"), 100L)
        val legacyQ4 = GgufVariant(File("Hy-MT3-1.8B-Q4_K_M.gguf"), ModelRegistry.inferQuantizationTag("Hy-MT3-1.8B-Q4_K_M.gguf"), 100L)
        val dkappQ4 = GgufVariant(File("Hy-MT3-1.8B-DKApp-Q4_K_M.gguf"), ModelRegistry.inferQuantizationTag("Hy-MT3-1.8B-DKApp-Q4_K_M.gguf"), 100L)
        val dkappIq4Nl = GgufVariant(File("Hy-MT3-1.8B-DKApp-IQ4_NL.gguf"), ModelRegistry.inferQuantizationTag("Hy-MT3-1.8B-DKApp-IQ4_NL.gguf"), 100L)
        val dkappIq4 = GgufVariant(File("Hy-MT3-1.8B-DKApp-IQ4_XS.gguf"), ModelRegistry.inferQuantizationTag("Hy-MT3-1.8B-DKApp-IQ4_XS.gguf"), 100L)

        assertEquals("IQ4_NL", dkappIq4Nl.quantizationTag)
        assertEquals("IQ4_XS", dkappIq4.quantizationTag)
        val sorted = ModelRegistry.sortGgufVariants(listOf(legacyQ4, dkappIq4, dkappIq4Nl, legacyQ8, dkappQ8, dkappQ4))
        assertEquals(
            listOf(
                "Hy-MT3-1.8B-DKApp-Q8_0.gguf",
                "Hy-MT3-1.8B-Q8_0.gguf",
                "Hy-MT3-1.8B-DKApp-Q4_K_M.gguf",
                "Hy-MT3-1.8B-Q4_K_M.gguf",
                "Hy-MT3-1.8B-DKApp-IQ4_NL.gguf",
                "Hy-MT3-1.8B-DKApp-IQ4_XS.gguf"
            ),
            sorted.map { it.file.name }
        )
        assertEquals("Hy-MT3-1.8B-DKApp-Q4_K_M.gguf", ModelRegistry.pickPreferredGguf(sorted, "Q4_K_M")?.file?.name)
        assertEquals("Hy-MT3-1.8B-DKApp-IQ4_NL.gguf", ModelRegistry.pickPreferredGguf(sorted, "IQ4_NL")?.file?.name)
        assertEquals("Hy-MT3-1.8B-DKApp-IQ4_XS.gguf", ModelRegistry.pickPreferredGguf(sorted, "IQ4_XS")?.file?.name)
        assertEquals("Q8_0", AppPreferences.normalizeMtQuant(null))
        assertEquals("Q4_K_M", AppPreferences.normalizeMtQuant("q4_k_m"))
        assertEquals("IQ4_NL", AppPreferences.normalizeMtQuant("iq4_nl"))
        assertEquals("IQ4_XS", AppPreferences.normalizeMtQuant("iq4_xs"))
        assertEquals("Q8_0", AppPreferences.normalizeMtQuant("unknown"))
    }
}
