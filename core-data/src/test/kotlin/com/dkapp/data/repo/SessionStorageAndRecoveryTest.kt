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
        var naiveOffsetUs = 0L
        var plannedEndPtsUs = 0L
        val paddedSegDurUs = (32_768L * 1_000_000L) / 16_000L // 2,048,000 us (+48 ms / seg)
        for (idx in 0 until 300) {
            naiveOffsetUs += paddedSegDurUs
            val startSample = idx * 32_000L
            val baseUs = SegmentTimelinePlanner.computeSegmentBasePtsUs(startSample, plannedEndPtsUs, 16_000)
            assertEquals(idx * 2_000_000L, baseUs)
            plannedEndPtsUs = baseUs + 2_000_000L
        }
        assertEquals(600_000_000L, plannedEndPtsUs)
        assertEquals(14_400_000L, naiveOffsetUs - 600_000_000L) // +14.4s drift avoided
        assertTrue(SegmentTimelinePlanner.shouldStopCopyingSample(2_000_000L, 2_000_000L))
        assertTrue(!SegmentTimelinePlanner.shouldStopCopyingSample(1_936_000L, 2_000_000L))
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
}
