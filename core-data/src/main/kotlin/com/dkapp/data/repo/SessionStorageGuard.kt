package com.dkapp.data.repo

import com.dkapp.data.db.AudioSegmentEntity
import com.dkapp.data.db.AudioSegmentStates
import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.PendingDeletionKinds
import com.dkapp.data.db.PendingFileDeletionEntity
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.RecoveryStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.UtteranceEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

interface FileOps {
    fun exists(file: File): Boolean = file.exists()
    fun isDirectory(file: File): Boolean = file.isDirectory
    fun length(file: File): Long = if (file.exists()) file.length() else 0L
    fun listFiles(dir: File): List<File> = dir.listFiles()?.toList().orEmpty()
    fun mkdirs(dir: File): Boolean = dir.mkdirs() || dir.isDirectory
    fun deleteFile(file: File): Boolean = !file.exists() || file.delete()
    fun deleteRecursively(file: File): Boolean = !file.exists() || file.deleteRecursively()
    fun renameAtomic(src: File, dst: File): Boolean {
        if (!src.exists()) return false
        dst.parentFile?.let { mkdirs(it) }
        return try {
            java.nio.file.Files.move(
                src.toPath(),
                dst.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE
            )
            true
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            try {
                java.nio.file.Files.move(
                    src.toPath(),
                    dst.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
                true
            } catch (_: Throwable) {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }
    fun fsync(file: File): Boolean {
        if (!file.exists()) return false
        return runCatching {
            FileOutputStream(file, true).use { it.fd.sync() }
            true
        }.getOrDefault(false)
    }
    fun canonicalPath(file: File): String = runCatching { file.canonicalFile.path }.getOrDefault(file.absolutePath)
}

object DefaultFileOps : FileOps

sealed class DeleteSessionResult {
    data object Deleted : DeleteSessionResult()
    data object AlreadyDeleted : DeleteSessionResult()
    data class Refused(val reason: String) : DeleteSessionResult()
    data class Failed(val reason: String, val remainingTrackingCount: Int) : DeleteSessionResult()
}

data class CleanupAudioResult(
    val cleanedCount: Int = 0,
    val retriedPendingCount: Int = 0,
    val skippedCount: Int = 0,
    val stoppedOnFailure: Boolean = false,
    val failureReason: String? = null
)

data class M4aProbeResult(
    val valid: Boolean,
    val durationMs: Long = 0L,
    val seekable: Boolean = false,
    val error: String? = null
)

interface M4aProbeAndMuxer {
    fun probe(file: File): M4aProbeResult
    fun mergeSegments(segments: List<File>, outputTmp: File): M4aProbeResult
}

data class SessionRecoveryOutcome(
    val sessionId: String,
    val recovered: Boolean,
    val reusedExistingAudio: Boolean = false,
    val mergedSegmentCount: Int = 0,
    val corruptSegmentCount: Int = 0,
    val pendingRangeCount: Int = 0,
    val finalAudioPath: String? = null,
    val error: String? = null
)

data class RecoveryReport(
    val outcomes: List<SessionRecoveryOutcome> = emptyList(),
    val retriedDeletions: Int = 0,
    val failedDeletions: Int = 0
)

/**
 * 可在 JVM 上用内存实现直接单元测试的会话存储与恢复端口（由 SessionRepository 实现）。
 */
interface SessionStorageStore {
    val filesRoot: File
    val storageMutex: Mutex
    val fileOps: FileOps
    val activeSessionIdsProvider: () -> Set<String>

    suspend fun getSession(sessionId: String): SessionEntity?
    suspend fun listUtterances(sessionId: String): List<UtteranceEntity>
    suspend fun findExpiredUnstarredDailySessions(cutoffMs: Long): List<SessionEntity>
    suspend fun findOrphanOrRecoveringSessions(): List<SessionEntity>
    suspend fun listAudioSegments(sessionId: String): List<AudioSegmentEntity>
    suspend fun upsertAudioSegment(segment: AudioSegmentEntity)
    suspend fun updateAudioSegmentState(id: String, state: String)
    suspend fun listPendingAudioRanges(sessionId: String): List<PendingAudioRangeEntity>
    suspend fun insertPendingAudioRangeIgnore(range: PendingAudioRangeEntity): Boolean
    suspend fun listPendingDeletions(): List<PendingFileDeletionEntity>
    suspend fun listPendingDeletionsForSession(sessionId: String): List<PendingFileDeletionEntity>
    suspend fun upsertPendingDeletion(entry: PendingFileDeletionEntity)
    suspend fun recordPendingDeletionFailure(id: String, retryCount: Int, lastError: String?)
    suspend fun deletePendingDeletionById(id: String)
    suspend fun deletePendingDeletionsForSession(sessionId: String)
    suspend fun updateRecoveryState(sessionId: String, state: String)
    suspend fun updateDeleteState(sessionId: String, state: String)
    suspend fun markSessionRecovered(sessionId: String, endedAt: Long, durationMs: Long, audioPath: String?)
    suspend fun clearSessionAudioPath(sessionId: String)
    suspend fun deleteSessionRow(sessionId: String)
    suspend fun updatePendingCatchUpCount(sessionId: String, count: Int)
    suspend fun <T> runInTransaction(block: suspend () -> T): T
}

internal fun isValidSessionId(sessionId: String): Boolean {
    if (sessionId.isBlank() || sessionId.length > 128) return false
    if (sessionId == "." || sessionId == "..") return false
    if (sessionId.contains('/') || sessionId.contains('\\') || sessionId.contains("..") || sessionId.contains('\u0000')) {
        return false
    }
    return true
}

internal fun isPathContainedIn(root: File, target: File, fileOps: FileOps): Boolean {
    val rootCanon = fileOps.canonicalPath(root).trimEnd(File.separatorChar) + File.separatorChar
    val targetCanon = fileOps.canonicalPath(target)
    return targetCanon.startsWith(rootCanon)
}

/**
 * 统一处理两阶段删除、自动清理与冷启动孤儿会话恢复（共享 storageMutex 防止竞争）。
 */
class SessionStorageCoordinator(
    private val store: SessionStorageStore,
    private val muxer: M4aProbeAndMuxer,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val sampleRate: Int = 16_000
) {
    private fun deleteTrackedEntry(entry: PendingFileDeletionEntity): Result<Unit> {
        val target = File(entry.targetPath)
        if (!isPathContainedIn(store.filesRoot, target, store.fileOps)) {
            return Result.failure(SecurityException("拒绝删除越界路径: ${entry.targetPath}"))
        }
        if (!store.fileOps.exists(target)) {
            return Result.success(Unit)
        }
        val ok = if (entry.isDirectory || store.fileOps.isDirectory(target)) {
            store.fileOps.deleteRecursively(target)
        } else {
            store.fileOps.deleteFile(target)
        }
        return if (ok && !store.fileOps.exists(target)) {
            Result.success(Unit)
        } else {
            Result.failure(IOException("文件删除失败: ${target.name}"))
        }
    }

    private suspend fun retryPendingDeletionsLocked(
        kinds: Set<String>
    ): Pair<Int, String?> {
        var retriedOk = 0
        val pending = store.listPendingDeletions().filter { it.kind in kinds }
        for (entry in pending) {
            if (entry.sessionId in store.activeSessionIdsProvider()) {
                continue
            }
            val delRes = deleteTrackedEntry(entry)
            if (delRes.isSuccess) {
                store.runInTransaction {
                    when (entry.kind) {
                        PendingDeletionKinds.AUDIO_CLEANUP -> {
                            val s = store.getSession(entry.sessionId)
                            if (s != null) {
                                store.clearSessionAudioPath(entry.sessionId)
                                store.updateDeleteState(entry.sessionId, com.dkapp.data.db.DeleteStates.NONE)
                            }
                            store.deletePendingDeletionById(entry.id)
                        }
                        PendingDeletionKinds.SESSION_DELETE -> {
                            store.deletePendingDeletionById(entry.id)
                            val s = store.getSession(entry.sessionId)
                            if (s != null &&
                                s.deleteState == com.dkapp.data.db.DeleteStates.PENDING_DELETE &&
                                store.listPendingDeletionsForSession(entry.sessionId).isEmpty()
                            ) {
                                store.deleteSessionRow(entry.sessionId)
                            }
                        }
                        else -> {
                            store.deletePendingDeletionById(entry.id)
                        }
                    }
                }
                retriedOk++
            } else {
                val msg = delRes.exceptionOrNull()?.message ?: "unknown delete error"
                store.recordPendingDeletionFailure(entry.id, entry.retryCount + 1, msg)
                if (entry.kind == PendingDeletionKinds.AUDIO_CLEANUP ||
                    entry.kind == PendingDeletionKinds.SESSION_DELETE
                ) {
                    return retriedOk to msg
                }
            }
        }
        return retriedOk to null
    }

    suspend fun cleanupExpiredDailyAudio(retentionDays: Int = 7): CleanupAudioResult {
        if (retentionDays <= 0) {
            return CleanupAudioResult(stoppedOnFailure = true, failureReason = "retentionDays 必须大于 0")
        }
        return store.storageMutex.withLock {
            // 先重试历史中断的清理/删除/临时分段追踪项；AUDIO_CLEANUP 或 SESSION_DELETE 失败立即停止自动清理
            val (retriedOk, retryErr) = retryPendingDeletionsLocked(
                setOf(
                    PendingDeletionKinds.AUDIO_CLEANUP,
                    PendingDeletionKinds.SESSION_DELETE,
                    PendingDeletionKinds.SEGMENT_TEMP
                )
            )
            if (retryErr != null) {
                return@withLock CleanupAudioResult(
                    retriedPendingCount = retriedOk,
                    stoppedOnFailure = true,
                    failureReason = "重试历史清理失败: $retryErr"
                )
            }

            val cutoffMs = nowMs() - retentionDays * 24L * 60L * 60L * 1000L
            val expired = store.findExpiredUnstarredDailySessions(cutoffMs)
            val activeIds = store.activeSessionIdsProvider()
            var cleaned = 0
            var skipped = 0

            for (session in expired) {
                if (session.id in activeIds) {
                    skipped++
                    continue
                }
                if (session.endedAt == null ||
                    session.recoveryState == RecoveryStates.PENDING_RECOVERY ||
                    session.recoveryState == RecoveryStates.RECOVERING ||
                    session.deleteState != com.dkapp.data.db.DeleteStates.NONE ||
                    session.pendingCatchUpCount > 0 ||
                    session.isStarred
                ) {
                    skipped++
                    continue
                }
                val path = session.audioPath
                if (path.isNullOrBlank()) {
                    skipped++
                    continue
                }
                val targetFile = File(path)
                if (!isPathContainedIn(store.filesRoot, targetFile, store.fileOps)) {
                    return@withLock CleanupAudioResult(
                        cleanedCount = cleaned,
                        retriedPendingCount = retriedOk,
                        skippedCount = skipped,
                        stoppedOnFailure = true,
                        failureReason = "越界录音路径拒绝清理: ${session.id}"
                    )
                }

                val track = PendingFileDeletionEntity(
                    id = "cleanup_${session.id}",
                    sessionId = session.id,
                    targetPath = targetFile.absolutePath,
                    isDirectory = false,
                    kind = PendingDeletionKinds.AUDIO_CLEANUP,
                    createdAt = nowMs(),
                    retryCount = 0,
                    lastError = null
                )
                // 阶段 1：事务内标记追踪状态，避免删文件与清路径之间崩溃后不可追踪
                store.runInTransaction {
                    store.updateDeleteState(session.id, com.dkapp.data.db.DeleteStates.AUDIO_PENDING_DELETE)
                    store.upsertPendingDeletion(track)
                }

                // 阶段 2：事务外删除文件，仅在删除成功或文件已不存在时清空 audioPath
                val delRes = deleteTrackedEntry(track)
                if (delRes.isFailure) {
                    val errMsg = delRes.exceptionOrNull()?.message ?: "delete failed"
                    store.recordPendingDeletionFailure(track.id, 1, errMsg)
                    return@withLock CleanupAudioResult(
                        cleanedCount = cleaned,
                        retriedPendingCount = retriedOk,
                        skippedCount = skipped,
                        stoppedOnFailure = true,
                        failureReason = errMsg
                    )
                }

                // 阶段 3：事务内清空路径并移除追踪项
                store.runInTransaction {
                    store.clearSessionAudioPath(session.id)
                    store.updateDeleteState(session.id, com.dkapp.data.db.DeleteStates.NONE)
                    store.deletePendingDeletionById(track.id)
                }
                cleaned++
            }
            CleanupAudioResult(
                cleanedCount = cleaned,
                retriedPendingCount = retriedOk,
                skippedCount = skipped
            )
        }
    }

    suspend fun deleteSession(sessionId: String): DeleteSessionResult {
        if (!isValidSessionId(sessionId)) {
            return DeleteSessionResult.Refused("非法会话 ID")
        }
        return store.storageMutex.withLock {
            if (sessionId in store.activeSessionIdsProvider()) {
                return@withLock DeleteSessionResult.Refused("活动会话禁止删除")
            }
            val session = store.getSession(sessionId)
            if (session == null) {
                val leftovers = store.listPendingDeletionsForSession(sessionId)
                if (leftovers.isEmpty()) {
                    return@withLock DeleteSessionResult.AlreadyDeleted
                }
                var remaining = 0
                var lastErr: String? = null
                for (entry in leftovers) {
                    val res = deleteTrackedEntry(entry)
                    if (res.isSuccess) {
                        store.deletePendingDeletionById(entry.id)
                    } else {
                        remaining++
                        lastErr = res.exceptionOrNull()?.message ?: "delete failed"
                        store.recordPendingDeletionFailure(entry.id, entry.retryCount + 1, lastErr)
                    }
                }
                return@withLock if (remaining == 0) {
                    DeleteSessionResult.Deleted
                } else {
                    DeleteSessionResult.Failed("遗留文件删除失败: $lastErr", remaining)
                }
            }

            if ((session.endedAt == null && session.recoveryState != RecoveryStates.FAILED) ||
                session.recoveryState == RecoveryStates.PENDING_RECOVERY ||
                session.recoveryState == RecoveryStates.RECOVERING
            ) {
                if (session.deleteState != com.dkapp.data.db.DeleteStates.PENDING_DELETE) {
                    return@withLock DeleteSessionResult.Refused("未结束、待恢复或恢复中的会话禁止删除")
                }
            }

            val targets = linkedMapOf<String, PendingFileDeletionEntity>()
            val existingPending = store.listPendingDeletionsForSession(sessionId)
            for (p in existingPending) {
                targets[p.targetPath] = p
            }
            val now = nowMs()
            session.audioPath?.takeIf { it.isNotBlank() }?.let { ap ->
                targets.putIfAbsent(
                    ap,
                    PendingFileDeletionEntity(
                        id = "del_${sessionId}_audio",
                        sessionId = sessionId,
                        targetPath = ap,
                        isDirectory = false,
                        kind = PendingDeletionKinds.SESSION_DELETE,
                        createdAt = now,
                        retryCount = 0,
                        lastError = null
                    )
                )
            }
            val segments = store.listAudioSegments(sessionId)
            segments.forEachIndexed { idx, seg ->
                targets.putIfAbsent(
                    seg.filePath,
                    PendingFileDeletionEntity(
                        id = "del_${sessionId}_seg_${idx}_${seg.segmentIndex}",
                        sessionId = sessionId,
                        targetPath = seg.filePath,
                        isDirectory = false,
                        kind = PendingDeletionKinds.SESSION_DELETE,
                        createdAt = now,
                        retryCount = 0,
                        lastError = null
                    )
                )
            }
            val sessionDir = File(store.filesRoot, "sessions/$sessionId")
            targets.putIfAbsent(
                sessionDir.absolutePath,
                PendingFileDeletionEntity(
                    id = "del_${sessionId}_dir",
                    sessionId = sessionId,
                    targetPath = sessionDir.absolutePath,
                    isDirectory = true,
                    kind = PendingDeletionKinds.SESSION_DELETE,
                    createdAt = now,
                    retryCount = 0,
                    lastError = null
                )
            )

            // 越界预检
            for (entry in targets.values) {
                if (!isPathContainedIn(store.filesRoot, File(entry.targetPath), store.fileOps)) {
                    return@withLock DeleteSessionResult.Refused("拒绝删除越界路径: ${entry.targetPath}")
                }
            }

            // 阶段 1：事务内持久化 PENDING_DELETE 状态与所有追踪条目
            store.runInTransaction {
                store.updateDeleteState(sessionId, com.dkapp.data.db.DeleteStates.PENDING_DELETE)
                for (entry in targets.values) {
                    store.upsertPendingDeletion(entry)
                }
            }

            // 阶段 2：事务外删除全部文件/目录；任何失败保留追踪条目且不删 DB 行
            var remaining = 0
            var lastErr: String? = null
            for (entry in targets.values) {
                val res = deleteTrackedEntry(entry)
                if (res.isSuccess) {
                    store.deletePendingDeletionById(entry.id)
                } else {
                    remaining++
                    lastErr = res.exceptionOrNull()?.message ?: "delete failed"
                    store.recordPendingDeletionFailure(entry.id, entry.retryCount + 1, lastErr)
                }
            }
            if (remaining > 0) {
                return@withLock DeleteSessionResult.Failed(
                    reason = "部分文件或目录删除失败: $lastErr",
                    remainingTrackingCount = remaining
                )
            }

            // 阶段 3：全部文件删除成功后原子删除 DB 会话行
            try {
                store.runInTransaction {
                    store.deleteSessionRow(sessionId)
                    store.deletePendingDeletionsForSession(sessionId)
                }
            } catch (t: Throwable) {
                return@withLock DeleteSessionResult.Failed(
                    reason = "数据库提交删除失败: ${t.message}",
                    remainingTrackingCount = 1
                )
            }
            DeleteSessionResult.Deleted
        }
    }

    /**
     * 冷启动孤儿会话恢复（幂等）：覆盖分段写入中断、分段完稿未入库、刚提交、停录中断与恢复中断五类断点。
     * 必须在自动清理前执行。
     */
    suspend fun recoverAll(): RecoveryReport = store.storageMutex.withLock {
        val (retriedOk, retryErr) = retryPendingDeletionsLocked(
            setOf(PendingDeletionKinds.SEGMENT_TEMP)
        )
        val failedDels = if (retryErr != null) 1 else 0

        val orphans = store.findOrphanOrRecoveringSessions()
        val activeIds = store.activeSessionIdsProvider()
        val outcomes = mutableListOf<SessionRecoveryOutcome>()

        for (session in orphans) {
            if (session.id in activeIds) continue
            if (session.deleteState == com.dkapp.data.db.DeleteStates.PENDING_DELETE) continue
            if (session.recoveryState == RecoveryStates.RECOVERED && session.endedAt != null) continue

            outcomes += recoverSingleSessionLocked(session)
        }
        RecoveryReport(
            outcomes = outcomes,
            retriedDeletions = retriedOk,
            failedDeletions = failedDels
        )
    }

    private suspend fun recoverSingleSessionLocked(session: SessionEntity): SessionRecoveryOutcome {
        val sid = session.id
        store.updateRecoveryState(sid, RecoveryStates.RECOVERING)

        val dbSegments = store.listAudioSegments(sid).sortedBy { it.segmentIndex }
        val segDir = File(store.filesRoot, "sessions/$sid/segments")
        val diskFiles = if (store.fileOps.exists(segDir) && store.fileOps.isDirectory(segDir)) {
            store.fileOps.listFiles(segDir)
        } else {
            emptyList()
        }

        // 发现磁盘上已 rename 为 seg_*.m4a 但尚未写入 DB 的分段（断点 2）
        val knownPaths = dbSegments.map { it.filePath }.toSet()
        val untrackedFinalized = diskFiles
            .filter { it.name.startsWith("seg_") && it.name.endsWith(".m4a") && !it.name.endsWith(".part") }
            .filter { it.absolutePath !in knownPaths }
            .sortedBy { it.name }
        val maxKnownIdx = dbSegments.maxOfOrNull { it.segmentIndex } ?: -1
        var nextIdx = maxKnownIdx + 1
        var nextStartSample = dbSegments.maxOfOrNull { it.endSample } ?: 0L
        val allSegments = dbSegments.toMutableList()
        for (f in untrackedFinalized) {
            val probe = muxer.probe(f)
            val durMs = if (probe.valid) probe.durationMs else 0L
            val segSamples = (durMs * sampleRate) / 1000L
            val entity = AudioSegmentEntity(
                id = "seg_${sid}_${nextIdx}",
                sessionId = sid,
                segmentIndex = nextIdx,
                filePath = f.absolutePath,
                startSample = nextStartSample,
                endSample = nextStartSample + segSamples,
                startMs = (nextStartSample * 1000L) / sampleRate,
                endMs = ((nextStartSample + segSamples) * 1000L) / sampleRate,
                state = if (probe.valid) AudioSegmentStates.FINALIZED else AudioSegmentStates.CORRUPT,
                createdAt = nowMs()
            )
            store.upsertAudioSegment(entity)
            allSegments += entity
            nextIdx++
            nextStartSample += segSamples
        }

        // 检查目标 M4A 是否已完整可读（断点 3/4/5：幂等复用）
        val targetPath = session.audioPath?.takeIf { it.isNotBlank() }
            ?: File(store.filesRoot, "recordings/rec_recovered_${sid.take(6)}.m4a").absolutePath
        val targetFile = File(targetPath)
        val validSegments = mutableListOf<Pair<AudioSegmentEntity, M4aProbeResult>>()
        var corruptCount = 0
        for (seg in allSegments.sortedBy { it.segmentIndex }) {
            val f = File(seg.filePath)
            if (seg.state == AudioSegmentStates.MERGED && !store.fileOps.exists(f)) {
                continue
            }
            if (!store.fileOps.exists(f) || seg.state == AudioSegmentStates.CORRUPT) {
                if (seg.state != AudioSegmentStates.CORRUPT && seg.state != AudioSegmentStates.MERGED) {
                    store.updateAudioSegmentState(seg.id, AudioSegmentStates.CORRUPT)
                }
                corruptCount++
                continue
            }
            val p = muxer.probe(f)
            if (p.valid && p.durationMs > 0L) {
                validSegments += seg to p
            } else {
                store.updateAudioSegmentState(seg.id, AudioSegmentStates.CORRUPT)
                corruptCount++
            }
        }

        val expectedMinDurationMs = validSegments.sumOf { it.second.durationMs }
        val existingProbe = if (store.fileOps.exists(targetFile)) muxer.probe(targetFile) else M4aProbeResult(false)

        var reusedExisting = false
        var finalAudioPath: String? = null
        var finalDurationMs = session.durationMs
        var mergedCount = 0

        if (existingProbe.valid && existingProbe.seekable && existingProbe.durationMs >= expectedMinDurationMs) {
            reusedExisting = true
            finalAudioPath = targetFile.absolutePath
            finalDurationMs = maxOf(finalDurationMs, existingProbe.durationMs)
        } else if (validSegments.isNotEmpty()) {
            val tmpFile = File(targetFile.parentFile ?: store.filesRoot, "${targetFile.name}.recover.tmp")
            val mergeRes = muxer.mergeSegments(validSegments.map { File(it.first.filePath) }, tmpFile)
            if (!mergeRes.valid || !mergeRes.seekable) {
                store.fileOps.deleteFile(tmpFile)
                store.updateRecoveryState(sid, RecoveryStates.FAILED)
                return SessionRecoveryOutcome(
                    sessionId = sid,
                    recovered = false,
                    corruptSegmentCount = corruptCount,
                    error = mergeRes.error ?: "分段重封装验证失败"
                )
            }
            if (!store.fileOps.fsync(tmpFile)) {
                store.fileOps.deleteFile(tmpFile)
                store.updateRecoveryState(sid, RecoveryStates.FAILED)
                return SessionRecoveryOutcome(
                    sessionId = sid,
                    recovered = false,
                    corruptSegmentCount = corruptCount,
                    error = "恢复文件 fsync 失败"
                )
            }
            if (!store.fileOps.renameAtomic(tmpFile, targetFile)) {
                store.updateRecoveryState(sid, RecoveryStates.FAILED)
                return SessionRecoveryOutcome(
                    sessionId = sid,
                    recovered = false,
                    corruptSegmentCount = corruptCount,
                    error = "恢复文件原子重命名失败"
                )
            }
            finalAudioPath = targetFile.absolutePath
            finalDurationMs = maxOf(finalDurationMs, mergeRes.durationMs)
            mergedCount = validSegments.size
        } else if (existingProbe.valid && existingProbe.seekable && existingProbe.durationMs > 0L) {
            reusedExisting = true
            finalAudioPath = targetFile.absolutePath
            finalDurationMs = maxOf(finalDurationMs, existingProbe.durationMs)
        }

        // 无有效可解码音频严禁报告恢复成功，标记 FAILED 并保留既有字幕/元数据
        val hasValidAudio = finalAudioPath != null && finalDurationMs > 0L && (reusedExisting || mergedCount > 0)
        if (!hasValidAudio) {
            val uttsCount = store.listUtterances(sid).size
            store.updateRecoveryState(sid, RecoveryStates.FAILED)
            for (f in diskFiles.filter { it.name.endsWith(".part") }) {
                if (isPathContainedIn(store.filesRoot, f, store.fileOps)) {
                    store.fileOps.deleteFile(f)
                }
            }
            return SessionRecoveryOutcome(
                sessionId = sid,
                recovered = false,
                corruptSegmentCount = corruptCount,
                finalAudioPath = null,
                error = if (uttsCount > 0) {
                    "无有效可解码音频（已保留 $uttsCount 条既有字幕）"
                } else {
                    "未找到有效可解码音频分段或主文件"
                }
            )
        }

        // 计算尚未被 utterances/pending_audio_ranges 覆盖的尾部待处理区间（确定性 ID，保证重复恢复幂等）
        val utts = store.listUtterances(sid)
        val existingRanges = store.listPendingAudioRanges(sid)
        val coveredEndMs = maxOf(
            utts.maxOfOrNull { it.endMs } ?: 0L,
            existingRanges.maxOfOrNull { it.endMs } ?: 0L
        )
        var addedPending = 0
        val endedAt = session.endedAt ?: maxOf(session.createdAt + finalDurationMs, nowMs())

        store.runInTransaction {
            if (finalDurationMs > coveredEndMs + 200L) {
                val startSample = (coveredEndMs * sampleRate) / 1000L
                val endSample = (finalDurationMs * sampleRate) / 1000L
                val deterministicId = "rec_${sid}_${startSample}_${endSample}"
                val inserted = store.insertPendingAudioRangeIgnore(
                    PendingAudioRangeEntity(
                        id = deterministicId,
                        sessionId = sid,
                        seqIndex = (utts.maxOfOrNull { it.seqIndex } ?: -1) + 1,
                        startSample = startSample,
                        endSample = endSample,
                        startMs = coveredEndMs,
                        endMs = finalDurationMs,
                        sourceLang = null, // 未知历史分段语向保持 NULL，不猜测
                        targetLang = null,
                        asrEngine = null,
                        reason = PendingAudioReasons.RECOVERY,
                        processingState = ProcessingStates.PENDING_AUDIO,
                        failureReason = null,
                        createdAt = nowMs(),
                        updatedAt = nowMs()
                    )
                )
                if (inserted) addedPending++
            }
            for ((seg, _) in validSegments) {
                store.updateAudioSegmentState(seg.id, AudioSegmentStates.MERGED)
            }
            store.markSessionRecovered(sid, endedAt, finalDurationMs, finalAudioPath)
            val totalPending =
                store.listPendingAudioRanges(sid).count { it.processingState == ProcessingStates.PENDING_AUDIO } +
                utts.count {
                    it.processingState == ProcessingStates.PENDING_AUDIO ||
                        it.translationState == com.dkapp.data.db.TranslationStates.PENDING
                }
            store.updatePendingCatchUpCount(sid, totalPending)
        }

        // 仅在 DB 事务提交成功后清理临时分段与残留 .part 文件
        for ((seg, _) in validSegments) {
            val f = File(seg.filePath)
            if (isPathContainedIn(store.filesRoot, f, store.fileOps) && store.fileOps.exists(f)) {
                if (!store.fileOps.deleteFile(f)) {
                    store.upsertPendingDeletion(
                        PendingFileDeletionEntity(
                            id = "tmp_${seg.id}",
                            sessionId = sid,
                            targetPath = f.absolutePath,
                            isDirectory = false,
                            kind = PendingDeletionKinds.SEGMENT_TEMP,
                            createdAt = nowMs(),
                            retryCount = 0,
                            lastError = "临时分段删除失败"
                        )
                    )
                }
            }
        }
        // 清理残留未完成 .part 文件（断点 1）
        for (f in diskFiles.filter { it.name.endsWith(".part") }) {
            if (isPathContainedIn(store.filesRoot, f, store.fileOps)) {
                store.fileOps.deleteFile(f)
            }
        }

        return SessionRecoveryOutcome(
            sessionId = sid,
            recovered = true,
            reusedExistingAudio = reusedExisting,
            mergedSegmentCount = mergedCount,
            corruptSegmentCount = corruptCount,
            pendingRangeCount = addedPending,
            finalAudioPath = finalAudioPath
        )
    }
}
