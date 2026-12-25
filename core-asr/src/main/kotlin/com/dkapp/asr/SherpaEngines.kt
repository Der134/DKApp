package com.dkapp.asr

import android.content.res.AssetManager
import com.github.csukuangfj.piper.phonemize.piperPhonemizeInitialize
import com.github.csukuangfj.piper.phonemize.piperPhonemizeText
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserGtcrnModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import kotlin.math.sqrt

data class VadSegment(
    val startMs: Long,
    val endMs: Long,
    val samples: FloatArray,
    val startSample: Long = (startMs * 16_000L) / 1000L
)

data class VadRunResult(
    val segments: List<VadSegment>,
    val audioDurationMs: Long,
    val loadMs: Double,
    val inferenceMs: Double,
    val rtf: Double
)

data class StreamingVadResult(
    val isSpeechActive: Boolean,
    val completedSegments: List<VadSegment>
)

data class AsrDecodeResult(
    val text: String,
    val tokens: List<String>,
    val audioDurationMs: Long,
    val decodeMs: Double,
    val rtf: Double,
    val estimatedConfidence: Float
)

data class SpeakerExtractResult(
    val embedding: FloatArray?,
    val dim: Int,
    val sourceDurationSec: Float,
    val usedDurationSec: Float,
    val extractMs: Double,
    val skippedReason: String? = null
)

data class TtsSynthesisResult(
    val samples: FloatArray,
    val sampleRate: Int,
    val audioDurationMs: Long,
    val synthesizeMs: Double,
    val rtf: Double
)

/**
 * Silero VAD 当前配置只读快照（未改变任何默认参数）。
 */
data class SileroVadConfigSnapshot(
    val threshold: Float = SileroVadEngine.DEFAULT_THRESHOLD,
    val minSilenceDuration: Float = SileroVadEngine.DEFAULT_MIN_SILENCE_DURATION_SEC,
    val maxSpeechDuration: Float = SileroVadEngine.DEFAULT_MAX_SPEECH_DURATION_SEC,
    val minSpeechDuration: Float = SileroVadEngine.DEFAULT_MIN_SPEECH_DURATION_SEC,
    val windowSize: Int = SileroVadEngine.DEFAULT_WINDOW_SIZE_SAMPLES,
    val sampleRate: Int = SileroVadEngine.DEFAULT_SAMPLE_RATE
)

