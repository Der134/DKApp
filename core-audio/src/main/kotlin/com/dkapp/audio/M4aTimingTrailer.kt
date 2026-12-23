package com.dkapp.audio

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.CRC32
import kotlin.math.roundToLong

data class EncoderTimingLayout(
    val primingSamples: Int,
    val tailPaddingSamples: Int
)

data class MediaWindowPlan(
    val skipDecodeEmpty: Boolean = false,
    val mediaStartSample: Long = 0L,
    val mediaEndSample: Long = 0L,
    val slicerEncoderDelay: Int = 0,
    val slicerEncoderPadding: Int = 0,
    val totalSourceFrames: Long? = null,
    val logicalOffsetSamples: Long = 0L,
    val logicalValidEndSample: Long? = null,
    val appliedTrailer: Boolean = false
)

/**
 * 固定长度（80 字节）自描述 ISO BMFF 顶层 `uuid` 尾 box，用于描述本工程 M4aMediaCodecEncoder
 * 封口的 16 kHz 单声道 AAC-LC 文件的真实有效样本数、实测编码布局前导/帧尾填充与可选原段区间。
 *
 * 布局（big-endian，总计 80 字节）：
 * - [0..3]   boxSize = 80
 * - [4..7]   boxType = "uuid"
 * - [8..23]  UUID (16 bytes)
 * - [24..27] magic = "DKTM"
 * - [28..31] version = 1
 * - [32..35] sampleRate (Hz, 仅接受 16000)
 * - [36..39] flags (bit0=segmentRange, bit1=mainFile, bit2=layoutVerified, bit3=segmentIndex)
 * - [40..47] validSampleCount (logical PCM samples, > 0)
 * - [48..51] primingSamples (>= 0)
 * - [52..55] tailPaddingSamples (>= 0)
 * - [56..59] encodedPacketCount (> 0)
 * - [60..63] segmentIndex (-1 if absent)
 * - [64..71] segmentStartSample (-1L if absent)
 * - [72..75] totalBoxSize = 80
 * - [76..79] crc32 over bytes [0..75]
 */
