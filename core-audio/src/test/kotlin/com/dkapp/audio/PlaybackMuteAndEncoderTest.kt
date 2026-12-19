package com.dkapp.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class PlaybackMuteAndEncoderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `PlaybackMuteGuard prevents stale token release and supports forceReleaseAll`() {
        val events = mutableListOf<Boolean>()
        val guard = PlaybackMuteGuard { events += it }

        val t1 = guard.acquireMute()
        val t2 = guard.acquireMute()
        guard.releaseMute(t1)
        assertEquals(listOf(true, true), events)

        guard.releaseMute(t2)
        assertEquals(listOf(true, true, false), events)

        guard.releaseMute(t2)
        assertEquals(listOf(true, true, false), events)

        guard.acquireMute()
        guard.forceReleaseAll()
        assertEquals(listOf(true, true, false, true, false), events)
    }

    @Test
    fun `EncoderInputWaitGuard fails closed on retry and elapsed timeouts`() {
        val byRetry = EncoderInputWaitGuard(maxRetries = 2, timeoutNs = 10_000_000_000L)
        // 未启动不可写
        assertThrowsState { byRetry.checkWritable() }

        byRetry.markStarted(nowNs = 0L)
        byRetry.checkWritable()
        byRetry.onTryAgainLater(nowNs = 1_000L)
        byRetry.onTryAgainLater(nowNs = 2_000L)
        var timedOut = false
        try {
            byRetry.onTryAgainLater(nowNs = 3_000L)
        } catch (_: M4aEncoderTimeoutException) {
            timedOut = true
        }
        assertTrue("第 3 次重试超过 maxRetries=2 必须抛出超时异常", timedOut)
        assertTrue(byRetry.isClosed())
        assertNotNull(byRetry.lastFailureReason())
        // 超时后禁止静默接受写入
        assertThrowsState { byRetry.checkWritable() }

        val byTime = EncoderInputWaitGuard(maxRetries = 100, timeoutNs = 1_000_000_000L)
        byTime.markStarted(nowNs = 100L)
        byTime.onBufferAcquired(nowNs = 100L)
        var elapsedTimedOut = false
        try {
            byTime.onTryAgainLater(nowNs = 1_000_000_100L)
        } catch (_: M4aEncoderTimeoutException) {
            elapsedTimedOut = true
        }
        assertTrue("耗时达到 timeoutNs 必须抛出超时异常", elapsedTimedOut)
        assertThrowsState { byTime.checkWritable() }
    }

    @Test
    fun `SegmentedM4aRecorder rotates 2s segments atomically and reports theoretical 4024ms budget`() {
        val budgetMs = SegmentedM4aRecorder.computeTheoreticalUnpersistedBudgetMs()
        assertTrue("理论未持久化预算应 < 5000ms，实测=${budgetMs}ms", budgetMs < 5_000L)
        assertEquals(4_024L, budgetMs)
        assertEquals(budgetMs, SegmentedM4aRecorder.computeWorstCaseUnpersistedMs())

        val segDir = tempFolder.newFolder("segs")
        val finalized = mutableListOf<SegmentMeta>()
        val factory = SegmentEncoderFactory { partFile, _, _ ->
            object : SegmentEncoder {
                var bytes = 0
                override fun start() { partFile.writeBytes(ByteArray(0)) }
                override fun writeFloatSamples(samples: FloatArray) {
                    bytes += samples.size * 2
                    partFile.appendBytes(ByteArray(samples.size.coerceAtMost(8)))
                }
                override fun close() {
                    if (bytes > 0) partFile.appendBytes("moov".toByteArray())
                }
            }
        }

        val recorder = SegmentedM4aRecorder(
            segmentsDir = segDir,
            sampleRate = 16_000,
            segmentDurationMs = 2_000L,
            encoderFactory = factory,
            onSegmentFinalized = { finalized += it }
        )
        recorder.use { rec ->
            rec.start()
            repeat(5) {
                rec.writeFloatSamples(FloatArray(16_000) { 0.1f })
            }
        }

        assertEquals(3, finalized.size)
        assertEquals(0L, finalized[0].startMs)
        assertEquals(2_000L, finalized[0].endMs)
        assertEquals(2_000L, finalized[1].startMs)
        assertEquals(4_000L, finalized[1].endMs)
        assertEquals(4_000L, finalized[2].startMs)
        assertEquals(5_000L, finalized[2].endMs)
        finalized.forEach { meta ->
            assertTrue("分段文件应已原子重命名: ${meta.file}", meta.file.exists())
            assertFalse("不得残留 .part 文件", File(meta.file.parentFile, "${meta.file.name}.part").exists())
        }
        // close() 后继续写入必须抛错，不得静默丢弃
        assertThrowsState { recorder.writeFloatSamples(FloatArray(512) { 0.1f }) }
    }

    @Test
    fun `SegmentedM4aRecorder aborts failing segment rolls back samples recovers once and trips fuse on persistent failure`() {
        val segDir = tempFolder.newFolder("segs_fault")
        val aborted = mutableListOf<SegmentAbortInfo>()
        var failWrite = false
        var failCount = 0
        val factory = SegmentEncoderFactory { partFile, _, _ ->
            object : SegmentEncoder {
                override fun start() { partFile.writeBytes(ByteArray(0)) }
                override fun writeFloatSamples(samples: FloatArray) {
                    if (failWrite) {
                        failCount++
                        throw M4aEncoderTimeoutException("simulated timeout #$failCount")
                    }
                    partFile.appendBytes("pcm".toByteArray())
                }
                override fun close() {
                    if (partFile.exists()) partFile.appendBytes("moov".toByteArray())
                }
            }
        }

        val rec = SegmentedM4aRecorder(
            segmentsDir = segDir,
            sampleRate = 16_000,
            segmentDurationMs = 2_000L,
            encoderFactory = factory,
            maxConsecutiveFailures = 2,
            onSegmentAborted = { aborted += it }
        )
        rec.start()
        // 正常写入 1 秒
        rec.writeFloatSamples(FloatArray(16_000) { 0.2f })
        assertEquals(16_000L, rec.getTotalSamplesWritten())

        // 瞬态失败 1 次：回滚至 0、删 .part、触发回调并抛错
        failWrite = true
        var threwTimeout = false
        try {
            rec.writeFloatSamples(FloatArray(512) { 0.2f })
        } catch (_: M4aEncoderTimeoutException) {
            threwTimeout = true
        }
        assertTrue(threwTimeout)
        assertEquals(0L, rec.getTotalSamplesWritten())
        assertEquals(1, aborted.size)
        assertEquals(1, rec.getAbortedSegments().size)
        assertEquals(16_512L, rec.getTimelineSampleCursor())
        assertFalse(rec.isFaulted())
        assertTrue(segDir.listFiles().orEmpty().none { it.name.endsWith(".part") })

        // 恢复正常写满 2s -> 应成功封口 1 段、清零连续失败计数，且新段 startSample 必须保留缺口（不得复用 0）
        failWrite = false
        rec.writeFloatSamples(FloatArray(32_000) { 0.2f })
        assertEquals(1, rec.getFinalizedSegments().size)
        assertEquals(32_000L, rec.getTotalSamplesWritten())
        assertEquals(16_512L, rec.getFinalizedSegments().single().startSample)
        assertEquals(48_512L, rec.getFinalizedSegments().single().endSample)

        // 连续失败 2 次 -> 熔断，后续写入抛 IllegalStateException
        failWrite = true
        repeat(2) {
            runCatching { rec.writeFloatSamples(FloatArray(512) { 0.2f }) }
        }
        assertTrue(rec.isFaulted())
        assertNotNull(rec.lastFaultReason())
        failWrite = false
        assertThrowsState { rec.writeFloatSamples(FloatArray(512) { 0.2f }) }
        rec.close()
    }

    @Test
    fun `SegmentedM4aRecorder propagates close fsync and atomic rename failures`() {
        // 1. enc.close() 抛出异常
        val dirClose = tempFolder.newFolder("segs_close_err")
        val recClose = SegmentedM4aRecorder(
            segmentsDir = dirClose,
            encoderFactory = SegmentEncoderFactory { part, _, _ ->
                object : SegmentEncoder {
                    override fun start() { part.writeBytes(ByteArray(0)) }
                    override fun writeFloatSamples(samples: FloatArray) { part.appendBytes("x".toByteArray()) }
                    override fun close() { throw IOException("muxer stop failed") }
                }
            }
        )
        recClose.start()
        recClose.writeFloatSamples(FloatArray(512) { 0.1f })
        assertThrowsIo { recClose.close() }
        assertTrue(recClose.getFinalizedSegments().isEmpty())

        // 2. fsync 失败
        val dirSync = tempFolder.newFolder("segs_sync_err")
        val syncOps = object : SegmentFileOps {
            override fun syncFile(file: File) { throw IOException("disk full on fsync") }
        }
        val recSync = SegmentedM4aRecorder(
            segmentsDir = dirSync,
            fileOps = syncOps,
            encoderFactory = SegmentEncoderFactory { part, _, _ ->
                object : SegmentEncoder {
                    override fun start() { part.writeBytes(ByteArray(0)) }
                    override fun writeFloatSamples(samples: FloatArray) { part.appendBytes("x".toByteArray()) }
                    override fun close() { part.appendBytes("moov".toByteArray()) }
                }
            }
        )
        recSync.start()
        recSync.writeFloatSamples(FloatArray(512) { 0.1f })
        assertThrowsIo { recSync.close() }
        assertTrue(recSync.getFinalizedSegments().isEmpty())

        // 3. atomic rename 失败
        val dirMove = tempFolder.newFolder("segs_move_err")
        val moveOps = object : SegmentFileOps {
            override fun moveAtomic(src: File, dst: File): Boolean = false
        }
        val recMove = SegmentedM4aRecorder(
            segmentsDir = dirMove,
            fileOps = moveOps,
            encoderFactory = SegmentEncoderFactory { part, _, _ ->
                object : SegmentEncoder {
                    override fun start() { part.writeBytes(ByteArray(0)) }
                    override fun writeFloatSamples(samples: FloatArray) { part.appendBytes("x".toByteArray()) }
                    override fun close() { part.appendBytes("moov".toByteArray()) }
                }
            }
        )
        recMove.start()
        recMove.writeFloatSamples(FloatArray(512) { 0.1f })
        assertThrowsIo { recMove.close() }
        assertTrue(recMove.getFinalizedSegments().isEmpty())
    }

    @Test
    fun `M4aEncoderTimeoutException preserves diagnostic message`() {
        val ex: Throwable = M4aEncoderTimeoutException("timeout retries=101")
        assertTrue(ex is IllegalStateException)
        assertTrue(ex.message!!.contains("101"))
    }

    @Test
    fun `SegmentedM4aRecorder advanceTimelineTo preserves true cursor over gap exceeding 60s`() {
        val segDir = tempFolder.newFolder("segs_long_gap")
        val finalized = mutableListOf<SegmentMeta>()
        val rec = SegmentedM4aRecorder(
            segmentsDir = segDir,
            sampleRate = 16_000,
            segmentDurationMs = 2_000L,
            encoderFactory = SegmentEncoderFactory { part, _, _ ->
                object : SegmentEncoder {
                    override fun start() { part.writeBytes(ByteArray(0)) }
                    override fun writeFloatSamples(samples: FloatArray) { part.appendBytes("x".toByteArray()) }
                    override fun close() { part.appendBytes("moov".toByteArray()) }
                }
            },
            onSegmentFinalized = { finalized += it }
        )
        rec.start()
        // 写入 1 秒正常音频 [0, 16_000)
        rec.writeFloatSamples(FloatArray(16_000) { 0.1f })
        // 模拟 90 秒（> 60 秒）编码丢帧缺口：游标应直接推进至 16_000 + 1_440_000 = 1_456_000
        val targetStart = 16_000L + 16_000L * 90L
        rec.advanceTimelineTo(targetStart)
        assertEquals(targetStart, rec.getTimelineSampleCursor())
        assertEquals(1, finalized.size)
        assertEquals(0L, finalized[0].startSample)
        assertEquals(16_000L, finalized[0].endSample)

        // 再连续前进一次（当前已打开 0 样本分段），不应生成空分段
        rec.advanceTimelineTo(targetStart + 16_000L * 10L)
        assertEquals(targetStart + 16_000L * 10L, rec.getTimelineSampleCursor())
        assertEquals(1, finalized.size)

        // 写入后续 2 秒音频，起点必须严格对齐最新时间轴游标而非 60 秒截断位置
        rec.writeFloatSamples(FloatArray(32_000) { 0.2f })
        assertEquals(2, finalized.size)
        assertEquals(targetStart + 16_000L * 10L, finalized[1].startSample)
        assertEquals(targetStart + 16_000L * 10L + 32_000L, finalized[1].endSample)
        rec.close()
    }

    @Test
    fun `PcmRingBuffer advanceSilence keeps exact sample alignment under and over capacity`() {
        val ring = PcmRingBuffer(sampleRate = 16_000, capacitySeconds = 15)
        // 小于容量的静音推进 [0, 16_000) -> 写入 [16_000, 17_000)
        ring.write(FloatArray(1_000) { 0.5f })
        ring.advanceSilence(15_000L)
        assertEquals(16_000L, ring.totalSamplesWritten())
        ring.write(FloatArray(1_000) { 0.75f })
        val silRead = ring.readExactRangeByAbsoluteSamples(1_000L, 16_000L)!!
        assertEquals(15_000, silRead.size)
        assertTrue(silRead.all { it == 0f })
        val afterRead = ring.readExactRangeByAbsoluteSamples(16_000L, 17_000L)!!
        assertEquals(0.75f, afterRead[0], 1e-6f)

        // 超过容量的 90 秒静音推进（1_440_000 采样点）
        ring.advanceSilence(16_000L * 90L)
        val expectedPos = 17_000L + 16_000L * 90L
        assertEquals(expectedPos, ring.totalSamplesWritten())
        assertEquals(null, ring.readExactRangeByAbsoluteSamples(16_000L, 17_000L))
        val tailSil = ring.readExactRangeByAbsoluteSamples(expectedPos - 1_000L, expectedPos)!!
        assertTrue(tailSil.all { it == 0f })
        ring.write(FloatArray(512) { -0.25f })
        val newTail = ring.readExactRangeByAbsoluteSamples(expectedPos, expectedPos + 512L)!!
        assertEquals(-0.25f, newTail[0], 1e-6f)
        assertEquals(-0.25f, newTail[511], 1e-6f)
    }

    private fun assertThrowsState(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue("预期抛出 IllegalStateException", threw)
    }

    private fun assertThrowsIo(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IOException) {
            threw = true
        }
        assertTrue("预期抛出 IOException", threw)
    }
}
