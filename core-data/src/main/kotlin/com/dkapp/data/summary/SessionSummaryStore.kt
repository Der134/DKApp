package com.dkapp.data.summary

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/**
 * 独立整场会议摘要存储（Plan B）：
 * - 已确认摘要固定落盘至 `<filesDir>/summaries/<safeSessionId>.summary.json`；
 * - 未通过严格校验/待核草稿独立落盘至 `<filesDir>/summaries/<safeSessionId>.summary.pending.json`，
 *   绝不覆盖此前已确认的 `.summary.json`；
 * - 零数据库 schema 变更（不触碰 DkAppDatabase v5 与现有 sessions/utterances/audio）；
 * - 临时文件 + fsync + 原子替换写入，严格拦截路径穿越与符号链接。
 */
class SessionSummaryStore(private val filesDir: File) {

    private val summariesDir: File
        get() = File(filesDir, SUMMARIES_DIR_NAME)

    fun summaryFileFor(sessionId: String): File =
        resolveSafeFile(sessionId, SUMMARY_FILE_SUFFIX)

    fun pendingFileFor(sessionId: String): File =
        resolveSafeFile(sessionId, PENDING_FILE_SUFFIX)

    fun backupFileFor(sessionId: String): File =
        resolveSafeFile(sessionId, BACKUP_FILE_SUFFIX)

    fun save(document: MeetingSummaryDocument): File =
        writeAtomically(summaryFileFor(document.sessionId), document)

    fun savePending(document: MeetingSummaryDocument): File =
        writeAtomically(pendingFileFor(document.sessionId), document)

    fun readConfirmedRawBytes(sessionId: String): ByteArray? =
        readRegularFileBytes(summaryFileFor(sessionId))

    fun readPendingRawBytes(sessionId: String): ByteArray? =
        readRegularFileBytes(pendingFileFor(sessionId))

    fun sha256Of(sessionId: String): String? =
        readConfirmedRawBytes(sessionId)?.let(::sha256Hex)

    fun sha256PendingOf(sessionId: String): String? =
        readPendingRawBytes(sessionId)?.let(::sha256Hex)

    fun backupConfirmed(sessionId: String): File? {
        val raw = readConfirmedRawBytes(sessionId) ?: return null
        return writeBytesAtomically(backupFileFor(sessionId), raw)
    }

    fun restoreConfirmedFromRawBytes(sessionId: String, originalBytes: ByteArray?): File? {
        val target = summaryFileFor(sessionId)
        return if (originalBytes != null) {
            writeBytesAtomically(target, originalBytes)
        } else {
            deleteRegularFile(target)
            null
        }
    }

    fun deleteBackup(sessionId: String): Boolean =
        deleteRegularFile(backupFileFor(sessionId))

    fun load(sessionId: String): MeetingSummaryDocument? =
        loadVerified(summaryFileFor(sessionId), sessionId)

    fun loadPending(sessionId: String): MeetingSummaryDocument? =
        loadVerified(pendingFileFor(sessionId), sessionId)

    fun exists(sessionId: String): Boolean =
        isRegularExistingFile(summaryFileFor(sessionId))

    fun existsPending(sessionId: String): Boolean =
        isRegularExistingFile(pendingFileFor(sessionId))

    /**
     * 仅删除该会话的独立摘要 JSON 文件，原会话记录、字幕、音频与四格式导出均保持原样。
     */
    fun deleteSummaryKeepingOriginal(sessionId: String): Boolean =
        deleteRegularFile(summaryFileFor(sessionId))

    fun deletePending(sessionId: String): Boolean =
        deleteRegularFile(pendingFileFor(sessionId))

    private fun resolveSafeFile(sessionId: String, suffix: String): File {
        val safeId = validateSafeSessionId(sessionId)
        val basePath = summariesDir.toPath().toAbsolutePath().normalize()
        val targetPath = basePath.resolve("$safeId$suffix").normalize()
        if (targetPath.parent != basePath || targetPath.fileName?.toString() != "$safeId$suffix") {
            throw IllegalArgumentException("Unsafe summary path resolved for sessionId: $sessionId")
        }
        return targetPath.toFile()
    }

