package com.dkapp.benchmark

import com.dkapp.data.export.BenchStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 针对 audit.md D01-D04 与 D06 虚假通过的纯 JVM 单元测试。
 * 语料全部复用项目已有基准句、词表与 P12 合成图 5 行真值，无新增依赖。
 */
class BenchmarkFalsePassAuditTest {

    // --- D01: MT 空返回 / 缓存条件 / 7B 第42周统一基准 ---

    @Test
    fun d01_mtRejectsColdCacheHitAndBlankOutputs() {
        val ok = evaluateMtQuantDetail(
            coldUsedPrefixCache = false,
            coldOutput = "我们第42周3点半在厄勒海峡大桥见面，价格是94克朗。",
            warmOutput = "我们第42周3点半在厄勒海峡大桥见面，价格是94克朗。",
            zhToDaOutput = "Hvordan kommer jeg til Københavns Hovedbanegård?"
        )
        assertTrue(ok.passed)
        assertTrue(ok.issues.isEmpty())

        val coldCache = evaluateMtQuantDetail(
            coldUsedPrefixCache = true,
            coldOutput = "非空",
            warmOutput = "非空",
            zhToDaOutput = "非空"
        )
        assertFalse(coldCache.passed)
        assertTrue(coldCache.issues.any { it.contains("冷启动意外命中") })

        val warmBlank = evaluateMtQuantDetail(
            coldUsedPrefixCache = false,
            coldOutput = "第一次有译文",
            warmOutput = "   ",
            zhToDaOutput = "Hvordan kommer jeg til Københavns Hovedbanegård?"
        )
        assertFalse(warmBlank.passed)
        assertTrue(warmBlank.issues.any { it.contains("第二次丹→中返回为空") })

        val zhToDaBlank = evaluateMtQuantDetail(
            coldUsedPrefixCache = false,
            coldOutput = "第一次有译文",
            warmOutput = "第二次有译文",
            zhToDaOutput = ""
        )
        assertFalse(zhToDaBlank.passed)
        assertTrue(zhToDaBlank.issues.any { it.contains("中→丹返回为空") })
    }

    @Test
    fun d01_refine7bBackgroundContextUsesConflictingWeekAgainstCanonicalWeek42() {
        assertTrue(SingleModelBenchmarkSuite.CANONICAL_WEEK42_SAMPLE_DA.contains("uge 42"))
        val ctxFor42 = resolveRefine7bBackgroundContext(SingleModelBenchmarkSuite.CANONICAL_WEEK42_SAMPLE_DA)
        assertTrue(ctxFor42.contains("uge 43"))
        assertFalse(ctxFor42.contains("uge 42"))

        val existingWeek43Sentence = "Vi rykker leveringen til uge 43 ved Øresundsbroen, så budgettet holder."
        val ctxFor43 = resolveRefine7bBackgroundContext(existingWeek43Sentence)
        assertTrue(ctxFor43.contains("uge 42"))

        val noWeekSentence = "Vi mødes klokken halv ti ved Aarhus Universitet."
        val ctxNoWeek = resolveRefine7bBackgroundContext(noWeekSentence)
        assertFalse(ctxNoWeek.contains("uge 42"))
        assertFalse(ctxNoWeek.contains("uge 43"))
    }

    // --- D02: CAM++ 声纹空向量 / 全零 / 非有限 / 短句保护 ---

    @Test
    fun d02_camppDoesNotFallbackToZeroOrPassOnInvalidEmbedding() {
        val valid = floatArrayOf(0.6f, 0.8f)

        val nullB = evaluateCamppCheck(
            embA = valid,
            embB = null,
            abComparable = true,
            shortGuardChecked = true,
            shortGuardEmbedding = null,
            shortGuardSkippedReason = "too short",
            similarityFn = { _, _ -> 1.0f }
        )
        assertEquals(BenchStatus.FAILED, nullB.status)
        assertNull(nullB.similarity)
        assertEquals(2, nullB.vectorDim)

        val zeroA = evaluateCamppCheck(
            embA = floatArrayOf(0f, 0f),
            embB = valid,
            abComparable = true,
            shortGuardChecked = true,
            shortGuardEmbedding = null,
            shortGuardSkippedReason = "too short",
            similarityFn = { _, _ -> 0f }
        )
        assertEquals(BenchStatus.FAILED, zeroA.status)
        assertNull(zeroA.similarity)

        val nanB = evaluateCamppCheck(
            embA = valid,
            embB = floatArrayOf(Float.NaN, 1f),
            abComparable = true,
            shortGuardChecked = true,
            shortGuardEmbedding = null,
            shortGuardSkippedReason = "too short",
            similarityFn = { _, _ -> 0f }
        )
        assertEquals(BenchStatus.FAILED, nanB.status)
        assertNull(nanB.similarity)

        val dimMismatch = evaluateCamppCheck(
            embA = valid,
            embB = floatArrayOf(0.6f, 0.8f, 0.0f),
            abComparable = true,
            shortGuardChecked = true,
            shortGuardEmbedding = null,
            shortGuardSkippedReason = "too short",
            similarityFn = { _, _ -> 0f }
        )
        assertEquals(BenchStatus.FAILED, dimMismatch.status)
        assertNull(dimMismatch.similarity)
    }

