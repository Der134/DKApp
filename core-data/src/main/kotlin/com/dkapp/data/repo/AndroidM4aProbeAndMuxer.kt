package com.dkapp.data.repo

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.dkapp.audio.M4aMediaCodecEncoder
import com.dkapp.audio.M4aTimingTrailer
import com.dkapp.audio.WavAudioLoader
import java.io.File
import java.nio.ByteBuffer

/**
 * 基于 Android MediaExtractor + MediaMuxer 的 M4A 探测与分段合并实现：
 * - 对含准确时间线的 16kHz 单声道独立 AAC-LC 原段，按计划逐段校验轨道与精确填充包数（ceil(n/1024)+2），
 *   有界解码并仅剥离已核实编码前导/尾填充，顺序流给同一个 M4aMediaCodecEncoder 连续编码直到 EOS；
 * - 混合已知/估算、重叠、非法、超限或轨道/解码布局未确认时直接返回 valid=false 并清理临时文件，不强行合并；
 * - 仅在无准确时间线（!useExplicitTimeline 或全为 sampleRangeKnown=false）时保留无截包 remux，始终 coverageVerified=false。
 */
object AndroidM4aProbeAndMuxer : M4aProbeAndMuxer {
    private const val SAMPLE_RATE = 16_000
    private const val BIT_RATE = 32_000
    private const val SILENCE_CHUNK_SAMPLES = 16_000L

