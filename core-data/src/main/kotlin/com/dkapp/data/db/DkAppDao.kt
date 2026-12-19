package com.dkapp.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SessionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSession(session: SessionEntity)

    @Query("SELECT * FROM sessions WHERE id = :sessionId LIMIT 1")
    suspend fun getSessionById(sessionId: String): SessionEntity?

    @Query("SELECT * FROM sessions WHERE id = :sessionId LIMIT 1")
    fun observeSession(sessionId: String): Flow<SessionEntity?>

    @Query("SELECT * FROM sessions ORDER BY createdAt DESC")
    fun observeAllSessions(): Flow<List<SessionEntity>>

    @Query("SELECT * FROM sessions ORDER BY createdAt DESC")
    suspend fun listAllSessions(): List<SessionEntity>

    @Query("UPDATE sessions SET mode = :newMode WHERE id = :sessionId")
    suspend fun updateSessionMode(sessionId: String, newMode: String)

    @Query("UPDATE sessions SET title = :title WHERE id = :sessionId")
    suspend fun updateSessionTitle(sessionId: String, title: String)

    @Query("UPDATE sessions SET isStarred = :starred WHERE id = :sessionId")
    suspend fun updateSessionStarred(sessionId: String, starred: Boolean)

    @Query("UPDATE sessions SET endedAt = :endedAt, durationMs = :durationMs WHERE id = :sessionId")
    suspend fun finishSession(sessionId: String, endedAt: Long, durationMs: Long)

    @Query("UPDATE sessions SET audioPath = NULL WHERE id = :sessionId")
    suspend fun clearSessionAudioPath(sessionId: String)

    @Query("DELETE FROM sessions WHERE id = :sessionId")
    suspend fun deleteSessionById(sessionId: String)

    @Query(
        "SELECT * FROM sessions WHERE mode = 'DAILY' AND isStarred = 0 AND audioPath IS NOT NULL " +
            "AND endedAt IS NOT NULL AND endedAt < :cutoffMs " +
            "AND recoveryState NOT IN ('PENDING_RECOVERY', 'RECOVERING', 'RECOVERED_PARTIAL', 'FAILED') " +
            "AND deleteState = 'NONE' AND pendingCatchUpCount = 0 " +
            "AND NOT EXISTS (SELECT 1 FROM pending_audio_ranges p WHERE p.sessionId = sessions.id AND p.processingState = 'PENDING_AUDIO')"
    )
    suspend fun findExpiredUnstarredDailySessions(cutoffMs: Long): List<SessionEntity>

    @Query(
        "SELECT * FROM sessions WHERE (endedAt IS NULL OR recoveryState IN ('PENDING_RECOVERY', 'RECOVERING')) " +
            "AND deleteState != 'PENDING_DELETE'"
    )
    suspend fun findOrphanOrRecoveringSessions(): List<SessionEntity>

    @Query("UPDATE sessions SET recoveryState = :state WHERE id = :sessionId")
    suspend fun updateRecoveryState(sessionId: String, state: String)

    @Query("UPDATE sessions SET deleteState = :state WHERE id = :sessionId")
    suspend fun updateDeleteState(sessionId: String, state: String)

    @Query(
        "UPDATE sessions SET endedAt = :endedAt, durationMs = :durationMs, audioPath = :audioPath, " +
            "isRecovered = 1, recoveryState = 'RECOVERED' WHERE id = :sessionId"
    )
    suspend fun markSessionRecovered(sessionId: String, endedAt: Long, durationMs: Long, audioPath: String?)

    @Query(
        "UPDATE sessions SET endedAt = :endedAt, durationMs = :durationMs, audioPath = :audioPath, " +
            "isRecovered = :isRecovered, recoveryState = :recoveryState WHERE id = :sessionId"
    )
    suspend fun markSessionRecoveredWithState(
        sessionId: String,
        endedAt: Long,
        durationMs: Long,
        audioPath: String?,
        recoveryState: String,
        isRecovered: Int
    )

    @Query("UPDATE sessions SET audioSource = :audioSource WHERE id = :sessionId")
    suspend fun updateSessionAudioSource(sessionId: String, audioSource: String)

    @Query("UPDATE sessions SET audioPath = :audioPath WHERE id = :sessionId")
    suspend fun updateSessionAudioPath(sessionId: String, audioPath: String?)

    @Query("UPDATE sessions SET sourceLang = :sourceLang, targetLang = :targetLang WHERE id = :sessionId")
    suspend fun updateSessionLanguagePair(sessionId: String, sourceLang: String, targetLang: String)

    @Query("UPDATE sessions SET isRefinedBy7b = :refined WHERE id = :sessionId")
    suspend fun updateSessionRefinedBy7b(sessionId: String, refined: Boolean)

    @Query("UPDATE sessions SET pendingCatchUpCount = :count WHERE id = :sessionId")
    suspend fun updatePendingCatchUpCount(sessionId: String, count: Int)
}