    @Test
    fun d02_camppSeparatesShortGuardAndAvoidsSelfComparison() {
        val shortAudioSkipped = evaluateCamppCheck(
            embA = null,
            embB = null,
            abComparable = false,
            shortGuardChecked = true,
            shortGuardEmbedding = null,
            shortGuardSkippedReason = "audio < 0.8s",
            similarityFn = { _, _ -> 1.0f }
        )
        assertEquals(BenchStatus.SKIPPED, shortAudioSkipped.status)
        assertTrue(shortAudioSkipped.shortGuardOk)
        assertNull(shortAudioSkipped.similarity)

        val shortGuardBroken = evaluateCamppCheck(
            embA = floatArrayOf(0.6f, 0.8f),
            embB = floatArrayOf(0.6f, 0.8f),
            abComparable = true,
            shortGuardChecked = true,
            shortGuardEmbedding = floatArrayOf(0.1f, 0.2f),
            shortGuardSkippedReason = null,
            similarityFn = { _, _ -> 1.0f }
        )
        assertEquals(BenchStatus.FAILED, shortGuardBroken.status)
        assertFalse(shortGuardBroken.shortGuardOk)

        val validPair = evaluateCamppCheck(
            embA = floatArrayOf(1f, 0f),
            embB = floatArrayOf(0.8f, 0.6f),
            abComparable = true,
            shortGuardChecked = true,
            shortGuardEmbedding = null,
            shortGuardSkippedReason = "audio < 0.8s",
            similarityFn = { a, b -> a[0] * b[0] + a[1] * b[1] }
        )
        assertEquals(BenchStatus.PASSED, validPair.status)
        assertNotNull(validPair.similarity)
        assertEquals(0.8f, validPair.similarity!!, 1e-4f)
    }

    // --- D03: DKEM 语义检索空映射 / 部分映射 / 预期词留空 ---

    @Test
    fun d03_embeddingRecallTreatsEmptyOrPartialMappingAsInsufficientEvidence() {
        val bottleHits = listOf(101 to 0.62f, 102 to 0.55f)

        val emptyMap = evaluateLexiconRecallQuery(
            query = "退瓶子押金",
            hitIdsAndCosines = bottleHits,
            entryLemmaById = emptyMap(),
            expectedLemmas = SingleModelBenchmarkSuite.DEFAULT_Q1_BOTTLE_LEMMAS
        )
        assertEquals(BenchStatus.SKIPPED, emptyMap.status)
        assertTrue(emptyMap.reason.contains("证据不足"))

        val partialMiss = evaluateLexiconRecallQuery(
            query = "退瓶子押金",
            hitIdsAndCosines = bottleHits,
            entryLemmaById = mapOf(101 to "bord"),
            expectedLemmas = SingleModelBenchmarkSuite.DEFAULT_Q1_BOTTLE_LEMMAS
        )
        assertEquals(BenchStatus.SKIPPED, partialMiss.status)
        assertEquals(1, partialMiss.resolvedCount)

        val fullMiss = evaluateLexiconRecallQuery(
            query = "退瓶子押金",
            hitIdsAndCosines = bottleHits,
            entryLemmaById = mapOf(101 to "bord", 102 to "stol"),
            expectedLemmas = SingleModelBenchmarkSuite.DEFAULT_Q1_BOTTLE_LEMMAS
        )
        assertEquals(BenchStatus.FAILED, fullMiss.status)

        val fullHitWithoutCosineThreshold = evaluateLexiconRecallQuery(
            query = "退瓶子押金",
            hitIdsAndCosines = listOf(101 to 0.30f, 102 to 0.28f),
            entryLemmaById = mapOf(101 to "stol", 102 to "Pant"),
            expectedLemmas = SingleModelBenchmarkSuite.DEFAULT_Q1_BOTTLE_LEMMAS,
            minTop1Cosine = null
        )
        assertEquals(BenchStatus.PASSED, fullHitWithoutCosineThreshold.status)
        assertEquals("Pant", fullHitWithoutCosineThreshold.matchedLemma)

        val emptyHits = evaluateLexiconRecallQuery(
            query = "退瓶子押金",
            hitIdsAndCosines = emptyList(),
            entryLemmaById = mapOf(101 to "pant"),
            expectedLemmas = SingleModelBenchmarkSuite.DEFAULT_Q1_BOTTLE_LEMMAS
        )
        assertEquals(BenchStatus.FAILED, emptyHits.status)
    }

