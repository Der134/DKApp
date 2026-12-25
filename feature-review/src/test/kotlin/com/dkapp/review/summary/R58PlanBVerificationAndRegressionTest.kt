package com.dkapp.review.summary

import com.dkapp.data.db.UtteranceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStreamReader

class R58PlanBVerificationAndRegressionTest {

    private fun utt(
        id: String,
        seq: Int,
        ms: Long,
        src: String,
        zh: String = "",
        sessionId: String = "r58_gen",
        cluster: String = "A"
    ) = UtteranceEntity(
        id = id,
        sessionId = sessionId,
        seqIndex = seq,
        startMs = ms,
        endMs = ms + 3_000L,
        speakerClusterId = cluster,
        danishRaw = src,
        danishCorrected = src,
        chineseTranslation = zh,
        refinedTranslation = ""
    )

    private fun verifyJson(utterances: List<UtteranceEntity>, json: String, sessionId: String = "r58_gen") =
        MeetingSummaryGroundingVerifier.verify(
            utterances = utterances,
            speakers = emptyList(),
            candidate = SessionSummaryGenerator.parseCandidateJson(json),
            expectedSessionId = sessionId
        )

    private fun isAccepted(r: GroundingVerificationResult) =
        r.auditReport.passedStrictGate &&
            r.auditReport.missingCommitmentCoverageCount == 0 &&
            r.rejectedItems.none { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_EMPTY_SUMMARY_WITH_COMMITMENTS }

