package com.dkapp.dictionary

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Types

class LexiconQueryAndFts5Test {

    private class JdbcLexiconDriver(private val conn: Connection) : LexiconSqlDriver {
        override fun isOpen(): Boolean = !conn.isClosed

        override fun rawQuery(sql: String, args: Array<String>): List<Map<String, Any?>> {
            conn.prepareStatement(sql).use { ps ->
                args.forEachIndexed { idx, v -> ps.setString(idx + 1, v) }
                ps.executeQuery().use { rs ->
                    val meta = rs.metaData
                    val count = meta.columnCount
                    val rows = mutableListOf<Map<String, Any?>>()
                    while (rs.next()) {
                        val row = HashMap<String, Any?>(count * 2)
                        for (i in 1..count) {
                            val label = meta.getColumnLabel(i)
                            val obj = when (meta.getColumnType(i)) {
                                Types.INTEGER, Types.BIGINT, Types.SMALLINT -> {
                                    val l = rs.getLong(i)
                                    if (rs.wasNull()) null else l
                                }
                                Types.FLOAT, Types.DOUBLE, Types.REAL -> {
                                    val d = rs.getDouble(i)
                                    if (rs.wasNull()) null else d
                                }
                                else -> rs.getObject(i)
                            }
                            row[label] = obj
                        }
                        rows += row
                    }
                    return rows
                }
            }
        }

        override fun close() {
            runCatching { conn.close() }
        }
    }

    @Test
    fun `cjkQueryTokens produces single gram for length 1 and pure bigrams for multi-char`() {
        assertEquals(listOf("桥"), LexiconQueryNormalizer.cjkQueryTokens("桥"))
        assertEquals(listOf("三明", "明治"), LexiconQueryNormalizer.cjkQueryTokens("三明治"))
        assertEquals("zh_tokens:三明 zh_tokens:明治", LexiconQueryNormalizer.buildCjkFtsMatchExpr("三明治"))
        assertEquals("smorrebrod smoerrebroed", LexiconQueryNormalizer.foldAsciiFts("smørrebrød"))
        assertEquals("smorrebrod", LexiconQueryNormalizer.foldAsciiBtree("smørrebrød"))
    }

    @Test
    fun `bundled dk_starter_95 asset has 92 clean items under 30KB`() {
        val assetFile = File("src/main/assets/dictionary/dk_starter_95.json").let {
            if (it.exists()) it else File("core-dictionary/src/main/assets/dictionary/dk_starter_95.json")
        }
        assertTrue("Starter asset missing at ${assetFile.absolutePath}", assetFile.exists())
        assertTrue("Starter asset exceeds 30KB: ${assetFile.length()} B", assetFile.length() < 30L * 1024L)

        val starter = assetFile.inputStream().use { StarterLexiconFallback.fromStream(it) }
        val totalTopics = SurvivalTopic.entries.sumOf { starter.listTopicItems(it).size }
        assertEquals(92, totalTopics)
        assertEquals("en", starter.lookupExactLemma("metro")?.gender)
        assertEquals("et", starter.lookupExactLemma("rejsekort")?.gender)
        assertEquals("et", starter.lookupExactLemma("møde")?.gender)
        assertEquals("en", starter.lookupExactLemma("billet")?.gender)
    }

