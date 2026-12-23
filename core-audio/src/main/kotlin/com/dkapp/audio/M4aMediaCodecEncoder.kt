package com.dkapp.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.min

class M4aEncoderTimeoutException(message: String) : IllegalStateException(message)
class M4aEncoderStateException(message: String) : IllegalStateException(message)

/**
 * 纯 Kotlin 输入缓冲等待与状态守卫（可在 JVM 直接验证超时熔断、重试次数与失败后拒写语义）。
 * 一旦超时、关闭或故障，后续任何写入调用均抛出 [M4aEncoderStateException]，禁止静默吞帧。
 */
internal class EncoderInputWaitGuard(
    private val maxRetries: Int,
    private val timeoutNs: Long
) {
    private var started = false
    private var closed = false
    private var failedReason: String? = null
    private var consecutiveRetries = 0
    private var waitStartNs = 0L

    fun markStarted(nowNs: Long = System.nanoTime()) {
        started = true
        closed = false
        failedReason = null
        consecutiveRetries = 0
        waitStartNs = nowNs
    }

    fun checkWritable() {
        val fail = failedReason
        if (fail != null) {
            throw M4aEncoderStateException("M4A 编码器已故障不可写: $fail")
        }
        if (closed) {
            throw M4aEncoderStateException("M4A 编码器已关闭，禁止继续写入")
        }
        if (!started) {
            throw M4aEncoderStateException("M4A 编码器尚未启动，禁止写入")
        }
    }

    fun onBufferAcquired(nowNs: Long = System.nanoTime()) {
        consecutiveRetries = 0
        waitStartNs = nowNs
    }

    fun onTryAgainLater(nowNs: Long = System.nanoTime()) {
        consecutiveRetries++
        val elapsedNs = (nowNs - waitStartNs).coerceAtLeast(0L)
        if (consecutiveRetries > maxRetries || elapsedNs >= timeoutNs) {
            val msg = "M4A 编码器输入缓冲超时 (retries=$consecutiveRetries, elapsedMs=${elapsedNs / 1_000_000L})"
            failedReason = msg
            closed = true
            throw M4aEncoderTimeoutException(msg)
        }
    }

    fun markFailed(reason: String) {
        failedReason = reason
        closed = true
    }

    fun markClosed() {
        closed = true
    }

    fun isClosed(): Boolean = closed
    fun lastFailureReason(): String? = failedReason
}

/**
 * 硬件 MediaCodec 异步编码器：将 16 kHz 单声道 PCM 实时编码为 M4A (AAC-LC 32kbps)。
 * - 超时/异常后立即置为故障态并删除不完整输出文件，后续写入 fail-closed 抛错，杜绝静默接受无效写入（DK-V2-06）。
 * - 正常关闭时将 `muxer.stop()` 与 `fd.sync()` 错误向上抛出，避免伪造完整封口。
 */
