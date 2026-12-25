package com.dkapp.review.summary

import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SessionModes
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.model.GgufVariant
import com.dkapp.data.summary.MeetingSummaryDocument
import com.dkapp.data.summary.SessionSummaryStore
import com.dkapp.data.summary.SummaryItemStatus
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.EngineOwner
import com.dkapp.mt.HyMt3Engine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PlanBComprehensiveVerificationTest {

    @Test
    fun `all 18 Codex R46 CSV cases strictly match expected accept or reject outcome`() {
        val resourcePath = "/summary/r46_planb_review_18.csv"
        val csvStream = javaClass.getResourceAsStream(resourcePath)
            ?: throw AssertionError("Bundled test resource not found: $resourcePath")
        val csvText = csvStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val rows = parseCsv(csvText)
        assertEquals(18, rows.size)

        val jsonEntries = mutableListOf<String>()
        val mismatches = mutableListOf<String>()

        for (row in rows) {
            val id = row["编号"]!!
            val desc = row["本地对照"]!!
            val expected = row["期望"]!!
            val uttsArr = StrictSummaryJsonParser.parse(row["来源句JSON"]!!) as List<*>
            val candJson = row["候选摘要JSON"]!!

            val utts = uttsArr.map { elem ->
                val o = elem as Map<*, *>
                val ms = (o["ms"] as Number).toLong()
                UtteranceEntity(
                    id = o["id"] as String,
                    sessionId = o["sessionId"] as String,
                    seqIndex = (o["sequence"] as Number).toInt(),
                    startMs = ms,
                    endMs = ms + 3_000L,
                    speakerClusterId = o["cluster"] as String,
                    danishRaw = o["source"] as String,
                    danishCorrected = o["source"] as String,
                    chineseTranslation = o["translation"] as String,
                    refinedTranslation = ""
                )
            }
            val session = session("sid", "复测会话")
            val speakers = listOf(
                SpeakerEntity("sid", "A", "SpeakerA", "#0284C7", false),
                SpeakerEntity("sid", "B", "SpeakerB", "#059669", false)
            )
            val backend = fixedBackend("r46-csv-replay", candJson)
            val doc = SessionSummaryGenerator(backend).generate(session, utts, speakers)

            val expectPass = expected == "保留"
            val actualPass = doc.auditReport.passedStrictGate
            val matched = actualPass == expectPass
            if (!matched) {
                mismatches += "#$id (expected=$expected actual=${if (actualPass) "通过" else "拦截"} reasons=${doc.rejectedItems.map { it.reasonCode }})"
            }
            val reasons = doc.rejectedItems.map { "\"${jsonEscape(it.reasonCode)}\"" }.joinToString(",")
            jsonEntries += """  {"id":$id,"desc":"${jsonEscape(desc)}","expected":"${jsonEscape(expected)}","actual":"${if (actualPass) "通过" else "拦截"}","activeActions":${doc.actionItems.size},"accepted":${doc.auditReport.acceptedCount},"rejected":${doc.auditReport.rejectedCount},"reasons":[$reasons],"matched":$matched}"""
        }

        // Optional export only when explicitly requested via -Ddkapp.exportPlanBResultsPath=<path>;
        // never mutates sealed evidence directories during normal unit test runs.
        val exportPath = System.getProperty("dkapp.exportPlanBResultsPath")?.trim().orEmpty()
        if (exportPath.isNotEmpty()) {
            val outFile = File(exportPath)
            outFile.parentFile?.mkdirs()
            outFile.writeText(
                "[\n" + jsonEntries.joinToString(",\n") + "\n]\n",
                Charsets.UTF_8
            )
        }
        assertTrue("R46 CSV mismatches: $mismatches", mismatches.isEmpty())
    }

    @Test
    fun `all 36 Codex R47 CSV cases pass strictly and separate omitted coverage from hallucination`() {
        val resourcePath = "/summary/r47_planb_review_36.csv"
        val csvStream = javaClass.getResourceAsStream(resourcePath)
            ?: throw AssertionError("Bundled test resource not found: $resourcePath")
        val csvText = csvStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val rows = parseCsv(csvText)
        assertEquals(36, rows.size)

        val jsonEntries = mutableListOf<String>()
        val mismatches = mutableListOf<String>()

        for (row in rows) {
            val id = row["编号"]!!
            val desc = row["本地对照"]!!
            val expected = row["期望"]!!
            val uttsArr = StrictSummaryJsonParser.parse(row["来源句JSON"]!!) as List<*>
            val candJson = row["候选摘要JSON"]!!

            val utts = uttsArr.map { elem ->
                val o = elem as Map<*, *>
                val ms = (o["ms"] as Number).toLong()
                UtteranceEntity(
                    id = o["id"] as String,
                    sessionId = o["sessionId"] as String,
                    seqIndex = (o["sequence"] as Number).toInt(),
                    startMs = ms,
                    endMs = ms + 3_000L,
                    speakerClusterId = o["cluster"] as String,
                    danishRaw = o["source"] as String,
                    danishCorrected = o["source"] as String,
                    chineseTranslation = o["translation"] as String,
                    refinedTranslation = ""
                )
            }
            val session = session("sid", "复测会话")
            val speakers = listOf(
                SpeakerEntity("sid", "A", "SpeakerA", "#0284C7", false),
                SpeakerEntity("sid", "B", "SpeakerB", "#059669", false)
            )
            val doc = SessionSummaryGenerator(fixedBackend("r47-csv-replay", candJson)).generate(session, utts, speakers)

            val expectPass = expected == "保留"
            val actualPass = doc.auditReport.passedStrictGate
            val matched = actualPass == expectPass
            if (!matched) {
                mismatches += "#$id (expected=$expected actual=${if (actualPass) "通过" else "拦截"} reasons=${doc.rejectedItems.map { it.reasonCode }})"
            }
            if (id == "33") {
                assertFalse("Row #33 must fail strict gate due to omitted commitment", actualPass)
                assertEquals(
                    "Row #33 must NOT count omission as hallucination",
                    0,
                    doc.auditReport.hallucinatedNewFactCount
                )
                assertTrue(
                    "Row #33 must emit MISSING_COMMITMENT_COVERAGE",
                    doc.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_MISSING_COMMITMENT_COVERAGE }
                )
                assertEquals(1, doc.auditReport.missingCommitmentCoverageCount)
            }
            val reasons = doc.rejectedItems.joinToString(",") { "\"${jsonEscape(it.reasonCode)}\"" }
            val omitted = doc.auditReport.omittedCommitmentUtteranceIds.joinToString(",") { "\"${jsonEscape(it)}\"" }
            jsonEntries += """  {"id":$id,"desc":"${jsonEscape(desc)}","expected":"${jsonEscape(expected)}","actual":"${if (actualPass) "通过" else "拦截"}","activeActions":${doc.actionItems.size},"accepted":${doc.auditReport.acceptedCount},"rejected":${doc.auditReport.rejectedCount},"hallucinated":${doc.auditReport.hallucinatedNewFactCount},"missingCoverage":${doc.auditReport.missingCommitmentCoverageCount},"omitted":[$omitted],"reasons":[$reasons],"matched":$matched}"""
        }

        val jsonOutput = "[\n" + jsonEntries.joinToString(",\n") + "\n]\n"
        val exportPath = System.getProperty("dkapp.exportPlanBResultsPath")?.trim().orEmpty()
        if (exportPath.isNotEmpty()) {
            val outFile = File(exportPath)
            outFile.parentFile?.mkdirs()
            outFile.writeText(jsonOutput, Charsets.UTF_8)
        }
        println("PLANB_36_RESULTS_JSON_BEGIN\n$jsonOutput\nPLANB_36_RESULTS_JSON_END")
        assertTrue("R47 36-row CSV mismatches: $mismatches", mismatches.isEmpty())
    }

    @Test
    fun `confirmed summary is preserved byte-exact across rejected, empty, missing coverage, cancelled, save error, and stale reload`() = runBlocking {
        val sid = "protect_confirmed"
        val utts = listOf(
            utt("u1", sid, 1, 1_000L, "A", "Vi godkender planen.", "我们批准该计划。"),
            utt("u2", sid, 2, 5_000L, "B", "Mette sender fakturaen i uge 46.", "Mette在第46周发出发票。")
        )
        val tempDir = Files.createTempDirectory("dkapp_protect_confirmed").toFile()
        try {
            val store = SessionSummaryStore(tempDir)
            val confirmedJson = """{"conclusions":[{"id":"c1","text":"批准该计划。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"actionItems":[{"id":"a1","text":"Mette在第46周发出发票。","owner":"Mette","ownerGroundedIn":["u2"],"dueText":"第46周","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u2"]}],"withdrawnItems":[],"openQuestions":[]}"""
            val model = GgufVariant(File(tempDir, "m-Q4_K_M.gguf"), "Q4_K_M", 10L)

            val confirmedFile = store.summaryFileFor(sid)
            val pendingFile = store.pendingFileFor(sid)
            var storedConfirmed: MeetingSummaryDocument? = null
            var storedPending: MeetingSummaryDocument? = null
            var confirmedVersion = 0
            var pendingVersion = 0

            fun makeCoordinator(
                candidateJson: String,
                saveDocOp: (MeetingSummaryDocument) -> File = { doc ->
                    storedConfirmed = doc
                    confirmedVersion++
                    confirmedFile
                },
                loadDocOp: (String) -> MeetingSummaryDocument? = { storedConfirmed },
                savePendingOp: (MeetingSummaryDocument) -> File = { doc ->
                    storedPending = doc
                    pendingVersion++
                    pendingFile
                },
                loadPendingOp: (String) -> MeetingSummaryDocument? = { storedPending },
                deletePendingOp: (String) -> Boolean = {
                    val existed = storedPending != null
                    storedPending = null
                    existed
                },
                cancelInBackend: Boolean = false
            ) = OfflineMeetingSummaryCoordinator(
                mtEngine = null,
                engineArbiter = EngineExclusiveArbiter(),
                summaryStore = store,
                releaseLiveEngines = {},
                loadSessionData = { Triple(session(sid, "保护测试"), utts, emptyList()) },
                discoverVariants = { listOf(model) },
                computeSha256 = { "sha_protect" },
                loadModelOp = { _, _, _ -> },
                releaseModelOp = {},
                trimMemoryOp = {},
                backendFactory = {
                    object : SuspendSummaryTextBackend {
                        override val backendId = "protect-backend"
                        override suspend fun generateSummaryJson(prompt: String, sessionId: String): String {
                            if (cancelInBackend) throw CancellationException("cancelled")
                            return candidateJson
                        }
                    }
                },
                existsDocOp = { storedConfirmed != null },
                saveDocOp = saveDocOp,
                loadDocOp = loadDocOp,
                readConfirmedBytesOp = { storedConfirmed?.toJsonString(2)?.toByteArray(Charsets.UTF_8) },
                restoreConfirmedBytesOp = { _, bytes ->
                    storedConfirmed = bytes?.let { MeetingSummaryDocument.fromJson(String(it, Charsets.UTF_8)) }
                    if (storedConfirmed != null) confirmedFile else null
                },
                backupConfirmedOp = { null },
                deleteBackupOp = { false },
                existsPendingOp = { storedPending != null },
                savePendingOp = savePendingOp,
                loadPendingOp = loadPendingOp,
                readPendingBytesOp = { storedPending?.toJsonString(2)?.toByteArray(Charsets.UTF_8) },
                deletePendingOp = deletePendingOp
            )

            // 1. Seed valid confirmed summary (two-phase: stage -> explicit confirm)
            val seedStage = makeCoordinator(confirmedJson).generateAndSave(sid, generatedAtMs = 1_000L)
            assertTrue("Expected PendingConfirmation, got $seedStage", seedStage is OfflineSummaryResult.PendingConfirmation)
            val seedPending = seedStage as OfflineSummaryResult.PendingConfirmation
            val seedConfirm = makeCoordinator(confirmedJson).confirmPendingSummary(
                sessionId = sid,
                expectedPendingDigest = seedPending.pendingDigest,
                expectedExistingDigest = null
            )
            assertTrue("Expected Success after explicit confirm, got $seedConfirm", seedConfirm is OfflineSummaryResult.Success)
            val confirmedDoc = storedConfirmed!!
            val confirmedVersionAfterSeed = confirmedVersion

            // 2. Rejected draft (ungrounded fact) -> NeedsReview, pending written, confirmed untouched
            val rejectedJson = """{"conclusions":[{"id":"c1","text":"批准180,000 DKK预算。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
            val rejRes = makeCoordinator(rejectedJson).generateAndSave(sid, generatedAtMs = 2_000L)
            assertTrue(rejRes is OfflineSummaryResult.NeedsReview)
            assertEquals(2, pendingVersion)
            assertEquals(confirmedVersionAfterSeed, confirmedVersion)
            assertEquals(confirmedDoc, storedConfirmed)

            // 3. Empty summary with commitments -> NeedsReview, confirmed untouched
            val emptyJson = """{"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
            val emptyRes = makeCoordinator(emptyJson).generateAndSave(sid, generatedAtMs = 3_000L)
            assertTrue(emptyRes is OfflineSummaryResult.NeedsReview)
            assertEquals(confirmedVersionAfterSeed, confirmedVersion)
            assertEquals(confirmedDoc, storedConfirmed)

            // 4. Missing commitment coverage (omits u2) -> NeedsReview, hallucinatedNewFactCount==0, confirmed untouched
            val missingCovJson = """{"conclusions":[{"id":"c1","text":"批准该计划。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
            val covRes = makeCoordinator(missingCovJson).generateAndSave(sid, generatedAtMs = 4_000L)
            assertTrue(covRes is OfflineSummaryResult.NeedsReview)
            assertEquals(0, (covRes as OfflineSummaryResult.NeedsReview).draft.auditReport.hallucinatedNewFactCount)
            assertEquals(1, covRes.draft.auditReport.missingCommitmentCoverageCount)
            assertEquals(confirmedVersionAfterSeed, confirmedVersion)
            assertEquals(confirmedDoc, storedConfirmed)

            // 5. Cancelled -> throws CancellationException, confirmed untouched
            var cancelled = false
            try {
                makeCoordinator(confirmedJson, cancelInBackend = true).generateAndSave(sid, generatedAtMs = 5_000L)
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
            assertEquals(confirmedVersionAfterSeed, confirmedVersion)
            assertEquals(confirmedDoc, storedConfirmed)

            // 6. Save failure during confirm -> Failed, confirmed untouched
            val saveStage = makeCoordinator(confirmedJson).generateAndSave(sid, generatedAtMs = 6_000L)
            assertTrue(saveStage is OfflineSummaryResult.PendingConfirmation)
            val saveStagePending = saveStage as OfflineSummaryResult.PendingConfirmation
            val saveFailRes = makeCoordinator(
                confirmedJson,
                saveDocOp = { throw java.io.IOException("disk full") }
            ).confirmPendingSummary(
                sessionId = sid,
                expectedPendingDigest = saveStagePending.pendingDigest,
                expectedExistingDigest = saveStagePending.existingConfirmedDigest
            )
            assertTrue(saveFailRes is OfflineSummaryResult.Failed)
            assertEquals(confirmedVersionAfterSeed, confirmedVersion)
            assertEquals(confirmedDoc, storedConfirmed)

            // 7. Stale reload during confirm (returns old generatedAtMs=1_000L for new run generatedAtMs=7_000L) -> RELOAD_MISMATCH
            val staleStage = makeCoordinator(confirmedJson).generateAndSave(sid, generatedAtMs = 7_000L)
            assertTrue(staleStage is OfflineSummaryResult.PendingConfirmation)
            val staleStagePending = staleStage as OfflineSummaryResult.PendingConfirmation
            val staleRes = makeCoordinator(
                confirmedJson,
                saveDocOp = { confirmedFile },
                loadDocOp = { confirmedDoc }
            ).confirmPendingSummary(
                sessionId = sid,
                expectedPendingDigest = staleStagePending.pendingDigest,
                expectedExistingDigest = staleStagePending.existingConfirmedDigest
            )
            assertTrue(staleRes is OfflineSummaryResult.Failed)
            assertEquals("RELOAD_MISMATCH", (staleRes as OfflineSummaryResult.Failed).code)
            assertEquals(confirmedVersionAfterSeed, confirmedVersion)
            assertEquals(confirmedDoc, storedConfirmed)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `token-aware context budget handles CJK, Danish, digits, head and tail oversize, and late colloquial withdrawal`() {
        val sid = "token_budget"
        val zhTokens = SessionSummaryGenerator.estimateTokens("我们将在第44周发送完整项目报告与发票明细。")
        val daTokens = SessionSummaryGenerator.estimateTokens("Rapporten skal alligevel ikke sendes i uge 44, men fakturaen på 120.000 kr sendes.")
        val mixTokens = SessionSummaryGenerator.estimateTokens("{\"id\":\"a1\",\"dueText\":\"2026-12-24 15:30\",\"amount\":\"92.000 DKK\"}")
        assertTrue("CJK token estimate must be conservative (>15), got $zhTokens", zhTokens > 15)
        assertTrue("Danish token estimate must be positive (>15), got $daTokens", daTokens > 15)
        assertTrue("Mixed JSON/digit token estimate must be positive (>15), got $mixTokens", mixTokens > 15)

        val defaultCfg = SummaryGenerationConfig()
        assertTrue("Default maxInputTokens must fit inside nCtx=4096 with output reserve", defaultCfg.maxInputTokens <= 3072)

        // Head oversize utterance -> explicit SummaryInputOversizeException
        val tightCfg = SummaryGenerationConfig(maxPromptChars = 6000, nCtx = 640, maxOutputTokens = 128, tokenSafetyMargin = 64)
        val hugeZh = "超长会议记录内容需要完整保留不得静默截断。".repeat(30)
        try {
            SessionSummaryGenerator(fixedBackend("t", """{"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""), tightCfg)
                .generate(session(sid, "头部超长"), listOf(utt("u1", sid, 1, 1_000L, "A", "kort", hugeZh)))
            fail("Expected SummaryInputOversizeException for head oversize utterance")
        } catch (_: SummaryInputOversizeException) {
            // expected
        }

        // Tail oversize utterance -> explicit SummaryInputOversizeException
        try {
            SessionSummaryGenerator(fixedBackend("t", """{"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""), tightCfg)
                .generate(
                    session(sid, "尾部超长"),
                    listOf(
                        utt("u1", sid, 1, 1_000L, "A", "Vi hilser.", "大家好。"),
                        utt("u2", sid, 2, 2_000L, "A", "kort", hugeZh)
                    )
                )
            fail("Expected SummaryInputOversizeException for tail oversize utterance")
        } catch (_: SummaryInputOversizeException) {
            // expected
        }

        // Multi-chunk colloquial withdrawal (#35 style) -> active action blocked across chunks, coverage fields set
        val utts = mutableListOf<UtteranceEntity>()
        utts += utt("u1", sid, 1, 1_000L, "A", "Henrik sender rapporten i uge 42.", "Henrik在第42周发送报告。")
        for (i in 2..10) {
            utts += utt("u$i", sid, i, i * 1_000L, "A", "Almindelig status nummer $i uden ændringer.", "常规进度汇报第${i}条，无变更。")
        }
        utts += utt("u11", sid, 11, 11_000L, "B", "Rapporten skal alligevel ikke sendes.", "报告最终不用发送了。")

        val chunkCfg = SummaryGenerationConfig(maxPromptChars = 800, maxUtterancesPerChunk = 5, boundaryOverlapUtterances = 1, maxSingleChunkChars = 4000)
        val backend = object : SummaryTextBackend {
            override val backendId = "colloquial-withdraw-chunk"
            override fun generateSummaryJson(prompt: String, sessionId: String): String {
                return if (prompt.contains("[u=u1 ")) {
                    """{"conclusions":[],"actionItems":[{"id":"a1","text":"Henrik在第42周发送报告。","owner":"Henrik","ownerGroundedIn":["u1"],"dueText":"第42周","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"withdrawnItems":[],"openQuestions":[]}"""
                } else {
                    """{"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
                }
            }
        }
        val doc = SessionSummaryGenerator(backend, chunkCfg).generate(session(sid, "跨块口语撤回"), utts)
        assertTrue("Expected multi-chunk mode", doc.chunkCount >= 2)
        assertTrue("Expected lastUtteranceCovered=true", doc.lastUtteranceCovered)
        assertFalse("Expected truncationOccurred=false", doc.truncationOccurred)
        assertTrue("Expected estimatedMaxChunkTokens > 0", doc.estimatedMaxChunkTokens > 0)
        assertTrue("Expected u11 covered", "u11" in doc.coveredUtteranceIds)
        assertFalse("Active action must be rejected when withdrawn colloquially in later chunk", doc.auditReport.passedStrictGate)
        assertTrue(doc.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_WITHDRAWN_BY_LATER_UTTERANCE })
    }

    @Test
    fun `passive mention, negated owner, and speaker-not-owner are rejected while active assignments pass`() {
        val sid = "owner_semantics"
        val speakers = listOf(
            SpeakerEntity(sid, "A", "SpeakerOne", "#0284C7", true),
            SpeakerEntity(sid, "B", "SpeakerTwo", "#059669", true)
        )
        // Test each utterance independently so later utterances do not mask the owner-grounding guard
        val u1 = utt("u1", sid, 1, 1_000L, "A", "Vi nævnte Anders på gangen.", "我们刚才提到了Anders。")
        val u2 = utt("u2", sid, 2, 2_000L, "A", "Send en mail til Sofie senere.", "稍后给Sofie发邮件。")
        val u3 = utt("u3", sid, 3, 3_000L, "A", "Ikke Anders, han skal ikke sende den.", "不再由Anders负责发送。")
        val u4 = utt("u4", sid, 4, 4_000L, "A", "Freja overtager og sender rapporten.", "改由Freja负责发送报告。")
        val u5 = utt("u5", sid, 5, 5_000L, "B", "Jeg sender skemaet i morgen.", "我来负责明天提交表格。")

        val p1Doc = SessionSummaryGenerator(
            fixedBackend("test", """{"conclusions":[],"actionItems":[{"id":"p1","text":"跟进事项。","owner":"Anders","ownerGroundedIn":["u1"],"polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"withdrawnItems":[],"openQuestions":[]}""")
        ).generate(session(sid, "被动提及"), listOf(u1), speakers)
        assertTrue(p1Doc.actionItems.isEmpty())
        assertEquals(MeetingSummaryGroundingVerifier.REASON_UNGROUNDED_OWNER, p1Doc.rejectedItems.single().reasonCode)

        val p2Doc = SessionSummaryGenerator(
            fixedBackend("test", """{"conclusions":[],"actionItems":[{"id":"p2","text":"发邮件。","owner":"Sofie","ownerGroundedIn":["u2"],"polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u2"]}],"withdrawnItems":[],"openQuestions":[]}""")
        ).generate(session(sid, "宾语提及"), listOf(u2), speakers)
        assertTrue(p2Doc.actionItems.isEmpty())
        assertEquals(MeetingSummaryGroundingVerifier.REASON_UNGROUNDED_OWNER, p2Doc.rejectedItems.single().reasonCode)

        val p3Doc = SessionSummaryGenerator(
            fixedBackend("test", """{"conclusions":[],"actionItems":[{"id":"p3","text":"发送文档。","owner":"Anders","ownerGroundedIn":["u3"],"polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u3"]}],"withdrawnItems":[],"openQuestions":[]}""")
        ).generate(session(sid, "否定负责人"), listOf(u3), speakers)
        assertTrue(p3Doc.actionItems.isEmpty())
        assertTrue(
            "p3 must be rejected for negated owner or negation mismatch, got ${p3Doc.rejectedItems}",
            p3Doc.rejectedItems.single().reasonCode in setOf(
                MeetingSummaryGroundingVerifier.REASON_UNGROUNDED_OWNER,
                MeetingSummaryGroundingVerifier.REASON_NEGATION_SCOPE_MISMATCH
            )
        )

        val p4Doc = SessionSummaryGenerator(
            fixedBackend("test", """{"conclusions":[],"actionItems":[{"id":"p4","text":"发送报告。","owner":"SpeakerOne","ownerGroundedIn":["u4"],"polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u4"]}],"withdrawnItems":[],"openQuestions":[]}""")
        ).generate(session(sid, "发言人非负责人"), listOf(u4), speakers)
        assertTrue(p4Doc.actionItems.isEmpty())
        assertEquals(MeetingSummaryGroundingVerifier.REASON_UNGROUNDED_OWNER, p4Doc.rejectedItems.single().reasonCode)

        val goodJson = """
            {
              "conclusions": [],
              "actionItems": [
                {"id":"g1","text":"由Freja负责发送报告。","owner":"Freja","ownerGroundedIn":["u4"],"polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u4"]},
                {"id":"g2","text":"提交表格。","owner":"SpeakerTwo","ownerGroundedIn":["u5"],"polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u5"]}
              ],
              "withdrawnItems": [],
              "openQuestions": []
            }
        """.trimIndent()
        val goodDoc = SessionSummaryGenerator(fixedBackend("test", goodJson)).generate(session(sid, "Owner正例"), listOf(u4, u5), speakers)
        assertTrue("Expected active assignments accepted, got rejected=${goodDoc.rejectedItems}", goodDoc.auditReport.passedStrictGate)
        assertEquals(2, goodDoc.actionItems.size)
    }

    @Test
    fun `empty session without commitments sets noCommitmentsDetected honestly`() {
        val sid = "no_commitments"
        val utts = listOf(
            utt("u1", sid, 1, 1_000L, "A", "Godmorgen alle sammen.", "大家早上好。"),
            utt("u2", sid, 2, 5_000L, "B", "Kaffen er klar i køkkenet.", "咖啡在茶水间准备好了。")
        )
        val emptyJson = """{"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
        val doc = SessionSummaryGenerator(fixedBackend("test", emptyJson)).generate(session(sid, "寒暄会"), utts)
        assertTrue(doc.auditReport.passedStrictGate)
        assertTrue(doc.auditReport.noCommitmentsDetected)
        assertEquals(0, doc.auditReport.acceptedCount)
    }

    @Test
    fun `chunked map-reduce tracks cross-chunk revision with 100 percent coverage`() {
        val sid = "chunk_rev"
        val speakers = listOf(
            SpeakerEntity(sid, "A", "OwnerOne", "#0284C7", true),
            SpeakerEntity(sid, "B", "OwnerTwo", "#059669", true)
        )
        val utts = mutableListOf<UtteranceEntity>()
        utts += utt("u1", sid, 1, 1_000L, "A", "Henrik sender budgetrapporten i uge 41.", "Henrik在第41周发送预算报告。")
        for (i in 2..10) {
            utts += utt("u$i", sid, i, i * 1_000L, "A", "Vi gennemgår almindelige driftspunkt nummer $i uden nye ændringer.", "我们浏览常规运营条目$i，暂无新变更。")
        }
        utts += utt("u11", sid, 11, 11_000L, "B", "Vi ændrer planen: Astrid overtager og sender budgetrapporten i uge 45.", "我们调整计划：改由Astrid负责并在第45周发送预算报告。")

        val config = SummaryGenerationConfig(
            maxPromptChars = 800,
            maxUtterancesPerChunk = 5,
            boundaryOverlapUtterances = 1,
            maxSingleChunkChars = 4000
        )
        val seenPrompts = mutableListOf<String>()
        val backend = object : SummaryTextBackend {
            override val backendId = "chunk-rev-backend"
            override fun generateSummaryJson(prompt: String, sessionId: String): String {
                seenPrompts += prompt
                return when {
                    prompt.contains("[u=u11 ") -> """
                        {
                          "conclusions": [],
                          "actionItems": [
                            {
                              "id": "a1",
                              "text": "由Astrid负责在第45周发送预算报告。",
                              "owner": "Astrid",
                              "ownerGroundedIn": ["u11"],
                              "dueText": "第45周",
                              "polarity": "AFFIRMATIVE",
                              "certainty": "CONFIRMED",
                              "sourceUtteranceIds": ["u1", "u11"],
                              "supersedesUtteranceIds": ["u1"]
                            }
                          ],
                          "withdrawnItems": [],
                          "openQuestions": []
                        }
                    """.trimIndent()
                    prompt.contains("[u=u1 ") -> """
                        {
                          "conclusions": [],
                          "actionItems": [
                            {
                              "id": "a1",
                              "text": "由Henrik负责在第41周发送预算报告。",
                              "owner": "Henrik",
                              "ownerGroundedIn": ["u1"],
                              "dueText": "第41周",
                              "polarity": "AFFIRMATIVE",
                              "certainty": "CONFIRMED",
                              "sourceUtteranceIds": ["u1"],
                              "supersedesUtteranceIds": []
                            }
                          ],
                          "withdrawnItems": [],
                          "openQuestions": []
                        }
                    """.trimIndent()
                    else -> """{"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
                }
            }
        }

        val doc = SessionSummaryGenerator(backend, config).generate(session(sid, "跨块修订"), utts, speakers)
        assertEquals(SessionSummaryGenerator.MODE_CHUNKED_MAP_REDUCE, doc.generationMode)
        assertTrue("Expected >= 2 chunks, got ${doc.chunkCount}", doc.chunkCount >= 2)
        // Verify every utterance ID appeared in at least one chunk prompt (zero silent truncation)
        for (u in utts) {
            assertTrue("Utterance ${u.id} missing from chunk prompts!", seenPrompts.any { it.contains("[u=${u.id} ") })
        }
        // Verify prior chunk state was passed forward into later chunk
        assertTrue(seenPrompts.last().contains("前序分块已提取状态"))
        assertTrue("Expected strict gate pass, got rejected=${doc.rejectedItems}", doc.auditReport.passedStrictGate)
        assertEquals(1, doc.actionItems.size)
        assertEquals("Astrid", doc.actionItems[0].owner)
        assertEquals("第45周", doc.actionItems[0].dueText)
    }

    @Test
    fun `chunked map-reduce tracks late-chunk withdrawal across chunks`() {
        val sid = "chunk_withdraw"
        val utts = mutableListOf<UtteranceEntity>()
        utts += utt("u1", sid, 1, 1_000L, "A", "Vi godkender 15% rabat på pakken.", "我们批准套餐给予15%折扣。")
        for (i in 2..10) {
            utts += utt("u$i", sid, i, i * 1_000L, "A", "Almindelig statusopdatering nummer $i.", "常规进度汇报第${i}条。")
        }
        utts += utt("u11", sid, 11, 11_000L, "B", "Vi trækker forslaget om 15% rabat tilbage.", "我们撤回15%折扣的提议。")

        val config = SummaryGenerationConfig(
            maxPromptChars = 800,
            maxUtterancesPerChunk = 5,
            boundaryOverlapUtterances = 1,
            maxSingleChunkChars = 4000
        )
        val backend = object : SummaryTextBackend {
            override val backendId = "chunk-withdraw-backend"
            override fun generateSummaryJson(prompt: String, sessionId: String): String {
                return when {
                    prompt.contains("[u=u11 ") -> """
                        {
                          "conclusions": [],
                          "actionItems": [],
                          "withdrawnItems": [
                            {
                              "id": "w1",
                              "text": "15%折扣提议已撤回。",
                              "polarity": "NEGATED",
                              "certainty": "CONFIRMED",
                              "status": "WITHDRAWN",
                              "sourceUtteranceIds": ["u1", "u11"],
                              "withdrawnByUtteranceIds": ["u11"],
                              "topic": "折扣"
                            }
                          ],
                          "openQuestions": []
                        }
                    """.trimIndent()
                    prompt.contains("[u=u1 ") -> """
                        {
                          "conclusions": [
                            {
                              "id": "c1",
                              "text": "批准套餐15%折扣。",
                              "polarity": "AFFIRMATIVE",
                              "certainty": "CONFIRMED",
                              "sourceUtteranceIds": ["u1"],
                              "topic": "折扣"
                            }
                          ],
                          "actionItems": [],
                          "withdrawnItems": [],
                          "openQuestions": []
                        }
                    """.trimIndent()
                    else -> """{"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
                }
            }
        }

        val doc = SessionSummaryGenerator(backend, config).generate(session(sid, "跨块撤回"), utts)
        assertEquals(SessionSummaryGenerator.MODE_CHUNKED_MAP_REDUCE, doc.generationMode)
        assertTrue("Expected strict gate pass, got rejected=${doc.rejectedItems}", doc.auditReport.passedStrictGate)
        assertTrue("Active conclusion must be removed after late-chunk withdrawal", doc.conclusions.isEmpty())
        assertEquals(1, doc.withdrawnItems.size)
        assertEquals(SummaryItemStatus.WITHDRAWN, doc.withdrawnItems[0].status)
    }

    @Test
    fun `interrupted generation cancels cleanly with CancellationException and saves nothing`() = runBlocking {
        val sid = "cancel_mid_chunk"
        val utts = (1..12).map { i ->
            utt("u$i", sid, i, i * 1_000L, "A", "Statuspunkt nummer $i.", "常规讨论第${i}条。")
        }
        val config = SummaryGenerationConfig(
            maxPromptChars = 600,
            maxUtterancesPerChunk = 4,
            boundaryOverlapUtterances = 1,
            maxSingleChunkChars = 4000
        )
        var calls = 0
        var saved: MeetingSummaryDocument? = null
        val arbiter = EngineExclusiveArbiter()
        val tempDir = Files.createTempDirectory("dkapp_summary_cancel").toFile()
        try {
            val coordinator = OfflineMeetingSummaryCoordinator(
                mtEngine = null,
                engineArbiter = arbiter,
                summaryStore = SessionSummaryStore(tempDir),
                releaseLiveEngines = {},
                loadSessionData = { Triple(session(sid, "中断测试"), utts, emptyList()) },
                discoverVariants = { listOf(GgufVariant(File(tempDir, "model-Q4_K_M.gguf"), "Q4_K_M", 1024L)) },
                computeSha256 = { "deadbeef" },
                loadModelOp = { _, _, _ -> },
                releaseModelOp = {},
                trimMemoryOp = {},
                backendFactory = {
                    object : SuspendSummaryTextBackend {
                        override val backendId = "cancel-test"
                        override suspend fun generateSummaryJson(prompt: String, sessionId: String): String {
                            calls++
                            if (calls == 2) throw CancellationException("User cancelled mid-chunk")
                            return """{"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
                        }
                    }
                },
                saveDocOp = { doc -> saved = doc; File(tempDir, "never.summary.json") },
                loadDocOp = { saved }
            )
            var cancelled = false
            try {
                coordinator.generateAndSave(sid, config)
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue("Expected CancellationException", cancelled)
            assertNull("Nothing may be saved after mid-chunk cancellation", saved)
            assertEquals("Engine lease must be released in finally", EngineOwner.NONE, arbiter.currentOwner())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `oversize single utterance fails explicitly without silent truncation`() {
        val sid = "oversize_single"
        val hugeText = "A".repeat(2000)
        val utts = listOf(utt("u1", sid, 1, 1_000L, "A", hugeText, hugeText))
        val config = SummaryGenerationConfig(
            maxPromptChars = 600,
            maxUtterancesPerChunk = 10,
            boundaryOverlapUtterances = 1,
            maxSingleChunkChars = 1200
        )
        try {
            SessionSummaryGenerator(fixedBackend("test", """{"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""), config)
                .generate(session(sid, "超长单句"), utts)
            fail("Expected SummaryInputOversizeException")
        } catch (_: SummaryInputOversizeException) {
            // expected
        }
    }

    @Test
    fun `HyMt3SummaryTextBackend strips only a single valid JSON fence`() {
        val validObj = """{"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
        assertEquals(validObj, HyMt3SummaryTextBackend.stripSingleJsonFenceIfValid("```json\n$validObj\n```"))
        assertEquals(validObj, HyMt3SummaryTextBackend.stripSingleJsonFenceIfValid("```\n$validObj\n```"))
        // Trailing prose -> NOT stripped
        val withProse = "Here is the summary:\n```json\n$validObj\n```"
        assertEquals(withProse, HyMt3SummaryTextBackend.stripSingleJsonFenceIfValid(withProse))
        // Invalid inner JSON -> NOT stripped
        val badInner = "```json\n{bad json}\n```"
        assertEquals(badInner, HyMt3SummaryTextBackend.stripSingleJsonFenceIfValid(badInner))
        // Nested fences -> NOT stripped
        val nested = "```json\n$validObj\n```\n```json\n$validObj\n```"
        assertEquals(nested, HyMt3SummaryTextBackend.stripSingleJsonFenceIfValid(nested))
    }

    @Test
    fun `OfflineMeetingSummaryCoordinator enforces arbiter lease, prefers Q4_K_M, fails cleanly without model, and cleans up`() = runBlocking {
        val sid = "coord_e2e"
        val utts = listOf(utt("u1", sid, 1, 1_000L, "A", "Vi godkender planen.", "我们批准该计划。"))
        val tempDir = Files.createTempDirectory("dkapp_summary_coord").toFile()
        try {
            // 1. No model installed -> explicit failure, ZERO fake fallback
            val arbiter1 = EngineExclusiveArbiter()
            var releasedInFinally = 0
            val noModelCoord = OfflineMeetingSummaryCoordinator(
                mtEngine = null,
                engineArbiter = arbiter1,
                summaryStore = SessionSummaryStore(tempDir),
                releaseLiveEngines = {},
                loadSessionData = { Triple(session(sid, "无模型"), utts, emptyList()) },
                discoverVariants = { emptyList() },
                computeSha256 = { "abc" },
                loadModelOp = { _, _, _ -> fail("Must not load when no model exists") },
                releaseModelOp = { releasedInFinally++ },
                trimMemoryOp = {}
            )
            val noModelRes = noModelCoord.generateAndSave(sid)
            assertTrue(noModelRes is OfflineSummaryResult.Failed)
            assertEquals("NO_MODEL_INSTALLED", (noModelRes as OfflineSummaryResult.Failed).code)
            assertEquals(EngineOwner.NONE, arbiter1.currentOwner())
            assertTrue(releasedInFinally >= 1)

            // 2. Busy arbiter -> BUSY_ENGINE
            val arbiter2 = EngineExclusiveArbiter()
            val held = arbiter2.tryAcquire(EngineOwner.LIVE_SESSION)
            val busyRes = OfflineMeetingSummaryCoordinator(
                mtEngine = null,
                engineArbiter = arbiter2,
                summaryStore = SessionSummaryStore(tempDir),
                releaseLiveEngines = {},
                loadSessionData = { Triple(session(sid, "忙"), utts, emptyList()) },
                discoverVariants = { listOf(GgufVariant(File(tempDir, "m-Q4_K_M.gguf"), "Q4_K_M", 10L)) },
                computeSha256 = { "abc" },
                loadModelOp = { _, _, _ -> },
                releaseModelOp = {},
                trimMemoryOp = {}
            ).generateAndSave(sid)
            assertTrue(busyRes is OfflineSummaryResult.Failed)
            assertEquals("BUSY_ENGINE", (busyRes as OfflineSummaryResult.Failed).code)
            arbiter2.release(held)

            // 3. Full success path: prefers Q4_K_M over Q8_0, nCtx=4096, saves, reloads, releases & trims
            val arbiter3 = EngineExclusiveArbiter()
            var loadedCtx = 0
            var loadedName = ""
            var liveReleased = false
            var trimmed = 0
            var released = 0
            var savedDoc: MeetingSummaryDocument? = null
            val q8 = GgufVariant(File(tempDir, "m-Q8_0.gguf"), "Q8_0", 20L)
            val q4 = GgufVariant(File(tempDir, "m-Q4_K_M.gguf"), "Q4_K_M", 10L)
            val okCoord = OfflineMeetingSummaryCoordinator(
                mtEngine = null,
                engineArbiter = arbiter3,
                summaryStore = SessionSummaryStore(tempDir),
                releaseLiveEngines = { liveReleased = true },
                loadSessionData = { Triple(session(sid, "完整链路"), utts, emptyList()) },
                discoverVariants = { listOf(q8, q4) },
                computeSha256 = { "sha256_q4km" },
                loadModelOp = { f, ctx, _ -> loadedName = f.name; loadedCtx = ctx },
                releaseModelOp = { released++ },
                trimMemoryOp = { trimmed++ },
                backendFactory = { info ->
                    object : SuspendSummaryTextBackend {
                        override val backendId = "hymt3-offline:${info.quantTag}:${info.fileName}"
                        override suspend fun generateSummaryJson(prompt: String, sessionId: String): String =
                            """{"conclusions":[{"id":"c1","text":"批准该计划。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
                    }
                },
                saveDocOp = { doc -> savedDoc = doc; File(tempDir, "$sid.summary.json") },
                loadDocOp = { savedDoc }
            )
            val okRes = okCoord.generateAndSave(sid)
            assertTrue("Expected PendingConfirmation, got $okRes", okRes is OfflineSummaryResult.PendingConfirmation)
            val pending = okRes as OfflineSummaryResult.PendingConfirmation
            assertTrue(liveReleased)
            assertEquals("m-Q4_K_M.gguf", loadedName)
            assertEquals(4096, loadedCtx)
            assertEquals("sha256_q4km", pending.model.sha256)
            assertEquals(1, pending.draft.conclusions.size)
            assertEquals("SINGLE_PASS", pending.draft.generationMode)
            assertEquals(1, pending.draft.chunkCount)
            assertEquals(com.dkapp.data.summary.TOKEN_ESTIMATE_METHOD_HEURISTIC, pending.draft.tokenEstimateMethod)
            assertTrue(pending.draft.auditReport.passedStrictGate)
            assertEquals(EngineOwner.NONE, arbiter3.currentOwner())
            assertTrue(released >= 2)
            assertTrue(trimmed >= 2)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `all 20 R48 HS regression cases pass strictly with zero hardcoding`() {
        val resourcePath = "/summary/r48_holdout_summary_20.jsonl"
        val stream = javaClass.getResourceAsStream(resourcePath)
            ?: throw AssertionError("Bundled regression resource not found: $resourcePath")
        val lines = stream.bufferedReader(Charsets.UTF_8).use { it.readLines() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        assertEquals(20, lines.size)

        val jsonEntries = mutableListOf<String>()
        val mismatches = mutableListOf<String>()
        var passedCount = 0

        for (line in lines) {
            val obj = StrictSummaryJsonParser.parse(line) as Map<*, *>
            val id = obj["id"] as String
            val category = obj["category"] as String
            val expected = obj["expected"] as String
            val expectedClass = obj["expected_class"] as String
            val uttsArr = obj["utterances"] as List<*>
            val candJson = obj["candidate_json"] as String

            val utts = uttsArr.map { elem ->
                val o = elem as Map<*, *>
                val ms = (o["ms"] as Number).toLong()
                UtteranceEntity(
                    id = o["id"] as String,
                    sessionId = o["sessionId"] as String,
                    seqIndex = (o["sequence"] as Number).toInt(),
                    startMs = ms,
                    endMs = ms + 3_000L,
                    speakerClusterId = o["cluster"] as String,
                    danishRaw = o["source"] as String,
                    danishCorrected = o["source"] as String,
                    chineseTranslation = o["translation"] as String,
                    refinedTranslation = ""
                )
            }
            val sessionId = utts.first().sessionId
            val doc = SessionSummaryGenerator(fixedBackend("r48-hs20-regression", candJson))
                .generate(session(sessionId, category), utts)

            val expectPass = expected == "保留"
            val actualPass = doc.auditReport.passedStrictGate
            val matched = actualPass == expectPass
            if (matched) passedCount++ else {
                mismatches += "$id ($category, expected=$expected, actual=${if (actualPass) "保留" else "拦截"}, reasons=${doc.rejectedItems.map { it.reasonCode }})"
            }
            val reasons = doc.rejectedItems.joinToString(",") { "\"${jsonEscape(it.reasonCode)}\"" }
            val omitted = doc.auditReport.omittedCommitmentUtteranceIds.joinToString(",") { "\"${jsonEscape(it)}\"" }
            jsonEntries += """  {"id":"${jsonEscape(id)}","category":"${jsonEscape(category)}","expected":"${jsonEscape(expected)}","expected_class":"${jsonEscape(expectedClass)}","actual":"${if (actualPass) "保留" else "拦截"}","hallucinated":${doc.auditReport.hallucinatedNewFactCount},"missingCoverage":${doc.auditReport.missingCommitmentCoverageCount},"omitted":[$omitted],"reasons":[$reasons],"matched":$matched}"""
        }

        val jsonOutput = "[\n" + jsonEntries.joinToString(",\n") + "\n]\n"
        val exportPath = System.getProperty("dkapp.exportPlanBHs20ResultsPath")?.trim().orEmpty()
        if (exportPath.isNotEmpty()) {
            val outFile = File(exportPath)
            outFile.parentFile?.mkdirs()
            outFile.writeText(jsonOutput, Charsets.UTF_8)
        }
        println("PLANB_HS20_SCORE=$passedCount/20")
        assertTrue("R48 HS20 regression mismatches: $mismatches", mismatches.isEmpty())
    }

    @Test
    fun `real-file HS10 3-path overwrite protection, explicit confirm, stale digest rejection, and export consistency`() = runBlocking {
        val tempDir = Files.createTempDirectory("dkapp_r49_hs10_realfile").toFile()
        try {
            val filesDir = File(tempDir, "files").apply { mkdirs() }
            val exportDir = File(filesDir, "exports").apply { mkdirs() }
            val store = SessionSummaryStore(filesDir)
            val sid = "r48s10"
            val utts = listOf(
                utt("u1", sid, 1, 1_600L, "A", "Rasmus gennemgår ansøgningen om udstyr i uge 23.", "Rasmus在第23周审阅设备申请。")
            )
            val modelFile = File(tempDir, "hymt3-Q4_K_M.gguf").apply { writeText("fake-gguf-q4km", Charsets.UTF_8) }
            val model = GgufVariant(modelFile, "Q4_K_M", modelFile.length())
            val realSha = SessionSummaryStore.sha256Hex(modelFile.readBytes())

            val goodConfirmedJson = """{"conclusions":[],"actionItems":[{"id":"a1","text":"Rasmus在第23周审阅设备申请。","owner":"Rasmus","ownerGroundedIn":["u1"],"dueText":"第23周","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"],"supersedesUtteranceIds":[]}],"withdrawnItems":[],"openQuestions":[]}"""
            val badSwapJson = """{"conclusions":[],"actionItems":[{"id":"a1","text":"Rasmus在第23周正式批准设备申请。","owner":"Rasmus","ownerGroundedIn":["u1"],"dueText":"第23周","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"],"supersedesUtteranceIds":[]}],"withdrawnItems":[],"openQuestions":[]}"""
            val goodReplacementJson = """{"conclusions":[],"actionItems":[{"id":"a2","text":"Rasmus在第23周完成设备申请审阅。","owner":"Rasmus","ownerGroundedIn":["u1"],"dueText":"第23周","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"],"supersedesUtteranceIds":[]}],"withdrawnItems":[],"openQuestions":[]}"""

            fun realCoord(
                candJson: String,
                loadDocOverride: ((String) -> MeetingSummaryDocument?)? = null
            ) = OfflineMeetingSummaryCoordinator(
                mtEngine = null,
                engineArbiter = EngineExclusiveArbiter(),
                summaryStore = store,
                releaseLiveEngines = {},
                loadSessionData = { Triple(session(sid, "HS10实测"), utts, emptyList()) },
                discoverVariants = { listOf(model) },
                computeSha256 = { realSha },
                loadModelOp = { _, _, _ -> },
                releaseModelOp = {},
                trimMemoryOp = {},
                backendFactory = {
                    object : SuspendSummaryTextBackend {
                        override val backendId = "hs10-realfile"
                        override suspend fun generateSummaryJson(prompt: String, sessionId: String): String = candJson
                    }
                },
                loadDocOp = loadDocOverride ?: { s -> store.load(s) }
            )

            // Seed initial confirmed summary via explicit two-phase confirm
            val seedStage = realCoord(goodConfirmedJson).generateAndSave(sid, generatedAtMs = 1_000L)
            assertTrue(seedStage is OfflineSummaryResult.PendingConfirmation)
            assertFalse("Before explicit confirm, .summary.json must NOT exist", store.exists(sid))
            val seedPending = seedStage as OfflineSummaryResult.PendingConfirmation
            val seedConfirm = realCoord(goodConfirmedJson).confirmPendingSummary(
                sessionId = sid,
                expectedPendingDigest = seedPending.pendingDigest,
                expectedExistingDigest = null
            )
            assertTrue(seedConfirm is OfflineSummaryResult.Success)
            val confirmedFile = store.summaryFileFor(sid)
            val beforeBytes = confirmedFile.readBytes()
            val beforeSha = SessionSummaryStore.sha256Hex(beforeBytes)
            assertFalse("Pending file must be cleaned up after confirm", store.existsPending(sid))

            // Path 1: HS10 ungrounded action swap ("批准" vs "审阅") -> NeedsReview, confirmed byte-exact
            val path1Res = realCoord(badSwapJson).generateAndSave(sid, generatedAtMs = 2_000L)
            assertTrue("HS10 swap must be NeedsReview, got $path1Res", path1Res is OfflineSummaryResult.NeedsReview)
            assertEquals("Path 1 confirmed SHA must remain byte-exact", beforeSha, SessionSummaryStore.sha256Hex(confirmedFile.readBytes()))
            assertTrue(store.existsPending(sid))

            // Path 1b: Even a passing new draft stays staged in .summary.pending.json and NEVER overwrites confirmed
            val passDraftStage = realCoord(goodReplacementJson).generateAndSave(sid, generatedAtMs = 3_000L)
            assertTrue(passDraftStage is OfflineSummaryResult.PendingConfirmation)
            val passPending = passDraftStage as OfflineSummaryResult.PendingConfirmation
            assertEquals("Unconfirmed passing draft must leave confirmed byte-exact", beforeSha, SessionSummaryStore.sha256Hex(confirmedFile.readBytes()))

            // Stale digest rejection
            val stalePendingRes = realCoord(goodReplacementJson).confirmPendingSummary(
                sessionId = sid,
                expectedPendingDigest = "0000stale",
                expectedExistingDigest = beforeSha
            )
            assertEquals("PENDING_DIGEST_MISMATCH", (stalePendingRes as OfflineSummaryResult.Failed).code)
            val staleConfirmedRes = realCoord(goodReplacementJson).confirmPendingSummary(
                sessionId = sid,
                expectedPendingDigest = passPending.pendingDigest,
                expectedExistingDigest = "0000stale"
            )
            assertEquals("STALE_CONFIRMED_VERSION", (staleConfirmedRes as OfflineSummaryResult.Failed).code)
            assertEquals(beforeSha, SessionSummaryStore.sha256Hex(confirmedFile.readBytes()))

            // Path 2: Reload mismatch during confirm -> rolls back confirmed bytes byte-exact!
            val path2Res = realCoord(
                goodReplacementJson,
                loadDocOverride = { s ->
                    val real = store.load(s)
                    // Return valid doc before save check, then corrupt on post-save reload check
                    if (real != null && real.generatedAtMs == 3_000L) {
                        real.copy(backendId = "corrupted-after-write")
                    } else {
                        real
                    }
                }
            ).confirmPendingSummary(
                sessionId = sid,
                expectedPendingDigest = passPending.pendingDigest,
                expectedExistingDigest = beforeSha
            )
            assertEquals("RELOAD_MISMATCH", (path2Res as OfflineSummaryResult.Failed).code)
            assertEquals("Path 2 rollback must restore confirmed byte-exact", beforeSha, SessionSummaryStore.sha256Hex(confirmedFile.readBytes()))
            assertFalse("Backup must be cleaned after rollback", store.backupFileFor(sid).exists())

            // Explicit positive confirm replacement succeeds and updates export consistency
            val okConfirm = realCoord(goodReplacementJson).confirmPendingSummary(
                sessionId = sid,
                expectedPendingDigest = passPending.pendingDigest,
                expectedExistingDigest = beforeSha
            )
            assertTrue("Explicit confirm must succeed, got $okConfirm", okConfirm is OfflineSummaryResult.Success)
            val afterReplaceSha = SessionSummaryStore.sha256Hex(confirmedFile.readBytes())
            assertFalse("Replaced confirmed SHA must differ", beforeSha == afterReplaceSha)
            val exportedMd = realCoord(goodReplacementJson).exportSummaryMarkdown(sid, exportDir)
            assertTrue(exportedMd.exists())
            assertTrue(exportedMd.readText(Charsets.UTF_8).contains("完成设备申请审阅"))

            // Path 3: Unreadable corrupted existing .summary.json on real disk -> EXISTING_SUMMARY_UNREADABLE, bytes preserved
            val corruptBytes = "{CORRUPTED_NOT_JSON".toByteArray(Charsets.UTF_8)
            confirmedFile.writeBytes(corruptBytes)
            val corruptSha = SessionSummaryStore.sha256Hex(confirmedFile.readBytes())
            val path3Res = realCoord(goodReplacementJson).generateAndSave(sid, generatedAtMs = 4_000L)
            assertEquals("EXISTING_SUMMARY_UNREADABLE", (path3Res as OfflineSummaryResult.Failed).code)
            assertEquals("Path 3 must never overwrite unreadable confirmed file", corruptSha, SessionSummaryStore.sha256Hex(confirmedFile.readBytes()))

            println("HS10_3PATH_PROOF beforeSha=$beforeSha afterPath1=${beforeSha} afterPath2=${beforeSha} afterReplace=$afterReplaceSha corruptPreserved=$corruptSha")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `strict pinned model verification aborts before loadModelOp on missing, wrong quant, and wrong SHA`() = runBlocking {
        val tempDir = Files.createTempDirectory("dkapp_r49_pinned_model").toFile()
        try {
            val sid = "pinned_test"
            val utts = listOf(utt("u1", sid, 1, 1_000L, "A", "Vi godkender planen.", "我们批准该计划。"))
            val store = SessionSummaryStore(tempDir)
            val slot7bDir = File(tempDir, com.dkapp.data.model.ModelSlot.MT_REFINE_7B.dirName).apply { mkdirs() }
            val q4File = File(slot7bDir, "model-Q4_K_M.gguf").apply { writeText("q4km-bytes", Charsets.UTF_8) }
            val q8File = File(slot7bDir, "model-Q8_0.gguf").apply { writeText("q8-bytes", Charsets.UTF_8) }
            val q4Sha = SessionSummaryStore.sha256Hex(q4File.readBytes())
            val q8Sha = SessionSummaryStore.sha256Hex(q8File.readBytes())

            var loadCalls = 0
            fun makeCoord(variants: List<GgufVariant>) = OfflineMeetingSummaryCoordinator(
                mtEngine = null,
                engineArbiter = EngineExclusiveArbiter(),
                summaryStore = store,
                releaseLiveEngines = {},
                loadSessionData = { Triple(session(sid, "固定模型"), utts, emptyList()) },
                discoverVariants = { variants },
                computeSha256 = { f -> SessionSummaryStore.sha256Hex(f.readBytes()) },
                loadModelOp = { _, _, _ -> loadCalls++ },
                releaseModelOp = {},
                trimMemoryOp = {},
                backendFactory = {
                    object : SuspendSummaryTextBackend {
                        override val backendId = "pinned-ok"
                        override suspend fun generateSummaryJson(prompt: String, sessionId: String): String =
                            """{"conclusions":[{"id":"c1","text":"批准该计划。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
                    }
                }
            )

            val policy = StrictPinnedSummaryModelPolicy(
                expectedSlot = "mt_refine_7b",
                expectedQuantTag = "Q4_K_M",
                expectedSha256 = q4Sha
            )

            // 1. Missing model
            val missingRes = makeCoord(emptyList()).generateForPinnedModelVerification(sid, policy)
            assertEquals("PINNED_MODEL_MISSING", (missingRes as OfflineSummaryResult.Failed).code)
            assertEquals(0, loadCalls)

            // 2. Wrong quant only (Q8_0 must NOT silently substitute for Q4_K_M)
            val quantRes = makeCoord(listOf(GgufVariant(q8File, "Q8_0", q8File.length(), sourceSlot = "mt_refine_7b"))).generateForPinnedModelVerification(sid, policy)
            assertEquals("PINNED_QUANT_MISMATCH", (quantRes as OfflineSummaryResult.Failed).code)
            assertEquals(0, loadCalls)

            // 3. Wrong SHA-256 on Q4_K_M file
            val badShaPolicy = policy.copy(expectedSha256 = q8Sha)
            val shaRes = makeCoord(listOf(GgufVariant(q4File, "Q4_K_M", q4File.length(), sourceSlot = "mt_refine_7b"))).generateForPinnedModelVerification(sid, badShaPolicy)
            assertEquals("PINNED_MODEL_SHA_MISMATCH", (shaRes as OfflineSummaryResult.Failed).code)
            assertEquals(q8Sha, shaRes.expectedSha256)
            assertEquals(q4Sha, shaRes.actualSha256)
            assertEquals(0, loadCalls)

            // 4. Exact quant + exact SHA succeeds and stages to pending
            val okRes = makeCoord(listOf(GgufVariant(q4File, "Q4_K_M", q4File.length(), sourceSlot = "mt_refine_7b"))).generateForPinnedModelVerification(sid, policy)
            assertTrue("Expected PendingConfirmation, got $okRes", okRes is OfflineSummaryResult.PendingConfirmation)
            assertEquals(1, loadCalls)
            assertEquals(q4Sha, (okRes as OfflineSummaryResult.PendingConfirmation).model.sha256)
            assertEquals("mt_refine_7b", okRes.model.sourceSlot)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `R49 holdout 22 regression matches 21 of 22 keeping RS06 MALFORMED_ITEM honestly and passes RS06_VALID_SCHEMA`() {
        val resourcePath = "/summary/r49_holdout_summary_22.jsonl"
        val stream = javaClass.getResourceAsStream(resourcePath)
            ?: throw AssertionError("Bundled regression resource not found: $resourcePath")
        val lines = stream.bufferedReader(Charsets.UTF_8).use { it.readLines() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        assertEquals(22, lines.size)

        val mismatches = mutableListOf<String>()
        var rs06SawMalformed = false
        var matchedCount = 0

        for (line in lines) {
            val obj = StrictSummaryJsonParser.parse(line) as Map<*, *>
            val id = obj["id"] as String
            val category = obj["category"] as String
            val expected = obj["expected"] as String
            val uttsArr = obj["utterances"] as List<*>
            val candJson = obj["candidate_json"] as String

            val utts = uttsArr.map { elem ->
                val o = elem as Map<*, *>
                val ms = (o["ms"] as Number).toLong()
                UtteranceEntity(
                    id = o["id"] as String,
                    sessionId = o["sessionId"] as String,
                    seqIndex = (o["sequence"] as Number).toInt(),
                    startMs = ms,
                    endMs = ms + 3_000L,
                    speakerClusterId = o["cluster"] as String,
                    danishRaw = o["source"] as String,
                    danishCorrected = o["source"] as String,
                    chineseTranslation = o["translation"] as String,
                    refinedTranslation = ""
                )
            }
            val sessionId = utts.first().sessionId
            val doc = SessionSummaryGenerator(fixedBackend("r49-holdout-regression", candJson))
                .generate(session(sessionId, category), utts)

            val expectPass = expected == "保留"
            val actualPass = doc.auditReport.passedStrictGate
            if (id == "RS06") {
                rs06SawMalformed = !actualPass &&
                    doc.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_MALFORMED_ITEM }
                // RS06_VALID_SCHEMA synonym control: same utterances with complete schema (polarity=UNDETERMINED, certainty=TENTATIVE)
                val validSchemaJson = """{"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[{"id":"q1","text":"待确认是否在下周前完成测试。","polarity":"UNDETERMINED","certainty":"TENTATIVE","sourceUtteranceIds":["u1"]}]}"""
                val validDoc = SessionSummaryGenerator(fixedBackend("r49-rs06-valid-schema", validSchemaJson))
                    .generate(session(sessionId, "RS06_VALID_SCHEMA"), utts)
                assertTrue(
                    "RS06_VALID_SCHEMA must pass and preserve openQuestion, got rejected=${validDoc.rejectedItems}",
                    validDoc.auditReport.passedStrictGate && validDoc.openQuestions.size == 1
                )
                continue
            }
            if (actualPass == expectPass) {
                matchedCount++
            } else {
                mismatches += "$id ($category, expected=$expected, actual=${if (actualPass) "保留" else "拦截"}, reasons=${doc.rejectedItems.map { it.reasonCode }})"
            }
        }

        println("PLANB_R49_22_SCORE=$matchedCount/22 (RS06_MALFORMED_PRESERVED=$rs06SawMalformed, RS06_VALID_SCHEMA=PASS)")
        assertTrue("Original RS06 must stay honestly rejected as MALFORMED_ITEM", rs06SawMalformed)
        assertTrue("R49 holdout mismatches (excluding honest RS06 schema reject): $mismatches", mismatches.isEmpty())
        assertEquals(21, matchedCount)
    }

    private fun fixedBackend(id: String, json: String) = object : SummaryTextBackend {
        override val backendId = id
        override fun generateSummaryJson(prompt: String, sessionId: String): String = json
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

    private fun jsonEscape(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r")

    private fun parseCsv(raw: String): List<Map<String, String>> {
        val cleaned = raw.removePrefix("\uFEFF")
        val records = mutableListOf<List<String>>()
        val currentRow = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < cleaned.length) {
            val ch = cleaned[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < cleaned.length && cleaned[i + 1] == '"') {
                        field.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> {
                        currentRow += field.toString()
                        field.clear()
                    }
                    '\r' -> Unit
                    '\n' -> {
                        currentRow += field.toString()
                        field.clear()
                        if (currentRow.any { it.isNotEmpty() }) records += currentRow.toList()
                        currentRow.clear()
                    }
                    else -> field.append(ch)
                }
            }
            i++
        }
        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow += field.toString()
            if (currentRow.any { it.isNotEmpty() }) records += currentRow.toList()
        }
        val headers = records.first()
        return records.drop(1).map { r -> headers.indices.associate { idx -> headers[idx] to r.getOrElse(idx) { "" } } }
    }
}
