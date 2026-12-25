package com.dkapp.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class Parakeet110mGuardTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `featureDim is locked to 80 and modelType to nemo_transducer`() {
        assertEquals(80, Parakeet110mFp32AsrEngine.FEATURE_DIM)
        assertEquals(16_000, Parakeet110mFp32AsrEngine.SAMPLE_RATE)
        assertEquals("nemo_transducer", Parakeet110mFp32AsrEngine.MODEL_TYPE)
    }

    @Test
    fun `decoder guard hard rejects all three buggy decoders and accepts both fixed 1-step decoders`() {
        val blocked = listOf(
            Parakeet110mDecoderGuard.BUGGY_FP32_SHA256,
            Parakeet110mDecoderGuard.BUGGY_INT8_SHA256,
            Parakeet110mDecoderGuard.BUGGY_FP16_CTRL_SHA256
        )
        for (bad in blocked) {
            var threw = false
            try {
                Parakeet110mDecoderGuard.verifySha256Digest(bad, "test_bad")
            } catch (_: SecurityException) {
                threw = true
            }
            assertTrue("Expected SecurityException for blacklisted digest $bad", threw)
        }

        // Unknown digest must also be rejected (zero bypass)
        var threwUnknown = false
        try {
            Parakeet110mDecoderGuard.verifySha256Digest("a".repeat(64), "test_unknown")
        } catch (_: SecurityException) {
            threwUnknown = true
        }
        assertTrue("Expected SecurityException for unknown digest", threwUnknown)

        assertEquals(
            Parakeet110mDecoderGuard.FIXED_LOCAL_SHA256,
            Parakeet110mDecoderGuard.verifySha256Digest(
                Parakeet110mDecoderGuard.FIXED_LOCAL_SHA256.uppercase(),
                "local_fixed"
            )
        )
        assertEquals(
            Parakeet110mDecoderGuard.FIXED_R35_COLAB_SHA256,
            Parakeet110mDecoderGuard.verifySha256Digest(
                Parakeet110mDecoderGuard.FIXED_R35_COLAB_SHA256,
                "r35_colab_fixed"
            )
        )
    }

    @Test
    fun `verifyDecoderSha256 computes real file hash and rejects unknown file`() {
        val fake = tempFolder.newFile("decoder.onnx").apply { writeText("not-an-allowlisted-decoder") }
        var threw = false
        try {
            Parakeet110mDecoderGuard.verifyDecoderSha256(fake)
        } catch (_: SecurityException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun `resolveModelFiles strictly selects FP32 names and never picks int8 or fp16`() {
        val int8Only = tempFolder.newFolder("int8_only")
        File(int8Only, "encoder.int8.onnx").writeText("enc8")
        File(int8Only, "decoder.int8.onnx").writeText("dec8")
        File(int8Only, "joiner.int8.onnx").writeText("jn8")
        File(int8Only, "tokens.txt").writeText("<blk> 0")
        assertNull(Parakeet110mFp32AsrEngine.resolveModelFiles(int8Only))

        val fp16Only = tempFolder.newFolder("fp16_only")
        File(fp16Only, "encoder.fp16.onnx").writeText("enc16")
        File(fp16Only, "decoder.fp16.onnx").writeText("dec16")
        File(fp16Only, "joiner.fp16.onnx").writeText("jn16")
        File(fp16Only, "tokens.txt").writeText("<blk> 0")
        assertNull(Parakeet110mFp32AsrEngine.resolveModelFiles(fp16Only))

        val fp32Dir = tempFolder.newFolder("fp32_ok")
        File(fp32Dir, "encoder.onnx").writeText("enc")
        File(fp32Dir, "decoder_1step_fixed.onnx").writeText("dec_fixed")
        File(fp32Dir, "joiner.onnx").writeText("jn")
        File(fp32Dir, "tokens.txt").writeText("<blk> 0")
        val resolvedFallback = Parakeet110mFp32AsrEngine.resolveModelFiles(fp32Dir)
        assertNotNull(resolvedFallback)
        assertEquals("decoder_1step_fixed.onnx", resolvedFallback!!.decoder.name)

        File(fp32Dir, "decoder.onnx").writeText("dec")
        val resolvedPrimary = Parakeet110mFp32AsrEngine.resolveModelFiles(fp32Dir)
        assertNotNull(resolvedPrimary)
        assertEquals("decoder.onnx", resolvedPrimary!!.decoder.name)
    }
}
