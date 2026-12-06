package com.dkapp.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * 硬件 MediaCodec 异步编码器：将 16 kHz 单声道 PCM 实时编码为 M4A (AAC-LC 32kbps)。
 */
class M4aMediaCodecEncoder(
    private val outputFile: File,
    private val sampleRate: Int = 16_000,
    private val bitRate: Int = 32_000
) : AutoCloseable {

    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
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
            mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            mc.start()
            codec = mc
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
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
            while (offset < pcmBytes.size) {
                val inIdx = mc.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val inBuf = mc.getInputBuffer(inIdx)!!
                    inBuf.clear()
                    val toWrite = min(inBuf.remaining(), pcmBytes.size - offset)
                    inBuf.put(pcmBytes, offset, toWrite)
                    val ptsUs = (totalSamplesWritten * 1_000_000L) / sampleRate
                    mc.queueInputBuffer(inIdx, 0, toWrite, ptsUs, 0)
                    totalSamplesWritten += toWrite / 2L
                    offset += toWrite
                }
                drainEncoder(mc, endOfStream = false)
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            val mc = codec
            if (mc != null) {
                runCatching {
                    val inIdx = mc.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val ptsUs = (totalSamplesWritten * 1_000_000L) / sampleRate
                        mc.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    }
                    drainEncoder(mc, endOfStream = true)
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
        }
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
