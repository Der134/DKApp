package com.dkapp.data

import com.dkapp.data.db.AudioSegmentEntity
import com.dkapp.data.db.AudioSegmentStates
import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.PinnedEntityRecord
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.RecoveryStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SessionModes
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.export.SessionExportFormat
import com.dkapp.data.export.SessionExporter
import com.dkapp.data.export.ZipAudioArchiveStatus
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

class SessionExporterTest {

    @Test
    fun `renders markdown with pinned summary table and bilingual srt timestamps`() {
        val session = SessionEntity(
            id = "s1",
            mode = SessionModes.MEETING,
            audioSource = "MIC",
            title = "项目评审会",
            createdAt = 1_765_000_000_000L,
            durationMs = 125_000L
        )
        val speakers = listOf(
            SpeakerEntity("s1", "A", "Lars", "#0284C7", isUserLocked = true),
            SpeakerEntity("s1", "B", "说话人 B", "#059669", isUserLocked = false)
        )
        val utts = listOf(
            UtteranceEntity(
                id = "u1",
                sessionId = "s1",
                seqIndex = 1,
                startMs = 5_250L,
                endMs = 9_100L,
                speakerClusterId = "A",
                danishRaw = "Vi mødes kl. halv fire i uge 42.",
                danishCorrected = "Vi mødes kl. halv fire i uge 42.",
                chineseTranslation = "我们第42周三点半见面。",
                isKeywordAlerted = true
            )
        )
        val pinned = listOf(
            PinnedEntityRecord("p1", "s1", "u1", "WEEK_UGE", "uge 42", "uge 42 (10/12–10/18)"),
            PinnedEntityRecord("p2", "s1", "u1", "AMOUNT", "94 kr", "94 kr", "≈ ¥98.70")
        )

        val md = SessionExporter.renderMarkdown(session, utts, speakers, pinned)
        assertTrue(md.contains("# 项目评审会"))
        assertTrue(md.contains("uge 42 (10/12–10/18)"))
        assertTrue(md.contains("[00:05 – 00:09] Lars [关键词提醒]"))
        assertTrue(md.contains("我们第42周三点半见面。"))

        val srt = SessionExporter.renderSrt(utts, speakers)
        assertTrue(srt.contains("00:00:05,250 --> 00:00:09,100"))
        assertTrue(srt.contains("[Lars] Vi mødes kl. halv fire i uge 42."))

        val txt = SessionExporter.renderPlainText(session, utts, speakers)
        assertTrue(txt.contains("[00:05] Lars"))
    }

    @Test
    fun `renders refined 7b translation over initial 1_8b output with trilingual headers`() {
        val session = SessionEntity(
            id = "s2",
            mode = SessionModes.DAILY,
            audioSource = "MIC",
            title = "双语精校记录",
            createdAt = 1_765_000_000_000L,
            durationMs = 20_000L,
            sourceLang = "zh_en",
            targetLang = "en",
            isRefinedBy7b = true
        )
        val utts = listOf(
            UtteranceEntity(
                id = "u2",
                sessionId = "s2",
                seqIndex = 1,
                startMs = 0L,
                endMs = 2500L,
                danishRaw = "这个需求明天上线",
                danishCorrected = "这个需求明天上线",
                chineseTranslation = "This requirement goes online tomorrow.",
                refinedTranslation = "This feature is scheduled to launch tomorrow."
            )
        )

        val md = SessionExporter.renderMarkdown(session, utts, emptyList(), emptyList())
        assertTrue(md.contains("ZH/EN → EN"))
        assertTrue(md.contains("Hy-MT3-7B 已精校"))
        assertTrue(md.contains("- **ZH/EN**: 这个需求明天上线"))
        assertTrue(md.contains("- **EN**: This feature is scheduled to launch tomorrow."))
        assertTrue(md.contains("1.8B 初译"))

        val srt = SessionExporter.renderSrt(utts, emptyList())
        assertTrue(srt.contains("This feature is scheduled to launch tomorrow."))
    }

