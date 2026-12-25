package com.dkapp.data.summary

import com.dkapp.data.db.PinnedEntityRecord
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SessionModes
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.export.SessionExportFormat
import com.dkapp.data.export.SessionExporter
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipFile

class SessionSummaryStoreAndExportTest {

    @Test
    fun `DkAppDatabase remains untouched at version 5`() {
        val schemaDir = File("schemas/com.dkapp.data.db.DkAppDatabase")
        assertTrue("Expected Room schema directory at ${schemaDir.absolutePath}", schemaDir.isDirectory)
        val versions = schemaDir.listFiles().orEmpty()
            .filter { it.isFile && it.extension == "json" }
            .mapNotNull { it.nameWithoutExtension.toIntOrNull() }
            .sorted()
        assertTrue("Schema 5.json must exist: $versions", 5 in versions)
        assertEquals("Plan B must keep DB schema max version at 5 (found $versions)", 5, versions.maxOrNull())
        val schema5 = JSONObject(File(schemaDir, "5.json").readText(Charsets.UTF_8))
        assertEquals(5, schema5.getJSONObject("database").getInt("version"))
        val dbSource = File("src/main/kotlin/com/dkapp/data/db/DkAppDatabase.kt").readText(Charsets.UTF_8)
        assertTrue("DkAppDatabase.kt must declare version = 5", dbSource.contains("version = 5"))
    }

    @Test
    fun `MeetingSummaryDocument round-trips losslessly through org_json and enforces whole-meeting flags`() {
        val doc = sampleDocument(sessionId = "sess_roundtrip_01")
        val json = doc.toJson()
        val parsed = MeetingSummaryDocument.fromJson(json.toString(2))
        assertEquals(doc, parsed)
        assertEquals(SUMMARY_SCHEMA_VERSION, parsed.schemaVersion)
        assertTrue(parsed.isWholeMeetingSummary)
        assertFalse(parsed.isPerUtteranceRefinement)

        val badWhole = JSONObject(json.toString()).put("isWholeMeetingSummary", false)
        assertThrowsIllegalArgument { MeetingSummaryDocument.fromJson(badWhole) }

        val badRefine = JSONObject(json.toString()).put("isPerUtteranceRefinement", true)
        assertThrowsIllegalArgument { MeetingSummaryDocument.fromJson(badRefine) }

        val badSchema = JSONObject(json.toString()).put("schemaVersion", "legacy_v0")
        assertThrowsIllegalArgument { MeetingSummaryDocument.fromJson(badSchema) }

        val badEnum = JSONObject(json.toString()).apply {
            getJSONArray("conclusions").getJSONObject(0).put("polarity", "MAYBE")
        }
        assertThrowsIllegalArgument { MeetingSummaryDocument.fromJson(badEnum) }
    }

    @Test
    fun `legacy JSON without R47 fields deserializes with safe defaults and empty-commitment note renders honestly`() {
        val doc = sampleDocument(sessionId = "sess_legacy_01")
        val legacyJson = doc.toJson().apply {
            remove("chunkCount")
            remove("generationMode")
            getJSONObject("auditReport").remove("noCommitmentsDetected")
        }
        val parsed = MeetingSummaryDocument.fromJson(legacyJson)
        assertEquals(1, parsed.chunkCount)
        assertEquals("SINGLE_PASS", parsed.generationMode)
        assertFalse(parsed.auditReport.noCommitmentsDetected)

        val chunkedDoc = doc.copy(
            chunkCount = 3,
            generationMode = "CHUNKED_MAP_REDUCE",
            auditReport = doc.auditReport.copy(noCommitmentsDetected = true)
        )
        val roundTripped = MeetingSummaryDocument.fromJson(chunkedDoc.toJsonString(2))
        assertEquals(3, roundTripped.chunkCount)
        assertEquals("CHUNKED_MAP_REDUCE", roundTripped.generationMode)
        assertTrue(roundTripped.auditReport.noCommitmentsDetected)

        val md = SessionSummaryExporter.renderSummaryMarkdown(roundTripped, sampleUtterances("sess_legacy_01"), sampleSpeakers("sess_legacy_01"))
        assertTrue(md.contains("CHUNKED_MAP_REDUCE"))
        assertTrue(md.contains("3 块"))
        assertTrue(md.contains("本场会话未检测到明确承诺、待办或决定"))
    }