    override fun probe(file: File): M4aProbeResult {
        if (!file.exists() || !file.isFile || file.length() <= 0L) {
            return M4aProbeResult(valid = false, error = "文件缺失或为空")
        }
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var audioTrack = -1
            var durationUs = 0L
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        fmt.getLong(MediaFormat.KEY_DURATION)
                    } else 0L
                    break
                }
            }
            if (audioTrack < 0) {
                return M4aProbeResult(valid = false, error = "未找到音频轨")
            }
            extractor.selectTrack(audioTrack)
            val buf = ByteBuffer.allocate(64 * 1024)
            val firstSize = extractor.readSampleData(buf, 0)
            if (firstSize <= 0) {
                return M4aProbeResult(valid = false, error = "音频轨无可读帧")
            }
            val seekTargetUs = (durationUs / 2L).coerceAtLeast(0L)
            extractor.seekTo(seekTargetUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val seekSize = extractor.readSampleData(buf, 0)
            val durMs = (durationUs / 1000L).coerceAtLeast(1L)
            M4aProbeResult(
                valid = true,
                durationMs = durMs,
                seekable = (seekSize > 0)
            )
        } catch (t: Throwable) {
            M4aProbeResult(valid = false, error = t.message ?: "M4A 探测异常")
        } finally {
            runCatching { extractor.release() }
        }
    }

    override fun mergeSegments(segments: List<File>, outputTmp: File): M4aProbeResult {
        val mapped = segments.mapIndexed { idx, file ->
            M4aMergeSegment(
                file = file,
                startSample = -1L,
                endSample = -1L,
                startMs = idx.toLong(),
                endMs = idx.toLong(),
                sampleRangeKnown = false
            )
        }
        return mergeSegmentsTimeline(mapped, outputTmp, useExplicitTimeline = false)
    }

    override fun mergeSegmentsTimeline(segments: List<M4aMergeSegment>, outputTmp: File): M4aProbeResult =
        mergeSegmentsTimeline(segments, outputTmp, useExplicitTimeline = true)

    private fun mergeSegmentsTimeline(
        segments: List<M4aMergeSegment>,
        outputTmp: File,
        useExplicitTimeline: Boolean
    ): M4aProbeResult {
        if (segments.isEmpty()) {
            return M4aProbeResult(valid = false, error = "无有效分段")
        }
        outputTmp.parentFile?.mkdirs()
        if (outputTmp.exists()) outputTmp.delete()

        if (!useExplicitTimeline || segments.all { !it.sampleRangeKnown }) {
            return remuxSegmentsWithoutTruncation(segments, outputTmp)
        }
        if (segments.any { !it.sampleRangeKnown }) {
            return M4aProbeResult(valid = false, error = "混合已知与估算时间线分段，拒绝强行合并")
        }
        val plan = SegmentTimelinePlanner.planExactTimeline(segments)
            ?: return M4aProbeResult(valid = false, error = "分段时间线无效、重叠或超出单段上限，拒绝合并")
        return mergeViaContinuousPcmEncode(plan, outputTmp)
    }

    override fun rebuildSegmentFromPcm16(
        pcm16Bytes: ByteArray,
        outputTmp: File,
        sampleRate: Int,
        bitRate: Int,
        segmentIndex: Int,
        segmentStartSample: Long
    ): M4aRebuildResult {
        if (sampleRate != SAMPLE_RATE || pcm16Bytes.isEmpty() || (pcm16Bytes.size and 1) != 0 ||
            segmentIndex < 0 || segmentStartSample < 0L
        ) {
            return M4aRebuildResult(valid = false, error = "PCM 重建参数无效")
        }
        outputTmp.parentFile?.mkdirs()
        val encoder = M4aMediaCodecEncoder(
            outputFile = outputTmp,
            sampleRate = sampleRate,
            bitRate = bitRate,
            segmentIndex = segmentIndex,
            segmentStartSample = segmentStartSample,
            isMainFile = false,
            exclusiveCreate = true
        )
        var started = false
        var completedNormally = false
        return try {
            encoder.start()
            started = true
            val chunkBytes = (SILENCE_CHUNK_SAMPLES.toInt()) * 2
            var off = 0
            while (off < pcm16Bytes.size) {
                val len = minOf(chunkBytes, pcm16Bytes.size - off)
                val slice = if (off == 0 && len == pcm16Bytes.size) pcm16Bytes else pcm16Bytes.copyOfRange(off, off + len)
                encoder.writePcm16Bytes(slice)
                off += len
            }
            encoder.close()
            completedNormally = true
            val probeRes = probe(outputTmp)
            if (!probeRes.valid || !probeRes.seekable || probeRes.durationMs <= 0L) {
                if (encoder.ownsOutputFile()) runCatching { outputTmp.delete() }
                return M4aRebuildResult(valid = false, error = probeRes.error ?: "重建分段不可播放或不可定位")
            }
            val trailer = M4aTimingTrailer.readVerified(outputTmp)
            M4aRebuildResult(
                valid = true,
                durationMs = probeRes.durationMs,
                seekable = true,
                trailer = trailer
            )
        } catch (t: Throwable) {
            if (encoder.ownsOutputFile()) runCatching { outputTmp.delete() }
            M4aRebuildResult(valid = false, error = t.message ?: "PCM 重建原段失败")
        } finally {
            if (started && !completedNormally) {
                encoder.abort()
            }
        }
    }

    private fun mergeViaContinuousPcmEncode(
        plan: List<SegmentTimelinePlanner.TimelineMergeStep>,
        outputTmp: File
    ): M4aProbeResult {
        val encoder = M4aMediaCodecEncoder(
            outputFile = outputTmp,
            sampleRate = SAMPLE_RATE,
            bitRate = BIT_RATE,
            isMainFile = true
        )
        var started = false
        var completedNormally = false
        try {
            encoder.start()
            started = true
            var totalSamplesEncoded = 0L
            for (step in plan) {
                when (step) {
                    is SegmentTimelinePlanner.TimelineMergeStep.Gap -> {
                        val silenceBuf = ByteArray(minOf(step.sampleCount, SILENCE_CHUNK_SAMPLES).toInt() * 2)
                        var remaining = step.sampleCount
                        while (remaining > 0L) {
                            val chunkSamples = minOf(remaining, SILENCE_CHUNK_SAMPLES).toInt()
                            val chunkBytes = chunkSamples * 2
                            encoder.writePcm16Bytes(
                                if (chunkBytes == silenceBuf.size) silenceBuf else silenceBuf.copyOf(chunkBytes)
                            )
                            totalSamplesEncoded += chunkSamples.toLong()
                            remaining -= chunkSamples.toLong()
                        }
                    }
                    is SegmentTimelinePlanner.TimelineMergeStep.Segment -> {
                        val exactCount = step.sampleCount
                        val segTrailer = M4aTimingTrailer.readVerified(step.segment.file)
                        val expectedPadded = checkNotNull(SegmentTimelinePlanner.expectedAacPaddedSampleCount(exactCount)) {
                            "分段采样长度无效: ${step.segment.file.name}"
                        }
                        val expectedPackets = if (segTrailer != null) {
                            check(
                                !segTrailer.isMainFile &&
                                    segTrailer.sampleRate == SAMPLE_RATE &&
                                    segTrailer.validSampleCount == exactCount &&
                                    (segTrailer.segmentStartSample == null || segTrailer.segmentStartSample == step.segment.startSample)
                            ) {
                                "分段尾标记与合并时间线不符: ${step.segment.file.name}"
                            }
                            segTrailer.encodedPacketCount
                        } else {
                            val expectedPaddedPacketsLong = expectedPadded / SegmentTimelinePlanner.AAC_LC_FRAME_SAMPLES
                            check(expectedPaddedPacketsLong in 1L..Int.MAX_VALUE.toLong()) {
                                "分段期望包数无效: ${step.segment.file.name}"
                            }
                            expectedPaddedPacketsLong.toInt()
                        }
                        val encoderDelay = checkNotNull(
                            inspect16kMonoAacLc(
                                file = step.segment.file,
                                expectedPacketCount = expectedPackets,
                                expectedTrailerPriming = segTrailer?.primingSamples
                            )
                        ) {
                            "分段轨道或填充包数未确认（期望 $expectedPackets 包）: ${step.segment.file.name}"
                        }
                        val probeEnd = maxOf(
                            expectedPadded,
                            expectedPackets.toLong() * SegmentTimelinePlanner.AAC_LC_FRAME_SAMPLES
                        ) + SegmentTimelinePlanner.AAC_LC_FRAME_SAMPLES
                        // 合并必须读取原始容器时间轴并交由 resolveVerifiedMergePcmSlice 单次剥离前导，避免双扣
                        val decoded = WavAudioLoader.decodeRawFileSampleWindowTo16kMono(
                            file = step.segment.file,
                            startSample = 0L,
                            endSample = probeEnd
                        )
                        check(
                            decoded.coveredStartSample == 0L &&
                                decoded.coveredEndSample == decoded.samples.size.toLong()
                        ) {
                            "分段解码覆盖不连续: ${step.segment.file.name}"
                        }
                        val slice = checkNotNull(
                            SegmentTimelinePlanner.resolveVerifiedMergePcmSlice(
                                trailer = segTrailer,
                                decodedSampleCount = decoded.samples.size,
                                exactSampleCount = exactCount,
                                expectedStartSample = step.segment.startSample,
                                rawPacketCount = expectedPackets,
                                encoderDelaySamples = encoderDelay
                            )
                        ) {
                            "分段解码前导或长度布局未确认: ${step.segment.file.name}"
                        }
                        val exactPcm = if (slice.startOffset == 0 && slice.length == decoded.samples.size) {
                            decoded.samples
                        } else {
                            decoded.samples.copyOfRange(slice.startOffset, slice.startOffset + slice.length)
                        }
                        encoder.writeFloatSamples(exactPcm)
                        totalSamplesEncoded += exactPcm.size.toLong()
                    }
                }
            }
            check(totalSamplesEncoded > 0L) { "无有效 PCM 样本可编码" }
            encoder.close()
            completedNormally = true
            val probeRes = probe(outputTmp).copy(coverageVerified = false)
            if (!probeRes.valid || !probeRes.seekable || probeRes.durationMs <= 0L) {
                runCatching { outputTmp.delete() }
            }
            return probeRes
        } catch (t: Throwable) {
            runCatching { outputTmp.delete() }
            return M4aProbeResult(valid = false, error = t.message ?: "M4A 连续编码合并失败")
        } finally {
            if (started && !completedNormally) {
                encoder.abort()
            }
        }
    }

    private fun inspect16kMonoAacLc(
        file: File,
        expectedPacketCount: Int,
        expectedTrailerPriming: Int? = null
    ): Int? {
        if (!file.exists() || !file.isFile || file.length() <= 0L ||
            file.name.endsWith(".wav", ignoreCase = true) || expectedPacketCount <= 0
        ) {
            return null
        }
        val ext = MediaExtractor()
        return try {
            ext.setDataSource(file.absolutePath)
            var audioTrackIdx = -1
            var audioTrackCount = 0
            var trackFmt: MediaFormat? = null
            for (i in 0 until ext.trackCount) {
                val fmt = ext.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackCount++
                    if (audioTrackIdx < 0) {
                        audioTrackIdx = i
                        trackFmt = fmt
                    }
                }
            }
            if (audioTrackCount != 1 || audioTrackIdx < 0 || trackFmt == null) return null
            if (trackFmt.getString(MediaFormat.KEY_MIME) != MediaFormat.MIMETYPE_AUDIO_AAC) return null
            if (!trackFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ||
                trackFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) != SAMPLE_RATE
            ) return null
            if (!trackFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ||
                trackFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != 1
            ) return null
            if (!isAacLcFormat(trackFmt)) return null

            val encoderDelay = if (trackFmt.containsKey(MediaFormat.KEY_ENCODER_DELAY)) {
                val rawDelay = trackFmt.getInteger(MediaFormat.KEY_ENCODER_DELAY)
                if (rawDelay < 0) return null
                rawDelay
            } else 0
            if (trackFmt.containsKey(MediaFormat.KEY_ENCODER_PADDING) &&
                trackFmt.getInteger(MediaFormat.KEY_ENCODER_PADDING) < 0
            ) {
                return null
            }
            if (expectedTrailerPriming != null) {
                if (encoderDelay != 0 && encoderDelay != expectedTrailerPriming) {
                    return null
                }
            } else if (encoderDelay != 0 &&
                encoderDelay != SegmentTimelinePlanner.VERIFIED_AAC_LC_PRIMING_SAMPLES.toInt()
            ) {
                return null
            }

            ext.selectTrack(audioTrackIdx)
            var packetCount = 0
            while (ext.sampleTrackIndex == audioTrackIdx) {
                packetCount++
                if (packetCount > expectedPacketCount) return null
                if (!ext.advance()) break
            }
            if (packetCount != expectedPacketCount) return null
            encoderDelay
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { ext.release() }
        }
    }

    private fun isAacLcFormat(fmt: MediaFormat): Boolean {
        if (fmt.containsKey(MediaFormat.KEY_AAC_PROFILE)) {
            return fmt.getInteger(MediaFormat.KEY_AAC_PROFILE) == MediaCodecInfo.CodecProfileLevel.AACObjectLC
        }
        val csd0 = fmt.getByteBuffer("csd-0") ?: return false
        if (csd0.remaining() < 2) return false
        val firstByte = csd0.get(csd0.position()).toInt() and 0xFF
        val audioObjectType = (firstByte and 0xF8) ushr 3
        return audioObjectType == MediaCodecInfo.CodecProfileLevel.AACObjectLC
    }

    private fun remuxSegmentsWithoutTruncation(
        segments: List<M4aMergeSegment>,
        outputTmp: File
    ): M4aProbeResult {
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var muxerTrack = -1
        var prevWrittenEndPtsUs = 0L
        var lastWrittenPtsUs = -1L
        val info = MediaCodec.BufferInfo()
        val buf = ByteBuffer.allocate(256 * 1024)

        try {
            muxer = MediaMuxer(outputTmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            for (seg in segments) {
                val ext = MediaExtractor()
                try {
                    ext.setDataSource(seg.file.absolutePath)
                    var trackIdx = -1
                    var segFmt: MediaFormat? = null
                    for (i in 0 until ext.trackCount) {
                        val fmt = ext.getTrackFormat(i)
                        val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                        if (mime.startsWith("audio/")) {
                            trackIdx = i
                            segFmt = fmt
                            break
                        }
                    }
                    if (trackIdx < 0 || segFmt == null) {
                        runCatching { outputTmp.delete() }
                        return M4aProbeResult(valid = false, error = "分段缺音频轨: ${seg.file.name}")
                    }
                    if (!muxerStarted) {
                        muxerTrack = muxer.addTrack(segFmt)
                        muxer.start()
                        muxerStarted = true
                    }
                    ext.selectTrack(trackIdx)
                    val basePtsUs = prevWrittenEndPtsUs
                    var lastSamplePtsUs = 0L
                    var lastFrameStepUs = 64_000L // AAC-LC 1024@16kHz 约 64ms
                    var prevPts = -1L
                    while (true) {
                        buf.clear()
                        val sampleSize = ext.readSampleData(buf, 0)
                        if (sampleSize < 0) break
                        val rawPts = ext.sampleTime.coerceAtLeast(0L)
                        if (prevPts >= 0L && rawPts > prevPts) {
                            lastFrameStepUs = rawPts - prevPts
                        }
                        prevPts = rawPts
                        val targetPtsUs = maxOf(basePtsUs + rawPts, lastWrittenPtsUs + 1L)
                        info.offset = 0
                        info.size = sampleSize
                        info.presentationTimeUs = targetPtsUs
                        info.flags = if ((ext.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else 0
                        muxer.writeSampleData(muxerTrack, buf, info)
                        lastWrittenPtsUs = targetPtsUs
                        lastSamplePtsUs = rawPts
                        ext.advance()
                    }
                    val fmtDurUs = if (segFmt.containsKey(MediaFormat.KEY_DURATION)) {
                        segFmt.getLong(MediaFormat.KEY_DURATION)
                    } else 0L
                    prevWrittenEndPtsUs = maxOf(
                        basePtsUs + maxOf(fmtDurUs, lastSamplePtsUs + lastFrameStepUs),
                        lastWrittenPtsUs + 1L
                    )
                } finally {
                    runCatching { ext.release() }
                }
            }
            if (muxerStarted) {
                muxer.stop()
            }
            muxer.release()
            muxer = null
            // 无准确时间线的无截包 remux 无法核实独立段前导/填充与有效覆盖，始终标记 coverageVerified=false
            return probe(outputTmp).copy(coverageVerified = false)
        } catch (t: Throwable) {
            runCatching { outputTmp.delete() }
            return M4aProbeResult(valid = false, error = t.message ?: "M4A 合并异常")
        } finally {
            muxer?.let { mx ->
                if (muxerStarted) runCatching { mx.stop() }
                runCatching { mx.release() }
            }
        }
    }
}
