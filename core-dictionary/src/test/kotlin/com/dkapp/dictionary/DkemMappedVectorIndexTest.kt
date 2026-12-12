package com.dkapp.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.roundToInt

class DkemMappedVectorIndexTest {

    private fun buildDkemBytes(
        ids: IntArray,
        vectors: Array<FloatArray>,
        dim: Int = 256,
        magic: String = "DKEM"
    ): ByteArray {
        val count = ids.size
        val idsOffset = 64
        val unalignedVecStart = idsOffset + count * 4
        val vecsOffset = ((unalignedVecStart + 63) / 64) * 64
        val totalSize = vecsOffset + count * dim

        val out = ByteArray(totalSize)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        magic.toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        buf.putInt(4, 1) // version
        buf.putInt(8, count)
        buf.putInt(12, dim)
        buf.putInt(16, 1) // quantType = int8 symmetric
        buf.putInt(20, idsOffset)
        buf.putInt(24, vecsOffset)

        val tag = "embeddinggemma-2-270m-q8_0-256d\u0000".toByteArray(Charsets.UTF_8)
        tag.copyInto(out, 28)

        for (i in ids.indices) {
            buf.putInt(idsOffset + i * 4, ids[i])
            val rowOff = vecsOffset + i * dim
            for (d in 0 until dim) {
                val q = (vectors[i][d] * 127f).coerceIn(-127f, 127f).roundToInt().toByte()
                out[rowOff + d] = q
            }
        }

        val crc = CRC32()
        crc.update(out, idsOffset, totalSize - idsOffset)
        buf.putInt(60, crc.value.toInt())
        return out
    }

    @Test
    fun `validates CRC32, discontiguous IDs up to 285583, and ranks topK descending`() {
        val vPant = FloatArray(256).apply { this[0] = 1.0f }
        val vMid = FloatArray(256).apply { this[0] = 0.7f; this[1] = 0.714f }
        val vOrth = FloatArray(256).apply { this[2] = 1.0f }

        val raw = buildDkemBytes(
            ids = intArrayOf(12, 1024, 285573),
            vectors = arrayOf(vOrth, vMid, vPant)
        )
        val f = File.createTempFile("dkem_valid_", ".emb")
        try {
            f.writeBytes(raw)
            DkemMappedVectorIndex.open(f, verifyCrc32 = true).use { idx ->
                assertEquals(3, idx.count)
                assertEquals(256, idx.dim)
                assertEquals("embeddinggemma-2-270m-q8_0-256d", idx.header.modelTag)

                val hits = idx.searchTopK(vPant, topK = 2, minCosine = 0.34f)
                assertEquals(2, hits.size)
                assertEquals(285573L, hits[0].entryId)
                assertEquals(1024L, hits[1].entryId)
                assertTrue(hits[0].cosine > 0.99f)
                assertTrue(hits[1].cosine in 0.65f..0.75f)
            }
        } finally {
            f.delete()
        }
    }

    @Test
    fun `rejects 1-byte corruption when verifyCrc32 is enabled`() {
        val raw = buildDkemBytes(
            ids = intArrayOf(1, 2),
            vectors = arrayOf(
                FloatArray(256).apply { this[0] = 1f },
                FloatArray(256).apply { this[1] = 1f }
            )
        )
        raw[raw.lastIndex] = (raw.last().toInt() xor 0x01).toByte()
        val f = File.createTempFile("dkem_corrupt_", ".emb")
        var failed = false
        try {
            f.writeBytes(raw)
            try {
                DkemMappedVectorIndex.open(f, verifyCrc32 = true)
            } catch (_: IllegalArgumentException) {
                failed = true
            }
        } finally {
            f.delete()
        }
        assertTrue("Expected CRC32 verification failure", failed)
    }

    @Test
    fun `rejects invalid magic header`() {
        val raw = buildDkemBytes(
            ids = intArrayOf(1),
            vectors = arrayOf(FloatArray(256).apply { this[0] = 1f }),
            magic = "BAD!"
        )
        val f = File.createTempFile("dkem_magic_", ".emb")
        var failed = false
        try {
            f.writeBytes(raw)
            try {
                DkemMappedVectorIndex.open(f, verifyCrc32 = false)
            } catch (_: IllegalArgumentException) {
                failed = true
            }
        } finally {
            f.delete()
        }
        assertTrue("Expected invalid magic rejection", failed)
    }
}
