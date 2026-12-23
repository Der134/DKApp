package com.dkapp.data.repo

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AtomicNoReplacePublisherTest {

    private fun sampleAudioBytes(): ByteArray {
        val sample = listOf(
            File("../feature-benchmark/src/main/assets/benchmark/sample_da_speech.wav"),
            File("feature-benchmark/src/main/assets/benchmark/sample_da_speech.wav")
        ).firstOrNull { it.isFile }
        check(sample != null) { "Missing sample_da_speech.wav" }
        return sample.readBytes()
    }

    @Test
    fun `renameIfAbsent publishes real sample without overwriting existing target`() {
        val dir = Files.createTempDirectory("dkapp_publish_").toFile()
        try {
            val payload = sampleAudioBytes()
            val src = File(dir, "sample.tmp").apply { writeBytes(payload) }
            val dst = File(dir, "recordings/sample.wav")

            assertTrue(DefaultFileOps.renameIfAbsent(src, dst))
            assertFalse(src.exists())
            assertArrayEquals(payload, dst.readBytes())

            val second = File(dir, "second.tmp").apply { writeBytes(payload.copyOf(16)) }
            assertFalse(DefaultFileOps.renameIfAbsent(second, dst))
            assertArrayEquals(payload, dst.readBytes())
            assertTrue(second.exists())

            val emptyDst = File(dir, "recordings/empty.wav").apply { writeBytes(ByteArray(0)) }
            assertFalse(DefaultFileOps.renameIfAbsent(second, emptyDst))
            assertEquals(0L, emptyDst.length())
            assertTrue(second.exists())

            assertFalse(DefaultFileOps.renameIfAbsent(File(dir, "missing.tmp"), File(dir, "recordings/none.wav")))
        } finally {
            dir.deleteRecursively()
        }
    }
}
