package com.dkapp.data.repo

import com.dkapp.data.db.AudioSegmentEntity
import com.dkapp.data.db.AudioSegmentStates
import com.dkapp.data.db.DeleteStates
import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingDeletionKinds
import com.dkapp.data.db.PendingFileDeletionEntity
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.RecoveryStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class SessionStorageAndRecoveryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeFileOps(
        private val failDeletePaths: MutableSet<String> = mutableSetOf(),
        private val failFsyncPaths: MutableSet<String> = mutableSetOf()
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
    }

    private class FakeMuxer(
        var validFiles: MutableSet<String> = mutableSetOf(),
        var unseekableFiles: MutableSet<String> = mutableSetOf(),
        var durationsMs: MutableMap<String, Long> = mutableMapOf(),
        var mergeResult: M4aProbeResult = M4aProbeResult(valid = true, durationMs = 4_000L, seekable = true)
    ) : M4aProbeAndMuxer {
        override fun probe(file: File): M4aProbeResult {
            val ok = file.exists() && (validFiles.isEmpty() || file.name in validFiles || file.absolutePath in validFiles)
            val dur = durationsMs[file.name] ?: durationsMs[file.absolutePath] ?: if (ok) 2_000L else 0L
            val seek = ok && file.name !in unseekableFiles && file.absolutePath !in unseekableFiles
            return M4aProbeResult(valid = ok, durationMs = dur, seekable = seek)
        }

        override fun mergeSegments(segments: List<File>, outputTmp: File): M4aProbeResult {
            if (!mergeResult.valid) return mergeResult
            outputTmp.parentFile?.mkdirs()
            outputTmp.writeText("merged:${segments.joinToString(",") { it.name }}")
            validFiles.add(outputTmp.name)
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
            sessions[sessionId]?.let {
                sessions[sessionId] = it.copy(
                    endedAt = endedAt,
                    durationMs = durationMs,
                    audioPath = audioPath,
                    isRecovered = true,
                    recoveryState = RecoveryStates.RECOVERED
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

        override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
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
        File(segDir, "seg_000002.m4a.part").apply { writeText("partial") }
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
        assertTrue(out1.recovered)
        assertEquals(2, out1.mergedSegmentCount)
        assertEquals(1, out1.pendingRangeCount)
        assertTrue(target.exists())
        assertTrue("残留 .part 文件应被清理", !File(segDir, "seg_000002.m4a.part").exists())

        val recoveredSession = store.sessions[sid]!!
        assertEquals(RecoveryStates.RECOVERED, recoveredSession.recoveryState)
        assertEquals(2, recoveredSession.pendingCatchUpCount) // 1 range + 1 PENDING utterance
        val range = store.pendingRanges.values.single()
        assertNull("未知历史分段语向必须保持 NULL", range.sourceLang)

        // 幂等重跑：不再重复恢复或新增区间
        val rep2 = coord.recoverAll()
        assertTrue(rep2.outcomes.isEmpty())
        assertEquals(1, store.pendingRanges.size)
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
        File(segDir, "seg_000000.m4a.part").writeText("half")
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
        assertTrue("残留 .part 文件应已清理", !File(segDir, "seg_000000.m4a.part").exists())

        // FAILED 孤儿会话允许用户显式删除
        val delRes = coord.deleteSession(sid)
        assertEquals(DeleteSessionResult.Deleted, delRes)
    }

    @Test
    fun `recoverAll aborts and marks FAILED when fsync of merged recovery tmp fails`() = runBlocking {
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
        assertEquals(RecoveryStates.FAILED, store.sessions[sid]!!.recoveryState)
        assertTrue("fsync 失败时不得覆盖目标文件", !target.exists())
        assertTrue("临时文件应已删除", !File(target.parentFile, "${target.name}.recover.tmp").exists())
    }
}
