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
import kotlinx.coroutines.CancellationException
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

data class SampleSpan(
    val startSample: Long,
    val endSample: Long,
    val reason: String = PendingAudioReasons.RECORDING_GAP
)

data class M4aMergeSegment(
    val file: File,
    val startSample: Long,
    val endSample: Long,
    val startMs: Long,
    val endMs: Long
)

enum class RecoveryStatus {
    COMPLETE,
    PARTIAL,
    PENDING_RECOVERY,
    NO_AUDIO,
    FAILED
}

data class SegmentAuditResult(
    val validSegments: List<AudioSegmentEntity>,
    val missingOrCorruptSegments: List<AudioSegmentEntity>,
    val gaps: List<SampleSpan>,
    val anomalies: List<String>,
    val expectedEndSample: Long,
    val isComplete: Boolean
)

/**
 * 纯 Kotlin 分段时间轴规划器（R03）：
 * - 按各段真实 `startSample` 锚定合并基准 PTS，避免独立 AAC-LC 分段（32×1024=32,768 vs 32,000）
 *   每段 +48 ms 帧填充 + priming 造成的累计时间轴漂移（300 段累计 > +14.4 s）。
 */
object SegmentTimelinePlanner {
    fun computeSegmentBasePtsUs(
        segStartSample: Long,
        prevWrittenEndPtsUs: Long,
        sampleRate: Int = 16_000
    ): Long {
        val nominalUs = (segStartSample.coerceAtLeast(0L) * 1_000_000L) / sampleRate.coerceAtLeast(1)
        return maxOf(nominalUs, prevWrittenEndPtsUs.coerceAtLeast(0L))
    }

    fun shouldStopCopyingSample(rawPtsUs: Long, expectedSegDurationUs: Long): Boolean =
        expectedSegDurationUs > 0L && rawPtsUs >= expectedSegDurationUs
}

/**
 * 半开采样区间 `[startSample, endSample)` 集合运算工具（S01 / S04）。
 */
object SampleSpanOps {
    fun overlaps(aStart: Long, aEnd: Long, bStart: Long, bEnd: Long): Boolean =
        aStart < bEnd && bStart < aEnd

    fun clamp(spans: List<SampleSpan>, start: Long, end: Long): List<SampleSpan> {
        if (end <= start || spans.isEmpty()) return emptyList()
        return spans.mapNotNull { sp ->
            val s = maxOf(sp.startSample, start)
            val e = minOf(sp.endSample, end)
            if (e > s) SampleSpan(s, e, sp.reason) else null
        }
    }

    fun normalize(
        spans: List<SampleSpan>,
        mergeAdjacent: Boolean = false,
        mergeOnlySameReason: Boolean = false
    ): List<SampleSpan> {
        val sorted = spans
            .filter { it.endSample > it.startSample }
            .sortedWith(compareBy<SampleSpan> { it.startSample }.thenBy { it.endSample })
        if (sorted.size <= 1) return sorted
        val out = mutableListOf<SampleSpan>()
        var cur = sorted.first()
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            val canMergeOverlap = next.startSample < cur.endSample &&
                (!mergeOnlySameReason || cur.reason == next.reason)
            val canMergeAdjacent = mergeAdjacent &&
                next.startSample == cur.endSample &&
                (!mergeOnlySameReason || cur.reason == next.reason)
            if (canMergeOverlap || canMergeAdjacent) {
                cur = SampleSpan(cur.startSample, maxOf(cur.endSample, next.endSample), cur.reason)
            } else if (next.startSample < cur.endSample) {
                // 不同原因的重叠区间：保留先开始区间完整范围，裁剪后续重叠部分避免重复
                val trimmedStart = maxOf(next.startSample, cur.endSample)
                if (next.endSample > trimmedStart) {
                    out += cur
                    cur = SampleSpan(trimmedStart, next.endSample, next.reason)
                }
            } else {
                out += cur
                cur = next
            }
        }
        out += cur
        return out
    }

    fun subtract(base: List<SampleSpan>, exclusions: List<SampleSpan>): List<SampleSpan> {
        if (base.isEmpty()) return emptyList()
        val normEx = normalize(exclusions, mergeAdjacent = true, mergeOnlySameReason = false)
        if (normEx.isEmpty()) return base.filter { it.endSample > it.startSample }
        val out = mutableListOf<SampleSpan>()
        for (b in base) {
            if (b.endSample <= b.startSample) continue
            var cursor = b.startSample
            for (ex in normEx) {
                if (ex.endSample <= cursor) continue
                if (ex.startSample >= b.endSample) break
                if (ex.startSample > cursor) {
                    out += SampleSpan(cursor, ex.startSample, b.reason)
                }
                cursor = maxOf(cursor, ex.endSample)
                if (cursor >= b.endSample) break
            }
            if (cursor < b.endSample) {
                out += SampleSpan(cursor, b.endSample, b.reason)
            }
        }
        return out
    }
}