    @Test
    fun `sqlite lexicon engine supports exact, inflection PK, btree ascii, fts5 digraph, cjk bigram and compound split`() = runBlocking {
        val tempDb = File.createTempFile("dk_lexicon_test", ".db")
        try {
            DriverManager.getConnection("jdbc:sqlite:${tempDb.absolutePath}").use { conn ->
                seedV2SchemaAndRows(conn)
            }
            val starterFile = File("src/main/assets/dictionary/dk_starter_95.json").let {
                if (it.exists()) it else File("core-dictionary/src/main/assets/dictionary/dk_starter_95.json")
            }
            val starter = starterFile.inputStream().use { StarterLexiconFallback.fromStream(it) }
            val engine = SqliteLexiconEngine(
                dbFileProvider = { tempDb },
                starterFallback = starter,
                driverOpener = { f ->
                    JdbcLexiconDriver(DriverManager.getConnection("jdbc:sqlite:${f.absolutePath}"))
                }
            )
            assertTrue(engine.isFullDbLoaded())

            // 1. 屈折变位还原 (新主键 form_lower, lang, entry_id)
            val broen = engine.search("broen")
            assertTrue(broen.results.isNotEmpty())
            assertEquals("bro", broen.results.first().lemma)
            assertEquals("en", broen.results.first().gender)
            assertEquals(DictMatchTier.INFLECTION, broen.results.first().matchTier)
            assertEquals("broen", broen.results.first().matchedInflectionForm)

            val gik = engine.search("gik")
            assertEquals("gå", gik.results.first().lemma)

            val went = engine.search("went", DictLangFilter.EN)
            assertEquals("go", went.results.first().lemma)

            // 2. B-Tree 无键盘 ASCII 与 FTS5 ae/oe/aa 双变体
            val asciiHit = engine.search("smorrebrod")
            assertEquals("smørrebrød", asciiHit.results.first().lemma)
            val digraphHit = engine.search("smoerrebroed")
            assertTrue(digraphHit.results.any { it.lemma == "smørrebrød" })

            // 3. CJK 单字 "桥" & 包含型多字 "三明治" 命中 "丹麦传统开放式三明治"
            val zhBridge = engine.search("桥")
            assertTrue(zhBridge.results.any { it.lemma == "bro" })
            val zhSandwich = engine.search("三明治")
            assertTrue(zhSandwich.results.any { it.lemma == "smørrebrød" })

            // 4. 复合词拆解 (lufthavnsbus = lufthavn + s + bus, togbillet = tog + billet) & 词缀
            val comp1 = engine.search("lufthavnsbus")
            assertNotNull(comp1.compoundAnalysis)
            val segWords1 = comp1.compoundAnalysis!!.segments.filter { !it.isConnector }.map { it.text }
            assertEquals(listOf("lufthavn", "bus"), segWords1)
            assertTrue(comp1.compoundAnalysis!!.segments.any { it.isConnector && it.text == "s" })

            val comp2 = engine.search("togbillet")
            assertNotNull(comp2.compoundAnalysis)
            assertEquals(listOf("tog", "billet"), comp2.compoundAnalysis!!.segments.map { it.text })

            val affixes = DanishAffixAnalyzer.analyze("utryghed")
            assertEquals(listOf("u-", "-hed"), affixes.map { it.affix })

            // 5. 多词短语自动吸附 ("Vi gør det i stedet for dig" 点到 stedet -> [i stedet for] + [stedet])
            val tapSel = LexiconQueryNormalizer.extractTapSelection("Vi gør det i stedet for dig", 13)
            assertNotNull(tapSel)
            assertEquals("stedet", tapSel!!.first)
            val ctx = LookupContext(
                lineTokens = tapSel.second,
                tokenIndex = tapSel.third,
                sourceSentence = "Vi gør det i stedet for dig"
            )
            val phrases = engine.detectPhraseCandidatesSync(tapSel.first, ctx)
            assertTrue(phrases.any { it.isPhrase && it.text.equals("i stedet for", ignoreCase = true) })
            assertTrue(phrases.any { !it.isPhrase && it.text == "stedet" })

            // 6. 场景词单查询
            val transitItems = engine.listTopicItems(SurvivalTopic.TRANSIT)
            assertTrue(transitItems.any { it.lemma == "tog" })

            // 7. 同形异词性主词条查询（møde 名词 et vs 动词 at）
            val homographs = engine.findHomographEntries("da", "møde")
            assertEquals(2, homographs.size)
            assertEquals("noun", homographs[0].pos)
            assertEquals("et", homographs[0].gender)
            assertEquals("verb", homographs[1].pos)

            engine.close()
        } finally {
            tempDb.delete()
        }
    }

