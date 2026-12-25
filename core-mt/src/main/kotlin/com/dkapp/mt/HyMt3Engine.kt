package com.dkapp.mt

import com.dkapp.nlp.DanishMtPreNormalizer
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

private val CONTROL_MARKERS = listOf(
    "<｜hy_place▁holder▁no▁2｜>",
    "<｜hy_Assistant｜>",
    "<|eos|>",
    "<|extra_0|>",
    "<|startoftext|>"
)

private fun cleanOutput(raw: String): String {
    var cleaned = raw
    for (marker in CONTROL_MARKERS) {
        cleaned = cleaned.replace(marker, "")
    }
    return cleaned.trim()
}

private fun startsWithPartialControlMarker(raw: CharSequence, start: Int): Boolean {
    val tailLength = raw.length - start
    return CONTROL_MARKERS.any { marker ->
        tailLength < marker.length && marker.regionMatches(0, raw, start, tailLength)
    }
}

/** One request, one stream. Only the visible subtitle observes these provisional pieces. */
class LiveTranslationText : (String) -> Unit {
    private val raw = StringBuilder()
    private val visible = MutableStateFlow("")
    val text = visible.asStateFlow()

    override fun invoke(piece: String) {
        raw.append(piece)
        // A special marker may span multiple native callbacks.
        val start = raw.lastIndexOf("<")
        val end = if (start >= 0 && startsWithPartialControlMarker(raw, start)) start else raw.length
        visible.value = cleanOutput(raw.substring(0, end))
    }
}

internal interface NativeLlamaBridge {
    fun nativeInit(modelPath: String, nCtx: Int, nThreads: Int): Long
    fun nativeSetThreads(handle: Long, nThreads: Int)
    fun nativeWarmupPrefix(handle: Long, prefix: String, prepareOnly: Boolean): Double
    fun nativeTranslateScoped(
        handle: Long,
        promptOrSuffix: String,
        usePrefixCache: Boolean,
        inputReuse: IntArray?,
        maxTokens: Int,
        sink: TranslateSink
    ): Int
    fun nativeRelease(handle: Long)
    fun nativeTrimMemory()
}

internal class LlamaBridge : NativeLlamaBridge {
    companion object {
        init {
            System.loadLibrary("llama_jni")
        }
    }

    external override fun nativeInit(modelPath: String, nCtx: Int, nThreads: Int): Long
    external override fun nativeSetThreads(handle: Long, nThreads: Int)
    external override fun nativeWarmupPrefix(handle: Long, prefix: String, prepareOnly: Boolean): Double
    external override fun nativeTranslateScoped(
        handle: Long,
        promptOrSuffix: String,
        usePrefixCache: Boolean,
        inputReuse: IntArray?,
        maxTokens: Int,
        sink: TranslateSink
    ): Int
    external override fun nativeRelease(handle: Long)
    external override fun nativeTrimMemory()
}

interface TranslateSink {
    fun onToken(piece: String)
    fun onMetrics(
        promptTokens: Int,
        generatedTokens: Int,
        prefillMs: Double,
        ttftMs: Double,
        decodeMs: Double,
        tokensPerSec: Double,
        fullText: String,
        error: String?
    )
}

data class MtTranslationResult(
    val translatedText: String,
    val promptTokens: Int,
    val generatedTokens: Int,
    val prefillMs: Double,
    val ttftMs: Double,
    val decodeMs: Double,
    val tokensPerSec: Double,
    val usedPrefixCache: Boolean,
    val injectedGlossaryTerms: Int = 0,
    val injectedFalseFriendHints: Int = 0,
    val cachedPrefixTokens: Int = 0,
    val prefixWarmupMs: Double = 0.0,
    val originalWeekOutput: String? = null,
    val cachePath: String = "DISABLED",
    val threadCount: Int = 0,
    val gateWaitMs: Double = 0.0,
    // Preparation includes prefix warmup. Execution and callback clocks start after gate admission.
    val prepareMs: Double = 0.0,
    val wallTotalMs: Double = 0.0,
    val firstCallbackMs: Double? = null,
    // Included in cachedPrefixTokens. Zero when only the static prompt was reused.
    val additionalCachedTokens: Int = 0
)