/**
 * 纯 Kotlin 录音分段与缺口一致性审计器（R01）：
 * 核对预期结束采样点、序号连续性、重复/重叠、缺失/损坏分段、异步元数据与编码丢帧异常。
 */
object RecordingSegmentAuditor {
    private val LOSS_GAP_REASONS = setOf(
        PendingAudioReasons.ENCODE_QUEUE_DROP,
        PendingAudioReasons.SEGMENT_ABORT,
        PendingAudioReasons.SEGMENT_MISSING,
        PendingAudioReasons.SEGMENT_CORRUPT,
        PendingAudioReasons.RECORDING_GAP,
        PendingAudioReasons.STOP_TIMEOUT,
        PendingAudioReasons.AUDIO_GAP_MISSING
    )

    fun isLossGapReason(reason: String): Boolean {
        val base = reason.substringBefore(':')
        return base in LOSS_GAP_REASONS
    }

    fun isIntentionalSilenceReason(reason: String): Boolean =
        reason.substringBefore(':') == PendingAudioReasons.PLAYBACK_MUTE_SILENCE

    /** 历史沿用自 31d7757 (`finalDurationMs > coveredEndMs + 200L`) 的短区间工程参考分界，非产品验收阈值，不再用于静默丢弃。 */
    const val LEGACY_SHORT_SPAN_REF_MS = 200L

    enum class UnreconciledSpanKind {
        SUB_MS_ROUNDING,       // < 1 ms（小于 utterances 整数毫秒时间戳分辨率）
        SHORT_NEEDS_SCREEN,    // [1 ms, 200 ms) 短区间，留痕并待空闲 VAD 筛查
        STANDARD_NEEDS_SCREEN  // >= 200 ms 标准未对账区间，待空闲 VAD 筛查
    }

    fun classifyUnreconciledSpan(span: SampleSpan, sampleRate: Int = 16_000): UnreconciledSpanKind {
        val len = (span.endSample - span.startSample).coerceAtLeast(0L)
        val oneMsSamples = (sampleRate.toLong() / 1_000L).coerceAtLeast(1L)
        val shortRefSamples = (sampleRate.toLong() * LEGACY_SHORT_SPAN_REF_MS) / 1_000L
        return when {
            len < oneMsSamples -> UnreconciledSpanKind.SUB_MS_ROUNDING
            len < shortRefSamples -> UnreconciledSpanKind.SHORT_NEEDS_SCREEN
            else -> UnreconciledSpanKind.STANDARD_NEEDS_SCREEN
        }
    }

    /**
     * 基于集合差计算冷启动恢复中尚未对账的可恢复采样区间（S04 / T03）：
     * 严禁仅用 max(endMs) 推断中间全部已完成，也不再静默过滤 `< 200 ms` 未对账短区间。
     */
    fun computeUnreconciledSpans(
        recoverableSpans: List<SampleSpan>,
        lossGaps: List<SampleSpan>,
        accountedSpans: List<SampleSpan>,
        minSpanSamples: Long = 1L
    ): List<SampleSpan> {
        val validRecoverable = SampleSpanOps.normalize(recoverableSpans, mergeAdjacent = true)
        val cleanRecoverable = SampleSpanOps.subtract(validRecoverable, lossGaps)
        val accounted = SampleSpanOps.normalize(accountedSpans, mergeAdjacent = true)
        return SampleSpanOps.subtract(cleanRecoverable, accounted)
            .filter { (it.endSample - it.startSample) >= minSpanSamples }
    }

