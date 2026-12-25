package com.dkapp.data

import com.dkapp.data.db.AudioSources
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SessionModes
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.export.SessionExportFormat
import com.dkapp.data.export.SessionExporter
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile

class SessionExporterStrictVerifyTest {

    private data class ParsedMdBlock(
        val startMmSs: String,
        val endMmSs: String,
        val speaker: String,
        val srcTag: String,
        val source: String,
        val tgtTag: String,
        val translation: String
    )

    private data class ParsedTxtBlock(
        val startMmSs: String,
        val speaker: String,
        val source: String,
        val translation: String
    )

    private data class ParsedSrtBlock(
        val index: Int,
        val startTime: String,
        val endTime: String,
        val speaker: String,
        val source: String,
        val translation: String
    )

    private fun fmtMmSs(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        return String.format(Locale.US, "%02d:%02d", sec / 60L, sec % 60L)
    }

    private fun fmtSrtTime(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val mins = (safe % 3_600_000L) / 60_000L
        val secs = (safe % 60_000L) / 1_000L
        val millis = safe % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, mins, secs, millis)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun verifyMarkdownStrict(
        content: String,
        session: SessionEntity,
        expectedUtterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>,
        expectedAudioSha256: String?
    ) {
        val speakerMap = speakers.associateBy { it.clusterId }
        val srcTag = if (session.sourceLang.equals("zh_en", ignoreCase = true)) "ZH/EN" else session.sourceLang.uppercase(Locale.US)
        val tgtTag = session.targetLang.uppercase(Locale.US)
        val ordered = expectedUtterances.sortedWith(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs }.thenBy { it.id })

        assertTrue("MD missing title", content.contains("# ${session.title}"))
        assertTrue("MD missing language pair header", content.contains("$srcTag → $tgtTag"))
        assertTrue("MD missing total sentence count", content.contains("**总句数**: ${ordered.size}"))
        if (expectedAudioSha256 != null) {
            assertTrue("MD missing audio SHA-256", content.contains("`$expectedAudioSha256`"))
        }

