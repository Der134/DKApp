package com.dkapp.mt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GemmaEmbeddingPromptAndQuantTest {

    @Test
    fun `formatQueryPrompt and formatDocumentPrompt enforce official asymmetric templates`() {
        assertEquals(
            "task: search result | query: 退瓶子押金",
            GemmaEmbeddingEngine.formatQueryPrompt("  退瓶子押金  ")
        )
        assertEquals(
            "title: Aarhus 车站 | text: Vi mødes ved banegården",
            GemmaEmbeddingEngine.formatDocumentPrompt("  Aarhus 车站 ", " Vi mødes ved banegården ")
        )
        assertEquals(
            "title: none | text: pant",
            GemmaEmbeddingEngine.formatDocumentPrompt("   ", "pant")
        )
    }

    @Test
    fun `quantizeUnitVecToInt8 clamps symmetrically to minus 127 through plus 127`() {
        val input = floatArrayOf(1.5f, 1.0f, 0.504f, 0.0f, -0.504f, -1.0f, -2.0f)
        val quant = GemmaEmbeddingEngine.quantizeUnitVecToInt8(input)
        assertArrayEquals(
            byteArrayOf(127, 127, 64, 0, -64, -127, -127),
            quant
        )
        assertEquals(1.0f, GemmaEmbeddingEngine.cosineInt8(quant, quant), 0.0001f)
        val orth = byteArrayOf(0, 0, 0, 127, 0, 0, 0)
        assertTrue(GemmaEmbeddingEngine.cosineInt8(quant, orth) == 0.0f)
    }
}
