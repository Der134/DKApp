package com.dkapp.mt

import com.dkapp.nlp.DanishMtPreNormalizer
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

internal interface NativeLlamaBridge {
    fun nativeInit(modelPath: String, nCtx: Int, nThreads: Int): Long
    fun nativeSetThreads(handle: Long, nThreads: Int)
    fun nativeWarmupPrefix(handle: Long, prefix: String): Double
    fun nativeTranslate(
        handle: Long,
        promptOrSuffix: String,
        usePrefixCache: Boolean,
        maxTokens: Int,
        sink: TranslateSink
    )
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
    external override fun nativeWarmupPrefix(handle: Long, prefix: String): Double
    external override fun nativeTranslate(
        handle: Long,
        promptOrSuffix: String,
        usePrefixCache: Boolean,
        maxTokens: Int,
        sink: TranslateSink
    )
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
    val injectedGlossaryTerms: Int = 0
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
    private var currentThreads: Int = 4
    @Volatile
    private var warmedPrefix: String? = null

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
            if (handle != 0L && loadedPath == modelFile.absolutePath) {
                if (currentThreads != threads) {
                    bridge.nativeSetThreads(handle, threads)
                    currentThreads = threads
                }
                return@withContext 0.0
            }

            val t0 = System.nanoTime()
            if (handle != 0L) {
                bridge.nativeRelease(handle)
                handle = 0L
            }
            loadedPath = null
            warmedPrefix = null

            val h = bridge.nativeInit(modelFile.absolutePath, nCtx, threads)
            check(h != 0L) { "Hy-MT3 GGUF 初始化失败: ${modelFile.name}" }
            handle = h
            loadedPath = modelFile.absolutePath
            currentThreads = threads
            (System.nanoTime() - t0) / 1_000_000.0
        }
    }

    suspend fun setThreads(nThreads: Int) = gate.withGate(highPriority = true) {
        withContext(dispatcher) {
            val threads = nThreads.coerceIn(1, 8)
            currentThreads = threads
            if (handle != 0L) {
                bridge.nativeSetThreads(handle, threads)
            }
        }
    }

    /**
     * 预热 Hy-MT3 静态翻译前缀（术语改为逐句命中后动态注入，静态前缀不再包含术语）。
     */
    suspend fun warmupPrefix(
        targetLang: String = HyMt3PromptBuilder.TARGET_CHINESE,
        @Suppress("UNUSED_PARAMETER") glossary: List<MtGlossaryPair> = emptyList()
    ): Double = gate.withGate(highPriority = true) {
        withContext(dispatcher) {
            check(handle != 0L) { "Hy-MT3 引擎尚未加载" }
            val prefix = HyMt3PromptBuilder.buildStaticPrefix(targetLang, emptyList())
            val ms = bridge.nativeWarmupPrefix(handle, prefix)
            check(ms >= 0.0) { "KV 前缀预热失败 (code=$ms)" }
            warmedPrefix = prefix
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
        onTokenStream: ((String) -> Unit)? = null
    ): MtTranslationResult = gate.withGate(highPriority = priorityHigh) {
        withContext(dispatcher) {
            check(handle != 0L) { "Hy-MT3 引擎尚未加载" }
            val cleanSource = sourceText.trim()
            if (cleanSource.isEmpty()) {
                return@withContext MtTranslationResult("", 0, 0, 0.0, 0.0, 0.0, 0.0, false)
            }

            // 仅明确源语种为丹麦语（DA）时才启用丹麦语词形归一、外名反查与 MT 预归一化（D04）
            val isDanishSource = (sourceLang == SpokenLanguage.DA)
            val effective = GlossaryHitFilter.select(
                source = cleanSource,
                glossary = glossary,
                targetLang = targetLang,
                resolver = if (isDanishSource) glossaryLemmaResolver else null,
                exonymLookup = if (isDanishSource) exonymLookup else null
            )
            val wantCache = usePrefixCache && effective.isEmpty()
            val expectedPrefix = HyMt3PromptBuilder.buildStaticPrefix(targetLang, effective)
            if (wantCache && warmedPrefix != expectedPrefix) {
                val ms = bridge.nativeWarmupPrefix(handle, expectedPrefix)
                warmedPrefix = if (ms >= 0.0) expectedPrefix else null
            }

            val applyPrefixCache = wantCache && (warmedPrefix == expectedPrefix)
            val mtSource = if (isDanishSource) {
                DanishMtPreNormalizer.normalizeForMt(cleanSource, targetLang)
            } else {
                cleanSource
            }
            val inputToNative = if (applyPrefixCache) {
                mtSource
            } else {
                expectedPrefix + mtSource
            }

            var result: MtTranslationResult? = null
            var nativeErr: String? = null
            var succeeded = false

            try {
                bridge.nativeTranslate(
                    handle = handle,
                    promptOrSuffix = inputToNative,
                    usePrefixCache = applyPrefixCache,
                    maxTokens = maxTokens,
                    sink = object : TranslateSink {
                        override fun onToken(piece: String) {
                            onTokenStream?.invoke(piece)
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
                                    usedPrefixCache = applyPrefixCache,
                                    injectedGlossaryTerms = effective.size
                                )
                            }
                        }
                    }
                )
                succeeded = (nativeErr == null && result != null)
            } finally {
                // 仅当成功复用有效前缀时保留 warmedPrefix；未复用、原生报错、回调抛错或取消一律清空（DK-V3-03/04）
                if (!applyPrefixCache || !succeeded) {
                    warmedPrefix = null
                }
            }

            if (nativeErr != null) {
                error("Hy-MT3 推理异常: $nativeErr")
            }
            requireNotNull(result) { "Hy-MT3 未返回推理结果" }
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
    ): MtTranslationResult = gate.withGate(highPriority = priorityHigh) {
        withContext(dispatcher) {
            check(handle != 0L) { "Hy-MT3 引擎尚未加载" }
            val cleanPrompt = fullPrompt.trim()
            if (cleanPrompt.isEmpty()) {
                return@withContext MtTranslationResult("", 0, 0, 0.0, 0.0, 0.0, 0.0, false)
            }

            var result: MtTranslationResult? = null
            var nativeErr: String? = null

            try {
                bridge.nativeTranslate(
                    handle = handle,
                    promptOrSuffix = cleanPrompt,
                    usePrefixCache = false,
                    maxTokens = maxTokens,
                    sink = object : TranslateSink {
                        override fun onToken(piece: String) {
                            onTokenStream?.invoke(piece)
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
            requireNotNull(result) { "Hy-MT3 未返回推理结果" }
        }
    }

    private fun cleanOutput(raw: String): String {
        return raw
            .replace("<｜hy_place▁holder▁no▁2｜>", "")
            .replace("<｜hy_Assistant｜>", "")
            .replace("<|eos|>", "")
            .replace("<|extra_0|>", "")
            .replace("<|startoftext|>", "")
            .trim()
    }

    suspend fun release() = gate.withGate(highPriority = true) {
        withContext(dispatcher) {
            if (handle != 0L) {
                bridge.nativeRelease(handle)
                handle = 0L
            }
            loadedPath = null
            warmedPrefix = null
        }
    }

    suspend fun trimNativeMemory() = gate.withGate(highPriority = true) {
        withContext(dispatcher) {
            bridge.nativeTrimMemory()
        }
    }

    companion object {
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
                DanishMtPreNormalizer.normalizeForMt(sourceText, targetLang)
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
