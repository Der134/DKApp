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

object LlamaMtmdBridge {
    init {
        System.loadLibrary("llama_jni")
    }

    external fun nativeOcrInit(
        modelPath: String,
        mmprojPath: String,
        nCtx: Int,
        nThreads: Int,
        imageMaxTokens: Int
    ): Long

    external fun nativeOcrSetThreads(handle: Long, nThreads: Int)

    external fun nativeOcrRecognizeRgb(
        handle: Long,
        rgbBytes: ByteArray,
        width: Int,
        height: Int,
        maxPredictTokens: Int
    ): String?

    external fun nativeOcrRelease(handle: Long)
}

/**
 * 离线高精度视觉 OCR 引擎（Xiaomi-OCR-0 0.8B Q5_K_M + libmtmd 伴生 JNI）：
 * - 冷启动 0 MB 常驻：仅在空闲非录音态执行高精识图或体检时按需懒加载；
 * - 实时录音严格互斥：录音中拒绝加载 VLM，且开录瞬间主动 unload() 守护 P11 ASR 与 P8 1.8B 预算；
 * - 空闲 120s 自动卸载并支持 onTrimMemory / 全文翻译切换时主动立即释放 ~800 MB 原生堆。
 */
class XiaomiOcrEngine(
    private val modelFileProvider: () -> File?,
    private val mmprojFileProvider: () -> File?,
    private val isRecordingActiveProvider: () -> Boolean = { false },
    private val idleThreadsProvider: () -> Int = { 6 },
    private val idleUnloadMs: Long = 120_000L,
    private val maxIdleThreads: Int = 6,
    private val onBeforeLoadGuard: (suspend () -> Unit)? = null,
    private val isAllowedToRunExtraProvider: (EngineLease?) -> Boolean = { it == null }
) {
    private val mutex = Mutex()
    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var handle: Long = 0L

    @Volatile
    private var loadedModelPath: String? = null

    @Volatile
    private var loadedMmprojPath: String? = null

    private var idleUnloadJob: Job? = null

    fun isModelAvailable(): Boolean {
        val model = modelFileProvider()?.takeIf { it.isFile && it.length() > 1024L }
        val mmproj = mmprojFileProvider()?.takeIf { it.isFile && it.length() > 1024L }
        return model != null && mmproj != null
    }

    fun isLoaded(): Boolean = handle != 0L

    fun isAllowedToRunVlm(benchmarkLease: EngineLease? = null): Boolean =
        !isRecordingActiveProvider() && isAllowedToRunExtraProvider(benchmarkLease)

    /**
     * 确保视觉模型与 mmproj 就绪；已加载返回 0.0，缺失/录音拒载/失败返回 -1.0。
     */
    suspend fun ensureLoaded(benchmarkLease: EngineLease? = null): Double = withContext(Dispatchers.Default) {
        if (!isAllowedToRunVlm(benchmarkLease)) {
            return@withContext -1.0
        }
        if (handle == 0L) {
            onBeforeLoadGuard?.invoke()
        }
        mutex.withLock {
            if (!isAllowedToRunVlm(benchmarkLease)) {
                return@withLock -1.0
            }
            val model = modelFileProvider()?.takeIf { it.isFile && it.length() > 1024L }
                ?: return@withLock -1.0
            val mmproj = mmprojFileProvider()?.takeIf { it.isFile && it.length() > 1024L }
                ?: return@withLock -1.0
            val threads = idleThreadsProvider().coerceIn(2, maxIdleThreads.coerceIn(2, 8))
            if (handle != 0L && loadedModelPath == model.absolutePath && loadedMmprojPath == mmproj.absolutePath) {
                LlamaMtmdBridge.nativeOcrSetThreads(handle, threads)
                scheduleIdleUnloadLocked()
                return@withLock 0.0
            }
            if (handle != 0L) {
                LlamaMtmdBridge.nativeOcrRelease(handle)
                handle = 0L
                loadedModelPath = null
                loadedMmprojPath = null
            }
            val t0 = System.nanoTime()
            val newHandle = LlamaMtmdBridge.nativeOcrInit(
                modelPath = model.absolutePath,
                mmprojPath = mmproj.absolutePath,
                nCtx = DEFAULT_N_CTX,
                nThreads = threads,
                imageMaxTokens = DEFAULT_IMAGE_MAX_TOKENS
            )
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            if (newHandle == 0L) {
                return@withLock -1.0
            }
            handle = newHandle
            loadedModelPath = model.absolutePath
            loadedMmprojPath = mmproj.absolutePath
            scheduleIdleUnloadLocked()
            elapsedMs
        }
    }

    suspend fun recognizeRgb(
        rgbBytes: ByteArray,
        width: Int,
        height: Int,
        maxPredictTokens: Int = DEFAULT_FULL_MAX_TOKENS,
        benchmarkLease: EngineLease? = null
    ): String? = withContext(Dispatchers.Default) {
        if (!isAllowedToRunVlm(benchmarkLease)) {
            return@withContext null
        }
        if (width <= 0 || height <= 0 || rgbBytes.size.toLong() != width.toLong() * height.toLong() * 3L) {
            return@withContext null
        }
        if (handle == 0L) {
            onBeforeLoadGuard?.invoke()
        }
        mutex.withLock {
            if (!isAllowedToRunVlm(benchmarkLease)) {
                return@withLock null
            }
            val model = modelFileProvider()?.takeIf { it.isFile && it.length() > 1024L }
                ?: return@withLock null
            val mmproj = mmprojFileProvider()?.takeIf { it.isFile && it.length() > 1024L }
                ?: return@withLock null
            val threads = idleThreadsProvider().coerceIn(2, maxIdleThreads.coerceIn(2, 8))
            if (handle == 0L || loadedModelPath != model.absolutePath || loadedMmprojPath != mmproj.absolutePath) {
                if (handle != 0L) {
                    LlamaMtmdBridge.nativeOcrRelease(handle)
                    handle = 0L
                    loadedModelPath = null
                    loadedMmprojPath = null
                }
                val newHandle = LlamaMtmdBridge.nativeOcrInit(
                    modelPath = model.absolutePath,
                    mmprojPath = mmproj.absolutePath,
                    nCtx = DEFAULT_N_CTX,
                    nThreads = threads,
                    imageMaxTokens = DEFAULT_IMAGE_MAX_TOKENS
                )
                if (newHandle == 0L) {
                    return@withLock null
                }
                handle = newHandle
                loadedModelPath = model.absolutePath
                loadedMmprojPath = mmproj.absolutePath
            } else {
                LlamaMtmdBridge.nativeOcrSetThreads(handle, threads)
            }
            val raw = LlamaMtmdBridge.nativeOcrRecognizeRgb(
                handle = handle,
                rgbBytes = rgbBytes,
                width = width,
                height = height,
                maxPredictTokens = maxPredictTokens.coerceIn(32, 1024)
            )
            scheduleIdleUnloadLocked()
            raw?.let { cleanVlmOcrText(it) }
        }
    }

    suspend fun unload() = withContext(Dispatchers.Default) {
        mutex.withLock {
            idleUnloadJob?.cancel()
            idleUnloadJob = null
            if (handle != 0L) {
                LlamaMtmdBridge.nativeOcrRelease(handle)
                handle = 0L
                loadedModelPath = null
                loadedMmprojPath = null
            }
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
        const val DEFAULT_N_CTX = 3072
        const val DEFAULT_IMAGE_MAX_TOKENS = 1024
        const val DEFAULT_FULL_MAX_TOKENS = 896
        const val DEFAULT_ROI_MAX_TOKENS = 192

        private val THINK_BLOCK_REGEX = Regex("""<think>[\s\S]*?</think>""", RegexOption.IGNORE_CASE)
        private val DANISH_HYPHEN_WRAP_REGEX = Regex("""([a-zæøåA-ZÆØÅ])-\s*\n\s*([a-zæøåA-ZÆØÅ])""")
        private val OTSL_LOOP_TAIL_REGEX = Regex(
            """(?:>?\s*(?:</?(?:fcel|ecel|lcel|ucel|xcel|ched|rhed|srow|otsl)>|<nl>|><)){4,}(?:\s*<[^>]*>|\s*<[a-z]{0,6}|\s*>)?\s*$""",
            RegexOption.IGNORE_CASE
        )
        private val OTSL_CELL_TAG_REGEX = Regex(
            """</?(?:fcel|ecel|lcel|ucel|xcel|ched|rhed|srow|otsl)>""",
            RegexOption.IGNORE_CASE
        )
        private val OTSL_NL_REGEX = Regex("""<nl>""", RegexOption.IGNORE_CASE)
        private val OTSL_GLUED_GT_BEFORE_LT_NUM_REGEX = Regex("""(?<=[A-Za-zÆØÅæøå])>(?=<\s*\d)""")
        private val OTSL_STRAY_GTLT_REGEX = Regex("""><(?!\s*\d)""")
        private val MULTI_HSPACE_REGEX = Regex("""[ \t]{2,}""")

        /**
         * 与 C++ llama_mtmd_jni.cpp 对齐的纯逻辑 N-gram 连续复读检测与尾部截断长度计算：
         * - 仅在单 token 连复 >= maxSingleRepeat 或连续 minRepeats 组完整 w-gram (w in minN..maxN) 完全相等时截断回滚；
         * - 返回裁剪后的有效 token 长度（若未触发复读则返回原 tokens.size）。
         */
        fun trimRepetitiveNgramTail(
            tokens: IntArray,
            minN: Int = 4,
            maxN: Int = 24,
            minRepeats: Int = 6,
            maxSingleRepeat: Int = 16
        ): Int {
            val total = tokens.size
            if (total >= maxSingleRepeat && maxSingleRepeat >= 2) {
                val last = tokens[total - 1]
                var allSame = true
                for (i in (total - maxSingleRepeat) until total) {
                    if (tokens[i] != last) {
                        allSame = false
                        break
                    }
                }
                if (allSame) {
                    return total - (maxSingleRepeat - 1)
                }
            }
            if (minRepeats < 2 || minN < 1) return total
            val upperW = minOf(maxN, total / minRepeats)
            for (w in minN..upperW) {
                val base = total - w * minRepeats
                var allEqual = true
                var r = 1
                while (r < minRepeats && allEqual) {
                    for (k in 0 until w) {
                        if (tokens[base + k] != tokens[base + r * w + k]) {
                            allEqual = false
                            break
                        }
                    }
                    r++
                }
                if (allEqual) {
                    return total - w * (minRepeats - 1)
                }
            }
            return total
        }

        /**
         * 与 C++ `llama_mtmd_jni.cpp` `detect_long_period_loop_trim` 1:1 对齐的长周期行循环检测
         * （端侧最多触发 2 次 `seq_rm` + `logit_bias` 定向逃逸，超出后回退尾部截断）：
         * - 检测周期 25..160 token、连续重复 >= 3 次、且单周期内含字母 token >= 2 的整行循环；
         * - 仅在连续块逐 token 完全相等时触发，确保价格表/营养表等数字逐行变化文档 0 误伤。
         */
        fun detectLongPeriodLoopTrim(
            tokens: IntArray,
            alphaFlags: BooleanArray,
            minW: Int = 25,
            maxW: Int = 160,
            minRepeats: Int = 3,
            minAlphaTokens: Int = 2
        ): Int {
            val total = tokens.size
            if (alphaFlags.size != total || minRepeats < 2 || minW < 1) return 0
            val upper = minOf(maxW, total / minRepeats)
            for (w in minW..upper) {
                val base = total - w * minRepeats
                var allEqual = true
                var r = 1
                while (r < minRepeats && allEqual) {
                    for (k in 0 until w) {
                        if (tokens[base + k] != tokens[base + r * w + k]) {
                            allEqual = false
                            break
                        }
                    }
                    r++
                }
                if (!allEqual) continue
                var alphaCnt = 0
                for (k in 0 until w) {
                    if (alphaFlags[base + k]) {
                        alphaCnt++
                        if (alphaCnt >= minAlphaTokens) break
                    }
                }
                if (alphaCnt >= minAlphaTokens) {
                    return w * (minRepeats - 1)
                }
            }
            return 0
        }

        /**
         * 与 C++ `llama_mtmd_jni.cpp` 逃逸裁剪点对齐（端侧最多 2 次逃逸）。
         */
        fun computeLoopEscapeCut(total: Int, trim: Int): Int = total - trim

        fun stripOtslArtifacts(text: String): String {
            if (text.isEmpty()) return ""
            var s = OTSL_LOOP_TAIL_REGEX.replace(text, "")
            s = OTSL_NL_REGEX.replace(s, "\n")
            s = OTSL_CELL_TAG_REGEX.replace(s, " ")
            s = OTSL_GLUED_GT_BEFORE_LT_NUM_REGEX.replace(s, " ")
            s = OTSL_STRAY_GTLT_REGEX.replace(s, " ")
            return s.lines()
                .map { MULTI_HSPACE_REGEX.replace(it, " ").trim() }
                .dropWhile { it.isEmpty() }
                .dropLastWhile { it.isEmpty() }
                .joinToString("\n")
        }

        fun cleanVlmOcrText(raw: String): String {
            if (raw.isEmpty()) return ""
            var s = raw.replace("\r\n", "\n").replace('\r', '\n')
            s = THINK_BLOCK_REGEX.replace(s, "")
            val openThink = s.indexOf("<think>", ignoreCase = true)
            if (openThink >= 0) {
                s = s.substring(0, openThink)
            }
            s = s.replace("</think>", "", ignoreCase = true)
            s = DANISH_HYPHEN_WRAP_REGEX.replace(s) { m -> "${m.groupValues[1]}${m.groupValues[2]}" }
            return stripOtslArtifacts(s)
        }
    }
}
