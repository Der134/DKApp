package com.dkapp.mt

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import kotlin.math.roundToInt
import kotlin.math.sqrt

object LlamaEmbedBridge {
    init {
        System.loadLibrary("llama_jni")
    }

    external fun nativeEmbedInit(modelPath: String, nCtx: Int, nThreads: Int): Long
    external fun nativeEmbedSetThreads(handle: Long, nThreads: Int)
    external fun nativeEmbedEncode(handle: Long, text: String, targetDim: Int): FloatArray?
    external fun nativeEmbedRelease(handle: Long)
}

/**
 * 离线多语语义向量引擎（EmbeddingGemma 2 270M Q8_0 + 256d MRL 截断归一化）：
 * - 冷启动零常驻：绝不随 App 启动加载；仅在首次概念搜词 / 历史语义索引或体检时按需懒加载；
 * - 实时录音保护：录音进行中自动切至 2 核避免抢占 P11 ASR 与 P8 MT 大核，空闲默认 4 核；
 * - 空闲 180s 自动卸载释放 ~315MB 原生堆，且支持 onTrimMemory / 7B 精校前主动立即卸载。
 */
class GemmaEmbeddingEngine(
    private val modelFileProvider: () -> File?,
    private val isRecordingActiveProvider: () -> Boolean = { false },
    private val idleThreadsProvider: () -> Int = { 4 },
    private val idleUnloadMs: Long = 180_000L,
    private val maxIdleThreads: Int = 6,
    private val onBeforeLoadGuard: (suspend () -> Unit)? = null,
    private val isAllowedToRunProvider: (EngineLease?) -> Boolean = { it == null }
) {
    private val mutex = Mutex()
    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var handle: Long = 0L

    @Volatile
    private var loadedPath: String? = null

    @Volatile
    private var cachedIdentityPath: String? = null

    @Volatile
    private var cachedIdentityLen: Long = -1L

    @Volatile
    private var cachedIdentityValue: String = "unloaded"

    private var idleUnloadJob: Job? = null

    fun isModelAvailable(): Boolean = modelFileProvider()?.let { it.isFile && it.length() > 1024L } == true

    fun isLoaded(): Boolean = handle != 0L

    fun currentModelIdentity(): String {
        val file = modelFileProvider()?.takeIf { it.isFile && it.length() > 1024L } ?: return "unloaded"
        val len = file.length()
        val path = file.absolutePath
        if (cachedIdentityPath == path && cachedIdentityLen == len) {
            return cachedIdentityValue
        }
        val prefix16 = runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buf = ByteArray(1024 * 1024)
                var read = fis.read(buf)
                while (read != -1) {
                    md.update(buf, 0, read)
                    read = fis.read(buf)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }.take(16)
        }.getOrDefault("err")
        val id = "${file.name}|$len|$prefix16"
        cachedIdentityPath = path
        cachedIdentityLen = len
        cachedIdentityValue = id
        return id
    }

    /**
     * 确保模型已加载；返回本次加载耗时（ms），若已加载返回 0.0，文件缺失或加载失败返回 -1.0。
     */
    suspend fun ensureLoaded(benchmarkLease: EngineLease? = null): Double = withContext(Dispatchers.Default) {
        if (!isAllowedToRunProvider(benchmarkLease)) return@withContext -1.0
        if (handle == 0L) {
            onBeforeLoadGuard?.invoke()
        }
        mutex.withLock {
            if (!isAllowedToRunProvider(benchmarkLease)) return@withLock -1.0
            val file = modelFileProvider()?.takeIf { it.isFile && it.length() > 1024L }
                ?: return@withLock -1.0
            if (handle != 0L && loadedPath == file.absolutePath) {
                scheduleIdleUnloadLocked()
                return@withLock 0.0
            }
            if (handle != 0L) {
                LlamaEmbedBridge.nativeEmbedRelease(handle)
                handle = 0L
                loadedPath = null
            }
            val threads = resolveActiveThreads()
            val t0 = System.nanoTime()
            val newHandle = LlamaEmbedBridge.nativeEmbedInit(file.absolutePath, DEFAULT_N_CTX, threads)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            if (newHandle == 0L) {
                return@withLock -1.0
            }
            handle = newHandle
            loadedPath = file.absolutePath
            scheduleIdleUnloadLocked()
            elapsedMs
        }
    }

    suspend fun embedQuery(
        rawQuery: String,
        dim: Int = DEFAULT_DIM,
        benchmarkLease: EngineLease? = null
    ): FloatArray? {
        val clean = rawQuery.trim()
        if (clean.isEmpty()) return null
        return encodePrompt(formatQueryPrompt(clean), dim, benchmarkLease)
    }

    suspend fun embedDocument(title: String, text: String, dim: Int = DEFAULT_DIM): FloatArray? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        return encodePrompt(formatDocumentPrompt(title, clean), dim, null)
    }

    private suspend fun encodePrompt(
        prompt: String,
        dim: Int,
        benchmarkLease: EngineLease? = null
    ): FloatArray? = withContext(Dispatchers.Default) {
        if (!isAllowedToRunProvider(benchmarkLease)) return@withContext null
        if (handle == 0L) {
            onBeforeLoadGuard?.invoke()
        }
        mutex.withLock {
            if (!isAllowedToRunProvider(benchmarkLease)) return@withLock null
            val file = modelFileProvider()?.takeIf { it.isFile && it.length() > 1024L }
                ?: return@withLock null
            val threads = resolveActiveThreads()
            if (handle == 0L || loadedPath != file.absolutePath) {
                if (handle != 0L) {
                    LlamaEmbedBridge.nativeEmbedRelease(handle)
                    handle = 0L
                    loadedPath = null
                }
                val newHandle = LlamaEmbedBridge.nativeEmbedInit(file.absolutePath, DEFAULT_N_CTX, threads)
                if (newHandle == 0L) {
                    return@withLock null
                }
                handle = newHandle
                loadedPath = file.absolutePath
            } else {
                LlamaEmbedBridge.nativeEmbedSetThreads(handle, threads)
            }
            val out = LlamaEmbedBridge.nativeEmbedEncode(handle, prompt, dim)
            scheduleIdleUnloadLocked()
            out
        }
    }

    suspend fun unload() = withContext(Dispatchers.Default) {
        mutex.withLock {
            idleUnloadJob?.cancel()
            idleUnloadJob = null
            if (handle != 0L) {
                LlamaEmbedBridge.nativeEmbedRelease(handle)
                handle = 0L
                loadedPath = null
            }
        }
    }

    private fun resolveActiveThreads(): Int {
        return if (isRecordingActiveProvider()) {
            2
        } else {
            idleThreadsProvider().coerceIn(2, maxIdleThreads.coerceIn(2, 8))
        }
    }

    private fun scheduleIdleUnloadLocked() {
        idleUnloadJob?.cancel()
        if (idleUnloadMs <= 0L) return
        idleUnloadJob = timerScope.launch {
            delay(idleUnloadMs)
            unload()
        }
    }

    companion object {
        const val DEFAULT_N_CTX = 512
        const val DEFAULT_DIM = 256

        fun formatQueryPrompt(rawQuery: String): String =
            "task: search result | query: ${rawQuery.trim()}"

        fun formatDocumentPrompt(title: String, text: String): String =
            "title: ${title.trim().ifEmpty { "none" }} | text: ${text.trim()}"

        fun quantizeUnitVecToInt8(vec: FloatArray): ByteArray {
            val out = ByteArray(vec.size)
            for (i in vec.indices) {
                val q = (vec[i] * 127.0f).coerceIn(-127.0f, 127.0f).roundToInt()
                out[i] = q.toByte()
            }
            return out
        }

        fun cosineInt8(a: ByteArray, b: ByteArray): Float {
            if (a.size != b.size || a.isEmpty()) return 0f
            var dot = 0
            var na = 0
            var nb = 0
            for (i in a.indices) {
                val va = a[i].toInt()
                val vb = b[i].toInt()
                dot += va * vb
                na += va * va
                nb += vb * vb
            }
            if (na == 0 || nb == 0) return 0f
            return (dot.toDouble() / (sqrt(na.toDouble()) * sqrt(nb.toDouble()))).toFloat()
        }
    }
}
