package com.dkapp.dictionary

import com.dkapp.data.db.DictSearchHistoryEntity
import com.dkapp.data.db.DkAppDatabase
import com.dkapp.data.db.GlossaryTermEntity
import com.dkapp.data.db.WordbookEntryEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

/**
 * 生词本、SRS 复习调度、查词历史与 MT 术语表双向同步仓储。
 */
class WordbookRepository(private val db: DkAppDatabase) {

    private val wordbookDao = db.wordbookDao()
    private val historyDao = db.dictHistoryDao()
    private val glossaryDao = db.glossaryDao()

    fun observeAllWordbook(): Flow<List<WordbookEntryEntity>> = wordbookDao.observeAll()

    fun observeDueWordbook(nowMs: Long = System.currentTimeMillis()): Flow<List<WordbookEntryEntity>> =
        wordbookDao.observeDue(nowMs)

    fun observeStats(): Flow<WordbookStats> = wordbookDao.observeAll().map { list ->
        val now = System.currentTimeMillis()
        WordbookStats(
            totalCount = list.size,
            dueCount = list.count { it.nextReviewAtMs <= now },
            masteredCount = list.count { it.masteryState >= WordbookSrsScheduler.STATE_MASTERED }
        )
    }

    fun observeRecentHistory(limit: Int = 50): Flow<List<DictSearchHistoryEntity>> =
        historyDao.observeRecent(limit)

    suspend fun findSavedEntry(lang: String, lemma: String): WordbookEntryEntity? =
        withContext(Dispatchers.IO) {
            wordbookDao.getByLangLemma(lang.lowercase(), lemma)
        }

    suspend fun toggleSaveEntry(
        entry: LexiconEntry,
        context: LookupContext = LookupContext(),
        contextTranslation: String = ""
    ): Boolean = withContext(Dispatchers.IO) {
        val existing = wordbookDao.getByLangLemma(entry.lang.lowercase(), entry.lemma)
        if (existing != null) {
            wordbookDao.deleteById(existing.id)
            false
        } else {
            val now = System.currentTimeMillis()
            val entity = WordbookEntryEntity(
                id = "wb_${UUID.randomUUID().toString().take(12)}",
                entryId = entry.id,
                lang = entry.lang.lowercase(),
                lemma = entry.lemma,
                pos = entry.pos,
                gender = entry.gender,
                ipa = entry.ipa,
                zhSummary = entry.zhSummary,
                enSummary = entry.enSummary,
                contextTranslation = contextTranslation,
                exampleTranslationsJson = "{}",
                sourceSessionId = context.sourceSessionId,
                sourceUtteranceId = context.sourceUtteranceId,
                sourceStartMs = context.sourceStartMs,
                sourceEndMs = context.sourceEndMs,
                sourceSentence = context.sourceSentence,
                masteryState = WordbookSrsScheduler.STATE_NEW,
                intervalDays = 0.0,
                easeFactor = 2.5,
                reviewCount = 0,
                lastReviewedAtMs = 0L,
                nextReviewAtMs = now,
                createdAtMs = now
            )
            wordbookDao.upsert(entity)
            true
        }
    }

    /**
     * 从 OCR 术语弹窗一键收藏至生词本（保留来源会话以便原句回看）。
     */
    suspend fun saveOcrTermToWordbook(
        danishTerm: String,
        chineseMeaning: String,
        sourceSessionId: String? = null
    ) = withContext(Dispatchers.IO) {
        val clean = danishTerm.trim()
        if (clean.isEmpty()) return@withContext
        val existing = wordbookDao.getByLangLemma("da", clean)
        if (existing != null) {
            if (chineseMeaning.isNotBlank() && existing.zhSummary.isBlank()) {
                wordbookDao.upsert(existing.copy(zhSummary = chineseMeaning.trim()))
            }
            return@withContext
        }
        val now = System.currentTimeMillis()
        wordbookDao.upsert(
            WordbookEntryEntity(
                id = "wb_${UUID.randomUUID().toString().take(12)}",
                entryId = 0L,
                lang = "da",
                lemma = clean,
                pos = "term",
                zhSummary = chineseMeaning.trim().ifBlank { "OCR 会议术语" },
                sourceSessionId = sourceSessionId,
                nextReviewAtMs = now,
                createdAtMs = now
            )
        )
    }

