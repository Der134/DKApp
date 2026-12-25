package com.dkapp.data.model

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.dkapp.asr.CamppSpeakerEngine
import com.dkapp.asr.Parakeet110mFp32AsrEngine
import com.dkapp.asr.PianissimoAsrEngine
import com.dkapp.asr.PiperTtsEngine
import com.dkapp.asr.SenseVoiceAsrEngine
import com.dkapp.asr.XAsrStreamingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

enum class ModelSlot(val dirName: String, val displayName: String, val requiredForCore: Boolean) {
    ASR("asr_pianissimo_da_int8", "丹麦语 ASR (pianissimo-da INT8)", true),
    ASR_PARAKEET_110M_FP32("asr_parakeet_110m_da_fp32", "丹麦语 ASR (Parakeet-110M FP32)", false),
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
    val sizeBytes: Long,
    val sourceSlot: String? = null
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
                    found.putIfAbsent(f.absolutePath, GgufVariant(f, tag, f.length(), sourceSlot = "mt_1.8b"))
                }
        }
        return sortGgufVariants(found.values)
    }

    /**
     * 按偏好量化标签挑选 Hy-MT3 GGUF 权重（默认优先 Q8_0，优先选用 DKApp 蒸馏版；缺失时按 Q8_0 -> Q4_K_M -> IQ4_XS 回退）。
     */
    fun resolvePreferredGguf(preferredQuant: String = "Q8_0"): GgufVariant? =
        pickPreferredGguf(discoverAllGgufVariants(), preferredQuant)

    /**
     * 评估专用严格量化解析（禁止跨量化回退）：
     * - 找不到精确匹配量化标签时返回 null；
     * - 提供 expectedSha256 时校验 SHA-256；
     * - 同量化多文件且未被 expectedSha256 唯一锁定则抛出 IllegalStateException。
     */
    fun resolveExactGguf(requiredQuant: String, expectedSha256: String? = null): GgufVariant? =
        pickExactGguf(discoverAllGgufVariants(), requiredQuant, expectedSha256)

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
                    found.putIfAbsent(f.absolutePath, GgufVariant(f, tag, f.length(), sourceSlot = "mt_refine_7b"))
                }
        }
        return sortRefine7bVariants(found.values)
    }

    fun resolvePreferredRefine7bGguf(preferredQuant: String? = null): GgufVariant? =
        pickPreferredRefine7bGguf(discoverAllRefine7bGgufVariants(), preferredQuant)

    fun resolveExactRefine7bGguf(requiredQuant: String, expectedSha256: String? = null): GgufVariant? =
        pickExactRefine7bGguf(discoverAllRefine7bGgufVariants(), requiredQuant, expectedSha256)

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
     * 解析离线视觉投影器（mmproj）：跨外部/内部目录统一按 q8_0 > f16 > bf16 排序，
     * 确保内部已冻结的 Q8_0 基线不会被外部对照 BF16 静默覆盖，且完整区分 f16 与 bf16。
     */
    fun resolveOcrMmprojFile(): File? {
        val dirs = listOfNotNull(
            externalModelsRoot()?.let { File(it, ModelSlot.OCR_VLM.dirName) },
            File(internalModelsRoot(), ModelSlot.OCR_VLM.dirName)
        )
        val candidates = dirs.flatMap { listOcrMmprojCandidatesInDir(it) }
        return selectOcrMmproj(candidates)
    }

    private fun listOcrMmprojCandidatesInDir(dir: File): List<File> =
        dir.listFiles()
            ?.filter {
                it.isFile &&
                    it.name.endsWith(".gguf", ignoreCase = true) &&
                    it.name.contains("mmproj", ignoreCase = true) &&
                    it.length() > 1024L
            }.orEmpty()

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

    private fun resolveOcrMmprojFileInDir(dir: File): File? =
        selectOcrMmproj(listOcrMmprojCandidatesInDir(dir))

    private fun isSlotDirReady(slot: ModelSlot, dir: File): Boolean {
        return when (slot) {
            ModelSlot.ASR -> PianissimoAsrEngine.resolveModelFiles(dir) != null
            ModelSlot.ASR_PARAKEET_110M_FP32 -> Parakeet110mFp32AsrEngine.resolveModelFiles(dir) != null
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
                ModelSlot.ASR_PARAKEET_110M_FP32 -> "未导入（可选，仅接受 FP32 encoder.onnx / decoder.onnx|decoder_1step_fixed.onnx / joiner.onnx / tokens.txt）"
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
            val rawName = queryDisplayName(uri) ?: continue
            val dst = sanitizeAndResolveChild(targetDir, rawName)
                ?: throw SecurityException("拒绝导入非法文件名: $rawName")
            onProgress("正在导入 ${dst.name} ...")
            val stream = context.contentResolver.openInputStream(uri) ?: continue
            val expectedSha = expectedAssetSha256(slot, dst.name)
            val ok = stream.use { input ->
                atomicWriteStream(input, dst, expectedSha256 = expectedSha)
            }
            if (ok && dst.exists() && dst.length() > 0L) imported++
        }
        imported
    }

    suspend fun importFolderTree(
        treeUri: Uri,
        onProgress: (String) -> Unit = {}
    ): Int = withContext(Dispatchers.IO) {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootDir = (externalModelsRoot() ?: internalModelsRoot()).apply { mkdirs() }
        var count = 0

        fun copyTreeRecursive(parentDocId: String, targetDir: File, currentSlot: ModelSlot?) {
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
                    val rawName = cursor.getString(nameCol) ?: continue
                    val mime = cursor.getString(mimeCol)
                    val safeChild = sanitizeAndResolveChild(targetDir, rawName)
                        ?: throw SecurityException("拒绝导入越界或非法路径项: $rawName")
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        val childSlot = ModelSlot.entries.firstOrNull { it.dirName == safeChild.name } ?: currentSlot
                        copyTreeRecursive(docId, safeChild, childSlot)
                    } else {
                        onProgress("导入 ${safeChild.name} ...")
                        val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        val stream = context.contentResolver.openInputStream(fileUri) ?: continue
                        val expectedSha = expectedAssetSha256(currentSlot, safeChild.name)
                        val ok = stream.use { input ->
                            atomicWriteStream(input, safeChild, expectedSha256 = expectedSha)
                        }
                        if (ok && safeChild.exists() && safeChild.length() > 0L) count++
                    }
                }
            }
        }

        // 若所选目录名正好是某个槽位名（如 tts_piper_da），自动导入对应槽位；否则按原目录结构导入 models/ 根目录
        val folderName = rootDocId.substringAfterLast('/').substringAfterLast(':')
        val matchedSlot = ModelSlot.entries.firstOrNull { it.dirName == folderName }
        val baseDst = if (matchedSlot != null) File(rootDir, matchedSlot.dirName) else rootDir
        copyTreeRecursive(rootDocId, baseDst, matchedSlot)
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
        private val PINNED_BASELINE_GGUF_NAMES = setOf(
            "Hy-MT3-1.8B-DKApp-Q8_0.gguf",
            "Hy-MT3-1.8B-DKApp-Q4_K_M.gguf",
            "Hy-MT3-1.8B-DKApp-IQ4_XS.gguf"
        )

        val PINNED_ASSET_SHA256: Map<String, String> = mapOf(
            "encoder.int8.onnx" to "a4049f39323e16636d0204ef9c6e5ccb535ad7bebb5d399045d4dfae935ab6b6",
            "decoder.int8.onnx" to "0949d1753e9d945a82f67b6a98fec0ff84acb3a641556b1c1e1acb70bf681af6",
            "joiner.int8.onnx" to "c0143316840cee98c5e0a94369580d062057e88d81d46687ad17a05f60336849",
            "tokens.txt" to "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d",
            "Hy-MT3-1.8B-DKApp-Q8_0.gguf" to "733c30887d6d71105b934626d52a0842b785f81e01b52a319248da1937a9d822",
            "Hy-MT3-1.8B-DKApp-Q4_K_M.gguf" to "f040a4646a2810347625e55d818716c4a3f373fd5d3e0a30b439041a237e1696",
            "Hy-MT3-1.8B-DKApp-IQ4_XS.gguf" to "efca89dd1e79419f3a143bdf46050d42bbad788ea9e3372f38b241f8df29499e",
            "dk_lexicon_full_p14.db" to "c6f234ad67452ca8a70aa77a759f32ba7a1a3b84e333e900917e3077c9d6023c",
            "a100_dk_lexicon_da_256d_v2_b2.emb" to "b38866a6ff2bb17a07631027236172d0ae2409e3cd5f1612bff0fb64ccc30372",
            "a100_embeddinggemma-2-DKApp-P14-B2-Q8_0.gguf" to "04969e373439d2f42a8bc24c9c2645e2bb2899ee5ea29f97aeb914dd5cafa9a8",
            "dk_ocr_aux.db" to "c0b205321d5cc234cacefddcbd294921f10417ac616278d06484b06e8e761da9",
            "dk_proper_nouns_core.db" to "403ac966fdd6fdd6163af8434d82c47a65ddd315657ae20beb92f8c658476209",
            "dk_proper_nouns_off_aux.db" to "208c68bfdfebf4a73677b87985ba895b42517cef1f33907e9e72093a2249116a",
            "Xiaomi-OCR-0.Q5_K_M.gguf" to "941843ae6fd31dc62eff7619eede813e6b3df664a6eb6a25bb8406fc65641e94",
            "Xiaomi-OCR-0.mmproj-q8_0.gguf" to "5bb1667416f8e8dd7d32cd07fa3b63c055cf66765f1aaca767e907477f3274f0",
            "Xiaomi-OCR-0.mmproj-bf16.gguf" to "634d6bc95781ebf4a3f06570a59859fa5082d488db540fd474bc6b4061aec90e"
        )

        val PINNED_PARAKEET_110M_SHA256: Map<String, String> = mapOf(
            "encoder.onnx" to "08c52d4a6305785792575fe5503a2773c11f55c68b1f5d01c498bde5ff58d7b7",
            "decoder.onnx" to "ef1c039c429cff4ddfec82aafd893a72c53f0a6a5d9ced6ad2e338a5d6549e69",
            "decoder_1step_fixed.onnx" to "ef1c039c429cff4ddfec82aafd893a72c53f0a6a5d9ced6ad2e338a5d6549e69",
            "joiner.onnx" to "7df049ffa70da31b7d4f1a17b260a063a9a616a47dd9f4f9c7d9695e77b2ce6d",
            "tokens.txt" to "f6240fdbb496236106174a08b086a1a59a209aea50c5468b5233f0da9e62780b"
        )

        /**
         * 按 ModelSlot 解析预期 SHA-256，防止 Parakeet-110M / X-ASR / SenseVoice / Piper 与 P11 的同名 tokens.txt 发生哈希碰撞。
         */
        fun expectedAssetSha256(slot: ModelSlot?, fileName: String): String? = when (slot) {
            ModelSlot.ASR_PARAKEET_110M_FP32 -> PINNED_PARAKEET_110M_SHA256[fileName]
            ModelSlot.ASR -> PINNED_ASSET_SHA256[fileName]
            null -> PINNED_ASSET_SHA256[fileName]
            else -> if (fileName == "tokens.txt") null else PINNED_ASSET_SHA256[fileName]
        }

        /**
         * SAF 文件/目录名防穿越校验（DK-V4-03）：拒绝 . / .. / 路径分隔符 / NUL 及越出 slotDir 的规范路径。
         */
        fun sanitizeAndResolveChild(slotDir: File, rawName: String): File? {
            val trimmed = rawName.trim()
            if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") return null
            if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains('\u0000') || trimmed.contains("..")) {
                return null
            }
            val cleaned = trimmed.replace(Regex("""[^A-Za-z0-9._+\-]"""), "_")
            if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return null
            val rootCanon = runCatching { slotDir.canonicalFile.path }.getOrNull() ?: return null
            val candidate = File(slotDir, cleaned)
            val candCanon = runCatching { candidate.canonicalFile.path }.getOrNull() ?: return null
            val prefix = rootCanon.trimEnd(File.separatorChar) + File.separatorChar
            return if (candCanon.startsWith(prefix)) candidate else null
        }

        /**
         * 同文件系统 `.tmp` 暂存 + SHA-256 校验（若有预期）+ fsync + 原子重命名。
         * 失败时删除 `.tmp` 且绝不破坏已有目标文件。
         */
        fun atomicWriteStream(
            input: InputStream,
            dst: File,
            expectedSha256: String? = null
        ): Boolean {
            val parent = dst.parentFile ?: return false
            parent.mkdirs()
            val tmp = File(parent, "${dst.name}.tmp")
            if (tmp.exists()) tmp.delete()
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            try {
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        written += read
                    }
                    out.fd.sync()
                }
                if (written <= 0L) {
                    tmp.delete()
                    return false
                }
                if (!expectedSha256.isNullOrBlank()) {
                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
                        tmp.delete()
                        throw IllegalStateException(
                            "文件 ${dst.name} SHA-256 校验失败: actual=$actualSha expected=$expectedSha256"
                        )
                    }
                }
                return try {
                    Files.move(
                        tmp.toPath(),
                        dst.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                    true
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(
                        tmp.toPath(),
                        dst.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                    true
                }
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
        }

        /**
         * 完整区分 OCR 视觉投影量化精度：先判 bf16 再判 f16，避免 f16 子串误命中 bf16。
         */
        fun ocrMmprojRank(fileName: String): Int {
            val lower = fileName.lowercase()
            return when {
                lower.contains("q8_0") -> 0
                lower.contains("bf16") -> 2
                lower.contains("f16") -> 1
                else -> 3
            }
        }

        fun selectOcrMmproj(candidates: List<File>): File? {
            if (candidates.isEmpty()) return null
            return candidates.sortedWith(
                compareBy<File> { ocrMmprojRank(it.name) }
                    .thenBy { if (it.name == "Xiaomi-OCR-0.mmproj-q8_0.gguf") 0 else 1 }
                    .thenBy { it.name }
            ).first()
        }

        /**
         * 探测同档位下多个 DKApp GGUF 文件的歧义告警（绝不自动删除文件）。
         */
        fun detectGgufAmbiguities(items: Collection<GgufVariant>): List<String> {
            val warnings = mutableListOf<String>()
            items.groupBy { it.quantizationTag }.forEach { (quant, list) ->
                val dkappMatches = list.filter { it.file.name.contains("DKApp", ignoreCase = true) }
                if (dkappMatches.size >= 2) {
                    warnings += "同档位 $quant 存在多个 DKApp 文件 (${dkappMatches.joinToString { it.file.name }})，请人工核验基线 SHA-256"
                }
            }
            return warnings
        }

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
                }.thenBy { if (it.file.name in PINNED_BASELINE_GGUF_NAMES) 0 else 1 }
                    .thenByDescending { it.file.name.contains("DKApp", ignoreCase = true) }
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

        private fun computeFileSha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(256 * 1024)
            FileInputStream(file).use { fis ->
                while (true) {
                    val read = fis.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun pickExactGguf(
            sortedVariants: List<GgufVariant>,
            requiredQuant: String,
            expectedSha256: String? = null
        ): GgufVariant? {
            val trimmedQuant = requiredQuant.trim()
            require(trimmedQuant.isNotEmpty()) { "requiredQuant must not be blank" }
            val matches = sortedVariants.filter { it.quantizationTag.equals(trimmedQuant, ignoreCase = true) }
            if (matches.isEmpty()) return null

            val trimmedSha = expectedSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (trimmedSha != null) {
                val withSha = matches.map { it to computeFileSha256Hex(it.file) }
                val pinned = withSha.filter { it.second == trimmedSha }.map { it.first }
                if (pinned.isEmpty()) {
                    val detail = withSha.joinToString { "${it.first.file.name}=${it.second}" }
                    throw IllegalStateException(
                        "GGUF SHA-256 mismatch for quant=$trimmedQuant expected=$trimmedSha actual=[$detail]"
                    )
                }
                if (pinned.size >= 2) {
                    throw IllegalStateException(
                        "Ambiguous GGUF files for quant=$trimmedQuant matching sha256=$trimmedSha: ${pinned.joinToString { it.file.name }}"
                    )
                }
                return pinned.single()
            }

            if (matches.size >= 2) {
                throw IllegalStateException(
                    "Ambiguous GGUF files for quant=$trimmedQuant: ${matches.joinToString { it.file.name }}"
                )
            }
            return matches.single()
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

        fun pickExactRefine7bGguf(
            sortedVariants: List<GgufVariant>,
            requiredQuant: String,
            expectedSha256: String? = null
        ): GgufVariant? = pickExactGguf(sortedVariants, requiredQuant, expectedSha256)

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
