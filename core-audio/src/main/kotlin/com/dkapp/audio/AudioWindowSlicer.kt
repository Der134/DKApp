package com.dkapp.audio

import kotlin.math.roundToLong

data class PcmFrameChunk(
    val ptsUs: Long,
    val monoSamples: FloatArray,
    val sampleRate: Int
)

data class SlicedAudioWindow(
    val samples: FloatArray,
    val expectedSamples: Int,
    val coveredStartSample: Long,
    val coveredEndSample: Long,
    val isComplete: Boolean,
    val truncatedAtEof: Boolean
)

/**
 * 纯 Kotlin 左闭右开 `[targetStartSample, targetEndSample)` 精确音频窗口裁切器（R03）：
 * - 支持 `SEEK_TO_PREVIOUS_SYNC` 预读、起止跨帧裁切、AAC 编码 priming delay / tail padding 剥离、
 *   以及跨采样率（如 48 kHz -> 16 kHz）线性重采样后的精确目标采样裁切。
 */
object AudioWindowSlicer {

    fun sliceHalfOpen(
        chunks: List<PcmFrameChunk>,
        targetStartSample: Long,
        targetEndSample: Long,
        targetSampleRate: Int = WavAudioLoader.TARGET_SAMPLE_RATE,
        encoderDelaySamples: Int = 0,
        encoderPaddingSamples: Int = 0,
        totalSourceFrames: Long? = null
    ): SlicedAudioWindow {
        val safeStart = targetStartSample.coerceAtLeast(0L)
        val safeEnd = targetEndSample.coerceAtLeast(safeStart)
        val expectedLong = safeEnd - safeStart
        if (expectedLong <= 0L || expectedLong > Int.MAX_VALUE || chunks.isEmpty() || targetSampleRate <= 0) {
            return SlicedAudioWindow(
                samples = FloatArray(0),
                expectedSamples = expectedLong.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                coveredStartSample = safeStart,
                coveredEndSample = safeStart,
                isComplete = expectedLong == 0L,
                truncatedAtEof = expectedLong > 0L
            )
        }
        val expected = expectedLong.toInt()

        val sorted = chunks.filter { it.monoSamples.isNotEmpty() && it.sampleRate > 0 }
            .sortedBy { it.ptsUs }
        if (sorted.isEmpty()) {
            return SlicedAudioWindow(
                samples = FloatArray(0),
                expectedSamples = expected,
                coveredStartSample = safeStart,
                coveredEndSample = safeStart,
                isComplete = false,
                truncatedAtEof = true
            )
        }

        val srcRate = sorted.first().sampleRate
        val ratio = srcRate.toDouble() / targetSampleRate.toDouble()
        val marginSrc = if (srcRate == targetSampleRate) 0L else maxOf(16L, (srcRate * 0.05).roundToLong())
        val reqSrcStart = (safeStart * ratio).toLong().coerceAtLeast(0L)
        val reqSrcEnd = kotlin.math.ceil(safeEnd * ratio).toLong().coerceAtLeast(reqSrcStart)
        val bufSrcStart = (reqSrcStart - marginSrc).coerceAtLeast(0L)
        val bufSrcEnd = reqSrcEnd + marginSrc
        val bufLenLong = bufSrcEnd - bufSrcStart
        if (bufLenLong <= 0L || bufLenLong > Int.MAX_VALUE) {
            return SlicedAudioWindow(
                samples = FloatArray(0),
                expectedSamples = expected,
                coveredStartSample = safeStart,
                coveredEndSample = safeStart,
                isComplete = false,
                truncatedAtEof = true
            )
        }
        val bufLenSrc = bufLenLong.toInt()

        val assembled = FloatArray(bufLenSrc)
        val delay = encoderDelaySamples.coerceAtLeast(0)
        val pad = encoderPaddingSamples.coerceAtLeast(0)
        var rawMinCovered = Long.MAX_VALUE
        var rawMaxCovered = Long.MIN_VALUE
        var expectedNextSrcIdx: Long? = null

        val lastChunkIdx = sorted.lastIndex
        for ((idx, chunk) in sorted.withIndex()) {
            val chunkSrcStart = (chunk.ptsUs.coerceAtLeast(0L) * srcRate.toDouble() / 1_000_000.0).roundToLong()
            var data = if (chunk.sampleRate == srcRate) {
                chunk.monoSamples
            } else {
                WavAudioLoader.linearResample(chunk.monoSamples, chunk.sampleRate, srcRate)
            }

            // 剥离首尾容器级 AAC priming delay / tail padding（支持跨多帧累计前导延迟）
            var effectiveStart = chunkSrcStart
            if (delay > 0) {
                if (chunkSrcStart < delay.toLong()) {
                    val skipFromChunk = (delay.toLong() - chunkSrcStart).coerceAtMost(data.size.toLong()).toInt()
                    if (skipFromChunk >= data.size) continue
                    data = data.copyOfRange(skipFromChunk, data.size)
                    effectiveStart = 0L
                } else {
                    effectiveStart = chunkSrcStart - delay.toLong()
                }
            }
            if (idx == lastChunkIdx && pad > 0 && data.isNotEmpty()) {
                val keep = (data.size - pad).coerceAtLeast(0)
                data = data.copyOfRange(0, keep)
            }
            if (totalSourceFrames != null && totalSourceFrames >= 0L && effectiveStart + data.size > totalSourceFrames) {
                val keep = (totalSourceFrames - effectiveStart).toInt().coerceAtLeast(0)
                data = data.copyOfRange(0, keep)
            }
            if (data.isEmpty()) continue

            val chunkSrcEnd = effectiveStart + data.size
            // 检测帧间非连续空洞：若相邻解码块之间存在明显缺口（> 2 样本），不假装连续覆盖
            val prevEnd = expectedNextSrcIdx
            val overlapsReq = chunkSrcEnd > reqSrcStart && effectiveStart < reqSrcEnd
            if (overlapsReq && prevEnd != null && effectiveStart > prevEnd + 2L && prevEnd > reqSrcStart && effectiveStart < reqSrcEnd) {
                // 在请求窗内部发现帧级空洞，停留在缺口前确保 isComplete = false
                break
            }
            expectedNextSrcIdx = maxOf(prevEnd ?: chunkSrcEnd, chunkSrcEnd)

            if (effectiveStart < rawMinCovered) rawMinCovered = effectiveStart
            if (chunkSrcEnd > rawMaxCovered) rawMaxCovered = chunkSrcEnd

            val copyStart = maxOf(effectiveStart, bufSrcStart)
            val copyEnd = minOf(chunkSrcEnd, bufSrcEnd)
            if (copyEnd > copyStart) {
                val srcOff = (copyStart - effectiveStart).toInt()
                val dstOff = (copyStart - bufSrcStart).toInt()
                val len = (copyEnd - copyStart).toInt()
                data.copyInto(assembled, destinationOffset = dstOff, startIndex = srcOff, endIndex = srcOff + len)
            }
        }

        if (rawMinCovered == Long.MAX_VALUE || rawMaxCovered <= rawMinCovered) {
            return SlicedAudioWindow(
                samples = FloatArray(0),
                expectedSamples = expected,
                coveredStartSample = safeStart,
                coveredEndSample = safeStart,
                isComplete = false,
                truncatedAtEof = true
            )
        }

        val actualReqSrcStart = maxOf(rawMinCovered, reqSrcStart)
        val actualReqSrcEnd = minOf(rawMaxCovered, reqSrcEnd)
        if (actualReqSrcEnd <= actualReqSrcStart) {
            val mappedStart = (rawMinCovered / ratio).roundToLong().coerceIn(safeStart, safeEnd)
            return SlicedAudioWindow(
                samples = FloatArray(0),
                expectedSamples = expected,
                coveredStartSample = mappedStart,
                coveredEndSample = mappedStart,
                isComplete = false,
                truncatedAtEof = rawMaxCovered < reqSrcEnd
            )
        }

        val covStartTarget = if (srcRate == targetSampleRate) {
            actualReqSrcStart
        } else {
            if (rawMinCovered <= reqSrcStart) safeStart else kotlin.math.ceil(actualReqSrcStart / ratio).toLong().coerceIn(safeStart, safeEnd)
        }
        val covEndTarget = if (srcRate == targetSampleRate) {
            actualReqSrcEnd
        } else {
            if (rawMaxCovered >= reqSrcEnd) safeEnd else (actualReqSrcEnd / ratio).toLong().coerceIn(covStartTarget, safeEnd)
        }

        val finalSamples = if (srcRate == targetSampleRate) {
            val from = (covStartTarget - bufSrcStart).toInt().coerceIn(0, assembled.size)
            val to = (covEndTarget - bufSrcStart).toInt().coerceIn(from, assembled.size)
            assembled.copyOfRange(from, to)
        } else {
            val validBufStart = maxOf(rawMinCovered, bufSrcStart)
            val validBufEnd = minOf(rawMaxCovered, bufSrcEnd)
            val fromSrc = (validBufStart - bufSrcStart).toInt().coerceIn(0, assembled.size)
            val toSrc = (validBufEnd - bufSrcStart).toInt().coerceIn(fromSrc, assembled.size)
            val resampled = WavAudioLoader.linearResample(assembled.copyOfRange(fromSrc, toSrc), srcRate, targetSampleRate)
            val resampledStartTarget = (validBufStart / ratio).roundToLong()
            val sliceFrom = (covStartTarget - resampledStartTarget).toInt().coerceIn(0, resampled.size)
            val sliceLen = (covEndTarget - covStartTarget).toInt().coerceIn(0, resampled.size - sliceFrom)
            resampled.copyOfRange(sliceFrom, sliceFrom + sliceLen)
        }

        val finalCovEnd = covStartTarget + finalSamples.size.toLong()
        val isComplete = covStartTarget <= safeStart && finalCovEnd >= safeEnd && finalSamples.size == expected
        return SlicedAudioWindow(
            samples = finalSamples,
            expectedSamples = expected,
            coveredStartSample = covStartTarget,
            coveredEndSample = finalCovEnd,
            isComplete = isComplete,
            truncatedAtEof = finalCovEnd < safeEnd
        )
    }
}