    suspend fun reviewEntry(entry: WordbookEntryEntity, grade: WordbookReviewGrade) =
        withContext(Dispatchers.IO) {
            val next = WordbookSrsScheduler.schedule(entry, grade)
            wordbookDao.updateReviewSchedule(
                id = entry.id,
                masteryState = next.masteryState,
                intervalDays = next.intervalDays,
                easeFactor = next.easeFactor,
                reviewCount = next.reviewCount,
                lastReviewedAtMs = next.lastReviewedAtMs,
                nextReviewAtMs = next.nextReviewAtMs
            )
        }

    suspend fun deleteWordbookEntry(id: String) = withContext(Dispatchers.IO) {
        wordbookDao.deleteById(id)
    }

    suspend fun listAllWordbook(): List<WordbookEntryEntity> = withContext(Dispatchers.IO) {
        wordbookDao.listAll()
    }

    suspend fun cacheContextTranslation(lang: String, lemma: String, translation: String) =
        withContext(Dispatchers.IO) {
            val clean = translation.trim()
            if (clean.isEmpty()) return@withContext
            val existing = wordbookDao.getByLangLemma(lang.lowercase(), lemma) ?: return@withContext
            wordbookDao.updateContextTranslation(existing.id, clean)
        }

    suspend fun cacheExampleTranslation(lang: String, lemma: String, sourceSentence: String, translation: String) =
        withContext(Dispatchers.IO) {
            val clean = translation.trim()
            if (clean.isEmpty()) return@withContext
            val existing = wordbookDao.getByLangLemma(lang.lowercase(), lemma) ?: return@withContext
            val jsonObj = runCatching { JSONObject(existing.exampleTranslationsJson) }.getOrDefault(JSONObject())
            jsonObj.put(sourceSentence, clean)
            wordbookDao.updateExampleTranslationsJson(existing.id, jsonObj.toString())
        }

    suspend fun addSearchHistory(entry: LexiconEntry) = withContext(Dispatchers.IO) {
        historyDao.upsert(
            DictSearchHistoryEntity(
                lemma = entry.lemma,
                lang = entry.lang.lowercase(),
                entryId = entry.id,
                summary = entry.zhSummary.ifBlank { entry.enSummary }.take(120),
                queriedAtMs = System.currentTimeMillis()
            )
        )
        historyDao.trimToLimit(50)
    }

    suspend fun deleteHistoryItem(id: Long) = withContext(Dispatchers.IO) {
        historyDao.deleteById(id)
    }

    suspend fun clearSearchHistory() = withContext(Dispatchers.IO) {
        historyDao.clearAll()
    }

    /**
     * 一键将词条或生词本条目注入端侧 Hy-MT3 翻译术语表。
     */
    suspend fun pushTermToGlossary(
        sourceTerm: String,
        preferredChinese: String,
        groupName: String = "词典收藏"
    ) = withContext(Dispatchers.IO) {
        val src = sourceTerm.trim()
        val dst = preferredChinese.trim()
        if (src.isEmpty() || dst.isEmpty()) return@withContext
        val existing = glossaryDao.listAllTerms()
            .firstOrNull { it.danishTerm.equals(src, ignoreCase = true) }
        val term = if (existing != null) {
            existing.copy(preferredChinese = dst, enabledByDefault = true)
        } else {
            GlossaryTermEntity(
                id = "dict_${UUID.randomUUID().toString().take(10)}",
                groupName = groupName,
                danishTerm = src,
                preferredChinese = dst,
                aliasesJson = "[]",
                isPersistent = true,
                enabledByDefault = true
            )
        }
        glossaryDao.upsert(term)
    }
}
