package com.dkapp.audio

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.CRC32

data class PcmJournalMetadata(
    val segmentIndex: Int,
    val startSample: Long,
    val totalValidSamples: Long,
    val sampleRate: Int,
    val chunkCount: Int,
    val hasTrailingJunk: Boolean
) {
    val endSample: Long get() = startSample + totalValidSamples
}

data class PcmJournalPrefix(
    val segmentIndex: Int,
    val startSample: Long,
    val totalValidSamples: Long,
    val pcm16Bytes: ByteArray,
    val sampleRate: Int,
    val chunkCount: Int,
    val hasTrailingJunk: Boolean
) {
    val endSample: Long get() = startSample + totalValidSamples
}

/**
 * 活动分段私有追加 PCM16 临时日志（仅用于进程强停后未封口活动段的精确连续前缀重建）：
 * - 延迟到首个非空分块时创建并写入头（确保 `startSample` 为真实起点）；
 * - 仅写入 OS 页缓存，不逐帧 fsync，不阻塞实时采集/编码线程；
 * - 仅供 `sessions/<sid>/segments/` 内部使用，绝不进入常规导出 ZIP；
 * - 每块带顺序偏移量与 CRC-32 校验，恢复时仅接受头部合法且偏移严格连续的已校验前缀。
 */
