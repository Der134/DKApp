package com.dkapp.dictionary

import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class DkemHeader(
    val magic: String,
    val version: Int,
    val count: Int,
    val dim: Int,
    val quantType: Int,
    val idsOffset: Int,
    val vecsOffset: Int,
    val modelTag: String,
    val payloadCrc32: Int
)

data class DkemScoredHit(
    val entryId: Long,
    val cosine: Float
)

/**
 * P7 零拷贝内存映射丹麦语 256d 语义向量索引 (`DKEM` v1)：
 * - 64B Little-Endian 头 + `int32[count]` (`entries.id`) + `int8[count * dim]` 对称量化向量；
 * - 全表按需页映射读取（`6.34 MiB` 文件缓存，Java Heap `< 4 KB`），零对象分配维护 Top-K 降序。
 */
class DkemMappedVectorIndex private constructor(
    val header: DkemHeader,
    private val channel: FileChannel,
    private val buffer: MappedByteBuffer
) : Closeable {

    private val closed = AtomicBoolean(false)

    val count: Int get() = header.count
    val dim: Int get() = header.dim

    fun searchTopK(
        queryUnitVec: FloatArray,
        topK: Int = 20,
        minCosine: Float = 0.34f
    ): List<DkemScoredHit> {
        if (closed.get() || queryUnitVec.size < header.dim || topK <= 0 || header.count <= 0) {
            return emptyList()
        }
        val d = header.dim
        val qInt8 = ByteArray(d)
        var qSqSum = 0L
        for (i in 0 until d) {
            val q = (queryUnitVec[i] * 127.0f).coerceIn(-127.0f, 127.0f).roundToInt()
            qInt8[i] = q.toByte()
            qSqSum += (q * q).toLong()
        }
        if (qSqSum <= 0L) return emptyList()
        val qNorm = sqrt(qSqSum.toDouble())

        val k = topK.coerceAtMost(header.count)
        val topIds = LongArray(k)
        val topScores = FloatArray(k) { Float.NEGATIVE_INFINITY }
        var filled = 0

        val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val idsOffset = header.idsOffset
        val vecsOffset = header.vecsOffset
        val rowBytes = ByteArray(d)

        for (rowIdx in 0 until header.count) {
            val vecPos = vecsOffset + rowIdx * d
            dup.position(vecPos)
            dup.get(rowBytes, 0, d)

            var dot = 0
            var dSq = 0
            for (j in 0 until d) {
                val dv = rowBytes[j].toInt()
                val qv = qInt8[j].toInt()
                dot += qv * dv
                dSq += dv * dv
            }
            if (dSq <= 0) continue

            val cosine = (dot.toDouble() / (qNorm * sqrt(dSq.toDouble()))).toFloat()
            if (cosine < minCosine) continue

            if (filled < k || cosine > topScores[filled - 1]) {
                val entryId = dup.getInt(idsOffset + rowIdx * 4).toLong() and 0xFFFF_FFFFL
                var insertAt = if (filled < k) filled else k - 1
                while (insertAt > 0 && cosine > topScores[insertAt - 1]) {
                    topScores[insertAt] = topScores[insertAt - 1]
                    topIds[insertAt] = topIds[insertAt - 1]
                    insertAt--
                }
                topScores[insertAt] = cosine
                topIds[insertAt] = entryId
                if (filled < k) filled++
            }
        }

        if (filled == 0) return emptyList()
        return List(filled) { i -> DkemScoredHit(entryId = topIds[i], cosine = topScores[i]) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Best-effort 主动释放 MappedByteBuffer，避免 Windows/Android 上覆盖或删除 .emb 文件受阻
        runCatching {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val f = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
            val unsafe = f.get(null)
            val invokeCleaner = unsafeClass.getMethod("invokeCleaner", ByteBuffer::class.java)
            invokeCleaner.invoke(unsafe, buffer)
        }
        runCatching { channel.close() }
    }

    companion object {
        private const val HEADER_SIZE = 64
        private const val MAGIC = "DKEM"
        private const val SUPPORTED_VERSION = 1
        private const val SUPPORTED_QUANT_INT8 = 1

        fun open(file: File, verifyCrc32: Boolean = false): DkemMappedVectorIndex {
            require(file.isFile && file.length() >= HEADER_SIZE) {
                "DKEM file missing or too small: ${file.absolutePath}"
            }
            val fileSize = file.length()
            val channel = FileChannel.open(file.toPath(), StandardOpenOption.READ)
            try {
                val map = channel.map(FileChannel.MapMode.READ_ONLY, 0L, fileSize)
                map.order(ByteOrder.LITTLE_ENDIAN)

                val magicBytes = ByteArray(4)
                map.position(0)
                map.get(magicBytes)
                val magic = String(magicBytes, Charsets.US_ASCII)
                require(magic == MAGIC) { "Invalid DKEM magic: $magic" }

                val version = map.getInt(4)
                require(version == SUPPORTED_VERSION) { "Unsupported DKEM version: $version" }

                val count = map.getInt(8)
                val dim = map.getInt(12)
                val quantType = map.getInt(16)
                val idsOffset = map.getInt(20)
                val vecsOffset = map.getInt(24)
                require(count > 0 && dim in 64..4096) { "Invalid DKEM shape: count=$count, dim=$dim" }
                require(quantType == SUPPORTED_QUANT_INT8) { "Unsupported DKEM quantType: $quantType" }
                require(idsOffset >= HEADER_SIZE) { "Invalid idsOffset: $idsOffset" }
                require(vecsOffset.toLong() >= idsOffset.toLong() + count.toLong() * 4L) {
                    "Overlapping DKEM vecsOffset=$vecsOffset for count=$count"
                }
                val requiredBytes = vecsOffset.toLong() + count.toLong() * dim.toLong()
                require(fileSize >= requiredBytes) {
                    "Truncated DKEM file: size=$fileSize < expected=$requiredBytes"
                }

                val tagBytes = ByteArray(32)
                map.position(28)
                map.get(tagBytes)
                val nulIdx = tagBytes.indexOf(0.toByte()).let { if (it >= 0) it else tagBytes.size }
                val modelTag = String(tagBytes, 0, nulIdx, Charsets.UTF_8)
                val expectedCrc32 = map.getInt(60)

                if (verifyCrc32) {
                    val crc = CRC32()
                    val chunk = ByteArray(64 * 1024)
                    val verifyBuf = map.duplicate()
                    verifyBuf.position(idsOffset)
                    var remaining = fileSize - idsOffset.toLong()
                    while (remaining > 0L) {
                        val toRead = remaining.coerceAtMost(chunk.size.toLong()).toInt()
                        verifyBuf.get(chunk, 0, toRead)
                        crc.update(chunk, 0, toRead)
                        remaining -= toRead
                    }
                    val actualCrc32 = crc.value.toInt()
                    require(actualCrc32 == expectedCrc32) {
                        "DKEM CRC32 mismatch: expected=0x%08x, actual=0x%08x".format(expectedCrc32, actualCrc32)
                    }
                }

                return DkemMappedVectorIndex(
                    header = DkemHeader(
                        magic = magic,
                        version = version,
                        count = count,
                        dim = dim,
                        quantType = quantType,
                        idsOffset = idsOffset,
                        vecsOffset = vecsOffset,
                        modelTag = modelTag,
                        payloadCrc32 = expectedCrc32
                    ),
                    channel = channel,
                    buffer = map
                )
            } catch (t: Throwable) {
                runCatching { channel.close() }
                throw t
            }
        }
    }
}