private data class PrefixCacheKey(
    val sessionScope: String?,
    val sourceLang: SpokenLanguage?,
    val targetLang: String,
    val expectedPrefix: String,
    val isGenericWarmup: Boolean
)

/**
 * tencent/Hy-MT3-1.8B GGUF 端侧推理引擎封装。
 * 通过 limitedParallelism(1) 隔离在独立单并发调度器，支持运行时调节 1..8 线程与 Q8_0 / Q4_K_M / IQ4_XS 模型切换。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HyMt3Engine internal constructor(
    private val bridge: NativeLlamaBridge
) {
    constructor() : this(LlamaBridge())

    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private val gate = PriorityEngineGate()
    @Volatile
    private var handle: Long = 0L
    @Volatile
    private var loadedPath: String? = null
    @Volatile
    private var loadedCtx: Int = 0
    @Volatile
    private var loadedLength: Long = -1L
    @Volatile
    private var loadedLastModified: Long = -1L
    @Volatile
    private var currentThreads: Int = 4
    @Volatile
    private var warmedPrefix: PrefixCacheKey? = null

    @Volatile
    var glossaryLemmaResolver: GlossaryHitFilter.LemmaResolver? = null

    @Volatile
    var exonymLookup: GlossaryHitFilter.ExonymLookup? = null

    fun currentModelPath(): String? = loadedPath
    fun isLoaded(): Boolean = handle != 0L

    suspend fun load(
        modelFile: File,
        nCtx: Int = 2048,
        nThreads: Int = 4
    ): Double = gate.withGate(highPriority = true) {
        withContext(dispatcher) {
            require(modelFile.exists() && modelFile.length() > 0L) {
                "GGUF 模型文件不存在: ${modelFile.absolutePath}"
            }
            val threads = nThreads.coerceIn(1, 8)
            val requestedCtx = nCtx.coerceAtLeast(512)
            val fileLength = modelFile.length()
            val fileLastModified = modelFile.lastModified()
            if (handle != 0L &&
                loadedPath == modelFile.absolutePath &&
                loadedCtx == requestedCtx &&
                loadedLength == fileLength &&
                loadedLastModified == fileLastModified
            ) {
                if (currentThreads != threads) {
                    bridge.nativeSetThreads(handle, threads)
                    currentThreads = threads
                }
                return@withContext 0.0
            }

            val t0 = System.nanoTime()
            try {
                if (handle != 0L) {
                    bridge.nativeRelease(handle)
                }
            } finally {
                handle = 0L
                loadedPath = null
                loadedCtx = 0
                loadedLength = -1L
                loadedLastModified = -1L
                warmedPrefix = null
            }

            val h = bridge.nativeInit(modelFile.absolutePath, requestedCtx, threads)
            check(h != 0L) { "Hy-MT3 GGUF 初始化失败: ${modelFile.name}" }
            handle = h
            loadedPath = modelFile.absolutePath
            loadedCtx = requestedCtx
            loadedLength = fileLength
            loadedLastModified = fileLastModified
            currentThreads = threads
            (System.nanoTime() - t0) / 1_000_000.0
        }
    }

    suspend fun setThreads(nThreads: Int) = gate.withGate(highPriority = true) {
        withContext(dispatcher) {
            val threads = nThreads.coerceIn(1, 8)
            if (handle != 0L) {
                bridge.nativeSetThreads(handle, threads)
            }
            currentThreads = threads
        }
    }

    /**
     * 预热 Hy-MT3 通用空术语静态翻译前缀（不得注入未命中术语）。
     */
    suspend fun warmupPrefix(
        targetLang: String = HyMt3PromptBuilder.TARGET_CHINESE,
        @Suppress("UNUSED_PARAMETER") glossary: List<MtGlossaryPair> = emptyList(),
        sourceLang: SpokenLanguage? = null
    ): Double = gate.withGate(highPriority = true) {
        withContext(dispatcher) {
            check(handle != 0L) { "Hy-MT3 引擎尚未加载" }
            warmedPrefix = null
            val prefix = HyMt3PromptBuilder.buildStaticPrefix(targetLang, emptyList(), sourceLang)
            val ms = bridge.nativeWarmupPrefix(handle, prefix, prepareOnly = false)
            check(ms >= 0.0) { "KV 前缀预热失败 (code=$ms)" }
            currentCoroutineContext().ensureActive()
            warmedPrefix = PrefixCacheKey(
                sessionScope = null,
                sourceLang = sourceLang,
                targetLang = targetLang,
                expectedPrefix = prefix,
                isGenericWarmup = true
            )
            ms
        }
    }

    suspend fun translate(
        sourceText: String,
        targetLang: String = HyMt3PromptBuilder.TARGET_CHINESE,
        sourceLang: SpokenLanguage?,
        glossary: List<MtGlossaryPair> = emptyList(),
        usePrefixCache: Boolean = true,
        maxTokens: Int = 512,
        priorityHigh: Boolean = false,
        cacheSessionId: String? = null,
        reuseLiveInput: Boolean = false,
        onTokenStream: ((String) -> Unit)? = null
    ): MtTranslationResult {
        val tSubmit = System.nanoTime()
        return gate.withGate(highPriority = priorityHigh) {
            withContext(dispatcher) {
                val tExec = System.nanoTime()
                val gateWaitMs = (tExec - tSubmit) / 1_000_000.0
                val activeThreads = currentThreads
                check(handle != 0L) { "Hy-MT3 引擎尚未加载" }
                val cleanSource = sourceText.trim()
                if (cleanSource.isEmpty()) {
                    return@withContext MtTranslationResult(
                        translatedText = "",
                        promptTokens = 0,
                        generatedTokens = 0,
                        prefillMs = 0.0,
                        ttftMs = 0.0,
                        decodeMs = 0.0,
                        tokensPerSec = 0.0,
                        usedPrefixCache = false,
                        cachePath = "EMPTY",
                        threadCount = activeThreads,
                        gateWaitMs = gateWaitMs,
                        wallTotalMs = (System.nanoTime() - tExec) / 1_000_000.0
                    )
                }

                // 仅明确源语种为丹麦语（DA）时才启用丹麦语词形归一、外名反查与 MT 预归一化（D04）
                val isDanishSource = (sourceLang == SpokenLanguage.DA)
                val checksDanishNumbers = isDanishSource && targetLang in DANISH_NUMBER_TARGET_LANGS
                if (checksDanishNumbers &&
                    DanishMtPreNormalizer.findMalformedCompoundNumerals(cleanSource).isNotEmpty()
                ) {
                    throw NumberReviewRequired("MALFORMED_DANISH_NUMERAL")
                }
                val effective = GlossaryHitFilter.select(
                    source = cleanSource,
                    glossary = glossary,
                    targetLang = targetLang,
                    resolver = if (isDanishSource) glossaryLemmaResolver else null,
                    exonymLookup = if (isDanishSource) exonymLookup else null
                )
                val falseFriendHints = if (checksDanishNumbers) {
                    DanishFalseFriendHints.select(
                        source = cleanSource,
                        targetLang = targetLang,
                        userDefinedTerms = glossary + effective
                    )
                } else {
                    emptyList()
                }
                val promptGlossary = if (falseFriendHints.isEmpty()) effective else effective + falseFriendHints
                val week = CalendarWeekTranslation.from(cleanSource, targetLang, sourceLang)
                val expectedPrefix = HyMt3PromptBuilder.buildStaticPrefix(targetLang, promptGlossary, sourceLang)
                val sessionScope = cacheSessionId?.takeUnless { it.isBlank() }
                val key = PrefixCacheKey(sessionScope, sourceLang, targetLang, expectedPrefix, false)
                val previous = warmedPrefix
                warmedPrefix = null
                val usedGenericWarmup = previous?.isGenericWarmup == true &&
                    previous.expectedPrefix == expectedPrefix && previous.targetLang == targetLang
                val alreadyWarm = previous == key || usedGenericWarmup
                val warmup = if (usePrefixCache && !alreadyWarm) {
                    bridge.nativeWarmupPrefix(handle, expectedPrefix, prepareOnly = true)
                } else 0.0
                val applyPrefixCache = usePrefixCache && warmup >= 0.0
                val prefixWarmupMs = warmup.coerceAtLeast(0.0)

                val mtSource = when {
                    isDanishSource -> DanishMtPreNormalizer.normalizeForMt(week?.prepared ?: cleanSource, targetLang)
                    sourceLang == SpokenLanguage.ZH && targetLang == HyMt3PromptBuilder.TARGET_DANISH ->
                        ChineseMtPreNormalizer.normalizeForMt(cleanSource, targetLang)
                    else -> cleanSource
                }
                val hasExplicitAmounts = isDanishSource && checksDanishNumbers &&
                    CalendarWeekTranslation.hasExplicitAmounts(mtSource)
                val bufferLiveStream = (week != null || hasExplicitAmounts)
                // 始终向 nativeTranslateScoped 传入完整前缀 + 源文本，绝不裸传后缀
                val inputToNative = expectedPrefix + mtSource

                var result: MtTranslationResult? = null
                var nativeErr: String? = null
                var firstCallbackMs: Double? = null
                fun emitPiece(piece: String) {
                    val cb = onTokenStream ?: return
                    if (firstCallbackMs == null && piece.any { !it.isWhitespace() }) {
                        firstCallbackMs = (System.nanoTime() - tExec) / 1_000_000.0
                    }
                    cb(piece)
                }
                val prepareMs = (System.nanoTime() - tExec) / 1_000_000.0
                val translationContext = currentCoroutineContext()
                translationContext.ensureActive()
                // Live preview/commit may extend a static hit. Week checks retain static-only prefill.
                val inputReuse = if (reuseLiveInput && applyPrefixCache && week == null &&
                    sessionScope != null && sourceLang != null && sourceLang != SpokenLanguage.ZH_EN_AUTO
                ) IntArray(1) else null
                val cacheResult = bridge.nativeTranslateScoped(
                    handle = handle,
                    promptOrSuffix = inputToNative,
                    usePrefixCache = applyPrefixCache,
                    inputReuse = inputReuse,
                    maxTokens = maxTokens,
                    sink = object : TranslateSink {
                        override fun onToken(piece: String) {
                            translationContext.ensureActive()
                            if (!bufferLiveStream) emitPiece(piece)
                        }

                        override fun onMetrics(
                            promptTokens: Int,
                            generatedTokens: Int,
                            prefillMs: Double,
                            ttftMs: Double,
                            decodeMs: Double,
                            tokensPerSec: Double,
                            fullText: String,
                            error: String?
                        ) {
                            if (!error.isNullOrBlank()) {
                                nativeErr = error
                            } else {
                                result = MtTranslationResult(
                                    translatedText = cleanOutput(fullText),
                                    promptTokens = promptTokens,
                                    generatedTokens = generatedTokens,
                                    prefillMs = prefillMs,
                                    ttftMs = ttftMs,
                                    decodeMs = decodeMs,
                                    tokensPerSec = tokensPerSec,
                                    usedPrefixCache = false,
                                    injectedGlossaryTerms = effective.size,
                                    injectedFalseFriendHints = falseFriendHints.size,
                                    cachedPrefixTokens = 0,
                                    prefixWarmupMs = prefixWarmupMs
                                )
                            }
                        }
                    }
                )
                currentCoroutineContext().ensureActive()
                if (nativeErr != null) {
                    error("Hy-MT3 推理异常: $nativeErr")
                }
                var translation = requireNotNull(result) { "Hy-MT3 未返回推理结果" }
                // JNI returns -1 for a newly retained prefix, 0 for no cache, >0 for actual reuse.
                val cacheValidHit = applyPrefixCache && alreadyWarm && cacheResult > 0
                val cacheSeeded = applyPrefixCache && !alreadyWarm && cacheResult == -1
                val extraTokens = if (cacheValidHit) inputReuse?.first() ?: 0 else 0
                check(extraTokens == 0 || extraTokens in 1 until cacheResult)
                val cachePath = when {
                    !usePrefixCache -> "DISABLED"
                    warmup < 0.0 -> "WARMUP_FAILED"
                    extraTokens > 0 -> "HIT_EXTENDED"
                    cacheValidHit -> if (usedGenericWarmup) "HIT_GENERIC" else "HIT"
                    cacheSeeded -> "SEED"
                    cacheResult == 0 -> "MISS_FALLBACK"
                    else -> "INVALID_CODE"
                }
                if (cacheSeeded || cacheValidHit) warmedPrefix = key
                if (week != null) {
                    val raw = translation.translatedText
                    val verified = week.canonicalOutput(raw, mtSource)
                    week.verify(mtSource, verified, effective)
                    if (checksDanishNumbers) {
                        CalendarWeekTranslation.verifyExplicitDanishAmounts(mtSource, verified, targetLang)
                    }
                    if (verified != raw) translation = translation.copy(translatedText = verified, originalWeekOutput = raw)
                    if (onTokenStream != null) {
                        val retained = warmedPrefix
                        warmedPrefix = null
                        translationContext.ensureActive()
                        emitPiece(translation.translatedText)
                        warmedPrefix = retained
                    }
                } else if (checksDanishNumbers) {
                    CalendarWeekTranslation.verifyExplicitDanishAmounts(mtSource, translation.translatedText, targetLang)
                    if (hasExplicitAmounts && onTokenStream != null) {
                        val retained = warmedPrefix
                        warmedPrefix = null
                        translationContext.ensureActive()
                        emitPiece(translation.translatedText)
                        warmedPrefix = retained
                    }
                }
                translation.copy(
                    usedPrefixCache = cacheValidHit,
                    cachedPrefixTokens = if (cacheValidHit) cacheResult else 0,
                    cachePath = cachePath,
                    additionalCachedTokens = extraTokens,
                    threadCount = activeThreads,
                    gateWaitMs = gateWaitMs,
                    prepareMs = prepareMs,
                    wallTotalMs = (System.nanoTime() - tExec) / 1_000_000.0,
                    firstCallbackMs = firstCallbackMs
                )
            }
        }
    }

    /**
     * 直接以完整构造好的 Prompt（如 7B 上下文背景精校指令）执行一次性无前缀缓存推理，防止二次包装指令模板。
     */
    suspend fun translateWithRawPrompt(
        fullPrompt: String,
        maxTokens: Int = 512,
        priorityHigh: Boolean = false,
        onTokenStream: ((String) -> Unit)? = null
    ): MtTranslationResult {
        val tSubmit = System.nanoTime()
        return gate.withGate(highPriority = priorityHigh) {
            withContext(dispatcher) {
                val tExec = System.nanoTime()
                val gateWaitMs = (tExec - tSubmit) / 1_000_000.0
                val activeThreads = currentThreads
                check(handle != 0L) { "Hy-MT3 引擎尚未加载" }
                val cleanPrompt = fullPrompt.trim()
                if (cleanPrompt.isEmpty()) {
                    return@withContext MtTranslationResult(
                        translatedText = "",
                        promptTokens = 0,
                        generatedTokens = 0,
                        prefillMs = 0.0,
                        ttftMs = 0.0,
                        decodeMs = 0.0,
                        tokensPerSec = 0.0,
                        usedPrefixCache = false,
                        cachePath = "EMPTY",
                        threadCount = activeThreads,
                        gateWaitMs = gateWaitMs,
                        wallTotalMs = (System.nanoTime() - tExec) / 1_000_000.0
                    )
                }

                var result: MtTranslationResult? = null
                var nativeErr: String? = null
                var firstCallbackMs: Double? = null
                val prepareMs = (System.nanoTime() - tExec) / 1_000_000.0

                val translationContext = currentCoroutineContext()
                translationContext.ensureActive()
                try {
                    bridge.nativeTranslateScoped(
                        handle = handle,
                        promptOrSuffix = cleanPrompt,
                        usePrefixCache = false,
                        inputReuse = null,
                        maxTokens = maxTokens,
                        sink = object : TranslateSink {
                            override fun onToken(piece: String) {
                                translationContext.ensureActive()
                                val cb = onTokenStream ?: return
                                if (firstCallbackMs == null && piece.any { !it.isWhitespace() }) {
                                    firstCallbackMs = (System.nanoTime() - tExec) / 1_000_000.0
                                }
                                cb(piece)
                            }

                            override fun onMetrics(
                                promptTokens: Int,
                                generatedTokens: Int,
                                prefillMs: Double,
                                ttftMs: Double,
                                decodeMs: Double,
                                tokensPerSec: Double,
                                fullText: String,
                                error: String?
                            ) {
                                if (!error.isNullOrBlank()) {
                                    nativeErr = error
                                } else {
                                    result = MtTranslationResult(
                                        translatedText = cleanOutput(fullText),
                                        promptTokens = promptTokens,
                                        generatedTokens = generatedTokens,
                                        prefillMs = prefillMs,
                                        ttftMs = ttftMs,
                                        decodeMs = decodeMs,
                                        tokensPerSec = tokensPerSec,
                                        usedPrefixCache = false
                                    )
                                }
                            }
                        }
                    )
                } finally {
                    // 完整提示词路径始终清空前缀缓存标记（无论成功、原生报错或回调异常）
                    warmedPrefix = null
                }

                if (nativeErr != null) {
                    error("Hy-MT3 推理异常: $nativeErr")
                }
                requireNotNull(result) { "Hy-MT3 未返回推理结果" }.copy(
                    cachePath = "RAW",
                    threadCount = activeThreads,
                    gateWaitMs = gateWaitMs,
                    prepareMs = prepareMs,
                    wallTotalMs = (System.nanoTime() - tExec) / 1_000_000.0,
                    firstCallbackMs = firstCallbackMs
                )
            }
        }
    }

    suspend fun release() = gate.withGate(highPriority = true) {
        withContext(dispatcher) {
            try {
                if (handle != 0L) {
                    bridge.nativeRelease(handle)
                }
            } finally {
                handle = 0L
                loadedPath = null
                loadedCtx = 0
                loadedLength = -1L
                loadedLastModified = -1L
                warmedPrefix = null
            }
        }
    }

    suspend fun trimNativeMemory() = gate.withGate(highPriority = true) {
        withContext(dispatcher) {
            bridge.nativeTrimMemory()
        }
    }

    companion object {
        private val DANISH_NUMBER_TARGET_LANGS = setOf(
            HyMt3PromptBuilder.TARGET_CHINESE,
            HyMt3PromptBuilder.TARGET_ENGLISH,
            "Chinese",
            "English"
        )

        fun verifyRefinedWeek(source: String, target: String, lang: SpokenLanguage?, output: String, glossary: List<MtGlossaryPair>) {
            val checksDanishNumbers = lang == SpokenLanguage.DA && target in DANISH_NUMBER_TARGET_LANGS
            if (checksDanishNumbers &&
                DanishMtPreNormalizer.findMalformedCompoundNumerals(source).isNotEmpty()
            ) {
                throw NumberReviewRequired("MALFORMED_DANISH_NUMERAL")
            }
            val week = CalendarWeekTranslation.from(source, target, lang)
            if (week != null) {
                val normalizedSource = DanishMtPreNormalizer.normalizeForMt(week.prepared, target)
                week.verify(normalizedSource, output, glossary)
                if (checksDanishNumbers) {
                    CalendarWeekTranslation.verifyExplicitDanishAmounts(normalizedSource, output, target)
                }
            } else if (checksDanishNumbers) {
                CalendarWeekTranslation.verifyExplicitDanishAmounts(
                    DanishMtPreNormalizer.normalizeForMt(source, target),
                    output,
                    target
                )
            }
        }

        /**
         * 统一 MT 源句预归一化入口（D04）：仅明确为丹麦语（DA）时调用 [DanishMtPreNormalizer.normalizeForMt]。
         * 供 [DictionaryAiHelper] 等无法直接依赖 `core-danish-nlp` 的模块复用同一规则，不改动模块依赖图。
         */
        fun prepareMtSource(
            sourceText: String,
            targetLang: String,
            sourceLang: SpokenLanguage?
        ): String {
            return if (sourceLang == SpokenLanguage.DA) {
                val week = CalendarWeekTranslation.from(sourceText, targetLang, sourceLang)
                DanishMtPreNormalizer.normalizeForMt(week?.prepared ?: sourceText, targetLang)
            } else {
                sourceText
            }
        }
    }
}

