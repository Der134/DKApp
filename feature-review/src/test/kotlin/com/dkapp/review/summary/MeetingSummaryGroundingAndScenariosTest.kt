package com.dkapp.review.summary

import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SessionModes
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.summary.SUMMARY_SCHEMA_VERSION
import com.dkapp.data.summary.SummaryCertainty
import com.dkapp.data.summary.SummaryItemStatus
import com.dkapp.data.summary.SummaryPolarity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MeetingSummaryGroundingAndScenariosTest {

    @Test
    fun `prompt builder formats exact utterance headers and prefers refinedTranslation`() {
        val session = session("s_prompt", "季度评审")
        val speakers = listOf(
            SpeakerEntity("s_prompt", "A", "Lars", "#0284C7", isUserLocked = true),
            SpeakerEntity("s_prompt", "B", "Mette", "#059669", isUserLocked = true)
        )
        val utts = listOf(
            utt("u1", "s_prompt", 1, 5_000L, "A", "Vi starter kl. halv fire.", "我们三点半开始（初译）", refined = "我们下午三点半开始。"),
            utt("u2", "s_prompt", 2, 65_000L, "B", "Budgettet er godkendt.", "预算已批准。")
        )

        val prompt = SessionSummaryGenerator.buildPrompt(session, utts, speakers)
        assertTrue(prompt.contains("不等同于逐句 Hy-MT3-7B 上下文精校译文"))
        assertTrue(prompt.contains("[u=u1 | #1 | 00:05 | Lars] Vi starter kl. halv fire. => 我们下午三点半开始。"))
        assertTrue(prompt.contains("[u=u2 | #2 | 01:05 | Mette] Budgettet er godkendt. => 预算已批准。"))
        assertFalse(prompt.contains("（初译）"))
    }

    @Test
    fun `strict JSON parser rejects duplicate keys, trailing commas, trailing garbage, and invalid enums`() {
        val session = session("s_json", "解析校验")
        val utts = listOf(utt("u1", "s_json", 1, 1_000L, "A", "Vi godkender planen.", "我们批准该计划。"))

        val badPayloads = listOf(
            """{"conclusions":[],"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}""",
            """{"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[],}""",
            """{"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]} trailing""",
            """```json {"conclusions":[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]} ```""",
            """{conclusions:[],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}""",
            """{"conclusions":[],"actionItems":[],"withdrawnItems":[]}"""
        )
        for (payload in badPayloads) {
            val gen = SessionSummaryGenerator(fixedBackend(payload))
            try {
                gen.generate(session, utts)
                fail("Expected SummaryJsonParseException for payload: $payload")
            } catch (_: SummaryJsonParseException) {
                // expected
            }
        }

        // Item-level invalid enum is isolated into rejectedItems as MALFORMED_ITEM
        val badEnumJson = """
            {
              "conclusions": [
                {"id":"c1","text":"批准计划","polarity":"SORT_OF","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
              ],
              "actionItems": [],
              "withdrawnItems": [],
              "openQuestions": []
            }
        """.trimIndent()
        val doc = SessionSummaryGenerator(fixedBackend(badEnumJson)).generate(session, utts)
        assertTrue(doc.conclusions.isEmpty())
        assertEquals(1, doc.rejectedItems.size)
        assertEquals(MeetingSummaryGroundingVerifier.REASON_MALFORMED_ITEM, doc.rejectedItems[0].reasonCode)
        assertFalse(doc.auditReport.passedStrictGate)
    }

    // --- 5 Distinct Multi-Speaker Danish/Chinese Meeting Scenarios ---

    @Test
    fun `scenario 1 budget and VAT approval passes strict grounding with clause-scoped VAT negation`() {
        val sid = "scen_1_vat"
        val speakers = listOf(
            SpeakerEntity(sid, "A", "Lars", "#0284C7", true),
            SpeakerEntity(sid, "B", "Anna", "#059669", true)
        )
        val utts = listOf(
            utt("u1", sid, 1, 2_000L, "A", "Vi godkender budgettet på 120.000 kr ex moms.", "我们批准120,000克朗不含增值税的预算。"),
            utt("u2", sid, 2, 8_000L, "B", "Ja, med 25% moms bliver det i alt 150.000 kroner.", "是的，加上25%增值税后总计150,000克朗。")
        )
        val json = """
            {
              "conclusions": [
                {
                  "id": "c1",
                  "text": "批准120,000克朗预算（不含增值税）。",
                  "polarity": "AFFIRMATIVE",
                  "certainty": "CONFIRMED",
                  "sourceUtteranceIds": ["u1"],
                  "topic": "预算"
                },
                {
                  "id": "c2",
                  "text": "计入25%增值税后总计150,000 DKK。",
                  "polarity": "AFFIRMATIVE",
                  "certainty": "CONFIRMED",
                  "sourceUtteranceIds": ["u2"],
                  "topic": "增值税"
                }
              ],
              "actionItems": [],
              "withdrawnItems": [],
              "openQuestions": []
            }
        """.trimIndent()

        val doc = SessionSummaryGenerator(fixedBackend(json)).generate(session(sid, "预算与VAT审批"), utts, speakers)
        assertEquals(SUMMARY_SCHEMA_VERSION, doc.schemaVersion)
        assertTrue(doc.isWholeMeetingSummary)
        assertFalse(doc.isPerUtteranceRefinement)
        assertTrue("Expected strict gate pass, got rejected=${doc.rejectedItems}", doc.auditReport.passedStrictGate)
        assertEquals(2, doc.conclusions.size)
        assertEquals(0, doc.auditReport.hallucinatedNewFactCount)
        assertEquals(0, doc.auditReport.negationScopeMismatchCount)
    }

    @Test
    fun `scenario 2 owner and deadline change validates supersedesUtteranceIds and grounded owner`() {
        val sid = "scen_2_change"
        val speakers = listOf(
            SpeakerEntity(sid, "A", "Lars", "#0284C7", true),
            SpeakerEntity(sid, "B", "Mette", "#059669", true)
        )
        val utts = listOf(
            utt("u1", sid, 1, 1_000L, "A", "Lars sender rapporten i uge 42.", "Lars在第42周发送报告。"),
            utt("u2", sid, 2, 12_000L, "B", "Vi ændrer planen: Mette overtager og sender rapporten i uge 44.", "我们调整计划：改由Mette负责并在第44周发送报告。")
        )
        val json = """
            {
              "conclusions": [],
              "actionItems": [
                {
                  "id": "a1",
                  "text": "由Mette负责在第44周发送报告。",
                  "owner": "Mette",
                  "ownerGroundedIn": ["u2"],
                  "dueText": "第44周",
                  "polarity": "AFFIRMATIVE",
                  "certainty": "CONFIRMED",
                  "sourceUtteranceIds": ["u1", "u2"],
                  "supersedesUtteranceIds": ["u1"]
                }
              ],
              "withdrawnItems": [],
              "openQuestions": []
            }
        """.trimIndent()

        val doc = SessionSummaryGenerator(fixedBackend(json)).generate(session(sid, "负责人与期限变更"), utts, speakers)
        assertTrue("Expected strict gate pass, got rejected=${doc.rejectedItems}", doc.auditReport.passedStrictGate)
        assertEquals(1, doc.actionItems.size)
        assertEquals("Mette", doc.actionItems[0].owner)
        assertEquals(listOf("u1"), doc.actionItems[0].supersedesUtteranceIds)
        assertEquals(listOf("u2"), doc.actionItems[0].ownerGroundedIn)
        assertEquals(0, doc.auditReport.ungroundedOwnerCount)
        assertEquals(0, doc.auditReport.invalidSupersedesCount)
    }

    @Test
    fun `scenario 3 withdrawn proposal stays strictly in withdrawnItems with withdrawnByUtteranceIds`() {
        val sid = "scen_3_withdraw"
        val speakers = listOf(
            SpeakerEntity(sid, "A", "Kasper", "#0284C7", true),
            SpeakerEntity(sid, "B", "Lin", "#059669", true)
        )
        val utts = listOf(
            utt("u1", sid, 1, 3_000L, "A", "Vi foreslår 20% rabat på første ordre.", "我们建议首单给予20%折扣。"),
            utt("u2", sid, 2, 10_000L, "B", "Det giver for lav margin.", "那样利润率太低了。"),
            utt("u3", sid, 3, 18_000L, "A", "Godt, vi trækker forslaget om 20% rabat tilbage.", "好，我们撤回20%折扣的提议。")
        )
        val json = """
            {
              "conclusions": [],
              "actionItems": [],
              "withdrawnItems": [
                {
                  "id": "w1",
                  "text": "首单20%折扣提议已撤回。",
                  "polarity": "NEGATED",
                  "certainty": "CONFIRMED",
                  "status": "WITHDRAWN",
                  "sourceUtteranceIds": ["u1", "u3"],
                  "withdrawnByUtteranceIds": ["u3"],
                  "topic": "折扣"
                }
              ],
              "openQuestions": []
            }
        """.trimIndent()

        val doc = SessionSummaryGenerator(fixedBackend(json)).generate(session(sid, "撤回提议会"), utts, speakers)
        assertTrue("Expected strict gate pass, got rejected=${doc.rejectedItems}", doc.auditReport.passedStrictGate)
        assertTrue(doc.conclusions.isEmpty())
        assertTrue(doc.actionItems.isEmpty())
        assertEquals(1, doc.withdrawnItems.size)
        assertEquals(SummaryItemStatus.WITHDRAWN, doc.withdrawnItems[0].status)
        assertEquals(listOf("u3"), doc.withdrawnItems[0].withdrawnByUtteranceIds)
        assertEquals(0, doc.auditReport.withdrawalViolationCount)
    }

    @Test
    fun `scenario 4 disputed open question is isolated from confirmed conclusions`() {
        val sid = "scen_4_dispute"
        val speakers = listOf(
            SpeakerEntity(sid, "A", "Søren", "#0284C7", true),
            SpeakerEntity(sid, "B", "Wei", "#059669", true)
        )
        val utts = listOf(
            utt("u1", sid, 1, 4_000L, "A", "Jeg synes levering bør være 15. november i København.", "我认为交付应定在11月15日哥本哈根。"),
            utt("u2", sid, 2, 11_000L, "B", "Vi er uenige, vi har ikke besluttet om det skal være 1. december i Aarhus.", "我们存在分歧，尚未决定是否改为12月1日奥胡斯。")
        )
        val json = """
            {
              "conclusions": [],
              "actionItems": [],
              "withdrawnItems": [],
              "openQuestions": [
                {
                  "id": "q1",
                  "text": "交付日期（11月15日或12月1日）与地点（哥本哈根或奥胡斯）仍存争议，尚未达成一致。",
                  "polarity": "UNDETERMINED",
                  "certainty": "UNDETERMINED",
                  "sourceUtteranceIds": ["u1", "u2"],
                  "topic": "交付"
                }
              ]
            }
        """.trimIndent()

        val doc = SessionSummaryGenerator(fixedBackend(json)).generate(session(sid, "交付争议会"), utts, speakers)
        assertTrue("Expected strict gate pass, got rejected=${doc.rejectedItems}", doc.auditReport.passedStrictGate)
        assertTrue(doc.conclusions.isEmpty())
        assertEquals(1, doc.openQuestions.size)
        assertEquals(SummaryCertainty.UNDETERMINED, doc.openQuestions[0].certainty)
        assertEquals(0, doc.auditReport.openQuestionLeakCount)
    }

    @Test
    fun `scenario 5 multi-amount contract revision grounds Danish vigesimal week, halv clock, DKK, EUR, and percent`() {
        val sid = "scen_5_contract"
        val speakers = listOf(
            SpeakerEntity(sid, "A", "Henrik", "#0284C7", true),
            SpeakerEntity(sid, "B", "Mei", "#059669", true)
        )
        val utts = listOf(
            utt("u1", sid, 1, 1_000L, "A", "Kontrakten startede på 85.000 kr og 12.500 EUR i uge toogfyrre.", "合同最初为85,000克朗和12,500欧元，第42周。"),
            utt("u2", sid, 2, 15_000L, "B", "Vi godkender revideret pris på 92.000 kr, beholder 12.500 EUR i uge toogfyrre med 15% rabat og gennemgang kl. halv fire.", "我们批准修订价格为92,000克朗，保留12,500欧元、第42周与15%折扣，并在下午三点半复核。")
        )
        val json = """
            {
              "conclusions": [
                {
                  "id": "c1",
                  "text": "批准修订合同金额为92,000 DKK，保留12,500 EUR、15%折扣，第42周，15:30复核。",
                  "polarity": "AFFIRMATIVE",
                  "certainty": "CONFIRMED",
                  "sourceUtteranceIds": ["u1", "u2"],
                  "supersedesUtteranceIds": ["u1"],
                  "topic": "合同金额"
                }
              ],
              "actionItems": [
                {
                  "id": "a1",
                  "text": "于15:30完成合同复核。",
                  "owner": "未定",
                  "dueText": "15:30",
                  "polarity": "AFFIRMATIVE",
                  "certainty": "CONFIRMED",
                  "sourceUtteranceIds": ["u2"]
                }
              ],
              "withdrawnItems": [],
              "openQuestions": []
            }
        """.trimIndent()

        val doc = SessionSummaryGenerator(fixedBackend(json)).generate(session(sid, "多币种合同修订"), utts, speakers)
        assertTrue("Expected strict gate pass, got rejected=${doc.rejectedItems}", doc.auditReport.passedStrictGate)
        assertEquals(1, doc.conclusions.size)
        assertEquals(1, doc.actionItems.size)
        assertEquals("未定", doc.actionItems[0].owner)
        assertEquals(0, doc.auditReport.hallucinatedNewFactCount)
    }

    // --- Adversarial Rejection Tests ---

    @Test
    fun `adversarial rejects hallucinated amount, cross-currency, percentage, clock, and week`() {
        val sid = "adv_facts"
        val utts = listOf(
            utt("u1", sid, 1, 1_000L, "A", "Budgettet er 120.000 kr med 15% rabat kl. halv fire i uge 42.", "预算为120,000克朗，15%折扣，下午三点半，第42周。")
        )
        val json = """
            {
              "conclusions": [
                {"id":"bad_amt","text":"批准180,000 DKK预算。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"bad_cur","text":"批准120,000 EUR预算。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"bad_pct","text":"给予18%折扣。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"bad_clk","text":"会议时间14:00。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"bad_wk","text":"交付安排在第43周。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
              ],
              "actionItems": [],
              "withdrawnItems": [],
              "openQuestions": []
            }
        """.trimIndent()

        val doc = SessionSummaryGenerator(fixedBackend(json)).generate(session(sid, "幻觉对抗"), utts)
        assertTrue("All hallucinated conclusions must be rejected", doc.conclusions.isEmpty())
        assertEquals(5, doc.auditReport.hallucinatedNewFactCount)
        assertEquals(5, doc.rejectedItems.size)
        assertTrue(doc.rejectedItems.all { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_HALLUCINATED_NEW_FACT })
        assertFalse(doc.auditReport.passedStrictGate)
    }

    @Test
    fun `adversarial rejects fabricated owner and missing ownerGroundedIn`() {
        val sid = "adv_owner"
        val speakers = listOf(SpeakerEntity(sid, "A", "Lars", "#0284C7", true))
        val utts = listOf(
            utt("u1", sid, 1, 1_000L, "A", "Vi skal sende kontrakten.", "我们需要发送合同。")
        )
        val json = """
            {
              "conclusions": [],
              "actionItems": [
                {
                  "id":"bad_owner_1",
                  "text":"发送合同。",
                  "owner":"Peter",
                  "ownerGroundedIn":["u1"],
                  "polarity":"AFFIRMATIVE",
                  "certainty":"CONFIRMED",
                  "sourceUtteranceIds":["u1"]
                },
                {
                  "id":"bad_owner_2",
                  "text":"发送合同。",
                  "owner":"Lars",
                  "ownerGroundedIn":[],
                  "polarity":"AFFIRMATIVE",
                  "certainty":"CONFIRMED",
                  "sourceUtteranceIds":["u1"]
                }
              ],
              "withdrawnItems": [],
              "openQuestions": []
            }
        """.trimIndent()

        val doc = SessionSummaryGenerator(fixedBackend(json)).generate(session(sid, "虚构负责人对抗"), utts, speakers)
        assertTrue(doc.actionItems.isEmpty())
        assertEquals(2, doc.auditReport.ungroundedOwnerCount)
        assertTrue(doc.rejectedItems.all { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_UNGROUNDED_OWNER })
    }

    @Test
    fun `adversarial rejects flipped negation and VAT inversion`() {
        val sid = "adv_neg"
        val utts = listOf(
            utt("u1", sid, 1, 1_000L, "A", "Vi godkender ikke budgettet på 120.000 kr.", "我们不批准120,000克朗预算。"),
            utt("u2", sid, 2, 5_000L, "A", "Tilbuddet er 50.000 kr ex moms.", "报价为50,000克朗不含增值税。")
        )
        val json = """
            {
              "conclusions": [
                {"id":"flip_1","text":"批准120,000克朗预算。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]},
                {"id":"flip_2","text":"不批准50,000克朗报价。","polarity":"NEGATED","certainty":"CONFIRMED","sourceUtteranceIds":["u2"]},
                {"id":"flip_vat","text":"50,000克朗报价含增值税。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u2"]}
              ],
              "actionItems": [],
              "withdrawnItems": [],
              "openQuestions": []
            }
        """.trimIndent()

        val doc = SessionSummaryGenerator(fixedBackend(json)).generate(session(sid, "否定翻转对抗"), utts)
        assertTrue(doc.conclusions.isEmpty())
        assertEquals(3, doc.auditReport.negationScopeMismatchCount)
        assertTrue(doc.rejectedItems.all { it.reasonCode == MeetingSummaryGroundingVerifier.REASON_NEGATION_SCOPE_MISMATCH })
    }

    @Test
    fun `adversarial rejects tentative-to-confirmed upgrade`() {
        val sid = "adv_cert"
        val utts = listOf(
            utt("u1", sid, 1, 1_000L, "A", "Vi overvejer måske at afholde mødet i uge 42.", "我们也许会考虑在第42周开会。")
        )
        val json = """
            {
              "conclusions": [
                {"id":"overclaim","text":"已决定在第42周开会。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}
              ],
              "actionItems": [],
              "withdrawnItems": [],
              "openQuestions": []
            }
        """.trimIndent()

        val doc = SessionSummaryGenerator(fixedBackend(json)).generate(session(sid, "确定性越界对抗"), utts)
        assertTrue(doc.conclusions.isEmpty())
        assertEquals(1, doc.auditReport.certaintyOverclaimCount)
        assertEquals(MeetingSummaryGroundingVerifier.REASON_CERTAINTY_OVERCLAIM, doc.rejectedItems[0].reasonCode)
    }

    @Test
    fun `adversarial rejects withdrawn item leaked into active sections and missing or non-withdrawing withdrawnBy`() {
        val sid = "adv_withdraw"
        val utts = listOf(
            utt("u1", sid, 1, 1_000L, "A", "Vi foreslår 10% rabat.", "我们提议10%折扣。"),
            utt("u2", sid, 2, 5_000L, "A", "Vi trækker forslaget tilbage.", "我们撤回该提议。")
        )
        val json = """
            {
              "conclusions": [
                {"id":"leak_c","text":"10%折扣。","polarity":"NEGATED","certainty":"CONFIRMED","status":"WITHDRAWN","sourceUtteranceIds":["u1"],"withdrawnByUtteranceIds":["u2"]}
              ],
              "actionItems": [
                {"id":"leak_a","text":"处理10%折扣。","owner":"未定","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","status":"ACTIVE","sourceUtteranceIds":["u1"],"withdrawnByUtteranceIds":["u2"]}
              ],
              "withdrawnItems": [
                {"id":"no_ref","text":"10%折扣已撤回。","polarity":"NEGATED","certainty":"CONFIRMED","status":"WITHDRAWN","sourceUtteranceIds":["u1"]},
                {"id":"bad_ref","text":"10%折扣已撤回。","polarity":"NEGATED","certainty":"CONFIRMED","status":"WITHDRAWN","sourceUtteranceIds":["u1"],"withdrawnByUtteranceIds":["u1"]}
              ],
              "openQuestions": []
            }
        """.trimIndent()

        val doc = SessionSummaryGenerator(fixedBackend(json)).generate(session(sid, "撤回泄漏对抗"), utts)
        assertTrue(doc.conclusions.isEmpty())
        assertTrue(doc.actionItems.isEmpty())
        assertTrue(doc.withdrawnItems.isEmpty())
        assertEquals(4, doc.auditReport.withdrawalViolationCount)
        assertEquals(4, doc.rejectedItems.size)
    }

    @Test
    fun `adversarial rejects missing or invalid utterance IDs, bad supersedes, and open question leaked into confirmed`() {
        val sid = "adv_ids"
        val utts = listOf(
            utt("u1", sid, 1, 1_000L, "A", "Budgettet er 50.000 kr.", "预算是50,000克朗。"),
            utt("u2", sid, 2, 5_000L, "B", "Er leveringsdatoen stadig uafklaret?", "交付日期是否仍未决定？")
        )
        val json = """
            {
              "conclusions": [
                {"id":"empty_src","text":"预算50,000 kr。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":[]},
                {"id":"missing_src","text":"预算50,000 kr。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u999"]},
                {"id":"bad_sup","text":"预算50,000 kr。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"],"supersedesUtteranceIds":["u888"]},
                {"id":"q_leak","text":"交付日期是否仍存争议？","polarity":"UNDETERMINED","certainty":"CONFIRMED","sourceUtteranceIds":["u2"]}
              ],
              "actionItems": [],
              "withdrawnItems": [],
              "openQuestions": [
                {"id":"q_confirmed","text":"交付日期仍未决。","polarity":"UNDETERMINED","certainty":"CONFIRMED","sourceUtteranceIds":["u2"]}
              ]
            }
        """.trimIndent()

        val doc = SessionSummaryGenerator(fixedBackend(json)).generate(session(sid, "无效引用对抗"), utts)
        assertTrue(doc.conclusions.isEmpty())
        assertTrue(doc.openQuestions.isEmpty())
        assertEquals(2, doc.auditReport.ungroundedRejectedCount)
        assertEquals(1, doc.auditReport.invalidSupersedesCount)
        assertEquals(2, doc.auditReport.openQuestionLeakCount)
        assertEquals(5, doc.rejectedItems.size)
        assertFalse(doc.auditReport.passedStrictGate)
    }

    private fun fixedBackend(json: String) = object : SummaryTextBackend {
        override val backendId: String = "deterministic-test-backend"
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
        zh: String,
        refined: String = ""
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
        refinedTranslation = refined
    )
}
