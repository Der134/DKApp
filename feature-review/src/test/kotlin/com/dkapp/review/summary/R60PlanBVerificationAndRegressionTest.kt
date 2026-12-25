package com.dkapp.review.summary

import com.dkapp.data.db.UtteranceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStreamReader

class R60PlanBVerificationAndRegressionTest {

    private fun utt(
        id: String,
        seq: Int,
        ms: Long,
        src: String,
        zh: String = "",
        sessionId: String = "r60_gen",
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

    private fun verifyJson(utterances: List<UtteranceEntity>, json: String, sessionId: String = "r60_gen") =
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
    fun `single-utterance dual-owner Chinese with post-subject temporal infix catches omission and accepts full coverage`() {
        val utterances = listOf(
            utt(
                "u1", 1, 1000,
                "6月3日林涛校验冷凝器压力表，顾航同一天排查配电箱接地线。",
                "6月3日林涛校验冷凝器压力表，顾航同一天排查配电箱接地线。"
            )
        )
        val omitted = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"林涛于6月3日校验冷凝器压力表。","owner":"林涛","ownerGroundedIn":["u1"],"dueText":"6月3日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("Omitting second actor with post-subject '同一天' must be rejected", isAccepted(omitted))
        assertTrue(omitted.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_MISSING_COMMITMENT_COVERAGE })

        val complete = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"林涛于6月3日校验冷凝器压力表。","owner":"林涛","ownerGroundedIn":["u1"],"dueText":"6月3日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"a2","text":"顾航于6月3日排查配电箱接地线。","owner":"顾航","ownerGroundedIn":["u1"],"dueText":"6月3日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Covering both actors must pass: ${complete.rejectedItems}", isAccepted(complete))
    }

    @Test
    fun `single-utterance dual-owner Danish V2 order catches omission and accepts full coverage`() {
        val utterances = listOf(
            utt(
                "u1", 1, 1000,
                "Den 14. juni tjekker Viggo kompressoren i Nakskov, og Nanna udskifter pakningen i Maribo.",
                "6月14日维戈在纳克斯考检查压缩机，南娜在马里博更换密封垫。"
            )
        )
        val omitted = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Viggo tjekker kompressoren i Nakskov den 14. juni.","owner":"Viggo","ownerGroundedIn":["u1"],"dueText":"14. juni","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("Omitting second actor in Danish V2 dual-owner sentence must be rejected", isAccepted(omitted))
        assertTrue(omitted.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_MISSING_COMMITMENT_COVERAGE })

