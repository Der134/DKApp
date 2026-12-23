package com.dkapp.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32

class M4aTimingAndJournalTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveBenchmarkFixture(fileName: String): File {
        val candidates = listOf(
            File("../feature-benchmark/src/main/assets/benchmark/$fileName"),
            File("feature-benchmark/src/main/assets/benchmark/$fileName")
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Missing project fixture feature-benchmark/src/main/assets/benchmark/$fileName")
    }

    private fun loadRealDanishSamples(): FloatArray =
        resolveBenchmarkFixture("sample_da_speech.wav").inputStream().use {
            WavAudioLoader.decodeWavStream(it).samples
        }

    private fun loadRealM4aBytes(): ByteArray =
        resolveBenchmarkFixture("sample_r2t2_zh_en.m4a").readBytes()

    /**
     * 在真实项目 MP4 文件末尾追加一个顶层 `free` box，并将伪造 trailer 放在 `free` 内部末尾，
     * 仅用于验证顶层 box 边界对齐校验，不伪造可播放容器。
     */
    private fun appendSpoofedTrailerInsideFreeBox(realMp4: ByteArray, spoofTrailer: ByteArray): ByteArray {
        val freeBox = ByteArray(8 + spoofTrailer.size)
        val bb = ByteBuffer.wrap(freeBox).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(freeBox.size)
        bb.put("free".toByteArray(Charsets.US_ASCII))
        bb.put(spoofTrailer)
        return realMp4 + freeBox
    }

