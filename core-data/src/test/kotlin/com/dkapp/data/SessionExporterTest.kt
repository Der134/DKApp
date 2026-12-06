package com.dkapp.data

import com.dkapp.data.db.PinnedEntityRecord
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SessionModes
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.export.SessionExporter
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionExporterTest {

    @Test
    fun `renders markdown with pinned summary table and bilingual srt timestamps`() {
        val session = SessionEntity(
            id = "s1",
            mode = SessionModes.MEETING,
            audioSource = "MIC",
            title = "项目评审会",
            createdAt = 1_765_000_000_000L,
            durationMs = 125_000L
        )
        val speakers = listOf(
            SpeakerEntity("s1", "A", "Lars", "#0284C7", isUserLocked = true),
            SpeakerEntity("s1", "B", "说话人 B", "#059669", isUserLocked = false)
        )
        val utts = listOf(
            UtteranceEntity(
                id = "u1",
                sessionId = "s1",
                seqIndex = 1,
                startMs = 5_250L,
                endMs = 9_100L,
                speakerClusterId = "A",
                danishRaw = "Vi mødes kl. halv fire i uge 42.",
                danishCorrected = "Vi mødes kl. halv fire i uge 42.",
                chineseTranslation = "我们第42周三点半见面。",
                isKeywordAlerted = true
            )
        )
        val pinned = listOf(
            PinnedEntityRecord("p1", "s1", "u1", "WEEK_UGE", "uge 42", "uge 42 (10/12–10/18)"),
            PinnedEntityRecord("p2", "s1", "u1", "AMOUNT", "94 kr", "94 kr", "≈ ¥98.70")
        )

        val md = SessionExporter.renderMarkdown(session, utts, speakers, pinned)
        assertTrue(md.contains("# 项目评审会"))
        assertTrue(md.contains("uge 42 (10/12–10/18)"))
        assertTrue(md.contains("[00:05 – 00:09] Lars [关键词提醒]"))
        assertTrue(md.contains("我们第42周三点半见面。"))

        val srt = SessionExporter.renderSrt(utts, speakers)
        assertTrue(srt.contains("00:00:05,250 --> 00:00:09,100"))
        assertTrue(srt.contains("[Lars] Vi mødes kl. halv fire i uge 42."))

        val txt = SessionExporter.renderPlainText(session, utts, speakers)
        assertTrue(txt.contains("[00:05] Lars"))
    }

    @Test
    fun `renders refined 7b translation over initial 1_8b output with trilingual headers`() {
        val session = SessionEntity(
            id = "s2",
            mode = SessionModes.DAILY,
            audioSource = "MIC",
            title = "双语精校记录",
            createdAt = 1_765_000_000_000L,
            durationMs = 20_000L,
            sourceLang = "zh_en",
            targetLang = "en",
            isRefinedBy7b = true
        )
        val utts = listOf(
            UtteranceEntity(
                id = "u2",
                sessionId = "s2",
                seqIndex = 1,
                startMs = 0L,
                endMs = 2500L,
                danishRaw = "这个需求明天上线",
                danishCorrected = "这个需求明天上线",
                chineseTranslation = "This requirement goes online tomorrow.",
                refinedTranslation = "This feature is scheduled to launch tomorrow."
            )
        )

        val md = SessionExporter.renderMarkdown(session, utts, emptyList(), emptyList())
        assertTrue(md.contains("ZH/EN → EN"))
        assertTrue(md.contains("Hy-MT3-7B 已精校"))
        assertTrue(md.contains("- **ZH/EN**: 这个需求明天上线"))
        assertTrue(md.contains("- **EN**: This feature is scheduled to launch tomorrow."))
        assertTrue(md.contains("1.8B 初译"))

        val srt = SessionExporter.renderSrt(utts, emptyList())
        assertTrue(srt.contains("This feature is scheduled to launch tomorrow."))
    }
}
