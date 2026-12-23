package com.dkapp.session

import com.dkapp.audio.PcmRingBuffer
import com.dkapp.data.db.ProcessingStates
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.SpokenLanguage
import com.dkapp.nlp.DanishEntity
import com.dkapp.nlp.EntityType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionReliabilityTest {

    @Test
    fun `AudioTimelineTracker and ring buffer keep zero drift across repeated muted windows`() {
        val tracker = AudioTimelineTracker(16_000)
        val archive = PcmRingBuffer(sampleRate = 16_000, capacitySeconds = 60)
        var vadEpoch = 0L

        // 正常 2 秒 + 静音 1.5 秒（未 reset）+ 正常 1 秒 + 静音 2 秒（reset）+ 正常 1 秒
        tracker.advance(32_000)
        archive.write(FloatArray(32_000) { 0.2f })
        assertEquals(archive.totalSamplesWritten(), tracker.totalSamplesWritten())

        // 静音 1.5s（假设未触发 wasSpeaking reset -> 仅增量推进 vadEpoch）
        val mute1 = 24_000
        tracker.advance(mute1)
        archive.write(FloatArray(mute1))
        vadEpoch += mute1.toLong()
        assertEquals(archive.totalSamplesWritten(), tracker.totalSamplesWritten())
        // 若此前 VAD 已喂 32000，则新语音起点相对 VAD 为 32000 -> 加上 vadEpoch = 56000
        assertEquals(56_000L, 32_000L + vadEpoch)

        // 正常 1s
        tracker.advance(16_000)
        archive.write(FloatArray(16_000) { 0.3f })

        // 静音 2s（模拟 wasSpeaking reset -> vadEpoch 重置为当前 total）
        val mute2 = 32_000
        tracker.advance(mute2)
        archive.write(FloatArray(mute2))
        vadEpoch = archive.totalSamplesWritten()

        // 最终时刻完全对齐（误差 0 帧 <= 1 帧）
        assertEquals(archive.totalSamplesWritten(), tracker.totalSamplesWritten())
        assertEquals(tracker.sampleToMs(tracker.totalSamplesWritten()), tracker.sampleToMs(archive.totalSamplesWritten()))
        assertEquals(vadEpoch, tracker.totalSamplesWritten())
    }

    @Test
    fun `SegmentReconciler enforces mutually exclusive 3-state transitions with mandatory reason`() {
        val reconciler = SegmentReconciler()
        reconciler.recordReceived("s1", 1)
        reconciler.recordReceived("s1", 2)
        reconciler.recordReceived("s1", 3)

        reconciler.markCommitted("s1", 1)
        reconciler.markBlankOrFailed("s1", 2, "BLANK_ASR")
        reconciler.markPendingAudio("s1", 3, "STOP_BACKLOG")

        val snap = reconciler.snapshot("s1")
        assertEquals(3, snap.size)
        assertEquals(ProcessingStates.COMMITTED, snap[0].state)
        assertEquals(ProcessingStates.BLANK_OR_FAILED, snap[1].state)
        assertEquals("BLANK_ASR", snap[1].reason)
        assertEquals(ProcessingStates.PENDING_AUDIO, snap[2].state)

        var threw = false
        try {
            reconciler.markBlankOrFailed("s1", 4, "   ")
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("BLANK_OR_FAILED 必须提供非空原因", threw)
    }

    @Test
    fun `LanguageTimelineRegistry slices cross-boundary segment accurately`() {
        val reg = LanguageTimelineRegistry()
        reg.reset(SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PIANISSIMO_DA)
        reg.recordSwitch(16_000L, SpokenLanguage.EN, SpokenLanguage.ZH, ActiveAsrKind.SENSEVOICE_ZH_EN)

        val pcm = FloatArray(32_000) { it.toFloat() }
        val slices = reg.sliceByBoundaries(
            startSample = 0L,
            endSample = 32_000L,
            samples = pcm,
            fallbackSource = SpokenLanguage.EN,
            fallbackTarget = SpokenLanguage.ZH,
            fallbackAsr = ActiveAsrKind.SENSEVOICE_ZH_EN
        )
        assertEquals(2, slices.size)
        assertEquals(SpokenLanguage.DA, slices[0].sourceLang)
        assertEquals(16_000, slices[0].samples.size)
        assertEquals(SpokenLanguage.EN, slices[1].sourceLang)
        assertEquals(16_000, slices[1].samples.size)
    }

    @Test
    fun `CaptureSourceStateMachine preserves pause and enforces D05 on denial and revoke`() {
        val runningPaused = CaptureControlState(isSessionRunning = true, isPaused = true, activeAudioSource = "MIC")
        val requested = CaptureSourceStateMachine.onMediaProjectionRequestStarted(runningPaused, requestId = 10L)

        // 过期 requestId 回调必须忽略
        val (ignored, applied) = CaptureSourceStateMachine.onMediaProjectionGranted(requested, requestId = 9L)
        assertFalse(applied)
        assertEquals("MIC", ignored.activeAudioSource)

        // 有效迟到回调在暂停态仅切换音源，绝不自动解除暂停
        val (granted, ok) = CaptureSourceStateMachine.onMediaProjectionGranted(requested, requestId = 10L)
        assertTrue(ok)
        assertEquals("PLAYBACK", granted.activeAudioSource)
        assertTrue(granted.isPaused)

        // D05：撤销/拒绝必须暂停并提示选源，严禁自动切回麦克风
        val revoked = CaptureSourceStateMachine.onMediaProjectionDeniedOrRevoked(granted, revoked = true)
        assertTrue(revoked.isPaused)
        assertTrue(revoked.needsAudioSourceSelection)
        assertEquals("PLAYBACK", revoked.activeAudioSource)
    }

    @Test
    fun `UtteranceEntityCache uses full Double rate bits and ignores unknown sourceLang`() {
        val cache = UtteranceEntityCache()
        var computeCount = 0
        val dummyEntity = DanishEntity(
            type = EntityType.AMOUNT,
            rawDanish = "100 kr.",
            normalizedDisplay = "100 DKK",
            cnyApprox = "≈ ¥105",
            numericValue = 100.0,
            startIndex = 0,
            endIndex = 7,
            shouldPin = true
        )

        // sourceLang == null 不做丹麦语实体抽取
        val unknown = cache.getOrCompute("u0", "100 kr.", null, 1.05) { _, _ ->
            computeCount++; listOf(dummyEntity)
        }
        assertTrue(unknown.isEmpty())
        assertEquals(0, computeCount)

        // 命中缓存不重算；Double 汇率微小变动必须触发重算（防止 Int 截断碰撞）
        cache.getOrCompute("u1", "100 kr.", "da", 1.0500001) { _, _ -> computeCount++; listOf(dummyEntity) }
        cache.getOrCompute("u1", "100 kr.", "da", 1.0500001) { _, _ -> computeCount++; listOf(dummyEntity) }
        assertEquals(1, computeCount)

        cache.getOrCompute("u1", "100 kr.", "da", 1.0500002) { _, _ -> computeCount++; listOf(dummyEntity) }
        assertEquals(2, computeCount)
    }

    @Test
    fun `AudioTimelineTracker advanceRange assigns contiguous non-overlapping ranges`() {
        val tracker = AudioTimelineTracker(16_000)
        val r1 = tracker.advanceRange(512)
        val r2 = tracker.advanceRange(512)
        val r3 = tracker.advanceRange(0)
        val r4 = tracker.advanceRange(256)

        assertEquals(0L to 512L, r1)
        assertEquals(512L to 1024L, r2)
        assertEquals(1024L to 1024L, r3)
        assertEquals(1024L to 1280L, r4)
        assertEquals(1280L, tracker.totalSamplesWritten())
        assertEquals(80L, tracker.sampleToMs(1280L))
    }

    @Test
    fun `LanguageTimelineRegistry sliceRanges handles backlog switch and late boundary insert`() {
        val reg = LanguageTimelineRegistry()
        reg.reset(SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PIANISSIMO_DA)
        // 先记录较晚边界，再插入更早的迟到边界
        reg.recordSwitch(32_000L, SpokenLanguage.ZH, SpokenLanguage.EN, ActiveAsrKind.SENSEVOICE_ZH_EN)
        reg.recordSwitch(16_000L, SpokenLanguage.EN, SpokenLanguage.ZH, ActiveAsrKind.SENSEVOICE_ZH_EN)

        val ranges = reg.sliceRanges(
            startSample = 0L,
            endSample = 48_000L,
            fallbackSource = SpokenLanguage.DA,
            fallbackTarget = SpokenLanguage.ZH,
            fallbackAsr = ActiveAsrKind.PIANISSIMO_DA
        )
        assertEquals(3, ranges.size)
        assertEquals(SampleLanguageRange(0L, 16_000L, SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PIANISSIMO_DA), ranges[0])
        assertEquals(SampleLanguageRange(16_000L, 32_000L, SpokenLanguage.EN, SpokenLanguage.ZH, ActiveAsrKind.SENSEVOICE_ZH_EN), ranges[1])
        assertEquals(SampleLanguageRange(32_000L, 48_000L, SpokenLanguage.ZH, SpokenLanguage.EN, ActiveAsrKind.SENSEVOICE_ZH_EN), ranges[2])
    }

    @Test
    fun `ThermalL3RangeTracker prevents overlap gap and lagged-frame reopen`() {
        val tracker = ThermalL3RangeTracker()
        tracker.open(10_000L)
        // 重复 open 保持原起点
        tracker.open(12_000L)

        // 切语时拆分并保持打开
        val c1 = tracker.splitAt(20_000L, keepOpen = true)
        assertEquals(ThermalL3RangeTracker.ClosedL3Range(10_000L, 20_000L), c1)

        // 滞后边界不会倒退水位线或产生重叠
        val laggedSplit = tracker.splitAt(15_000L, keepOpen = true)
        assertEquals(null, laggedSplit)

        // 关闭并刷盘
        val c2 = tracker.close(30_000L)
        assertEquals(ThermalL3RangeTracker.ClosedL3Range(20_000L, 30_000L), c2)

        // 滞后帧传入小于水位线的 startSample，开出的新区间起点被单调钳制到水位线 30_000
        tracker.open(18_000L)
        val c3 = tracker.close(35_000L)
        assertEquals(ThermalL3RangeTracker.ClosedL3Range(30_000L, 35_000L), c3)
    }

    @Test
    fun `SessionGenerationGuard invalidates delayed callbacks from previous session`() {
        val guard = SessionGenerationGuard()
        val g1 = guard.nextSessionGeneration()
        assertTrue(guard.isCurrent(g1))

        val g2 = guard.nextSessionGeneration()
        assertFalse("旧会话延迟回调不得通过代际校验", guard.isCurrent(g1))
        assertTrue(guard.isCurrent(g2))
    }

    @Test
    fun `recognition alert retains known audio loss without promising recovery`() {
        assertEquals("实时识别队列已丢弃 1105 帧，请核对录音与识别结果", formatQueueDropErrorMessage(0L, 1105L))
        val recording = "录音已有缺口，编码队列已丢弃 40864 ms 音频"
        assertEquals(recording, formatQueueDropErrorMessage(1277L * 512, 0L))
        assertEquals("$recording。实时识别队列已丢弃 1105 帧", formatQueueDropErrorMessage(1277L * 512, 1105L))
    }
}
