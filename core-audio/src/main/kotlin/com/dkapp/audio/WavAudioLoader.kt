package com.dkapp.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToLong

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
     * 按严格左闭右开 `[startSample, endSample)`（16 kHz 单声道采样索引）解码音频文件窗口（R03）：
     * - `.wav` 直接走纯 Kotlin WAV 解码与精确裁切；
     * - 带有合法 [M4aTimingTrailer] 的本工程新 M4A 会将请求向媒体时间单次映射，并将覆盖坐标转回逻辑采样；
     * - 压缩容器（M4A 等）使用 `SEEK_TO_PREVIOUS_SYNC` 预读并通过 [AudioWindowSlicer] 精确裁切与报告覆盖完整性；
     * - `MediaExtractor` 与 `MediaCodec` 全路径在 `try/finally` 中释放，并设空闲迭代上限防死循环。
     */
    fun decodeFileSampleWindowTo16kMono(file: File, startSample: Long, endSample: Long): SlicedAudioWindow =
        decodeFileSampleWindowInternal(file, startSample, endSample, applyTimingTrailer = true)

    /**
     * 读取原始容器时间轴窗口（跳过 [M4aTimingTrailer] 逻辑映射），供合并管线自行核验包数与单次剥离前导使用，避免双扣。
     */
    fun decodeRawFileSampleWindowTo16kMono(file: File, startSample: Long, endSample: Long): SlicedAudioWindow =
        decodeFileSampleWindowInternal(file, startSample, endSample, applyTimingTrailer = false)

    private fun decodeFileSampleWindowInternal(
        file: File,
        startSample: Long,
        endSample: Long,
        applyTimingTrailer: Boolean
    ): SlicedAudioWindow {
        val safeStart = startSample.coerceAtLeast(0L)
        val safeEnd = endSample.coerceAtLeast(safeStart)
        val expectedLong = safeEnd - safeStart
        if (!file.exists() || file.length() <= 0L || expectedLong <= 0L || expectedLong > Int.MAX_VALUE) {
            return SlicedAudioWindow(
                samples = FloatArray(0),
                expectedSamples = expectedLong.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                coveredStartSample = safeStart,
                coveredEndSample = safeStart,
                isComplete = false,
                truncatedAtEof = expectedLong > 0L
            )
        }
        val expected = expectedLong.toInt()
        if (file.name.endsWith(".wav", ignoreCase = true)) {
            return decodeWavFileSampleWindow(file, safeStart, safeEnd)
        }

        val trailer = if (applyTimingTrailer) M4aTimingTrailer.readVerified(file) else null
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val chunks = mutableListOf<PcmFrameChunk>()
        var plan = MediaWindowPlan(mediaStartSample = safeStart, mediaEndSample = safeEnd)
        try {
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
                return SlicedAudioWindow(FloatArray(0), expected, safeStart, safeStart, isComplete = false, truncatedAtEof = true)
            }

            val sysEncoderDelay = if (trackFormat.containsKey(MediaFormat.KEY_ENCODER_DELAY)) {
                trackFormat.getInteger(MediaFormat.KEY_ENCODER_DELAY)
            } else null
            val sysEncoderPadding = if (trackFormat.containsKey(MediaFormat.KEY_ENCODER_PADDING)) {
                trackFormat.getInteger(MediaFormat.KEY_ENCODER_PADDING)
            } else null

            extractor.selectTrack(audioTrackIdx)
            val trackMime = trackFormat.getString(MediaFormat.KEY_MIME)!!
            var srcSampleRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var srcChannels = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            val isRawAacContainer = trackMime == MediaFormat.MIMETYPE_AUDIO_AAC
            plan = if (!applyTimingTrailer && isRawAacContainer) {
                // 显式 raw 合并路径：不做窗口延迟/填充裁切，由调用方按源容器包数与尾标记单次剥离前导
                MediaWindowPlan(
                    mediaStartSample = safeStart,
                    mediaEndSample = safeEnd,
                    slicerEncoderDelay = 0,
                    slicerEncoderPadding = 0,
                    logicalOffsetSamples = 0L
                )
            } else {
                M4aTimingCompensation.resolveMediaWindowPlan(
                    logicalStartSample = safeStart,
                    logicalEndSample = safeEnd,
                    trailer = trailer,
                    trackSampleRate = srcSampleRate,
                    trackChannels = srcChannels,
                    systemEncoderDelay = sysEncoderDelay,
                    systemEncoderPadding = sysEncoderPadding
                )
            }
            if (plan.skipDecodeEmpty) {
                return M4aTimingCompensation.toLogicalWindow(
                    raw = SlicedAudioWindow(FloatArray(0), expected, safeStart, safeStart, isComplete = false, truncatedAtEof = true),
                    requestedStartSample = safeStart,
                    requestedEndSample = safeEnd,
                    plan = plan
                )
            }

            val startUs = (plan.mediaStartSample * 1_000_000L) / TARGET_SAMPLE_RATE
            val endUs = (plan.mediaEndSample * 1_000_000L) / TARGET_SAMPLE_RATE
            val delayMarginUs = if (plan.slicerEncoderDelay > 0) {
                (plan.slicerEncoderDelay.toLong() * 1_000_000L) / TARGET_SAMPLE_RATE
            } else 0L
            val seekTargetUs = (startUs - delayMarginUs - 100_000L).coerceAtLeast(0L)
            val inputStopUs = endUs + delayMarginUs + 250_000L
            val outputStopUs = endUs + delayMarginUs + 150_000L
            extractor.seekTo(seekTargetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            // 仅对能确认的原始 AAC 容器且已由尾标记或 raw 合并路径接管裁切时，将交给解码器的延迟/填充清零，防止与手动裁切双扣；
            // 未标记旧文件读取路径保持不变。
            if (isRawAacContainer && (plan.appliedTrailer || !applyTimingTrailer)) {
                if (trackFormat.containsKey(MediaFormat.KEY_ENCODER_DELAY)) {
                    trackFormat.setInteger(MediaFormat.KEY_ENCODER_DELAY, 0)
                }
                if (trackFormat.containsKey(MediaFormat.KEY_ENCODER_PADDING)) {
                    trackFormat.setInteger(MediaFormat.KEY_ENCODER_PADDING, 0)
                }
            }

            val mc = MediaCodec.createDecoderByType(trackMime)
            codec = mc
            mc.configure(trackFormat, null, null, 0)
            mc.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var idleIterations = 0
            val maxIdleIterations = 200
            val timeoutUs = 10_000L

            while (!outputDone) {
                var madeProgress = false
                if (!inputDone) {
                    val inIdx = mc.dequeueInputBuffer(timeoutUs)
                    if (inIdx >= 0) {
                        madeProgress = true
                        val inBuf = mc.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        val sampleTimeUs = extractor.sampleTime
                        if (sampleSize < 0 || sampleTimeUs > inputStopUs) {
                            mc.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            mc.queueInputBuffer(inIdx, 0, sampleSize, sampleTimeUs, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = mc.dequeueOutputBuffer(info, timeoutUs)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        madeProgress = true
                        val outFmt = mc.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                    outIdx >= 0 -> {
                        madeProgress = true
                        val outBuf = mc.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            val chunkPtsUs = info.presentationTimeUs.coerceAtLeast(0L)
                            val frameBytes = srcChannels.coerceAtLeast(1) * 2
                            val chunkFrames = info.size / frameBytes
                            val chunkDurUs = (chunkFrames.toLong() * 1_000_000L) / srcSampleRate.coerceAtLeast(1)
                            if (chunkPtsUs + chunkDurUs >= seekTargetUs) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val chunkBytes = ByteArray(info.size)
                                outBuf.get(chunkBytes)
                                val monoChunk = pcm16BytesToMonoFloat(chunkBytes, srcChannels)
                                chunks += PcmFrameChunk(
                                    ptsUs = chunkPtsUs,
                                    monoSamples = monoChunk,
                                    sampleRate = srcSampleRate
                                )
                            }
                        }
                        mc.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 ||
                            info.presentationTimeUs > outputStopUs
                        ) {
                            outputDone = true
                        }
                    }
                }

                if (madeProgress) {
                    idleIterations = 0
                } else if (++idleIterations >= maxIdleIterations) {
                    throw java.io.IOException("音频窗口解码器超时未产出帧 (${file.name})")
                }
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }

        val rawWindow = AudioWindowSlicer.sliceHalfOpen(
            chunks = chunks,
            targetStartSample = plan.mediaStartSample,
            targetEndSample = plan.mediaEndSample,
            targetSampleRate = TARGET_SAMPLE_RATE,
            encoderDelaySamples = plan.slicerEncoderDelay,
            encoderPaddingSamples = plan.slicerEncoderPadding,
            totalSourceFrames = plan.totalSourceFrames
        )
        return M4aTimingCompensation.toLogicalWindow(
            raw = rawWindow,
            requestedStartSample = safeStart,
            requestedEndSample = safeEnd,
            plan = plan
        )
    }

    private fun decodeWavFileSampleWindow(file: File, safeStart: Long, safeEnd: Long): SlicedAudioWindow {
        val expected = (safeEnd - safeStart).toInt()
        fun emptyIncomplete() = SlicedAudioWindow(
            samples = FloatArray(0),
            expectedSamples = expected,
            coveredStartSample = safeStart,
            coveredEndSample = safeStart,
            isComplete = false,
            truncatedAtEof = true
        )
        RandomAccessFile(file, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < 44L) return emptyIncomplete()
            val header = ByteArray(12)
            raf.readFully(header)
            val riff = header.copyOfRange(0, 4).decodeToString()
            val wave = header.copyOfRange(8, 12).decodeToString()
            if (riff != "RIFF" || wave != "WAVE") {
                throw IllegalArgumentException("非法的 WAV 头: $riff/$wave")
            }

            var channels = 1
            var sampleRate = TARGET_SAMPLE_RATE
            var bitsPerSample = 16
            var audioFormat = 1
            var foundFmt = false
            var dataOffset = -1L
            var dataSize = 0L

            val chunkHdr = ByteArray(8)
            val bbHdr = ByteBuffer.wrap(chunkHdr).order(ByteOrder.LITTLE_ENDIAN)
            while (raf.filePointer + 8L <= fileLen) {
                raf.readFully(chunkHdr)
                val chunkId = chunkHdr.copyOfRange(0, 4).decodeToString()
                val rawChunkSize = bbHdr.getInt(4).toLong() and 0xFFFF_FFFFL
                val payloadPos = raf.filePointer
                if (payloadPos + rawChunkSize > fileLen && chunkId != "data") break
                when (chunkId) {
                    "fmt " -> {
                        if (rawChunkSize < 16L) break
                        val fmtBytes = ByteArray(16)
                        raf.readFully(fmtBytes)
                        val fmtBb = ByteBuffer.wrap(fmtBytes).order(ByteOrder.LITTLE_ENDIAN)
                        audioFormat = fmtBb.short.toInt() and 0xFFFF
                        channels = fmtBb.short.toInt() and 0xFFFF
                        sampleRate = fmtBb.int
                        fmtBb.int // byteRate
                        fmtBb.short // blockAlign
                        bitsPerSample = fmtBb.short.toInt() and 0xFFFF
                        foundFmt = true
                    }
                    "data" -> {
                        dataOffset = payloadPos
                        dataSize = minOf(rawChunkSize, (fileLen - payloadPos).coerceAtLeast(0L))
                        break
                    }
                }
                val pad = if (rawChunkSize % 2L == 1L) 1L else 0L
                val nextPos = payloadPos + rawChunkSize + pad
                if (nextPos <= payloadPos || nextPos > fileLen) break
                raf.seek(nextPos)
            }

            if (!foundFmt || dataOffset < 0L) return emptyIncomplete()
            require(audioFormat == 1 && bitsPerSample == 16 && channels >= 1 && sampleRate > 0) {
                "仅支持 PCM 16-bit WAV (format=$audioFormat, bits=$bitsPerSample, ch=$channels, sr=$sampleRate)"
            }

            val blockAlign = channels.toLong() * 2L
            val totalSrcFrames = dataSize / blockAlign
            val ratio = sampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
            val marginSrc = if (sampleRate == TARGET_SAMPLE_RATE) 0L else maxOf(16L, (sampleRate * 0.05).roundToLong())
            val reqSrcStart = (safeStart * ratio).toLong().coerceAtLeast(0L)
            val reqSrcEnd = ceil(safeEnd * ratio).toLong().coerceAtLeast(reqSrcStart)
            val readSrcStart = (reqSrcStart - marginSrc).coerceIn(0L, totalSrcFrames)
            val readSrcEnd = (reqSrcEnd + marginSrc).coerceIn(readSrcStart, totalSrcFrames)
            if (readSrcEnd <= readSrcStart) return emptyIncomplete()
            val bytesToReadLong = (readSrcEnd - readSrcStart) * blockAlign
            if (bytesToReadLong <= 0L || bytesToReadLong > Int.MAX_VALUE) return emptyIncomplete()

            val buf = ByteArray(bytesToReadLong.toInt())
            raf.seek(dataOffset + readSrcStart * blockAlign)
            raf.readFully(buf)
            val mono = pcm16BytesToMonoFloat(buf, channels)
            val ptsUs = ((readSrcStart * 1_000_000.0) / sampleRate.toDouble()).roundToLong()
            return AudioWindowSlicer.sliceHalfOpen(
                chunks = listOf(PcmFrameChunk(ptsUs = ptsUs, monoSamples = mono, sampleRate = sampleRate)),
                targetStartSample = safeStart,
                targetEndSample = safeEnd,
                targetSampleRate = TARGET_SAMPLE_RATE
            )
        }
    }

    /**
     * 从本地 M4A/音频文件解码指定时间窗口 `[startMs, endMs)` 为 16kHz 单声道 FloatArray（委托精确采样窗口裁切）。
     */
    fun decodeFileWindowTo16kMono(file: File, startMs: Long, endMs: Long): FloatArray {
        if (!file.exists() || file.length() <= 0L || endMs <= startMs) return FloatArray(0)
        val startSample = (startMs.coerceAtLeast(0L) * TARGET_SAMPLE_RATE) / 1_000L
        val endSample = (endMs.coerceAtLeast(0L) * TARGET_SAMPLE_RATE) / 1_000L
        return decodeFileSampleWindowTo16kMono(file, startSample, endSample).samples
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