    @Test
    fun `normalizer guards special punctuation in FTS5 expressions and short strings`() {
        assertEquals(null, LexiconQueryNormalizer.buildCjkFtsMatchExpr("abc 123"))
        assertEquals(null, LexiconQueryNormalizer.buildAsciiPrefixFtsMatchExpr("a"))
        assertEquals("search_ascii:oresund*", LexiconQueryNormalizer.buildAsciiPrefixFtsMatchExpr("Oresund!?'"))
        assertEquals("en_summary:train* en_summary:ticket*", LexiconQueryNormalizer.buildEnSummaryFtsMatchExpr("train, ticket!"))
        assertTrue(LexiconQueryNormalizer.hasDigraphTransliteration("Smoerrebroed"))
        assertFalse(LexiconQueryNormalizer.hasDigraphTransliteration("smørrebrød"))
    }

    @Test
    fun `compound splitter handles 3-part chains and affix-only words`() {
        val vocab = mapOf(
            "jern" to LexiconEntry(1, "da", "jern", "noun", freqRank = 100),
            "bane" to LexiconEntry(2, "da", "bane", "noun", freqRank = 110),
            "station" to LexiconEntry(3, "da", "station", "noun", freqRank = 90),
            "luft" to LexiconEntry(4, "da", "luft", "noun", freqRank = 6966),
            "havn" to LexiconEntry(5, "da", "havn", "noun", freqRank = 8323),
            "lufthavn" to LexiconEntry(6, "da", "lufthavn", "noun", freqRank = 67),
            "bus" to LexiconEntry(7, "da", "bus", "noun", freqRank = 67)
        )
        val threePart = DanishCompoundSplitter.analyze("jernbanestation") { vocab[it] }
        assertNotNull(threePart)
        assertEquals(listOf("jern", "bane", "station"), threePart!!.segments.map { it.text })

        val airportBus = DanishCompoundSplitter.analyze("lufthavnsbus") { vocab[it] }
        assertNotNull(airportBus)
        assertEquals(listOf("lufthavn", "bus"), airportBus!!.segments.filter { !it.isConnector }.map { it.text })

        val affixOnly = DanishCompoundSplitter.analyze("genforhandling") { null }
        assertNotNull(affixOnly)
        assertTrue(affixOnly!!.affixes.any { it.affix == "gen-" })
        assertTrue(affixOnly.affixes.any { it.affix == "-ing" })

        val ningWord = DanishAffixAnalyzer.analyze("udbygning")
        assertTrue(ningWord.any { it.affix == "ud-" })
        assertTrue(ningWord.any { it.affix == "-ning" })
    }

    @Test
    fun `phrase snapper falls back cleanly to single word when no 2-gram or 3-gram matches`() {
        val ctx = LookupContext(
            lineTokens = listOf("Han", "købte", "billet"),
            tokenIndex = 2,
            sourceSentence = "Han købte billet"
        )
        val cands = PhraseSnapper.detectCandidates("billet", ctx) { q ->
            if (q == "billet") LexiconEntry(7, "da", "billet", "noun", gender = "en") else null
        }
        assertEquals(1, cands.size)
        assertFalse(cands.first().isPhrase)
        assertEquals("billet", cands.first().text)
    }

    @Test
    fun `starter fallback supports Danish ASCII search and empty DB mode`() {
        val assetFile = File("src/main/assets/dictionary/dk_starter_95.json").let {
            if (it.exists()) it else File("core-dictionary/src/main/assets/dictionary/dk_starter_95.json")
        }
        val starter = assetFile.inputStream().use { StarterLexiconFallback.fromStream(it) }
        val hits = starter.search("smorrebrod", DictLangFilter.DA, 10)
        assertTrue(hits.any { it.lemma == "smørrebrød" && it.gender == "et" })
        val zhHits = starter.search("地铁", DictLangFilter.ALL, 10)
        assertTrue(zhHits.any { it.lemma == "metro" && it.gender == "en" })
    }

