package com.dkapp.data.repo

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * 基于 Android MediaExtractor + MediaMuxer 的 M4A 探测与无损分段重封装实现（零二次重编码）。
 */
object AndroidM4aProbeAndMuxer : M4aProbeAndMuxer {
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
                endMs = idx.toLong()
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
                        return M4aProbeResult(valid = false, error = "分段缺音频轨: ${seg.file.name}")
                    }
                    if (!muxerStarted) {
                        muxerTrack = muxer.addTrack(segFmt)
                        muxer.start()
                        muxerStarted = true
                    }
                    ext.selectTrack(trackIdx)
                    val expectedSegDurUs = if (useExplicitTimeline && seg.endSample > seg.startSample) {
                        ((seg.endSample - seg.startSample) * 1_000_000L) / 16_000L
                    } else 0L
                    val basePtsUs = if (useExplicitTimeline && seg.startSample >= 0L) {
                        SegmentTimelinePlanner.computeSegmentBasePtsUs(
                            segStartSample = seg.startSample,
                            prevWrittenEndPtsUs = prevWrittenEndPtsUs,
                            sampleRate = 16_000
                        )
                    } else {
                        prevWrittenEndPtsUs
                    }
                    var lastSamplePtsUs = 0L
                    var lastFrameStepUs = 64_000L // AAC-LC 1024@16kHz 约 64ms
                    var prevPts = -1L
                    while (true) {
                        buf.clear()
                        val sampleSize = ext.readSampleData(buf, 0)
                        if (sampleSize < 0) break
                        val rawPts = ext.sampleTime.coerceAtLeast(0L)
                        if (useExplicitTimeline && SegmentTimelinePlanner.shouldStopCopyingSample(rawPts, expectedSegDurUs)) {
                            break
                        }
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
                    prevWrittenEndPtsUs = if (expectedSegDurUs > 0L) {
                        maxOf(basePtsUs + expectedSegDurUs, lastWrittenPtsUs + 1L)
                    } else {
                        val fmtDurUs = if (segFmt.containsKey(MediaFormat.KEY_DURATION)) {
                            segFmt.getLong(MediaFormat.KEY_DURATION)
                        } else 0L
                        maxOf(basePtsUs + maxOf(fmtDurUs, lastSamplePtsUs + lastFrameStepUs), lastWrittenPtsUs + 1L)
                    }
                } finally {
                    runCatching { ext.release() }
                }
            }
            if (muxerStarted) {
                muxer.stop()
            }
            muxer.release()
            muxer = null
            return probe(outputTmp)
        } catch (t: Throwable) {
            return M4aProbeResult(valid = false, error = t.message ?: "M4A 合并异常")
        } finally {
            muxer?.let { mx ->
                if (muxerStarted) runCatching { mx.stop() }
                runCatching { mx.release() }
            }
        }
    }
}
