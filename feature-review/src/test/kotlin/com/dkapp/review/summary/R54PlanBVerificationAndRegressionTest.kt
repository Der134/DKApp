package com.dkapp.review.summary

import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.summary.SummaryCertainty
import com.dkapp.data.summary.SummaryItemStatus
import com.dkapp.data.summary.SummaryPolarity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class R54PlanBVerificationAndRegressionTest {

    @Test
    fun `R53 30-item blind set passes 30 of 30 on R54 fixed replay (immutable R53 first-run remains 28 of 30)`() {
        val lines = requireNotNull(javaClass.getResourceAsStream("/summary/r53_holdout_summary_blind.jsonl"))
            .bufferedReader(Charsets.UTF_8).use { it.readLines() }.filter { it.isNotBlank() }
        assertEquals(30, lines.size)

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
            val reasons = result.rejectedItems.map { "${it.reasonCode}:${it.detail}" }
            val ok = (accepted == expectAccept)
            println("R53_REPLAY $id | expected=$expectedClass | gotAccept=$accepted | ok=$ok | reasons=$reasons")
            if (ok) {
                passed++
            } else {
                failures += "$id (expected=$expectedClass, gotAccept=$accepted, reasons=$reasons)"
            }
        }
        println("R53_REPLAY_SUMMARY passed=$passed/30 failures=${failures.size}")
        assertTrue("R53 regression failures ($passed/30): ${failures.joinToString(" | ")}", failures.isEmpty())
        assertEquals(30, passed)
    }

    @Test
    fun `same-day same-category location swap is rejected for unseen cities while valid pair and clause reorder pass`() {
        val utts = listOf(
            utt("u1", "r54_sameday", 1, 1_000L, "A", "Freja udskifter filteret i pumpehuset i Fredericia den 3. september.", "Freja在9月3日更换弗雷德里西亚泵房的滤芯。"),
            utt("u2", "r54_sameday", 2, 7_000L, "B", "Mikkel udskifter filteret i pumpehuset i Svendborg den 3. september.", "Mikkel在9月3日更换斯文堡泵房的滤芯。")
        )

        // Swapped Chinese locations on the exact same date and task category -> MUST REJECT
        val swapped = MeetingSummaryGroundingVerifier.verify(
            utts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "Freja在9月3日更换斯文堡泵房的滤芯。",
                        owner = "Freja",
                        ownerGroundedIn = listOf("u1"),
                        dueText = "9月3日",
                        sourceUtteranceIds = listOf("u1")
                    ),
                    CandidateActionItem(
                        id = "a2",
                        text = "Mikkel在9月3日更换弗雷德里西亚泵房的滤芯。",
                        owner = "Mikkel",
                        ownerGroundedIn = listOf("u2"),
                        dueText = "9月3日",
                        sourceUtteranceIds = listOf("u2")
                    )
                )
            ),
            "r54_sameday"
        )
        assertFalse("Same-day location swap must be rejected", swapped.auditReport.passedStrictGate)
        assertTrue(
            "Expected HALLUCINATED_NEW_FACT on both swapped items, got ${swapped.rejectedItems}",
            swapped.rejectedItems.count { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_HALLUCINATED_NEW_FACT } == 2
        )

        // Valid pair with clause reordering -> MUST ACCEPT
        val validReorder = MeetingSummaryGroundingVerifier.verify(
            utts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "在弗雷德里西亚泵房更换滤芯的工作由Freja于9月3日完成。",
                        owner = "Freja",
                        ownerGroundedIn = listOf("u1"),
                        dueText = "9月3日",
                        sourceUtteranceIds = listOf("u1")
                    ),
                    CandidateActionItem(
                        id = "a2",
                        text = "9月3日，Mikkel负责斯文堡泵房的滤芯更换。",
                        owner = "Mikkel",
                        ownerGroundedIn = listOf("u2"),
                        dueText = "9月3日",
                        sourceUtteranceIds = listOf("u2")
                    )
                )
            ),
            "r54_sameday"
        )
        assertTrue("Valid same-day pair with clause reorder must pass: ${validReorder.rejectedItems}", validReorder.auditReport.passedStrictGate)
    }

    @Test
    fun `Danish location swap across uncited utterance is rejected without hardcoding city names`() {
        val utts = listOf(
            utt("u1", "r54_da_loc", 1, 1_000L, "A", "Astrid inspicerer rampen i Ringsted den 4. oktober.", "Astrid inspects the ramp in Ringsted on October 4."),
            utt("u2", "r54_da_loc", 2, 6_000L, "B", "Kasper inspicerer rampen i Slagelse den 6. oktober.", "Kasper inspects the ramp in Slagelse on October 6.")
        )
        val swappedDa = MeetingSummaryGroundingVerifier.verify(
            utts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "Astrid inspects the ramp in Slagelse on October 4.",
                        owner = "Astrid",
                        ownerGroundedIn = listOf("u1"),
                        dueText = "October 4",
                        sourceUtteranceIds = listOf("u1")
                    ),
                    CandidateActionItem(
                        id = "a2",
                        text = "Kasper inspects the ramp in Ringsted on October 6.",
                        owner = "Kasper",
                        ownerGroundedIn = listOf("u2"),
                        dueText = "October 6",
                        sourceUtteranceIds = listOf("u2")
                    )
                )
            ),
            "r54_da_loc"
        )
        assertFalse("Danish/English uncited location swap must be rejected", swappedDa.auditReport.passedStrictGate)
        assertTrue(
            "Expected HALLUCINATED_NEW_FACT, got ${swappedDa.rejectedItems}",
            swappedDa.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_HALLUCINATED_NEW_FACT }
        )
    }

    @Test
    fun `scoped single-task revision accepts updated task plus unchanged task and rejects stale date cross-task leak omission and owner swap`() {
        val utts = listOf(
            utt("u1", "r54_scoped", 1, 1_000L, "A", "Signe tester alarmsystemet på værkstedet i Skive den 10. juni.", "Signe在6月10日测试斯基沃车间的报警系统。"),
            utt("u2", "r54_scoped", 2, 6_000L, "A", "Signe afleverer også sikkerhedsnøglerne i Holstebro den 15. juni.", "Signe还要在6月15日交付霍尔斯特布罗的安全钥匙。"),
            utt("u3", "r54_scoped", 3, 18_000L, "B", "Alarmtesten i Skive flyttes til den 20. juni, men nøgleafleveringen i Holstebro ligger fast.", "斯基沃的报警测试改到6月20日，但霍尔斯特布罗的安全钥匙交付时间不变。")
        )

        // 1. Valid: updated task 1 (ownerGroundedIn u1, cites u1+u3, supersedes u1) + unchanged task 2 (cites u2)
        val okRes = MeetingSummaryGroundingVerifier.verify(
            utts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "Signe在6月20日测试斯基沃车间的报警系统。",
                        owner = "Signe",
                        ownerGroundedIn = listOf("u1"),
                        dueText = "6月20日",
                        sourceUtteranceIds = listOf("u1", "u3"),
                        supersedesUtteranceIds = listOf("u1")
                    ),
                    CandidateActionItem(
                        id = "a2",
                        text = "Signe在6月15日交付霍尔斯特布罗的安全钥匙。",
                        owner = "Signe",
                        ownerGroundedIn = listOf("u2"),
                        dueText = "6月15日",
                        sourceUtteranceIds = listOf("u2")
                    )
                )
            ),
            "r54_scoped"
        )
        assertTrue("Valid scoped single-task revision must pass: ${okRes.rejectedItems}", okRes.auditReport.passedStrictGate)

        // 2. Stale old date kept on task 1 -> MUST REJECT
        val staleRes = MeetingSummaryGroundingVerifier.verify(
            utts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "Signe在6月10日测试斯基沃车间的报警系统。",
                        owner = "Signe",
                        ownerGroundedIn = listOf("u1"),
                        dueText = "6月10日",
                        sourceUtteranceIds = listOf("u1")
                    ),
                    CandidateActionItem(
                        id = "a2",
                        text = "Signe在6月15日交付霍尔斯特布罗的安全钥匙。",
                        owner = "Signe",
                        ownerGroundedIn = listOf("u2"),
                        dueText = "6月15日",
                        sourceUtteranceIds = listOf("u2")
                    )
                )
            ),
            "r54_scoped"
        )
        assertFalse("Stale old date after revision must be rejected", staleRes.auditReport.passedStrictGate)
        assertTrue(staleRes.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_SUPERSEDED_BY_LATER_UTTERANCE })

        // 3. Cross-task date leak (task 2 wrongly given 6月20日 without citing u3) -> MUST REJECT
        val leakNoCite = MeetingSummaryGroundingVerifier.verify(
            utts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "Signe在6月20日测试斯基沃车间的报警系统。",
                        owner = "Signe",
                        ownerGroundedIn = listOf("u1"),
                        dueText = "6月20日",
                        sourceUtteranceIds = listOf("u1", "u3"),
                        supersedesUtteranceIds = listOf("u1")
                    ),
                    CandidateActionItem(
                        id = "a2",
                        text = "Signe在6月20日交付霍尔斯特布罗的安全钥匙。",
                        owner = "Signe",
                        ownerGroundedIn = listOf("u2"),
                        dueText = "6月20日",
                        sourceUtteranceIds = listOf("u2")
                    )
                )
            ),
            "r54_scoped"
        )
        assertFalse("Cross-task date leak without citing u3 must be rejected", leakNoCite.auditReport.passedStrictGate)
        assertTrue(leakNoCite.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_HALLUCINATED_NEW_FACT })

        // 4. Cross-task date leak (task 2 cites u2+u3 to sneak in task 1's revised date 6月20日) -> MUST REJECT
        val leakWithCite = MeetingSummaryGroundingVerifier.verify(
            utts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "Signe在6月20日测试斯基沃车间的报警系统。",
                        owner = "Signe",
                        ownerGroundedIn = listOf("u1"),
                        dueText = "6月20日",
                        sourceUtteranceIds = listOf("u1", "u3"),
                        supersedesUtteranceIds = listOf("u1")
                    ),
                    CandidateActionItem(
                        id = "a2",
                        text = "Signe在6月20日交付霍尔斯特布罗的安全钥匙。",
                        owner = "Signe",
                        ownerGroundedIn = listOf("u2"),
                        dueText = "6月20日",
                        sourceUtteranceIds = listOf("u2", "u3"),
                        supersedesUtteranceIds = listOf("u2")
                    )
                )
            ),
            "r54_scoped"
        )
        assertFalse("Cross-task date leak even when citing u3 must be rejected", leakWithCite.auditReport.passedStrictGate)

        // 5. Dropping unchanged task 2 -> MUST REJECT as MISSING_COMMITMENT_COVERAGE
        val dropTask2 = MeetingSummaryGroundingVerifier.verify(
            utts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "Signe在6月20日测试斯基沃车间的报警系统。",
                        owner = "Signe",
                        ownerGroundedIn = listOf("u1"),
                        dueText = "6月20日",
                        sourceUtteranceIds = listOf("u1", "u3"),
                        supersedesUtteranceIds = listOf("u1")
                    )
                )
            ),
            "r54_scoped"
        )
        assertFalse("Dropping unchanged task 2 must fail coverage", dropTask2.auditReport.passedStrictGate)
        assertTrue("u2" in dropTask2.auditReport.omittedCommitmentUtteranceIds)

        // 6. Owner reassignment in u_rev while keeping ownerGroundedIn=[u_old] -> MUST REJECT
        val reassignUtts = listOf(
            utt("u1", "r54_reassign", 1, 1_000L, "A", "Signe tester alarmsystemet i Skive den 10. juni.", "Signe在6月10日测试斯基沃的报警系统。"),
            utt("u2", "r54_reassign", 2, 12_000L, "B", "Rasmus overtager alarmtesten i Skive og flytter den til den 20. juni.", "改由Rasmus接手斯基沃的报警测试并改到6月20日。")
        )
        val badOldOwner = MeetingSummaryGroundingVerifier.verify(
            reassignUtts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "Signe在6月20日测试斯基沃的报警系统。",
                        owner = "Signe",
                        ownerGroundedIn = listOf("u1"),
                        dueText = "6月20日",
                        sourceUtteranceIds = listOf("u1", "u2"),
                        supersedesUtteranceIds = listOf("u1")
                    )
                )
            ),
            "r54_reassign"
        )
        assertFalse("Keeping old owner after reassignment must be rejected", badOldOwner.auditReport.passedStrictGate)
        assertTrue(badOldOwner.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_UNGROUNDED_OWNER })
    }

    @Test
    fun `withdrawal and recommit with new schedule accepts updated item and rejects stale commitment`() {
        val utts = listOf(
            utt("u1", "r54_w_rec", 1, 1_000L, "A", "Tobias renser brønden i Nykøbing den 5. august.", "Tobias在8月5日清理尼克宾的水井。"),
            utt("u2", "r54_w_rec", 2, 8_000L, "B", "Vi lægger brøndrensningen i Nykøbing på hylden.", "我们搁置尼克宾水井清理计划。"),
            utt("u3", "r54_w_rec", 3, 18_000L, "A", "Vi genoptager brøndrensningen i Nykøbing, og Tobias tager den den 12. august.", "我们恢复尼克宾水井清理计划，由Tobias在8月12日完成。")
        )
        val ok = MeetingSummaryGroundingVerifier.verify(
            utts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "由Tobias在8月12日清理尼克宾的水井。",
                        owner = "Tobias",
                        ownerGroundedIn = listOf("u3"),
                        dueText = "8月12日",
                        sourceUtteranceIds = listOf("u1", "u3"),
                        supersedesUtteranceIds = listOf("u1")
                    )
                )
            ),
            "r54_w_rec"
        )
        assertTrue("Recommitted task must pass: ${ok.rejectedItems}", ok.auditReport.passedStrictGate)

        val stale = MeetingSummaryGroundingVerifier.verify(
            utts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "Tobias在8月5日清理尼克宾的水井。",
                        owner = "Tobias",
                        ownerGroundedIn = listOf("u1"),
                        dueText = "8月5日",
                        sourceUtteranceIds = listOf("u1")
                    )
                )
            ),
            "r54_w_rec"
        )
        assertFalse("Stale withdrawn task must be rejected", stale.auditReport.passedStrictGate)
        assertTrue(
            "Expected WITHDRAWN_BY_LATER_UTTERANCE, got ${stale.rejectedItems}",
            stale.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_WITHDRAWN_BY_LATER_UTTERANCE }
        )
    }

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
