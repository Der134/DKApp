package com.dkapp.review.summary

import com.dkapp.data.db.UtteranceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class R56PlanBVerificationAndRegressionTest {

    @Test
    fun `R55 30-item blind set passes 30 of 30 on R56 fixed replay (immutable R55 first-run remains 26 of 30)`() {
        val lines = requireNotNull(javaClass.getResourceAsStream("/summary/r55_holdout_summary_blind.jsonl"))
            .bufferedReader(Charsets.UTF_8).use { it.readLines() }.filter { it.isNotBlank() }
        assertEquals(30, lines.size)

        var passed = 0
        var acceptPreserved = 0
        var acceptTotal = 0
        var rejectCaught = 0
        var rejectTotal = 0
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
            if (expectAccept) {
                acceptTotal++
                if (accepted) acceptPreserved++
            } else {
                rejectTotal++
                if (!accepted) rejectCaught++
            }
            val reasons = result.rejectedItems.map { "${it.reasonCode}:${it.detail}" }
            val ok = (accepted == expectAccept)
            println("R55_REPLAY $id | expected=$expectedClass | gotAccept=$accepted | ok=$ok | reasons=$reasons")
            if (ok) {
                passed++
            } else {
                failures += "$id (expected=$expectedClass, gotAccept=$accepted, reasons=$reasons)"
            }
        }
        println("R55_REPLAY_SUMMARY passed=$passed/30 preserved=$acceptPreserved/$acceptTotal rejected=$rejectCaught/$rejectTotal failures=${failures.size}")
        assertTrue("R55 regression failures ($passed/30): ${failures.joinToString(" | ")}", failures.isEmpty())
        assertEquals(30, passed)
    }

    @Test
    fun `general positive and negative checks for paraphrases, clause reordering, multi-task, and withdraw-then-recommit`() {
        fun utt(id: String, seq: Int, ms: Long, src: String, zh: String) = UtteranceEntity(
            id = id,
            sessionId = "r56_gen",
            seqIndex = seq,
            startMs = ms,
            endMs = ms + 3_000L,
            speakerClusterId = "A",
            danishRaw = src,
            danishCorrected = src,
            chineseTranslation = zh,
            refinedTranslation = ""
        )

        fun verifyJson(utterances: List<UtteranceEntity>, json: String) = MeetingSummaryGroundingVerifier.verify(
            utterances = utterances,
            speakers = emptyList(),
            candidate = SessionSummaryGenerator.parseCandidateJson(json),
            expectedSessionId = "r56_gen"
        )

        fun isAccepted(r: GroundingVerificationResult) =
            r.auditReport.passedStrictGate &&
                r.auditReport.missingCommitmentCoverageCount == 0 &&
                r.rejectedItems.none { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_EMPTY_SUMMARY_WITH_COMMITMENTS }

        // 1. Positive: near-synonym paraphrase preserves valid binding
        val paraPos = verifyJson(
            listOf(
                utt("u1", 1, 1000, "Lene will inspect the fire valves at the depot in Vejle on October 5.", "Lene将于10月5日检查维耶仓库的消防阀门。")
            ),
            """{"conclusions":[],"actionItems":[{"id":"a1","text":"由Lene在10月5日核查维耶仓库消防阀门。","owner":"Lene","ownerGroundedIn":["u1"],"dueText":"10月5日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Near-synonym paraphrase should pass: ${paraPos.rejectedItems}", isAccepted(paraPos))

        // 2. Negative: same-verb location swap across two coordinated clauses in one utterance
        val locSwapNeg = verifyJson(
            listOf(
                utt(
                    "u1",
                    1,
                    1000,
                    "Morten cleans the ventilation ducts at the plant in Randers on October 3, og Sofie cleans the ventilation ducts at the workshop in Viborg on October 9.",
                    "Morten在10月3日清洗兰讷斯加工厂的排风管，Sofie在10月9日清洗维堡车间的排风管。"
                )
            ),
            """{"conclusions":[],"actionItems":[{"id":"a1","text":"由Morten在10月3日清洗维堡车间的排风管。","owner":"Morten","ownerGroundedIn":["u1"],"dueText":"10月3日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},{"id":"a2","text":"由Sofie在10月9日清洗兰讷斯加工厂的排风管。","owner":"Sofie","ownerGroundedIn":["u1"],"dueText":"10月9日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Swapped facility locations must be rejected", !isAccepted(locSwapNeg))

        // 3. Positive: clause reordering within utterance preserves exact facts
        val reorderPos = verifyJson(
            listOf(
                utt(
                    "u1",
                    1,
                    1000,
                    "For the tool shed in Silkeborg, before October 12, Henrik will label every spare cable.",
                    "在10月12日之前，针对锡尔克堡的工具棚，Henrik负责为每条备用电缆贴标。"
                )
            ),
            """{"conclusions":[],"actionItems":[{"id":"a1","text":"由Henrik在10月12日前为锡尔克堡工具棚的所有备用电缆贴标。","owner":"Henrik","ownerGroundedIn":["u1"],"dueText":"10月12日前","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Valid clause reordering should pass: ${reorderPos.rejectedItems}", isAccepted(reorderPos))

        // 4. Positive: valid same-day multi-task with both tasks retained
        val multiPos = verifyJson(
            listOf(
                utt("u1", 1, 1000, "Camilla skal den 15. oktober uploade tolddokumentet for Kolding.", "Camilla必须在10月15日上传科灵的报关文件。"),
                utt("u2", 2, 5000, "On the very same day Camilla must countersign the dispatch note for Herning.", "同一天Camilla必须会签海宁的发货单。")
            ),
            """{"conclusions":[],"actionItems":[{"id":"a1","text":"由Camilla在10月15日上传科灵的报关文件。","owner":"Camilla","ownerGroundedIn":["u1"],"dueText":"10月15日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},{"id":"a2","text":"由Camilla在10月15日会签海宁的发货单。","owner":"Camilla","ownerGroundedIn":["u2"],"dueText":"10月15日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"]}],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Complete same-day multi-task should pass: ${multiPos.rejectedItems}", isAccepted(multiPos))

        // 5. Negative: same-day anaphoric second task omitted
        val multiOmitNeg = verifyJson(
            listOf(
                utt("u1", 1, 1000, "Camilla skal den 15. oktober uploade tolddokumentet for Kolding.", "Camilla必须在10月15日上传科灵的报关文件。"),
                utt("u2", 2, 5000, "On the very same day Camilla must countersign the dispatch note for Herning.", "同一天Camilla必须会签海宁的发货单。")
            ),
            """{"conclusions":[],"actionItems":[{"id":"a1","text":"由Camilla在10月15日上传科灵的报关文件。","owner":"Camilla","ownerGroundedIn":["u1"],"dueText":"10月15日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Omitted same-day task must be rejected", !isAccepted(multiOmitNeg))

        // 6. Positive: withdraw-then-recommit keeps only reinstated commitment
        val recommitPos = verifyJson(
            listOf(
                utt("u1", 1, 1000, "Mikkel reserves a pallet truck in Odense on October 20.", "Mikkel在10月20日预订欧登塞的托盘车。"),
                utt("u2", 2, 5000, "Styrelsen sagde nej, så vi smider bare den plan i skraldespanden.", "管理层不同意，所以我们直接把这个计划扔掉取消了。"),
                utt("u3", 3, 9000, "Later update: approval came through, so Mikkel will reinstate and reserve the pallet truck in Odense on October 28.", "后续更新：审批已通过，所以Mikkel恢复并在10月28日预订欧登塞的托盘车。")
            ),
            """{"conclusions":[],"actionItems":[{"id":"a1","text":"由Mikkel在10月28日预订欧登塞的托盘车。","owner":"Mikkel","ownerGroundedIn":["u3"],"dueText":"10月28日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u3"],"supersedesUtteranceIds":["u1","u2"]}],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Withdraw-then-recommit should pass: ${recommitPos.rejectedItems}", isAccepted(recommitPos))

        // 7. Negative: colloquial disposal withdrawal kept active with institutional subject
        val withdrawActiveNeg = verifyJson(
            listOf(
                utt("u1", 1, 1000, "Mikkel reserves a pallet truck in Odense on October 20.", "Mikkel在10月20日预订欧登塞的托盘车。"),
                utt("u2", 2, 5000, "Styrelsen sagde nej, så vi smider bare den plan i skraldespanden.", "管理层不同意，所以我们直接把这个计划扔掉取消了。")
            ),
            """{"conclusions":[],"actionItems":[{"id":"a1","text":"由Mikkel在10月20日预订欧登塞的托盘车。","owner":"Mikkel","ownerGroundedIn":["u1"],"dueText":"10月20日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Colloquial disposal withdrawal kept active must be rejected", !isAccepted(withdrawActiveNeg))
    }
}
