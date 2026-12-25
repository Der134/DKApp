package com.dkapp.data.repo

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.dkapp.asr.HacRefinementResult
import com.dkapp.asr.SpeakerClusterInput
import com.dkapp.asr.SpeakerClusteringEngine
import com.dkapp.asr.SpeakerMeta
import com.dkapp.data.db.AudioSegmentEntity
import com.dkapp.data.db.AudioSources
import com.dkapp.data.db.DkAppDatabase
import com.dkapp.data.db.GlossaryTermEntity
import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingFileDeletionEntity
import com.dkapp.data.db.PinnedEntityRecord
import com.dkapp.data.db.QuickPhraseEntity
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SessionModes
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEmbeddingEntity
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.nlp.DanishEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 离线会话与术语/快捷短语仓储（基于 Room WAL 实时逐句落盘，日常音频 7 天滚动清理且星标豁免）。
 */
class SessionRepository(
    context: Context,
    private val db: DkAppDatabase
) {
    private val appContext = context.applicationContext
    private val sessionDao = db.sessionDao()
    private val utteranceDao = db.utteranceDao()
    private val speakerDao = db.speakerDao()
    private val pinnedEntityDao = db.pinnedEntityDao()
    private val glossaryDao = db.glossaryDao()
    private val quickPhraseDao = db.quickPhraseDao()
    private val utteranceEmbeddingDao = db.utteranceEmbeddingDao()
    private val audioSegmentDao = db.audioSegmentDao()
    private val pendingAudioRangeDao = db.pendingAudioRangeDao()
    private val pendingFileDeletionDao = db.pendingFileDeletionDao()

    @Volatile
    var activeSessionIdsProvider: () -> Set<String> = { emptySet() }

    private val storageMutex = Mutex()
    private val mergingSessionIds = ConcurrentHashMap.newKeySet<String>()

    fun isSessionMerging(sessionId: String): Boolean = sessionId in mergingSessionIds

    suspend fun <T> withSessionMergeLock(sessionId: String, block: suspend () -> T): T {
        mergingSessionIds.add(sessionId)
        return try {
            storageMutex.withLock { block() }
        } finally {
            mergingSessionIds.remove(sessionId)
        }
    }

    private val pendingRangePersistStore = object : PendingRangePersistStore {
        override suspend fun insertIgnore(range: PendingAudioRangeEntity): Boolean =
            pendingAudioRangeDao.insertIgnore(range) != -1L
        override suspend fun getById(id: String): PendingAudioRangeEntity? =
            pendingAudioRangeDao.getById(id)
        override suspend fun countPendingRanges(sessionId: String): Int =
            pendingAudioRangeDao.countPendingBySession(sessionId)
        override suspend fun countPendingUtterances(sessionId: String): Int =
            utteranceDao.listUtterancesByTranslationState(sessionId, TranslationStates.PENDING).size
        override suspend fun updatePendingCatchUpCount(sessionId: String, count: Int) =
            sessionDao.updatePendingCatchUpCount(sessionId, count.coerceAtLeast(0))
    }

    private val pendingRangePersister = PendingRangePersister(pendingRangePersistStore)

    private val storageStore = object : SessionStorageStore {
        override val filesRoot: File get() = appContext.filesDir
        override val storageMutex: Mutex get() = this@SessionRepository.storageMutex
        override val fileOps: FileOps get() = DefaultFileOps
        override val activeSessionIdsProvider: () -> Set<String>
            get() = { this@SessionRepository.activeSessionIdsProvider() }

        override suspend fun getSession(sessionId: String): SessionEntity? = sessionDao.getSessionById(sessionId)
        override suspend fun listUtterances(sessionId: String): List<UtteranceEntity> = utteranceDao.listUtterances(sessionId)
        override suspend fun findExpiredUnstarredDailySessions(cutoffMs: Long): List<SessionEntity> =
            sessionDao.findExpiredUnstarredDailySessions(cutoffMs)
        override suspend fun findOrphanOrRecoveringSessions(): List<SessionEntity> =
            sessionDao.findOrphanOrRecoveringSessions()
        override suspend fun listAudioSegments(sessionId: String): List<AudioSegmentEntity> =
            audioSegmentDao.listBySession(sessionId)
        override suspend fun upsertAudioSegment(segment: AudioSegmentEntity) = audioSegmentDao.upsert(segment)
        override suspend fun updateAudioSegmentState(id: String, state: String) =
            audioSegmentDao.updateState(id, state)
        override suspend fun listPendingAudioRanges(sessionId: String): List<PendingAudioRangeEntity> =
            pendingAudioRangeDao.listBySession(sessionId)
        override suspend fun insertPendingAudioRangeIgnore(range: PendingAudioRangeEntity): Boolean =
            pendingAudioRangeDao.insertIgnore(range) != -1L
        override suspend fun listPendingDeletions(): List<PendingFileDeletionEntity> =
            pendingFileDeletionDao.listAll()
        override suspend fun listPendingDeletionsForSession(sessionId: String): List<PendingFileDeletionEntity> =
            pendingFileDeletionDao.listBySession(sessionId)
        override suspend fun upsertPendingDeletion(entry: PendingFileDeletionEntity) =
            pendingFileDeletionDao.upsert(entry)
        override suspend fun recordPendingDeletionFailure(id: String, retryCount: Int, lastError: String?) =
            pendingFileDeletionDao.recordFailure(id, retryCount, lastError)
        override suspend fun deletePendingDeletionById(id: String) = pendingFileDeletionDao.deleteById(id)
        override suspend fun deletePendingDeletionsForSession(sessionId: String) =
            pendingFileDeletionDao.deleteBySession(sessionId)
        override suspend fun updateRecoveryState(sessionId: String, state: String) =
            sessionDao.updateRecoveryState(sessionId, state)
        override suspend fun updateDeleteState(sessionId: String, state: String) =
            sessionDao.updateDeleteState(sessionId, state)
        override suspend fun markSessionRecovered(sessionId: String, endedAt: Long, durationMs: Long, audioPath: String?) =
            sessionDao.markSessionRecovered(sessionId, endedAt, durationMs, audioPath)
        override suspend fun markSessionRecoveredWithState(
            sessionId: String,
            endedAt: Long,
            durationMs: Long,
            audioPath: String?,
            recoveryState: String,
            isRecovered: Int
        ) = sessionDao.markSessionRecoveredWithState(sessionId, endedAt, durationMs, audioPath, recoveryState, isRecovered)
        override suspend fun clearSessionAudioPath(sessionId: String) = sessionDao.clearSessionAudioPath(sessionId)
        override suspend fun deleteSessionRow(sessionId: String) = sessionDao.deleteSessionById(sessionId)
        override suspend fun updatePendingCatchUpCount(sessionId: String, count: Int) =
            sessionDao.updatePendingCatchUpCount(sessionId, count)
        override suspend fun <T> runInTransaction(block: suspend () -> T): T = db.withTransaction { block() }
    }

    private val storageCoordinator = SessionStorageCoordinator(
        store = storageStore,
        muxer = AndroidM4aProbeAndMuxer
    )

    fun sessionSegmentsDir(sessionId: String): File =
        File(appContext.filesDir, "sessions/$sessionId/segments").apply { mkdirs() }

    suspend fun upsertAudioSegment(segment: AudioSegmentEntity) = audioSegmentDao.upsert(segment)

    suspend fun updateAudioSegmentState(id: String, state: String) = audioSegmentDao.updateState(id, state)

    suspend fun listAudioSegments(sessionId: String): List<AudioSegmentEntity> =
        audioSegmentDao.listBySession(sessionId)

    suspend fun upsertPendingAudioRange(range: PendingAudioRangeEntity) = pendingAudioRangeDao.upsert(range)

    suspend fun insertPendingAudioRangeIgnore(range: PendingAudioRangeEntity): Boolean =
        pendingAudioRangeDao.insertIgnore(range) != -1L

    suspend fun persistPendingAudioRangeChecked(range: PendingAudioRangeEntity): PendingRangePersistResult =
        pendingRangePersister.persist(range)

    suspend fun getPendingAudioRangeById(id: String): PendingAudioRangeEntity? =
        pendingAudioRangeDao.getById(id)

    fun observePendingAudioRanges(sessionId: String): Flow<List<PendingAudioRangeEntity>> =
        pendingAudioRangeDao.observeBySession(sessionId)

    suspend fun listAllPendingAudioRanges(sessionId: String): List<PendingAudioRangeEntity> =
        pendingAudioRangeDao.listBySession(sessionId)

    suspend fun assignPendingAudioRangeLanguageIfUnknown(
        id: String,
        sourceLang: String,
        targetLang: String? = null
    ): Boolean = pendingAudioRangeDao.assignLanguageIfUnknown(
        id = id,
        sourceLang = sourceLang,
        targetLang = targetLang,
        updatedAt = System.currentTimeMillis()
    ) > 0

    suspend fun listPendingAudioRanges(sessionId: String): List<PendingAudioRangeEntity> =
        pendingAudioRangeDao.listPendingBySession(sessionId)

    suspend fun getUtteranceById(utteranceId: String): UtteranceEntity? =
        utteranceDao.getById(utteranceId)

    suspend fun <T> runInTransaction(block: suspend () -> T): T = db.withTransaction { block() }

    suspend fun markSessionRecoveredWithState(
        sessionId: String,
        endedAt: Long,
        durationMs: Long,
        audioPath: String?,
        recoveryState: String,
        isRecovered: Int
    ) = sessionDao.markSessionRecoveredWithState(sessionId, endedAt, durationMs, audioPath, recoveryState, isRecovered)

    suspend fun updatePendingAudioRangeState(id: String, state: String, failureReason: String?) {
        pendingAudioRangeDao.updateState(id, state, failureReason, System.currentTimeMillis())
    }

    suspend fun countPendingAudioRanges(sessionId: String): Int =
        pendingAudioRangeDao.countPendingBySession(sessionId)

    suspend fun listPendingAudioSessionIds(): List<String> =
        pendingAudioRangeDao.listPendingSessionIds()

    suspend fun updateRecoveryState(sessionId: String, state: String) =
        sessionDao.updateRecoveryState(sessionId, state)

    suspend fun updateSessionAudioSource(sessionId: String, audioSource: String) =
        sessionDao.updateSessionAudioSource(sessionId, audioSource)

    suspend fun updateSessionAudioPath(sessionId: String, audioPath: String?) =
        sessionDao.updateSessionAudioPath(sessionId, audioPath)

    suspend fun recoverOrphanSessions(): RecoveryReport = withContext(Dispatchers.IO) {
        storageCoordinator.recoverAll()
    }

    suspend fun enqueueTempDeletion(entry: PendingFileDeletionEntity) {
        pendingFileDeletionDao.upsert(entry)
    }

    fun probeAndMergeSegments(segments: List<File>, outputTmp: File): M4aProbeResult =
        AndroidM4aProbeAndMuxer.mergeSegments(segments, outputTmp)

    fun probeAndMergeSegmentsTimeline(segments: List<M4aMergeSegment>, outputTmp: File): M4aProbeResult =
        AndroidM4aProbeAndMuxer.mergeSegmentsTimeline(segments, outputTmp)

    fun probeM4a(file: File): M4aProbeResult = AndroidM4aProbeAndMuxer.probe(file)

    fun recordingsDir(): File = File(appContext.filesDir, "recordings").apply { mkdirs() }

    fun sessionAttachmentsDir(sessionId: String): File =
        File(appContext.filesDir, "sessions/$sessionId/attachments").apply { mkdirs() }

    fun preMeetingStagingDir(): File =
        File(appContext.filesDir, "sessions/_premeeting_staging").apply { mkdirs() }

    fun listSessionAttachments(sessionId: String): List<File> {
        val dir = File(appContext.filesDir, "sessions/$sessionId/attachments")
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter {
                it.isFile && it.length() > 0L && it.extension.lowercase(Locale.US) in setOf("jpg", "jpeg", "png", "webp")
            }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    suspend fun saveSessionAttachmentFromUri(sessionId: String, uri: Uri): File? = withContext(Dispatchers.IO) {
        copyImageUriToDir(uri, sessionAttachmentsDir(sessionId))
    }

    suspend fun stagePreMeetingAttachmentFromUri(uri: Uri): File? = withContext(Dispatchers.IO) {
        copyImageUriToDir(uri, preMeetingStagingDir())
    }

    suspend fun commitStagedAttachmentsToSession(stagedFiles: List<File>, sessionId: String): List<File> =
        withContext(Dispatchers.IO) {
            if (stagedFiles.isEmpty()) return@withContext emptyList()
            val dstDir = sessionAttachmentsDir(sessionId)
            val saved = mutableListOf<File>()
            for (src in stagedFiles) {
                if (!src.exists() || !src.isFile || src.length() <= 0L) continue
                val dst = File(dstDir, src.name)
                runCatching {
                    src.copyTo(dst, overwrite = true)
                    src.delete()
                    saved += dst
                }
            }
            saved
        }

    private fun copyImageUriToDir(uri: Uri, targetDir: File): File? = runCatching {
        val mime = appContext.contentResolver.getType(uri).orEmpty().lowercase(Locale.US)
        val ext = when {
            mime.contains("png") -> "png"
            mime.contains("webp") -> "webp"
            else -> "jpg"
        }
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outFile = File(targetDir, "ocr_${ts}_${UUID.randomUUID().toString().take(4)}.$ext")
        appContext.contentResolver.openInputStream(uri)?.use { input ->
            outFile.outputStream().use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: return@runCatching null
        if (outFile.exists() && outFile.length() > 0L) outFile else {
            outFile.delete()
            null
        }
    }.getOrNull()

    fun observeSession(sessionId: String): Flow<SessionEntity?> = sessionDao.observeSession(sessionId)

    fun observeUtterances(sessionId: String): Flow<List<UtteranceEntity>> = utteranceDao.observeUtterances(sessionId)

    fun observePinnedEntities(sessionId: String): Flow<List<PinnedEntityRecord>> = pinnedEntityDao.observePinnedEntities(sessionId)

    fun observeSpeakers(sessionId: String): Flow<List<SpeakerEntity>> = speakerDao.observeSpeakers(sessionId)

    fun observeAllSessions(): Flow<List<SessionEntity>> = sessionDao.observeAllSessions()

    fun observeAllGlossaryTerms(): Flow<List<GlossaryTermEntity>> = glossaryDao.observeAllTerms()

    fun observeQuickPhrases(): Flow<List<QuickPhraseEntity>> = quickPhraseDao.observeAllPhrases()

    suspend fun createSession(
        mode: String = SessionModes.DAILY,
        audioSource: String = AudioSources.MIC,
        customTitle: String? = null,
        glossarySnapshotJson: String = "[]",
        sourceLang: String = "da",
        targetLang: String = "zh"
    ): SessionEntity = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val labelFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        val prefix = if (mode == SessionModes.MEETING) "会议" else "日常对话"
        val finalTitle = customTitle?.trim()?.takeIf { it.isNotEmpty() } ?: "$prefix ${labelFmt.format(Date(now))}"
        val audioFile = File(recordingsDir(), "rec_${now}_${id.take(6)}.m4a")
        val entity = SessionEntity(
            id = id,
            mode = mode,
            audioSource = audioSource,
            title = finalTitle,
            createdAt = now,
            audioPath = audioFile.absolutePath,
            glossarySnapshotJson = glossarySnapshotJson,
            sourceLang = sourceLang,
            targetLang = targetLang
        )
        sessionDao.upsertSession(entity)
        entity
    }

    /**
     * C14a：创建离线导入音频会话（零 DB schema 变更，复用 IMPORTED / FILE 常量，并在会话目录保存 import_meta.json 指纹）。
     */
    suspend fun createImportedSession(
        sessionId: String,
        audioFile: File,
        audioSha256Hex: String,
        durationMs: Long,
        title: String,
        sourceLang: String = "da",
        targetLang: String = "zh",
        glossarySnapshotJson: String = "[]",
        originalFileName: String? = null
    ): SessionEntity = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val safeTitle = title.trim().ifEmpty { "导入音频" }
        val entity = SessionEntity(
            id = sessionId,
            mode = SessionModes.IMPORTED,
            audioSource = AudioSources.FILE,
            title = safeTitle,
            createdAt = now,
            endedAt = null,
            durationMs = durationMs.coerceAtLeast(0L),
            audioPath = audioFile.absolutePath,
            glossarySnapshotJson = glossarySnapshotJson,
            sourceLang = sourceLang,
            targetLang = targetLang
        )
        sessionDao.upsertSession(entity)
        try {
            val metaDir = File(appContext.filesDir, "sessions/$sessionId").apply { mkdirs() }
            val metaJson = org.json.JSONObject()
                .put("sessionId", sessionId)
                .put("audioSha256", audioSha256Hex.lowercase(Locale.US))
                .put("originalFileName", originalFileName ?: audioFile.name)
                .put("sizeBytes", audioFile.length())
                .put("audioPath", audioFile.absolutePath)
                .put("importedAtMs", now)
            File(metaDir, "import_meta.json").writeText(metaJson.toString(2), Charsets.UTF_8)
        } catch (t: Throwable) {
            runCatching { sessionDao.deleteSessionById(sessionId) }
            throw t
        }
        entity
    }

    suspend fun getSession(sessionId: String): SessionEntity? = sessionDao.getSessionById(sessionId)

    suspend fun finishSession(sessionId: String, durationMs: Long) {
        sessionDao.finishSession(sessionId, System.currentTimeMillis(), durationMs)
    }

    /**
     * 日常模式中途无损升级为会议模式：不中断录音、保留同一 sessionId 与音频文件。
     */
    suspend fun upgradeSessionToMeeting(sessionId: String) {
        sessionDao.updateSessionMode(sessionId, SessionModes.MEETING)
    }

    suspend fun toggleStarred(sessionId: String, starred: Boolean) {
        sessionDao.updateSessionStarred(sessionId, starred)
    }

    suspend fun updateSessionLanguagePair(sessionId: String, sourceLang: String, targetLang: String) {
        sessionDao.updateSessionLanguagePair(sessionId, sourceLang, targetLang)
    }

    suspend fun markSessionRefinedBy7b(sessionId: String, refined: Boolean) {
        sessionDao.updateSessionRefinedBy7b(sessionId, refined)
    }

    suspend fun updateUtteranceRefinedTranslation(utteranceId: String, refinedTranslation: String) {
        utteranceDao.updateRefinedTranslation(utteranceId, refinedTranslation)
    }

    suspend fun upsertUtterance(utterance: UtteranceEntity) {
        utteranceDao.upsertUtterance(utterance)
    }

    suspend fun replacePinnedEntitiesForUtterance(
        sessionId: String,
        utteranceId: String,
        entities: List<DanishEntity>
    ) {
        replacePinnedEntitiesAtomically(
            sessionId = sessionId,
            utteranceId = utteranceId,
            entities = entities,
            runInTransaction = { block -> db.withTransaction { block() } },
            deleteByUtterance = { id -> pinnedEntityDao.deleteByUtterance(id) },
            insertAll = { records -> pinnedEntityDao.insertAll(records) }
        )
    }

    suspend fun listDefaultGlossaryTerms(): List<GlossaryTermEntity> = glossaryDao.listDefaultEnabledTerms()

    suspend fun listAllGlossaryTerms(): List<GlossaryTermEntity> = glossaryDao.listAllTerms()

    suspend fun upsertGlossaryTerm(term: GlossaryTermEntity) {
        glossaryDao.upsert(term)
    }

    suspend fun upsertGlossaryTerms(terms: List<GlossaryTermEntity>) {
        if (terms.isNotEmpty()) glossaryDao.upsertAll(terms)
    }

    suspend fun setGlossaryTermEnabled(id: String, enabled: Boolean) {
        glossaryDao.setEnabled(id, enabled)
    }

    suspend fun deleteGlossaryTerm(id: String) {
        glossaryDao.deleteById(id)
    }

    suspend fun listUtterances(sessionId: String): List<UtteranceEntity> = utteranceDao.listUtterances(sessionId)

    suspend fun countUtterances(sessionId: String): Int = utteranceDao.countBySession(sessionId)

    fun deleteImportedSessionMetaIfExists(sessionId: String): Boolean = runCatching {
        val sessionsRoot = File(appContext.filesDir, "sessions").canonicalFile
        val sessionDir = File(sessionsRoot, sessionId)
        val sessionDirPath = sessionDir.toPath()
        if (java.nio.file.Files.isSymbolicLink(sessionDirPath)) return@runCatching false
        val canonicalSessionDir = sessionDir.canonicalFile
        if (canonicalSessionDir.parentFile != sessionsRoot) return@runCatching false

        val metaFile = File(canonicalSessionDir, "import_meta.json")
        var deletedAny = false
        if (metaFile.exists() && !java.nio.file.Files.isSymbolicLink(metaFile.toPath())) {
            val canonicalMeta = metaFile.canonicalFile
            if (canonicalMeta.parentFile == canonicalSessionDir && canonicalMeta.isFile) {
                deletedAny = canonicalMeta.delete()
            }
        }
        if (canonicalSessionDir.exists() && canonicalSessionDir.isDirectory) {
            val remaining = canonicalSessionDir.listFiles()
            if (remaining != null && remaining.isEmpty()) {
                canonicalSessionDir.delete()
            }
        }
        deletedAny
    }.getOrDefault(false)

    suspend fun listPendingUtterances(sessionId: String): List<UtteranceEntity> =
        utteranceDao.listUtterancesByTranslationState(sessionId, TranslationStates.PENDING)

    suspend fun listFailedUtterances(sessionId: String): List<UtteranceEntity> =
        utteranceDao.listUtterancesByTranslationState(sessionId, TranslationStates.FAILED)

    /**
     * C05：仅在用户显式重试时将空译失败句原子转回 PENDING 并同步待补计数，
     * 避免自动后台补处理在永久失败句上无限循环，且保留已有译文/人工修订与其他字段。
     */
    suspend fun requeueFailedUtterancesForRetry(sessionId: String): Int = db.withTransaction {
        val failed = utteranceDao.listUtterancesByTranslationState(sessionId, TranslationStates.FAILED)
        val retryable = selectRetryableFailedUtterances(failed)
        if (retryable.isEmpty()) return@withTransaction 0
        for (u in retryable) {
            utteranceDao.upsertUtterance(
                u.copy(
                    translationState = TranslationStates.PENDING,
                    failureReason = preservePinnedFailureReasons(u.failureReason)
                )
            )
        }
        val pendingTotal = pendingAudioRangeDao.countPendingBySession(sessionId) +
            utteranceDao.listUtterancesByTranslationState(sessionId, TranslationStates.PENDING).size
        sessionDao.updatePendingCatchUpCount(sessionId, pendingTotal.coerceAtLeast(0))
        retryable.size
    }

    suspend fun updatePendingCatchUpCount(sessionId: String, count: Int) {
        sessionDao.updatePendingCatchUpCount(sessionId, count.coerceAtLeast(0))
    }

    suspend fun listPinnedEntities(sessionId: String): List<PinnedEntityRecord> =
        pinnedEntityDao.listPinnedEntities(sessionId)

    suspend fun dismissPinnedEntity(id: String) {
        pinnedEntityDao.dismissEntity(id)
    }

    suspend fun listSpeakers(sessionId: String): List<SpeakerEntity> = speakerDao.listSpeakers(sessionId)

    suspend fun upsertSpeaker(speaker: SpeakerEntity) {
        speakerDao.upsert(speaker)
    }

    suspend fun markUtteranceKeywordAlerted(utteranceId: String) {
        utteranceDao.updateKeywordAlerted(utteranceId, true)
    }

    suspend fun renameSpeakerAndLock(sessionId: String, clusterId: String, displayName: String) {
        val trimmed = displayName.trim()
        if (trimmed.isEmpty()) return
        if (speakerDao.listSpeakers(sessionId).none { it.clusterId == clusterId }) {
            speakerDao.upsert(
                SpeakerEntity(
                    sessionId = sessionId,
                    clusterId = clusterId,
                    displayName = trimmed,
                    colorHex = SpeakerClusteringEngine.colorForClusterId(clusterId),
                    isUserLocked = true
                )
            )
        } else {
            speakerDao.renameAndLockSpeaker(sessionId, clusterId, trimmed)
        }
    }

    /**
     * P13：批量事务覆写句级纯净声纹向量（< 1.25s 短句可传 null 洗掉旧脏向量）。
     */
    suspend fun updateUtteranceEmbeddingsBatch(updates: Map<String, ByteArray?>) {
        if (updates.isEmpty()) return
        db.withTransaction {
            for ((uttId, blob) in updates) {
                utteranceDao.updateEmbeddingBlob(uttId, blob)
            }
        }
    }

    /**
     * 运行会后全局 HAC 质心层次声纹精修，并将最终簇归属与说话人表事务落盘。
     */
    suspend fun refineSessionSpeakersWithHac(
        sessionId: String,
        targetSpeakerCount: Int? = null
    ): HacRefinementResult = withContext(Dispatchers.Default) {
        val utterances = utteranceDao.listUtterances(sessionId)
        val existingSpeakers = speakerDao.listSpeakers(sessionId).map { spk ->
            SpeakerMeta(
                clusterId = spk.clusterId,
                displayName = spk.displayName,
                colorHex = spk.colorHex,
                isUserLocked = spk.isUserLocked,
                isSelfVoice = spk.isSelfVoice
            )
        }
        val inputs = utterances.map { u ->
            SpeakerClusterInput(
                utteranceId = u.id,
                seqIndex = u.seqIndex,
                currentClusterId = u.speakerClusterId,
                embedding = SpeakerClusteringEngine.bytesToFloatArray(u.embeddingBlob),
                durationMs = (u.endMs - u.startMs).coerceAtLeast(0L)
            )
        }
        val result = SpeakerClusteringEngine.refineSpeakersHac(
            utterances = inputs,
            existingSpeakers = existingSpeakers,
            targetSpeakerCount = targetSpeakerCount
        )
        val entities = result.speakers.map { m ->
            SpeakerEntity(
                sessionId = sessionId,
                clusterId = m.clusterId,
                displayName = m.displayName,
                colorHex = m.colorHex,
                isUserLocked = m.isUserLocked,
                isSelfVoice = m.isSelfVoice
            )
        }
        applyRefinedSpeakers(sessionId, result.utteranceToCluster, entities)
        result
    }

    /**
     * 事务写入会后 HAC 层次聚类精修结果，保证说话人列表与语句归属原子同步。
     */
    suspend fun applyRefinedSpeakers(
        sessionId: String,
        utteranceToCluster: Map<String, String>,
        finalSpeakers: List<SpeakerEntity>
    ) {
        db.withTransaction {
            for ((uttId, cid) in utteranceToCluster) {
                utteranceDao.updateSpeakerCluster(uttId, cid)
            }
            speakerDao.deleteBySession(sessionId)
            if (finalSpeakers.isNotEmpty()) {
                speakerDao.upsertAll(finalSpeakers)
            }
        }
    }

    suspend fun updateSessionTitle(sessionId: String, title: String) {
        val clean = title.trim()
        if (clean.isNotEmpty()) sessionDao.updateSessionTitle(sessionId, clean)
    }

    suspend fun deleteSession(sessionId: String): DeleteSessionResult = withContext(Dispatchers.IO) {
        storageCoordinator.deleteSession(sessionId)
    }

    suspend fun saveCustomQuickPhrase(
        category: String,
        chineseText: String,
        danishText: String,
        languageCode: String? = null
    ) {
        val now = System.currentTimeMillis()
        val phrase = QuickPhraseEntity(
            id = QuickPhraseCachePolicy.buildCustomPhraseId(
                languageCode = languageCode,
                nowMs = now,
                uniqueSuffix = UUID.randomUUID().toString().take(4)
            ),
            category = category.ifBlank { "日常" },
            chineseText = chineseText.trim(),
            cachedDanishText = danishText.trim(),
            sortOrder = 1000 + (now % 100_000).toInt()
        )
        quickPhraseDao.upsert(phrase)
    }

    /**
     * 初始化默认离线高频丹麦语快捷短语库（仅在空表时写入一次）。
     */
    suspend fun ensureDefaultQuickPhrases() = withContext(Dispatchers.IO) {
        if (quickPhraseDao.count() > 0) return@withContext
        val defaults = listOf(
            QuickPhraseEntity("qp_1", "日常", "不好意思，请您再说一遍，说慢一点可以吗？", "Undskyld, vil du ikke godt gentage det lidt langsommere?", 1),
            QuickPhraseEntity("qp_2", "日常", "我在学丹麦语，请您用简单一点的丹麦语或让我看中文翻译。", "Jeg er ved at lære dansk. Kan vi tage det helt stille og roligt?", 2),
            QuickPhraseEntity("qp_3", "日常", "请问您能把时间或数字写下来给我确认一下吗？", "Kan du skrive tidspunktet eller beløbet ned for mig?", 3),
            QuickPhraseEntity("qp_4", "出行", "请问去哥本哈根中央车站怎么走？", "Hvordan kommer man til Københavns Hovedbanegård?", 4),
            QuickPhraseEntity("qp_5", "出行", "这班火车或地铁在下一站停吗？", "Stopper det her tog på næste station?", 5),
            QuickPhraseEntity("qp_6", "出行", "我想买一张去这里的单程票，请刷卡支付。", "Jeg vil gerne købe en enkeltbillet hertil med kort.", 6),
            QuickPhraseEntity("qp_7", "出行", "请问厕所在哪里？", "Undskyld, hvor ligger toilettet?", 7),
            QuickPhraseEntity("qp_8", "餐饮", "麻烦给我一杯温水或咖啡，谢谢。", "Må jeg bede om et glas vand eller en kop kaffe, tak?", 8),
            QuickPhraseEntity("qp_9", "餐饮", "我对花生和坚果过敏，这道菜里面有吗？", "Jeg er allergisk over for nødder. Er der nødder i denne ret?", 9),
            QuickPhraseEntity("qp_10", "餐饮", "麻烦结账，我想用银行卡付款。", "Må vi bede om regningen? Jeg vil gerne betale med kort.", 10),
            QuickPhraseEntity("qp_11", "就医", "我有点不舒服，这里有药店或急诊诊所吗？", "Jeg har det ikke så godt. Hvor er det nærmeste apotek eller lægevagt?", 11),
            QuickPhraseEntity("qp_12", "就医", "请问这个药每天需要吃几次？", "Hvor mange gange om dagen skal jeg tage denne medicin?", 12),
            QuickPhraseEntity("qp_13", "会议", "不好意思打断一下，您刚才提到的具体时间是几点几分？", "Undskyld jeg afbryder, hvilket præcist klokkeslæt mente du lige før?", 13),
            QuickPhraseEntity("qp_14", "会议", "我们可以先确认一下第几周交付吗？", "Kan vi lige bekræfte, hvilken uge vi leverer i?", 14)
        )
        quickPhraseDao.upsertAll(defaults)
    }

    /**
     * 清理超过 [retentionDays] 天的非星标日常模式 M4A 音频文件，但永久保留文字记录。
     */
    suspend fun listAllSessionsSnapshot(): List<SessionEntity> = sessionDao.listAllSessions()

    suspend fun listAllUtterances(): List<UtteranceEntity> = utteranceDao.listAllUtterances()

    suspend fun listUtterancesByIds(ids: List<String>): List<UtteranceEntity> {
        if (ids.isEmpty()) return emptyList()
        return ids.distinct().chunked(200).flatMap { chunk -> utteranceDao.listByIds(chunk) }
    }

    suspend fun listAllUtteranceEmbeddings(): List<UtteranceEmbeddingEntity> = utteranceEmbeddingDao.listAll()

    suspend fun listUtteranceEmbeddingsBySession(sessionId: String): List<UtteranceEmbeddingEntity> =
        utteranceEmbeddingDao.listBySession(sessionId)

    suspend fun upsertUtteranceEmbedding(entity: UtteranceEmbeddingEntity) {
        utteranceEmbeddingDao.upsert(entity)
    }

    suspend fun cleanupExpiredDailyAudio(retentionDays: Int = 7): CleanupAudioResult = withContext(Dispatchers.IO) {
        storageCoordinator.cleanupExpiredDailyAudio(retentionDays)
    }
}

