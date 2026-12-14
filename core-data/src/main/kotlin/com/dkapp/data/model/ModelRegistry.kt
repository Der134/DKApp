package com.dkapp.data.model

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.dkapp.asr.CamppSpeakerEngine
import com.dkapp.asr.PianissimoAsrEngine
import com.dkapp.asr.PiperTtsEngine
import com.dkapp.asr.SenseVoiceAsrEngine
import com.dkapp.asr.XAsrStreamingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

enum class ModelSlot(val dirName: String, val displayName: String, val requiredForCore: Boolean) {
    ASR("asr_pianissimo_da_int8", "丹麦语 ASR (pianissimo-da INT8)", true),
    ASR_XASR("asr_xasr_zh_en_int8", "中英真流式 ASR (X-ASR 480ms INT8)", false),
    ASR_SENSEVOICE("asr_sensevoice_int8", "中英高精 ASR (SenseVoice INT8)", false),
    MT("mt_hymt3_1.8b", "多语实时翻译 (Hy-MT3-1.8B GGUF)", true),
    MT_REFINE_7B("mt_hymt3_7b", "会后精校翻译 (Hy-MT3-7B GGUF 可选)", false),
    SPEAKER("speaker_campp_int8", "说话人声纹 (CAM++ INT8)", true),
    TTS("tts_piper_da", "丹麦语朗读 (Piper VITS 可选)", false),
    DICTIONARY("dict_da_en_zh", "丹英中离线词典 (dk_lexicon_full.db)", false),
    EMBEDDING("embed_gemma2_270m", "多语语义向量 (EmbeddingGemma 2 270M Q8_0 可选)", false),
    OCR_VLM("ocr_xiaomi_0.8b", "高精离线视觉 OCR (Xiaomi-OCR-0 0.8B Q5_K_M 可选)", false)
}

data class GgufVariant(
    val file: File,
    val quantizationTag: String,
    val sizeBytes: Long
)

data class ModelSlotStatus(
    val slot: ModelSlot,
    val ready: Boolean,
    val activeDir: File,
    val totalSizeBytes: Long,
    val detailText: String,
    val files: List<File> = emptyList()
)

data class ModelsOverview(
    val internalModelsRoot: File,
    val externalModelsRoot: File?,
    val sileroVadBuiltIn: Boolean,
    val slotStatuses: List<ModelSlotStatus>,
    val ggufVariants: List<GgufVariant>,
    val selectedGgufPath: String?
) {
    val coreReady: Boolean
        get() = sileroVadBuiltIn && slotStatuses.filter { it.slot.requiredForCore }.all { it.ready }
}

/**
 * 离线模型目录校验与 SAF 导入管理器。
 * 同时扫描私有 filesDir/models/ 与外部专属 Android/data/<pkg>/files/models/（兼容 adb push）。
 */
class ModelRegistry(private val context: Context) {

    fun internalModelsRoot(): File = File(context.filesDir, "models").apply { mkdirs() }

    fun externalModelsRoot(): File? =
        context.getExternalFilesDir(null)?.let { File(it, "models").apply { mkdirs() } }

    fun resolveSlotDir(slot: ModelSlot): File {
        val extDir = externalModelsRoot()?.let { File(it, slot.dirName) }
        val intDir = File(internalModelsRoot(), slot.dirName)
        return when {
            extDir != null && isSlotDirReady(slot, extDir) -> extDir
            isSlotDirReady(slot, intDir) -> intDir
            extDir != null && extDir.listFiles()?.isNotEmpty() == true -> extDir
            else -> intDir.apply { mkdirs() }
        }
    }

