package com.dkapp.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

object SessionModes {
    const val DAILY = "DAILY"
    const val MEETING = "MEETING"
    const val IMPORTED = "IMPORTED"
}

object AudioSources {
    const val MIC = "MIC"
    const val PLAYBACK = "PLAYBACK"
    const val CALL_SPEAKER = "CALL_SPEAKER"
    const val FILE = "FILE"
}

object TranslationStates {
    const val DRAFT = "DRAFT"
    const val PENDING = "PENDING"
    const val DONE = "DONE"
    const val SAME_LANG = "SAME_LANG"
    const val FAILED = "FAILED"
}

object RecoveryStates {
    const val NONE = "NONE"
    const val PENDING_RECOVERY = "PENDING_RECOVERY"
    const val RECOVERING = "RECOVERING"
    const val RECOVERED = "RECOVERED"
    const val RECOVERED_PARTIAL = "RECOVERED_PARTIAL"
    const val FAILED = "FAILED"
}

object DeleteStates {
    const val NONE = "NONE"
    const val AUDIO_PENDING_DELETE = "AUDIO_PENDING_DELETE"
    const val PENDING_DELETE = "PENDING_DELETE"
}

object ProcessingStates {
    const val COMMITTED = "COMMITTED"
    const val BLANK_OR_FAILED = "BLANK_OR_FAILED"
    const val PENDING_AUDIO = "PENDING_AUDIO"
}

object AudioSegmentStates {
    const val WRITING = "WRITING"
    const val FINALIZED = "FINALIZED"
    /** 由磁盘孤段探测时长推估边界，非采集时精确采样范围，不得作为已知精确边界导出。 */
    const val FINALIZED_ESTIMATED = "FINALIZED_ESTIMATED"
    const val MERGED = "MERGED"
    const val CORRUPT = "CORRUPT"
}

object PendingAudioReasons {
    const val THERMAL_L3 = "THERMAL_L3"
    const val VAD_ERROR = "VAD_ERROR"
    const val STOP_BACKLOG = "STOP_BACKLOG"
    const val ENGINE_NOT_READY = "ENGINE_NOT_READY"
    const val RECOVERY = "RECOVERY"
    const val FRAME_QUEUE_DROP = "FRAME_QUEUE_DROP"
    const val ENGINE_SWITCH_DEFERRED = "ENGINE_SWITCH_DEFERRED"
    const val ENCODE_QUEUE_DROP = "ENCODE_QUEUE_DROP"
    const val SEGMENT_ABORT = "SEGMENT_ABORT"
    const val SEGMENT_MISSING = "SEGMENT_MISSING"
    const val SEGMENT_CORRUPT = "SEGMENT_CORRUPT"
    const val RECORDING_GAP = "RECORDING_GAP"
    const val STOP_TIMEOUT = "STOP_TIMEOUT"
    const val AUDIO_GAP_MISSING = "AUDIO_GAP_MISSING"
    /** 扬声器外放保护主动静音（正常行为，非录音丢失） */
    const val PLAYBACK_MUTE_SILENCE = "PLAYBACK_MUTE_SILENCE"
    /** 冷启动恢复发现的未对账区间，尚无语音活动证据，待空闲 VAD 筛查 */
    const val RECOVERY_UNVERIFIED = "RECOVERY_UNVERIFIED"
    /** 冷启动恢复发现的短未对账区间（< 200 ms 历史工程参考分界，含 < 1 ms 毫秒取整残差）；非录音丢失，必须留痕与筛查 */
    const val RECOVERY_SHORT_UNVERIFIED = "RECOVERY_SHORT_UNVERIFIED"
}

object PendingDeletionKinds {
    const val SESSION_DELETE = "SESSION_DELETE"
    const val AUDIO_CLEANUP = "AUDIO_CLEANUP"
    const val SEGMENT_TEMP = "SEGMENT_TEMP"
}

