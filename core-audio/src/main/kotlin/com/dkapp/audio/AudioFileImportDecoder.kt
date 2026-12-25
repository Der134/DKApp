package com.dkapp.audio

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Locale

data class ImportedAudioAsset(
    val file: File,
    val sha256Hex: String,
    val decodedAudio: DecodedAudio,
    val originalDisplayName: String,
    val sizeBytes: Long
)

/**
 * C14a 离线音频文件导入解码与指纹计算器：
 * - 支持 WAV（纯 Kotlin 解析）以及 M4A/AAC/MP3/OGG/FLAC/OPUS（MediaExtractor + MediaCodec 重采样为 16 kHz 单声道）；
 * - 采用临时文件写入 + 原子重命名落盘至会话音频目录，同步计算真实 SHA-256 指纹；
 * - 拒绝路径穿越、空文件或不支持的扩展名。
 */
object AudioFileImportDecoder {

    private val SUPPORTED_EXTENSIONS = setOf("wav", "m4a", "aac", "mp3", "ogg", "flac", "opus")
    private const val COPY_BUFFER_BYTES = 64 * 1024

    fun isSupportedAudioName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in SUPPORTED_EXTENSIONS
    }

    fun extensionForMime(mime: String?, displayName: String?): String {
        val fromName = displayName?.trim()
            ?.substringAfterLast('.', "")
            ?.lowercase(Locale.US)
            ?.takeIf { it in SUPPORTED_EXTENSIONS }
        if (fromName != null) return fromName

        val m = mime?.trim()?.lowercase(Locale.US).orEmpty()
        return when {
            m.contains("wav") -> "wav"
            m.contains("mp4") || m.contains("m4a") -> "m4a"
            m.contains("aac") -> "aac"
            m.contains("mpeg") || m.contains("mp3") -> "mp3"
            m.contains("ogg") -> "ogg"
            m.contains("flac") -> "flac"
            m.contains("opus") -> "opus"
            else -> throw IllegalArgumentException("不支持的音频格式: mime=${mime.orEmpty()} name=${displayName.orEmpty()}")
        }
    }

    fun sanitizeSessionToken(rawId: String): String {
        val trimmed = rawId.trim()
        require(Regex("^[A-Za-z0-9_-]{1,80}$").matches(trimmed)) { "非法的会话标识: $rawId" }
        return trimmed
    }

    fun sha256Hex(file: File): String {
        require(file.isFile && file.length() > 0L) { "音频文件不存在或为空: ${file.absolutePath}" }
        return FileInputStream(file).use { sha256Hex(it) }
    }

    fun sha256Hex(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun sliceSlowReplayWindow(
        samples: FloatArray,
        anchorMs: Long,
        windowMs: Long = 8_000L,
        sampleRate: Int = WavAudioLoader.TARGET_SAMPLE_RATE
    ): FloatArray {
        if (samples.isEmpty() || windowMs <= 0L || sampleRate <= 0) return FloatArray(0)
        val windowSamples = ((windowMs * sampleRate.toLong()) / 1_000L).toInt().coerceAtLeast(1)
        val anchorSample = ((anchorMs.coerceAtLeast(0L) * sampleRate.toLong()) / 1_000L).toInt()
            .coerceIn(0, samples.size)
        val end = anchorSample.coerceIn(minOf(windowSamples, samples.size), samples.size)
        val start = (end - windowSamples).coerceAtLeast(0)
        return samples.copyOfRange(start, end)
    }

    fun decodeFileTo16kMono(file: File): DecodedAudio = WavAudioLoader.decodeFileTo16kMono(file)

    fun copyAndDecodeLocalFile(
        sourceFile: File,
        destDir: File,
        sessionId: String
    ): ImportedAudioAsset {
        require(sourceFile.isFile && sourceFile.length() > 0L) {
            "导入音频不存在或为空: ${sourceFile.absolutePath}"
        }
        val ext = extensionForMime(mime = null, displayName = sourceFile.name)
        val safeId = sanitizeSessionToken(sessionId)
        val target = resolveDestinationFile(destDir, safeId, ext)
        val sha = FileInputStream(sourceFile).use { input ->
            copyStreamAtomicallyWithSha256(input, target)
        }
        val decoded = try {
            decodeFileTo16kMono(target)
        } catch (t: Throwable) {
            runCatching { target.delete() }
            throw t
        }
        require(decoded.samples.isNotEmpty()) { "解码后音频采样为空: ${sourceFile.name}" }
        return ImportedAudioAsset(
            file = target,
            sha256Hex = sha,
            decodedAudio = decoded,
            originalDisplayName = sourceFile.name,
            sizeBytes = target.length()
        )
    }

    fun copyAndDecodeUri(
        context: Context,
        uri: Uri,
        destDir: File,
        sessionId: String
    ): ImportedAudioAsset {
        val resolver = context.contentResolver
        val displayName = resolveDisplayName(context, uri)
        val mime = resolver.getType(uri)
        val ext = extensionForMime(mime, displayName)
        val safeId = sanitizeSessionToken(sessionId)
        val target = resolveDestinationFile(destDir, safeId, ext)
        val input = resolver.openInputStream(uri)
            ?: throw IllegalArgumentException("无法读取所选音频文件: $uri")
        val sha = input.use { stream ->
            copyStreamAtomicallyWithSha256(stream, target)
        }
        val decoded = try {
            decodeFileTo16kMono(target)
        } catch (t: Throwable) {
            runCatching { target.delete() }
            throw t
        }
        require(decoded.samples.isNotEmpty()) { "解码后音频采样为空: $displayName" }
        return ImportedAudioAsset(
            file = target,
            sha256Hex = sha,
            decodedAudio = decoded,
            originalDisplayName = displayName,
            sizeBytes = target.length()
        )
    }

    private fun resolveDestinationFile(destDir: File, safeSessionId: String, ext: String): File {
        if (!destDir.exists() && !destDir.mkdirs() && !destDir.exists()) {
            throw IllegalStateException("无法创建导入音频目录: ${destDir.absolutePath}")
        }
        val candidate = File(destDir, "imported_${safeSessionId}.$ext")
        require(candidate.canonicalFile.parentFile == destDir.canonicalFile) {
            "拒绝写入越界音频路径: ${candidate.name}"
        }
        return candidate
    }

    private fun copyStreamAtomicallyWithSha256(input: InputStream, destination: File): String {
        val parent = requireNotNull(destination.parentFile) { "缺少目标目录" }
        val tmp = File.createTempFile(".dkapp_imp_", ".tmp", parent)
        val digest = MessageDigest.getInstance("SHA-256")
        var published = false
        var totalBytes = 0L
        try {
            DigestInputStream(input, digest).use { dis ->
                FileOutputStream(tmp).use { fos ->
                    val buf = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = dis.read(buf)
                        if (read <= 0) break
                        fos.write(buf, 0, read)
                        totalBytes += read
                    }
                    fos.flush()
                    fos.fd.sync()
                }
            }
            require(totalBytes > 0L) { "导入音频内容为空" }
            Files.move(
                tmp.toPath(),
                destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
            published = true
            return digest.digest().joinToString("") { "%02x".format(it) }
        } finally {
            if (!published) {
                runCatching { Files.deleteIfExists(tmp.toPath()) }
            }
        }
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        if (uri.scheme == "file") {
            return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "imported_audio"
        }
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)?.trim()
                        if (!name.isNullOrEmpty()) return name
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "imported_audio"
    }
}
