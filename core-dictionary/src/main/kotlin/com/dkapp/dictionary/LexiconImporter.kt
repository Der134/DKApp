package com.dkapp.dictionary

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import com.dkapp.data.model.ModelRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

data class LexiconImportResult(
    val dbFile: File,
    val sizeBytes: Long,
    val sha256: String,
    val wasCompressedGzip: Boolean,
    val info: LexiconDatabaseInfo
)

data class VectorIndexImportResult(
    val embFile: File,
    val sizeBytes: Long,
    val sha256: String,
    val wasCompressedGzip: Boolean,
    val vectorCount: Int,
    val info: LexiconDatabaseInfo
)

/**
 * 离线词库 SAF 导入器：
 * - 支持直接选择 `dk_lexicon_full.db` 或从 Drive 下载的 `dk_lexicon_full.db.gz`；
 * - 通过文件头魔数 `0x1F 0x8B` 自动识别 GZIP 并流式解压，同步计算 SHA-256、校验 SQLite 头与 5 表结构后原子替换生效。
 */
class LexiconImporter(
    private val context: Context,
    private val registry: ModelRegistry,
    private val engine: SqliteLexiconEngine
) {
    private val appContext = context.applicationContext

    suspend fun importFromUri(
        uri: Uri,
        onProgress: (String) -> Unit = {}
    ): LexiconImportResult = withContext(Dispatchers.IO) {
        val targetDir = registry.preferredDictionaryDir()
        val finalFile = File(targetDir, "dk_lexicon_full.db")
        val tempFile = File(targetDir, "dk_lexicon_full.db.tmp")
        if (tempFile.exists()) tempFile.delete()

        val rawStream = appContext.contentResolver.openInputStream(uri)
            ?: error("无法打开所选词库文件")

        var wasGzip = false
        val digest = MessageDigest.getInstance("SHA-256")
        var totalWritten = 0L

        rawStream.use { baseIn ->
            val buffered = BufferedInputStream(baseIn, 256 * 1024)
            buffered.mark(4)
            val b0 = buffered.read()
            val b1 = buffered.read()
            buffered.reset()
            wasGzip = (b0 == 0x1F && b1 == 0x8B)
            onProgress(if (wasGzip) "检测到 .db.gz 压缩包，正在流式解压校验..." else "正在流式导入只读 SQLite 词库...")

            val dataIn = if (wasGzip) GZIPInputStream(buffered, 256 * 1024) else buffered
            val buf = ByteArray(256 * 1024)
            var nextProgressMb = 16L

            dataIn.use { src ->
                FileOutputStream(tempFile).use { fos ->
                    while (true) {
                        val read = src.read(buf)
                        if (read <= 0) break
                        fos.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        totalWritten += read
                        val curMb = totalWritten / (1024L * 1024L)
                        if (curMb >= nextProgressMb) {
                            onProgress("已写入 ${curMb} MB ...")
                            nextProgressMb += 16L
                        }
                    }
                    fos.fd.sync()
                }
            }
        }

        // 验证 SQLite 文件头 "SQLite format 3\0" 及核心表完整性
        val header = ByteArray(16)
        tempFile.inputStream().use { it.read(header) }
        val headerStr = String(header, 0, 15, Charsets.US_ASCII)
        if (headerStr != "SQLite format 3") {
            tempFile.delete()
            error("文件头非法：不是有效的 SQLite 3 数据库")
        }

        val testDb = runCatching {
            SQLiteDatabase.openDatabase(
                tempFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
        }.getOrElse { err ->
            tempFile.delete()
            error("SQLite 打开校验失败: ${err.message}")
        }

        val hasTables = runCatching {
            val tables = mutableSetOf<String>()
            testDb.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
                while (c.moveToNext()) tables += c.getString(0)
            }
            "entries" in tables && "inflections" in tables && "entries_fts" in tables && "topic_items" in tables
        }.getOrDefault(false)
        runCatching { testDb.close() }

        if (!hasTables) {
            tempFile.delete()
            error("词库表结构不完整：缺少 entries / inflections / entries_fts / topic_items")
        }

        engine.close()
        moveAtomically(tempFile, finalFile)

        val info = engine.reload()
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        LexiconImportResult(
            dbFile = finalFile,
            sizeBytes = totalWritten,
            sha256 = sha,
            wasCompressedGzip = wasGzip,
            info = info
        )
    }

    /**
     * 导入 P7 离线 256d DKEM 语义向量索引（支持 `.emb` 或 `.emb.gz`，强制通过 IEEE CRC32 校验后原子落盘生效）。
     */
    suspend fun importVectorIndexFromUri(
        uri: Uri,
        onProgress: (String) -> Unit = {}
    ): VectorIndexImportResult = withContext(Dispatchers.IO) {
        val targetDir = registry.preferredDictionaryDir()
        val finalFile = File(targetDir, "dk_lexicon_da_256d.emb")
        val tempFile = File(targetDir, "dk_lexicon_da_256d.emb.tmp")
        if (tempFile.exists()) tempFile.delete()

        val rawStream = appContext.contentResolver.openInputStream(uri)
            ?: error("无法打开所选向量索引文件")

        var wasGzip = false
        val digest = MessageDigest.getInstance("SHA-256")
        var totalWritten = 0L

        rawStream.use { baseIn ->
            val buffered = BufferedInputStream(baseIn, 256 * 1024)
            buffered.mark(4)
            val b0 = buffered.read()
            val b1 = buffered.read()
            buffered.reset()
            wasGzip = (b0 == 0x1F && b1 == 0x8B)
            onProgress(if (wasGzip) "检测到 .emb.gz 压缩包，正在解压并校验 CRC32..." else "正在写入并校验 DKEM 向量索引...")

            val dataIn = if (wasGzip) GZIPInputStream(buffered, 256 * 1024) else buffered
            val buf = ByteArray(128 * 1024)
            dataIn.use { src ->
                FileOutputStream(tempFile).use { fos ->
                    while (true) {
                        val read = src.read(buf)
                        if (read <= 0) break
                        fos.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        totalWritten += read
                    }
                    fos.fd.sync()
                }
            }
        }

        val vecCount = try {
            DkemMappedVectorIndex.open(tempFile, verifyCrc32 = true).use { idx ->
                idx.count
            }
        } catch (err: Throwable) {
            tempFile.delete()
            error("DKEM 向量索引校验失败: ${err.message}")
        }

        engine.close()
        moveAtomically(tempFile, finalFile)

        val info = engine.reload()
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        VectorIndexImportResult(
            embFile = finalFile,
            sizeBytes = totalWritten,
            sha256 = sha,
            wasCompressedGzip = wasGzip,
            vectorCount = vecCount,
            info = info
        )
    }

    private fun moveAtomically(src: File, dst: File) {
        try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }
}