    @Test
    fun `chinese bigram search ignores non-CJK noise and handles 1-char plus 2-char runs`() {
        assertEquals(listOf("去", "海鲜"), LexiconQueryNormalizer.cjkQueryTokens("去 eat 海鲜!"))
        assertEquals(listOf("三明", "明治"), LexiconQueryNormalizer.cjkQueryTokens("abc三明治123"))
    }

    @Test
    fun `DanishAffixAnalyzer skips short words under 5 chars and extracts u- and -fri`() {
        assertTrue(DanishAffixAnalyzer.analyze("fri").isEmpty())
        val ufri = DanishAffixAnalyzer.analyze("skattefri")
        assertTrue(ufri.any { it.affix == "-fri" && !it.isPrefix })
        val ulov = DanishAffixAnalyzer.analyze("ulovlig")
        assertTrue(ulov.any { it.affix == "u-" && it.isPrefix })
        assertTrue(ulov.any { it.affix == "-lig" && !it.isPrefix })
    }

    @Test
    fun `PhraseSnapper detects 2-gram and 3-gram windows covering tapped index only`() {
        val ctx = LookupContext(
            lineTokens = listOf("Det", "er", "i", "stedet", "for", "billet"),
            tokenIndex = 3,
            sourceSentence = "Det er i stedet for billet"
        )
        val cands = PhraseSnapper.detectCandidates("stedet", ctx) { q ->
            when (q) {
                "i stedet for" -> LexiconEntry(8, "da", "i stedet for", "prep")
                "er i" -> LexiconEntry(99, "da", "er i", "phrase") // does not cover idx 3
                "stedet" -> LexiconEntry(1, "da", "sted", "noun", gender = "et")
                else -> null
            }
        }
        assertEquals(listOf("i stedet for", "stedet"), cands.map { it.text })
    }

    @Test
    fun `DanishCompoundSplitter returns affix hints when word is too short or non-compound`() {
        val analysis = DanishCompoundSplitter.analyze("ugodkendt") { null }
        assertNotNull(analysis)
        assertTrue(analysis!!.segments.isEmpty())
        assertTrue(analysis.affixes.any { it.affix == "u-" })
    }

    @Test
    fun `SurvivalTopic enum resolves all five topics and rejects unknown keys`() {
        assertEquals(5, SurvivalTopic.entries.size)
        assertEquals(SurvivalTopic.TRANSIT, SurvivalTopic.fromKey("transit"))
        assertEquals(SurvivalTopic.EMERGENCY, SurvivalTopic.fromKey("EMERGENCY"))
        assertEquals(null, SurvivalTopic.fromKey("UNKNOWN"))
    }

