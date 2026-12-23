package com.dkapp.data

import com.dkapp.audio.M4aTimingTrailer
import com.dkapp.audio.SegmentPcmJournalWriter
import com.dkapp.audio.WavAudioLoader
import com.dkapp.data.db.AudioSegmentEntity
import com.dkapp.data.db.AudioSegmentStates
import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.PendingFileDeletionEntity
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.RecoveryStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SessionModes
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.export.SessionExportFormat
import com.dkapp.data.export.SessionExporter
import com.dkapp.data.repo.DefaultFileOps
import com.dkapp.data.repo.FileOps
import com.dkapp.data.repo.M4aMergeSegment
import com.dkapp.data.repo.M4aProbeAndMuxer
import com.dkapp.data.repo.M4aProbeResult
import com.dkapp.data.repo.M4aRebuildResult
import com.dkapp.data.repo.RecoveryStatus
import com.dkapp.data.repo.SegmentTimelinePlanner
import com.dkapp.data.repo.SessionStorageCoordinator
import com.dkapp.data.repo.SessionStorageStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.zip.ZipFile

class ForceStopRecoveryAndSrtAlignmentTest {

    private fun resolveBenchmarkFixture(fileName: String): File {
        val candidates = listOf(
            File("../feature-benchmark/src/main/assets/benchmark/$fileName"),
            File("feature-benchmark/src/main/assets/benchmark/$fileName")
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Missing project fixture feature-benchmark/src/main/assets/benchmark/$fileName")
    }

    private fun loadRealDanishSamples(): FloatArray =
        resolveBenchmarkFixture("sample_da_speech.wav").inputStream().use {
            WavAudioLoader.decodeWavStream(it).samples
        }

    private fun loadRealM4aBytes(): ByteArray =
        resolveBenchmarkFixture("sample_r2t2_zh_en.m4a").readBytes()

    private fun writeTaggedRealM4a(
        file: File,
        realMp4: ByteArray,
        validSamples: Long,
        segmentIndex: Int? = null,
        segmentStartSample: Long? = null,
        isMainFile: Boolean = false
    ): M4aTimingTrailer {
        file.parentFile?.mkdirs()
        file.writeBytes(realMp4)
        val frames = (validSamples + 1023L) / 1024L
        val tail = (frames * 1024L - validSamples).toInt()
        val trailer = M4aTimingTrailer(
            sampleRate = 16_000,
            validSampleCount = validSamples,
            primingSamples = 2048,
            tailPaddingSamples = tail,
            encodedPacketCount = (frames + 2L).toInt(),
            segmentIndex = segmentIndex,
            segmentStartSample = segmentStartSample,
            isMainFile = isMainFile
        )
        RandomAccessFile(file, "rw").use { raf ->
            M4aTimingTrailer.appendToOpenRaf(raf, trailer)
        }
        return trailer
    }

    private class InMemoryStorageStore(
        override val filesRoot: File,
        override val fileOps: FileOps = DefaultFileOps
    ) : SessionStorageStore {
        override val storageMutex = Mutex()
        override val activeSessionIdsProvider: () -> Set<String> = { emptySet() }

        val sessions = linkedMapOf<String, SessionEntity>()
        val utterances = mutableListOf<UtteranceEntity>()
        val segments = linkedMapOf<String, AudioSegmentEntity>()
        val ranges = linkedMapOf<String, PendingAudioRangeEntity>()
        val deletions = linkedMapOf<String, PendingFileDeletionEntity>()
        var failNextRecoverTx = false

        override suspend fun getSession(sessionId: String): SessionEntity? = sessions[sessionId]
        override suspend fun listUtterances(sessionId: String): List<UtteranceEntity> =
            utterances.filter { it.sessionId == sessionId }
        override suspend fun findExpiredUnstarredDailySessions(cutoffMs: Long): List<SessionEntity> = emptyList()
        override suspend fun findOrphanOrRecoveringSessions(): List<SessionEntity> =
            sessions.values.filter { it.endedAt == null || it.recoveryState == RecoveryStates.PENDING_RECOVERY }
        override suspend fun listAudioSegments(sessionId: String): List<AudioSegmentEntity> =
            segments.values.filter { it.sessionId == sessionId }
        override suspend fun upsertAudioSegment(segment: AudioSegmentEntity) { segments[segment.id] = segment }
        override suspend fun updateAudioSegmentState(id: String, state: String) {
            segments[id]?.let { segments[id] = it.copy(state = state) }
        }
        override suspend fun listPendingAudioRanges(sessionId: String): List<PendingAudioRangeEntity> =
            ranges.values.filter { it.sessionId == sessionId }
        override suspend fun insertPendingAudioRangeIgnore(range: PendingAudioRangeEntity): Boolean =
            if (range.id in ranges) false else { ranges[range.id] = range; true }
        override suspend fun listPendingDeletions(): List<PendingFileDeletionEntity> = deletions.values.toList()
        override suspend fun listPendingDeletionsForSession(sessionId: String): List<PendingFileDeletionEntity> =
            deletions.values.filter { it.sessionId == sessionId }
        override suspend fun upsertPendingDeletion(entry: PendingFileDeletionEntity) { deletions[entry.id] = entry }
        override suspend fun recordPendingDeletionFailure(id: String, retryCount: Int, lastError: String?) {
            deletions[id]?.let { deletions[id] = it.copy(retryCount = retryCount, lastError = lastError) }
        }
        override suspend fun deletePendingDeletionById(id: String) { deletions.remove(id) }
        override suspend fun deletePendingDeletionsForSession(sessionId: String) {
            deletions.entries.removeAll { it.value.sessionId == sessionId }
        }
        override suspend fun updateRecoveryState(sessionId: String, state: String) {
            sessions[sessionId]?.let { sessions[sessionId] = it.copy(recoveryState = state) }
        }
        override suspend fun updateDeleteState(sessionId: String, state: String) {
            sessions[sessionId]?.let { sessions[sessionId] = it.copy(deleteState = state) }
        }
        override suspend fun markSessionRecovered(sessionId: String, endedAt: Long, durationMs: Long, audioPath: String?) {
            sessions[sessionId]?.let {
                sessions[sessionId] = it.copy(endedAt = endedAt, durationMs = durationMs, audioPath = audioPath, isRecovered = true, recoveryState = RecoveryStates.RECOVERED)
            }
        }
        override suspend fun markSessionRecoveredWithState(
            sessionId: String,
            endedAt: Long,
            durationMs: Long,
            audioPath: String?,
            recoveryState: String,
            isRecovered: Int
        ) {
            sessions[sessionId]?.let {
                sessions[sessionId] = it.copy(endedAt = endedAt, durationMs = durationMs, audioPath = audioPath, recoveryState = recoveryState, isRecovered = isRecovered != 0)
            }
        }
        override suspend fun clearSessionAudioPath(sessionId: String) {
            sessions[sessionId]?.let { sessions[sessionId] = it.copy(audioPath = null) }
        }
        override suspend fun deleteSessionRow(sessionId: String) { sessions.remove(sessionId) }
        override suspend fun updatePendingCatchUpCount(sessionId: String, count: Int) {
            sessions[sessionId]?.let { sessions[sessionId] = it.copy(pendingCatchUpCount = count) }
        }
        override suspend fun <T> runInTransaction(block: suspend () -> T): T {
            if (failNextRecoverTx) {
                failNextRecoverTx = false
                throw IllegalStateException("simulated db commit failure")
            }
            return block()
        }
    }

    /**
     * 纯 JVM 文件系统与恢复状态机测试桩（基于真实样本文件字节，非真机 MediaCodec/MediaExtractor 播放或编码证据）。
     */
    private fun jvmStubMuxer(
        realMp4: ByteArray,
        lastMergedInputs: MutableList<List<M4aMergeSegment>> = mutableListOf(),
        rebuiltCalls: MutableList<Pair<Int, Long>> = mutableListOf()
    ) = object : M4aProbeAndMuxer {
        override fun probe(file: File): M4aProbeResult {
            val trailer = M4aTimingTrailer.readVerified(file)
            if (trailer != null) {
                return M4aProbeResult(valid = true, durationMs = trailer.logicalDurationMs + 176L, seekable = true, coverageVerified = false)
            }
            return if (file.exists() && file.name.endsWith(".m4a") && file.length() >= realMp4.size.toLong()) {
                M4aProbeResult(valid = true, durationMs = 2_000L, seekable = true, coverageVerified = false)
            } else {
                M4aProbeResult(valid = false, error = "truncated/no moov")
            }
        }

        override fun mergeSegments(segments: List<File>, outputTmp: File): M4aProbeResult {
            outputTmp.parentFile?.mkdirs()
            writeTaggedRealM4a(outputTmp, realMp4, validSamples = 32_000L * segments.size, isMainFile = true)
            return M4aProbeResult(valid = true, durationMs = 2_000L * segments.size, seekable = true, coverageVerified = false)
        }

        override fun mergeSegmentsTimeline(segments: List<M4aMergeSegment>, outputTmp: File): M4aProbeResult {
            lastMergedInputs += segments
            if (segments.any { !it.sampleRangeKnown }) {
                return M4aProbeResult(valid = false, error = "混合已知与估算时间线分段，拒绝强行合并")
            }
            val totalSamples = segments.maxOf { it.endSample }
            outputTmp.parentFile?.mkdirs()
            writeTaggedRealM4a(outputTmp, realMp4, validSamples = totalSamples, isMainFile = true)
            return M4aProbeResult(valid = true, durationMs = (totalSamples * 1_000L) / 16_000L + 176L, seekable = true, coverageVerified = false)
        }

        override fun rebuildSegmentFromPcm16(
            pcm16Bytes: ByteArray,
            outputTmp: File,
            sampleRate: Int,
            bitRate: Int,
            segmentIndex: Int,
            segmentStartSample: Long
        ): M4aRebuildResult {
            rebuiltCalls += segmentIndex to segmentStartSample
            val validSamples = pcm16Bytes.size / 2L
            val trailer = writeTaggedRealM4a(outputTmp, realMp4, validSamples, segmentIndex, segmentStartSample, isMainFile = false)
            return M4aRebuildResult(valid = true, durationMs = trailer.logicalDurationMs + 176L, seekable = true, trailer = trailer)
        }
    }

    @Test
    fun `invalid part remnant is retained on FAILED and never enters zip`() = runBlocking {
        val realMp4 = loadRealM4aBytes()
        val root = Files.createTempDirectory("dkapp_retain_part").toFile()
        try {
            val sid = "sess_part_fail"
            val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }
            // 取真实样本截断片段模拟无 moov 的未封口 .part 残片
            val truncatedPart = realMp4.copyOf(minOf(realMp4.size / 3, 256).coerceAtLeast(1))
            val unknownPart = File(segDir, "seg_000000.m4a.part").apply { writeBytes(truncatedPart) }
            val store = InMemoryStorageStore(root)
            val session = SessionEntity(sid, SessionModes.DAILY, "MIC", "残片保留", 1_000L, audioPath = File(root, "recordings/rec.m4a").absolutePath)
            store.sessions[sid] = session
            val outcome = SessionStorageCoordinator(store, jvmStubMuxer(realMp4)).recoverSession(sid)!!
            assertEquals(RecoveryStatus.FAILED, outcome.status)
            assertTrue("FAILED 时严禁删除 .part 残片", unknownPart.exists())

            val zipRes = SessionExporter.exportToDirWithResult(
                exportDir = File(root, "exports"),
                filesDir = root,
                format = SessionExportFormat.ZIP,
                session = store.sessions[sid]!!,
                utterances = emptyList(),
                speakers = emptyList(),
                pinnedEntities = emptyList()
            )
            ZipFile(zipRes.file).use { zf ->
                assertTrue(zf.entries().toList().none { it.name.contains(".part") || it.name.contains(".pcm.wal") })
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `recovers exact metadata for sealed part, journal rebuild, and renamed untracked segments without losing main`() = runBlocking {
        val samples = loadRealDanishSamples()
        val realMp4 = loadRealM4aBytes()
        val root = Files.createTempDirectory("dkapp_exact_recovery").toFile()
        try {
            val sid = "sess_exact"
            val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }
            val mainFile = File(root, "recordings/rec_exact.m4a")

            // 段 0：已落库（仅第一段已落库场景）
            val seg0 = File(segDir, "seg_000000.m4a")
            writeTaggedRealM4a(seg0, realMp4, validSamples = 32_000L, segmentIndex = 0, segmentStartSample = 0L)
            // 段 1：已 rename 但 DB 未写（带合法尾 box 精确元数据，避免与段 0 混成 known+estimated）
            val seg1 = File(segDir, "seg_000001.m4a")
            writeTaggedRealM4a(seg1, realMp4, validSamples = 32_000L, segmentIndex = 1, segmentStartSample = 32_000L)
            // 段 2：已封口未 rename 的可信 .part
            val seg2Part = File(segDir, "seg_000002.m4a.part")
            writeTaggedRealM4a(seg2Part, realMp4, validSamples = 32_000L, segmentIndex = 2, segmentStartSample = 64_000L)
            // 段 3：真实样本截断的无 moov 残片 + 有效私有 PCM 日志（取项目真实 sample_da_speech.wav）
            val truncatedPart3 = realMp4.copyOf(minOf(realMp4.size / 4, 192).coerceAtLeast(1))
            val badPart3 = File(segDir, "seg_000003.m4a.part").apply { writeBytes(truncatedPart3) }
            val prefixLen = minOf(samples.size, 16_000)
            val wal3 = File(segDir, "seg_000003.pcm.wal")
            SegmentPcmJournalWriter(wal3, segmentIndex = 3, sampleRate = 16_000).use { w ->
                w.appendFloatSamples(96_000L, samples.copyOfRange(0, prefixLen))
            }

            val store = InMemoryStorageStore(root)
            store.sessions[sid] = SessionEntity(sid, SessionModes.MEETING, "MIC", "强停恢复", 1_000L, audioPath = mainFile.absolutePath)
            store.segments["seg_${sid}_0"] = AudioSegmentEntity(
                "seg_${sid}_0", sid, 0, seg0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1L
            )

            val mergedCalls = mutableListOf<List<M4aMergeSegment>>()
            val rebuiltCalls = mutableListOf<Pair<Int, Long>>()
            val coordinator = SessionStorageCoordinator(store, jvmStubMuxer(realMp4, mergedCalls, rebuiltCalls))

            // DB 提交失败时保留日志与已发布原段供重试
            store.failNextRecoverTx = true
            val firstAttempt = coordinator.recoverSession(sid)!!
            assertEquals(RecoveryStatus.PENDING_RECOVERY, firstAttempt.status)
            assertTrue("DB 提交失败后须保留私有日志", wal3.exists())
            assertTrue("未知/无 moov .part 须保留", badPart3.exists())
            assertTrue("段 2 应已无覆盖原子发布", File(segDir, "seg_000002.m4a").exists())
            assertTrue("段 3 应已从日志重建", File(segDir, "seg_000003.m4a").exists())

            // 重试恢复：既有 seg_000003.m4a 仅时间相同不能证明与现存 wal3 内容一致，故保留 wal3 且不重复重建
            val secondAttempt = coordinator.recoverSession(sid)!!
            assertEquals(RecoveryStatus.PARTIAL, secondAttempt.status)
            assertEquals(RecoveryStates.RECOVERED_PARTIAL, store.sessions[sid]!!.recoveryState)
            assertTrue(mainFile.exists())
            assertTrue("既有 final 仅时间相同不能销毁现存 wal", wal3.exists())
            assertTrue("PCM_JOURNAL_CONFLICTS_WITH_FINAL:3" in secondAttempt.anomalies)
            assertTrue("未知/无 moov .part 仍保留", badPart3.exists())
            assertEquals(1, rebuiltCalls.size)
            assertEquals(3 to 96_000L, rebuiltCalls.single())

            val merged = mergedCalls.last()
            assertEquals(4, merged.size)
            assertTrue("全部 4 段均应保持精确采样范围而非估算", merged.all { it.sampleRangeKnown })
            assertEquals(96_000L + prefixLen.toLong(), merged.last().endSample)
            assertEquals(AudioSegmentStates.FINALIZED, store.segments["seg_${sid}_1"]?.state)
            assertEquals(AudioSegmentStates.FINALIZED, store.segments["seg_${sid}_2"]?.state)
            assertEquals(AudioSegmentStates.FINALIZED, store.segments["seg_${sid}_3"]?.state)

            // 再次恢复：幂等，不覆盖既有主文件、不重复重建、不删除冲突 wal
            val thirdAttempt = coordinator.recoverSession(sid)!!
            assertTrue(thirdAttempt.reusedExistingAudio)
            assertEquals(RecoveryStatus.PARTIAL, thirdAttempt.status)
            assertEquals(1, rebuiltCalls.size)
            assertTrue(wal3.exists())
            assertTrue(badPart3.exists())

            // 首轮直接提交成功的新会话：本轮亲自重建且无尾损坏的私有 wal 会在提交后清理
            val sidClean = "sess_clean_commit"
            val cleanSegDir = File(root, "sessions/$sidClean/segments").apply { mkdirs() }
            val cleanWal = File(cleanSegDir, "seg_000000.pcm.wal")
            SegmentPcmJournalWriter(cleanWal, segmentIndex = 0, sampleRate = 16_000).use { w ->
                w.appendFloatSamples(0L, samples.copyOfRange(0, prefixLen))
            }
            store.sessions[sidClean] = SessionEntity(
                sidClean, SessionModes.DAILY, "MIC", "首轮重建清理", 1_000L,
                audioPath = File(root, "recordings/rec_clean.m4a").absolutePath
            )
            val cleanOut = coordinator.recoverSession(sidClean)!!
            assertEquals(RecoveryStatus.PARTIAL, cleanOut.status)
            assertTrue(File(cleanSegDir, "seg_000000.m4a").exists())
            assertFalse("本轮重建并提交成功后应释放对应私有 wal", cleanWal.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `blocks loss gap and db conflicts and rejects unreasonable huge start samples without overflow`() = runBlocking {
        val samples = loadRealDanishSamples()
        val realMp4 = loadRealM4aBytes()
        val prefixLen = minOf(samples.size, 8_000)
        val root = Files.createTempDirectory("dkapp_guard_conflicts").toFile()
        try {
            val sid = "sess_conflicts"
            val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }
            val store = InMemoryStorageStore(root)
            val mainFile = File(root, "recordings/rec_conflicts.m4a")
            store.sessions[sid] = SessionEntity(sid, SessionModes.MEETING, "MIC", "冲突与越界", 1_000L, audioPath = mainFile.absolutePath)

            // 1. 已提交 seg_000000 [0, 32000) + 已知丢失区间 [32000, 64000)
            val seg0 = File(segDir, "seg_000000.m4a")
            writeTaggedRealM4a(seg0, realMp4, 32_000L, segmentIndex = 0, segmentStartSample = 0L)
            store.segments["seg0"] = AudioSegmentEntity(
                "seg0", sid, 0, seg0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1L
            )
            store.ranges["gap1"] = PendingAudioRangeEntity(
                "gap1", sid, 1, 32_000L, 64_000L, 2_000L, 4_000L,
                null, null, null, PendingAudioReasons.SEGMENT_ABORT,
                ProcessingStates.BLANK_OR_FAILED, "RECORDING_GAP_DETECTED", 1L, 1L
            )

            // 重叠已知丢失区间的 .wal 必须保留且不得重建
            val walGap = File(segDir, "seg_000001.pcm.wal")
            SegmentPcmJournalWriter(walGap, segmentIndex = 1, sampleRate = 16_000).use { w ->
                w.appendFloatSamples(32_000L, samples.copyOfRange(0, prefixLen))
            }
            // 与已提交 seg_000000 区间重叠的 .part 必须保留且不得发布
            val partOverlap = File(segDir, "seg_000002.m4a.part")
            writeTaggedRealM4a(partOverlap, realMp4, 16_000L, segmentIndex = 2, segmentStartSample = 16_000L)
            // 极大起点 .wal 与极大文件名序号未标记 .m4a 均不得导致巨量填充或 Long 溢出
            val hugeStart = 16_000L * 3600L * 48L
            val walHuge = File(segDir, "seg_000003.pcm.wal")
            SegmentPcmJournalWriter(walHuge, segmentIndex = 3, sampleRate = 16_000).use { w ->
                w.appendFloatSamples(hugeStart, samples.copyOfRange(0, prefixLen))
            }
            val segHugeIdx = File(segDir, "seg_999999999.m4a").apply { writeBytes(realMp4) }

            val mergedCalls = mutableListOf<List<M4aMergeSegment>>()
            val rebuiltCalls = mutableListOf<Pair<Int, Long>>()
            val outcome = SessionStorageCoordinator(store, jvmStubMuxer(realMp4, mergedCalls, rebuiltCalls)).recoverSession(sid)!!
            assertEquals(RecoveryStatus.PARTIAL, outcome.status)
            assertTrue("PCM_JOURNAL_CONFLICTS_WITH_LOSS_GAP:1" in outcome.anomalies)
            assertTrue("SEGMENT_RANGE_CONFLICTS_WITH_DB:2" in outcome.anomalies)
            assertTrue("PCM_JOURNAL_UNREASONABLE_RANGE:3" in outcome.anomalies)
            assertTrue("SEGMENT_UNREASONABLE_RANGE:seg_999999999.m4a" in outcome.anomalies)
            assertTrue(walGap.exists())
            assertTrue(partOverlap.exists())
            assertTrue(walHuge.exists())
            assertTrue(segHugeIdx.exists())
            assertTrue(rebuiltCalls.isEmpty())
            assertEquals(1, mergedCalls.single().size)
            assertEquals(0L to 32_000L, mergedCalls.single().single().let { it.startSample to it.endSample })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `refuses symlinked segments dir and never overwrites conflicting final segment`() = runBlocking {
        val samples = loadRealDanishSamples()
        val realMp4 = loadRealM4aBytes()
        val root = Files.createTempDirectory("dkapp_safe_recovery").toFile()
        try {
            val otherDir = File(root, "sessions/other/segments").apply { mkdirs() }
            val otherWal = File(otherDir, "seg_000000.pcm.wal")
            SegmentPcmJournalWriter(otherWal, segmentIndex = 0, sampleRate = 16_000).use { w ->
                w.appendFloatSamples(0L, samples.copyOfRange(0, minOf(samples.size, 2_048)))
            }
            val sidLink = "sess_symlink"
            File(root, "sessions/$sidLink").mkdirs()
            val linkCreated = runCatching {
                Files.createSymbolicLink(File(root, "sessions/$sidLink/segments").toPath(), otherDir.toPath())
                true
            }.getOrDefault(false)
            if (linkCreated) {
                val store = InMemoryStorageStore(root)
                store.sessions[sidLink] = SessionEntity(sidLink, SessionModes.DAILY, "MIC", "链接测试", 1_000L)
                val out = SessionStorageCoordinator(store, jvmStubMuxer(realMp4)).recoverSession(sidLink)!!
                assertTrue("UNSAFE_SEGMENTS_DIR_SKIPPED" in out.anomalies)
                assertTrue(otherWal.exists())
            }

            // 冲突场景：seg_000000.m4a 已存在，seg_000000.m4a.part 不得覆盖
            val sidConflict = "sess_conflict"
            val segDir = File(root, "sessions/$sidConflict/segments").apply { mkdirs() }
            val existingFinal = File(segDir, "seg_000000.m4a")
            writeTaggedRealM4a(existingFinal, realMp4, 32_000L, segmentIndex = 0, segmentStartSample = 0L)
            val originalBytes = existingFinal.readBytes()
            val conflictPart = File(segDir, "seg_000000.m4a.part")
            writeTaggedRealM4a(conflictPart, realMp4, 16_000L, segmentIndex = 0, segmentStartSample = 0L)

            val store = InMemoryStorageStore(root)
            store.sessions[sidConflict] = SessionEntity(sidConflict, SessionModes.DAILY, "MIC", "冲突测试", 1_000L)
            val out = SessionStorageCoordinator(store, jvmStubMuxer(realMp4)).recoverSession(sidConflict)!!
            assertTrue("PART_CONFLICTS_WITH_FINAL:0" in out.anomalies)
            assertArrayEquals(originalBytes, existingFinal.readBytes())
            assertTrue(conflictPart.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `zip srt shifts to media time only when paired with tagged main audio while standalone srt keeps capture time`() {
        val realMp4 = loadRealM4aBytes()
        val root = Files.createTempDirectory("dkapp_srt_align").toFile()
        try {
            val taggedMain = File(root, "recordings/tagged.m4a")
            writeTaggedRealM4a(taggedMain, realMp4, validSamples = 32_000L, isMainFile = true)
            val unmarkedMain = File(root, "recordings/unmarked.m4a").apply {
                parentFile?.mkdirs()
                writeBytes(realMp4)
            }
            val utts = listOf(
                UtteranceEntity(
                    id = "u1",
                    sessionId = "s_srt",
                    seqIndex = 1,
                    startMs = 1_000L,
                    endMs = 2_000L,
                    danishRaw = "Hej med dig",
                    danishCorrected = "Hej med dig",
                    chineseTranslation = "你好"
                )
            )
            val baseSession = SessionEntity("s_srt", SessionModes.DAILY, "MIC", "对齐测试", 1_765_000_000_000L, durationMs = 2_000L)

            // 1. 独立 SRT 保持采集时间
            val standalone = SessionExporter.exportToDirWithResult(
                exportDir = File(root, "exports"),
                filesDir = root,
                format = SessionExportFormat.SRT,
                session = baseSession.copy(audioPath = taggedMain.absolutePath),
                utterances = utts,
                speakers = emptyList(),
                pinnedEntities = emptyList()
            )
            assertTrue(standalone.file.readText(Charsets.UTF_8).contains("00:00:01,000 --> 00:00:02,000"))

            // 2. 配对有标记主文件的 ZIP transcript.srt 转媒体时间 (+128ms)
            val taggedZip = SessionExporter.exportToDirWithResult(
                exportDir = File(root, "exports"),
                filesDir = root,
                format = SessionExportFormat.ZIP,
                session = baseSession.copy(audioPath = taggedMain.absolutePath),
                utterances = utts,
                speakers = emptyList(),
                pinnedEntities = emptyList()
            )
            ZipFile(taggedZip.file).use { zf ->
                val srt = zf.getInputStream(zf.getEntry("transcript.srt")).readBytes().toString(Charsets.UTF_8)
                assertTrue(srt.contains("00:00:01,128 --> 00:00:02,128"))
            }

            // 3. 配对无标记旧主文件的 ZIP 保持采集时间
            val unmarkedZip = SessionExporter.exportToDirWithResult(
                exportDir = File(root, "exports"),
                filesDir = root,
                format = SessionExportFormat.ZIP,
                session = baseSession.copy(audioPath = unmarkedMain.absolutePath),
                utterances = utts,
                speakers = emptyList(),
                pinnedEntities = emptyList()
            )
            ZipFile(unmarkedZip.file).use { zf ->
                val srt = zf.getInputStream(zf.getEntry("transcript.srt")).readBytes().toString(Charsets.UTF_8)
                assertTrue(srt.contains("00:00:01,000 --> 00:00:02,000"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `untracked finalized with invalid or conflicting trailer never falls back to estimated and retains files`() = runBlocking {
        val samples = loadRealDanishSamples()
        val realMp4 = loadRealM4aBytes()
        val overlapLen = minOf(samples.size, 16_000)
        assertTrue(overlapLen >= 1_024)
        val root = Files.createTempDirectory("dkapp_trailer_reject").toFile()
        try {
            val sid = "sess_trailer_reject"
            val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }
            val store = InMemoryStorageStore(root)
            val mainFile = File(root, "recordings/rec_trailer_reject.m4a")
            store.sessions[sid] = SessionEntity(sid, SessionModes.MEETING, "MIC", "尾标记冲突负例", 1_000L, audioPath = mainFile.absolutePath)

            // 已提交 seg_000000 [0, 32000) 与已知真实丢失区间 [32000, 64000)
            val seg0 = File(segDir, "seg_000000.m4a")
            writeTaggedRealM4a(seg0, realMp4, 32_000L, segmentIndex = 0, segmentStartSample = 0L)
            store.segments["seg0"] = AudioSegmentEntity(
                "seg0", sid, 0, seg0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1L
            )
            store.ranges["gap_real"] = PendingAudioRangeEntity(
                "gap_real", sid, 1, 32_000L, 64_000L, 2_000L, 4_000L,
                null, null, null, PendingAudioReasons.SEGMENT_ABORT,
                ProcessingStates.BLANK_OR_FAILED, "RECORDING_GAP_DETECTED", 1L, 1L
            )

            // 1. 段号不符（文件名 1，trailer 9）
            val segWrongIdx = File(segDir, "seg_000001.m4a")
            writeTaggedRealM4a(segWrongIdx, realMp4, 16_000L, segmentIndex = 9, segmentStartSample = 64_000L)
            // 2. 误标 isMainFile=true（不含 segment 元数据，符合 encode 约束）
            val segIsMain = File(segDir, "seg_000002.m4a")
            writeTaggedRealM4a(segIsMain, realMp4, 16_000L, segmentIndex = null, segmentStartSample = null, isMainFile = true)
            // 3. 范围重叠已提交 seg_000000 且附带同名 .wal
            val segOverlap = File(segDir, "seg_000003.m4a")
            writeTaggedRealM4a(segOverlap, realMp4, overlapLen.toLong(), segmentIndex = 3, segmentStartSample = 16_000L)
            val walOverlap = File(segDir, "seg_000003.pcm.wal")
            SegmentPcmJournalWriter(walOverlap, segmentIndex = 3, sampleRate = 16_000).use { w ->
                w.appendFloatSamples(16_000L, samples.copyOfRange(0, overlapLen))
            }
            // 4. 缺少精确起点且无 matching .wal
            val segMissingStart = File(segDir, "seg_000004.m4a")
            writeTaggedRealM4a(segMissingStart, realMp4, 16_000L, segmentIndex = 4, segmentStartSample = null)
            // 5. 与已知真实丢失区间 [32000, 64000) 重叠
            val segGapConflict = File(segDir, "seg_000005.m4a")
            writeTaggedRealM4a(segGapConflict, realMp4, 16_000L, segmentIndex = 5, segmentStartSample = 32_000L)

            val mergedCalls = mutableListOf<List<M4aMergeSegment>>()
            val rebuiltCalls = mutableListOf<Pair<Int, Long>>()
            val out = SessionStorageCoordinator(store, jvmStubMuxer(realMp4, mergedCalls, rebuiltCalls)).recoverSession(sid)!!
            assertEquals(RecoveryStatus.PARTIAL, out.status)
            assertTrue("SEGMENT_TRAILER_MISMATCH:seg_000001.m4a" in out.anomalies)
            assertTrue("SEGMENT_TRAILER_MISMATCH:seg_000002.m4a" in out.anomalies)
            assertTrue("SEGMENT_RANGE_CONFLICTS_WITH_DB:3" in out.anomalies)
            assertTrue("PCM_JOURNAL_CONFLICTS_WITH_FINAL:3" in out.anomalies)
            assertTrue("SEGMENT_MISSING_EXACT_RANGE:seg_000004.m4a" in out.anomalies)
            assertTrue("SEGMENT_CONFLICTS_WITH_LOSS_GAP:5" in out.anomalies)

            assertEquals(setOf("seg0"), store.segments.keys)
            assertTrue(store.segments.values.none { it.state == AudioSegmentStates.FINALIZED_ESTIMATED })
            assertTrue(rebuiltCalls.isEmpty())
            assertEquals(1, mergedCalls.single().size)
            assertEquals(0L to 32_000L, mergedCalls.single().single().let { it.startSample to it.endSample })
            for (kept in listOf(segWrongIdx, segIsMain, segOverlap, walOverlap, segMissingStart, segGapConflict)) {
                assertTrue("冲突或异常文件必须保留: ${kept.name}", kept.exists())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `resolveVerifiedMergePcmSlice validates tagged trailer strictly and keeps unmarked legacy fallback`() {
        val trailer = M4aTimingTrailer(
            sampleRate = 16_000,
            validSampleCount = 32_000L,
            primingSamples = 2048,
            tailPaddingSamples = 768,
            encodedPacketCount = 34,
            segmentIndex = 1,
            segmentStartSample = 32_000L,
            isMainFile = false
        )
        assertEquals(
            SegmentTimelinePlanner.VerifiedPcmSlice(startOffset = 2048, length = 32_000),
            SegmentTimelinePlanner.resolveVerifiedMergePcmSlice(
                trailer = trailer,
                decodedSampleCount = 34_816,
                exactSampleCount = 32_000L,
                expectedStartSample = 32_000L,
                rawPacketCount = 34,
                encoderDelaySamples = 0
            )
        )
        // 拒绝主文件标记、样本数/起点/包数/延迟/解码总样本不一致
        assertNull(SegmentTimelinePlanner.resolveVerifiedMergePcmSlice(trailer.copy(isMainFile = true), 34_816, 32_000L, 32_000L, 34))
        assertNull(SegmentTimelinePlanner.resolveVerifiedMergePcmSlice(trailer, 34_816, 31_000L, 32_000L, 34))
        assertNull(SegmentTimelinePlanner.resolveVerifiedMergePcmSlice(trailer, 34_816, 32_000L, 64_000L, 34))
        assertNull(SegmentTimelinePlanner.resolveVerifiedMergePcmSlice(trailer, 34_816, 32_000L, 32_000L, 33))
        assertNull(SegmentTimelinePlanner.resolveVerifiedMergePcmSlice(trailer, 34_816, 32_000L, 32_000L, 34, encoderDelaySamples = 1024))
        assertNull(SegmentTimelinePlanner.resolveVerifiedMergePcmSlice(trailer, 33_792, 32_000L, 32_000L, 34))

        // 无标记旧分段保留原有 resolveVerifiedAacPcmSlice 兼容路径
        assertEquals(
            SegmentTimelinePlanner.resolveVerifiedAacPcmSlice(34_816, 32_000L, 34, 0),
            SegmentTimelinePlanner.resolveVerifiedMergePcmSlice(null, 34_816, 32_000L, 32_000L, 34, 0)
        )
    }

    @Test
    fun `existing playable shorter main is protected without overwrite or duration inflation when longer segments exist`() = runBlocking {
        val realMp4 = loadRealM4aBytes()
        val root = Files.createTempDirectory("dkapp_protect_short_main").toFile()
        try {
            val sid = "sess_short_main"
            val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }
            val mainFile = File(root, "recordings/rec_short_main.m4a")
            writeTaggedRealM4a(mainFile, realMp4, validSamples = 32_000L, isMainFile = true)
            val originalMainBytes = mainFile.readBytes()

            val seg0 = File(segDir, "seg_000000.m4a")
            writeTaggedRealM4a(seg0, realMp4, validSamples = 32_000L, segmentIndex = 0, segmentStartSample = 0L)
            val seg1 = File(segDir, "seg_000001.m4a")
            writeTaggedRealM4a(seg1, realMp4, validSamples = 32_000L, segmentIndex = 1, segmentStartSample = 32_000L)

            val store = InMemoryStorageStore(root)
            store.sessions[sid] = SessionEntity(
                sid, SessionModes.MEETING, "MIC", "保护短旧主", 1_000L,
                durationMs = 2_000L,
                audioPath = mainFile.absolutePath
            )
            store.segments["seg_${sid}_0"] = AudioSegmentEntity(
                "seg_${sid}_0", sid, 0, seg0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1L
            )

            val mergedCalls = mutableListOf<List<M4aMergeSegment>>()
            val out = SessionStorageCoordinator(store, jvmStubMuxer(realMp4, mergedCalls)).recoverSession(sid)!!
            assertEquals(RecoveryStatus.PARTIAL, out.status)
            assertTrue(out.reusedExistingAudio)
            assertTrue("EXISTING_MAIN_SHORTER_THAN_SEGMENTS" in out.anomalies)
            assertTrue("严禁因补回更长分段而覆盖旧主文件", mergedCalls.isEmpty())
            assertArrayEquals(originalMainBytes, mainFile.readBytes())
            assertTrue("新补回原段必须保留", seg1.exists())
            assertEquals(AudioSegmentStates.FINALIZED, store.segments["seg_${sid}_1"]?.state)
            assertEquals("严禁虚报旧主时长", 2_000L, store.sessions[sid]!!.durationMs)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `tagged main without segments uses validSampleCount without phantom pending range or false COMPLETE`() = runBlocking {
        val realMp4 = loadRealM4aBytes()
        val root = Files.createTempDirectory("dkapp_tagged_main_only").toFile()
        try {
            val sid = "sess_main_only"
            val mainFile = File(root, "recordings/rec_main_only.m4a")
            // 对应平板实测场景：有效 85756 样本 / 5359ms，容器含前导与尾填充 5504ms
            writeTaggedRealM4a(mainFile, realMp4, validSamples = 85_756L, isMainFile = true)
            val store = InMemoryStorageStore(root)
            store.sessions[sid] = SessionEntity(
                sid, SessionModes.DAILY, "MIC", "仅主文件", 1_000L,
                durationMs = 5_504L,
                audioPath = mainFile.absolutePath
            )
            store.utterances += UtteranceEntity(
                id = "u_full",
                sessionId = sid,
                seqIndex = 0,
                startMs = 0L,
                endMs = 5_359L,
                danishRaw = "Hej verden",
                danishCorrected = "Hej verden",
                chineseTranslation = "你好世界",
                processingState = ProcessingStates.COMMITTED
            )
            val mainOnlyMuxer = object : M4aProbeAndMuxer {
                override fun probe(file: File): M4aProbeResult =
                    M4aProbeResult(valid = true, durationMs = 5_504L, seekable = true, coverageVerified = false)
                override fun mergeSegments(segments: List<File>, outputTmp: File): M4aProbeResult =
                    error("不应触发合并")
            }
            val out = SessionStorageCoordinator(store, mainOnlyMuxer).recoverSession(sid)!!
            assertTrue(out.reusedExistingAudio)
            assertEquals("覆盖未核实不得误报 COMPLETE", RecoveryStatus.PARTIAL, out.status)
            assertEquals(RecoveryStates.RECOVERED_PARTIAL, store.sessions[sid]!!.recoveryState)
            assertTrue("MERGED_COVERAGE_UNVERIFIED" in out.anomalies)
            assertNotNull(out.error)
            assertTrue("无已核验封口原段时错误文案应如实说明", out.error!!.contains("主文件有效覆盖未核实") && out.error!!.contains("无已核验封口原段"))
            assertFalse("仅覆盖未核实不应误报另有异常", out.error!!.contains("另有异常"))
            assertFalse("无已核验封口原段时不得误称保留封口原段", out.error!!.contains("与封口原段") || out.error!!.contains("已保留封口原段"))
            assertEquals("不得虚增至容器尾填充时长 5504ms", 5_359L, store.sessions[sid]!!.durationMs)
            assertEquals("不得因无原段或尾填充生成幽灵 PENDING_AUDIO", 0, out.pendingRangeCount)
            assertTrue(store.ranges.values.none { it.processingState == ProcessingStates.PENDING_AUDIO })
            assertTrue(store.ranges.values.none { it.endSample > 85_756L })
            assertTrue(store.ranges.values.none { it.failureReason == "RECORDING_GAP_DETECTED" })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `exporter rejects conflicting tagged segments excludes private wal part and updates notice text`() {
        val samples = loadRealDanishSamples()
        val realMp4 = loadRealM4aBytes()
        val root = Files.createTempDirectory("dkapp_export_trailer_filter").toFile()
        try {
            val sid = "sess_exp_filter"
            val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }
            val mainFile = File(root, "recordings/main.m4a")
            writeTaggedRealM4a(mainFile, realMp4, validSamples = 32_000L, isMainFile = true)

            // 兼容旧无标记原段 seg_000000.m4a；拒绝段号不符的 seg_000001.m4a、误标主文件的 seg_000002.m4a 及私有 .part/.wal
            File(segDir, "seg_000000.m4a").writeBytes(realMp4)
            writeTaggedRealM4a(File(segDir, "seg_000001.m4a"), realMp4, 16_000L, segmentIndex = 9, segmentStartSample = 32_000L)
            writeTaggedRealM4a(File(segDir, "seg_000002.m4a"), realMp4, 16_000L, segmentIndex = null, segmentStartSample = null, isMainFile = true)
            File(segDir, "seg_000003.m4a.part").writeBytes(realMp4.copyOf(minOf(realMp4.size / 3, 192).coerceAtLeast(1)))
            SegmentPcmJournalWriter(File(segDir, "seg_000004.pcm.wal"), segmentIndex = 4, sampleRate = 16_000).use { w ->
                w.appendFloatSamples(0L, samples.copyOfRange(0, minOf(samples.size, 2_048)))
            }

            val session = SessionEntity(sid, SessionModes.MEETING, "MIC", "导出过滤", 1_765_000_000_000L, durationMs = 2_000L, audioPath = mainFile.absolutePath)
            val utts = listOf(
                UtteranceEntity("u1", sid, 1, 1_000L, 2_000L, "Hej", "Hej", "你好")
            )
            val zipRes = SessionExporter.exportToDirWithResult(
                exportDir = File(root, "exports"),
                filesDir = root,
                format = SessionExportFormat.ZIP,
                session = session,
                utterances = utts,
                speakers = emptyList(),
                pinnedEntities = emptyList()
            )
            assertEquals(1, zipRes.audioSummary?.archivedSegmentCount)
            assertEquals(4, zipRes.audioSummary?.skippedInvalidSegmentCount)
            ZipFile(zipRes.file).use { zf ->
                val names = zf.entries().toList().map { it.name }.toSet()
                assertTrue("segments/seg_000000.m4a" in names)
                assertFalse("segments/seg_000001.m4a" in names)
                assertFalse("segments/seg_000002.m4a" in names)
                assertTrue(names.none { it.contains(".part") || it.contains(".pcm.wal") })
                val md = zf.getInputStream(zf.getEntry("transcript.md")).readBytes().toString(Charsets.UTF_8)
                assertFalse("不得保留过时的按分段时长截包文案", md.contains("按分段时长截包"))
                assertTrue(md.contains("+128 ms"))
                val statusJson = JSONObject(zf.getInputStream(zf.getEntry("audio_status.json")).readBytes().toString(Charsets.UTF_8))
                assertEquals(128L, statusJson.getLong("srtTimeOffsetMs"))
                assertEquals(0, statusJson.getJSONArray("knownGaps").length())
                assertFalse(statusJson.getString("riskNotice").contains("按分段时长截包"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `wal rebuild rejects missing trailer retains cross session wal and keeps PARTIAL on truncated wal`() = runBlocking {
        val samples = loadRealDanishSamples()
        val realMp4 = loadRealM4aBytes()
        val chunk = samples.copyOfRange(0, minOf(samples.size, 4_096))
        val root = Files.createTempDirectory("dkapp_wal_guards").toFile()
        try {
            val sid = "sess_wal_guard"
            val otherDir = File(root, "sessions/sess_other/segments").apply { mkdirs() }
            val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }

            // 1. 合法但重建时返回 null trailer 的 seg_000000.pcm.wal -> 拒绝发布并保留源
            val walNoTrailer = File(segDir, "seg_000000.pcm.wal")
            SegmentPcmJournalWriter(walNoTrailer, segmentIndex = 0, sampleRate = 16_000).use { w ->
                w.appendFloatSamples(0L, chunk)
            }
            // 2. 异会话复制来的 seg_000001.pcm.wal -> 拒绝并保留
            val walOther = File(otherDir, "seg_000001.pcm.wal")
            SegmentPcmJournalWriter(walOther, segmentIndex = 1, sampleRate = 16_000).use { w ->
                w.appendFloatSamples(32_000L, chunk)
            }
            val walCopied = File(segDir, "seg_000001.pcm.wal").apply { writeBytes(walOther.readBytes()) }
            // 3. 短有效但尾部损坏的 seg_000002.pcm.wal -> 重建时保留源日志且保持 PARTIAL
            val walTrunc = File(segDir, "seg_000002.pcm.wal")
            SegmentPcmJournalWriter(walTrunc, segmentIndex = 2, sampleRate = 16_000).use { w ->
                w.appendFloatSamples(64_000L, chunk)
            }
            walTrunc.appendBytes(byteArrayOf(1, 2, 3, 4, 5, 6))

            val store = InMemoryStorageStore(root)
            store.sessions[sid] = SessionEntity(
                sid, SessionModes.DAILY, "MIC", "WAL守卫", 1_000L,
                audioPath = File(root, "recordings/rec_wal_guard.m4a").absolutePath
            )
            val selectiveMuxer = object : M4aProbeAndMuxer {
                override fun probe(file: File): M4aProbeResult {
                    val t = M4aTimingTrailer.readVerified(file)
                    return if (t != null) M4aProbeResult(true, t.logicalDurationMs + 176L, true, coverageVerified = false)
                    else M4aProbeResult(file.exists() && file.length() >= realMp4.size.toLong(), 2_000L, true, coverageVerified = false)
                }
                override fun mergeSegments(segments: List<File>, outputTmp: File): M4aProbeResult =
                    mergeSegmentsTimeline(segments.map { M4aMergeSegment(it, 0L, chunk.size.toLong(), 0L, 256L, true) }, outputTmp)
                override fun mergeSegmentsTimeline(segments: List<M4aMergeSegment>, outputTmp: File): M4aProbeResult {
                    outputTmp.parentFile?.mkdirs()
                    writeTaggedRealM4a(outputTmp, realMp4, segments.maxOf { it.endSample }, isMainFile = true)
                    return M4aProbeResult(true, 1_000L, true, coverageVerified = false)
                }
                override fun rebuildSegmentFromPcm16(
                    pcm16Bytes: ByteArray,
                    outputTmp: File,
                    sampleRate: Int,
                    bitRate: Int,
                    segmentIndex: Int,
                    segmentStartSample: Long
                ): M4aRebuildResult {
                    outputTmp.parentFile?.mkdirs()
                    if (segmentIndex == 0) {
                        // 模拟缺失 trailer 的重建输出
                        outputTmp.writeBytes(realMp4)
                        return M4aRebuildResult(true, 2_000L, true, trailer = null)
                    }
                    val t = writeTaggedRealM4a(outputTmp, realMp4, pcm16Bytes.size / 2L, segmentIndex, segmentStartSample, isMainFile = false)
                    return M4aRebuildResult(true, t.logicalDurationMs + 176L, true, trailer = t)
                }
            }
            val out = SessionStorageCoordinator(store, selectiveMuxer).recoverSession(sid)!!
            assertEquals(RecoveryStatus.PARTIAL, out.status)
            assertEquals(RecoveryStates.RECOVERED_PARTIAL, store.sessions[sid]!!.recoveryState)
            assertTrue("JOURNAL_REBUILD_TRAILER_INVALID:0" in out.anomalies)
            assertTrue("PCM_JOURNAL_INVALID:seg_000001.pcm.wal" in out.anomalies)
            assertTrue("PCM_JOURNAL_TRUNCATED_TAIL:2" in out.anomalies)
            assertFalse(File(segDir, "seg_000000.m4a").exists())
            assertFalse(File(segDir, "seg_000001.m4a").exists())
            assertTrue(File(segDir, "seg_000002.m4a").exists())
            assertTrue(walNoTrailer.exists())
            assertTrue(walCopied.exists())
            assertTrue(walTrunc.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `rejects leading zero aliases overflow names reuses historical WRITING id skips junk wal borrow and keeps unmarked short main consistent`() = runBlocking {
        val samples = loadRealDanishSamples()
        val realMp4 = loadRealM4aBytes()
        val chunk = samples.copyOfRange(0, minOf(samples.size, 8_000))
        val root = Files.createTempDirectory("dkapp_egm3_egm4_hardening").toFile()
        try {
            val sid = "sess_hard"
            val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }
            val store = InMemoryStorageStore(root)
            val mainFile = File(root, "recordings/rec_hard.m4a")
            store.sessions[sid] = SessionEntity(sid, SessionModes.MEETING, "MIC", "加固", 1_000L, audioPath = mainFile.absolutePath)

            // 1. 历史 WRITING 行复用原 id（不留下孤立 WRITING 行）
            val part0 = File(segDir, "seg_000000.m4a.part")
            writeTaggedRealM4a(part0, realMp4, 32_000L, segmentIndex = 0, segmentStartSample = 0L)
            store.segments["legacy_writing_0"] = AudioSegmentEntity(
                "legacy_writing_0", sid, 0, File(segDir, "seg_000000.m4a").absolutePath,
                0L, 0L, 0L, 0L, AudioSegmentStates.WRITING, 1L
            )
            // 2. 缺起点的 .part 不得借用尾部损坏 .wal 的起点
            val partNoStart = File(segDir, "seg_000002.m4a.part")
            writeTaggedRealM4a(partNoStart, realMp4, chunk.size.toLong(), segmentIndex = 2, segmentStartSample = null)
            val junkWal = File(segDir, "seg_000002.pcm.wal")
            SegmentPcmJournalWriter(junkWal, segmentIndex = 2, sampleRate = 16_000).use { w ->
                w.appendFloatSamples(64_000L, chunk)
            }
            junkWal.appendBytes(byteArrayOf(9, 8, 7, 6))
            // 3. 别名与超 Int 文件名必须拒收且保留
            val aliasSeg = File(segDir, "seg_0000001.m4a").apply { writeBytes(realMp4) }
            val aliasPart = File(segDir, "seg_0000001.m4a.part").apply { writeBytes(realMp4) }
            val aliasWal = File(segDir, "seg_0000001.pcm.wal").apply { writeBytes(junkWal.readBytes()) }
            val overflowSeg = File(segDir, "seg_999999999999.m4a").apply { writeBytes(realMp4) }

            val out = SessionStorageCoordinator(store, jvmStubMuxer(realMp4)).recoverSession(sid)!!
            assertEquals(RecoveryStatus.PARTIAL, out.status)
            assertEquals(AudioSegmentStates.FINALIZED, store.segments["legacy_writing_0"]?.state)
            assertNull("不得新建第二条 seg_${sid}_0 覆盖/遗留旧 WRITING 行", store.segments["seg_${sid}_0"])
            assertTrue("PART_MISSING_EXACT_RANGE:2" in out.anomalies)
            assertTrue("SEGMENT_INVALID_NAME:seg_0000001.m4a" in out.anomalies)
            assertTrue("SEGMENT_INVALID_NAME:seg_999999999999.m4a" in out.anomalies)
            assertTrue("PCM_JOURNAL_INVALID:seg_0000001.pcm.wal" in out.anomalies)
            for (kept in listOf(partNoStart, junkWal, aliasSeg, aliasPart, aliasWal, overflowSeg)) {
                assertTrue("异常或别名文件必须保留: ${kept.name}", kept.exists())
            }

            // 导出器同样拒收别名与超 Int 文件名
            val zipRes = SessionExporter.exportToDirWithResult(
                exportDir = File(root, "exports"),
                filesDir = root,
                format = SessionExportFormat.ZIP,
                session = store.sessions[sid]!!,
                utterances = emptyList(),
                speakers = emptyList(),
                pinnedEntities = emptyList()
            )
            ZipFile(zipRes.file).use { zf ->
                val names = zf.entries().toList().map { it.name }.toSet()
                assertTrue("segments/seg_000000.m4a" in names)
                assertFalse("segments/seg_0000001.m4a" in names)
                assertFalse("segments/seg_999999999999.m4a" in names)
            }

            // 4. 旧无标签短主 (3900ms) + FINALIZED 精确分段 (4000ms) 首轮与重启后判定一致
            val sidOld = "sess_old_unmarked_short"
            val oldSegDir = File(root, "sessions/$sidOld/segments").apply { mkdirs() }
            val oldMain = File(root, "recordings/old_unmarked.m4a").apply { writeBytes(realMp4) }
            val s0 = File(oldSegDir, "seg_000000.m4a")
            writeTaggedRealM4a(s0, realMp4, 32_000L, segmentIndex = 0, segmentStartSample = 0L)
            val s1 = File(oldSegDir, "seg_000001.m4a")
            writeTaggedRealM4a(s1, realMp4, 32_000L, segmentIndex = 1, segmentStartSample = 32_000L)
            store.sessions[sidOld] = SessionEntity(
                sidOld, SessionModes.MEETING, "MIC", "旧无标签短主", 1_000L,
                durationMs = 3_900L, audioPath = oldMain.absolutePath
            )
            store.segments["os0"] = AudioSegmentEntity(
                "os0", sidOld, 0, s0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1L
            )
            val shortMainMuxer = object : M4aProbeAndMuxer {
                override fun probe(file: File): M4aProbeResult =
                    if (file == oldMain) M4aProbeResult(true, 3_900L, true, coverageVerified = false)
                    else M4aProbeResult(true, 2_000L, true, coverageVerified = false)
                override fun mergeSegments(segments: List<File>, outputTmp: File): M4aProbeResult =
                    error("不应覆盖旧主")
            }
            val run1 = SessionStorageCoordinator(store, shortMainMuxer).recoverSession(sidOld)!!
            assertTrue("EXISTING_MAIN_SHORTER_THAN_SEGMENTS" in run1.anomalies)
            assertEquals(3_900L, store.sessions[sidOld]!!.durationMs)
            // 重启后全部段均已在 DB 中为 FINALIZED，判定必须一致
            val run2 = SessionStorageCoordinator(store, shortMainMuxer).recoverSession(sidOld)!!
            assertTrue("重启后仍须检出 EXISTING_MAIN_SHORTER_THAN_SEGMENTS", "EXISTING_MAIN_SHORTER_THAN_SEGMENTS" in run2.anomalies)
            assertEquals(3_900L, store.sessions[sidOld]!!.durationMs)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `mainOnly with gaps uses honest no-segment wording and short main skips inverted SampleSpan`() = runBlocking {
        val realMp4 = loadRealM4aBytes()
        val root = Files.createTempDirectory("dkapp_round6_guard").toFile()
        try {
            val sidGap = "sess_main_only_gap"
            val mainGap = File(root, "recordings/rec_main_only_gap.m4a")
            writeTaggedRealM4a(mainGap, realMp4, validSamples = 85_756L, isMainFile = true)
            val store = InMemoryStorageStore(root)
            store.sessions[sidGap] = SessionEntity(
                sidGap, SessionModes.DAILY, "MIC", "仅主文件有缺口", 1_000L,
                durationMs = 5_504L,
                audioPath = mainGap.absolutePath
            )
            store.ranges["gap_0"] = PendingAudioRangeEntity(
                "gap_0", sidGap, 0, 0L, 16_000L, 0L, 1_000L,
                null, null, null, PendingAudioReasons.ENCODE_QUEUE_DROP,
                ProcessingStates.BLANK_OR_FAILED, "RECORDING_GAP_DETECTED", 1L, 1L
            )
            val mainOnlyMuxer = object : M4aProbeAndMuxer {
                override fun probe(file: File): M4aProbeResult =
                    M4aProbeResult(valid = true, durationMs = 5_504L, seekable = true, coverageVerified = false)
                override fun mergeSegments(segments: List<File>, outputTmp: File): M4aProbeResult =
                    error("不应触发合并")
            }
            val gapOut = SessionStorageCoordinator(store, mainOnlyMuxer).recoverSession(sidGap)!!
            assertEquals(RecoveryStatus.PARTIAL, gapOut.status)
            assertEquals(1, gapOut.gaps.size)
            assertNotNull(gapOut.error)
            assertTrue(gapOut.error!!.contains("1 处缺口"))
            assertTrue(gapOut.error!!.contains("主文件有效覆盖未核实"))
            assertTrue(gapOut.error!!.contains("无已核验封口原段"))
            assertFalse("已列出的纯缺口镜像不应误提示另有异常", gapOut.error!!.contains("另有异常"))
            assertFalse(gapOut.error!!.contains("与封口原段") || gapOut.error!!.contains("已保留封口原段"))

            val sidShort = "sess_main_short_no_inverted_gap"
            val segDirShort = File(root, "sessions/$sidShort/segments")
            val mainShort = File(root, "recordings/rec_main_short.m4a").apply {
                parentFile?.mkdirs()
                writeBytes(realMp4)
            }
            store.sessions[sidShort] = SessionEntity(
                sidShort, SessionModes.DAILY, "MIC", "短主无倒挂", 1_000L,
                durationMs = 10_000L,
                recoveryState = RecoveryStates.RECOVERED_PARTIAL,
                audioPath = mainShort.absolutePath
            )
            store.segments["missing_0"] = AudioSegmentEntity(
                "missing_0", sidShort, 0, File(segDirShort, "seg_000000.m4a").absolutePath,
                0L, 16_000L, 0L, 1_000L, AudioSegmentStates.CORRUPT, 1L
            )
            val shortMuxer = object : M4aProbeAndMuxer {
                override fun probe(file: File): M4aProbeResult =
                    M4aProbeResult(valid = true, durationMs = 2_000L, seekable = true, coverageVerified = false)
                override fun mergeSegments(segments: List<File>, outputTmp: File): M4aProbeResult =
                    error("不应触发合并")
            }
            val shortOut = SessionStorageCoordinator(store, shortMuxer).recoverSession(sidShort)!!
            assertEquals(RecoveryStatus.PARTIAL, shortOut.status)
            assertFalse("RECOVERED_PARTIAL 排除历史时长后不应误报 MAIN_AUDIO_DURATION_SHORT", "MAIN_AUDIO_DURATION_SHORT" in shortOut.anomalies)
            assertTrue("PRIOR_PARTIAL_GAPS" in shortOut.anomalies)
            assertTrue(shortOut.gaps.all { it.endSample > it.startSample && it.endSample <= 32_000L })
            val shortRanges = store.ranges.values.filter { it.sessionId == sidShort }
            val shortPending = shortRanges.filter { it.processingState == ProcessingStates.PENDING_AUDIO }
            assertTrue(shortPending.isNotEmpty())
            assertTrue(shortRanges.all { it.endSample > it.startSample && it.endSample <= 32_000L })
            assertTrue(shortPending.all { it.endSample <= 32_000L })

            val shortOutRepeat = SessionStorageCoordinator(store, shortMuxer).recoverSession(sidShort)!!
            assertEquals(RecoveryStatus.PARTIAL, shortOutRepeat.status)
            assertFalse("MAIN_AUDIO_DURATION_SHORT" in shortOutRepeat.anomalies)
            assertTrue("PRIOR_PARTIAL_GAPS" in shortOutRepeat.anomalies)
            assertEquals(0, shortOutRepeat.pendingRangeCount)
            assertTrue(shortOutRepeat.gaps.all { it.endSample > it.startSample && it.endSample <= 32_000L })
            assertTrue(store.ranges.values.filter { it.sessionId == sidShort }.all { it.endSample > it.startSample && it.endSample <= 32_000L })

            val sidRealShort = "sess_main_real_short"
            val segDirRealShort = File(root, "sessions/$sidRealShort/segments")
            val mainRealShort = File(root, "recordings/rec_main_real_short.m4a").apply {
                parentFile?.mkdirs()
                writeBytes(realMp4)
            }
            store.sessions[sidRealShort] = SessionEntity(
                sidRealShort, SessionModes.DAILY, "MIC", "真实短主仍提示短缺", 1_000L,
                durationMs = 10_000L,
                recoveryState = RecoveryStates.PENDING_RECOVERY,
                audioPath = mainRealShort.absolutePath
            )
            store.segments["real_missing_0"] = AudioSegmentEntity(
                "real_missing_0", sidRealShort, 0, File(segDirRealShort, "seg_000000.m4a").absolutePath,
                0L, 16_000L, 0L, 1_000L, AudioSegmentStates.CORRUPT, 1L
            )
            val realShortOut = SessionStorageCoordinator(store, shortMuxer).recoverSession(sidRealShort)!!
            assertEquals(RecoveryStatus.PARTIAL, realShortOut.status)
            assertTrue("MAIN_AUDIO_DURATION_SHORT" in realShortOut.anomalies)
            assertEquals(
                listOf(0L to 16_000L, 32_000L to 160_000L),
                realShortOut.gaps.map { it.startSample to it.endSample }
            )
            assertEquals(1, realShortOut.pendingRangeCount)
            val realShortPending = store.ranges.values
                .filter { it.sessionId == sidRealShort && it.processingState == ProcessingStates.PENDING_AUDIO }
            assertEquals(listOf(16_000L to 32_000L), realShortPending.map { it.startSample to it.endSample })
            assertEquals(3, store.ranges.values.count { it.sessionId == sidRealShort })

            val realShortRepeat = SessionStorageCoordinator(store, shortMuxer).recoverSession(sidRealShort)!!
            assertEquals(RecoveryStatus.PARTIAL, realShortRepeat.status)
            assertTrue("MAIN_AUDIO_DURATION_SHORT" in realShortRepeat.anomalies)
            assertEquals(0, realShortRepeat.pendingRangeCount)
            assertEquals(
                listOf(0L to 16_000L, 32_000L to 160_000L),
                realShortRepeat.gaps.map { it.startSample to it.endSample }
            )
            assertEquals(
                listOf(16_000L to 32_000L),
                store.ranges.values
                    .filter { it.sessionId == sidRealShort && it.processingState == ProcessingStates.PENDING_AUDIO }
                    .map { it.startSample to it.endSample }
            )
            assertEquals(3, store.ranges.values.count { it.sessionId == sidRealShort })

            val sidRealShortInnerGap = "sess_main_real_short_inner_gap"
            val segDirInner = File(root, "sessions/$sidRealShortInnerGap/segments")
            val mainInner = File(root, "recordings/rec_main_real_short_inner.m4a").apply {
                parentFile?.mkdirs()
                writeBytes(realMp4)
            }
            store.sessions[sidRealShortInnerGap] = SessionEntity(
                sidRealShortInnerGap, SessionModes.DAILY, "MIC", "短主内部有真实丢音", 1_000L,
                durationMs = 10_000L,
                recoveryState = RecoveryStates.PENDING_RECOVERY,
                audioPath = mainInner.absolutePath
            )
            store.segments["inner_missing_0"] = AudioSegmentEntity(
                "inner_missing_0", sidRealShortInnerGap, 0, File(segDirInner, "seg_000000.m4a").absolutePath,
                0L, 16_000L, 0L, 1_000L, AudioSegmentStates.CORRUPT, 1L
            )
            store.ranges["gap_${sidRealShortInnerGap}_20000_24000"] = PendingAudioRangeEntity(
                "gap_${sidRealShortInnerGap}_20000_24000", sidRealShortInnerGap, 1,
                20_000L, 24_000L, 1_250L, 1_500L,
                null, null, null, PendingAudioReasons.ENCODE_QUEUE_DROP,
                ProcessingStates.BLANK_OR_FAILED, "RECORDING_GAP_DETECTED", 1L, 1L
            )
            val innerOut = SessionStorageCoordinator(store, shortMuxer).recoverSession(sidRealShortInnerGap)!!
            assertEquals(RecoveryStatus.PARTIAL, innerOut.status)
            assertTrue("MAIN_AUDIO_DURATION_SHORT" in innerOut.anomalies)
            assertEquals(
                listOf(0L to 16_000L, 20_000L to 24_000L, 32_000L to 160_000L),
                innerOut.gaps.map { it.startSample to it.endSample }
            )
            assertEquals(PendingAudioReasons.ENCODE_QUEUE_DROP, innerOut.gaps[1].reason)
            assertEquals(2, innerOut.pendingRangeCount)
            assertEquals(
                listOf(16_000L to 20_000L, 24_000L to 32_000L),
                store.ranges.values
                    .filter { it.sessionId == sidRealShortInnerGap && it.processingState == ProcessingStates.PENDING_AUDIO }
                    .sortedBy { it.startSample }
                    .map { it.startSample to it.endSample }
            )
            assertEquals(5, store.ranges.values.count { it.sessionId == sidRealShortInnerGap })

            val innerRepeat = SessionStorageCoordinator(store, shortMuxer).recoverSession(sidRealShortInnerGap)!!
            assertEquals(0, innerRepeat.pendingRangeCount)
            assertEquals(5, store.ranges.values.count { it.sessionId == sidRealShortInnerGap })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `wal rebuild checks targetSegmentId before creating tmpFile`() = runBlocking {
        val samples = loadRealDanishSamples()
        val realMp4 = loadRealM4aBytes()
        val chunk = samples.copyOfRange(0, minOf(samples.size, 4_096))
        val root = Files.createTempDirectory("dkapp_wal_id_conflict").toFile()
        try {
            val sid = "sess_wal_id_conflict"
            val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }
            val wal0 = File(segDir, "seg_000000.pcm.wal")
            SegmentPcmJournalWriter(wal0, segmentIndex = 0, sampleRate = 16_000).use { w ->
                w.appendFloatSamples(0L, chunk)
            }
            val store = InMemoryStorageStore(root)
            store.sessions[sid] = SessionEntity(
                sid, SessionModes.DAILY, "MIC", "WAL ID 冲突", 1_000L,
                audioPath = File(root, "recordings/rec_wal_id_conflict.m4a").absolutePath
            )
            store.segments["seg_${sid}_0"] = AudioSegmentEntity(
                "seg_${sid}_0", sid, 9, File(segDir, "seg_000009.m4a").absolutePath,
                320_000L, 352_000L, 20_000L, 22_000L, AudioSegmentStates.CORRUPT, 1L
            )
            val rebuiltCalls = mutableListOf<Pair<Int, Long>>()
            val out = SessionStorageCoordinator(store, jvmStubMuxer(realMp4, rebuiltCalls = rebuiltCalls)).recoverSession(sid)!!
            assertEquals(RecoveryStatus.FAILED, out.status)
            assertTrue("PCM_JOURNAL_CONFLICTS_WITH_DB:0" in out.anomalies)
            assertTrue("targetSegmentId 为 null 时不得触发重建", rebuiltCalls.isEmpty())
            assertTrue("不得残留重建临时文件", segDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
            assertTrue(wal0.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `exporter skips filename-meta segmentIndex mismatch and trailer validSampleCount mismatch without start`() {
        val realMp4 = loadRealM4aBytes()
        val root = Files.createTempDirectory("dkapp_export_egm5b").toFile()
        try {
            val sid = "sess_exp_egm5b"
            val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }
            val mainFile = File(root, "recordings/main.m4a")
            writeTaggedRealM4a(mainFile, realMp4, validSamples = 32_000L, isMainFile = true)

            // 合法历史无标记无矛盾段 seg_000000.m4a -> 必须保留归档
            File(segDir, "seg_000000.m4a").writeBytes(realMp4)
            // 无标记但段名 parsedIdx=1 与 meta.segmentIndex=5 冲突 -> 跳过并留给 unarchivedDbSegments
            val segMetaMismatch = File(segDir, "seg_000001.m4a").apply { writeBytes(realMp4) }
            // 有有效 trailer 但缺 segmentStartSample 且 validSampleCount(16000) != meta 范围(32000) -> 跳过并留给 unarchivedDbSegments
            val segSampleMismatch = File(segDir, "seg_000002.m4a")
            writeTaggedRealM4a(segSampleMismatch, realMp4, validSamples = 16_000L, segmentIndex = 2, segmentStartSample = null)
            // 有有效 trailer、缺 segmentStartSample 且 validSampleCount(32000) == meta 范围(32000) -> 仍允许归档
            val segSampleMatch = File(segDir, "seg_000003.m4a")
            writeTaggedRealM4a(segSampleMatch, realMp4, validSamples = 32_000L, segmentIndex = 3, segmentStartSample = null)

            val dbSegments = listOf(
                AudioSegmentEntity("m_idx", sid, 5, segMetaMismatch.absolutePath, 32_000L, 64_000L, 2_000L, 4_000L, AudioSegmentStates.FINALIZED, 1L),
                AudioSegmentEntity("m_cnt_bad", sid, 2, segSampleMismatch.absolutePath, 64_000L, 96_000L, 4_000L, 6_000L, AudioSegmentStates.FINALIZED, 2L),
                AudioSegmentEntity("m_cnt_ok", sid, 3, segSampleMatch.absolutePath, 96_000L, 128_000L, 6_000L, 8_000L, AudioSegmentStates.FINALIZED, 3L)
            )
            val session = SessionEntity(sid, SessionModes.MEETING, "MIC", "导出矛盾过滤", 1_765_000_000_000L, durationMs = 2_000L, audioPath = mainFile.absolutePath)
            val zipRes = SessionExporter.exportToDirWithResult(
                exportDir = File(root, "exports"),
                filesDir = root,
                format = SessionExportFormat.ZIP,
                session = session,
                utterances = emptyList(),
                speakers = emptyList(),
                pinnedEntities = emptyList(),
                audioSegments = dbSegments
            )
            assertEquals(2, zipRes.audioSummary?.archivedSegmentCount)
            assertEquals(2, zipRes.audioSummary?.skippedInvalidSegmentCount)
            ZipFile(zipRes.file).use { zf ->
                val names = zf.entries().toList().map { it.name }.toSet()
                assertTrue("segments/seg_000000.m4a" in names)
                assertFalse("segments/seg_000001.m4a" in names)
                assertFalse("segments/seg_000002.m4a" in names)
                assertTrue("segments/seg_000003.m4a" in names)
                val statusJson = JSONObject(zf.getInputStream(zf.getEntry("audio_status.json")).readBytes().toString(Charsets.UTF_8))
                val unarchived = statusJson.getJSONArray("unarchivedDbSegments")
                assertEquals(2, unarchived.length())
                assertEquals(2, unarchived.getJSONObject(0).getInt("segmentIndex"))
                assertEquals("seg_000002.m4a", unarchived.getJSONObject(0).getString("fileName"))
                assertEquals(5, unarchived.getJSONObject(1).getInt("segmentIndex"))
                assertEquals("seg_000001.m4a", unarchived.getJSONObject(1).getString("fileName"))
                val risk = statusJson.getString("riskNotice")
                assertTrue(risk.contains("未封口残片"))
                assertTrue(risk.contains("恢复日志"))
                assertTrue(risk.contains("未入包且未计入 knownGaps"))
                assertTrue(risk.contains("audio_status.json 中 knownGaps 仅列已登记丢失缺口"))
                assertTrue(risk.contains("不能据此推断数据完整性"))
                assertFalse(risk.contains("不作为真实缺口"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `exporter dbByName prefers matching segmentIndex over range in both orders and rejects wrong-only row`() {
        val realMp4 = loadRealM4aBytes()
        val root = Files.createTempDirectory("dkapp_export_egm6_dbname").toFile()
        try {
            val sid = "sess_exp_egm6"
            val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }
            val mainFile = File(root, "recordings/main.m4a")
            writeTaggedRealM4a(mainFile, realMp4, validSamples = 32_000L, isMainFile = true)

            val seg1 = File(segDir, "seg_000001.m4a").apply { writeBytes(realMp4) }
            val wrongRow = AudioSegmentEntity(
                "row_wrong", sid, 5, seg1.absolutePath, 32_000L, 64_000L, 2_000L, 4_000L, AudioSegmentStates.FINALIZED, 1L
            )
            val matchRowNoRange = AudioSegmentEntity(
                "row_match_est", sid, 1, seg1.absolutePath, 0L, 0L, 0L, 0L, AudioSegmentStates.FINALIZED_ESTIMATED, 2L
            )
            val session = SessionEntity(
                sid, SessionModes.MEETING, "MIC", "dbByName 优先级", 1_765_000_000_000L,
                durationMs = 2_000L, audioPath = mainFile.absolutePath
            )

            // 两种输入顺序均须优先选择与文件段号一致的行，且保留错误行于 unarchivedDbSegments
            for (orderedRows in listOf(listOf(wrongRow, matchRowNoRange), listOf(matchRowNoRange, wrongRow))) {
                val zipRes = SessionExporter.exportToDirWithResult(
                    exportDir = File(root, "exports"),
                    filesDir = root,
                    format = SessionExportFormat.ZIP,
                    session = session,
                    utterances = emptyList(),
                    speakers = emptyList(),
                    pinnedEntities = emptyList(),
                    audioSegments = orderedRows
                )
                assertEquals(1, zipRes.audioSummary?.archivedSegmentCount)
                assertEquals(0, zipRes.audioSummary?.skippedInvalidSegmentCount)
                ZipFile(zipRes.file).use { zf ->
                    val names = zf.entries().toList().map { it.name }.toSet()
                    assertTrue("segments/seg_000001.m4a" in names)
                    val statusJson = JSONObject(zf.getInputStream(zf.getEntry("audio_status.json")).readBytes().toString(Charsets.UTF_8))
                    val detail = statusJson.getJSONArray("segmentDetails").getJSONObject(0)
                    assertEquals(1, detail.getInt("segmentIndex"))
                    assertFalse(detail.getBoolean("sampleRangeKnown"))
                    val unarchived = statusJson.getJSONArray("unarchivedDbSegments")
                    assertEquals(1, unarchived.length())
                    assertEquals(5, unarchived.getJSONObject(0).getInt("segmentIndex"))
                }
            }

            // 同段号脏行（CORRUPT / WRITING，且 id 更小并带已知范围）与已提交行共存，两种顺序均须选已提交者
            val dirtyCorruptRow = AudioSegmentEntity(
                "row_dirty_corrupt", sid, 1, seg1.absolutePath, 32_000L, 64_000L, 2_000L, 4_000L, AudioSegmentStates.CORRUPT, 1L
            )
            val dirtyWritingRow = AudioSegmentEntity(
                "row_dirty_writing", sid, 1, seg1.absolutePath, 32_000L, 64_000L, 2_000L, 4_000L, AudioSegmentStates.WRITING, 1L
            )
            for (dirtyRow in listOf(dirtyCorruptRow, dirtyWritingRow)) {
                for (orderedRows in listOf(listOf(dirtyRow, matchRowNoRange), listOf(matchRowNoRange, dirtyRow))) {
                    val dirtyZip = SessionExporter.exportToDirWithResult(
                        exportDir = File(root, "exports"),
                        filesDir = root,
                        format = SessionExportFormat.ZIP,
                        session = session,
                        utterances = emptyList(),
                        speakers = emptyList(),
                        pinnedEntities = emptyList(),
                        audioSegments = orderedRows
                    )
                    assertEquals(1, dirtyZip.audioSummary?.archivedSegmentCount)
                    assertEquals(0, dirtyZip.audioSummary?.skippedInvalidSegmentCount)
                    ZipFile(dirtyZip.file).use { zf ->
                        val statusJson = JSONObject(zf.getInputStream(zf.getEntry("audio_status.json")).readBytes().toString(Charsets.UTF_8))
                        val detail = statusJson.getJSONArray("segmentDetails").getJSONObject(0)
                        assertEquals(1, detail.getInt("segmentIndex"))
                        assertEquals(AudioSegmentStates.FINALIZED_ESTIMATED, detail.getString("state"))
                        assertFalse(detail.getBoolean("sampleRangeKnown"))
                        val unarchived = statusJson.getJSONArray("unarchivedDbSegments")
                        assertEquals(1, unarchived.length())
                        assertEquals(dirtyRow.state, unarchived.getJSONObject(0).getString("state"))
                    }
                }
            }

            // 同段号多行仍优先有已知范围者
            val matchRowWithRange = AudioSegmentEntity(
                "row_match_range", sid, 1, seg1.absolutePath, 32_000L, 64_000L, 2_000L, 4_000L, AudioSegmentStates.FINALIZED, 3L
            )
            val tieZip = SessionExporter.exportToDirWithResult(
                exportDir = File(root, "exports"),
                filesDir = root,
                format = SessionExportFormat.ZIP,
                session = session,
                utterances = emptyList(),
                speakers = emptyList(),
                pinnedEntities = emptyList(),
                audioSegments = listOf(matchRowNoRange, matchRowWithRange)
            )
            ZipFile(tieZip.file).use { zf ->
                val statusJson = JSONObject(zf.getInputStream(zf.getEntry("audio_status.json")).readBytes().toString(Charsets.UTF_8))
                val detail = statusJson.getJSONArray("segmentDetails").getJSONObject(0)
                assertEquals(1, detail.getInt("segmentIndex"))
                assertTrue(detail.getBoolean("sampleRangeKnown"))
                assertEquals(32_000L, detail.getLong("startSample"))
                assertEquals(64_000L, detail.getLong("endSample"))
            }

            // 只有错行时仍须拒绝并更新 riskNotice 文案
            val onlyWrongZip = SessionExporter.exportToDirWithResult(
                exportDir = File(root, "exports"),
                filesDir = root,
                format = SessionExportFormat.ZIP,
                session = session,
                utterances = emptyList(),
                speakers = emptyList(),
                pinnedEntities = emptyList(),
                audioSegments = listOf(wrongRow)
            )
            assertEquals(0, onlyWrongZip.audioSummary?.archivedSegmentCount)
            assertEquals(1, onlyWrongZip.audioSummary?.skippedInvalidSegmentCount)
            ZipFile(onlyWrongZip.file).use { zf ->
                val names = zf.entries().toList().map { it.name }.toSet()
                assertFalse("segments/seg_000001.m4a" in names)
                val statusJson = JSONObject(zf.getInputStream(zf.getEntry("audio_status.json")).readBytes().toString(Charsets.UTF_8))
                val unarchived = statusJson.getJSONArray("unarchivedDbSegments")
                assertEquals(1, unarchived.length())
                assertEquals(5, unarchived.getJSONObject(0).getInt("segmentIndex"))
                val risk = statusJson.getString("riskNotice")
                assertTrue(risk.contains("无已核验封口原段"))
                assertFalse(risk.contains("无封口原段"))
                assertTrue(risk.contains("未封口残片"))
                assertTrue(risk.contains("恢复日志"))
                assertTrue(risk.contains("未入包且未计入 knownGaps"))
                assertTrue(risk.contains("audio_status.json 中 knownGaps 仅列已登记丢失缺口"))
                assertTrue(risk.contains("不能据此推断数据完整性"))
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
