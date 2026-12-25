package com.dkapp.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest

class ModelRegistrySecurityAndSelectionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `sanitizeAndResolveChild blocks traversal and unsafe names`() {
        val slot = tempFolder.newFolder("slot_test")
        assertNull(ModelRegistry.sanitizeAndResolveChild(slot, "../evil.gguf"))
        assertNull(ModelRegistry.sanitizeAndResolveChild(slot, ".."))
        assertNull(ModelRegistry.sanitizeAndResolveChild(slot, "."))
        assertNull(ModelRegistry.sanitizeAndResolveChild(slot, "a/b.gguf"))
        assertNull(ModelRegistry.sanitizeAndResolveChild(slot, "a\\b.gguf"))
        assertNull(ModelRegistry.sanitizeAndResolveChild(slot, "bad\u0000.gguf"))

        val valid = ModelRegistry.sanitizeAndResolveChild(slot, "Hy-MT3-1.8B-DKApp-Q8_0.gguf")
        assertNotNull(valid)
        assertEquals("Hy-MT3-1.8B-DKApp-Q8_0.gguf", valid!!.name)
    }

    @Test
    fun `atomicWriteStream verifies SHA-256 and leaves existing file intact on mismatch`() {
        val dir = tempFolder.newFolder("atomic_test")
        val target = File(dir, "model.bin").apply { writeText("original") }
        val payload = "new-content".toByteArray()
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it) }

        var failed = false
        try {
            ModelRegistry.atomicWriteStream(
                ByteArrayInputStream(payload),
                target,
                expectedSha256 = "0".repeat(64)
            )
        } catch (_: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals("original", target.readText())
        assertFalse(File(dir, "model.bin.tmp").exists())

        val ok = ModelRegistry.atomicWriteStream(
            ByteArrayInputStream(payload),
            target,
            expectedSha256 = expectedSha
        )
        assertTrue(ok)
        assertEquals("new-content", target.readText())
    }

    @Test
    fun `selectOcrMmproj distinguishes bf16 from f16 and prefers Q8_0 across dirs`() {
        val ext = tempFolder.newFolder("ext_ocr")
        val inner = tempFolder.newFolder("inner_ocr")
        val extBf16 = File(ext, "Xiaomi-OCR-0.mmproj-bf16.gguf").apply { writeBytes(ByteArray(2048)) }
        val innerQ8 = File(inner, "Xiaomi-OCR-0.mmproj-q8_0.gguf").apply { writeBytes(ByteArray(2048)) }
        val sameF16 = File(ext, "Xiaomi-OCR-0.mmproj-f16.gguf").apply { writeBytes(ByteArray(2048)) }

        assertEquals(0, ModelRegistry.ocrMmprojRank("Xiaomi-OCR-0.mmproj-q8_0.gguf"))
        assertEquals(1, ModelRegistry.ocrMmprojRank("Xiaomi-OCR-0.mmproj-f16.gguf"))
        assertEquals(2, ModelRegistry.ocrMmprojRank("Xiaomi-OCR-0.mmproj-bf16.gguf"))

        assertEquals(innerQ8, ModelRegistry.selectOcrMmproj(listOf(extBf16, innerQ8)))
        assertEquals(sameF16, ModelRegistry.selectOcrMmproj(listOf(extBf16, sameF16)))
    }

    @Test
    fun `detectGgufAmbiguities flags multiple DKApp files of same quant without deleting`() {
        val dir = tempFolder.newFolder("gguf_amb")
        val a = GgufVariant(File(dir, "Hy-MT3-1.8B-DKApp-Q8_0.gguf"), "Q8_0", 10L)
        val b = GgufVariant(File(dir, "Hy-MT3-1.8B-DKApp-v2-Q8_0.gguf"), "Q8_0", 10L)
        val c = GgufVariant(File(dir, "Hy-MT3-1.8B-DKApp-Q4_K_M.gguf"), "Q4_K_M", 10L)

        val warnings = ModelRegistry.detectGgufAmbiguities(listOf(b, a, c))
        assertEquals(1, warnings.size)
        assertTrue(warnings.first().contains("Q8_0"))
        val sorted = ModelRegistry.sortGgufVariants(listOf(b, a, c))
        assertEquals("Hy-MT3-1.8B-DKApp-Q8_0.gguf", sorted.first().file.name)
    }

    @Test
    fun `expectedAssetSha256 scopes tokens txt by ModelSlot to prevent P11 and 110M collision`() {
        val p11Tokens = ModelRegistry.expectedAssetSha256(ModelSlot.ASR, "tokens.txt")
        val da110mTokens = ModelRegistry.expectedAssetSha256(ModelSlot.ASR_PARAKEET_110M_FP32, "tokens.txt")
        val xasrTokens = ModelRegistry.expectedAssetSha256(ModelSlot.ASR_XASR, "tokens.txt")
        val ttsTokens = ModelRegistry.expectedAssetSha256(ModelSlot.TTS, "tokens.txt")

        assertEquals("d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d", p11Tokens)
        assertEquals("f6240fdbb496236106174a08b086a1a59a209aea50c5468b5233f0da9e62780b", da110mTokens)
        assertNull(xasrTokens)
        assertNull(ttsTokens)
        assertEquals(
            "ef1c039c429cff4ddfec82aafd893a72c53f0a6a5d9ced6ad2e338a5d6549e69",
            ModelRegistry.expectedAssetSha256(ModelSlot.ASR_PARAKEET_110M_FP32, "decoder.onnx")
        )
        assertEquals(
            "08c52d4a6305785792575fe5503a2773c11f55c68b1f5d01c498bde5ff58d7b7",
            ModelRegistry.expectedAssetSha256(ModelSlot.ASR_PARAKEET_110M_FP32, "encoder.onnx")
        )
        assertFalse(ModelSlot.ASR_PARAKEET_110M_FP32.requiredForCore)
    }
}