    @Test
    fun d03_q2UnconfiguredExpectedLemmasPreventsFalsePass() {
        val q1Pass = evaluateLexiconRecallQuery(
            query = "退瓶子押金",
            hitIdsAndCosines = listOf(1 to 0.58f),
            entryLemmaById = mapOf(1 to "pant"),
            expectedLemmas = SingleModelBenchmarkSuite.DEFAULT_Q1_BOTTLE_LEMMAS
        )
        val q2 = evaluateLexiconRecallQuery(
            query = "看病黄卡", hitIdsAndCosines = listOf(1 to 0.58f, 2 to 0.45f),
            entryLemmaById = mapOf(1 to "pant", 2 to "sundhedskort"),
            expectedLemmas = SingleModelBenchmarkSuite.DEFAULT_Q2_CARD_LEMMAS,
            topN = 3, minTop1Cosine = 0.45f
        )
        assertEquals(BenchStatus.PASSED, q2.status)
        val lowScore = evaluateLexiconRecallQuery(
            query = "退瓶子押金", hitIdsAndCosines = listOf(1 to 0.45f),
            entryLemmaById = emptyMap(),
            expectedLemmas = SingleModelBenchmarkSuite.DEFAULT_Q1_BOTTLE_LEMMAS,
            topN = 3, minTop1Cosine = 0.50f
        )
        assertEquals(BenchStatus.FAILED, lowScore.status)
        val q2Unverified = evaluateLexiconRecallQuery(
            query = "看病黄卡",
            hitIdsAndCosines = listOf(2 to 0.72f),
            entryLemmaById = mapOf(2 to "sundhedskort"),
            expectedLemmas = null
        )
        assertEquals(BenchStatus.PASSED, q1Pass.status)
        assertEquals(BenchStatus.SKIPPED, q2Unverified.status)
        assertEquals(BenchStatus.SKIPPED, combineRecallStatuses(q1Pass, q2Unverified))

        val q1Fail = evaluateLexiconRecallQuery(
            query = "退瓶子押金",
            hitIdsAndCosines = listOf(1 to 0.58f),
            entryLemmaById = mapOf(1 to "stol"),
            expectedLemmas = SingleModelBenchmarkSuite.DEFAULT_Q1_BOTTLE_LEMMAS
        )
        assertEquals(BenchStatus.FAILED, combineRecallStatuses(q1Fail, q2Unverified))
    }

    // --- D04: P12 OCR 分字段核对（行、金额、小数、方向未覆盖、尾行） ---

    @Test
    fun d04_p12SyntheticOcrPassesOnlyWhenAllCoveredFieldsMatch() {
        val exactText = OcrBenchmarkRunner.SYNTHETIC_P12_LINES.joinToString("\n")
        val repeated = OcrBenchmarkRunner.SYNTHETIC_P12_LINES.first() + "\n" + exactText
        assertFalse(OcrBenchmarkRunner.evaluateP12SyntheticOcr(repeated).passed)
        assertFalse(OcrBenchmarkRunner.evaluateP12SyntheticOcr(exactText + "\n" + exactText).passed)
        val audit = OcrBenchmarkRunner.evaluateP12SyntheticOcr(exactText)
        assertTrue(audit.passed)
        assertTrue(audit.amountCheck.matched)
        assertTrue(audit.decimalCheck.matched)
        assertTrue(audit.tailLineCheck.matched)
        assertTrue(audit.emailCheck.matched)
        assertTrue(audit.phoneCheck.matched)
        assertFalse(audit.directionCheck.covered)
    }

