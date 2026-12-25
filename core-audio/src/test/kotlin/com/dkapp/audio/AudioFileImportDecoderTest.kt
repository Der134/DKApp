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
import kotlin.math.PI
import kotlin.math.sin

class AudioFileImportDecoderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `extensionForMime accepts supported audio formats and rejects non audio`() {
        assertEquals("wav", AudioFileImportDecoder.extensionForMime("audio/wav", "meeting.wav"))
        assertEquals("m4a", AudioFileImportDecoder.extensionForMime("audio/mp4", "call.m4a"))
        assertEquals("mp3", AudioFileImportDecoder.extensionForMime("audio/mpeg", null))
        assertEquals("ogg", AudioFileImportDecoder.extensionForMime("audio/ogg", null))
        assertTrue(AudioFileImportDecoder.isSupportedAudioName("notes.M4A"))
        assertFalse(AudioFileImportDecoder.isSupportedAudioName("document.pdf"))

        var rejected = false
        try {
            AudioFileImportDecoder.extensionForMime("application/pdf", "notes.pdf")
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun `copyAndDecodeLocalFile copies wav atomically, computes sha256, and resamples 24kHz stereo`() {
        val srcWav = buildSineWavFile(
            file = tempFolder.newFile("sample_24k_stereo.wav"),
            sampleRate = 24_000,
            channels = 2,
            durationSec = 1.0f
        )
        val destDir = tempFolder.newFolder("session_recordings")
        val asset = AudioFileImportDecoder.copyAndDecodeLocalFile(
            sourceFile = srcWav,
            destDir = destDir,
            sessionId = "imp_test_01"
        )

        assertTrue(asset.file.isFile)
        assertEquals("imported_imp_test_01.wav", asset.file.name)
        assertEquals(64, asset.sha256Hex.length)
        assertEquals(AudioFileImportDecoder.sha256Hex(srcWav), asset.sha256Hex)
        assertEquals(16_000, asset.decodedAudio.sampleRate)
        assertTrue(asset.decodedAudio.samples.size in 15_990..16_010)
        assertTrue(asset.decodedAudio.durationMs in 990L..1_010L)
    }

    @Test
    fun `sliceSlowReplayWindow returns trailing 8s slice clamped to file bounds`() {
        val sr = 16_000
        val samples = FloatArray(sr * 12) { it.toFloat() }
        val midSlice = AudioFileImportDecoder.sliceSlowReplayWindow(samples, anchorMs = 10_000L, windowMs = 8_000L, sampleRate = sr)
        assertEquals(8 * sr, midSlice.size)
        assertEquals(2f * sr, midSlice.first(), 0.001f)
        assertEquals(10f * sr - 1f, midSlice.last(), 0.001f)

        val earlySlice = AudioFileImportDecoder.sliceSlowReplayWindow(samples, anchorMs = 3_000L, windowMs = 8_000L, sampleRate = sr)
        assertEquals(8 * sr, earlySlice.size)
        assertEquals(0f, earlySlice.first(), 0.001f)

        val shortFile = FloatArray(sr * 2) { it.toFloat() }
        val shortSlice = AudioFileImportDecoder.sliceSlowReplayWindow(shortFile, anchorMs = 2_000L, windowMs = 8_000L, sampleRate = sr)
        assertEquals(2 * sr, shortSlice.size)
    }

    @Test
    fun `rejects empty file and path traversal session ids`() {
        val empty = tempFolder.newFile("empty.wav")
        val destDir = tempFolder.newFolder("dest")
        var threwEmpty = false
        try {
            AudioFileImportDecoder.copyAndDecodeLocalFile(empty, destDir, "ok_id")
        } catch (_: IllegalArgumentException) {
            threwEmpty = true
        }
        assertTrue(threwEmpty)

        var threwTraversal = false
        try {
            AudioFileImportDecoder.sanitizeSessionToken("../escape")
        } catch (_: IllegalArgumentException) {
            threwTraversal = true
        }
        assertTrue(threwTraversal)
    }

    private fun buildSineWavFile(file: File, sampleRate: Int, channels: Int, durationSec: Float): File {
        val totalFrames = (sampleRate * durationSec).toInt()
        val dataBytes = totalFrames * channels * 2
        val baos = ByteArrayOutputStream(44 + dataBytes)
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray())
        hdr.putInt(36 + dataBytes)
        hdr.put("WAVE".toByteArray())
        hdr.put("fmt ".toByteArray())
        hdr.putInt(16)
        hdr.putShort(1) // PCM
        hdr.putShort(channels.toShort())
        hdr.putInt(sampleRate)
        hdr.putInt(sampleRate * channels * 2)
        hdr.putShort((channels * 2).toShort())
        hdr.putShort(16)
        hdr.put("data".toByteArray())
        hdr.putInt(dataBytes)
        baos.write(hdr.array())

        val pcm = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalFrames) {
            val sample = (sin(2.0 * PI * 440.0 * i / sampleRate) * 16_000.0).toInt().toShort()
            for (c in 0 until channels) {
                pcm.putShort(sample)
            }
        }
        baos.write(pcm.array())
        file.writeBytes(baos.toByteArray())
        return file
    }
}