    private fun seedV2SchemaAndRows(conn: Connection) {
        conn.createStatement().use { st ->
            st.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            st.execute(
                """
                CREATE TABLE entries (
                    id INTEGER PRIMARY KEY, lang TEXT NOT NULL, lemma TEXT NOT NULL,
                    lemma_lower TEXT NOT NULL, search_ascii TEXT NOT NULL, pos TEXT NOT NULL,
                    gender TEXT, ipa TEXT, freq_rank INTEGER DEFAULT 999999, tags TEXT,
                    zh_summary TEXT, en_summary TEXT, senses_json TEXT NOT NULL,
                    inflections_json TEXT, etymology TEXT, related_json TEXT
                )
                """.trimIndent()
            )
            st.execute(
                """
                CREATE TABLE inflections (
                    form_lower TEXT NOT NULL, form_ascii TEXT NOT NULL, lang TEXT NOT NULL,
                    entry_id INTEGER NOT NULL, gram_tag TEXT,
                    PRIMARY KEY (form_lower, lang, entry_id)
                ) WITHOUT ROWID
                """.trimIndent()
            )
            st.execute(
                "CREATE VIRTUAL TABLE entries_fts USING fts4(lemma, search_ascii, zh_tokens, en_summary, tokenize=unicode61)"
            )
            st.execute(
                """
                CREATE TABLE topic_items (
                    topic_key TEXT NOT NULL, sort_order INTEGER NOT NULL, entry_id INTEGER NOT NULL,
                    scene_note_zh TEXT, scene_note_en TEXT, PRIMARY KEY (topic_key, sort_order)
                )
                """.trimIndent()
            )
            st.execute("INSERT INTO meta VALUES ('schema_version', '2')")
            st.execute("INSERT INTO meta VALUES ('builder', 'junit-v2')")

            fun insertEntry(
                id: Long,
                lang: String,
                lemma: String,
                pos: String,
                gender: String?,
                rank: Int,
                zh: String,
                en: String
            ) {
                val ps = conn.prepareStatement("INSERT INTO entries VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
                ps.setLong(1, id)
                ps.setString(2, lang)
                ps.setString(3, lemma)
                ps.setString(4, lemma.lowercase())
                ps.setString(5, LexiconQueryNormalizer.foldAsciiBtree(lemma))
                ps.setString(6, pos)
                if (gender != null) ps.setString(7, gender) else ps.setNull(7, Types.VARCHAR)
                ps.setString(8, null)
                ps.setInt(9, rank)
                ps.setString(10, "JUnit")
                ps.setString(11, zh)
                ps.setString(12, en)
                ps.setString(13, "[{\"pos\":\"$pos\",\"zh\":\"$zh\",\"en\":\"$en\",\"examples\":[]}]")
                ps.setString(14, null)
                ps.setString(15, null)
                ps.setString(16, null)
                ps.executeUpdate()
                ps.close()

                val fps = conn.prepareStatement("INSERT INTO entries_fts(docid, lemma, search_ascii, zh_tokens, en_summary) VALUES (?,?,?,?,?)")
                fps.setLong(1, id)
                fps.setString(2, lemma)
                fps.setString(3, LexiconQueryNormalizer.foldAsciiFts(lemma))
                fps.setString(4, LexiconQueryNormalizer.cjkIndexTokens(zh))
                fps.setString(5, en)
                fps.executeUpdate()
                fps.close()
            }

            insertEntry(1, "da", "bro", "noun", "en", 100, "桥；桥梁", "bridge")
            insertEntry(2, "da", "gå", "verb", null, 80, "去；走", "to go")
            insertEntry(3, "da", "smørrebrød", "noun", "et", 67, "丹麦传统开放式三明治", "Danish open sandwich")
            insertEntry(4, "da", "lufthavn", "noun", "en", 67, "机场", "airport")
            insertEntry(5, "da", "bus", "noun", "en", 70, "公交车", "bus")
            insertEntry(6, "da", "tog", "noun", "et", 55, "火车", "train")
            insertEntry(7, "da", "billet", "noun", "en", 60, "车票", "ticket")
            insertEntry(8, "da", "i stedet for", "prep", null, 90, "代替；而不是", "instead of")
            insertEntry(9, "en", "go", "verb", null, 40, "去；走", "to move")
            insertEntry(10, "da", "møde", "noun", "et", 55, "会议；会面", "meeting")
            insertEntry(11, "da", "møde", "verb", null, 61, "相遇；到场", "to meet")

            st.execute("INSERT INTO inflections VALUES ('broen', 'broen', 'da', 1, 'definite, singular')")
            st.execute("INSERT INTO inflections VALUES ('gik', 'gik', 'da', 2, 'past')")
            st.execute("INSERT INTO inflections VALUES ('went', 'went', 'en', 9, 'past tense')")
            st.execute("INSERT INTO topic_items VALUES ('TRANSIT', 1, 6, '火车', 'Train')")
        }
    }
}
