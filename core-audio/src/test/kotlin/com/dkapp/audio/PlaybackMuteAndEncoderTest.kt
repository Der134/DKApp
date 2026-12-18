package com.dkapp.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PlaybackMuteAndEncoderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `PlaybackMuteGuard prevents stale token release and supports forceReleaseAll`() {
        val events = mutableListOf<Boolean>()
        val guard = PlaybackMuteGuard { events += it }

        val t1 = guard.acquireMute()
        val t2 = guard.acquireMute()
        // 过期 token 不得提前解除静音
        guard.releaseMute(t1)
        assertEquals(listOf(true, true), events)

        guard.releaseMute(t2)
        assertEquals(listOf(true, true, false), events)

        // 重复释放无副作用
        guard.releaseMute(t2)
        assertEquals(listOf(true, true, false), events)

        // forceReleaseAll 同步解除静音
        guard.acquireMute()
        guard.forceReleaseAll()
        assertEquals(listOf(true, true, false, true, false), events)
    }

    @Test
    fun `SegmentedM4aRecorder rotates 2s segments atomically and stays under 5s budget`() {
        val worstMs = SegmentedM4aRecorder.computeWorstCaseUnpersistedMs()
        assertTrue("最坏未持久化窗口必须严格 < 5000ms，实测=${worstMs}ms", worstMs < 5_000L)
        assertEquals(4_024L, worstMs)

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

        SegmentedM4aRecorder(
            segmentsDir = segDir,
            sampleRate = 16_000,
            segmentDurationMs = 2_000L,
            encoderFactory = factory,
            onSegmentFinalized = { finalized += it }
        ).use { rec ->
            rec.start()
            // 写入 5 秒数据 (80_000 采样点) -> 应切出 2 个满段 + 关闭时 1 个尾段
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
    }

    @Test
    fun `M4aEncoderTimeoutException preserves diagnostic message`() {
        val ex: Throwable = M4aEncoderTimeoutException("timeout retries=101")
        assertTrue(ex is IllegalStateException)
        assertTrue(ex.message!!.contains("101"))
    }
}
