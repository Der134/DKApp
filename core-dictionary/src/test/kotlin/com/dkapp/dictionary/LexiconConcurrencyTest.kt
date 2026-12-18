package com.dkapp.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class LexiconConcurrencyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class ThreadSafeFakeDriver(
        private val schema: String,
        private val word: String
    ) : LexiconSqlDriver {
        @Volatile
        private var open = true
        override fun isOpen(): Boolean = open

        override fun rawQuery(sql: String, args: Array<String>): List<Map<String, Any?>> {
            if (!open) error("queried closed driver!")
            return when {
                sql.contains("FROM meta") -> listOf(mapOf("key" to "schema", "value" to schema))
                sql.contains("FROM form_zipf") -> listOf(mapOf("form" to word, "zipf" to 5.5))
                sql.contains("FROM en_guard") -> listOf(mapOf("word" to word))
                sql.contains("FROM proper_nouns") -> listOf(
                    mapOf("key_lower" to word, "display_name" to word, "zh_exonym" to "词", "use_in_mt_glossary" to 1)
                )
                else -> emptyList()
            }
        }

        override fun close() {
            open = false
        }
    }

    @Test
    fun `DanishOcrAuxLexicon and DanishProperNounSidecar handle concurrent read reload and close safely`() {
        val auxFile = tempFolder.newFile("dk_ocr_aux.db").apply { writeBytes(ByteArray(2048) { 1 }) }
        val coreFile = tempFolder.newFile("dk_proper_nouns_core.db").apply { writeBytes(ByteArray(2048) { 1 }) }

        val aux = DanishOcrAuxLexicon(
            fileProvider = { auxFile },
            driverOpener = { ThreadSafeFakeDriver(DanishOcrAuxLexicon.EXPECTED_SCHEMA, "hej") }
        )
        val pn = DanishProperNounSidecar(
            coreFileProvider = { coreFile },
            driverOpener = { ThreadSafeFakeDriver(DanishProperNounSidecar.EXPECTED_SCHEMA, "københavn") }
        )

        val pool = Executors.newFixedThreadPool(6)
        val errors = AtomicInteger(0)
        val latch = CountDownLatch(6)

        repeat(4) {
            pool.submit {
                try {
                    repeat(80) {
                        aux.findFormZipfSync(setOf("hej"))
                        aux.findEnGuardSync(setOf("hej"))
                        pn.findWhitelistHitsSync(setOf("københavn"))
                        pn.findMtExonymsSync(setOf("københavn"))
                    }
                } catch (_: Throwable) {
                    errors.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }
        }
        repeat(2) {
            pool.submit {
                try {
                    repeat(30) {
                        aux.reload()
                        pn.reload()
                        aux.close()
                        pn.close()
                    }
                } catch (_: Throwable) {
                    errors.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }
        }

        latch.await()
        pool.shutdownNow()
        aux.close()
        pn.close()
        assertEquals("并发读/重载/关闭不得出现异常或读到已关闭句柄", 0, errors.get())
    }

    @Test
    fun `DkemMappedVectorIndex supports idempotent double-close and returns empty after close`() {
        val count = 2
        val dim = 64
        val idsOffset = 64
        val vecsOffset = idsOffset + count * 4
        val total = vecsOffset + count * dim
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("DKEM".toByteArray(Charsets.US_ASCII))
        buf.putInt(1) // version
        buf.putInt(count)
        buf.putInt(dim)
        buf.putInt(1) // int8 quant
        buf.putInt(idsOffset)
        buf.putInt(vecsOffset)
        // modelTag (32B) + crc32 (4B) at offset 28..64
        buf.putInt(idsOffset, 100)
        buf.putInt(idsOffset + 4, 101)
        for (i in 0 until dim) buf.put(vecsOffset + i, 100)

        val f: File = tempFolder.newFile("test.emb").apply { writeBytes(buf.array()) }
        val idx = DkemMappedVectorIndex.open(f, verifyCrc32 = false)
        val q = FloatArray(dim) { 1f }
        assertTrue(idx.searchTopK(q, topK = 2, minCosine = 0.1f).isNotEmpty())
        idx.close()
        idx.close() // 幂等
        assertTrue(idx.searchTopK(q, topK = 2, minCosine = 0.1f).isEmpty())
    }
}
