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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class SessionExporterImportedTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `exports imported file session with sha256 fingerprint and original extension in zip`() {
        val filesDir = tempFolder.newFolder("files")
        val exportDir = tempFolder.newFolder("exports")
        val sid = "imp_export_01"
        val audioFile = File(filesDir, "recordings/imported_$sid.wav").apply {
            parentFile?.mkdirs()
            writeBytes("RIFFdummywavcontent".toByteArray())
        }
        val expectedSha = com.dkapp.audio.AudioFileImportDecoder.sha256Hex(audioFile)
        val session = SessionEntity(
            id = sid,
            mode = SessionModes.IMPORTED,
            audioSource = AudioSources.FILE,
            title = "Imported Call",
            createdAt = 1_765_000_000_000L,
            endedAt = 1_765_000_010_000L,
            durationMs = 10_000L,
            audioPath = audioFile.absolutePath,
            sourceLang = "da",
            targetLang = "zh"
        )
        val speakers = listOf(SpeakerEntity(sid, "A", "说话人 A", "#0284C7"))
        val utts = listOf(
            UtteranceEntity(
                id = "${sid}_u1",
                sessionId = sid,
                seqIndex = 0,
                startMs = 0L,
                endMs = 2_500L,
                speakerClusterId = "A",
                danishRaw = "Hej og velkommen.",
                danishCorrected = "Hej og velkommen.",
                chineseTranslation = "你好，欢迎。",
                translationState = TranslationStates.DONE,
                sourceLang = "da",
                targetLang = "zh"
            )
        )

        val md = SessionExporter.exportToDirWithResult(exportDir, filesDir, SessionExportFormat.MARKDOWN, session, utts, speakers, emptyList()).file
        val txt = SessionExporter.exportToDirWithResult(exportDir, filesDir, SessionExportFormat.TEXT, session, utts, speakers, emptyList()).file
        val srt = SessionExporter.exportToDirWithResult(exportDir, filesDir, SessionExportFormat.SRT, session, utts, speakers, emptyList()).file
        val zip = SessionExporter.exportToDirWithResult(exportDir, filesDir, SessionExportFormat.ZIP, session, utts, speakers, emptyList()).file

        assertTrue(md.readText().contains(expectedSha))
        assertTrue(txt.readText().contains(expectedSha))
        assertTrue(srt.readText().contains("Hej og velkommen."))
        ZipFile(zip).use { zf ->
            val names = zf.entries().toList().map { it.name }
            assertTrue("Expected audio.wav in zip, got $names", "audio.wav" in names)
            val entities = JSONObject(zf.getInputStream(zf.getEntry("entities.json")).bufferedReader().readText())
            assertEquals(expectedSha, entities.getString("audioSha256"))
            assertEquals(AudioSources.FILE, entities.getString("audioSource"))
            val zipMd = zf.getInputStream(zf.getEntry("transcript.md")).bufferedReader().readText()
            assertTrue(zipMd.contains(expectedSha))
        }
    }
}