/**
 * Silero VAD 引擎封装（内置 assets/models/silero_vad.onnx，独立单并发调度器）。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SileroVadEngine {
    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private var vad: Vad? = null
    private var activeSignature: String? = null
    @Volatile
    private var activeConfig: SileroVadConfigSnapshot = SileroVadConfigSnapshot()

    fun currentConfigSnapshot(): SileroVadConfigSnapshot = activeConfig

    suspend fun load(
        assetManager: AssetManager,
        threshold: Float = DEFAULT_THRESHOLD,
        minSilenceDuration: Float = DEFAULT_MIN_SILENCE_DURATION_SEC,
        maxSpeechDuration: Float = DEFAULT_MAX_SPEECH_DURATION_SEC,
        minSpeechDuration: Float = DEFAULT_MIN_SPEECH_DURATION_SEC
    ): Double = withContext(dispatcher) {
        val sig = "$threshold|$minSilenceDuration|$maxSpeechDuration|$minSpeechDuration"
        if (vad != null && activeSignature == sig) {
            return@withContext 0.0
        }
        val t0 = System.nanoTime()
        vad?.release()
        val config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = "models/silero_vad.onnx",
                threshold = threshold,
                minSilenceDuration = minSilenceDuration,
                minSpeechDuration = minSpeechDuration,
                windowSize = DEFAULT_WINDOW_SIZE_SAMPLES,
                maxSpeechDuration = maxSpeechDuration
            ),
            sampleRate = DEFAULT_SAMPLE_RATE,
            numThreads = 1,
            provider = "cpu",
            debug = false
        )
        vad = Vad(assetManager, config)
        activeSignature = sig
        activeConfig = SileroVadConfigSnapshot(
            threshold = threshold,
            minSilenceDuration = minSilenceDuration,
            maxSpeechDuration = maxSpeechDuration,
            minSpeechDuration = minSpeechDuration,
            windowSize = DEFAULT_WINDOW_SIZE_SAMPLES,
            sampleRate = DEFAULT_SAMPLE_RATE
        )
        (System.nanoTime() - t0) / 1_000_000.0
    }

    suspend fun configureStreaming(
        assetManager: AssetManager,
        threshold: Float = DEFAULT_THRESHOLD,
        minSilenceDuration: Float = DEFAULT_MIN_SILENCE_DURATION_SEC,
        maxSpeechDuration: Float = DEFAULT_MAX_SPEECH_DURATION_SEC,
        minSpeechDuration: Float = DEFAULT_MIN_SPEECH_DURATION_SEC
    ): Double = withContext(dispatcher) {
        val loadMs = load(assetManager, threshold, minSilenceDuration, maxSpeechDuration, minSpeechDuration)
        vad?.reset()
        loadMs
    }

    suspend fun acceptStreamingChunk(
        chunk512: FloatArray,
        sampleRate: Int = 16_000
    ): StreamingVadResult = withContext(dispatcher) {
        val engine = requireNotNull(vad) { "Silero VAD 流式会话未初始化" }
        val frame = if (chunk512.size == 512) {
            chunk512
        } else {
            FloatArray(512).also { dst ->
                System.arraycopy(chunk512, 0, dst, 0, chunk512.size.coerceAtMost(512))
            }
        }
        engine.acceptWaveform(frame)
        val completed = mutableListOf<VadSegment>()
        while (!engine.empty()) {
            val seg = engine.front()
            engine.pop()
            val startMs = (seg.start * 1000L) / sampleRate
            val endMs = startMs + (seg.samples.size * 1000L) / sampleRate
            completed += VadSegment(
                startMs = startMs,
                endMs = endMs,
                samples = seg.samples,
                startSample = seg.start
            )
        }
        StreamingVadResult(
            isSpeechActive = engine.isSpeechDetected(),
            completedSegments = completed
        )
    }

    suspend fun flushStreaming(sampleRate: Int = 16_000): List<VadSegment> = withContext(dispatcher) {
        val engine = vad ?: return@withContext emptyList()
        engine.flush()
        val completed = mutableListOf<VadSegment>()
        while (!engine.empty()) {
            val seg = engine.front()
            engine.pop()
            val startMs = (seg.start * 1000L) / sampleRate
            val endMs = startMs + (seg.samples.size * 1000L) / sampleRate
            completed += VadSegment(
                startMs = startMs,
                endMs = endMs,
                samples = seg.samples,
                startSample = seg.start
            )
        }
        completed
    }

    suspend fun resetStreaming() = withContext(dispatcher) {
        vad?.reset()
    }

    suspend fun detectSegments(
        assetManager: AssetManager,
        samples: FloatArray,
        sampleRate: Int = 16_000
    ): VadRunResult = withContext(dispatcher) {
        var loadMs = 0.0
        if (vad == null) {
            loadMs = load(assetManager)
        }
        val engine = requireNotNull(vad) { "Silero VAD 未初始化" }
        engine.reset()

        val t0 = System.nanoTime()
        val windowSize = 512
        var offset = 0
        while (offset < samples.size) {
            val end = (offset + windowSize).coerceAtMost(samples.size)
            val chunk = if (end - offset == windowSize) {
                samples.copyOfRange(offset, end)
            } else {
                FloatArray(windowSize).also { buf ->
                    System.arraycopy(samples, offset, buf, 0, end - offset)
                }
            }
            engine.acceptWaveform(chunk)
            offset += windowSize
        }
        engine.flush()

        val segments = mutableListOf<VadSegment>()
        while (!engine.empty()) {
            val seg = engine.front()
            engine.pop()
            val startMs = (seg.start * 1000L) / sampleRate
            val endMs = startMs + (seg.samples.size * 1000L) / sampleRate
            segments += VadSegment(startMs = startMs, endMs = endMs, samples = seg.samples)
        }
        val infMs = (System.nanoTime() - t0) / 1_000_000.0
        val audioMs = (samples.size * 1000L) / sampleRate
        val rtf = if (audioMs > 0L) infMs / audioMs.toDouble() else 0.0
        VadRunResult(segments, audioMs, loadMs, infMs, rtf)
    }

    suspend fun release() = withContext(dispatcher) {
        vad?.release()
        vad = null
        activeSignature = null
        activeConfig = SileroVadConfigSnapshot()
    }

    companion object {
        const val DEFAULT_THRESHOLD = 0.35f
        const val DEFAULT_MIN_SILENCE_DURATION_SEC = 0.70f
        const val DEFAULT_MAX_SPEECH_DURATION_SEC = 8.0f
        const val DEFAULT_MIN_SPEECH_DURATION_SEC = 0.15f
        const val DEFAULT_WINDOW_SIZE_SAMPLES = 512
        const val DEFAULT_SAMPLE_RATE = 16_000
    }
}

/**
 * KlangAI/pianissimo-da INT8 引擎封装。
 * 强制使用 OfflineRecognizer + OfflineTransducerModelConfig + modelType="nemo_transducer"。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PianissimoAsrEngine {
    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private var recognizer: OfflineRecognizer? = null
    private var loadedModelDir: String? = null
    private var loadedThreads: Int = -1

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
            fun pick(preferred: List<String>, prefix: String): File? {
                for (name in preferred) {
                    files.firstOrNull { it.name == name && it.length() > 0L }?.let { return it }
                }
                return files.firstOrNull {
                    it.name.startsWith(prefix) && it.name.endsWith(".onnx") && it.length() > 0L
                }
            }

            val enc = pick(listOf("encoder.int8.onnx", "encoder-model.int8.onnx", "encoder.onnx"), "encoder")
            val dec = pick(listOf("decoder.int8.onnx", "decoder-model.int8.onnx", "decoder.onnx"), "decoder")
            val jn = pick(listOf("joiner.int8.onnx", "joiner-model.int8.onnx", "joiner.onnx"), "joiner")
            val tok = files.firstOrNull { it.name == "tokens.txt" && it.length() > 0L }
                ?: files.firstOrNull { it.name == "vocab.txt" && it.length() > 0L }

            return if (enc != null && dec != null && jn != null && tok != null) {
                ModelFiles(enc, dec, jn, tok)
            } else null
        }
    }

    suspend fun load(modelDir: File, numThreads: Int = 4): Double = withContext(dispatcher) {
        val threads = numThreads.coerceIn(1, 6)
        if (recognizer != null && loadedModelDir == modelDir.absolutePath && loadedThreads == threads) {
            return@withContext 0.0
        }
        val mf = requireNotNull(resolveModelFiles(modelDir)) {
            "ASR 模型文件不完整（需 encoder/decoder/joiner .onnx 与 tokens.txt）: ${modelDir.absolutePath}"
        }

        val t0 = System.nanoTime()
        recognizer?.release()
        recognizer = null

        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(
                sampleRate = 16_000,
                featureDim = 128,
                dither = 0.0f
            ),
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = mf.encoder.absolutePath,
                    decoder = mf.decoder.absolutePath,
                    joiner = mf.joiner.absolutePath
                ),
                numThreads = threads,
                debug = false,
                provider = "cpu",
                modelType = "nemo_transducer",
                tokens = mf.tokens.absolutePath
            ),
            decodingMethod = "greedy_search"
        )
        recognizer = OfflineRecognizer(null, config)
        loadedModelDir = modelDir.absolutePath
        loadedThreads = threads
        (System.nanoTime() - t0) / 1_000_000.0
    }

    suspend fun decode(
        modelDir: File,
        samples: FloatArray,
        sampleRate: Int = 16_000,
        numThreads: Int = 4
    ): AsrDecodeResult = withContext(dispatcher) {
        load(modelDir, numThreads)
        val engine = requireNotNull(recognizer) { "pianissimo-da 引擎未加载" }
        val t0 = System.nanoTime()
        val stream = engine.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            engine.decode(stream)
            val result = engine.getResult(stream)
            val decodeMs = (System.nanoTime() - t0) / 1_000_000.0
            val audioMs = (samples.size * 1000L) / sampleRate
            val rtf = if (audioMs > 0L) decodeMs / audioMs.toDouble() else 0.0
            val tokens = result.tokens.toList()
            val text = result.text.trim()
            val conf = estimateConfidence(text, tokens.size, audioMs)
            AsrDecodeResult(
                text = text,
                tokens = tokens,
                audioDurationMs = audioMs,
                decodeMs = decodeMs,
                rtf = rtf,
                estimatedConfidence = conf
            )
        } finally {
            stream.release()
        }
    }

    private fun estimateConfidence(text: String, tokenCount: Int, audioMs: Long): Float {
        if (text.isBlank()) return 0.1f
        val secs = (audioMs / 1000f).coerceAtLeast(0.4f)
        val charsPerSec = text.length / secs
        val wordCount = text.trim().split(Regex("\\s+")).count { it.isNotBlank() }
        return when {
            audioMs >= 2500L && wordCount <= 2 -> 0.42f
            charsPerSec < 2.5f -> 0.45f
            tokenCount == 0 -> 0.5f
            else -> 0.88f
        }
    }

    suspend fun release() = withContext(dispatcher) {
        recognizer?.release()
        recognizer = null
        loadedModelDir = null
        loadedThreads = -1
    }
}

/**
 * R37/R38 运行时 Parakeet-RNNT-110M 解码器回归守卫（不可绕过）。
 * 在每次构造 OfflineRecognizer 前强制计算真实 SHA-256：
 * - 硬拒已知 2-step `add_sos=True` 缺陷解码器黑名单；
 * - 仅放行经过验证的 1-step 修复版解码器白名单。
 */
