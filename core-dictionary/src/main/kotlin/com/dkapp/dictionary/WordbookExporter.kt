package com.dkapp.dictionary

import com.dkapp.data.db.WordbookEntryEntity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 生词本多格式离线导出器：支持 Markdown、UTF-8 BOM CSV 及 Anki 可直接导入的制表符 .tsv。
 */
object WordbookExporter {

    fun formatContent(entries: List<WordbookEntryEntity>, format: WordbookExportFormat): String {
        return when (format) {
            WordbookExportFormat.MARKDOWN -> formatMarkdown(entries)
            WordbookExportFormat.CSV -> formatCsv(entries)
            WordbookExportFormat.ANKI_TSV -> formatAnkiTsv(entries)
        }
    }

    fun exportToFile(
        outputDir: File,
        entries: List<WordbookEntryEntity>,
        format: WordbookExportFormat
    ): File {
        outputDir.mkdirs()
        val ts = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        val file = File(outputDir, "dkapp_wordbook_$ts.${format.extension}")
        val content = formatContent(entries, format)
        file.outputStream().use { os ->
            if (format == WordbookExportFormat.CSV) {
                os.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
            }
            os.write(content.toByteArray(Charsets.UTF_8))
        }
        return file
    }

    private fun formatMarkdown(entries: List<WordbookEntryEntity>): String = buildString {
        appendLine("# DKApp 生词本 / Wordbook (${entries.size})")
        appendLine()
        entries.forEachIndexed { idx, e ->
            val genderTag = if (!e.gender.isNullOrBlank()) " `[${e.gender}]`" else ""
            val ipaTag = if (!e.ipa.isNullOrBlank()) " ${e.ipa}" else ""
            appendLine("## ${idx + 1}. ${e.lemma}$genderTag (${e.lang.uppercase()} · ${e.pos})$ipaTag")
            if (e.zhSummary.isNotBlank()) appendLine("- **中文**：${e.zhSummary}")
            if (e.enSummary.isNotBlank()) appendLine("- **English**：${e.enSummary}")
            if (e.contextTranslation.isNotBlank()) appendLine("- **语境释义**：${e.contextTranslation}")
            if (e.sourceSentence.isNotBlank()) appendLine("- **原句**：> ${e.sourceSentence}")
            appendLine()
        }
    }

    private fun formatCsv(entries: List<WordbookEntryEntity>): String = buildString {
        appendLine("lang,lemma,pos,gender,ipa,zh_summary,en_summary,context_translation,source_sentence,mastery_state,review_count")
        for (e in entries) {
            appendLine(
                listOf(
                    e.lang,
                    e.lemma,
                    e.pos,
                    e.gender.orEmpty(),
                    e.ipa.orEmpty(),
                    e.zhSummary,
                    e.enSummary,
                    e.contextTranslation,
                    e.sourceSentence,
                    e.masteryState.toString(),
                    e.reviewCount.toString()
                ).joinToString(",") { csvEscape(it) }
            )
        }
    }

    private fun formatAnkiTsv(entries: List<WordbookEntryEntity>): String = buildString {
        appendLine("#separator:tab")
        appendLine("#html:false")
        appendLine("#columns:Front\tBack\tTags")
        for (e in entries) {
            val frontParts = buildList {
                add(e.lemma)
                if (!e.gender.isNullOrBlank()) add("(${e.gender})")
                if (!e.ipa.isNullOrBlank()) add(e.ipa)
            }
            val backParts = buildList {
                if (e.zhSummary.isNotBlank()) add(e.zhSummary)
                if (e.enSummary.isNotBlank()) add(e.enSummary)
                if (e.contextTranslation.isNotBlank()) add("语境: ${e.contextTranslation}")
                if (e.sourceSentence.isNotBlank()) add("原句: ${e.sourceSentence}")
            }
            val tags = listOfNotNull(
                "dkapp",
                e.lang.lowercase(),
                e.pos.lowercase().replace(' ', '_').takeIf { it.isNotBlank() }
            ).joinToString(" ")
            appendLine("${tsvClean(frontParts.joinToString(" "))}\t${tsvClean(backParts.joinToString(" | "))}\t$tags")
        }
    }

    private fun csvEscape(raw: String): String {
        val cleaned = raw.replace("\r", " ").replace("\n", " ")
        return "\"${cleaned.replace("\"", "\"\"")}\""
    }

    private fun tsvClean(raw: String): String =
        raw.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').trim()
}