    fun scanOverview(selectedGgufPath: String? = null): ModelsOverview {
        val vadPresent = runCatching {
            context.assets.open("models/silero_vad.onnx").use { it.available() > 0 }
        }.getOrDefault(false)

        val statuses = ModelSlot.entries.map { slot ->
            val activeDir = resolveSlotDir(slot)
            val ready = isSlotDirReady(slot, activeDir)
            val files = activeDir.walkTopDown().filter { it.isFile }.toList()
            val totalSize = files.sumOf { it.length() }
            val detail = buildDetailText(slot, activeDir, ready, files)
            ModelSlotStatus(slot, ready, activeDir, totalSize, detail, files)
        }

        val ggufs = discoverAllGgufVariants()
        val activeGguf = ggufs.firstOrNull { it.file.absolutePath == selectedGgufPath }?.file?.absolutePath
            ?: resolvePreferredGguf("Q8_0")?.file?.absolutePath

        return ModelsOverview(
            internalModelsRoot = internalModelsRoot(),
            externalModelsRoot = externalModelsRoot(),
            sileroVadBuiltIn = vadPresent,
            slotStatuses = statuses,
            ggufVariants = ggufs,
            selectedGgufPath = activeGguf
        )
    }

    fun discoverAllGgufVariants(): List<GgufVariant> {
        val dirs = listOfNotNull(
            File(internalModelsRoot(), ModelSlot.MT.dirName),
            externalModelsRoot()?.let { File(it, ModelSlot.MT.dirName) }
        )
        val found = linkedMapOf<String, GgufVariant>()
        for (d in dirs) {
            d.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) && it.length() > 0L }
                ?.forEach { f ->
                    val tag = inferQuantizationTag(f.name)
                    found.putIfAbsent(f.absolutePath, GgufVariant(f, tag, f.length()))
                }
        }
        return sortGgufVariants(found.values)
    }

    /**
     * 按偏好量化标签挑选 Hy-MT3 GGUF 权重（默认优先 Q8_0，优先选用 DKApp 蒸馏版；缺失时按 Q8_0 -> Q4_K_M -> IQ4_XS 回退）。
     */
    fun resolvePreferredGguf(preferredQuant: String = "Q8_0"): GgufVariant? =
        pickPreferredGguf(discoverAllGgufVariants(), preferredQuant)

    fun discoverAllRefine7bGgufVariants(): List<GgufVariant> {
        val dirs = listOfNotNull(
            File(internalModelsRoot(), ModelSlot.MT_REFINE_7B.dirName),
            externalModelsRoot()?.let { File(it, ModelSlot.MT_REFINE_7B.dirName) }
        )
        val found = linkedMapOf<String, GgufVariant>()
        for (d in dirs) {
            d.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) && it.length() > 0L }
                ?.forEach { f ->
                    val tag = when {
                        f.name.contains("Q8_0", ignoreCase = true) -> "Q8_0"
                        f.name.contains("Q6_K", ignoreCase = true) -> "Q6_K"
                        f.name.contains("Q4_K_M", ignoreCase = true) -> "Q4_K_M"
                        f.name.contains("IQ2", ignoreCase = true) -> "IQ2"
                        f.name.contains("Q4", ignoreCase = true) -> "Q4"
                        else -> f.nameWithoutExtension
                    }
                    found.putIfAbsent(f.absolutePath, GgufVariant(f, tag, f.length()))
                }
        }
        return sortRefine7bVariants(found.values)
    }

    fun resolvePreferredRefine7bGguf(preferredQuant: String? = null): GgufVariant? =
        pickPreferredRefine7bGguf(discoverAllRefine7bGgufVariants(), preferredQuant)

    /**
     * 查找可选 GTCRN 户外降噪模型（若未推送则优雅降级为纯 80Hz 高通滤波）。
     */
    fun resolveGtcrnModelFile(): File? {
        val candidates = listOfNotNull(
            externalModelsRoot()?.let { File(it, "gtcrn") },
            File(internalModelsRoot(), "gtcrn")
        )
        for (dir in candidates) {
            val found = dir.listFiles()?.firstOrNull {
                it.isFile && it.name.endsWith(".onnx", ignoreCase = true) && it.length() > 0L
            }
            if (found != null) return found
        }
        return null
    }

    /**
     * 解析离线词典只读 SQLite 文件（dk_lexicon_full.db），优先使用外部模型目录。
     */
    fun resolveDictionaryDbFile(): File? {
        val extDir = externalModelsRoot()?.let { File(it, ModelSlot.DICTIONARY.dirName) }
        val intDir = File(internalModelsRoot(), ModelSlot.DICTIONARY.dirName)
        for (dir in listOfNotNull(extDir, intDir)) {
            val f = File(dir, "dk_lexicon_full.db")
            if (f.isFile && f.length() > 1024L) {
                return f
            }
        }
        return null
    }

    /**
     * 解析 P17 可选 OCR 词频/护栏边车库（dk_ocr_aux.db），未推送时返回 null 以便平滑降级。
     */
    fun resolveDictionaryOcrAuxFile(): File? {
        val extDir = externalModelsRoot()?.let { File(it, ModelSlot.DICTIONARY.dirName) }
        val intDir = File(internalModelsRoot(), ModelSlot.DICTIONARY.dirName)
        for (dir in listOfNotNull(extDir, intDir)) {
            val f = File(dir, "dk_ocr_aux.db")
            if (f.isFile && f.length() > 1024L) {
                return f
            }
        }
        return null
    }

    /**
     * 解析 P19 可选只读核心专有名词边车库（dk_proper_nouns_core.db，CC0/CC BY 4.0）。
     */
    fun resolveDictionaryProperNounsCoreFile(): File? {
        val extDir = externalModelsRoot()?.let { File(it, ModelSlot.DICTIONARY.dirName) }
        val intDir = File(internalModelsRoot(), ModelSlot.DICTIONARY.dirName)
        for (dir in listOfNotNull(extDir, intDir)) {
            val f = File(dir, "dk_proper_nouns_core.db")
            if (f.isFile && f.length() > 1024L) {
                return f
            }
        }
        return null
    }

    /**
     * 解析 P19 可选只读商超食品包装专名边车库（dk_proper_nouns_off_aux.db，ODbL 1.0 物理隔离）。
     */
    fun resolveDictionaryProperNounsOffAuxFile(): File? {
        val extDir = externalModelsRoot()?.let { File(it, ModelSlot.DICTIONARY.dirName) }
        val intDir = File(internalModelsRoot(), ModelSlot.DICTIONARY.dirName)
        for (dir in listOfNotNull(extDir, intDir)) {
            val f = File(dir, "dk_proper_nouns_off_aux.db")
            if (f.isFile && f.length() > 1024L) {
                return f
            }
        }
        return null
    }

    /**
     * 获取词典落盘目录（优先外部私有目录以方便 adb push / SAF 导入）。
     */
    fun preferredDictionaryDir(): File =
        (externalModelsRoot()?.let { File(it, ModelSlot.DICTIONARY.dirName) }
            ?: File(internalModelsRoot(), ModelSlot.DICTIONARY.dirName)).apply { mkdirs() }

    /**
     * 解析离线 EmbeddingGemma 2 GGUF 模型（外部专属目录优先于内部 filesDir）。
     */
    fun resolveEmbeddingGgufFile(): File? {
        val dirs = listOfNotNull(
            externalModelsRoot()?.let { File(it, ModelSlot.EMBEDDING.dirName) },
            File(internalModelsRoot(), ModelSlot.EMBEDDING.dirName)
        )
        for (dir in dirs) {
            val files = dir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) && it.length() > 1024L }
                .orEmpty()
            val preferred = files.firstOrNull {
                it.name.contains("embeddinggemma-2", ignoreCase = true) &&
                    it.name.contains("Q8_0", ignoreCase = true)
            } ?: files.firstOrNull()
            if (preferred != null) return preferred
        }
        return null
    }

    /**
     * 解析 P7 词典 256d DKEM 向量索引（优先 DICTIONARY 槽位，回退 EMBEDDING 槽位）。
     */
    fun resolveDictionaryEmbeddingFile(): File? {
        val candidateDirs = listOfNotNull(
            externalModelsRoot()?.let { File(it, ModelSlot.DICTIONARY.dirName) },
            File(internalModelsRoot(), ModelSlot.DICTIONARY.dirName),
            externalModelsRoot()?.let { File(it, ModelSlot.EMBEDDING.dirName) },
            File(internalModelsRoot(), ModelSlot.EMBEDDING.dirName)
        )
        for (dir in candidateDirs) {
            val f = File(dir, "dk_lexicon_da_256d.emb")
            if (f.isFile && f.length() >= 102_400L) {
                return f
            }
        }
        return null
    }

    /**
     * 解析离线高精度视觉 OCR 主模型（Xiaomi-OCR-0 GGUF，外部专属目录优先，排除 mmproj）。
     */
    fun resolveOcrModelFile(): File? {
        val dirs = listOfNotNull(
            externalModelsRoot()?.let { File(it, ModelSlot.OCR_VLM.dirName) },
            File(internalModelsRoot(), ModelSlot.OCR_VLM.dirName)
        )
        for (dir in dirs) {
            resolveOcrModelFileInDir(dir)?.let { return it }
        }
        return null
    }

    /**
     * 解析离线视觉投影器（mmproj），优先级 q8_0 > f16 > bf16。
     */
    fun resolveOcrMmprojFile(): File? {
        val dirs = listOfNotNull(
            externalModelsRoot()?.let { File(it, ModelSlot.OCR_VLM.dirName) },
            File(internalModelsRoot(), ModelSlot.OCR_VLM.dirName)
        )
        for (dir in dirs) {
            resolveOcrMmprojFileInDir(dir)?.let { return it }
        }
        return null
    }

    private fun resolveOcrModelFileInDir(dir: File): File? {
        val files = dir.listFiles()
            ?.filter {
                it.isFile &&
                    it.name.endsWith(".gguf", ignoreCase = true) &&
                    !it.name.contains("mmproj", ignoreCase = true) &&
                    it.length() > 1024L
            }.orEmpty()
        if (files.isEmpty()) return null
        return files.firstOrNull { it.name.contains("Q5_K_M", ignoreCase = true) }
            ?: files.firstOrNull { it.name.contains("Q4_K_M", ignoreCase = true) }
            ?: files.firstOrNull { it.name.contains("Q6_K", ignoreCase = true) }
            ?: files.sortedBy { it.name }.first()
    }

    private fun resolveOcrMmprojFileInDir(dir: File): File? {
        val files = dir.listFiles()
            ?.filter {
                it.isFile &&
                    it.name.endsWith(".gguf", ignoreCase = true) &&
                    it.name.contains("mmproj", ignoreCase = true) &&
                    it.length() > 1024L
            }.orEmpty()
        if (files.isEmpty()) return null
        return files.firstOrNull { it.name.contains("q8_0", ignoreCase = true) }
            ?: files.firstOrNull { it.name.contains("f16", ignoreCase = true) }
            ?: files.firstOrNull { it.name.contains("bf16", ignoreCase = true) }
            ?: files.sortedBy { it.name }.first()
    }

    private fun isSlotDirReady(slot: ModelSlot, dir: File): Boolean {
        return when (slot) {
            ModelSlot.ASR -> PianissimoAsrEngine.resolveModelFiles(dir) != null
            ModelSlot.ASR_XASR -> XAsrStreamingEngine.resolveModelFiles(dir) != null
            ModelSlot.ASR_SENSEVOICE -> SenseVoiceAsrEngine.resolveModelFiles(dir) != null
            ModelSlot.MT, ModelSlot.MT_REFINE_7B -> dir.listFiles()?.any {
                it.isFile && it.name.endsWith(".gguf", ignoreCase = true) && it.length() > 0L
            } == true
            ModelSlot.SPEAKER -> CamppSpeakerEngine.resolveModelFile(dir) != null
            ModelSlot.TTS -> PiperTtsEngine.resolveModelFiles(dir) != null
            ModelSlot.DICTIONARY -> File(dir, "dk_lexicon_full.db").let { it.isFile && it.length() > 1024L }
            ModelSlot.EMBEDDING -> dir.listFiles()?.any {
                it.isFile && it.name.endsWith(".gguf", ignoreCase = true) && it.length() > 1024L
            } == true
            ModelSlot.OCR_VLM -> resolveOcrModelFileInDir(dir) != null && resolveOcrMmprojFileInDir(dir) != null
        }
    }

    private fun buildDetailText(slot: ModelSlot, dir: File, ready: Boolean, files: List<File>): String {
        if (!ready) {
            return when (slot) {
                ModelSlot.ASR -> "缺少 encoder/decoder/joiner .onnx 或 tokens.txt"
                ModelSlot.ASR_XASR -> "未导入（可运行 scripts/download_and_push_zh_en_asr.ps1 导入 X-ASR 480ms INT8）"
                ModelSlot.ASR_SENSEVOICE -> "未导入（可运行 scripts/download_and_push_zh_en_asr.ps1 导入 SenseVoice INT8）"
                ModelSlot.MT -> "缺少 Hy-MT3-1.8B *.gguf"
                ModelSlot.MT_REFINE_7B -> "未导入（可选，运行 scripts/download_and_push_hymt3_7b.ps1 导入 7B 会后精校）"
                ModelSlot.SPEAKER -> "缺少 CAM++ .onnx 模型"
                ModelSlot.TTS -> "未导入（可选，导入后解锁提词朗读与内存回落压测）"
                ModelSlot.DICTIONARY -> "未导入完整库（可选；内置 92 词丹麦场景引导表已就绪，可通过 SAF 导入 .db/.db.gz）"
                ModelSlot.EMBEDDING -> "未导入（可选，运行 scripts/push_p8_p9_assets.ps1 导入 EmbeddingGemma 2 270M Q8_0 解锁概念搜词与语义搜句）"
                ModelSlot.OCR_VLM -> "未导入（可选，导入 Xiaomi-OCR-0 0.8B + mmproj 解锁复杂反光/褶皱丹麦语高精视觉识图）"
            }
        }
        if (slot == ModelSlot.OCR_VLM) {
            val main = resolveOcrModelFileInDir(dir)
            val mmproj = resolveOcrMmprojFileInDir(dir)
            if (main != null && mmproj != null) {
                return "${main.name} + ${mmproj.name} · ${formatBytes(main.length() + mmproj.length())}"
            }
        }
        return "${files.size} 个文件 · ${formatBytes(files.sumOf { it.length() })} (${dir.parentFile?.parentFile?.name ?: "models"})"
    }

    suspend fun importFilesToSlot(
        slot: ModelSlot,
        uris: List<Uri>,
        onProgress: (String) -> Unit = {}
    ): Int = withContext(Dispatchers.IO) {
        val targetDir = (externalModelsRoot()?.let { File(it, slot.dirName) }
            ?: File(internalModelsRoot(), slot.dirName)).apply { mkdirs() }
        var imported = 0
        for (uri in uris) {
            val name = queryDisplayName(uri) ?: continue
            onProgress("正在导入 $name ...")
            val dst = File(targetDir, name)
            context.contentResolver.openInputStream(uri)?.use { input ->
                dst.outputStream().use { out ->
                    input.copyTo(out, bufferSize = 256 * 1024)
                }
            }
            if (dst.exists() && dst.length() > 0L) imported++
        }
        imported
    }

    suspend fun importFolderTree(
        treeUri: Uri,
        onProgress: (String) -> Unit = {}
    ): Int = withContext(Dispatchers.IO) {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootDir = externalModelsRoot() ?: internalModelsRoot()
        var count = 0

        fun copyTreeRecursive(parentDocId: String, targetDir: File) {
            targetDir.mkdirs()
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(idCol)
                    val name = cursor.getString(nameCol) ?: continue
                    val mime = cursor.getString(mimeCol)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        copyTreeRecursive(docId, File(targetDir, name))
                    } else {
                        onProgress("导入 $name ...")
                        val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        val dst = File(targetDir, name)
                        context.contentResolver.openInputStream(fileUri)?.use { input ->
                            dst.outputStream().use { out ->
                                input.copyTo(out, bufferSize = 256 * 1024)
                            }
                        }
                        count++
                    }
                }
            }
        }

        // 若所选目录名正好是某个槽位名（如 tts_piper_da），自动导入对应槽位；否则按原目录结构导入 models/ 根目录
        val folderName = rootDocId.substringAfterLast('/').substringAfterLast(':')
        val matchedSlot = ModelSlot.entries.firstOrNull { it.dirName == folderName }
        val baseDst = if (matchedSlot != null) File(rootDir, matchedSlot.dirName) else rootDir
        copyTreeRecursive(rootDocId, baseDst)
        count
    }

    suspend fun computeSha256(file: File): String = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(256 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val read = fis.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun queryDisplayName(uri: Uri): String? {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    return c.getString(0)
                }
            }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    companion object {
        fun inferQuantizationTag(fileName: String): String = when {
            fileName.contains("Q4_K_M", ignoreCase = true) -> "Q4_K_M"
            fileName.contains("IQ4_NL", ignoreCase = true) -> "IQ4_NL"
            fileName.contains("IQ4_XS", ignoreCase = true) -> "IQ4_XS"
            fileName.contains("Q8_0", ignoreCase = true) -> "Q8_0"
            fileName.contains("Q4", ignoreCase = true) -> "Q4"
            fileName.contains("Q8", ignoreCase = true) -> "Q8"
            else -> File(fileName).nameWithoutExtension
        }

        fun sortGgufVariants(items: Collection<GgufVariant>): List<GgufVariant> =
            items.sortedWith(
                compareBy<GgufVariant> {
                    when (it.quantizationTag) {
                        "Q8_0" -> 0
                        "Q4_K_M" -> 1
                        "IQ4_NL" -> 2
                        "IQ4_XS" -> 3
                        else -> 4
                    }
                }.thenByDescending { it.file.name.contains("DKApp", ignoreCase = true) }
                    .thenBy { it.file.name }
            )

        fun pickPreferredGguf(sortedVariants: List<GgufVariant>, preferredQuant: String = "Q8_0"): GgufVariant? {
            if (sortedVariants.isEmpty()) return null
            return sortedVariants.firstOrNull { it.quantizationTag.equals(preferredQuant, ignoreCase = true) }
                ?: sortedVariants.firstOrNull { it.quantizationTag == "Q8_0" }
                ?: sortedVariants.firstOrNull { it.quantizationTag == "Q4_K_M" }
                ?: sortedVariants.firstOrNull { it.quantizationTag == "IQ4_NL" }
                ?: sortedVariants.firstOrNull { it.quantizationTag == "IQ4_XS" }
                ?: sortedVariants.first()
        }

        fun sortRefine7bVariants(items: Collection<GgufVariant>): List<GgufVariant> =
            items.sortedWith(
                compareBy<GgufVariant> {
                    when (it.quantizationTag) {
                        "Q4_K_M" -> 0
                        "Q6_K" -> 1
                        "Q8_0" -> 2
                        "IQ2" -> 3
                        else -> 4
                    }
                }.thenBy { it.file.name }
            )

        fun pickPreferredRefine7bGguf(
            sortedVariants: List<GgufVariant>,
            preferredQuant: String? = null
        ): GgufVariant? {
            if (sortedVariants.isEmpty()) return null
            if (!preferredQuant.isNullOrBlank() && !preferredQuant.equals("AUTO", ignoreCase = true)) {
                sortedVariants.firstOrNull { it.quantizationTag.equals(preferredQuant, ignoreCase = true) }
                    ?.let { return it }
            }
            return sortedVariants.firstOrNull { it.quantizationTag == "Q4_K_M" }
                ?: sortedVariants.firstOrNull { it.quantizationTag == "Q6_K" }
                ?: sortedVariants.firstOrNull { it.quantizationTag == "Q8_0" }
                ?: sortedVariants.firstOrNull { it.quantizationTag == "IQ2" }
                ?: sortedVariants.first()
        }

        fun formatBytes(bytes: Long): String {
            return when {
                bytes >= 1024L * 1024L * 1024L -> String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
                bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
                bytes >= 1024L -> String.format("%.1f KB", bytes / 1024.0)
                else -> "$bytes B"
            }
        }
    }
}
