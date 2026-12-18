package com.dkapp.dictionary

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * 只读 SQL 执行抽象：生产环境使用 Android [SQLiteDatabase.OPEN_READONLY]，JVM 单测使用 sqlite-jdbc 验证同一套 SQL & FTS5。
 */
interface LexiconSqlDriver {
    fun isOpen(): Boolean
    fun rawQuery(sql: String, args: Array<String>): List<Map<String, Any?>>
    fun close()
}

class AndroidSqliteLexiconDriver(private val db: SQLiteDatabase) : LexiconSqlDriver {
    override fun isOpen(): Boolean = db.isOpen

    override fun rawQuery(sql: String, args: Array<String>): List<Map<String, Any?>> {
        val out = mutableListOf<Map<String, Any?>>()
        db.rawQuery(sql, args).use { cursor ->
            val colCount = cursor.columnCount
            while (cursor.moveToNext()) {
                val row = HashMap<String, Any?>(colCount * 2)
                for (i in 0 until colCount) {
                    val name = cursor.getColumnName(i)
                    val valObj: Any? = when (cursor.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> null
                        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                        Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                        Cursor.FIELD_TYPE_STRING -> cursor.getString(i)
                        Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(i)
                        else -> cursor.getString(i)
                    }
                    row[name] = valObj
                }
                out += row
            }
        }
        return out
    }

    override fun close() {
        runCatching { db.close() }
    }
}

/**
 * 丹英中只读 SQLite FTS5 词典检索引擎：
 * - 严格对齐 Colab v2 清洗定稿库：`entries`、`inflections(PRIMARY KEY (form_lower, lang, entry_id))`、
 *   `entries_fts(lemma, search_ascii, zh_tokens, en_summary)`、`topic_items`、`meta`；
 * - 所有 FTS5 查询统一使用 `FROM entries_fts JOIN entries e ON e.id = entries_fts.rowid WHERE entries_fts MATCH ?`
 *   列过滤语法，绝不写别名列 MATCH 规避 SQLite OperationalError；
 * - 未导入外部库时无缝回退至 <30KB 内置 [StarterLexiconFallback] 场景词库。
 */
