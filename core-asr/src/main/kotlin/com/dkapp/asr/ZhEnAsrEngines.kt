package com.dkapp.asr

import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import java.io.File

data class StreamingAsrStep(
    val fixedText: String,
    val provisionalSuffix: String,
    val fullText: String,
    val isEndpoint: Boolean,
    val stepMs: Double
)

object ZhEnStreamFormatter {

    private val trailingPunctuations = setOf('，', '。', '！', '？', '；', '：', ',', '.', '!', '?', ';', ':')
    private val senseVoiceTagRegex = Regex("<\\|[^|>]+\\|>")

    /**
     * 将实时流式文本拆分为「纯白稳定前缀」与「半透明灰字未定稿尾字」：
     * - 终稿或以标点结尾时全量固化为白字；
     * - 流式进行中保留末尾最多 [holdbackChars] 个字符（或未完英文单词）作为灰字后缀，避免画面跳变。
     */
    fun splitStableAndProvisional(
        text: String,
        isFinal: Boolean,
        holdbackChars: Int = 2
    ): Pair<String, String> {
        val clean = text.trim()
        if (clean.isEmpty()) return "" to ""
        if (isFinal || clean.last() in trailingPunctuations || clean.length <= holdbackChars) {
            return if (isFinal || clean.last() in trailingPunctuations) {
                clean to ""
            } else {
                "" to clean
            }
        }
        var splitIdx = (clean.length - holdbackChars).coerceAtLeast(0)
        // 若切分点恰好落在拉丁/英文单词中间，回退到该单词起始边界，避免把半个英文词拆成白+灰（CJK 可单字切分）
        fun isLatinLetter(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '\u00C0'..'\u024F'
        if (splitIdx > 0 && isLatinLetter(clean[splitIdx]) && isLatinLetter(clean[splitIdx - 1])) {
            while (splitIdx > 0 && isLatinLetter(clean[splitIdx - 1])) {
                splitIdx--
            }
        }
        return clean.substring(0, splitIdx) to clean.substring(splitIdx)
    }

    fun cleanSenseVoiceText(raw: String): String {
        return raw.replace(senseVoiceTagRegex, "").replace(Regex("\\s+"), " ").trim()
    }
}

/**
 * 中英双语真流式引擎（sherpa-onnx X-ASR 480ms Streaming Zipformer-Transducer INT8）。
 * 独立单并发调度器，支持逐块吐出「白字稳定前缀 + 灰字尾字」。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class XAsrStreamingEngine {
    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private var recognizer: OnlineRecognizer? = null
    private var activeStream: OnlineStream? = null
    private var loadedModelDir: String? = null
    private var loadedThreads: Int = -1
    private var lastCommittedSegments: String = ""

    data class ModelFiles(
        val encoder: File,
        val decoder: File,
        val joiner: File,
        val tokens: File
    )

    companion object {
        fun resolveModelFiles(modelDir: File): ModelFiles? {
            if (!modelDir.exists() || !modelDir.isDirectory) return null
            val files = modelDir.listFiles()?.toList().orEmpty()
            fun pick(prefix: String): File? {
                val candidates = files.filter {
                    it.isFile &&
                        it.length() > 0L &&
                        it.name.startsWith(prefix, ignoreCase = true) &&
                        it.name.endsWith(".onnx", ignoreCase = true)
                }
                return candidates.firstOrNull { it.name.contains(".int8.onnx", ignoreCase = true) }
                    ?: candidates.firstOrNull()
            }

            val enc = pick("encoder")
            val dec = pick("decoder")
            val jn = pick("joiner")
            val tok = files.firstOrNull { it.isFile && it.name == "tokens.txt" && it.length() > 0L }

            return if (enc != null && dec != null && jn != null && tok != null) {
                ModelFiles(enc, dec, jn, tok)
            } else null
        }
    }

    fun isLoaded(): Boolean = recognizer != null

    suspend fun load(modelDir: File, numThreads: Int = 4): Double = withContext(dispatcher) {
        val threads = numThreads.coerceIn(1, 6)
        if (recognizer != null && loadedModelDir == modelDir.absolutePath && loadedThreads == threads) {
            return@withContext 0.0
        }
        val mf = requireNotNull(resolveModelFiles(modelDir)) {
            "X-ASR 中英流式模型不完整（需 encoder/decoder/joiner .onnx 与 tokens.txt）: ${modelDir.absolutePath}"
        }

        val t0 = System.nanoTime()
        activeStream?.release()
        activeStream = null
        recognizer?.release()
        recognizer = null

        val config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(
                sampleRate = 16_000,
                featureDim = 80,
                dither = 0.0f
            ),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = mf.encoder.absolutePath,
                    decoder = mf.decoder.absolutePath,
                    joiner = mf.joiner.absolutePath
                ),
                tokens = mf.tokens.absolutePath,
                numThreads = threads,
                debug = false,
                provider = "cpu",
                modelType = ""
            ),
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 2.4f, 0.0f),
                rule2 = EndpointRule(true, 1.0f, 0.0f),
                rule3 = EndpointRule(false, 0.0f, 15.0f)
            ),
            enableEndpoint = true,
            decodingMethod = "greedy_search"
        )
        recognizer = OnlineRecognizer(null, config)
        loadedModelDir = modelDir.absolutePath
        loadedThreads = threads
        (System.nanoTime() - t0) / 1_000_000.0
    }

    suspend fun startStream() = withContext(dispatcher) {
        val rec = requireNotNull(recognizer) { "X-ASR 引擎尚未加载" }
        activeStream?.release()
        activeStream = rec.createStream()
        lastCommittedSegments = ""
    }

    suspend fun feedChunk(
        samples: FloatArray,
        sampleRate: Int = 16_000
    ): StreamingAsrStep = withContext(dispatcher) {
        val rec = requireNotNull(recognizer) { "X-ASR 引擎尚未加载" }
        val stream = activeStream ?: rec.createStream().also { activeStream = it }

        val t0 = System.nanoTime()
        if (samples.isNotEmpty()) {
            stream.acceptWaveform(samples, sampleRate)
        }
        while (rec.isReady(stream)) {
            rec.decode(stream)
        }
        val currentText = rec.getResult(stream).text.trim()
        val isEp = rec.isEndpoint(stream)
        val combined = mergeCommittedAndCurrent(lastCommittedSegments, currentText)
        if (isEp) {
            if (currentText.isNotEmpty()) {
                lastCommittedSegments = combined
            }
            rec.reset(stream)
        }
        val (fixed, suffix) = ZhEnStreamFormatter.splitStableAndProvisional(
            text = combined,
            isFinal = isEp
        )
        val stepMs = (System.nanoTime() - t0) / 1_000_000.0
        StreamingAsrStep(
            fixedText = fixed,
            provisionalSuffix = suffix,
            fullText = combined,
            isEndpoint = isEp,
            stepMs = stepMs
        )
    }

    suspend fun finishStream(sampleRate: Int = 16_000): StreamingAsrStep = withContext(dispatcher) {
        val rec = requireNotNull(recognizer) { "X-ASR 引擎尚未加载" }
        val stream = activeStream ?: return@withContext StreamingAsrStep("", "", "", true, 0.0)
        val t0 = System.nanoTime()
        // 末尾补 0.5 秒零填充并调用 inputFinished() 刷新尾部状态，确保尾字完整输出
        stream.acceptWaveform(FloatArray(sampleRate / 2), sampleRate)
        stream.inputFinished()
        while (rec.isReady(stream)) {
            rec.decode(stream)
        }
        val tailText = rec.getResult(stream).text.trim()
        val full = mergeCommittedAndCurrent(lastCommittedSegments, tailText)
        stream.release()
        activeStream = null
        lastCommittedSegments = ""
        val stepMs = (System.nanoTime() - t0) / 1_000_000.0
        StreamingAsrStep(
            fixedText = full,
            provisionalSuffix = "",
            fullText = full,
            isEndpoint = true,
            stepMs = stepMs
        )
    }

    suspend fun resetStream() = withContext(dispatcher) {
        activeStream?.release()
        activeStream = null
        lastCommittedSegments = ""
    }

    /**
     * 使用独立临时流整段解码单个语音分片（不干扰 live `activeStream` 预览状态）。
     */
    suspend fun decodeUtterance(
        samples: FloatArray,
        sampleRate: Int = 16_000
    ): AsrDecodeResult = withContext(dispatcher) {
        val rec = requireNotNull(recognizer) { "X-ASR 引擎尚未加载" }
        val t0 = System.nanoTime()
        val stream = rec.createStream()
        try {
            if (samples.isNotEmpty()) {
                stream.acceptWaveform(samples, sampleRate)
            }
            stream.acceptWaveform(FloatArray(sampleRate / 2), sampleRate)
            stream.inputFinished()
            while (rec.isReady(stream)) {
                rec.decode(stream)
            }
            val res = rec.getResult(stream)
            val text = res.text.trim()
            val decodeMs = (System.nanoTime() - t0) / 1_000_000.0
            val audioMs = (samples.size * 1000L) / sampleRate.coerceAtLeast(1)
            val rtf = if (audioMs > 0L) decodeMs / audioMs.toDouble() else 0.0
            AsrDecodeResult(
                text = text,
                tokens = res.tokens.toList(),
                audioDurationMs = audioMs,
                decodeMs = decodeMs,
                rtf = rtf,
                estimatedConfidence = if (text.isBlank()) 0.1f else 0.88f
            )
        } finally {
            stream.release()
        }
    }

