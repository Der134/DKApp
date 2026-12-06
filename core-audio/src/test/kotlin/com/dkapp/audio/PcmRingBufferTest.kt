package com.dkapp.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PcmRingBufferTest {

    @Test
    fun `ring buffer wraps correctly and returns requested tail`() {
        val ring = PcmRingBuffer(sampleRate = 10, capacitySeconds = 2) // capacity 20
        val batch1 = FloatArray(15) { it.toFloat() }
        val batch2 = FloatArray(10) { (15 + it).toFloat() }
        ring.write(batch1)
        ring.write(batch2)

        assertEquals(25L, ring.totalSamplesWritten())
        val last8 = ring.readLastSeconds(0.8f) // 8 samples -> 17..24
        assertEquals(8, last8.size)
        assertArrayEquals(FloatArray(8) { (17 + it).toFloat() }, last8, 1e-5f)

        val moreThanCap = ring.readLastSeconds(5.0f) // capped to 20 -> 5..24
        assertEquals(20, moreThanCap.size)
        assertArrayEquals(FloatArray(20) { (5 + it).toFloat() }, moreThanCap, 1e-5f)
    }

    @Test
    fun `wav loader parses 16khz mono pcm wav`() {
        val sampleCount = 160
        val dataSize = sampleCount * 2
        val baos = ByteArrayOutputStream()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1) // PCM
        header.putShort(1) // mono
        header.putInt(16000)
        header.putInt(32000)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray())
        header.putInt(dataSize)
        baos.write(header.array())
        val pcm = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            pcm.putShort((i * 100).toShort())
        }
        baos.write(pcm.array())

        val decoded = WavAudioLoader.decodeWavBytes(baos.toByteArray())
        assertEquals(16000, decoded.sampleRate)
        assertEquals(sampleCount, decoded.samples.size)
        assertEquals(100f / 32768f, decoded.samples[1], 1e-5f)
    }

    @Test
    fun `ring buffer returns exact absolute sample range when still in memory`() {
        val ring = PcmRingBuffer(sampleRate = 10, capacitySeconds = 2) // capacity 20
        ring.write(FloatArray(30) { it.toFloat() }) // earliest = 10, latest = 30
        val slice = ring.readRangeByAbsoluteSamples(startSample = 14L, endSample = 22L)!!
        assertArrayEquals(FloatArray(8) { (14 + it).toFloat() }, slice, 1e-5f)

        // 完全过期则返回 null
        assertEquals(null, ring.readRangeByAbsoluteSamples(startSample = 0L, endSample = 8L))
    }

    @Test
    fun `high pass 80hz attenuates dc and 20hz while preserving 1khz voice band`() {
        val hpf = HighPassFilter80Hz(sampleRate = 16_000, cutoffHz = 80.0)

        // 20 Hz + DC offset 应当被大幅衰减
        val lowFreq = FloatArray(16_000) { i ->
            0.4f + 0.5f * kotlin.math.sin(2.0 * kotlin.math.PI * 20.0 * i / 16_000.0).toFloat()
        }
        hpf.processInPlace(lowFreq)
        val tailLowRms = kotlin.math.sqrt(
            lowFreq.drop(8000).map { it * it }.average()
        )
        assert(tailLowRms < 0.06) { "Expected strong attenuation at 20Hz+DC, got RMS=$tailLowRms" }

        // 1000 Hz 语音带应当接近 1:1 通过
        hpf.reset()
        val voiceFreq = FloatArray(8_000) { i ->
            0.5f * kotlin.math.sin(2.0 * kotlin.math.PI * 1000.0 * i / 16_000.0).toFloat()
        }
        val inRms = kotlin.math.sqrt(voiceFreq.drop(1000).map { it * it }.average())
        hpf.processInPlace(voiceFreq)
        val outRms = kotlin.math.sqrt(voiceFreq.drop(1000).map { it * it }.average())
        assert(outRms / inRms > 0.95) { "Expected passband preservation at 1kHz, ratio=${outRms / inRms}" }
    }
}
