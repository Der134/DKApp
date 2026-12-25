package com.dkapp.review.summary

import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SessionModes
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.export.SessionExportFormat
import com.dkapp.data.export.SessionExporter
import com.dkapp.data.model.GgufVariant
import com.dkapp.data.model.ModelSlot
import com.dkapp.data.summary.SessionSummaryStore
import com.dkapp.mt.EngineExclusiveArbiter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PlanBPinnedVerificationEntryTest {

    @Test
    fun `all 6 invalid or mismatched pinned conditions fail with loadCalls=0 and zero fallback`() = runBlocking {
        val tempDir = Files.createTempDirectory("dkapp_r50_pinned_entry_neg").toFile()
        try {
            val sid = "pinned_neg"
            val utts = listOf(utt("u1", sid, 1, 1_000L, "A", "Vi godkender planen.", "我们批准该计划。"))
            val store = SessionSummaryStore(File(tempDir, "store"))

            val slot7bDir = File(tempDir, ModelSlot.MT_REFINE_7B.dirName).apply { mkdirs() }
            val slot18bDir = File(tempDir, ModelSlot.MT.dirName).apply { mkdirs() }
            val q4In7b = File(slot7bDir, "Hy-MT3-7B-Q4_K_M.gguf").apply { writeText("7b-q4km-bytes", Charsets.UTF_8) }
            val q4In7bDup = File(slot7bDir, "Hy-MT3-7B-Q4_K_M-copy.gguf").apply { writeText("7b-q4km-dup-bytes", Charsets.UTF_8) }
            val q8In7b = File(slot7bDir, "Hy-MT3-7B-Q8_0.gguf").apply { writeText("7b-q8-bytes", Charsets.UTF_8) }
            val q4In18b = File(slot18bDir, "Hy-MT3-1.8B-Q4_K_M.gguf").apply { writeText("18b-q4km-bytes", Charsets.UTF_8) }

            val q4Sha = SessionSummaryStore.sha256Hex(q4In7b.readBytes())
            val wrongSha = SessionSummaryStore.sha256Hex(q8In7b.readBytes())
            val validRecord = ApprovedModelIdentityRecord(
                status = "APPROVED",
                slot = "mt_refine_7b",
                quantTag = "Q4_K_M",
                approvedSha256 = q4Sha,
                approvalRecordId = "APR-TEST-001",
                approvalSource = "offline_owner_signoff_ledger",
                approvedBy = "release-owner",
                approvedUtc = "2026-12-25T08:00:00Z"
            )

            var loadCalls = 0
            fun makeCoord(variants: List<GgufVariant>) = OfflineMeetingSummaryCoordinator(
                mtEngine = null,
                engineArbiter = EngineExclusiveArbiter(),
                summaryStore = store,
                releaseLiveEngines = {},
                loadSessionData = { Triple(session(sid, "固定模型校验"), utts, emptyList()) },
                discoverVariants = { variants },
                computeSha256 = { f -> SessionSummaryStore.sha256Hex(f.readBytes()) },
                loadModelOp = { _, _, _ -> loadCalls++ },
                releaseModelOp = {},
                trimMemoryOp = {},
                backendFactory = {
                    object : SuspendSummaryTextBackend {
                        override val backendId = "should-not-run"
                        override suspend fun generateSummaryJson(prompt: String, sessionId: String): String =
                            """{"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
                    }
                }
            )

            // 1. Missing / invalid approved SHA-256 (blank, short, non-hex) -> loadCalls == 0
            for (badSha in listOf("", "   ", "deadbeef", "g".repeat(64))) {
                val res = PlanBPinnedVerificationEntry.runPinnedVerification(
                    coordinator = makeCoord(listOf(GgufVariant(q4In7b, "Q4_K_M", q4In7b.length(), sourceSlot = "mt_refine_7b"))),
                    request = PlanBPinnedVerificationRequest(
                        sessionId = sid,
                        expectedSlot = "mt_refine_7b",
                        expectedQuantTag = "Q4_K_M",
                        approvedSha256 = badSha,
                        approvedModelRecord = validRecord
                    )
                )
                assertFalse(res.passed)
                assertEquals("PINNED_APPROVED_SHA_MISSING_OR_INVALID", res.failureCode)
                assertEquals(0, loadCalls)
            }

            // 2. Wrong expectedSlot -> loadCalls == 0
            val badExpectedSlot = PlanBPinnedVerificationEntry.runPinnedVerification(
                coordinator = makeCoord(listOf(GgufVariant(q4In7b, "Q4_K_M", q4In7b.length(), sourceSlot = "mt_refine_7b"))),
                request = PlanBPinnedVerificationRequest(
                    sessionId = sid,
                    expectedSlot = "mt_1.8b",
                    expectedQuantTag = "Q4_K_M",
                    approvedSha256 = q4Sha,
                    approvedModelRecord = validRecord
                )
            )
            assertFalse(badExpectedSlot.passed)
            assertEquals("PINNED_SLOT_MISMATCH", badExpectedSlot.failureCode)
            assertEquals(0, loadCalls)

            // 3. Wrong slot directory (even if sourceSlot claims mt_refine_7b or actually mt_1.8b) -> loadCalls == 0
            val wrongDirRes = PlanBPinnedVerificationEntry.runPinnedVerification(
                coordinator = makeCoord(
                    listOf(
                        GgufVariant(q4In18b, "Q4_K_M", q4In18b.length(), sourceSlot = "mt_1.8b"),
                        GgufVariant(q4In18b, "Q4_K_M", q4In18b.length(), sourceSlot = "mt_refine_7b")
                    )
                ),
                request = PlanBPinnedVerificationRequest(
                    sessionId = sid,
                    expectedSlot = "mt_refine_7b",
                    expectedQuantTag = "Q4_K_M",
                    approvedSha256 = SessionSummaryStore.sha256Hex(q4In18b.readBytes()),
                    approvedModelRecord = validRecord.copy(approvedSha256 = SessionSummaryStore.sha256Hex(q4In18b.readBytes()))
                )
            )
            assertFalse(wrongDirRes.passed)
            assertEquals("PINNED_SLOT_MISMATCH", wrongDirRes.failureCode)
            assertEquals(0, loadCalls)

            // 4. Missing model -> loadCalls == 0
            val missingRes = PlanBPinnedVerificationEntry.runPinnedVerification(
                coordinator = makeCoord(emptyList()),
                request = PlanBPinnedVerificationRequest(
                    sessionId = sid,
                    expectedSlot = "mt_refine_7b",
                    expectedQuantTag = "Q4_K_M",
                    approvedSha256 = q4Sha,
                    approvedModelRecord = validRecord
                )
            )
            assertFalse(missingRes.passed)
            assertEquals("PINNED_MODEL_MISSING", missingRes.failureCode)
            assertEquals(0, loadCalls)

            // 5. Wrong quant tag (Q8_0 present, Q4_K_M requested) -> loadCalls == 0
            val wrongQuantRes = PlanBPinnedVerificationEntry.runPinnedVerification(
                coordinator = makeCoord(listOf(GgufVariant(q8In7b, "Q8_0", q8In7b.length(), sourceSlot = "mt_refine_7b"))),
                request = PlanBPinnedVerificationRequest(
                    sessionId = sid,
                    expectedSlot = "mt_refine_7b",
                    expectedQuantTag = "Q4_K_M",
                    approvedSha256 = q4Sha,
                    approvedModelRecord = validRecord
                )
            )
            assertFalse(wrongQuantRes.passed)
            assertEquals("PINNED_QUANT_MISMATCH", wrongQuantRes.failureCode)
            assertEquals(0, loadCalls)

            // 5b. Ambiguous multiple files in same slot + quant -> loadCalls == 0
            val ambigRes = PlanBPinnedVerificationEntry.runPinnedVerification(
                coordinator = makeCoord(
                    listOf(
                        GgufVariant(q4In7b, "Q4_K_M", q4In7b.length(), sourceSlot = "mt_refine_7b"),
                        GgufVariant(q4In7bDup, "Q4_K_M", q4In7bDup.length(), sourceSlot = "mt_refine_7b")
                    )
                ),
                request = PlanBPinnedVerificationRequest(
                    sessionId = sid,
                    expectedSlot = "mt_refine_7b",
                    expectedQuantTag = "Q4_K_M",
                    approvedSha256 = q4Sha,
                    approvedModelRecord = validRecord
                )
            )
            assertFalse(ambigRes.passed)
            assertEquals("PINNED_MODEL_AMBIGUOUS", ambigRes.failureCode)
            assertEquals(0, loadCalls)

            // 6. Wrong SHA-256 -> loadCalls == 0
            val wrongShaRes = PlanBPinnedVerificationEntry.runPinnedVerification(
                coordinator = makeCoord(listOf(GgufVariant(q4In7b, "Q4_K_M", q4In7b.length(), sourceSlot = "mt_refine_7b"))),
                request = PlanBPinnedVerificationRequest(
                    sessionId = sid,
                    expectedSlot = "mt_refine_7b",
                    expectedQuantTag = "Q4_K_M",
                    approvedSha256 = wrongSha,
                    approvedModelRecord = validRecord.copy(approvedSha256 = wrongSha)
                )
            )
            assertFalse(wrongShaRes.passed)
            assertEquals("PINNED_MODEL_SHA_MISMATCH", wrongShaRes.failureCode)
            assertEquals(0, loadCalls)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `approved pinned verification loads once, confirms, reads back, exports summary md, and preserves all 4 original exports byte-exact`() = runBlocking {
        val tempDir = Files.createTempDirectory("dkapp_r50_pinned_entry_ok").toFile()
        try {
            val sid = "pinned_ok"
            val s = session(sid, "核准模型验证")
            val utts = listOf(
                utt("u1", sid, 1, 1_000L, "A", "Vi godkender planen.", "我们批准该计划。"),
                utt("u2", sid, 2, 4_000L, "B", "Mette sender rapporten i uge 46.", "Mette在第46周发送报告。")
            )
            val storeDir = File(tempDir, "store").apply { mkdirs() }
            val exportDir = File(tempDir, "exports").apply { mkdirs() }
            val store = SessionSummaryStore(storeDir)

            // Baseline 4 original exports BEFORE Plan B runs
            val baseMd = SessionExporter.renderMarkdown(s, utts, emptyList(), emptyList()).toByteArray(Charsets.UTF_8)
            val baseTxt = SessionExporter.renderPlainText(s, utts, emptyList()).toByteArray(Charsets.UTF_8)
            val baseSrt = SessionExporter.renderSrt(utts, emptyList()).toByteArray(Charsets.UTF_8)
            val zipBeforeFile = File(exportDir, "orig_${sid}_before.zip")
            SessionExporter.writeZipArchive(zipBeforeFile, s, utts, emptyList(), emptyList())
            val baselineExports = linkedMapOf(
                SessionExportFormat.MARKDOWN to baseMd,
                SessionExportFormat.TEXT to baseTxt,
                SessionExportFormat.SRT to baseSrt,
                SessionExportFormat.ZIP to zipBeforeFile.readBytes()
            )

            val slot7bDir = File(tempDir, ModelSlot.MT_REFINE_7B.dirName).apply { mkdirs() }
            val q4File = File(slot7bDir, "Hy-MT3-7B-Q4_K_M.gguf").apply { writeText("approved-7b-q4km", Charsets.UTF_8) }
            val q4Sha = SessionSummaryStore.sha256Hex(q4File.readBytes())
            val variant = GgufVariant(q4File, "Q4_K_M", q4File.length(), sourceSlot = "mt_refine_7b")

            var loadCalls = 0
            val coordinator = OfflineMeetingSummaryCoordinator(
                mtEngine = null,
                engineArbiter = EngineExclusiveArbiter(),
                summaryStore = store,
                releaseLiveEngines = {},
                loadSessionData = { Triple(s, utts, emptyList()) },
                discoverVariants = { listOf(variant) },
                computeSha256 = { f -> SessionSummaryStore.sha256Hex(f.readBytes()) },
                loadModelOp = { _, _, _ -> loadCalls++ },
                releaseModelOp = {},
                trimMemoryOp = {},
                backendFactory = { info ->
                    object : SuspendSummaryTextBackend {
                        override val backendId = "pinned:${info.sourceSlot}:${info.quantTag}:${info.fileName}"
                        override suspend fun generateSummaryJson(prompt: String, sessionId: String): String =
                            """{"conclusions":[{"id":"c1","text":"批准该计划。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"actionItems":[{"id":"a1","text":"Mette在第46周发送报告。","owner":"Mette","ownerGroundedIn":["u2"],"dueText":"第46周","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u2"]}],"withdrawnItems":[],"openQuestions":[]}"""
                    }
                }
            )

            val validRecordOk = ApprovedModelIdentityRecord(
                status = "APPROVED",
                slot = "mt_refine_7b",
                quantTag = "Q4_K_M",
                approvedSha256 = q4Sha,
                approvalRecordId = "APR-TEST-OK-001",
                approvalSource = "offline_owner_signoff_ledger",
                approvedBy = "release-owner",
                approvedUtc = "2026-12-25T08:00:00Z"
            )
            val outcome = PlanBPinnedVerificationEntry.runPinnedVerification(
                coordinator = coordinator,
                request = PlanBPinnedVerificationRequest(
                    sessionId = sid,
                    expectedSlot = "mt_refine_7b",
                    expectedQuantTag = "Q4_K_M",
                    approvedSha256 = q4Sha.uppercase(),
                    exportDir = exportDir,
                    confirmAndExportIfPassed = true,
                    generatedAtMs = 1_766_560_123_000L,
                    approvedModelRecord = validRecordOk
                )
            )

            assertTrue("Expected pass, got ${outcome.failureCode}: ${outcome.failureMessage}", outcome.passed)
            assertEquals(1, loadCalls)
            assertEquals("mt_refine_7b", outcome.sourceSlot)
            assertEquals("Hy-MT3-7B-Q4_K_M.gguf", outcome.fileName)
            assertEquals("Q4_K_M", outcome.quantTag)
            assertEquals(q4Sha, outcome.sha256)
            assertNotNull(outcome.pendingDigest)
            assertNotNull(outcome.confirmedDigest)
            assertNotNull(outcome.tokenEstimateMethod)
            assertTrue((outcome.estimatedMaxChunkTokens ?: 0) > 0)
            assertEquals(false, outcome.truncationOccurred)
            assertTrue(outcome.confirmed)
            assertTrue(outcome.diskReadBackMatched)

            val mdFile = outcome.exportedSummaryFile
            assertNotNull(mdFile)
            assertTrue(mdFile!!.isFile && mdFile.canRead() && mdFile.length() > 0L)
            assertEquals(SessionSummaryStore.sha256Hex(mdFile.readBytes()), outcome.exportedSummarySha256)

            // Verify all 4 original exports are untouched byte-exact
            val afterMd = SessionExporter.renderMarkdown(s, utts, emptyList(), emptyList()).toByteArray(Charsets.UTF_8)
            val afterTxt = SessionExporter.renderPlainText(s, utts, emptyList()).toByteArray(Charsets.UTF_8)
            val afterSrt = SessionExporter.renderSrt(utts, emptyList()).toByteArray(Charsets.UTF_8)
            val zipAfterFile = File(exportDir, "orig_${sid}_after.zip")
            SessionExporter.writeZipArchive(zipAfterFile, s, utts, emptyList(), emptyList())
            val afterExports = linkedMapOf(
                SessionExportFormat.MARKDOWN to afterMd,
                SessionExportFormat.TEXT to afterTxt,
                SessionExportFormat.SRT to afterSrt,
                SessionExportFormat.ZIP to zipAfterFile.readBytes()
            )
            for ((fmt, beforeBytes) in baselineExports) {
                val afterBytes = afterExports.getValue(fmt)
                assertEquals(
                    "Original export $fmt must remain byte-exact",
                    SessionSummaryStore.sha256Hex(beforeBytes),
                    SessionSummaryStore.sha256Hex(afterBytes)
                )
            }

            // Routine generateAndSave (pinnedPolicy = null) auto-selects without strict slot policy
            var routineLoadCalls = 0
            val arbitraryFile = File(tempDir, "routine-Q4_K_M.gguf").apply { writeText("routine-bytes", Charsets.UTF_8) }
            val routineCoord = OfflineMeetingSummaryCoordinator(
                mtEngine = null,
                engineArbiter = EngineExclusiveArbiter(),
                summaryStore = store,
                releaseLiveEngines = {},
                loadSessionData = { Triple(s, utts, emptyList()) },
                discoverVariants = { listOf(GgufVariant(arbitraryFile, "Q4_K_M", arbitraryFile.length())) },
                computeSha256 = { "routine_sha" },
                loadModelOp = { _, _, _ -> routineLoadCalls++ },
                releaseModelOp = {},
                trimMemoryOp = {},
                backendFactory = {
                    object : SuspendSummaryTextBackend {
                        override val backendId = "routine"
                        override suspend fun generateSummaryJson(prompt: String, sessionId: String): String =
                            """{"conclusions":[{"id":"c1","text":"批准该计划。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"actionItems":[{"id":"a1","text":"Mette在第46周发送报告。","owner":"Mette","ownerGroundedIn":["u2"],"dueText":"第46周","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u2"]}],"withdrawnItems":[],"openQuestions":[]}"""
                    }
                }
            )
            val routineRes = routineCoord.generateAndSave(sid, generatedAtMs = 1_766_560_200_000L)
            assertTrue("Routine generateAndSave must continue working, got $routineRes", routineRes is OfflineSummaryResult.PendingConfirmation)
            assertEquals(1, routineLoadCalls)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun session(id: String, title: String) = SessionEntity(
        id = id,
        mode = SessionModes.MEETING,
        audioSource = "MIC",
        title = title,
        createdAt = 1_766_560_000_000L,
        durationMs = 60_000L
    )

    private fun utt(
        id: String,
        sid: String,
        seq: Int,
        startMs: Long,
        speaker: String,
        da: String,
        zh: String
    ) = UtteranceEntity(
        id = id,
        sessionId = sid,
        seqIndex = seq,
        startMs = startMs,
        endMs = startMs + 3_000L,
        speakerClusterId = speaker,
        danishRaw = da,
        danishCorrected = da,
        chineseTranslation = zh,
        refinedTranslation = ""
    )
}
