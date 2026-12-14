package com.dkapp.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

class DanishProperNounSidecarTest {

    @get:Rule
    val tmpDir = TemporaryFolder()

    private class JdbcLexiconSqlDriver(dbFile: File) : LexiconSqlDriver {
        private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}")

        override fun isOpen(): Boolean = !conn.isClosed

        override fun rawQuery(sql: String, args: Array<String>): List<Map<String, Any?>> {
            conn.prepareStatement(sql).use { stmt ->
                args.forEachIndexed { idx, arg ->
                    stmt.setString(idx + 1, arg)
                }
                stmt.executeQuery().use { rs ->
                    val meta = rs.metaData
                    val cols = meta.columnCount
                    val rows = ArrayList<Map<String, Any?>>()
                    while (rs.next()) {
                        val row = LinkedHashMap<String, Any?>(cols)
                        for (c in 1..cols) {
                            row[meta.getColumnLabel(c)] = rs.getObject(c)
                        }
                        rows += row
                    }
                    return rows
                }
            }
        }

        override fun close() {
            if (!conn.isClosed) conn.close()
        }
    }

    private fun createProperNounDb(
        file: File,
        schema: String,
        allowMt: String,
        rows: List<List<Any?>>
    ) {
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID")
                st.execute("CREATE TABLE categories (category_id INTEGER PRIMARY KEY, category_en TEXT NOT NULL UNIQUE, category_zh TEXT NOT NULL UNIQUE) WITHOUT ROWID")
                st.execute(
                    "CREATE TABLE proper_nouns (" +
                        "key_lower TEXT PRIMARY KEY, display_name TEXT NOT NULL, category_id INTEGER NOT NULL, " +
                        "zh_exonym TEXT, source_license TEXT NOT NULL, use_in_mt_glossary INTEGER NOT NULL DEFAULT 0, " +
                        "token_count INTEGER NOT NULL DEFAULT 1) WITHOUT ROWID"
                )
                st.execute("CREATE INDEX idx_pn_mt_exonym ON proper_nouns(key_lower) WHERE use_in_mt_glossary = 1")
                st.execute("INSERT INTO meta (key, value) VALUES ('schema', '$schema'), ('allow_mt_glossary', '$allowMt'), ('pad', '${"x".repeat(1200)}')")
                st.execute("INSERT INTO categories (category_id, category_en, category_zh) VALUES (1, 'brand', '品牌'), (5, 'place_or_geography', '地名/街道/地理实体')")
            }
            conn.prepareStatement(
                "INSERT INTO proper_nouns (key_lower, display_name, category_id, zh_exonym, source_license, use_in_mt_glossary, token_count) VALUES (?, ?, ?, ?, ?, ?, ?)"
            ).use { ps ->
                for (r in rows) {
                    ps.setString(1, r[0] as String)
                    ps.setString(2, r[1] as String)
                    ps.setInt(3, r[2] as Int)
                    if (r[3] == null) ps.setNull(4, java.sql.Types.VARCHAR) else ps.setString(4, r[3] as String)
                    ps.setString(5, r[4] as String)
                    ps.setInt(6, r[5] as Int)
                    ps.setInt(7, r[6] as Int)
                    ps.executeUpdate()
                }
            }
        }
    }

    @Test
    fun `missing files degrade silently and core+off isolation is enforced`() {
        val coreFile = tmpDir.newFile("dk_proper_nouns_core.db").apply { delete() }
        val offFile = tmpDir.newFile("dk_proper_nouns_off_aux.db").apply { delete() }

        val sidecar = DanishProperNounSidecar(
            coreFileProvider = { coreFile.takeIf { it.isFile } },
            offAuxFileProvider = { offFile.takeIf { it.isFile } },
            driverOpener = { JdbcLexiconSqlDriver(it) }
        )

        assertFalse(sidecar.isCoreAvailable())
        assertFalse(sidecar.isOffAuxAvailable())
        assertTrue(sidecar.findWhitelistHitsSync(setOf("rødovre", "rema 1000")).isEmpty())
        assertTrue(sidecar.lookupForUiSync("Øresunds").isEmpty())
        assertTrue(sidecar.findMtExonymsSync(setOf("øresund", "rema 1000")).isEmpty())

        createProperNounDb(
            coreFile,
            schema = "dkapp_proper_nouns_v1",
            allowMt = "1",
            rows = listOf(
                listOf("øresund", "Øresund", 5, "厄勒海峡", "Wikidata·CC0", 1, 1),
                listOf("københavn", "København", 5, "哥本哈根", "Wikidata·CC0", 0, 1)
            )
        )
        createProperNounDb(
            offFile,
            schema = "dkapp_proper_nouns_v1",
            allowMt = "0",
            rows = listOf(
                // Even if an off_aux row hypothetically had 1, findMtExonymsSync never queries off_aux
                listOf("rema 1000", "REMA 1000", 1, null, "OFF·ODbL", 0, 2),
                listOf("øgo", "ØGO", 1, "假译名", "OFF·ODbL", 1, 1)
            )
        )

        assertTrue(sidecar.isCoreAvailable())
        assertTrue(sidecar.isOffAuxAvailable())

        // Path 1: Whitelist hits include BOTH core and off_aux
        val hits = sidecar.findWhitelistHitsSync(setOf("Øresund", "REMA 1000", "unknown"))
        assertEquals(setOf("øresund", "rema 1000"), hits)

        // Path 2: UI lookup supports genitive -s fallback and returns category_zh & license
        val uiGen = sidecar.lookupForUiSync("Øresunds")
        assertEquals(1, uiGen.size)
        assertEquals("Øresund", uiGen[0].displayName)
        assertEquals("地名/街道/地理实体", uiGen[0].categoryZh)
        assertEquals("厄勒海峡", uiGen[0].zhExonym)
        assertEquals("Wikidata·CC0", uiGen[0].sourceLicense)
        assertTrue(uiGen[0].matchedGenitiveFallback)

        val uiOff = sidecar.lookupForUiSync("REMA 1000")
        assertEquals(1, uiOff.size)
        assertEquals("品牌", uiOff[0].categoryZh)
        assertEquals("OFF·ODbL", uiOff[0].sourceLicense)

        // Path 3: MT exonyms ONLY come from core with use_in_mt_glossary=1 (excludes København=0 and off_aux)
        val mtExonyms = sidecar.findMtExonymsSync(setOf("øresund", "københavn", "rema 1000", "øgo"))
        assertEquals(setOf("øresund"), mtExonyms.keys)
        assertEquals("厄勒海峡", mtExonyms["øresund"]?.targetChinese)

        sidecar.close()
    }
}
