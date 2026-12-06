package com.dkapp.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

data class DecodedAudio(
    val samples: FloatArray,
    val sampleRate: Int = 16_000,
    val durationMs: Long = (samples.size * 1000L) / sampleRate
)

/**
 * 音频加载与重采样工具：支持纯 Kotlin 解析 WAV（含单测复用），以及通过 MediaExtractor + MediaCodec 解码 SAF 导入音频为 16kHz 单声道。
 */
object WavAudioLoader {

    const val TARGET_SAMPLE_RATE = 16_000

    fun loadFromAsset(context: Context, assetPath: String): DecodedAudio {
        context.assets.open(assetPath).use { input ->
            return decodeWavStream(input)
        }
    }

    /**
     * 通用资产音频加载器：支持 WAV 与 M4A/MP3/OGG 等压缩容器资产（通过 cacheDir 缓存后走 MediaExtractor + MediaCodec）。
     */
    fun loadMediaFromAsset(context: Context, assetPath: String): DecodedAudio {
        if (assetPath.endsWith(".wav", ignoreCase = true)) {
            return loadFromAsset(context, assetPath)
        }
        val cached = File(context.cacheDir, "asset_${assetPath.replace('/', '_')}")
        if (!cached.exists() || cached.length() == 0L) {
            context.assets.open(assetPath).use { input ->
                cached.outputStream().use { out ->
                    input.copyTo(out)
                }
            }
        }
        return decodeFileTo16kMono(cached)
    }

    fun decodeFileTo16kMono(file: File): DecodedAudio {
        require(file.exists() && file.length() > 0L) { "音频文件不存在: ${file.absolutePath}" }
        if (file.name.endsWith(".wav", ignoreCase = true)) {
            runCatching {
                file.inputStream().use { return decodeWavStream(it) }
            }
        }
        val extractor = MediaExtractor()
        extractor.setDataSource(file.absolutePath)
        return decodeExtractorTo16kMono(extractor)
    }

    fun decodeWavStream(input: InputStream): DecodedAudio {
        val bytes = input.readBytes()
        return decodeWavBytes(bytes)
    }

    fun decodeWavBytes(bytes: ByteArray): DecodedAudio {
        require(bytes.size >= 44) { "WAV 文件过短 (${bytes.size} bytes)" }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val riff = ByteArray(4).also { bb.get(it) }.decodeToString()
        require(riff == "RIFF") { "非法的 RIFF 头: $riff" }
        bb.int // chunkSize
        val wave = ByteArray(4).also { bb.get(it) }.decodeToString()
        require(wave == "WAVE") { "非法的 WAVE 头: $wave" }

        var channels = 1
        var sampleRate = TARGET_SAMPLE_RATE
        var bitsPerSample = 16
        var audioFormat = 1
        var pcmBytes: ByteArray? = null

        while (bb.remaining() >= 8) {
            val chunkId = ByteArray(4).also { bb.get(it) }.decodeToString()
            val chunkSize = bb.int
            if (chunkSize < 0 || chunkSize > bb.remaining()) break
            when (chunkId) {
                "fmt " -> {
                    val startPos = bb.position()
                    audioFormat = bb.short.toInt() and 0xFFFF
                    channels = bb.short.toInt() and 0xFFFF
                    sampleRate = bb.int
                    bb.int // byteRate
                    bb.short // blockAlign
                    bitsPerSample = bb.short.toInt() and 0xFFFF
                    bb.position(startPos + chunkSize)
                }
                "data" -> {
                    pcmBytes = ByteArray(chunkSize)
                    bb.get(pcmBytes)
                    break
                }
                else -> {
                    bb.position(bb.position() + chunkSize)
                }
            }
            if (chunkSize % 2 == 1 && bb.hasRemaining()) {
                bb.get()
            }
        }

        val data = requireNotNull(pcmBytes) { "WAV 中未找到 data 块" }
        require(audioFormat == 1 && bitsPerSample == 16) {
            "仅支持 PCM 16-bit WAV (format=$audioFormat, bits=$bitsPerSample)"
        }

        val mono = pcm16BytesToMonoFloat(data, channels)
        val resampled = if (sampleRate == TARGET_SAMPLE_RATE) {
            mono
        } else {
            linearResample(mono, sampleRate, TARGET_SAMPLE_RATE)
        }
        return DecodedAudio(samples = resampled, sampleRate = TARGET_SAMPLE_RATE)
    }

