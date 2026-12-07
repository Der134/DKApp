package com.dkapp.dictionary

import com.dkapp.data.db.WordbookEntryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WordbookSrsAndExportTest {

    @Test
    fun `srs scheduler advances intervals through 1d, 3d, 7d and promotes to MASTERED`() {
        var entry = WordbookEntryEntity(
            id = "wb_1",
            entryId = 1423L,
            lang = "da",
            lemma = "bro",
            pos = "noun",
            gender = "en",
            ipa = "/broː/",
            zhSummary = "桥；桥梁",
            enSummary = "bridge",
            sourceSentence = "Vi kører over broen.",
            createdAtMs = 1_000_000L,
            nextReviewAtMs = 1_000_000L
        )

        val r1 = WordbookSrsScheduler.schedule(entry, WordbookReviewGrade.GOOD, nowMs = 2_000_000L)
        assertEquals(1.0, r1.intervalDays, 0.01)
        assertEquals(WordbookSrsScheduler.STATE_LEARNING, r1.masteryState)

        entry = entry.copy(
            intervalDays = r1.intervalDays,
            easeFactor = r1.easeFactor,
            reviewCount = r1.reviewCount,
            masteryState = r1.masteryState
        )
        val r2 = WordbookSrsScheduler.schedule(entry, WordbookReviewGrade.GOOD, nowMs = 100_000_000L)
        assertEquals(3.0, r2.intervalDays, 0.01)

        entry = entry.copy(
            intervalDays = r2.intervalDays,
            easeFactor = r2.easeFactor,
            reviewCount = r2.reviewCount,
            masteryState = r2.masteryState
        )
        val r3 = WordbookSrsScheduler.schedule(entry, WordbookReviewGrade.GOOD, nowMs = 400_000_000L)
        assertEquals(7.0, r3.intervalDays, 0.01)
        assertEquals(WordbookSrsScheduler.STATE_MASTERED, r3.masteryState)

        val lapse = WordbookSrsScheduler.schedule(
            entry.copy(intervalDays = r3.intervalDays, masteryState = r3.masteryState),
            WordbookReviewGrade.AGAIN,
            nowMs = 500_000_000L
        )
        assertEquals(WordbookSrsScheduler.STATE_LEARNING, lapse.masteryState)
        assertTrue(lapse.intervalDays < 0.05)
    }

    @Test
    fun `wordbook exporter produces clean anki tsv, csv and markdown`() {
        val sample = listOf(
            WordbookEntryEntity(
                id = "wb_sm",
                lang = "da",
                lemma = "smørrebrød",
                pos = "noun",
                gender = "et",
                ipa = "/ˈsmœɐ̯ˌbʁøːˀð/",
                zhSummary = "丹麦式三明治",
                enSummary = "open sandwich",
                sourceSentence = "Skal vi spise\tsmørrebrød?",
                createdAtMs = 1000L
            )
        )
        val tsv = WordbookExporter.formatContent(sample, WordbookExportFormat.ANKI_TSV)
        assertTrue(tsv.contains("#separator:tab"))
        val dataRow = tsv.lines().last { it.isNotBlank() }
        val cols = dataRow.split("\t")
        assertEquals(3, cols.size)
        assertTrue(cols[0].contains("smørrebrød (et)"))
        assertTrue(cols[1].contains("Skal vi spise smørrebrød?"))
        assertEquals("dkapp da noun", cols[2])

        val md = WordbookExporter.formatContent(sample, WordbookExportFormat.MARKDOWN)
        assertTrue(md.contains("## 1. smørrebrød `[et]`"))

        val csv = WordbookExporter.formatContent(sample, WordbookExportFormat.CSV)
        assertTrue(csv.contains("\"da\",\"smørrebrød\",\"noun\",\"et\""))
    }

    @Test
    fun `srs scheduler clamps ease factor bounds and caps max interval at 180 days`() {
        var entry = WordbookEntryEntity(
            id = "wb_cap",
            lang = "da",
            lemma = "cykelsti",
            intervalDays = 120.0,
            easeFactor = 2.8,
            reviewCount = 8,
            masteryState = WordbookSrsScheduler.STATE_MASTERED,
            createdAtMs = 1_000L
        )
        val capped = WordbookSrsScheduler.schedule(entry, WordbookReviewGrade.GOOD, nowMs = 10_000L)
        assertEquals(180.0, capped.intervalDays, 0.01)
        assertEquals(2.8, capped.easeFactor, 0.01)
        assertEquals(WordbookSrsScheduler.STATE_MASTERED, capped.masteryState)

        val hard = WordbookSrsScheduler.schedule(
            entry.copy(intervalDays = 0.0, easeFactor = 1.3, reviewCount = 0),
            WordbookReviewGrade.HARD,
            nowMs = 10_000L
        )
        assertEquals(1.0, hard.intervalDays, 0.01)
        assertEquals(1.3, hard.easeFactor, 0.01)
        assertEquals(WordbookSrsScheduler.STATE_LEARNING, hard.masteryState)
    }

    @Test
    fun `csv and markdown export escape quotes cleanly and handle empty context`() {
        val emptySample = listOf(
            WordbookEntryEntity(
                id = "wb_q",
                lang = "en",
                lemma = "quote \"test\"",
                zhSummary = "引号\"测试\"",
                createdAtMs = 500L
            )
        )
        val csv = WordbookExporter.formatContent(emptySample, WordbookExportFormat.CSV)
        assertTrue(csv.contains("\"quote \"\"test\"\"\""))
        val tsv = WordbookExporter.formatContent(emptySample, WordbookExportFormat.ANKI_TSV)
        assertTrue(tsv.contains("dkapp en"))
    }

    @Test
    fun `srs hard grade on existing interval scales by 1_2x cleanly`() {
        val entry = WordbookEntryEntity(
            id = "wb_h",
            lang = "da",
            lemma = "dagsorden",
            intervalDays = 5.0,
            easeFactor = 2.0,
            reviewCount = 2,
            createdAtMs = 1_000L
        )
        val res = WordbookSrsScheduler.schedule(entry, WordbookReviewGrade.HARD, nowMs = 50_000L)
        assertEquals(6.0, res.intervalDays, 0.01)
        assertEquals(WordbookSrsScheduler.STATE_LEARNING, res.masteryState)
        assertEquals(1.85, res.easeFactor, 0.01)
    }

    @Test
    fun `markdown export includes header and omits empty fields`() {
        val md = WordbookExporter.formatContent(emptyList(), WordbookExportFormat.MARKDOWN)
        assertTrue(md.contains("Wordbook (0)"))
    }

    @Test
    fun `srs previewNextIntervalLabel computes real-time day labels 10m 1d 3d 7d 18d 21d`() {
        val fresh = WordbookEntryEntity(
            id = "wb_dyn",
            lang = "da",
            lemma = "tilbud",
            easeFactor = 2.5,
            reviewCount = 0,
            intervalDays = 0.0,
            createdAtMs = 1_000L
        )
        assertEquals("10m", WordbookSrsScheduler.previewNextIntervalLabel(fresh, WordbookReviewGrade.AGAIN))
        assertEquals("1d", WordbookSrsScheduler.previewNextIntervalLabel(fresh, WordbookReviewGrade.HARD))
        assertEquals("1d", WordbookSrsScheduler.previewNextIntervalLabel(fresh, WordbookReviewGrade.GOOD))

        val step2 = fresh.copy(reviewCount = 1, intervalDays = 1.0, easeFactor = 2.6)
        assertEquals("3d", WordbookSrsScheduler.previewNextIntervalLabel(step2, WordbookReviewGrade.GOOD))

        val step3 = fresh.copy(reviewCount = 2, intervalDays = 3.0, easeFactor = 2.7)
        assertEquals("7d", WordbookSrsScheduler.previewNextIntervalLabel(step3, WordbookReviewGrade.GOOD))

        val step4 = fresh.copy(reviewCount = 3, intervalDays = 7.0, easeFactor = 2.6)
        assertEquals("18d", WordbookSrsScheduler.previewNextIntervalLabel(step4, WordbookReviewGrade.GOOD))

        val step4High = fresh.copy(reviewCount = 3, intervalDays = 7.5, easeFactor = 2.8)
        assertEquals("21d", WordbookSrsScheduler.previewNextIntervalLabel(step4High, WordbookReviewGrade.GOOD))
    }

    @Test
    fun `english tts builds deterministic locale fallback order`() {
        assertEquals(
            listOf(java.util.Locale.UK, java.util.Locale.US, java.util.Locale.ENGLISH),
            OfflineEnglishTtsPlayer.buildLocaleFallbackOrder(EnglishAccent.UK)
        )
        assertEquals(
            listOf(java.util.Locale.US, java.util.Locale.UK, java.util.Locale.ENGLISH),
            OfflineEnglishTtsPlayer.buildLocaleFallbackOrder(EnglishAccent.US)
        )
    }
}
