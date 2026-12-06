package com.dkapp.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 80 Hz 二阶 Butterworth 高通滤波器（针对 16kHz 语音采集消除风噪与直流低频轰鸣，零堆分配）。
 */
class HighPassFilter80Hz(
    sampleRate: Int = 16_000,
    cutoffHz: Double = 80.0
) {
    private val b0: Float
    private val b1: Float
    private val b2: Float
    private val a1: Float
    private val a2: Float

    private var z1 = 0.0
    private var z2 = 0.0

    init {
        val omega = 2.0 * PI * cutoffHz / sampleRate.toDouble()
        val cosW = cos(omega)
        val sinW = sin(omega)
        val q = 1.0 / sqrt(2.0)
        val alpha = sinW / (2.0 * q)
        val a0 = 1.0 + alpha

        b0 = (((1.0 + cosW) / 2.0) / a0).toFloat()
        b1 = (-(1.0 + cosW) / a0).toFloat()
        b2 = (((1.0 + cosW) / 2.0) / a0).toFloat()
        a1 = ((-2.0 * cosW) / a0).toFloat()
        a2 = ((1.0 - alpha) / a0).toFloat()
    }

    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }

    fun processInPlace(samples: FloatArray, length: Int = samples.size) {
        var lz1 = z1
        var lz2 = z2
        for (i in 0 until length) {
            val x = samples[i].toDouble()
            val y = b0 * x + lz1
            lz1 = b1 * x - a1 * y + lz2
            lz2 = b2 * x - a2 * y
            samples[i] = y.toFloat().coerceIn(-1f, 1f)
        }
        z1 = lz1
        z2 = lz2
    }
}
