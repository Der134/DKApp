package com.dkapp.dictionary

import com.dkapp.data.db.GlossaryDao
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.prefs.AppPreferences
import com.dkapp.mt.GlossaryHitFilter
import com.dkapp.mt.HyMt3Engine
import com.dkapp.mt.HyMt3PromptBuilder
import com.dkapp.mt.MtGlossaryPair
import com.dkapp.mt.SpokenLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch

/**
 * 词典端侧 Hy-MT3 辅助翻译器（100% 沿用 [HyMt3PromptBuilder] 官方中文模板，零改写）：
 * 1. 一键将原版英文释义/未译长尾例句翻成地道中文（若直播正在译中文且已预热前缀，直接复用 KV 前缀缓存）；
 * 2. 从字幕/OCR 点入多义词时，调用 [HyMt3PromptBuilder.buildContextRefinementPrompt] 精准译出句中确切含义；
 * 3. 查无整词/整句时无缝兜底离线翻译。
 */
class DictionaryAiHelper(
    private val mtEngine: HyMt3Engine,
    private val registry: ModelRegistry,
    private val preferences: AppPreferences,
    private val glossaryDao: GlossaryDao,
    private val isLiveChineseTargetActive: () -> Boolean,
    private val isRecordingActive: () -> Boolean = { false },
    private val isExclusiveBlocked: () -> Boolean = { false }
) {

    suspend fun ensureLoaded(): Boolean {
        if (isExclusiveBlocked()) {
            return false
        }
        val recording = isRecordingActive()
        val settings = preferences.current()
        val targetThreads = if (recording) settings.mtThreads else settings.idleMtThreads
        val gguf = registry.resolvePreferredGguf(settings.preferredMtQuant) ?: return false
        if (mtEngine.isLoaded() && mtEngine.currentModelPath() == gguf.file.absolutePath) {
            // 非实时录音态下主动刷新回空闲甜点核数，打破息屏后残留的 2 核粘死；录音中保持流式配比以护航 ASR
            if (!recording) {
                mtEngine.setThreads(targetThreads)
            }
            return true
        }
        mtEngine.load(modelFile = gguf.file, nCtx = 2048, nThreads = targetThreads)
        return mtEngine.isLoaded() && mtEngine.currentModelPath() == gguf.file.absolutePath
    }

    /**
     * 离线翻译单个例句或英文摘要为地道中文。
     */
    suspend fun translateExampleOrGlossToZh(
        sourceText: String,
        sourceLang: SpokenLanguage? = null
    ): String {
        val clean = sourceText.trim()
        if (clean.isEmpty()) return ""
        if (!ensureLoaded()) error("Hy-MT3 模型尚未导入")
        val glossary = loadActiveGlossaryPairs()
        val res = mtEngine.translate(
            sourceText = clean,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = sourceLang,
            glossary = glossary,
            usePrefixCache = isLiveChineseTargetActive(),
            maxTokens = 256,
            priorityHigh = true
        )
        return res.translatedText
    }

    /**
     * 结合字幕或拍图原句上下文，精准译出该词在句中的含义（使用官方背景信息精校模板）。
     * 默认保留原文与背景；仅在明确为丹麦语（DA）时对当前待译词条执行一次预处理，绝不改动背景句。
     */
    suspend fun translateWordInContextToZh(
        wordOrPhrase: String,
        contextSentence: String,
        sourceLang: SpokenLanguage? = null
    ): String {
        val cleanWord = wordOrPhrase.trim()
        val cleanCtx = contextSentence.trim()
        if (cleanWord.isEmpty()) return ""
        if (!ensureLoaded()) error("Hy-MT3 模型尚未导入")
        val glossary = loadActiveGlossaryPairs()
        val preparedWord = HyMt3Engine.prepareMtSource(
            sourceText = cleanWord,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = sourceLang
        )
        val filteredGlossary = if (sourceLang == SpokenLanguage.DA) {
            GlossaryHitFilter.select(
                source = cleanWord,
                glossary = glossary,
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                resolver = null,
                exonymLookup = null
            )
        } else {
            emptyList()
        }
        val prompt = HyMt3PromptBuilder.buildContextRefinementPrompt(
            sourceText = preparedWord,
            backgroundContext = cleanCtx,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            glossary = filteredGlossary
        )
        val res = mtEngine.translateWithRawPrompt(
            fullPrompt = prompt,
            maxTokens = 160,
            priorityHigh = true
        )
        return res.translatedText
    }

    /**
     * 查无整词或用户输入整句时的离线流式兜底翻译。
     */
    fun streamSentenceTranslation(
        text: String,
        targetLangLabel: String = HyMt3PromptBuilder.TARGET_CHINESE,
        sourceLang: SpokenLanguage? = null
    ): Flow<String> = callbackFlow {
        val clean = text.trim()
        if (clean.isEmpty()) {
            close()
            return@callbackFlow
        }
        val job = launch(Dispatchers.IO) {
            runCatching {
                if (!ensureLoaded()) error("Hy-MT3 模型尚未导入")
                val glossary = loadActiveGlossaryPairs()
                val canReusePrefix = (targetLangLabel == HyMt3PromptBuilder.TARGET_CHINESE && isLiveChineseTargetActive())
                val sb = StringBuilder()
                val res = mtEngine.translate(
                    sourceText = clean,
                    targetLang = targetLangLabel,
                    sourceLang = sourceLang,
                    glossary = glossary,
                    usePrefixCache = canReusePrefix,
                    maxTokens = 320,
                    priorityHigh = true,
                    onTokenStream = { piece ->
                        sb.append(piece)
                        trySend(sb.toString())
                    }
                )
                trySend(res.translatedText.ifBlank { sb.toString() })
                close()
            }.onFailure { err ->
                close(err)
            }
        }
        awaitClose { job.cancel() }
    }

    /**
     * P12 拍图全文按自然段（约 260 字符分块）离线流式翻译：
     * - 翻译启动前强制执行 [onBeforeLoadMt] 卸载视觉模型（释放 ~800 MB 内存），再唤醒 Hy-MT3-1.8B 逐段输出，
     *   避免长菜单/配料表在单次 320 token 上限下被截断并消除双模型峰值 OOM。
     */
    fun streamDocumentTranslation(
        fullText: String,
        targetLangLabel: String = HyMt3PromptBuilder.TARGET_CHINESE,
        maxChunkChars: Int = 260,
        sourceLang: SpokenLanguage? = null,
        onBeforeLoadMt: suspend () -> Unit = {}
    ): Flow<String> = callbackFlow {
        val clean = fullText.trim()
        if (clean.isEmpty()) {
            close()
            return@callbackFlow
        }
        val job = launch(Dispatchers.IO) {
            runCatching {
                onBeforeLoadMt()
                if (!ensureLoaded()) error("Hy-MT3 模型尚未导入")
                val glossary = loadActiveGlossaryPairs()
                val chunks = splitIntoTranslationChunks(clean, maxChunkChars)
                val completed = StringBuilder()

                chunks.forEachIndexed { idx, chunk ->
                    val chunkSb = StringBuilder()
                    val res = mtEngine.translate(
                        sourceText = chunk,
                        targetLang = targetLangLabel,
                        sourceLang = sourceLang,
                        glossary = glossary,
                        usePrefixCache = false,
                        maxTokens = 384,
                        priorityHigh = true,
                        onTokenStream = { piece ->
                            chunkSb.append(piece)
                            val preview = if (completed.isEmpty()) {
                                chunkSb.toString()
                            } else {
                                "$completed\n$chunkSb"
                            }
                            trySend(preview)
                        }
                    )
                    val finalChunk = res.translatedText.trim().ifBlank { chunkSb.toString().trim() }
                    if (finalChunk.isNotEmpty()) {
                        if (completed.isNotEmpty()) completed.append('\n')
                        completed.append(finalChunk)
                    }
                    trySend(completed.toString())
                    if (idx < chunks.lastIndex) {
                        mtEngine.trimNativeMemory()
                    }
                }
                close()
            }.onFailure { err ->
                close(err)
            }
        }
        awaitClose { job.cancel() }
    }

    private fun splitIntoTranslationChunks(text: String, maxChunkChars: Int): List<String> {
        val lines = text.replace("\r\n", "\n")
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (lines.isEmpty()) return emptyList()

        val out = ArrayList<String>()
        val cur = StringBuilder()
        for (ln in lines) {
            if (cur.isNotEmpty() && cur.length + 1 + ln.length > maxChunkChars) {
                out.add(cur.toString())
                cur.clear()
            }
            if (cur.isNotEmpty()) cur.append('\n')
            cur.append(ln)
        }
        if (cur.isNotEmpty()) {
            out.add(cur.toString())
        }
        return out
    }

    private suspend fun loadActiveGlossaryPairs(): List<MtGlossaryPair> {
        return runCatching {
            glossaryDao.listDefaultEnabledTerms()
                .filter { it.danishTerm.isNotBlank() && it.preferredChinese.isNotBlank() }
                .take(500)
                .map { MtGlossaryPair(it.danishTerm, it.preferredChinese) }
        }.getOrDefault(emptyList())
    }
}
