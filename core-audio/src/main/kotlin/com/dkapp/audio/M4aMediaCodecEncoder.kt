package com.dkapp.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

class M4aEncoderTimeoutException(message: String) : IllegalStateException(message)

/**
 * 硬件 MediaCodec 异步编码器：将 16 kHz 单声道 PCM 实时编码为 M4A (AAC-LC 32kbps)。
 * 增加 dequeueInputBuffer 重试/超时上限与 fd.sync() 落盘保护，避免死循环与空指针（DK-V2-06）。
 */
class M4aMediaCodecEncoder(
    private val outputFile: File,
    private val sampleRate: Int = 16_000,
    private val bitRate: Int = 32_000,
    private val maxInputDequeueRetries: Int = 100,
    private val inputTimeoutMs: Long = 1_000L
) : AutoCloseable {

    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var outputRaf: RandomAccessFile? = null
    private var trackIndex: Int = -1
    private var muxerStarted = false
    private var totalSamplesWritten: Long = 0L
    private var closed = false
    private val lock = Any()

    fun start() {
        synchronized(lock) {
            if (codec != null) return
            outputFile.parentFile?.mkdirs()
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
                raf = RandomAccessFile(outputFile, "rw")
                raf.setLength(0L)
                mx = MediaMuxer(raf.fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } catch (t: Throwable) {
                runCatching { mx?.release() }
                runCatching { raf?.close() }
                runCatching { mc.stop() }
                runCatching { mc.release() }
                codec = null
                muxer = null
                outputRaf = null
                throw t
            }
            codec = mc
            outputRaf = raf
            muxer = mx
            trackIndex = -1
            muxerStarted = false
            totalSamplesWritten = 0L
            closed = false
        }
    }

    fun writeFloatSamples(samples: FloatArray) {
        if (samples.isEmpty()) return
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
            val mc = codec ?: return
            if (closed) return

            var offset = 0
            var consecutiveRetries = 0
            var waitStartNs = System.nanoTime()
            val timeoutNs = inputTimeoutMs.coerceAtLeast(50L) * 1_000_000L
            while (offset < pcmBytes.size) {
                val inIdx = mc.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    consecutiveRetries = 0
                    waitStartNs = System.nanoTime()
                    val inBuf = mc.getInputBuffer(inIdx)
                        ?: run {
                            releaseLocked()
                            throw IllegalStateException("MediaCodec getInputBuffer 返回 null (index=$inIdx)")
                        }
                    inBuf.clear()
                    val toWrite = min(inBuf.remaining(), pcmBytes.size - offset)
                    inBuf.put(pcmBytes, offset, toWrite)
                    val ptsUs = (totalSamplesWritten * 1_000_000L) / sampleRate
                    mc.queueInputBuffer(inIdx, 0, toWrite, ptsUs, 0)
                    totalSamplesWritten += toWrite / 2L
                    offset += toWrite
                } else {
                    consecutiveRetries++
                    val elapsedNs = System.nanoTime() - waitStartNs
                    if (consecutiveRetries > maxInputDequeueRetries || elapsedNs >= timeoutNs) {
                        releaseLocked()
                        throw M4aEncoderTimeoutException(
                            "M4A 编码器输入缓冲超时 (retries=$consecutiveRetries, elapsedMs=${elapsedNs / 1_000_000L})"
                        )
                    }
                }
                drainEncoder(mc, endOfStream = false)
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            releaseLocked()
        }
    }

    private fun releaseLocked() {
        if (closed) return
        closed = true
        val mc = codec
        if (mc != null) {
            runCatching {
                var eosQueued = false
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
                drainEncoder(mc, endOfStream = eosQueued)
            }
            runCatching { mc.stop() }
            runCatching { mc.release() }
            codec = null
        }
        muxer?.let { mx ->
            if (muxerStarted) {
                runCatching { mx.stop() }
            }
            runCatching { mx.release() }
        }
        muxer = null
        muxerStarted = false
        outputRaf?.let { raf ->
            runCatching { raf.fd.sync() }
            runCatching { raf.close() }
        }
        outputRaf = null
    }

    private fun drainEncoder(mc: MediaCodec, endOfStream: Boolean) {
        val info = MediaCodec.BufferInfo()
        val mx = muxer ?: return
        var attempts = 0
        while (attempts < 64) {
            val outIdx = mc.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    attempts++
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = mx.addTrack(mc.outputFormat)
                        mx.start()
                        muxerStarted = true
                    }
                }
                outIdx >= 0 -> {
                    val encoded = mc.getOutputBuffer(outIdx)
                    if (encoded != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        if (muxerStarted && trackIndex >= 0) {
                            encoded.position(info.offset)
                            encoded.limit(info.offset + info.size)
                            mx.writeSampleData(trackIndex, encoded, info)
                        }
                    }
                    mc.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        }
    }
}