data class M4aTimingTrailer(
    val version: Int = VERSION,
    val sampleRate: Int,
    val validSampleCount: Long,
    val primingSamples: Int,
    val tailPaddingSamples: Int,
    val encodedPacketCount: Int,
    val segmentIndex: Int? = null,
    val segmentStartSample: Long? = null,
    val isMainFile: Boolean = false,
    val layoutVerified: Boolean = true
) {
    val logicalDurationMs: Long
        get() = if (sampleRate > 0 && validSampleCount > 0L) {
            (validSampleCount * 1_000L) / sampleRate.toLong()
        } else {
            0L
        }

    val segmentEndSample: Long?
        get() = segmentStartSample?.let { start ->
            if (start >= 0L && validSampleCount > 0L && start <= Long.MAX_VALUE - validSampleCount) {
                start + validSampleCount
            } else {
                null
            }
        }

    fun hasExactSegmentRange(): Boolean =
        segmentStartSample != null && segmentStartSample >= 0L && validSampleCount > 0L

    fun encode(): ByteArray {
        require(version == VERSION) { "Unsupported trailer version: $version" }
        require(sampleRate == EXPECTED_SAMPLE_RATE) { "Unsupported sampleRate: $sampleRate" }
        require(validSampleCount > 0L) { "validSampleCount must be > 0" }
        require(primingSamples in 0..MAX_PRIMING_SAMPLES) { "Invalid primingSamples: $primingSamples" }
        require(tailPaddingSamples in 0..MAX_TAIL_PADDING_SAMPLES) { "Invalid tailPaddingSamples: $tailPaddingSamples" }
        require(encodedPacketCount > 0) { "encodedPacketCount must be > 0" }
        require(layoutVerified) { "Refusing to encode unverified layout trailer" }
        require(isEquationValid(validSampleCount, primingSamples, tailPaddingSamples, encodedPacketCount)) {
            "Trailer sample equation mismatch"
        }
        require(!(isMainFile && (segmentIndex != null || segmentStartSample != null))) {
            "Main file trailer must not carry segment metadata"
        }
        if (segmentIndex != null) require(segmentIndex >= 0) { "segmentIndex must be >= 0" }
        if (segmentStartSample != null) require(segmentStartSample >= 0L) { "segmentStartSample must be >= 0" }

        var flags = FLAG_LAYOUT_VERIFIED
        if (segmentStartSample != null) flags = flags or FLAG_HAS_SEGMENT_RANGE
        if (isMainFile) flags = flags or FLAG_IS_MAIN_FILE
        if (segmentIndex != null) flags = flags or FLAG_HAS_SEGMENT_INDEX

        val bytes = ByteArray(BOX_SIZE)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(BOX_SIZE)
        bb.put(BOX_TYPE_UUID)
        bb.put(TRAILER_UUID)
        bb.put(MAGIC)
        bb.putInt(version)
        bb.putInt(sampleRate)
        bb.putInt(flags)
        bb.putLong(validSampleCount)
        bb.putInt(primingSamples)
        bb.putInt(tailPaddingSamples)
        bb.putInt(encodedPacketCount)
        bb.putInt(segmentIndex ?: -1)
        bb.putLong(segmentStartSample ?: -1L)
        bb.putInt(BOX_SIZE)
        val crc = computeCrc32(bytes, 0, CRC_OFFSET)
        bb.putInt(crc)
        return bytes
    }

    companion object {
        const val VERSION = 1
        const val BOX_SIZE = 80
        const val EXPECTED_SAMPLE_RATE = 16_000
        const val AAC_LC_FRAME_SAMPLES = 1024L
        const val AAC_OBJECT_LC = 2
        const val VERIFIED_AAC_LC_PRIMING_SAMPLES = 2048
        const val VERIFIED_AAC_LC_EXTRA_PACKETS = 2L
        const val VERIFIED_ENCODER_NAME_C2_AAC = "c2.android.aac.encoder"
        const val MAX_PRIMING_SAMPLES = 16_000
        const val MAX_TAIL_PADDING_SAMPLES = 16_000

        private const val CRC_OFFSET = 76
        private const val MAX_TOP_LEVEL_BOXES = 128

        private const val FLAG_HAS_SEGMENT_RANGE = 1 shl 0
        private const val FLAG_IS_MAIN_FILE = 1 shl 1
        private const val FLAG_LAYOUT_VERIFIED = 1 shl 2
        private const val FLAG_HAS_SEGMENT_INDEX = 1 shl 3
        private const val KNOWN_FLAGS =
            FLAG_HAS_SEGMENT_RANGE or FLAG_IS_MAIN_FILE or FLAG_LAYOUT_VERIFIED or FLAG_HAS_SEGMENT_INDEX

        private val BOX_TYPE_UUID = byteArrayOf('u'.code.toByte(), 'u'.code.toByte(), 'i'.code.toByte(), 'd'.code.toByte())
        private val BOX_TYPE_FTYP = byteArrayOf('f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
        private val MAGIC = byteArrayOf('D'.code.toByte(), 'K'.code.toByte(), 'T'.code.toByte(), 'M'.code.toByte())
        private val TRAILER_UUID = byteArrayOf(
            0x44, 0x4B, 0x41, 0x50,
            0x50, 0x2D, 0x54, 0x49,
            0x4D, 0x45, 0x2D, 0x56,
            0x31, 0x00, 0xA4.toByte(), 0xC1.toByte()
        )

        private fun computeCrc32(bytes: ByteArray, offset: Int, length: Int): Int {
            val crc = CRC32()
            crc.update(bytes, offset, length)
            return crc.value.toInt()
        }

        private fun isEquationValid(
            validSampleCount: Long,
            primingSamples: Int,
            tailPaddingSamples: Int,
            encodedPacketCount: Int
        ): Boolean {
            if (validSampleCount <= 0L || primingSamples < 0 || tailPaddingSamples < 0 || encodedPacketCount <= 0) {
                return false
            }
            val encodedSamples = encodedPacketCount.toLong() * AAC_LC_FRAME_SAMPLES
            val padSum = primingSamples.toLong() + tailPaddingSamples.toLong()
            if (padSum > encodedSamples) return false
            return validSampleCount == encodedSamples - padSum
        }

        /**
         * 仅在编码器参数、轨道格式及实测包数完全匹配已知布局时返回前导/尾填充；
         * 对未知布局、矛盾元数据或奇数 PCM 字节返回 null，绝不无条件写 128ms。
         */
        fun resolveEncoderLayout(
            inputSampleRate: Int,
            outputMime: String?,
            outputSampleRate: Int,
            outputChannelCount: Int,
            outputAacProfile: Int?,
            outputEncoderDelay: Int?,
            outputEncoderPadding: Int?,
            validSampleCount: Long,
            encodedPacketCount: Long,
            hasOddPcmBytes: Boolean = false,
            encoderName: String? = null
        ): EncoderTimingLayout? {
            if (hasOddPcmBytes) return null
            if (inputSampleRate != EXPECTED_SAMPLE_RATE || outputSampleRate != EXPECTED_SAMPLE_RATE) return null
            if (outputChannelCount != 1) return null
            if (outputMime != "audio/mp4a-latm") return null
            if (outputAacProfile != AAC_OBJECT_LC) return null
            if (validSampleCount <= 0L || encodedPacketCount <= 0L || encodedPacketCount > Int.MAX_VALUE.toLong()) return null
            if (outputEncoderDelay != null && outputEncoderDelay < 0) return null
            if (outputEncoderPadding != null && outputEncoderPadding < 0) return null

            val frames = (validSampleCount + (AAC_LC_FRAME_SAMPLES - 1L)) / AAC_LC_FRAME_SAMPLES
            if (encodedPacketCount > Long.MAX_VALUE / AAC_LC_FRAME_SAMPLES) return null
            val encodedSamples = encodedPacketCount * AAC_LC_FRAME_SAMPLES

            if (outputEncoderDelay != null && outputEncoderDelay > 0) {
                if (outputEncoderDelay > MAX_PRIMING_SAMPLES) return null
                val expectedMin = validSampleCount + outputEncoderDelay.toLong()
                if (expectedMin > encodedSamples) return null
                val tail = encodedSamples - expectedMin
                if (tail > MAX_TAIL_PADDING_SAMPLES.toLong()) return null
                if (outputEncoderPadding != null && outputEncoderPadding >= 0) {
                    if (tail != outputEncoderPadding.toLong()) return null
                } else if (tail >= AAC_LC_FRAME_SAMPLES) {
                    return null
                }
                return EncoderTimingLayout(outputEncoderDelay, tail.toInt())
            }

            if (outputEncoderDelay == 0 && outputEncoderPadding != null && outputEncoderPadding >= 0) {
                if (outputEncoderPadding > MAX_TAIL_PADDING_SAMPLES) return null
                if (validSampleCount + outputEncoderPadding.toLong() == encodedSamples) {
                    return EncoderTimingLayout(0, outputEncoderPadding)
                }
                return null
            }

            // 仅凭包数数学上不足以证明前导；无显式 encoder-delay 时仅允许实测编码器 c2.android.aac.encoder
            // 且无延迟/填充矛盾、实际包数严格等于 ceil(n/1024)+2 时记录 2048 前导 + 帧尾填充。
            if (outputEncoderDelay == null &&
                encoderName == VERIFIED_ENCODER_NAME_C2_AAC &&
                encodedPacketCount == frames + VERIFIED_AAC_LC_EXTRA_PACKETS
            ) {
                val tail = frames * AAC_LC_FRAME_SAMPLES - validSampleCount
                if (tail !in 0L until AAC_LC_FRAME_SAMPLES) return null
                if (outputEncoderPadding != null && outputEncoderPadding >= 0 && outputEncoderPadding.toLong() != tail) {
                    return null
                }
                return EncoderTimingLayout(VERIFIED_AAC_LC_PRIMING_SAMPLES, tail.toInt())
            }

            return null
        }

        fun decode(bytes: ByteArray): M4aTimingTrailer? {
            if (bytes.size != BOX_SIZE) return null
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            val boxSize = bb.int
            if (boxSize != BOX_SIZE) return null
            val boxType = ByteArray(4).also { bb.get(it) }
            if (!boxType.contentEquals(BOX_TYPE_UUID)) return null
            val uuid = ByteArray(16).also { bb.get(it) }
            if (!uuid.contentEquals(TRAILER_UUID)) return null
            val magic = ByteArray(4).also { bb.get(it) }
            if (!magic.contentEquals(MAGIC)) return null
            val version = bb.int
            if (version != VERSION) return null
            val sampleRate = bb.int
            if (sampleRate != EXPECTED_SAMPLE_RATE) return null
            val flags = bb.int
            if ((flags and FLAG_LAYOUT_VERIFIED) == 0) return null
            if ((flags and KNOWN_FLAGS.inv()) != 0) return null
            val validSampleCount = bb.long
            val primingSamples = bb.int
            val tailPaddingSamples = bb.int
            val encodedPacketCount = bb.int
            val rawSegIndex = bb.int
            val rawSegStart = bb.long
            val totalBoxSize = bb.int
            val storedCrc = bb.int

            if (totalBoxSize != BOX_SIZE) return null
            if (storedCrc != computeCrc32(bytes, 0, CRC_OFFSET)) return null
            if (primingSamples !in 0..MAX_PRIMING_SAMPLES) return null
            if (tailPaddingSamples !in 0..MAX_TAIL_PADDING_SAMPLES) return null
            if (!isEquationValid(validSampleCount, primingSamples, tailPaddingSamples, encodedPacketCount)) return null

            val hasSegIdx = (flags and FLAG_HAS_SEGMENT_INDEX) != 0
            val hasSegRange = (flags and FLAG_HAS_SEGMENT_RANGE) != 0
            val isMain = (flags and FLAG_IS_MAIN_FILE) != 0
            if (isMain && (hasSegIdx || hasSegRange)) return null

            val segIdx = if (hasSegIdx) {
                if (rawSegIndex < 0) return null
                rawSegIndex
            } else {
                if (rawSegIndex != -1) return null
                null
            }
            val segStart = if (hasSegRange) {
                if (rawSegStart < 0L) return null
                rawSegStart
            } else {
                if (rawSegStart != -1L) return null
                null
            }

            return M4aTimingTrailer(
                version = version,
                sampleRate = sampleRate,
                validSampleCount = validSampleCount,
                primingSamples = primingSamples,
                tailPaddingSamples = tailPaddingSamples,
                encodedPacketCount = encodedPacketCount,
                segmentIndex = segIdx,
                segmentStartSample = segStart,
                isMainFile = isMain,
                layoutVerified = true
            )
        }

        /**
         * 轻量遍历 ISO BMFF 顶层 box 链表，确认文件以 `ftyp` 开始且各 box 边界精确对齐到 [targetEndOffset]，
         * 防止将 `mdat` 内部巧合字节误识别为尾 box。
         */
        private fun verifyTopLevelBoxAlignment(raf: RandomAccessFile, targetEndOffset: Long): Boolean {
            if (targetEndOffset < 8L) return false
            val hdr = ByteArray(8)
            val ext = ByteArray(8)
            val bbHdr = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
            val bbExt = ByteBuffer.wrap(ext).order(ByteOrder.BIG_ENDIAN)
            var pos = 0L
            var boxCount = 0
            while (pos < targetEndOffset && boxCount < MAX_TOP_LEVEL_BOXES) {
                if (targetEndOffset - pos < 8L) return false
                raf.seek(pos)
                raf.readFully(hdr)
                val rawSize = bbHdr.getInt(0).toLong() and 0xFFFF_FFFFL
                val isFtyp = hdr[4] == BOX_TYPE_FTYP[0] &&
                    hdr[5] == BOX_TYPE_FTYP[1] &&
                    hdr[6] == BOX_TYPE_FTYP[2] &&
                    hdr[7] == BOX_TYPE_FTYP[3]
                if (boxCount == 0 && !isFtyp) return false

                val boxSize: Long = when (rawSize) {
                    0L -> return false // size=0 表示延伸至 EOF，不可能后接顶层 uuid trailer
                    1L -> {
                        if (targetEndOffset - pos < 16L) return false
                        raf.readFully(ext)
                        val large = bbExt.getLong(0)
                        if (large < 16L) return false
                        large
                    }
                    else -> {
                        if (rawSize < 8L) return false
                        rawSize
                    }
                }
                if (boxSize > targetEndOffset - pos) return false
                pos += boxSize
                boxCount++
            }
            return boxCount > 0 && pos == targetEndOffset
        }

        /**
         * 仅在 `M4aMediaCodecEncoder` 成功 EOS 且 `muxer.stop()` 之后、`raf.fd.sync()` 之前调用。
         * 若文件顶层 box 边界异常或写入失败，自动回滚文件长度避免破坏已封装的 M4A。
         */
        fun appendToOpenRaf(raf: RandomAccessFile, trailer: M4aTimingTrailer) {
            val encoded = trailer.encode()
            val originalLen = raf.length()
            if (!verifyTopLevelBoxAlignment(raf, originalLen)) {
                throw IOException("MP4 顶层 box 边界异常，拒绝写入时间尾 box (len=$originalLen)")
            }
            try {
                raf.seek(originalLen)
                raf.write(encoded)
            } catch (t: Throwable) {
                runCatching { raf.setLength(originalLen) }
                throw t
            }
        }

        fun readVerified(file: File): M4aTimingTrailer? {
            if (file.name.endsWith(".wav", ignoreCase = true)) return null
            val attrs = runCatching {
                Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            }.getOrNull() ?: return null
            if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.isOther) return null
            val fileLen = attrs.size()
            if (fileLen < BOX_SIZE.toLong() + 8L) return null
            return runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    readVerifiedFromOpenRaf(raf, raf.length())
                }
            }.getOrNull()
        }

        private fun readVerifiedFromOpenRaf(raf: RandomAccessFile, fileLen: Long): M4aTimingTrailer? {
            if (fileLen < BOX_SIZE.toLong() + 8L) return null
            val tailOffset = fileLen - BOX_SIZE.toLong()
            val tailBytes = ByteArray(BOX_SIZE)
            raf.seek(tailOffset)
            raf.readFully(tailBytes)
            val parsed = decode(tailBytes) ?: return null
            if (!verifyTopLevelBoxAlignment(raf, tailOffset)) return null
            return parsed
        }

        /**
         * 供 `SegmentedM4aRecorder` 在 `enc.close()` 之后、`syncFile(part)` 之前原地回填段号与真实起点。
         * 若文件无合法尾 box（例如单测假编码器或未知布局）或有效样本数不匹配，静默返回 false 且不改写任何字节。
         */
        fun patchSegmentMetadataIfPresent(
            file: File,
            segmentIndex: Int,
            segmentStartSample: Long,
            expectedValidSampleCount: Long? = null
        ): Boolean {
            if (segmentIndex < 0 || segmentStartSample < 0L) return false
            if (file.name.endsWith(".wav", ignoreCase = true)) return false
            val attrs = runCatching {
                Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            }.getOrNull() ?: return false
            if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.isOther) return false
            if (attrs.size() < BOX_SIZE.toLong() + 8L) return false

            return runCatching {
                RandomAccessFile(file, "rw").use { raf ->
                    val fileLen = raf.length()
                    val existing = readVerifiedFromOpenRaf(raf, fileLen) ?: return@use false
                    if (existing.isMainFile) return@use false
                    if (expectedValidSampleCount != null && existing.validSampleCount != expectedValidSampleCount) {
                        return@use false
                    }
                    val updated = existing.copy(
                        segmentIndex = segmentIndex,
                        segmentStartSample = segmentStartSample
                    ).encode()
                    raf.seek(fileLen - BOX_SIZE.toLong())
                    raf.write(updated)
                    true
                }
            }.getOrDefault(false)
        }
    }
}

