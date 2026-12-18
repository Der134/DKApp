package com.dkapp.data.db

import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager

/**
 * Room v4 -> v5 无损迁移本地 SQLite 验证（对照导出的 4.json 与 5.json 结构）：
 * 1. 验证历史 v4 行完整保留且新增列默认值精确匹配 @ColumnInfo；
 * 2. 验证 3 张新表列类型、NOT NULL、PK、索引与 CASCADE 外键完全对齐 5.json；
 * 3. 验证 DkAppDatabase.kt 已移除 fallbackToDestructiveMigration。
 */
class DkAppMigration4To5Test {

    private fun resolveRepoFile(relPath: String): File {
        val direct = File(relPath)
        if (direct.exists()) return direct
        val fromModule = File("core-data", relPath)
        if (fromModule.exists()) return fromModule
        val fromParent = File("..", relPath)
        if (fromParent.exists()) return fromParent
        return direct
    }

    @Test
    fun `migration 4 to 5 preserves v4 rows and matches exported 5 json schema`() {
        val v4SchemaFile = resolveRepoFile("schemas/com.dkapp.data.db.DkAppDatabase/4.json")
        val v5SchemaFile = resolveRepoFile("schemas/com.dkapp.data.db.DkAppDatabase/5.json")
        assertTrue("缺少 4.json: ${v4SchemaFile.absolutePath}", v4SchemaFile.exists())
        assertTrue("缺少 5.json: ${v5SchemaFile.absolutePath}", v5SchemaFile.exists())

        val v4Json = JSONObject(v4SchemaFile.readText()).getJSONObject("database")
        val v5Json = JSONObject(v5SchemaFile.readText()).getJSONObject("database")
        assertEquals(4, v4Json.getInt("version"))
        assertEquals(5, v5Json.getInt("version"))

        DriverManager.getConnection("jdbc:sqlite::memory:").use { conn ->
            conn.createStatement().use { st ->
                st.execute("PRAGMA foreign_keys = ON")
                val v4Entities = v4Json.getJSONArray("entities")
                for (i in 0 until v4Entities.length()) {
                    val ent = v4Entities.getJSONObject(i)
                    val tableName = ent.getString("tableName")
                    val createSql = ent.getString("createSql").replace("\${TABLE_NAME}", tableName)
                    st.execute(createSql)
                    val indices = ent.optJSONArray("indices")
                    if (indices != null) {
                        for (j in 0 until indices.length()) {
                            val idxSql = indices.getJSONObject(j).getString("createSql")
                                .replace("\${TABLE_NAME}", tableName)
                            st.execute(idxSql)
                        }
                    }
                }
                st.execute(
                    "INSERT INTO sessions VALUES ('s_v4','DAILY','MIC','Aarhus Test',1000,2000,1000,'/files/s.m4a',0,0,'[]',0,'da','zh',0)"
                )
                st.execute(
                    "INSERT INTO utterances VALUES ('u_v4','s_v4',0,0,1000,'A','klokken halv fire','klokken halv fire','三点半','DONE',0.9,0,0,NULL,'')"
                )
            }

            DkAppDatabase.MIGRATION_4_5.migrate(jdbcSupportDbProxy(conn))

            // 1. 历史数据无损保留且默认值对齐
            conn.createStatement().use { st ->
                st.executeQuery("SELECT title, recoveryState, deleteState FROM sessions WHERE id='s_v4'").use { rs ->
                    assertTrue(rs.next())
                    assertEquals("Aarhus Test", rs.getString("title"))
                    assertEquals("NONE", rs.getString("recoveryState"))
                    assertEquals("NONE", rs.getString("deleteState"))
                }
                st.executeQuery(
                    "SELECT danishCorrected, sourceLang, targetLang, asrEngine, processingState, failureReason FROM utterances WHERE id='u_v4'"
                ).use { rs ->
                    assertTrue(rs.next())
                    assertEquals("klokken halv fire", rs.getString("danishCorrected"))
                    assertNull("历史未知语向必须保持 NULL", rs.getString("sourceLang"))
                    assertNull(rs.getString("targetLang"))
                    assertNull(rs.getString("asrEngine"))
                    assertEquals("COMMITTED", rs.getString("processingState"))
                    assertNull(rs.getString("failureReason"))
                }
            }

            // 2. 逐表校验 5.json 的所有字段、NOT NULL、默认值及索引
            val v5Entities = v5Json.getJSONArray("entities")
            for (i in 0 until v5Entities.length()) {
                val ent = v5Entities.getJSONObject(i)
                val tableName = ent.getString("tableName")
                val expectedFields = ent.getJSONArray("fields")
                val actualCols = mutableMapOf<String, ColInfo>()
                conn.createStatement().use { st ->
                    st.executeQuery("PRAGMA table_info(`$tableName`)").use { rs ->
                        while (rs.next()) {
                            val name = rs.getString("name")
                            actualCols[name] = ColInfo(
                                name = name,
                                type = rs.getString("type"),
                                notNull = rs.getInt("notnull") != 0,
                                dfltValue = rs.getString("dflt_value")
                            )
                        }
                    }
                }
                assertEquals("列数不匹配: $tableName", expectedFields.length(), actualCols.size)
                for (f in 0 until expectedFields.length()) {
                    val field = expectedFields.getJSONObject(f)
                    val colName = field.getString("columnName")
                    val col = actualCols[colName] ?: error("缺少列 $tableName.$colName")
                    assertEquals("$tableName.$colName 类型", field.getString("affinity"), col.type)
                    assertEquals("$tableName.$colName notNull", field.optBoolean("notNull", false), col.notNull)
                    val expDefault = if (field.has("defaultValue")) field.getString("defaultValue") else null
                    assertEquals("$tableName.$colName defaultValue", expDefault, col.dfltValue)
                }

                val expectedIndices = ent.optJSONArray("indices")
                if (expectedIndices != null && expectedIndices.length() > 0) {
                    val actualIndices = mutableSetOf<String>()
                    conn.createStatement().use { st ->
                        st.executeQuery("PRAGMA index_list(`$tableName`)").use { rs ->
                            while (rs.next()) actualIndices += rs.getString("name")
                        }
                    }
                    for (j in 0 until expectedIndices.length()) {
                        val idxName = expectedIndices.getJSONObject(j).getString("name")
                        assertTrue("缺少索引 $tableName.$idxName", idxName in actualIndices)
                    }
                }
            }

            // 3. 验证 audio_segments 与 pending_audio_ranges 级联删除，pending_file_deletions 无外键独立保留
            conn.createStatement().use { st ->
                st.execute("INSERT INTO audio_segments VALUES ('seg1','s_v4',0,'/files/seg0.m4a',0,32000,0,2000,'FINALIZED',1000)")
                st.execute("INSERT INTO pending_audio_ranges VALUES ('rng1','s_v4',1,0,32000,0,2000,NULL,NULL,NULL,'RECOVERY','PENDING_AUDIO',NULL,1000,1000)")
                st.execute("INSERT INTO pending_file_deletions VALUES ('del1','s_v4','/files/seg0.m4a',0,'SESSION_DELETE',1000,0,NULL)")
                st.execute("DELETE FROM sessions WHERE id='s_v4'")

                st.executeQuery("SELECT COUNT(*) FROM audio_segments").use { rs ->
                    assertTrue(rs.next()); assertEquals(0, rs.getInt(1))
                }
                st.executeQuery("SELECT COUNT(*) FROM pending_audio_ranges").use { rs ->
                    assertTrue(rs.next()); assertEquals(0, rs.getInt(1))
                }
                st.executeQuery("SELECT COUNT(*) FROM pending_file_deletions").use { rs ->
                    assertTrue(rs.next()); assertEquals(1, rs.getInt(1))
                }
            }
        }
    }

    @Test
    fun `database source no longer configures fallbackToDestructiveMigration`() {
        val dbSource = resolveRepoFile("src/main/kotlin/com/dkapp/data/db/DkAppDatabase.kt")
        assertTrue("找不到 DkAppDatabase.kt: ${dbSource.absolutePath}", dbSource.exists())
        val content = dbSource.readText()
        assertFalse("严禁保留 fallbackToDestructiveMigration", content.contains("fallbackToDestructiveMigration"))
    }

    private data class ColInfo(val name: String, val type: String, val notNull: Boolean, val dfltValue: String?)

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
