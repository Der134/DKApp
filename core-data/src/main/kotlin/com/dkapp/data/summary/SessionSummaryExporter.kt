package com.dkapp.data.summary

import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.UtteranceEntity
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/**
 * 独立整场会议摘要导出器（Plan B）：
 * - 输出 `<prefix>_summary.md`，完全独立于 `SessionExporter` 四格式导出；
 * - 显式声明“逐句 7B 精校 ≠ 整场会议摘要”，所有条目附带 `[原句回指: ...]` 语句 ID 与时间戳。
 */
object SessionSummaryExporter {

    const val SUMMARY_MD_SUFFIX = "_summary.md"

    private val dateTimeFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)

    fun exportSummaryMarkdown(
        exportDir: File,
        prefix: String,
        document: MeetingSummaryDocument,
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity> = emptyList()
    ): File {
        val safePrefix = validateSafePrefix(prefix)
        val basePath = exportDir.toPath().toAbsolutePath().normalize()
        val targetPath = basePath.resolve("$safePrefix$SUMMARY_MD_SUFFIX").normalize()
        if (targetPath.parent != basePath || targetPath.fileName?.toString() != "$safePrefix$SUMMARY_MD_SUFFIX") {
            throw IllegalArgumentException("Unsafe export prefix resolved: '$prefix'")
        }
        if (Files.isSymbolicLink(basePath)) {
            throw IOException("Refusing to write summary markdown inside symbolic link directory: ${exportDir.name}")
        }
        if (!exportDir.exists() && !exportDir.mkdirs() && !exportDir.exists()) {
            throw IOException("Unable to create export directory: ${exportDir.absolutePath}")
        }
        if (Files.isSymbolicLink(targetPath)) {
            throw IOException("Refusing to overwrite symbolic link file: ${targetPath.fileName}")
        }

        val markdown = renderSummaryMarkdown(document, utterances, speakers)
        val tmpFile = File(exportDir, ".${safePrefix}_${UUID.randomUUID()}.summary.md.tmp")
        var published = false
        try {
            FileOutputStream(tmpFile).use { fos ->
                BufferedOutputStream(fos).use { bos ->
                    bos.write(markdown.toByteArray(Charsets.UTF_8))
                    bos.flush()
                    fos.fd.sync()
                }
            }
            try {
                Files.move(
                    tmpFile.toPath(),
                    targetPath,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmpFile.toPath(),
                    targetPath,
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            published = true
            return targetPath.toFile()
        } finally {
            if (!published) {
                runCatching { Files.deleteIfExists(tmpFile.toPath()) }
            }
        }
    }

    fun renderSummaryMarkdown(
        document: MeetingSummaryDocument,
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity> = emptyList()
    ): String {
        val uttById = utterances.associateBy { it.id }
        val speakerByCluster = speakers.associateBy { it.clusterId }
        val report = document.auditReport
        val generatedAt = dateTimeFormatter.format(
            Instant.ofEpochMilli(document.generatedAtMs).atZone(ZoneId.systemDefault())
        )

        return buildString {
            appendLine("# ${document.sessionTitle} — 整场会议摘要")
            appendLine()
            appendLine("> **说明**: ${document.scopeNotice}")
            appendLine("> 逐句 Hy-MT3-7B 上下文精校译文 ≠ 整场会议摘要；本文件为独立 Plan B 摘要导出，不影响原始会话与四格式导出。")
            appendLine()
            appendLine("- **Schema**: `${document.schemaVersion}` | **整场摘要**: `${document.isWholeMeetingSummary}` | **逐句7B精校**: `${document.isPerUtteranceRefinement}`")
            appendLine("- **会话 ID**: `${document.sessionId}` | **生成后端**: `${document.backendId}` | **生成时间**: $generatedAt")
            appendLine("- **源句数**: ${document.sourceUtteranceCount} | **分块模式**: `${document.generationMode}` (${document.chunkCount} 块) | **候选条目**: ${report.totalCandidateCount} | **通过**: ${report.acceptedCount} | **被拒**: ${report.rejectedCount}")
            appendLine(
                "- **校验审计**: 无据拒绝 ${report.ungroundedRejectedCount} | 幻觉新事实 ${report.hallucinatedNewFactCount} | " +
                    "无据负责人 ${report.ungroundedOwnerCount} | 否定作用域不符 ${report.negationScopeMismatchCount} | " +
                    "确定性越界 ${report.certaintyOverclaimCount} | 撤回违规 ${report.withdrawalViolationCount} | " +
                    "覆盖引用无效 ${report.invalidSupersedesCount} | 未决泄漏 ${report.openQuestionLeakCount}"
            )
            if (report.noCommitmentsDetected) {
                appendLine("> **提示**: 本场会话未检测到明确承诺、待办或决定；空摘要不代表已核验到会议承诺。")
            }
            appendLine()

            appendLine("## 结论")
            appendLine()
            if (document.conclusions.isEmpty()) {
                appendLine("- 暂无已核验结论。")
            } else {
                for (item in document.conclusions) {
                    val topicTag = item.topic.takeIf { it.isNotBlank() }?.let { "[$it] " }.orEmpty()
                    val supersedesTag = formatIdGroup("覆盖旧句", item.supersedesUtteranceIds, uttById, speakerByCluster)
                    appendLine(
                        "- **[${item.polarity.name} / ${item.certainty.name}]** ${topicTag}${item.text} " +
                            "${formatBackRef(item.sourceUtteranceIds, uttById, speakerByCluster)}$supersedesTag"
                    )
                }
            }
            appendLine()

            appendLine("## 待办")
            appendLine()
            if (document.actionItems.isEmpty()) {
                appendLine("- 暂无已核验待办。")
            } else {
                for (item in document.actionItems) {
                    val duePart = item.dueText.takeIf { it.isNotBlank() }?.let { " | 期限: $it" }.orEmpty()
                    val ownerRef = formatIdGroup("负责人依据", item.ownerGroundedIn, uttById, speakerByCluster)
                    val supersedesTag = formatIdGroup("覆盖旧句", item.supersedesUtteranceIds, uttById, speakerByCluster)
                    appendLine(
                        "- **[${item.polarity.name} / ${item.certainty.name}]** (负责人: ${item.owner}$duePart) ${item.text} " +
                            "${formatBackRef(item.sourceUtteranceIds, uttById, speakerByCluster)}$ownerRef$supersedesTag"
                    )
                }
            }
            appendLine()

            appendLine("## 撤回与变更")
            appendLine()
            val changedConclusions = document.conclusions.filter { it.supersedesUtteranceIds.isNotEmpty() }
            val changedActions = document.actionItems.filter { it.supersedesUtteranceIds.isNotEmpty() }
            if (document.withdrawnItems.isEmpty() && changedConclusions.isEmpty() && changedActions.isEmpty()) {
                appendLine("- 暂无撤回或变更记录。")
            } else {
                for (item in document.withdrawnItems) {
                    val withdrawnRef = formatIdGroup("撤回依据", item.withdrawnByUtteranceIds, uttById, speakerByCluster)
                    val supersedesTag = formatIdGroup("覆盖旧句", item.supersedesUtteranceIds, uttById, speakerByCluster)
                    appendLine(
                        "- **[已撤回 / ${item.status.name}]** ${item.text} " +
                            "${formatBackRef(item.sourceUtteranceIds, uttById, speakerByCluster)}$withdrawnRef$supersedesTag"
                    )
                }
                for (item in changedConclusions) {
                    val supersedesTag = formatIdGroup("覆盖旧句", item.supersedesUtteranceIds, uttById, speakerByCluster)
                    appendLine(
                        "- **[结论变更]** ${item.text} " +
                            "${formatBackRef(item.sourceUtteranceIds, uttById, speakerByCluster)}$supersedesTag"
                    )
                }
                for (item in changedActions) {
                    val supersedesTag = formatIdGroup("覆盖旧句", item.supersedesUtteranceIds, uttById, speakerByCluster)
                    appendLine(
                        "- **[待办变更]** (负责人: ${item.owner}) ${item.text} " +
                            "${formatBackRef(item.sourceUtteranceIds, uttById, speakerByCluster)}$supersedesTag"
                    )
                }
            }
            appendLine()

            appendLine("## 未决争议")
            appendLine()
            if (document.openQuestions.isEmpty()) {
                appendLine("- 暂无未决争议。")
            } else {
                for (item in document.openQuestions) {
                    val topicTag = item.topic.takeIf { it.isNotBlank() }?.let { "[$it] " }.orEmpty()
                    appendLine(
                        "- **[${item.polarity.name} / ${item.certainty.name}]** ${topicTag}${item.text} " +
                            formatBackRef(item.sourceUtteranceIds, uttById, speakerByCluster)
                    )
                }
            }
            appendLine()

            appendLine("## 被拒条目")
            appendLine()
            if (document.rejectedItems.isEmpty()) {
                appendLine("- 无被拒条目。")
            } else {
                for (rej in document.rejectedItems) {
                    val rawRef = if (rej.rawSourceUtteranceIds.isNotEmpty()) {
                        " " + formatBackRef(rej.rawSourceUtteranceIds, uttById, speakerByCluster)
                    } else {
                        ""
                    }
                    appendLine("- **[${rej.section} / ${rej.reasonCode}]** ${rej.text} — ${rej.detail}$rawRef")
                }
            }
        }
    }

    private fun formatBackRef(
        utteranceIds: List<String>,
        uttById: Map<String, UtteranceEntity>,
        speakerByCluster: Map<String, SpeakerEntity>
    ): String {
        if (utteranceIds.isEmpty()) return "[原句回指: 无]"
        val joined = utteranceIds.joinToString("; ") { formatSingleRef(it, uttById, speakerByCluster) }
        return "[原句回指: $joined]"
    }

    private fun formatIdGroup(
        label: String,
        utteranceIds: List<String>,
        uttById: Map<String, UtteranceEntity>,
        speakerByCluster: Map<String, SpeakerEntity>
    ): String {
        if (utteranceIds.isEmpty()) return ""
        val joined = utteranceIds.joinToString("; ") { formatSingleRef(it, uttById, speakerByCluster) }
        return " [$label: $joined]"
    }

    private fun formatSingleRef(
        utteranceId: String,
        uttById: Map<String, UtteranceEntity>,
        speakerByCluster: Map<String, SpeakerEntity>
    ): String {
        val u = uttById[utteranceId] ?: return "$utteranceId (未在当前会话找到)"
        val speaker = speakerByCluster[u.speakerClusterId]?.displayName ?: "说话人 ${u.speakerClusterId}"
        return "${u.id} ${formatClock(u.startMs)}–${formatClock(u.endMs)} $speaker"
    }

    private fun formatClock(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        val h = sec / 3600L
        val m = (sec % 3600L) / 60L
        val s = sec % 60L
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun validateSafePrefix(prefix: String): String {
        if (prefix.isBlank() ||
            prefix == "." ||
            prefix.contains("..") ||
            prefix.contains('/') ||
            prefix.contains('\\') ||
            prefix.contains('\u0000') ||
            prefix.contains(':') ||
            prefix.any { it.code < 0x20 } ||
            prefix != prefix.trim()
        ) {
            throw IllegalArgumentException("Unsafe export prefix rejected: '$prefix'")
        }
        return prefix
    }
}
