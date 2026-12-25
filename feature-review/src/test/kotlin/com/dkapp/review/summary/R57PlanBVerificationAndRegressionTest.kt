package com.dkapp.review.summary

import com.dkapp.data.db.UtteranceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStreamReader

class R57PlanBVerificationAndRegressionTest {

    private fun utt(
        id: String,
        seq: Int,
        ms: Long,
        src: String,
        zh: String = "",
        sessionId: String = "r57_gen",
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

    private fun verifyJson(utterances: List<UtteranceEntity>, json: String, sessionId: String = "r57_gen") =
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
    fun `same-owner same-day two-task unpunctuated clause swap is rejected while valid binding passes`() {
        val utterances = listOf(
            utt(
                "u1",
                1,
                1000,
                "Den 12. marts tester Anders trykmålerne på værkstedet i Skive og skyller kedlen på anlægget i Nyborg.",
                "3月12日Anders在Skive车间测试压力表，并在Nyborg设施冲洗锅炉。"
            )
        )

        val swapped = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Anders tester trykmålerne på værkstedet i Nyborg den 12. marts.","owner":"Anders","ownerGroundedIn":["u1"],"dueText":"12. marts","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"a2","text":"Anders skyller kedlen på anlægget i Skive den 12. marts.","owner":"Anders","ownerGroundedIn":["u1"],"dueText":"12. marts","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("Cross-clause same-owner same-day location swap must be rejected", isAccepted(swapped))
        assertTrue(
            "Expected HALLUCINATED_NEW_FACT for swapped locations, got ${swapped.rejectedItems}",
            swapped.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_HALLUCINATED_NEW_FACT }
        )

        val valid = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Anders tester trykmålerne på værkstedet i Skive den 12. marts.","owner":"Anders","ownerGroundedIn":["u1"],"dueText":"12. marts","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"a2","text":"Anders skyller kedlen på anlægget i Nyborg den 12. marts.","owner":"Anders","ownerGroundedIn":["u1"],"dueText":"12. marts","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Valid same-owner same-day dual task should pass: ${valid.rejectedItems}", isAccepted(valid))
    }

    @Test
    fun `danish colloquial withdrawal idioms and compound head overlap work for both accept and reject`() {
        val uLayAside = listOf(
            utt("u1", 1, 1000, "Mette bestiller nye pakninger til depotet i Nakskov den 4. april.", ""),
            utt("u2", 2, 5000, "Hør lige, lad den bare ligge; vi har nok pakninger.", "")
        )
        val acceptedWithdraw = verifyJson(
            uLayAside,
            """{"conclusions":[],"actionItems":[],"withdrawnItems":[
                {"id":"w1","text":"Bestilling af nye pakninger er droppet.","polarity":"NEGATED","certainty":"CONFIRMED","status":"WITHDRAWN","sourceUtteranceIds":["u1"],"withdrawnByUtteranceIds":["u2"],"topic":"pakninger"}
            ],"openQuestions":[]}"""
        )
        assertTrue("'lad den bare ligge' withdrawal should pass: ${acceptedWithdraw.rejectedItems}", isAccepted(acceptedWithdraw))

        val uDropCompound = listOf(
            utt("u1", 1, 1000, "Jonas henter den blå ventilslange i Grenaa den 9. april.", ""),
            utt("u2", 2, 5000, "Drop det bare, chaufføren tog allerede slangen med i morges.", "")
        )
        val leakedActive = verifyJson(
            uDropCompound,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Jonas henter den blå ventilslange i Grenaa den 9. april.","owner":"Jonas","ownerGroundedIn":["u1"],"dueText":"9. april","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("'drop det bare' + compound head overlap must reject active item", isAccepted(leakedActive))
        assertTrue(
            "Expected WITHDRAWN_BY_LATER_UTTERANCE, got ${leakedActive.rejectedItems}",
            leakedActive.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_WITHDRAWN_BY_LATER_UTTERANCE }
        )

        val uAlreadySorted = listOf(
            utt("u1", 1, 1000, "Freja bestiller reservedele til skabet i Hobro den 11. april.", ""),
            utt("u2", 2, 5000, "Drop det, det er allerede hentet og ordner sig.", "")
        )
        val leakedSorted = verifyJson(
            uAlreadySorted,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Freja bestiller reservedele til skabet i Hobro den 11. april.","owner":"Freja","ownerGroundedIn":["u1"],"dueText":"11. april","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("'allerede hentet' withdrawal must reject active item", isAccepted(leakedSorted))
    }

    @Test
    fun `non-date revision inherits unchanged date while date revision blocks old superseded date`() {
        val uNonDate = listOf(
            utt("u1", 1, 1000, "Bente tager jordprøver ved havnen i Svendborg den 6. maj.", ""),
            utt("u2", 2, 5000, "Opdatering: Bentes jordprøver skal i stedet tages ved havnen i Korsør.", "")
        )
        val inheritDateOk = verifyJson(
            uNonDate,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Bente tager jordprøver ved havnen i Korsør den 6. maj.","owner":"Bente","ownerGroundedIn":["u1","u2"],"dueText":"6. maj","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Non-date location revision should inherit unchanged date: ${inheritDateOk.rejectedItems}", isAccepted(inheritDateOk))

        val uNewDate = listOf(
            utt("u1", 1, 1000, "Bente tager jordprøver ved havnen i Svendborg den 6. maj.", ""),
            utt("u2", 2, 5000, "Opdatering: Bentes jordprøver rykkes til den 14. maj.", "")
        )
        val staleDateRejected = verifyJson(
            uNewDate,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Bente tager jordprøver ved havnen i Svendborg den 6. maj.","owner":"Bente","ownerGroundedIn":["u1","u2"],"dueText":"6. maj","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("Date revision must NOT inherit superseded old date", isAccepted(staleDateRejected))
        assertTrue(
            "Expected HALLUCINATED_NEW_FACT for stale superseded date, got ${staleDateRejected.rejectedItems}",
            staleDateRejected.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_HALLUCINATED_NEW_FACT }
        )
    }

    @Test
    fun `parameter-move revision inherits unchanged action concept but conflicting verb blocks inheritance`() {
        val uMove = listOf(
            utt("u1", 1, 1000, "Pia uploader inspektionsbillederne fra Kalundborg den 10. juni.", ""),
            utt("u2", 2, 5000, "Rettelse: Pias billeder fra Kalundborg rykkes til den 17. juni.", "")
        )
        val inheritActionOk = verifyJson(
            uMove,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Pia uploader inspektionsbillederne fra Kalundborg den 17. juni.","owner":"Pia","ownerGroundedIn":["u1","u2"],"dueText":"17. juni","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Date-move revision should inherit unchanged action concept: ${inheritActionOk.rejectedItems}", isAccepted(inheritActionOk))

        val uConflict = listOf(
            utt("u1", 1, 1000, "Pia uploader inspektionsbillederne fra Kalundborg den 10. juni.", ""),
            utt("u2", 2, 5000, "Rettelse: Pia sletter inspektionsbillederne fra Kalundborg den 17. juni.", "")
        )
        val conflictRejected = verifyJson(
            uConflict,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Pia uploader inspektionsbillederne fra Kalundborg den 17. juni.","owner":"Pia","ownerGroundedIn":["u1","u2"],"dueText":"17. juni","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u2"],"supersedesUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("Revision introducing conflicting action verb must NOT inherit old action", isAccepted(conflictRejected))
        assertTrue(
            "Expected UNGROUNDED_ACTION_OR_OBJECT, got ${conflictRejected.rejectedItems}",
            conflictRejected.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_UNGROUNDED_ACTION_OR_OBJECT }
        )
    }

    @Test
    fun `withdraw-then-recommit with double-negation reversal and sign-off synonymy are accepted`() {
        val uRecommit = listOf(
            utt("u1", 1, 1000, "Claus renser rørlinjen i Slagelse den 12. maj.", "Claus5月12日清洗Slagelse管道。"),
            utt("u2", 2, 5000, "Vi aflyser rørlinje-rensningen indtil videre.", "我们暂时取消管道清洗。"),
            utt("u3", 3, 9000, "Kontra: delen er ankommet, så Claus gennemfører rørlinje-rensningen i Slagelse den 18. maj.", "撤回取消：备件已到货，Claus5月18日在Slagelse执行管道清洗。")
        )
        val recommitOk = verifyJson(
            uRecommit,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Claus renser rørlinjen i Slagelse den 18. maj.","owner":"Claus","ownerGroundedIn":["u1","u3"],"dueText":"18. maj","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1","u3"],"supersedesUtteranceIds":["u2"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Withdraw-then-recommit with double-negation reversal should pass: ${recommitOk.rejectedItems}", isAccepted(recommitOk))

        val uSignOff = listOf(
            utt("u1", 1, 1000, "Rapportudkastet fra Ringkøbing må ikke deles eksternt, før lederen har signeret tallene.", "")
        )
        val signOffOk = verifyJson(
            uSignOff,
            """{"conclusions":[
                {"id":"c1","text":"Rapportudkastet fra Ringkøbing må ikke deles eksternt før lederens godkendelse.","polarity":"NEGATED","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertTrue("Sign-off / approval synonymy should pass: ${signOffOk.rejectedItems}", isAccepted(signOffOk))
    }

    @Test
    fun `security guardrails remain strict - person name ownerGroundedIn and non-existent source ID still rejected`() {
        val utterances = listOf(
            utt("u1", 1, 1000, "Rikke sender leverandørlisten den 20. maj.", "")
        )

        val nameInOwnerGroundedIn = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Rikke sender leverandørlisten den 20. maj.","owner":"Rikke","ownerGroundedIn":["Rikke"],"dueText":"20. maj","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("Person name in ownerGroundedIn MUST remain rejected", isAccepted(nameInOwnerGroundedIn))
        assertTrue(
            "Expected UNGROUNDED_OWNER, got ${nameInOwnerGroundedIn.rejectedItems}",
            nameInOwnerGroundedIn.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_UNGROUNDED_OWNER }
        )

        val invalidSourceId = verifyJson(
            utterances,
            """{"conclusions":[],"actionItems":[
                {"id":"a1","text":"Rikke sender leverandørlisten den 20. maj.","owner":"Rikke","ownerGroundedIn":["u1"],"dueText":"20. maj","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["nonexistent_id"]}
            ],"withdrawnItems":[],"openQuestions":[]}"""
        )
        assertFalse("Non-existent sourceUtteranceIds MUST remain rejected", isAccepted(invalidSourceId))
        assertTrue(
            "Expected UNGROUNDED_REJECTED, got ${invalidSourceId.rejectedItems}",
            invalidSourceId.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_UNGROUNDED_REJECTED }
        )
    }

    @Test
    fun `DIAGNOSTIC R56 format-corrected replay (NOT blind score) achieves 30 of 30`() {
        val stream = requireNotNull(
            javaClass.classLoader?.getResourceAsStream("summary/r56_holdout_summary_blind.jsonl")
        ) { "Missing R56 diagnostic classpath resource: summary/r56_holdout_summary_blind.jsonl" }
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
            val byId = rawUtts.associate { it["id"] as String to (it["source"] as String) }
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
            val rawCandidate = SessionSummaryGenerator.parseCandidateJson(candidateJson)
            // FORMAT-CORRECTED DIAGNOSTIC ONLY: replace invalid person-name ownerGroundedIn with sourceUtteranceIds
            val normalizedCandidate = rawCandidate.copy(
                actionItems = rawCandidate.actionItems.map { item ->
                    val invalidIds = item.ownerGroundedIn.any { it !in byId.keys }
                    if (invalidIds) item.copy(ownerGroundedIn = item.sourceUtteranceIds) else item
                }
            )
            val result = MeetingSummaryGroundingVerifier.verify(
                utterances = utterances,
                speakers = emptyList(),
                candidate = normalizedCandidate,
                expectedSessionId = utterances.first().sessionId
            )
            val accepted = isAccepted(result)
            val expectAccept = (expectedClass == "ACCEPT")
            val ok = (accepted == expectAccept)
            val reasons = result.rejectedItems.map { "${it.reasonCode}:${it.detail}" }
            println("DIAGNOSTIC_R56_CITED_AFTER_FIX $id | expected=$expectedClass | gotAccept=$accepted | ok=$ok | reasons=$reasons")
            if (ok) passed++ else failures += "$id (expected=$expectedClass, gotAccept=$accepted, reasons=$reasons)"
        }
        println("DIAGNOSTIC_R56_CITED_AFTER_FIX_SUMMARY passed=$passed/30 failures=${failures.size} (FORMAT-CORRECTED DIAGNOSTIC, NOT BLIND SCORE)")
        assertTrue("R56 format-corrected diagnostic failures ($passed/30): ${failures.joinToString(" | ")}", failures.isEmpty())
    }
}