    @Test
    fun d04_p12RejectsDanishSpecialCharOnlyAndCorruptedPriceOrTail() {
        val onlyDanishChars = "æøå"
        assertFalse(OcrBenchmarkRunner.evaluateP12SyntheticOcr(onlyDanishChars).passed)

        val dotDecimal = OcrBenchmarkRunner.SYNTHETIC_P12_LINES.joinToString("\n")
            .replace("85,00 kr.", "85.00 kr.")
        val dotAudit = OcrBenchmarkRunner.evaluateP12SyntheticOcr(dotDecimal)
        assertFalse(dotAudit.passed)
        assertFalse(dotAudit.amountCheck.matched)
        assertFalse(dotAudit.decimalCheck.matched)

        val leadingDigit = OcrBenchmarkRunner.SYNTHETIC_P12_LINES.joinToString("\n")
            .replace("85,00 kr.", "185,00 kr.")
        val leadingAudit = OcrBenchmarkRunner.evaluateP12SyntheticOcr(leadingDigit)
        assertFalse(leadingAudit.passed)
        assertFalse(leadingAudit.amountCheck.matched)
        assertFalse(leadingAudit.decimalCheck.matched)

        val extraPhoneDigit = OcrBenchmarkRunner.SYNTHETIC_P12_LINES.joinToString("\n")
            .replace("8940 2000", "8940 20001")
        val phoneAudit = OcrBenchmarkRunner.evaluateP12SyntheticOcr(extraPhoneDigit)
        assertFalse(phoneAudit.passed)
        assertFalse(phoneAudit.phoneCheck.matched)
        assertFalse(phoneAudit.tailLineCheck.matched)

        val reordered = listOf(
            OcrBenchmarkRunner.SYNTHETIC_P12_LINES[1],
            OcrBenchmarkRunner.SYNTHETIC_P12_LINES[0],
            OcrBenchmarkRunner.SYNTHETIC_P12_LINES[2],
            OcrBenchmarkRunner.SYNTHETIC_P12_LINES[3],
            OcrBenchmarkRunner.SYNTHETIC_P12_LINES[4]
        ).joinToString("\n")
        assertFalse(OcrBenchmarkRunner.evaluateP12SyntheticOcr(reordered).passed)

        val trailingJunk = OcrBenchmarkRunner.SYNTHETIC_P12_LINES.joinToString("\n") + "\nextra line"
        val junkAudit = OcrBenchmarkRunner.evaluateP12SyntheticOcr(trailingJunk)
        assertFalse(junkAudit.passed)
        assertFalse(junkAudit.tailLineCheck.matched)

        assertFalse(OcrBenchmarkRunner.evaluateP12SyntheticOcr("   ").passed)
    }

    // --- D06: 并发压测禁止备用句并保留全部 VAD 分段 ---

    @Test
    fun d06_stressTestSkipsEmptyAsrAndSevereThermalWithoutFallback() {
        assertEquals(StressMtAction.SKIP_EMPTY_ASR, decideStressMtAction("", isSevereThermal = false))
        assertEquals(StressMtAction.SKIP_EMPTY_ASR, decideStressMtAction("   \n ", isSevereThermal = false))
        assertEquals(
            StressMtAction.SKIP_THERMAL_SEVERE,
            decideStressMtAction(SingleModelBenchmarkSuite.CANONICAL_WEEK42_SAMPLE_DA, isSevereThermal = true)
        )
        assertEquals(
            StressMtAction.RUN,
            decideStressMtAction(SingleModelBenchmarkSuite.CANONICAL_WEEK42_SAMPLE_DA, isSevereThermal = false)
        )
    }

    @Test
    fun d06_stressTestKeepsAllNonEmptyVadSegmentsIncludingTailAndRejectsEmpty() {
        assertTrue(selectStressSpeechSegments(emptyList()).isEmpty())
        assertTrue(selectStressSpeechSegments(listOf(FloatArray(0))).isEmpty())

        val firstSeg = FloatArray(1600) { 0.1f }
        val tailSeg = FloatArray(800) { 0.2f }
        val kept = selectStressSpeechSegments(listOf(firstSeg, FloatArray(0), tailSeg))
        assertEquals(2, kept.size)
        assertEquals(1600, kept[0].size)
        assertEquals(800, kept[1].size)
    }

    @Test
    fun b2_stressServiceRefusesStartWhenMicCaptureDisabled() {
        assertFalse(
            shouldAllowStressServiceStart(
                action = MeetingStressTestService.ACTION_START,
                micCaptureDisabled = true
            )
        )
        assertTrue(
            shouldAllowStressServiceStart(
                action = MeetingStressTestService.ACTION_START,
                micCaptureDisabled = false
            )
        )
        assertFalse(
            shouldAllowStressServiceStart(
                action = MeetingStressTestService.ACTION_STOP,
                micCaptureDisabled = false
            )
        )
    }
}