        val complete = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Viggo tjekker kompressoren i Nakskov den 14. juni.","owner":"Viggo","ownerGroundedIn":["u1"],"dueText":"14. juni","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"a2","text":"Nanna udskifter pakningen i Maribo den 14. juni.","owner":"Nanna","ownerGroundedIn":["u1"],"dueText":"14. juni","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Covering both Danish actors must pass: ${complete.rejectedItems}", isAccepted(complete))
    }

    @Test
    fun `single-utterance dual-owner English catches omission and accepts full coverage`() {
        val utterances = listOf(
            utt(
                "u1", 1, 1000,
                "On 18 June Martin checks the hoist brake, and Fiona replaces the hydraulic hose.",
                ""
            )
        )
        val omitted = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Martin checks the hoist brake on 18 June.","owner":"Martin","ownerGroundedIn":["u1"],"dueText":"18 June","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("Omitting second actor in English dual-owner sentence must be rejected", isAccepted(omitted))
        assertTrue(omitted.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_MISSING_COMMITMENT_COVERAGE })

        val complete = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Martin checks the hoist brake on 18 June.","owner":"Martin","ownerGroundedIn":["u1"],"dueText":"18 June","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"a2","text":"Fiona replaces the hydraulic hose on 18 June.","owner":"Fiona","ownerGroundedIn":["u1"],"dueText":"18 June","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Covering both English actors must pass: ${complete.rejectedItems}", isAccepted(complete))
    }

    @Test
    fun `shared task by multiple owners passes as single merged action item in zh da en`() {
        val zhUtts = listOf(
            utt("u1", 1, 1000, "6月20日郑凯和方琳共同检查冷却塔风机。", "6月20日郑凯和方琳共同检查冷却塔风机。")
        )
        val zhRes = verifyJson(
            zhUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"郑凯和方琳于6月20日共同检查冷却塔风机。","owner":"郑凯","ownerGroundedIn":["u1"],"dueText":"6月20日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("ZH shared task single merged item must pass: ${zhRes.rejectedItems}", isAccepted(zhRes))

        val daUtts = listOf(
            utt("u1", 1, 1000, "Den 20. juni tjekker Emil og Freja køletårnet sammen.", "")
        )
        val daRes = verifyJson(
            daUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Emil og Freja tjekker køletårnet sammen den 20. juni.","owner":"Emil","ownerGroundedIn":["u1"],"dueText":"20. juni","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("DA shared task single merged item must pass: ${daRes.rejectedItems}", isAccepted(daRes))

        val enUtts = listOf(
            utt("u1", 1, 1000, "On 20 June Owen and Clara jointly inspect the cooling tower fan.", "")
        )
        val enRes = verifyJson(
            enUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Owen and Clara jointly inspect the cooling tower fan on 20 June.","owner":"Owen","ownerGroundedIn":["u1"],"dueText":"20 June","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("EN shared task single merged item must pass: ${enRes.rejectedItems}", isAccepted(enRes))
    }

    @Test
    fun `same owner parallel actions do not split into fake second owner in zh da en`() {
        val zhUtts = listOf(
            utt("u1", 1, 1000, "6月22日宋涛检查变频器并更换散热滤网。", "6月22日宋涛检查变频器并更换散热滤网。")
        )
        val zhRes = verifyJson(
            zhUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"宋涛于6月22日检查变频器并更换散热滤网。","owner":"宋涛","ownerGroundedIn":["u1"],"dueText":"6月22日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("ZH same-owner parallel actions must pass: ${zhRes.rejectedItems}", isAccepted(zhRes))

        val daUtts = listOf(
            utt("u1", 1, 1000, "Den 22. juni tjekker Jens pumpen og skifter ventilen.", "")
        )
        val daRes = verifyJson(
            daUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Jens tjekker pumpen og skifter ventilen den 22. juni.","owner":"Jens","ownerGroundedIn":["u1"],"dueText":"22. juni","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("DA same-owner parallel actions must pass: ${daRes.rejectedItems}", isAccepted(daRes))

        val enUtts = listOf(
            utt("u1", 1, 1000, "On 22 June Grant checks the inverter and replaces the cooling filter.", "")
        )
        val enRes = verifyJson(
            enUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Grant checks the inverter and replaces the cooling filter on 22 June.","owner":"Grant","ownerGroundedIn":["u1"],"dueText":"22 June","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("EN same-owner parallel actions must pass: ${enRes.rejectedItems}", isAccepted(enRes))
    }

    @Test
    fun `reassignment of second owner does not require old owner in zh da en`() {
        val zhUtts = listOf(
            utt("u1", 1, 1000, "6月24日卢伟检查水泵密封，彭超同一天校准流量计。", "6月24日卢伟检查水泵密封，彭超同一天校准流量计。"),
            utt("u2", 2, 5000, "彭超的流量计校准改由高敏接手。", "彭超的流量计校准改由高敏接手。")
        )
        val zhRes = verifyJson(
            zhUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"卢伟于6月24日检查水泵密封。","owner":"卢伟","ownerGroundedIn":["u1"],"dueText":"6月24日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"a2","text":"高敏于6月24日接手校准流量计。","owner":"高敏","ownerGroundedIn":["u2"],"dueText":"6月24日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("ZH reassigned second owner must pass without old owner: ${zhRes.rejectedItems}", isAccepted(zhRes))

        val daUtts = listOf(
            utt("u1", 1, 1000, "Den 24. juni tjekker Poul ventilen, og Karin skifter sensoren.", ""),
            utt("u2", 2, 5000, "Mads overtager Karins opgave med sensoren.", "")
        )
        val daRes = verifyJson(
            daUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Poul tjekker ventilen den 24. juni.","owner":"Poul","ownerGroundedIn":["u1"],"dueText":"24. juni","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"a2","text":"Mads overtager og skifter sensoren den 24. juni.","owner":"Mads","ownerGroundedIn":["u2"],"dueText":"24. juni","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("DA reassigned second owner must pass without old owner: ${daRes.rejectedItems}", isAccepted(daRes))

        val enUtts = listOf(
            utt("u1", 1, 1000, "On 24 June Peter inspects the valve, and Helen replaces the sensor.", ""),
            utt("u2", 2, 5000, "Rachel takes over Helen's sensor task.", "")
        )
        val enRes = verifyJson(
            enUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Peter inspects the valve on 24 June.","owner":"Peter","ownerGroundedIn":["u1"],"dueText":"24 June","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"a2","text":"Rachel takes over and replaces the sensor on 24 June.","owner":"Rachel","ownerGroundedIn":["u2"],"dueText":"24 June","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("EN reassigned second owner must pass without old owner: ${enRes.rejectedItems}", isAccepted(enRes))
    }

    @Test
    fun `partial withdrawal of second owner does not trigger omission in zh da en`() {
        val zhUtts = listOf(
            utt("u1", 1, 1000, "6月26日马骏检查进水阀，董悦同一天清洗过滤器。", "6月26日马骏检查进水阀，董悦同一天清洗过滤器。"),
            utt("u2", 2, 5000, "取消董悦清洗过滤器的任务，马骏的进水阀检查照旧。", "取消董悦清洗过滤器的任务，马骏的进水阀检查照旧。")
        )
        val zhRes = verifyJson(
            zhUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"马骏于6月26日检查进水阀。","owner":"马骏","ownerGroundedIn":["u1"],"dueText":"6月26日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[
                {"id":"w1","text":"董悦清洗过滤器。","polarity":"NEGATED","certainty":"CONFIRMED","status":"WITHDRAWN","sourceUtteranceIds":["u1"],"withdrawnByUtteranceIds":["u2"],"topic":"清洗过滤器"}
            ],"openQuestions":[]}"""
        )
        assertTrue("ZH partial withdrawal must pass: ${zhRes.rejectedItems}", isAccepted(zhRes))

        val daUtts = listOf(
            utt("u1", 1, 1000, "Den 26. juni tjekker Henrik kedlen, og Lise skifter filteret.", ""),
            utt("u2", 2, 5000, "Aflys Lises opgave med filteret; kedlen den 26. juni bliver.", "")
        )
        val daRes = verifyJson(
            daUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Henrik tjekker kedlen den 26. juni.","owner":"Henrik","ownerGroundedIn":["u1"],"dueText":"26. juni","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[
                {"id":"w1","text":"Lise skifter filteret.","polarity":"NEGATED","certainty":"CONFIRMED","status":"WITHDRAWN","sourceUtteranceIds":["u1"],"withdrawnByUtteranceIds":["u2"],"topic":"filter"}
            ],"openQuestions":[]}"""
        )
        assertTrue("DA partial withdrawal must pass: ${daRes.rejectedItems}", isAccepted(daRes))

        val enUtts = listOf(
            utt("u1", 1, 1000, "On 26 June Arthur inspects the boiler, and Nora replaces the gasket.", ""),
            utt("u2", 2, 5000, "Cancel Nora's gasket replacement; keep the boiler inspection on 26 June.", "")
        )
        val enRes = verifyJson(
            enUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Arthur inspects the boiler on 26 June.","owner":"Arthur","ownerGroundedIn":["u1"],"dueText":"26 June","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[
                {"id":"w1","text":"Nora replaces the gasket.","polarity":"NEGATED","certainty":"CONFIRMED","status":"WITHDRAWN","sourceUtteranceIds":["u1"],"withdrawnByUtteranceIds":["u2"],"topic":"gasket"}
            ],"openQuestions":[]}"""
        )
        assertTrue("EN partial withdrawal must pass: ${enRes.rejectedItems}", isAccepted(enRes))
    }

    @Test
    fun `passive mention cc notify or tentative second clause does not trigger omission in zh da en`() {
        val zhUtts = listOf(
            utt("u1", 1, 1000, "6月28日孙浩核对备件清单，并通知周婷知晓。", "6月28日孙浩核对备件清单，并通知周婷知晓。")
        )
        val zhRes = verifyJson(
            zhUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"孙浩于6月28日核对备件清单。","owner":"孙浩","ownerGroundedIn":["u1"],"dueText":"6月28日","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("ZH passive notify mention must pass: ${zhRes.rejectedItems}", isAccepted(zhRes))

        val daUtts = listOf(
            utt("u1", 1, 1000, "Den 28. juni tjekker Mikkel listen, og giver besked til Sofie.", "")
        )
        val daRes = verifyJson(
            daUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Mikkel tjekker listen den 28. juni.","owner":"Mikkel","ownerGroundedIn":["u1"],"dueText":"28. juni","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("DA passive notify second clause must pass: ${daRes.rejectedItems}", isAccepted(daRes))

        val enUtts = listOf(
            utt("u1", 1, 1000, "On 28 June Thomas checks the valve, and cc Laura for awareness.", "")
        )
        val enRes = verifyJson(
            enUtts,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Thomas checks the valve on 28 June.","owner":"Thomas","ownerGroundedIn":["u1"],"dueText":"28 June","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("EN passive CC mention must pass: ${enRes.rejectedItems}", isAccepted(enRes))
    }

    @Test
    fun `R59 30-item blind set passes 30 of 30 on R60 fixed replay`() {
        // Note: R59 baseline originally scored 28/30 (missed R59S29 zh & R59S30 da).
        val stream = requireNotNull(
            javaClass.classLoader?.getResourceAsStream("summary/r59_holdout_summary_blind.jsonl")
        ) { "Missing R59 regression classpath resource: summary/r59_holdout_summary_blind.jsonl" }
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
            println("R59_REPLAY $id | expected=$expectedClass | gotAccept=$accepted | ok=$ok | reasons=$reasons")
            if (ok) {
                passed++
            } else {
                failures += "$id (expected=$expectedClass, gotAccept=$accepted, reasons=$reasons)"
            }
        }
        println("R59_REPLAY_SUMMARY passed=$passed/30 failures=${failures.size}")
        assertTrue("R59 regression failures ($passed/30): ${failures.joinToString(" | ")}", failures.isEmpty())
        assertEquals(30, passed)
    }
}
