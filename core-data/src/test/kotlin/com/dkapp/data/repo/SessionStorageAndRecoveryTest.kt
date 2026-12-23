package com.dkapp.data.repo

import com.dkapp.data.db.AudioSegmentEntity
import com.dkapp.data.db.AudioSegmentStates
import com.dkapp.data.db.DeleteStates
import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.PendingDeletionKinds
import com.dkapp.data.db.PendingFileDeletionEntity
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.RecoveryStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.export.SessionExportFormat
import com.dkapp.data.export.SessionExporter
import com.dkapp.data.export.ZipAudioArchiveStatus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

class SessionStorageAndRecoveryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun loadTruncatedRealM4aPart(maxBytes: Int = 256): ByteArray {
        val candidates = listOf(
            File("../feature-benchmark/src/main/assets/benchmark/sample_r2t2_zh_en.m4a"),
            File("feature-benchmark/src/main/assets/benchmark/sample_r2t2_zh_en.m4a")
        )
        val fixture = candidates.firstOrNull { it.isFile }
            ?: error("Missing project fixture feature-benchmark/src/main/assets/benchmark/sample_r2t2_zh_en.m4a")
        val bytes = fixture.readBytes()
        return bytes.copyOf(minOf(bytes.size / 3, maxBytes).coerceAtLeast(1))
    }

    private class FakeFileOps(
        private val failDeletePaths: MutableSet<String> = mutableSetOf(),
        private val failFsyncPaths: MutableSet<String> = mutableSetOf(),
        private val failRenameIfAbsentPaths: MutableSet<String> = mutableSetOf()
    ) : FileOps {
        override fun deleteFile(file: File): Boolean {
            if (file.absolutePath in failDeletePaths || file.name in failDeletePaths) return false
            return super.deleteFile(file)
        }

        override fun deleteRecursively(file: File): Boolean {
            if (file.absolutePath in failDeletePaths || file.name in failDeletePaths) return false
            return super.deleteRecursively(file)
        }

        override fun fsync(file: File): Boolean {
            if (file.absolutePath in failFsyncPaths || file.name in failFsyncPaths) return false
            return super.fsync(file)
        }

        override fun renameIfAbsent(src: File, dst: File): Boolean {
            if (dst.absolutePath in failRenameIfAbsentPaths || dst.name in failRenameIfAbsentPaths) return false
            return super.renameIfAbsent(src, dst)
        }
    }

    private class FakeMuxer(
        var validFiles: MutableSet<String> = mutableSetOf(),
        var unseekableFiles: MutableSet<String> = mutableSetOf(),
        var durationsMs: MutableMap<String, Long> = mutableMapOf(),
        var mergeResult: M4aProbeResult = M4aProbeResult(valid = true, durationMs = 4_000L, seekable = true),
        var throwOnMerge: Throwable? = null,
        var mergeCallCount: Int = 0
    ) : M4aProbeAndMuxer {
        override fun probe(file: File): M4aProbeResult {
            val ok = file.exists() && (validFiles.isEmpty() || file.name in validFiles || file.absolutePath in validFiles)
            val dur = durationsMs[file.name] ?: durationsMs[file.absolutePath] ?: if (ok) 2_000L else 0L
            val seek = ok && file.name !in unseekableFiles && file.absolutePath !in unseekableFiles
            return M4aProbeResult(valid = ok, durationMs = dur, seekable = seek)
        }

        override fun mergeSegments(segments: List<File>, outputTmp: File): M4aProbeResult {
            mergeCallCount++
            throwOnMerge?.let { throw it }
            if (!mergeResult.valid) return mergeResult
            outputTmp.parentFile?.mkdirs()
            outputTmp.writeText("merged:${segments.joinToString(",") { it.name }}")
            validFiles.add(outputTmp.name)
            val publishedName = outputTmp.name.removeSuffix(".recover.tmp")
            validFiles.add(publishedName)
            durationsMs.putIfAbsent(publishedName, mergeResult.durationMs)
            return mergeResult
        }
    }

    private class InMemoryStore(
        override val filesRoot: File,
        override val fileOps: FileOps = FakeFileOps(),
        var activeIds: Set<String> = emptySet(),
        var failTransaction: Boolean = false
    ) : SessionStorageStore {
        override val storageMutex = Mutex()
        override val activeSessionIdsProvider: () -> Set<String> get() = { activeIds }

        val sessions = linkedMapOf<String, SessionEntity>()
        val utterances = mutableListOf<UtteranceEntity>()
        val segments = linkedMapOf<String, AudioSegmentEntity>()
        val pendingRanges = linkedMapOf<String, PendingAudioRangeEntity>()
        val pendingDeletions = linkedMapOf<String, PendingFileDeletionEntity>()

        override suspend fun getSession(sessionId: String): SessionEntity? = sessions[sessionId]
        override suspend fun listUtterances(sessionId: String): List<UtteranceEntity> =
            utterances.filter { it.sessionId == sessionId }

        override suspend fun findExpiredUnstarredDailySessions(cutoffMs: Long): List<SessionEntity> =
            sessions.values.filter {
                it.mode == "DAILY" && !it.isStarred && it.audioPath != null &&
                    it.endedAt != null && it.endedAt!! < cutoffMs &&
                    it.recoveryState != RecoveryStates.PENDING_RECOVERY &&
                    it.recoveryState != RecoveryStates.RECOVERING &&
                    it.deleteState == DeleteStates.NONE
            }

        override suspend fun findOrphanOrRecoveringSessions(): List<SessionEntity> =
            sessions.values.filter {
                it.endedAt == null ||
                    it.recoveryState == RecoveryStates.PENDING_RECOVERY ||
                    it.recoveryState == RecoveryStates.RECOVERING
            }

        override suspend fun listAudioSegments(sessionId: String): List<AudioSegmentEntity> =
            segments.values.filter { it.sessionId == sessionId }

        override suspend fun upsertAudioSegment(segment: AudioSegmentEntity) { segments[segment.id] = segment }
        override suspend fun updateAudioSegmentState(id: String, state: String) {
            segments[id]?.let { segments[id] = it.copy(state = state) }
        }

        override suspend fun listPendingAudioRanges(sessionId: String): List<PendingAudioRangeEntity> =
            pendingRanges.values.filter { it.sessionId == sessionId }

        override suspend fun insertPendingAudioRangeIgnore(range: PendingAudioRangeEntity): Boolean {
            if (range.id in pendingRanges) return false
            pendingRanges[range.id] = range
            return true
        }

        override suspend fun listPendingDeletions(): List<PendingFileDeletionEntity> = pendingDeletions.values.toList()
        override suspend fun listPendingDeletionsForSession(sessionId: String): List<PendingFileDeletionEntity> =
            pendingDeletions.values.filter { it.sessionId == sessionId }

        override suspend fun upsertPendingDeletion(entry: PendingFileDeletionEntity) { pendingDeletions[entry.id] = entry }
        override suspend fun recordPendingDeletionFailure(id: String, retryCount: Int, lastError: String?) {
            pendingDeletions[id]?.let { pendingDeletions[id] = it.copy(retryCount = retryCount, lastError = lastError) }
        }

        override suspend fun deletePendingDeletionById(id: String) { pendingDeletions.remove(id) }
        override suspend fun deletePendingDeletionsForSession(sessionId: String) {
            pendingDeletions.keys.removeIf { pendingDeletions[it]?.sessionId == sessionId }
        }

        override suspend fun updateRecoveryState(sessionId: String, state: String) {
            sessions[sessionId]?.let { sessions[sessionId] = it.copy(recoveryState = state) }
        }

        override suspend fun updateDeleteState(sessionId: String, state: String) {
            sessions[sessionId]?.let { sessions[sessionId] = it.copy(deleteState = state) }
        }

        override suspend fun markSessionRecovered(sessionId: String, endedAt: Long, durationMs: Long, audioPath: String?) {
            markSessionRecoveredWithState(sessionId, endedAt, durationMs, audioPath, RecoveryStates.RECOVERED, 1)
        }

        override suspend fun markSessionRecoveredWithState(
            sessionId: String,
            endedAt: Long,
            durationMs: Long,
            audioPath: String?,
            recoveryState: String,
            isRecovered: Int
        ) {
            if (failTransaction) throw IOException("simulated db commit failure")
            sessions[sessionId]?.let {
                sessions[sessionId] = it.copy(
                    endedAt = endedAt,
                    durationMs = durationMs,
                    audioPath = audioPath,
                    isRecovered = isRecovered != 0,
                    recoveryState = recoveryState
                )
            }
        }

        override suspend fun clearSessionAudioPath(sessionId: String) {
            sessions[sessionId]?.let { sessions[sessionId] = it.copy(audioPath = null) }
        }

        override suspend fun deleteSessionRow(sessionId: String) {
            if (failTransaction) throw IOException("simulated db commit failure")
            sessions.remove(sessionId)
            utterances.removeIf { it.sessionId == sessionId }
            segments.keys.removeIf { segments[it]?.sessionId == sessionId }
            pendingRanges.keys.removeIf { pendingRanges[it]?.sessionId == sessionId }
        }

        override suspend fun updatePendingCatchUpCount(sessionId: String, count: Int) {
            sessions[sessionId]?.let { sessions[sessionId] = it.copy(pendingCatchUpCount = count) }
        }

        override suspend fun <T> runInTransaction(block: suspend () -> T): T {
            val snapSessions = LinkedHashMap(sessions)
            val snapSegments = LinkedHashMap(segments)
            val snapPendingRanges = LinkedHashMap(pendingRanges)
            val snapUtterances = ArrayList(utterances)
            return try {
                block()
            } catch (t: Throwable) {
                sessions.clear(); sessions.putAll(snapSessions)
                segments.clear(); segments.putAll(snapSegments)
                pendingRanges.clear(); pendingRanges.putAll(snapPendingRanges)
                utterances.clear(); utterances.addAll(snapUtterances)
                throw t
            }
        }
    }

    @Test
    fun `deleteSession refuses active, unended, pending recovery and recovering sessions`() = runBlocking {
        val root = tempFolder.newFolder("files1")
        val store = InMemoryStore(root)
        val coord = SessionStorageCoordinator(store, FakeMuxer())

        store.sessions["active"] = SessionEntity("active", "DAILY", "MIC", "a", 1L, endedAt = 2L)
        store.activeIds = setOf("active")
        assertTrue(coord.deleteSession("active") is DeleteSessionResult.Refused)

        store.sessions["unended"] = SessionEntity("unended", "DAILY", "MIC", "u", 1L, endedAt = null)
        assertTrue(coord.deleteSession("unended") is DeleteSessionResult.Refused)

        store.sessions["pending"] = SessionEntity("pending", "DAILY", "MIC", "p", 1L, endedAt = 2L, recoveryState = RecoveryStates.PENDING_RECOVERY)
        assertTrue(coord.deleteSession("pending") is DeleteSessionResult.Refused)

        store.sessions["recovering"] = SessionEntity("recovering", "DAILY", "MIC", "r", 1L, endedAt = 2L, recoveryState = RecoveryStates.RECOVERING)
        assertTrue(coord.deleteSession("recovering") is DeleteSessionResult.Refused)
    }

    @Test
    fun `deleteSession handles partial failure, db commit failure, retry and AlreadyDeleted`() = runBlocking {
        val root = tempFolder.newFolder("files2")
        val failSet = mutableSetOf("locked.m4a")
        val store = InMemoryStore(root, fileOps = FakeFileOps(failSet))
        val coord = SessionStorageCoordinator(store, FakeMuxer())

        val recDir = File(root, "recordings").apply { mkdirs() }
        val audioFile = File(recDir, "locked.m4a").apply { writeText("audio") }
        store.sessions["s1"] = SessionEntity("s1", "DAILY", "MIC", "t", 1L, endedAt = 2L, audioPath = audioFile.absolutePath)

        // 部分删除失败：保留追踪记录与 DB 行
        val failRes = coord.deleteSession("s1")
        assertTrue(failRes is DeleteSessionResult.Failed)
        assertNotNull(store.sessions["s1"])
        assertEquals(DeleteStates.PENDING_DELETE, store.sessions["s1"]?.deleteState)
        assertTrue(store.pendingDeletions.isNotEmpty())

        // 解除文件锁但 DB 提交失败：保留 PENDING_DELETE 状态
        failSet.clear()
        store.failTransaction = true
        val dbFailRes = coord.deleteSession("s1")
        assertTrue(dbFailRes is DeleteSessionResult.Failed)
        assertNotNull(store.sessions["s1"])

        // 恢复 DB 提交后重试成功
        store.failTransaction = false
        val okRes = coord.deleteSession("s1")
        assertEquals(DeleteSessionResult.Deleted, okRes)
        assertNull(store.sessions["s1"])
        assertTrue(store.pendingDeletions.isEmpty())

        // 重复删除返回 AlreadyDeleted
        assertEquals(DeleteSessionResult.AlreadyDeleted, coord.deleteSession("s1"))
    }

    @Test
    fun `cleanupExpiredDailyAudio skips protected sessions, preserves path on failure and retries all kinds`() = runBlocking {
        val root = tempFolder.newFolder("files3")
        val failSet = mutableSetOf("exp_fail.m4a")
        val store = InMemoryStore(root, fileOps = FakeFileOps(failSet))
        val now = 100L * 24 * 60 * 60 * 1000L
        val oldEnd = now - 10L * 24 * 60 * 60 * 1000L
        val coord = SessionStorageCoordinator(store, FakeMuxer(), nowMs = { now })

        val recDir = File(root, "recordings").apply { mkdirs() }
        val fFail = File(recDir, "exp_fail.m4a").apply { writeText("keep") }
        val fRetryDel = File(recDir, "retry_del.m4a").apply { writeText("gone") }
        val fSegTmp = File(recDir, "seg_tmp.m4a").apply { writeText("tmp") }

        store.sessions["exp_fail"] = SessionEntity("exp_fail", "DAILY", "MIC", "e", oldEnd - 1000, endedAt = oldEnd, audioPath = fFail.absolutePath)
        store.sessions["starred"] = SessionEntity("starred", "DAILY", "MIC", "s", oldEnd - 1000, endedAt = oldEnd, isStarred = true, audioPath = fFail.absolutePath)
        store.sessions["del_pending"] = SessionEntity("del_pending", "DAILY", "MIC", "dp", oldEnd - 1000, endedAt = oldEnd, deleteState = DeleteStates.PENDING_DELETE)
        store.pendingDeletions["pd_del"] = PendingFileDeletionEntity("pd_del", "del_pending", fRetryDel.absolutePath, false, PendingDeletionKinds.SESSION_DELETE, oldEnd, 0, null)
        store.pendingDeletions["pd_tmp"] = PendingFileDeletionEntity("pd_tmp", "exp_fail", fSegTmp.absolutePath, false, PendingDeletionKinds.SEGMENT_TEMP, oldEnd, 0, null)

        // 删除 exp_fail.m4a 失败：保留 audioPath 并停止清理
        val r1 = coord.cleanupExpiredDailyAudio(retentionDays = 7)
        assertTrue(r1.stoppedOnFailure)
        assertEquals(fFail.absolutePath, store.sessions["exp_fail"]?.audioPath)
        // SESSION_DELETE 完成后自动清理空追踪的 PENDING_DELETE 会话行
        assertNull(store.sessions["del_pending"])
        assertTrue(!fSegTmp.exists())

        // 解除锁定后重试清理成功
        failSet.clear()
        val r2 = coord.cleanupExpiredDailyAudio(retentionDays = 7)
        assertTrue(!r2.stoppedOnFailure)
        assertEquals(1, r2.retriedPendingCount)
        assertNull(store.sessions["exp_fail"]?.audioPath)
        assertEquals(DeleteStates.NONE, store.sessions["exp_fail"]?.deleteState)
    }

    @Test
    fun `recoverAll handles 5 checkpoints idempotently and counts PENDING utterances`() = runBlocking {
        val root = tempFolder.newFolder("files4")
        val muxer = FakeMuxer()
        val store = InMemoryStore(root)
        val coord = SessionStorageCoordinator(store, muxer, nowMs = { 10_000L })

        val sid = "orphan_1"
        val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }
        val seg0 = File(segDir, "seg_000000.m4a").apply { writeText("ok0") }
        val seg1 = File(segDir, "seg_000001.m4a").apply { writeText("ok1_untracked") }
        val partBytes = loadTruncatedRealM4aPart(maxBytes = 256)
        val partFile = File(segDir, "seg_000002.m4a.part").apply { writeBytes(partBytes) }
        val target = File(root, "recordings/rec_orphan_1.m4a")
        muxer.validFiles.addAll(listOf(seg0.name, seg1.name, target.name))
        muxer.durationsMs[seg0.name] = 2_000L
        muxer.durationsMs[seg1.name] = 2_000L
        muxer.durationsMs[target.name] = 4_000L

        store.sessions[sid] = SessionEntity(sid, "DAILY", "MIC", "crash", 1_000L, endedAt = null, audioPath = target.absolutePath)
        store.segments["seg_0"] = AudioSegmentEntity("seg_0", sid, 0, seg0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1_000L)
        // 已有一条待翻译语句，检查 pendingCatchUpCount 同时计入 PENDING_AUDIO 区间与 TranslationStates.PENDING 语句
        store.utterances += UtteranceEntity(
            id = "u_pend", sessionId = sid, seqIndex = 0, startMs = 0L, endMs = 1_500L,
            speakerClusterId = "A", danishRaw = "hej", danishCorrected = "hej", chineseTranslation = "",
            translationState = TranslationStates.PENDING, avgConfidence = 0.9f, isLowConfidence = false,
            isKeywordAlerted = false, embeddingBlob = null, sourceLang = null, processingState = ProcessingStates.COMMITTED
        )

        val rep1 = coord.recoverAll()
        assertEquals(1, rep1.outcomes.size)
        val out1 = rep1.outcomes.first()
        assertTrue("未证明有效覆盖不得报完整恢复", !out1.recovered)
        assertEquals(RecoveryStatus.PARTIAL, out1.status)
        assertEquals(2, out1.mergedSegmentCount)
        assertEquals(1, out1.pendingRangeCount)
        assertTrue(target.exists())
        assertTrue("未证明有效覆盖必须保留封口原段 seg0", seg0.exists())
        assertTrue("未证明有效覆盖必须保留封口原段 seg1", seg1.exists())
        assertEquals(AudioSegmentStates.FINALIZED, store.segments["seg_0"]?.state)
        assertEquals(AudioSegmentStates.FINALIZED_ESTIMATED, store.segments["seg_${sid}_1"]?.state)
        assertTrue("MERGED_COVERAGE_UNVERIFIED" in out1.anomalies)
        assertTrue("SEGMENT_METADATA_INCOMPLETE" in out1.anomalies)
        assertTrue("未知覆盖不得伪造真实缺口记录", store.pendingRanges.values.none { it.failureReason == "RECORDING_GAP_DETECTED" })
        assertTrue("未知/无 moov .part 残片必须保留", partFile.exists())
        assertArrayEquals("保留的 .part 字节不得被改写", partBytes, partFile.readBytes())

        val recoveredSession = store.sessions[sid]!!
        assertEquals(RecoveryStates.RECOVERED_PARTIAL, recoveredSession.recoveryState)
        assertTrue(!recoveredSession.isRecovered)
        assertEquals(2, recoveredSession.pendingCatchUpCount) // 1 range + 1 PENDING utterance
        val range = store.pendingRanges.values.single()
        assertNull("未知历史分段语向必须保持 NULL", range.sourceLang)

        // 幂等重跑：不再重复恢复或新增区间，且保留 .part 残片不被删除
        val rep2 = coord.recoverAll()
        assertTrue(rep2.outcomes.isEmpty())
        assertEquals(1, store.pendingRanges.size)
        val repRepeat = coord.recoverSession(sid)!!
        assertEquals(0, repRepeat.pendingRangeCount)
        assertEquals(1, store.pendingRanges.size)
        assertTrue("重复恢复后仍须保留 .part 残片", partFile.exists())
        assertArrayEquals(partBytes, partFile.readBytes())
    }

    @Test
    fun `recoverAll returns FAILED when no valid seekable audio exists and allows deleting FAILED orphan`() = runBlocking {
        val root = tempFolder.newFolder("files_empty_rec")
        val fops = FakeFileOps()
        val muxer = FakeMuxer(
            validFiles = mutableSetOf("unseekable.m4a"),
            unseekableFiles = mutableSetOf("unseekable.m4a")
        )
        val store = InMemoryStore(root, fops)
        val coord = SessionStorageCoordinator(store, muxer, nowMs = { 9_000L })

        val sid = "orphan_no_audio"
        val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }
        val partBytes = loadTruncatedRealM4aPart(maxBytes = 192)
        val partFile = File(segDir, "seg_000000.m4a.part").apply { writeBytes(partBytes) }
        val badSeg = File(segDir, "seg_000001.m4a").apply { writeText("corrupt") }
        val unseekTarget = File(root, "recordings/unseekable.m4a").apply {
            parentFile?.mkdirs()
            writeText("no_moov")
        }

        store.sessions[sid] = SessionEntity(sid, "DAILY", "MIC", "empty", 1_000L, endedAt = null, audioPath = unseekTarget.absolutePath)
        store.segments["seg_bad"] = AudioSegmentEntity("seg_bad", sid, 1, badSeg.absolutePath, 0L, 1_000L, 0L, 62L, AudioSegmentStates.CORRUPT, 1_000L)
        store.utterances += UtteranceEntity(
            id = "u_keep", sessionId = sid, seqIndex = 0, startMs = 0L, endMs = 1_000L,
            speakerClusterId = "A", danishRaw = "behold", danishCorrected = "behold", chineseTranslation = "保留",
            translationState = TranslationStates.DONE, avgConfidence = 0.9f, isLowConfidence = false,
            isKeywordAlerted = false, embeddingBlob = null, sourceLang = "da", processingState = ProcessingStates.COMMITTED
        )

        val rep = coord.recoverAll()
        assertEquals(1, rep.outcomes.size)
        val out = rep.outcomes.single()
        assertTrue("无有效可定位音频不得报告恢复成功", !out.recovered)
        assertNull(out.finalAudioPath)
        assertEquals(RecoveryStates.FAILED, store.sessions[sid]!!.recoveryState)
        assertTrue(!store.sessions[sid]!!.isRecovered)
        assertTrue("既有字幕必须保留", store.utterances.any { it.id == "u_keep" })
        assertTrue("FAILED 时未知/无 moov .part 残片必须保留", partFile.exists())
        assertArrayEquals("FAILED 时保留的 .part 字节不得被改写", partBytes, partFile.readBytes())

        // 重复恢复仍保持 FAILED 并保留字幕与 .part 残片
        val repRepeat = coord.recoverAll()
        assertEquals(1, repRepeat.outcomes.size)
        assertEquals(RecoveryStates.FAILED, store.sessions[sid]!!.recoveryState)
        assertTrue(store.utterances.any { it.id == "u_keep" })
        assertTrue("重复恢复后仍须保留 .part 残片", partFile.exists())
        assertArrayEquals(partBytes, partFile.readBytes())

        // FAILED 孤儿会话允许用户显式删除，并连带清理保留的 .part
        val delRes = coord.deleteSession(sid)
        assertEquals(DeleteSessionResult.Deleted, delRes)
        assertTrue("用户显式删除会话后应清理 .part 残片", !partFile.exists())
    }

    @Test
    fun `recoverAll returns PENDING_RECOVERY and keeps segments when fsync of merged recovery tmp fails`() = runBlocking {
        val root = tempFolder.newFolder("files_fsync_fail")
        val target = File(root, "recordings/rec_fsync.m4a")
        val fops = FakeFileOps(failFsyncPaths = mutableSetOf("${target.name}.recover.tmp"))
        val muxer = FakeMuxer(validFiles = mutableSetOf("seg_000000.m4a"))
        val store = InMemoryStore(root, fops)
        val coord = SessionStorageCoordinator(store, muxer, nowMs = { 9_000L })

        val sid = "orphan_fsync"
        val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }
        val seg0 = File(segDir, "seg_000000.m4a").apply { writeText("ok") }
        store.sessions[sid] = SessionEntity(sid, "DAILY", "MIC", "fsync", 1_000L, endedAt = null, audioPath = target.absolutePath)
        store.segments["s0"] = AudioSegmentEntity("s0", sid, 0, seg0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1_000L)

        val rep = coord.recoverAll()
        val out = rep.outcomes.single()
        assertTrue(!out.recovered)
        assertEquals(RecoveryStatus.PENDING_RECOVERY, out.status)
        assertEquals(RecoveryStates.PENDING_RECOVERY, store.sessions[sid]!!.recoveryState)
        assertTrue("fsync 失败时不得覆盖目标文件", !target.exists())
        assertTrue("fsync 失败时必须保留唯一可恢复分段", seg0.exists())
        assertTrue("临时文件应已删除", !File(target.parentFile, "${target.name}.recover.tmp").exists())
    }

    @Test
    fun `RecordingSegmentAuditor covers complete missing head middle tail corrupt and fault anomalies`() {
        fun seg(idx: Int, start: Long = idx * 32_000L, end: Long = (idx + 1) * 32_000L, state: String = AudioSegmentStates.FINALIZED) =
            AudioSegmentEntity("s$idx", "sid", idx, "/f/seg_$idx.m4a", start, end, start / 16L, end / 16L, state, 1_000L)

        // 1. 正常连续分段
        val s0 = seg(0); val s1 = seg(1); val s2 = seg(2)
        val ok = RecordingSegmentAuditor.audit(listOf(s0, s1, s2), setOf("s0", "s1", "s2"), explicitExpectedEndSample = 96_000L)
        assertTrue(ok.isComplete)
        assertTrue(ok.gaps.isEmpty())
        assertTrue(ok.anomalies.isEmpty())

        // 2. 首段缺失
        val missHead = RecordingSegmentAuditor.audit(listOf(s1, s2), setOf("s1", "s2"), explicitExpectedEndSample = 96_000L)
        assertTrue(!missHead.isComplete)
        assertEquals(0L, missHead.gaps.first().startSample)
        assertEquals(32_000L, missHead.gaps.first().endSample)

        // 3. 中间分段缺失
        val missMid = RecordingSegmentAuditor.audit(listOf(s0, s2), setOf("s0", "s2"), explicitExpectedEndSample = 96_000L)
        assertTrue(!missMid.isComplete)
        assertEquals(32_000L, missMid.gaps.single().startSample)
        assertEquals(64_000L, missMid.gaps.single().endSample)

        // 4. 尾段缺失
        val missTail = RecordingSegmentAuditor.audit(listOf(s0, s1), setOf("s0", "s1"), explicitExpectedEndSample = 96_000L)
        assertTrue(!missTail.isComplete)
        assertEquals(64_000L, missTail.gaps.single().startSample)
        assertEquals(96_000L, missTail.gaps.single().endSample)

        // 5. 中间分段损坏
        val s1Bad = seg(1, state = AudioSegmentStates.CORRUPT)
        val corruptMid = RecordingSegmentAuditor.audit(listOf(s0, s1Bad, s2), setOf("s0", "s2"), explicitExpectedEndSample = 96_000L)
        assertTrue(!corruptMid.isComplete)
        assertEquals(PendingAudioReasons.SEGMENT_CORRUPT, corruptMid.gaps.single().reason)

        // 6. 仅前面正常，后续编码器熔断 / 末段 close 失败 / 停录超时 / 末尾丢帧
        val faulted = RecordingSegmentAuditor.audit(
            allSegments = listOf(s0),
            validSegmentIds = setOf("s0"),
            explicitExpectedEndSample = 32_000L,
            hadEncoderFault = true
        )
        assertTrue(!faulted.isComplete)
        assertTrue("ENCODER_FAULT" in faulted.anomalies)

        val closeFail = RecordingSegmentAuditor.audit(listOf(s0), setOf("s0"), 32_000L, hadCloseFailure = true)
        assertTrue(!closeFail.isComplete)
        assertTrue("SEGMENT_CLOSE_FAILED" in closeFail.anomalies)

        val stopTimeout = RecordingSegmentAuditor.audit(listOf(s0), setOf("s0"), 32_000L, hadStopTimeout = true)
        assertTrue(!stopTimeout.isComplete)
        assertTrue("STOP_DRAIN_TIMEOUT" in stopTimeout.anomalies)

        val tailDrop = RecordingSegmentAuditor.audit(
            allSegments = listOf(s0),
            validSegmentIds = setOf("s0"),
            explicitExpectedEndSample = 48_000L,
            recordedLossGaps = listOf(SampleSpan(32_000L, 48_000L, PendingAudioReasons.ENCODE_QUEUE_DROP))
        )
        assertTrue(!tailDrop.isComplete)
        assertEquals(PendingAudioReasons.ENCODE_QUEUE_DROP, tailDrop.gaps.single().reason)
    }

    @Test
    fun `recoverAll handles partial recovery db failure repeat recovery and incomplete main file`() = runBlocking {
        val root = tempFolder.newFolder("files_partial_r01")
        val muxer = FakeMuxer()
        val store = InMemoryStore(root)
        val coord = SessionStorageCoordinator(store, muxer, nowMs = { 20_000L })

        // A: 合并完成但 DB 事务失败 -> PENDING_RECOVERY 且保留分段
        val sidTx = "tx_fail"
        val segDirTx = File(root, "sessions/$sidTx/segments").apply { mkdirs() }
        val txSeg0 = File(segDirTx, "seg_000000.m4a").apply { writeText("ok0") }
        val txTarget = File(root, "recordings/rec_tx.m4a")
        muxer.validFiles += txSeg0.name
        muxer.durationsMs[txSeg0.name] = 2_000L
        store.sessions[sidTx] = SessionEntity(sidTx, "DAILY", "MIC", "tx", 1_000L, endedAt = null, audioPath = txTarget.absolutePath)
        store.segments["tx0"] = AudioSegmentEntity("tx0", sidTx, 0, txSeg0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1_000L)
        store.failTransaction = true
        val txOut = coord.recoverSession(sidTx)!!
        assertEquals(RecoveryStatus.PENDING_RECOVERY, txOut.status)
        assertTrue(!txOut.recovered)
        assertTrue("DB 事务失败必须保留分段", txSeg0.exists())
        store.failTransaction = false

        // B: 缺少中间 seg_000001 -> PARTIAL、保留有效分段，且重复恢复仍为 PARTIAL 不误升 COMPLETE
        val sidPart = "partial_1"
        val segDirP = File(root, "sessions/$sidPart/segments").apply { mkdirs() }
        val p0 = File(segDirP, "seg_000000.m4a").apply { writeText("p0") }
        val p2 = File(segDirP, "seg_000002.m4a").apply { writeText("p2_untracked") }
        val pTarget = File(root, "recordings/rec_partial_1.m4a")
        muxer.validFiles.addAll(listOf(p0.name, p2.name))
        muxer.durationsMs[p0.name] = 2_000L
        muxer.durationsMs[p2.name] = 2_000L
        muxer.mergeResult = M4aProbeResult(valid = true, durationMs = 6_000L, seekable = true)
        store.sessions[sidPart] = SessionEntity(sidPart, "DAILY", "MIC", "part", 1_000L, endedAt = null, audioPath = pTarget.absolutePath)
        store.segments["p0"] = AudioSegmentEntity("p0", sidPart, 0, p0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1_000L)

        val pOut1 = coord.recoverSession(sidPart)!!
        assertEquals(RecoveryStatus.PARTIAL, pOut1.status)
        assertTrue(!pOut1.recovered)
        assertEquals(RecoveryStates.RECOVERED_PARTIAL, store.sessions[sidPart]!!.recoveryState)
        assertTrue("部分恢复必须保留有效分段 p0", p0.exists())
        assertTrue("部分恢复必须保留有效分段 p2", p2.exists())
        assertTrue("缺失中间段必须落盘 BLANK_OR_FAILED gap 行", store.pendingRanges.values.any { it.sessionId == sidPart && it.startSample == 32_000L && it.endSample == 64_000L && it.processingState == ProcessingStates.BLANK_OR_FAILED })

        // 重复恢复：仍为 PARTIAL，且不重复产生 gap 行
        val gapCountBefore = store.pendingRanges.values.count { it.sessionId == sidPart }
        val pOut2 = coord.recoverSession(sidPart)!!
        assertEquals(RecoveryStatus.PARTIAL, pOut2.status)
        assertTrue(!pOut2.recovered)
        assertEquals(gapCountBefore, store.pendingRanges.values.count { it.sessionId == sidPart })

        // C: 主文件可播放但实际时长不足（声称 10s，实仅 4s）-> 不得报 COMPLETE
        val sidShort = "short_main"
        val shortTarget = File(root, "recordings/short.m4a").apply { parentFile?.mkdirs(); writeText("short_playable") }
        muxer.validFiles += shortTarget.name
        muxer.durationsMs[shortTarget.name] = 4_000L
        store.sessions[sidShort] = SessionEntity(sidShort, "DAILY", "MIC", "short", 1_000L, endedAt = null, durationMs = 10_000L, audioPath = shortTarget.absolutePath)
        val shortOut = coord.recoverSession(sidShort)!!
        assertEquals(RecoveryStatus.PARTIAL, shortOut.status)
        assertTrue(!shortOut.recovered)
        assertTrue("MAIN_AUDIO_DURATION_SHORT" in shortOut.anomalies)
    }

    @Test
    fun `cleanupExpiredDailyAudio skips RECOVERED_PARTIAL and sessions with persisted pending ranges`() = runBlocking {
        val root = tempFolder.newFolder("files_cleanup_guard")
        val muxer = FakeMuxer()
        val store = InMemoryStore(root)
        val now = 10 * 24L * 60L * 60L * 1000L
        val oldEnd = 1_000L
        val coord = SessionStorageCoordinator(store, muxer, nowMs = { now })

        val fPart = File(root, "recordings/part.m4a").apply { parentFile?.mkdirs(); writeText("keep") }
        val fStale = File(root, "recordings/stale.m4a").apply { parentFile?.mkdirs(); writeText("keep2") }
        store.sessions["s_part"] = SessionEntity("s_part", "DAILY", "MIC", "p", oldEnd, endedAt = oldEnd, audioPath = fPart.absolutePath, recoveryState = RecoveryStates.RECOVERED_PARTIAL)
        store.sessions["s_stale"] = SessionEntity("s_stale", "DAILY", "MIC", "st", oldEnd, endedAt = oldEnd, audioPath = fStale.absolutePath, pendingCatchUpCount = 0)
        store.pendingRanges["r_stale"] = PendingAudioRangeEntity("r_stale", "s_stale", 0, 0L, 16_000L, 0L, 1_000L, null, null, null, PendingAudioReasons.RECOVERY, ProcessingStates.PENDING_AUDIO, null, oldEnd, oldEnd)

        val res = coord.cleanupExpiredDailyAudio(retentionDays = 7)
        assertEquals(0, res.cleanedCount)
        assertTrue(fPart.exists())
        assertTrue(fStale.exists())
    }

    @Test
    fun `SegmentTimelinePlanner prevents cumulative AAC-LC padding drift over 300 segments`() {
        val segs300 = (0 until 300).map { idx ->
            val start = idx * 32_000L
            val end = start + 32_000L
            M4aMergeSegment(File("seg_$idx.m4a"), start, end, start / 16L, end / 16L)
        }
        val plan = SegmentTimelinePlanner.planExactTimeline(segs300)
        assertNotNull(plan)
        assertEquals(300, plan!!.size)
        var naivePaddedSamples = 0L
        var totalExactSamples = 0L
        var plannedEndPtsUs = 0L
        for ((idx, step) in plan.withIndex()) {
            assertTrue(step is SegmentTimelinePlanner.TimelineMergeStep.Segment)
            val seg = (step as SegmentTimelinePlanner.TimelineMergeStep.Segment).segment
            val baseUs = SegmentTimelinePlanner.computeSegmentBasePtsUs(seg.startSample, plannedEndPtsUs, 16_000)
            assertEquals(idx * 2_000_000L, baseUs)
            val expectedPadded = SegmentTimelinePlanner.expectedAacPaddedSampleCount(step.sampleCount)!!
            assertEquals(34_816L, expectedPadded)
            naivePaddedSamples += 32_768L
            val slice = SegmentTimelinePlanner.resolveVerifiedAacPcmSlice(
                decodedSampleCount = expectedPadded.toInt(),
                exactSampleCount = step.sampleCount,
                rawPacketCount = 34,
                encoderDelaySamples = 0
            )
            assertEquals(SegmentTimelinePlanner.VerifiedPcmSlice(2048, 32_000), slice)
            totalExactSamples += slice!!.length.toLong()
            plannedEndPtsUs = baseUs + (slice.length.toLong() * 1_000_000L) / 16_000L
        }
        assertEquals(9_600_000L, totalExactSamples)
        assertEquals(600_000_000L, plannedEndPtsUs)
        assertEquals(14_400_000L, ((naivePaddedSamples - totalExactSamples) * 1_000_000L) / 16_000L) // +14.4s drift avoided

        // 真实 sample_da_speech.wav 尾段 (85756 - 64000 = 21756) 与极短尾段
        assertEquals(24_576L, SegmentTimelinePlanner.expectedAacPaddedSampleCount(21_756L))
        assertEquals(
            SegmentTimelinePlanner.VerifiedPcmSlice(2048, 21_756),
            SegmentTimelinePlanner.resolveVerifiedAacPcmSlice(24_576, 21_756L, rawPacketCount = 24)
        )
        assertEquals(
            SegmentTimelinePlanner.VerifiedPcmSlice(2048, 17),
            SegmentTimelinePlanner.resolveVerifiedAacPcmSlice(3_072, 17L, rawPacketCount = 3)
        )
        assertEquals(
            SegmentTimelinePlanner.VerifiedPcmSlice(2048, 1),
            SegmentTimelinePlanner.resolveVerifiedAacPcmSlice(3_072, 1L, rawPacketCount = 3)
        )
        // 解码器已去前导/尾填充得精确 n 也允许；1024 整数倍无延迟且包数仅等于帧数时拒认以防误放截包
        assertEquals(
            SegmentTimelinePlanner.VerifiedPcmSlice(0, 32_000),
            SegmentTimelinePlanner.resolveVerifiedAacPcmSlice(32_000, 32_000L, rawPacketCount = 34)
        )
        assertEquals(
            SegmentTimelinePlanner.VerifiedPcmSlice(0, 32_768),
            SegmentTimelinePlanner.resolveVerifiedAacPcmSlice(32_768, 32_768L, rawPacketCount = 34)
        )
        assertNull(
            SegmentTimelinePlanner.resolveVerifiedAacPcmSlice(32_768, 32_768L, rawPacketCount = 32, encoderDelaySamples = 0)
        )
        // 截包 (32768)、未知前导布局 (33792) 或多余包 (35840) 必须拒绝
        assertNull(SegmentTimelinePlanner.resolveVerifiedAacPcmSlice(32_768, 32_000L, rawPacketCount = 32))
        assertNull(SegmentTimelinePlanner.resolveVerifiedAacPcmSlice(33_792, 32_000L, rawPacketCount = 33))
        assertNull(SegmentTimelinePlanner.resolveVerifiedAacPcmSlice(35_840, 32_000L, rawPacketCount = 35))

        // 保留首部与中间时间轴空洞，不压缩；拒绝重叠/无效/估算/超限段
        val withGaps = SegmentTimelinePlanner.planExactTimeline(
            listOf(
                M4aMergeSegment(File("s2.m4a"), 64_000L, 85_756L, 4_000L, 5_359L),
                M4aMergeSegment(File("s1.m4a"), 16_000L, 32_000L, 1_000L, 2_000L)
            )
        )!!
        assertEquals(
            listOf(
                SegmentTimelinePlanner.TimelineMergeStep.Gap(0L, 16_000L),
                SegmentTimelinePlanner.TimelineMergeStep.Segment(M4aMergeSegment(File("s1.m4a"), 16_000L, 32_000L, 1_000L, 2_000L)),
                SegmentTimelinePlanner.TimelineMergeStep.Gap(32_000L, 64_000L),
                SegmentTimelinePlanner.TimelineMergeStep.Segment(M4aMergeSegment(File("s2.m4a"), 64_000L, 85_756L, 4_000L, 5_359L))
            ),
            withGaps
        )
        assertNull(
            SegmentTimelinePlanner.planExactTimeline(
                listOf(
                    M4aMergeSegment(File("a.m4a"), 0L, 32_000L, 0L, 2_000L),
                    M4aMergeSegment(File("b.m4a"), 31_999L, 64_000L, 1_999L, 4_000L)
                )
            )
        )
        assertNull(
            SegmentTimelinePlanner.planExactTimeline(
                listOf(M4aMergeSegment(File("est.m4a"), 0L, 32_000L, 0L, 2_000L, sampleRangeKnown = false))
            )
        )
        assertNull(
            SegmentTimelinePlanner.planExactTimeline(
                listOf(M4aMergeSegment(File("bad.m4a"), 32_000L, 32_000L, 2_000L, 2_000L))
            )
        )
        assertNull(
            SegmentTimelinePlanner.planExactTimeline(
                listOf(M4aMergeSegment(File("huge.m4a"), 0L, SegmentTimelinePlanner.MAX_PCM_SEGMENT_SAMPLES + 1L, 0L, 31_000L))
            )
        )
    }

    @Test
    fun `SampleSpanOps handles overlap, adjacency, clamping and subtraction accurately`() {
        val norm = SampleSpanOps.normalize(
            listOf(
                SampleSpan(100L, 200L, "A"),
                SampleSpan(200L, 300L, "B"),
                SampleSpan(150L, 250L, "C"),
                SampleSpan(400L, 400L, "EMPTY")
            ),
            mergeAdjacent = false
        )
        assertEquals(
            listOf(SampleSpan(100L, 300L, "A")),
            norm
        )
        val normDisjoint = SampleSpanOps.normalize(
            listOf(
                SampleSpan(100L, 200L, "A"),
                SampleSpan(200L, 300L, "B"),
                SampleSpan(400L, 400L, "EMPTY")
            ),
            mergeAdjacent = false
        )
        assertEquals(
            listOf(SampleSpan(100L, 200L, "A"), SampleSpan(200L, 300L, "B")),
            normDisjoint
        )
        val mergedSame = SampleSpanOps.normalize(
            listOf(
                SampleSpan(0L, 100L, "A"),
                SampleSpan(100L, 200L, "A"),
                SampleSpan(200L, 300L, "B")
            ),
            mergeAdjacent = true,
            mergeOnlySameReason = true
        )
        assertEquals(
            listOf(SampleSpan(0L, 200L, "A"), SampleSpan(200L, 300L, "B")),
            mergedSame
        )
        assertEquals(
            listOf(SampleSpan(50L, 150L, "A")),
            SampleSpanOps.clamp(listOf(SampleSpan(0L, 200L, "A")), 50L, 150L)
        )
        val diff = SampleSpanOps.subtract(
            listOf(SampleSpan(0L, 1_000L, "BASE")),
            listOf(SampleSpan(100L, 300L, "X"), SampleSpan(250L, 400L, "Y"), SampleSpan(900L, 1_200L, "Z"))
        )
        assertEquals(
            listOf(SampleSpan(0L, 100L, "BASE"), SampleSpan(400L, 900L, "BASE")),
            diff
        )
        assertTrue(!RecordingSegmentAuditor.isLossGapReason(PendingAudioReasons.PLAYBACK_MUTE_SILENCE))
        assertTrue(RecordingSegmentAuditor.isIntentionalSilenceReason(PendingAudioReasons.PLAYBACK_MUTE_SILENCE))
    }

    @Test
    fun `recoverAll detects middle unreconciled audio before later pending or committed records`() = runBlocking {
        val root = tempFolder.newFolder("files_s04_mid")
        val muxer = FakeMuxer()
        val store = InMemoryStore(root)
        val coord = SessionStorageCoordinator(store, muxer, nowMs = { 50_000L })

        // 场景 1：0-20s 已提交，20-40s 未登记有效音频，40-60s 已有 PENDING_AUDIO 记录
        val sid1 = "s04_mid_pending"
        val f1 = File(root, "recordings/s04_1.m4a").apply { parentFile?.mkdirs(); writeText("ok60") }
        muxer.validFiles += f1.name
        muxer.durationsMs[f1.name] = 60_000L
        store.sessions[sid1] = SessionEntity(sid1, "DAILY", "MIC", "m1", 1_000L, endedAt = null, durationMs = 60_000L, audioPath = f1.absolutePath)
        store.utterances += UtteranceEntity(
            id = "u0_20", sessionId = sid1, seqIndex = 1, startMs = 0L, endMs = 20_000L,
            speakerClusterId = "A", danishRaw = "hej", danishCorrected = "hej", chineseTranslation = "你好",
            translationState = TranslationStates.DONE, avgConfidence = 0.9f, isLowConfidence = false,
            isKeywordAlerted = false, embeddingBlob = null, sourceLang = "da", processingState = ProcessingStates.COMMITTED
        )
        store.pendingRanges["p40_60"] = PendingAudioRangeEntity(
            "p40_60", sid1, 2, 40L * 16_000L, 60L * 16_000L, 40_000L, 60_000L,
            "en", "zh", "SENSEVOICE_ZH_EN", PendingAudioReasons.THERMAL_L3,
            ProcessingStates.PENDING_AUDIO, null, 1_000L, 1_000L
        )
        val o1 = coord.recoverSession(sid1)!!
        assertEquals(RecoveryStatus.COMPLETE, o1.status)
        val added1 = store.pendingRanges.values.single { it.sessionId == sid1 && it.id != "p40_60" }
        assertEquals(20L * 16_000L, added1.startSample)
        assertEquals(40L * 16_000L, added1.endSample)
        assertEquals(PendingAudioReasons.RECOVERY_UNVERIFIED, added1.reason)
        assertEquals("RECOVERY_NEEDS_VAD_SCREEN", added1.failureReason)
        assertNull(added1.sourceLang)
        assertEquals(1, added1.seqIndex)

        // 场景 2：0-20s 已提交，20-40s 未登记，40-60s 已有 COMMITTED 字幕（且包含用户手工修改）
        val sid2 = "s04_mid_committed"
        val f2 = File(root, "recordings/s04_2.m4a").apply { writeText("ok60_2") }
        muxer.validFiles += f2.name
        muxer.durationsMs[f2.name] = 60_000L
        store.sessions[sid2] = SessionEntity(sid2, "DAILY", "MIC", "m2", 1_000L, endedAt = null, durationMs = 60_000L, audioPath = f2.absolutePath)
        store.utterances += UtteranceEntity(
            id = "u2_0", sessionId = sid2, seqIndex = 1, startMs = 0L, endMs = 20_000L,
            speakerClusterId = "A", danishRaw = "a", danishCorrected = "人工修订A", chineseTranslation = "译A",
            translationState = TranslationStates.DONE, avgConfidence = 0.9f, isLowConfidence = false,
            isKeywordAlerted = false, embeddingBlob = null, sourceLang = "da", processingState = ProcessingStates.COMMITTED
        )
        store.utterances += UtteranceEntity(
            id = "u2_40", sessionId = sid2, seqIndex = 2, startMs = 40_000L, endMs = 60_000L,
            speakerClusterId = "A", danishRaw = "b", danishCorrected = "b", chineseTranslation = "译B",
            translationState = TranslationStates.DONE, avgConfidence = 0.9f, isLowConfidence = false,
            isKeywordAlerted = false, embeddingBlob = null, sourceLang = "en", processingState = ProcessingStates.COMMITTED
        )
        coord.recoverSession(sid2)
        val added2 = store.pendingRanges.values.single { it.sessionId == sid2 }
        assertEquals(20L * 16_000L, added2.startSample)
        assertEquals(40L * 16_000L, added2.endSample)
        assertNull(added2.sourceLang)
        // 重复恢复幂等且不覆盖用户人工修订
        val o2Repeat = coord.recoverSession(sid2)!!
        assertEquals(0, o2Repeat.pendingRangeCount)
        assertEquals(1, store.pendingRanges.values.count { it.sessionId == sid2 })
        assertEquals("人工修订A", store.utterances.first { it.id == "u2_0" }.danishCorrected)

        // 场景 3：多个不相邻中间缺口 [10-20s), [30-40s), [50-60s)
        val sid3 = "s04_multi_mid"
        val f3 = File(root, "recordings/s04_3.m4a").apply { writeText("ok60_3") }
        muxer.validFiles += f3.name
        muxer.durationsMs[f3.name] = 60_000L
        store.sessions[sid3] = SessionEntity(sid3, "DAILY", "MIC", "m3", 1_000L, endedAt = null, durationMs = 60_000L, audioPath = f3.absolutePath)
        listOf(0L to 10_000L, 20_000L to 30_000L, 40_000L to 50_000L).forEachIndexed { idx, (s, e) ->
            store.utterances += UtteranceEntity(
                id = "u3_$idx", sessionId = sid3, seqIndex = idx + 1, startMs = s, endMs = e,
                speakerClusterId = "A", danishRaw = "t$idx", danishCorrected = "t$idx", chineseTranslation = "z$idx",
                translationState = TranslationStates.DONE, avgConfidence = 0.9f, isLowConfidence = false,
                isKeywordAlerted = false, embeddingBlob = null, sourceLang = if (idx % 2 == 0) "da" else "en",
                processingState = ProcessingStates.COMMITTED
            )
        }
        coord.recoverSession(sid3)
        val added3 = store.pendingRanges.values.filter { it.sessionId == sid3 }.sortedBy { it.startSample }
        assertEquals(
            listOf(10_000L to 20_000L, 30_000L to 40_000L, 50_000L to 60_000L),
            added3.map { it.startMs to it.endMs }
        )
        assertTrue(added3.all { it.sourceLang == null && it.reason == PendingAudioReasons.RECOVERY_UNVERIFIED })
    }

    @Test
    fun `recoverAll excludes known loss gaps, handles partial overlap, interrupted retry, and unknown-lang full audio`() = runBlocking {
        val root = tempFolder.newFolder("files_s04_edge")
        val muxer = FakeMuxer()
        val store = InMemoryStore(root)
        val coord = SessionStorageCoordinator(store, muxer, nowMs = { 60_000L })

        // 1. 中间存在真实 ENCODE_QUEUE_DROP 丢音（即使主文件已补静音满 60s）-> 不生成 RECOVERY_UNVERIFIED，保持 RECOVERED_PARTIAL
        val sidLoss = "s04_loss"
        val fLoss = File(root, "recordings/loss60.m4a").apply { parentFile?.mkdirs(); writeText("padded60") }
        muxer.validFiles += fLoss.name
        muxer.durationsMs[fLoss.name] = 60_000L
        store.sessions[sidLoss] = SessionEntity(sidLoss, "DAILY", "MIC", "loss", 1_000L, endedAt = null, durationMs = 60_000L, audioPath = fLoss.absolutePath)
        store.utterances += UtteranceEntity(
            id = "ul_0", sessionId = sidLoss, seqIndex = 1, startMs = 0L, endMs = 20_000L,
            speakerClusterId = "A", danishRaw = "a", danishCorrected = "a", chineseTranslation = "a",
            translationState = TranslationStates.DONE, avgConfidence = 0.9f, isLowConfidence = false,
            isKeywordAlerted = false, embeddingBlob = null, sourceLang = "da", processingState = ProcessingStates.COMMITTED
        )
        store.utterances += UtteranceEntity(
            id = "ul_40", sessionId = sidLoss, seqIndex = 2, startMs = 40_000L, endMs = 60_000L,
            speakerClusterId = "A", danishRaw = "b", danishCorrected = "b", chineseTranslation = "b",
            translationState = TranslationStates.DONE, avgConfidence = 0.9f, isLowConfidence = false,
            isKeywordAlerted = false, embeddingBlob = null, sourceLang = "da", processingState = ProcessingStates.COMMITTED
        )
        store.pendingRanges["gap_20_40"] = PendingAudioRangeEntity(
            "gap_20_40", sidLoss, 9, 20L * 16_000L, 40L * 16_000L, 20_000L, 40_000L,
            null, null, null, PendingAudioReasons.ENCODE_QUEUE_DROP,
            ProcessingStates.BLANK_OR_FAILED, "RECORDING_GAP_DETECTED", 1_000L, 1_000L
        )
        val outLoss = coord.recoverSession(sidLoss)!!
        assertEquals(RecoveryStatus.PARTIAL, outLoss.status)
        assertEquals(RecoveryStates.RECOVERED_PARTIAL, store.sessions[sidLoss]!!.recoveryState)
        assertTrue(store.pendingRanges.values.none { it.sessionId == sidLoss && it.reason == PendingAudioReasons.RECOVERY_UNVERIFIED })

        // 2. 已提交区间 [0, 25s) 与待处理区间 [20, 40s) 部分重叠 -> 仅生成 [40, 60s)
        val sidOv = "s04_overlap"
        val fOv = File(root, "recordings/ov60.m4a").apply { writeText("ov60") }
        muxer.validFiles += fOv.name
        muxer.durationsMs[fOv.name] = 60_000L
        store.sessions[sidOv] = SessionEntity(sidOv, "DAILY", "MIC", "ov", 1_000L, endedAt = null, durationMs = 60_000L, audioPath = fOv.absolutePath)
        store.utterances += UtteranceEntity(
            id = "uo_0", sessionId = sidOv, seqIndex = 1, startMs = 0L, endMs = 25_000L,
            speakerClusterId = "A", danishRaw = "a", danishCorrected = "a", chineseTranslation = "a",
            translationState = TranslationStates.DONE, avgConfidence = 0.9f, isLowConfidence = false,
            isKeywordAlerted = false, embeddingBlob = null, sourceLang = "da", processingState = ProcessingStates.COMMITTED
        )
        store.pendingRanges["po_20_40"] = PendingAudioRangeEntity(
            "po_20_40", sidOv, 2, 20L * 16_000L, 40L * 16_000L, 20_000L, 40_000L,
            "en", "zh", "SENSEVOICE_ZH_EN", PendingAudioReasons.THERMAL_L3,
            ProcessingStates.PENDING_AUDIO, null, 1_000L, 1_000L
        )
        coord.recoverSession(sidOv)
        val addedOv = store.pendingRanges.values.single { it.sessionId == sidOv && it.id != "po_20_40" }
        assertEquals(40_000L, addedOv.startMs)
        assertEquals(60_000L, addedOv.endMs)

        // 3. 恢复途中 DB 事务中断后重试 + 仅有完整音频且历史语向未知
        val sidUnk = "s04_unk_retry"
        val fUnk = File(root, "recordings/unk30.m4a").apply { writeText("unk30") }
        muxer.validFiles += fUnk.name
        muxer.durationsMs[fUnk.name] = 30_000L
        store.sessions[sidUnk] = SessionEntity(sidUnk, "DAILY", "MIC", "unk", 1_000L, endedAt = null, durationMs = 30_000L, audioPath = fUnk.absolutePath)
        store.failTransaction = true
        val failOut = coord.recoverSession(sidUnk)!!
        assertEquals(RecoveryStatus.PENDING_RECOVERY, failOut.status)
        assertTrue(store.pendingRanges.values.none { it.sessionId == sidUnk })
        store.failTransaction = false
        val okOut = coord.recoverSession(sidUnk)!!
        assertEquals(RecoveryStatus.COMPLETE, okOut.status)
        val unkRange = store.pendingRanges.values.single { it.sessionId == sidUnk }
        assertEquals(0L, unkRange.startSample)
        assertEquals(30L * 16_000L, unkRange.endSample)
        assertNull(unkRange.sourceLang)
        assertEquals(PendingAudioReasons.RECOVERY_UNVERIFIED, unkRange.reason)
        // 再次重跑幂等
        assertEquals(0, coord.recoverSession(sidUnk)!!.pendingRangeCount)
        assertEquals(1, store.pendingRanges.values.count { it.sessionId == sidUnk })
    }

    @Test
    fun `T03 short unreconciled spans below 200ms are classified, preserved, and idempotent across cold-start recovery`() = runBlocking {
        val root = tempFolder.newFolder("files_t03_short")
        val muxer = FakeMuxer()
        val store = InMemoryStore(root)
        val coord = SessionStorageCoordinator(store, muxer, nowMs = { 70_000L })

        // 覆盖: <1ms(0.5ms=8样本)、head [0,120ms)、中间 [2000,2150ms) 位于 DA/EN 切换之间、
        // 恰好 200ms [4000,4200ms)、大于 200ms [6000,6250ms)、紧邻 ENCODE_QUEUE_DROP、tail [9880,10000ms)
        val sid = "t03_spans"
        val f = File(root, "recordings/t03_10s.m4a").apply { parentFile?.mkdirs(); writeText("ok10") }
        muxer.validFiles += f.name
        muxer.durationsMs[f.name] = 10_000L
        store.sessions[sid] = SessionEntity(sid, "DAILY", "MIC", "t03", 1_000L, endedAt = null, durationMs = 10_000L, audioPath = f.absolutePath)
        store.utterances += listOf(
            UtteranceEntity("u1", sid, 1, 120L, 2_000L, "A", "a", "a", "a", TranslationStates.DONE, 0.9f, false, false, null, "da", processingState = ProcessingStates.COMMITTED),
            UtteranceEntity("u2", sid, 2, 2_150L, 4_000L, "A", "b", "b", "b", TranslationStates.DONE, 0.9f, false, false, null, "en", processingState = ProcessingStates.COMMITTED),
            UtteranceEntity("u3", sid, 3, 4_200L, 6_000L, "A", "c", "c", "c", TranslationStates.DONE, 0.9f, false, false, null, "da", processingState = ProcessingStates.COMMITTED),
            UtteranceEntity("u4", sid, 4, 6_250L, 9_500L, "A", "d", "d", "d", TranslationStates.DONE, 0.9f, false, false, null, "da", processingState = ProcessingStates.COMMITTED)
        )
        // 真实丢失区间 [9500, 9880ms) 与尾部 120ms [9880, 10000ms) 相邻，另有 0.5ms 残差测试
        store.pendingRanges["gap_9500_9880"] = PendingAudioRangeEntity(
            "gap_9500_9880", sid, 9, 9_500L * 16L, 9_880L * 16L, 9_500L, 9_880L,
            null, null, null, PendingAudioReasons.ENCODE_QUEUE_DROP,
            ProcessingStates.BLANK_OR_FAILED, "RECORDING_GAP_DETECTED", 1_000L, 1_000L
        )

        val out1 = coord.recoverSession(sid)!!
        assertEquals(RecoveryStatus.PARTIAL, out1.status)
        val rows = store.pendingRanges.values
            .filter { it.sessionId == sid && !RecordingSegmentAuditor.isLossGapReason(it.reason) }
            .sortedBy { it.startSample }
        assertEquals(5, rows.size)
        assertTrue(store.pendingRanges.values.any { it.sessionId == sid && RecordingSegmentAuditor.isLossGapReason(it.reason) && it.startSample == 9_500L * 16L && it.endSample == 9_880L * 16L })

        // head [0, 120ms) -> SHORT
        assertEquals(0L, rows[0].startSample)
        assertEquals(120L * 16L, rows[0].endSample)
        assertEquals(PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED, rows[0].reason)
        assertEquals(ProcessingStates.PENDING_AUDIO, rows[0].processingState)
        assertEquals("RECOVERY_SHORT_NEEDS_VAD_SCREEN", rows[0].failureReason)
        assertTrue(!RecordingSegmentAuditor.isLossGapReason(rows[0].reason))
        assertNull(rows[0].sourceLang)

        // mid [2000, 2150ms) between DA & EN -> SHORT, sourceLang = null
        assertEquals(2_000L * 16L, rows[1].startSample)
        assertEquals(2_150L * 16L, rows[1].endSample)
        assertEquals(PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED, rows[1].reason)
        assertNull(rows[1].sourceLang)

        // exact 200ms [4000, 4200ms) -> STANDARD RECOVERY_UNVERIFIED
        assertEquals(4_000L * 16L, rows[2].startSample)
        assertEquals(4_200L * 16L, rows[2].endSample)
        assertEquals(PendingAudioReasons.RECOVERY_UNVERIFIED, rows[2].reason)
        assertEquals("RECOVERY_NEEDS_VAD_SCREEN", rows[2].failureReason)

        // > 200ms [6000, 6250ms) -> STANDARD RECOVERY_UNVERIFIED
        assertEquals(6_000L * 16L, rows[3].startSample)
        assertEquals(6_250L * 16L, rows[3].endSample)
        assertEquals(PendingAudioReasons.RECOVERY_UNVERIFIED, rows[3].reason)

        // tail [9880, 10000ms) adjacent to loss gap -> SHORT, kept separate from gap
        assertEquals(9_880L * 16L, rows[4].startSample)
        assertEquals(10_000L * 16L, rows[4].endSample)
        assertEquals(PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED, rows[4].reason)

        // 模拟短区间被筛查为纯静音或 VAD 条件不足/空白后重复冷启动恢复 -> 幂等，不重复生成行，且不覆盖邻近人工修订字幕
        store.pendingRanges[rows[0].id] = rows[0].copy(
            processingState = ProcessingStates.BLANK_OR_FAILED,
            failureReason = "SILENCE_NO_SPEECH"
        )
        store.pendingRanges[rows[1].id] = rows[1].copy(
            processingState = ProcessingStates.PENDING_AUDIO,
            failureReason = "VAD_INSUFFICIENT_CONDITION:BELOW_MIN_SPEECH_DURATION"
        )
        store.pendingRanges[rows[4].id] = rows[4].copy(
            processingState = ProcessingStates.BLANK_OR_FAILED,
            failureReason = "SHORT_BELOW_STANDALONE_ASR_BLANK"
        )
        val editedIdx = store.utterances.indexOfFirst { it.id == "u1" }
        store.utterances[editedIdx] = store.utterances[editedIdx].copy(
            danishCorrected = "Manual edit preserved",
            chineseTranslation = "人工修订保留"
        )
        val out2 = coord.recoverSession(sid)!!
        assertEquals(0, out2.pendingRangeCount)
        assertEquals(
            5,
            store.pendingRanges.values.count { it.sessionId == sid && !RecordingSegmentAuditor.isLossGapReason(it.reason) }
        )
        assertEquals("VAD_INSUFFICIENT_CONDITION:BELOW_MIN_SPEECH_DURATION", store.pendingRanges[rows[1].id]?.failureReason)
        assertNull(store.pendingRanges[rows[1].id]?.sourceLang)
        assertEquals("SHORT_BELOW_STANDALONE_ASR_BLANK", store.pendingRanges[rows[4].id]?.failureReason)
        assertEquals("Manual edit preserved", store.utterances[editedIdx].danishCorrected)
        assertEquals("人工修订保留", store.utterances[editedIdx].chineseTranslation)

        // 验证 < 1 ms (8 样本 = 0.5 ms) 残差同样留痕且不虚增 PENDING_AUDIO 计数
        val sidSub = "t03_sub_ms"
        val fSub = File(root, "recordings/t03_sub.m4a").apply { writeText("oksub") }
        muxer.validFiles += fSub.name
        muxer.durationsMs[fSub.name] = 1_000L
        store.sessions[sidSub] = SessionEntity(sidSub, "DAILY", "MIC", "sub", 1_000L, endedAt = null, durationMs = 1_000L, audioPath = fSub.absolutePath)
        store.pendingRanges["r_cov_0_15992"] = PendingAudioRangeEntity(
            "r_cov_0_15992", sidSub, 0, 0L, 15_992L, 0L, 999L,
            "da", "zh", "PIANISSIMO_DA", PendingAudioReasons.THERMAL_L3,
            ProcessingStates.COMMITTED, null, 1_000L, 1_000L
        )
        val outSub = coord.recoverSession(sidSub)!!
        assertEquals(0, outSub.pendingRangeCount)
        val subRow = store.pendingRanges.values.single { it.sessionId == sidSub && it.id != "r_cov_0_15992" }
        assertEquals(15_992L, subRow.startSample)
        assertEquals(16_000L, subRow.endSample)
        assertEquals(PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED, subRow.reason)
        assertEquals(ProcessingStates.BLANK_OR_FAILED, subRow.processingState)
        assertEquals("SUB_MS_TIMESTAMP_ROUNDING", subRow.failureReason)
    }

    @Test
    fun `recoverAll never overwrites existing main audio and handles metadata-incomplete raw segments`() = runBlocking {
        val root = tempFolder.newFolder("files_keep_old_main")
        val muxer = FakeMuxer()
        val store = InMemoryStore(root)
        val coord = SessionStorageCoordinator(store, muxer, nowMs = { 80_000L })

        // 1. 已有可播旧主 + 目录仍有封口原段但 DB 无分段元数据：绝不覆盖旧主，不调用合并，保持原段并允许用户显式删除
        val sidPlay = "keep_old_playable"
        val segDirPlay = File(root, "sessions/$sidPlay/segments").apply { mkdirs() }
        val s0 = File(segDirPlay, "seg_000000.m4a").apply { writeText("raw0") }
        val s1 = File(segDirPlay, "seg_000001.m4a").apply { writeText("raw1") }
        val oldMain = File(root, "recordings/old_playable.m4a").apply {
            parentFile?.mkdirs()
            writeText("old_main_playable")
        }
        muxer.validFiles.addAll(listOf(s0.name, s1.name, oldMain.name))
        muxer.durationsMs[s0.name] = 2_000L
        muxer.durationsMs[s1.name] = 2_000L
        muxer.durationsMs[oldMain.name] = 3_920L
        store.sessions[sidPlay] = SessionEntity(sidPlay, "DAILY", "MIC", "old", 1_000L, endedAt = null, audioPath = oldMain.absolutePath)

        val outPlay1 = coord.recoverSession(sidPlay)!!
        assertEquals(RecoveryStatus.PARTIAL, outPlay1.status)
        assertTrue(!outPlay1.recovered)
        assertTrue(outPlay1.reusedExistingAudio)
        assertEquals(0, muxer.mergeCallCount)
        assertEquals("old_main_playable", oldMain.readText())
        assertTrue(s0.exists() && s1.exists())
        assertEquals(RecoveryStates.RECOVERED_PARTIAL, store.sessions[sidPlay]?.recoveryState)
        assertTrue("MERGED_COVERAGE_UNVERIFIED" in outPlay1.anomalies)
        assertTrue("SEGMENT_METADATA_INCOMPLETE" in outPlay1.anomalies)
        assertTrue(store.pendingRanges.values.none { it.sessionId == sidPlay && it.failureReason == "RECORDING_GAP_DETECTED" })
        assertEquals(AudioSegmentStates.FINALIZED_ESTIMATED, store.segments["seg_${sidPlay}_0"]?.state)
        assertEquals(AudioSegmentStates.FINALIZED_ESTIMATED, store.segments["seg_${sidPlay}_1"]?.state)

        // 重复恢复仍保持原主字节与原段不变
        val rangesBefore = store.pendingRanges.values.count { it.sessionId == sidPlay }
        val outPlay2 = coord.recoverSession(sidPlay)!!
        assertEquals(RecoveryStatus.PARTIAL, outPlay2.status)
        assertEquals(0, muxer.mergeCallCount)
        assertEquals("old_main_playable", oldMain.readText())
        assertEquals(rangesBefore, store.pendingRanges.values.count { it.sessionId == sidPlay })

        // 用户明确删除 RECOVERED_PARTIAL 会话应清理主文件与原段
        assertEquals(DeleteSessionResult.Deleted, coord.deleteSession(sidPlay))
        assertTrue(!oldMain.exists())
        assertTrue(!s0.exists() && !s1.exists())

        // 2. 已有不可播旧主 + 有效原段：严禁以未核实合并文件覆盖旧主，保持 PENDING_RECOVERY 与原段
        val sidBad = "keep_old_corrupt"
        val segDirBad = File(root, "sessions/$sidBad/segments").apply { mkdirs() }
        val b0 = File(segDirBad, "seg_000000.m4a").apply { writeText("raw_b0") }
        val badMain = File(root, "recordings/old_corrupt.m4a").apply { writeText("corrupt_old_main") }
        muxer.validFiles += b0.name
        muxer.durationsMs[b0.name] = 2_000L
        store.sessions[sidBad] = SessionEntity(sidBad, "DAILY", "MIC", "bad", 1_000L, endedAt = null, audioPath = badMain.absolutePath)
        store.segments["b0"] = AudioSegmentEntity("b0", sidBad, 0, b0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1_000L)

        val outBad = coord.recoverSession(sidBad)!!
        assertEquals(RecoveryStatus.PENDING_RECOVERY, outBad.status)
        assertTrue(!outBad.recovered)
        assertEquals(0, muxer.mergeCallCount)
        assertEquals("corrupt_old_main", badMain.readText())
        assertTrue(b0.exists())
        assertEquals(RecoveryStates.PENDING_RECOVERY, store.sessions[sidBad]?.recoveryState)
    }

    @Test
    fun `recoverAll handles merge exception, publish failure, db failure repeat, and cleanup guard for unmerged disk segments`() = runBlocking {
        val root = tempFolder.newFolder("files_fault_matrix")
        val targetPub = File(root, "recordings/rec_pub_fail.m4a")
        val fops = FakeFileOps(failRenameIfAbsentPaths = mutableSetOf(targetPub.name))
        val muxer = FakeMuxer()
        val store = InMemoryStore(root, fops)
        val now = 20L * 24 * 60 * 60 * 1000L
        val coord = SessionStorageCoordinator(store, muxer, nowMs = { now })

        // 1. 合并抛异常 -> PENDING_RECOVERY、清理 tmp、保留原段
        val sidExc = "merge_exc"
        val segDirExc = File(root, "sessions/$sidExc/segments").apply { mkdirs() }
        val e0 = File(segDirExc, "seg_000000.m4a").apply { writeText("e0") }
        val targetExc = File(root, "recordings/rec_exc.m4a")
        muxer.validFiles += e0.name
        muxer.durationsMs[e0.name] = 2_000L
        store.sessions[sidExc] = SessionEntity(sidExc, "DAILY", "MIC", "exc", 1_000L, endedAt = null, audioPath = targetExc.absolutePath)
        store.segments["e0"] = AudioSegmentEntity("e0", sidExc, 0, e0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1_000L)
        muxer.throwOnMerge = IOException("mux boom")
        val outExc = coord.recoverSession(sidExc)!!
        assertEquals(RecoveryStatus.PENDING_RECOVERY, outExc.status)
        assertTrue(!targetExc.exists())
        assertTrue(!File(targetExc.parentFile, "${targetExc.name}.recover.tmp").exists())
        assertTrue(e0.exists())
        muxer.throwOnMerge = null

        // 2. 发布失败（renameIfAbsent 返回 false）-> PENDING_RECOVERY、清理 tmp、保留原段
        val sidPub = "pub_fail"
        val segDirPub = File(root, "sessions/$sidPub/segments").apply { mkdirs() }
        val p0 = File(segDirPub, "seg_000000.m4a").apply { writeText("p0") }
        muxer.validFiles += p0.name
        muxer.durationsMs[p0.name] = 2_000L
        store.sessions[sidPub] = SessionEntity(sidPub, "DAILY", "MIC", "pub", 1_000L, endedAt = null, audioPath = targetPub.absolutePath)
        store.segments["p0"] = AudioSegmentEntity("p0", sidPub, 0, p0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1_000L)
        val outPub = coord.recoverSession(sidPub)!!
        assertEquals(RecoveryStatus.PENDING_RECOVERY, outPub.status)
        assertTrue(!targetPub.exists())
        assertTrue(!File(targetPub.parentFile, "${targetPub.name}.recover.tmp").exists())
        assertTrue(p0.exists())

        // 3. 首次发布成功但 DB 提交失败 -> PENDING_RECOVERY、不半提交 untracked DB 段；重试复用首份副本且不重新合并
        val sidTx = "tx_after_pub"
        val segDirTx = File(root, "sessions/$sidTx/segments").apply { mkdirs() }
        val t0 = File(segDirTx, "seg_000000.m4a").apply { writeText("t0") }
        val t1 = File(segDirTx, "seg_000001.m4a").apply { writeText("t1_untracked") }
        val targetTx = File(root, "recordings/rec_tx_pub.m4a")
        muxer.validFiles.addAll(listOf(t0.name, t1.name))
        muxer.durationsMs[t0.name] = 2_000L
        muxer.durationsMs[t1.name] = 2_000L
        store.sessions[sidTx] = SessionEntity(sidTx, "DAILY", "MIC", "tx", 1_000L, endedAt = null, audioPath = targetTx.absolutePath)
        store.segments["t0"] = AudioSegmentEntity("t0", sidTx, 0, t0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1_000L)
        val callsBeforeTx = muxer.mergeCallCount
        store.failTransaction = true
        val outTx1 = coord.recoverSession(sidTx)!!
        assertEquals(RecoveryStatus.PENDING_RECOVERY, outTx1.status)
        assertTrue(targetTx.exists())
        val firstPublishedContent = targetTx.readText()
        assertNull("DB 失败不得半提交未追踪分段", store.segments["seg_${sidTx}_1"])
        assertTrue(t0.exists() && t1.exists())

        store.failTransaction = false
        val outTx2 = coord.recoverSession(sidTx)!!
        assertEquals(RecoveryStatus.PARTIAL, outTx2.status)
        assertTrue(outTx2.reusedExistingAudio)
        assertEquals(callsBeforeTx + 1, muxer.mergeCallCount)
        assertEquals(firstPublishedContent, targetTx.readText())
        assertEquals(AudioSegmentStates.FINALIZED_ESTIMATED, store.segments["seg_${sidTx}_1"]?.state)
        assertTrue(t0.exists() && t1.exists())

        // 4. 自动清理：即便会话已标 RECOVERED 且无 audio_segments 行，只要目录仍有封口原段就必须跳过
        val sidLegacy = "legacy_with_disk_segs"
        val segDirLeg = File(root, "sessions/$sidLegacy/segments").apply { mkdirs() }
        val legSeg = File(segDirLeg, "seg_000000.m4a").apply { writeText("keep_seg") }
        val legMain = File(root, "recordings/leg_main.m4a").apply { writeText("keep_main") }
        store.sessions[sidLegacy] = SessionEntity(
            sidLegacy, "DAILY", "MIC", "leg", 1_000L, endedAt = 2_000L,
            audioPath = legMain.absolutePath, recoveryState = RecoveryStates.RECOVERED
        )
        val cleanRes = coord.cleanupExpiredDailyAudio(retentionDays = 7)
        assertEquals(0, cleanRes.cleanedCount)
        assertEquals(1, cleanRes.skippedCount)
        assertTrue(legMain.exists() && legSeg.exists())
    }

    @Test
    fun `historical pending deletions skip protected sessions and disk orphans while preserving explicit delete`() = runBlocking {
        val root = tempFolder.newFolder("files_hist_del_guard")
        val muxer = FakeMuxer()
        val store = InMemoryStore(root)
        val now = 30L * 24 * 60 * 60 * 1000L
        val oldEnd = 2_000L
        val coord = SessionStorageCoordinator(store, muxer, nowMs = { now })
        val recDir = File(root, "recordings").apply { mkdirs() }

        // 1. orphan（未结束 + 磁盘原段）：历史 SEGMENT_TEMP / AUDIO_CLEANUP 均禁止删
        val orphanSeg = File(root, "sessions/orphan/segments/seg_000000.m4a").apply { parentFile?.mkdirs(); writeText("o_seg") }
        val orphanMain = File(recDir, "orphan_main.m4a").apply { writeText("o_main") }
        muxer.validFiles.addAll(listOf(orphanSeg.name, orphanMain.name))
        muxer.durationsMs[orphanSeg.name] = 2_000L
        muxer.durationsMs[orphanMain.name] = 2_000L
        store.sessions["orphan"] = SessionEntity("orphan", "DAILY", "MIC", "o", 1_000L, endedAt = null, audioPath = orphanMain.absolutePath, deleteState = DeleteStates.AUDIO_PENDING_DELETE)
        store.pendingDeletions["ot"] = PendingFileDeletionEntity("ot", "orphan", orphanSeg.absolutePath, false, PendingDeletionKinds.SEGMENT_TEMP, oldEnd, 0, null)
        store.pendingDeletions["oa"] = PendingFileDeletionEntity("oa", "orphan", orphanMain.absolutePath, false, PendingDeletionKinds.AUDIO_CLEANUP, oldEnd, 0, null)

        // 2. txn（待恢复 PENDING_RECOVERY）：历史 SEGMENT_TEMP / AUDIO_CLEANUP 均禁止删
        val txnSeg = File(root, "sessions/txn/segments/seg_000000.m4a").apply { parentFile?.mkdirs(); writeText("t_seg") }
        val txnMain = File(recDir, "txn_main.m4a").apply { writeText("t_main") }
        store.sessions["txn"] = SessionEntity("txn", "DAILY", "MIC", "t", 1_000L, endedAt = oldEnd, audioPath = txnMain.absolutePath, recoveryState = RecoveryStates.PENDING_RECOVERY, deleteState = DeleteStates.AUDIO_PENDING_DELETE)
        store.pendingDeletions["tt"] = PendingFileDeletionEntity("tt", "txn", txnSeg.absolutePath, false, PendingDeletionKinds.SEGMENT_TEMP, oldEnd, 0, null)
        store.pendingDeletions["ta"] = PendingFileDeletionEntity("ta", "txn", txnMain.absolutePath, false, PendingDeletionKinds.AUDIO_CLEANUP, oldEnd, 0, null)

        // 3. stale（已标 RECOVERED 但无 DB 段行、磁盘仍有孤段）：历史任务禁止删
        val staleSeg = File(root, "sessions/stale/segments/seg_000000.m4a").apply { parentFile?.mkdirs(); writeText("s_seg") }
        val staleMain = File(recDir, "stale_main.m4a").apply { writeText("s_main") }
        store.sessions["stale"] = SessionEntity("stale", "DAILY", "MIC", "s", 1_000L, endedAt = oldEnd, audioPath = staleMain.absolutePath, recoveryState = RecoveryStates.RECOVERED, deleteState = DeleteStates.AUDIO_PENDING_DELETE)
        store.pendingDeletions["st"] = PendingFileDeletionEntity("st", "stale", staleSeg.absolutePath, false, PendingDeletionKinds.SEGMENT_TEMP, oldEnd, 0, null)
        store.pendingDeletions["sa"] = PendingFileDeletionEntity("sa", "stale", staleMain.absolutePath, false, PendingDeletionKinds.AUDIO_CLEANUP, oldEnd, 0, null)

        // 4. RECOVERED_PARTIAL / FAILED 无原段会话：历史 AUDIO_CLEANUP 禁止删
        val partMain = File(recDir, "part_main.m4a").apply { writeText("p_main") }
        val failMain = File(recDir, "fail_main.m4a").apply { writeText("f_main") }
        store.sessions["part_only"] = SessionEntity("part_only", "DAILY", "MIC", "p", 1_000L, endedAt = oldEnd, audioPath = partMain.absolutePath, recoveryState = RecoveryStates.RECOVERED_PARTIAL, deleteState = DeleteStates.AUDIO_PENDING_DELETE)
        store.sessions["fail_only"] = SessionEntity("fail_only", "DAILY", "MIC", "f", 1_000L, endedAt = oldEnd, audioPath = failMain.absolutePath, recoveryState = RecoveryStates.FAILED, deleteState = DeleteStates.AUDIO_PENDING_DELETE)
        store.pendingDeletions["pa"] = PendingFileDeletionEntity("pa", "part_only", partMain.absolutePath, false, PendingDeletionKinds.AUDIO_CLEANUP, oldEnd, 0, null)
        store.pendingDeletions["fa"] = PendingFileDeletionEntity("fa", "fail_only", failMain.absolutePath, false, PendingDeletionKinds.AUDIO_CLEANUP, oldEnd, 0, null)

        // 5. 普通已结束无原件会话：既有 AUDIO_CLEANUP / 非封口 SEGMENT_TEMP 仍可正常清理
        val normMain = File(recDir, "norm_main.m4a").apply { writeText("n_main") }
        val normTmp = File(recDir, "norm_tmp.m4a").apply { writeText("n_tmp") }
        store.sessions["normal_old"] = SessionEntity("normal_old", "DAILY", "MIC", "n", 1_000L, endedAt = oldEnd, audioPath = normMain.absolutePath, recoveryState = RecoveryStates.NONE, deleteState = DeleteStates.AUDIO_PENDING_DELETE)
        store.pendingDeletions["na"] = PendingFileDeletionEntity("na", "normal_old", normMain.absolutePath, false, PendingDeletionKinds.AUDIO_CLEANUP, oldEnd, 0, null)
        store.pendingDeletions["nt"] = PendingFileDeletionEntity("nt", "normal_old", normTmp.absolutePath, false, PendingDeletionKinds.SEGMENT_TEMP, oldEnd, 0, null)

        // 6. 会话行缺失时的历史 AUDIO_CLEANUP 不删文件，SESSION_DELETE 仍删
        val lostRowMain = File(recDir, "lost_row.m4a").apply { writeText("lost") }
        val delRowMain = File(recDir, "del_row.m4a").apply { writeText("del") }
        store.pendingDeletions["la"] = PendingFileDeletionEntity("la", "missing_row", lostRowMain.absolutePath, false, PendingDeletionKinds.AUDIO_CLEANUP, oldEnd, 0, null)
        store.pendingDeletions["ds"] = PendingFileDeletionEntity("ds", "missing_del", delRowMain.absolutePath, false, PendingDeletionKinds.SESSION_DELETE, oldEnd, 0, null)

        // 7. PENDING_DELETE 上的 AUDIO_CLEANUP 不得把 deleteState 回写为 NONE
        val pdMain = File(recDir, "pd_main.m4a").apply { writeText("pd") }
        store.sessions["pd_keep_state"] = SessionEntity("pd_keep_state", "DAILY", "MIC", "pd", 1_000L, endedAt = oldEnd, audioPath = pdMain.absolutePath, deleteState = DeleteStates.PENDING_DELETE)
        store.pendingDeletions["pda"] = PendingFileDeletionEntity("pda", "pd_keep_state", pdMain.absolutePath, false, PendingDeletionKinds.AUDIO_CLEANUP, oldEnd, 0, null)

        // 冷启动 recoverAll + 自动清理
        coord.recoverAll()
        val clean = coord.cleanupExpiredDailyAudio(retentionDays = 7)
        assertTrue(!clean.stoppedOnFailure)
        assertTrue(orphanSeg.exists() && orphanMain.exists())
        assertTrue(txnSeg.exists() && txnMain.exists())
        assertTrue(staleSeg.exists() && staleMain.exists())
        assertTrue(partMain.exists() && failMain.exists())
        assertTrue(lostRowMain.exists())
        assertTrue(!normMain.exists() && !normTmp.exists())
        assertNull(store.sessions["normal_old"]?.audioPath)
        assertEquals(DeleteStates.NONE, store.sessions["normal_old"]?.deleteState)
        assertTrue(!delRowMain.exists())
        assertTrue(!pdMain.exists())
        assertEquals(DeleteStates.PENDING_DELETE, store.sessions["pd_keep_state"]?.deleteState)

        // 用户主动删除 stale 与 PENDING_DELETE 状态的 txn 仍完整清除
        assertEquals(DeleteSessionResult.Deleted, coord.deleteSession("stale"))
        assertTrue(!staleMain.exists() && !staleSeg.exists())
        assertTrue(store.listPendingDeletionsForSession("stale").isEmpty())

        store.sessions["txn"] = store.sessions["txn"]!!.copy(deleteState = DeleteStates.PENDING_DELETE)
        assertEquals(DeleteSessionResult.Deleted, coord.deleteSession("txn"))
        assertTrue(!txnMain.exists() && !txnSeg.exists())
        assertTrue(store.listPendingDeletionsForSession("txn").isEmpty())
    }

    @Test
    fun `container duration 4048 and wall-clock partialDur do not fabricate tail gap on first or repeat recovery`() = runBlocking {
        val root = tempFolder.newFolder("files_no_fake_tail_gap")
        val muxer = FakeMuxer()
        val store = InMemoryStore(root)
        val coord = SessionStorageCoordinator(store, muxer, nowMs = { 90_000L })

        // 直接测试共享纯函数（正常停录 partialDur 与恢复预期结束采样判定）
        assertEquals(4_000L, RecordingSegmentAuditor.resolvePartialStopDurationMs(64_000L, 16_000))
        assertEquals(0L, RecordingSegmentAuditor.resolvePartialStopDurationMs(0L, 16_000))
        assertEquals(
            160_000L,
            RecordingSegmentAuditor.resolveRecoveryExpectedEndSample(
                hasAnySegment = false,
                prevRecoveryState = RecoveryStates.RECOVERED_PARTIAL,
                sessionDurationMs = 10_000L,
                existingMainPlayable = true,
                existingMainCoverageVerified = false,
                existingMainDurationMs = 4_000L
            )
        )
        assertEquals(
            0L,
            RecordingSegmentAuditor.resolveRecoveryExpectedEndSample(
                hasAnySegment = true,
                prevRecoveryState = RecoveryStates.RECOVERED_PARTIAL,
                sessionDurationMs = 4_250L,
                existingMainPlayable = true,
                existingMainCoverageVerified = false,
                existingMainDurationMs = 4_048L
            )
        )
        assertEquals(
            0L,
            RecordingSegmentAuditor.resolveRecoveryExpectedEndSample(
                hasAnySegment = true,
                prevRecoveryState = RecoveryStates.NONE,
                sessionDurationMs = 4_048L,
                existingMainPlayable = true,
                existingMainCoverageVerified = false,
                existingMainDurationMs = 4_048L
            )
        )
        assertEquals(
            96_000L,
            RecordingSegmentAuditor.resolveRecoveryExpectedEndSample(
                hasAnySegment = true,
                prevRecoveryState = RecoveryStates.NONE,
                sessionDurationMs = 6_000L,
                existingMainPlayable = true,
                existingMainCoverageVerified = false,
                existingMainDurationMs = 4_048L
            )
        )

        // 复现实测 new：两段各 32000，合并输出封装时长 4048ms，首轮与重试均不得产生 [64000, 64768) 假缺口
        val sid = "new_4048"
        val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }
        val s0 = File(segDir, "seg_000000.m4a").apply { writeText("s0") }
        val s1 = File(segDir, "seg_000001.m4a").apply { writeText("s1") }
        val target = File(root, "recordings/new_4048.m4a")
        muxer.validFiles.addAll(listOf(s0.name, s1.name))
        muxer.durationsMs[s0.name] = 2_000L
        muxer.durationsMs[s1.name] = 2_000L
        muxer.mergeResult = M4aProbeResult(valid = true, durationMs = 4_048L, seekable = true, coverageVerified = false)
        store.sessions[sid] = SessionEntity(sid, "DAILY", "MIC", "new", 1_000L, endedAt = null, durationMs = 0L, audioPath = target.absolutePath)
        store.segments["n0"] = AudioSegmentEntity("n0", sid, 0, s0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1_000L)
        store.segments["n1"] = AudioSegmentEntity("n1", sid, 1, s1.absolutePath, 32_000L, 64_000L, 2_000L, 4_000L, AudioSegmentStates.FINALIZED, 1_000L)

        val out1 = coord.recoverSession(sid)!!
        assertEquals(RecoveryStatus.PARTIAL, out1.status)
        assertTrue(out1.gaps.isEmpty())
        assertEquals(4_000L, store.sessions[sid]?.durationMs)
        assertTrue(s0.exists() && s1.exists())

        val out2 = coord.recoverSession(sid)!!
        assertEquals(RecoveryStatus.PARTIAL, out2.status)
        assertTrue("重试不得把 4048ms 封装时长变成 [64000,64768) 假缺口", out2.gaps.isEmpty())
        assertEquals(4_000L, store.sessions[sid]?.durationMs)
        assertTrue(store.pendingRanges.values.none { it.sessionId == sid && it.failureReason == "RECORDING_GAP_DETECTED" })

        // 旧数据残留封装时长 4048ms 或墙钟 4250ms 的 RECOVERED_PARTIAL 重试也不误记假缺口
        store.sessions[sid] = store.sessions[sid]!!.copy(durationMs = 4_250L, recoveryState = RecoveryStates.RECOVERED_PARTIAL)
        val outWall = coord.recoverSession(sid)!!
        assertTrue(outWall.gaps.isEmpty())

        // 原始已知尾丢音 [64000, 80000) 仍保留
        val sidLoss = "real_tail_loss"
        val lDir = File(root, "sessions/$sidLoss/segments").apply { mkdirs() }
        val l0 = File(lDir, "seg_000000.m4a").apply { writeText("l0") }
        val l1 = File(lDir, "seg_000001.m4a").apply { writeText("l1") }
        val lMain = File(root, "recordings/loss_main.m4a").apply { writeText("loss_main") }
        muxer.validFiles.addAll(listOf(l0.name, l1.name, lMain.name))
        muxer.durationsMs[l0.name] = 2_000L
        muxer.durationsMs[l1.name] = 2_000L
        muxer.durationsMs[lMain.name] = 4_048L
        store.sessions[sidLoss] = SessionEntity(sidLoss, "DAILY", "MIC", "loss", 1_000L, endedAt = null, durationMs = 4_048L, audioPath = lMain.absolutePath)
        store.segments["l0"] = AudioSegmentEntity("l0", sidLoss, 0, l0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1_000L)
        store.segments["l1"] = AudioSegmentEntity("l1", sidLoss, 1, l1.absolutePath, 32_000L, 64_000L, 2_000L, 4_000L, AudioSegmentStates.FINALIZED, 1_000L)
        store.pendingRanges["lgap"] = PendingAudioRangeEntity("lgap", sidLoss, 2, 64_000L, 80_000L, 4_000L, 5_000L, null, null, null, PendingAudioReasons.ENCODE_QUEUE_DROP, ProcessingStates.BLANK_OR_FAILED, "RECORDING_GAP_DETECTED", 1_000L, 1_000L)
        val outLoss1 = coord.recoverSession(sidLoss)!!
        assertEquals(1, outLoss1.gaps.size)
        assertEquals(64_000L to 80_000L, outLoss1.gaps.single().startSample to outLoss1.gaps.single().endSample)
        val outLoss2 = coord.recoverSession(sidLoss)!!
        assertEquals(1, outLoss2.gaps.size)
        assertEquals(64_000L to 80_000L, outLoss2.gaps.single().startSample to outLoss2.gaps.single().endSample)
    }

    @Test
    fun `estimated untracked disk segments export unknown range and no-segment zip omits segments hint`() = runBlocking {
        val root = tempFolder.newFolder("files_disk_estimated_zip")
        val exportDir = tempFolder.newFolder("exports_disk")
        val muxer = FakeMuxer()
        val store = InMemoryStore(root)
        val coord = SessionStorageCoordinator(store, muxer, nowMs = { 95_000L })

        val sid = "disk_est"
        val segDir = File(root, "sessions/$sid/segments").apply { mkdirs() }
        val d0 = File(segDir, "seg_000000.m4a").apply { writeText("disk0") }
        val d1 = File(segDir, "seg_000001.m4a").apply { writeText("disk1") }
        val target = File(root, "recordings/disk_est.m4a")
        muxer.validFiles.addAll(listOf(d0.name, d1.name))
        muxer.durationsMs[d0.name] = 2_128L
        muxer.durationsMs[d1.name] = 2_128L
        muxer.mergeResult = M4aProbeResult(valid = true, durationMs = 4_048L, seekable = true, coverageVerified = false)
        store.sessions[sid] = SessionEntity(sid, "DAILY", "MIC", "disk", 1_000L, endedAt = null, audioPath = target.absolutePath)

        // 首次恢复：无 DB 行原段按 FINALIZED_ESTIMATED 落盘，导出必须标为 unknown/null
        val out1 = coord.recoverSession(sid)!!
        assertEquals(RecoveryStatus.PARTIAL, out1.status)
        assertTrue("SEGMENT_METADATA_INCOMPLETE" in out1.anomalies)
        assertEquals(AudioSegmentStates.FINALIZED_ESTIMATED, store.segments["seg_${sid}_0"]?.state)
        assertEquals(AudioSegmentStates.FINALIZED_ESTIMATED, store.segments["seg_${sid}_1"]?.state)

        suspend fun assertZipEstimatedUnknown() {
            val zipRes = SessionExporter.exportToDirWithResult(
                exportDir = exportDir,
                filesDir = root,
                format = SessionExportFormat.ZIP,
                session = store.sessions[sid]!!,
                utterances = emptyList(),
                speakers = emptyList(),
                pinnedEntities = emptyList(),
                audioSegments = store.listAudioSegments(sid),
                pendingAudioRanges = store.listPendingAudioRanges(sid)
            )
            assertEquals(ZipAudioArchiveStatus.MAIN_AUDIO, zipRes.audioSummary?.status)
            ZipFile(zipRes.file).use { zf ->
                val statusJson = JSONObject(zf.getInputStream(zf.getEntry("audio_status.json")).bufferedReader().readText())
                val details = statusJson.getJSONArray("segmentDetails")
                assertEquals(2, details.length())
                for (i in 0 until 2) {
                    val item = details.getJSONObject(i)
                    assertEquals(false, item.getBoolean("sampleRangeKnown"))
                    assertTrue(item.isNull("startSample"))
                    assertTrue(item.isNull("endSample"))
                    assertEquals("未知", item.getString("sampleRangeText"))
                    assertEquals(AudioSegmentStates.FINALIZED_ESTIMATED, item.getString("state"))
                }
                val md = zf.getInputStream(zf.getEntry("transcript.md")).bufferedReader().readText()
                assertTrue(md.contains("采样区间:未知"))
                assertTrue(!md.contains("34048") && !md.contains("68096"))
            }
        }
        assertZipEstimatedUnknown()

        // 重试恢复后仍保持 FINALIZED_ESTIMATED 与 SEGMENT_METADATA_INCOMPLETE，且导出仍为 unknown/null
        val out2 = coord.recoverSession(sid)!!
        assertEquals(RecoveryStatus.PARTIAL, out2.status)
        assertTrue("SEGMENT_METADATA_INCOMPLETE" in out2.anomalies)
        assertZipEstimatedUnknown()

        // 无原段的告警 ZIP（仅有主文件或无音频）不得提示取回不存在的 segments/
        val sidNoSegMain = "no_seg_main"
        val onlyMain = File(root, "recordings/only_main.m4a").apply { writeText("only") }
        val resMain = SessionExporter.exportToDirWithResult(
            exportDir = exportDir,
            filesDir = root,
            format = SessionExportFormat.ZIP,
            session = SessionEntity(sidNoSegMain, "DAILY", "MIC", "m", 1_000L, endedAt = 2_000L, audioPath = onlyMain.absolutePath, recoveryState = RecoveryStates.RECOVERED_PARTIAL),
            utterances = emptyList(),
            speakers = emptyList(),
            pinnedEntities = emptyList()
        )
        ZipFile(resMain.file).use { zf ->
            val statusText = zf.getInputStream(zf.getEntry("audio_status.json")).bufferedReader().readText()
            val mdText = zf.getInputStream(zf.getEntry("transcript.md")).bufferedReader().readText()
            assertTrue("无原段主文件 ZIP 不应提示 segments/", !statusText.contains("segments/") && !mdText.contains("segments/"))
        }

        val resNone = SessionExporter.exportToDirWithResult(
            exportDir = exportDir,
            filesDir = root,
            format = SessionExportFormat.ZIP,
            session = SessionEntity("no_seg_unavail", "DAILY", "MIC", "u", 1_000L, endedAt = 2_000L, audioPath = File(root, "recordings/missing.m4a").absolutePath, recoveryState = RecoveryStates.FAILED),
            utterances = emptyList(),
            speakers = emptyList(),
            pinnedEntities = emptyList()
        )
        assertEquals(ZipAudioArchiveStatus.UNAVAILABLE, resNone.audioSummary?.status)
        ZipFile(resNone.file).use { zf ->
            val statusText = zf.getInputStream(zf.getEntry("audio_status.json")).bufferedReader().readText()
            val mdText = zf.getInputStream(zf.getEntry("transcript.md")).bufferedReader().readText()
            assertTrue("无音频 ZIP 不应提示 segments/", !statusText.contains("segments/") && !mdText.contains("segments/"))
        }
    }

    @Test
    fun `DefaultFileOps renameIfAbsent prevents overwrite under concurrency and recovery rejects zero duration`() = runBlocking {
        val root = tempFolder.newFolder("files_atomic_publish")
        val recDir = File(root, "recordings").apply { mkdirs() }

        // 1. 已有目标拒绝覆盖
        val dstExisting = File(recDir, "existing.m4a").apply { writeText("keep_existing") }
        val srcNew = File(recDir, "new.tmp").apply { writeText("do_not_overwrite") }
        assertTrue(!DefaultFileOps.renameIfAbsent(srcNew, dstExisting))
        assertEquals("keep_existing", dstExisting.readText())
        assertTrue(srcNew.exists())

        // 2. 多线程竞争发布同一目标：恰好 1 个成功，目标内容与胜者一致且无覆盖
        val dstRace = File(recDir, "race.m4a")
        val threadCount = 8
        val sources = (0 until threadCount).map { i ->
            File(recDir, "race_$i.tmp").apply { writeText("winner_$i") }
        }
        val startGate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threadCount)
        try {
            val futures = sources.mapIndexed { i, src ->
                pool.submit<Boolean> {
                    startGate.await(5, TimeUnit.SECONDS)
                    DefaultFileOps.renameIfAbsent(src, dstRace)
                }
            }
            startGate.countDown()
            val results = futures.map { it.get(5, TimeUnit.SECONDS) }
            val winners = results.indices.filter { results[it] }
            assertEquals("并发发布必须恰好只有一个胜者", 1, winners.size)
            assertEquals("winner_${winners.single()}", dstRace.readText())
        } finally {
            pool.shutdownNow()
        }

        // 3. 无效零时长合并结果必须拒绝发布并保留原段
        val muxer = FakeMuxer(
            validFiles = mutableSetOf("seg_000000.m4a"),
            durationsMs = mutableMapOf("seg_000000.m4a" to 2_000L),
            mergeResult = M4aProbeResult(valid = true, durationMs = 0L, seekable = true)
        )
        val store = InMemoryStore(root)
        val coord = SessionStorageCoordinator(store, muxer, nowMs = { 99_000L })
        val sid = "zero_dur"
        val seg0 = File(root, "sessions/$sid/segments/seg_000000.m4a").apply { parentFile?.mkdirs(); writeText("ok0") }
        val targetZero = File(recDir, "zero.m4a")
        store.sessions[sid] = SessionEntity(sid, "DAILY", "MIC", "z", 1_000L, endedAt = null, audioPath = targetZero.absolutePath)
        store.segments["z0"] = AudioSegmentEntity("z0", sid, 0, seg0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1_000L)
        val outZero = coord.recoverSession(sid)!!
        assertEquals(RecoveryStatus.PENDING_RECOVERY, outZero.status)
        assertTrue(!outZero.recovered)
        assertTrue(!targetZero.exists())
        assertTrue(seg0.exists())
    }
}
