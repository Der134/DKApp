package com.dkapp.review.summary

import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SessionModes
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.model.GgufVariant
import com.dkapp.data.model.ModelSlot
import com.dkapp.data.summary.SessionSummaryStore
import com.dkapp.data.summary.SummaryCertainty
import com.dkapp.data.summary.SummaryPolarity
import com.dkapp.mt.EngineExclusiveArbiter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class R51PlanBVerificationAndRegressionTest {

    @Test
    fun `approved model identity record rejects self, missing, placeholder, malformed, and mismatched records with loadCalls=0`() = runBlocking {
        val tempDir = Files.createTempDirectory("dkapp_r51_approval_record").toFile()
        try {
            val sid = "r51_approval"
            val s = session(sid, "核准记录测试")
            val utts = listOf(utt("u1", sid, 1, 1_000L, "A", "Vi godkender planen.", "我们批准该计划。"))
            val store = SessionSummaryStore(File(tempDir, "store"))
            val slot7bDir = File(tempDir, ModelSlot.MT_REFINE_7B.dirName).apply { mkdirs() }
            val q4File = File(slot7bDir, "Hy-MT3-7B-Q4_K_M.gguf").apply { writeText("r51-q4-bytes", Charsets.UTF_8) }
            val q4Sha = SessionSummaryStore.sha256Hex(q4File.readBytes())
            val variant = GgufVariant(q4File, "Q4_K_M", q4File.length(), sourceSlot = "mt_refine_7b")

            var loadCalls = 0
            val coord = OfflineMeetingSummaryCoordinator(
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
                backendFactory = {
                    object : SuspendSummaryTextBackend {
                        override val backendId = "should-not-run"
                        override suspend fun generateSummaryJson(prompt: String, sessionId: String): String =
                            """{"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
                    }
                }
            )

            val validRecord = ApprovedModelIdentityRecord(
                status = "APPROVED",
                slot = "mt_refine_7b",
                quantTag = "Q4_K_M",
                approvedSha256 = q4Sha,
                approvalRecordId = "APR-R51-001",
                approvalSource = "offline_owner_signoff_ledger",
                approvedBy = "release-owner",
                approvedUtc = "2026-12-25T08:00:00Z"
            )
            assertNull(validRecord.validate())
            assertNull(validRecord.copy(approvedUtc = "2026-12-25T08:00:00+00:00").validate())
            assertNull(validRecord.copy(approvedUtc = "2024-02-29T00:00:00Z").validate())

            // Missing record MUST fail with PINNED_APPROVAL_RECORD_MISSING and loadCalls == 0
            val missingRecordOutcome = PlanBPinnedVerificationEntry.runPinnedVerification(
                coordinator = coord,
                request = PlanBPinnedVerificationRequest(
                    sessionId = sid,
                    expectedSlot = "mt_refine_7b",
                    expectedQuantTag = "Q4_K_M",
                    approvedSha256 = q4Sha,
                    approvedModelRecord = null
                )
            )
            assertFalse(missingRecordOutcome.passed)
            assertEquals("PINNED_APPROVAL_RECORD_MISSING", missingRecordOutcome.failureCode)
            assertEquals("APPROVAL_RECORD_CHECK", missingRecordOutcome.failureSite?.stage)
            assertEquals(0, loadCalls)

            val badRecords = listOf(
                validRecord.copy(status = "PENDING_USER_APPROVAL"),
                validRecord.copy(status = "REJECTED"),
                validRecord.copy(status = ""),
                validRecord.copy(status = "   "),
                validRecord.copy(status = "approved"),
                validRecord.copy(slot = "mt_1.8b"),
                validRecord.copy(quantTag = " "),
                validRecord.copy(quantTag = "Q8_0"),
                validRecord.copy(approvedSha256 = "not-a-sha"),
                validRecord.copy(approvalRecordId = "PENDING_USER_APPROVAL"),
                validRecord.copy(approvalRecordId = "REJECTED"),
                validRecord.copy(approvalSource = "runtime_target_hash"),
                validRecord.copy(approvalSource = "device_computed"),
                validRecord.copy(approvalSource = "self"),
                validRecord.copy(approvalSource = "self_approved"),
                validRecord.copy(approvalSource = "self_attestation"),
                validRecord.copy(approvedBy = ""),
                validRecord.copy(approvedBy = "auto"),
                validRecord.copy(approvedBy = "agent"),
                validRecord.copy(approvedBy = "ai_agent"),
                validRecord.copy(approvedUtc = "2026-12-25 08:00:00"),
                validRecord.copy(approvedUtc = "2026-02-30T00:00:00Z"),
                validRecord.copy(approvedUtc = "2026-02-29T00:00:00Z"),
                validRecord.copy(approvedUtc = "2026-04-31T00:00:00Z"),
                validRecord.copy(approvedUtc = "2026-12-25T08:00:00+01:00"),
                validRecord.copy(approvedUtc = "2026-12-25T08:00:00-05:00")
            )
            for (bad in badRecords) {
                assertNotNull("Expected invalid record to fail validate(): $bad", bad.validate())
                val outcome = PlanBPinnedVerificationEntry.runPinnedVerification(
                    coordinator = coord,
                    request = PlanBPinnedVerificationRequest(
                        sessionId = sid,
                        expectedSlot = "mt_refine_7b",
                        expectedQuantTag = "Q4_K_M",
                        approvedSha256 = q4Sha,
                        approvedModelRecord = bad
                    )
                )
                assertFalse(outcome.passed)
                assertEquals("PINNED_APPROVAL_RECORD_INVALID", outcome.failureCode)
                assertEquals("APPROVAL_RECORD_CHECK", outcome.failureSite?.stage)
                assertEquals(0, loadCalls)
            }

            // Wrong request quantTag (Q8_0) with valid record -> PINNED_QUANT_MISMATCH, loadCalls == 0
            val badReqQuant = PlanBPinnedVerificationEntry.runPinnedVerification(
                coordinator = coord,
                request = PlanBPinnedVerificationRequest(
                    sessionId = sid,
                    expectedSlot = "mt_refine_7b",
                    expectedQuantTag = "Q8_0",
                    approvedSha256 = q4Sha,
                    approvedModelRecord = validRecord
                )
            )
            assertFalse(badReqQuant.passed)
            assertEquals("PINNED_QUANT_MISMATCH", badReqQuant.failureCode)
            assertEquals(0, loadCalls)

            // JSON missing required 'status' field MUST throw
            var missingStatusThrew = false
            try {
                ApprovedModelIdentityRecord.loadFromJson(
                    """
                    {
                      "slot": "mt_refine_7b",
                      "quantTag": "Q4_K_M",
                      "approvedSha256": "$q4Sha",
                      "approvalRecordId": "APR-R51-001",
                      "approvalSource": "offline_owner_signoff_ledger",
                      "approvedBy": "release-owner",
                      "approvedUtc": "2026-12-25T08:00:00Z"
                    }
                    """.trimIndent()
                )
            } catch (_: IllegalArgumentException) {
                missingStatusThrew = true
            }
            assertTrue("Expected loadFromJson to reject JSON missing 'status'", missingStatusThrew)

            // Valid record JSON round-trip check
            val parsed = ApprovedModelIdentityRecord.loadFromJson(
                """
                {
                  "status": "APPROVED",
                  "slot": "mt_refine_7b",
                  "quantTag": "Q4_K_M",
                  "approvedSha256": "$q4Sha",
                  "approvalRecordId": "APR-R51-001",
                  "approvalSource": "offline_owner_signoff_ledger",
                  "approvedBy": "release-owner",
                  "approvedUtc": "2026-12-25T08:00:00Z"
                }
                """.trimIndent()
            )
            assertEquals(validRecord, parsed)

            // Valid record that mismatches request SHA must be rejected with loadCalls=0
            val mismatchOutcome = PlanBPinnedVerificationEntry.runPinnedVerification(
                coordinator = coord,
                request = PlanBPinnedVerificationRequest(
                    sessionId = sid,
                    expectedSlot = "mt_refine_7b",
                    expectedQuantTag = "Q4_K_M",
                    approvedSha256 = "a".repeat(64),
                    approvedModelRecord = validRecord
                )
            )
            assertFalse(mismatchOutcome.passed)
            assertEquals("PINNED_APPROVAL_RECORD_MISMATCH", mismatchOutcome.failureCode)
            assertEquals(0, loadCalls)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `telemetry separates real tokenizer counts from UNAVAILABLE_FROM_BACKEND and stage-only never claims confirm or export`() = runBlocking {
        val tempDir = Files.createTempDirectory("dkapp_r51_telemetry_lifecycle").toFile()
        try {
            val sid = "r51_tel"
            val s = session(sid, "遥测与生命周期测试")
            val utts = listOf(
                utt("u1", sid, 1, 1_000L, "A", "Vi godkender planen.", "我们批准该计划。")
            )
            val store = SessionSummaryStore(File(tempDir, "store"))
            val exportDir = File(tempDir, "exports").apply { mkdirs() }
            val slot7bDir = File(tempDir, ModelSlot.MT_REFINE_7B.dirName).apply { mkdirs() }
            val q4File = File(slot7bDir, "Hy-MT3-7B-Q4_K_M.gguf").apply { writeText("r51-tel-bytes", Charsets.UTF_8) }
            val q4Sha = SessionSummaryStore.sha256Hex(q4File.readBytes())
            val variant = GgufVariant(q4File, "Q4_K_M", q4File.length(), sourceSlot = "mt_refine_7b")

            val okJson = """{"conclusions":[{"id":"c1","text":"批准该计划。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
            val telRecord = ApprovedModelIdentityRecord(
                status = "APPROVED",
                slot = "mt_refine_7b",
                quantTag = "Q4_K_M",
                approvedSha256 = q4Sha,
                approvalRecordId = "APR-R51-TEL-001",
                approvalSource = "offline_owner_signoff_ledger",
                approvedBy = "release-owner",
                approvedUtc = "2026-12-25T08:00:00Z"
            )

            // 1. Default backend without tokenizer counts -> UNAVAILABLE_FROM_BACKEND, actuals MUST stay null
            val unavailCoord = OfflineMeetingSummaryCoordinator(
                mtEngine = null,
                engineArbiter = EngineExclusiveArbiter(),
                summaryStore = store,
                releaseLiveEngines = {},
                loadSessionData = { Triple(s, utts, emptyList()) },
                discoverVariants = { listOf(variant) },
                computeSha256 = { f -> SessionSummaryStore.sha256Hex(f.readBytes()) },
                loadModelOp = { _, _, _ -> },
                releaseModelOp = {},
                trimMemoryOp = {},
                backendFactory = {
                    object : SuspendSummaryTextBackend {
                        override val backendId = "no-tokenizer"
                        override suspend fun generateSummaryJson(prompt: String, sessionId: String): String = okJson
                    }
                }
            )
            val stageOnly = PlanBPinnedVerificationEntry.runPinnedVerification(
                coordinator = unavailCoord,
                request = PlanBPinnedVerificationRequest(
                    sessionId = sid,
                    expectedSlot = "mt_refine_7b",
                    expectedQuantTag = "Q4_K_M",
                    approvedSha256 = q4Sha,
                    exportDir = exportDir,
                    confirmAndExportIfPassed = false,
                    generatedAtMs = 1_766_561_000_000L,
                    approvedModelRecord = telRecord
                )
            )
            assertTrue(stageOnly.passed)
            assertEquals("STAGE_ONLY", stageOnly.verificationScope)
            assertFalse(stageOnly.confirmAndExportRequested)
            assertTrue(stageOnly.pendingStagedOk)
            assertFalse(stageOnly.confirmedOk)
            assertFalse(stageOnly.confirmed)
            assertFalse(stageOnly.diskReadBackOk)
            assertFalse(stageOnly.diskReadBackMatched)
            assertFalse(stageOnly.exportOk)
            assertFalse(stageOnly.fullLifecyclePassed)
            assertNull(stageOnly.actualInputTokens)
            assertNull(stageOnly.actualOutputTokens)
            assertEquals(TOKEN_COUNT_STATUS_UNAVAILABLE, stageOnly.tokenCountStatus)
            assertTrue((stageOnly.estimatedMaxChunkTokens ?: 0) > 0)
            assertEquals(listOf(okJson), stageOnly.rawGeneratedOutputs)

            // 2. Backend reporting real llama tokenizer counts + FULL_CONFIRM_AND_EXPORT
            val realCoord = OfflineMeetingSummaryCoordinator(
                mtEngine = null,
                engineArbiter = EngineExclusiveArbiter(),
                summaryStore = store,
                releaseLiveEngines = {},
                loadSessionData = { Triple(s, utts, emptyList()) },
                discoverVariants = { listOf(variant) },
                computeSha256 = { f -> SessionSummaryStore.sha256Hex(f.readBytes()) },
                loadModelOp = { _, _, _ -> },
                releaseModelOp = {},
                trimMemoryOp = {},
                backendFactory = {
                    object : SuspendSummaryTextBackend {
                        override val backendId = "fake-llama"
                        override suspend fun generateSummaryJson(prompt: String, sessionId: String): String = okJson
                        override suspend fun generateSummaryJsonWithTelemetry(
                            prompt: String,
                            sessionId: String
                        ): SummaryBackendCallResult = SummaryBackendCallResult(
                            text = okJson,
                            rawText = "```json\n$okJson\n```",
                            actualInputTokens = 321,
                            actualOutputTokens = 87,
                            tokenCountStatus = TOKEN_COUNT_STATUS_ACTUAL_LLAMA,
                            prefillMs = 123.4,
                            decodeMs = 456.7,
                            tokensPerSec = 19.0,
                            truncationLikely = false
                        )
                    }
                }
            )
            val fullRes = PlanBPinnedVerificationEntry.runPinnedVerification(
                coordinator = realCoord,
                request = PlanBPinnedVerificationRequest(
                    sessionId = sid,
                    expectedSlot = "mt_refine_7b",
                    expectedQuantTag = "Q4_K_M",
                    approvedSha256 = q4Sha,
                    exportDir = exportDir,
                    confirmAndExportIfPassed = true,
                    generatedAtMs = 1_766_561_100_000L,
                    approvedModelRecord = telRecord
                )
            )
            assertTrue(fullRes.passed)
            assertEquals("FULL_CONFIRM_AND_EXPORT", fullRes.verificationScope)
            assertTrue(fullRes.confirmAndExportRequested)
            assertTrue(fullRes.pendingStagedOk)
            assertTrue(fullRes.confirmedOk)
            assertTrue(fullRes.diskReadBackOk)
            assertTrue(fullRes.exportOk)
            assertTrue(fullRes.fullLifecyclePassed)
            assertEquals(321, fullRes.actualInputTokens)
            assertEquals(87, fullRes.actualOutputTokens)
            assertEquals(TOKEN_COUNT_STATUS_ACTUAL_LLAMA, fullRes.tokenCountStatus)
            assertEquals(1, fullRes.perCallTelemetry.size)
            assertEquals("```json\n$okJson\n```", fullRes.rawGeneratedOutputs.single())

            // 3. Parse failure preserves rawGeneratedOutputs & failureSite
            val badRaw = "{not valid json"
            val parseFailCoord = OfflineMeetingSummaryCoordinator(
                mtEngine = null,
                engineArbiter = EngineExclusiveArbiter(),
                summaryStore = store,
                releaseLiveEngines = {},
                loadSessionData = { Triple(s, utts, emptyList()) },
                discoverVariants = { listOf(variant) },
                computeSha256 = { f -> SessionSummaryStore.sha256Hex(f.readBytes()) },
                loadModelOp = { _, _, _ -> },
                releaseModelOp = {},
                trimMemoryOp = {},
                backendFactory = {
                    object : SuspendSummaryTextBackend {
                        override val backendId = "fake-llama-bad"
                        override suspend fun generateSummaryJson(prompt: String, sessionId: String): String = badRaw
                        override suspend fun generateSummaryJsonWithTelemetry(
                            prompt: String,
                            sessionId: String
                        ): SummaryBackendCallResult = SummaryBackendCallResult(
                            text = badRaw,
                            rawText = badRaw,
                            actualInputTokens = 210,
                            actualOutputTokens = 1024,
                            tokenCountStatus = TOKEN_COUNT_STATUS_ACTUAL_LLAMA,
                            truncationLikely = true
                        )
                    }
                }
            )
            val failOutcome = PlanBPinnedVerificationEntry.runPinnedVerification(
                coordinator = parseFailCoord,
                request = PlanBPinnedVerificationRequest(
                    sessionId = sid,
                    expectedSlot = "mt_refine_7b",
                    expectedQuantTag = "Q4_K_M",
                    approvedSha256 = q4Sha,
                    confirmAndExportIfPassed = false,
                    generatedAtMs = 1_766_561_200_000L,
                    approvedModelRecord = telRecord
                )
            )
            assertFalse(failOutcome.passed)
            assertEquals("JSON_PARSE", failOutcome.failureSite?.stage)
            assertEquals(listOf(badRaw), failOutcome.rawGeneratedOutputs)
            assertEquals(listOf(badRaw), failOutcome.failureSite?.rawGeneratedOutputs)
            assertEquals(210, failOutcome.actualInputTokens)
            assertEquals(1024, failOutcome.actualOutputTokens)
            assertEquals(true, failOutcome.truncationOccurred)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `R50 24-item blind set passes 24 of 24 as regression suite`() {
        val lines = requireNotNull(javaClass.getResourceAsStream("/summary/r50_holdout_summary_blind.jsonl"))
            .bufferedReader(Charsets.UTF_8).use { it.readLines() }.filter { it.isNotBlank() }
        assertEquals(24, lines.size)

        var passed = 0
        val failures = mutableListOf<String>()
        for (line in lines) {
            val obj = StrictSummaryJsonParser.parse(line) as Map<*, *>
            val id = obj["id"] as String
            val expectedClass = obj["expected_class"] as String
            @Suppress("UNCHECKED_CAST")
            val rawUtts = obj["utterances"] as List<Map<String, Any?>>
            val utterances = rawUtts.map { u ->
                val src = u["source"] as String
                val zh = u["translation"] as String
                val startMs = (u["ms"] as Number).toLong()
                UtteranceEntity(
                    id = u["id"] as String,
                    sessionId = u["sessionId"] as String,
                    seqIndex = (u["sequence"] as Number).toInt(),
                    startMs = startMs,
                    endMs = startMs + 3_000L,
                    speakerClusterId = u["cluster"] as String,
                    danishRaw = src,
                    danishCorrected = src,
                    chineseTranslation = zh,
                    refinedTranslation = ""
                )
            }
            val candidateJson = obj["candidate_json"] as String
            val candidate = SessionSummaryGenerator.parseCandidateJson(candidateJson)
            val result = MeetingSummaryGroundingVerifier.verify(
                utterances = utterances,
                speakers = emptyList(),
                candidate = candidate,
                expectedSessionId = utterances.first().sessionId
            )
            val accepted = result.auditReport.passedStrictGate &&
                result.auditReport.missingCommitmentCoverageCount == 0 &&
                result.rejectedItems.none { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_EMPTY_SUMMARY_WITH_COMMITMENTS }
            val expectAccept = (expectedClass == "ACCEPT")
            if (accepted == expectAccept) {
                passed++
            } else {
                val reasons = result.rejectedItems.map { "${it.reasonCode}:${it.detail}" }
                failures += "$id (expected=$expectedClass, gotAccept=$accepted, reasons=$reasons)"
            }
        }
        assertTrue("R50 regression failures ($passed/24): ${failures.joinToString(" | ")}", failures.isEmpty())
        assertEquals(24, passed)
    }

    @Test
    fun `R51 26-item blind set passes 26 of 26 after R52 grounding fixes`() {
        val lines = requireNotNull(javaClass.getResourceAsStream("/summary/r51_holdout_summary_blind.jsonl"))
            .bufferedReader(Charsets.UTF_8).use { it.readLines() }.filter { it.isNotBlank() }
        assertEquals(26, lines.size)

        var passed = 0
        val failures = mutableListOf<String>()
        for (line in lines) {
            val obj = StrictSummaryJsonParser.parse(line) as Map<*, *>
            val id = obj["id"] as String
            val expectedClass = obj["expected_class"] as String
            @Suppress("UNCHECKED_CAST")
            val rawUtts = obj["utterances"] as List<Map<String, Any?>>
            val utterances = rawUtts.map { u ->
                val src = u["source"] as String
                val zh = u["translation"] as String
                val startMs = (u["ms"] as Number).toLong()
                UtteranceEntity(
                    id = u["id"] as String,
                    sessionId = u["sessionId"] as String,
                    seqIndex = (u["sequence"] as Number).toInt(),
                    startMs = startMs,
                    endMs = startMs + 3_000L,
                    speakerClusterId = u["cluster"] as String,
                    danishRaw = src,
                    danishCorrected = src,
                    chineseTranslation = zh,
                    refinedTranslation = ""
                )
            }
            val candidateJson = obj["candidate_json"] as String
            val candidate = SessionSummaryGenerator.parseCandidateJson(candidateJson)
            val result = MeetingSummaryGroundingVerifier.verify(
                utterances = utterances,
                speakers = emptyList(),
                candidate = candidate,
                expectedSessionId = utterances.first().sessionId
            )
            val accepted = result.auditReport.passedStrictGate &&
                result.auditReport.missingCommitmentCoverageCount == 0 &&
                result.rejectedItems.none { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_EMPTY_SUMMARY_WITH_COMMITMENTS }
            val expectAccept = (expectedClass == "ACCEPT")
            if (accepted == expectAccept) {
                passed++
            } else {
                val reasons = result.rejectedItems.map { "${it.reasonCode}:${it.detail}" }
                failures += "$id (expected=$expectedClass, gotAccept=$accepted, reasons=$reasons)"
            }
        }
        assertTrue("R51 regression failures ($passed/26): ${failures.joinToString(" | ")}", failures.isEmpty())
        assertEquals(26, passed)
    }

    @Test
    fun `superseding utterance with explicit new recipient rejects reverted old recipient`() {
        val utts = listOf(
            utt("u1", "recip_revert", 1, 1_000L, "A", "Per sender rapporten til Nadia.", "Per将报告发给Nadia。"),
            utt("u2", "recip_revert", 2, 5_000L, "B", "Ændring: send rapporten til Jakob i stedet.", "变更：改将报告发给Jakob。")
        )
        val revertedCand = CandidateMeetingSummary(
            actionItems = listOf(
                CandidateActionItem(
                    id = "a1",
                    text = "Per将报告发给Nadia。",
                    owner = "Per",
                    ownerGroundedIn = listOf("u1"),
                    polarity = SummaryPolarity.AFFIRMATIVE,
                    certainty = SummaryCertainty.CONFIRMED,
                    sourceUtteranceIds = listOf("u1", "u2"),
                    supersedesUtteranceIds = listOf("u1")
                )
            )
        )
        val res = MeetingSummaryGroundingVerifier.verify(utts, emptyList(), revertedCand, "recip_revert")
        assertFalse("Expected reverted superseded recipient to be rejected", res.auditReport.passedStrictGate)
        assertTrue(
            res.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_UNGROUNDED_RECIPIENT }
        )
    }

    @Test
    fun `generalized contrastive handover pivot accepts affirmative reassignment and still rejects negative post-pivot clause`() {
        // Positive similar-but-different: EN/DA/ZH contrastive handover
        val posUtts = listOf(
            utt("u1", "handover_pos", 1, 1_000L, "A", "Søren kalibrerer sensoren den 5. maj.", "Søren在5月5日校准传感器。"),
            utt("u2", "handover_pos", 2, 9_000L, "B", "Nej, desværre ikke denne uge, men Astrid tager opgaven og kalibrerer i stedet den 14. maj.", "不行，这周可惜没空，但是Astrid接手任务并改在5月14日校准。")
        )
        val posCand = CandidateMeetingSummary(
            actionItems = listOf(
                CandidateActionItem(
                    id = "a1",
                    text = "由Astrid在5月14日校准传感器。",
                    owner = "Astrid",
                    ownerGroundedIn = listOf("u2"),
                    dueText = "5月14日",
                    polarity = SummaryPolarity.AFFIRMATIVE,
                    certainty = SummaryCertainty.CONFIRMED,
                    sourceUtteranceIds = listOf("u1", "u2"),
                    supersedesUtteranceIds = listOf("u1")
                )
            )
        )
        val posRes = MeetingSummaryGroundingVerifier.verify(posUtts, emptyList(), posCand, "handover_pos")
        assertTrue("Expected affirmative post-pivot handover to pass, rejected=${posRes.rejectedItems}", posRes.auditReport.passedStrictGate)

        // Negative similar-but-different: post-pivot clause is itself negated -> MUST reject AFFIRMATIVE
        val negUtts = listOf(
            utt("u1", "handover_neg", 1, 1_000L, "A", "Nej, desværre ikke, men vi må ikke sende rapporten i år.", "不行，可惜不行，不过我们今年不得发送报告。")
        )
        val negCand = CandidateMeetingSummary(
            conclusions = listOf(
                CandidateSummaryEntry(
                    id = "c1",
                    text = "我们今年发送报告。",
                    polarity = SummaryPolarity.AFFIRMATIVE,
                    certainty = SummaryCertainty.CONFIRMED,
                    sourceUtteranceIds = listOf("u1")
                )
            )
        )
        val negRes = MeetingSummaryGroundingVerifier.verify(negUtts, emptyList(), negCand, "handover_neg")
        assertFalse("Expected negated post-pivot clause to reject AFFIRMATIVE", negRes.auditReport.passedStrictGate)
    }

    @Test
    fun `generalized issuance distribution verbs catch omitted second commitment and accept when covered`() {
        val utts = listOf(
            utt("u1", "dist_case", 1, 1_000L, "A", "Mikkel tjekker ventilationsanlægget i uge 32.", "Mikkel在第32周检查通风系统。"),
            utt("u2", "dist_case", 2, 7_000L, "B", "Ingrid udleverer også manualerne til holdet inden den 12. august.", "Ingrid还要在8月12日前向团队派发手册。")
        )
        val omittedCand = CandidateMeetingSummary(
            actionItems = listOf(
                CandidateActionItem(
                    id = "a1",
                    text = "Mikkel在第32周检查通风系统。",
                    owner = "Mikkel",
                    ownerGroundedIn = listOf("u1"),
                    dueText = "第32周",
                    polarity = SummaryPolarity.AFFIRMATIVE,
                    certainty = SummaryCertainty.CONFIRMED,
                    sourceUtteranceIds = listOf("u1")
                )
            )
        )
        val omittedRes = MeetingSummaryGroundingVerifier.verify(utts, emptyList(), omittedCand, "dist_case")
        assertFalse("Expected omitted issuance commitment to be caught", omittedRes.auditReport.passedStrictGate)
        assertTrue("u2" in omittedRes.auditReport.omittedCommitmentUtteranceIds)

        val coveredCand = omittedCand.copy(
            actionItems = omittedCand.actionItems + CandidateActionItem(
                id = "a2",
                text = "Ingrid在8月12日前向团队派发手册。",
                owner = "Ingrid",
                ownerGroundedIn = listOf("u2"),
                dueText = "8月12日前",
                polarity = SummaryPolarity.AFFIRMATIVE,
                certainty = SummaryCertainty.CONFIRMED,
                sourceUtteranceIds = listOf("u2")
            )
        )
        val coveredRes = MeetingSummaryGroundingVerifier.verify(utts, emptyList(), coveredCand, "dist_case")
        assertTrue("Expected covered dual commitment to pass, rejected=${coveredRes.rejectedItems}", coveredRes.auditReport.passedStrictGate)
        assertEquals(0, coveredRes.auditReport.missingCommitmentCoverageCount)
    }

    private fun session(id: String, title: String) = SessionEntity(
        id = id,
        mode = SessionModes.MEETING,
        audioSource = "MIC",
        title = title,
        createdAt = 1_766_561_000_000L,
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
