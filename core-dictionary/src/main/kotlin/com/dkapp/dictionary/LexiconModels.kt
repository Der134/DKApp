package com.dkapp.dictionary

enum class DictLangFilter(val code: String?) {
    ALL(null),
    DA("da"),
    EN("en"),
    SAVED("saved")
}

enum class DictMatchTier(val priority: Int) {
    EXACT_LEMMA(0),
    INFLECTION(1),
    ASCII_BTREE(2),
    ASCII_DIGRAPH_FTS(3),
    REVERSE_ZH_EN_FTS(4),
    STARTER_FALLBACK(5),
    COMPOUND_ANALYSIS(6),
    SEMANTIC_CONCEPT(7)
}

enum class SurvivalTopic(val key: String) {
    TRANSIT("TRANSIT"),
    DINING("DINING"),
    SHOPPING("SHOPPING"),
    ACADEMIC("ACADEMIC"),
    EMERGENCY("EMERGENCY");

    companion object {
        fun fromKey(key: String?): SurvivalTopic? =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) }
    }
}

data class LexiconExample(
    val src: String,
    val tr: String
)

data class LexiconSense(
    val pos: String,
    val zh: String,
    val en: String,
    val examples: List<LexiconExample> = emptyList()
)

data class LexiconInflectionForm(
    val form: String,
    val tag: String
)

data class LexiconEntry(
    val id: Long,
    val lang: String,
    val lemma: String,
    val pos: String,
    val gender: String? = null,
    val ipa: String? = null,
    val freqRank: Int = 999_999,
    val tags: String = "",
    val zhSummary: String = "",
    val enSummary: String = "",
    val senses: List<LexiconSense> = emptyList(),
    val inflections: List<LexiconInflectionForm> = emptyList(),
    val etymology: String? = null,
    val related: List<String> = emptyList(),
    val matchedInflectionForm: String? = null,
    val matchedInflectionTag: String? = null,
    val matchTier: DictMatchTier = DictMatchTier.EXACT_LEMMA,
    val isFromStarterFallback: Boolean = false,
    val semanticScore: Float? = null
)

data class TopicWordItem(
    val topic: SurvivalTopic,
    val sortOrder: Int,
    val entryId: Long,
    val lemma: String,
    val pos: String,
    val gender: String?,
    val ipa: String?,
    val zhSummary: String,
    val enSummary: String,
    val sceneNoteZh: String,
    val sceneNoteEn: String,
    val isFromStarterFallback: Boolean = false
)

data class AffixAnnotation(
    val affix: String,
    val isPrefix: Boolean,
    val roleZh: String,
    val roleEn: String
)

data class CompoundSegment(
    val text: String,
    val isConnector: Boolean = false,
    val entry: LexiconEntry? = null
)

data class CompoundAnalysis(
    val originalWord: String,
    val segments: List<CompoundSegment>,
    val affixes: List<AffixAnnotation>
)

data class LexiconSearchOutcome(
    val query: String,
    val results: List<LexiconEntry>,
    val compoundAnalysis: CompoundAnalysis? = null,
    val elapsedMs: Double = 0.0,
    val usingFullDb: Boolean = false
)

data class PhraseCandidate(
    val text: String,
    val isPhrase: Boolean,
    val startTokenIdx: Int,
    val endTokenIdx: Int,
    val hitEntry: LexiconEntry? = null
)

data class LookupContext(
    val sourceSessionId: String? = null,
    val sourceUtteranceId: String? = null,
    val sourceStartMs: Long = -1L,
    val sourceEndMs: Long = -1L,
    val sourceSentence: String = "",
    val lineTokens: List<String> = emptyList(),
    val tokenIndex: Int = -1
)

data class WordbookStats(
    val totalCount: Int = 0,
    val dueCount: Int = 0,
    val masteredCount: Int = 0
)

enum class WordbookReviewGrade {
    AGAIN,
    HARD,
    GOOD
}

enum class WordbookExportFormat(val extension: String, val mimeType: String) {
    MARKDOWN("md", "text/markdown"),
    CSV("csv", "text/csv"),
    ANKI_TSV("tsv", "text/tab-separated-values")
}

data class LexiconDatabaseInfo(
    val isFullDbLoaded: Boolean = false,
    val dbPath: String? = null,
    val dbSizeBytes: Long = 0L,
    val schemaVersion: String = "",
    val builder: String = "",
    val daCount: Int = 0,
    val enCount: Int = 0,
    val topicCount: Int = 92,
    val isVectorIndexLoaded: Boolean = false,
    val vectorCount: Int = 0
)