    fun decodeUriTo16kMono(context: Context, uri: Uri): DecodedAudio {
        // 先尝试是否为标准 WAV，若失败则走 MediaExtractor + MediaCodec 解码任意常见容器（m4a/mp3/ogg）
        val mime = context.contentResolver.getType(uri)
        if (mime == "audio/wav" || mime == "audio/x-wav" || uri.toString().lowercase().endsWith(".wav")) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    return decodeWavStream(stream)
                }
            }
        }

        val extractor = MediaExtractor()
        val afd = context.contentResolver.openAssetFileDescriptor(uri, "r")
            ?: error("无法打开音频 URI: $uri")
        afd.use {
            extractor.setDataSource(it.fileDescriptor, it.startOffset, it.length)
        }
        return decodeExtractorTo16kMono(extractor)
    }

    private fun decodeExtractorTo16kMono(extractor: MediaExtractor): DecodedAudio {
        var audioTrackIdx = -1
        var trackFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val trackMime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (trackMime.startsWith("audio/")) {
                audioTrackIdx = i
                trackFormat = fmt
                break
            }
        }
        require(audioTrackIdx >= 0 && trackFormat != null) { "文件中未包含音轨" }

        extractor.selectTrack(audioTrackIdx)
        val trackMime = trackFormat.getString(MediaFormat.KEY_MIME)!!
        var srcSampleRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var srcChannels = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        val codec = MediaCodec.createDecoderByType(trackMime)
        val pcmOut = ByteArrayOutputStream()
        try {
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val timeoutUs = 10_000L

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(timeoutUs)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, timeoutUs)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size)
                            outBuf.get(chunk)
                            pcmOut.write(chunk)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { extractor.release() }
        }

        val mono = pcm16BytesToMonoFloat(pcmOut.toByteArray(), srcChannels)
        val resampled = if (srcSampleRate == TARGET_SAMPLE_RATE) {
            mono
        } else {
            linearResample(mono, srcSampleRate, TARGET_SAMPLE_RATE)
        }
        return DecodedAudio(samples = resampled, sampleRate = TARGET_SAMPLE_RATE)
    }

    /**
     * 从本地 M4A/音频文件解码指定时间窗口 `[startMs, endMs]` 为 16kHz 单声道 FloatArray（用于扩窗 ±2s 重新精解）。
     */
    fun decodeFileWindowTo16kMono(file: File, startMs: Long, endMs: Long): FloatArray {
        if (!file.exists() || file.length() <= 0L || endMs <= startMs) return FloatArray(0)
        val extractor = MediaExtractor()
        extractor.setDataSource(file.absolutePath)

        var audioTrackIdx = -1
        var trackFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val trackMime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (trackMime.startsWith("audio/")) {
                audioTrackIdx = i
                trackFormat = fmt
                break
            }
        }
        if (audioTrackIdx < 0 || trackFormat == null) {
            extractor.release()
            return FloatArray(0)
        }

        extractor.selectTrack(audioTrackIdx)
        val trackMime = trackFormat.getString(MediaFormat.KEY_MIME)!!
        var srcSampleRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var srcChannels = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        val seekTargetUs = (startMs.coerceAtLeast(0L)) * 1000L
        extractor.seekTo(seekTargetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

        val codec = MediaCodec.createDecoderByType(trackMime)
        val pcmOut = ByteArrayOutputStream()
        val endUs = endMs * 1000L
        try {
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val timeoutUs = 10_000L

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(timeoutUs)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        val sampleTimeUs = extractor.sampleTime
                        if (sampleSize < 0 || sampleTimeUs > endUs + 200_000L) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, sampleTimeUs, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, timeoutUs)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && info.presentationTimeUs >= seekTargetUs) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size)
                            outBuf.get(chunk)
                            pcmOut.write(chunk)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 || info.presentationTimeUs > endUs) {
                            outputDone = true
                        }
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { extractor.release() }
        }

        val mono = pcm16BytesToMonoFloat(pcmOut.toByteArray(), srcChannels)
        return if (srcSampleRate == TARGET_SAMPLE_RATE) {
            mono
        } else {
            linearResample(mono, srcSampleRate, TARGET_SAMPLE_RATE)
        }
    }

    internal fun pcm16BytesToMonoFloat(bytes: ByteArray, channels: Int): FloatArray {
        val ch = channels.coerceAtLeast(1)
        val frameSize = ch * 2
        val totalFrames = bytes.size / frameSize
        val out = FloatArray(totalFrames)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalFrames) {
            var sum = 0f
            for (c in 0 until ch) {
                sum += bb.short / 32768f
            }
            out[i] = (sum / ch).coerceIn(-1f, 1f)
        }
        return out
    }

    internal fun linearResample(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (input.isEmpty() || srcRate == dstRate) return input
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val outLen = ((input.size.toDouble()) / ratio).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, input.lastIndex)
            val idx1 = min(idx0 + 1, input.lastIndex)
            val frac = (srcPos - idx0).toFloat()
            out[i] = input[idx0] * (1f - frac) + input[idx1] * frac
        }
        return out
    }
}