/**
 * 逻辑采集时间轴与带标记 M4A 媒体时间轴间的统一单次换算器（无标记旧文件恒等映射）。
 */
data class M4aPlaybackTimeMapper(
    val primingOffsetMs: Long = 0L,
    val logicalDurationMs: Long? = null
) {
    fun effectiveLogicalDurationMs(mediaDurationMs: Long): Long {
        val safeMedia = mediaDurationMs.coerceAtLeast(0L)
        if (primingOffsetMs <= 0L) return safeMedia
        val fromMedia = (safeMedia - primingOffsetMs).coerceAtLeast(0L)
        val logical = logicalDurationMs?.coerceAtLeast(0L)
        return if (logical != null) minOf(logical, fromMedia) else fromMedia
    }

    fun logicalToMediaMs(logicalMs: Long, mediaDurationMs: Long): Long {
        val safeMedia = mediaDurationMs.coerceAtLeast(0L)
        val maxLogical = effectiveLogicalDurationMs(safeMedia)
        val clampedLogical = logicalMs.coerceIn(0L, maxLogical)
        return (clampedLogical + primingOffsetMs).coerceIn(0L, safeMedia)
    }

    fun mediaToLogicalMs(mediaMs: Long, mediaDurationMs: Long): Long {
        val safeMedia = mediaDurationMs.coerceAtLeast(0L)
        val maxLogical = effectiveLogicalDurationMs(safeMedia)
        return (mediaMs - primingOffsetMs).coerceIn(0L, maxLogical)
    }

    companion object {
        val IDENTITY = M4aPlaybackTimeMapper(0L, null)

        fun fromTrailer(trailer: M4aTimingTrailer?): M4aPlaybackTimeMapper {
            if (trailer == null || trailer.primingSamples <= 0 || trailer.sampleRate <= 0) {
                return IDENTITY
            }
            val offsetMs = ((trailer.primingSamples.toLong() * 1_000.0) / trailer.sampleRate.toDouble()).roundToLong()
            return M4aPlaybackTimeMapper(
                primingOffsetMs = offsetMs.coerceAtLeast(0L),
                logicalDurationMs = trailer.logicalDurationMs.coerceAtLeast(0L)
            )
        }

        fun fromFile(file: File): M4aPlaybackTimeMapper = fromTrailer(M4aTimingTrailer.readVerified(file))
    }
}