        val headerRegex = Regex("""^### \[(\d{2,}:\d{2}) – (\d{2,}:\d{2})] (.+?)(?: \[关键词提醒])?$""")
        val lineRegex = Regex("""^- \*\*(.+?)\*\*: ?(.*)$""")
        val lines = content.lines()
        val blocks = mutableListOf<ParsedMdBlock>()
        var i = 0
        while (i < lines.size) {
            val hm = headerRegex.matchEntire(lines[i])
            if (hm != null) {
                val srcLine = lineRegex.matchEntire(lines.getOrNull(i + 1).orEmpty())
                    ?: throw AssertionError("MD block ${blocks.size} missing source line at line ${i + 1}")
                val tgtLine = lineRegex.matchEntire(lines.getOrNull(i + 2).orEmpty())
                    ?: throw AssertionError("MD block ${blocks.size} missing target line at line ${i + 2}")
                blocks += ParsedMdBlock(
                    startMmSs = hm.groupValues[1],
                    endMmSs = hm.groupValues[2],
                    speaker = hm.groupValues[3],
                    srcTag = srcLine.groupValues[1],
                    source = srcLine.groupValues[2],
                    tgtTag = tgtLine.groupValues[1],
                    translation = tgtLine.groupValues[2]
                )
                i += 3
            } else {
                i++
            }
        }
        assertEquals("MD block count mismatch", ordered.size, blocks.size)
        ordered.forEachIndexed { idx, exp ->
            val act = blocks[idx]
            val expSpeaker = speakerMap[exp.speakerClusterId]?.displayName ?: "说话人 ${exp.speakerClusterId}"
            val expTrans = exp.refinedTranslation.ifBlank { exp.chineseTranslation }
            assertEquals("MD[$idx] start timestamp", fmtMmSs(exp.startMs), act.startMmSs)
            assertEquals("MD[$idx] end timestamp", fmtMmSs(exp.endMs), act.endMmSs)
            assertEquals("MD[$idx] speaker", expSpeaker, act.speaker)
            assertEquals("MD[$idx] src tag", srcTag, act.srcTag)
            assertEquals("MD[$idx] tgt tag", tgtTag, act.tgtTag)
            assertEquals("MD[$idx] source text", exp.danishCorrected, act.source)
            assertEquals("MD[$idx] translation pairing", expTrans, act.translation)
            if (exp.translationState == TranslationStates.PENDING || exp.translationState == TranslationStates.FAILED) {
                if (expTrans.isBlank()) {
                    assertTrue("MD[$idx] pending/failed blank must remain empty", act.translation.isBlank())
                }
            } else if (exp.translationState == TranslationStates.DONE) {
                assertFalse("MD[$idx] DONE utterance must not lose translation", act.translation.isBlank())
            }
        }
    }

    private fun verifyPlainTextStrict(
        content: String,
        session: SessionEntity,
        expectedUtterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>,
        expectedAudioSha256: String?
    ) {
        val speakerMap = speakers.associateBy { it.clusterId }
        val ordered = expectedUtterances.sortedWith(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs }.thenBy { it.id })

        assertTrue("TXT missing title", content.startsWith(session.title))
        if (expectedAudioSha256 != null) {
            assertTrue("TXT missing audio SHA-256", content.contains("Audio SHA-256: $expectedAudioSha256"))
        }

        val sepIdx = content.indexOf("=".repeat(48))
        assertTrue("TXT missing separator", sepIdx >= 0)
        val body = content.substring(sepIdx + 48).trimStart('\r', '\n')
        val headerRegex = Regex("""^\[(\d{2,}:\d{2})] (.+)$""")
        val lines = body.lines()
        val blocks = mutableListOf<ParsedTxtBlock>()
        var i = 0
        while (i < lines.size) {
            if (lines[i].isBlank()) {
                i++
                continue
            }
            val hm = headerRegex.matchEntire(lines[i])
                ?: throw AssertionError("TXT unexpected header line: '${lines[i]}'")
            blocks += ParsedTxtBlock(
                startMmSs = hm.groupValues[1],
                speaker = hm.groupValues[2],
                source = lines.getOrNull(i + 1).orEmpty(),
                translation = lines.getOrNull(i + 2).orEmpty()
            )
            i += 3
        }
        assertEquals("TXT block count mismatch", ordered.size, blocks.size)
        ordered.forEachIndexed { idx, exp ->
            val act = blocks[idx]
            val expSpeaker = speakerMap[exp.speakerClusterId]?.displayName ?: "说话人 ${exp.speakerClusterId}"
            val expTrans = exp.refinedTranslation.ifBlank { exp.chineseTranslation }
            assertEquals("TXT[$idx] start timestamp", fmtMmSs(exp.startMs), act.startMmSs)
            assertEquals("TXT[$idx] speaker", expSpeaker, act.speaker)
            assertEquals("TXT[$idx] source text", exp.danishCorrected, act.source)
            assertEquals("TXT[$idx] translation pairing", expTrans, act.translation)
        }
    }

    private fun verifySrtStrict(
        content: String,
        expectedUtterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>
    ) {
        val speakerMap = speakers.associateBy { it.clusterId }
        val ordered = expectedUtterances.sortedWith(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs }.thenBy { it.id })
        val rawBlocks = content.trim().split(Regex("""\r?\n\r?\n""")).filter { it.isNotBlank() }
        assertEquals("SRT block count mismatch", ordered.size, rawBlocks.size)

        val timeRegex = Regex("""^(\d{2}:\d{2}:\d{2},\d{3}) --> (\d{2}:\d{2}:\d{2},\d{3})$""")
        val srcRegex = Regex("""^\[(.+?)] (.*)$""")
        val blocks = rawBlocks.mapIndexed { idx, raw ->
            val lines = raw.lines()
            assertTrue("SRT[$idx] too few lines: $raw", lines.size >= 3)
            val num = lines[0].trim().toIntOrNull() ?: throw AssertionError("SRT[$idx] invalid index '${lines[0]}'")
            val tm = timeRegex.matchEntire(lines[1].trim()) ?: throw AssertionError("SRT[$idx] invalid time '${lines[1]}'")
            val sm = srcRegex.matchEntire(lines[2]) ?: throw AssertionError("SRT[$idx] invalid speaker/source '${lines[2]}'")
            val trans = lines.getOrNull(3).orEmpty()
            ParsedSrtBlock(num, tm.groupValues[1], tm.groupValues[2], sm.groupValues[1], sm.groupValues[2], trans)
        }
        ordered.forEachIndexed { idx, exp ->
            val act = blocks[idx]
            val expSpeaker = speakerMap[exp.speakerClusterId]?.displayName ?: "说话人 ${exp.speakerClusterId}"
            val expStart = exp.startMs.coerceAtLeast(0L)
            val expEnd = if (exp.endMs > exp.startMs) exp.endMs else expStart + 800L
            val expTrans = exp.refinedTranslation.ifBlank { exp.chineseTranslation }
            assertEquals("SRT[$idx] sequential index", idx + 1, act.index)
            assertEquals("SRT[$idx] start time", fmtSrtTime(expStart), act.startTime)
            assertEquals("SRT[$idx] end time", fmtSrtTime(expEnd), act.endTime)
            assertEquals("SRT[$idx] speaker", expSpeaker, act.speaker)
            assertEquals("SRT[$idx] source text", exp.danishCorrected, act.source)
            assertEquals("SRT[$idx] translation pairing", expTrans, act.translation)
        }
    }

    private fun verifyZipStrict(
        zipFile: File,
        session: SessionEntity,
        expectedUtterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>,
        expectedAudioSha256: String?
    ) {
        ZipFile(zipFile).use { zf ->
            val md = zf.getInputStream(zf.getEntry("transcript.md")).bufferedReader(Charsets.UTF_8).readText()
            val srt = zf.getInputStream(zf.getEntry("transcript.srt")).bufferedReader(Charsets.UTF_8).readText()
            val ent = JSONObject(zf.getInputStream(zf.getEntry("entities.json")).bufferedReader(Charsets.UTF_8).readText())

            verifyMarkdownStrict(md, session, expectedUtterances, speakers, expectedAudioSha256)
            verifySrtStrict(srt, expectedUtterances, speakers)
            assertEquals(session.sourceLang, ent.getString("sourceLang"))
            assertEquals(session.targetLang, ent.getString("targetLang"))
            if (expectedAudioSha256 != null) {
                assertEquals(expectedAudioSha256, ent.getString("audioSha256"))
                val audioEntry = zf.entries().toList().firstOrNull { it.name.startsWith("audio.") }
                    ?: throw AssertionError("ZIP missing audio.* entry")
                val entrySha = sha256Hex(zf.getInputStream(audioEntry).readBytes())
                assertEquals("ZIP audio entry SHA-256 mismatch", expectedAudioSha256, entrySha)
            }
        }
    }

    private fun buildFixture(): Triple<SessionEntity, List<SpeakerEntity>, List<UtteranceEntity>> {
        val tempDir = Files.createTempDirectory("dkapp_strict_exp").toFile()
        val audioBytes = byteArrayOf(0x52, 0x49, 0x46, 0x46, 1, 2, 3, 4)
        val audioFile = File(tempDir, "imported_strict.wav").apply { writeBytes(audioBytes) }
        val session = SessionEntity(
            id = "s_strict",
            mode = SessionModes.IMPORTED,
            audioSource = AudioSources.FILE,
            title = "严格校验会话",
            createdAt = 1_765_000_000_000L,
            durationMs = 15_000L,
            audioPath = audioFile.absolutePath,
            sourceLang = "da",
            targetLang = "zh"
        )
        val speakers = listOf(
            SpeakerEntity("s_strict", "A", "Anders", "#0284C7"),
            SpeakerEntity("s_strict", "B", "Maja", "#059669")
        )
        val utts = listOf(
            UtteranceEntity(
                id = "u1", sessionId = "s_strict", seqIndex = 0, startMs = 0L, endMs = 3_200L,
                speakerClusterId = "A", danishRaw = "Vi mødes kl. 09:00.", danishCorrected = "Vi mødes kl. 09:00.",
                chineseTranslation = "我们 09:00 见面。", translationState = TranslationStates.DONE,
                sourceLang = "da", targetLang = "zh"
            ),
            UtteranceEntity(
                id = "u2", sessionId = "s_strict", seqIndex = 1, startMs = 3_500L, endMs = 7_100L,
                speakerClusterId = "B", danishRaw = "Det koster fioghalvfems kroner.", danishCorrected = "Det koster fioghalvfems kroner.",
                chineseTranslation = "", translationState = TranslationStates.PENDING,
                failureReason = "MALFORMED_DANISH_NUMERAL", sourceLang = "da", targetLang = "zh"
            ),
            UtteranceEntity(
                id = "u3", sessionId = "s_strict", seqIndex = 2, startMs = 8_000L, endMs = 12_400L,
                speakerClusterId = "A", danishRaw = "Vi tager færgen hjem.", danishCorrected = "Vi tager færgen hjem.",
                chineseTranslation = "我们乘渡轮回家。", translationState = TranslationStates.DONE,
                sourceLang = "da", targetLang = "zh"
            )
        )
        return Triple(session, speakers, utts)
    }

    @Test
    fun `valid four-format export passes strict per-block verification`() {
        val (session, speakers, utts) = buildFixture()
        val audioFile = File(session.audioPath!!)
        val sha = sha256Hex(audioFile.readBytes())
        val tempDir = audioFile.parentFile!!
        try {
            val md = SessionExporter.renderMarkdown(session, utts, speakers, emptyList(), sha)
            val txt = SessionExporter.renderPlainText(session, utts, speakers, sha)
            val srt = SessionExporter.renderSrt(utts, speakers)
            verifyMarkdownStrict(md, session, utts, speakers, sha)
            verifyPlainTextStrict(txt, session, utts, speakers, sha)
            verifySrtStrict(srt, utts, speakers)

            val zipRes = SessionExporter.exportToDirWithResult(
                exportDir = File(tempDir, "out"),
                filesDir = tempDir,
                format = SessionExportFormat.ZIP,
                session = session,
                utterances = utts,
                speakers = speakers,
                pinnedEntities = emptyList()
            )
            verifyZipStrict(zipRes.file, session, utts, speakers, sha)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `negative 1 duplicate sentence fails strict verifier`() {
        val (session, speakers, utts) = buildFixture()
        val audioFile = File(session.audioPath!!)
        val sha = sha256Hex(audioFile.readBytes())
        try {
            val duplicated = utts + utts.first().copy(id = "u_dup", seqIndex = 3)
            val md = SessionExporter.renderMarkdown(session, duplicated, speakers, emptyList(), sha)
            val txt = SessionExporter.renderPlainText(session, duplicated, speakers, sha)
            val srt = SessionExporter.renderSrt(duplicated, speakers)

            assertTrue(runCatching { verifyMarkdownStrict(md, session, utts, speakers, sha) }.isFailure)
            assertTrue(runCatching { verifyPlainTextStrict(txt, session, utts, speakers, sha) }.isFailure)
            assertTrue(runCatching { verifySrtStrict(srt, utts, speakers) }.isFailure)
        } finally {
            audioFile.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun `negative 2 missing one row fails strict verifier`() {
        val (session, speakers, utts) = buildFixture()
        val audioFile = File(session.audioPath!!)
        val sha = sha256Hex(audioFile.readBytes())
        try {
            val missing = utts.dropLast(1)
            val md = SessionExporter.renderMarkdown(session, missing, speakers, emptyList(), sha)
            val txt = SessionExporter.renderPlainText(session, missing, speakers, sha)
            val srt = SessionExporter.renderSrt(missing, speakers)

            assertTrue(runCatching { verifyMarkdownStrict(md, session, utts, speakers, sha) }.isFailure)
            assertTrue(runCatching { verifyPlainTextStrict(txt, session, utts, speakers, sha) }.isFailure)
            assertTrue(runCatching { verifySrtStrict(srt, utts, speakers) }.isFailure)
        } finally {
            audioFile.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun `negative 3 swapped source-to-translation pairing fails strict verifier`() {
        val (session, speakers, utts) = buildFixture()
        val audioFile = File(session.audioPath!!)
        val sha = sha256Hex(audioFile.readBytes())
        try {
            val swapped = listOf(
                utts[0].copy(chineseTranslation = utts[2].chineseTranslation),
                utts[1],
                utts[2].copy(chineseTranslation = utts[0].chineseTranslation)
            )
            val md = SessionExporter.renderMarkdown(session, swapped, speakers, emptyList(), sha)
            val txt = SessionExporter.renderPlainText(session, swapped, speakers, sha)
            val srt = SessionExporter.renderSrt(swapped, speakers)

            assertTrue(runCatching { verifyMarkdownStrict(md, session, utts, speakers, sha) }.isFailure)
            assertTrue(runCatching { verifyPlainTextStrict(txt, session, utts, speakers, sha) }.isFailure)
            assertTrue(runCatching { verifySrtStrict(srt, utts, speakers) }.isFailure)
        } finally {
            audioFile.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun `negative 4 swapped or misaligned timestamps fail strict verifier`() {
        val (session, speakers, utts) = buildFixture()
        val audioFile = File(session.audioPath!!)
        val sha = sha256Hex(audioFile.readBytes())
        try {
            val misaligned = listOf(
                utts[0].copy(startMs = 2_000L, endMs = 5_000L),
                utts[1],
                utts[2]
            )
            val md = SessionExporter.renderMarkdown(session, misaligned, speakers, emptyList(), sha)
            val txt = SessionExporter.renderPlainText(session, misaligned, speakers, sha)
            val srt = SessionExporter.renderSrt(misaligned, speakers)

            assertTrue(runCatching { verifyMarkdownStrict(md, session, utts, speakers, sha) }.isFailure)
            assertTrue(runCatching { verifyPlainTextStrict(txt, session, utts, speakers, sha) }.isFailure)
            assertTrue(runCatching { verifySrtStrict(srt, utts, speakers) }.isFailure)
        } finally {
            audioFile.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun `four-format export supports timestamps at and beyond 100 minutes`() {
        val tempDir = Files.createTempDirectory("dkapp_long_exp").toFile()
        val audioBytes = byteArrayOf(0x52, 0x49, 0x46, 0x46, 5, 6, 7, 8)
        val audioFile = File(tempDir, "imported_long.wav").apply { writeBytes(audioBytes) }
        val sha = sha256Hex(audioBytes)
        val session = SessionEntity(
            id = "s_long",
            mode = SessionModes.IMPORTED,
            audioSource = AudioSources.FILE,
            title = "长会议导出测试",
            createdAt = 1_765_000_000_000L,
            durationMs = 14_405_000L,
            audioPath = audioFile.absolutePath,
            sourceLang = "da",
            targetLang = "zh"
        )
        val speakers = listOf(
            SpeakerEntity("s_long", "A", "Anders", "#0284C7"),
            SpeakerEntity("s_long", "B", "Maja", "#059669")
        )
        val utts = listOf(
            UtteranceEntity(
                id = "u_9959", sessionId = "s_long", seqIndex = 0,
                startMs = 5_999_000L, endMs = 6_000_000L,
                speakerClusterId = "A", danishRaw = "Tid 99:59.", danishCorrected = "Tid 99:59.",
                chineseTranslation = "时间 99:59。", translationState = TranslationStates.DONE,
                sourceLang = "da", targetLang = "zh"
            ),
            UtteranceEntity(
                id = "u_10000", sessionId = "s_long", seqIndex = 1,
                startMs = 6_000_000L, endMs = 6_004_000L,
                speakerClusterId = "B", danishRaw = "Tid 100:00.", danishCorrected = "Tid 100:00.",
                chineseTranslation = "时间 100:00。", translationState = TranslationStates.DONE,
                sourceLang = "da", targetLang = "zh"
            ),
            UtteranceEntity(
                id = "u_12000", sessionId = "s_long", seqIndex = 2,
                startMs = 7_200_000L, endMs = 7_205_000L,
                speakerClusterId = "A", danishRaw = "Tid 120:00.", danishCorrected = "Tid 120:00.",
                chineseTranslation = "时间 120:00。", translationState = TranslationStates.DONE,
                sourceLang = "da", targetLang = "zh"
            ),
            UtteranceEntity(
                id = "u_24000", sessionId = "s_long", seqIndex = 3,
                startMs = 14_400_000L, endMs = 14_405_000L,
                speakerClusterId = "B", danishRaw = "Tid 240:00.", danishCorrected = "Tid 240:00.",
                chineseTranslation = "时间 240:00。", translationState = TranslationStates.DONE,
                sourceLang = "da", targetLang = "zh"
            )
        )
        try {
            val md = SessionExporter.renderMarkdown(session, utts, speakers, emptyList(), sha)
            val txt = SessionExporter.renderPlainText(session, utts, speakers, sha)
            val srt = SessionExporter.renderSrt(utts, speakers)

            assertTrue(md.contains("[99:59 – 100:00]"))
            assertTrue(md.contains("[100:00 – 100:04]"))
            assertTrue(md.contains("[120:00 – 120:05]"))
            assertTrue(md.contains("[240:00 – 240:05]"))
            assertTrue(txt.contains("[99:59]"))
            assertTrue(txt.contains("[100:00]"))
            assertTrue(txt.contains("[120:00]"))
            assertTrue(txt.contains("[240:00]"))
            assertTrue(srt.contains("01:39:59,000 --> 01:40:00,000"))
            assertTrue(srt.contains("01:40:00,000 --> 01:40:04,000"))
            assertTrue(srt.contains("02:00:00,000 --> 02:00:05,000"))
            assertTrue(srt.contains("04:00:00,000 --> 04:00:05,000"))

            verifyMarkdownStrict(md, session, utts, speakers, sha)
            verifyPlainTextStrict(txt, session, utts, speakers, sha)
            verifySrtStrict(srt, utts, speakers)

            val zipRes = SessionExporter.exportToDirWithResult(
                exportDir = File(tempDir, "out"),
                filesDir = tempDir,
                format = SessionExportFormat.ZIP,
                session = session,
                utterances = utts,
                speakers = speakers,
                pinnedEntities = emptyList()
            )
            verifyZipStrict(zipRes.file, session, utts, speakers, sha)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
