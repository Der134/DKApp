package com.dkapp.review.summary

import com.dkapp.data.db.UtteranceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStreamReader

class R59PlanBVerificationAndRegressionTest {

    private fun utt(
        id: String,
        seq: Int,
        ms: Long,
        src: String,
        zh: String = "",
        sessionId: String = "r59_gen",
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

    private fun verifyJson(utterances: List<UtteranceEntity>, json: String, sessionId: String = "r59_gen") =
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
    fun `same-owner partial reschedule isolates revised date from untouched task`() {
        val utterances = listOf(
            utt(
                "u1", 1, 1000,
                "Arthur inspects the elevator pulley on 12 May and tests the door interlock on 12 May.",
                "亚瑟5月12日检查电梯滑轮，并测试门锁联锁。"
            ),
            utt(
                "u2", 2, 5000,
                "Move just the pulley inspection to 18 May; leave the door interlock test on 12 May.",
                "只把滑轮检查改到5月18日；门锁联锁测试留在5月12日。"
            )
        )

        val leaked = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Arthur inspects the elevator pulley on 18 May.","owner":"Arthur","ownerGroundedIn":["u1"],"dueText":"18 May","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]},
                {"id":"a2","text":"Arthur tests the door interlock on 18 May.","owner":"Arthur","ownerGroundedIn":["u1"],"dueText":"18 May","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("Untouched task must NOT receive revised date", isAccepted(leaked))
        assertTrue(leaked.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_HALLUCINATED_NEW_FACT })