    fun audit(
        allSegments: List<AudioSegmentEntity>,
        validSegmentIds: Set<String>,
        explicitExpectedEndSample: Long = 0L,
        recordedLossGaps: List<SampleSpan> = emptyList(),
        hadEncoderFault: Boolean = false,
        hadCloseFailure: Boolean = false,
        hadStopTimeout: Boolean = false,
        hadMetadataFailure: Boolean = false,
        hadPersistFailure: Boolean = false,
        hadPriorGaps: Boolean = false,
        sampleRate: Int = 16_000
    ): SegmentAuditResult {
        val anomalies = mutableListOf<String>()
        if (hadEncoderFault) anomalies += "ENCODER_FAULT"
        if (hadCloseFailure) anomalies += "SEGMENT_CLOSE_FAILED"
        if (hadStopTimeout) anomalies += "STOP_DRAIN_TIMEOUT"
        if (hadMetadataFailure) anomalies += "SEGMENT_METADATA_INCOMPLETE"
        if (hadPersistFailure) anomalies += "PENDING_RANGE_PERSIST_FAILED"
        if (hadPriorGaps) anomalies += "PRIOR_PARTIAL_GAPS"

        // 按 segmentIndex 去重，优先保留有效分段，并标记重复序号异常
        val byIndex = linkedMapOf<Int, AudioSegmentEntity>()
        val missingOrCorrupt = mutableListOf<AudioSegmentEntity>()
        for (seg in allSegments.sortedWith(compareBy<AudioSegmentEntity> { it.segmentIndex }.thenBy { it.startSample })) {
            val isValid = seg.id in validSegmentIds && seg.endSample > seg.startSample
            val existing = byIndex[seg.segmentIndex]
            if (existing != null) {
                anomalies += "DUPLICATE_SEGMENT_INDEX:${seg.segmentIndex}"
                val existingValid = existing.id in validSegmentIds && existing.endSample > existing.startSample
                if (!existingValid && isValid) {
                    byIndex[seg.segmentIndex] = seg
                    missingOrCorrupt += existing
                } else if (!isValid) {
                    missingOrCorrupt += seg
                }
            } else {
                byIndex[seg.segmentIndex] = seg
                if (!isValid) {
                    missingOrCorrupt += seg
                }
            }
        }

        val validSorted = byIndex.values
            .filter { it.id in validSegmentIds && it.endSample > it.startSample }
            .sortedWith(compareBy<AudioSegmentEntity> { it.startSample }.thenBy { it.segmentIndex })

        val maxSegEnd = allSegments.maxOfOrNull { it.endSample } ?: 0L
        val maxLossEnd = recordedLossGaps.maxOfOrNull { it.endSample } ?: 0L
        val expectedEnd = maxOf(explicitExpectedEndSample, maxOf(maxSegEnd, maxLossEnd))

        val gaps = mutableListOf<SampleSpan>()
        val invalidBySpan = missingOrCorrupt
            .filter { it.endSample > it.startSample }
            .sortedBy { it.startSample }

        fun classifySpanReason(start: Long, end: Long): String {
            val lossMatch = recordedLossGaps.firstOrNull { it.startSample < end && it.endSample > start }
            if (lossMatch != null) return lossMatch.reason
            val invMatch = invalidBySpan.firstOrNull { it.startSample < end && it.endSample > start }
            if (invMatch != null) {
                return if (invMatch.state == AudioSegmentStates.CORRUPT) {
                    PendingAudioReasons.SEGMENT_CORRUPT
                } else {
                    PendingAudioReasons.SEGMENT_MISSING
                }
            }
            return PendingAudioReasons.RECORDING_GAP
        }

        if (validSorted.isEmpty()) {
            if (expectedEnd > 0L) {
                gaps += SampleSpan(0L, expectedEnd, classifySpanReason(0L, expectedEnd))
            }
        } else {
            val first = validSorted.first()
            if (first.startSample > 0L) {
                gaps += SampleSpan(0L, first.startSample, classifySpanReason(0L, first.startSample))
            } else if (first.segmentIndex > 0) {
                anomalies += "MISSING_HEAD_SEGMENT_INDEX:0..${first.segmentIndex - 1}"
            }
            var prev = first
            for (i in 1 until validSorted.size) {
                val cur = validSorted[i]
                if (cur.startSample < prev.endSample) {
                    anomalies += "OVERLAPPING_SEGMENTS:${prev.segmentIndex},${cur.segmentIndex}"
                } else if (cur.startSample > prev.endSample) {
                    gaps += SampleSpan(prev.endSample, cur.startSample, classifySpanReason(prev.endSample, cur.startSample))
                }
                if (cur.segmentIndex > prev.segmentIndex + 1) {
                    anomalies += "MISSING_SEGMENT_INDEX:${prev.segmentIndex + 1}..${cur.segmentIndex - 1}"
                }
                if (cur.endSample > prev.endSample) {
                    prev = cur
                }
            }
            if (expectedEnd > prev.endSample) {
                gaps += SampleSpan(prev.endSample, expectedEnd, classifySpanReason(prev.endSample, expectedEnd))
            }
        }

        // 将显式记录的丢帧/中止缺口并入（即使后续被补静音，也不得判定为完整录音）
        for (lg in recordedLossGaps) {
            if (lg.endSample <= lg.startSample) continue
            anomalies += "RECORDED_LOSS_GAP:${lg.reason}"
            val alreadyCovered = gaps.any { it.startSample <= lg.startSample && it.endSample >= lg.endSample }
            if (!alreadyCovered) {
                gaps += lg
            }
        }

        val normalizedGaps = gaps
            .filter { it.endSample > it.startSample }
            .sortedBy { it.startSample }
            .distinctBy { Triple(it.startSample, it.endSample, it.reason) }

        val isComplete = validSorted.isNotEmpty() &&
            normalizedGaps.isEmpty() &&
            missingOrCorrupt.isEmpty() &&
            anomalies.isEmpty() &&
            sampleRate > 0

        return SegmentAuditResult(
            validSegments = validSorted,
            missingOrCorruptSegments = missingOrCorrupt,
            gaps = normalizedGaps,
            anomalies = anomalies.distinct(),
            expectedEndSample = expectedEnd,
            isComplete = isComplete
        )
    }
}

