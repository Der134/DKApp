package com.dkapp.audio

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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

data class SegmentMeta(
    val segmentIndex: Int,
    val file: File,
    val startSample: Long,
    val endSample: Long,
    val startMs: Long,
    val endMs: Long
)

/**
 * 连续编码 + 独立分段安全封装录盘器（首次定稿 2 秒分段）：
 * - 写入临时 `seg_XXXXXX.m4a.part`，切段或关闭时写完 `moov` 并 `fsync`，原子重命名为 `seg_XXXXXX.m4a`；
 * - 回调 `onSegmentFinalized` 持久化分段元数据；
 * - 端到端未持久化窗口预算严格 `< 5000 ms`（含采集硬件缓冲 + 独立编码队列 + 当前分段 + 封装开销）。
 */
class SegmentedM4aRecorder(
    private val segmentsDir: File,
    private val sampleRate: Int = 16_000,
    private val bitRate: Int = 32_000,
    private val segmentDurationMs: Long = DEFAULT_SEGMENT_DURATION_MS,
    private val encoderFactory: SegmentEncoderFactory = defaultFactory,
    private val onSegmentFinalized: (SegmentMeta) -> Unit = {}
) : Closeable {

    private val lock = Any()
    private val nextSegmentIndex = AtomicInteger(0)
    private val finalizedSegments = mutableListOf<SegmentMeta>()
    private val segmentMaxSamples: Long = (sampleRate.toLong() * segmentDurationMs.coerceAtLeast(500L)) / 1000L

    private var currentEncoder: SegmentEncoder? = null
    private var currentPartFile: File? = null
    private var currentFinalFile: File? = null
    private var currentIndex: Int = -1
    private var currentStartSample: Long = 0L
    private var currentSamplesInSegment: Long = 0L
    private var totalSamplesWritten: Long = 0L
    private var closed = false

    fun start() {
        synchronized(lock) {
            if (closed) throw IllegalStateException("SegmentedM4aRecorder 已关闭")
            segmentsDir.mkdirs()
            if (currentEncoder == null) {
                openNextSegmentLocked()
            }
        }
    }

    fun writeFloatSamples(samples: FloatArray) {
        if (samples.isEmpty()) return
        synchronized(lock) {
            if (closed) return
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
                enc.writeFloatSamples(slice)
                currentSamplesInSegment += slice.size
                totalSamplesWritten += slice.size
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

    fun getTotalSamplesWritten(): Long = synchronized(lock) { totalSamplesWritten }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            finalizeCurrentSegmentLocked()
        }
    }

    private fun openNextSegmentLocked(): SegmentEncoder {
        segmentsDir.mkdirs()
        val idx = nextSegmentIndex.getAndIncrement()
        val name = "seg_%06d.m4a".format(idx)
        val finalFile = File(segmentsDir, name)
        val partFile = File(segmentsDir, "$name.part")
        val enc = encoderFactory.create(partFile, sampleRate, bitRate)
        enc.start()
        currentEncoder = enc
        currentPartFile = partFile
        currentFinalFile = finalFile
        currentIndex = idx
        currentStartSample = totalSamplesWritten
        currentSamplesInSegment = 0L
        return enc
    }

    private fun finalizeCurrentSegmentLocked() {
        val enc = currentEncoder ?: return
        val part = currentPartFile
        val finalFile = currentFinalFile
        val idx = currentIndex
        val startSample = currentStartSample
        val endSample = totalSamplesWritten
        val wroteSamples = currentSamplesInSegment

        currentEncoder = null
        currentPartFile = null
        currentFinalFile = null
        currentIndex = -1
        currentSamplesInSegment = 0L

        runCatching { enc.close() }
        if (wroteSamples <= 0L || part == null || finalFile == null || !part.exists() || part.length() <= 0L) {
            part?.let { runCatching { it.delete() } }
            return
        }
        runCatching {
            FileOutputStream(part, true).use { it.fd.sync() }
        }
        val moved = moveAtomic(part, finalFile)
        if (moved) {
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
    }

    private fun moveAtomic(src: File, dst: File): Boolean {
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

    companion object {
        const val DEFAULT_SEGMENT_DURATION_MS = 2_000L
        const val DEFAULT_ENCODE_QUEUE_FRAMES = 32
        const val DEFAULT_FRAME_SIZE_SAMPLES = 512
        const val DEFAULT_AUDIO_RECORD_BUF_SAMPLES = 8_000 // 500ms @ 16kHz
        const val DEFAULT_ROTATION_OVERHEAD_MS = 500L

        val defaultFactory = SegmentEncoderFactory { partFile, sampleRate, bitRate ->
            val enc = M4aMediaCodecEncoder(partFile, sampleRate = sampleRate, bitRate = bitRate)
            object : SegmentEncoder {
                override fun start() = enc.start()
                override fun writeFloatSamples(samples: FloatArray) = enc.writeFloatSamples(samples)
                override fun close() = enc.close()
            }
        }

        /**
         * 端到端最坏未持久化窗口计算（毫秒）：采集硬件缓冲 + 编码队列缓冲 + 当前分段时长 + 封装落盘开销。
         * 预算约束：严格 < 5000 ms（SPEC.md:236, 326）。
         */
        fun computeWorstCaseUnpersistedMs(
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
    }
}