        val correct = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Arthur inspects the elevator pulley on 18 May.","owner":"Arthur","ownerGroundedIn":["u1"],"dueText":"18 May","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]},
                {"id":"a2","text":"Arthur tests the door interlock on 12 May.","owner":"Arthur","ownerGroundedIn":["u1"],"dueText":"12 May","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Correct partial reschedule keeping second task on 12 May must pass: ${correct.rejectedItems}", isAccepted(correct))
    }

    @Test
    fun `cross-location revision blocks both stale old date and leaked new date`() {
        val utterances = listOf(
            utt(
                "u1", 1, 1000,
                "周明6月2日维护东楼空调主机，6月4日维护西楼空调主机。",
                "周明6月2日维护东楼空调主机，6月4日维护西楼空调主机。"
            ),
            utt(
                "u2", 2, 5000,
                "把东楼空调主机的维护日期往后调到6月9日，西楼还是6月4日。",
                "把东楼空调主机的维护日期往后调到6月9日，西楼还是6月4日。"
            )
        )

        val swapped = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"周明于6月2日维护东楼空调主机。","owner":"周明","ownerGroundedIn":["u1"],"dueText":"6月2日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"a2","text":"周明于6月9日维护西楼空调主机。","owner":"周明","ownerGroundedIn":["u1"],"dueText":"6月9日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("Stale old date + leaked new date across locations must be rejected", isAccepted(swapped))
        assertTrue(
            "Expected SUPERSEDED_BY_LATER_UTTERANCE or HALLUCINATED_NEW_FACT, got ${swapped.rejectedItems}",
            swapped.rejectedItems.any {
                it.reasonCode == MeetingSummaryGroundingVerifier.REASON_SUPERSEDED_BY_LATER_UTTERANCE ||
                    it.reasonCode == MeetingSummaryGroundingVerifier.REASON_HALLUCINATED_NEW_FACT
            }
        )

        val correct = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"周明于6月9日维护东楼空调主机。","owner":"周明","ownerGroundedIn":["u1"],"dueText":"6月9日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]},
                {"id":"a2","text":"周明于6月4日维护西楼空调主机。","owner":"周明","ownerGroundedIn":["u1"],"dueText":"6月4日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Correct location-scoped revision must pass: ${correct.rejectedItems}", isAccepted(correct))
    }

    @Test
    fun `partial withdrawal rejects overbroad removal of preserved task and accepts scoped withdrawal`() {
        val utterances = listOf(
            utt(
                "u1", 1, 1000,
                "Birk skifter filteret i Roskilde den 3. juli og smører pumpen i Sorø den 5. juli.",
                "比尔克7月3日在罗斯基勒更换滤芯，7月5日在索勒润滑水泵。"
            ),
            utt(
                "u2", 2, 5000,
                "Streg kun filteret i Roskilde; pumpen i Sorø den 5. juli skal stadig smøres.",
                "只划掉罗斯基勒的滤芯；索勒7月5日的水泵仍要润滑。"
            )
        )

        val overbroad = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[],"withdrawnItems":[
                {"id":"w1","text":"Birk skifter filteret i Roskilde den 3. juli.","polarity":"NEGATED","certainty":"CONFIRMED","status":"WITHDRAWN","sourceUtteranceIds":["u1"],"withdrawnByUtteranceIds":["u2"],"topic":"filter Roskilde"},
                {"id":"w2","text":"Birk smører pumpen i Sorø den 5. juli.","polarity":"NEGATED","certainty":"CONFIRMED","status":"WITHDRAWN","sourceUtteranceIds":["u1"],"withdrawnByUtteranceIds":["u2"],"topic":"pumpe Sorø"}
            ],"openQuestions":[]}"""
        )
        assertFalse("Overbroad withdrawal dropping preserved task must be rejected", isAccepted(overbroad))
        assertTrue(overbroad.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_INVALID_WITHDRAWAL })

        val scoped = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Birk smører pumpen i Sorø den 5. juli.","owner":"Birk","ownerGroundedIn":["u1"],"dueText":"5. juli","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[
                {"id":"w1","text":"Birk skifter filteret i Roskilde den 3. juli.","polarity":"NEGATED","certainty":"CONFIRMED","status":"WITHDRAWN","sourceUtteranceIds":["u1"],"withdrawnByUtteranceIds":["u2"],"topic":"filter Roskilde"}
            ],"openQuestions":[]}"""
        )
        assertTrue("Scoped withdrawal keeping preserved task must pass: ${scoped.rejectedItems}", isAccepted(scoped))
    }

    @Test
    fun `single-utterance dual-owner Chinese commitment catches omitted second owner`() {
        val utterances = listOf(
            utt(
                "u1", 1, 1000,
                "8月10日沈航检查锅炉压力表，许宁在同一天核对水箱液位计。",
                "8月10日沈航检查锅炉压力表，许宁在同一天核对水箱液位计。"
            )
        )

        val omitted = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"沈航于8月10日检查锅炉压力表。","owner":"沈航","ownerGroundedIn":["u1"],"dueText":"8月10日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("Omitting second owner from dual-owner utterance must be rejected", isAccepted(omitted))
        assertTrue(omitted.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_MISSING_COMMITMENT_COVERAGE })

        val complete = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"沈航于8月10日检查锅炉压力表。","owner":"沈航","ownerGroundedIn":["u1"],"dueText":"8月10日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"a2","text":"许宁于8月10日核对水箱液位计。","owner":"许宁","ownerGroundedIn":["u1"],"dueText":"8月10日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Covering both owners must pass: ${complete.rejectedItems}", isAccepted(complete))
    }

    @Test
    fun `chinese handover completion with anti-cancellation clarification stays affirmative while real cancellation rejects`() {
        val handoverUtts = listOf(
            utt("u1", 1, 1000, "韩松原计划7月15日清洗冷却塔填料。", "韩松原计划7月15日清洗冷却塔填料。"),
            utt("u2", 2, 5000, "这项填料清洗已经由陆川接手完成了，不是取消。", "这项填料清洗已经由陆川接手完成了，不是取消。")
        )
        val handoverOk = verifyJson(
            handoverUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"陆川接手并完成7月15日冷却塔填料的清洗。","owner":"陆川","ownerGroundedIn":["u2"],"dueText":"7月15日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Handover with '不是取消' clarification must stay affirmative: ${handoverOk.rejectedItems}", isAccepted(handoverOk))

        val cancelUtts = listOf(
            utt("u1", 1, 1000, "韩松原计划7月15日清洗冷却塔填料。", "韩松原计划7月15日清洗冷却塔填料。"),
            utt("u2", 2, 5000, "这项填料清洗已经取消了，不用再做。", "这项填料清洗已经取消了，不用再做。")
        )
        val cancelBad = verifyJson(
            cancelUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"韩松于7月15日清洗冷却塔填料。","owner":"韩松","ownerGroundedIn":["u1"],"dueText":"7月15日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("Real cancellation must still be rejected", isAccepted(cancelBad))
    }

    @Test
    fun `date-only partial revision inherits unchanged location from superseded utterance`() {
        val utterances = listOf(
            utt("u1", 1, 1000, "Kaj justerer ventilen i Skive den 14. april.", "卡伊4月14日在斯基沃调节阀门。"),
            utt("u2", 2, 5000, "Per tjekker sensoren i Vejle den 14. april.", "佩尔4月14日在瓦埃勒检查传感器。"),
            utt("u3", 3, 9000, "Kun Kajs ventiljustering flyttes til den 20. april; Pers opgave i Vejle bliver den 14. april.", "仅卡伊的阀门调节改到4月20日；佩尔在瓦埃勒的任务仍为4月14日。")
        )
        val valid = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Kaj justerer ventilen i Skive den 20. april.","owner":"Kaj","ownerGroundedIn":["u1"],"dueText":"20. april","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u3"],"supersedesUtteranceIds":["u1"]},
                {"id":"a2","text":"Per tjekker sensoren i Vejle den 14. april.","owner":"Per","ownerGroundedIn":["u2"],"dueText":"14. april","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u2"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Date-only revision must inherit Skive from superseded u1: ${valid.rejectedItems}", isAccepted(valid))

        val wrongLoc = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Kaj justerer ventilen i Vejle den 20. april.","owner":"Kaj","ownerGroundedIn":["u1"],"dueText":"20. april","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u3"],"supersedesUtteranceIds":["u1"]},
                {"id":"a2","text":"Per tjekker sensoren i Vejle den 14. april.","owner":"Per","ownerGroundedIn":["u2"],"dueText":"14. april","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u2"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("Borrowing another task's location Vejle for Kaj must be rejected", isAccepted(wrongLoc))
    }

    @Test
    fun `subject-ellipsis with multi-word place names allows withdraw-one keep-one while cross-owner swap rejects`() {
        val uSameOwner = listOf(
            utt(
                "u1", 1, 1000,
                "Clara checks the gauge at Pine Hill on 3 June, and checks the gauge at Cedar Park on 5 June.",
                "克拉拉6月3日在松树山检查仪表，6月5日在雪松园检查仪表。"
            ),
            utt(
                "u2", 2, 5000,
                "Scrap the Pine Hill gauge check, keep Cedar Park on 5 June.",
                "取消松树山仪表检查，保留雪松园6月5日的任务。"
            )
        )
        val okEllipsis = verifyJson(
            uSameOwner,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Clara checks the gauge at Cedar Park on 5 June.","owner":"Clara","ownerGroundedIn":["u1"],"dueText":"5 June","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[
                {"id":"w1","text":"Clara checks the gauge at Pine Hill on 3 June.","polarity":"NEGATED","certainty":"CONFIRMED","status":"WITHDRAWN","sourceUtteranceIds":["u1"],"withdrawnByUtteranceIds":["u2"],"topic":"Pine Hill gauge"}
            ],"openQuestions":[]}"""
        )
        assertTrue("Subject ellipsis with multi-word place name must pass: ${okEllipsis.rejectedItems}", isAccepted(okEllipsis))

        val uCrossOwner = listOf(
            utt(
                "u1", 1, 1000,
                "Clara checks the gauge at Pine Hill on 3 June, and David checks the gauge at Cedar Park on 5 June.",
                "克拉拉6月3日在松树山检查仪表，大卫6月5日在雪松园检查仪表。"
            )
        )
        val badSwap = verifyJson(
            uCrossOwner,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Clara checks the gauge at Pine Hill on 5 June.","owner":"Clara","ownerGroundedIn":["u1"],"dueText":"5 June","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"a2","text":"David checks the gauge at Cedar Park on 3 June.","owner":"David","ownerGroundedIn":["u1"],"dueText":"3 June","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("Cross-owner date swap must still be rejected", isAccepted(badSwap))
    }

    @Test
    fun `R58 30-item blind set passes 30 of 30 on R59 fixed replay`() {
        val stream = requireNotNull(
            javaClass.classLoader?.getResourceAsStream("summary/r58_holdout_summary_blind.jsonl")
        ) { "Missing R58 regression classpath resource: summary/r58_holdout_summary_blind.jsonl" }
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
            println("R58_REPLAY $id | expected=$expectedClass | gotAccept=$accepted | ok=$ok | reasons=$reasons")
            if (ok) {
                passed++
            } else {
                failures += "$id (expected=$expectedClass, gotAccept=$accepted, reasons=$reasons)"
            }
        }
        println("R58_REPLAY_SUMMARY passed=$passed/30 failures=${failures.size}")
        assertTrue("R58 regression failures ($passed/30): ${failures.joinToString(" | ")}", failures.isEmpty())
        assertEquals(30, passed)
    }
}