    private fun floatToPcm16Le(samples: FloatArray): ByteArray {
        val bytes = ByteArray(samples.size * 2)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (f in samples) {
            bb.putShort((f.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        }
        return bytes
    }

    @Test
    fun `resolveEncoderLayout matches verified 2048 priming layout and rejects unknown layouts`() {
        val exactSamples = 32_000L
        val verifiedPackets = 34L // ceil(32000/1024) + 2
        val ok = M4aTimingTrailer.resolveEncoderLayout(
            inputSampleRate = 16_000,
            outputMime = "audio/mp4a-latm",
            outputSampleRate = 16_000,
            outputChannelCount = 1,
            outputAacProfile = M4aTimingTrailer.AAC_OBJECT_LC,
            outputEncoderDelay = null,
            outputEncoderPadding = null,
            validSampleCount = exactSamples,
            encodedPacketCount = verifiedPackets,
            encoderName = M4aTimingTrailer.VERIFIED_ENCODER_NAME_C2_AAC
        )
        assertEquals(EncoderTimingLayout(primingSamples = 2048, tailPaddingSamples = 768), ok)

        // 未知/非实测编码器名、未知包数 / 非 16k / 双声道 / 矛盾元数据均不得仅凭包数臆测 128ms
        assertNull(
            M4aTimingTrailer.resolveEncoderLayout(
                16_000, "audio/mp4a-latm", 16_000, 1, M4aTimingTrailer.AAC_OBJECT_LC,
                null, null, exactSamples, verifiedPackets, encoderName = null
            )
        )
        assertNull(
            M4aTimingTrailer.resolveEncoderLayout(
                16_000, "audio/mp4a-latm", 16_000, 1, M4aTimingTrailer.AAC_OBJECT_LC,
                null, null, exactSamples, verifiedPackets, encoderName = "OMX.google.aac.encoder"
            )
        )
        assertNull(
            M4aTimingTrailer.resolveEncoderLayout(
                16_000, "audio/mp4a-latm", 16_000, 1, M4aTimingTrailer.AAC_OBJECT_LC,
                null, null, exactSamples, verifiedPackets, encoderName = "c2.qti.aac.encoder"
            )
        )
        assertNull(
            M4aTimingTrailer.resolveEncoderLayout(
                16_000, "audio/mp4a-latm", 16_000, 1, M4aTimingTrailer.AAC_OBJECT_LC,
                null, null, exactSamples, 33L, encoderName = M4aTimingTrailer.VERIFIED_ENCODER_NAME_C2_AAC
            )
        )
        assertNull(
            M4aTimingTrailer.resolveEncoderLayout(
                16_000, "audio/mp4a-latm", 16_000, 1, M4aTimingTrailer.AAC_OBJECT_LC,
                0, 0, exactSamples, verifiedPackets, encoderName = M4aTimingTrailer.VERIFIED_ENCODER_NAME_C2_AAC
            )
        )
        assertNull(
            M4aTimingTrailer.resolveEncoderLayout(
                16_000, "audio/mp4a-latm", 16_000, 1, M4aTimingTrailer.AAC_OBJECT_LC,
                0, null, exactSamples, verifiedPackets, encoderName = M4aTimingTrailer.VERIFIED_ENCODER_NAME_C2_AAC
            )
        )
        assertNull(
            M4aTimingTrailer.resolveEncoderLayout(
                16_000, "audio/mp4a-latm", 16_000, 1, M4aTimingTrailer.AAC_OBJECT_LC,
                -1, null, exactSamples, verifiedPackets, encoderName = M4aTimingTrailer.VERIFIED_ENCODER_NAME_C2_AAC
            )
        )
        assertNull(
            M4aTimingTrailer.resolveEncoderLayout(
                16_000, "audio/mp4a-latm", 16_000, 1, M4aTimingTrailer.AAC_OBJECT_LC,
                null, -1, exactSamples, verifiedPackets, encoderName = M4aTimingTrailer.VERIFIED_ENCODER_NAME_C2_AAC
            )
        )
        assertNull(
            M4aTimingTrailer.resolveEncoderLayout(
                16_000, "audio/mp4a-latm", 48_000, 1, M4aTimingTrailer.AAC_OBJECT_LC,
                null, null, exactSamples, verifiedPackets, encoderName = M4aTimingTrailer.VERIFIED_ENCODER_NAME_C2_AAC
            )
        )
        assertNull(
            M4aTimingTrailer.resolveEncoderLayout(
                16_000, "audio/mp4a-latm", 16_000, 2, M4aTimingTrailer.AAC_OBJECT_LC,
                null, null, exactSamples, verifiedPackets, encoderName = M4aTimingTrailer.VERIFIED_ENCODER_NAME_C2_AAC
            )
        )
        assertNull(
            M4aTimingTrailer.resolveEncoderLayout(
                16_000, "audio/mp4a-latm", 16_000, 1, M4aTimingTrailer.AAC_OBJECT_LC,
                null, null, exactSamples, verifiedPackets, hasOddPcmBytes = true,
                encoderName = M4aTimingTrailer.VERIFIED_ENCODER_NAME_C2_AAC
            )
        )
    }

    @Test
    fun `trailer append patch verify and reject tamper misalignment and symlink`() {
        val realMp4 = loadRealM4aBytes()
        val dir = tempFolder.newFolder("trailer")
        val f = File(dir, "seg_000001.m4a")
        f.writeBytes(realMp4)
        val baseTrailer = M4aTimingTrailer(
            sampleRate = 16_000,
            validSampleCount = 32_000L,
            primingSamples = 2048,
            tailPaddingSamples = 768,
            encodedPacketCount = 34
        )
        RandomAccessFile(f, "rw").use { raf ->
            M4aTimingTrailer.appendToOpenRaf(raf, baseTrailer)
        }
        assertNotNull(M4aTimingTrailer.readVerified(f))
        assertNull(M4aTimingTrailer.readVerified(f)?.segmentStartSample)

        // 样本数不匹配时拒绝回填
        assertFalse(
            M4aTimingTrailer.patchSegmentMetadataIfPresent(f, segmentIndex = 1, segmentStartSample = 32_000L, expectedValidSampleCount = 16_000L)
        )
        assertTrue(
            M4aTimingTrailer.patchSegmentMetadataIfPresent(f, segmentIndex = 1, segmentStartSample = 32_000L, expectedValidSampleCount = 32_000L)
        )
        val patched = M4aTimingTrailer.readVerified(f)
        assertNotNull(patched)
        assertEquals(1, patched!!.segmentIndex)
        assertEquals(32_000L, patched.segmentStartSample)
        assertEquals(64_000L, patched.segmentEndSample)

        // 塞入真实 MP4 追加的顶层 free box 内部的伪造尾 box 不对齐顶层 box 边界，必须拒绝
        val spoof = File(dir, "spoof.m4a")
        spoof.writeBytes(appendSpoofedTrailerInsideFreeBox(realMp4, patched.encode()))
        assertNull(M4aTimingTrailer.readVerified(spoof))

        // 真实样本截断文件必须拒绝
        val truncated = File(dir, "truncated.m4a")
        val validBytes = f.readBytes()
        truncated.writeBytes(validBytes.copyOf(validBytes.size - 12))
        assertNull(M4aTimingTrailer.readVerified(truncated))

        // 故障注入：翻转校验位 CRC 必须拒绝
        val tampered = File(dir, "tampered.m4a")
        val bytes = validBytes.copyOf()
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
        tampered.writeBytes(bytes)
        assertNull(M4aTimingTrailer.readVerified(tampered))

        // 符号链接必须拒绝
        val link = File(dir, "link.m4a")
        if (runCatching { Files.createSymbolicLink(link.toPath(), f.toPath()); true }.getOrDefault(false)) {
            assertNull(M4aTimingTrailer.readVerified(link))
        }
    }

    @Test
    fun `single media time mapping avoids double compensation and excludes tail padding`() {
        val samples = loadRealDanishSamples()
        val windowLen = minOf(samples.size, 16_000)
        assertTrue(windowLen >= 1_024)
        val realSlice = samples.copyOfRange(0, windowLen)
        val logicalStart = 32_000L - windowLen.toLong()
        val mediaStart = logicalStart + 2048L

        val trailer = M4aTimingTrailer(
            sampleRate = 16_000,
            validSampleCount = 32_000L,
            primingSamples = 2048,
            tailPaddingSamples = 768,
            encodedPacketCount = 34,
            segmentIndex = 0,
            segmentStartSample = 0L
        )
        // 无系统 delay/padding：仅通过 trailer 映射一次
        val plan = M4aTimingCompensation.resolveMediaWindowPlan(
            logicalStartSample = logicalStart,
            logicalEndSample = 32_500L,
            trailer = trailer,
            trackSampleRate = 16_000,
            trackChannels = 1,
            systemEncoderDelay = null,
            systemEncoderPadding = null
        )
        assertTrue(plan.appliedTrailer)
        assertEquals(mediaStart, plan.mediaStartSample)
        assertEquals(34_048L, plan.mediaEndSample)
        assertEquals(0, plan.slicerEncoderDelay)
        assertEquals(0, plan.slicerEncoderPadding)
        assertEquals(34_048L, plan.totalSourceFrames)

        // 系统同时上报相同 delay/padding 时仍只扣一次
        val sameSysPlan = M4aTimingCompensation.resolveMediaWindowPlan(
            logicalStart, 32_500L, trailer, 16_000, 1, 2048, 768
        )
        assertEquals(plan, sameSysPlan)

        val rawTail = SlicedAudioWindow(
            samples = realSlice,
            expectedSamples = windowLen,
            coveredStartSample = mediaStart,
            coveredEndSample = 34_048L,
            isComplete = true,
            truncatedAtEof = false
        )
        val logicalTail = M4aTimingCompensation.toLogicalWindow(rawTail, logicalStart, 32_500L, plan)
        assertEquals(logicalStart, logicalTail.coveredStartSample)
        assertEquals(32_000L, logicalTail.coveredEndSample)
        assertEquals(windowLen + 500, logicalTail.expectedSamples)
        assertArrayEquals(realSlice, logicalTail.samples, 1e-6f)
        assertFalse(logicalTail.isComplete)
        assertTrue(logicalTail.truncatedAtEof)

        // 完全落入帧尾填充区：返回空不完整窗
        val padOnly = M4aTimingCompensation.resolveMediaWindowPlan(
            32_000L, 32_500L, trailer, 16_000, 1, null, null
        )
        assertTrue(padOnly.skipDecodeEmpty)

        // PlaybackTimeMapper 换算与旧无标记文件恒等
        val mapper = M4aPlaybackTimeMapper.fromTrailer(trailer)
        assertEquals(128L, mapper.primingOffsetMs)
        assertEquals(2_000L, mapper.effectiveLogicalDurationMs(2_176L))
        assertEquals(128L, mapper.logicalToMediaMs(0L, 2_176L))
        assertEquals(2_128L, mapper.logicalToMediaMs(2_000L, 2_176L))
        assertEquals(0L, mapper.mediaToLogicalMs(100L, 2_176L))
        assertEquals(1_000L, mapper.mediaToLogicalMs(1_128L, 2_176L))
        assertEquals(2_000L, mapper.mediaToLogicalMs(2_176L, 2_176L))
        assertEquals(2_176L, M4aPlaybackTimeMapper.IDENTITY.effectiveLogicalDurationMs(2_176L))
    }

    @Test
    fun `slicer trims multi-frame cumulative priming delay accurately`() {
        val samples = loadRealDanishSamples()
        val primingLen = 2048
        val bodyLen = minOf(2048, samples.size - primingLen)
        assertTrue("sample_da_speech.wav must have enough real samples for disjoint priming+body slices", bodyLen >= 1024)
        val priming = samples.copyOfRange(0, primingLen)
        val body = samples.copyOfRange(primingLen, primingLen + bodyLen)
        val raw = priming + body
        val chunks = (0 until raw.size step 1024).map { off ->
            val end = minOf(off + 1024, raw.size)
            PcmFrameChunk(
                ptsUs = (off.toLong() * 1_000_000L) / 16_000L,
                monoSamples = raw.copyOfRange(off, end),
                sampleRate = 16_000
            )
        }
        val sliced = AudioWindowSlicer.sliceHalfOpen(
            chunks = chunks,
            targetStartSample = 0L,
            targetEndSample = bodyLen.toLong(),
            targetSampleRate = 16_000,
            encoderDelaySamples = primingLen
        )
        assertTrue(sliced.isComplete)
        assertEquals(0L, sliced.coveredStartSample)
        assertEquals(bodyLen.toLong(), sliced.coveredEndSample)
        assertArrayEquals(body, sliced.samples, 1e-6f)
    }

    @Test
    fun `journal lazily records real startSample verifies continuous prefix and truncates corrupt tail`() {
        val samples = loadRealDanishSamples()
        val take = minOf(samples.size, 8_000)
        val tailSliceEnd = minOf(samples.size, take + 1_024)
        val chunk1 = samples.copyOfRange(0, take / 2)
        val chunk2 = samples.copyOfRange(take / 2, take)
        val dir = tempFolder.newFolder("journal")
        val walFile = File(dir, "seg_000002.pcm.wal")

        SegmentPcmJournalWriter(walFile, segmentIndex = 2, sampleRate = 16_000).use { w ->
            assertFalse("空写前不得创建日志", walFile.exists())
            assertTrue(w.appendFloatSamples(64_000L, chunk1))
            assertTrue(w.appendFloatSamples(64_000L + chunk1.size, chunk2))
        }
        val prefix = SegmentPcmJournal.readValidPrefix(walFile, expectedSegmentIndex = 2)
        assertNotNull(prefix)
        assertEquals(2, prefix!!.segmentIndex)
        assertEquals(64_000L, prefix.startSample)
        assertEquals(take.toLong(), prefix.totalValidSamples)
        assertEquals(64_000L + take.toLong(), prefix.endSample)
        assertFalse(prefix.hasTrailingJunk)
        assertArrayEquals(floatToPcm16Le(chunk1 + chunk2), prefix.pcm16Bytes)

        // 追加真实第三块日志记录的截断前半部分，模拟强停半截写入：须仅保留前两块连续前缀
        val nextWalFile = File(tempFolder.newFolder("journal_src"), "seg_000002.pcm.wal")
        val chunk3 = if (tailSliceEnd > take) samples.copyOfRange(take, tailSliceEnd) else chunk1
        SegmentPcmJournalWriter(nextWalFile, segmentIndex = 2, sampleRate = 16_000).use { w ->
            assertTrue(w.appendFloatSamples(64_000L + take.toLong(), chunk3))
        }
        val chunk3Bytes = nextWalFile.readBytes()
        val partialRecord = chunk3Bytes.copyOfRange(
            SegmentPcmJournal.HEADER_BYTES,
            minOf(chunk3Bytes.size - 1, SegmentPcmJournal.HEADER_BYTES + SegmentPcmJournal.CHUNK_HEADER_BYTES + 12)
        )
        walFile.appendBytes(partialRecord)
        val metaTrunc = SegmentPcmJournal.readMetadata(walFile, expectedSegmentIndex = 2)
        assertNotNull(metaTrunc)
        assertEquals(2, metaTrunc!!.segmentIndex)
        assertEquals(64_000L, metaTrunc.startSample)
        assertEquals(take.toLong(), metaTrunc.totalValidSamples)
        assertTrue(metaTrunc.hasTrailingJunk)
        val truncated = SegmentPcmJournal.readValidPrefix(walFile, expectedSegmentIndex = 2)
        assertNotNull(truncated)
        assertEquals(take.toLong(), truncated!!.totalValidSamples)
        assertTrue(truncated.hasTrailingJunk)

        // 段号不匹配拒绝
        assertNull(SegmentPcmJournal.readMetadata(walFile, expectedSegmentIndex = 1))
        assertNull(SegmentPcmJournal.readValidPrefix(walFile, expectedSegmentIndex = 1))

        // 故障注入：翻转第一块字节校验位后仅剩 0 有效样本，返回 null
        val corrupt = File(dir, "seg_000002.pcm.wal")
        val raw = walFile.readBytes()
        raw[SegmentPcmJournal.HEADER_BYTES + SegmentPcmJournal.CHUNK_HEADER_BYTES] =
            (raw[SegmentPcmJournal.HEADER_BYTES + SegmentPcmJournal.CHUNK_HEADER_BYTES].toInt() xor 0xFF).toByte()
        corrupt.writeBytes(raw)
        assertNull(SegmentPcmJournal.readMetadata(corrupt, expectedSegmentIndex = 2))
        assertNull(SegmentPcmJournal.readValidPrefix(corrupt, expectedSegmentIndex = 2))
    }

    @Test
    fun `journal writer uses CREATE_NEW and refuses overwriting existing file or symlink`() {
        val samples = loadRealDanishSamples()
        val realMp4 = loadRealM4aBytes()
        val segInput = samples.copyOfRange(0, minOf(samples.size, 4_096))
        val dir = tempFolder.newFolder("journal_create_new")

        val existing = File(dir, "seg_000000.pcm.wal").apply {
            writeBytes(realMp4.copyOf(minOf(realMp4.size, 128).coerceAtLeast(1)))
        }
        val origBytes = existing.readBytes()
        SegmentPcmJournalWriter(existing, segmentIndex = 0, sampleRate = 16_000).use { w ->
            assertFalse("已存在同名日志必须拒绝覆盖", w.appendFloatSamples(0L, segInput))
            assertFalse(w.ownsCreatedFile())
        }
        assertArrayEquals(origBytes, existing.readBytes())

        val target = File(dir, "victim_target.bin").apply {
            writeBytes(realMp4.copyOf(minOf(realMp4.size, 96).coerceAtLeast(1)))
        }
        val targetBytes = target.readBytes()
        val link = File(dir, "seg_000001.pcm.wal")
        if (runCatching { Files.createSymbolicLink(link.toPath(), target.toPath()); true }.getOrDefault(false)) {
            SegmentPcmJournalWriter(link, segmentIndex = 1, sampleRate = 16_000).use { w ->
                assertFalse("符号链接日志路径必须拒绝写入", w.appendFloatSamples(0L, segInput))
                assertFalse(w.ownsCreatedFile())
            }
            assertArrayEquals(targetBytes, target.readBytes())
        }
    }

    @Test
    fun `recorder releases owned journal on normal sync publish even without trailer, retains on fault, and refuses collisions`() {
        val samples = loadRealDanishSamples()
        val realMp4 = loadRealM4aBytes()
        val segInput = samples.copyOfRange(0, minOf(samples.size, 16_000))

        // 以下为纯 JVM 编码器测试桩（基于真实样本文件字节），仅验证日志释放/保留与防覆盖契约，非真机播放/编码证据
        // 1. 未知布局（无 trailer）正常封口发布并 syncDir 成功后应释放本次创建的 wal，避免长会累计 PCM
        val dirNoTrailer = tempFolder.newFolder("rec_no_trailer")
        val recNoTrailer = SegmentedM4aRecorder(
            segmentsDir = dirNoTrailer,
            sampleRate = 16_000,
            segmentDurationMs = 2_000L,
            encoderFactory = { partFile, _, _ ->
                object : SegmentEncoder {
                    override fun start() { partFile.writeBytes(ByteArray(0)) }
                    override fun writeFloatSamples(samples: FloatArray) {
                        partFile.writeBytes(realMp4)
                    }
                    override fun close() = Unit
                }
            }
        )
        recNoTrailer.start()
        recNoTrailer.advanceTimelineTo(16_000L)
        recNoTrailer.writeFloatSamples(segInput)
        recNoTrailer.close()
        assertTrue(File(dirNoTrailer, "seg_000000.m4a").exists())
        assertFalse("正常封口发布并同步成功后应释放临时私有 wal", File(dirNoTrailer, "seg_000000.pcm.wal").exists())

        // 2. 发布失败（故障路径）必须保留本次创建的 .part 与 .wal 作为可恢复证据
        val dirFault = tempFolder.newFolder("rec_fault_publish")
        val failMoveOps = object : SegmentFileOps {
            override fun moveAtomic(src: File, dst: File): Boolean = false
        }
        val recFault = SegmentedM4aRecorder(
            segmentsDir = dirFault,
            sampleRate = 16_000,
            segmentDurationMs = 2_000L,
            fileOps = failMoveOps,
            encoderFactory = { partFile, _, _ ->
                object : SegmentEncoder {
                    override fun start() { partFile.writeBytes(realMp4) }
                    override fun writeFloatSamples(samples: FloatArray) = Unit
                    override fun close() = Unit
                }
            }
        )
        recFault.start()
        recFault.advanceTimelineTo(24_000L)
        recFault.writeFloatSamples(segInput)
        var closeFailed = false
        try {
            recFault.close()
        } catch (_: java.io.IOException) {
            closeFailed = true
        }
        assertTrue(closeFailed)
        val walFault = File(dirFault, "seg_000000.pcm.wal")
        assertTrue("发布故障时须保留 .part", File(dirFault, "seg_000000.m4a.part").exists())
        assertTrue("发布故障时须保留私有 .wal", walFault.exists())
        val faultMeta = SegmentPcmJournal.readMetadata(walFault, expectedSegmentIndex = 0)
        assertNotNull(faultMeta)
        assertEquals(24_000L, faultMeta!!.startSample)
        assertEquals(segInput.size.toLong(), faultMeta.totalValidSamples)

        // 3. 既有同名 .part / .m4a / .wal 均拒绝覆盖且不得删除非本次创建文件
        for (existingName in listOf("seg_000000.m4a", "seg_000000.m4a.part", "seg_000000.pcm.wal")) {
            val dirCol = tempFolder.newFolder("rec_col_$existingName")
            val existing = File(dirCol, existingName).apply {
                writeBytes(realMp4.copyOf(minOf(realMp4.size, 128).coerceAtLeast(1)))
            }
            val origBytes = existing.readBytes()
            val recCol = SegmentedM4aRecorder(
                segmentsDir = dirCol,
                sampleRate = 16_000,
                segmentDurationMs = 2_000L,
                encoderFactory = { partFile, _, _ ->
                    error("同名冲突时不应调用编码器创建: ${partFile.name}")
                }
            )
            var refused = false
            try {
                recCol.start()
            } catch (_: java.io.IOException) {
                refused = true
            }
            assertTrue("遇到既有 $existingName 必须拒写", refused)
            assertTrue("不得删除非本次创建的 $existingName", existing.exists())
            assertArrayEquals(origBytes, existing.readBytes())
        }

        // 4. 写入合法 trailer -> 回填段号/起点、原子发布后清理私有日志
        val dirWithTrailer = tempFolder.newFolder("rec_with_trailer")
        val recWithTrailer = SegmentedM4aRecorder(
            segmentsDir = dirWithTrailer,
            sampleRate = 16_000,
            segmentDurationMs = 2_000L,
            encoderFactory = { partFile, _, _ ->
                var written = 0L
                object : SegmentEncoder {
                    override fun start() { partFile.writeBytes(realMp4) }
                    override fun writeFloatSamples(samples: FloatArray) { written += samples.size.toLong() }
                    override fun close() {
                        val frames = (written + 1023L) / 1024L
                        val tail = (frames * 1024L - written).toInt()
                        val trailer = M4aTimingTrailer(
                            sampleRate = 16_000,
                            validSampleCount = written,
                            primingSamples = 2048,
                            tailPaddingSamples = tail,
                            encodedPacketCount = (frames + 2L).toInt()
                        )
                        RandomAccessFile(partFile, "rw").use { raf ->
                            M4aTimingTrailer.appendToOpenRaf(raf, trailer)
                        }
                    }
                }
            }
        )
        recWithTrailer.start()
        recWithTrailer.advanceTimelineTo(32_000L)
        recWithTrailer.writeFloatSamples(segInput)
        recWithTrailer.close()
        val finalSeg = File(dirWithTrailer, "seg_000000.m4a")
        val trailer = M4aTimingTrailer.readVerified(finalSeg)
        assertNotNull(trailer)
        assertEquals(0, trailer!!.segmentIndex)
        assertEquals(32_000L, trailer.segmentStartSample)
        assertEquals(segInput.size.toLong(), trailer.validSampleCount)
        assertFalse("封口原段已带精确自恢复范围后应清理对应私有日志", File(dirWithTrailer, "seg_000000.pcm.wal").exists())
    }

    private fun recomputeTrailerCrc(bytes: ByteArray) {
        val crc = CRC32()
        crc.update(bytes, 0, 76)
        ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).putInt(76, crc.value.toInt())
    }

    @Test
    fun `trailer rejects unknown flags main plus segment contradiction and negative system delay`() {
        // 1. encode() 拒绝 isMainFile 与 segment 元数据同时存在
        var threwMainWithSeg = false
        try {
            M4aTimingTrailer(
                sampleRate = 16_000,
                validSampleCount = 32_000L,
                primingSamples = 2048,
                tailPaddingSamples = 768,
                encodedPacketCount = 34,
                segmentIndex = 0,
                segmentStartSample = 0L,
                isMainFile = true
            ).encode()
        } catch (_: IllegalArgumentException) {
            threwMainWithSeg = true
        }
        assertTrue(threwMainWithSeg)

        // 2. decode() 拒绝未知 flag 位（即使重算合法 CRC）
        val validMain = M4aTimingTrailer(
            sampleRate = 16_000,
            validSampleCount = 32_000L,
            primingSamples = 2048,
            tailPaddingSamples = 768,
            encodedPacketCount = 34,
            isMainFile = true
        ).encode()
        val unknownFlagBytes = validMain.copyOf()
        val bbUnknown = ByteBuffer.wrap(unknownFlagBytes).order(ByteOrder.BIG_ENDIAN)
        bbUnknown.putInt(36, bbUnknown.getInt(36) or (1 shl 10))
        recomputeTrailerCrc(unknownFlagBytes)
        assertNull(M4aTimingTrailer.decode(unknownFlagBytes))

        // 3. decode() 拒绝 isMainFile + segmentIndex 矛盾（即使重算合法 CRC）
        val validSeg = M4aTimingTrailer(
            sampleRate = 16_000,
            validSampleCount = 32_000L,
            primingSamples = 2048,
            tailPaddingSamples = 768,
            encodedPacketCount = 34,
            segmentIndex = 1,
            segmentStartSample = 32_000L,
            isMainFile = false
        ).encode()
        val mainSegBytes = validSeg.copyOf()
        val bbMainSeg = ByteBuffer.wrap(mainSegBytes).order(ByteOrder.BIG_ENDIAN)
        bbMainSeg.putInt(36, bbMainSeg.getInt(36) or (1 shl 1)) // FLAG_IS_MAIN_FILE
        recomputeTrailerCrc(mainSegBytes)
        assertNull(M4aTimingTrailer.decode(mainSegBytes))

        // 4. resolveMediaWindowPlan 严禁把负 systemEncoderDelay / systemEncoderPadding 钳制成 0 后放行 trailer
        val segTrailer = M4aTimingTrailer.decode(validSeg)!!
        val negDelayPlan = M4aTimingCompensation.resolveMediaWindowPlan(
            0L, 16_000L, segTrailer, 16_000, 1, systemEncoderDelay = -128, systemEncoderPadding = null
        )
        assertFalse(negDelayPlan.appliedTrailer)
        val negPadPlan = M4aTimingCompensation.resolveMediaWindowPlan(
            0L, 16_000L, segTrailer, 16_000, 1, systemEncoderDelay = null, systemEncoderPadding = -16
        )
        assertFalse(negPadPlan.appliedTrailer)
    }

    @Test
    fun `journal binds session scope rejects cross session copy v1 header and non contiguous append`() {
        val samples = loadRealDanishSamples()
        val take = minOf(samples.size, 8_000)
        assertTrue(take >= 2_048)
        val chunk1 = samples.copyOfRange(0, take / 2)
        val chunk2 = samples.copyOfRange(take / 2, take)

        val root = tempFolder.newFolder("journal_sessions")
        val segDirA = File(root, "sessions/sess_alpha/segments").apply { mkdirs() }
        val segDirB = File(root, "sessions/sess_beta/segments").apply { mkdirs() }
        val walA = File(segDirA, "seg_000000.pcm.wal")
        SegmentPcmJournalWriter(walA, segmentIndex = 0, sampleRate = 16_000).use { w ->
            assertTrue(w.appendFloatSamples(10_000L, chunk1))
            // 非连续 startSample 必须立即中止并保留第一块有效前缀
            assertFalse(w.appendFloatSamples(10_000L + chunk1.size + 512L, chunk2))
            assertFalse(w.appendFloatSamples(10_000L + chunk1.size, chunk2))
        }
        val prefixA = SegmentPcmJournal.readValidPrefix(walA, expectedSegmentIndex = 0, expectedSessionId = "sess_alpha")
        assertNotNull(prefixA)
        assertEquals(chunk1.size.toLong(), prefixA!!.totalValidSamples)
        assertFalse(prefixA.hasTrailingJunk)
        assertArrayEquals(floatToPcm16Le(chunk1), prefixA.pcm16Bytes)

        // 复制到异会话同号目录必须拒绝
        val walB = File(segDirB, "seg_000000.pcm.wal").apply { writeBytes(walA.readBytes()) }
        assertNull(SegmentPcmJournal.readMetadata(walB, expectedSegmentIndex = 0))
        assertNull(SegmentPcmJournal.readValidPrefix(walB, expectedSegmentIndex = 0, expectedSessionId = "sess_beta"))
        assertTrue("拒绝后不得删除旧/异会话日志", walB.exists())

        // 旧 v1 头部必须拒绝且保留原文件
        val walV1 = File(segDirA, "seg_000001.pcm.wal")
        val v1Bytes = walA.readBytes()
        ByteBuffer.wrap(v1Bytes).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(8, 1) // VERSION = 1
            putInt(16, 1) // segmentIndex = 1
            putInt(28, SegmentPcmJournal.computeCrc32(v1Bytes, 0, SegmentPcmJournal.HEADER_CRC_OFFSET))
        }
        walV1.writeBytes(v1Bytes)
        assertNull(SegmentPcmJournal.readMetadata(walV1, expectedSegmentIndex = 1, expectedSessionId = "sess_alpha"))
        assertTrue(walV1.exists())
    }

