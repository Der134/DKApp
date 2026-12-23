package com.dkapp.session

import com.dkapp.audio.PcmRingBuffer
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.repo.PendingRangePersistResult
import com.dkapp.data.repo.SampleSpan
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.SpokenLanguage
import com.dkapp.nlp.DanishEntityEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstBatchFixesTest {

    private fun makeUtterance(
        id: String = "u1",
        sessionId: String = "s1",
        seqIndex: Int = 1,
        startMs: Long = 1_000L,
        endMs: Long = 2_000L,
        sourceLang: String? = "da",
        text: String = "hej"
    ) = UtteranceEntity(
        id = id,
        sessionId = sessionId,
        seqIndex = seqIndex,
        startMs = startMs,
        endMs = endMs,
        danishRaw = text,
        danishCorrected = text,
        translationState = TranslationStates.PENDING,
        sourceLang = sourceLang,
        targetLang = "zh",
        asrEngine = ActiveAsrKind.PIANISSIMO_DA.name,
        processingState = ProcessingStates.COMMITTED
    )

    @Test
    fun `C04 pin failure after upsert stays COMMITTED without re-enqueueing`() = runBlocking {
        val reconciler = SegmentReconciler()
        reconciler.recordReceived("s1", 3)
        val utt = makeUtterance(id = "u3", seqIndex = 3)
        var committedCallbackCount = 0

        val res = saveUtteranceThenPinEntities(
            utterance = utt,
            reconciler = reconciler,
            upsertUtterance = {},
            replacePinnedEntities = { throw IllegalStateException("pin_write_failed") },
            onCommitted = { committedCallbackCount++ }
        )

        assertEquals(1, committedCallbackCount)
        assertEquals(utt, res.savedUtterance)
        assertEquals("pin_write_failed", res.pinnedError)
        assertEquals(ProcessingStates.COMMITTED, reconciler.snapshot("s1").single().state)

        // 若钉选阶段抛 CancellationException，同样已 COMMITTED 且必须上抛
        var ceThrown = false
        try {
            saveUtteranceThenPinEntities(
                utterance = utt.copy(seqIndex = 4),
                reconciler = reconciler,
                upsertUtterance = {},
                replacePinnedEntities = { throw CancellationException("stop") },
                onCommitted = {}
            )
        } catch (_: CancellationException) {
            ceThrown = true
        }
        assertTrue(ceThrown)
        assertEquals(ProcessingStates.COMMITTED, reconciler.snapshot("s1").first { it.seqIndex == 4 }.state)
    }

    @Test
    fun `C04 pre-upsert normal failure persists range or marks recoverable failure without faking success`() = runBlocking {
        val reconciler = SegmentReconciler()
        reconciler.recordReceived("s1", 1)
        val seenReasons = mutableListOf<String>()
        var failHookCalls = 0

        val okRes = persistUncommittedSegmentFailure(
            sessionId = "s1",
            seqIndex = 1,
            reasonTag = "COMMIT_ERROR",
            reconciler = reconciler,
            persistRange = { r ->
                seenReasons += r
                PendingRangePersistResult.Inserted("rng_s1_1_0_16000", countSynced = true)
            },
            onPersistFailure = { failHookCalls++ }
        )
        assertTrue(okRes.persisted)
        assertEquals(0, failHookCalls)
        assertEquals(listOf("COMMIT_ERROR"), seenReasons)
        assertEquals(ProcessingStates.PENDING_AUDIO, reconciler.snapshot("s1").first { it.seqIndex == 1 }.state)

        reconciler.recordReceived("s1", 2)
        val failRes = persistUncommittedSegmentFailure(
            sessionId = "s1",
            seqIndex = 2,
            reasonTag = "COMMIT_ERROR",
            reconciler = reconciler,
            persistRange = {
                PendingRangePersistResult.RetryableFailure("rng_s1_2_16000_32000", "sqlite_busy")
            },
            onPersistFailure = { failHookCalls++ }
        )
        assertFalse(failRes.persisted)
        assertEquals(1, failHookCalls)
        assertEquals(ProcessingStates.BLANK_OR_FAILED, reconciler.snapshot("s1").first { it.seqIndex == 2 }.state)
        assertEquals("PERSIST_FAILED:rng_s1_2_16000_32000", reconciler.snapshot("s1").first { it.seqIndex == 2 }.reason)

        reconciler.recordReceived("s1", 3)
        val throwRes = persistUncommittedSegmentFailure(
            sessionId = "s1",
            seqIndex = 3,
            reasonTag = "COMMIT_ERROR",
            reconciler = reconciler,
            persistRange = { throw RuntimeException("disk_ro") },
            onPersistFailure = { failHookCalls++ }
        )
        assertFalse(throwRes.persisted)
        assertEquals(2, failHookCalls)
        assertEquals(ProcessingStates.BLANK_OR_FAILED, reconciler.snapshot("s1").first { it.seqIndex == 3 }.state)
        assertEquals("PERSIST_THREW:disk_ro", reconciler.snapshot("s1").first { it.seqIndex == 3 }.reason)

        reconciler.recordReceived("s1", 4)
        var ceThrown = false
        try {
            persistUncommittedSegmentFailure(
                sessionId = "s1",
                seqIndex = 4,
                reasonTag = PendingAudioReasons.STOP_BACKLOG,
                reconciler = reconciler,
                persistRange = { throw CancellationException("cancelled") },
                onPersistFailure = { failHookCalls++ }
            )
        } catch (_: CancellationException) {
            ceThrown = true
        }
        assertTrue(ceThrown)
        assertEquals(3, failHookCalls)
        assertEquals(ProcessingStates.BLANK_OR_FAILED, reconciler.snapshot("s1").first { it.seqIndex == 4 }.state)
        assertEquals("PERSIST_THREW:cancelled", reconciler.snapshot("s1").first { it.seqIndex == 4 }.reason)
    }

    @Test
    fun `C02 LanguageTimelineRegistry sliceByBoundaries uses exact sample indices without float drift`() {
        val timeline = LanguageTimelineRegistry().apply {
            reset(SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PIANISSIMO_DA)
            recordSwitch(7_680L, SpokenLanguage.EN, SpokenLanguage.ZH, ActiveAsrKind.SENSEVOICE_ZH_EN)
        }
        val samples = FloatArray(23_424) { it.toFloat() }
        val slices = timeline.sliceByBoundaries(
            startSample = 0L,
            endSample = 23_424L,
            samples = samples,
            fallbackSource = SpokenLanguage.DA,
            fallbackTarget = SpokenLanguage.ZH,
            fallbackAsr = ActiveAsrKind.PIANISSIMO_DA
        )
        assertEquals(2, slices.size)
        assertEquals(0L, slices[0].startSample)
        assertEquals(7_680L, slices[0].endSample)
        assertEquals(7_680, slices[0].samples.size)
        assertEquals(0f, slices[0].samples[0], 0f)
        assertEquals(7_679f, slices[0].samples[7_679], 0f)
        assertEquals(7_680L, slices[1].startSample)
        assertEquals(23_424L, slices[1].endSample)
        assertEquals(15_744, slices[1].samples.size)
        assertEquals(7_680f, slices[1].samples[0], 0f)
        assertEquals(23_423f, slices[1].samples[15_743], 0f)

        val offsetTimeline = LanguageTimelineRegistry().apply {
            reset(SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PIANISSIMO_DA)
            recordSwitch(17_680L, SpokenLanguage.EN, SpokenLanguage.ZH, ActiveAsrKind.SENSEVOICE_ZH_EN)
        }
        val offsetSlices = offsetTimeline.sliceByBoundaries(
            startSample = 10_000L,
            endSample = 33_424L,
            samples = samples,
            fallbackSource = SpokenLanguage.DA,
            fallbackTarget = SpokenLanguage.ZH,
            fallbackAsr = ActiveAsrKind.PIANISSIMO_DA
        )
        assertEquals(2, offsetSlices.size)
        assertEquals(7_680, offsetSlices[0].samples.size)
        assertEquals(15_744, offsetSlices[1].samples.size)
        assertEquals(7_680f, offsetSlices[1].samples[0], 0f)

        var mismatched = false
        try {
            timeline.sliceByBoundaries(
                startSample = 0L,
                endSample = 23_425L,
                samples = samples,
                fallbackSource = SpokenLanguage.DA,
                fallbackTarget = SpokenLanguage.ZH,
                fallbackAsr = ActiveAsrKind.PIANISSIMO_DA
            )
        } catch (_: IllegalArgumentException) {
            mismatched = true
        }
        assertTrue(mismatched)
    }

    @Test
    fun `Danish first pass never borrows audio before reset or outside language boundaries`() {
        val path = "feature-benchmark/src/main/assets/benchmark/sample_da_speech.wav"
        val wav = generateSequence(java.io.File(".").canonicalFile) { it.parentFile }
            .map { it.resolve(path) }.first { it.isFile }.readBytes()
        val pcm = java.nio.ByteBuffer.wrap(wav, 44, wav.size - 44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val audio = FloatArray(pcm.remaining() / 2) { pcm.short / 32768f }
        val ring = PcmRingBuffer(sampleRate = 16_000, capacitySeconds = 12)
        ring.write(audio)
        val epoch = ring.totalSamplesWritten()
        ring.write(audio)
        // 实际流式 VAD 的第一段，前后都有可扩展的上下文。
        val segment = audio.copyOfRange(672, 84_032)
        fun resolve(boundaries: List<LanguageBoundary>) = resolveCommitAudioRange(
            epochSample = epoch, segStartSample = 672, segSamples = segment,
            endArchSample = ring.totalSamplesWritten(), lastCommittedEndSample = 0,
            languageBoundaries = boundaries,
            readExact = ring::readExactRangeByAbsoluteSamples
        )!!

        val resumed = resolve(emptyList())
        assertEquals(epoch, resumed.startSample)
        assertTrue(resumed.samples.contentEquals(audio))

        val timeline = LanguageTimelineRegistry().apply {
            reset(SpokenLanguage.EN, SpokenLanguage.ZH, ActiveAsrKind.SENSEVOICE_ZH_EN)
            recordSwitch(epoch + 512, SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PIANISSIMO_DA)
            recordSwitch(epoch + 84_480, SpokenLanguage.EN, SpokenLanguage.ZH, ActiveAsrKind.SENSEVOICE_ZH_EN)
        }
        fun split(window: ResolvedCommitAudioRange, snapshot: List<LanguageBoundary>) = timeline.sliceByBoundaries(
            window.startSample, window.endSample, window.samples,
            SpokenLanguage.EN, SpokenLanguage.ZH, ActiveAsrKind.SENSEVOICE_ZH_EN, snapshot
        )
        val before = timeline.snapshotBoundaries()
        val switched = resolve(before)
        assertEquals(epoch + 512, switched.startSample)
        assertEquals(epoch + 84_480, switched.endSample)
        assertTrue(switched.samples.contentEquals(audio.copyOfRange(512, 84_480)))
        timeline.recordSwitch(epoch + 40_000, SpokenLanguage.ZH, SpokenLanguage.DA, ActiveAsrKind.SENSEVOICE_ZH_EN)
        assertEquals(SpokenLanguage.DA, split(switched, before).single().sourceLang)
        val after = timeline.snapshotBoundaries()
        val slices = split(resolve(after), after)
        assertEquals(listOf(SpokenLanguage.DA, SpokenLanguage.ZH), slices.map { it.sourceLang })
        assertEquals(epoch + 40_000, slices.first().endSample)
        assertTrue((slices.first().samples + slices.last().samples).contentEquals(switched.samples))
    }

    @Test
    fun `C02 resolveCommitAudioRange trims overrun and committed overlap and returns null when disjoint`() {
        val ring = PcmRingBuffer(sampleRate = 16_000, capacitySeconds = 2)
        // 写入 4 秒样本，模拟前 2 秒 [0, 32000) 已滑出环形缓冲
        ring.write(FloatArray(64_000) { it.toFloat() })

        // 1. 左侧 pre-roll 滑出缓冲（严格读返回 null）-> 必须回退到精确原始目标与真实起止
        val rawSeg = FloatArray(1_600) { (32_500 + it).toFloat() }
        val evictedRes = resolveCommitAudioRange(
            epochSample = 0L,
            segStartSample = 32_500L,
            segSamples = rawSeg,
            endArchSample = 64_000L,
            lastCommittedEndSample = 0L,
            preRollSamples = 5_120L,
            tailPadSamples = 1_920L,
            readExact = { s, e -> ring.readExactRangeByAbsoluteSamples(s, e) }
        )!!
        assertTrue(evictedRes.usedFallback)
        assertEquals(32_500L, evictedRes.startSample)
        assertEquals(34_100L, evictedRes.endSample)
        assertEquals(rawSeg.size.toLong(), evictedRes.endSample - evictedRes.startSample)

        // 2. 完整落在缓冲内且无缺口 -> 返回扩窗完整样本且长度严格等于 end - start
        val okRes = resolveCommitAudioRange(
            epochSample = 0L,
            segStartSample = 40_000L,
            segSamples = FloatArray(1_600),
            endArchSample = 64_000L,
            lastCommittedEndSample = 34_100L,
            preRollSamples = 5_120L,
            tailPadSamples = 1_920L,
            readExact = { s, e -> ring.readExactRangeByAbsoluteSamples(s, e) }
        )!!
        assertFalse(okRes.usedFallback)
        assertEquals(34_880L, okRes.startSample)
        assertEquals(43_520L, okRes.endSample)
        assertEquals(okRes.samples.size.toLong(), okRes.endSample - okRes.startSample)

        // 3. VAD 返回结尾超过 endArchSample -> 裁切尾部不得越过 endArchSample，且样本与区间严格对应
        val overrunSeg = FloatArray(6_000) { it.toFloat() }
        val overrunPaddedRes = resolveCommitAudioRange(
            epochSample = 40_000L,
            segStartSample = 20_000L,
            segSamples = overrunSeg,
            endArchSample = 64_000L,
            lastCommittedEndSample = 0L,
            readExact = { s, e -> ring.readExactRangeByAbsoluteSamples(s, e) }
        )!!
        assertFalse(overrunPaddedRes.usedFallback)
        assertEquals(54_880L, overrunPaddedRes.startSample)
        assertEquals(64_000L, overrunPaddedRes.endSample)
        assertEquals(64_000L, overrunPaddedRes.exactEndClamped)
        assertEquals(9_120, overrunPaddedRes.samples.size)
        assertEquals(54_880f, overrunPaddedRes.samples[0], 0f)
        assertEquals(63_999f, overrunPaddedRes.samples[9_119], 0f)

        val overrunFallbackRes = resolveCommitAudioRange(
            epochSample = 40_000L,
            segStartSample = 20_000L,
            segSamples = overrunSeg,
            endArchSample = 64_000L,
            lastCommittedEndSample = 0L,
            readExact = { _, _ -> null }
        )!!
        assertTrue(overrunFallbackRes.usedFallback)
        assertEquals(60_000L, overrunFallbackRes.startSample)
        assertEquals(64_000L, overrunFallbackRes.endSample)
        assertEquals(64_000L, overrunFallbackRes.exactEndClamped)
        assertEquals(4_000, overrunFallbackRes.samples.size)
        assertEquals(0f, overrunFallbackRes.samples[0], 0f)
        assertEquals(3_999f, overrunFallbackRes.samples[3_999], 0f)

        // 4. 与已提交前半段重叠 -> 裁切已提交部分，样本与时戳一一对应
        val overlapSeg = FloatArray(6_000) { it.toFloat() }
        val overlapFallbackRes = resolveCommitAudioRange(
            epochSample = 0L,
            segStartSample = 30_000L,
            segSamples = overlapSeg,
            endArchSample = 64_000L,
            lastCommittedEndSample = 32_000L,
            readExact = { _, _ -> null }
        )!!
        assertTrue(overlapFallbackRes.usedFallback)
        assertEquals(32_000L, overlapFallbackRes.startSample)
        assertEquals(36_000L, overlapFallbackRes.endSample)
        assertEquals(36_000L, overlapFallbackRes.exactEndClamped)
        assertEquals(4_000, overlapFallbackRes.samples.size)
        assertEquals(2_000f, overlapFallbackRes.samples[0], 0f)
        assertEquals(5_999f, overlapFallbackRes.samples[3_999], 0f)

        val overlapPaddedRes = resolveCommitAudioRange(
            epochSample = 0L,
            segStartSample = 30_000L,
            segSamples = overlapSeg,
            endArchSample = 64_000L,
            lastCommittedEndSample = 32_000L,
            readExact = { s, e -> ring.readExactRangeByAbsoluteSamples(s, e) }
        )!!
        assertFalse(overlapPaddedRes.usedFallback)
        assertEquals(32_000L, overlapPaddedRes.startSample)
        assertEquals(37_920L, overlapPaddedRes.endSample)
        assertEquals(36_000L, overlapPaddedRes.exactEndClamped)
        assertEquals(5_920, overlapPaddedRes.samples.size)
        assertEquals(32_000f, overlapPaddedRes.samples[0], 0f)
        assertEquals(37_919f, overlapPaddedRes.samples[5_919], 0f)

        // 5. 无真实重叠（完全已提交或完全越过 endArchSample）-> 返回 null
        assertNull(
            resolveCommitAudioRange(
                epochSample = 0L,
                segStartSample = 28_000L,
                segSamples = FloatArray(4_000),
                endArchSample = 64_000L,
                lastCommittedEndSample = 32_000L,
                readExact = { s, e -> ring.readExactRangeByAbsoluteSamples(s, e) }
            )
        )
        assertNull(
            resolveCommitAudioRange(
                epochSample = 64_000L,
                segStartSample = 0L,
                segSamples = FloatArray(2_000),
                endArchSample = 64_000L,
                lastCommittedEndSample = 0L,
                readExact = { s, e -> ring.readExactRangeByAbsoluteSamples(s, e) }
            )
        )
        assertNull(
            resolveCommitAudioRange(
                epochSample = 0L,
                segStartSample = 30_000L,
                segSamples = FloatArray(5_000),
                endArchSample = 32_000L,
                lastCommittedEndSample = 32_000L,
                readExact = { _, _ -> null }
            )
        )

        // 6. 负起点裁切头部后保持 end - start == samples.size
        val negRes = resolveCommitAudioRange(
            epochSample = 0L,
            segStartSample = -100L,
            segSamples = FloatArray(500) { it.toFloat() },
            endArchSample = 64_000L,
            lastCommittedEndSample = 0L,
            readExact = { _, _ -> null }
        )!!
        assertTrue(negRes.usedFallback)
        assertEquals(0L, negRes.startSample)
        assertEquals(400L, negRes.endSample)
        assertEquals(400, negRes.samples.size)
        assertEquals(100f, negRes.samples[0], 0f)
    }

    @Test
    fun `C03 resolveVadErrorSlices uses exact frame range and splits across language switch`() {
        val timeline = LanguageTimelineRegistry()
        timeline.reset(SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PIANISSIMO_DA)
        timeline.recordSwitch(10_240L, SpokenLanguage.EN, SpokenLanguage.ZH, ActiveAsrKind.SENSEVOICE_ZH_EN)

        val slices = resolveVadErrorSlices(
            frameStartSample = 10_000L,
            frameEndSample = 10_512L,
            languageTimeline = timeline,
            fallbackSource = SpokenLanguage.EN,
            fallbackTarget = SpokenLanguage.ZH,
            fallbackAsr = ActiveAsrKind.SENSEVOICE_ZH_EN
        )

        assertEquals(2, slices.size)
        assertEquals(SampleLanguageRange(10_000L, 10_240L, SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PIANISSIMO_DA), slices[0])
        assertEquals(SampleLanguageRange(10_240L, 10_512L, SpokenLanguage.EN, SpokenLanguage.ZH, ActiveAsrKind.SENSEVOICE_ZH_EN), slices[1])
    }

    @Test
    fun `C06 RedecodeWindowPlanner rejects missing dropped or adjacent-only audio and blocks cross-language expansion`() {
        val ring = PcmRingBuffer(sampleRate = 16_000, capacitySeconds = 4)
        // 写入 6 秒（96,000），缓冲仅保留 [32_000, 96_000)
        ring.write(FloatArray(96_000) { it.toFloat() })

        // 1. 目标完全滑出缓冲但右侧相邻句仍在缓冲内 -> 必须拒绝，严禁仅剩相邻句
        val evictedTarget = RedecodeWindowPlanner.resolve(
            targetStartSample = 10_000L,
            targetEndSample = 20_000L,
            targetSourceLang = SpokenLanguage.DA,
            targetUtteranceId = "u_old",
            paddingSamples = 32_000L,
            readExact = { s, e -> ring.readExactRangeByAbsoluteSamples(s, e) }
        )
        assertTrue(evictedTarget is RedecodeWindowResult.Unavailable)

        // 2. 目标与真实丢帧重叠 -> 必须拒绝
        val droppedTarget = RedecodeWindowPlanner.resolve(
            targetStartSample = 48_000L,
            targetEndSample = 64_000L,
            targetSourceLang = SpokenLanguage.DA,
            targetUtteranceId = "u_gap",
            lossGaps = listOf(SampleSpan(50_000L, 51_000L, PendingAudioReasons.FRAME_QUEUE_DROP)),
            readExact = { s, e -> ring.readExactRangeByAbsoluteSamples(s, e) }
        )
        assertTrue(droppedTarget is RedecodeWindowResult.Unavailable)

        // 3. 语言切换边界限制 ±2s 扩窗，严禁跨语言
        val timeline = LanguageTimelineRegistry().apply {
            reset(SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PIANISSIMO_DA)
            recordSwitch(40_000L, SpokenLanguage.EN, SpokenLanguage.ZH, ActiveAsrKind.SENSEVOICE_ZH_EN)
            recordSwitch(70_000L, SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PIANISSIMO_DA)
        }
        val bounded = RedecodeWindowPlanner.resolve(
            targetStartSample = 48_000L,
            targetEndSample = 64_000L,
            targetSourceLang = SpokenLanguage.EN,
            targetUtteranceId = "u_en",
            paddingSamples = 32_000L,
            boundaries = timeline.snapshotBoundaries(),
            readExact = { s, e -> ring.readExactRangeByAbsoluteSamples(s, e) }
        )
        assertTrue(bounded is RedecodeWindowResult.Ready)
        bounded as RedecodeWindowResult.Ready
        assertEquals(40_000L, bounded.startSample)
        assertEquals(70_000L, bounded.endSample)
        assertEquals(30_000, bounded.samples.size)

        // 4. 未知语向不扩窗，仅返回目标精确样本
        val unk = RedecodeWindowPlanner.resolve(
            targetStartSample = 48_000L,
            targetEndSample = 64_000L,
            targetSourceLang = null,
            targetUtteranceId = "u_unk",
            paddingSamples = 32_000L,
            readExact = { s, e -> ring.readExactRangeByAbsoluteSamples(s, e) }
        )
        assertTrue(unk is RedecodeWindowResult.Ready)
        unk as RedecodeWindowResult.Ready
        assertEquals(48_000L, unk.startSample)
        assertEquals(64_000L, unk.endSample)
        assertFalse(unk.expanded)
        assertEquals(16_000, unk.samples.size)
        assertEquals(48_000f, unk.samples[0], 0f)
        assertEquals(63_999f, unk.samples[15_999], 0f)

        // 5. 半滑出目标 -> 必须拒绝
        val partial = RedecodeWindowPlanner.resolve(
            targetStartSample = 30_000L,
            targetEndSample = 40_000L,
            targetSourceLang = SpokenLanguage.DA,
            targetUtteranceId = "u_partial",
            paddingSamples = 16_000L,
            readExact = { s, e -> ring.readExactRangeByAbsoluteSamples(s, e) }
        )
        assertTrue(partial is RedecodeWindowResult.Unavailable)

        // 6. 异语种与未知语向邻句限制扩窗
        val neighborBounded = RedecodeWindowPlanner.resolve(
            targetStartSample = 48_000L,
            targetEndSample = 64_000L,
            targetSourceLang = SpokenLanguage.DA,
            targetUtteranceId = "u_da",
            paddingSamples = 32_000L,
            utterances = listOf(
                makeUtterance(id = "u_left_en", startMs = 2_000L, endMs = 2_750L, sourceLang = "en"),
                makeUtterance(id = "u_right_unk", startMs = 4_250L, endMs = 5_000L, sourceLang = null)
            ),
            readExact = { s, e -> ring.readExactRangeByAbsoluteSamples(s, e) }
        )
        assertTrue(neighborBounded is RedecodeWindowResult.Ready)
        neighborBounded as RedecodeWindowResult.Ready
        assertEquals(44_000L, neighborBounded.startSample)
        assertEquals(68_000L, neighborBounded.endSample)

        // 7. 目标区间内部存在跨语种边界 -> 拒绝重解且不读取音频
        val internalConflictTimeline = LanguageTimelineRegistry().apply {
            reset(SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PIANISSIMO_DA)
            recordSwitch(56_000L, SpokenLanguage.EN, SpokenLanguage.ZH, ActiveAsrKind.SENSEVOICE_ZH_EN)
        }
        var conflictReadCalls = 0
        val conflictRes = RedecodeWindowPlanner.resolve(
            targetStartSample = 48_000L,
            targetEndSample = 64_000L,
            targetSourceLang = SpokenLanguage.DA,
            targetUtteranceId = "u_conflict",
            paddingSamples = 32_000L,
            boundaries = internalConflictTimeline.snapshotBoundaries(),
            readExact = { s, e ->
                conflictReadCalls++
                ring.readExactRangeByAbsoluteSamples(s, e)
            }
        )
        assertTrue(conflictRes is RedecodeWindowResult.Unavailable)
        assertEquals("TARGET_LANGUAGE_CONFLICT", (conflictRes as RedecodeWindowResult.Unavailable).reason)
        assertEquals(0, conflictReadCalls)

        // 8. 邻近但不重叠的真实缺口截断扩窗而不拒绝目标
        val gapBounded = RedecodeWindowPlanner.resolve(
            targetStartSample = 48_000L,
            targetEndSample = 64_000L,
            targetSourceLang = SpokenLanguage.DA,
            targetUtteranceId = "u_adj_gap",
            paddingSamples = 32_000L,
            lossGaps = listOf(
                SampleSpan(40_000L, 42_000L, PendingAudioReasons.FRAME_QUEUE_DROP),
                SampleSpan(70_000L, 72_000L, PendingAudioReasons.FRAME_QUEUE_DROP)
            ),
            readExact = { s, e -> ring.readExactRangeByAbsoluteSamples(s, e) }
        )
        assertTrue(gapBounded is RedecodeWindowResult.Ready)
        gapBounded as RedecodeWindowResult.Ready
        assertEquals(42_000L, gapBounded.startSample)
        assertEquals(70_000L, gapBounded.endSample)
    }

    @Test
    fun `C06 RedecodeWindowPlanner enforces five language switch boundaries without reading conflicting audio`() {
        val ring = PcmRingBuffer(sampleRate = 16_000, capacitySeconds = 4)
        ring.write(FloatArray(64_000) { it.toFloat() })

        val cases = listOf(
            0L to false,
            16_000L to false,
            24_000L to false,
            32_000L to true,
            40_000L to true
        )
        for ((switchAt, shouldAllow) in cases) {
            val timeline = LanguageTimelineRegistry().apply {
                reset(SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PIANISSIMO_DA)
                recordSwitch(switchAt, SpokenLanguage.EN, SpokenLanguage.ZH, ActiveAsrKind.SENSEVOICE_ZH_EN)
            }
            var readCalls = 0
            val res = RedecodeWindowPlanner.resolve(
                targetStartSample = 16_000L,
                targetEndSample = 32_000L,
                targetSourceLang = SpokenLanguage.DA,
                targetUtteranceId = "u_da_$switchAt",
                paddingSamples = 32_000L,
                boundaries = timeline.snapshotBoundaries(),
                readExact = { s, e ->
                    readCalls++
                    ring.readExactRangeByAbsoluteSamples(s, e)
                }
            )
            if (shouldAllow) {
                assertTrue("switchAt=$switchAt should be Ready", res is RedecodeWindowResult.Ready)
                res as RedecodeWindowResult.Ready
                assertTrue("switchAt=$switchAt should read audio", readCalls > 0)
                assertEquals(0L, res.startSample)
                assertEquals(switchAt, res.endSample)
            } else {
                assertTrue("switchAt=$switchAt should be Unavailable", res is RedecodeWindowResult.Unavailable)
                assertEquals("TARGET_LANGUAGE_CONFLICT", (res as RedecodeWindowResult.Unavailable).reason)
                assertEquals("switchAt=$switchAt must not read audio", 0, readCalls)
            }
        }
    }

    @Test
    fun redecodePreservesExistingClockOnConflictingOrMissingTime() {
        val spoken = "Vi mødes kl. halv fire i uge 42 ved Øresundsbroen, og prisen er 94 kr."
        val other = "Vi mødes kl. 17.30 i uge 42 ved Øresundsbroen, og prisen er 94 kr."
        val cut = "Vi mødes klokken halv i uge 42 ved Øresundsbroen, og prisen er 94 kr."
        fun conflicts(before: String, after: String) =
            hasRedecodeClockConflict(before, after, DanishEntityEngine.extractEntities(after, includeCnyApprox = false))

        assertTrue(conflicts(spoken, other))
        assertFalse(conflicts("Køretøjet i sig selv blev fjernet fra ulykkestedet cirka kl. 12:00 GMT samme dag.", "Køretøjet i sig selv blev fjernet fra ulykkestedet cirka klokken 12 GMT samme dag"))
        assertTrue(conflicts(spoken, cut))
        assertFalse(conflicts(cut, spoken))
        assertFalse(conflicts("Vi mødes kl. 0.00.4 i uge 42 ved Øresundsbroen, og prisen er 94 kr.", spoken))
        assertFalse(conflicts(spoken, "Vi mødes klokken halv fire i uge 42 ved Øresundsbroen, og prisen er 94 kr."))
    }

    @Test
    fun `C06 RedecodeWindowPlanner bounds Danish expansion at same-language neighbors`() {
        val seen = mutableListOf<Pair<Long, Long>>()
        val res = RedecodeWindowPlanner.resolve(
            targetStartSample = 9_674L * 16L,
            targetEndSample = 15_356L * 16L,
            targetSourceLang = SpokenLanguage.DA,
            targetUtteranceId = "u_w2",
            utterances = listOf(
                makeUtterance(id = "u_prev", startMs = 6_218L, endMs = 8_924L, sourceLang = "da", text = "og prisen er 94 kr."),
                makeUtterance(id = "u_next", startMs = 16_234L, endMs = 18_908L, sourceLang = "da", text = "Og prisen er 94 kr.")
            ),
            readExact = { s, e -> seen += s to e; null }
        )
        assertEquals(RedecodeWindowResult.Unavailable("TARGET_AUDIO_INCOMPLETE_OR_EVICTED"), res)
        assertEquals(142_784L to 259_744L, seen.first())
        assertTrue(seen.all { (s, e) -> s >= 142_784L && e <= 259_744L && s <= 154_784L && e >= 245_696L })
    }
}
