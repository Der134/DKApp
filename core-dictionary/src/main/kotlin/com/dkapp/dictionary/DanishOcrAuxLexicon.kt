package com.dkapp.dictionary

import android.database.sqlite.SQLiteDatabase
import java.io.File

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
    private val lock = Any()
    @Volatile
    private var driver: LexiconSqlDriver? = null
    @Volatile
    private var openedPath: String? = null

    fun isAvailable(): Boolean = ensureDriver() != null

    fun findFormZipfSync(wordsLower: Set<String>): Map<String, Double>? {
        val active = ensureDriver() ?: return null
        val clean = wordsLower.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return emptyMap()

        val out = HashMap<String, Double>(clean.size)
        for (chunk in clean.chunked(500)) {
            val ph = chunk.joinToString(",") { "?" }
            val rows = runCatching {
                active.rawQuery(
                    "SELECT form, zipf FROM form_zipf WHERE form IN ($ph)",
                    chunk.toTypedArray()
                )
            }.getOrNull() ?: return null
            for (row in rows) {
                val form = row["form"]?.toString()?.trim()?.lowercase() ?: continue
                val zipf = (row["zipf"] as? Number)?.toDouble()
                    ?: row["zipf"]?.toString()?.toDoubleOrNull()
                    ?: continue
                out[form] = zipf
            }
        }
        return out
    }

    fun findEnGuardSync(wordsLower: Set<String>): Set<String>? {
        val active = ensureDriver() ?: return null
        val clean = wordsLower.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return emptySet()

        val out = HashSet<String>(clean.size)
        for (chunk in clean.chunked(500)) {
            val ph = chunk.joinToString(",") { "?" }
            val rows = runCatching {
                active.rawQuery(
                    "SELECT word FROM en_guard WHERE word IN ($ph)",
                    chunk.toTypedArray()
                )
            }.getOrNull() ?: return null
            for (row in rows) {
                val word = row["word"]?.toString()?.trim()?.lowercase() ?: continue
                if (word.isNotEmpty()) out.add(word)
            }
        }
        return out
    }

    fun close() = synchronized(lock) {
        runCatching { driver?.close() }
        driver = null
        openedPath = null
    }

    private fun ensureDriver(): LexiconSqlDriver? = synchronized(lock) {
        val file = runCatching { fileProvider() }.getOrNull()
            ?.takeIf { it.isFile && it.length() > 1024L }
        if (file == null) {
            runCatching { driver?.close() }
            driver = null
            openedPath = null
            return@synchronized null
        }

        val current = driver
        if (current != null && current.isOpen() && openedPath == file.absolutePath) {
            return@synchronized current
        }

        runCatching { current?.close() }
        driver = null
        openedPath = null

        val opened = runCatching { driverOpener(file) }.getOrNull() ?: return@synchronized null
        val schema = runCatching {
            opened.rawQuery("SELECT value FROM meta WHERE key = 'schema' LIMIT 1", emptyArray())
                .firstOrNull()?.get("value")?.toString()
        }.getOrNull()

        if (schema != EXPECTED_SCHEMA) {
            runCatching { opened.close() }
            return@synchronized null
        }

        driver = opened
        openedPath = file.absolutePath
        opened
    }

    companion object {
        const val EXPECTED_SCHEMA = "dkapp_ocr_aux_v1"
    }
}
