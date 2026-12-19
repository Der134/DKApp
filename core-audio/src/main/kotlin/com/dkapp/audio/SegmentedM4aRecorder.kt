package com.dkapp.audio

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 取消安全的扬声器外放静音保护辅助类（纯 Kotlin，可在 JVM 直接验证取消/异常竞态）。
 */
class PlaybackMuteGuard(
    private val onMuteChanged: (Boolean) -> Unit
) {
    private val generation = AtomicLong(0L)
    private var activeGen = 0L
    private var muted = false

    @Synchronized
    fun acquireMute(): Long {
        val g = generation.incrementAndGet()
        activeGen = g
        muted = true
        onMuteChanged(true)
        return g
    }

    @Synchronized
    fun releaseMute(token: Long) {
        if (muted && token == activeGen) {
            muted = false
            runCatching { onMuteChanged(false) }
        }
    }

    @Synchronized
    fun forceReleaseAll() {
        generation.incrementAndGet()
        if (muted) {
            muted = false
            runCatching { onMuteChanged(false) }
        }
    }
}

interface SegmentEncoder : Closeable {
    fun start()
    fun writeFloatSamples(samples: FloatArray)
}

fun interface SegmentEncoderFactory {
    fun create(partFile: File, sampleRate: Int, bitRate: Int): SegmentEncoder
}