class SqliteLexiconEngine(
    private val dbFileProvider: () -> File?,
    private val starterFallback: StarterLexiconFallback,
    private val driverOpener: (File) -> LexiconSqlDriver = { file ->
        val db = SQLiteDatabase.openDatabase(
            file.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        )
        AndroidSqliteLexiconDriver(db)
    },
    private val embFileProvider: () -> File? = { null }
) {
    private val rwLock = ReentrantReadWriteLock()
    @Volatile
    private var driver: LexiconSqlDriver? = null
    @Volatile
    private var openedPath: String? = null
    @Volatile
    private var vectorIndex: DkemMappedVectorIndex? = null

    private fun <T> withReadDriver(block: (LexiconSqlDriver?, DkemMappedVectorIndex?) -> T): T {
        return rwLock.read {
            block(driver?.takeIf { it.isOpen() }, vectorIndex)
        }
    }

    private val _dbInfo = MutableStateFlow(computeInfoLocked(null, null, null))
    val dbInfo: StateFlow<LexiconDatabaseInfo> = _dbInfo.asStateFlow()

    init {
        reload()
    }

    constructor(
        context: Context,
        dbFileProvider: () -> File?,
        embFileProvider: () -> File? = { null }
    ) : this(
        dbFileProvider = dbFileProvider,
        starterFallback = StarterLexiconFallback.fromContext(context),
        embFileProvider = embFileProvider
    )

    fun reload(): LexiconDatabaseInfo = rwLock.write {
        driver?.let { runCatching { it.close() } }
        driver = null
        openedPath = null
        vectorIndex?.let { runCatching { it.close() } }
        vectorIndex = null

        val openedIdx = embFileProvider()?.takeIf { it.isFile && it.length() >= 102_400L }?.let { embFile ->
            runCatching { DkemMappedVectorIndex.open(embFile, verifyCrc32 = false) }.getOrNull()
        }
        vectorIndex = openedIdx

        val target = dbFileProvider()
        if (target != null && target.isFile && target.length() > 1024L) {
            runCatching {
                val opened = driverOpener(target)
                val info = computeInfoLocked(target, opened, openedIdx)
                if (info.daCount > 0 || info.enCount > 0) {
                    driver = opened
                    openedPath = target.absolutePath
                    _dbInfo.value = info
                    return@write info
                } else {
                    opened.close()
                }
            }
        }
        val fallbackInfo = computeInfoLocked(null, null, openedIdx)
        _dbInfo.value = fallbackInfo
        fallbackInfo
    }

    suspend fun search(
        rawQuery: String,
        langFilter: DictLangFilter = DictLangFilter.ALL,
        limit: Int = 30
    ): LexiconSearchOutcome = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val q = rawQuery.trim()
        if (q.isEmpty()) {
            return@withContext LexiconSearchOutcome(
                query = "",
                results = emptyList(),
                compoundAnalysis = null,
                elapsedMs = 0.0,
                usingFullDb = isFullDbLoaded()
            )
        }

        val activeOutcome = withReadDriver { activeDriver, _ ->
            if (activeDriver == null) {
                return@withReadDriver null
            }

        val resultsMap = LinkedHashMap<Long, LexiconEntry>()
        fun addResult(entry: LexiconEntry) {
            val prev = resultsMap[entry.id]
            if (prev == null || entry.matchTier.priority < prev.matchTier.priority) {
                resultsMap[entry.id] = entry
            }
        }

        val qLow = q.lowercase()
        val qAscii = LexiconQueryNormalizer.foldAsciiBtree(qLow)
        val isCjk = LexiconQueryNormalizer.containsCjk(q)
        val langCode = langFilter.code
        val langClause = if (langCode != null) " AND e.lang = ?" else ""
        val langOnlyClause = if (langCode != null) " AND lang = ?" else ""

        // Tier 0: 精确词元
        if (!isCjk) {
            val args = if (langCode != null) arrayOf(qLow, langCode) else arrayOf(qLow)
            querySafely(
                activeDriver,
                "SELECT * FROM entries WHERE lemma_lower = ?$langOnlyClause ORDER BY freq_rank ASC LIMIT 10",
                args
            ).forEach { row -> addResult(mapEntry(row, DictMatchTier.EXACT_LEMMA)) }
        }

        // Tier 1: 屈折变位精确还原（严格走新主键 PRIMARY KEY (form_lower, lang, entry_id)）
        if (!isCjk) {
            val inflLangSql = if (langCode != null) "i.lang = ?" else "i.lang IN ('da','en')"
            val args = if (langCode != null) arrayOf(qLow, langCode) else arrayOf(qLow)
            querySafely(
                activeDriver,
                """
                SELECT e.*, i.form_lower AS _mform, i.gram_tag AS _mtag
                FROM inflections i
                JOIN entries e ON e.id = i.entry_id
                WHERE i.form_lower = ? AND $inflLangSql
                ORDER BY e.freq_rank ASC
                LIMIT 12
                """.trimIndent(),
                args
            ).forEach { row ->
                addResult(
                    mapEntry(
                        row = row,
                        tier = DictMatchTier.INFLECTION,
                        matchedForm = str(row["_mform"]),
                        matchedTag = str(row["_mtag"])
                    )
                )
            }
        }

        // Tier 2: 单一规范 ASCII B-Tree 区间前缀扫描 + 变位 ASCII 还原（输 smorrebrod / oresund 毫秒级直出）
        if (!isCjk && qAscii.isNotEmpty() && resultsMap.size < limit) {
            val prefixArgs = if (langCode != null) {
                arrayOf(qAscii, "$qAscii\uffff", langCode, limit.toString())
            } else {
                arrayOf(qAscii, "$qAscii\uffff", limit.toString())
            }
            querySafely(
                activeDriver,
                """
                SELECT * FROM entries
                WHERE search_ascii >= ? AND search_ascii < ?$langOnlyClause
                ORDER BY freq_rank ASC
                LIMIT ?
                """.trimIndent(),
                prefixArgs
            ).forEach { row ->
                val tier = if (str(row["lemma_lower"]) == qLow) DictMatchTier.EXACT_LEMMA else DictMatchTier.ASCII_BTREE
                addResult(mapEntry(row, tier))
            }

            if (resultsMap.isEmpty()) {
                val inflAsciiSql = if (langCode != null) " AND i.lang = ?" else ""
                val iArgs = if (langCode != null) arrayOf(qAscii, langCode) else arrayOf(qAscii)
                querySafely(
                    activeDriver,
                    """
                    SELECT e.*, i.form_lower AS _mform, i.gram_tag AS _mtag
                    FROM inflections i
                    JOIN entries e ON e.id = i.entry_id
                    WHERE i.form_ascii = ?$inflAsciiSql
                    ORDER BY e.freq_rank ASC
                    LIMIT 10
                    """.trimIndent(),
                    iArgs
                ).forEach { row ->
                    addResult(
                        mapEntry(
                            row = row,
                            tier = DictMatchTier.INFLECTION,
                            matchedForm = str(row["_mform"]),
                            matchedTag = str(row["_mtag"])
                        )
                    )
                }
            }
        }

        // Tier 3: ae/oe/aa 双变体 FTS5 前缀命中（如 smoerrebroed / oeresund / aarhus）
        if (!isCjk && (LexiconQueryNormalizer.hasDigraphTransliteration(qLow) || resultsMap.size < 4)) {
            LexiconQueryNormalizer.buildAsciiPrefixFtsMatchExpr(qLow)?.let { expr ->
                val args = if (langCode != null) arrayOf(expr, langCode, limit.toString()) else arrayOf(expr, limit.toString())
                querySafely(
                    activeDriver,
                    """
                    SELECT e.*
                    FROM entries_fts
                    JOIN entries e ON e.id = entries_fts.rowid
                    WHERE entries_fts MATCH ?$langClause
                    ORDER BY e.freq_rank ASC
                    LIMIT ?
                    """.trimIndent(),
                    args
                ).forEach { row -> addResult(mapEntry(row, DictMatchTier.ASCII_DIGRAPH_FTS)) }
            }
        }

        // Tier 4: CJK 1-gram / 2-gram 包含型中文反查，或英文释义全文反查
        if (isCjk) {
            LexiconQueryNormalizer.buildCjkFtsMatchExpr(q)?.let { expr ->
                val args = if (langCode != null) arrayOf(expr, langCode, limit.toString()) else arrayOf(expr, limit.toString())
                querySafely(
                    activeDriver,
                    """
                    SELECT e.*
                    FROM entries_fts
                    JOIN entries e ON e.id = entries_fts.rowid
                    WHERE entries_fts MATCH ?$langClause
                    ORDER BY e.freq_rank ASC
                    LIMIT ?
                    """.trimIndent(),
                    args
                ).forEach { row -> addResult(mapEntry(row, DictMatchTier.REVERSE_ZH_EN_FTS)) }
            }
        } else if (resultsMap.size < 6 && qLow.length >= 3) {
            LexiconQueryNormalizer.buildEnSummaryFtsMatchExpr(qLow)?.let { expr ->
                val remain = (limit - resultsMap.size).coerceAtLeast(8)
                val args = if (langCode != null) arrayOf(expr, langCode, remain.toString()) else arrayOf(expr, remain.toString())
                querySafely(
                    activeDriver,
                    """
                    SELECT e.*
                    FROM entries_fts
                    JOIN entries e ON e.id = entries_fts.rowid
                    WHERE entries_fts MATCH ?$langClause
                    ORDER BY e.freq_rank ASC
                    LIMIT ?
                    """.trimIndent(),
                    args
                ).forEach { row -> addResult(mapEntry(row, DictMatchTier.REVERSE_ZH_EN_FTS)) }
            }
        }

        val sorted = resultsMap.values
            .sortedWith(compareBy<LexiconEntry> { it.matchTier.priority }.thenBy { it.freqRank }.thenBy { it.lemma.length })
            .take(limit)

        // Tier 5: 无精确整词/变位命中时执行丹麦语复合词与词缀拆解
        val hasDirectHit = sorted.any {
            it.matchTier == DictMatchTier.EXACT_LEMMA || it.matchTier == DictMatchTier.INFLECTION
        }
        val compound = if (!isCjk && !hasDirectHit && (langFilter == DictLangFilter.ALL || langFilter == DictLangFilter.DA)) {
            DanishCompoundSplitter.analyze(q) { subLemma ->
                findExactLemmaSync(activeDriver, subLemma, langFilter.code)
            }
        } else null

        val ms = (System.nanoTime() - t0) / 1_000_000.0
        LexiconSearchOutcome(
            query = q,
            results = sorted,
            compoundAnalysis = compound,
            elapsedMs = ms,
            usingFullDb = true
        )
        }
        if (activeOutcome != null) {
            return@withContext activeOutcome
        }
        val starterHits = starterFallback.search(q, langFilter, limit)
        val compound = if (starterHits.none { it.matchTier == DictMatchTier.EXACT_LEMMA || it.lemma.equals(q, ignoreCase = true) }) {
            DanishCompoundSplitter.analyze(q) { lemma -> starterFallback.lookupExactLemma(lemma) }
        } else null
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        LexiconSearchOutcome(
            query = q,
            results = starterHits,
            compoundAnalysis = compound,
            elapsedMs = ms,
            usingFullDb = false
        )
    }

    suspend fun getEntryById(entryId: Long): LexiconEntry? = withContext(Dispatchers.IO) {
        val dbHit = withReadDriver { activeDriver, _ ->
            if (activeDriver == null) return@withReadDriver null
            querySafely(
                activeDriver,
                "SELECT * FROM entries WHERE id = ? LIMIT 1",
                arrayOf(entryId.toString())
            ).firstOrNull()?.let { mapEntry(it, DictMatchTier.EXACT_LEMMA) }
        }
        dbHit ?: starterFallback.getById(entryId)
    }

    suspend fun lookupExactPhrase(phrase: String, lang: String? = null): LexiconEntry? =
        withContext(Dispatchers.IO) {
            withReadDriver { activeDriver, _ ->
                if (activeDriver == null) starterFallback.lookupExactLemma(phrase)
                else findExactLemmaSync(activeDriver, phrase, lang)
            }
        }

    /**
     * 查询同一语言、同一小写词元的全部独立词性主词条（如丹麦语 `møde` 名词 `et` 与动词 `at`）。
     */
    suspend fun findHomographEntries(lang: String, lemma: String): List<LexiconEntry> =
        withContext(Dispatchers.IO) {
            val low = lemma.trim().lowercase()
            if (low.isEmpty()) return@withContext emptyList()
            withReadDriver { activeDriver, _ ->
                if (activeDriver == null) {
                    val single = starterFallback.lookupExactLemma(low)?.takeIf { it.lang.equals(lang, ignoreCase = true) }
                    return@withReadDriver listOfNotNull(single)
                }
                querySafely(
                    activeDriver,
                    "SELECT * FROM entries WHERE lang = ? AND lemma_lower = ? ORDER BY freq_rank ASC, id ASC LIMIT 8",
                    arrayOf(lang.lowercase(), low)
                ).map { mapEntry(it, DictMatchTier.EXACT_LEMMA) }
            }
        }

    suspend fun listTopicItems(topic: SurvivalTopic): List<TopicWordItem> =
        withContext(Dispatchers.IO) {
            withReadDriver { activeDriver, _ ->
                if (activeDriver == null) return@withReadDriver starterFallback.listTopicItems(topic)
                val rows = querySafely(
                    activeDriver,
                    """
                    SELECT t.topic_key, t.sort_order, t.scene_note_zh, t.scene_note_en,
                           e.id, e.lemma, e.pos, e.gender, e.ipa, e.zh_summary, e.en_summary
                    FROM topic_items t
                    JOIN entries e ON e.id = t.entry_id
                    WHERE t.topic_key = ?
                    ORDER BY t.sort_order ASC
                    """.trimIndent(),
                    arrayOf(topic.key)
                )
                if (rows.isEmpty()) {
                    return@withReadDriver starterFallback.listTopicItems(topic)
                }
                rows.map { r ->
                    TopicWordItem(
                        topic = topic,
                        sortOrder = intVal(r["sort_order"], 0),
                        entryId = longVal(r["id"], 0L),
                        lemma = str(r["lemma"]).orEmpty(),
                        pos = str(r["pos"]).orEmpty(),
                        gender = str(r["gender"]),
                        ipa = str(r["ipa"]),
                        zhSummary = str(r["zh_summary"]).orEmpty(),
                        enSummary = str(r["en_summary"]).orEmpty(),
                        sceneNoteZh = str(r["scene_note_zh"]).orEmpty(),
                        sceneNoteEn = str(r["scene_note_en"]).orEmpty(),
                        isFromStarterFallback = false
                    )
                }
            }
        }

    fun analyzeCompoundSync(word: String): CompoundAnalysis? = withReadDriver { activeDriver, _ ->
        if (activeDriver == null) {
            DanishCompoundSplitter.analyze(word) { starterFallback.lookupExactLemma(it) }
        } else {
            DanishCompoundSplitter.analyze(word) { findExactLemmaSync(activeDriver, it, "da") }
        }
    }

    fun detectPhraseCandidatesSync(tappedWord: String, context: LookupContext): List<PhraseCandidate> =
        withReadDriver { activeDriver, _ ->
            PhraseSnapper.detectCandidates(tappedWord, context) { phrase ->
                if (activeDriver == null) {
                    starterFallback.lookupExactLemma(phrase)
                } else {
                    findExactLemmaSync(activeDriver, phrase, null)
                }
            }
        }

    fun isFullDbLoaded(): Boolean = withReadDriver { d, _ -> d != null }

    /**
     * 按词条主键批量反查（供 DKEM 256d 语义检索与 Benchmark 校验复用）。
     */
    fun lookupEntriesByIds(ids: List<Long>): Map<Long, LexiconEntry> = withReadDriver { activeDriver, _ ->
        if (activeDriver == null) return@withReadDriver emptyMap()
        val distinct = ids.distinct()
        if (distinct.isEmpty()) return@withReadDriver emptyMap()
        val map = LinkedHashMap<Long, LexiconEntry>(distinct.size)
        distinct.chunked(200).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val args = chunk.map { it.toString() }.toTypedArray()
            querySafely(
                activeDriver,
                "SELECT * FROM entries WHERE id IN ($placeholders)",
                args
            ).forEach { row ->
                val entry = mapEntry(row, DictMatchTier.SEMANTIC_CONCEPT)
                map[entry.id] = entry
            }
        }
        map
    }

    /**
     * P7 零拷贝 DKEM 256d 丹麦语概念语义检索（仅召回丹麦语词条，EN 过滤时直接返回空列表）。
     */
    suspend fun semanticSearch(
        queryUnitVec: FloatArray,
        langFilter: DictLangFilter = DictLangFilter.ALL,
        limit: Int = 20,
        minCosine: Float = 0.34f
    ): List<LexiconEntry> = withContext(Dispatchers.Default) {
        if (langFilter == DictLangFilter.EN || langFilter == DictLangFilter.SAVED) {
            return@withContext emptyList()
        }
        withReadDriver { activeDriver, idx ->
            if (activeDriver == null || idx == null) return@withReadDriver emptyList()
            val hits = idx.searchTopK(queryUnitVec, topK = limit.coerceAtLeast(1), minCosine = minCosine)
            if (hits.isEmpty()) return@withReadDriver emptyList()
            val entryMap = lookupEntriesByIds(hits.map { it.entryId })
            hits.mapNotNull { hit ->
                entryMap[hit.entryId]?.copy(
                    matchTier = DictMatchTier.SEMANTIC_CONCEPT,
                    semanticScore = hit.cosine
                )
            }
        }
    }

    /**
     * P12 OCR 词库吸附：批量查询丹麦语精确词头/屈折形最低 freq_rank（零常驻堆内存，复用现有索引）。
     * 若词形以 -s 结尾且去掉 s 后在词库存在以 -e 结尾的丹麦语动词，则作为合法被动式授予 rank + 1500。
     */
    fun findDanishExactRanksSync(wordsLower: Set<String>): Map<String, Int> = withReadDriver { activeDriver, _ ->
        if (activeDriver == null) return@withReadDriver emptyMap()
        val clean = wordsLower.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return@withReadDriver emptyMap()

        val ranks = HashMap<String, Int>(clean.size)
        fun recordRank(word: String, rank: Int) {
            val prev = ranks[word]
            if (prev == null || rank < prev) {
                ranks[word] = rank
            }
        }

        clean.chunked(200).forEach { chunk ->
            val ph = chunk.joinToString(",") { "?" }
            val args = chunk.toTypedArray()
            querySafely(
                activeDriver,
                "SELECT lemma_lower AS w, MIN(freq_rank) AS rk FROM entries " +
                    "WHERE lang = 'da' AND lemma_lower IN ($ph) GROUP BY lemma_lower",
                args
            ).forEach { row ->
                val w = str(row["w"]) ?: return@forEach
                recordRank(w, intVal(row["rk"], 999_999))
            }
            querySafely(
                activeDriver,
                "SELECT i.form_lower AS w, MIN(e.freq_rank) AS rk FROM inflections i " +
                    "JOIN entries e ON e.id = i.entry_id " +
                    "WHERE i.lang = 'da' AND i.form_lower IN ($ph) GROUP BY i.form_lower",
                args
            ).forEach { row ->
                val w = str(row["w"]) ?: return@forEach
                recordRank(w, intVal(row["rk"], 999_999))
            }
        }

        val passiveStemToWords = HashMap<String, MutableList<String>>()
        for (w in clean) {
            if (w !in ranks && w.length >= 4 && w.endsWith('s')) {
                val stem = w.dropLast(1)
                if (stem.endsWith('e')) {
                    passiveStemToWords.getOrPut(stem) { mutableListOf() }.add(w)
                }
            }
        }
        if (passiveStemToWords.isNotEmpty()) {
            passiveStemToWords.keys.toList().chunked(200).forEach { chunk ->
                val ph = chunk.joinToString(",") { "?" }
                querySafely(
                    activeDriver,
                    "SELECT lemma_lower AS w, MIN(freq_rank) AS rk FROM entries " +
                        "WHERE lang = 'da' AND pos = 'verb' AND lemma_lower IN ($ph) GROUP BY lemma_lower",
                    chunk.toTypedArray()
                ).forEach { row ->
                    val stem = str(row["w"]) ?: return@forEach
                    val rk = intVal(row["rk"], 999_999) + 1500
                    passiveStemToWords[stem]?.forEach { passiveWord ->
                        recordRank(passiveWord, rk)
                    }
                }
            }
        }
        ranks
    }

    /**
     * P12 OCR 词库吸附：按规范化 search_ascii / form_ascii 键批量检索含 æ/ø/å 的丹麦语候选词与 freq_rank。
     */
    fun findDanishDiacriticCandidatesByAsciiSync(asciiKeys: Set<String>): List<Pair<String, Int>> =
        withReadDriver { activeDriver, _ ->
            if (activeDriver == null) return@withReadDriver emptyList()
            val clean = asciiKeys.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
            if (clean.isEmpty()) return@withReadDriver emptyList()

            val bestByWord = HashMap<String, Int>()
            fun accept(word: String, rank: Int) {
                if (word.any { it == 'æ' || it == 'ø' || it == 'å' }) {
                    val prev = bestByWord[word]
                    if (prev == null || rank < prev) {
                        bestByWord[word] = rank
                    }
                }
            }

            clean.chunked(180).forEach { chunk ->
                val ph = chunk.joinToString(",") { "?" }
                val args = chunk.toTypedArray()
                querySafely(
                    activeDriver,
                    "SELECT lemma_lower AS w, freq_rank AS rk FROM entries " +
                        "WHERE lang = 'da' AND search_ascii IN ($ph)",
                    args
                ).forEach { row ->
                    val w = str(row["w"]) ?: return@forEach
                    accept(w, intVal(row["rk"], 999_999))
                }
                querySafely(
                    activeDriver,
                    "SELECT i.form_lower AS w, e.freq_rank AS rk FROM inflections i " +
                        "JOIN entries e ON e.id = i.entry_id " +
                        "WHERE i.lang = 'da' AND i.form_ascii IN ($ph)",
                    args
                ).forEach { row ->
                    val w = str(row["w"]) ?: return@forEach
                    accept(w, intVal(row["rk"], 999_999))
                }
            }

            bestByWord.entries.map { it.key to it.value }
        }

    /**
     * P17 术语动态命中词形还原：批量将丹麦语屈折词形映射回词库主词头集合（供 MT 术语过滤器使用）。
     */
    fun findDanishLemmasForFormsSync(formsLower: Set<String>): Map<String, Set<String>> =
        withReadDriver { activeDriver, _ ->
            if (activeDriver == null) return@withReadDriver emptyMap()
            val clean = formsLower.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
            if (clean.isEmpty()) return@withReadDriver emptyMap()

            val result = HashMap<String, MutableSet<String>>(clean.size)
            clean.chunked(500).forEach { chunk ->
                val ph = chunk.joinToString(",") { "?" }
                querySafely(
                    activeDriver,
                    "SELECT i.form_lower AS f, e.lemma_lower AS l FROM inflections i " +
                        "JOIN entries e ON e.id = i.entry_id " +
                        "WHERE i.lang = 'da' AND i.form_lower IN ($ph)",
                    chunk.toTypedArray()
                ).forEach { row ->
                    val form = str(row["f"])?.trim()?.lowercase() ?: return@forEach
                    val lemma = str(row["l"])?.trim()?.lowercase() ?: return@forEach
                    if (form.isNotEmpty() && lemma.isNotEmpty()) {
                        result.getOrPut(form) { HashSet() }.add(lemma)
                    }
                }
            }
            result
        }

    fun close() = rwLock.write {
        driver?.let { runCatching { it.close() } }
        driver = null
        openedPath = null
        vectorIndex?.let { runCatching { it.close() } }
        vectorIndex = null
    }

    private fun ensureDriver(): LexiconSqlDriver? = rwLock.read {
        driver?.takeIf { it.isOpen() }
    }

    private fun findExactLemmaSync(
        activeDriver: LexiconSqlDriver,
        lemma: String,
        lang: String?
    ): LexiconEntry? {
        val low = lemma.trim().lowercase()
        if (low.isEmpty()) return null
        val sql = if (lang != null) {
            "SELECT * FROM entries WHERE lemma_lower = ? AND lang = ? ORDER BY freq_rank ASC LIMIT 1"
        } else {
            "SELECT * FROM entries WHERE lemma_lower = ? ORDER BY freq_rank ASC LIMIT 1"
        }
        val args = if (lang != null) arrayOf(low, lang) else arrayOf(low)
        return querySafely(activeDriver, sql, args).firstOrNull()?.let { mapEntry(it, DictMatchTier.EXACT_LEMMA) }
    }

    private fun querySafely(
        activeDriver: LexiconSqlDriver,
        sql: String,
        args: Array<String>
    ): List<Map<String, Any?>> = runCatching {
        activeDriver.rawQuery(sql, args)
    }.getOrDefault(emptyList())

    private fun mapEntry(
        row: Map<String, Any?>,
        tier: DictMatchTier,
        matchedForm: String? = null,
        matchedTag: String? = null
    ): LexiconEntry {
        val sensesJson = str(row["senses_json"]) ?: "[]"
        val inflJson = str(row["inflections_json"])
        val relatedJson = str(row["related_json"])
        return LexiconEntry(
            id = longVal(row["id"], 0L),
            lang = str(row["lang"]) ?: "da",
            lemma = str(row["lemma"]).orEmpty(),
            pos = str(row["pos"]).orEmpty(),
            gender = str(row["gender"])?.takeIf { it.isNotBlank() },
            ipa = str(row["ipa"])?.takeIf { it.isNotBlank() },
            freqRank = intVal(row["freq_rank"], 999_999),
            tags = str(row["tags"]).orEmpty(),
            zhSummary = str(row["zh_summary"]).orEmpty(),
            enSummary = str(row["en_summary"]).orEmpty(),
            senses = parseSenses(sensesJson),
            inflections = parseInflections(inflJson),
            etymology = str(row["etymology"])?.takeIf { it.isNotBlank() },
            related = parseStringArray(relatedJson),
            matchedInflectionForm = matchedForm,
            matchedInflectionTag = matchedTag,
            matchTier = tier,
            isFromStarterFallback = false
        )
    }

    private fun parseSenses(raw: String): List<LexiconSense> = runCatching {
        val arr = JSONArray(raw)
        val list = ArrayList<LexiconSense>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val exList = mutableListOf<LexiconExample>()
            val exArr = obj.optJSONArray("examples")
            if (exArr != null) {
                for (j in 0 until exArr.length()) {
                    val eo = exArr.optJSONObject(j) ?: continue
                    val src = eo.optString("src").trim()
                    if (src.isNotEmpty()) {
                        exList += LexiconExample(src = src, tr = eo.optString("tr").trim())
                    }
                }
            }
            list += LexiconSense(
                pos = obj.optString("pos", ""),
                zh = obj.optString("zh", ""),
                en = obj.optString("en", ""),
                examples = exList
            )
        }
        list
    }.getOrDefault(emptyList())

    private fun parseInflections(raw: String?): List<LexiconInflectionForm> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<LexiconInflectionForm>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val f = obj.optString("form").trim()
                val t = obj.optString("tag").trim()
                if (f.isNotEmpty() && !t.contains("inflection-template", ignoreCase = true)) {
                    list += LexiconInflectionForm(form = f, tag = t)
                }
            }
            list
        }.getOrDefault(emptyList())
    }

    private fun parseStringArray(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> arr.optString(i).trim().takeIf { it.isNotEmpty() } }
        }.getOrDefault(emptyList())
    }

    private fun computeInfoLocked(
        file: File?,
        opened: LexiconSqlDriver?,
        idx: DkemMappedVectorIndex?
    ): LexiconDatabaseInfo {
        if (file == null || opened == null) {
            return LexiconDatabaseInfo(
                isFullDbLoaded = false,
                topicCount = starterFallback.allEntries().size,
                isVectorIndexLoaded = idx != null,
                vectorCount = idx?.count ?: 0
            )
        }
        var ver = ""
        var builder = ""
        querySafely(opened, "SELECT key, value FROM meta", emptyArray()).forEach { r ->
            when (str(r["key"])) {
                "schema_version" -> ver = str(r["value"]).orEmpty()
                "builder" -> builder = str(r["value"]).orEmpty()
            }
        }
        var da = 0
        var en = 0
        querySafely(opened, "SELECT lang, COUNT(*) AS cnt FROM entries GROUP BY lang", emptyArray()).forEach { r ->
            when (str(r["lang"])) {
                "da" -> da = intVal(r["cnt"], 0)
                "en" -> en = intVal(r["cnt"], 0)
            }
        }
        val tCount = querySafely(opened, "SELECT COUNT(*) AS cnt FROM topic_items", emptyArray())
            .firstOrNull()?.let { intVal(it["cnt"], 0) } ?: 0

        return LexiconDatabaseInfo(
            isFullDbLoaded = true,
            dbPath = file.absolutePath,
            dbSizeBytes = file.length(),
            schemaVersion = ver,
            builder = builder,
            daCount = da,
            enCount = en,
            topicCount = tCount,
            isVectorIndexLoaded = idx != null,
            vectorCount = idx?.count ?: 0
        )
    }

    private fun str(v: Any?): String? = v?.toString()
    private fun intVal(v: Any?, default: Int): Int = (v as? Number)?.toInt() ?: v?.toString()?.toIntOrNull() ?: default
    private fun longVal(v: Any?, default: Long): Long = (v as? Number)?.toLong() ?: v?.toString()?.toLongOrNull() ?: default
}
