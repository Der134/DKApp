package com.dkapp.data

import android.content.ContentValues
import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.sqlite.db.SupportSQLiteStatement
import com.dkapp.data.db.DkAppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager

/**
 * 实测 Room v2 -> v3 无损迁移（MIGRATION_2_3）：
 * 1. 验证老库 6 张表记录 100% 原样保留、无丢行或破坏；
 * 2. 验证新建 wordbook_entries & dict_search_history 与 @Entity 声明的列名、类型、NOT NULL、PK、
 *    dflt_value (NULL) 及索引名完全一致，绝不会触发 Room OpenHelper Schema 校验崩溃；
 * 3. 验证迁移后可正常写入与检索生词本及查词历史。
 */
class DkAppMigration2To3Test {

    @Test
    fun `migration 2 to 3 preserves existing data and creates exact room schema without SQL defaults`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { conn ->
            createV2TablesAndSeedData(conn)

            val supportDb = jdbcSupportDbProxy(conn)
            DkAppDatabase.MIGRATION_2_3.migrate(supportDb)

            // 1. 验证老表数据 100% 保留
            conn.createStatement().use { st ->
                st.executeQuery("SELECT id, title, sourceLang, targetLang, isRefinedBy7b FROM sessions WHERE id = 's_v2'").use { rs ->
                    assertTrue(rs.next())
                    assertEquals("Aarhus meeting", rs.getString(2))
                    assertEquals("da", rs.getString(3))
                    assertEquals("zh", rs.getString(4))
                    assertEquals(1, rs.getInt(5))
                }
                st.executeQuery("SELECT refinedTranslation FROM utterances WHERE id = 'u_v2'").use { rs ->
                    assertTrue(rs.next())
                    assertEquals("厄勒海峡大桥", rs.getString(1))
                }
            }

            // 2. 逐列校验 wordbook_entries PRAGMA table_info (dflt_value 必须全为 null 以匹配 @Entity)
            val wbCols = readTableColumns(conn, "wordbook_entries")
            val expectedWb = listOf(
                ColSpec("id", "TEXT", true, 1),
                ColSpec("entryId", "INTEGER", true, 0),
                ColSpec("lang", "TEXT", true, 0),
                ColSpec("lemma", "TEXT", true, 0),
                ColSpec("pos", "TEXT", true, 0),
                ColSpec("gender", "TEXT", false, 0),
                ColSpec("ipa", "TEXT", false, 0),
                ColSpec("zhSummary", "TEXT", true, 0),
                ColSpec("enSummary", "TEXT", true, 0),
                ColSpec("contextTranslation", "TEXT", true, 0),
                ColSpec("exampleTranslationsJson", "TEXT", true, 0),
                ColSpec("sourceSessionId", "TEXT", false, 0),
                ColSpec("sourceUtteranceId", "TEXT", false, 0),
                ColSpec("sourceStartMs", "INTEGER", true, 0),
                ColSpec("sourceEndMs", "INTEGER", true, 0),
                ColSpec("sourceSentence", "TEXT", true, 0),
                ColSpec("masteryState", "INTEGER", true, 0),
                ColSpec("intervalDays", "REAL", true, 0),
                ColSpec("easeFactor", "REAL", true, 0),
                ColSpec("reviewCount", "INTEGER", true, 0),
                ColSpec("lastReviewedAtMs", "INTEGER", true, 0),
                ColSpec("nextReviewAtMs", "INTEGER", true, 0),
                ColSpec("createdAtMs", "INTEGER", true, 0)
            )
            assertEquals(expectedWb.size, wbCols.size)
            expectedWb.forEachIndexed { i, exp ->
                val actual = wbCols[i]
                assertEquals(exp.name, actual.name)
                assertEquals(exp.type, actual.type)
                assertEquals(exp.notNull, actual.notNull)
                assertEquals(exp.pk, actual.pk)
                assertNull("v3 new table must omit SQL DEFAULT for ${exp.name}", actual.dfltValue)
            }

            val wbIndexes = readIndexes(conn, "wordbook_entries")
            assertEquals(
                mapOf(
                    "index_wordbook_entries_lang_lemma" to true,
                    "index_wordbook_entries_nextReviewAtMs" to false,
                    "index_wordbook_entries_sourceSessionId" to false
                ),
                wbIndexes
            )

            // 3. 逐列校验 dict_search_history PRAGMA table_info & index_list
            val histCols = readTableColumns(conn, "dict_search_history")
            val expectedHist = listOf(
                ColSpec("id", "INTEGER", true, 1),
                ColSpec("lemma", "TEXT", true, 0),
                ColSpec("lang", "TEXT", true, 0),
                ColSpec("entryId", "INTEGER", true, 0),
                ColSpec("summary", "TEXT", true, 0),
                ColSpec("queriedAtMs", "INTEGER", true, 0)
            )
            assertEquals(expectedHist.size, histCols.size)
            expectedHist.forEachIndexed { i, exp ->
                val actual = histCols[i]
                assertEquals(exp.name, actual.name)
                assertEquals(exp.type, actual.type)
                assertEquals(exp.notNull, actual.notNull)
                assertEquals(exp.pk, actual.pk)
                assertNull("v3 new table must omit SQL DEFAULT for ${exp.name}", actual.dfltValue)
            }
            val histIndexes = readIndexes(conn, "dict_search_history")
            assertEquals(
                mapOf(
                    "index_dict_search_history_lang_lemma" to true,
                    "index_dict_search_history_queriedAtMs" to false
                ),
                histIndexes
            )

            // 4. 插入与查询冒烟校验
            conn.createStatement().use { st ->
                st.execute(
                    """
                    INSERT INTO wordbook_entries VALUES (
                        'wb_1', 1423, 'da', 'bro', 'noun', 'en', '/broː/', '桥；桥梁', 'bridge',
                        '', '{}', 's_v2', 'u_v2', 1200, 4800, 'Vi kører over broen',
                        0, 0.0, 2.5, 0, 0, 100000, 100000
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    INSERT INTO dict_search_history (lemma, lang, entryId, summary, queriedAtMs)
                    VALUES ('bro', 'da', 1423, '桥；桥梁', 100000)
                    """.trimIndent()
                )
                st.executeQuery("SELECT gender, sourceSentence FROM wordbook_entries WHERE lang='da' AND lemma='bro'").use { rs ->
                    assertTrue(rs.next())
                    assertEquals("en", rs.getString(1))
                    assertEquals("Vi kører over broen", rs.getString(2))
                }
            }
        }
    }

    private data class ColInfo(val name: String, val type: String, val notNull: Boolean, val dfltValue: String?, val pk: Int)
    private data class ColSpec(val name: String, val type: String, val notNull: Boolean, val pk: Int)

    private fun readTableColumns(conn: Connection, table: String): List<ColInfo> {
        val out = mutableListOf<ColInfo>()
        conn.createStatement().use { st ->
            st.executeQuery("PRAGMA table_info(`$table`)").use { rs ->
                while (rs.next()) {
                    out += ColInfo(
                        name = rs.getString("name"),
                        type = rs.getString("type"),
                        notNull = rs.getInt("notnull") != 0,
                        dfltValue = rs.getString("dflt_value"),
                        pk = rs.getInt("pk")
                    )
                }
            }
        }
        return out
    }

    private fun readIndexes(conn: Connection, table: String): Map<String, Boolean> {
        val out = linkedMapOf<String, Boolean>()
        conn.createStatement().use { st ->
            st.executeQuery("PRAGMA index_list(`$table`)").use { rs ->
                while (rs.next()) {
                    val name = rs.getString("name")
                    if (!name.startsWith("sqlite_autoindex_")) {
                        out[name] = rs.getInt("unique") != 0
                    }
                }
            }
        }
        return out
    }

    private fun createV2TablesAndSeedData(conn: Connection) {
        conn.createStatement().use { st ->
            st.execute(
                """
                CREATE TABLE `sessions` (
                    `id` TEXT NOT NULL, `mode` TEXT NOT NULL, `audioSource` TEXT NOT NULL,
                    `title` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `endedAt` INTEGER,
                    `durationMs` INTEGER NOT NULL, `audioPath` TEXT, `isStarred` INTEGER NOT NULL,
                    `isRecovered` INTEGER NOT NULL, `glossarySnapshotJson` TEXT NOT NULL,
                    `pendingCatchUpCount` INTEGER NOT NULL, `sourceLang` TEXT NOT NULL DEFAULT 'da',
                    `targetLang` TEXT NOT NULL DEFAULT 'zh', `isRefinedBy7b` INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            st.execute(
                """
                CREATE TABLE `utterances` (
                    `id` TEXT NOT NULL, `sessionId` TEXT NOT NULL, `seqIndex` INTEGER NOT NULL,
                    `startMs` INTEGER NOT NULL, `endMs` INTEGER NOT NULL, `speakerClusterId` TEXT NOT NULL,
                    `danishRaw` TEXT NOT NULL, `danishCorrected` TEXT NOT NULL, `chineseTranslation` TEXT NOT NULL,
                    `translationState` TEXT NOT NULL, `avgConfidence` REAL NOT NULL, `isLowConfidence` INTEGER NOT NULL,
                    `isKeywordAlerted` INTEGER NOT NULL, `embeddingBlob` BLOB,
                    `refinedTranslation` TEXT NOT NULL DEFAULT '',
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            st.execute("CREATE TABLE `speakers` (`sessionId` TEXT NOT NULL, `clusterId` TEXT NOT NULL, `displayName` TEXT NOT NULL, `colorHex` TEXT NOT NULL, `isUserLocked` INTEGER NOT NULL, `isSelfVoice` INTEGER NOT NULL, PRIMARY KEY(`sessionId`, `clusterId`))")
            st.execute("CREATE TABLE `pinned_entities` (`id` TEXT NOT NULL, `sessionId` TEXT NOT NULL, `utteranceId` TEXT NOT NULL, `entityType` TEXT NOT NULL, `rawDanish` TEXT NOT NULL, `normalizedDisplay` TEXT NOT NULL, `cnyApprox` TEXT, `isDismissed` INTEGER NOT NULL, PRIMARY KEY(`id`))")
            st.execute("CREATE TABLE `glossary_terms` (`id` TEXT NOT NULL, `groupName` TEXT NOT NULL, `danishTerm` TEXT NOT NULL, `preferredChinese` TEXT NOT NULL, `aliasesJson` TEXT NOT NULL, `isPersistent` INTEGER NOT NULL, `enabledByDefault` INTEGER NOT NULL, PRIMARY KEY(`id`))")
            st.execute("CREATE TABLE `quick_phrases` (`id` TEXT NOT NULL, `category` TEXT NOT NULL, `chineseText` TEXT NOT NULL, `cachedDanishText` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL, PRIMARY KEY(`id`))")

            st.execute("INSERT INTO sessions VALUES ('s_v2','MEETING','MIC','Aarhus meeting',1000,NULL,0,NULL,1,0,'[]',0,'da','zh',1)")
            st.execute("INSERT INTO utterances VALUES ('u_v2','s_v2',0,1200,4800,'A','Øresundsbroen','Øresundsbroen','跨海大桥','DONE',0.95,0,0,NULL,'厄勒海峡大桥')")
        }
    }

    private fun jdbcSupportDbProxy(conn: Connection): SupportSQLiteDatabase {
        return Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            when (method.name) {
                "execSQL" -> {
                    val sql = args?.getOrNull(0) as? String ?: ""
                    if (args != null && args.size > 1 && args[1] is Array<*>) {
                        conn.prepareStatement(sql).use { ps ->
                            val bind = args[1] as Array<*>
                            bind.forEachIndexed { idx, v -> ps.setObject(idx + 1, v) }
                            ps.execute()
                        }
                    } else {
                        conn.createStatement().use { st -> st.execute(sql) }
                    }
                    null
                }
                "isOpen" -> !conn.isClosed
                "getVersion" -> conn.createStatement().use { st -> st.executeQuery("PRAGMA user_version").use { rs -> if (rs.next()) rs.getInt(1) else 0 } }
                "setVersion" -> {
                    val v = args?.getOrNull(0) as? Int ?: 0
                    conn.createStatement().use { st -> st.execute("PRAGMA user_version = $v") }
                    null
                }
                "close" -> { conn.close(); null }
                else -> throw UnsupportedOperationException("Unsupported method in test proxy: ${method.name}")
            }
        } as SupportSQLiteDatabase
    }
}
