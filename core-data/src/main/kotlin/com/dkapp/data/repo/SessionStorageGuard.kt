package com.dkapp.data.repo

import com.dkapp.audio.DefaultSegmentFileOps
import com.dkapp.audio.M4aTimingTrailer
import com.dkapp.audio.PcmJournalMetadata
import com.dkapp.audio.SegmentFileOps
import com.dkapp.audio.SegmentPcmJournal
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
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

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
    /**
     * 仅用于主录音首次发布的同盘原子无覆盖发布：
     * Android API 29+ 走 renameat2(RENAME_NOREPLACE) JNI；非 Android JVM 使用 Files.createLink(dst, src) 避免并发覆盖竞态；
     * 若目标已存在或当前平台/文件系统不支持，返回 false 由调用方保留原段待恢复。
     */
    fun renameIfAbsent(src: File, dst: File): Boolean {
        if (!exists(src)) return false
        dst.parentFile?.let { mkdirs(it) }
        if (android.os.Build.VERSION.SDK_INT >= 29) return AtomicNoReplaceNative.publish(src, dst)
        return try {
            java.nio.file.Files.createLink(dst.toPath(), src.toPath())
            try {
                java.nio.file.Files.deleteIfExists(src.toPath())
            } catch (_: IOException) {
                // 目标已原子发布，临时硬链接名清理失败不影响已发布主文件
            } catch (_: SecurityException) {
            }
            true
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: IOException) {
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

/**
 * Android 生产环境分段文件操作实现：复用已验证的 `renameat2(RENAME_NOREPLACE)` JNI
 * （[DefaultFileOps.renameIfAbsent]），避免 Android 上 `Files.createLink` 不可靠。
 */
object AndroidSegmentFileOps : SegmentFileOps by DefaultSegmentFileOps {
    override fun moveNoReplace(src: File, dst: File): Boolean =
        DefaultFileOps.renameIfAbsent(src, dst)
}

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
    val error: String? = null,
    val coverageVerified: Boolean = false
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
    val endMs: Long,
    val sampleRangeKnown: Boolean = true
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
    const val AAC_LC_FRAME_SAMPLES = 1024L
    const val VERIFIED_AAC_LC_PRIMING_SAMPLES = 2048L
    const val MAX_PCM_SEGMENT_SAMPLES = 16_000L * 30L

    sealed class TimelineMergeStep {
        data class Gap(val startSample: Long, val endSample: Long) : TimelineMergeStep() {
            val sampleCount: Long get() = endSample - startSample
        }

        data class Segment(val segment: M4aMergeSegment) : TimelineMergeStep() {
            val sampleCount: Long get() = segment.endSample - segment.startSample
        }
    }

    data class VerifiedPcmSlice(val startOffset: Int, val length: Int)

    fun computeSegmentBasePtsUs(
        segStartSample: Long,
        prevWrittenEndPtsUs: Long,
        sampleRate: Int = 16_000
    ): Long {
        val nominalUs = (segStartSample.coerceAtLeast(0L) * 1_000_000L) / sampleRate.coerceAtLeast(1)
        return maxOf(nominalUs, prevWrittenEndPtsUs.coerceAtLeast(0L))
    }

    fun planExactTimeline(
        segments: List<M4aMergeSegment>,
        maxSegmentSamples: Long = MAX_PCM_SEGMENT_SAMPLES
    ): List<TimelineMergeStep>? {
        if (segments.isEmpty() || maxSegmentSamples <= 0L) return null
        for (seg in segments) {
            if (!seg.sampleRangeKnown || seg.startSample < 0L || seg.endSample <= seg.startSample) {
                return null
            }
            if ((seg.endSample - seg.startSample) > maxSegmentSamples) {
                return null
            }
        }
        val sorted = segments.sortedWith(compareBy<M4aMergeSegment>({ it.startSample }, { it.endSample }))
        val steps = mutableListOf<TimelineMergeStep>()
        var cursor = 0L
        for (seg in sorted) {
            if (seg.startSample < cursor) return null
            if (seg.startSample > cursor) {
                steps += TimelineMergeStep.Gap(cursor, seg.startSample)
            }
            steps += TimelineMergeStep.Segment(seg)
            cursor = seg.endSample
        }
        return steps
    }

    fun expectedAacPaddedSampleCount(exactSampleCount: Long): Long? {
        if (exactSampleCount <= 0L) return null
        val frames = (exactSampleCount + (AAC_LC_FRAME_SAMPLES - 1L)) / AAC_LC_FRAME_SAMPLES
        if (frames > (Long.MAX_VALUE - VERIFIED_AAC_LC_PRIMING_SAMPLES) / AAC_LC_FRAME_SAMPLES) {
            return null
        }
        return frames * AAC_LC_FRAME_SAMPLES + VERIFIED_AAC_LC_PRIMING_SAMPLES
    }

    fun resolveVerifiedAacPcmSlice(
        decodedSampleCount: Int,
        exactSampleCount: Long,
        rawPacketCount: Int = -1,
        encoderDelaySamples: Int = 0
    ): VerifiedPcmSlice? {
        if (decodedSampleCount <= 0 || exactSampleCount <= 0L || exactSampleCount > Int.MAX_VALUE) return null
        val expectedPadded = expectedAacPaddedSampleCount(exactSampleCount) ?: return null
        val exactInt = exactSampleCount.toInt()
        if (decodedSampleCount.toLong() == expectedPadded) {
            return VerifiedPcmSlice(
                startOffset = VERIFIED_AAC_LC_PRIMING_SAMPLES.toInt(),
                length = exactInt
            )
        }
        if (decodedSampleCount == exactInt) {
            val expectedFrames = (exactSampleCount + (AAC_LC_FRAME_SAMPLES - 1L)) / AAC_LC_FRAME_SAMPLES
            val ambiguousExactMultiple =
                exactSampleCount % AAC_LC_FRAME_SAMPLES == 0L &&
                    encoderDelaySamples == 0 &&
                    rawPacketCount in 0..expectedFrames.toInt()
            if (ambiguousExactMultiple) return null
            return VerifiedPcmSlice(startOffset = 0, length = exactInt)
        }
        return null
    }

    /**
     * 合并时对带尾标记的新分段额外校验标记与时间线、包数及系统延迟一致性，防止错切；
     * 无标记旧分段保持原有 [resolveVerifiedAacPcmSlice] 兼容路径。
     */
    fun resolveVerifiedMergePcmSlice(
        trailer: M4aTimingTrailer?,
        decodedSampleCount: Int,
        exactSampleCount: Long,
        expectedStartSample: Long,
        rawPacketCount: Int,
        encoderDelaySamples: Int = 0
    ): VerifiedPcmSlice? {
        if (trailer == null) {
            return resolveVerifiedAacPcmSlice(
                decodedSampleCount = decodedSampleCount,
                exactSampleCount = exactSampleCount,
                rawPacketCount = rawPacketCount,
                encoderDelaySamples = encoderDelaySamples
            )
        }
        if (trailer.isMainFile) return null
        if (trailer.sampleRate != M4aTimingTrailer.EXPECTED_SAMPLE_RATE) return null
        if (trailer.primingSamples < 0 || trailer.tailPaddingSamples < 0) return null
        if (encoderDelaySamples < 0) return null
        if (exactSampleCount <= 0L || exactSampleCount > Int.MAX_VALUE || trailer.validSampleCount != exactSampleCount) {
            return null
        }
        if (trailer.segmentStartSample != null && trailer.segmentStartSample != expectedStartSample) {
            return null
        }
        if (rawPacketCount <= 0 || trailer.encodedPacketCount != rawPacketCount) return null
        if (encoderDelaySamples > 0 && trailer.primingSamples != encoderDelaySamples) return null
        val expectedContainerSamples = trailer.encodedPacketCount.toLong() * AAC_LC_FRAME_SAMPLES
        if (decodedSampleCount.toLong() == expectedContainerSamples) {
            val exactInt = exactSampleCount.toInt()
            if (trailer.primingSamples < 0 || trailer.primingSamples + exactInt > decodedSampleCount) return null
            return VerifiedPcmSlice(startOffset = trailer.primingSamples, length = exactInt)
        }
        if (decodedSampleCount.toLong() == exactSampleCount && trailer.primingSamples == 0) {
            return VerifiedPcmSlice(startOffset = 0, length = exactSampleCount.toInt())
        }
        return null
    }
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

    /**
     * 正常停录进入部分恢复（Partial）时的持久化时长：仅取真实采集时间轴采样换算，
     * 避免把墙钟耗时或未核实容器封装时长写入 session.durationMs 诱发二次恢复假缺口。
     */
    fun resolvePartialStopDurationMs(
        timelineSamplesWritten: Long,
        sampleRate: Int = 16_000
    ): Long = if (timelineSamplesWritten > 0L && sampleRate > 0) {
        (timelineSamplesWritten * 1_000L) / sampleRate.toLong()
    } else {
        0L
    }

    /**
     * 恢复审计读取 session.durationMs 作为预期结束采样点的判定：
     * - 无任何分段（仅主文件）时保留 session.durationMs 以检出主文件独有短缺；
     * - 存在分段且上次已处于 RECOVERED_PARTIAL（真实缺口已落盘），或 session.durationMs
     *   恰等于未核实主文件的封装探测时长时，不将其当作真实采样尾。
     */
    fun resolveRecoveryExpectedEndSample(
        hasAnySegment: Boolean,
        prevRecoveryState: String,
        sessionDurationMs: Long,
        existingMainPlayable: Boolean,
        existingMainCoverageVerified: Boolean,
        existingMainDurationMs: Long,
        sampleRate: Int = 16_000
    ): Long {
        if (sessionDurationMs <= 0L || sampleRate <= 0) return 0L
        if (hasAnySegment) {
            if (prevRecoveryState == RecoveryStates.RECOVERED_PARTIAL) return 0L
            if (existingMainPlayable &&
                !existingMainCoverageVerified &&
                sessionDurationMs == existingMainDurationMs
            ) {
                return 0L
            }
        }
        return (sessionDurationMs * sampleRate.toLong()) / 1_000L
    }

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

data class M4aRebuildResult(
    val valid: Boolean,
    val durationMs: Long = 0L,
    val seekable: Boolean = false,
    val trailer: M4aTimingTrailer? = null,
    val error: String? = null
)

interface M4aProbeAndMuxer {
    fun probe(file: File): M4aProbeResult
    fun mergeSegments(segments: List<File>, outputTmp: File): M4aProbeResult
    fun mergeSegmentsTimeline(segments: List<M4aMergeSegment>, outputTmp: File): M4aProbeResult =
        mergeSegments(segments.map { it.file }, outputTmp)
    fun rebuildSegmentFromPcm16(
        pcm16Bytes: ByteArray,
        outputTmp: File,
        sampleRate: Int,
        bitRate: Int,
        segmentIndex: Int,
        segmentStartSample: Long
    ): M4aRebuildResult = M4aRebuildResult(valid = false, error = "UNSUPPORTED")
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
    private companion object {
        val SEALED_SEGMENT_NAME_REGEX = Regex("""^seg_([0-9]{6,})\.m4a$""")
        val SEALED_SEGMENT_PART_NAME_REGEX = Regex("""^seg_([0-9]{6,})\.m4a\.part$""")
        val ACTIVE_PCM_JOURNAL_NAME_REGEX = SegmentPcmJournal.JOURNAL_FILE_NAME_REGEX
        const val MAX_PART_FILE_BYTES = 16L * 1024L * 1024L
        const val DEFAULT_SEGMENT_BIT_RATE = 32_000
        const val MAX_REASONABLE_SESSION_SAMPLES = 16_000L * 3600L * 24L
        const val MAX_REASONABLE_SINGLE_SEGMENT_SAMPLES = SegmentPcmJournal.MAX_TOTAL_SAMPLES
    }

    private fun isReasonableSegmentRange(startSample: Long, sampleCount: Long): Boolean =
        startSample in 0L..MAX_REASONABLE_SESSION_SAMPLES &&
            sampleCount in 1L..MAX_REASONABLE_SINGLE_SEGMENT_SAMPLES &&
            startSample <= MAX_REASONABLE_SESSION_SAMPLES - sampleCount

    private fun safeSampleToMs(sample: Long): Long {
        if (sample <= 0L || sampleRate <= 0) return 0L
        val sr = sampleRate.toLong()
        return (sample / sr) * 1_000L + ((sample % sr) * 1_000L) / sr
    }

    private fun hasCommittedRangeOverlap(
        committedSegments: Collection<AudioSegmentEntity>,
        segIdx: Int,
        startSample: Long,
        endSample: Long
    ): Boolean = committedSegments.any { s ->
        s.segmentIndex != segIdx &&
            s.state != AudioSegmentStates.WRITING &&
            s.state != AudioSegmentStates.CORRUPT &&
            s.endSample > s.startSample &&
            SampleSpanOps.overlaps(s.startSample, s.endSample, startSample, endSample)
    }

    private fun hasLossGapOverlap(
        lossGaps: List<SampleSpan>,
        startSample: Long,
        endSample: Long
    ): Boolean = lossGaps.any { g ->
        g.endSample > g.startSample && SampleSpanOps.overlaps(g.startSample, g.endSample, startSample, endSample)
    }

    private fun realDirIfSafe(parent: File, childName: String): File? {
        if (!isValidSessionId(childName)) return null
        val child = File(parent, childName)
        if (!store.fileOps.exists(child) || !store.fileOps.isDirectory(child)) return null
        if (!isPathContainedIn(store.filesRoot, child, store.fileOps)) return null
        val attrs = runCatching {
            Files.readAttributes(child.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return null
        if (!attrs.isDirectory || attrs.isSymbolicLink || attrs.isOther) return null
        val expectedCanon = File(store.fileOps.canonicalPath(parent), childName).path
        val actualCanon = store.fileOps.canonicalPath(child)
        return if (actualCanon == expectedCanon) child else null
    }

    private fun resolveSafeSegmentsDir(sessionId: String): File? {
        if (!isValidSessionId(sessionId)) return null
        val rootCanon = File(store.fileOps.canonicalPath(store.filesRoot))
        val sessionsDir = realDirIfSafe(rootCanon, "sessions") ?: return null
        val sessionDir = realDirIfSafe(sessionsDir, sessionId) ?: return null
        return realDirIfSafe(sessionDir, "segments")
    }

    private fun isRegularNonSymlinkInDir(file: File, dir: File): Boolean {
        val name = file.name
        if (name.isBlank() || name == "." || name == ".." ||
            name.contains('/') || name.contains('\\') || name.contains('\u0000')
        ) {
            return false
        }
        if (!store.fileOps.exists(file) || store.fileOps.isDirectory(file)) return false
        if (!isPathContainedIn(dir, file, store.fileOps)) return false
        val attrs = runCatching {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return false
        return attrs.isRegularFile && !attrs.isSymbolicLink && !attrs.isOther
    }

    private suspend fun hasRetainedSegments(sessionId: String): Boolean {
        val hasUnmergedDbSeg = store.listAudioSegments(sessionId).any { seg ->
            seg.state != AudioSegmentStates.MERGED && store.fileOps.exists(File(seg.filePath))
        }
        if (hasUnmergedDbSeg) return true
        val segsDir = resolveSafeSegmentsDir(sessionId) ?: return false
        return store.fileOps.listFiles(segsDir).any { f ->
            isRegularNonSymlinkInDir(f, segsDir) &&
                store.fileOps.length(f) > 0L &&
                (SEALED_SEGMENT_NAME_REGEX.matches(f.name) ||
                    SEALED_SEGMENT_PART_NAME_REGEX.matches(f.name) ||
                    ACTIVE_PCM_JOURNAL_NAME_REGEX.matches(f.name))
        }
    }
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

    private suspend fun isSessionProtectedFromCleanup(session: SessionEntity): Boolean {
        if (session.endedAt == null ||
            session.recoveryState == RecoveryStates.PENDING_RECOVERY ||
            session.recoveryState == RecoveryStates.RECOVERING ||
            session.recoveryState == RecoveryStates.RECOVERED_PARTIAL ||
            session.recoveryState == RecoveryStates.FAILED ||
            session.pendingCatchUpCount > 0 ||
            session.isStarred
        ) {
            return true
        }
        if (store.listPendingAudioRanges(session.id).any { it.processingState == ProcessingStates.PENDING_AUDIO }) {
            return true
        }
        return hasRetainedSegments(session.id)
    }

    private suspend fun shouldSkipHistoricalDeletionLocked(entry: PendingFileDeletionEntity): Boolean {
        if (entry.kind == PendingDeletionKinds.SESSION_DELETE) return false
        val session = store.getSession(entry.sessionId) ?: return true
        if (session.deleteState == com.dkapp.data.db.DeleteStates.PENDING_DELETE) return false
        if (isSessionProtectedFromCleanup(session)) return true
        if (entry.kind == PendingDeletionKinds.SEGMENT_TEMP) {
            val target = File(entry.targetPath)
            if (SEALED_SEGMENT_NAME_REGEX.matches(target.name)) return true
            val mainPath = session.audioPath?.takeIf { it.isNotBlank() }
            if (mainPath != null &&
                store.fileOps.canonicalPath(target) == store.fileOps.canonicalPath(File(mainPath))
            ) {
                return true
            }
        }
        return false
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
            if (shouldSkipHistoricalDeletionLocked(entry)) {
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
                                if (s.deleteState != com.dkapp.data.db.DeleteStates.PENDING_DELETE) {
                                    store.updateDeleteState(entry.sessionId, com.dkapp.data.db.DeleteStates.NONE)
                                }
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
                if (session.deleteState != com.dkapp.data.db.DeleteStates.NONE ||
                    isSessionProtectedFromCleanup(session)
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
        val (retriedOk, retryErr) = retryPendingDeletionsLocked(
            setOf(PendingDeletionKinds.SEGMENT_TEMP)
        )
        val failedDels = if (retryErr != null) 1 else 0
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
        if (!isValidSessionId(sid)) {
            return SessionRecoveryOutcome(
                sessionId = sid,
                recovered = false,
                error = "非法会话 ID，拒绝恢复",
                status = RecoveryStatus.FAILED
            )
        }
        val prevRecoveryState = session.recoveryState
        store.updateRecoveryState(sid, RecoveryStates.RECOVERING)

        val dbSegments = store.listAudioSegments(sid).sortedBy { it.segmentIndex }
        val dbSegByIndex = linkedMapOf<Int, AudioSegmentEntity>()
        for (s in dbSegments) {
            val prev = dbSegByIndex[s.segmentIndex]
            val curCommitted = s.state != AudioSegmentStates.WRITING && s.state != AudioSegmentStates.CORRUPT
            val prevCommitted = prev != null && prev.state != AudioSegmentStates.WRITING && prev.state != AudioSegmentStates.CORRUPT
            if (prev == null || (curCommitted && !prevCommitted)) {
                dbSegByIndex[s.segmentIndex] = s
            }
        }
        val dbSegmentIds = dbSegments.map { it.id }.toSet()
        val dbSegById = dbSegments.associateBy { it.id }
        val segDir = resolveSafeSegmentsDir(sid)
        val preRecoveryAnomalies = mutableListOf<String>()
        if (segDir == null) {
            val rawSessionsDir = File(store.filesRoot, "sessions")
            val rawSessionDir = File(rawSessionsDir, sid)
            val rawSegDir = File(rawSessionDir, "segments")
            val hasUnsafeDir = runCatching { Files.isSymbolicLink(rawSessionsDir.toPath()) }.getOrDefault(false) ||
                runCatching { Files.isSymbolicLink(rawSessionDir.toPath()) }.getOrDefault(false) ||
                runCatching { Files.isSymbolicLink(rawSegDir.toPath()) }.getOrDefault(false)
            if (hasUnsafeDir) {
                preRecoveryAnomalies += "UNSAFE_SEGMENTS_DIR_SKIPPED"
            }
        }
        val rawDiskFiles = if (segDir != null) {
            store.fileOps.listFiles(segDir)
        } else {
            emptyList()
        }

        // 读取既有区间与已知真实丢失区间（供恢复三阶段预先检测丢失区间与 DB 状态冲突）
        val existingAllRanges = store.listPendingAudioRanges(sid)
        val existingLossGaps = existingAllRanges
            .filter { RecordingSegmentAuditor.isLossGapReason(it.reason) }
            .map { SampleSpan(it.startSample, it.endSample, it.reason) }
        val hadPriorGaps = prevRecoveryState == RecoveryStates.RECOVERED_PARTIAL || existingLossGaps.isNotEmpty()

        val journalMetaByIndex = linkedMapOf<Int, Pair<File, PcmJournalMetadata>>()
        val conflictingJournalIndices = mutableSetOf<Int>()
        val redundantJournalsToDelete = linkedSetOf<File>()
        val recoveredFromPartOrJournal = linkedMapOf<Int, AudioSegmentEntity>()

        fun targetSegmentId(segIdx: Int, existingDb: AudioSegmentEntity?): String? {
            if (existingDb != null && existingDb.state == AudioSegmentStates.WRITING) {
                return existingDb.id
            }
            val candidateId = "seg_${sid}_${segIdx}"
            return candidateId.takeIf { it !in dbSegById }
        }

        fun nonConflictingJournalStartForTrailer(
            segIdx: Int,
            validSamples: Long,
            existingSegments: Collection<AudioSegmentEntity>
        ): Long? {
            if (segIdx in conflictingJournalIndices) return null
            val jm = journalMetaByIndex[segIdx]?.second ?: return null
            if (jm.hasTrailingJunk || jm.totalValidSamples != validSamples) return null
            val existingDb = dbSegByIndex[segIdx]
            if (existingDb != null && existingDb.state != AudioSegmentStates.WRITING) return null
            if (existingDb != null && existingDb.state == AudioSegmentStates.WRITING &&
                existingDb.startSample > 0L && existingDb.startSample != jm.startSample
            ) return null
            if (hasCommittedRangeOverlap(existingSegments, segIdx, jm.startSample, jm.endSample)) return null
            if (hasLossGapOverlap(existingLossGaps, jm.startSample, jm.endSample)) return null
            return jm.startSample
        }

        // 0. 仅轻量校验并索引活动段私有 PCM 日志元数据（不在内存累存多个日志全量 PCM）
        if (segDir != null) {
            for (f in rawDiskFiles.sortedBy { it.name }) {
                if (ACTIVE_PCM_JOURNAL_NAME_REGEX.matches(f.name)) {
                    if (!isRegularNonSymlinkInDir(f, segDir)) {
                        preRecoveryAnomalies += "UNSAFE_SEGMENT_ENTRY_SKIPPED:${f.name}"
                        continue
                    }
                    val parsedIdx = ACTIVE_PCM_JOURNAL_NAME_REGEX.matchEntire(f.name)
                        ?.groupValues?.getOrNull(1)?.let(SegmentPcmJournal::parseCanonicalSegmentIndex)
                    val meta = if (parsedIdx != null) {
                        SegmentPcmJournal.readMetadata(
                            file = f,
                            expectedSegmentIndex = parsedIdx,
                            expectedSampleRate = sampleRate,
                            expectedSessionId = sid
                        )
                    } else null
                    if (meta == null) {
                        preRecoveryAnomalies += "PCM_JOURNAL_INVALID:${f.name}"
                        continue
                    }
                    if (!isReasonableSegmentRange(meta.startSample, meta.totalValidSamples)) {
                        preRecoveryAnomalies += "PCM_JOURNAL_UNREASONABLE_RANGE:${meta.segmentIndex}"
                        continue
                    }
                    if (meta.segmentIndex in conflictingJournalIndices) {
                        preRecoveryAnomalies += "PCM_JOURNAL_CONFLICT:${meta.segmentIndex}"
                        continue
                    }
                    if (meta.segmentIndex in journalMetaByIndex) {
                        journalMetaByIndex.remove(meta.segmentIndex)
                        conflictingJournalIndices += meta.segmentIndex
                        preRecoveryAnomalies += "PCM_JOURNAL_CONFLICT:${meta.segmentIndex}"
                        continue
                    }
                    journalMetaByIndex[meta.segmentIndex] = f to meta
                } else if (f.name.endsWith(".pcm.wal")) {
                    preRecoveryAnomalies += "UNKNOWN_PCM_JOURNAL_RETAINED:${f.name}"
                }
            }

            // 1. 恢复可信、已封口未改名的 .part（须校验非符号链接、大小/起点上限、DB/丢失区间无冲突、合法尾 box 及可播放）
            for (f in rawDiskFiles.sortedBy { it.name }) {
                if (!f.name.endsWith(".part")) continue
                val match = SEALED_SEGMENT_PART_NAME_REGEX.matchEntire(f.name)
                if (match == null) {
                    preRecoveryAnomalies += "UNSEALED_PART_FILE_RETAINED:${f.name}"
                    continue
                }
                if (!isRegularNonSymlinkInDir(f, segDir) || store.fileOps.length(f) !in 1L..MAX_PART_FILE_BYTES) {
                    preRecoveryAnomalies += "UNSAFE_SEGMENT_ENTRY_SKIPPED:${f.name}"
                    continue
                }
                val segIdx = match.groupValues.getOrNull(1)?.let(SegmentPcmJournal::parseCanonicalSegmentIndex)
                if (segIdx == null) {
                    preRecoveryAnomalies += "UNSEALED_PART_FILE_RETAINED:${f.name}"
                    continue
                }
                val finalName = f.name.removeSuffix(".part")
                val finalFile = File(segDir, finalName)
                if (store.fileOps.exists(finalFile) ||
                    runCatching { Files.isSymbolicLink(finalFile.toPath()) }.getOrDefault(false)
                ) {
                    preRecoveryAnomalies += "PART_CONFLICTS_WITH_FINAL:$segIdx"
                    continue
                }
                val existingDb = dbSegByIndex[segIdx]
                if (segIdx in recoveredFromPartOrJournal) {
                    preRecoveryAnomalies += "PART_CONFLICTS_WITH_FINAL:$segIdx"
                    continue
                }
                if (existingDb != null && existingDb.state != AudioSegmentStates.WRITING) {
                    preRecoveryAnomalies += "PART_CONFLICTS_WITH_DB:$segIdx"
                    continue
                }
                val trailer = M4aTimingTrailer.readVerified(f)
                if (trailer == null) {
                    // 无合法自描述尾 box（例如旧版残片或无 moov 截断）：严禁删、严禁猜包、严禁当有效段
                    preRecoveryAnomalies += "UNSEALED_PART_FILE_RETAINED:$segIdx"
                    continue
                }
                if (trailer.isMainFile ||
                    trailer.sampleRate != sampleRate ||
                    (trailer.segmentIndex != null && trailer.segmentIndex != segIdx)
                ) {
                    preRecoveryAnomalies += "PART_TRAILER_MISMATCH:$segIdx"
                    continue
                }
                val exactStart = trailer.segmentStartSample
                    ?: nonConflictingJournalStartForTrailer(
                        segIdx = segIdx,
                        validSamples = trailer.validSampleCount,
                        existingSegments = dbSegments + recoveredFromPartOrJournal.values
                    )
                if (exactStart == null) {
                    preRecoveryAnomalies += "PART_MISSING_EXACT_RANGE:$segIdx"
                    continue
                }
                if (!isReasonableSegmentRange(exactStart, trailer.validSampleCount)) {
                    preRecoveryAnomalies += "PART_UNREASONABLE_RANGE:$segIdx"
                    continue
                }
                val exactEnd = exactStart + trailer.validSampleCount
                val resolvedSegId = targetSegmentId(segIdx, existingDb)
                if (resolvedSegId == null) {
                    preRecoveryAnomalies += "PART_CONFLICTS_WITH_DB:$segIdx"
                    continue
                }
                if (existingDb != null && existingDb.state == AudioSegmentStates.WRITING &&
                    existingDb.startSample > 0L && existingDb.startSample != exactStart
                ) {
                    preRecoveryAnomalies += "PART_CONFLICTS_WITH_DB:$segIdx"
                    continue
                }
                if (hasCommittedRangeOverlap(dbSegments + recoveredFromPartOrJournal.values, segIdx, exactStart, exactEnd)) {
                    preRecoveryAnomalies += "SEGMENT_RANGE_CONFLICTS_WITH_DB:$segIdx"
                    continue
                }
                if (hasLossGapOverlap(existingLossGaps, exactStart, exactEnd)) {
                    preRecoveryAnomalies += "PART_CONFLICTS_WITH_LOSS_GAP:$segIdx"
                    continue
                }
                val partProbe = muxer.probe(f)
                if (!partProbe.valid || !partProbe.seekable || partProbe.durationMs <= 0L) {
                    preRecoveryAnomalies += "UNSEALED_PART_FILE_RETAINED:$segIdx"
                    continue
                }
                if (!store.fileOps.renameIfAbsent(f, finalFile)) {
                    preRecoveryAnomalies += "PART_PUBLISH_CONFLICT:$segIdx"
                    continue
                }
                recoveredFromPartOrJournal[segIdx] = AudioSegmentEntity(
                    id = resolvedSegId,
                    sessionId = sid,
                    segmentIndex = segIdx,
                    filePath = finalFile.absolutePath,
                    startSample = exactStart,
                    endSample = exactEnd,
                    startMs = safeSampleToMs(exactStart),
                    endMs = safeSampleToMs(exactEnd),
                    state = AudioSegmentStates.FINALIZED,
                    createdAt = nowMs()
                )
                preRecoveryAnomalies += "RECOVERED_SEALED_PART:$segIdx"
                // 仅凭时间戳相同不足以证明现存 wal 与已封口 .part 内容完全一致，故不销毁现存 wal
            }

            // 2. 若未封口且私有 PCM 日志有效，逐个按需读取已校验连续前缀经同一编码器重建原段，fsync + 验证可播放 + 无覆盖发布
            for ((segIdx, entryPair) in journalMetaByIndex.toSortedMap()) {
                val (journalFile, meta) = entryPair
                if (segIdx in recoveredFromPartOrJournal) continue
                val finalName = journalFile.name.removeSuffix(".pcm.wal") + ".m4a"
                val finalFile = File(segDir, finalName)
                if (store.fileOps.exists(finalFile) ||
                    runCatching { Files.isSymbolicLink(finalFile.toPath()) }.getOrDefault(false)
                ) {
                    // 既有 final 仅时间相同不能证明内容相同：严禁覆盖 final、销毁现存 wal 或登记日志重建成功
                    preRecoveryAnomalies += "PCM_JOURNAL_CONFLICTS_WITH_FINAL:$segIdx"
                    continue
                }
                val existingDb = dbSegByIndex[segIdx]
                if (existingDb != null && existingDb.state != AudioSegmentStates.WRITING) {
                    preRecoveryAnomalies += "PCM_JOURNAL_CONFLICTS_WITH_DB:$segIdx"
                    continue
                }
                if (existingDb != null && existingDb.state == AudioSegmentStates.WRITING &&
                    existingDb.startSample > 0L && existingDb.startSample != meta.startSample
                ) {
                    preRecoveryAnomalies += "PCM_JOURNAL_CONFLICTS_WITH_DB:$segIdx"
                    continue
                }
                if (hasCommittedRangeOverlap(dbSegments + recoveredFromPartOrJournal.values, segIdx, meta.startSample, meta.endSample)) {
                    preRecoveryAnomalies += "SEGMENT_RANGE_CONFLICTS_WITH_DB:$segIdx"
                    continue
                }
                if (hasLossGapOverlap(existingLossGaps, meta.startSample, meta.endSample)) {
                    preRecoveryAnomalies += "PCM_JOURNAL_CONFLICTS_WITH_LOSS_GAP:$segIdx"
                    continue
                }
                val resolvedSegId = targetSegmentId(segIdx, existingDb)
                if (resolvedSegId == null) {
                    preRecoveryAnomalies += "PCM_JOURNAL_CONFLICTS_WITH_DB:$segIdx"
                    continue
                }
                // 逐个按需加载单个日志全量 PCM，避免多日志并发驻留内存
                val prefix = SegmentPcmJournal.readValidPrefix(
                    file = journalFile,
                    expectedSegmentIndex = segIdx,
                    expectedSampleRate = sampleRate,
                    expectedSessionId = sid
                )
                if (prefix == null || !isReasonableSegmentRange(prefix.startSample, prefix.totalValidSamples)) {
                    preRecoveryAnomalies += "PCM_JOURNAL_INVALID:${journalFile.name}"
                    continue
                }
                if (hasCommittedRangeOverlap(dbSegments + recoveredFromPartOrJournal.values, segIdx, prefix.startSample, prefix.endSample)) {
                    preRecoveryAnomalies += "SEGMENT_RANGE_CONFLICTS_WITH_DB:$segIdx"
                    continue
                }
                if (hasLossGapOverlap(existingLossGaps, prefix.startSample, prefix.endSample)) {
                    preRecoveryAnomalies += "PCM_JOURNAL_CONFLICTS_WITH_LOSS_GAP:$segIdx"
                    continue
                }
                val tmpFile = File(segDir, ".${finalName}.rebuild.${UUID.randomUUID().toString().take(8)}.tmp")
                val rebuildRes = try {
                    muxer.rebuildSegmentFromPcm16(
                        pcm16Bytes = prefix.pcm16Bytes,
                        outputTmp = tmpFile,
                        sampleRate = prefix.sampleRate,
                        bitRate = DEFAULT_SEGMENT_BIT_RATE,
                        segmentIndex = prefix.segmentIndex,
                        segmentStartSample = prefix.startSample
                    )
                } catch (ce: CancellationException) {
                    store.fileOps.deleteFile(tmpFile)
                    throw ce
                } catch (_: Throwable) {
                    store.fileOps.deleteFile(tmpFile)
                    preRecoveryAnomalies += "JOURNAL_REBUILD_FAILED:$segIdx"
                    continue
                }
                if (!rebuildRes.valid || !rebuildRes.seekable || rebuildRes.durationMs <= 0L) {
                    store.fileOps.deleteFile(tmpFile)
                    preRecoveryAnomalies += "JOURNAL_REBUILD_FAILED:$segIdx"
                    continue
                }
                val rt = rebuildRes.trailer
                val fileTrailer = M4aTimingTrailer.readVerified(tmpFile)
                val trailerVerified = rt != null &&
                    fileTrailer == rt &&
                    !rt.isMainFile &&
                    rt.sampleRate == sampleRate &&
                    rt.segmentIndex == prefix.segmentIndex &&
                    rt.segmentStartSample == prefix.startSample &&
                    rt.validSampleCount == prefix.totalValidSamples
                if (!trailerVerified) {
                    // 缺失或不一致的时间标记不得发布，保留源日志待核查，不伪造
                    store.fileOps.deleteFile(tmpFile)
                    preRecoveryAnomalies += "JOURNAL_REBUILD_TRAILER_INVALID:$segIdx"
                    continue
                }
                if (!store.fileOps.fsync(tmpFile)) {
                    store.fileOps.deleteFile(tmpFile)
                    preRecoveryAnomalies += "JOURNAL_REBUILD_FSYNC_FAILED:$segIdx"
                    continue
                }
                if (!store.fileOps.renameIfAbsent(tmpFile, finalFile)) {
                    store.fileOps.deleteFile(tmpFile)
                    preRecoveryAnomalies += "JOURNAL_REBUILD_PUBLISH_CONFLICT:$segIdx"
                    continue
                }
                recoveredFromPartOrJournal[segIdx] = AudioSegmentEntity(
                    id = resolvedSegId,
                    sessionId = sid,
                    segmentIndex = segIdx,
                    filePath = finalFile.absolutePath,
                    startSample = prefix.startSample,
                    endSample = prefix.endSample,
                    startMs = safeSampleToMs(prefix.startSample),
                    endMs = safeSampleToMs(prefix.endSample),
                    state = AudioSegmentStates.FINALIZED,
                    createdAt = nowMs()
                )
                preRecoveryAnomalies += "RECOVERED_FROM_PCM_JOURNAL:$segIdx"
                if (prefix.hasTrailingJunk) {
                    preRecoveryAnomalies += "PCM_JOURNAL_TRUNCATED_TAIL:$segIdx"
                } else {
                    // 仅对本轮由此日志亲自重建且无尾损坏、尾标记已核实的私有日志，在 DB 提交成功后清理
                    redundantJournalsToDelete += journalFile
                }
            }
        }

        val diskFiles = if (segDir != null) {
            store.fileOps.listFiles(segDir)
        } else {
            emptyList()
        }
        val hasPartFiles = diskFiles.any { it.name.endsWith(".part") }

        val seedSegments = dbSegments.filterNot {
            it.segmentIndex in recoveredFromPartOrJournal && it.state == AudioSegmentStates.WRITING
        } + recoveredFromPartOrJournal.values

        // 3. 发现磁盘上已 rename 为 seg_XXXXXX.m4a 但尚未写入 DB 的分段：
        //    优先使用经校验尾 box（或匹配私有 PCM 日志元数据）的精确元数据作为 FINALIZED，防止与已落库分段混成 known+estimated；
        //    校验 DB 状态/区间冲突、丢失区间重叠及合理范围上限（防止极大序号/起点导致巨量填充或溢出）。
        val knownCanonPaths = seedSegments.map { store.fileOps.canonicalPath(File(it.filePath)) }.toSet()
        val untrackedFinalized = if (segDir != null) {
            diskFiles
                .filter { f ->
                    if (!isRegularNonSymlinkInDir(f, segDir) ||
                        store.fileOps.canonicalPath(f) in knownCanonPaths
                    ) {
                        return@filter false
                    }
                    val match = SEALED_SEGMENT_NAME_REGEX.matchEntire(f.name) ?: return@filter false
                    val canonicalIdx = match.groupValues.getOrNull(1)?.let(SegmentPcmJournal::parseCanonicalSegmentIndex)
                    if (canonicalIdx == null) {
                        preRecoveryAnomalies += "SEGMENT_INVALID_NAME:${f.name}"
                        return@filter false
                    }
                    true
                }
                .sortedWith(
                    compareBy<File>(
                        { SEALED_SEGMENT_NAME_REGEX.matchEntire(it.name)?.groupValues?.getOrNull(1)?.let(SegmentPcmJournal::parseCanonicalSegmentIndex) ?: Int.MAX_VALUE },
                        { it.name }
                    )
                )
        } else {
            emptyList()
        }
        val maxKnownIdx = seedSegments.maxOfOrNull { it.segmentIndex } ?: -1
        var fallbackIdx = maxKnownIdx + 1
        var nextStartSample = seedSegments.maxOfOrNull { it.endSample } ?: 0L
        val allSegments = seedSegments.toMutableList()
        val untrackedToPersist = recoveredFromPartOrJournal.values.toMutableList()
        val defaultSegSamples = (2_000L * sampleRate) / 1000L
        val maxNominalIndex = if (defaultSegSamples > 0L) MAX_REASONABLE_SESSION_SAMPLES / defaultSegSamples else 0L
        for (f in untrackedFinalized) {
            val parsedIdx = SEALED_SEGMENT_NAME_REGEX.matchEntire(f.name)
                ?.groupValues?.getOrNull(1)?.let(SegmentPcmJournal::parseCanonicalSegmentIndex)
            if (parsedIdx == null) {
                preRecoveryAnomalies += "SEGMENT_INVALID_NAME:${f.name}"
                continue
            }
            if (parsedIdx in dbSegByIndex) {
                preRecoveryAnomalies += "SEGMENT_INDEX_CONFLICTS_WITH_DB:$parsedIdx"
                continue
            }
            val probe = muxer.probe(f)
            val trailer = M4aTimingTrailer.readVerified(f)

            val entity = if (trailer != null) {
                // 有有效 trailer 时一旦出现主文件标记/段号/采样率/起点/区间/丢失缺口冲突，绝不回退为 FINALIZED_ESTIMATED
                if (trailer.isMainFile ||
                    trailer.sampleRate != sampleRate ||
                    (trailer.segmentIndex != null && trailer.segmentIndex != parsedIdx)
                ) {
                    preRecoveryAnomalies += "SEGMENT_TRAILER_MISMATCH:${f.name}"
                    continue
                }
                val exactStart = trailer.segmentStartSample
                    ?: nonConflictingJournalStartForTrailer(
                        segIdx = parsedIdx,
                        validSamples = trailer.validSampleCount,
                        existingSegments = allSegments
                    )
                if (exactStart == null) {
                    preRecoveryAnomalies += "SEGMENT_MISSING_EXACT_RANGE:${f.name}"
                    continue
                }
                if (!isReasonableSegmentRange(exactStart, trailer.validSampleCount)) {
                    preRecoveryAnomalies += "SEGMENT_UNREASONABLE_RANGE:${f.name}"
                    continue
                }
                val segIdx = trailer.segmentIndex ?: parsedIdx
                if (segIdx in dbSegByIndex) {
                    preRecoveryAnomalies += "SEGMENT_INDEX_CONFLICTS_WITH_DB:$segIdx"
                    continue
                }
                val resolvedSegId = targetSegmentId(segIdx, null)
                if (resolvedSegId == null) {
                    preRecoveryAnomalies += "SEGMENT_INDEX_CONFLICTS_WITH_DB:$segIdx"
                    continue
                }
                val segEnd = exactStart + trailer.validSampleCount
                if (hasCommittedRangeOverlap(allSegments, segIdx, exactStart, segEnd)) {
                    preRecoveryAnomalies += "SEGMENT_RANGE_CONFLICTS_WITH_DB:$segIdx"
                    continue
                }
                if (hasLossGapOverlap(existingLossGaps, exactStart, segEnd)) {
                    preRecoveryAnomalies += "SEGMENT_CONFLICTS_WITH_LOSS_GAP:$segIdx"
                    continue
                }
                if (!probe.valid || probe.durationMs <= 0L) {
                    preRecoveryAnomalies += "SEGMENT_CORRUPT_WITH_TRAILER:$segIdx"
                    continue
                }
                fallbackIdx = maxOf(fallbackIdx, segIdx + 1)
                nextStartSample = maxOf(nextStartSample, segEnd)
                AudioSegmentEntity(
                    id = resolvedSegId,
                    sessionId = sid,
                    segmentIndex = segIdx,
                    filePath = f.absolutePath,
                    startSample = exactStart,
                    endSample = segEnd,
                    startMs = safeSampleToMs(exactStart),
                    endMs = safeSampleToMs(segEnd),
                    state = AudioSegmentStates.FINALIZED,
                    createdAt = nowMs()
                )
            } else {
                if (parsedIdx != null && parsedIdx.toLong() > maxNominalIndex) {
                    preRecoveryAnomalies += "SEGMENT_UNREASONABLE_RANGE:${f.name}"
                    continue
                }
                val segIdx = parsedIdx
                val nominalStart = segIdx.toLong() * defaultSegSamples
                val segStart = maxOf(nextStartSample, nominalStart)
                val resolvedSegId = targetSegmentId(segIdx, null)
                if (resolvedSegId == null) {
                    preRecoveryAnomalies += "SEGMENT_INDEX_CONFLICTS_WITH_DB:$segIdx"
                    continue
                }
                val durMs = if (probe.valid) probe.durationMs else 0L
                val segSamples = if (durMs > 0L && durMs <= (Long.MAX_VALUE / sampleRate.toLong())) {
                    (durMs * sampleRate) / 1000L
                } else 0L
                if (segSamples > 0L && !isReasonableSegmentRange(segStart, segSamples)) {
                    preRecoveryAnomalies += "SEGMENT_UNREASONABLE_RANGE:${f.name}"
                    continue
                }
                if (segStart > MAX_REASONABLE_SESSION_SAMPLES) {
                    preRecoveryAnomalies += "SEGMENT_UNREASONABLE_RANGE:${f.name}"
                    continue
                }
                if (segSamples > 0L && hasCommittedRangeOverlap(allSegments, segIdx, segStart, segStart + segSamples)) {
                    preRecoveryAnomalies += "SEGMENT_RANGE_CONFLICTS_WITH_DB:$segIdx"
                    continue
                }
                if (segSamples > 0L && hasLossGapOverlap(existingLossGaps, segStart, segStart + segSamples)) {
                    preRecoveryAnomalies += "SEGMENT_CONFLICTS_WITH_LOSS_GAP:$segIdx"
                    continue
                }
                fallbackIdx = maxOf(fallbackIdx, segIdx + 1)
                nextStartSample = maxOf(nextStartSample, segStart + segSamples)
                AudioSegmentEntity(
                    id = resolvedSegId,
                    sessionId = sid,
                    segmentIndex = segIdx,
                    filePath = f.absolutePath,
                    startSample = segStart,
                    endSample = segStart + segSamples,
                    startMs = safeSampleToMs(segStart),
                    endMs = safeSampleToMs(segStart + segSamples),
                    state = if (probe.valid && durMs > 0L) AudioSegmentStates.FINALIZED_ESTIMATED else AudioSegmentStates.CORRUPT,
                    createdAt = nowMs()
                )
            }
            untrackedToPersist += entity
            allSegments += entity
        }

        // 既有缺口记录已在阶段 0 前读取（确保部分恢复重启/重复恢复不会被误判为完整）

        val validProbes = linkedMapOf<String, M4aProbeResult>()
        var corruptCount = 0
        for (seg in allSegments.sortedBy { it.segmentIndex }) {
            val f = File(seg.filePath)
            if (seg.state == AudioSegmentStates.MERGED && !store.fileOps.exists(f)) {
                continue
            }
            if (!store.fileOps.exists(f) || seg.state == AudioSegmentStates.CORRUPT) {
                if (seg.id in dbSegmentIds && seg.state != AudioSegmentStates.CORRUPT && seg.state != AudioSegmentStates.MERGED) {
                    store.updateAudioSegmentState(seg.id, AudioSegmentStates.CORRUPT)
                }
                corruptCount++
                continue
            }
            val p = muxer.probe(f)
            if (p.valid && p.durationMs > 0L) {
                validProbes[seg.id] = p
            } else {
                if (seg.id in dbSegmentIds) {
                    store.updateAudioSegmentState(seg.id, AudioSegmentStates.CORRUPT)
                }
                corruptCount++
            }
        }

        val targetPath = session.audioPath?.takeIf { it.isNotBlank() }
            ?: File(store.filesRoot, "recordings/rec_recovered_${sid.take(6)}.m4a").absolutePath
        val targetFile = File(targetPath)
        val hasExistingMainFile = store.fileOps.exists(targetFile)
        val existingProbe = if (hasExistingMainFile) muxer.probe(targetFile) else M4aProbeResult(false)
        val existingPlayable = existingProbe.valid && existingProbe.seekable && existingProbe.durationMs > 0L
        val existingMainTrailer = if (existingPlayable) {
            M4aTimingTrailer.readVerified(targetFile)?.takeIf {
                it.isMainFile && it.sampleRate == sampleRate && it.validSampleCount > 0L
            }
        } else {
            null
        }
        val existingMainCovEndSample = if (existingPlayable) {
            existingMainTrailer?.validSampleCount ?: if (
                sampleRate > 0 &&
                existingProbe.durationMs > 0L &&
                existingProbe.durationMs <= (Long.MAX_VALUE / sampleRate.toLong())
            ) {
                (existingProbe.durationMs * sampleRate.toLong()) / 1000L
            } else {
                0L
            }
        } else {
            0L
        }

        val filteredSegments = allSegments.filterNot {
            it.state == AudioSegmentStates.MERGED && !store.fileOps.exists(File(it.filePath))
        }
        val sessionExpectedSamples = if (filteredSegments.isEmpty() &&
            existingMainTrailer != null &&
            !existingProbe.coverageVerified &&
            session.durationMs == existingProbe.durationMs
        ) {
            0L
        } else {
            RecordingSegmentAuditor.resolveRecoveryExpectedEndSample(
                hasAnySegment = filteredSegments.isNotEmpty(),
                prevRecoveryState = prevRecoveryState,
                sessionDurationMs = session.durationMs,
                existingMainPlayable = existingPlayable,
                existingMainCoverageVerified = existingProbe.coverageVerified,
                existingMainDurationMs = existingProbe.durationMs,
                sampleRate = sampleRate
            )
        }
        val audit = RecordingSegmentAuditor.audit(
            allSegments = filteredSegments,
            validSegmentIds = validProbes.keys,
            explicitExpectedEndSample = sessionExpectedSamples,
            recordedLossGaps = existingLossGaps,
            hadMetadataFailure = untrackedToPersist.any { it.state == AudioSegmentStates.FINALIZED_ESTIMATED } ||
                filteredSegments.any { it.state == AudioSegmentStates.FINALIZED_ESTIMATED },
            hadPriorGaps = hadPriorGaps,
            sampleRate = sampleRate
        )
        val expectedTotalMs = maxOf((audit.expectedEndSample * 1000L) / sampleRate, session.durationMs)

        var reusedExisting = false
        var reusedMainOnlyComplete = false
        var finalAudioPath: String? = null
        var finalDurationMs = session.durationMs
        var mergedCount = 0
        val effectiveGaps = audit.gaps.toMutableList()
        val effectiveAnomalies = (audit.anomalies + preRecoveryAnomalies).toMutableList()

        if (audit.validSegments.isNotEmpty()) {
            if (hasExistingMainFile) {
                if (existingPlayable) {
                    // 已有可播放旧主文件：严禁用未证明有效覆盖的新合并文件覆盖或删除旧主；
                    // 若新补回或现有分段比旧主更长，须标异常保护旧主、保留新段且不虚报旧主时长。
                    reusedExisting = true
                    finalAudioPath = targetFile.absolutePath
                    val segBasedMs = safeSampleToMs(audit.validSegments.maxOf { it.endSample })
                    val mainLogicalMs = existingMainTrailer?.logicalDurationMs?.takeIf { it > 0L } ?: existingProbe.durationMs
                    val hasExactFinalizedSeg = audit.validSegments.any {
                        it.state != AudioSegmentStates.FINALIZED_ESTIMATED &&
                            it.state != AudioSegmentStates.WRITING &&
                            it.state != AudioSegmentStates.CORRUPT
                    }
                    val toleranceMs = if (existingMainTrailer != null || hasExactFinalizedSeg) 0L else 250L
                    if (segBasedMs > mainLogicalMs + toleranceMs) {
                        effectiveAnomalies += "EXISTING_MAIN_SHORTER_THAN_SEGMENTS"
                        finalDurationMs = mainLogicalMs
                    } else if (existingProbe.coverageVerified) {
                        finalDurationMs = maxOf(finalDurationMs, existingProbe.durationMs)
                    } else {
                        val expectedSegMs = safeSampleToMs(maxOf(audit.expectedEndSample, audit.validSegments.maxOf { it.endSample }))
                        finalDurationMs = if (sessionExpectedSamples == 0L && expectedSegMs > 0L) expectedSegMs else maxOf(finalDurationMs, expectedSegMs)
                    }
                    if (!existingProbe.coverageVerified && "MERGED_COVERAGE_UNVERIFIED" !in effectiveAnomalies) {
                        effectiveAnomalies += "MERGED_COVERAGE_UNVERIFIED"
                    }
                } else {
                    // 旧主文件存在但不可播/损坏：仍严禁用未核实新文件覆盖，保留旧主与全部原段
                    store.updateRecoveryState(sid, RecoveryStates.PENDING_RECOVERY)
                    return SessionRecoveryOutcome(
                        sessionId = sid,
                        recovered = false,
                        corruptSegmentCount = corruptCount,
                        finalAudioPath = null,
                        error = "已存在旧主音频但不可播放，新合并输出覆盖未核实，已保留旧主与封口原段",
                        status = RecoveryStatus.PENDING_RECOVERY,
                        gaps = effectiveGaps,
                        anomalies = (effectiveAnomalies + "MERGED_COVERAGE_UNVERIFIED").distinct()
                    )
                }
            } else {
                val mergeInputs = audit.validSegments.map {
                    M4aMergeSegment(
                        file = File(it.filePath),
                        startSample = it.startSample,
                        endSample = it.endSample,
                        startMs = it.startMs,
                        endMs = it.endMs,
                        sampleRangeKnown = it.state != AudioSegmentStates.FINALIZED_ESTIMATED &&
                            it.state != AudioSegmentStates.WRITING &&
                            it.state != AudioSegmentStates.CORRUPT &&
                            it.startSample >= 0L &&
                            it.endSample > it.startSample
                    )
                }
                val tmpFile = File(targetFile.parentFile ?: store.filesRoot, "${targetFile.name}.recover.tmp")
                val mergeRes = try {
                    muxer.mergeSegmentsTimeline(mergeInputs, tmpFile)
                } catch (ce: CancellationException) {
                    store.fileOps.deleteFile(tmpFile)
                    throw ce
                } catch (t: Throwable) {
                    store.fileOps.deleteFile(tmpFile)
                    store.updateRecoveryState(sid, RecoveryStates.PENDING_RECOVERY)
                    return SessionRecoveryOutcome(
                        sessionId = sid,
                        recovered = false,
                        corruptSegmentCount = corruptCount,
                        error = "分段重封装异常: ${t.message ?: t.javaClass.simpleName}",
                        status = RecoveryStatus.PENDING_RECOVERY,
                        gaps = effectiveGaps,
                        anomalies = effectiveAnomalies.distinct()
                    )
                }
                if (!mergeRes.valid || !mergeRes.seekable || mergeRes.durationMs <= 0L) {
                    store.fileOps.deleteFile(tmpFile)
                    store.updateRecoveryState(sid, RecoveryStates.PENDING_RECOVERY)
                    return SessionRecoveryOutcome(
                        sessionId = sid,
                        recovered = false,
                        corruptSegmentCount = corruptCount,
                        error = mergeRes.error ?: if (mergeRes.durationMs <= 0L) "分段重封装时长无效（<= 0 ms）" else "分段重封装验证失败",
                        status = RecoveryStatus.PENDING_RECOVERY,
                        gaps = effectiveGaps,
                        anomalies = effectiveAnomalies.distinct()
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
                        anomalies = effectiveAnomalies.distinct()
                    )
                }
                if (!store.fileOps.renameIfAbsent(tmpFile, targetFile)) {
                    store.fileOps.deleteFile(tmpFile)
                    store.updateRecoveryState(sid, RecoveryStates.PENDING_RECOVERY)
                    return SessionRecoveryOutcome(
                        sessionId = sid,
                        recovered = false,
                        corruptSegmentCount = corruptCount,
                        error = "恢复文件发布失败（目标已存在或当前存储不支持无覆盖原子发布），已保留原段待恢复",
                        status = RecoveryStatus.PENDING_RECOVERY,
                        gaps = effectiveGaps,
                        anomalies = effectiveAnomalies.distinct()
                    )
                }
                finalAudioPath = targetFile.absolutePath
                if (mergeRes.coverageVerified) {
                    finalDurationMs = maxOf(finalDurationMs, mergeRes.durationMs, audit.validSegments.maxOf { it.endMs })
                } else {
                    // 未证明输出有效覆盖：不以封装填充时长写入 session.durationMs，避免重复恢复误记假尾缺口
                    val segBasedMs = (maxOf(audit.expectedEndSample, audit.validSegments.maxOf { it.endSample }) * 1000L) / sampleRate
                    finalDurationMs = if (sessionExpectedSamples == 0L && segBasedMs > 0L) segBasedMs else maxOf(finalDurationMs, segBasedMs)
                    effectiveAnomalies += "MERGED_COVERAGE_UNVERIFIED"
                }
                mergedCount = audit.validSegments.size
            }
        } else if (existingPlayable) {
            reusedExisting = true
            finalAudioPath = targetFile.absolutePath
            val effectiveMainDurMs = existingMainTrailer?.logicalDurationMs ?: existingProbe.durationMs
            finalDurationMs = if (existingMainTrailer != null) {
                if (existingProbe.coverageVerified) {
                    maxOf(finalDurationMs, effectiveMainDurMs)
                } else {
                    effectiveMainDurMs
                }
            } else {
                maxOf(finalDurationMs, existingProbe.durationMs)
            }
            val prioritizedLossGaps = SampleSpanOps.normalize(
                existingLossGaps,
                mergeAdjacent = false,
                mergeOnlySameReason = true
            )
            if (allSegments.isEmpty() && corruptCount == 0) {
                // 无分段记录但主 M4A 可播可定位：不能把“无分段行”误报为 [0, end) 录音缺口，仅保留真实已知丢音与主文件时长不足
                effectiveGaps.clear()
                effectiveGaps += prioritizedLossGaps
                effectiveAnomalies.removeAll { it.startsWith("RECORDED_LOSS_GAP:") }
                for (lg in existingLossGaps) {
                    if (lg.endSample > lg.startSample) {
                        effectiveAnomalies += "RECORDED_LOSS_GAP:${lg.reason}"
                    }
                }
                if (hasPartFiles) {
                    effectiveAnomalies += "UNSEALED_PART_FILE_PRESENT"
                }
                val mainShort = if (existingMainTrailer != null) {
                    sessionExpectedSamples > existingMainCovEndSample && effectiveMainDurMs + 250L < expectedTotalMs
                } else {
                    expectedTotalMs > 0L && existingProbe.durationMs + 250L < expectedTotalMs
                }
                if (mainShort) {
                    if (audit.expectedEndSample > existingMainCovEndSample) {
                        effectiveGaps += SampleSpanOps.subtract(
                            listOf(SampleSpan(existingMainCovEndSample, audit.expectedEndSample, PendingAudioReasons.RECORDING_GAP)),
                            prioritizedLossGaps
                        )
                    }
                    effectiveAnomalies += "MAIN_AUDIO_DURATION_SHORT"
                    if (existingMainTrailer != null && !existingProbe.coverageVerified) {
                        effectiveAnomalies += "MERGED_COVERAGE_UNVERIFIED"
                    }
                } else if (existingMainTrailer != null && !existingProbe.coverageVerified) {
                    effectiveAnomalies += "MERGED_COVERAGE_UNVERIFIED"
                } else if (effectiveGaps.isEmpty() && effectiveAnomalies.isEmpty() && !hadPriorGaps) {
                    reusedMainOnlyComplete = true
                }
            } else {
                // 无有效原段但主文件可播：勿采用 audit 的全范围缺口，按已登记真实丢音 > 坏/缺段原始边界 > 短主尾缺口构造不重叠缺口
                val rawSegGaps = audit.missingOrCorruptSegments
                    .filter { it.startSample >= 0L && it.endSample > it.startSample }
                    .map { seg ->
                        val reason = if (seg.state == AudioSegmentStates.CORRUPT) {
                            PendingAudioReasons.SEGMENT_CORRUPT
                        } else {
                            PendingAudioReasons.SEGMENT_MISSING
                        }
                        SampleSpan(seg.startSample, seg.endSample, reason)
                    }
                val segGaps = SampleSpanOps.subtract(rawSegGaps, prioritizedLossGaps)
                val expectedMsForShortCheck = if (sessionExpectedSamples == 0L) {
                    safeSampleToMs(audit.expectedEndSample)
                } else {
                    expectedTotalMs
                }
                val mainShort = expectedMsForShortCheck > 0L && effectiveMainDurMs + 250L < expectedMsForShortCheck
                val tailGaps = if (mainShort && audit.expectedEndSample > existingMainCovEndSample) {
                    SampleSpanOps.subtract(
                        listOf(SampleSpan(existingMainCovEndSample, audit.expectedEndSample, PendingAudioReasons.RECORDING_GAP)),
                        prioritizedLossGaps + segGaps
                    )
                } else {
                    emptyList()
                }
                effectiveGaps.clear()
                effectiveGaps += SampleSpanOps.normalize(
                    prioritizedLossGaps + segGaps + tailGaps,
                    mergeAdjacent = false,
                    mergeOnlySameReason = true
                )
                if (mainShort) {
                    effectiveAnomalies += "MAIN_AUDIO_DURATION_SHORT"
                    if (existingMainTrailer != null && !existingProbe.coverageVerified && "MERGED_COVERAGE_UNVERIFIED" !in effectiveAnomalies) {
                        effectiveAnomalies += "MERGED_COVERAGE_UNVERIFIED"
                    }
                } else if (existingMainTrailer != null && !existingProbe.coverageVerified && "MERGED_COVERAGE_UNVERIFIED" !in effectiveAnomalies) {
                    effectiveAnomalies += "MERGED_COVERAGE_UNVERIFIED"
                }
            }
        }

        val distinctAnomalies = effectiveAnomalies.distinct()
        val hasUnverifiedCoverage = "MERGED_COVERAGE_UNVERIFIED" in distinctAnomalies

        // 无有效可解码音频严禁报告恢复成功，标记 FAILED 并保留既有字幕/元数据及未知/未封口残片与私有日志
        val hasValidAudio = finalAudioPath != null && finalDurationMs > 0L && (reusedExisting || mergedCount > 0)
        if (!hasValidAudio) {
            val uttsCount = store.listUtterances(sid).size
            store.updateRecoveryState(sid, RecoveryStates.FAILED)
            return SessionRecoveryOutcome(
                sessionId = sid,
                recovered = false,
                corruptSegmentCount = corruptCount,
                finalAudioPath = null,
                error = if (uttsCount > 0) {
                    "无有效可解码音频（已保留 $uttsCount 条既有字幕与残片）"
                } else {
                    "未找到有效可解码音频分段或主文件"
                },
                status = RecoveryStatus.FAILED,
                gaps = effectiveGaps,
                anomalies = distinctAnomalies
            )
        }

        val isComplete = (audit.isComplete || reusedMainOnlyComplete) &&
            effectiveGaps.isEmpty() &&
            distinctAnomalies.isEmpty() &&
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
        } else if (existingMainCovEndSample > 0L) {
            // 无有效原段但旧主可播放时：带标记用 validSampleCount，无尾标记严格以主文件可用时长换算值为上界
            listOf(SampleSpan(0L, existingMainCovEndSample, PendingAudioReasons.RECOVERY_UNVERIFIED))
        } else {
            emptyList()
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
                for (seg in untrackedToPersist) {
                    store.upsertAudioSegment(seg)
                }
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
                anomalies = distinctAnomalies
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
        // 仅在 DB 事务提交成功后清除本轮可证明冗余的私有 PCM 日志；严禁删除无效/未知/冲突的 .part 残片
        if (segDir != null) {
            for (jf in redundantJournalsToDelete) {
                if (isRegularNonSymlinkInDir(jf, segDir)) {
                    store.fileOps.deleteFile(jf)
                }
            }
        }

        val listedGapAnomalies = if (effectiveGaps.isNotEmpty()) {
            effectiveGaps.mapTo(hashSetOf()) { "RECORDED_LOSS_GAP:${it.reason}" }.apply {
                add("PRIOR_PARTIAL_GAPS")
            }
        } else {
            emptySet()
        }
        val hasOtherAnomalies = distinctAnomalies.any {
            it != "MERGED_COVERAGE_UNVERIFIED" && it !in listedGapAnomalies
        }
        val otherAnomalySuffix = if (hasOtherAnomalies) "，另有异常" else ""
        val outcomeError = when {
            isComplete -> null
            hasUnverifiedCoverage && effectiveGaps.isEmpty() && audit.validSegments.isEmpty() ->
                "主文件有效覆盖未核实，已保留可播放主文件（无已核验封口原段$otherAnomalySuffix）"
            hasUnverifiedCoverage && effectiveGaps.isEmpty() ->
                "合并输出有效覆盖未核实，已保留可播放主文件与封口原段"
            hasUnverifiedCoverage && audit.validSegments.isEmpty() ->
                "部分录音已恢复（${effectiveGaps.size} 处缺口；主文件有效覆盖未核实，已保留可播放主文件，无已核验封口原段$otherAnomalySuffix）"
            hasUnverifiedCoverage ->
                "部分录音已恢复（${effectiveGaps.size} 处缺口；合并输出有效覆盖未核实，已保留封口原段）"
            else ->
                "部分录音已恢复，存在缺口或异常 (${effectiveGaps.size} 处缺口)"
        }
        return SessionRecoveryOutcome(
            sessionId = sid,
            recovered = isComplete,
            reusedExistingAudio = reusedExisting,
            mergedSegmentCount = mergedCount,
            corruptSegmentCount = corruptCount,
            pendingRangeCount = addedPending,
            finalAudioPath = finalAudioPath,
            error = outcomeError,
            status = targetStatus,
            gaps = effectiveGaps,
            anomalies = distinctAnomalies
        )
    }
}
