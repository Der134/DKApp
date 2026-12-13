package com.dkapp.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

class DanishOcrAuxLexiconTest {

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

    private fun createAuxDb(file: File, schema: String) {
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT) WITHOUT ROWID")
                st.execute("CREATE TABLE form_zipf (form TEXT PRIMARY KEY, zipf REAL NOT NULL) WITHOUT ROWID")
                st.execute("CREATE TABLE en_guard (word TEXT PRIMARY KEY) WITHOUT ROWID")
                st.execute("INSERT INTO meta (key, value) VALUES ('schema', '$schema')")
                st.execute("INSERT INTO form_zipf (form, zipf) VALUES ('bevare', 4.43), ('høre', 5.40)")
                st.execute("INSERT INTO en_guard (word) VALUES ('here'), ('open')")
                // Pad size above 1024 bytes minimum threshold
                val pad = "x".repeat(1200)
                st.execute("INSERT INTO meta (key, value) VALUES ('pad', '$pad')")
            }
        }
    }

    @Test
    fun `loads valid aux db and queries form_zipf and en_guard`() {
        val dbFile = tmpDir.newFile("dk_ocr_aux.db")
        createAuxDb(dbFile, DanishOcrAuxLexicon.EXPECTED_SCHEMA)

        val aux = DanishOcrAuxLexicon(
            fileProvider = { dbFile },
            driverOpener = { f -> JdbcLexiconSqlDriver(f) }
        )
        try {
            assertTrue(aux.isAvailable())
            val zipf = aux.findFormZipfSync(setOf("Bevare", "høre", "missing"))
            assertEquals(mapOf("bevare" to 4.43, "høre" to 5.40), zipf)

            val guards = aux.findEnGuardSync(setOf("Here", "OPEN", "bevare"))
            assertEquals(setOf("here", "open"), guards)
        } finally {
            aux.close()
        }
    }

    @Test
    fun `returns null gracefully when schema mismatches or file is missing`() {
        val badSchemaFile = tmpDir.newFile("bad_schema.db")
        createAuxDb(badSchemaFile, "wrong_schema_v99")

        val badAux = DanishOcrAuxLexicon(
            fileProvider = { badSchemaFile },
            driverOpener = { f -> JdbcLexiconSqlDriver(f) }
        )
        assertFalse(badAux.isAvailable())
        assertNull(badAux.findFormZipfSync(setOf("bevare")))
        assertNull(badAux.findEnGuardSync(setOf("here")))
        badAux.close()

        val missingFile = File(tmpDir.root, "does_not_exist.db")
        val missingAux = DanishOcrAuxLexicon(
            fileProvider = { missingFile },
            driverOpener = { f -> JdbcLexiconSqlDriver(f) }
        )
        assertFalse(missingAux.isAvailable())
        assertNull(missingAux.findFormZipfSync(setOf("bevare")))
        assertNull(missingAux.findEnGuardSync(setOf("here")))
        missingAux.close()
    }
}