object Parakeet110mDecoderGuard {
    const val BUGGY_FP32_SHA256 = "093250ffbe07a84e4599ae1b5f51ce588afeee1aa676e445722cfd75f3540044"
    const val BUGGY_INT8_SHA256 = "4e5dc8ec63d8e7b80c31ff464761126c09e4146cb7c6cd9c4bf6ee61a264073e"
    const val BUGGY_FP16_CTRL_SHA256 = "ce29528bbd8bc691ebf1b0df234466fc9f7453a40a74c0bb5f288144fff11b80"

    const val FIXED_LOCAL_SHA256 = "ef1c039c429cff4ddfec82aafd893a72c53f0a6a5d9ced6ad2e338a5d6549e69"
    const val FIXED_R35_COLAB_SHA256 = "059e75f441eb7c2b0d1171492917c3eb17c69a8e55a26a107d0591a884141e6e"

    val BLOCKLIST_SHA256: Map<String, String> = mapOf(
        BUGGY_FP32_SHA256 to "R27-R32 buggy FP32 add_sos=True 2-step decoder (outputs (1,640,2))",
        BUGGY_INT8_SHA256 to "R27/R30 buggy INT8 add_sos=True 2-step decoder (outputs (1,640,2))",
        BUGGY_FP16_CTRL_SHA256 to "R32 buggy FP16 ctrl add_sos=True 2-step decoder (outputs (1,640,2))"
    )