class SegmentPcmJournalWriter(
    val file: File,
    private val segmentIndex: Int,
    private val sampleRate: Int = M4aTimingTrailer.EXPECTED_SAMPLE_RATE,
    private val sessionId: String? = null
) : Closeable {
    private var channel: FileChannel? = null
    private var ownsFile: Boolean = false
    private var expectedStartSample: Long = -1L
    private var writtenSamples: Long = 0L
    private var closed = false
    private var failed = false

    fun appendFloatSamples(startSample: Long, samples: FloatArray): Boolean {
        if (closed || failed || samples.isEmpty()) return false
        if (segmentIndex < 0 || startSample < 0L || sampleRate <= 0) {
            failed = true
            closeQuietly()
            return false
        }
        val nameMatch = SegmentPcmJournal.JOURNAL_FILE_NAME_REGEX.matchEntire(file.name)
        val nameIdx = nameMatch?.groupValues?.getOrNull(1)?.let(SegmentPcmJournal::parseCanonicalSegmentIndex)
        if (nameIdx != segmentIndex) {
            failed = true
            closeQuietly()
            return false
        }
        val count = samples.size
        if (channel != null) {
            if (expectedStartSample < 0L ||
                writtenSamples > Long.MAX_VALUE - expectedStartSample ||
                startSample != expectedStartSample + writtenSamples
            ) {
                // 后续分块起点非连续：立即中止并保留此前已写入的连续有效前缀
                failed = true
                closeQuietly()
                return false
            }
        }
        if (count > SegmentPcmJournal.MAX_SAMPLES_PER_CHUNK ||
            writtenSamples > SegmentPcmJournal.MAX_TOTAL_SAMPLES - count.toLong() ||
            startSample > Long.MAX_VALUE - count.toLong()
        ) {
            failed = true
            closeQuietly()
            return false
        }
        return try {
            val ch = channel ?: openWithHeader(startSample)
            val payloadBytes = count * 2
            val recordSize = SegmentPcmJournal.CHUNK_HEADER_BYTES + payloadBytes + 4
            val record = ByteArray(recordSize)
            val bb = ByteBuffer.wrap(record).order(ByteOrder.BIG_ENDIAN)
            bb.putInt(SegmentPcmJournal.CHUNK_MAGIC)
            bb.putInt(count)
            bb.putLong(writtenSamples)
            bb.putInt(payloadBytes)
            // PCM16 载荷保持与 M4aMediaCodecEncoder.writeFloatSamples 完全一致的小端字节序与量化规则
            bb.order(ByteOrder.LITTLE_ENDIAN)
            for (f in samples) {
                val s = (f.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                bb.putShort(s)
            }
            bb.order(ByteOrder.BIG_ENDIAN)
            val crc = SegmentPcmJournal.computeCrc32(record, 0, SegmentPcmJournal.CHUNK_HEADER_BYTES + payloadBytes)
            bb.putInt(crc)
            writeFully(ch, record)
            writtenSamples += count.toLong()
            true
        } catch (_: Throwable) {
            failed = true
            closeQuietly()
            false
        }
    }

    fun getWrittenSamples(): Long = writtenSamples

    fun ownsCreatedFile(): Boolean = ownsFile

    fun hasOpenedFile(): Boolean = ownsFile

    override fun close() {
        closed = true
        closeQuietly()
    }

    private fun openWithHeader(startSample: Long): FileChannel {
        val parent = file.parentFile ?: throw IllegalStateException("PCM 日志缺少父目录")
        if (Files.isSymbolicLink(parent.toPath())) {
            throw IllegalStateException("PCM 日志父目录为符号链接，拒绝写入")
        }
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IllegalStateException("无法创建 PCM 日志目录")
        }
        if (Files.isSymbolicLink(parent.toPath())) {
            throw IllegalStateException("PCM 日志父目录为符号链接，拒绝写入")
        }
        if (parent.name == "segments") {
            val sessionDir = parent.parentFile ?: throw IllegalStateException("PCM 日志缺少会话目录")
            if (Files.isSymbolicLink(sessionDir.toPath())) {
                throw IllegalStateException("PCM 日志会话目录为符号链接，拒绝写入")
            }
        }
        val sessionScope = SegmentPcmJournal.resolveSessionScope(file, sessionId)
            ?: throw IllegalStateException("PCM 日志无法确定合法所属会话")
        val header = ByteArray(SegmentPcmJournal.HEADER_BYTES)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        bb.put(SegmentPcmJournal.HEADER_MAGIC)
        bb.putInt(SegmentPcmJournal.VERSION)
        bb.putInt(sampleRate)
        bb.putInt(segmentIndex)
        bb.putLong(startSample)
        val crc = SegmentPcmJournal.computeHeaderCrc32(header, sessionScope)
        bb.putInt(crc)
        // CREATE_NEW 原子拒绝覆盖既有文件或符号链接（含悬空符号链接）
        val ch = FileChannel.open(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        ownsFile = true
        expectedStartSample = startSample
        channel = ch
        try {
            writeFully(ch, header)
        } catch (t: Throwable) {
            closeQuietly()
            throw t
        }
        return ch
    }

    private fun writeFully(ch: FileChannel, bytes: ByteArray) {
        val buf = ByteBuffer.wrap(bytes)
        while (buf.hasRemaining()) {
            ch.write(buf)
        }
    }

    private fun closeQuietly() {
        val ch = channel
        channel = null
        if (ch != null) {
            runCatching { ch.close() }
        }
    }
}

object SegmentPcmJournal {
    const val VERSION = 2
    const val HEADER_BYTES = 32
    const val HEADER_CRC_OFFSET = 28
    const val CHUNK_HEADER_BYTES = 20
    const val CHUNK_MAGIC = 0x43484E4B // "CHNK"
    const val MAX_JOURNAL_BYTES = 4L * 1024L * 1024L
    const val MAX_SAMPLES_PER_CHUNK = 16_000 * 60
    const val MAX_TOTAL_SAMPLES = 16_000L * 60L

    val JOURNAL_FILE_NAME_REGEX = Regex("""^seg_([0-9]{6,})\.pcm\.wal$""")
    internal val HEADER_MAGIC = byteArrayOf(
        'D'.code.toByte(), 'K'.code.toByte(), 'P'.code.toByte(), 'C'.code.toByte(),
        'M'.code.toByte(), 'W'.code.toByte(), 'L'.code.toByte(), '1'.code.toByte()
    )

    /**
     * 校验分段编号符合 `seg_%06d` 规范格式：拒绝 `0000001` 等前导零别名及超 Int 溢出绕限，兼容历史合法 >=6 位编号。
     */
    fun parseCanonicalSegmentIndex(digits: String): Int? {
        if (digits.length < 6) return null
        if (digits.length > 6 && digits[0] == '0') return null
        val idx = digits.toIntOrNull() ?: return null
        return idx.takeIf { it >= 0 }
    }

    private fun isSafeScopeToken(token: String?): Boolean =
        !token.isNullOrBlank() &&
            token != "." &&
            token != ".." &&
            !token.contains('/') &&
            !token.contains('\\') &&
            !token.contains("..") &&
            !token.contains('\u0000')

    internal fun resolveSessionScope(file: File, explicitSessionId: String? = null): String? {
        if (explicitSessionId != null) {
            return explicitSessionId.takeIf(::isSafeScopeToken)
        }
        val parent = file.parentFile ?: return null
        val candidate = if (parent.name == "segments") {
            parent.parentFile?.name
        } else {
            parent.name
        }
        return candidate?.takeIf(::isSafeScopeToken)
    }

    fun journalFileName(segmentFileName: String): String {
        val stem = segmentFileName.removeSuffix(".m4a")
        return "$stem.pcm.wal"
    }

    internal fun computeCrc32(bytes: ByteArray, offset: Int, length: Int): Int {
        val crc = CRC32()
        crc.update(bytes, offset, length)
        return crc.value.toInt()
    }

    internal fun computeHeaderCrc32(header: ByteArray, sessionScope: String): Int {
        val crc = CRC32()
        crc.update(header, 0, HEADER_CRC_OFFSET)
        val scopeBytes = sessionScope.toByteArray(Charsets.UTF_8)
        val lenBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(scopeBytes.size).array()
        crc.update(lenBytes)
        crc.update(scopeBytes)
        return crc.value.toInt()
    }

    /**
     * 轻量扫描并校验连续有效前缀元数据（使用固定 64 KB 流式缓冲，不在内存累存全量 PCM）。
     */
    fun readMetadata(
        file: File,
        expectedSegmentIndex: Int? = null,
        expectedSampleRate: Int = M4aTimingTrailer.EXPECTED_SAMPLE_RATE,
        expectedSessionId: String? = null
    ): PcmJournalMetadata? =
        scanJournal(file, expectedSegmentIndex, expectedSampleRate, expectedSessionId, collectPcm = false)?.first

    /**
     * 严格读取并校验连续有效 PCM16 前缀；遇损坏/截断/越界/符号链接/异会话/超大文件立即停止或返回 null，绝不臆造数据。
     */
    fun readValidPrefix(
        file: File,
        expectedSegmentIndex: Int? = null,
        expectedSampleRate: Int = M4aTimingTrailer.EXPECTED_SAMPLE_RATE,
        expectedSessionId: String? = null
    ): PcmJournalPrefix? {
        val res = scanJournal(file, expectedSegmentIndex, expectedSampleRate, expectedSessionId, collectPcm = true) ?: return null
        val meta = res.first
        val pcm = res.second ?: return null
        return PcmJournalPrefix(
            segmentIndex = meta.segmentIndex,
            startSample = meta.startSample,
            totalValidSamples = meta.totalValidSamples,
            pcm16Bytes = pcm,
            sampleRate = meta.sampleRate,
            chunkCount = meta.chunkCount,
            hasTrailingJunk = meta.hasTrailingJunk
        )
    }

    private fun scanJournal(
        file: File,
        expectedSegmentIndex: Int?,
        expectedSampleRate: Int,
        expectedSessionId: String?,
        collectPcm: Boolean
    ): Pair<PcmJournalMetadata, ByteArray?>? {
        val nameMatch = JOURNAL_FILE_NAME_REGEX.matchEntire(file.name) ?: return null
        val nameSegIdx = nameMatch.groupValues.getOrNull(1)?.let(::parseCanonicalSegmentIndex) ?: return null
        if (expectedSegmentIndex != null && nameSegIdx != expectedSegmentIndex) return null
        val parent = file.parentFile ?: return null
        if (runCatching { Files.isSymbolicLink(parent.toPath()) }.getOrDefault(true)) return null
        if (parent.name == "segments") {
            val sessionDir = parent.parentFile ?: return null
            if (runCatching { Files.isSymbolicLink(sessionDir.toPath()) }.getOrDefault(true)) return null
        }
        val sessionScope = resolveSessionScope(file, expectedSessionId) ?: return null

        val attrs = runCatching {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return null
        if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.isOther) return null
        val fileLen = attrs.size()
        if (fileLen <= HEADER_BYTES.toLong() || fileLen > MAX_JOURNAL_BYTES) return null

        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val actualLen = raf.length()
                if (actualLen <= HEADER_BYTES.toLong() || actualLen > MAX_JOURNAL_BYTES) return@use null

                val header = ByteArray(HEADER_BYTES)
                raf.readFully(header)
                val hbb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
                val magic = ByteArray(8).also { hbb.get(it) }
                if (!magic.contentEquals(HEADER_MAGIC)) return@use null
                val version = hbb.int
                val sampleRate = hbb.int
                val segIdx = hbb.int
                val startSample = hbb.long
                val storedHeaderCrc = hbb.int

                if (version != VERSION) return@use null
                if (sampleRate != expectedSampleRate || sampleRate <= 0) return@use null
                if (segIdx != nameSegIdx || segIdx < 0) return@use null
                if (startSample < 0L) return@use null
                if (storedHeaderCrc != computeHeaderCrc32(header, sessionScope)) return@use null

                val pcmOut = if (collectPcm) ByteArrayOutputStream() else null
                val chunkHdr = ByteArray(CHUNK_HEADER_BYTES)
                val cbb = ByteBuffer.wrap(chunkHdr).order(ByteOrder.BIG_ENDIAN)
                val scratch = ByteArray(64 * 1024)
                var pos = HEADER_BYTES.toLong()
                var totalValidSamples = 0L
                var chunkCount = 0

                while (pos + CHUNK_HEADER_BYTES.toLong() + 4L <= actualLen) {
                    raf.seek(pos)
                    raf.readFully(chunkHdr)
                    val recMagic = cbb.getInt(0)
                    val sampleCount = cbb.getInt(4)
                    val offsetSamples = cbb.getLong(8)
                    val payloadBytes = cbb.getInt(16)

                    if (recMagic != CHUNK_MAGIC) break
                    if (sampleCount <= 0 || sampleCount > MAX_SAMPLES_PER_CHUNK) break
                    if (payloadBytes != sampleCount * 2) break
                    if (offsetSamples != totalValidSamples) break
                    if (totalValidSamples > MAX_TOTAL_SAMPLES - sampleCount.toLong()) break
                    if (startSample > Long.MAX_VALUE - (totalValidSamples + sampleCount.toLong())) break

                    val recordLen = CHUNK_HEADER_BYTES.toLong() + payloadBytes.toLong() + 4L
                    if (recordLen > actualLen - pos) break

                    val crc = CRC32()
                    crc.update(chunkHdr, 0, CHUNK_HEADER_BYTES)
                    var remaining = payloadBytes
                    val chunkBuf = if (collectPcm) ByteArray(payloadBytes) else null
                    var chunkOff = 0
                    while (remaining > 0) {
                        val toRead = minOf(remaining, scratch.size)
                        raf.readFully(scratch, 0, toRead)
                        crc.update(scratch, 0, toRead)
                        if (chunkBuf != null) {
                            scratch.copyInto(chunkBuf, destinationOffset = chunkOff, startIndex = 0, endIndex = toRead)
                            chunkOff += toRead
                        }
                        remaining -= toRead
                    }
                    val storedRecCrc = raf.readInt()
                    if (crc.value.toInt() != storedRecCrc) break

                    if (pcmOut != null && chunkBuf != null) {
                        pcmOut.write(chunkBuf)
                    }
                    totalValidSamples += sampleCount.toLong()
                    chunkCount++
                    pos += recordLen
                }

                if (totalValidSamples <= 0L || chunkCount <= 0) return@use null
                val meta = PcmJournalMetadata(
                    segmentIndex = segIdx,
                    startSample = startSample,
                    totalValidSamples = totalValidSamples,
                    sampleRate = sampleRate,
                    chunkCount = chunkCount,
                    hasTrailingJunk = (pos < actualLen)
                )
                meta to pcmOut?.toByteArray()
            }
        }.getOrNull()
    }
}