    @Test
    fun `zip export packages session attachments into attachments directory`() {
        val tempDir = Files.createTempDirectory("dkapp_zip_test").toFile()
        try {
            val audioFile = File(tempDir, "audio.m4a").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val photoBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())
            val photoFile = File(tempDir, "ocr_whiteboard.jpg").apply { writeBytes(photoBytes) }
            val zipOut = File(tempDir, "archive.zip")
            val session = SessionEntity(
                id = "s_zip",
                mode = SessionModes.MEETING,
                audioSource = "MIC",
                title = "附件测试会",
                createdAt = 1_765_000_000_000L,
                durationMs = 5_000L,
                audioPath = audioFile.absolutePath
            )

            SessionExporter.writeZipArchive(
                outFile = zipOut,
                session = session,
                utterances = emptyList(),
                speakers = emptyList(),
                pinnedEntities = emptyList(),
                attachments = listOf(photoFile)
            )

            ZipFile(zipOut).use { zf ->
                val attEntry = zf.getEntry("attachments/ocr_whiteboard.jpg")
                assertTrue(attEntry != null)
                assertTrue(zf.getEntry("transcript.md") != null)
                assertTrue(zf.getEntry("audio.m4a") != null)
                val extracted = zf.getInputStream(attEntry).readBytes()
                assertArrayEquals(photoBytes, extracted)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `C12 concurrent and repeated exports across all formats never overwrite leak user input or leave tmp files`() {
        val tempDir = Files.createTempDirectory("dkapp_c12_test").toFile()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val filesDir = File(tempDir, "files").apply { mkdirs() }
            val exportDir = File(filesDir, "exports")
            val audioFile = File(filesDir, "recordings/rec_1.m4a").apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(1, 2, 3, 4, 5))
            }
            val session = SessionEntity(
                id = "s_conc",
                mode = "MEETING/../../bad",
                audioSource = "MIC",
                title = "机密标题_SECRET_USER_INPUT_<>",
                createdAt = 1_765_000_000_000L,
                durationMs = 12_000L,
                audioPath = audioFile.absolutePath
            )
            val utts = listOf(
                UtteranceEntity(
                    id = "u1",
                    sessionId = "s_conc",
                    seqIndex = 1,
                    startMs = 0L,
                    endMs = 1_500L,
                    danishRaw = "hej",
                    danishCorrected = "hej",
                    chineseTranslation = "你好"
                )
            )
            val formats = SessionExportFormat.entries
            val repeatsPerFormat = 6
            val startGate = CountDownLatch(1)
            val tasks = mutableListOf<Callable<File>>()
            for (fmt in formats) {
                repeat(repeatsPerFormat) {
                    tasks += Callable {
                        startGate.await(5, TimeUnit.SECONDS)
                        SessionExporter.exportToDirWithResult(
                            exportDir = exportDir,
                            filesDir = filesDir,
                            format = fmt,
                            session = session,
                            utterances = utts,
                            speakers = emptyList(),
                            pinnedEntities = emptyList(),
                            attachments = emptyList()
                        ).file
                    }
                }
            }
            val futures = tasks.map { pool.submit(it) }
            startGate.countDown()
            val outputs = futures.map { it.get(15, TimeUnit.SECONDS) }

            assertEquals(formats.size * repeatsPerFormat, outputs.map { it.canonicalPath }.toSet().size)
            val uuidSuffix = Regex("_[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.[a-z]+$")
            for (f in outputs) {
                assertTrue("exported file must exist and be non-empty: ${f.name}", f.exists() && f.length() > 0L)
                assertFalse("filename must not contain user title", f.name.contains("SECRET"))
                assertFalse("filename must not contain path separators", f.name.contains('/') || f.name.contains('\\'))
                assertFalse("filename must not end with .tmp", f.name.endsWith(".tmp"))
                assertTrue("filename must use a full UUID suffix: ${f.name}", uuidSuffix.containsMatchIn(f.name))
                if (f.extension == "md" || f.extension == "txt") {
                    assertTrue(f.readText(Charsets.UTF_8).contains("2025-") || f.readText(Charsets.UTF_8).contains("2026-"))
                }
            }
            val leftoverTmp = exportDir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
            assertTrue("no leftover .tmp files allowed: $leftoverTmp", leftoverTmp.isEmpty())
        } finally {
            pool.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `C12 failed writeZipArchive leaves no tmp files and preserves existing destination`() {
        val tempDir = Files.createTempDirectory("dkapp_c12_fail_test").toFile()
        try {
            val outFile = File(tempDir, "existing.zip")
            val sentinel = "ORIGINAL_GOOD_ARCHIVE".toByteArray(Charsets.UTF_8)
            outFile.writeBytes(sentinel)

            // 模拟附件在复制阶段抛 IO 异常（通过 exists/isFile/length 校验但打开流失败）
            val failingAttachment = object : File(tempDir, "missing_during_copy.jpg") {
                override fun exists(): Boolean = true
                override fun isFile(): Boolean = true
                override fun length(): Long = 16L
            }
            val session = SessionEntity(
                id = "s_fail",
                mode = SessionModes.DAILY,
                audioSource = "MIC",
                title = "失败保护测试",
                createdAt = 1_765_000_000_000L,
                durationMs = 1_000L,
                audioPath = null
            )

            var threw = false
            try {
                SessionExporter.writeZipArchive(
                    outFile = outFile,
                    session = session,
                    utterances = emptyList(),
                    speakers = emptyList(),
                    pinnedEntities = emptyList(),
                    attachments = listOf(failingAttachment)
                )
            } catch (_: java.io.IOException) {
                threw = true
            }

            assertTrue("mid-write failure must propagate", threw)
            assertArrayEquals("existing destination must stay untouched", sentinel, outFile.readBytes())
            val leftoverTmp = tempDir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
            assertTrue("no leftover .tmp files allowed: $leftoverTmp", leftoverTmp.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `C13 missing or empty main audio archives only valid finalized segments and distinguishes unavailable vs none`() {
        val tempDir = Files.createTempDirectory("dkapp_c13_test").toFile()
        try {
            val filesDir = File(tempDir, "files").apply { mkdirs() }
            val recordingsDir = File(filesDir, "recordings").apply { mkdirs() }
            val missingMain = File(recordingsDir, "rec_missing.m4a")
            val emptyMain = File(recordingsDir, "rec_empty.m4a").apply { writeBytes(ByteArray(0)) }

            val sid = "sess_c13"
            val segDir = File(filesDir, "sessions/$sid/segments").apply { mkdirs() }
            File(segDir, "seg_000000.m4a").apply { writeBytes(byteArrayOf(10, 20, 30)) }
            File(segDir, "seg_000001.m4a").apply { writeBytes(byteArrayOf(40, 50, 60)) }
            File(segDir, "seg_1234567.m4a").apply { writeBytes(byteArrayOf(70, 80)) }
            File(segDir, "seg_000002.m4a.part").apply { writeBytes(byteArrayOf(9, 9, 9)) }
            File(segDir, "seg_000003.m4a").apply { writeBytes(ByteArray(0)) }
            File(segDir, "seg_000005.m4a").apply { mkdirs() }
            File(segDir, "seg_12345.m4a").apply { writeBytes(byteArrayOf(2, 2)) }
            File(segDir, "seg_abc123.m4a").apply { writeBytes(byteArrayOf(3, 3)) }
            File(segDir, "other.m4a").apply { writeBytes(byteArrayOf(1, 1)) }

            val otherSessionDir = File(filesDir, "sessions/other_sess").apply { mkdirs() }
            val otherSegDir = File(otherSessionDir, "segments").apply { mkdirs() }
            val outOfBoundsSeg = File(otherSegDir, "seg_000099.m4a").apply { writeBytes(byteArrayOf(7, 7, 7)) }
            val symlinkCreated = runCatching {
                Files.createSymbolicLink(File(segDir, "seg_000004.m4a").toPath(), outOfBoundsSeg.toPath())
                true
            }.getOrDefault(false)
            val expectedSkipped = 6 + if (symlinkCreated) 1 else 0

            // 1. 主文件缺失且有有效分段 -> 通过旧 6 参数 writeZipArchive 也可兼容回退归档符合命名规则的非空分段
            val fallbackZip = File(tempDir, "fallback.zip")
            val sMissing = SessionEntity(
                id = sid,
                mode = SessionModes.MEETING,
                audioSource = "MIC",
                title = "缺主文件会",
                createdAt = 1_765_000_000_000L,
                durationMs = 4_000L,
                audioPath = missingMain.absolutePath,
                recoveryState = RecoveryStates.PENDING_RECOVERY
            )
            SessionExporter.writeZipArchive(fallbackZip, sMissing, emptyList(), emptyList(), emptyList())
            ZipFile(fallbackZip).use { zf ->
                assertNull(zf.getEntry("audio.m4a"))
                assertArrayEquals(byteArrayOf(10, 20, 30), zf.getInputStream(zf.getEntry("segments/seg_000000.m4a")).readBytes())
                assertArrayEquals(byteArrayOf(40, 50, 60), zf.getInputStream(zf.getEntry("segments/seg_000001.m4a")).readBytes())
                assertArrayEquals(byteArrayOf(70, 80), zf.getInputStream(zf.getEntry("segments/seg_1234567.m4a")).readBytes())
                assertNull(zf.getEntry("segments/seg_000002.m4a.part"))
                assertNull(zf.getEntry("segments/seg_000003.m4a"))
                assertNull(zf.getEntry("segments/seg_000005.m4a"))
                assertNull(zf.getEntry("segments/seg_12345.m4a"))
                assertNull(zf.getEntry("segments/seg_abc123.m4a"))
                assertNull(zf.getEntry("segments/other.m4a"))
                assertNull(zf.getEntry("segments/seg_000004.m4a"))
                val statusJson = JSONObject(zf.getInputStream(zf.getEntry("audio_status.json")).readBytes().toString(Charsets.UTF_8))
                assertEquals("SEGMENTS_FALLBACK", statusJson.getString("status"))
                assertEquals(3, statusJson.getInt("archivedSegmentCount"))
                assertEquals(expectedSkipped, statusJson.getInt("skippedInvalidSegmentCount"))
                assertTrue(statusJson.getBoolean("mainAudioMissingOrEmpty"))
                val message = statusJson.getString("message")
                assertTrue(message.contains("未验证播放完整性"))
                assertFalse(message.contains("已验证播放"))
                val md = zf.getInputStream(zf.getEntry("transcript.md")).readBytes().toString(Charsets.UTF_8)
                assertTrue(md.contains("SEGMENTS_FALLBACK"))
            }

            // 2. 主文件为空 -> 通过真实会话目录回退归档符合命名规则的非空分段
            val emptyMainRes = SessionExporter.exportToDirWithResult(
                exportDir = File(filesDir, "exports"),
                filesDir = filesDir,
                format = SessionExportFormat.ZIP,
                session = sMissing.copy(audioPath = emptyMain.absolutePath),
                utterances = emptyList(),
                speakers = emptyList(),
                pinnedEntities = emptyList()
            )
            assertEquals(ZipAudioArchiveStatus.SEGMENTS_FALLBACK, emptyMainRes.audioSummary?.status)
            assertEquals(3, emptyMainRes.audioSummary?.archivedSegmentCount)
            assertEquals(expectedSkipped, emptyMainRes.audioSummary?.skippedInvalidSegmentCount)
            ZipFile(emptyMainRes.file).use { zf ->
                assertNull(zf.getEntry("segments/seg_000099.m4a"))
            }

            // 2b. sessions/<id>/segments 为指向其他会话的符号链接 -> 拒绝跨会话归属
            val linkedSegSessionDir = File(filesDir, "sessions/sess_link_seg").apply { mkdirs() }
            val segDirLinkCreated = runCatching {
                Files.createSymbolicLink(File(linkedSegSessionDir, "segments").toPath(), otherSegDir.toPath())
                true
            }.getOrDefault(false)
            if (segDirLinkCreated) {
                val res = SessionExporter.exportToDirWithResult(
                    exportDir = File(filesDir, "exports"),
                    filesDir = filesDir,
                    format = SessionExportFormat.ZIP,
                    session = sMissing.copy(id = "sess_link_seg"),
                    utterances = emptyList(),
                    speakers = emptyList(),
                    pinnedEntities = emptyList()
                )
                assertEquals(ZipAudioArchiveStatus.UNAVAILABLE, res.audioSummary?.status)
                assertEquals(0, res.audioSummary?.archivedSegmentCount)
                assertEquals(1, res.audioSummary?.skippedInvalidSegmentCount)
                ZipFile(res.file).use { zf ->
                    assertNull(zf.getEntry("segments/seg_000099.m4a"))
                }
            }

            // 2c. sessions/<id> 本身为指向其他会话的符号链接 -> 拒绝跨会话归属
            val sessionDirLinkCreated = runCatching {
                Files.createSymbolicLink(File(filesDir, "sessions/sess_link_dir").toPath(), otherSessionDir.toPath())
                true
            }.getOrDefault(false)
            if (sessionDirLinkCreated) {
                val res = SessionExporter.exportToDirWithResult(
                    exportDir = File(filesDir, "exports"),
                    filesDir = filesDir,
                    format = SessionExportFormat.ZIP,
                    session = sMissing.copy(id = "sess_link_dir"),
                    utterances = emptyList(),
                    speakers = emptyList(),
                    pinnedEntities = emptyList()
                )
                assertEquals(ZipAudioArchiveStatus.UNAVAILABLE, res.audioSummary?.status)
                assertEquals(0, res.audioSummary?.archivedSegmentCount)
                assertEquals(1, res.audioSummary?.skippedInvalidSegmentCount)
                ZipFile(res.file).use { zf ->
                    assertNull(zf.getEntry("segments/seg_000099.m4a"))
                }
            }

            // 3. 记录了主音频路径但主文件缺失且无有效分段 -> UNAVAILABLE
            val sUnavailable = sMissing.copy(id = "sess_no_valid_segs", audioPath = missingMain.absolutePath)
            val unavailRes = SessionExporter.exportToDirWithResult(
                exportDir = File(filesDir, "exports"),
                filesDir = filesDir,
                format = SessionExportFormat.ZIP,
                session = sUnavailable,
                utterances = emptyList(),
                speakers = emptyList(),
                pinnedEntities = emptyList()
            )
            assertEquals(ZipAudioArchiveStatus.UNAVAILABLE, unavailRes.audioSummary?.status)
            ZipFile(unavailRes.file).use { zf ->
                val statusJson = JSONObject(zf.getInputStream(zf.getEntry("audio_status.json")).readBytes().toString(Charsets.UTF_8))
                assertEquals("AUDIO_UNAVAILABLE", statusJson.getString("status"))
            }

            // 4. 会话本来无录音（audioPath 为 null，无分段，非恢复态） -> NONE_RECORDED
            val sNone = SessionEntity(
                id = "sess_text_only",
                mode = SessionModes.IMPORTED,
                audioSource = "FILE",
                title = "纯文本会话",
                createdAt = 1_765_000_000_000L,
                durationMs = 0L,
                audioPath = null,
                recoveryState = RecoveryStates.NONE
            )
            val noneRes = SessionExporter.exportToDirWithResult(
                exportDir = File(filesDir, "exports"),
                filesDir = filesDir,
                format = SessionExportFormat.ZIP,
                session = sNone,
                utterances = emptyList(),
                speakers = emptyList(),
                pinnedEntities = emptyList()
            )
            assertEquals(ZipAudioArchiveStatus.NONE_RECORDED, noneRes.audioSummary?.status)
            ZipFile(noneRes.file).use { zf ->
                val statusJson = JSONObject(zf.getInputStream(zf.getEntry("audio_status.json")).readBytes().toString(Charsets.UTF_8))
                assertEquals("NO_AUDIO_RECORDED", statusJson.getString("status"))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `C13 main audio with RECOVERED_PARTIAL archives main audio with status note and audio_status json`() {
        val tempDir = Files.createTempDirectory("dkapp_c13_partial_test").toFile()
        try {
            val filesDir = File(tempDir, "files").apply { mkdirs() }
            val exportDir = File(filesDir, "exports")
            val audioBytes = byteArrayOf(1, 2, 3, 4, 5, 6)
            val mainAudio = File(filesDir, "recordings/rec_main.m4a").apply {
                parentFile?.mkdirs()
                writeBytes(audioBytes)
            }
            val partialSession = SessionEntity(
                id = "sess_partial_main",
                mode = SessionModes.MEETING,
                audioSource = "MIC",
                title = "部分恢复主文件",
                createdAt = 1_765_000_000_000L,
                durationMs = 6_000L,
                audioPath = mainAudio.absolutePath,
                recoveryState = RecoveryStates.RECOVERED_PARTIAL
            )

            val partialRes = SessionExporter.exportToDirWithResult(
                exportDir = exportDir,
                filesDir = filesDir,
                format = SessionExportFormat.ZIP,
                session = partialSession,
                utterances = emptyList(),
                speakers = emptyList(),
                pinnedEntities = emptyList()
            )
            assertEquals(ZipAudioArchiveStatus.MAIN_AUDIO, partialRes.audioSummary?.status)
            val note = partialRes.audioSummary?.statusNote
            assertNotNull(note)
            assertTrue(note!!.contains("部分恢复"))
            assertTrue(note.contains("RECOVERED_PARTIAL"))
            assertTrue(note.contains("未验证播放完整性"))
            ZipFile(partialRes.file).use { zf ->
                assertArrayEquals(audioBytes, zf.getInputStream(zf.getEntry("audio.m4a")).readBytes())
                val statusJson = JSONObject(zf.getInputStream(zf.getEntry("audio_status.json")).readBytes().toString(Charsets.UTF_8))
                assertEquals("MAIN_AUDIO", statusJson.getString("status"))
                assertTrue(statusJson.getBoolean("mainAudioPathPresent"))
                assertFalse(statusJson.getBoolean("mainAudioMissingOrEmpty"))
                assertEquals(RecoveryStates.RECOVERED_PARTIAL, statusJson.getString("recoveryState"))
                assertEquals(note, statusJson.getString("message"))
                val md = zf.getInputStream(zf.getEntry("transcript.md")).readBytes().toString(Charsets.UTF_8)
                assertTrue(md.contains("## 录音归档状态"))
                assertTrue(md.contains(note))
            }

            val normalRes = SessionExporter.exportToDirWithResult(
                exportDir = exportDir,
                filesDir = filesDir,
                format = SessionExportFormat.ZIP,
                session = partialSession.copy(id = "sess_normal_main", recoveryState = RecoveryStates.NONE),
                utterances = emptyList(),
                speakers = emptyList(),
                pinnedEntities = emptyList()
            )
            assertEquals(ZipAudioArchiveStatus.MAIN_AUDIO, normalRes.audioSummary?.status)
            assertNull(normalRes.audioSummary?.statusNote)
            ZipFile(normalRes.file).use { zf ->
                assertArrayEquals(audioBytes, zf.getInputStream(zf.getEntry("audio.m4a")).readBytes())
                assertNull(zf.getEntry("audio_status.json"))
                val md = zf.getInputStream(zf.getEntry("transcript.md")).readBytes().toString(Charsets.UTF_8)
                assertFalse(md.contains("## 录音归档状态"))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `C12 changed or zero read byte count fails writeZipArchive and preserves existing destination`() {
        val tempDir = Files.createTempDirectory("dkapp_c12_read_verify_test").toFile()
        try {
            val outFile = File(tempDir, "existing.zip")
            val sentinel = "ORIGINAL_GOOD_ARCHIVE".toByteArray(Charsets.UTF_8)
            outFile.writeBytes(sentinel)

            val fourBytesFile = File(tempDir, "four.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val emptyFile = File(tempDir, "empty.jpg").apply { writeBytes(ByteArray(0)) }

            val wrongSizeAtt = object : File(fourBytesFile.absolutePath) {
                override fun exists(): Boolean = true
                override fun isFile(): Boolean = true
                override fun length(): Long = 10L
            }
            val zeroReadAtt = object : File(emptyFile.absolutePath) {
                override fun exists(): Boolean = true
                override fun isFile(): Boolean = true
                override fun length(): Long = 8L
            }
            val calls = AtomicInteger(0)
            val growingLengthAtt = object : File(fourBytesFile.absolutePath) {
                override fun exists(): Boolean = true
                override fun isFile(): Boolean = true
                override fun length(): Long = if (calls.getAndIncrement() == 0) 4L else 6L
            }
            val session = SessionEntity(
                id = "s_read_verify",
                mode = SessionModes.DAILY,
                audioSource = "MIC",
                title = "读取字节校验测试",
                createdAt = 1_765_000_000_000L,
                durationMs = 1_000L,
                audioPath = null
            )

            for (badAtt in listOf(wrongSizeAtt, zeroReadAtt, growingLengthAtt)) {
                var threw = false
                try {
                    SessionExporter.writeZipArchive(
                        outFile = outFile,
                        session = session,
                        utterances = emptyList(),
                        speakers = emptyList(),
                        pinnedEntities = emptyList(),
                        attachments = listOf(badAtt)
                    )
                } catch (_: IOException) {
                    threw = true
                }
                assertTrue("changed or zero read byte count must throw IOException", threw)
                assertArrayEquals("existing destination must stay untouched", sentinel, outFile.readBytes())
                val leftoverTmp = tempDir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
                assertTrue("no leftover .tmp files allowed: $leftoverTmp", leftoverTmp.isEmpty())
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `zip export includes raw segments in numeric order with sample ranges, unknown ranges, known gaps, and risk notice when main audio exists`() {
        val tempDir = Files.createTempDirectory("dkapp_zip_stop_loss_test").toFile()
        try {
            val filesDir = File(tempDir, "files").apply { mkdirs() }
            val exportDir = File(filesDir, "exports")
            val sid = "sess_partial_with_segs"
            val mainBytes = byteArrayOf(1, 2, 3, 4, 5)
            val mainAudio = File(filesDir, "recordings/rec_main.m4a").apply {
                parentFile?.mkdirs()
                writeBytes(mainBytes)
            }
            val segDir = File(filesDir, "sessions/$sid/segments").apply { mkdirs() }
            val seg0 = File(segDir, "seg_000000.m4a").apply { writeBytes(byteArrayOf(10, 11)) }
            val seg1 = File(segDir, "seg_000001.m4a").apply { writeBytes(byteArrayOf(20, 21)) }
            val seg1000000 = File(segDir, "seg_1000000.m4a").apply { writeBytes(byteArrayOf(30, 31)) }
            File(segDir, "seg_000002.m4a.part").apply { writeBytes(byteArrayOf(9)) }
            File(segDir, "other.m4a").apply { writeBytes(byteArrayOf(8)) }
            File(segDir, "seg_12345.m4a").apply { writeBytes(byteArrayOf(7)) }
            val otherSeg = File(filesDir, "sessions/other_sess/segments/seg_000009.m4a").apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(99))
            }
            runCatching {
                Files.createSymbolicLink(File(segDir, "seg_000009.m4a").toPath(), otherSeg.toPath())
            }

            val session = SessionEntity(
                id = sid,
                mode = SessionModes.MEETING,
                audioSource = "MIC",
                title = "部分未核实归档",
                createdAt = 1_765_000_000_000L,
                durationMs = 4_096L,
                audioPath = mainAudio.absolutePath,
                recoveryState = RecoveryStates.RECOVERED_PARTIAL
            )
            val dbSegments = listOf(
                AudioSegmentEntity("s0", sid, 0, seg0.absolutePath, 0L, 32_000L, 0L, 2_000L, AudioSegmentStates.FINALIZED, 1L),
                AudioSegmentEntity("s1", sid, 1, seg1.absolutePath, 0L, 0L, 0L, 0L, AudioSegmentStates.FINALIZED, 2L),
                AudioSegmentEntity("s50", sid, 50, File(segDir, "seg_000050.m4a").absolutePath, 100_000L, 132_000L, 6_250L, 8_250L, AudioSegmentStates.FINALIZED, 3L)
            )
            val pendingRanges = listOf(
                PendingAudioRangeEntity(
                    "gap_1", sid, 1, 32_000L, 48_000L, 2_000L, 3_000L,
                    null, null, null, PendingAudioReasons.ENCODE_QUEUE_DROP,
                    ProcessingStates.BLANK_OR_FAILED, "RECORDING_GAP_DETECTED", 1L, 1L
                ),
                PendingAudioRangeEntity(
                    "pend_l3", sid, 2, 48_000L, 64_000L, 3_000L, 4_000L,
                    "da", "zh", "PIANISSIMO_DA", PendingAudioReasons.THERMAL_L3,
                    ProcessingStates.PENDING_AUDIO, null, 1L, 1L
                )
            )

            val res = SessionExporter.exportToDirWithResult(
                exportDir = exportDir,
                filesDir = filesDir,
                format = SessionExportFormat.ZIP,
                session = session,
                utterances = emptyList(),
                speakers = emptyList(),
                pinnedEntities = emptyList(),
                audioSegments = dbSegments,
                pendingAudioRanges = pendingRanges
            )
            assertEquals(ZipAudioArchiveStatus.MAIN_AUDIO, res.audioSummary?.status)
            assertEquals(3, res.audioSummary?.archivedSegmentCount)
            ZipFile(res.file).use { zf ->
                assertArrayEquals(mainBytes, zf.getInputStream(zf.getEntry("audio.m4a")).readBytes())
                assertArrayEquals(byteArrayOf(10, 11), zf.getInputStream(zf.getEntry("segments/seg_000000.m4a")).readBytes())
                assertArrayEquals(byteArrayOf(20, 21), zf.getInputStream(zf.getEntry("segments/seg_000001.m4a")).readBytes())
                assertArrayEquals(byteArrayOf(30, 31), zf.getInputStream(zf.getEntry("segments/seg_1000000.m4a")).readBytes())
                assertNull(zf.getEntry("segments/seg_000002.m4a.part"))
                assertNull(zf.getEntry("segments/other.m4a"))
                assertNull(zf.getEntry("segments/seg_12345.m4a"))
                assertNull(zf.getEntry("segments/seg_000009.m4a"))

                val jsonRaw = zf.getInputStream(zf.getEntry("audio_status.json")).readBytes().toString(Charsets.UTF_8)
                assertFalse("must not leak local temp dir path", jsonRaw.contains(tempDir.absolutePath))
                val statusJson = JSONObject(jsonRaw)
                assertEquals("MAIN_AUDIO", statusJson.getString("status"))
                assertFalse(statusJson.getBoolean("coverageVerified"))
                assertEquals(3, statusJson.getInt("archivedSegmentCount"))
                val archivedArr = statusJson.getJSONArray("archivedSegments")
                assertEquals("segments/seg_000000.m4a", archivedArr.getString(0))
                assertEquals("segments/seg_000001.m4a", archivedArr.getString(1))
                assertEquals("segments/seg_1000000.m4a", archivedArr.getString(2))

                val details = statusJson.getJSONArray("segmentDetails")
                assertEquals("[0, 32000)", details.getJSONObject(0).getString("sampleRangeText"))
                assertTrue(details.getJSONObject(0).getBoolean("sampleRangeKnown"))
                assertEquals("未知", details.getJSONObject(1).getString("sampleRangeText"))
                assertFalse(details.getJSONObject(1).getBoolean("sampleRangeKnown"))
                assertEquals("未知", details.getJSONObject(2).getString("sampleRangeText"))
                assertEquals("未知", details.getJSONObject(2).getString("state"))

                val gaps = statusJson.getJSONArray("knownGaps")
                assertEquals(1, gaps.length())
                assertEquals(PendingAudioReasons.ENCODE_QUEUE_DROP, gaps.getJSONObject(0).getString("reason"))
                assertEquals("[32000, 48000)", gaps.getJSONObject(0).getString("sampleRangeText"))

                val unarchived = statusJson.getJSONArray("unarchivedDbSegments")
                assertEquals(1, unarchived.length())
                assertEquals(50, unarchived.getJSONObject(0).getInt("segmentIndex"))
                assertEquals("seg_000050.m4a", unarchived.getJSONObject(0).getString("fileName"))

                val risk = statusJson.getString("riskNotice")
                assertTrue(risk.contains("未核实"))
                assertTrue(risk.contains("segments/"))
                assertFalse(risk.contains("已验证播放"))

                val md = zf.getInputStream(zf.getEntry("transcript.md")).readBytes().toString(Charsets.UTF_8)
                assertTrue(md.contains("## 录音归档状态"))
                assertTrue(md.contains("未核实"))
                assertTrue(md.contains("未知"))
                assertTrue(md.contains(PendingAudioReasons.ENCODE_QUEUE_DROP))
                assertTrue(md.contains("seg_1000000.m4a"))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `zip export includes retained raw segments with risk notice even when recoveryState is NONE`() {
        val tempDir = Files.createTempDirectory("dkapp_zip_none_with_segs_test").toFile()
        try {
            val filesDir = File(tempDir, "files").apply { mkdirs() }
            val exportDir = File(filesDir, "exports")
            val sid = "sess_none_with_segs"
            val mainAudio = File(filesDir, "recordings/rec_none.m4a").apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(5, 6, 7))
            }
            val segDir = File(filesDir, "sessions/$sid/segments").apply { mkdirs() }
            File(segDir, "seg_000000.m4a").apply { writeBytes(byteArrayOf(12, 34)) }
            val session = SessionEntity(
                id = sid,
                mode = SessionModes.DAILY,
                audioSource = "MIC",
                title = "元数据缺失但保留原段",
                createdAt = 1_765_000_000_000L,
                durationMs = 2_000L,
                audioPath = mainAudio.absolutePath,
                recoveryState = RecoveryStates.NONE
            )

            val res = SessionExporter.exportToDirWithResult(
                exportDir = exportDir,
                filesDir = filesDir,
                format = SessionExportFormat.ZIP,
                session = session,
                utterances = emptyList(),
                speakers = emptyList(),
                pinnedEntities = emptyList()
            )
            assertEquals(ZipAudioArchiveStatus.MAIN_AUDIO, res.audioSummary?.status)
            assertEquals(1, res.audioSummary?.archivedSegmentCount)
            ZipFile(res.file).use { zf ->
                assertNotNull(zf.getEntry("audio.m4a"))
                assertArrayEquals(byteArrayOf(12, 34), zf.getInputStream(zf.getEntry("segments/seg_000000.m4a")).readBytes())
                val statusJson = JSONObject(zf.getInputStream(zf.getEntry("audio_status.json")).readBytes().toString(Charsets.UTF_8))
                assertFalse(statusJson.getBoolean("coverageVerified"))
                assertEquals("未知", statusJson.getJSONArray("segmentDetails").getJSONObject(0).getString("sampleRangeText"))
                assertTrue(statusJson.getString("riskNotice").contains("未核实"))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