@Dao
interface UtteranceDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertUtterance(utterance: UtteranceEntity)

    @Query("SELECT * FROM utterances WHERE sessionId = :sessionId ORDER BY seqIndex ASC, startMs ASC, id ASC")
    fun observeUtterances(sessionId: String): Flow<List<UtteranceEntity>>

    @Query("SELECT * FROM utterances WHERE sessionId = :sessionId ORDER BY seqIndex ASC, startMs ASC, id ASC")
    suspend fun listUtterances(sessionId: String): List<UtteranceEntity>

    @Query("SELECT * FROM utterances WHERE sessionId = :sessionId AND translationState = :state ORDER BY seqIndex ASC, startMs ASC, id ASC")
    suspend fun listUtterancesByTranslationState(sessionId: String, state: String): List<UtteranceEntity>

    @Query("SELECT * FROM utterances WHERE id = :utteranceId LIMIT 1")
    suspend fun getById(utteranceId: String): UtteranceEntity?

    @Query("SELECT * FROM utterances ORDER BY sessionId, seqIndex ASC, startMs ASC, id ASC")
    suspend fun listAllUtterances(): List<UtteranceEntity>

    @Query("SELECT * FROM utterances WHERE id IN (:ids)")
    suspend fun listByIds(ids: List<String>): List<UtteranceEntity>

    @Query("UPDATE utterances SET speakerClusterId = :clusterId WHERE id = :utteranceId")
    suspend fun updateSpeakerCluster(utteranceId: String, clusterId: String)

    @Query("UPDATE utterances SET isKeywordAlerted = :alerted WHERE id = :utteranceId")
    suspend fun updateKeywordAlerted(utteranceId: String, alerted: Boolean)

    @Query("SELECT COUNT(*) FROM utterances WHERE sessionId = :sessionId")
    suspend fun countBySession(sessionId: String): Int

    @Query("UPDATE utterances SET refinedTranslation = :refinedTranslation WHERE id = :utteranceId")
    suspend fun updateRefinedTranslation(utteranceId: String, refinedTranslation: String)

    @Query("UPDATE utterances SET embeddingBlob = :embeddingBlob WHERE id = :utteranceId")
    suspend fun updateEmbeddingBlob(utteranceId: String, embeddingBlob: ByteArray?)
}

@Dao
interface SpeakerDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(speaker: SpeakerEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(speakers: List<SpeakerEntity>)

    @Query("SELECT * FROM speakers WHERE sessionId = :sessionId ORDER BY clusterId ASC")
    fun observeSpeakers(sessionId: String): Flow<List<SpeakerEntity>>

    @Query("SELECT * FROM speakers WHERE sessionId = :sessionId ORDER BY clusterId ASC")
    suspend fun listSpeakers(sessionId: String): List<SpeakerEntity>

    @Query("UPDATE speakers SET displayName = :displayName, isUserLocked = 1 WHERE sessionId = :sessionId AND clusterId = :clusterId")
    suspend fun renameAndLockSpeaker(sessionId: String, clusterId: String, displayName: String)

    @Query("DELETE FROM speakers WHERE sessionId = :sessionId")
    suspend fun deleteBySession(sessionId: String)
}

@Dao
interface PinnedEntityDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(records: List<PinnedEntityRecord>)

    @Query("DELETE FROM pinned_entities WHERE utteranceId = :utteranceId")
    suspend fun deleteByUtterance(utteranceId: String)

    @Query("SELECT * FROM pinned_entities WHERE sessionId = :sessionId AND isDismissed = 0 ORDER BY rowid ASC")
    fun observePinnedEntities(sessionId: String): Flow<List<PinnedEntityRecord>>

    @Query("SELECT * FROM pinned_entities WHERE sessionId = :sessionId AND isDismissed = 0 ORDER BY rowid ASC")
    suspend fun listPinnedEntities(sessionId: String): List<PinnedEntityRecord>

    @Query("UPDATE pinned_entities SET isDismissed = 1 WHERE id = :id")
    suspend fun dismissEntity(id: String)
}