@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey val id: String,
    val mode: String,
    val audioSource: String,
    val title: String,
    val createdAt: Long,
    val endedAt: Long? = null,
    val durationMs: Long = 0L,
    val audioPath: String? = null,
    val isStarred: Boolean = false,
    val isRecovered: Boolean = false,
    val glossarySnapshotJson: String = "[]",
    val pendingCatchUpCount: Int = 0,
    val sourceLang: String = "da",
    val targetLang: String = "zh",
    val isRefinedBy7b: Boolean = false,
    @ColumnInfo(defaultValue = "NONE") val recoveryState: String = RecoveryStates.NONE,
    @ColumnInfo(defaultValue = "NONE") val deleteState: String = DeleteStates.NONE
)

@Entity(
    tableName = "utterances",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["sessionId"]),
        Index(value = ["sessionId", "seqIndex"])
    ]
)
data class UtteranceEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val seqIndex: Int,
    val startMs: Long,
    val endMs: Long,
    val speakerClusterId: String = "A",
    val danishRaw: String,
    val danishCorrected: String,
    val chineseTranslation: String = "",
    val translationState: String = TranslationStates.PENDING,
    val avgConfidence: Float = 1.0f,
    val isLowConfidence: Boolean = false,
    val isKeywordAlerted: Boolean = false,
    val embeddingBlob: ByteArray? = null,
    val refinedTranslation: String = "",
    val sourceLang: String? = null,
    val targetLang: String? = null,
    val asrEngine: String? = null,
    @ColumnInfo(defaultValue = "COMMITTED") val processingState: String = ProcessingStates.COMMITTED,
    val failureReason: String? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UtteranceEntity) return false
        return id == other.id &&
            sessionId == other.sessionId &&
            seqIndex == other.seqIndex &&
            startMs == other.startMs &&
            endMs == other.endMs &&
            speakerClusterId == other.speakerClusterId &&
            danishRaw == other.danishRaw &&
            danishCorrected == other.danishCorrected &&
            chineseTranslation == other.chineseTranslation &&
            translationState == other.translationState &&
            avgConfidence == other.avgConfidence &&
            isLowConfidence == other.isLowConfidence &&
            isKeywordAlerted == other.isKeywordAlerted &&
            refinedTranslation == other.refinedTranslation &&
            sourceLang == other.sourceLang &&
            targetLang == other.targetLang &&
            asrEngine == other.asrEngine &&
            processingState == other.processingState &&
            failureReason == other.failureReason &&
            embeddingBlob.contentEquals(other.embeddingBlob)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + sessionId.hashCode()
        result = 31 * result + seqIndex
        result = 31 * result + startMs.hashCode()
        result = 31 * result + endMs.hashCode()
        result = 31 * result + speakerClusterId.hashCode()
        result = 31 * result + danishRaw.hashCode()
        result = 31 * result + danishCorrected.hashCode()
        result = 31 * result + chineseTranslation.hashCode()
        result = 31 * result + translationState.hashCode()
        result = 31 * result + avgConfidence.hashCode()
        result = 31 * result + isLowConfidence.hashCode()
        result = 31 * result + isKeywordAlerted.hashCode()
        result = 31 * result + refinedTranslation.hashCode()
        result = 31 * result + (sourceLang?.hashCode() ?: 0)
        result = 31 * result + (targetLang?.hashCode() ?: 0)
        result = 31 * result + (asrEngine?.hashCode() ?: 0)
        result = 31 * result + processingState.hashCode()
        result = 31 * result + (failureReason?.hashCode() ?: 0)
        result = 31 * result + (embeddingBlob?.contentHashCode() ?: 0)
        return result
    }
}

@Entity(
    tableName = "speakers",
    primaryKeys = ["sessionId", "clusterId"],
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ]
)
data class SpeakerEntity(
    val sessionId: String,
    val clusterId: String,
    val displayName: String,
    val colorHex: String,
    val isUserLocked: Boolean = false,
    val isSelfVoice: Boolean = false
)

@Entity(
    tableName = "pinned_entities",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["sessionId"]),
        Index(value = ["utteranceId"])
    ]
)
data class PinnedEntityRecord(
    @PrimaryKey val id: String,
    val sessionId: String,
    val utteranceId: String,
    val entityType: String,
    val rawDanish: String,
    val normalizedDisplay: String,
    val cnyApprox: String? = null,
    val isDismissed: Boolean = false
)

