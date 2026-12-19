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
        override fun readExactRingBuffer(startSample: Long, endSample: Long): FloatArray? = null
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
}