    @Test
    fun `SessionSummaryStore saves atomically, loads, checks existence, and deletes only summary file`() {
        val tempDir = Files.createTempDirectory("dkapp_summary_store_test").toFile()
        try {
            val filesDir = File(tempDir, "files").apply { mkdirs() }
            val store = SessionSummaryStore(filesDir)
            val doc = sampleDocument(sessionId = "sess_store_01")

            assertFalse(store.exists(doc.sessionId))
            assertNull(store.load(doc.sessionId))

            val savedFile = store.save(doc)
            assertEquals(File(filesDir, "summaries/sess_store_01.summary.json").canonicalPath, savedFile.canonicalPath)
            assertTrue(store.exists(doc.sessionId))
            assertEquals(doc, store.load(doc.sessionId))

            val leftoverTmp = File(filesDir, "summaries").listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
            assertTrue("no leftover temp files allowed: $leftoverTmp", leftoverTmp.isEmpty())

            // Overwrite atomically with updated content
            val updated = doc.copy(backendId = "test-backend-v2")
            store.save(updated)
            assertEquals(updated, store.load(doc.sessionId))

            // Mismatched sessionId inside stored file must fail closed
            val mismatchFile = store.summaryFileFor("sess_mismatch")
            mismatchFile.writeText(doc.toJsonString(2), Charsets.UTF_8)
            var threwMismatch = false
            try {
                store.load("sess_mismatch")
            } catch (_: IllegalStateException) {
                threwMismatch = true
            }
            assertTrue("mismatched stored sessionId must throw IllegalStateException", threwMismatch)

            assertTrue(store.deleteSummaryKeepingOriginal(doc.sessionId))
            assertFalse(store.exists(doc.sessionId))
            assertNull(store.load(doc.sessionId))
            assertFalse(store.deleteSummaryKeepingOriginal(doc.sessionId))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `SessionSummaryStore isolates pending draft and preserves confirmed summary bytes verbatim`() {
        val tempDir = Files.createTempDirectory("dkapp_summary_pending_test").toFile()
        try {
            val store = SessionSummaryStore(tempDir)
            val confirmed = sampleDocument(sessionId = "sess_pending_01").copy(
                auditReport = sampleDocument("sess_pending_01").auditReport.copy(
                    rejectedCount = 0,
                    hallucinatedNewFactCount = 0,
                    passedStrictGate = true,
                    omittedCommitmentUtteranceIds = emptyList(),
                    missingCommitmentCoverageCount = 0
                ),
                rejectedItems = emptyList(),
                coveredUtteranceIds = listOf("u1", "u2", "u3"),
                lastUtteranceCovered = true,
                estimatedMaxChunkTokens = 512,
                truncationOccurred = false
            )
            val confirmedFile = store.save(confirmed)
            val confirmedBytesBefore = confirmedFile.readBytes()

            val pending = confirmed.copy(
                backendId = "pending-draft-backend",
                auditReport = confirmed.auditReport.copy(
                    passedStrictGate = false,
                    omittedCommitmentUtteranceIds = listOf("u3"),
                    missingCommitmentCoverageCount = 1
                )
            )
            assertFalse(store.existsPending(confirmed.sessionId))
            val pendingFile = store.savePending(pending)
            assertEquals("sess_pending_01.summary.pending.json", pendingFile.name)
            assertTrue(store.existsPending(confirmed.sessionId))
            assertEquals(pending, store.loadPending(confirmed.sessionId))
            assertArrayEquals("confirmed .summary.json must stay byte-exact", confirmedBytesBefore, confirmedFile.readBytes())

            assertTrue(store.deletePending(confirmed.sessionId))
            assertFalse(store.existsPending(confirmed.sessionId))
            assertArrayEquals(confirmedBytesBefore, confirmedFile.readBytes())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `SessionSummaryStore rejects path traversal and blank sessionIds`() {
        val tempDir = Files.createTempDirectory("dkapp_summary_traversal_test").toFile()
        try {
            val store = SessionSummaryStore(tempDir)
            val badIds = listOf(
                "",
                "   ",
                ".",
                "..",
                "../evil",
                "..\\evil",
                "a/b",
                "a\\b",
                "sess..evil",
                "sess\u0000bad",
                "C:evil",
                "bad\nname",
                " leading",
                "trailing "
            )
            for (badId in badIds) {
                assertThrowsIllegalArgument("summaryFileFor($badId)") { store.summaryFileFor(badId) }
                assertThrowsIllegalArgument("exists($badId)") { store.exists(badId) }
                assertThrowsIllegalArgument("load($badId)") { store.load(badId) }
                assertThrowsIllegalArgument("delete($badId)") { store.deleteSummaryKeepingOriginal(badId) }
            }
            assertFalse(
                "summaries directory must not be created by rejected IDs",
                File(tempDir, "summaries").exists()
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `SessionSummaryExporter emits independent summary md with all 5 sections and back-references`() {
        val tempDir = Files.createTempDirectory("dkapp_summary_export_test").toFile()
        try {
            val exportDir = File(tempDir, "exports")
            val utterances = sampleUtterances("sess_export_01")
            val speakers = sampleSpeakers("sess_export_01")
            val doc = sampleDocument("sess_export_01")

            val outFile = SessionSummaryExporter.exportSummaryMarkdown(
                exportDir = exportDir,
                prefix = "dkapp_meeting_20261224",
                document = doc,
                utterances = utterances,
                speakers = speakers
            )
            assertEquals("dkapp_meeting_20261224_summary.md", outFile.name)
            val md = outFile.readText(Charsets.UTF_8)

            assertTrue(md.contains("逐句 Hy-MT3-7B 上下文精校译文 ≠ 整场会议摘要"))
            assertTrue(md.contains(WHOLE_MEETING_SCOPE_NOTICE))
            assertTrue(md.contains("## 结论"))
            assertTrue(md.contains("## 待办"))
            assertTrue(md.contains("## 撤回与变更"))
            assertTrue(md.contains("## 未决争议"))
            assertTrue(md.contains("## 被拒条目"))
            assertTrue(md.contains("[原句回指: u1 00:05–00:09 Lars]"))
            assertTrue(md.contains("[原句回指: u2 00:10–00:15 Anna]"))
            assertTrue(md.contains("[负责人依据: u2 00:10–00:15 Anna]"))
            assertTrue(md.contains("[撤回依据: u3 00:16–00:21 Lars]"))
            assertTrue(md.contains("[覆盖旧句: u1 00:05–00:09 Lars]"))
            assertTrue(md.contains("HALLUCINATED_NEW_FACT"))

            assertThrowsIllegalArgument {
                SessionSummaryExporter.exportSummaryMarkdown(exportDir, "../escape", doc, utterances, speakers)
            }
            assertThrowsIllegalArgument {
                SessionSummaryExporter.exportSummaryMarkdown(exportDir, "bad\\prefix", doc, utterances, speakers)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `all 4 SessionExporter formats and original session bytes stay byte-exact before save, after save, and after delete`() {
        val tempDir = Files.createTempDirectory("dkapp_summary_invariance_test").toFile()
        try {
            val filesDir = File(tempDir, "files").apply { mkdirs() }
            val exportDir = File(filesDir, "exports").apply { mkdirs() }
            val sid = "sess_invariance_01"
            val audioFile = File(filesDir, "recordings/rec_inv.m4a").apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70, 0x4D, 0x34, 0x41, 0x20))
            }
            val attFile = File(filesDir, "sessions/$sid/attachments/note.txt").apply {
                parentFile?.mkdirs()
                writeText("original attachment", Charsets.UTF_8)
            }
            val session = SessionEntity(
                id = sid,
                mode = SessionModes.MEETING,
                audioSource = "MIC",
                title = "不变量验证会",
                createdAt = 1_765_000_000_000L,
                durationMs = 30_000L,
                audioPath = audioFile.absolutePath
            )
            val utterances = sampleUtterances(sid)
            val speakers = sampleSpeakers(sid)
            val pinned = listOf(
                PinnedEntityRecord("p1", sid, "u1", "AMOUNT", "120.000 kr", "120.000 kr", "≈ ¥126000.00")
            )

            val audioBytesBefore = audioFile.readBytes()
            val attBytesBefore = attFile.readBytes()
            val uttsSnapshotBefore = utterances.map { it.copy() }
            val sessionSnapshotBefore = session.copy()

            val before = exportAllFourFormats(exportDir, filesDir, session, utterances, speakers, pinned, listOf(attFile))

            val store = SessionSummaryStore(filesDir)
            val doc = sampleDocument(sid)
            store.save(doc)
            SessionSummaryExporter.exportSummaryMarkdown(exportDir, "independent_plan_b", doc, utterances, speakers)

            val afterSave = exportAllFourFormats(exportDir, filesDir, session, utterances, speakers, pinned, listOf(attFile))
            assertFourFormatsByteExact(before, afterSave, "after summary save")
            assertArrayEquals(audioBytesBefore, audioFile.readBytes())
            assertArrayEquals(attBytesBefore, attFile.readBytes())
            assertEquals(sessionSnapshotBefore, session)
            assertEquals(uttsSnapshotBefore, utterances)

            assertTrue(store.deleteSummaryKeepingOriginal(sid))
            assertFalse(store.exists(sid))

            val afterDelete = exportAllFourFormats(exportDir, filesDir, session, utterances, speakers, pinned, listOf(attFile))
            assertFourFormatsByteExact(before, afterDelete, "after deleteSummaryKeepingOriginal")
            assertArrayEquals(audioBytesBefore, audioFile.readBytes())
            assertArrayEquals(attBytesBefore, attFile.readBytes())
            assertEquals(sessionSnapshotBefore, session)
            assertEquals(uttsSnapshotBefore, utterances)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private data class FourFormatSnapshot(
        val mdBytes: ByteArray,
        val txtBytes: ByteArray,
        val srtBytes: ByteArray,
        val zipEntries: Map<String, ByteArray>,
        val zipEntryNames: List<String>
    )

    private fun exportAllFourFormats(
        exportDir: File,
        filesDir: File,
        session: SessionEntity,
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>,
        pinned: List<PinnedEntityRecord>,
        attachments: List<File>
    ): FourFormatSnapshot {
        val mdFile = SessionExporter.exportToDirWithResult(
            exportDir, filesDir, SessionExportFormat.MARKDOWN, session, utterances, speakers, pinned, attachments
        ).file
        val txtFile = SessionExporter.exportToDirWithResult(
            exportDir, filesDir, SessionExportFormat.TEXT, session, utterances, speakers, pinned, attachments
        ).file
        val srtFile = SessionExporter.exportToDirWithResult(
            exportDir, filesDir, SessionExportFormat.SRT, session, utterances, speakers, pinned, attachments
        ).file
        val zipFile = SessionExporter.exportToDirWithResult(
            exportDir, filesDir, SessionExportFormat.ZIP, session, utterances, speakers, pinned, attachments
        ).file

        val names = mutableListOf<String>()
        val entries = linkedMapOf<String, ByteArray>()
        ZipFile(zipFile).use { zf ->
            val enumEntries = zf.entries()
            while (enumEntries.hasMoreElements()) {
                val e = enumEntries.nextElement()
                names += e.name
                entries[e.name] = zf.getInputStream(e).readBytes()
            }
        }
        return FourFormatSnapshot(
            mdBytes = mdFile.readBytes(),
            txtBytes = txtFile.readBytes(),
            srtBytes = srtFile.readBytes(),
            zipEntries = entries,
            zipEntryNames = names
        )
    }

    private fun assertFourFormatsByteExact(expected: FourFormatSnapshot, actual: FourFormatSnapshot, stage: String) {
        assertArrayEquals("MARKDOWN bytes drifted $stage", expected.mdBytes, actual.mdBytes)
        assertArrayEquals("TEXT bytes drifted $stage", expected.txtBytes, actual.txtBytes)
        assertArrayEquals("SRT bytes drifted $stage", expected.srtBytes, actual.srtBytes)
        assertEquals("ZIP entry list drifted $stage", expected.zipEntryNames, actual.zipEntryNames)
        for ((name, bytes) in expected.zipEntries) {
            assertArrayEquals(
                "ZIP entry $name drifted $stage (sha=${sha256(bytes)})",
                bytes,
                actual.zipEntries[name]
            )
        }
    }

    private fun sampleSpeakers(sid: String) = listOf(
        SpeakerEntity(sid, "A", "Lars", "#0284C7", isUserLocked = true),
        SpeakerEntity(sid, "B", "Anna", "#059669", isUserLocked = true)
    )

    private fun sampleUtterances(sid: String) = listOf(
        UtteranceEntity(
            id = "u1",
            sessionId = sid,
            seqIndex = 1,
            startMs = 5_000L,
            endMs = 9_000L,
            speakerClusterId = "A",
            danishRaw = "Vi godkender budgettet på 120.000 kr ex moms.",
            danishCorrected = "Vi godkender budgettet på 120.000 kr ex moms.",
            chineseTranslation = "我们批准120,000克朗不含增值税的预算。"
        ),
        UtteranceEntity(
            id = "u2",
            sessionId = sid,
            seqIndex = 2,
            startMs = 10_000L,
            endMs = 15_000L,
            speakerClusterId = "B",
            danishRaw = "Anna sender det reviderede oplæg i uge 42.",
            danishCorrected = "Anna sender det reviderede oplæg i uge 42.",
            chineseTranslation = "Anna在第42周发送修订方案。"
        ),
        UtteranceEntity(
            id = "u3",
            sessionId = sid,
            seqIndex = 3,
            startMs = 16_000L,
            endMs = 21_000L,
            speakerClusterId = "A",
            danishRaw = "Vi trækker forslaget om 10% rabat tilbage.",
            danishCorrected = "Vi trækker forslaget om 10% rabat tilbage.",
            chineseTranslation = "我们撤回10%折扣的提议。"
        )
    )

    private fun sampleDocument(sessionId: String) = MeetingSummaryDocument(
        sessionId = sessionId,
        sessionTitle = "预算评审会",
        generatedAtMs = 1_766_560_000_000L,
        backendId = "deterministic-test-backend",
        isWholeMeetingSummary = true,
        isPerUtteranceRefinement = false,
        sourceUtteranceCount = 3,
        conclusions = listOf(
            SummaryEntry(
                id = "c1",
                text = "批准 120.000 kr 预算（不含增值税）。",
                polarity = SummaryPolarity.AFFIRMATIVE,
                certainty = SummaryCertainty.CONFIRMED,
                status = SummaryItemStatus.ACTIVE,
                sourceUtteranceIds = listOf("u1"),
                supersedesUtteranceIds = emptyList(),
                topic = "预算",
                note = "ex moms"
            )
        ),
        actionItems = listOf(
            ActionItemEntry(
                id = "a1",
                text = "发送修订方案。",
                owner = "Anna",
                ownerGroundedIn = listOf("u2"),
                dueText = "第42周",
                polarity = SummaryPolarity.AFFIRMATIVE,
                certainty = SummaryCertainty.CONFIRMED,
                status = SummaryItemStatus.ACTIVE,
                sourceUtteranceIds = listOf("u2"),
                supersedesUtteranceIds = listOf("u1")
            )
        ),
        withdrawnItems = listOf(
            SummaryEntry(
                id = "w1",
                text = "10% 折扣提议已撤回。",
                polarity = SummaryPolarity.NEGATED,
                certainty = SummaryCertainty.CONFIRMED,
                status = SummaryItemStatus.WITHDRAWN,
                sourceUtteranceIds = listOf("u3"),
                withdrawnByUtteranceIds = listOf("u3"),
                topic = "折扣"
            )
        ),
        openQuestions = listOf(
            SummaryEntry(
                id = "q1",
                text = "具体交付节点是否调整？",
                polarity = SummaryPolarity.UNDETERMINED,
                certainty = SummaryCertainty.UNDETERMINED,
                status = SummaryItemStatus.ACTIVE,
                sourceUtteranceIds = listOf("u2"),
                topic = "交付"
            )
        ),
        rejectedItems = listOf(
            RejectedSummaryEntry(
                id = "r1",
                section = "conclusions",
                text = "批准 180.000 kr 预算。",
                reasonCode = "HALLUCINATED_NEW_FACT",
                detail = "Unmatched amount DKK 180000",
                rawSourceUtteranceIds = listOf("u1")
            )
        ),
        auditReport = SummaryGroundingAuditReport(
            totalCandidateCount = 5,
            acceptedCount = 4,
            rejectedCount = 1,
            ungroundedRejectedCount = 0,
            hallucinatedNewFactCount = 1,
            ungroundedOwnerCount = 0,
            negationScopeMismatchCount = 0,
            certaintyOverclaimCount = 0,
            withdrawalViolationCount = 0,
            invalidSupersedesCount = 0,
            openQuestionLeakCount = 0,
            passedStrictGate = false
        )
    )

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun assertThrowsIllegalArgument(label: String = "", block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException for $label")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
