package com.dkapp.review

import com.dkapp.data.model.GgufVariant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest

class SessionRefinerStrictEvalTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `strict mode rejects user preference conflict`() {
        val q4File = tempFolder.newFile("hy-mt3-7b-Q4_K_M.gguf").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val q4 = GgufVariant(q4File, "Q4_K_M", 3L)

        val outcome = OfflineSessionRefiner.resolveModelForRefinement(
            variants = listOf(q4),
            preferredQuantPref = "Q8_0",
            deviceDefaultQuant = "Q4_K_M",
            strictEvalQuant = "Q4_K_M"
        )
        assertTrue(outcome is OfflineSessionRefiner.Companion.ModelSelectionOutcome.Failed)
        assertEquals(
            "STRICT_EVAL_PREFERENCE_CONFLICT",
            (outcome as OfflineSessionRefiner.Companion.ModelSelectionOutcome.Failed).code
        )
    }

    @Test
    fun `strict mode fails when exact quant missing even if other quant exists`() {
        val iq2File = tempFolder.newFile("hy-mt3-7b-IQ2_XXS.gguf").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val iq2 = GgufVariant(iq2File, "IQ2", 3L)

        val outcome = OfflineSessionRefiner.resolveModelForRefinement(
            variants = listOf(iq2),
            preferredQuantPref = "AUTO",
            deviceDefaultQuant = "IQ2",
            strictEvalQuant = "Q4_K_M"
        )
        assertTrue(outcome is OfflineSessionRefiner.Companion.ModelSelectionOutcome.Failed)
        assertEquals(
            "STRICT_EVAL_EXACT_MODEL_MISSING",
            (outcome as OfflineSessionRefiner.Companion.ModelSelectionOutcome.Failed).code
        )
    }

    @Test
    fun `strict mode fails on low memory while daily mode falls back to smaller quant`() {
        val q4File = tempFolder.newFile("hy-mt3-7b-Q4_K_M.gguf").apply { writeBytes(ByteArray(10)) }
        val iq2File = tempFolder.newFile("hy-mt3-7b-IQ2_XXS.gguf").apply { writeBytes(ByteArray(10)) }
        val q4 = GgufVariant(q4File, "Q4_K_M", 5_000_000_000L)
        val iq2 = GgufVariant(iq2File, "IQ2", 2_500_000_000L)
        val avail = 4_500_000_000L
        val headroom = 1_500_000_000L

        val strictOutcome = OfflineSessionRefiner.evaluateMemoryGateForRefinement(
            selected = q4,
            allVariants = listOf(q4, iq2),
            availableBytes = avail,
            headroomBytes = headroom,
            strictEvalMode = true
        )
        assertTrue(strictOutcome is OfflineSessionRefiner.Companion.MemoryGateOutcome.Failed)
        assertEquals(
            "STRICT_EVAL_LOW_MEMORY_NO_FALLBACK",
            (strictOutcome as OfflineSessionRefiner.Companion.MemoryGateOutcome.Failed).code
        )

        val dailyOutcome = OfflineSessionRefiner.evaluateMemoryGateForRefinement(
            selected = q4,
            allVariants = listOf(q4, iq2),
            availableBytes = avail,
            headroomBytes = headroom,
            strictEvalMode = false
        )
        assertTrue(dailyOutcome is OfflineSessionRefiner.Companion.MemoryGateOutcome.Proceed)
        val proceed = dailyOutcome as OfflineSessionRefiner.Companion.MemoryGateOutcome.Proceed
        assertEquals("IQ2", proceed.variant.quantizationTag)
        assertEquals("Q4_K_M", proceed.fellBackFromQuant)
    }

    @Test
    fun `strict mode rejects sha mismatch and selects exact match receipt`() {
        val payload = "hy-mt3-7b-q4-bytes".toByteArray()
        val actualSha = sha256Hex(payload)
        val q4File = tempFolder.newFile("hy-mt3-7b-Q4_K_M.gguf").apply { writeBytes(payload) }
        val q4 = GgufVariant(q4File, "Q4_K_M", payload.size.toLong())

        val mismatch = OfflineSessionRefiner.resolveModelForRefinement(
            variants = listOf(q4),
            preferredQuantPref = "AUTO",
            deviceDefaultQuant = "Q4_K_M",
            strictEvalQuant = "Q4_K_M",
            strictEvalExpectedSha256 = "0".repeat(64)
        )
        assertTrue(mismatch is OfflineSessionRefiner.Companion.ModelSelectionOutcome.Failed)
        assertEquals(
            "STRICT_EVAL_SHA256_MISMATCH",
            (mismatch as OfflineSessionRefiner.Companion.ModelSelectionOutcome.Failed).code
        )

        val exact = OfflineSessionRefiner.resolveModelForRefinement(
            variants = listOf(q4),
            preferredQuantPref = "Q4_K_M",
            deviceDefaultQuant = "Q4_K_M",
            strictEvalQuant = "Q4_K_M",
            strictEvalExpectedSha256 = actualSha
        )
        assertTrue(exact is OfflineSessionRefiner.Companion.ModelSelectionOutcome.Selected)
        val selected = (exact as OfflineSessionRefiner.Companion.ModelSelectionOutcome.Selected).variant
        val receipt = LoadedRefineModelReceipt(
            file = selected.file,
            fileName = selected.file.name,
            quantTag = selected.quantizationTag,
            sizeBytes = selected.sizeBytes,
            sha256 = actualSha
        )
        assertEquals(q4File.name, receipt.fileName)
        assertEquals("Q4_K_M", receipt.quantTag)
        assertEquals(actualSha, receipt.sha256)
        assertNull(receipt.fellBackFromQuant)
    }
}
