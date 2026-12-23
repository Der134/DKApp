package com.dkapp.session

import com.dkapp.audio.SlicedAudioWindow
import com.dkapp.data.db.AudioSegmentEntity
import com.dkapp.data.db.AudioSegmentStates
import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.RecoveryStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.repo.SampleSpan
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PendingAudioRangeLoaderTest {

    private class FakePort(
        var active: Boolean = false,
        var merging: Boolean = false,
        var vadDropped: Boolean = false,
        var ringClean: Boolean = true,
        var ringBufferFn: ((Long, Long) -> FloatArray?)? = null,
        var session: SessionEntity? = SessionEntity("s1", "DAILY", "MIC", "t", 1_000L, endedAt = 20_000L, durationMs = 10_000L, audioPath = "/main.m4a"),
        var segments: List<AudioSegmentEntity> = emptyList(),
        var lossGaps: List<SampleSpan> = emptyList(),
        var existingFiles: MutableSet<String> = mutableSetOf(),
        var decodeFn: (String, Long, Long) -> SlicedAudioWindow = { path, s, e ->
            val len = (e - s).toInt().coerceAtLeast(0)
            val marker = when {
                path.contains("seg_0") -> 0.1f
                path.contains("seg_1") -> 0.2f
                path.contains("seg_2") -> 0.3f
                path.contains("seg_3") -> 0.4f
                path.contains("seg_4") -> 0.5f
                else -> 0.9f
            }
            SlicedAudioWindow(FloatArray(len) { marker }, len, s, e, isComplete = true, truncatedAtEof = false)
        }
    ) : AudioRangeSourcePort {
        override fun isSessionActive(sessionId: String): Boolean = active
        override fun isMergeInProgress(sessionId: String): Boolean = merging
        override fun hasVadDroppedFrames(sessionId: String): Boolean = vadDropped
        override fun isRingBufferCleanForRange(sessionId: String, startSample: Long, endSample: Long): Boolean = ringClean && !vadDropped
        override fun readExactRingBuffer(startSample: Long, endSample: Long): FloatArray? =
            ringBufferFn?.invoke(startSample, endSample)
        override suspend fun getSession(sessionId: String): SessionEntity? = session
        override suspend fun listAudioSegments(sessionId: String): List<AudioSegmentEntity> = segments
        override suspend fun listRecordedLossGaps(sessionId: String): List<SampleSpan> = lossGaps
        override fun fileExists(path: String): Boolean = path in existingFiles
        override fun decodeSampleWindow(path: String, startSample: Long, endSample: Long): SlicedAudioWindow =
            decodeFn(path, startSample, endSample)
    }

    private fun seg(idx: Int, startSec: Int, endSec: Int, path: String = "/seg_$idx.m4a") = AudioSegmentEntity(
        id = "seg_$idx",
        sessionId = "s1",
        segmentIndex = idx,
        filePath = path,
        startSample = startSec * 16_000L,
        endSample = endSec * 16_000L,
        startMs = startSec * 1_000L,
        endMs = endSec * 1_000L,
        state = AudioSegmentStates.FINALIZED,
        createdAt = 1_000L
    )

    private fun range(startSec: Int = 0, endSec: Int = 10) = PendingAudioRangeEntity(
        id = "r1",
        sessionId = "s1",
        seqIndex = 1,
        startSample = startSec * 16_000L,
        endSample = endSec * 16_000L,
        startMs = startSec * 1_000L,
        endMs = endSec * 1_000L,
        sourceLang = "da",
        targetLang = "zh",
        asrEngine = "PIANISSIMO_DA",
        reason = PendingAudioReasons.RECOVERY,
        processingState = ProcessingStates.PENDING_AUDIO,
        failureReason = null,
        createdAt = 1_000L,
        updatedAt = 1_000L
    )

    @Test
    fun `returns Partial and never stitches across missing 4-6s gap`() = runBlocking {
        val port = FakePort(
            segments = listOf(seg(0, 0, 2), seg(1, 2, 4), seg(3, 6, 8), seg(4, 8, 10)),
            existingFiles = mutableSetOf("/seg_0.m4a", "/seg_1.m4a", "/seg_3.m4a", "/seg_4.m4a")
        )
        val res = PendingAudioRangeLoader(port).loadRangeAudio("s1", range(0, 10))
        assertTrue("缺失 4-6s 不得返回 Ready，实际=$res", res is LoadedRangeAudio.Partial)
        val p = res as LoadedRangeAudio.Partial
        assertEquals(2, p.available.size)
        assertEquals(0L, p.available[0].startSample)
        assertEquals(4 * 16_000L, p.available[0].endSample)
        assertEquals(6 * 16_000L, p.available[1].startSample)
        assertEquals(10 * 16_000L, p.available[1].endSample)
        assertEquals(1, p.missing.size)
        assertEquals(4 * 16_000L, p.missing[0].startSample)
        assertEquals(6 * 16_000L, p.missing[0].endSample)
    }

    @Test
    fun `returns Partial when only head and tail segments exist`() = runBlocking {
        val port = FakePort(
            segments = listOf(seg(0, 0, 2), seg(4, 8, 10)),
            existingFiles = mutableSetOf("/seg_0.m4a", "/seg_4.m4a")
        )
        val res = PendingAudioRangeLoader(port).loadRangeAudio("s1", range(0, 10)) as LoadedRangeAudio.Partial
        assertEquals(2, res.available.size)
        assertEquals(1, res.missing.size)
        assertEquals(2 * 16_000L, res.missing.single().startSample)
        assertEquals(8 * 16_000L, res.missing.single().endSample)
    }

    @Test
    fun `returns Partial when main audio file exists but duration is short`() = runBlocking {
        val port = FakePort(
            existingFiles = mutableSetOf("/main.m4a"),
            decodeFn = { _, s, _ ->
                val covEnd = 4 * 16_000L
                val len = (covEnd - s).toInt()
                SlicedAudioWindow(FloatArray(len) { 0.3f }, 10 * 16_000, s, covEnd, isComplete = false, truncatedAtEof = true)
            }
        )
        val res = PendingAudioRangeLoader(port).loadRangeAudio("s1", range(0, 10)) as LoadedRangeAudio.Partial
        assertEquals(4 * 16_000L, res.available.single().endSample)
        assertEquals(4 * 16_000L, res.missing.single().startSample)
        assertEquals(10 * 16_000L, res.missing.single().endSample)
    }

    @Test
    fun `returns Unavailable when decode returns empty array`() = runBlocking {
        val port = FakePort(
            existingFiles = mutableSetOf("/main.m4a"),
            decodeFn = { _, s, e -> SlicedAudioWindow(FloatArray(0), (e - s).toInt(), s, s, isComplete = false, truncatedAtEof = true) }
        )
        val res = PendingAudioRangeLoader(port).loadRangeAudio("s1", range(0, 10))
        assertTrue(res is LoadedRangeAudio.Unavailable)
    }

    @Test
    fun `detects sample gap even when segmentIndex is consecutive`() = runBlocking {
        val port = FakePort(
            segments = listOf(seg(0, 0, 4), seg(1, 5, 10)),
            existingFiles = mutableSetOf("/seg_0.m4a", "/seg_1.m4a")
        )
        val res = PendingAudioRangeLoader(port).loadRangeAudio("s1", range(0, 10)) as LoadedRangeAudio.Partial
        assertEquals(4 * 16_000L, res.missing.single().startSample)
        assertEquals(5 * 16_000L, res.missing.single().endSample)
    }

    @Test
    fun `deduplicates duplicate and overlapping segments cleanly into Ready`() = runBlocking {
        val port = FakePort(
            segments = listOf(
                seg(0, 0, 4, "/seg_0.m4a"),
                seg(0, 0, 4, "/seg_0.m4a"), // 重复
                seg(1, 3, 7, "/seg_1.m4a"), // 重叠 3-4s
                seg(2, 6, 10, "/seg_2.m4a") // 重叠 6-7s
            ),
            existingFiles = mutableSetOf("/seg_0.m4a", "/seg_1.m4a", "/seg_2.m4a")
        )
        val res = PendingAudioRangeLoader(port).loadRangeAudio("s1", range(0, 10))
        assertTrue(res is LoadedRangeAudio.Ready)
        assertEquals(10 * 16_000, (res as LoadedRangeAudio.Ready).samples.size)
    }

    @Test
    fun `returns PendingFinalization while active tail unfinalized or merge in progress`() = runBlocking {
        val mergingPort = FakePort(merging = true)
        assertEquals(LoadedRangeAudio.PendingFinalization, PendingAudioRangeLoader(mergingPort).loadRangeAudio("s1", range(0, 10)))

        val activePort = FakePort(
            active = true,
            session = SessionEntity("s1", "DAILY", "MIC", "t", 1_000L, endedAt = null),
            segments = listOf(seg(0, 0, 6)),
            existingFiles = mutableSetOf("/seg_0.m4a")
        )
        assertEquals(LoadedRangeAudio.PendingFinalization, PendingAudioRangeLoader(activePort).loadRangeAudio("s1", range(0, 10)))

        // 封口完成后重试返回 Ready
        activePort.segments = listOf(seg(0, 0, 6), seg(1, 6, 10))
        activePort.existingFiles.add("/seg_1.m4a")
        val ready = PendingAudioRangeLoader(activePort).loadRangeAudio("s1", range(0, 10))
        assertTrue(ready is LoadedRangeAudio.Ready)
    }

    @Test
    fun `returns RetryableError on transient IOException`() = runBlocking {
        val port = FakePort(
            existingFiles = mutableSetOf("/main.m4a"),
            decodeFn = { _, _, _ -> throw IOException("storage busy") }
        )
        val res = PendingAudioRangeLoader(port).loadRangeAudio("s1", range(0, 10))
        assertTrue(res is LoadedRangeAudio.RetryableError)
    }

    @Test
    fun `subtracts known ENCODE_QUEUE_DROP loss gap even when main M4A and segments are full length`() = runBlocking {
        // 1. 主 M4A 时长与采样点均完整（10s），但 4-6s 是已知编码丢帧填充静音
        val mainPort = FakePort(
            existingFiles = mutableSetOf("/main.m4a"),
            lossGaps = listOf(SampleSpan(4 * 16_000L, 6 * 16_000L, PendingAudioReasons.ENCODE_QUEUE_DROP)),
            decodeFn = { _, s, e ->
                val len = (e - s).toInt()
                SlicedAudioWindow(FloatArray(len) { 0.4f }, len, s, e, isComplete = true, truncatedAtEof = false)
            }
        )
        val mainRes = PendingAudioRangeLoader(mainPort).loadRangeAudio("s1", range(0, 10)) as LoadedRangeAudio.Partial
        assertEquals(listOf(0L to 4 * 16_000L, 6 * 16_000L to 10 * 16_000L), mainRes.available.map { it.startSample to it.endSample })
        assertEquals(listOf(SampleSpan(4 * 16_000L, 6 * 16_000L, PendingAudioReasons.ENCODE_QUEUE_DROP)), mainRes.missing)

        // 2. 分段同样完整（0-2,2-4,4-6,6-8,8-10），但 4-6s 为占位静音
        val segPort = FakePort(
            segments = listOf(seg(0, 0, 2), seg(1, 2, 4), seg(2, 4, 6), seg(3, 6, 8), seg(4, 8, 10)),
            existingFiles = mutableSetOf("/seg_0.m4a", "/seg_1.m4a", "/seg_2.m4a", "/seg_3.m4a", "/seg_4.m4a"),
            lossGaps = listOf(SampleSpan(4 * 16_000L, 6 * 16_000L, PendingAudioReasons.ENCODE_QUEUE_DROP))
        )
        val segRes = PendingAudioRangeLoader(segPort).loadRangeAudio("s1", range(0, 10)) as LoadedRangeAudio.Partial
        assertEquals(listOf(0L to 4 * 16_000L, 6 * 16_000L to 10 * 16_000L), segRes.available.map { it.startSample to it.endSample })
        assertEquals(listOf(SampleSpan(4 * 16_000L, 6 * 16_000L, PendingAudioReasons.ENCODE_QUEUE_DROP)), segRes.missing)
    }

    @Test
    fun `handles head middle tail placeholder silence, overlapping gaps, and cross-segment boundary gap`() = runBlocking {
        // 首部、中间、尾部占位静音 + 重叠/相邻缺口去重
        val port = FakePort(
            segments = listOf(seg(0, 0, 2), seg(1, 2, 4), seg(2, 4, 6), seg(3, 6, 8), seg(4, 8, 10)),
            existingFiles = mutableSetOf("/seg_0.m4a", "/seg_1.m4a", "/seg_2.m4a", "/seg_3.m4a", "/seg_4.m4a"),
            lossGaps = listOf(
                SampleSpan(0L, 1 * 16_000L, PendingAudioReasons.ENCODE_QUEUE_DROP),
                SampleSpan(24_000L, 40_000L, PendingAudioReasons.ENCODE_QUEUE_DROP), // 跨 seg_0/seg_1 边界
                SampleSpan(32_000L, 48_000L, PendingAudioReasons.ENCODE_QUEUE_DROP), // 重叠
                SampleSpan(9 * 16_000L, 10 * 16_000L, PendingAudioReasons.ENCODE_QUEUE_DROP)
            )
        )
        val res = PendingAudioRangeLoader(port).loadRangeAudio("s1", range(0, 10)) as LoadedRangeAudio.Partial
        assertEquals(
            listOf(16_000L to 24_000L, 48_000L to 144_000L),
            res.available.map { it.startSample to it.endSample }
        )
        assertEquals(
            listOf(
                SampleSpan(0L, 16_000L, PendingAudioReasons.ENCODE_QUEUE_DROP),
                SampleSpan(24_000L, 48_000L, PendingAudioReasons.ENCODE_QUEUE_DROP),
                SampleSpan(144_000L, 160_000L, PendingAudioReasons.ENCODE_QUEUE_DROP)
            ),
            res.missing
        )
    }

    @Test
    fun `ring buffer recovers raw audio when disk has loss gap but rejects dirty ring buffer`() = runBlocking {
        val raw = FloatArray(10 * 16_000) { 0.33f }
        val port = FakePort(
            active = true,
            ringClean = true,
            ringBufferFn = { s, e -> raw.copyOfRange(s.toInt(), e.toInt()) },
            segments = listOf(seg(0, 0, 10)),
            existingFiles = mutableSetOf("/seg_0.m4a"),
            lossGaps = listOf(SampleSpan(4 * 16_000L, 6 * 16_000L, PendingAudioReasons.ENCODE_QUEUE_DROP))
        )
        // 环缓可靠 -> 可用于补识别，同时不修改 lossGaps 记录
        val ok = PendingAudioRangeLoader(port).loadRangeAudio("s1", range(0, 10))
        assertTrue(ok is LoadedRangeAudio.Ready)
        assertEquals(1, port.lossGaps.size)

        // 环缓被 VAD 丢帧污染 -> 必须跳过环缓并扣除磁盘缺口返回 Partial
        port.ringClean = false
        val part = PendingAudioRangeLoader(port).loadRangeAudio("s1", range(0, 10)) as LoadedRangeAudio.Partial
        assertEquals(1, part.missing.size)
        assertEquals(4 * 16_000L, part.missing.single().startSample)
    }

    @Test
    fun `normal ambient silence and PLAYBACK_MUTE_SILENCE are not treated as recording loss`() = runBlocking {
        val port = FakePort(
            existingFiles = mutableSetOf("/main.m4a"),
            lossGaps = listOf(SampleSpan(2 * 16_000L, 5 * 16_000L, PendingAudioReasons.PLAYBACK_MUTE_SILENCE)),
            decodeFn = { _, s, e ->
                SlicedAudioWindow(FloatArray((e - s).toInt()) { 0f }, (e - s).toInt(), s, e, isComplete = true, truncatedAtEof = false)
            }
        )
        val res = PendingAudioRangeLoader(port).loadRangeAudio("s1", range(0, 10))
        assertTrue(res is LoadedRangeAudio.Ready)
    }

    @Test
    fun `cold start RECOVERED_PARTIAL with main M4A only subtracts persisted loss gap`() = runBlocking {
        val port = FakePort(
            session = SessionEntity(
                "s1", "DAILY", "MIC", "t", 1_000L,
                endedAt = 20_000L, durationMs = 10_000L, audioPath = "/main.m4a",
                recoveryState = RecoveryStates.RECOVERED_PARTIAL
            ),
            segments = emptyList(),
            existingFiles = mutableSetOf("/main.m4a"),
            lossGaps = listOf(SampleSpan(4 * 16_000L, 6 * 16_000L, PendingAudioReasons.ENCODE_QUEUE_DROP)),
            decodeFn = { _, s, e ->
                val len = (e - s).toInt()
                SlicedAudioWindow(FloatArray(len) { 0.5f }, len, s, e, isComplete = true, truncatedAtEof = false)
            }
        )
        val res = PendingAudioRangeLoader(port).loadRangeAudio("s1", range(0, 10)) as LoadedRangeAudio.Partial
        assertEquals(listOf(0L to 4 * 16_000L, 6 * 16_000L to 10 * 16_000L), res.available.map { it.startSample to it.endSample })
        assertEquals(1, res.missing.size)
    }

    @Test
    fun `rejects oversized single-window load requests without decoding and bounds 120m logical scan`() = runBlocking {
        var decodeCalls = 0
        var maxDecodeSamples = 0L
        val port = FakePort(
            existingFiles = mutableSetOf("/main.m4a"),
            decodeFn = { _, s, e ->
                decodeCalls++
                maxDecodeSamples = maxOf(maxDecodeSamples, e - s)
                val len = (e - s).toInt()
                SlicedAudioWindow(FloatArray(len) { 0.1f }, len, s, e, isComplete = true, truncatedAtEof = false)
            }
        )
        val loader = PendingAudioRangeLoader(port, maxWindowSamples = 16_000 * 30)

        // 120 分钟整段直调必须被拒绝，且不得触发任何解码
        val tooBig = loader.loadRangeAudio("s1", range(0, 7_200))
        assertTrue(tooBig is LoadedRangeAudio.Unavailable)
        assertTrue((tooBig as LoadedRangeAudio.Unavailable).reason.startsWith("WINDOW_EXCEEDS_MAX_BOUND:"))
        assertEquals(0, decodeCalls)

        // 超过 Int.MAX_VALUE 同样安全拒绝
        val extreme = range(0, 1).copy(startSample = 0L, endSample = Int.MAX_VALUE.toLong() + 10_000L)
        val extRes = loader.loadRangeAudio("s1", extreme)
        assertTrue(extRes is LoadedRangeAudio.Unavailable)
        assertEquals(0, decodeCalls)

        // 120 分钟按 15 s 有界窗口顺序扫描（逻辑段表，不分配 460 MB PCM），仅第 60 分钟存在已知丢音
        val segList = (0 until 3_600).map { i -> seg(i, i * 2, (i + 1) * 2) }
        val segPort = FakePort(
            segments = segList,
            existingFiles = segList.map { it.filePath }.toMutableSet(),
            lossGaps = listOf(SampleSpan(3_600L * 16_000L, 3_602L * 16_000L, PendingAudioReasons.ENCODE_QUEUE_DROP)),
            decodeFn = { _, s, e ->
                decodeCalls++
                maxDecodeSamples = maxOf(maxDecodeSamples, e - s)
                val len = (e - s).toInt()
                SlicedAudioWindow(FloatArray(len) { 0.2f }, len, s, e, isComplete = true, truncatedAtEof = false)
            }
        )
        val boundedLoader = PendingAudioRangeLoader(segPort, maxWindowSamples = 16_000 * 15)
        var readyCount = 0
        var partialCount = 0
        for (sec in 0 until 7_200 step 15) {
            val res = boundedLoader.loadRangeAudio("s1", range(sec, sec + 15))
            when (res) {
                is LoadedRangeAudio.Ready -> readyCount++
                is LoadedRangeAudio.Partial -> partialCount++
                else -> error("unexpected load result at sec=$sec: $res")
            }
        }
        assertEquals(479, readyCount)
        assertEquals(1, partialCount)
        assertTrue("单次分段解码上限应 <= 2s，实际=$maxDecodeSamples", maxDecodeSamples <= 32_000L)
    }

    @Test
    fun `remains compatible with FINALIZED_ESTIMATED segments without dropping catch-up`() = runBlocking {
        val port = FakePort(
            session = SessionEntity(
                "s1", "DAILY", "MIC", "t", 1_000L,
                endedAt = 20_000L, durationMs = 4_000L, audioPath = "/main.m4a",
                recoveryState = RecoveryStates.RECOVERED_PARTIAL
            ),
            segments = listOf(
                seg(0, 0, 2).copy(state = AudioSegmentStates.FINALIZED_ESTIMATED),
                seg(1, 2, 4).copy(state = AudioSegmentStates.FINALIZED_ESTIMATED)
            ),
            existingFiles = mutableSetOf("/seg_0.m4a", "/seg_1.m4a")
        )
        val res = PendingAudioRangeLoader(port).loadRangeAudio("s1", range(0, 4))
        assertTrue("FINALIZED_ESTIMATED 不得被静默丢弃，实际=$res", res is LoadedRangeAudio.Ready)
        assertEquals(4 * 16_000, (res as LoadedRangeAudio.Ready).samples.size)
    }
}
