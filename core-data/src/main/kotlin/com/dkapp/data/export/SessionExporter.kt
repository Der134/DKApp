package com.dkapp.data.export

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.dkapp.data.db.PinnedEntityRecord
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.UtteranceEntity
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

enum class SessionExportFormat(
    val extension: String,
    val mimeType: String,
    val label: String
) {
    MARKDOWN("md", "text/markdown", "Markdown 纪要 (.md)"),
    TEXT("txt", "text/plain", "纯文本双语 (.txt)"),
    SRT("srt", "application/x-subrip", "双语字幕 (.srt)"),
    ZIP("zip", "application/zip", "完整归档包 (.zip 含音频+实体+附件)")
}

/**
 * 会议/对话会后多格式离线导出器（Markdown / TXT / SRT / ZIP）。
 */
object SessionExporter {

    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val fileTsFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    fun export(
        context: Context,
        format: SessionExportFormat,
        session: SessionEntity,
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>,
        pinnedEntities: List<PinnedEntityRecord>,
        attachments: List<File>? = null
    ): File {
        val dir = File(context.filesDir, "exports").apply { mkdirs() }
        val stamp = fileTsFmt.format(Date(session.createdAt))
        val outFile = File(dir, "dkapp_${session.mode.lowercase()}_${stamp}.${format.extension}")

        when (format) {
            SessionExportFormat.MARKDOWN -> {
                outFile.writeText(renderMarkdown(session, utterances, speakers, pinnedEntities), Charsets.UTF_8)
            }
            SessionExportFormat.TEXT -> {
                outFile.writeText(renderPlainText(session, utterances, speakers), Charsets.UTF_8)
            }
            SessionExportFormat.SRT -> {
                outFile.writeText(renderSrt(utterances, speakers), Charsets.UTF_8)
            }
            SessionExportFormat.ZIP -> {
                val resolvedAttachments = attachments ?: scanSessionAttachments(context, session.id)
                writeZipArchive(outFile, session, utterances, speakers, pinnedEntities, resolvedAttachments)
            }
        }
        return outFile
    }

