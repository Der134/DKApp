package com.dkapp.data.db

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
    val isRefinedBy7b: Boolean = false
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
    val refinedTranslation: String = ""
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