/**
 * 双优先级协程互斥门（严格保留高/低优先级双队列语义，禁止替换为普通 FIFO Mutex，以保障提词插队优先级）：
 * - 修复授予与取消之间的竞态（DK-V3-02）：使用 tryResume + completeResume + onCancellation 回滚释放，避免 busy=true 永久泄漏。
 */
internal class PriorityEngineGate {
    private val lock = Any()
    private var busy = false
    private val highQueue = ArrayDeque<CancellableContinuation<Unit>>()
    private val normalQueue = ArrayDeque<CancellableContinuation<Unit>>()

    suspend fun <T> withGate(highPriority: Boolean, block: suspend () -> T): T {
        acquire(highPriority)
        return try {
            block()
        } finally {
            release()
        }
    }

    private suspend fun acquire(highPriority: Boolean) {
        currentCoroutineContext().ensureActive()
        val immediate = synchronized(lock) {
            if (!busy) {
                busy = true
                true
            } else {
                false
            }
        }
        if (immediate) return

        suspendCancellableCoroutine { cont ->
            var grantedImmediately = false
            synchronized(lock) {
                if (!busy) {
                    busy = true
                    grantedImmediately = true
                } else {
                    val queue = if (highPriority) highQueue else normalQueue
                    queue.addLast(cont)
                    cont.invokeOnCancellation {
                        synchronized(lock) {
                            queue.remove(cont)
                        }
                    }
                }
            }
            if (grantedImmediately) {
                if (!tryGrantContinuation(cont)) {
                    release()
                }
            }
        }
    }

    @OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    private fun tryGrantContinuation(cont: CancellableContinuation<Unit>): Boolean {
        val token = cont.tryResume(Unit, null) { _, _, _ ->
            release()
        } ?: return false
        cont.completeResume(token)
        return true
    }

    private fun release() {
        while (true) {
            val next = synchronized(lock) {
                var picked: CancellableContinuation<Unit>? = null
                while (highQueue.isNotEmpty() && picked == null) {
                    val c = highQueue.removeFirst()
                    if (c.isActive) picked = c
                }
                while (normalQueue.isNotEmpty() && picked == null) {
                    val c = normalQueue.removeFirst()
                    if (c.isActive) picked = c
                }
                if (picked == null) {
                    busy = false
                }
                picked
            }
            if (next == null) return
            if (tryGrantContinuation(next)) return
        }
    }
}
