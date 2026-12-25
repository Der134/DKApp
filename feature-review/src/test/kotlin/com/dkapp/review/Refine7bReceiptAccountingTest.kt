package com.dkapp.review

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Refine7bReceiptAccountingTest {

    @Test
    fun `never backfills blank refined translation and classifies item statuses accurately`() {
        val refined = Refine7bReceiptAccounting.evaluateItem(
            refinedTranslationRaw = "  价格是 94 克朗。  ",
            sourceText = "Prisen er 94 kr.",
            sourceLang = "da",
            targetLang = "zh"
        )
        assertTrue(refined.isRefined)
        assertEquals("价格是 94 克朗。", refined.refinedTranslation)
        assertEquals("REFINED", refined.itemStatus)
        assertNull(refined.incompleteReason)

        val review = Refine7bReceiptAccounting.evaluateItem(
            refinedTranslationRaw = "   ",
            sourceText = "Prisen er 94 kr.",
            sourceLang = "da",
            targetLang = "zh",
            hadReviewOnly = true
        )
        assertFalse(review.isRefined)
        assertEquals("", review.refinedTranslation)
        assertEquals("REVIEW_REQUIRED", review.itemStatus)
        assertEquals("REVIEW_REQUIRED", review.incompleteReason)

        val skippedEmpty = Refine7bReceiptAccounting.evaluateItem(
            refinedTranslationRaw = null,
            sourceText = "   ",
            sourceLang = "da",
            targetLang = "zh"
        )
        assertFalse(skippedEmpty.isRefined)
        assertEquals("", skippedEmpty.refinedTranslation)
        assertEquals("SKIPPED", skippedEmpty.itemStatus)
        assertEquals("EMPTY_SOURCE", skippedEmpty.incompleteReason)

        val skippedSameLang = Refine7bReceiptAccounting.evaluateItem(
            refinedTranslationRaw = "",
            sourceText = "Hello",
            sourceLang = "en",
            targetLang = "en"
        )
        assertFalse(skippedSameLang.isRefined)
        assertEquals("", skippedSameLang.refinedTranslation)
        assertEquals("SKIPPED", skippedSameLang.itemStatus)
        assertEquals("SAME_LANGUAGE", skippedSameLang.incompleteReason)

        val failed = Refine7bReceiptAccounting.evaluateItem(
            refinedTranslationRaw = null,
            sourceText = "Prisen er 94 kr.",
            sourceLang = "da",
            targetLang = "zh",
            hadReviewOnly = false
        )
        assertFalse(failed.isRefined)
        assertEquals("", failed.refinedTranslation)
        assertEquals("FAILED", failed.itemStatus)
        assertEquals("NOT_REFINED", failed.incompleteReason)
    }

    @Test
    fun `computeSummary returns PASS only for complete zero-failure runs`() {
        assertEquals(
            "PASS",
            Refine7bReceiptAccounting.computeSummary(
                totalItems = 4,
                refinedCount = 4,
                writtenCount = 4,
                reviewCount = 0,
                skippedCount = 0,
                failedCount = 0
            ).status
        )
        assertEquals(
            "INCOMPLETE",
            Refine7bReceiptAccounting.computeSummary(
                totalItems = 4,
                refinedCount = 3,
                writtenCount = 3,
                reviewCount = 1,
                skippedCount = 0,
                failedCount = 0
            ).status
        )
        assertEquals(
            "INCOMPLETE",
            Refine7bReceiptAccounting.computeSummary(
                totalItems = 4,
                refinedCount = 3,
                writtenCount = 4,
                reviewCount = 0,
                skippedCount = 0,
                failedCount = 0
            ).status
        )
        assertEquals(
            "INCOMPLETE",
            Refine7bReceiptAccounting.computeSummary(
                totalItems = 4,
                refinedCount = 4,
                writtenCount = 4,
                reviewCount = 0,
                skippedCount = 0,
                failedCount = 1
            ).status
        )
        assertEquals(
            "FAIL",
            Refine7bReceiptAccounting.computeSummary(
                totalItems = 4,
                refinedCount = 0,
                writtenCount = 0,
                reviewCount = 2,
                skippedCount = 1,
                failedCount = 1
            ).status
        )
    }
}