interface SegmentFileOps {
    fun exists(file: File): Boolean = file.exists()
    fun length(file: File): Long = if (file.exists()) file.length() else 0L
    fun deleteFile(file: File): Boolean = !file.exists() || file.delete()
    fun syncFile(file: File) {
        FileOutputStream(file, true).use { it.fd.sync() }
    }
    fun syncDir(dir: File) {
        runCatching {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        }.onFailure { err ->
            if (err !is AccessDeniedException && err !is UnsupportedOperationException && err !is IOException) {
                throw err
            }
        }
    }
    fun moveAtomic(src: File, dst: File): Boolean {
        return try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
            true
        } catch (_: AtomicMoveNotSupportedException) {
            try {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
                true
            } catch (_: Throwable) {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }
}

object DefaultSegmentFileOps : SegmentFileOps

data class SegmentMeta(
    val segmentIndex: Int,
    val file: File,
    val startSample: Long,
    val endSample: Long,
    val startMs: Long,
    val endMs: Long
)

data class SegmentAbortInfo(
    val segmentIndex: Int,
    val startSample: Long,
    val attemptedEndSample: Long,
    val reason: String
)

/**
 * 连续编码 + 独立分段安全封装录盘器（首次定稿 2 秒分段）：
 * - 写入临时 `seg_XXXXXX.m4a.part`，切段或关闭时写完 `moov` 并严格校验 `fsync` + 原子重命名；
 * - 编码写入失败立即中止并删除损坏 `.part`、回滚未定稿采样点并抛出异常；连续失败达到上限后熔断拒写；
 * - `4,024 ms` 仅为未标定的理论设计预算（待双机实测标定，不可替代真机压测证据）。
 */
class SegmentedM4aRecorder(
    private val segmentsDir: File,
    private val sampleRate: Int = 16_000,
    private val bitRate: Int = 32_000,
    private val segmentDurationMs: Long = DEFAULT_SEGMENT_DURATION_MS,
    private val encoderFactory: SegmentEncoderFactory = defaultFactory,
    private val maxConsecutiveFailures: Int = 3,
    private val fileOps: SegmentFileOps = DefaultSegmentFileOps,
    private val onSegmentFinalized: (SegmentMeta) -> Unit = {},
    private val onSegmentAborted: (SegmentAbortInfo) -> Unit = {}
) : Closeable {

    private val lock = Any()
    private val nextSegmentIndex = AtomicInteger(0)
    private val finalizedSegments = mutableListOf<SegmentMeta>()
    private val abortedSegments = mutableListOf<SegmentAbortInfo>()
    private val segmentMaxSamples: Long = (sampleRate.toLong() * segmentDurationMs.coerceAtLeast(500L)) / 1000L

    private var currentEncoder: SegmentEncoder? = null
    private var currentPartFile: File? = null
    private var currentFinalFile: File? = null
    private var currentIndex: Int = -1
    private var currentStartSample: Long = 0L
    private var currentSamplesInSegment: Long = 0L
    private var totalSamplesWritten: Long = 0L
    private var timelineCursorSample: Long = 0L
    private var consecutiveFailures: Int = 0
    private var faulted: Boolean = false
    private var faultReason: String? = null
    private var closed: Boolean = false

    fun start() {
        synchronized(lock) {
            if (faulted) throw IllegalStateException("SegmentedM4aRecorder 已熔断: $faultReason")
            if (closed) throw IllegalStateException("SegmentedM4aRecorder 已关闭")
            segmentsDir.mkdirs()
            if (currentEncoder == null) {
                openNextSegmentLocked()
            }
        }
    }

    fun writeFloatSamples(samples: FloatArray) {
        synchronized(lock) {
            if (faulted) throw IllegalStateException("SegmentedM4aRecorder 已熔断: $faultReason")
            if (closed) throw IllegalStateException("SegmentedM4aRecorder 已关闭")
            if (samples.isEmpty()) return
            if (currentEncoder == null) {
                openNextSegmentLocked()
            }
            var offset = 0
            while (offset < samples.size) {
                val remaining = (segmentMaxSamples - currentSamplesInSegment).coerceAtLeast(1L)
                val take = minOf(remaining.toInt(), samples.size - offset)
                val slice = if (offset == 0 && take == samples.size) {
                    samples
                } else {
                    samples.copyOfRange(offset, offset + take)
                }
                val enc = currentEncoder ?: openNextSegmentLocked()
                try {
                    enc.writeFloatSamples(slice)
                } catch (t: Throwable) {
                    val reason = t.message ?: t.javaClass.simpleName
                    abortCurrentSegmentLocked(reason, attemptedExtraSamples = slice.size)
                    consecutiveFailures++
                    if (consecutiveFailures >= maxConsecutiveFailures.coerceAtLeast(1)) {
                        faulted = true
                        faultReason = "连续分段编码失败 $consecutiveFailures 次: $reason"
                    }
                    throw t
                }
                consecutiveFailures = 0
                currentSamplesInSegment += slice.size
                totalSamplesWritten += slice.size
                timelineCursorSample = maxOf(timelineCursorSample, currentStartSample + currentSamplesInSegment)
                offset += take
                if (currentSamplesInSegment >= segmentMaxSamples) {
                    finalizeCurrentSegmentLocked()
                    if (offset < samples.size) {
                        openNextSegmentLocked()
                    }
                }
            }
        }
    }

    fun getFinalizedSegments(): List<SegmentMeta> = synchronized(lock) { finalizedSegments.toList() }

    fun getAbortedSegments(): List<SegmentAbortInfo> = synchronized(lock) { abortedSegments.toList() }

    fun getTotalSamplesWritten(): Long = synchronized(lock) { totalSamplesWritten }

    fun getTimelineSampleCursor(): Long = synchronized(lock) { timelineCursorSample }

    /**
     * 显式将单调时间轴游标推进到 [targetStartSample]（S01）：
     * 用于超长（> 60 秒）编码丢帧缺口，避免写入海量合成静音或因 60 秒上限导致后续分段采样起点前移。
     */
    fun advanceTimelineTo(targetStartSample: Long) {
        synchronized(lock) {
            if (faulted) throw IllegalStateException("SegmentedM4aRecorder 已熔断: $faultReason")
            if (closed) throw IllegalStateException("SegmentedM4aRecorder 已关闭")
            if (targetStartSample <= timelineCursorSample) return
            if (currentEncoder != null) {
                if (currentSamplesInSegment > 0L) {
                    try {
                        finalizeCurrentSegmentLocked()
                    } catch (t: Throwable) {
                        timelineCursorSample = maxOf(timelineCursorSample, targetStartSample)
                        throw t
                    }
                } else {
                    currentStartSample = targetStartSample
                }
            }
            timelineCursorSample = maxOf(timelineCursorSample, targetStartSample)
        }
    }

    fun isFaulted(): Boolean = synchronized(lock) { faulted }

    fun lastFaultReason(): String? = synchronized(lock) { faultReason }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            if (!faulted && currentEncoder != null) {
                finalizeCurrentSegmentLocked()
            }
        }
    }

    private fun openNextSegmentLocked(): SegmentEncoder {
        segmentsDir.mkdirs()
        val idx = nextSegmentIndex.getAndIncrement()
        val name = "seg_%06d.m4a".format(idx)
        val finalFile = File(segmentsDir, name)
        val partFile = File(segmentsDir, "$name.part")
        val enc = encoderFactory.create(partFile, sampleRate, bitRate)
        try {
            enc.start()
        } catch (t: Throwable) {
            runCatching { enc.close() }
            runCatching { fileOps.deleteFile(partFile) }
            consecutiveFailures++
            val reason = t.message ?: t.javaClass.simpleName
            if (consecutiveFailures >= maxConsecutiveFailures.coerceAtLeast(1)) {
                faulted = true
                faultReason = "连续分段打开失败 $consecutiveFailures 次: $reason"
            }
            throw t
        }
        currentEncoder = enc
        currentPartFile = partFile
        currentFinalFile = finalFile
        currentIndex = idx
        // 严格按单调时间轴游标分配下一段起点，避免中止段回滚后新段复用旧 startSample 覆盖缺口
        currentStartSample = timelineCursorSample
        currentSamplesInSegment = 0L
        return enc
    }

    private fun abortCurrentSegmentLocked(reason: String, attemptedExtraSamples: Int) {
        val enc = currentEncoder
        val part = currentPartFile
        val idx = currentIndex
        val startSample = currentStartSample
        val attemptedEnd = maxOf(startSample + currentSamplesInSegment, timelineCursorSample) + attemptedExtraSamples.toLong()

        currentEncoder = null
        currentPartFile = null
        currentFinalFile = null
        currentIndex = -1
        currentSamplesInSegment = 0L
        // 回滚已定稿有效采样计数，但单调推进时间轴游标以保留中止段缺口
        totalSamplesWritten = (totalSamplesWritten - (attemptedEnd - startSample - attemptedExtraSamples.toLong())).coerceAtLeast(0L)
        timelineCursorSample = maxOf(timelineCursorSample, attemptedEnd)

        if (enc != null) {
            runCatching { enc.close() }
        }
        if (part != null) {
            runCatching { fileOps.deleteFile(part) }
        }
        if (idx >= 0) {
            val info = SegmentAbortInfo(
                segmentIndex = idx,
                startSample = startSample,
                attemptedEndSample = attemptedEnd,
                reason = reason
            )
            abortedSegments += info
            runCatching { onSegmentAborted(info) }
        }
    }

    private fun finalizeCurrentSegmentLocked() {
        val enc = currentEncoder ?: return
        val part = currentPartFile
        val finalFile = currentFinalFile
        val idx = currentIndex
        val startSample = currentStartSample
        val wroteSamples = currentSamplesInSegment
        val endSample = startSample + wroteSamples

        currentEncoder = null
        currentPartFile = null
        currentFinalFile = null
        currentIndex = -1
        currentSamplesInSegment = 0L

        val closeRes = runCatching { enc.close() }
        if (closeRes.isFailure) {
            val cause = closeRes.exceptionOrNull()!!
            if (part != null) runCatching { fileOps.deleteFile(part) }
            totalSamplesWritten = (totalSamplesWritten - wroteSamples).coerceAtLeast(0L)
            timelineCursorSample = maxOf(timelineCursorSample, endSample)
            val reason = "分段编码关闭失败: ${cause.message}"
            val info = SegmentAbortInfo(idx, startSample, endSample, reason)
            abortedSegments += info
            runCatching { onSegmentAborted(info) }
            throw IOException(reason, cause)
        }
        if (wroteSamples <= 0L || part == null || finalFile == null || !fileOps.exists(part) || fileOps.length(part) <= 0L) {
            if (part != null) runCatching { fileOps.deleteFile(part) }
            if (wroteSamples > 0L) {
                totalSamplesWritten = (totalSamplesWritten - wroteSamples).coerceAtLeast(0L)
                timelineCursorSample = maxOf(timelineCursorSample, endSample)
                val reason = "分段输出文件缺失或为空: ${part?.name}"
                val info = SegmentAbortInfo(idx, startSample, endSample, reason)
                abortedSegments += info
                runCatching { onSegmentAborted(info) }
                throw IOException(reason)
            }
            return
        }
        try {
            fileOps.syncFile(part)
        } catch (t: Throwable) {
            runCatching { fileOps.deleteFile(part) }
            totalSamplesWritten = (totalSamplesWritten - wroteSamples).coerceAtLeast(0L)
            timelineCursorSample = maxOf(timelineCursorSample, endSample)
            val reason = "分段 fsync 失败: ${t.message}"
            val info = SegmentAbortInfo(idx, startSample, endSample, reason)
            abortedSegments += info
            runCatching { onSegmentAborted(info) }
            throw IOException(reason, t)
        }
        val moved = fileOps.moveAtomic(part, finalFile)
        if (!moved) {
            totalSamplesWritten = (totalSamplesWritten - wroteSamples).coerceAtLeast(0L)
            timelineCursorSample = maxOf(timelineCursorSample, endSample)
            val reason = "分段原子重命名失败: ${finalFile.name}"
            val info = SegmentAbortInfo(idx, startSample, endSample, reason)
            abortedSegments += info
            runCatching { onSegmentAborted(info) }
            throw IOException(reason)
        }
        fileOps.syncDir(segmentsDir)
        timelineCursorSample = maxOf(timelineCursorSample, endSample)
        consecutiveFailures = 0
        val meta = SegmentMeta(
            segmentIndex = idx,
            file = finalFile,
            startSample = startSample,
            endSample = endSample,
            startMs = (startSample * 1000L) / sampleRate,
            endMs = (endSample * 1000L) / sampleRate
        )
        finalizedSegments += meta
        runCatching { onSegmentFinalized(meta) }
    }

    companion object {
        const val DEFAULT_SEGMENT_DURATION_MS = 2_000L
        const val DEFAULT_ENCODE_QUEUE_FRAMES = 32
        const val DEFAULT_FRAME_SIZE_SAMPLES = 512
        const val DEFAULT_AUDIO_RECORD_BUF_SAMPLES = 8_000 // 500ms @ 16kHz
        const val DEFAULT_ROTATION_OVERHEAD_MS = 500L // 假设值，待双机实测标定

        val defaultFactory = SegmentEncoderFactory { partFile, sampleRate, bitRate ->
            val enc = M4aMediaCodecEncoder(partFile, sampleRate = sampleRate, bitRate = bitRate)
            object : SegmentEncoder {
                override fun start() = enc.start()
                override fun writeFloatSamples(samples: FloatArray) = enc.writeFloatSamples(samples)
                override fun close() = enc.close()
            }
        }

        /**
         * 未持久化窗口**理论设计预算**（毫秒）：
         * `500 ms (AudioRecord 假设) + 1024 ms (32×512 队列) + 2000 ms (分段) + 500 ms (旋转/封装假设) = 4024 ms`。
         * 注意：此数值为纯理论预算，**非真机实测结果**；实际掉电/强杀丢音须在双机 4A 实测验收 `< 5000 ms`。
         */
        fun computeTheoreticalUnpersistedBudgetMs(
            audioRecordBufSamples: Int = DEFAULT_AUDIO_RECORD_BUF_SAMPLES,
            encodeQueueCapacityFrames: Int = DEFAULT_ENCODE_QUEUE_FRAMES,
            frameSizeSamples: Int = DEFAULT_FRAME_SIZE_SAMPLES,
            segmentDurationMs: Long = DEFAULT_SEGMENT_DURATION_MS,
            sampleRate: Int = 16_000,
            rotationOverheadMs: Long = DEFAULT_ROTATION_OVERHEAD_MS
        ): Long {
            val hwMs = (audioRecordBufSamples.toLong() * 1000L) / sampleRate
            val qMs = (encodeQueueCapacityFrames.toLong() * frameSizeSamples.toLong() * 1000L) / sampleRate
            return hwMs + qMs + segmentDurationMs + rotationOverheadMs
        }

        /** 兼容旧名，语义等同于 [computeTheoreticalUnpersistedBudgetMs]（理论预算，非真机实测）。 */
        fun computeWorstCaseUnpersistedMs(
            audioRecordBufSamples: Int = DEFAULT_AUDIO_RECORD_BUF_SAMPLES,
            encodeQueueCapacityFrames: Int = DEFAULT_ENCODE_QUEUE_FRAMES,
            frameSizeSamples: Int = DEFAULT_FRAME_SIZE_SAMPLES,
            segmentDurationMs: Long = DEFAULT_SEGMENT_DURATION_MS,
            sampleRate: Int = 16_000,
            rotationOverheadMs: Long = DEFAULT_ROTATION_OVERHEAD_MS
        ): Long = computeTheoreticalUnpersistedBudgetMs(
            audioRecordBufSamples = audioRecordBufSamples,
            encodeQueueCapacityFrames = encodeQueueCapacityFrames,
            frameSizeSamples = frameSizeSamples,
            segmentDurationMs = segmentDurationMs,
            sampleRate = sampleRate,
            rotationOverheadMs = rotationOverheadMs
        )
    }
}