    private fun writeAtomically(target: File, document: MeetingSummaryDocument): File {
        val payloadBytes = document.toJsonString(indentFactor = 2).toByteArray(Charsets.UTF_8)
        return writeBytesAtomically(target, payloadBytes)
    }

    private fun writeBytesAtomically(target: File, payloadBytes: ByteArray): File {
        val parentDir = target.parentFile
            ?: throw IOException("Missing summaries parent directory for ${target.absolutePath}")
        ensureRealDirectory(parentDir)
        val targetPath = target.toPath()
        if (Files.isSymbolicLink(targetPath)) {
            throw IOException("Refusing to overwrite symbolic link summary file: ${target.name}")
        }

        val tmpFile = File(parentDir, ".${target.name}.${UUID.randomUUID()}.tmp")
        var published = false
        try {
            FileOutputStream(tmpFile).use { fos ->
                BufferedOutputStream(fos).use { bos ->
                    bos.write(payloadBytes)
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
            return target
        } finally {
            if (!published) {
                runCatching { Files.deleteIfExists(tmpFile.toPath()) }
            }
        }
    }

    private fun readRegularFileBytes(target: File): ByteArray? {
        val targetPath = target.toPath()
        if (!Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) return null
        if (Files.isSymbolicLink(targetPath) || !Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Summary path is not a regular file: ${target.name}")
        }
        return Files.readAllBytes(targetPath)
    }

    private fun loadVerified(target: File, expectedSessionId: String): MeetingSummaryDocument? {
        val targetPath = target.toPath()
        if (!Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) return null
        if (Files.isSymbolicLink(targetPath) || !Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Summary path is not a regular file: ${target.name}")
        }
        val raw = target.readText(Charsets.UTF_8)
        val doc = MeetingSummaryDocument.fromJson(raw)
        if (doc.sessionId != expectedSessionId) {
            throw IllegalStateException(
                "Summary sessionId mismatch: requested='$expectedSessionId', stored='${doc.sessionId}'"
            )
        }
        return doc
    }

    private fun isRegularExistingFile(target: File): Boolean {
        val targetPath = target.toPath()
        return Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isSymbolicLink(targetPath) &&
            Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)
    }

    private fun deleteRegularFile(target: File): Boolean {
        val targetPath = target.toPath()
        if (!Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) return false
        if (Files.isSymbolicLink(targetPath) || !Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Refusing to delete non-regular summary path: ${target.name}")
        }
        return Files.deleteIfExists(targetPath)
    }

    private fun ensureRealDirectory(dir: File) {
        val dirPath = dir.toPath()
        if (Files.isSymbolicLink(dirPath)) {
            throw IOException("Refusing to use symbolic link summaries directory: ${dir.name}")
        }
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
            throw IOException("Unable to create summaries directory: ${dir.absolutePath}")
        }
        if (Files.isSymbolicLink(dirPath) || !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Summaries path is not a real directory: ${dir.absolutePath}")
        }
    }

    companion object {
        const val SUMMARIES_DIR_NAME = "summaries"
        const val SUMMARY_FILE_SUFFIX = ".summary.json"
        const val PENDING_FILE_SUFFIX = ".summary.pending.json"
        const val BACKUP_FILE_SUFFIX = ".summary.backup.json"

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append(((b.toInt() ushr 4) and 0xF).toString(16))
                sb.append((b.toInt() and 0xF).toString(16))
            }
            return sb.toString()
        }

        fun validateSafeSessionId(sessionId: String): String {
            if (sessionId.isBlank() ||
                sessionId == "." ||
                sessionId.contains("..") ||
                sessionId.contains('/') ||
                sessionId.contains('\\') ||
                sessionId.contains('\u0000') ||
                sessionId.contains(':') ||
                sessionId.any { it.code < 0x20 }
            ) {
                throw IllegalArgumentException("Unsafe sessionId rejected: '$sessionId'")
            }
            if (sessionId != sessionId.trim()) {
                throw IllegalArgumentException("Unsafe sessionId with leading/trailing whitespace rejected: '$sessionId'")
            }
            return sessionId
        }
    }
}
