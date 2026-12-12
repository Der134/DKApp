package com.dkapp.audio

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class VoiceprintTrimResult(
    val samples: FloatArray,
    val netSpeechMs: Long,
    val activeFrameRatio: Float,
    val eligibleForVoiceprint: Boolean
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VoiceprintTrimResult) return false
        return samples.contentEquals(other.samples) &&
            netSpeechMs == other.netSpeechMs &&
            activeFrameRatio == other.activeFrameRatio &&
            eligibleForVoiceprint == other.eligibleForVoiceprint
    }

    override fun hashCode(): Int {
        var res = samples.contentHashCode()
        res = 31 * res + netSpeechMs.hashCode()
        res = 31 * res + activeFrameRatio.hashCode()
        res = 31 * res + eligibleForVoiceprint.hashCode()
        return res
    }
}

/**
 * CAM++ 声纹前自适应静音剥离器（P13）：
 * - 基于 20ms 帧能量自适应门限剥离 Silero VAD 残留的 ~0.70s 首尾静音与词前空气，保留 ±40ms 平滑过渡边界；
 * - 统计净发声时长（短内部停顿 <= 160ms 不计为断开），严格过滤净人声 < 1,250ms 的短句，避免短片段拉散说话人质心。
 */
object VoiceprintAudioTrimmer {

    const val DEFAULT_SAMPLE_RATE = 16_000
    const val FRAME_MS = 20
    const val DEFAULT_MIN_NET_SPEECH_MS = 1_250L
    private const val EDGE_PAD_FRAMES = 2
    private const val MAX_INTERNAL_PAUSE_FRAMES = 8

    fun trimLeadingTrailingSilence(
        samples: FloatArray,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
        minNetSpeechMs: Long = DEFAULT_MIN_NET_SPEECH_MS
    ): VoiceprintTrimResult {
        if (samples.isEmpty() || sampleRate <= 0) {
            return VoiceprintTrimResult(FloatArray(0), 0L, 0f, eligibleForVoiceprint = false)
        }
        val frameLen = (sampleRate * FRAME_MS / 1000).coerceAtLeast(160)
        val nFrames = samples.size / frameLen
        if (nFrames <= 0) {
            return VoiceprintTrimResult(FloatArray(0), 0L, 0f, eligibleForVoiceprint = false)
        }

        val frameRms = FloatArray(nFrames)
        for (f in 0 until nFrames) {
            val base = f * frameLen
            var sumSq = 0.0
            for (k in 0 until frameLen) {
                val s = samples[base + k].toDouble()
                sumSq += s * s
            }
            frameRms[f] = sqrt(sumSq / frameLen).toFloat()
        }

        val sorted = frameRms.copyOf().apply { sort() }
        val p20 = sorted[((nFrames - 1) * 0.20f).toInt().coerceIn(0, nFrames - 1)]
        val p95 = sorted[((nFrames - 1) * 0.95f).toInt().coerceIn(0, nFrames - 1)]
        val p99 = sorted[((nFrames - 1) * 0.99f).toInt().coerceIn(0, nFrames - 1)]

        // Pure room silence or near-zero mic hum: never extract a polluted voiceprint
        if (p95 < 0.008f && p99 < 0.012f) {
            return VoiceprintTrimResult(FloatArray(0), 0L, 0f, eligibleForVoiceprint = false)
        }

        val peakRef = max(p95, p99 * 0.85f)
        val threshold = max(0.012f, max(p20 * 2.4f, peakRef * 0.14f)).coerceAtMost(peakRef * 0.45f)

        val active = BooleanArray(nFrames) { idx -> frameRms[idx] >= threshold }
        // Bridge brief internal plosive/word gaps (<= 160ms) between active frames
        val bridged = active.copyOf()
        var lastOn = -1
        for (i in 0 until nFrames) {
            if (active[i]) {
                if (lastOn >= 0 && (i - lastOn - 1) in 1..MAX_INTERNAL_PAUSE_FRAMES) {
                    for (fill in (lastOn + 1) until i) bridged[fill] = true
                }
                lastOn = i
            }
        }

        var firstActive = -1
        var lastActive = -1
        var activeCount = 0
        for (i in 0 until nFrames) {
            if (active[i]) activeCount++
            if (bridged[i]) {
                if (firstActive < 0) firstActive = i
                lastActive = i
            }
        }

        if (firstActive < 0 || lastActive < firstActive) {
            return VoiceprintTrimResult(FloatArray(0), 0L, 0f, eligibleForVoiceprint = false)
        }

        val startFrame = (firstActive - EDGE_PAD_FRAMES).coerceAtLeast(0)
        val endFrameExclusive = (lastActive + 1 + EDGE_PAD_FRAMES).coerceAtMost(nFrames)
        val startSample = startFrame * frameLen
        val endSample = min(samples.size, endFrameExclusive * frameLen)
        val sliced = samples.copyOfRange(startSample, endSample)

        val spannedFrames = (endFrameExclusive - startFrame).coerceAtLeast(1)
        val bridgedCount = (firstActive..lastActive).count { bridged[it] }
        val netSpeechMs = bridgedCount.toLong() * FRAME_MS
        val activeRatio = activeCount.toFloat() / spannedFrames.toFloat()
        val eligible = netSpeechMs >= minNetSpeechMs &&
            sliced.size >= (sampleRate * minNetSpeechMs / 1000L)

        return VoiceprintTrimResult(
            samples = sliced,
            netSpeechMs = netSpeechMs,
            activeFrameRatio = activeRatio,
            eligibleForVoiceprint = eligible
        )
    }
}