    @Test
    fun `canonical segment index rejects leading zero aliases and Int overflow`() {
        assertEquals(0, SegmentPcmJournal.parseCanonicalSegmentIndex("000000"))
        assertEquals(1, SegmentPcmJournal.parseCanonicalSegmentIndex("000001"))
        assertEquals(999_999, SegmentPcmJournal.parseCanonicalSegmentIndex("999999"))
        assertEquals(1_000_000, SegmentPcmJournal.parseCanonicalSegmentIndex("1000000"))
        assertNull(SegmentPcmJournal.parseCanonicalSegmentIndex("00001"))
        assertNull(SegmentPcmJournal.parseCanonicalSegmentIndex("0000000"))
        assertNull(SegmentPcmJournal.parseCanonicalSegmentIndex("0000001"))
        assertNull(SegmentPcmJournal.parseCanonicalSegmentIndex("2147483648"))
        assertNull(SegmentPcmJournal.parseCanonicalSegmentIndex("999999999999"))
    }

    @Test
    fun `recorder trips breaker across consecutive close sync publish failures resets only on full publish and retains wal when tagged start missing`() {
        val samples = loadRealDanishSamples()
        val realMp4 = loadRealM4aBytes()
        val chunk = samples.copyOfRange(0, minOf(samples.size, 8_000))
        // 纯 JVM 测试桩，仅验证熔断计数与 wal 保留逻辑
        val dir = tempFolder.newFolder("rec_breaker")
        var mode = 0 // 0=close fail, 1=sync fail, 2=move fail, 3=success
        val scriptedOps = object : SegmentFileOps {
            override fun syncFile(file: File) {
                if (mode == 1) throw java.io.IOException("sync fail")
            }
            override fun syncDir(dir: File) = Unit
            override fun moveNoReplace(src: File, dst: File): Boolean =
                if (mode == 2) false else DefaultSegmentFileOps.moveNoReplace(src, dst)
        }
        val rec = SegmentedM4aRecorder(
            segmentsDir = dir,
            sampleRate = 16_000,
            segmentDurationMs = 500L,
            maxConsecutiveFailures = 3,
            fileOps = scriptedOps,
            encoderFactory = { partFile, _, _ ->
                object : SegmentEncoder {
                    override fun start() { partFile.writeBytes(realMp4) }
                    override fun writeFloatSamples(samples: FloatArray) = Unit
                    override fun close() {
                        if (mode == 0) throw java.io.IOException("close fail")
                    }
                }
            }
        )
        // 先验证 2 次失败后成功发布完整段会清零，再失败 1 次不会误熔断
        mode = 0
        var threw1 = false
        try { rec.writeFloatSamples(chunk) } catch (_: java.io.IOException) { threw1 = true }
        assertTrue(threw1); assertFalse(rec.isFaulted())
        mode = 1
        var threw2 = false
        try { rec.writeFloatSamples(chunk) } catch (_: java.io.IOException) { threw2 = true }
        assertTrue(threw2); assertFalse(rec.isFaulted())
        mode = 3
        rec.writeFloatSamples(chunk)
        assertFalse(rec.isFaulted())
        // 连续 3 次封口阶段失败（close -> sync -> publish）必须触发熔断
        mode = 0
        try { rec.writeFloatSamples(chunk) } catch (_: java.io.IOException) {}
        assertFalse(rec.isFaulted())
        mode = 1
        try { rec.writeFloatSamples(chunk) } catch (_: java.io.IOException) {}
        assertFalse(rec.isFaulted())
        mode = 2
        try { rec.writeFloatSamples(chunk) } catch (_: java.io.IOException) {}
        assertTrue("连续 3 次封口/同步/发布失败必须熔断", rec.isFaulted())

        // 已带合法 trailer 但因样本数不匹配导致回填起点失败时，必须保留对应 .wal
        val dirPatchFail = tempFolder.newFolder("rec_patch_fail")
        val segInput = samples.copyOfRange(0, minOf(samples.size, 8_000))
        val recPatchFail = SegmentedM4aRecorder(
            segmentsDir = dirPatchFail,
            sampleRate = 16_000,
            segmentDurationMs = 2_000L,
            encoderFactory = { partFile, _, _ ->
                object : SegmentEncoder {
                    override fun start() { partFile.writeBytes(realMp4) }
                    override fun writeFloatSamples(samples: FloatArray) = Unit
                    override fun close() {
                        val wrongValid = segInput.size.toLong() + 100L
                        val frames = (wrongValid + 1023L) / 1024L
                        val tail = (frames * 1024L - wrongValid).toInt()
                        val badStartTrailer = M4aTimingTrailer(
                            sampleRate = 16_000,
                            validSampleCount = wrongValid,
                            primingSamples = 2048,
                            tailPaddingSamples = tail,
                            encodedPacketCount = (frames + 2L).toInt()
                        )
                        RandomAccessFile(partFile, "rw").use { raf ->
                            M4aTimingTrailer.appendToOpenRaf(raf, badStartTrailer)
                        }
                    }
                }
            }
        )
        recPatchFail.start()
        recPatchFail.writeFloatSamples(segInput)
        recPatchFail.close()
        assertTrue(File(dirPatchFail, "seg_000000.m4a").exists())
        assertTrue("已带 trailer 但缺段号/起点时必须保留 .wal", File(dirPatchFail, "seg_000000.pcm.wal").exists())
    }
}
