package com.dkapp.data

import com.dkapp.data.db.PinnedEntityRecord
import com.dkapp.data.repo.replacePinnedEntitiesAtomically
import com.dkapp.nlp.DanishEntity
import com.dkapp.nlp.EntityType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

class SessionRepositoryPinnedEntitiesTest {

    private fun openInMemoryDb(): Connection {
        val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
        conn.createStatement().use { st ->
            st.execute(
                """
                CREATE TABLE pinned_entities (
                    id TEXT NOT NULL PRIMARY KEY,
                    sessionId TEXT NOT NULL,
                    utteranceId TEXT NOT NULL,
                    entityType TEXT NOT NULL,
                    rawDanish TEXT NOT NULL,
                    normalizedDisplay TEXT NOT NULL,
                    cnyApprox TEXT
                )
                """.trimIndent()
            )
        }
        return conn
    }

    private fun listByUtterance(conn: Connection, utteranceId: String): List<String> {
        conn.prepareStatement("SELECT id FROM pinned_entities WHERE utteranceId = ? ORDER BY id ASC").use { ps ->
            ps.setString(1, utteranceId)
            ps.executeQuery().use { rs ->
                val out = mutableListOf<String>()
                while (rs.next()) out += rs.getString(1)
                return out
            }
        }
    }

    private suspend fun withSavepointTx(
        conn: Connection,
        depth: IntArray,
        block: suspend () -> Unit
    ) {
        if (depth[0] == 0) {
            conn.autoCommit = false
            depth[0]++
            try {
                block()
                conn.commit()
            } catch (t: Throwable) {
                conn.rollback()
                throw t
            } finally {
                depth[0]--
                conn.autoCommit = true
            }
        } else {
            val sp = conn.setSavepoint("sp_${depth[0]}")
            depth[0]++
            try {
                block()
                conn.releaseSavepoint(sp)
            } catch (t: Throwable) {
                conn.rollback(sp)
                throw t
            } finally {
                depth[0]--
            }
        }
    }

    private fun deleteRows(conn: Connection, utteranceId: String) {
        conn.prepareStatement("DELETE FROM pinned_entities WHERE utteranceId = ?").use { ps ->
            ps.setString(1, utteranceId)
            ps.executeUpdate()
        }
    }

    private fun insertRows(conn: Connection, records: List<PinnedEntityRecord>) {
        conn.prepareStatement(
            "INSERT INTO pinned_entities (id, sessionId, utteranceId, entityType, rawDanish, normalizedDisplay, cnyApprox) VALUES (?, ?, ?, ?, ?, ?, ?)"
        ).use { ps ->
            for (r in records) {
                ps.setString(1, r.id)
                ps.setString(2, r.sessionId)
                ps.setString(3, r.utteranceId)
                ps.setString(4, r.entityType)
                ps.setString(5, r.rawDanish)
                ps.setString(6, r.normalizedDisplay)
                ps.setString(7, r.cnyApprox)
                ps.executeUpdate()
            }
        }
    }

    private fun entity(raw: String, norm: String, shouldPin: Boolean = true) = DanishEntity(
        type = EntityType.AMOUNT,
        rawDanish = raw,
        normalizedDisplay = norm,
        cnyApprox = null,
        numericValue = 1.0,
        startIndex = 0,
        endIndex = raw.length,
        shouldPin = shouldPin
    )

    @Test
    fun `C14 rolls back delete when insert fails leaving old pinned entities intact`() = runBlocking {
        openInMemoryDb().use { conn ->
            val depth = IntArray(1)
            val oldRow = PinnedEntityRecord("u1_old0", "s1", "u1", "AMOUNT", "50 kr", "50 kr", null)
            insertRows(conn, listOf(oldRow))

            var threw = false
            try {
                replacePinnedEntitiesAtomically(
                    sessionId = "s1",
                    utteranceId = "u1",
                    entities = listOf(entity("100 kr", "100 kr")),
                    runInTransaction = { block -> withSavepointTx(conn, depth, block) },
                    deleteByUtterance = { id -> deleteRows(conn, id) },
                    insertAll = { throw IllegalStateException("disk_full_on_insert") }
                )
            } catch (_: IllegalStateException) {
                threw = true
            }

            assertTrue(threw)
            assertEquals(listOf("u1_old0"), listByUtterance(conn, "u1"))
        }
    }

    @Test
    fun `C14 empty list and unpinned entities clear old rows atomically inside transaction`() = runBlocking {
        openInMemoryDb().use { conn ->
            val depth = IntArray(1)
            val trace = mutableListOf<String>()
            insertRows(
                conn,
                listOf(PinnedEntityRecord("u1_old0", "s1", "u1", "AMOUNT", "50 kr", "50 kr", null))
            )

            replacePinnedEntitiesAtomically(
                sessionId = "s1",
                utteranceId = "u1",
                entities = listOf(entity("50 kr", "50 kr", shouldPin = false)),
                runInTransaction = { block ->
                    trace += "tx_begin"
                    withSavepointTx(conn, depth, block)
                    trace += "tx_end"
                },
                deleteByUtterance = { id ->
                    trace += "delete"
                    deleteRows(conn, id)
                },
                insertAll = {
                    trace += "insert"
                    insertRows(conn, it)
                }
            )

            assertEquals(listOf("tx_begin", "delete", "tx_end"), trace)
            assertTrue(listByUtterance(conn, "u1").isEmpty())
        }
    }

    @Test
    fun `C14 works cleanly inside an outer nested transaction`() = runBlocking {
        openInMemoryDb().use { conn ->
            val depth = IntArray(1)
            insertRows(
                conn,
                listOf(PinnedEntityRecord("u1_old0", "s1", "u1", "AMOUNT", "50 kr", "50 kr", null))
            )

            withSavepointTx(conn, depth) {
                replacePinnedEntitiesAtomically(
                    sessionId = "s1",
                    utteranceId = "u1",
                    entities = listOf(entity("80 kr", "80 kr"), entity("90 kr", "90 kr")),
                    runInTransaction = { block -> withSavepointTx(conn, depth, block) },
                    deleteByUtterance = { id -> deleteRows(conn, id) },
                    insertAll = { records -> insertRows(conn, records) }
                )
            }
            assertEquals(listOf("u1_e0", "u1_e1"), listByUtterance(conn, "u1"))
            assertEquals(0, depth[0])

            // 嵌套事务内异常回滚不得丢失外层之前已提交的 u1_e0 / u1_e1
            var threw = false
            try {
                withSavepointTx(conn, depth) {
                    replacePinnedEntitiesAtomically(
                        sessionId = "s1",
                        utteranceId = "u1",
                        entities = listOf(entity("120 kr", "120 kr")),
                        runInTransaction = { block -> withSavepointTx(conn, depth, block) },
                        deleteByUtterance = { id -> deleteRows(conn, id) },
                        insertAll = { throw IllegalStateException("nested_insert_fail") }
                    )
                }
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue(threw)
            assertEquals(listOf("u1_e0", "u1_e1"), listByUtterance(conn, "u1"))
            assertEquals(0, depth[0])
        }
    }
}