interface M4aProbeAndMuxer {
    fun probe(file: File): M4aProbeResult
    fun mergeSegments(segments: List<File>, outputTmp: File): M4aProbeResult
    fun mergeSegmentsTimeline(segments: List<M4aMergeSegment>, outputTmp: File): M4aProbeResult =
        mergeSegments(segments.map { it.file }, outputTmp)
}

data class SessionRecoveryOutcome(
    val sessionId: String,
    val recovered: Boolean,
    val reusedExistingAudio: Boolean = false,
    val mergedSegmentCount: Int = 0,
    val corruptSegmentCount: Int = 0,
    val pendingRangeCount: Int = 0,
    val finalAudioPath: String? = null,
    val error: String? = null,
    val status: RecoveryStatus = if (recovered) RecoveryStatus.COMPLETE else RecoveryStatus.FAILED,
    val gaps: List<SampleSpan> = emptyList(),
    val anomalies: List<String> = emptyList()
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
    suspend fun markSessionRecoveredWithState(
        sessionId: String,
        endedAt: Long,
        durationMs: Long,
        audioPath: String?,
        recoveryState: String,
        isRecovered: Int
    ) {
        markSessionRecovered(sessionId, endedAt, durationMs, audioPath)
    }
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
                    session.recoveryState == RecoveryStates.RECOVERED_PARTIAL ||
                    session.recoveryState == RecoveryStates.FAILED ||
                    session.deleteState != com.dkapp.data.db.DeleteStates.NONE ||
                    session.pendingCatchUpCount > 0 ||
                    session.isStarred ||
                    store.listPendingAudioRanges(session.id).any { it.processingState == ProcessingStates.PENDING_AUDIO }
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
            if ((session.recoveryState == RecoveryStates.RECOVERED ||
                    session.recoveryState == RecoveryStates.RECOVERED_PARTIAL) &&
                session.endedAt != null
            ) continue

            outcomes += recoverSingleSessionLocked(session)
        }
        RecoveryReport(
            outcomes = outcomes,
            retriedDeletions = retriedOk,
            failedDeletions = failedDels
        )
    }

    suspend fun recoverSession(sessionId: String): SessionRecoveryOutcome? = store.storageMutex.withLock {
        if (sessionId in store.activeSessionIdsProvider()) return@withLock null
        val session = store.getSession(sessionId) ?: return@withLock null
        if (session.deleteState == com.dkapp.data.db.DeleteStates.PENDING_DELETE) return@withLock null
        recoverSingleSessionLocked(session)
    }

    private suspend fun recoverSingleSessionLocked(session: SessionEntity): SessionRecoveryOutcome {
        val sid = session.id
        val prevRecoveryState = session.recoveryState
        store.updateRecoveryState(sid, RecoveryStates.RECOVERING)

        val dbSegments = store.listAudioSegments(sid).sortedBy { it.segmentIndex }
        val segDir = File(store.filesRoot, "sessions/$sid/segments")
        val diskFiles = if (store.fileOps.exists(segDir) && store.fileOps.isDirectory(segDir)) {
            store.fileOps.listFiles(segDir)
        } else {
            emptyList()
        }

        // 发现磁盘上已 rename 为 seg_*.m4a 但尚未写入 DB 的分段（按文件名序号保留缺口，绝不重编号压缩）
        val knownPaths = dbSegments.map { it.filePath }.toSet()
        val untrackedFinalized = diskFiles
            .filter { it.name.startsWith("seg_") && it.name.endsWith(".m4a") && !it.name.endsWith(".part") }
            .filter { it.absolutePath !in knownPaths }
            .sortedBy { it.name }
        val maxKnownIdx = dbSegments.maxOfOrNull { it.segmentIndex } ?: -1
        var fallbackIdx = maxKnownIdx + 1
        var nextStartSample = dbSegments.maxOfOrNull { it.endSample } ?: 0L
        val allSegments = dbSegments.toMutableList()
        val segNameRegex = Regex("""^seg_(\d+)\.m4a$""")
        val defaultSegSamples = (2_000L * sampleRate) / 1000L
        for (f in untrackedFinalized) {
            val parsedIdx = segNameRegex.matchEntire(f.name)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val segIdx = parsedIdx ?: fallbackIdx
            fallbackIdx = maxOf(fallbackIdx, segIdx + 1)
            val nominalStart = if (parsedIdx != null) parsedIdx.toLong() * defaultSegSamples else nextStartSample
            val segStart = maxOf(nextStartSample, nominalStart)
            val probe = muxer.probe(f)
            val durMs = if (probe.valid) probe.durationMs else 0L
            val segSamples = (durMs * sampleRate) / 1000L
            val entity = AudioSegmentEntity(
                id = "seg_${sid}_${segIdx}",
                sessionId = sid,
                segmentIndex = segIdx,
                filePath = f.absolutePath,
                startSample = segStart,
                endSample = segStart + segSamples,
                startMs = (segStart * 1000L) / sampleRate,
                endMs = ((segStart + segSamples) * 1000L) / sampleRate,
                state = if (probe.valid && durMs > 0L) AudioSegmentStates.FINALIZED else AudioSegmentStates.CORRUPT,
                createdAt = nowMs()
            )
            store.upsertAudioSegment(entity)
            allSegments += entity
            nextStartSample = maxOf(nextStartSample, segStart + segSamples)
        }

        // 读取既有缺口记录（确保部分恢复重启/重复恢复不会被误判为完整）
        val existingAllRanges = store.listPendingAudioRanges(sid)
        val existingLossGaps = existingAllRanges
            .filter { RecordingSegmentAuditor.isLossGapReason(it.reason) }
            .map { SampleSpan(it.startSample, it.endSample, it.reason) }
        val hadPriorGaps = prevRecoveryState == RecoveryStates.RECOVERED_PARTIAL || existingLossGaps.isNotEmpty()

        val targetPath = session.audioPath?.takeIf { it.isNotBlank() }
            ?: File(store.filesRoot, "recordings/rec_recovered_${sid.take(6)}.m4a").absolutePath
        val targetFile = File(targetPath)
        val validProbes = linkedMapOf<String, M4aProbeResult>()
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
                validProbes[seg.id] = p
            } else {
                store.updateAudioSegmentState(seg.id, AudioSegmentStates.CORRUPT)
                corruptCount++
            }
        }

        val sessionExpectedSamples = (session.durationMs.coerceAtLeast(0L) * sampleRate) / 1000L
        val audit = RecordingSegmentAuditor.audit(
            allSegments = allSegments.filterNot { it.state == AudioSegmentStates.MERGED && !store.fileOps.exists(File(it.filePath)) },
            validSegmentIds = validProbes.keys,
            explicitExpectedEndSample = sessionExpectedSamples,
            recordedLossGaps = existingLossGaps,
            hadPriorGaps = hadPriorGaps,
            sampleRate = sampleRate
        )
        val expectedTotalMs = maxOf((audit.expectedEndSample * 1000L) / sampleRate, session.durationMs)
        val existingProbe = if (store.fileOps.exists(targetFile)) muxer.probe(targetFile) else M4aProbeResult(false)

        var reusedExisting = false
        var reusedMainOnlyComplete = false
        var finalAudioPath: String? = null
        var finalDurationMs = session.durationMs
        var mergedCount = 0
        val effectiveGaps = audit.gaps.toMutableList()
        val effectiveAnomalies = audit.anomalies.toMutableList()

        val existingCoversExpected = existingProbe.valid && existingProbe.seekable &&
            existingProbe.durationMs > 0L &&
            (expectedTotalMs <= 0L || existingProbe.durationMs + 250L >= expectedTotalMs)

        if (audit.validSegments.isNotEmpty()) {
            if (existingCoversExpected && corruptCount == 0 && audit.gaps.isEmpty() && !hadPriorGaps) {
                reusedExisting = true
                finalAudioPath = targetFile.absolutePath
                finalDurationMs = maxOf(finalDurationMs, existingProbe.durationMs)
            } else if (existingProbe.valid && existingProbe.seekable && existingProbe.durationMs > 0L &&
                prevRecoveryState == RecoveryStates.RECOVERED_PARTIAL && existingProbe.durationMs >= audit.validSegments.maxOf { it.endMs }
            ) {
                // 幂等复用已部分恢复的主文件（仍保持 PARTIAL 状态，不重复合并覆盖）
                reusedExisting = true
                finalAudioPath = targetFile.absolutePath
                finalDurationMs = maxOf(finalDurationMs, existingProbe.durationMs)
            } else {
                val mergeInputs = audit.validSegments.map {
                    M4aMergeSegment(
                        file = File(it.filePath),
                        startSample = it.startSample,
                        endSample = it.endSample,
                        startMs = it.startMs,
                        endMs = it.endMs
                    )
                }
                val tmpFile = File(targetFile.parentFile ?: store.filesRoot, "${targetFile.name}.recover.tmp")
                val mergeRes = muxer.mergeSegmentsTimeline(mergeInputs, tmpFile)
                if (!mergeRes.valid || !mergeRes.seekable) {
                    store.fileOps.deleteFile(tmpFile)
                    store.updateRecoveryState(sid, RecoveryStates.PENDING_RECOVERY)
                    return SessionRecoveryOutcome(
                        sessionId = sid,
                        recovered = false,
                        corruptSegmentCount = corruptCount,
                        error = mergeRes.error ?: "分段重封装验证失败",
                        status = RecoveryStatus.PENDING_RECOVERY,
                        gaps = effectiveGaps,
                        anomalies = effectiveAnomalies
                    )
                }
                if (!store.fileOps.fsync(tmpFile)) {
                    store.fileOps.deleteFile(tmpFile)
                    store.updateRecoveryState(sid, RecoveryStates.PENDING_RECOVERY)
                    return SessionRecoveryOutcome(
                        sessionId = sid,
                        recovered = false,
                        corruptSegmentCount = corruptCount,
                        error = "恢复文件 fsync 失败",
                        status = RecoveryStatus.PENDING_RECOVERY,
                        gaps = effectiveGaps,
                        anomalies = effectiveAnomalies
                    )
                }
                if (!store.fileOps.renameAtomic(tmpFile, targetFile)) {
                    store.updateRecoveryState(sid, RecoveryStates.PENDING_RECOVERY)
                    return SessionRecoveryOutcome(
                        sessionId = sid,
                        recovered = false,
                        corruptSegmentCount = corruptCount,
                        error = "恢复文件原子重命名失败",
                        status = RecoveryStatus.PENDING_RECOVERY,
                        gaps = effectiveGaps,
                        anomalies = effectiveAnomalies
                    )
                }
                finalAudioPath = targetFile.absolutePath
                finalDurationMs = maxOf(finalDurationMs, mergeRes.durationMs, audit.validSegments.maxOf { it.endMs })
                mergedCount = audit.validSegments.size
            }
        } else if (existingProbe.valid && existingProbe.seekable && existingProbe.durationMs > 0L) {
            reusedExisting = true
            finalAudioPath = targetFile.absolutePath
            finalDurationMs = maxOf(finalDurationMs, existingProbe.durationMs)
            if (allSegments.isEmpty() && corruptCount == 0) {
                // 无分段记录但主 M4A 可播可定位：不能把“无分段行”误报为 [0, end) 录音缺口，仅保留真实已知丢音与主文件时长不足
                effectiveGaps.clear()
                effectiveGaps += existingLossGaps
                effectiveAnomalies.removeAll { it.startsWith("RECORDED_LOSS_GAP:") }
                for (lg in existingLossGaps) {
                    if (lg.endSample > lg.startSample) {
                        effectiveAnomalies += "RECORDED_LOSS_GAP:${lg.reason}"
                    }
                }
                if (expectedTotalMs > 0L && existingProbe.durationMs + 250L < expectedTotalMs) {
                    val covEndSample = (existingProbe.durationMs * sampleRate) / 1000L
                    effectiveGaps += SampleSpan(covEndSample, audit.expectedEndSample, PendingAudioReasons.RECORDING_GAP)
                    effectiveAnomalies += "MAIN_AUDIO_DURATION_SHORT"
                } else if (effectiveGaps.isEmpty() && effectiveAnomalies.isEmpty() && !hadPriorGaps) {
                    reusedMainOnlyComplete = true
                }
            } else if (expectedTotalMs > 0L && existingProbe.durationMs + 250L < expectedTotalMs) {
                val covEndSample = (existingProbe.durationMs * sampleRate) / 1000L
                effectiveGaps += SampleSpan(covEndSample, audit.expectedEndSample, PendingAudioReasons.RECORDING_GAP)
                effectiveAnomalies += "MAIN_AUDIO_DURATION_SHORT"
            }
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
                },
                status = RecoveryStatus.FAILED,
                gaps = effectiveGaps,
                anomalies = effectiveAnomalies
            )
        }

        val isComplete = (audit.isComplete || reusedMainOnlyComplete) &&
            effectiveGaps.isEmpty() &&
            effectiveAnomalies.isEmpty() &&
            corruptCount == 0
        val targetStatus = if (isComplete) RecoveryStatus.COMPLETE else RecoveryStatus.PARTIAL
        val targetDbRecoveryState = if (isComplete) RecoveryStates.RECOVERED else RecoveryStates.RECOVERED_PARTIAL

        // 仅在 DB 事务提交成功后清理临时分段；部分恢复保留全部有效分段供后续核查/重试
        val utts = store.listUtterances(sid)
        // S04：按真实集合差计算尚未对账的可恢复区间，禁止仅依赖 max(endMs) 推断中间全部完成
        val recoverableSpans = if (audit.validSegments.isNotEmpty()) {
            audit.validSegments.map {
                SampleSpan(it.startSample, it.endSample, PendingAudioReasons.RECOVERY_UNVERIFIED)
            }
        } else {
            val endSampleFromDur = (finalDurationMs * sampleRate) / 1000L
            if (endSampleFromDur > 0L) {
                listOf(SampleSpan(0L, endSampleFromDur, PendingAudioReasons.RECOVERY_UNVERIFIED))
            } else {
                emptyList()
            }
        }
        val uttSpans = utts
            .filter {
                (it.processingState == ProcessingStates.COMMITTED || it.processingState == ProcessingStates.BLANK_OR_FAILED) &&
                    it.endMs > it.startMs
            }
            .map { SampleSpan((it.startMs * sampleRate) / 1000L, (it.endMs * sampleRate) / 1000L) }
        val rangeSpans = existingAllRanges
            .filter { it.endSample > it.startSample && it.failureReason != "SPLIT_PARTIAL_COVERAGE" }
            .map { SampleSpan(it.startSample, it.endSample) }
        // T03：保留全部未对账区间（含 < 200 ms 短区间与 < 1 ms 毫秒取整残差），不再静默过滤
        val unreconciledSpans = RecordingSegmentAuditor.computeUnreconciledSpans(
            recoverableSpans = recoverableSpans,
            lossGaps = effectiveGaps + existingLossGaps,
            accountedSpans = uttSpans + rangeSpans,
            minSpanSamples = 1L
        )
        var addedPending = 0
        val endedAt = session.endedAt ?: maxOf(session.createdAt + finalDurationMs, nowMs())

        try {
            store.runInTransaction {
                for (g in effectiveGaps) {
                    val gapId = "gap_${sid}_${g.startSample}_${g.endSample}"
                    store.insertPendingAudioRangeIgnore(
                        PendingAudioRangeEntity(
                            id = gapId,
                            sessionId = sid,
                            seqIndex = (utts.maxOfOrNull { it.seqIndex } ?: -1) + 1,
                            startSample = g.startSample,
                            endSample = g.endSample,
                            startMs = (g.startSample * 1000L) / sampleRate,
                            endMs = (g.endSample * 1000L) / sampleRate,
                            sourceLang = null,
                            targetLang = null,
                            asrEngine = null,
                            reason = g.reason,
                            processingState = ProcessingStates.BLANK_OR_FAILED,
                            failureReason = "RECORDING_GAP_DETECTED",
                            createdAt = nowMs(),
                            updatedAt = nowMs()
                        )
                    )
                }
                for (span in unreconciledSpans) {
                    val spStart = span.startSample
                    val spEnd = span.endSample
                    val spStartMs = (spStart * 1000L) / sampleRate
                    val spEndMs = ((spEnd * 1000L) / sampleRate).coerceAtLeast(spStartMs + 1L)
                    // 依时间顺序锚定 seqIndex，使 (seqIndex, startMs, id) 自然将中间未对账区间排在相邻语句之间
                    val seqIdx = utts.filter { it.endMs <= spStartMs }.maxOfOrNull { it.seqIndex } ?: 0
                    val deterministicId = "rec_${sid}_${spStart}_${spEnd}"
                    val spanKind = RecordingSegmentAuditor.classifyUnreconciledSpan(span, sampleRate)
                    val (rowReason, rowState, rowFailureReason) = when (spanKind) {
                        RecordingSegmentAuditor.UnreconciledSpanKind.SUB_MS_ROUNDING -> Triple(
                            PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED,
                            ProcessingStates.BLANK_OR_FAILED,
                            "SUB_MS_TIMESTAMP_ROUNDING"
                        )
                        RecordingSegmentAuditor.UnreconciledSpanKind.SHORT_NEEDS_SCREEN -> Triple(
                            PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED,
                            ProcessingStates.PENDING_AUDIO,
                            "RECOVERY_SHORT_NEEDS_VAD_SCREEN"
                        )
                        RecordingSegmentAuditor.UnreconciledSpanKind.STANDARD_NEEDS_SCREEN -> Triple(
                            PendingAudioReasons.RECOVERY_UNVERIFIED,
                            ProcessingStates.PENDING_AUDIO,
                            "RECOVERY_NEEDS_VAD_SCREEN"
                        )
                    }
                    val inserted = store.insertPendingAudioRangeIgnore(
                        PendingAudioRangeEntity(
                            id = deterministicId,
                            sessionId = sid,
                            seqIndex = seqIdx,
                            startSample = spStart,
                            endSample = spEnd,
                            startMs = spStartMs,
                            endMs = spEndMs,
                            sourceLang = null, // 未知历史分段语向保持 NULL，不猜测、不跨语合并
                            targetLang = null,
                            asrEngine = null,
                            reason = rowReason,
                            processingState = rowState,
                            failureReason = rowFailureReason,
                            createdAt = nowMs(),
                            updatedAt = nowMs()
                        )
                    )
                    if (inserted && rowState == ProcessingStates.PENDING_AUDIO) addedPending++
                }
                if (targetStatus == RecoveryStatus.COMPLETE) {
                    for (seg in audit.validSegments) {
                        store.updateAudioSegmentState(seg.id, AudioSegmentStates.MERGED)
                    }
                }
                store.markSessionRecoveredWithState(
                    sessionId = sid,
                    endedAt = endedAt,
                    durationMs = finalDurationMs,
                    audioPath = finalAudioPath,
                    recoveryState = targetDbRecoveryState,
                    isRecovered = if (isComplete) 1 else 0
                )
                val totalPending =
                    store.listPendingAudioRanges(sid).count { it.processingState == ProcessingStates.PENDING_AUDIO } +
                        utts.count {
                            it.processingState == ProcessingStates.PENDING_AUDIO ||
                                it.translationState == com.dkapp.data.db.TranslationStates.PENDING
                        }
                store.updatePendingCatchUpCount(sid, totalPending)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            runCatching { store.updateRecoveryState(sid, RecoveryStates.PENDING_RECOVERY) }
            return SessionRecoveryOutcome(
                sessionId = sid,
                recovered = false,
                mergedSegmentCount = mergedCount,
                corruptSegmentCount = corruptCount,
                finalAudioPath = finalAudioPath,
                error = "恢复结果写入数据库失败: ${t.message ?: t.javaClass.simpleName}",
                status = RecoveryStatus.PENDING_RECOVERY,
                gaps = effectiveGaps,
                anomalies = effectiveAnomalies
            )
        }

        // 仅当完整恢复时清理临时分段；部分恢复必须保留唯一可恢复的有效分段文件
        if (targetStatus == RecoveryStatus.COMPLETE) {
            for (seg in audit.validSegments) {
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
        }
        // 清理残留未完成 .part 文件（断点 1）
        for (f in diskFiles.filter { it.name.endsWith(".part") }) {
            if (isPathContainedIn(store.filesRoot, f, store.fileOps)) {
                store.fileOps.deleteFile(f)
            }
        }

        return SessionRecoveryOutcome(
            sessionId = sid,
            recovered = isComplete,
            reusedExistingAudio = reusedExisting,
            mergedSegmentCount = mergedCount,
            corruptSegmentCount = corruptCount,
            pendingRangeCount = addedPending,
            finalAudioPath = finalAudioPath,
            error = if (isComplete) null else "部分录音已恢复，存在缺口或异常 (${effectiveGaps.size} 处缺口)",
            status = targetStatus,
            gaps = effectiveGaps,
            anomalies = effectiveAnomalies
        )
    }
}