/**
 * 纯 Kotlin 采样窗口单次媒体时间映射规划器：避免前导双扣、排除帧尾填充并把覆盖坐标转回逻辑采样。
 */
object M4aTimingCompensation {
    fun resolveMediaWindowPlan(
        logicalStartSample: Long,
        logicalEndSample: Long,
        trailer: M4aTimingTrailer?,
        trackSampleRate: Int,
        trackChannels: Int,
        systemEncoderDelay: Int?,
        systemEncoderPadding: Int?
    ): MediaWindowPlan {
        val safeStart = logicalStartSample.coerceAtLeast(0L)
        val safeEnd = logicalEndSample.coerceAtLeast(safeStart)
        val sysDelayInvalid = systemEncoderDelay != null && systemEncoderDelay < 0
        val sysPadInvalid = systemEncoderPadding != null && systemEncoderPadding < 0
        val sysDelay = systemEncoderDelay?.takeIf { it >= 0 }
        val sysPad = systemEncoderPadding?.takeIf { it >= 0 }

        if (trailer != null && trackSampleRate == trailer.sampleRate && trackChannels == 1) {
            val delayCompatible = !sysDelayInvalid && (sysDelay == null || sysDelay == 0 || sysDelay == trailer.primingSamples)
            val padCompatible = !sysPadInvalid && (sysPad == null || sysPad == 0 || sysPad == trailer.tailPaddingSamples)
            if (delayCompatible && padCompatible) {
                val priming = trailer.primingSamples.toLong()
                val validEnd = trailer.validSampleCount
                if (safeStart >= validEnd) {
                    return MediaWindowPlan(
                        skipDecodeEmpty = true,
                        logicalOffsetSamples = priming,
                        logicalValidEndSample = validEnd,
                        appliedTrailer = true
                    )
                }
                val clampedEnd = minOf(safeEnd, validEnd)
                if (clampedEnd <= Long.MAX_VALUE - priming && validEnd <= Long.MAX_VALUE - priming) {
                    return MediaWindowPlan(
                        mediaStartSample = safeStart + priming,
                        mediaEndSample = clampedEnd + priming,
                        slicerEncoderDelay = 0,
                        slicerEncoderPadding = 0,
                        totalSourceFrames = priming + validEnd,
                        logicalOffsetSamples = priming,
                        logicalValidEndSample = validEnd,
                        appliedTrailer = true
                    )
                }
            }
        }

        val fallbackDelay = sysDelay ?: 0
        val fallbackPad = sysPad ?: 0
        if (fallbackDelay > 0 && fallbackPad == 0 && safeEnd <= Long.MAX_VALUE - fallbackDelay.toLong()) {
            val d = fallbackDelay.toLong()
            return MediaWindowPlan(
                mediaStartSample = safeStart + d,
                mediaEndSample = safeEnd + d,
                slicerEncoderDelay = 0,
                slicerEncoderPadding = 0,
                logicalOffsetSamples = d
            )
        }
        return MediaWindowPlan(
            mediaStartSample = safeStart,
            mediaEndSample = safeEnd,
            slicerEncoderDelay = fallbackDelay,
            slicerEncoderPadding = fallbackPad,
            logicalOffsetSamples = 0L
        )
    }