    val ALLOWLIST_SHA256: Map<String, String> = mapOf(
        FIXED_LOCAL_SHA256 to "R36 local zero-weight-change 1-step decoder_1step_fixed.onnx",
        FIXED_R35_COLAB_SHA256 to "R35 Colab live 1-step decoder.onnx"
    )

    fun sha256Hex(file: File): String {
        if (!file.isFile || !file.canRead() || file.length() <= 0L) {
            throw SecurityException("Parakeet-110M 解码器文件不可读或为空: ${file.absolutePath}")
        }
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

    fun verifySha256Digest(rawDigest: String, label: String = "decoder"): String {
        val digest = rawDigest.trim().lowercase()
        BLOCKLIST_SHA256[digest]?.let { reason ->
            throw SecurityException("拒绝加载黑名单缺陷解码器 ($label, sha256=$digest): $reason")
        }
        if (digest !in ALLOWLIST_SHA256) {
            throw SecurityException("拒绝加载未在白名单内的解码器 ($label, sha256=$digest)")
        }
        return digest
    }

    fun verifyDecoderSha256(file: File): String {
        val digest = sha256Hex(file)
        return verifySha256Digest(digest, file.name)
    }
}

/**
 * NVIDIA Parakeet-RNNT-110M 丹麦语 FP32 引擎封装（Path B，与 P11 并行保留且运行时严格互斥）。
 * 关键参数：featureDim=80, sampleRate=16000, dither=0.0f, modelType="nemo_transducer", greedy_search。
 * 绝不误选 *.int8.onnx 或 *.fp16.onnx，且每次 load() 前强制通过 [Parakeet110mDecoderGuard] 校验。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Parakeet110mFp32AsrEngine {
    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private var recognizer: OfflineRecognizer? = null
    private var loadedModelDir: String? = null
    private var loadedThreads: Int = -1
    private var loadedDecoderSize: Long = -1L
    private var loadedDecoderLastModified: Long = -1L
    private var loadedDecoderSha256: String? = null

    data class ModelFiles(
        val encoder: File,
        val decoder: File,
        val joiner: File,
        val tokens: File
    )

    companion object {
        const val SAMPLE_RATE = 16_000
        const val FEATURE_DIM = 80
        const val MODEL_TYPE = "nemo_transducer"

        fun resolveModelFiles(modelDir: File): ModelFiles? {
            if (!modelDir.exists() || !modelDir.isDirectory) return null
            val files = modelDir.listFiles()?.toList().orEmpty()
            fun exactRegular(name: String): File? =
                files.firstOrNull { it.isFile && it.name == name && it.length() > 0L }

            val enc = exactRegular("encoder.onnx")
            val dec = exactRegular("decoder.onnx") ?: exactRegular("decoder_1step_fixed.onnx")
            val jn = exactRegular("joiner.onnx")
            val tok = exactRegular("tokens.txt")

            return if (enc != null && dec != null && jn != null && tok != null) {
                ModelFiles(enc, dec, jn, tok)
            } else null
        }
    }

    fun lastVerifiedDecoderSha256(): String? = loadedDecoderSha256

    suspend fun load(modelDir: File, numThreads: Int = 4): Double = withContext(dispatcher) {
        val threads = numThreads.coerceIn(1, 6)
        val mf = requireNotNull(resolveModelFiles(modelDir)) {
            "Parakeet-110M FP32 模型文件不完整（仅接受 encoder.onnx / decoder.onnx|decoder_1step_fixed.onnx / joiner.onnx / tokens.txt）: ${modelDir.absolutePath}"
        }
        val decSize = mf.decoder.length()
        val decMtime = mf.decoder.lastModified()
        if (recognizer != null &&
            loadedModelDir == modelDir.absolutePath &&
            loadedThreads == threads &&
            loadedDecoderSize == decSize &&
            loadedDecoderLastModified == decMtime &&
            loadedDecoderSha256 != null
        ) {
            return@withContext 0.0
        }

        // 不可绕过：先销毁旧实例并校验磁盘 decoder SHA-256，不通过则绝不创建 OfflineRecognizer
        val t0 = System.nanoTime()
        recognizer?.release()
        recognizer = null
        loadedDecoderSha256 = null
        val verifiedSha = Parakeet110mDecoderGuard.verifyDecoderSha256(mf.decoder)

        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(
                sampleRate = SAMPLE_RATE,
                featureDim = FEATURE_DIM,
                dither = 0.0f
            ),
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = mf.encoder.absolutePath,
                    decoder = mf.decoder.absolutePath,
                    joiner = mf.joiner.absolutePath
                ),
                numThreads = threads,
                debug = false,
                provider = "cpu",
                modelType = MODEL_TYPE,
                tokens = mf.tokens.absolutePath
            ),
            decodingMethod = "greedy_search"
        )
        recognizer = OfflineRecognizer(null, config)
        loadedModelDir = modelDir.absolutePath
        loadedThreads = threads
        loadedDecoderSize = decSize
        loadedDecoderLastModified = decMtime
        loadedDecoderSha256 = verifiedSha
        (System.nanoTime() - t0) / 1_000_000.0
    }

    suspend fun decode(
        modelDir: File,
        samples: FloatArray,
        sampleRate: Int = SAMPLE_RATE,
        numThreads: Int = 4
    ): AsrDecodeResult = withContext(dispatcher) {
        load(modelDir, numThreads)
        val engine = requireNotNull(recognizer) { "Parakeet-110M FP32 引擎未加载" }
        val t0 = System.nanoTime()
        val stream = engine.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            engine.decode(stream)
            val result = engine.getResult(stream)
            val decodeMs = (System.nanoTime() - t0) / 1_000_000.0
            val audioMs = (samples.size * 1000L) / sampleRate
            val rtf = if (audioMs > 0L) decodeMs / audioMs.toDouble() else 0.0
            val tokens = result.tokens.toList()
            val text = result.text.trim()
            val conf = estimateConfidence(text, tokens.size, audioMs)
            AsrDecodeResult(
                text = text,
                tokens = tokens,
                audioDurationMs = audioMs,
                decodeMs = decodeMs,
                rtf = rtf,
                estimatedConfidence = conf
            )
        } finally {
            stream.release()
        }
    }

    private fun estimateConfidence(text: String, tokenCount: Int, audioMs: Long): Float {
        if (text.isBlank()) return 0.1f
        val secs = (audioMs / 1000f).coerceAtLeast(0.4f)
        val charsPerSec = text.length / secs
        val wordCount = text.trim().split(Regex("\\s+")).count { it.isNotBlank() }
        return when {
            audioMs >= 2500L && wordCount <= 2 -> 0.42f
            charsPerSec < 2.5f -> 0.45f
            tokenCount == 0 -> 0.5f
            else -> 0.88f
        }
    }

    suspend fun release() = withContext(dispatcher) {
        recognizer?.release()
        recognizer = null
        loadedModelDir = null
        loadedThreads = -1
        loadedDecoderSize = -1L
        loadedDecoderLastModified = -1L
        loadedDecoderSha256 = null
    }
}

/**
 * CAM++ 声纹特征提取引擎封装。
 * 强制执行裁剪规则：< 0.8s 跳过提取；> 8.0s 仅取中间 6.0s 有效语音窗。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CamppSpeakerEngine {
    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private var extractor: SpeakerEmbeddingExtractor? = null
    private var loadedModelPath: String? = null
    private var loadedThreads: Int = -1

    companion object {
        fun resolveModelFile(modelDir: File): File? {
            if (!modelDir.exists() || !modelDir.isDirectory) return null
            val files = modelDir.listFiles()?.toList().orEmpty()
            return files.firstOrNull { it.name == "wespeaker_campp_int8.onnx" && it.length() > 0L }
                ?: files.firstOrNull { it.name == "wespeaker_en_voxceleb_CAM++_LM.onnx" && it.length() > 0L }
                ?: files.firstOrNull { it.name == "wespeaker_en_voxceleb_CAM++.onnx" && it.length() > 0L }
                ?: files.firstOrNull { it.name.endsWith(".onnx") && it.length() > 0L }
        }

        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            if (a.size != b.size || a.isEmpty()) return 0f
            var dot = 0.0
            var normA = 0.0
            var normB = 0.0
            for (i in a.indices) {
                dot += a[i] * b[i]
                normA += a[i] * a[i]
                normB += b[i] * b[i]
            }
            val denom = sqrt(normA) * sqrt(normB)
            return if (denom > 1e-9) (dot / denom).toFloat() else 0f
        }
    }

    suspend fun load(modelDir: File, numThreads: Int = 2): Double = withContext(dispatcher) {
        val threads = numThreads.coerceIn(1, 6)
        val modelFile = requireNotNull(resolveModelFile(modelDir)) {
            "CAM++ 声纹模型缺失: ${modelDir.absolutePath}"
        }
        if (extractor != null && loadedModelPath == modelFile.absolutePath && loadedThreads == threads) {
            return@withContext 0.0
        }
        val t0 = System.nanoTime()
        extractor?.release()
        val config = SpeakerEmbeddingExtractorConfig(
            model = modelFile.absolutePath,
            numThreads = threads,
            debug = false,
            provider = "cpu"
        )
        extractor = SpeakerEmbeddingExtractor(null, config)
        loadedModelPath = modelFile.absolutePath
        loadedThreads = threads
        (System.nanoTime() - t0) / 1_000_000.0
    }

    suspend fun extractEmbedding(
        modelDir: File,
        samples: FloatArray,
        sampleRate: Int = 16_000,
        numThreads: Int = 2
    ): SpeakerExtractResult = withContext(dispatcher) {
        val durationSec = samples.size.toFloat() / sampleRate
        if (durationSec < 0.8f) {
            return@withContext SpeakerExtractResult(
                embedding = null,
                dim = 0,
                sourceDurationSec = durationSec,
                usedDurationSec = 0f,
                extractMs = 0.0,
                skippedReason = "片段时长 %.2fs < 0.8s，跳过声纹提取沿用上一说话人".format(durationSec)
            )
        }

        load(modelDir, numThreads)
        val ext = requireNotNull(extractor) { "CAM++ 声纹引擎未加载" }
        val window = if (durationSec > 8.0f) {
            val targetSamples = (6.0f * sampleRate).toInt()
            val start = ((samples.size - targetSamples) / 2).coerceAtLeast(0)
            samples.copyOfRange(start, (start + targetSamples).coerceAtMost(samples.size))
        } else {
            samples
        }

        val t0 = System.nanoTime()
        val stream = ext.createStream()
        try {
            stream.acceptWaveform(window, sampleRate)
            stream.inputFinished()
            val emb = if (ext.isReady(stream)) ext.compute(stream) else null
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            SpeakerExtractResult(
                embedding = emb,
                dim = emb?.size ?: ext.dim(),
                sourceDurationSec = durationSec,
                usedDurationSec = window.size.toFloat() / sampleRate,
                extractMs = elapsedMs
            )
        } finally {
            stream.release()
        }
    }

    suspend fun release() = withContext(dispatcher) {
        extractor?.release()
        extractor = null
        loadedModelPath = null
        loadedThreads = -1
    }
}

/**
 * Piper 丹麦语 TTS 引擎封装（严格按需懒加载 + 显式 release() 销毁 C++ 对象）。
 * 严禁随 App 冷启动加载。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PiperTtsEngine {
    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private var tts: OfflineTts? = null
    private var initializedEspeakDir: String? = null
    private var resolvedVoice: String = "da"

    data class TtsModelFiles(
        val model: File,
        val tokens: File,
        val lexicon: File?,
        val dataDir: File?
    )

    companion object {
        fun resolveModelFiles(modelDir: File): TtsModelFiles? {
            if (!modelDir.exists() || !modelDir.isDirectory) return null
            val files = modelDir.listFiles()?.toList().orEmpty()
            val onnx = files.firstOrNull { it.name.endsWith(".onnx") && it.length() > 0L }
            val tokens = files.firstOrNull { it.name == "tokens.txt" && it.length() > 0L }
            val lexicon = files.firstOrNull { it.name == "lexicon.txt" && it.length() > 0L }
            val espeak = files.firstOrNull { it.isDirectory && it.name == "espeak-ng-data" }
            return if (onnx != null && tokens != null) {
                TtsModelFiles(onnx, tokens, lexicon, espeak)
            } else null
        }
    }

    fun isLoaded(): Boolean = tts != null

    suspend fun load(modelDir: File, numThreads: Int = 2): Double = withContext(dispatcher) {
        val mf = requireNotNull(resolveModelFiles(modelDir)) {
            "Piper 丹麦语 TTS 模型文件缺失: ${modelDir.absolutePath}"
        }
        val espeakDir = requireNotNull(mf.dataDir) {
            "缺少 espeak-ng-data 目录（v2.0 需由 piper-phonemize 读取音素数据）: ${modelDir.absolutePath}"
        }
        val t0 = System.nanoTime()
        tts?.release()
        tts = null

        if (initializedEspeakDir != espeakDir.absolutePath) {
            val initRc = piperPhonemizeInitialize(espeakDir.absolutePath)
            check(initRc > 0) { "piperPhonemizeInitialize 失败 (code=$initRc, dir=${espeakDir.absolutePath})" }
            initializedEspeakDir = espeakDir.absolutePath
        }

        val vitsConfig = OfflineTtsVitsModelConfig(
            model = mf.model.absolutePath,
            lexicon = mf.lexicon?.absolutePath ?: "",
            tokens = mf.tokens.absolutePath
        )
        val modelConfig = OfflineTtsModelConfig(
            vits = vitsConfig,
            numThreads = numThreads.coerceIn(1, 4),
            debug = false,
            provider = "cpu"
        )
        val engine = OfflineTts(null, OfflineTtsConfig(model = modelConfig))
        resolvedVoice = engine.lang().ifBlank { "da" }
        tts = engine
        (System.nanoTime() - t0) / 1_000_000.0
    }

    suspend fun synthesize(text: String, sid: Int = 0, speed: Float = 1.0f): TtsSynthesisResult =
        withContext(dispatcher) {
            val engine = requireNotNull(tts) { "Piper TTS 未加载，请先调用 load()" }
            val t0 = System.nanoTime()
            val phonemizeRes = requireNotNull(piperPhonemizeText(text, resolvedVoice)) {
                "piper-phonemize 音素化失败 (voice=$resolvedVoice)"
            }
            val codepoints = try {
                Array(phonemizeRes.numSentences) { idx -> phonemizeRes.getPhonemes(idx) }
            } finally {
                phonemizeRes.close()
            }
            check(codepoints.isNotEmpty() && codepoints.any { it.isNotEmpty() }) {
                "piper-phonemize 返回空音素序列 (voice=$resolvedVoice)"
            }

            val genConfig = GenerationConfig(
                sid = sid,
                speed = speed,
                phonemeCodepoints = codepoints
            )
            val audio = engine.generateWithConfig(text = "", config = genConfig)
            check(audio.samples.isNotEmpty() && audio.sampleRate > 0) {
                "Piper TTS 合成输出为空 (samples=${audio.samples.size}, sr=${audio.sampleRate})"
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            val sr = audio.sampleRate
            val audioMs = (audio.samples.size * 1000L) / sr
            val rtf = if (audioMs > 0L) elapsedMs / audioMs.toDouble() else 0.0
            TtsSynthesisResult(
                samples = audio.samples,
                sampleRate = sr,
                audioDurationMs = audioMs,
                synthesizeMs = elapsedMs,
                rtf = rtf
            )
        }

    suspend fun release() = withContext(dispatcher) {
        tts?.release()
        tts = null
    }
}

/**
 * 可选 GTCRN 轻量降噪封装（供户外抗噪模式与后续 M2 复用）。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GtcrnDenoiserEngine {
    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private var denoiser: OfflineSpeechDenoiser? = null

    suspend fun load(modelFile: File, numThreads: Int = 1): Double = withContext(dispatcher) {
        require(modelFile.exists() && modelFile.length() > 0L) {
            "GTCRN 模型文件不存在: ${modelFile.absolutePath}"
        }
        val t0 = System.nanoTime()
        denoiser?.release()
        val config = OfflineSpeechDenoiserConfig(
            model = OfflineSpeechDenoiserModelConfig(
                gtcrn = OfflineSpeechDenoiserGtcrnModelConfig(model = modelFile.absolutePath),
                numThreads = numThreads.coerceIn(1, 2),
                debug = false,
                provider = "cpu"
            )
        )
        denoiser = OfflineSpeechDenoiser(null, config)
        (System.nanoTime() - t0) / 1_000_000.0
    }

    suspend fun denoise(samples: FloatArray, sampleRate: Int = 16_000): FloatArray = withContext(dispatcher) {
        val eng = denoiser ?: return@withContext samples
        eng.run(samples, sampleRate).samples
    }

    suspend fun release() = withContext(dispatcher) {
        denoiser?.release()
        denoiser = null
    }
}
