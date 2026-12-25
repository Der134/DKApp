package com.dkapp.review.summary

import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.summary.SummaryCertainty
import com.dkapp.data.summary.SummaryItemStatus
import com.dkapp.data.summary.SummaryPolarity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class R53PlanBVerificationAndRegressionTest {

    @Test
    fun `R52 28-item blind set passes 28 of 28 after R53 grounding fixes`() {
        val lines = requireNotNull(javaClass.getResourceAsStream("/summary/r52_holdout_summary_blind.jsonl"))
            .bufferedReader(Charsets.UTF_8).use { it.readLines() }.filter { it.isNotBlank() }
        assertEquals(28, lines.size)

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
        assertTrue("R52 regression failures ($passed/28): ${failures.joinToString(" | ")}", failures.isEmpty())
        assertEquals(28, passed)
    }

    @Test
    fun `location grounding enforces destination swap rejection and inherits unchanged site during handover`() {
        // Positive: handover omits location in u2 -> inherits unchanged site from u1
        val inheritUtts = listOf(
            utt("u1", "loc_inherit", 1, 1_000L, "A", "Kaj sender pumperne til depotet i Horsens den 3. april.", "Kaj在4月3日将水泵发往霍森斯分仓。"),
            utt("u2", "loc_inherit", 2, 12_000L, "B", "Ikke muligt for Kaj, så Lea overtager og sender pumperne den 8. april.", "Kaj无法完成，改由Lea接手并在4月8日发出水泵。")
        )
        val inheritOk = MeetingSummaryGroundingVerifier.verify(
            inheritUtts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "由Lea在4月8日将水泵发往霍森斯分仓。",
                        owner = "Lea",
                        ownerGroundedIn = listOf("u2"),
                        dueText = "4月8日",
                        sourceUtteranceIds = listOf("u1", "u2"),
                        supersedesUtteranceIds = listOf("u1")
                    )
                )
            ),
            "loc_inherit"
        )
        assertTrue("Expected inherited destination to pass: ${inheritOk.rejectedItems}", inheritOk.auditReport.passedStrictGate)

        // Negative: u2 specifies a new destination -> must NOT inherit old site from u1
        val overrideUtts = listOf(
            utt("u1", "loc_override", 1, 1_000L, "A", "Kaj kører udstyret til afdelingen i Horsens den 3. april.", "Kaj在4月3日将设备运往霍森斯部门。"),
            utt("u2", "loc_override", 2, 12_000L, "B", "Vi ændrer: Lea kører udstyret til afdelingen i Kolding den 8. april.", "变更：改由Lea在4月8日将设备运往科灵部门。")
        )
        val revertedSite = MeetingSummaryGroundingVerifier.verify(
            overrideUtts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "由Lea在4月8日将设备运往霍森斯部门。",
                        owner = "Lea",
                        ownerGroundedIn = listOf("u2"),
                        dueText = "4月8日",
                        sourceUtteranceIds = listOf("u1", "u2"),
                        supersedesUtteranceIds = listOf("u1")
                    )
                )
            ),
            "loc_override"
        )
        assertFalse("Expected reverted superseded destination to be rejected", revertedSite.auditReport.passedStrictGate)
        assertTrue(revertedSite.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_HALLUCINATED_NEW_FACT })

        // Negative: same category, different location
        val swapUtts = listOf(
            utt("u1", "loc_swap", 1, 1_000L, "A", "Mads leverer kablerne til lageret i Nyborg den 12. maj.", "Mads在5月12日将电缆送往尼堡仓库。")
        )
        val swapRes = MeetingSummaryGroundingVerifier.verify(
            swapUtts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "Mads在5月12日将电缆送往奥尔堡仓库。",
                        owner = "Mads",
                        ownerGroundedIn = listOf("u1"),
                        dueText = "5月12日",
                        sourceUtteranceIds = listOf("u1")
                    )
                )
            ),
            "loc_swap"
        )
        assertFalse("Expected different warehouse location to be rejected", swapRes.auditReport.passedStrictGate)
        assertTrue(swapRes.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_HALLUCINATED_NEW_FACT })
    }

    @Test
    fun `uncertainty cues reject CONFIRMED overclaim while allowing TENTATIVE openQuestion`() {
        val cases = listOf(
            Triple("da_uncert", "Vi er ikke sikre på, om vi skal udskifte serveren.", "还不确定是否要更换服务器。"),
            Triple("da_try", "Vi prøver måske at opgradere netværket næste kvartal.", "我们可能尝试下季度升级网络。"),
            Triple("en_unsure", "We don't know yet whether to migrate the archive.", "我们还不清楚是否要迁移归档。"),
            Triple("zh_tbd", "视情况先试试看调整排班。", "视情况先试试看调整排班。")
        )
        for ((sid, da, zh) in cases) {
            val utts = listOf(utt("u1", sid, 1, 1_000L, "A", da, zh))
            val overclaim = MeetingSummaryGroundingVerifier.verify(
                utts,
                emptyList(),
                CandidateMeetingSummary(
                    conclusions = listOf(
                        CandidateSummaryEntry(
                            id = "c1",
                            text = zh,
                            polarity = SummaryPolarity.AFFIRMATIVE,
                            certainty = SummaryCertainty.CONFIRMED,
                            sourceUtteranceIds = listOf("u1")
                        )
                    )
                ),
                sid
            )
            assertFalse("Expected CONFIRMED overclaim rejection for $sid", overclaim.auditReport.passedStrictGate)
            assertTrue(
                "Expected CERTAINTY_OVERCLAIM for $sid, got ${overclaim.rejectedItems}",
                overclaim.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_CERTAINTY_OVERCLAIM }
            )

            val okQuestion = MeetingSummaryGroundingVerifier.verify(
                utts,
                emptyList(),
                CandidateMeetingSummary(
                    openQuestions = listOf(
                        CandidateSummaryEntry(
                            id = "q1",
                            text = zh,
                            polarity = SummaryPolarity.AFFIRMATIVE,
                            certainty = SummaryCertainty.TENTATIVE,
                            sourceUtteranceIds = listOf("u1")
                        )
                    )
                ),
                sid
            )
            assertTrue("Expected TENTATIVE openQuestion to pass for $sid: ${okQuestion.rejectedItems}", okQuestion.auditReport.passedStrictGate)
        }
    }

    @Test
    fun `prohibition on draft document is preserved as CONFIRMED NEGATED while epistemic hedge on draft is rejected`() {
        // Positive: explicit prohibition on draft noun with NO epistemic hedge
        val prohibUtts = listOf(
            utt("u1", "draft_prohib", 1, 1_000L, "A", "Teamet må ikke distribuere udkastet før fredag.", "团队在周五前不得分发草案。")
        )
        val prohibRes = MeetingSummaryGroundingVerifier.verify(
            prohibUtts,
            emptyList(),
            CandidateMeetingSummary(
                conclusions = listOf(
                    CandidateSummaryEntry(
                        id = "c1",
                        text = "团队在周五前不得分发草案。",
                        polarity = SummaryPolarity.NEGATED,
                        certainty = SummaryCertainty.CONFIRMED,
                        sourceUtteranceIds = listOf("u1")
                    )
                )
            ),
            "draft_prohib"
        )
        assertTrue("Expected prohibition on draft to pass: ${prohibRes.rejectedItems}", prohibRes.auditReport.passedStrictGate)

        // Negative: epistemic hedge + draft noun -> still tentative-only
        val hedgeUtts = listOf(
            utt("u1", "draft_hedge", 1, 1_000L, "A", "Vi overvejer måske ikke at anvende udkastet.", "我们也许会考虑不采用该草案。")
        )
        val hedgeRes = MeetingSummaryGroundingVerifier.verify(
            hedgeUtts,
            emptyList(),
            CandidateMeetingSummary(
                conclusions = listOf(
                    CandidateSummaryEntry(
                        id = "c1",
                        text = "不采用该草案。",
                        polarity = SummaryPolarity.NEGATED,
                        certainty = SummaryCertainty.CONFIRMED,
                        sourceUtteranceIds = listOf("u1")
                    )
                )
            ),
            "draft_hedge"
        )
        assertFalse("Expected hedged draft to be rejected as CONFIRMED", hedgeRes.auditReport.passedStrictGate)
        assertTrue(hedgeRes.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_CERTAINTY_OVERCLAIM })
    }

    @Test
    fun `colloquial withdrawal idioms in DA ZH EN pass in withdrawnItems and reject in active section`() {
        val idioms = listOf(
            Triple("cw_da_shelf", "Vi lægger ideen på hylden og lukker sagen.", "我们把想法束之高阁并结案。"),
            Triple("cw_da_strike", "Så streger vi forslaget og tager det af bordet.", "我们划掉这个提议并移出清单。"),
            Triple("cw_zh_stop", "这个方案就此作罢，不再推进。", "这个方案就此作罢，不再推进。"),
            Triple("cw_en_plug", "Let's pull the plug and call it off.", "我们终止并取消这个计划。")
        )
        for ((sid, da, zh) in idioms) {
            val utts = listOf(
                utt("u1", sid, 1, 1_000L, "A", "Vi indfører en ny ordning for depotet fra næste måned.", "我们下月推行新的仓库制度。"),
                utt("u2", sid, 2, 9_000L, "B", da, zh)
            )
            val okWithdrawn = MeetingSummaryGroundingVerifier.verify(
                utts,
                emptyList(),
                CandidateMeetingSummary(
                    withdrawnItems = listOf(
                        CandidateSummaryEntry(
                            id = "w1",
                            text = "仓库新制度提议已撤回。",
                            polarity = SummaryPolarity.NEGATED,
                            certainty = SummaryCertainty.CONFIRMED,
                            status = SummaryItemStatus.WITHDRAWN,
                            sourceUtteranceIds = listOf("u1", "u2"),
                            withdrawnByUtteranceIds = listOf("u2"),
                            topic = "仓库新制度"
                        )
                    )
                ),
                sid
            )
            assertTrue("Expected withdrawn idiom to pass for $sid: ${okWithdrawn.rejectedItems}", okWithdrawn.auditReport.passedStrictGate)

            val badActive = MeetingSummaryGroundingVerifier.verify(
                utts,
                emptyList(),
                CandidateMeetingSummary(
                    conclusions = listOf(
                        CandidateSummaryEntry(
                            id = "c1",
                            text = "采用仓库新制度。",
                            polarity = SummaryPolarity.AFFIRMATIVE,
                            certainty = SummaryCertainty.CONFIRMED,
                            sourceUtteranceIds = listOf("u1")
                        )
                    )
                ),
                sid
            )
            assertFalse("Expected active item to be rejected after withdrawal idiom for $sid", badActive.auditReport.passedStrictGate)
            assertTrue(
                "Expected WITHDRAWN_BY_LATER_UTTERANCE for $sid, got ${badActive.rejectedItems}",
                badActive.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_WITHDRAWN_BY_LATER_UTTERANCE }
            )
        }
    }

    @Test
    fun `same person multiple unrelated tasks are both kept while revision on same task rejects old`() {
        val multiUtts = listOf(
            utt("u1", "same_owner_multi", 1, 1_000L, "A", "Nora kalibrerer termometeret på lageret den 4. maj.", "Nora在5月4日校准仓库的温度计。"),
            utt("u2", "same_owner_multi", 2, 12_000L, "B", "Vi ændrer planen: Nora aflyser mødet med leverandøren den 18. juni.", "计划变更：Nora取消6月18日与供应商的会议。")
        )
        val multiRes = MeetingSummaryGroundingVerifier.verify(
            multiUtts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "Nora在5月4日校准仓库的温度计。",
                        owner = "Nora",
                        ownerGroundedIn = listOf("u1"),
                        dueText = "5月4日",
                        sourceUtteranceIds = listOf("u1")
                    )
                ),
                withdrawnItems = listOf(
                    CandidateSummaryEntry(
                        id = "w1",
                        text = "Nora取消6月18日与供应商的会议。",
                        polarity = SummaryPolarity.NEGATED,
                        certainty = SummaryCertainty.CONFIRMED,
                        status = SummaryItemStatus.WITHDRAWN,
                        sourceUtteranceIds = listOf("u2"),
                        withdrawnByUtteranceIds = listOf("u2")
                    )
                )
            ),
            "same_owner_multi"
        )
        assertTrue(
            "Expected unrelated second task by same owner NOT to cancel first task: ${multiRes.rejectedItems}",
            multiRes.auditReport.passedStrictGate
        )

        // Contrast: same owner + same salient deliverable revised later -> MUST reject stale u1
        val reviseUtts = listOf(
            utt("u1", "same_owner_rev", 1, 1_000L, "A", "Nora kalibrerer termometeret på lageret den 4. maj.", "Nora在5月4日校准仓库的温度计。"),
            utt("u2", "same_owner_rev", 2, 12_000L, "B", "Vi ændrer planen: Nora kalibrerer termometeret den 18. juni.", "计划变更：Nora改在6月18日校准温度计。")
        )
        val revRes = MeetingSummaryGroundingVerifier.verify(
            reviseUtts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "Nora在5月4日校准仓库的温度计。",
                        owner = "Nora",
                        ownerGroundedIn = listOf("u1"),
                        dueText = "5月4日",
                        sourceUtteranceIds = listOf("u1")
                    )
                )
            ),
            "same_owner_rev"
        )
        assertFalse("Expected revised same task to reject stale u1", revRes.auditReport.passedStrictGate)
        assertTrue(
            "Expected SUPERSEDED_BY_LATER_UTTERANCE, got ${revRes.rejectedItems}",
            revRes.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_SUPERSEDED_BY_LATER_UTTERANCE }
        )
    }

    @Test
    fun `withdrawal then recommit accepts u3 citations and rejects stale u1 or omitted u3`() {
        val utts = listOf(
            utt("u1", "recommit", 1, 1_000L, "A", "Poul rengør ventilationsristen den 2. juni.", "Poul在6月2日清理通风口格栅。"),
            utt("u2", "recommit", 2, 10_000L, "B", "Vi aflyser rengøringen af ventilationsristen.", "我们取消通风口格栅的清理。"),
            utt("u3", "recommit", 3, 20_000L, "A", "Opdatering: vi genoptager og Poul rengør ventilationsristen den 9. juni.", "更新：我们恢复执行，Poul于6月9日清理通风口格栅。")
        )

        fun verifyWith(sourceIds: List<String>, supersedesIds: List<String> = emptyList()) =
            MeetingSummaryGroundingVerifier.verify(
                utts,
                emptyList(),
                CandidateMeetingSummary(
                    actionItems = listOf(
                        CandidateActionItem(
                            id = "a1",
                            text = "Poul于6月9日清理通风口格栅。",
                            owner = "Poul",
                            ownerGroundedIn = listOf("u3"),
                            dueText = "6月9日",
                            sourceUtteranceIds = sourceIds,
                            supersedesUtteranceIds = supersedesIds
                        )
                    )
                ),
                "recommit"
            )

        assertTrue("u3 only should pass", verifyWith(listOf("u3")).auditReport.passedStrictGate)
        assertTrue("u1+u3 should pass", verifyWith(listOf("u1", "u3")).auditReport.passedStrictGate)
        assertTrue("u1+u2+u3 with supersedes should pass", verifyWith(listOf("u1", "u2", "u3"), listOf("u1", "u2")).auditReport.passedStrictGate)
        assertTrue("u1+u2+u3 without supersedes should pass when u3 reinstates", verifyWith(listOf("u1", "u2", "u3")).auditReport.passedStrictGate)

        // Citing only u1 MUST reject as WITHDRAWN_BY_LATER_UTTERANCE
        val staleRes = MeetingSummaryGroundingVerifier.verify(
            utts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "Poul在6月2日清理通风口格栅。",
                        owner = "Poul",
                        ownerGroundedIn = listOf("u1"),
                        dueText = "6月2日",
                        sourceUtteranceIds = listOf("u1")
                    )
                )
            ),
            "recommit"
        )
        assertFalse("Citing only withdrawn u1 must be rejected", staleRes.auditReport.passedStrictGate)
        assertTrue(staleRes.rejectedItems.any { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_WITHDRAWN_BY_LATER_UTTERANCE })

        // Omitting u3 while summarizing another item MUST trigger MISSING_COMMITMENT_COVERAGE
        val uttsWithExtra = utts + utt("u4", "recommit", 4, 30_000L, "B", "Sofie sender fakturaen den 11. juni.", "Sofie在6月11日发送发票。")
        val omitRes = MeetingSummaryGroundingVerifier.verify(
            uttsWithExtra,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "Sofie在6月11日发送发票。",
                        owner = "Sofie",
                        ownerGroundedIn = listOf("u4"),
                        dueText = "6月11日",
                        sourceUtteranceIds = listOf("u4")
                    )
                )
            ),
            "recommit"
        )
        assertFalse("Omitting reinstated u3 must fail coverage", omitRes.auditReport.passedStrictGate)
        assertTrue("u3" in omitRes.auditReport.omittedCommitmentUtteranceIds)
    }

    @Test
    fun `structural commitment fallback catches omitted declarative commitment but ignores past-tense observation`() {
        val utts = listOf(
            utt("u1", "struct_fb", 1, 1_000L, "A", "Henrik åbner porten den 14. juli.", "Henrik在7月14日开启大门。"),
            utt("u2", "struct_fb", 2, 5_000L, "B", "Grethe var i Odense den 1. maj.", "Grethe曾在5月1日去过欧登塞。"),
            utt("u3", "struct_fb", 3, 9_000L, "A", "Lene afleverer nøglen den 20. juli.", "Lene在7月20日交付钥匙。")
        )
        val res = MeetingSummaryGroundingVerifier.verify(
            utts,
            emptyList(),
            CandidateMeetingSummary(
                actionItems = listOf(
                    CandidateActionItem(
                        id = "a1",
                        text = "Lene在7月20日交付钥匙。",
                        owner = "Lene",
                        ownerGroundedIn = listOf("u3"),
                        dueText = "7月20日",
                        sourceUtteranceIds = listOf("u3")
                    )
                )
            ),
            "struct_fb"
        )
        assertFalse("Expected u1 to be caught as omitted commitment", res.auditReport.passedStrictGate)
        assertTrue("u1 should be flagged omitted", "u1" in res.auditReport.omittedCommitmentUtteranceIds)
        assertFalse("Past-tense u2 must NOT be flagged omitted", "u2" in res.auditReport.omittedCommitmentUtteranceIds)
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