    fun toLogicalWindow(
        raw: SlicedAudioWindow,
        requestedStartSample: Long,
        requestedEndSample: Long,
        plan: MediaWindowPlan
    ): SlicedAudioWindow {
        val safeStart = requestedStartSample.coerceAtLeast(0L)
        val safeEnd = requestedEndSample.coerceAtLeast(safeStart)
        val expected = (safeEnd - safeStart).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        if (plan.skipDecodeEmpty) {
            return SlicedAudioWindow(
                samples = FloatArray(0),
                expectedSamples = expected,
                coveredStartSample = safeStart,
                coveredEndSample = safeStart,
                isComplete = false,
                truncatedAtEof = safeEnd > safeStart
            )
        }
        val offset = plan.logicalOffsetSamples
        if (offset == 0L && plan.logicalValidEndSample == null) return raw

        if (raw.samples.isEmpty()) {
            val mappedEmptyStart = (raw.coveredStartSample - offset).coerceIn(safeStart, safeEnd)
            return SlicedAudioWindow(
                samples = FloatArray(0),
                expectedSamples = expected,
                coveredStartSample = mappedEmptyStart,
                coveredEndSample = mappedEmptyStart,
                isComplete = false,
                truncatedAtEof = safeEnd > safeStart
            )
        }

        val covStart = (raw.coveredStartSample - offset).coerceIn(safeStart, safeEnd)
        val covEnd = covStart + raw.samples.size.toLong()
        val withinValidEnd = plan.logicalValidEndSample == null || safeEnd <= plan.logicalValidEndSample
        val complete = withinValidEnd &&
            raw.isComplete &&
            covStart <= safeStart &&
            covEnd >= safeEnd &&
            raw.samples.size == expected
        return SlicedAudioWindow(
            samples = raw.samples,
            expectedSamples = expected,
            coveredStartSample = covStart,
            coveredEndSample = covEnd,
            isComplete = complete,
            truncatedAtEof = covEnd < safeEnd
        )
    }
}
