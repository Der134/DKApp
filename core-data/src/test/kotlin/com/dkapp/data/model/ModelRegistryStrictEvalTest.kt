package com.dkapp.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class ModelRegistryStrictEvalTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createGguf(name: String, content: String): Pair<GgufVariant, String> {
        val file = tempFolder.newFile(name).apply { writeText(content, Charsets.UTF_8) }
        val sha = sha256(file)
        return GgufVariant(file, ModelRegistry.inferQuantizationTag(name), file.length()) to sha
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(file.readBytes())
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `pickExactGguf never falls back across quantizations`() {
        val (q8Only, _) = createGguf("Hy-MT3-1.8B-DKApp-Q8_0.gguf", "q8-weights")
        val (q4Only, _) = createGguf("Hy-MT3-1.8B-DKApp-Q4_K_M.gguf", "q4-weights")

        // Q8-only + request Q4_K_M -> null
        assertNull(ModelRegistry.pickExactGguf(listOf(q8Only), "Q4_K_M"))
        // Q4-only + request Q8_0 -> null
        assertNull(ModelRegistry.pickExactGguf(listOf(q4Only), "Q8_0"))
        // Exact match -> returns it
        assertEquals(q8Only, ModelRegistry.pickExactGguf(listOf(q8Only), "Q8_0"))
        assertEquals(q4Only, ModelRegistry.pickExactGguf(listOf(q4Only), "q4_k_m"))

        // Daily pickPreferredGguf still falls back as before
        assertEquals(q8Only, ModelRegistry.pickPreferredGguf(listOf(q8Only), "Q4_K_M"))
        assertEquals(q4Only, ModelRegistry.pickPreferredGguf(listOf(q4Only), "Q8_0"))
    }

    @Test
    fun `pickExactGguf throws on duplicate quant files without pinning SHA`() {
        val (q8a, shaA) = createGguf("Hy-MT3-1.8B-DKApp-Q8_0.gguf", "q8-a")
        val (q8b, shaB) = createGguf("Hy-MT3-1.8B-Custom-Q8_0.gguf", "q8-b")

        val ex = runCatching {
            ModelRegistry.pickExactGguf(listOf(q8a, q8b), "Q8_0")
        }.exceptionOrNull()
        assertTrue("Expected IllegalStateException for ambiguous Q8 files, got $ex", ex is IllegalStateException)
        assertTrue(ex?.message?.contains("Ambiguous GGUF files for quant=Q8_0") == true)

        // Pinning with SHA-256 disambiguates uniquely
        assertEquals(q8b, ModelRegistry.pickExactGguf(listOf(q8a, q8b), "Q8_0", expectedSha256 = shaB.uppercase()))
        assertEquals(q8a, ModelRegistry.pickExactGguf(listOf(q8a, q8b), "Q8_0", expectedSha256 = shaA))
    }

    @Test
    fun `pickExactGguf throws on SHA mismatch and blank quant`() {
        val (q8, _) = createGguf("Hy-MT3-1.8B-DKApp-Q8_0.gguf", "q8-weights")
        val mismatchEx = runCatching {
            ModelRegistry.pickExactGguf(listOf(q8), "Q8_0", expectedSha256 = "0".repeat(64))
        }.exceptionOrNull()
        assertTrue("Expected IllegalStateException on SHA mismatch, got $mismatchEx", mismatchEx is IllegalStateException)

        val blankEx = runCatching {
            ModelRegistry.pickExactGguf(listOf(q8), "   ")
        }.exceptionOrNull()
        assertTrue("Expected IllegalArgumentException on blank quant, got $blankEx", blankEx is IllegalArgumentException)
    }

    @Test
    fun `pickExactRefine7bGguf enforces strict quant matching without fallback`() {
        val (rQ8, shaQ8) = createGguf("Hy-MT3-7B-Q8_0.gguf", "7b-q8")
        assertNull(ModelRegistry.pickExactRefine7bGguf(listOf(rQ8), "Q4_K_M"))
        assertNotNull(ModelRegistry.pickExactRefine7bGguf(listOf(rQ8), "Q8_0", expectedSha256 = shaQ8))
    }
}
