package com.dkapp.review.summary

import com.dkapp.data.db.UtteranceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class R55PlanBVerificationAndRegressionTest {

    @Test
    fun `R54 30-item blind set passes 30 of 30 on R55 fixed replay (immutable R54 first-run remains 22 of 30)`() {
        val lines = requireNotNull(javaClass.getResourceAsStream("/summary/r54_holdout_summary_blind.jsonl"))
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
            println("R54_REPLAY $id | expected=$expectedClass | gotAccept=$accepted | ok=$ok | reasons=$reasons")
            if (ok) {
                passed++
            } else {
                failures += "$id (expected=$expectedClass, gotAccept=$accepted, reasons=$reasons)"
            }
        }
        println("R54_REPLAY_SUMMARY passed=$passed/30 failures=${failures.size}")
        assertTrue("R54 regression failures ($passed/30): ${failures.joinToString(" | ")}", failures.isEmpty())
        assertEquals(30, passed)
    }
}