    suspend fun release() = withContext(dispatcher) {
        activeStream?.release()
        activeStream = null
        recognizer?.release()
        recognizer = null
        loadedModelDir = null
        loadedThreads = -1
        lastCommittedSegments = ""
    }

    private fun mergeCommittedAndCurrent(committed: String, current: String): String {
        if (committed.isBlank()) return current
        if (current.isBlank()) return committed
        val needSpace = committed.last().isAsciiLetterOrDigit() && current.first().isAsciiLetterOrDigit()
        return if (needSpace) "$committed $current" else "$committed$current"
    }

    private fun Char.isAsciiLetterOrDigit(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'
}

/**
 * 中英多语高精离线引擎（sherpa-onnx SenseVoice INT8），供与 X-ASR 对比或分片路由使用。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SenseVoiceAsrEngine {
    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private var recognizer: OfflineRecognizer? = null
    private var loadedModelDir: String? = null
    private var loadedLanguage: String = "auto"
    private var loadedThreads: Int = -1

    data class ModelFiles(
        val model: File,
        val tokens: File
    )

    companion object {
        fun resolveModelFiles(modelDir: File): ModelFiles? {
            if (!modelDir.exists() || !modelDir.isDirectory) return null
            val files = modelDir.listFiles()?.toList().orEmpty()
            val model = files.firstOrNull { it.isFile && it.name == "model.int8.onnx" && it.length() > 0L }
                ?: files.firstOrNull { it.isFile && it.name == "model.onnx" && it.length() > 0L }
                ?: files.firstOrNull { it.isFile && it.name.endsWith(".onnx", ignoreCase = true) && it.length() > 0L }
            val tokens = files.firstOrNull { it.isFile && it.name == "tokens.txt" && it.length() > 0L }
            return if (model != null && tokens != null) ModelFiles(model, tokens) else null
        }
    }

    fun isLoaded(): Boolean = recognizer != null

    suspend fun load(
        modelDir: File,
        language: String = "auto",
        numThreads: Int = 4
    ): Double = withContext(dispatcher) {
        val threads = numThreads.coerceIn(1, 6)
        if (recognizer != null &&
            loadedModelDir == modelDir.absolutePath &&
            loadedLanguage == language &&
            loadedThreads == threads
        ) {
            return@withContext 0.0
        }
        val mf = requireNotNull(resolveModelFiles(modelDir)) {
            "SenseVoice 模型文件不完整（需 model.int8.onnx 与 tokens.txt）: ${modelDir.absolutePath}"
        }

        val t0 = System.nanoTime()
        recognizer?.release()
        recognizer = null

        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(
                sampleRate = 16_000,
                featureDim = 80,
                dither = 0.0f
            ),
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = mf.model.absolutePath,
                    language = language,
                    useInverseTextNormalization = true
                ),
                numThreads = threads,
                debug = false,
                provider = "cpu",
                tokens = mf.tokens.absolutePath
            ),
            decodingMethod = "greedy_search"
        )
        recognizer = OfflineRecognizer(null, config)
        loadedModelDir = modelDir.absolutePath
        loadedLanguage = language
        loadedThreads = threads
        (System.nanoTime() - t0) / 1_000_000.0
    }

    suspend fun decode(
        modelDir: File,
        samples: FloatArray,
        language: String = "auto",
        sampleRate: Int = 16_000,
        numThreads: Int = 4
    ): AsrDecodeResult = withContext(dispatcher) {
        load(modelDir, language, numThreads)
        val rec = requireNotNull(recognizer) { "SenseVoice 引擎尚未加载" }
        val t0 = System.nanoTime()
        val stream = rec.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            rec.decode(stream)
            val result = rec.getResult(stream)
            val decodeMs = (System.nanoTime() - t0) / 1_000_000.0
            val audioMs = (samples.size * 1000L) / sampleRate
            val rtf = if (audioMs > 0L) decodeMs / audioMs.toDouble() else 0.0
            val text = ZhEnStreamFormatter.cleanSenseVoiceText(result.text)
            AsrDecodeResult(
                text = text,
                tokens = result.tokens.toList(),
                audioDurationMs = audioMs,
                decodeMs = decodeMs,
                rtf = rtf,
                estimatedConfidence = if (text.isBlank()) 0.1f else 0.90f
            )
        } finally {
            stream.release()
        }
    }

    suspend fun release() = withContext(dispatcher) {
        recognizer?.release()
        recognizer = null
        loadedModelDir = null
        loadedThreads = -1
    }
}
