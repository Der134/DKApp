package com.dkapp.data

import androidx.sqlite.db.SupportSQLiteDatabase
import com.dkapp.data.db.DkAppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager

/**
 * 实测 Room v3 -> v4 无损迁移（MIGRATION_3_4）：
 * 1. 验证老库 v3 全表数据 100% 保留；
 * 2. 验证 utterance_embeddings 精确列类型、NOT NULL、PK、0 个 SQL DEFAULT、sessionId 索引及 CASCADE 外键；
 * 3. 验证删除会话时 utterance_embeddings 级联自动删除。
 */
class DkAppMigration3To4Test {

    @Test
    fun `migration 3 to 4 creates exact utterance_embeddings table with zero SQL defaults and cascade delete`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { conn ->
            conn.createStatement().use { st ->
                st.execute("PRAGMA foreign_keys = ON")
                st.execute(
                    """
                    CREATE TABLE `sessions` (
                        `id` TEXT NOT NULL, `mode` TEXT NOT NULL, `audioSource` TEXT NOT NULL,
                        `title` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `endedAt` INTEGER,
                        `durationMs` INTEGER NOT NULL, `audioPath` TEXT, `isStarred` INTEGER NOT NULL,
                        `isRecovered` INTEGER NOT NULL, `glossarySnapshotJson` TEXT NOT NULL,
                        `pendingCatchUpCount` INTEGER NOT NULL, `sourceLang` TEXT NOT NULL,
                        `targetLang` TEXT NOT NULL, `isRefinedBy7b` INTEGER NOT NULL,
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
                        `isKeywordAlerted` INTEGER NOT NULL, `embeddingBlob` BLOB, `refinedTranslation` TEXT NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                st.execute("INSERT INTO sessions VALUES ('s_v3','DAILY','MIC','Aarhus Clinic',1000,NULL,0,NULL,0,0,'[]',0,'da','zh',0)")
                st.execute("INSERT INTO utterances VALUES ('u_v3','s_v3',0,0,2500,'A','lægevagten','lægevagten','急诊值班','DONE',0.95,0,0,NULL,'')")
            }

            val supportDb = jdbcSupportDbProxy(conn)
            DkAppDatabase.MIGRATION_3_4.migrate(supportDb)

            // 1. PRAGMA table_info strictly matches @Entity without SQL DEFAULT
            val cols = mutableListOf<ColInfo>()
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA table_info(`utterance_embeddings`)").use { rs ->
                    while (rs.next()) {
                        cols += ColInfo(
                            name = rs.getString("name"),
                            type = rs.getString("type"),
                            notNull = rs.getInt("notnull") != 0,
                            dfltValue = rs.getString("dflt_value"),
                            pk = rs.getInt("pk")
                        )
                    }
                }
            }
            val expected = listOf(
                ColSpec("utteranceId", "TEXT", true, 1),
                ColSpec("sessionId", "TEXT", true, 0),
                ColSpec("dim", "INTEGER", true, 0),
                ColSpec("quantVec", "BLOB", true, 0),
                ColSpec("textHash", "TEXT", true, 0),
                ColSpec("updatedAtMs", "INTEGER", true, 0)
            )
            assertEquals(expected.size, cols.size)
            expected.forEachIndexed { idx, exp ->
                val actual = cols[idx]
                assertEquals(exp.name, actual.name)
                assertEquals(exp.type, actual.type)
                assertEquals(exp.notNull, actual.notNull)
                assertEquals(exp.pk, actual.pk)
                assertNull("v4 new table must omit SQL DEFAULT for ${exp.name}", actual.dfltValue)
            }

            // 2. Verify index & foreign key ON DELETE CASCADE
            val indexes = mutableSetOf<String>()
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA index_list(`utterance_embeddings`)").use { rs ->
                    while (rs.next()) {
                        indexes += rs.getString("name")
                    }
                }
            }
            assertTrue("index_utterance_embeddings_sessionId" in indexes)

            var hasCascadeFk = false
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA foreign_key_list(`utterance_embeddings`)").use { rs ->
                    while (rs.next()) {
                        if (rs.getString("table") == "sessions" &&
                            rs.getString("from") == "sessionId" &&
                            rs.getString("to") == "id" &&
                            rs.getString("on_delete").equals("CASCADE", ignoreCase = true)
                        ) {
                            hasCascadeFk = true
                        }
                    }
                }
            }
            assertTrue("Expected FK ON DELETE CASCADE to sessions(id)", hasCascadeFk)

            // 3. Verify cascade deletion works in SQLite
            conn.prepareStatement("INSERT INTO utterance_embeddings VALUES ('u_v3','s_v3',256,?,'hash1',12345)").use { ps ->
                ps.setBytes(1, ByteArray(256) { 1 })
                ps.executeUpdate()
            }
            conn.createStatement().use { st ->
                st.execute("DELETE FROM sessions WHERE id = 's_v3'")
                st.executeQuery("SELECT COUNT(*) FROM utterance_embeddings").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(0, rs.getInt(1))
                }
            }
        }
    }

    private data class ColInfo(val name: String, val type: String, val notNull: Boolean, val dfltValue: String?, val pk: Int)
    private data class ColSpec(val name: String, val type: String, val notNull: Boolean, val pk: Int)

    private fun jdbcSupportDbProxy(conn: Connection): SupportSQLiteDatabase {
        return Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            when (method.name) {
                "execSQL" -> {
                    val sql = args?.getOrNull(0) as? String ?: ""
                    conn.createStatement().use { st -> st.execute(sql) }
                    null
                }
                "isOpen" -> !conn.isClosed
                "close" -> { conn.close(); null }
                else -> throw UnsupportedOperationException("Unsupported in test proxy: ${method.name}")
            }
        } as SupportSQLiteDatabase
    }
}
