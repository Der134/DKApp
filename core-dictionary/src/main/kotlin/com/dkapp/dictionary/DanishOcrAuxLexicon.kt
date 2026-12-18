package com.dkapp.dictionary

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * P17 丹麦语 OCR 可选只读边车库（`dk_ocr_aux.db`）：
 * - 独立于 198.9 MB 主库与 `.emb`，仅包含词形级 `form_zipf` 与英语高频护栏 `en_guard`；
 * - 文件缺失、损坏或 `meta.schema != dkapp_ocr_aux_v1` 时所有查询静默返回 `null`，绝不抛异常或阻塞主链路。
 */
class DanishOcrAuxLexicon(
    private val fileProvider: () -> File?,
    private val driverOpener: (File) -> LexiconSqlDriver = { file ->
        val db = SQLiteDatabase.openDatabase(
            file.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        )
        AndroidSqliteLexiconDriver(db)
    }
) {
    private val rwLock = ReentrantReadWriteLock()
    @Volatile
    private var driver: LexiconSqlDriver? = null
    @Volatile
    private var openedPath: String? = null
    @Volatile
    private var openedLastModified: Long = -1L
    @Volatile
    private var openedLength: Long = -1L

    fun isAvailable(): Boolean = withReadDriver { it != null }

    fun reload() = rwLock.write {
        openOrRefreshDriverWriteLocked()
    }

    fun findFormZipfSync(wordsLower: Set<String>): Map<String, Double>? {
        val clean = wordsLower.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        return withReadDriver { active ->
            if (active == null) return@withReadDriver null
            if (clean.isEmpty()) return@withReadDriver emptyMap()

            val out = HashMap<String, Double>(clean.size)
            for (chunk in clean.chunked(500)) {
                val ph = chunk.joinToString(",") { "?" }
                val rows = runCatching {
                    active.rawQuery(
                        "SELECT form, zipf FROM form_zipf WHERE form IN ($ph)",
                        chunk.toTypedArray()
                    )
                }.getOrNull() ?: return@withReadDriver null
                for (row in rows) {
                    val form = row["form"]?.toString()?.trim()?.lowercase() ?: continue
                    val zipf = (row["zipf"] as? Number)?.toDouble()
                        ?: row["zipf"]?.toString()?.toDoubleOrNull()
                        ?: continue
                    out[form] = zipf
                }
            }
            out
        }
    }

    fun findEnGuardSync(wordsLower: Set<String>): Set<String>? {
        val clean = wordsLower.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        return withReadDriver { active ->
            if (active == null) return@withReadDriver null
            if (clean.isEmpty()) return@withReadDriver emptySet()

            val out = HashSet<String>(clean.size)
            for (chunk in clean.chunked(500)) {
                val ph = chunk.joinToString(",") { "?" }
                val rows = runCatching {
                    active.rawQuery(
                        "SELECT word FROM en_guard WHERE word IN ($ph)",
                        chunk.toTypedArray()
                    )
                }.getOrNull() ?: return@withReadDriver null
                for (row in rows) {
                    val word = row["word"]?.toString()?.trim()?.lowercase() ?: continue
                    if (word.isNotEmpty()) out.add(word)
                }
            }
            out
        }
    }

    fun close() = rwLock.write {
        closeDriverWriteLocked()
    }

    private fun <T> withReadDriver(block: (LexiconSqlDriver?) -> T): T {
        val file = runCatching { fileProvider() }.getOrNull()
            ?.takeIf { it.isFile && it.length() > 1024L }
        val needsRefresh = rwLock.read {
            if (file == null) {
                driver != null
            } else {
                val cur = driver
                cur == null || !cur.isOpen() ||
                    openedPath != file.absolutePath ||
                    openedLastModified != file.lastModified() ||
                    openedLength != file.length()
            }
        }
        // 严禁在 readLock 内升级 writeLock（防死锁）：先释放 read，获取 write 刷新，再重入 read
        if (needsRefresh) {
            rwLock.write {
                openOrRefreshDriverWriteLocked()
            }
        }
        return rwLock.read {
            block(driver?.takeIf { it.isOpen() })
        }
    }

    private fun closeDriverWriteLocked() {
        runCatching { driver?.close() }
        driver = null
        openedPath = null
        openedLastModified = -1L
        openedLength = -1L
    }

    private fun openOrRefreshDriverWriteLocked(): LexiconSqlDriver? {
        val file = runCatching { fileProvider() }.getOrNull()
            ?.takeIf { it.isFile && it.length() > 1024L }
        if (file == null) {
            closeDriverWriteLocked()
            return null
        }

        val current = driver
        val mod = file.lastModified()
        val len = file.length()
        if (current != null && current.isOpen() &&
            openedPath == file.absolutePath &&
            openedLastModified == mod &&
            openedLength == len
        ) {
            return current
        }

        closeDriverWriteLocked()

        val opened = runCatching { driverOpener(file) }.getOrNull() ?: return null
        val schema = runCatching {
            opened.rawQuery("SELECT value FROM meta WHERE key = 'schema' LIMIT 1", emptyArray())
                .firstOrNull()?.get("value")?.toString()
        }.getOrNull()

        if (schema != EXPECTED_SCHEMA) {
            runCatching { opened.close() }
            return null
        }

        driver = opened
        openedPath = file.absolutePath
        openedLastModified = mod
        openedLength = len
        return opened
    }

    companion object {
        const val EXPECTED_SCHEMA = "dkapp_ocr_aux_v1"
    }
}