@Entity(tableName = "glossary_terms")
data class GlossaryTermEntity(
    @PrimaryKey val id: String,
    val groupName: String,
    val danishTerm: String,
    val preferredChinese: String,
    val aliasesJson: String = "[]",
    val isPersistent: Boolean = true,
    val enabledByDefault: Boolean = true
)

@Entity(tableName = "quick_phrases")
data class QuickPhraseEntity(
    @PrimaryKey val id: String,
    val category: String,
    val chineseText: String,
    val cachedDanishText: String,
    val sortOrder: Int
)

@Entity(
    tableName = "wordbook_entries",
    indices = [
        Index(value = ["lang", "lemma"], unique = true),
        Index(value = ["nextReviewAtMs"]),
        Index(value = ["sourceSessionId"])
    ]
)
data class WordbookEntryEntity(
    @PrimaryKey val id: String,
    val entryId: Long = 0L,
    val lang: String,
    val lemma: String,
    val pos: String = "",
    val gender: String? = null,
    val ipa: String? = null,
    val zhSummary: String = "",
    val enSummary: String = "",
    val contextTranslation: String = "",
    val exampleTranslationsJson: String = "{}",
    val sourceSessionId: String? = null,
    val sourceUtteranceId: String? = null,
    val sourceStartMs: Long = -1L,
    val sourceEndMs: Long = -1L,
    val sourceSentence: String = "",
    val masteryState: Int = 0,
    val intervalDays: Double = 0.0,
    val easeFactor: Double = 2.5,
    val reviewCount: Int = 0,
    val lastReviewedAtMs: Long = 0L,
    val nextReviewAtMs: Long = 0L,
    val createdAtMs: Long
)

@Entity(
    tableName = "dict_search_history",
    indices = [
        Index(value = ["lang", "lemma"], unique = true),
        Index(value = ["queriedAtMs"])
    ]
)
data class DictSearchHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val lemma: String,
    val lang: String,
    val entryId: Long = 0L,
    val summary: String = "",
    val queriedAtMs: Long
)

@Entity(
    tableName = "utterance_embeddings",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["sessionId"])]
)
data class UtteranceEmbeddingEntity(
    @PrimaryKey val utteranceId: String,
    val sessionId: String,
    val dim: Int,
    val quantVec: ByteArray,
    val textHash: String,
    val updatedAtMs: Long
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UtteranceEmbeddingEntity) return false
        return utteranceId == other.utteranceId &&
            sessionId == other.sessionId &&
            dim == other.dim &&
            textHash == other.textHash &&
            updatedAtMs == other.updatedAtMs &&
            quantVec.contentEquals(other.quantVec)
    }

    override fun hashCode(): Int {
        var result = utteranceId.hashCode()
        result = 31 * result + sessionId.hashCode()
        result = 31 * result + dim
        result = 31 * result + quantVec.contentHashCode()
        result = 31 * result + textHash.hashCode()
        result = 31 * result + updatedAtMs.hashCode()
        return result
    }
}

@Entity(
    tableName = "audio_segments",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["sessionId", "segmentIndex"])
    ]
)
data class AudioSegmentEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val segmentIndex: Int,
    val filePath: String,
    val startSample: Long,
    val endSample: Long,
    val startMs: Long,
    val endMs: Long,
    val state: String,
    val createdAt: Long
)

@Entity(
    tableName = "pending_audio_ranges",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["sessionId", "startMs"])
    ]
)
data class PendingAudioRangeEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val seqIndex: Int,
    val startSample: Long,
    val endSample: Long,
    val startMs: Long,
    val endMs: Long,
    val sourceLang: String?,
    val targetLang: String?,
    val asrEngine: String?,
    val reason: String,
    val processingState: String,
    val failureReason: String?,
    val createdAt: Long,
    val updatedAt: Long
)

/**
 * 持久化待删除文件/目录追踪表：刻意不设外键，确保 deleteSessionById 后或中途中断时仍可追踪重试。
 */
@Entity(
    tableName = "pending_file_deletions",
    indices = [
        Index(value = ["sessionId"])
    ]
)
data class PendingFileDeletionEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val targetPath: String,
    val isDirectory: Boolean,
    val kind: String,
    val createdAt: Long,
    val retryCount: Int,
    val lastError: String?
)