@Dao
interface GlossaryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(term: GlossaryTermEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(terms: List<GlossaryTermEntity>)

    @Query("SELECT * FROM glossary_terms WHERE enabledByDefault = 1 ORDER BY groupName, danishTerm")
    suspend fun listDefaultEnabledTerms(): List<GlossaryTermEntity>

    @Query("SELECT * FROM glossary_terms ORDER BY groupName, danishTerm")
    suspend fun listAllTerms(): List<GlossaryTermEntity>

    @Query("SELECT * FROM glossary_terms ORDER BY groupName, danishTerm")
    fun observeAllTerms(): Flow<List<GlossaryTermEntity>>

    @Query("UPDATE glossary_terms SET enabledByDefault = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean)

    @Query("DELETE FROM glossary_terms WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface QuickPhraseDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(phrases: List<QuickPhraseEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(phrase: QuickPhraseEntity)

    @Query("SELECT * FROM quick_phrases ORDER BY sortOrder ASC")
    fun observeAllPhrases(): Flow<List<QuickPhraseEntity>>

    @Query("SELECT COUNT(*) FROM quick_phrases")
    suspend fun count(): Int
}

@Dao
interface WordbookDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: WordbookEntryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<WordbookEntryEntity>)

    @Query("SELECT * FROM wordbook_entries ORDER BY createdAtMs DESC")
    fun observeAll(): Flow<List<WordbookEntryEntity>>

    @Query("SELECT * FROM wordbook_entries ORDER BY createdAtMs DESC")
    suspend fun listAll(): List<WordbookEntryEntity>

    @Query("SELECT * FROM wordbook_entries WHERE nextReviewAtMs <= :nowMs ORDER BY nextReviewAtMs ASC, createdAtMs DESC")
    fun observeDue(nowMs: Long): Flow<List<WordbookEntryEntity>>

    @Query("SELECT COUNT(*) FROM wordbook_entries WHERE nextReviewAtMs <= :nowMs")
    fun observeDueCount(nowMs: Long): Flow<Int>

    @Query("SELECT * FROM wordbook_entries WHERE lang = :lang AND lemma = :lemma LIMIT 1")
    suspend fun getByLangLemma(lang: String, lemma: String): WordbookEntryEntity?

    @Query("SELECT * FROM wordbook_entries WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): WordbookEntryEntity?

    @Query("DELETE FROM wordbook_entries WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query(
        """
        UPDATE wordbook_entries
        SET masteryState = :masteryState,
            intervalDays = :intervalDays,
            easeFactor = :easeFactor,
            reviewCount = :reviewCount,
            lastReviewedAtMs = :lastReviewedAtMs,
            nextReviewAtMs = :nextReviewAtMs
        WHERE id = :id
        """
    )
    suspend fun updateReviewSchedule(
        id: String,
        masteryState: Int,
        intervalDays: Double,
        easeFactor: Double,
        reviewCount: Int,
        lastReviewedAtMs: Long,
        nextReviewAtMs: Long
    )

    @Query("UPDATE wordbook_entries SET contextTranslation = :translation WHERE id = :id")
    suspend fun updateContextTranslation(id: String, translation: String)

    @Query("UPDATE wordbook_entries SET exampleTranslationsJson = :json WHERE id = :id")
    suspend fun updateExampleTranslationsJson(id: String, json: String)
}

@Dao
interface DictHistoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: DictSearchHistoryEntity)

    @Query("SELECT * FROM dict_search_history ORDER BY queriedAtMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 50): Flow<List<DictSearchHistoryEntity>>

    @Query(
        """
        DELETE FROM dict_search_history
        WHERE id NOT IN (
            SELECT id FROM dict_search_history ORDER BY queriedAtMs DESC LIMIT :keep
        )
        """
    )
    suspend fun trimToLimit(keep: Int = 50)

    @Query("DELETE FROM dict_search_history WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM dict_search_history")
    suspend fun clearAll()
}

