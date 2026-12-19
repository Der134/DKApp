package com.dkapp.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioWindowSlicerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun rampChunks(totalSamples: Int, frameSize: Int = 1024, sampleRate: Int = 16_000): List<PcmFrameChunk> {
        val out = mutableListOf<PcmFrameChunk>()
        var offset = 0
        while (offset < totalSamples) {
            val n = minOf(frameSize, totalSamples - offset)
            val arr = FloatArray(n) { (offset + it).toFloat() / 100_000f }
            val ptsUs = (offset.toLong() * 1_000_000L) / sampleRate
            out += PcmFrameChunk(ptsUs, arr, sampleRate)
            offset += n
        }
        return out
    }

    @Test
    fun `slices accurately when start and end fall inside decoded AAC frames`() {
        val chunks = rampChunks(totalSamples = 4096, frameSize = 1024, sampleRate = 16_000)
        val w = AudioWindowSlicer.sliceHalfOpen(chunks, targetStartSample = 500L, targetEndSample = 2500L)
        assertTrue(w.isComplete)
        assertFalse(w.truncatedAtEof)
        assertEquals(2000, w.expectedSamples)
        assertEquals(2000, w.samples.size)
        assertEquals(500L, w.coveredStartSample)
        assertEquals(2500L, w.coveredEndSample)
        assertEquals(500f / 100_000f, w.samples.first(), 1e-6f)
        assertEquals(2499f / 100_000f, w.samples.last(), 1e-6f)
    }

    @Test
    fun `adjacent half-open windows have zero overlap and zero gap`() {
        val chunks = rampChunks(totalSamples = 4096, frameSize = 1024)
        val w1 = AudioWindowSlicer.sliceHalfOpen(chunks, 0L, 1500L)
        val w2 = AudioWindowSlicer.sliceHalfOpen(chunks, 1500L, 3000L)
        val w3 = AudioWindowSlicer.sliceHalfOpen(chunks, 3000L, 4096L)
        assertTrue(w1.isComplete && w2.isComplete && w3.isComplete)
        assertEquals(4096, w1.samples.size + w2.samples.size + w3.samples.size)
        assertEquals(1499f / 100_000f, w1.samples.last(), 1e-6f)
        assertEquals(1500f / 100_000f, w2.samples.first(), 1e-6f)
        assertEquals(2999f / 100_000f, w2.samples.last(), 1e-6f)
        assertEquals(3000f / 100_000f, w3.samples.first(), 1e-6f)
    }

    @Test
    fun `handles very short window and exact language switch boundary without bleed`() {
        // 前 2000 样本标记为 DA (+0.5f)，后 2000 样本标记为 EN (-0.5f)
        val da = FloatArray(2000) { 0.5f }
        val en = FloatArray(2000) { -0.5f }
        val chunks = listOf(
            PcmFrameChunk(0L, da.copyOfRange(0, 1024), 16_000),
            PcmFrameChunk(64_000L, da.copyOfRange(1024, 2000) + en.copyOfRange(0, 48), 16_000),
            PcmFrameChunk(128_000L, en.copyOfRange(48, 1072), 16_000),
            PcmFrameChunk(192_000L, en.copyOfRange(1072, 2000), 16_000)
        )
        val wDa = AudioWindowSlicer.sliceHalfOpen(chunks, 1995L, 2000L) // 5 samples
        val wEn = AudioWindowSlicer.sliceHalfOpen(chunks, 2000L, 2005L) // 5 samples
        assertTrue(wDa.isComplete && wEn.isComplete)
        assertTrue("DA 窗口不得串入 EN 样本", wDa.samples.all { it == 0.5f })
        assertTrue("EN 窗口不得串入 DA 样本", wEn.samples.all { it == -0.5f })
    }

    @Test
    fun `handles silence padding boundaries and EOF truncation`() {
        val chunks = rampChunks(totalSamples = 3000, frameSize = 1024)
        // 越过文件尾：必须标记 incomplete & truncatedAtEof
        val wTail = AudioWindowSlicer.sliceHalfOpen(chunks, 2500L, 3500L)
        assertFalse(wTail.isComplete)
        assertTrue(wTail.truncatedAtEof)
        assertEquals(500, wTail.samples.size)
        assertEquals(2500L, wTail.coveredStartSample)
        assertEquals(3000L, wTail.coveredEndSample)

        // 剥离首尾 AAC priming delay 与 tail padding
        val withPriming = listOf(
            PcmFrameChunk(0L, FloatArray(100) { -1f } + FloatArray(924) { 0.25f }, 16_000),
            PcmFrameChunk(64_000L, FloatArray(1024) { 0.25f }, 16_000)
        )
        val stripped = AudioWindowSlicer.sliceHalfOpen(
            chunks = withPriming,
            targetStartSample = 0L,
            targetEndSample = 1000L,
            encoderDelaySamples = 100,
            encoderPaddingSamples = 50
        )
        assertTrue(stripped.isComplete)
        assertTrue(stripped.samples.all { it == 0.25f })
    }

    @Test
    fun `handles interior frame gap without faking completeness`() {
        val c0 = PcmFrameChunk(0L, FloatArray(1024) { 0.1f }, 16_000)
        val c2 = PcmFrameChunk(128_000L, FloatArray(1024) { 0.2f }, 16_000) // 缺失 pts=64_000 帧
        val w = AudioWindowSlicer.sliceHalfOpen(listOf(c0, c2), 0L, 3072L)
        assertFalse(w.isComplete)
        assertTrue(w.truncatedAtEof)
        assertEquals(1024, w.samples.size)
    }

    @Test
    fun `resamples 48kHz stereo downmix accurately via decodeFileSampleWindowTo16kMono`() {
        val wavFile = File(tempFolder.newFolder("wav_test"), "stereo_48k.wav")
        val srcRate = 48_000
        val channels = 2
        val totalFrames = 48_000 // 1.0 s
        val pcmBytes = ByteArray(totalFrames * channels * 2)
        val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalFrames) {
            val v: Short = if (i < 24_000) 16_384 else (-16_384).toShort()
            bb.putShort(v)
            bb.putShort(v)
        }
        wavFile.writeBytes(buildWavHeader(pcmBytes.size, srcRate, channels, 16) + pcmBytes)

        val w1 = WavAudioLoader.decodeFileSampleWindowTo16kMono(wavFile, 0L, 8_000L)
        val w2 = WavAudioLoader.decodeFileSampleWindowTo16kMono(wavFile, 8_000L, 16_000L)
        assertTrue(w1.isComplete && w2.isComplete)
        assertEquals(8_000, w1.samples.size)
        assertEquals(8_000, w2.samples.size)
        assertTrue(w1.samples.take(7_900).all { it > 0.4f })
        assertTrue(w2.samples.drop(100).all { it < -0.4f })
    }

    @Test
    fun `decodes exact bounded WAV windows via RandomAccessFile and guards Long overflow`() {
        val wavFile = File(tempFolder.newFolder("wav_bounded"), "mono_16k_4s.wav")
        val sampleRate = 16_000
        val totalFrames = sampleRate * 4
        val pcmBytes = ByteArray(totalFrames * 2)
        val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalFrames) {
            val sec = i / sampleRate
            val v: Short = ((sec + 1) * 4_000).toShort()
            bb.putShort(v)
        }
        wavFile.writeBytes(buildWavHeader(pcmBytes.size, sampleRate, 1, 16) + pcmBytes)

        // 读取中间跨秒边界窗口 [1.5s, 2.5s)
        val mid = WavAudioLoader.decodeFileSampleWindowTo16kMono(wavFile, 24_000L, 40_000L)
        assertTrue(mid.isComplete)
        assertFalse(mid.truncatedAtEof)
        assertEquals(16_000, mid.samples.size)
        assertEquals(8_000f / 32_768f, mid.samples.first(), 1e-4f)
        assertEquals(12_000f / 32_768f, mid.samples.last(), 1e-4f)

        // 越过文件尾：精确报告 EOF 截断
        val tail = WavAudioLoader.decodeFileSampleWindowTo16kMono(wavFile, 60_000L, 70_000L)
        assertFalse(tail.isComplete)
        assertTrue(tail.truncatedAtEof)
        assertEquals(4_000, tail.samples.size)

        // Long 超过 Int.MAX_VALUE：安全返回空不完整窗口，不发生溢出或 OOM
        val overflow = WavAudioLoader.decodeFileSampleWindowTo16kMono(wavFile, 0L, Int.MAX_VALUE.toLong() + 1_000L)
        assertFalse(overflow.isComplete)
        assertTrue(overflow.truncatedAtEof)
        assertEquals(0, overflow.samples.size)

        val slicerOverflow = AudioWindowSlicer.sliceHalfOpen(emptyList(), 0L, Int.MAX_VALUE.toLong() + 1_000L)
        assertFalse(slicerOverflow.isComplete)
        assertTrue(slicerOverflow.truncatedAtEof)
        assertEquals(0, slicerOverflow.samples.size)
    }

    private fun buildWavHeader(dataSize: Int, sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val out = ByteArrayOutputStream(44)
        val bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray())
        bb.putInt(36 + dataSize)
        bb.put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray())
        bb.putInt(16)
        bb.putShort(1) // PCM
        bb.putShort(channels.toShort())
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * channels * bitsPerSample / 8)
        bb.putShort((channels * bitsPerSample / 8).toShort())
        bb.putShort(bitsPerSample.toShort())
        bb.put("data".toByteArray())
        bb.putInt(dataSize)
        out.write(bb.array())
        return out.toByteArray()
    }
}