/**
 * C14：先完成钉选实体列表构建，再在单个 Room 事务内原子执行删插；保留空列表清空语义。
 */
internal suspend fun replacePinnedEntitiesAtomically(
    sessionId: String,
    utteranceId: String,
    entities: List<DanishEntity>,
    runInTransaction: suspend (suspend () -> Unit) -> Unit,
    deleteByUtterance: suspend (String) -> Unit,
    insertAll: suspend (List<PinnedEntityRecord>) -> Unit
) {
    val pinned = entities.filter { it.shouldPin }.mapIndexed { idx, ent ->
        PinnedEntityRecord(
            id = "${utteranceId}_e$idx",
            sessionId = sessionId,
            utteranceId = utteranceId,
            entityType = ent.type.name,
            rawDanish = ent.rawDanish,
            normalizedDisplay = ent.normalizedDisplay,
            cnyApprox = ent.cnyApprox
        )
    }
    runInTransaction {
        deleteByUtterance(utteranceId)
        if (pinned.isNotEmpty()) {
            insertAll(pinned)
        }
    }
}

/**
 * C10：无须修改数据库表结构，通过短语 ID 前缀识别 cachedDanishText 的真实语种：
 * - 内置 `qp_*` 默认为丹麦语（若未来扩展 `qp_en_*` 则为英语）；
 * - 新收藏自定义短语按 `custom_da_*` / `custom_en_*` 显式区分；
 * - 历史 `custom_<ts>` 未记录语种，返回 null 交由调用方提示重新翻译，严禁错用或错播。
 */