@Dao
interface UtteranceEmbeddingDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: UtteranceEmbeddingEntity)

    @Query("SELECT * FROM utterance_embeddings")
    suspend fun listAll(): List<UtteranceEmbeddingEntity>

    @Query("SELECT * FROM utterance_embeddings WHERE sessionId = :sessionId")
    suspend fun listBySession(sessionId: String): List<UtteranceEmbeddingEntity>

    @Query("DELETE FROM utterance_embeddings WHERE sessionId = :sessionId")
    suspend fun deleteBySession(sessionId: String)

    @Query("SELECT COUNT(*) FROM utterance_embeddings")
    suspend fun count(): Int
}

@Dao
interface AudioSegmentDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(segment: AudioSegmentEntity)

    @Query("SELECT * FROM audio_segments WHERE sessionId = :sessionId ORDER BY segmentIndex ASC")
    suspend fun listBySession(sessionId: String): List<AudioSegmentEntity>

    @Query("UPDATE audio_segments SET state = :state WHERE id = :id")
    suspend fun updateState(id: String, state: String)

    @Query("DELETE FROM audio_segments WHERE sessionId = :sessionId")
    suspend fun deleteBySession(sessionId: String)
}

@Dao
interface PendingAudioRangeDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(range: PendingAudioRangeEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(range: PendingAudioRangeEntity): Long

    @Query("SELECT * FROM pending_audio_ranges WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): PendingAudioRangeEntity?

    @Query("SELECT * FROM pending_audio_ranges WHERE sessionId = :sessionId ORDER BY startSample ASC, createdAt ASC")
    fun observeBySession(sessionId: String): Flow<List<PendingAudioRangeEntity>>

    @Query("SELECT * FROM pending_audio_ranges WHERE sessionId = :sessionId ORDER BY startSample ASC, createdAt ASC")
    suspend fun listBySession(sessionId: String): List<PendingAudioRangeEntity>

    @Query(
        "UPDATE pending_audio_ranges SET sourceLang = :sourceLang, " +
            "targetLang = COALESCE(:targetLang, targetLang), failureReason = NULL, updatedAt = :updatedAt " +
            "WHERE id = :id AND (sourceLang IS NULL OR TRIM(sourceLang) = '')"
    )
    suspend fun assignLanguageIfUnknown(id: String, sourceLang: String, targetLang: String?, updatedAt: Long): Int

    @Query(
        "SELECT * FROM pending_audio_ranges WHERE sessionId = :sessionId " +
            "AND processingState = 'PENDING_AUDIO' ORDER BY startSample ASC, createdAt ASC"
    )
    suspend fun listPendingBySession(sessionId: String): List<PendingAudioRangeEntity>

    @Query(
        "UPDATE pending_audio_ranges SET processingState = :state, failureReason = :failureReason, " +
            "updatedAt = :updatedAt WHERE id = :id"
    )
    suspend fun updateState(id: String, state: String, failureReason: String?, updatedAt: Long)

    @Query("SELECT COUNT(*) FROM pending_audio_ranges WHERE sessionId = :sessionId AND processingState = 'PENDING_AUDIO'")
    suspend fun countPendingBySession(sessionId: String): Int

    @Query("SELECT DISTINCT sessionId FROM pending_audio_ranges WHERE processingState = 'PENDING_AUDIO'")
    suspend fun listPendingSessionIds(): List<String>

    @Query("DELETE FROM pending_audio_ranges WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface PendingFileDeletionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: PendingFileDeletionEntity)

    @Query("SELECT * FROM pending_file_deletions ORDER BY createdAt ASC")
    suspend fun listAll(): List<PendingFileDeletionEntity>

    @Query("SELECT * FROM pending_file_deletions WHERE sessionId = :sessionId ORDER BY createdAt ASC")
    suspend fun listBySession(sessionId: String): List<PendingFileDeletionEntity>

    @Query("UPDATE pending_file_deletions SET retryCount = :retryCount, lastError = :lastError WHERE id = :id")
    suspend fun recordFailure(id: String, retryCount: Int, lastError: String?)

    @Query("DELETE FROM pending_file_deletions WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM pending_file_deletions WHERE sessionId = :sessionId")
    suspend fun deleteBySession(sessionId: String)
}