    internal fun scanSessionAttachments(context: Context, sessionId: String): List<File> {
        val attDir = File(context.filesDir, "sessions/$sessionId/attachments")
        if (!attDir.exists() || !attDir.isDirectory) return emptyList()
        return attDir.listFiles()
            ?.filter { it.isFile && it.length() > 0L }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    fun writeZipArchive(
        outFile: File,
        session: SessionEntity,
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>,
        pinnedEntities: List<PinnedEntityRecord>,
        attachments: List<File> = emptyList()
    ) {
        outFile.parentFile?.mkdirs()
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outFile))).use { zip ->
            zip.putNextEntry(ZipEntry("transcript.md"))
            zip.write(renderMarkdown(session, utterances, speakers, pinnedEntities).toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("transcript.srt"))
            zip.write(renderSrt(utterances, speakers).toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("entities.json"))
            zip.write(renderEntitiesJson(session, pinnedEntities, speakers).toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            val audioPath = session.audioPath
            if (!audioPath.isNullOrBlank()) {
                val audioFile = File(audioPath)
                if (audioFile.exists() && audioFile.length() > 0L) {
                    zip.putNextEntry(ZipEntry("audio.m4a"))
                    audioFile.inputStream().use { it.copyTo(zip, bufferSize = 64 * 1024) }
                    zip.closeEntry()
                }
            }

            val seenNames = hashSetOf<String>()
            for (att in attachments) {
                if (!att.exists() || !att.isFile || att.length() <= 0L) continue
                if (!seenNames.add(att.name)) continue
                zip.putNextEntry(ZipEntry("attachments/${att.name}"))
                att.inputStream().use { it.copyTo(zip, bufferSize = 64 * 1024) }
                zip.closeEntry()
            }
        }
    }

    fun buildShareIntent(context: Context, file: File, format: SessionExportFormat): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = format.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun renderMarkdown(
        session: SessionEntity,
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>,
        pinnedEntities: List<PinnedEntityRecord>
    ): String {
        val speakerMap = speakers.associateBy { it.clusterId }
        val srcTag = if (session.sourceLang.equals("zh_en", ignoreCase = true)) "ZH/EN" else session.sourceLang.uppercase(Locale.US)
        val tgtTag = session.targetLang.uppercase(Locale.US)
        return buildString {
            appendLine("# ${session.title}")
            appendLine()
            appendLine("- **模式**: ${session.mode} | **音源**: ${session.audioSource} | **语种方向**: $srcTag → $tgtTag")
            appendLine("- **开始时间**: ${dateFmt.format(Date(session.createdAt))}")
            appendLine("- **总时长**: ${formatDuration(session.durationMs)} | **总句数**: ${utterances.size}")
            if (session.isRefinedBy7b) {
                appendLine("- **离线精校**: Hy-MT3-7B 已精校")
            }
            if (speakers.isNotEmpty()) {
                val names = speakers.joinToString("、") { it.displayName }
                appendLine("- **参与说话人**: $names")
            }
            appendLine()

            if (pinnedEntities.isNotEmpty()) {
                appendLine("## 关键数字 / 日期 / 周数汇总")
                appendLine()
                appendLine("| 类型 | 丹麦原词 | 标准换算 | 人民币参考 |")
                appendLine("| :--- | :--- | :--- | :--- |")
                pinnedEntities
                    .distinctBy { "${it.entityType}:${it.normalizedDisplay}" }
                    .forEach { p ->
                        val cny = p.cnyApprox ?: "-"
                        appendLine("| ${p.entityType} | ${p.rawDanish} | **${p.normalizedDisplay}** | $cny |")
                    }
                appendLine()
            }

            appendLine("## 双语对照正文")
            appendLine()
            for (u in utterances.sortedWith(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs }.thenBy { it.id })) {
                val spkName = speakerMap[u.speakerClusterId]?.displayName ?: "说话人 ${u.speakerClusterId}"
                val flag = if (u.isKeywordAlerted) " [关键词提醒]" else ""
                val finalTrans = u.refinedTranslation.ifBlank { u.chineseTranslation }
                appendLine("### [${formatMmSs(u.startMs)} – ${formatMmSs(u.endMs)}] $spkName$flag")
                appendLine("- **$srcTag**: ${u.danishCorrected}")
                appendLine("- **$tgtTag**: $finalTrans")
                if (u.refinedTranslation.isNotBlank() && u.chineseTranslation.isNotBlank() && u.refinedTranslation != u.chineseTranslation) {
                    appendLine("- *1.8B 初译*: ${u.chineseTranslation}")
                }
                appendLine()
            }
        }
    }

    fun renderPlainText(
        session: SessionEntity,
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>
    ): String {
        val speakerMap = speakers.associateBy { it.clusterId }
        return buildString {
            appendLine(session.title)
            appendLine("${dateFmt.format(Date(session.createdAt))} · ${formatDuration(session.durationMs)}")
            appendLine("=".repeat(48))
            appendLine()
            for (u in utterances.sortedWith(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs }.thenBy { it.id })) {
                val spkName = speakerMap[u.speakerClusterId]?.displayName ?: "说话人 ${u.speakerClusterId}"
                val finalTrans = u.refinedTranslation.ifBlank { u.chineseTranslation }
                appendLine("[${formatMmSs(u.startMs)}] $spkName")
                appendLine(u.danishCorrected)
                appendLine(finalTrans)
                appendLine()
            }
        }
    }

    fun renderSrt(
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>
    ): String {
        val speakerMap = speakers.associateBy { it.clusterId }
        return buildString {
            utterances.sortedWith(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs }.thenBy { it.id }).forEachIndexed { idx, u ->
                val endMs = if (u.endMs > u.startMs) u.endMs else u.startMs + 800L
                val spkName = speakerMap[u.speakerClusterId]?.displayName ?: "说话人 ${u.speakerClusterId}"
                val finalTrans = u.refinedTranslation.ifBlank { u.chineseTranslation }
                appendLine(idx + 1)
                appendLine("${formatSrtTime(u.startMs)} --> ${formatSrtTime(endMs)}")
                appendLine("[$spkName] ${u.danishCorrected}")
                if (finalTrans.isNotBlank()) {
                    appendLine(finalTrans)
                }
                appendLine()
            }
        }
    }

    fun renderEntitiesJson(
        session: SessionEntity,
        pinnedEntities: List<PinnedEntityRecord>,
        speakers: List<SpeakerEntity>
    ): String {
        fun esc(v: String): String = buildString(v.length + 8) {
            for (ch in v) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }
        return buildString {
            appendLine("{")
            appendLine("  \"sessionId\": \"${esc(session.id)}\",")
            appendLine("  \"title\": \"${esc(session.title)}\",")
            appendLine("  \"mode\": \"${esc(session.mode)}\",")
            appendLine("  \"sourceLang\": \"${esc(session.sourceLang)}\",")
            appendLine("  \"targetLang\": \"${esc(session.targetLang)}\",")
            appendLine("  \"createdAt\": ${session.createdAt},")
            appendLine("  \"durationMs\": ${session.durationMs},")
            appendLine("  \"speakers\": [")
            speakers.forEachIndexed { i, s ->
                val comma = if (i < speakers.lastIndex) "," else ""
                appendLine("    {\"clusterId\": \"${esc(s.clusterId)}\", \"displayName\": \"${esc(s.displayName)}\", \"isUserLocked\": ${s.isUserLocked}, \"isSelfVoice\": ${s.isSelfVoice}}$comma")
            }
            appendLine("  ],")
            appendLine("  \"pinnedEntities\": [")
            pinnedEntities.forEachIndexed { i, p ->
                val comma = if (i < pinnedEntities.lastIndex) "," else ""
                val cnyPart = if (p.cnyApprox != null) ", \"cnyApprox\": \"${esc(p.cnyApprox)}\"" else ""
                appendLine("    {\"id\": \"${esc(p.id)}\", \"utteranceId\": \"${esc(p.utteranceId)}\", \"entityType\": \"${esc(p.entityType)}\", \"rawDanish\": \"${esc(p.rawDanish)}\", \"normalizedDisplay\": \"${esc(p.normalizedDisplay)}\"$cnyPart}$comma")
            }
            appendLine("  ]")
            append("}")
        }
    }

    private fun formatMmSs(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        return String.format(Locale.US, "%02d:%02d", sec / 60L, sec % 60L)
    }

    private fun formatDuration(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        val h = sec / 3600L
        val m = (sec % 3600L) / 60L
        val s = sec % 60L
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun formatSrtTime(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val mins = (safe % 3_600_000L) / 60_000L
        val secs = (safe % 60_000L) / 1_000L
        val millis = safe % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, mins, secs, millis)
    }
}