class M4aMediaCodecEncoder(
    private val outputFile: File,
    private val sampleRate: Int = 16_000,
    private val bitRate: Int = 32_000,
    private val maxInputDequeueRetries: Int = 100,
    private val inputTimeoutMs: Long = 1_000L,
    private val segmentIndex: Int? = null,
    private val segmentStartSample: Long? = null,
    private val isMainFile: Boolean = false,
    private val exclusiveCreate: Boolean = false
) : AutoCloseable {

    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var outputRaf: RandomAccessFile? = null
    private var ownsOutputFile: Boolean = false
    private var trackIndex: Int = -1
    private var muxerStarted = false
    private var totalSamplesWritten: Long = 0L
    private var encodedPacketCount: Long = 0L
    private var hasOddPcmBytes: Boolean = false
    private var outputMime: String? = null
    private var outputSampleRate: Int = -1
    private var outputChannelCount: Int = -1
    private var outputAacProfile: Int? = null
    private var outputEncoderDelay: Int? = null
    private var outputEncoderPadding: Int? = null
    private var activeEncoderName: String? = null
    private val guard = EncoderInputWaitGuard(
        maxRetries = maxInputDequeueRetries.coerceAtLeast(1),
        timeoutNs = inputTimeoutMs.coerceAtLeast(50L) * 1_000_000L
    )
    private val lock = Any()

    fun ownsOutputFile(): Boolean = synchronized(lock) { ownsOutputFile }

    private fun deleteOwnedOutputFile() {
        if (!ownsOutputFile) return
        if (runCatching { Files.isSymbolicLink(outputFile.toPath()) }.getOrDefault(true)) return
        runCatching { outputFile.delete() }
    }

    fun start() {
        synchronized(lock) {
            if (codec != null) return
            val useExclusive = exclusiveCreate || outputFile.name.endsWith(".part", ignoreCase = true)
            val parentDir = outputFile.parentFile
            if (useExclusive && parentDir != null && Files.isSymbolicLink(parentDir.toPath())) {
                val msg = "输出父目录为符号链接，拒绝创建: ${parentDir.name}"
                guard.markFailed(msg)
                throw IOException(msg)
            }
            parentDir?.mkdirs()
            if (useExclusive && parentDir != null && Files.isSymbolicLink(parentDir.toPath())) {
                val msg = "输出父目录为符号链接，拒绝创建: ${parentDir.name}"
                guard.markFailed(msg)
                throw IOException(msg)
            }
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            val mc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            var raf: RandomAccessFile? = null
            var mx: MediaMuxer? = null
            try {
                mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                mc.start()
                if (useExclusive) {
                    // 排他新建：拒绝覆盖或截断既有文件/符号链接；失败时 ownsOutputFile 保持 false，绝不误删既有目标
                    Files.createFile(outputFile.toPath())
                    ownsOutputFile = true
                    if (Files.isSymbolicLink(outputFile.toPath())) {
                        throw IOException("输出路径为符号链接，拒绝打开: ${outputFile.name}")
                    }
                    raf = RandomAccessFile(outputFile, "rw")
                } else {
                    raf = RandomAccessFile(outputFile, "rw")
                    ownsOutputFile = true
                    raf.setLength(0L)
                }
                mx = MediaMuxer(raf.fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } catch (t: Throwable) {
                runCatching { mx?.release() }
                runCatching { raf?.close() }
                runCatching { mc.stop() }
                runCatching { mc.release() }
                codec = null
                muxer = null
                outputRaf = null
                guard.markFailed(t.message ?: t.javaClass.simpleName)
                deleteOwnedOutputFile()
                ownsOutputFile = false
                throw t
            }
            codec = mc
            outputRaf = raf
            muxer = mx
            trackIndex = -1
            muxerStarted = false
            totalSamplesWritten = 0L
            encodedPacketCount = 0L
            hasOddPcmBytes = false
            outputMime = null
            outputSampleRate = -1
            outputChannelCount = -1
            outputAacProfile = null
            outputEncoderDelay = null
            outputEncoderPadding = null
            activeEncoderName = runCatching { mc.name }.getOrNull()
            guard.markStarted()
        }
    }

    fun writeFloatSamples(samples: FloatArray) {
        if (samples.isEmpty()) {
            synchronized(lock) {
                guard.checkWritable()
            }
            return
        }
        val pcmBytes = ByteArray(samples.size * 2)
        val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (f in samples) {
            val s = (f.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            bb.putShort(s)
        }
        writePcm16Bytes(pcmBytes)
    }

    fun writePcm16Bytes(pcmBytes: ByteArray) {
        synchronized(lock) {
            guard.checkWritable()
            val mc = codec ?: throw M4aEncoderStateException("M4A 编码器句柄为空，禁止写入")
            if (pcmBytes.isEmpty()) return

            var offset = 0
            guard.onBufferAcquired()
            while (offset < pcmBytes.size) {
                val inIdx = mc.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    guard.onBufferAcquired()
                    val inBuf = mc.getInputBuffer(inIdx)
                        ?: run {
                            val msg = "MediaCodec getInputBuffer 返回 null (index=$inIdx)"
                            guard.markFailed(msg)
                            releaseLocked(deleteOutput = true)
                            throw M4aEncoderStateException(msg)
                        }
                    inBuf.clear()
                    val toWrite = min(inBuf.remaining(), pcmBytes.size - offset)
                    inBuf.put(pcmBytes, offset, toWrite)
                    val ptsUs = (totalSamplesWritten * 1_000_000L) / sampleRate
                    mc.queueInputBuffer(inIdx, 0, toWrite, ptsUs, 0)
                    if ((toWrite and 1) != 0) {
                        hasOddPcmBytes = true
                    }
                    totalSamplesWritten += toWrite / 2L
                    offset += toWrite
                } else {
                    try {
                        guard.onTryAgainLater()
                    } catch (t: M4aEncoderTimeoutException) {
                        releaseLocked(deleteOutput = true)
                        throw t
                    }
                }
                drainEncoder(mc, endOfStream = false)
            }
        }
    }

    override fun close() {
        val err = synchronized(lock) {
            releaseLocked(deleteOutput = false)
        }
        if (err != null) {
            throw if (err is IOException) err else IOException("M4A 编码器封口失败: ${err.message}", err)
        }
    }

    fun abort() {
        synchronized(lock) {
            releaseLocked(deleteOutput = true)
        }
    }

    private fun releaseLocked(deleteOutput: Boolean): Throwable? {
        if (guard.isClosed() && codec == null && muxer == null && outputRaf == null) {
            if (deleteOutput) {
                deleteOwnedOutputFile()
                ownsOutputFile = false
            }
            return null
        }
        guard.markClosed()
        var firstErr: Throwable? = null
        var eosQueued = false
        var eosReceived = false
        var drainFailed = false
        val mc = codec
        if (mc != null) {
            if (!deleteOutput) {
                runCatching {
                    for (attempt in 0 until 16) {
                        val inIdx = mc.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            val ptsUs = (totalSamplesWritten * 1_000_000L) / sampleRate
                            mc.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                            break
                        }
                        drainEncoder(mc, endOfStream = false)
                    }
                    if (eosQueued) {
                        eosReceived = drainEncoder(mc, endOfStream = true)
                    } else {
                        drainEncoder(mc, endOfStream = false)
                    }
                }.onFailure {
                    drainFailed = true
                    if (firstErr == null) firstErr = it
                }
            }
            runCatching { mc.stop() }
            runCatching { mc.release() }
            codec = null
        }
        val eosIncomplete = !deleteOutput && totalSamplesWritten > 0L && (!eosQueued || !eosReceived)
        if (eosIncomplete && firstErr == null) {
            firstErr = IOException(
                if (!eosQueued) {
                    "M4A 编码器关闭时未能提交 EOS (samples=$totalSamplesWritten)"
                } else {
                    "M4A 编码器关闭时未收到 EOS (samples=$totalSamplesWritten)"
                }
            )
        }
        val shouldDeleteEmptyUnmuxed = (!deleteOutput && totalSamplesWritten > 0L && !muxerStarted)
        if (shouldDeleteEmptyUnmuxed && firstErr == null) {
            firstErr = IOException("M4A 编码器关闭时未产出有效封装帧 (samples=$totalSamplesWritten)")
        }
        val shouldDeleteIncomplete = shouldDeleteEmptyUnmuxed || eosIncomplete || (!deleteOutput && drainFailed)
        if (shouldDeleteIncomplete && firstErr != null) {
            guard.markFailed(firstErr!!.message ?: "M4A 编码器封口不完整")
        }
        var muxerStoppedOk = false
        muxer?.let { mx ->
            if (!deleteOutput && !shouldDeleteIncomplete && muxerStarted) {
                runCatching { mx.stop() }
                    .onSuccess { muxerStoppedOk = true }
                    .onFailure { if (firstErr == null) firstErr = it }
            }
            runCatching { mx.release() }
        }
        muxer = null
        muxerStarted = false
        outputRaf?.let { raf ->
            if (!deleteOutput && !shouldDeleteIncomplete) {
                if (muxerStoppedOk && eosQueued && eosReceived && !drainFailed) {
                    val layout = M4aTimingTrailer.resolveEncoderLayout(
                        inputSampleRate = sampleRate,
                        outputMime = outputMime,
                        outputSampleRate = outputSampleRate,
                        outputChannelCount = outputChannelCount,
                        outputAacProfile = outputAacProfile,
                        outputEncoderDelay = outputEncoderDelay,
                        outputEncoderPadding = outputEncoderPadding,
                        validSampleCount = totalSamplesWritten,
                        encodedPacketCount = encodedPacketCount,
                        hasOddPcmBytes = hasOddPcmBytes,
                        encoderName = activeEncoderName
                    )
                    if (layout != null && encodedPacketCount <= Int.MAX_VALUE.toLong()) {
                        val trailer = M4aTimingTrailer(
                            sampleRate = sampleRate,
                            validSampleCount = totalSamplesWritten,
                            primingSamples = layout.primingSamples,
                            tailPaddingSamples = layout.tailPaddingSamples,
                            encodedPacketCount = encodedPacketCount.toInt(),
                            segmentIndex = segmentIndex,
                            segmentStartSample = segmentStartSample,
                            isMainFile = isMainFile
                        )
                        runCatching { M4aTimingTrailer.appendToOpenRaf(raf, trailer) }
                    }
                }
                runCatching { raf.fd.sync() }.onFailure { if (firstErr == null) firstErr = it }
            }
            runCatching { raf.close() }
        }
        outputRaf = null
        if (deleteOutput || shouldDeleteIncomplete) {
            deleteOwnedOutputFile()
            ownsOutputFile = false
        }
        return firstErr
    }

    private fun drainEncoder(mc: MediaCodec, endOfStream: Boolean): Boolean {
        val info = MediaCodec.BufferInfo()
        val mx = muxer ?: return false
        var attempts = 0
        var outputCount = 0
        var eosReceived = false
        while (attempts < 64 && outputCount < 2048) {
            val outIdx = mc.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    attempts++
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        val outFmt = mc.outputFormat
                        outputMime = outFmt.getString(MediaFormat.KEY_MIME)
                        outputSampleRate = if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        } else -1
                        outputChannelCount = if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        } else -1
                        outputAacProfile = extractAacProfile(outFmt)
                        outputEncoderDelay = if (outFmt.containsKey(MediaFormat.KEY_ENCODER_DELAY)) {
                            outFmt.getInteger(MediaFormat.KEY_ENCODER_DELAY)
                        } else null
                        outputEncoderPadding = if (outFmt.containsKey(MediaFormat.KEY_ENCODER_PADDING)) {
                            outFmt.getInteger(MediaFormat.KEY_ENCODER_PADDING)
                        } else null
                        trackIndex = mx.addTrack(outFmt)
                        mx.start()
                        muxerStarted = true
                    }
                }
                outIdx >= 0 -> {
                    outputCount++
                    val encoded = mc.getOutputBuffer(outIdx)
                    if (encoded != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        if (muxerStarted && trackIndex >= 0) {
                            encoded.position(info.offset)
                            encoded.limit(info.offset + info.size)
                            mx.writeSampleData(trackIndex, encoded, info)
                            encodedPacketCount++
                        }
                    }
                    mc.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        eosReceived = true
                        break
                    }
                }
            }
        }
        return eosReceived
    }

    private fun extractAacProfile(fmt: MediaFormat): Int? {
        if (fmt.containsKey(MediaFormat.KEY_AAC_PROFILE)) {
            return fmt.getInteger(MediaFormat.KEY_AAC_PROFILE)
        }
        val csd0 = fmt.getByteBuffer("csd-0") ?: return null
        if (csd0.remaining() < 2) return null
        val firstByte = csd0.get(csd0.position()).toInt() and 0xFF
        return (firstByte and 0xF8) ushr 3
    }
}
