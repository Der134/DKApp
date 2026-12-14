package com.dkapp.dictionary

import android.database.sqlite.SQLiteDatabase
import com.dkapp.mt.MtGlossaryPair
import java.io.File
import java.util.Locale

data class ProperNounMatch(
    val keyLower: String,
    val displayName: String,
    val categoryEn: String,
    val categoryZh: String,
    val zhExonym: String?,
    val sourceLicense: String,
    val useInMtGlossary: Boolean,
    val matchedGenitiveFallback: Boolean = false
)

/**
 * P19 丹麦语分类专有名词双边车只读管理器：
 * - 物理隔离核心开放库（`dk_proper_nouns_core.db`, CC0/CC BY 4.0）与商超食品库（`dk_proper_nouns_off_aux.db`, ODbL 1.0）；
 * - 文件缺失、损坏或 `meta.schema != dkapp_proper_nouns_v1` 时所有查询静默返回空结果，删文件即零残留卸载；
 * - 路径 3（MT exonym 注入）硬隔离为**仅查询 core 库且 `use_in_mt_glossary = 1`**，绝不读取 `off_aux`。
 */
class DanishProperNounSidecar(
    private val coreFileProvider: () -> File?,
    private val offAuxFileProvider: () -> File? = { null },
    private val driverOpener: (File) -> LexiconSqlDriver = { file ->
        val db = SQLiteDatabase.openDatabase(
            file.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        )
        AndroidSqliteLexiconDriver(db)
    }
) {
    private class SidecarSlot(
        private val fileProvider: () -> File?,
        private val driverOpener: (File) -> LexiconSqlDriver,
        private val allowMtExonym: Boolean
    ) {
        private val lock = Any()
        @Volatile
        private var driver: LexiconSqlDriver? = null
        @Volatile
        private var openedPath: String? = null

        fun ensureDriver(): LexiconSqlDriver? = synchronized(lock) {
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

            if (!allowMtExonym) {
                val allowMeta = runCatching {
                    opened.rawQuery("SELECT value FROM meta WHERE key = 'allow_mt_glossary' LIMIT 1", emptyArray())
                        .firstOrNull()?.get("value")?.toString()
                }.getOrNull()
                if (allowMeta == "1") {
                    runCatching { opened.close() }
                    return@synchronized null
                }
            }

            driver = opened
            openedPath = file.absolutePath
            opened
        }

        fun close() = synchronized(lock) {
            runCatching { driver?.close() }
            driver = null
            openedPath = null
        }
    }

    private val coreSlot = SidecarSlot(coreFileProvider, driverOpener, allowMtExonym = true)
    private val offAuxSlot = SidecarSlot(offAuxFileProvider, driverOpener, allowMtExonym = false)

    fun isCoreAvailable(): Boolean = coreSlot.ensureDriver() != null
    fun isOffAuxAvailable(): Boolean = offAuxSlot.ensureDriver() != null

    /**
     * 路径 1（全量）：Snapper v2 抗误吸白名单批量主键查询（core + 可选 off_aux）。
     */
    fun findWhitelistHitsSync(keysLower: Set<String>): Set<String> {
        val clean = keysLower.map { normalizeQueryKey(it) }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return emptySet()

        val out = HashSet<String>(clean.size)
        for (slot in listOf(coreSlot, offAuxSlot)) {
            val active = slot.ensureDriver() ?: continue
            for (chunk in clean.chunked(400)) {
                val ph = chunk.joinToString(",") { "?" }
                val rows = runCatching {
                    active.rawQuery(
                        "SELECT key_lower FROM proper_nouns WHERE key_lower IN ($ph)",
                        chunk.toTypedArray()
                    )
                }.getOrNull() ?: continue
                for (row in rows) {
                    val k = row["key_lower"]?.toString()?.trim()?.lowercase(Locale.ROOT) ?: continue
                    if (k.isNotEmpty()) out.add(k)
                }
            }
        }
        return out
    }

    /**
     * 路径 2（全量）：点词弹窗 UI 查询（core + 可选 off_aux），支持丹麦语属格 `-s` 回退。
     */
    fun lookupForUiSync(query: String): List<ProperNounMatch> {
        val norm = normalizeQueryKey(query)
        if (norm.isEmpty()) return emptyList()

        val exact = queryUiByKeys(listOf(norm), genitiveFallback = false)
        if (exact.isNotEmpty()) return exact

        val genitiveStem = stripGenitiveS(norm) ?: return emptyList()
        return queryUiByKeys(listOf(genitiveStem), genitiveFallback = true)
    }

    private fun queryUiByKeys(keys: List<String>, genitiveFallback: Boolean): List<ProperNounMatch> {
        if (keys.isEmpty()) return emptyList()
        val ph = keys.joinToString(",") { "?" }
        val sql = """
            SELECT p.key_lower, p.display_name, c.category_en, c.category_zh,
                   p.zh_exonym, p.source_license, p.use_in_mt_glossary
            FROM proper_nouns p
            JOIN categories c ON p.category_id = c.category_id
            WHERE p.key_lower IN ($ph)
        """.trimIndent()

        val out = ArrayList<ProperNounMatch>()
        val seen = HashSet<String>()
        for (slot in listOf(coreSlot, offAuxSlot)) {
            val active = slot.ensureDriver() ?: continue
            val rows = runCatching { active.rawQuery(sql, keys.toTypedArray()) }.getOrNull() ?: continue
            for (row in rows) {
                val keyLower = row["key_lower"]?.toString()?.trim()?.lowercase(Locale.ROOT) ?: continue
                if (!seen.add(keyLower)) continue
                val displayName = row["display_name"]?.toString()?.trim().orEmpty()
                val categoryEn = row["category_en"]?.toString()?.trim().orEmpty()
                val categoryZh = row["category_zh"]?.toString()?.trim().orEmpty()
                val zhExonym = row["zh_exonym"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                val sourceLicense = row["source_license"]?.toString()?.trim().orEmpty()
                val useInMt = ((row["use_in_mt_glossary"] as? Number)?.toInt()
                    ?: row["use_in_mt_glossary"]?.toString()?.toIntOrNull()
                    ?: 0) == 1
                out.add(
                    ProperNounMatch(
                        keyLower = keyLower,
                        displayName = displayName,
                        categoryEn = categoryEn,
                        categoryZh = categoryZh,
                        zhExonym = zhExonym,
                        sourceLicense = sourceLicense,
                        useInMtGlossary = useInMt,
                        matchedGenitiveFallback = genitiveFallback
                    )
                )
            }
        }
        return out
    }

    /**
     * 路径 3（仅限 core 库且 `use_in_mt_glossary = 1`）：
     * 按句提取的 1–3 gram（含去属格 `-s` 词干）走单次 SQLite IN 索引查询，绝不触碰 `off_aux`。
     */
    fun findMtExonymsSync(ngramsLower: Set<String>): Map<String, MtGlossaryPair> {
        val active = coreSlot.ensureDriver() ?: return emptyMap()
        val clean = ngramsLower.map { normalizeQueryKey(it) }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return emptyMap()

        val out = LinkedHashMap<String, MtGlossaryPair>()
        for (chunk in clean.chunked(400)) {
            val ph = chunk.joinToString(",") { "?" }
            val rows = runCatching {
                active.rawQuery(
                    "SELECT key_lower, display_name, zh_exonym " +
                        "FROM proper_nouns " +
                        "WHERE use_in_mt_glossary = 1 AND key_lower IN ($ph)",
                    chunk.toTypedArray()
                )
            }.getOrNull() ?: continue
            for (row in rows) {
                val keyLower = row["key_lower"]?.toString()?.trim()?.lowercase(Locale.ROOT) ?: continue
                val display = row["display_name"]?.toString()?.trim().orEmpty()
                val zh = row["zh_exonym"]?.toString()?.trim().orEmpty()
                if (display.isNotEmpty() && zh.isNotEmpty()) {
                    out[keyLower] = MtGlossaryPair(sourceDanish = display, targetChinese = zh)
                }
            }
        }
        return out
    }

    fun close() {
        coreSlot.close()
        offAuxSlot.close()
    }

    companion object {
        const val EXPECTED_SCHEMA = "dkapp_proper_nouns_v1"

        private val MULTI_WS_REGEX = Regex("""\s+""")

        fun normalizeQueryKey(raw: String): String =
            MULTI_WS_REGEX.subSpace(raw.trim()).lowercase(Locale.ROOT)

        private fun Regex.subSpace(s: String): String = replace(s, " ")

        fun stripGenitiveS(keyLower: String): String? {
            if (keyLower.endsWith("'s") && keyLower.length >= 4) {
                return keyLower.dropLast(2)
            }
            if (keyLower.endsWith("’s") && keyLower.length >= 4) {
                return keyLower.dropLast(2)
            }
            if (keyLower.endsWith("s") && keyLower.length >= 4 && !keyLower.endsWith("ss")) {
                return keyLower.dropLast(1)
            }
            return null
        }
    }
}