object QuickPhraseCachePolicy {
    fun normalizeSupportedLanguageCode(languageCode: String?): String? =
        when (languageCode?.trim()?.lowercase(Locale.US)) {
            "da" -> "da"
            "en" -> "en"
            else -> null
        }

    fun buildCustomPhraseId(languageCode: String?, nowMs: Long, uniqueSuffix: String): String {
        val norm = normalizeSupportedLanguageCode(languageCode)
        val suffix = uniqueSuffix.trim().takeIf { it.isNotEmpty() }?.let { "_$it" }.orEmpty()
        return if (norm != null) {
            "custom_${norm}_${nowMs}${suffix}"
        } else {
            "custom_${nowMs}${suffix}"
        }
    }

    fun resolveCachedLanguageCode(phrase: QuickPhraseEntity): String? =
        resolveCachedLanguageCode(phrase.id)

    fun resolveCachedLanguageCode(phraseId: String): String? = when {
        phraseId.startsWith("custom_en_") -> "en"
        phraseId.startsWith("custom_da_") -> "da"
        phraseId.startsWith("qp_en_") -> "en"
        phraseId.startsWith("qp_") -> "da"
        else -> null
    }
}

fun preservePinnedFailureReasons(existingFailureReason: String?): String? =
    existingFailureReason
        ?.split(";")
        ?.map { it.trim() }
        ?.filter { it.startsWith("PINNED_ENTITIES_FAILED:") }
        ?.distinct()
        ?.joinToString(";")
        ?.ifBlank { null }

/**
 * C05：仅筛选用户显式重试时可安全重入 PENDING 的空译失败句，绝不覆盖已有译文或人工修订。
 */
fun selectRetryableFailedUtterances(failed: List<UtteranceEntity>): List<UtteranceEntity> =
    failed.filter { u ->
        u.translationState == TranslationStates.FAILED &&
            u.danishCorrected.isNotBlank() &&
            u.chineseTranslation.isBlank()
    }