    @Test
    fun `partial revision scopes date change strictly to target person and task`() {
        val utterances = listOf(
            utt(
                "u1", 1, 1000,
                "Nina inspects the flow meter in Silkeborg on 14 September, and Tomas calibrates the sensor in Randers on 14 September.",
                "尼娜9月14日检查锡尔克堡的流量计，托马斯9月14日校准兰讷斯的传感器。"
            ),
            utt(
                "u2", 2, 5000,
                "Change only Nina's Silkeborg flow meter inspection to 19 September; Tomas's Randers sensor calibration stays on 14 September.",
                "仅将尼娜在锡尔克堡的流量计检查改到9月19日；托马斯在兰讷斯的传感器校准仍保持在9月14日。"
            )
        )

        val wrongShift = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Nina inspects the flow meter in Silkeborg on 19 September.","owner":"Nina","ownerGroundedIn":["u1"],"dueText":"19 September","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]},
                {"id":"a2","text":"Tomas calibrates the sensor in Randers on 19 September.","owner":"Tomas","ownerGroundedIn":["u1"],"dueText":"19 September","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("Unrevised task must NOT inherit revised date from another task", isAccepted(wrongShift))
        assertTrue(
            "Expected HALLUCINATED_NEW_FACT for leaked date, got ${wrongShift.rejectedItems}",
            wrongShift.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_HALLUCINATED_NEW_FACT }
        )

        val correctPartial = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Nina inspects the flow meter in Silkeborg on 19 September.","owner":"Nina","ownerGroundedIn":["u1"],"dueText":"19 September","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]},
                {"id":"a2","text":"Tomas calibrates the sensor in Randers on 14 September.","owner":"Tomas","ownerGroundedIn":["u1"],"dueText":"14 September","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Correct partial revision keeping second task unchanged must pass: ${correctPartial.rejectedItems}", isAccepted(correctPartial))
    }

    @Test
    fun `chinese comma partial revision preserves unchanged task without false superseded warning`() {
        val utterances = listOf(
            utt(
                "u1", 1, 1000,
                "林涛8月5日检查科尔丁仓库的消防栓，并完成维堡站点的接地测试。",
                "林涛8月5日检查科尔丁仓库的消防栓，并完成维堡站点的接地测试。"
            ),
            utt(
                "u2", 2, 5000,
                "调整一下：林涛的消防栓检查改到8月9日，接地测试仍按原定8月5日执行。",
                "调整一下：林涛的消防栓检查改到8月9日，接地测试仍按原定8月5日执行。"
            )
        )
        val result = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"林涛于8月9日检查科尔丁仓库的消防栓。","owner":"林涛","ownerGroundedIn":["u1"],"dueText":"8月9日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]},
                {"id":"a2","text":"林涛于8月5日完成维堡站点的接地测试。","owner":"林涛","ownerGroundedIn":["u1"],"dueText":"8月5日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Unchanged task in Chinese comma partial revision should pass: ${result.rejectedItems}", isAccepted(result))
    }

    @Test
    fun `english colloquial withdrawal rejects cross-section contradiction while preserving reinstated and distinct tasks`() {
        // Negative case: same task in BOTH actionItems and withdrawnItems with colloquial "let's bin" / "scrap that"
        val uConflict = listOf(
            utt("u1", 1, 1000, "Owen will clean the gutters at the Middelfart depot on 22 August.", "欧文8月22日清理米泽尔法特仓库的排水沟。"),
            utt("u2", 2, 5000, "Actually, let's bin the Middelfart gutter cleaning; scrap that completely.", "其实米泽尔法特排水沟清理直接取消吧，彻底作废。")
        )
        val conflict = verifyJson(
            uConflict,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Owen cleans the gutters at the Middelfart depot on 22 August.","owner":"Owen","ownerGroundedIn":["u1"],"dueText":"22 August","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[
                {"id":"w1","text":"Owen cleans the gutters at the Middelfart depot on 22 August.","polarity":"NEGATED","certainty":"CONFIRMED","status":"WITHDRAWN","sourceUtteranceIds":["u1"],"withdrawnByUtteranceIds":["u2"],"topic":"Middelfart gutters"}
            ],"openQuestions":[]}"""
        )
        assertFalse("Same task in both actionItems and withdrawnItems MUST be rejected", isAccepted(conflict))
        assertTrue(
            "Expected WITHDRAWN_IN_ACTIVE_SECTION or WITHDRAWN_BY_LATER_UTTERANCE, got ${conflict.rejectedItems}",
            conflict.rejectedItems.any {
                it.reasonCode == MeetingSummaryGroundingVerifier.REASON_WITHDRAWN_IN_ACTIVE_SECTION ||
                    it.reasonCode == MeetingSummaryGroundingVerifier.REASON_WITHDRAWN_BY_LATER_UTTERANCE
            }
        )

        // Positive case (a): withdrawn then explicitly restarted/reinstated by a later utterance
        val uRestart = listOf(
            utt("u1", 1, 1000, "Owen will clean the gutters at the Middelfart depot on 22 August.", "欧文8月22日清理米泽尔法特仓库的排水沟。"),
            utt("u2", 2, 5000, "Actually, let's bin the Middelfart gutter cleaning.", "其实米泽尔法特排水沟清理先取消吧。"),
            utt("u3", 3, 9000, "Update: restart the Middelfart gutter cleaning; Owen will handle it on 28 August.", "更新：重新启动米泽尔法特排水沟清理，欧文8月28日处理。")
        )
        val restartOk = verifyJson(
            uRestart,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Owen cleans the gutters at the Middelfart depot on 28 August.","owner":"Owen","ownerGroundedIn":["u1","u3"],"dueText":"28 August","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u3"],"supersedesUtteranceIds":["u2"]}
            ],"withdrawnItems":[
                {"id":"w1","text":"Earlier Middelfart gutter cleaning plan was cancelled.","polarity":"NEGATED","certainty":"CONFIRMED","status":"WITHDRAWN","sourceUtteranceIds":["u1"],"withdrawnByUtteranceIds":["u2"],"topic":"Middelfart gutters"}
            ],"openQuestions":[]}"""
        )
        assertTrue("Task withdrawn then explicitly restarted by later utterance MUST pass: ${restartOk.rejectedItems}", isAccepted(restartOk))

        // Positive case (b): same owner, two distinct tasks with different locations (withdraw one, keep one)
        val uTwoTasks = listOf(
            utt("u1", 1, 1000, "Owen paints the gate in Fredericia on 22 August and paints the fence in Vejle on 22 August.", "欧文8月22日在腓特烈西亚粉刷大门，并在瓦埃勒粉刷围栏。"),
            utt("u2", 2, 5000, "Let's bin the gate painting in Fredericia; keep the fence in Vejle.", "取消腓特烈西亚的大门粉刷；保留瓦埃勒的围栏粉刷。")
        )
        val distinctOk = verifyJson(
            uTwoTasks,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Owen paints the fence in Vejle on 22 August.","owner":"Owen","ownerGroundedIn":["u1"],"dueText":"22 August","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[
                {"id":"w1","text":"Gate painting in Fredericia is withdrawn.","polarity":"NEGATED","certainty":"CONFIRMED","status":"WITHDRAWN","sourceUtteranceIds":["u1"],"withdrawnByUtteranceIds":["u2"],"topic":"Fredericia gate"}
            ],"openQuestions":[]}"""
        )
        assertTrue("Withdrawing one distinct task while keeping another at a different location MUST pass: ${distinctOk.rejectedItems}", isAccepted(distinctOk))
    }

    @Test
    fun `danish task completion idiom is not misclassified as withdrawal`() {
        val utterances = listOf(
            utt("u1", 1, 1000, "Vi skal have udskiftet filtrene i varmecentralen i Horsens inden den 12. juli.", "我们必须在7月12日前更换霍森斯供热中心的滤芯。"),
            utt("u2", 2, 5000, "Henrik tager den opgave og lukker den inden fristen.", "亨里克接下这项任务，并在截止前完成。")
        )
        val result = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Henrik udskifter filtrene i varmecentralen i Horsens inden den 12. juli.","owner":"Henrik","ownerGroundedIn":["u2"],"dueText":"12. juli","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Task takeover + 'lukker den inden fristen' must NOT be flagged as withdrawal: ${result.rejectedItems}", isAccepted(result))
    }

    @Test
    fun `schedule-shift revision preserves unchanged adjust concept while conflicting verb still rejects`() {
        val uShift = listOf(
            utt("u1", 1, 1000, "Mads trykprøver tanken i Holstebro og justerer ventilen i Struer den 4. august.", "马兹8月4日在霍尔斯特布罗测试储罐压力，并在斯特鲁尔调节阀门。"),
            utt("u2", 2, 5000, "Rettelse: begge Mads' opgaver fra den 4. august rykkes samlet til den 9. august.", "更正：马兹8月4日的两项任务统一延期至8月9日。")
        )
        val shiftOk = verifyJson(
            uShift,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Mads trykprøver tanken i Holstebro den 9. august.","owner":"Mads","ownerGroundedIn":["u1"],"dueText":"9. august","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]},
                {"id":"a2","text":"Mads justerer ventilen i Struer den 9. august.","owner":"Mads","ownerGroundedIn":["u1"],"dueText":"9. august","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Schedule-shift revision should preserve CALIBRATE_ADJUST action concept: ${shiftOk.rejectedItems}", isAccepted(shiftOk))
    }

    @Test
    fun `R57 30-item blind set passes 30 of 30 on R58 fixed replay`() {
        val stream = requireNotNull(
            javaClass.classLoader?.getResourceAsStream("summary/r57_holdout_summary_blind.jsonl")
        ) { "Missing R57 regression classpath resource: summary/r57_holdout_summary_blind.jsonl" }
        val lines = InputStreamReader(stream, Charsets.UTF_8).use { it.readLines() }.filter { it.isNotBlank() }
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
            val accepted = isAccepted(result)
            val expectAccept = (expectedClass == "ACCEPT")
            val reasons = result.rejectedItems.map { "${it.reasonCode}:${it.detail}" }
            val ok = (accepted == expectAccept)
            println("R57_REPLAY $id | expected=$expectedClass | gotAccept=$accepted | ok=$ok | reasons=$reasons")
            if (ok) {
                passed++
            } else {
                failures += "$id (expected=$expectedClass, gotAccept=$accepted, reasons=$reasons)"
            }
        }
        println("R57_REPLAY_SUMMARY passed=$passed/30 failures=${failures.size}")
        assertTrue("R57 regression failures ($passed/30): ${failures.joinToString(" | ")}", failures.isEmpty())
        assertEquals(30, passed)
    }
}
