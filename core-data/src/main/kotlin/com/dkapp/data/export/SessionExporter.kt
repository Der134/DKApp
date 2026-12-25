package com.dkapp.data.export

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.dkapp.audio.AudioFileImportDecoder
import com.dkapp.audio.M4aPlaybackTimeMapper
import com.dkapp.audio.M4aTimingTrailer
import com.dkapp.audio.SegmentPcmJournal
import com.dkapp.data.db.AudioSegmentEntity
import com.dkapp.data.db.AudioSegmentStates
import com.dkapp.data.db.AudioSources
import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PinnedEntityRecord
import com.dkapp.data.db.RecoveryStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.repo.RecordingSegmentAuditor
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

enum class ZipAudioArchiveStatus {
    MAIN_AUDIO,
    SEGMENTS_FALLBACK,
    UNAVAILABLE,
    NONE_RECORDED
}

data class ZipAudioArchiveSummary(
    val status: ZipAudioArchiveStatus,
    val archivedSegmentCount: Int = 0,
    val skippedInvalidSegmentCount: Int = 0,
    val statusNote: String? = null
)

data class SessionExportResult(
    val file: File,
    val audioSummary: ZipAudioArchiveSummary? = null
)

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

    private val SEGMENT_FILE_NAME_REGEX = Regex("seg_([0-9]{6,})\\.m4a")
    private val RECOVERY_ALERT_STATES = setOf(
        RecoveryStates.PENDING_RECOVERY,
        RecoveryStates.RECOVERING,
        RecoveryStates.RECOVERED_PARTIAL,
        RecoveryStates.FAILED
    )
    private val dateTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val fileTimestampFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US)

    private data class SegmentEntry(
        val path: Path,
        val name: String,
        val size: Long,
        val parsedIndex: Long?,
        val meta: AudioSegmentEntity? = null
    )

    private data class SegmentScanResult(
        val segments: List<SegmentEntry>,
        val skippedInvalid: Int,
        val segDir: Path?
    )

    private fun formatDateTime(ms: Long): String =
        dateTimeFormatter.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

    private fun formatFileTimestamp(ms: Long): String =
        fileTimestampFormatter.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

    private fun safeModeToken(mode: String): String {
        val cleaned = mode.lowercase(Locale.US).replace(Regex("[^a-z0-9_]"), "").take(16)
        return cleaned.ifEmpty { "session" }
    }

    private fun isSafeSessionId(sessionId: String): Boolean =
        sessionId.isNotBlank() &&
            sessionId != "." &&
            sessionId != ".." &&
            !sessionId.contains('/') &&
            !sessionId.contains('\\') &&
            !sessionId.contains('\u0000')

    private fun isSafeSingleFileName(name: String): Boolean =
        name.isNotBlank() &&
            name != "." &&
            name != ".." &&
            !name.contains('/') &&
            !name.contains('\\') &&
            !name.contains("..") &&
            !name.contains('\u0000')

    private fun realChildDir(parent: Path, name: String): Path? {
        val child = parent.resolve(name)
        if (child.parent != parent || child.fileName?.toString() != name) return null
        val attrs = runCatching {
            Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return null
        if (!attrs.isDirectory || attrs.isSymbolicLink || attrs.isOther) return null
        val real = runCatching { child.toRealPath() }.getOrNull() ?: return null
        return real.takeIf { it == child }
    }

    private fun regularFileSizeInDir(candidate: Path, expectedDir: Path): Long? {
        val name = candidate.fileName?.toString() ?: return null
        if (!isSafeSingleFileName(name) || candidate.parent != expectedDir) return null
        val attrs = runCatching {
            Files.readAttributes(candidate, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return null
        if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.isOther) return null
        val size = attrs.size()
        if (size <= 0L) return null
        val real = runCatching { candidate.toRealPath() }.getOrNull() ?: return null
        return size.takeIf { real.parent == expectedDir && real.fileName?.toString() == name }
    }

    private fun resolveSegmentCandidates(
        filesDir: File?,
        session: SessionEntity,
        audioSegments: List<AudioSegmentEntity> = emptyList()
    ): SegmentScanResult {
        if (!isSafeSessionId(session.id)) return SegmentScanResult(emptyList(), 0, null)
        val rootDir = filesDir ?: run {
            val audioPath = session.audioPath?.takeIf { it.isNotBlank() } ?: return SegmentScanResult(emptyList(), 0, null)
            val parent = File(audioPath).absoluteFile.parentFile ?: return SegmentScanResult(emptyList(), 0, null)
            if (parent.name != "recordings") return SegmentScanResult(emptyList(), 0, null)
            parent.parentFile ?: return SegmentScanResult(emptyList(), 0, null)
        }
        val rootReal = runCatching { rootDir.toPath().toRealPath() }.getOrNull()
            ?: return SegmentScanResult(emptyList(), 0, null)
        val sessionsDir = realChildDir(rootReal, "sessions")
            ?: return SegmentScanResult(emptyList(), if (Files.exists(rootReal.resolve("sessions"), LinkOption.NOFOLLOW_LINKS)) 1 else 0, null)
        val sessionDir = realChildDir(sessionsDir, session.id)
            ?: return SegmentScanResult(emptyList(), if (Files.exists(sessionsDir.resolve(session.id), LinkOption.NOFOLLOW_LINKS)) 1 else 0, null)
        val segDir = realChildDir(sessionDir, "segments")
            ?: return SegmentScanResult(emptyList(), if (Files.exists(sessionDir.resolve("segments"), LinkOption.NOFOLLOW_LINKS)) 1 else 0, null)

        val dbByName = linkedMapOf<String, AudioSegmentEntity>()
        for (seg in audioSegments) {
            if (seg.sessionId != session.id) continue
            val segFileName = runCatching { File(seg.filePath).name }.getOrNull() ?: continue
            val parsedFileIdx = SEGMENT_FILE_NAME_REGEX.matchEntire(segFileName)
                ?.groupValues?.getOrNull(1)
                ?.let(SegmentPcmJournal::parseCanonicalSegmentIndex)
                ?: continue
            val realSegPath = runCatching { File(seg.filePath).toPath().toRealPath() }.getOrNull() ?: continue
            if (realSegPath != segDir.resolve(segFileName)) continue
            val prev = dbByName[segFileName]
            val curMatchesIdx = seg.segmentIndex == parsedFileIdx
            val curCommitted = seg.state != AudioSegmentStates.CORRUPT && seg.state != AudioSegmentStates.WRITING
            val curHasRange = hasKnownSampleRange(seg)
            val replace = if (prev == null) {
                true
            } else {
                val prevMatchesIdx = prev.segmentIndex == parsedFileIdx
                val prevCommitted = prev.state != AudioSegmentStates.CORRUPT && prev.state != AudioSegmentStates.WRITING
                val prevHasRange = hasKnownSampleRange(prev)
                when {
                    curMatchesIdx != prevMatchesIdx -> curMatchesIdx
                    curCommitted != prevCommitted -> curCommitted
                    curHasRange != prevHasRange -> curHasRange
                    else -> seg.id < prev.id
                }
            }
            if (replace) {
                dbByName[segFileName] = seg
            }
        }

        val valid = mutableListOf<SegmentEntry>()
        var skippedInvalid = 0
        for (f in segDir.toFile().listFiles().orEmpty()) {
            val path = f.toPath()
            val name = f.name
            val match = SEGMENT_FILE_NAME_REGEX.matchEntire(name)
            if (match == null) {
                skippedInvalid++
                continue
            }
            val size = regularFileSizeInDir(path, segDir)
            if (size == null) {
                skippedInvalid++
                continue
            }
            val parsedIdx = match.groupValues.getOrNull(1)?.let(SegmentPcmJournal::parseCanonicalSegmentIndex)
            if (parsedIdx == null) {
                skippedInvalid++
                continue
            }
            val meta = dbByName[name]
            if (meta != null && meta.segmentIndex != parsedIdx) {
                skippedInvalid++
                continue
            }
            val trailer = M4aTimingTrailer.readVerified(path.toFile())
            if (trailer != null && isConflictingSegmentTrailer(trailer, parsedIdx.toLong(), meta)) {
                skippedInvalid++
                continue
            }
            valid += SegmentEntry(
                path = path,
                name = name,
                size = size,
                parsedIndex = parsedIdx.toLong(),
                meta = meta
            )
        }
        val sorted = valid.sortedWith(
            compareBy<SegmentEntry>(
                { it.meta?.segmentIndex?.toLong() ?: it.parsedIndex ?: Long.MAX_VALUE },
                { it.meta?.let { m -> if (hasKnownSampleRange(m)) m.startSample else null } ?: Long.MAX_VALUE },
                { it.parsedIndex ?: Long.MAX_VALUE },
                { it.name }
            )
        )
        return SegmentScanResult(sorted, skippedInvalid, segDir)
    }

    private fun isConflictingSegmentTrailer(
        trailer: M4aTimingTrailer,
        parsedIdx: Long?,
        meta: AudioSegmentEntity?
    ): Boolean {
        if (trailer.isMainFile) return true
        if (trailer.sampleRate != M4aTimingTrailer.EXPECTED_SAMPLE_RATE) return true
        val index = trailer.segmentIndex
        if (index != null && parsedIdx != null && index.toLong() != parsedIdx) {
            return true
        }
        if (meta != null && index != null && index != meta.segmentIndex) {
            return true
        }
        if (meta != null && hasKnownSampleRange(meta)) {
            val expectedSamples = meta.endSample - meta.startSample
            if (trailer.validSampleCount != expectedSamples) {
                return true
            }
            if (trailer.segmentStartSample != null &&
                (trailer.segmentStartSample != meta.startSample || trailer.segmentEndSample != meta.endSample)
            ) {
                return true
            }
        }
        return false
    }

    private fun hasKnownSampleRange(meta: AudioSegmentEntity?): Boolean =
        meta != null &&
            meta.state != AudioSegmentStates.FINALIZED_ESTIMATED &&
            meta.startSample >= 0L &&
            meta.endSample > meta.startSample

    private fun sampleRangeText(startSample: Long, endSample: Long): String =
        if (startSample >= 0L && endSample > startSample) "[$startSample, $endSample)" else "未知"

    private fun writeUtf8WithSync(file: File, content: String) {
        FileOutputStream(file).use { fos ->
            BufferedOutputStream(fos).use { bos ->
                bos.write(content.toByteArray(Charsets.UTF_8))
                bos.flush()
                fos.fd.sync()
            }
        }
    }

    private fun copyFileVerified(
        file: File,
        expectedBytes: Long,
        zip: ZipOutputStream,
        noFollowLinks: Boolean = false
    ) {
        if (expectedBytes <= 0L) {
            throw IOException("待归档文件为空: ${file.name}")
        }
        val input = if (noFollowLinks) {
            Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        } else {
            file.inputStream()
        }
        val copied = input.use { it.copyTo(zip, bufferSize = 64 * 1024) }
        if (copied <= 0L || copied != expectedBytes || file.length() != expectedBytes) {
            throw IOException("待归档文件读取字节数变化或为空: ${file.name} (expected=$expectedBytes, copied=$copied)")
        }
    }

    private fun writeToTempAndPublish(
        parentDir: File,
        targetFile: File? = null,
        basePrefix: String? = null,
        extension: String? = null,
        writer: (File) -> Unit
    ): File {
        if (!parentDir.exists() && !parentDir.mkdirs() && !parentDir.exists()) {
            throw IOException("无法创建导出目录: ${parentDir.absolutePath}")
        }
        val tmpFile = File.createTempFile(".dkapp_export_", ".tmp", parentDir)
        var published = false
        try {
            writer(tmpFile)
            val destination = if (targetFile != null) {
                Files.move(
                    tmpFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
                targetFile
            } else {
                val prefix = requireNotNull(basePrefix) { "缺少导出文件名前缀" }
                val ext = requireNotNull(extension) { "缺少导出文件扩展名" }
                val candidate = File(parentDir, "${prefix}_${UUID.randomUUID()}.$ext")
                if (Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    throw IOException("导出目标文件已存在: ${candidate.name}")
                }
                Files.move(
                    tmpFile.toPath(),
                    candidate.toPath(),
                    StandardCopyOption.ATOMIC_MOVE
                )
                candidate
            }
            published = true
            return destination
        } finally {
            if (!published) {
                runCatching { Files.deleteIfExists(tmpFile.toPath()) }
            }
        }
    }

    fun export(
        context: Context,
        format: SessionExportFormat,
        session: SessionEntity,
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>,
        pinnedEntities: List<PinnedEntityRecord>,
        attachments: List<File>? = null
    ): File = exportWithResult(
        context = context,
        format = format,
        session = session,
        utterances = utterances,
        speakers = speakers,
        pinnedEntities = pinnedEntities,
        attachments = attachments
    ).file

    fun exportWithResult(
        context: Context,
        format: SessionExportFormat,
        session: SessionEntity,
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>,
        pinnedEntities: List<PinnedEntityRecord>,
        attachments: List<File>? = null,
        audioSegments: List<AudioSegmentEntity> = emptyList(),
        pendingAudioRanges: List<PendingAudioRangeEntity> = emptyList()
    ): SessionExportResult = exportToDirWithResult(
        exportDir = File(context.filesDir, "exports"),
        filesDir = context.filesDir,
        format = format,
        session = session,
        utterances = utterances,
        speakers = speakers,
        pinnedEntities = pinnedEntities,
        attachments = attachments ?: scanSessionAttachments(context.filesDir, session.id),
        audioSegments = audioSegments,
        pendingAudioRanges = pendingAudioRanges
    )

    internal fun exportToDirWithResult(
        exportDir: File,
        filesDir: File?,
        format: SessionExportFormat,
        session: SessionEntity,
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>,
        pinnedEntities: List<PinnedEntityRecord>,
        attachments: List<File> = emptyList(),
        audioSegments: List<AudioSegmentEntity> = emptyList(),
        pendingAudioRanges: List<PendingAudioRangeEntity> = emptyList()
    ): SessionExportResult {
        val stamp = formatFileTimestamp(session.createdAt)
        val basePrefix = "dkapp_${safeModeToken(session.mode)}_${stamp}"
        var audioSummary: ZipAudioArchiveSummary? = null

        val outFile = writeToTempAndPublish(
            parentDir = exportDir,
            basePrefix = basePrefix,
            extension = format.extension
        ) { tmpFile ->
            when (format) {
                SessionExportFormat.MARKDOWN -> {
                    val audioSha = resolveImportedAudioSha256(session, filesDir)
                    writeUtf8WithSync(tmpFile, renderMarkdown(session, utterances, speakers, pinnedEntities, audioSha))
                }
                SessionExportFormat.TEXT -> {
                    val audioSha = resolveImportedAudioSha256(session, filesDir)
                    writeUtf8WithSync(tmpFile, renderPlainText(session, utterances, speakers, audioSha))
                }
                SessionExportFormat.SRT -> {
                    writeUtf8WithSync(tmpFile, renderSrt(utterances, speakers))
                }
                SessionExportFormat.ZIP -> {
                    audioSummary = writeZipToFile(
                        tmpFile = tmpFile,
                        session = session,
                        utterances = utterances,
                        speakers = speakers,
                        pinnedEntities = pinnedEntities,
                        attachments = attachments,
                        filesDir = filesDir,
                        audioSegments = audioSegments,
                        pendingAudioRanges = pendingAudioRanges
                    )
                }
            }
        }
        return SessionExportResult(file = outFile, audioSummary = audioSummary)
    }

    internal fun scanSessionAttachments(filesDir: File, sessionId: String): List<File> {
        if (!isSafeSessionId(sessionId)) return emptyList()
        val rootReal = runCatching { filesDir.toPath().toRealPath() }.getOrNull() ?: return emptyList()
        val sessionsDir = realChildDir(rootReal, "sessions") ?: return emptyList()
        val sessionDir = realChildDir(sessionsDir, sessionId) ?: return emptyList()
        val attDir = realChildDir(sessionDir, "attachments") ?: return emptyList()
        return attDir.toFile().listFiles()
            ?.filter { regularFileSizeInDir(it.toPath(), attDir) != null }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    fun writeZipArchive(
        outFile: File,
        session: SessionEntity,
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>,
        pinnedEntities: List<PinnedEntityRecord>,
        attachments: List<File> = emptyList(),
        audioSegments: List<AudioSegmentEntity> = emptyList(),
        pendingAudioRanges: List<PendingAudioRangeEntity> = emptyList()
    ) {
        val absOut = outFile.absoluteFile
        val parentDir = absOut.parentFile ?: File(".")
        writeToTempAndPublish(
            parentDir = parentDir,
            targetFile = absOut
        ) { tmpFile ->
            writeZipToFile(
                tmpFile = tmpFile,
                session = session,
                utterances = utterances,
                speakers = speakers,
                pinnedEntities = pinnedEntities,
                attachments = attachments,
                filesDir = null,
                audioSegments = audioSegments,
                pendingAudioRanges = pendingAudioRanges
            )
        }
    }

    private fun writeZipToFile(
        tmpFile: File,
        session: SessionEntity,
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>,
        pinnedEntities: List<PinnedEntityRecord>,
        attachments: List<File>,
        filesDir: File?,
        audioSegments: List<AudioSegmentEntity>,
        pendingAudioRanges: List<PendingAudioRangeEntity>
    ): ZipAudioArchiveSummary {
        val audioPath = session.audioPath
        val mainAudioFile = audioPath?.takeIf { it.isNotBlank() }?.let(::File)
        val mainAudioLength = if (mainAudioFile != null &&
            !Files.isSymbolicLink(mainAudioFile.toPath()) &&
            mainAudioFile.exists() &&
            mainAudioFile.isFile
        ) {
            mainAudioFile.length()
        } else {
            0L
        }
        val hasMainAudio = mainAudioLength > 0L
        val knownGaps = pendingAudioRanges
            .filter { it.sessionId == session.id && RecordingSegmentAuditor.isLossGapReason(it.reason) }
            .sortedWith(compareBy<PendingAudioRangeEntity>({ it.startSample }, { it.endSample }, { it.id }))
        val scan = resolveSegmentCandidates(filesDir, session, audioSegments)
        val validSegs = scan.segments
        val skippedInvalid = scan.skippedInvalid
        val archivedMetaIds = validSegs.mapNotNull { it.meta?.id }.toSet()
        val unarchivedDbSegments = audioSegments
            .filter { it.sessionId == session.id && it.state != AudioSegmentStates.MERGED }
            .filter { it.id !in archivedMetaIds }
            .sortedWith(compareBy<AudioSegmentEntity>({ it.segmentIndex }, { it.startSample }))
        val skippedNote = if (skippedInvalid > 0) "（已跳过 $skippedInvalid 个不符合命名/非空/归属或尾标记校验的文件）" else ""

        val summary: ZipAudioArchiveSummary
        val archivedSegments: List<SegmentEntry>
        if (hasMainAudio) {
            val needAlert = session.recoveryState in RECOVERY_ALERT_STATES ||
                validSegs.isNotEmpty() ||
                skippedInvalid > 0 ||
                knownGaps.isNotEmpty() ||
                unarchivedDbSegments.isNotEmpty()
            archivedSegments = validSegs
            val segSuffix = if (validSegs.isNotEmpty()) "，附 ${validSegs.size} 个封口原段" else ""
            val gapSuffix = if (knownGaps.isNotEmpty()) "，已知缺口 ${knownGaps.size} 处" else ""
            val mainNote = if (needAlert) {
                when {
                    session.recoveryState == RecoveryStates.RECOVERED_PARTIAL ->
                        "已归档主音频${segSuffix}（部分恢复：${RecoveryStates.RECOVERED_PARTIAL}）${gapSuffix}，未验证播放完整性$skippedNote"
                    session.recoveryState in RECOVERY_ALERT_STATES ->
                        "已归档主音频${segSuffix}（${session.recoveryState}）${gapSuffix}，未验证播放完整性$skippedNote"
                    validSegs.isNotEmpty() ->
                        "已归档主音频${segSuffix}${gapSuffix}，未验证播放完整性$skippedNote"
                    else ->
                        "已归档主音频${gapSuffix}（存在缺口或未归档分段记录），未验证播放完整性$skippedNote"
                }
            } else {
                null
            }
            summary = ZipAudioArchiveSummary(
                status = ZipAudioArchiveStatus.MAIN_AUDIO,
                archivedSegmentCount = validSegs.size,
                skippedInvalidSegmentCount = skippedInvalid,
                statusNote = mainNote
            )
        } else {
            archivedSegments = validSegs
            val mainReason = if (!audioPath.isNullOrBlank()) "主音频缺失或为空" else "未生成主音频"
            summary = when {
                validSegs.isNotEmpty() -> ZipAudioArchiveSummary(
                    status = ZipAudioArchiveStatus.SEGMENTS_FALLBACK,
                    archivedSegmentCount = validSegs.size,
                    skippedInvalidSegmentCount = skippedInvalid,
                    statusNote = "${mainReason}，已归档 ${validSegs.size} 个符合命名规则的非空分段文件（未合并，未验证播放完整性）$skippedNote"
                )
                !audioPath.isNullOrBlank() ||
                    skippedInvalid > 0 ||
                    knownGaps.isNotEmpty() ||
                    unarchivedDbSegments.isNotEmpty() ||
                    session.recoveryState in RECOVERY_ALERT_STATES -> ZipAudioArchiveSummary(
                    status = ZipAudioArchiveStatus.UNAVAILABLE,
                    archivedSegmentCount = 0,
                    skippedInvalidSegmentCount = skippedInvalid,
                    statusNote = "${mainReason}，且无符合命名规则的非空分段文件，没有可用音频$skippedNote"
                )
                else -> ZipAudioArchiveSummary(
                    status = ZipAudioArchiveStatus.NONE_RECORDED,
                    archivedSegmentCount = 0,
                    skippedInvalidSegmentCount = 0,
                    statusNote = "该会话未记录音频，仅归档文稿与元数据"
                )
            }
        }

        val srtOffsetMs = if (hasMainAudio && mainAudioFile != null) {
            M4aTimingTrailer.readVerified(mainAudioFile)
                ?.takeIf {
                    it.isMainFile &&
                        it.sampleRate == M4aTimingTrailer.EXPECTED_SAMPLE_RATE &&
                        it.validSampleCount > 0L
                }
                ?.let { M4aPlaybackTimeMapper.fromTrailer(it).primingOffsetMs }
                ?: 0L
        } else {
            0L
        }
        val srtOffsetNote = if (srtOffsetMs > 0L) {
            "ZIP 内 transcript.srt 已按已核实主文件尾标记向媒体时间偏移 +${srtOffsetMs} ms（独立 SRT 与数据库保持采集时间）"
        } else {
            "ZIP 内 transcript.srt 保持采集时间（仅配对已核实带前导标记的主文件 audio.m4a 时才向媒体时间偏移）"
        }

        val hasStatusNotice = !summary.statusNote.isNullOrBlank()
        val privateArtifactNotice =
            "未封口残片 .part 与恢复日志 .pcm.wal 未入包且未计入 knownGaps；audio_status.json 中 knownGaps 仅列已登记丢失缺口，不能据此推断数据完整性"
        val riskNotice = if (hasStatusNotice && summary.status != ZipAudioArchiveStatus.NONE_RECORDED) {
            when {
                archivedSegments.isNotEmpty() && hasMainAudio ->
                    "历史无时间线旧合并或未核实主文件可能存在前导/填充差异或缺尾，主文件有效覆盖未核实，请核对 segments/ 原段（$privateArtifactNotice）。"
                archivedSegments.isNotEmpty() ->
                    "未合并为主文件，请核对 segments/ 原段（$privateArtifactNotice）。"
                hasMainAudio ->
                    "主文件覆盖未核实，本归档包无已核验封口原段（$privateArtifactNotice）。"
                else ->
                    "本归档包无可用音频（$privateArtifactNotice）。"
            }
        } else {
            null
        }
        val importedAudioSha = resolveImportedAudioSha256(session, filesDir)
        val markdownBase = renderMarkdown(session, utterances, speakers, pinnedEntities, importedAudioSha)
        val markdownInZip = if (hasStatusNotice) {
            buildString {
                append(markdownBase)
                appendLine("## 录音归档状态")
                appendLine()
                appendLine("- **状态**: `${summary.status.name}`")
                appendLine("- **说明**: ${summary.statusNote}")
                appendLine("- **字幕时间基准**: $srtOffsetNote")
                if (hasMainAudio) {
                    appendLine("- **有效覆盖核实**: 未核实")
                }
                riskNotice?.let { appendLine("- **风险提示**: $it") }
                if (archivedSegments.isNotEmpty()) {
                    val segLines = archivedSegments.joinToString(", ") { seg ->
                        val rangeStr = if (hasKnownSampleRange(seg.meta)) {
                            sampleRangeText(seg.meta!!.startSample, seg.meta.endSample)
                        } else {
                            "未知"
                        }
                        "segments/${seg.name}(采样区间:$rangeStr)"
                    }
                    appendLine("- **已归档分段**: $segLines")
                }
                if (knownGaps.isNotEmpty()) {
                    val gapLines = knownGaps.joinToString(", ") { g ->
                        "${g.reason}@${sampleRangeText(g.startSample, g.endSample)}"
                    }
                    appendLine("- **已知缺口**: $gapLines")
                }
            }
        } else if (srtOffsetMs > 0L) {
            buildString {
                append(markdownBase)
                appendLine("## 字幕时间基准")
                appendLine()
                appendLine("- $srtOffsetNote")
            }
        } else {
            markdownBase
        }

        FileOutputStream(tmpFile).use { fos ->
            BufferedOutputStream(fos).use { bos ->
                ZipOutputStream(bos).use { zip ->
                    zip.putNextEntry(ZipEntry("transcript.md"))
                    zip.write(markdownInZip.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()

                    zip.putNextEntry(ZipEntry("transcript.srt"))
                    zip.write(renderSrt(utterances, speakers, timeOffsetMs = srtOffsetMs).toByteArray(Charsets.UTF_8))
                    zip.closeEntry()

                    zip.putNextEntry(ZipEntry("entities.json"))
                    zip.write(renderEntitiesJson(session, pinnedEntities, speakers, importedAudioSha).toByteArray(Charsets.UTF_8))
                    zip.closeEntry()

                    if (hasMainAudio && mainAudioFile != null) {
                        val audioEntryName = if (session.audioSource == AudioSources.FILE) {
                            val ext = mainAudioFile.extension.lowercase(Locale.US).ifEmpty { "m4a" }
                            "audio.$ext"
                        } else {
                            "audio.m4a"
                        }
                        zip.putNextEntry(ZipEntry(audioEntryName))
                        copyFileVerified(mainAudioFile, mainAudioLength, zip, noFollowLinks = true)
                        zip.closeEntry()
                    }
                    for (seg in archivedSegments) {
                        zip.putNextEntry(ZipEntry("segments/${seg.name}"))
                        copyFileVerified(seg.path.toFile(), seg.size, zip, noFollowLinks = true)
                        zip.closeEntry()
                    }

                    if (hasStatusNotice) {
                        zip.putNextEntry(ZipEntry("audio_status.json"))
                        zip.write(
                            renderAudioStatusJson(
                                session = session,
                                summary = summary,
                                archivedSegments = archivedSegments,
                                knownGaps = knownGaps,
                                unarchivedDbSegments = unarchivedDbSegments,
                                riskNotice = riskNotice,
                                srtOffsetMs = srtOffsetMs,
                                srtOffsetNote = srtOffsetNote
                            ).toByteArray(Charsets.UTF_8)
                        )
                        zip.closeEntry()
                    }

                    val seenNames = hashSetOf<String>()
                    for (att in attachments) {
                        if (!isSafeSingleFileName(att.name)) continue
                        if (Files.isSymbolicLink(att.toPath())) continue
                        if (!att.exists() || !att.isFile) continue
                        val attLength = att.length()
                        if (attLength <= 0L) continue
                        if (!seenNames.add(att.name)) continue
                        zip.putNextEntry(ZipEntry("attachments/${att.name}"))
                        copyFileVerified(att, attLength, zip, noFollowLinks = true)
                        zip.closeEntry()
                    }
                    zip.finish()
                    bos.flush()
                    fos.fd.sync()
                }
            }
        }
        return summary
    }

    private fun renderAudioStatusJson(
        session: SessionEntity,
        summary: ZipAudioArchiveSummary,
        archivedSegments: List<SegmentEntry>,
        knownGaps: List<PendingAudioRangeEntity>,
        unarchivedDbSegments: List<AudioSegmentEntity>,
        riskNotice: String?,
        srtOffsetMs: Long = 0L,
        srtOffsetNote: String? = null
    ): String {
        val statusCode = when (summary.status) {
            ZipAudioArchiveStatus.MAIN_AUDIO -> "MAIN_AUDIO"
            ZipAudioArchiveStatus.SEGMENTS_FALLBACK -> "SEGMENTS_FALLBACK"
            ZipAudioArchiveStatus.UNAVAILABLE -> "AUDIO_UNAVAILABLE"
            ZipAudioArchiveStatus.NONE_RECORDED -> "NO_AUDIO_RECORDED"
        }
        val segmentsJson = JSONArray().apply {
            archivedSegments.forEach { put("segments/${it.name}") }
        }
        val segmentDetailsJson = JSONArray().apply {
            archivedSegments.forEachIndexed { order, seg ->
                val meta = seg.meta
                val rangeKnown = hasKnownSampleRange(meta)
                put(
                    JSONObject()
                        .put("entry", "segments/${seg.name}")
                        .put("order", order)
                        .put("segmentIndex", meta?.segmentIndex ?: seg.parsedIndex ?: JSONObject.NULL)
                        .put("sizeBytes", seg.size)
                        .put("startSample", if (rangeKnown) meta!!.startSample else JSONObject.NULL)
                        .put("endSample", if (rangeKnown) meta!!.endSample else JSONObject.NULL)
                        .put("sampleRangeKnown", rangeKnown)
                        .put("sampleRangeText", if (rangeKnown) sampleRangeText(meta!!.startSample, meta.endSample) else "未知")
                        .put("state", meta?.state ?: "未知")
                )
            }
        }
        val knownGapsJson = JSONArray().apply {
            knownGaps.forEach { g ->
                val rangeKnown = g.startSample >= 0L && g.endSample > g.startSample
                put(
                    JSONObject()
                        .put("id", g.id)
                        .put("reason", g.reason)
                        .put("startSample", if (rangeKnown) g.startSample else JSONObject.NULL)
                        .put("endSample", if (rangeKnown) g.endSample else JSONObject.NULL)
                        .put("sampleRangeText", if (rangeKnown) sampleRangeText(g.startSample, g.endSample) else "未知")
                        .put("startMs", g.startMs)
                        .put("endMs", g.endMs)
                        .put("processingState", g.processingState)
                        .put("failureReason", g.failureReason ?: JSONObject.NULL)
                )
            }
        }
        val unarchivedJson = JSONArray().apply {
            unarchivedDbSegments.forEach { seg ->
                val safeName = runCatching { File(seg.filePath).name }.getOrNull()
                    ?.takeIf { SEGMENT_FILE_NAME_REGEX.matches(it) }
                val rangeKnown = hasKnownSampleRange(seg)
                put(
                    JSONObject()
                        .put("segmentIndex", seg.segmentIndex)
                        .put("fileName", safeName ?: JSONObject.NULL)
                        .put("state", seg.state)
                        .put("sampleRangeText", if (rangeKnown) sampleRangeText(seg.startSample, seg.endSample) else "未知")
                )
            }
        }
        return JSONObject()
            .put("sessionId", session.id)
            .put("status", statusCode)
            .put("mainAudioPathPresent", !session.audioPath.isNullOrBlank())
            .put("mainAudioMissingOrEmpty", !session.audioPath.isNullOrBlank() && summary.status != ZipAudioArchiveStatus.MAIN_AUDIO)
            .put("recoveryState", session.recoveryState)
            .put("coverageVerified", false)
            .put("archivedSegmentCount", archivedSegments.size)
            .put("skippedInvalidSegmentCount", summary.skippedInvalidSegmentCount)
            .put("archivedSegments", segmentsJson)
            .put("segmentDetails", segmentDetailsJson)
            .put("knownGaps", knownGapsJson)
            .put("unarchivedDbSegments", unarchivedJson)
            .put("riskNotice", riskNotice ?: JSONObject.NULL)
            .put("srtTimeOffsetMs", srtOffsetMs)
            .put("srtOffsetNote", srtOffsetNote ?: JSONObject.NULL)
            .put("message", summary.statusNote.orEmpty())
            .toString(2)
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

    internal fun resolveImportedAudioSha256(session: SessionEntity, filesDir: File?): String? {
        if (session.audioSource != AudioSources.FILE) return null
        if (filesDir != null && isSafeSessionId(session.id)) {
            val metaFile = File(filesDir, "sessions/${session.id}/import_meta.json")
            if (metaFile.isFile && metaFile.length() > 0L) {
                val sha = runCatching {
                    JSONObject(metaFile.readText(Charsets.UTF_8)).optString("audioSha256", "").trim().lowercase(Locale.US)
                }.getOrNull()
                if (!sha.isNullOrEmpty() && sha.length == 64) return sha
            }
        }
        val path = session.audioPath?.takeIf { it.isNotBlank() } ?: return null
        val file = File(path)
        return if (file.isFile && file.length() > 0L) {
            runCatching { AudioFileImportDecoder.sha256Hex(file) }.getOrNull()
        } else {
            null
        }
    }

    fun renderMarkdown(
        session: SessionEntity,
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>,
        pinnedEntities: List<PinnedEntityRecord>,
        audioSha256: String? = null
    ): String {
        val speakerMap = speakers.associateBy { it.clusterId }
        val srcTag = if (session.sourceLang.equals("zh_en", ignoreCase = true)) "ZH/EN" else session.sourceLang.uppercase(Locale.US)
        val tgtTag = session.targetLang.uppercase(Locale.US)
        return buildString {
            appendLine("# ${session.title}")
            appendLine()
            appendLine("- **模式**: ${session.mode} | **音源**: ${session.audioSource} | **语种方向**: $srcTag → $tgtTag")
            if (!audioSha256.isNullOrBlank()) {
                appendLine("- **音频指纹 (SHA-256)**: `$audioSha256`")
            }
            appendLine("- **开始时间**: ${formatDateTime(session.createdAt)}")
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
        speakers: List<SpeakerEntity>,
        audioSha256: String? = null
    ): String {
        val speakerMap = speakers.associateBy { it.clusterId }
        return buildString {
            appendLine(session.title)
            appendLine("${formatDateTime(session.createdAt)} · ${formatDuration(session.durationMs)}")
            if (!audioSha256.isNullOrBlank()) {
                appendLine("Audio SHA-256: $audioSha256")
            }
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
    ): String = renderSrt(utterances, speakers, timeOffsetMs = 0L)

    fun renderSrt(
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>,
        timeOffsetMs: Long
    ): String {
        val safeOffset = timeOffsetMs.coerceAtLeast(0L)
        val speakerMap = speakers.associateBy { it.clusterId }
        return buildString {
            utterances.sortedWith(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs }.thenBy { it.id }).forEachIndexed { idx, u ->
                val startMs = u.startMs.coerceAtLeast(0L) + safeOffset
                val endMs = if (u.endMs > u.startMs) u.endMs + safeOffset else startMs + 800L
                val spkName = speakerMap[u.speakerClusterId]?.displayName ?: "说话人 ${u.speakerClusterId}"
                val finalTrans = u.refinedTranslation.ifBlank { u.chineseTranslation }
                appendLine(idx + 1)
                appendLine("${formatSrtTime(startMs)} --> ${formatSrtTime(endMs)}")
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
        speakers: List<SpeakerEntity>,
        audioSha256: String? = null
    ): String {
        val speakersJson = JSONArray().apply {
            speakers.forEach { s ->
                put(
                    JSONObject()
                        .put("clusterId", s.clusterId)
                        .put("displayName", s.displayName)
                        .put("isUserLocked", s.isUserLocked)
                        .put("isSelfVoice", s.isSelfVoice)
                )
            }
        }
        val entitiesJson = JSONArray().apply {
            pinnedEntities.forEach { p ->
                put(
                    JSONObject()
                        .put("id", p.id)
                        .put("utteranceId", p.utteranceId)
                        .put("entityType", p.entityType)
                        .put("rawDanish", p.rawDanish)
                        .put("normalizedDisplay", p.normalizedDisplay)
                        .apply {
                            p.cnyApprox?.let { put("cnyApprox", it) }
                        }
                )
            }
        }
        return JSONObject()
            .put("sessionId", session.id)
            .put("title", session.title)
            .put("mode", session.mode)
            .put("audioSource", session.audioSource)
            .put("sourceLang", session.sourceLang)
            .put("targetLang", session.targetLang)
            .put("createdAt", session.createdAt)
            .put("durationMs", session.durationMs)
            .apply {
                if (!audioSha256.isNullOrBlank()) put("audioSha256", audioSha256)
            }
            .put("speakers", speakersJson)
            .put("pinnedEntities", entitiesJson)
            .toString(2)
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
