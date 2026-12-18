package com.dkapp.benchmark

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log
import com.dkapp.asr.*
import com.dkapp.audio.WavAudioLoader
import com.dkapp.data.device.SystemMemoryProbe
import com.dkapp.data.export.BenchStatus
import com.dkapp.data.export.MtComparisonResult
import com.dkapp.data.export.MtQuantBenchDetail
import com.dkapp.data.export.P9P8E2eBenchRow
import com.dkapp.data.export.SingleModuleBenchResult
import com.dkapp.data.export.Sm8850AuditSummary
import com.dkapp.data.export.Sm8850ThreadBenchRow
import com.dkapp.data.export.ZhEnAsrBenchDetail
import com.dkapp.data.export.ZhEnAsrComparisonResult
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.model.ModelSlot
import com.dkapp.dictionary.DanishVlmOcrPipeline
import com.dkapp.dictionary.DkemMappedVectorIndex
import com.dkapp.dictionary.SqliteLexiconEngine
import com.dkapp.nlp.DanishEntityEngine
import com.dkapp.mt.GemmaEmbeddingEngine
import com.dkapp.mt.HyMt3Engine
import com.dkapp.mt.HyMt3PromptBuilder
import com.dkapp.mt.MtGlossaryPair
import com.dkapp.mt.XiaomiOcrEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.min

data class FullSuiteOutput(
    val results: List<SingleModuleBenchResult>,
    val lastPiperAudio: TtsSynthesisResult?
)

/**
 * M1 全模型单体体检套件：
 * 串行测试全部 6 个模块（Silero VAD、pianissimo-da INT8、CAM++、Hy-MT3-1.8B、Piper TTS 懒加载与卸载回落、ML Kit OCR），
 * 并支持 Hy-MT3 Q4_K_M 与 Q8_0 一键并排对比。
 */
class SingleModelBenchmarkSuite(
    private val context: Context,
    private val registry: ModelRegistry,
    private val vadEngine: SileroVadEngine,
    private val asrEngine: PianissimoAsrEngine,
    private val xAsrEngine: XAsrStreamingEngine,
    private val senseVoiceEngine: SenseVoiceAsrEngine,
    private val camppEngine: CamppSpeakerEngine,
    private val mtEngine: HyMt3Engine,
    private val piperEngine: PiperTtsEngine,
    private val gemmaEmbeddingEngine: GemmaEmbeddingEngine? = null,
    private val lexiconEngine: SqliteLexiconEngine? = null,
    private val xiaomiOcrEngine: XiaomiOcrEngine? = null,
    private val vlmOcrPipeline: DanishVlmOcrPipeline? = null
) {

    suspend fun runAll(
        customAudioUri: Uri?,
        customImageUri: Uri?,
        selectedGgufFile: File?,
        asrThreads: Int,
        mtThreads: Int,
        camppThreads: Int,
        customZhEnAudioUri: Uri? = null,
        onProgress: (String, List<SingleModuleBenchResult>) -> Unit
    ): FullSuiteOutput = withContext(Dispatchers.Default) {
        val decoded = if (customAudioUri != null) {
            WavAudioLoader.decodeUriTo16kMono(context, customAudioUri)
        } else {
            WavAudioLoader.loadFromAsset(context, "benchmark/sample_da_speech.wav")
        }

        val current = mutableListOf<SingleModuleBenchResult>()
        var piperAudio: TtsSynthesisResult? = null

        fun update(item: SingleModuleBenchResult) {
            val idx = current.indexOfFirst { it.moduleId == item.moduleId }
            if (idx >= 0) current[idx] = item else current += item
            onProgress("${item.moduleName} (${item.status.name})", current.toList())
        }

        // 1. Silero VAD
        update(SingleModuleBenchResult("vad", "1. Silero VAD v5", BenchStatus.RUNNING))
        val vadRes = runCatching {
            val mem0 = SystemTelemetryCollector.sampleMemory()
            val loadMs = vadEngine.load(context.assets)
            val vadOut = vadEngine.detectSegments(context.assets, decoded.samples, decoded.sampleRate)
            val mem1 = SystemTelemetryCollector.sampleMemory()
            val segSummary = vadOut.segments.joinToString("\n") {
                "  • [${it.startMs}ms - ${it.endMs}ms] (${it.samples.size} samples)"
            }.ifEmpty { "  (未检测到人声片段，测试音频可能为纯静音)" }
            SingleModuleBenchResult(
                moduleId = "vad",
                moduleName = "1. Silero VAD v5",
                status = BenchStatus.PASSED,
                loadMs = loadMs + vadOut.loadMs,
                inferenceMs = vadOut.inferenceMs,
                primaryMetricLabel = "RTF %.4f · %d段".format(vadOut.rtf, vadOut.segments.size),
                totalPssDeltaKb = (mem1.totalPssKb - mem0.totalPssKb).coerceAtLeast(0),
                nativeRssDeltaKb = (mem1.vmRssKb - mem0.vmRssKb).coerceAtLeast(0),
                peakNativeRssKb = mem1.vmRssKb,
                outputText = "音频时长 ${vadOut.audioDurationMs}ms, 切分 ${vadOut.segments.size} 段:\n$segSummary"
            )
        }.getOrElse {
            SingleModuleBenchResult("vad", "1. Silero VAD v5", BenchStatus.FAILED, errorMessage = it.message)
        }
        update(vadRes)

        // 2. KlangAI/pianissimo-da INT8 ASR
        update(SingleModuleBenchResult("asr", "2. pianissimo-da INT8 ASR", BenchStatus.RUNNING))
        var recognizedDanishForMt = "Vi mødes klokken halv fire i uge 42 ved Øresundsbroen, budgettet er halvfems tusind kroner."
        val asrRes = runCatching {
            val asrDir = registry.resolveSlotDir(ModelSlot.ASR)
            val mem0 = SystemTelemetryCollector.sampleMemory()
            val loadMs = asrEngine.load(asrDir, asrThreads)
            val targetPcm = if (decoded.samples.size > 16_000 * 30) {
                decoded.samples.copyOf(16_000 * 30)
            } else {
                decoded.samples
            }
            val decOut = asrEngine.decode(asrDir, targetPcm, decoded.sampleRate, asrThreads)
            val mem1 = SystemTelemetryCollector.sampleMemory()
            if (decOut.text.isNotBlank()) {
                recognizedDanishForMt = decOut.text
            }
            val entities = DanishEntityEngine.extractEntities(decOut.text)
            val entitySummary = if (entities.isEmpty()) "无触发实体" else entities.joinToString(", ") {
                "${it.normalizedDisplay}${it.cnyApprox?.let { c -> " ($c)" } ?: ""}"
            }
            SingleModuleBenchResult(
                moduleId = "asr",
                moduleName = "2. pianissimo-da INT8 ASR",
                status = BenchStatus.PASSED,
                loadMs = loadMs,
                inferenceMs = decOut.decodeMs,
                primaryMetricLabel = "RTF %.4f · %d核".format(decOut.rtf, asrThreads),
                totalPssDeltaKb = (mem1.totalPssKb - mem0.totalPssKb).coerceAtLeast(0),
                nativeRssDeltaKb = (mem1.vmRssKb - mem0.vmRssKb).coerceAtLeast(0),
                peakNativeRssKb = mem1.vmRssKb,
                outputText = "丹麦语转写: \"${decOut.text.ifBlank { "<空输出（请导入真实丹麦语人声 WAV 验证词准率）>" }}\"\n实体解析: $entitySummary",
                extraNotes = "置信度 %.2f · 音频 %dms".format(decOut.estimatedConfidence, decOut.audioDurationMs)
            )
        }.getOrElse {
            SingleModuleBenchResult("asr", "2. pianissimo-da INT8 ASR", BenchStatus.FAILED, errorMessage = it.message)
        }
        update(asrRes)

        // 3. CAM++ 声纹特征提取
        update(SingleModuleBenchResult("campp", "3. CAM++ 声纹提取", BenchStatus.RUNNING))
        val camppRes = runCatching {
            val spkDir = registry.resolveSlotDir(ModelSlot.SPEAKER)
            val mem0 = SystemTelemetryCollector.sampleMemory()
            val loadMs = camppEngine.load(spkDir, camppThreads)
            val half = decoded.samples.size / 2
            val sliceA = decoded.samples.copyOfRange(0, half.coerceAtLeast(16_000).coerceAtMost(decoded.samples.size))
            val sliceB = if (decoded.samples.size >= 32_000) {
                decoded.samples.copyOfRange(half, decoded.samples.size)
            } else sliceA
            val embA = camppEngine.extractEmbedding(spkDir, sliceA, decoded.sampleRate, camppThreads)
            val embB = camppEngine.extractEmbedding(spkDir, sliceB, decoded.sampleRate, camppThreads)
            // 同时验证 < 0.8s 跳过保护规则
            val shortGuard = camppEngine.extractEmbedding(spkDir, decoded.samples.copyOf(8_000), decoded.sampleRate, camppThreads)
            val mem1 = SystemTelemetryCollector.sampleMemory()
            val sim = if (embA.embedding != null && embB.embedding != null) {
                CamppSpeakerEngine.cosineSimilarity(embA.embedding!!, embB.embedding!!)
            } else 0f
            SingleModuleBenchResult(
                moduleId = "campp",
                moduleName = "3. CAM++ 声纹提取",
                status = BenchStatus.PASSED,
                loadMs = loadMs,
                inferenceMs = embA.extractMs + embB.extractMs,
                primaryMetricLabel = "dim=${embA.dim} · sim=%.3f".format(sim),
                totalPssDeltaKb = (mem1.totalPssKb - mem0.totalPssKb).coerceAtLeast(0),
                nativeRssDeltaKb = (mem1.vmRssKb - mem0.vmRssKb).coerceAtLeast(0),
                peakNativeRssKb = mem1.vmRssKb,
                outputText = "片段A/B 余弦相似度: %.4f (dim=%d)\n短句(<0.8s)保护校验: %s".format(
                    sim,
                    embA.dim,
                    shortGuard.skippedReason ?: "未跳过"
                )
            )
        }.getOrElse {
            SingleModuleBenchResult("campp", "3. CAM++ 声纹提取", BenchStatus.FAILED, errorMessage = it.message)
        }
        update(camppRes)

        // 4. Hy-MT3-1.8B GGUF
        update(SingleModuleBenchResult("mt", "4. Hy-MT3-1.8B 离线翻译", BenchStatus.RUNNING))
        val mtRes = runCatching {
            val overview = registry.scanOverview(selectedGgufFile?.absolutePath)
            val gguf = selectedGgufFile
                ?: overview.selectedGgufPath?.let { File(it) }
                ?: error("未找到 Hy-MT3-1.8B *.gguf 模型")
            val detail = benchmarkSingleGguf(gguf, recognizedDanishForMt, mtThreads)
            val memNow = SystemTelemetryCollector.sampleMemory()
            SingleModuleBenchResult(
                moduleId = "mt",
                moduleName = "4. Hy-MT3-1.8B (${detail.variantTag})",
                status = BenchStatus.PASSED,
                loadMs = detail.loadMs,
                inferenceMs = detail.warmTotalMs,
                primaryMetricLabel = "TTFT %.0fms · %.1f tok/s".format(detail.warmTtftMs, detail.tokensPerSec),
                totalPssDeltaKb = detail.totalPssDeltaKb,
                nativeRssDeltaKb = detail.nativeRssDeltaKb,
                peakNativeRssKb = memNow.vmRssKb,
                outputText = buildString {
                    val normalizedForMt = DanishEntityEngine.normalizeClockTrapsForMt(recognizedDanishForMt)
                    appendLine("源文: $recognizedDanishForMt")
                    if (normalizedForMt != recognizedDanishForMt) {
                        appendLine("MT预归一化: $normalizedForMt")
                    }
                    appendLine("丹→中 (冷TTFT=${"%.1f".format(detail.coldTtftMs)}ms / KV复用TTFT=${"%.1f".format(detail.warmTtftMs)}ms): ${detail.daToZhOutput}")
                    append("中→丹提词测试: ${detail.zhToDaOutput}")
                },
                extraNotes = "${detail.fileName} · ${mtThreads}核"
            )
        }.getOrElse {
            SingleModuleBenchResult("mt", "4. Hy-MT3-1.8B 离线翻译", BenchStatus.FAILED, errorMessage = it.message)
        }
        update(mtRes)

        // 5. Piper 丹麦语 TTS 懒加载与卸载内存回落检查
        update(SingleModuleBenchResult("tts", "5. Piper 丹麦语 TTS (懒加载/卸载)", BenchStatus.RUNNING))
        val ttsRes = runCatching {
            val ttsDir = registry.resolveSlotDir(ModelSlot.TTS)
            if (PiperTtsEngine.resolveModelFiles(ttsDir) == null) {
                SingleModuleBenchResult(
                    moduleId = "tts",
                    moduleName = "5. Piper 丹麦语 TTS (懒加载/卸载)",
                    status = BenchStatus.SKIPPED,
                    extraNotes = "未导入可选 Piper 丹麦语模型"
                )
            } else {
                val memBase = SystemTelemetryCollector.sampleMemory()
                val loadMs = piperEngine.load(ttsDir, numThreads = 2)
                val syn = piperEngine.synthesize("Vi mødes klokken halv fire i uge toogfyrre ved Øresundsbroen, og prisen er fireoghalvfems kroner.")
                check(syn.samples.isNotEmpty() && syn.audioDurationMs > 100L) {
                    "Piper 合成音频过短或为空 (${syn.audioDurationMs}ms, ${syn.samples.size} samples)"
                }
                piperAudio = syn
                // 保存一份 16kHz 单声道 WAV 供拉回作为真实丹麦语内置测试样本
                runCatching {
                    val outRoot = registry.externalModelsRoot() ?: registry.internalModelsRoot()
                    write16kMonoWav(syn.samples, syn.sampleRate, File(outRoot, "last_piper_da_16k.wav"))
                    write16kMonoWav(syn.samples, syn.sampleRate, File(registry.internalModelsRoot(), "last_piper_da_16k.wav"))
                }
                val memPeak = SystemTelemetryCollector.sampleMemory()

                // 显式销毁 C++ 对象 + Scudo M_PURGE 立即归还释放页给内核，核验真实物理内存回落
                piperEngine.release()
                System.gc()
                mtEngine.trimNativeMemory()
                delay(250)
                val memAfterRelease = SystemTelemetryCollector.sampleMemory()

                val loadRssDelta = (memPeak.vmRssKb - memBase.vmRssKb).coerceAtLeast(0)
                val dropKb = (memPeak.vmRssKb - memAfterRelease.vmRssKb).coerceAtLeast(0)
                SingleModuleBenchResult(
                    moduleId = "tts",
                    moduleName = "5. Piper 丹麦语 TTS (懒加载/卸载)",
                    status = BenchStatus.PASSED,
                    loadMs = loadMs,
                    inferenceMs = syn.synthesizeMs,
                    primaryMetricLabel = "RTF %.3f · 卸载回落 %.1fMB".format(syn.rtf, dropKb / 1024.0),
                    totalPssDeltaKb = (memPeak.totalPssKb - memBase.totalPssKb).coerceAtLeast(0),
                    nativeRssDeltaKb = loadRssDelta,
                    peakNativeRssKb = memPeak.vmRssKb,
                    unloadedNativeRssDropKb = dropKb,
                    outputText = "合成时长 ${syn.audioDurationMs}ms @ ${syn.sampleRate}Hz (${syn.samples.size} samples)\n加载峰值VmRSS=${memPeak.vmRssKb / 1024}MB → release()后VmRSS=${memAfterRelease.vmRssKb / 1024}MB (回落 ${"%.1f".format(dropKb / 1024.0)}MB)"
                )
            }
        }.getOrElse {
            runCatching { piperEngine.release() }
            SingleModuleBenchResult("tts", "5. Piper 丹麦语 TTS (懒加载/卸载)", BenchStatus.FAILED, errorMessage = it.message)
        }
        update(ttsRes)

        // 6. ML Kit Latin 离线 OCR
        update(SingleModuleBenchResult("ocr", "6. ML Kit Latin 离线 OCR", BenchStatus.RUNNING))
        val ocrRes = runCatching {
            val out = OcrBenchmarkRunner.runOnAssetOrUri(context, customImageUri)
            val memNow = SystemTelemetryCollector.sampleMemory()
            SingleModuleBenchResult(
                moduleId = "ocr",
                moduleName = "6. ML Kit Latin 离线 OCR",
                status = BenchStatus.PASSED,
                loadMs = out.initMs,
                inferenceMs = out.recognizeMs,
                primaryMetricLabel = "${out.candidateProperNouns.size} 专名候选 · æøå=${out.containsDanishLetters}",
                totalPssDeltaKb = out.totalPssDeltaKb,
                nativeRssDeltaKb = out.nativeRssDeltaKb,
                peakNativeRssKb = memNow.vmRssKb,
                outputText = "专名候选: ${out.candidateProperNouns.joinToString(", ")}\n完整识别文本:\n${out.fullText}"
            )
        }.getOrElse {
            SingleModuleBenchResult("ocr", "6. ML Kit Latin 离线 OCR", BenchStatus.FAILED, errorMessage = it.message)
        }
        update(ocrRes)

        // 7. X-ASR 480ms 中英真流式 ASR（严格互斥：测前释放 pianissimo-da 与 SenseVoice，测后卸载验证回落）
        update(SingleModuleBenchResult("xasr", "7. X-ASR 480ms 中英流式 (含卸载回落)", BenchStatus.RUNNING))
        val xAsrRes = runCatching {
            val xDir = registry.resolveSlotDir(ModelSlot.ASR_XASR)
            if (XAsrStreamingEngine.resolveModelFiles(xDir) == null) {
                SingleModuleBenchResult(
                    moduleId = "xasr",
                    moduleName = "7. X-ASR 480ms 中英流式 (含卸载回落)",
                    status = BenchStatus.SKIPPED,
                    extraNotes = "未导入 X-ASR 权重（请运行 scripts/download_and_push_zh_en_asr.ps1 拉取并推送）"
                )
            } else {
                asrEngine.release()
                senseVoiceEngine.release()
                mtEngine.release()
                System.gc()
                delay(150)

                val (zhEnAudio, audioLabel) = loadZhEnAudio(customZhEnAudioUri)
                val detail = benchmarkXAsr(
                    modelDir = xDir,
                    samples = zhEnAudio.samples,
                    sampleRate = zhEnAudio.sampleRate,
                    threads = asrThreads,
                    chunkSizeMs = 160
                )
                SingleModuleBenchResult(
                    moduleId = "xasr",
                    moduleName = "7. X-ASR 480ms 中英流式 (含卸载回落)",
                    status = BenchStatus.PASSED,
                    loadMs = detail.loadMs,
                    inferenceMs = detail.totalInferMs,
                    primaryMetricLabel = "RTF %.4f · P50 %.1fms · 回落 %.1fMB".format(
                        detail.rtf,
                        detail.chunkLatencyP50Ms,
                        detail.unloadedNativeRssDropKb / 1024.0
                    ),
                    totalPssDeltaKb = detail.totalPssDeltaKb,
                    nativeRssDeltaKb = detail.nativeRssDeltaKb,
                    peakNativeRssKb = detail.peakNativeRssKb,
                    unloadedNativeRssDropKb = detail.unloadedNativeRssDropKb,
                    outputText = "音频源: $audioLabel (${detail.audioDurationMs}ms)\n中英转写: \"${detail.outputText.ifBlank { "<空>" }}\"",
                    extraNotes = "${detail.modeLabel} · $audioLabel · ${asrThreads}核"
                )
            }
        }.getOrElse {
            runCatching { xAsrEngine.release() }
            SingleModuleBenchResult("xasr", "7. X-ASR 480ms 中英流式 (含卸载回落)", BenchStatus.FAILED, errorMessage = it.message)
        }
        update(xAsrRes)

        // 8. SenseVoice INT8 中英多语离线/分段 ASR（同样严格互斥）
        update(SingleModuleBenchResult("sensevoice", "8. SenseVoice INT8 中英 (含卸载回落)", BenchStatus.RUNNING))
        val svRes = runCatching {
            val svDir = registry.resolveSlotDir(ModelSlot.ASR_SENSEVOICE)
            if (SenseVoiceAsrEngine.resolveModelFiles(svDir) == null) {
                SingleModuleBenchResult(
                    moduleId = "sensevoice",
                    moduleName = "8. SenseVoice INT8 中英 (含卸载回落)",
                    status = BenchStatus.SKIPPED,
                    extraNotes = "未导入 SenseVoice 权重（请运行 scripts/download_and_push_zh_en_asr.ps1 拉取并推送）"
                )
            } else {
                asrEngine.release()
                xAsrEngine.release()
                mtEngine.release()
                System.gc()
                delay(150)

                val (zhEnAudio, audioLabel) = loadZhEnAudio(customZhEnAudioUri)
                val detail = benchmarkSenseVoice(
                    modelDir = svDir,
                    samples = zhEnAudio.samples,
                    sampleRate = zhEnAudio.sampleRate,
                    language = "auto",
                    threads = asrThreads
                )
                SingleModuleBenchResult(
                    moduleId = "sensevoice",
                    moduleName = "8. SenseVoice INT8 中英 (含卸载回落)",
                    status = BenchStatus.PASSED,
                    loadMs = detail.loadMs,
                    inferenceMs = detail.totalInferMs,
                    primaryMetricLabel = "RTF %.4f · %.0fms · 回落 %.1fMB".format(
                        detail.rtf,
                        detail.totalInferMs,
                        detail.unloadedNativeRssDropKb / 1024.0
                    ),
                    totalPssDeltaKb = detail.totalPssDeltaKb,
                    nativeRssDeltaKb = detail.nativeRssDeltaKb,
                    peakNativeRssKb = detail.peakNativeRssKb,
                    unloadedNativeRssDropKb = detail.unloadedNativeRssDropKb,
                    outputText = "音频源: $audioLabel (${detail.audioDurationMs}ms)\n中英转写: \"${detail.outputText.ifBlank { "<空>" }}\"",
                    extraNotes = "${detail.modeLabel} · $audioLabel · ${asrThreads}核"
                )
            }
        }.getOrElse {
            runCatching { senseVoiceEngine.release() }
            SingleModuleBenchResult("sensevoice", "8. SenseVoice INT8 中英 (含卸载回落)", BenchStatus.FAILED, errorMessage = it.message)
        }
        update(svRes)

        // 9. P7 EmbeddingGemma 2 (270M Q8_0 + DKEM 256d 语义索引)
        update(SingleModuleBenchResult("embedding_gemma2", "9. EmbeddingGemma 2 (270M Q8_0 + DKEM 256d)", BenchStatus.RUNNING))
        val embRes = runCatching {
            val ggufFile = registry.resolveEmbeddingGgufFile()
            val embFile = registry.resolveDictionaryEmbeddingFile()
            val engine = gemmaEmbeddingEngine
            if (ggufFile == null || embFile == null || engine == null) {
                SingleModuleBenchResult(
                    moduleId = "embedding_gemma2",
                    moduleName = "9. EmbeddingGemma 2 (270M Q8_0 + DKEM 256d)",
                    status = BenchStatus.SKIPPED,
                    extraNotes = "未检测到 embeddinggemma-2-Q8_0.gguf 或 dk_lexicon_da_256d.emb（请运行 scripts/push_p8_p9_assets.ps1）"
                )
            } else {
                releaseAllEnginesForAudit()
                val mem0 = SystemTelemetryCollector.sampleMemory()
                val loadMs = engine.ensureLoaded()
                require(loadMs >= 0.0) { "EmbeddingGemma 2 加载失败: ${ggufFile.name}" }

                DkemMappedVectorIndex.open(embFile, verifyCrc32 = true).use { idx ->
                    val q1 = "退瓶子押金"
                    val encT0 = System.nanoTime()
                    val v1 = engine.embedQuery(q1) ?: error("查询编码失败: $q1")
                    val enc1Ms = (System.nanoTime() - encT0) / 1_000_000.0
                    val scanT0 = System.nanoTime()
                    val hits1 = idx.searchTopK(v1, topK = 10, minCosine = 0.25f)
                    val scan1Ms = (System.nanoTime() - scanT0) / 1_000_000.0

                    val q2 = "看病黄卡"
                    val encT1 = System.nanoTime()
                    val v2 = engine.embedQuery(q2) ?: error("查询编码失败: $q2")
                    val enc2Ms = (System.nanoTime() - encT1) / 1_000_000.0
                    val scanT1 = System.nanoTime()
                    val hits2 = idx.searchTopK(v2, topK = 10, minCosine = 0.25f)
                    val scan2Ms = (System.nanoTime() - scanT1) / 1_000_000.0

                    val memPeak = SystemTelemetryCollector.sampleMemory()

                    val entryMap = lexiconEngine?.lookupEntriesByIds((hits1 + hits2).map { it.entryId }) ?: emptyMap()
                    val top1Labels = hits1.take(3).map { h ->
                        val lemma = entryMap[h.entryId]?.lemma ?: "#${h.entryId}"
                        lemma to h.cosine
                    }
                    val top2Labels = hits2.take(3).map { h ->
                        val lemma = entryMap[h.entryId]?.lemma ?: "#${h.entryId}"
                        lemma to h.cosine
                    }

                    val bottleLemmas = setOf("flaskeautomat", "flaskesamler", "flaskedreng", "pant", "depositum", "flaske")
                    val q1Ok = hits1.isNotEmpty() &&
                        hits1.first().cosine >= 0.50f &&
                        (entryMap.isEmpty() || hits1.take(10).any {
                            entryMap[it.entryId]?.lemma?.lowercase() in bottleLemmas
                        })
                    val q2Ok = hits2.isNotEmpty() && hits2.first().cosine >= 0.45f

                    engine.unload()
                    System.gc()
                    runCatching { mtEngine.trimNativeMemory() }
                    delay(200)
                    val memAfter = SystemTelemetryCollector.sampleMemory()
                    val dropKb = (memPeak.vmRssKb - memAfter.vmRssKb).coerceAtLeast(0)
                    val unloadOk = dropKb > 0L
                    val avgEncMs = (enc1Ms + enc2Ms) / 2.0
                    val avgScanMs = (scan1Ms + scan2Ms) / 2.0

                    fun fmtTop(items: List<Pair<String, Float>>): String =
                        items.joinToString(", ") { (w, s) -> "$w(${"%.0f%%".format(s * 100f)})" }

                    val passed = q1Ok && q2Ok && unloadOk
                    SingleModuleBenchResult(
                        moduleId = "embedding_gemma2",
                        moduleName = "9. EmbeddingGemma 2 (270M Q8_0 + DKEM 256d)",
                        status = if (passed) BenchStatus.PASSED else BenchStatus.FAILED,
                        loadMs = loadMs,
                        inferenceMs = avgEncMs + avgScanMs,
                        primaryMetricLabel = "编码 %.1fms · DKEM %.1fms · 回落 %.1fMB".format(
                            avgEncMs,
                            avgScanMs,
                            dropKb / 1024.0
                        ),
                        totalPssDeltaKb = (memPeak.totalPssKb - mem0.totalPssKb).coerceAtLeast(0),
                        nativeRssDeltaKb = (memPeak.vmRssKb - mem0.vmRssKb).coerceAtLeast(0),
                        peakNativeRssKb = memPeak.vmRssKb,
                        unloadedNativeRssDropKb = dropKb,
                        outputText = "索引词数: ${idx.count} (${idx.dim}d, CRC32校验通过)\n" +
                            "查询1 \"$q1\" Top-3: ${fmtTop(top1Labels)}\n" +
                            "查询2 \"$q2\" Top-3: ${fmtTop(top2Labels)}\n" +
                            "卸载后 VmRSS 回落 ${"%.1f".format(dropKb / 1024.0)}MB (PSS ${memPeak.totalPssKb / 1024}→${memAfter.totalPssKb / 1024}MB)",
                        errorMessage = if (passed) null else "语义检出/卸载未达标 (q1Ok=$q1Ok, q2Ok=$q2Ok, unloadOk=$unloadOk)",
                        extraNotes = "${ggufFile.name} · ${embFile.name}"
                    )
                }
            }
        }.getOrElse { err ->
            runCatching { gemmaEmbeddingEngine?.unload() }
            SingleModuleBenchResult(
                moduleId = "embedding_gemma2",
                moduleName = "9. EmbeddingGemma 2 (270M Q8_0 + DKEM 256d)",
                status = BenchStatus.FAILED,
                errorMessage = err.message ?: err::class.java.simpleName
            )
        }
        update(embRes)

        // 10. P12 Xiaomi-OCR-0 (0.8B Q5_K_M + ROI + 词库吸附)
        update(SingleModuleBenchResult("xiaomi_ocr_0", "10. Xiaomi-OCR-0 (0.8B Q5_K_M + ROI + 词库吸附)", BenchStatus.RUNNING))
        val vlmOcrRes = runCatching {
            val ocrModel = registry.resolveOcrModelFile()
            val ocrMmproj = registry.resolveOcrMmprojFile()
            val engine = xiaomiOcrEngine
            if (ocrModel == null || ocrMmproj == null || engine == null) {
                SingleModuleBenchResult(
                    moduleId = "xiaomi_ocr_0",
                    moduleName = "10. Xiaomi-OCR-0 (0.8B Q5_K_M + ROI + 词库吸附)",
                    status = BenchStatus.SKIPPED,
                    extraNotes = "未检测到 Xiaomi-OCR-0 GGUF 或 mmproj（可运行 scripts/push_p8_p9_assets.ps1）"
                )
            } else {
                releaseAllEnginesForAudit()
                val res = OcrBenchmarkRunner.runP12VlmBench(engine)
                val passed = res.fullText.isNotBlank() && res.containsDanishSpecialChars && res.unloadedNativeRssDropKb > 0
                SingleModuleBenchResult(
                    moduleId = "xiaomi_ocr_0",
                    moduleName = "10. Xiaomi-OCR-0 (0.8B Q5_K_M + ROI + 词库吸附)",
                    status = if (passed) BenchStatus.PASSED else BenchStatus.FAILED,
                    loadMs = res.loadMs,
                    inferenceMs = res.recognizeMs,
                    primaryMetricLabel = "推理 %.0fms · æ/ø/å=%s · 回落 %.1fMB".format(
                        res.recognizeMs,
                        if (res.containsDanishSpecialChars) "OK" else "MISS",
                        res.unloadedNativeRssDropKb / 1024.0
                    ),
                    peakNativeRssKb = res.peakNativeRssKb,
                    unloadedNativeRssDropKb = res.unloadedNativeRssDropKb,
                    outputText = "识别正文:\n${res.fullText.take(260)}\n" +
                        "包含丹麦语 æ/ø/å: ${res.containsDanishSpecialChars} | 卸载后 VmRSS 回落 ${"%.1f".format(res.unloadedNativeRssDropKb / 1024.0)}MB " +
                        "(PSS ${res.peakTotalPssKb / 1024}→${res.unloadedTotalPssKb / 1024}MB)",
                    errorMessage = if (passed) null else "Xiaomi-OCR-0 丹麦语字符或卸载回落未达标",
                    extraNotes = "${ocrModel.name} + ${ocrMmproj.name}"
                )
            }
        }.getOrElse { err ->
            runCatching { xiaomiOcrEngine?.unload() }
            SingleModuleBenchResult(
                moduleId = "xiaomi_ocr_0",
                moduleName = "10. Xiaomi-OCR-0 (0.8B Q5_K_M + ROI + 词库吸附)",
                status = BenchStatus.FAILED,
                errorMessage = err.message ?: err::class.java.simpleName
            )
        }
        update(vlmOcrRes)

        FullSuiteOutput(current.toList(), piperAudio)
    }

    private fun loadZhEnAudio(customZhEnAudioUri: Uri?): Pair<com.dkapp.audio.DecodedAudio, String> {
        return if (customZhEnAudioUri != null) {
            WavAudioLoader.decodeUriTo16kMono(context, customZhEnAudioUri) to "自定义中英音频"
        } else {
            WavAudioLoader.loadMediaFromAsset(context, "benchmark/sample_r2t2_zh_en.m4a") to "内置中英混说样本"
        }
    }

    suspend fun runXAsrStreamingBenchmark(
        customZhEnAudioUri: Uri?,
        threads: Int,
        chunkSizeMs: Int,
        onStep: (fixedText: String, provisionalSuffix: String, chunkIdx: Int, chunkMs: Double) -> Unit
    ): ZhEnAsrBenchDetail = withContext(Dispatchers.Default) {
        val xDir = registry.resolveSlotDir(ModelSlot.ASR_XASR)
        requireNotNull(XAsrStreamingEngine.resolveModelFiles(xDir)) {
            "未找到 X-ASR 480ms INT8 模型，请先运行 scripts/download_and_push_zh_en_asr.ps1"
        }
        val (decoded, _) = loadZhEnAudio(customZhEnAudioUri)

        asrEngine.release()
        senseVoiceEngine.release()
        xAsrEngine.release()
        System.gc()
        delay(150)

        benchmarkXAsr(
            modelDir = xDir,
            samples = decoded.samples,
            sampleRate = decoded.sampleRate,
            threads = threads,
            chunkSizeMs = chunkSizeMs,
            onStep = onStep
        )
    }

    suspend fun runSenseVoiceBenchmark(
        customZhEnAudioUri: Uri?,
        threads: Int,
        language: String = "auto"
    ): ZhEnAsrBenchDetail = withContext(Dispatchers.Default) {
        val svDir = registry.resolveSlotDir(ModelSlot.ASR_SENSEVOICE)
        requireNotNull(SenseVoiceAsrEngine.resolveModelFiles(svDir)) {
            "未找到 SenseVoice INT8 模型，请先运行 scripts/download_and_push_zh_en_asr.ps1"
        }
        val (decoded, _) = loadZhEnAudio(customZhEnAudioUri)

        asrEngine.release()
        xAsrEngine.release()
        senseVoiceEngine.release()
        System.gc()
        delay(150)

        benchmarkSenseVoice(
            modelDir = svDir,
            samples = decoded.samples,
            sampleRate = decoded.sampleRate,
            language = language,
            threads = threads
        )
    }

    suspend fun runZhEnComparison(
        customZhEnAudioUri: Uri?,
        threads: Int,
        chunkSizeMs: Int,
        senseVoiceLanguage: String = "auto"
    ): ZhEnAsrComparisonResult = withContext(Dispatchers.Default) {
        val xDir = registry.resolveSlotDir(ModelSlot.ASR_XASR)
        val svDir = registry.resolveSlotDir(ModelSlot.ASR_SENSEVOICE)
        val hasX = XAsrStreamingEngine.resolveModelFiles(xDir) != null
        val hasSv = SenseVoiceAsrEngine.resolveModelFiles(svDir) != null
        if (!hasX && !hasSv) {
            return@withContext ZhEnAsrComparisonResult(
                null,
                null,
                "asr_xasr_zh_en_int8 与 asr_sensevoice_int8 均未导入，请先运行 scripts/download_and_push_zh_en_asr.ps1"
            )
        }

        val (decoded, _) = loadZhEnAudio(customZhEnAudioUri)

        runCatching {
            asrEngine.release()
            mtEngine.release()
            xAsrEngine.release()
            senseVoiceEngine.release()
            System.gc()
            delay(150)

            val xDetail = if (hasX) {
                benchmarkXAsr(
                    modelDir = xDir,
                    samples = decoded.samples,
                    sampleRate = decoded.sampleRate,
                    threads = threads,
                    chunkSizeMs = chunkSizeMs
                )
            } else {
                null
            }
            val svDetail = if (hasSv) {
                benchmarkSenseVoice(
                    modelDir = svDir,
                    samples = decoded.samples,
                    sampleRate = decoded.sampleRate,
                    language = senseVoiceLanguage,
                    threads = threads
                )
            } else {
                null
            }
            ZhEnAsrComparisonResult(xDetail, svDetail)
        }.getOrElse {
            runCatching { xAsrEngine.release() }
            runCatching { senseVoiceEngine.release() }
            ZhEnAsrComparisonResult(null, null, it.message)
        }
    }

    private suspend fun benchmarkXAsr(
        modelDir: File,
        samples: FloatArray,
        sampleRate: Int,
        threads: Int,
        chunkSizeMs: Int,
        onStep: ((fixedText: String, provisionalSuffix: String, chunkIdx: Int, chunkMs: Double) -> Unit)? = null
    ): ZhEnAsrBenchDetail {
        val targetPcm = if (samples.size > sampleRate * 30) {
            samples.copyOf(sampleRate * 30)
        } else {
            samples
        }
        val audioDurationMs = (targetPcm.size * 1000L) / sampleRate.coerceAtLeast(1)

        val memBase = SystemTelemetryCollector.sampleMemory()
        val loadMs = xAsrEngine.load(modelDir = modelDir, numThreads = threads)
        xAsrEngine.startStream()

        val chunkSamples = ((chunkSizeMs.coerceIn(80, 1000) * sampleRate) / 1000).coerceAtLeast(1280)
        val chunkLatencies = mutableListOf<Double>()
        var pureInferMs = 0.0
        var lastFull = ""
        var chunkIdx = 0

        var offset = 0
        while (offset < targetPcm.size) {
            val end = (offset + chunkSamples).coerceAtMost(targetPcm.size)
            val slice = targetPcm.copyOfRange(offset, end)
            val step = xAsrEngine.feedChunk(slice, sampleRate)
            chunkLatencies += step.stepMs
            pureInferMs += step.stepMs
            lastFull = step.fullText
            chunkIdx++
            onStep?.invoke(step.fixedText, step.provisionalSuffix, chunkIdx, step.stepMs)
            offset = end
        }
        val fin = xAsrEngine.finishStream(sampleRate)
        pureInferMs += fin.stepMs
        if (fin.fullText.isNotBlank()) {
            lastFull = fin.fullText
        }
        onStep?.invoke(fin.fixedText, fin.provisionalSuffix, chunkIdx + 1, fin.stepMs)
        val totalInferMs = pureInferMs
        val rtf = if (audioDurationMs > 0L) totalInferMs / audioDurationMs.toDouble() else 0.0

        val memPeak = SystemTelemetryCollector.sampleMemory()
        xAsrEngine.release()
        System.gc()
        mtEngine.trimNativeMemory()
        delay(200)
        val memAfter = SystemTelemetryCollector.sampleMemory()

        return ZhEnAsrBenchDetail(
            engineId = "xasr",
            engineName = "X-ASR 480ms INT8",
            modeLabel = "真流式 · ${chunkSizeMs}ms/块",
            loadMs = loadMs,
            totalInferMs = totalInferMs,
            audioDurationMs = audioDurationMs,
            rtf = rtf,
            chunkLatencyP50Ms = benchPercentile(chunkLatencies, 0.50),
            chunkLatencyP95Ms = benchPercentile(chunkLatencies, 0.95),
            nativeRssDeltaKb = (memPeak.vmRssKb - memBase.vmRssKb).coerceAtLeast(0),
            totalPssDeltaKb = (memPeak.totalPssKb - memBase.totalPssKb).coerceAtLeast(0),
            peakNativeRssKb = memPeak.vmRssKb,
            unloadedNativeRssDropKb = (memPeak.vmRssKb - memAfter.vmRssKb).coerceAtLeast(0),
            outputText = lastFull
        )
    }

    private suspend fun benchmarkSenseVoice(
        modelDir: File,
        samples: FloatArray,
        sampleRate: Int,
        language: String,
        threads: Int
    ): ZhEnAsrBenchDetail {
        val targetPcm = if (samples.size > sampleRate * 30) {
            samples.copyOf(sampleRate * 30)
        } else {
            samples
        }
        val memBase = SystemTelemetryCollector.sampleMemory()
        val loadMs = senseVoiceEngine.load(modelDir = modelDir, language = language, numThreads = threads)
        val decOut = senseVoiceEngine.decode(
            modelDir = modelDir,
            samples = targetPcm,
            language = language,
            sampleRate = sampleRate,
            numThreads = threads
        )
        val memPeak = SystemTelemetryCollector.sampleMemory()
        senseVoiceEngine.release()
        System.gc()
        mtEngine.trimNativeMemory()
        delay(200)
        val memAfter = SystemTelemetryCollector.sampleMemory()

        return ZhEnAsrBenchDetail(
            engineId = "sensevoice",
            engineName = "SenseVoice INT8",
            modeLabel = "离线整段 · lang=$language",
            loadMs = loadMs,
            totalInferMs = decOut.decodeMs,
            audioDurationMs = decOut.audioDurationMs,
            rtf = decOut.rtf,
            chunkLatencyP50Ms = decOut.decodeMs,
            chunkLatencyP95Ms = decOut.decodeMs,
            nativeRssDeltaKb = (memPeak.vmRssKb - memBase.vmRssKb).coerceAtLeast(0),
            totalPssDeltaKb = (memPeak.totalPssKb - memBase.totalPssKb).coerceAtLeast(0),
            peakNativeRssKb = memPeak.vmRssKb,
            unloadedNativeRssDropKb = (memPeak.vmRssKb - memAfter.vmRssKb).coerceAtLeast(0),
            outputText = decOut.text
        )
    }

    private fun benchPercentile(values: List<Double>, q: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val idx = (ceil(q * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    suspend fun runQ4VsQ8Comparison(
        sampleDanishText: String,
        mtThreads: Int
    ): MtComparisonResult = withContext(Dispatchers.Default) {
        val variants = registry.discoverAllGgufVariants()
        val q4File = variants.firstOrNull { it.quantizationTag == "Q4_K_M" }?.file
            ?: variants.firstOrNull { it.quantizationTag.startsWith("Q4") }?.file
        val q8File = variants.firstOrNull { it.quantizationTag == "Q8_0" }?.file
            ?: variants.firstOrNull { it.quantizationTag.startsWith("Q8") }?.file

        if (q4File == null && q8File == null) {
            return@withContext MtComparisonResult(null, null, "mt_hymt3_1.8b 目录内未找到 Q4_K_M 或 Q8_0 GGUF 文件")
        }

        val daText = sampleDanishText.ifBlank {
            "Vi mødes klokken halv fire i uge 42 ved Øresundsbroen, og prisen er fireoghalvfems kroner."
        }
        runCatching {
            mtEngine.release()
            System.gc()
            delay(200)
            val q4Detail = q4File?.let { benchmarkSingleGguf(it, daText, mtThreads) }
            mtEngine.release()
            System.gc()
            delay(200)
            val q8Detail = q8File?.let { benchmarkSingleGguf(it, daText, mtThreads) }
            MtComparisonResult(q4Detail, q8Detail)
        }.getOrElse {
            MtComparisonResult(null, null, it.message)
        }
    }

    private suspend fun benchmarkSingleGguf(
        ggufFile: File,
        sampleDanish: String,
        mtThreads: Int
    ): MtQuantBenchDetail {
        val glossary = listOf(
            MtGlossaryPair("Øresundsbroen", "厄勒海峡大桥"),
            MtGlossaryPair("MitID", "丹麦数字身份")
        )
        val normalizedDanish = DanishEntityEngine.normalizeClockTrapsForMt(sampleDanish)
        val mem0 = SystemTelemetryCollector.sampleMemory()
        val loadMs = mtEngine.load(ggufFile, nCtx = 2048, nThreads = mtThreads)

        val coldRes = mtEngine.translate(
            sourceText = normalizedDanish,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            glossary = glossary,
            usePrefixCache = false,
            maxTokens = 256
        )

        mtEngine.warmupPrefix(HyMt3PromptBuilder.TARGET_CHINESE, glossary)
        val warmRes = mtEngine.translate(
            sourceText = normalizedDanish,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            glossary = glossary,
            usePrefixCache = true,
            maxTokens = 256
        )

        val zhToDa = mtEngine.translate(
            sourceText = "请问去哥本哈根中央车站怎么走？",
            targetLang = HyMt3PromptBuilder.TARGET_DANISH,
            glossary = emptyList(),
            usePrefixCache = false,
            maxTokens = 128
        )
        val mem1 = SystemTelemetryCollector.sampleMemory()

        val tag = ModelRegistry.inferQuantizationTag(ggufFile.name)
        return MtQuantBenchDetail(
            variantTag = tag,
            fileName = ggufFile.name,
            loadMs = loadMs,
            coldTtftMs = coldRes.ttftMs,
            warmTtftMs = warmRes.ttftMs,
            coldTotalMs = coldRes.prefillMs + coldRes.decodeMs,
            warmTotalMs = warmRes.prefillMs + warmRes.decodeMs,
            tokensPerSec = warmRes.tokensPerSec,
            nativeRssDeltaKb = (mem1.vmRssKb - mem0.vmRssKb).coerceAtLeast(0),
            totalPssDeltaKb = (mem1.totalPssKb - mem0.totalPssKb).coerceAtLeast(0),
            daToZhOutput = warmRes.translatedText.ifBlank { coldRes.translatedText },
            zhToDaOutput = zhToDa.translatedText
        )
    }

    /**
     * Hy-MT3-7B 离线上下文精校专项体检（严格互斥：测前释放全套 ASR/CAM++/1.8B MT，测后释放并校验回落）。
     */
    suspend fun runRefine7bSingleBench(mtThreads: Int): SingleModuleBenchResult = withContext(Dispatchers.Default) {
        val variant = registry.resolvePreferredRefine7bGguf()
            ?: return@withContext SingleModuleBenchResult(
                moduleId = "mt_7b",
                moduleName = "9. Hy-MT3-7B 离线精校",
                status = BenchStatus.SKIPPED,
                errorMessage = "未检测到 Hy-MT3-7B GGUF（请运行 scripts/download_and_push_hymt3_7b.ps1 拉取并推送至 mt_hymt3_7b/）"
            )

        try {
            asrEngine.release()
            xAsrEngine.release()
            senseVoiceEngine.release()
            camppEngine.release()
            piperEngine.release()
            mtEngine.release()
            System.gc()
            mtEngine.trimNativeMemory()
            delay(250)

            val memBase = SystemTelemetryCollector.sampleMemory()
            val threads = mtThreads.coerceIn(2, 8)
            val loadMs = mtEngine.load(variant.file, nCtx = 2048, nThreads = threads)
            val prompt = HyMt3PromptBuilder.buildContextRefinementPrompt(
                sourceText = "Vi rykker leveringen til uge 43 ved Øresundsbroen, så budgettet holder.",
                backgroundContext = "[前文·Lars] Kan vi levere i uge 42? Budgettet er stramt i København.",
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                glossary = listOf(
                    MtGlossaryPair("Øresundsbroen", "厄勒海峡大桥"),
                    MtGlossaryPair("København", "哥本哈根")
                )
            )
            val res = mtEngine.translateWithRawPrompt(prompt, maxTokens = 256, priorityHigh = true)
            val memPeak = SystemTelemetryCollector.sampleMemory()

            mtEngine.release()
            System.gc()
            mtEngine.trimNativeMemory()
            delay(250)
            val memAfter = SystemTelemetryCollector.sampleMemory()
            val dropKb = (memPeak.vmRssKb - memAfter.vmRssKb).coerceAtLeast(0)

            SingleModuleBenchResult(
                moduleId = "mt_7b",
                moduleName = "9. Hy-MT3-7B (${variant.quantizationTag} 上下文精校)",
                status = BenchStatus.PASSED,
                loadMs = loadMs,
                inferenceMs = res.prefillMs + res.decodeMs,
                primaryMetricLabel = "TTFT %.0fms · %.1f tok/s · 回落 %.1fMB".format(
                    res.ttftMs,
                    res.tokensPerSec,
                    dropKb / 1024.0
                ),
                totalPssDeltaKb = (memPeak.totalPssKb - memBase.totalPssKb).coerceAtLeast(0),
                nativeRssDeltaKb = (memPeak.vmRssKb - memBase.vmRssKb).coerceAtLeast(0),
                peakNativeRssKb = memPeak.vmRssKb,
                unloadedNativeRssDropKb = dropKb,
                outputText = "模型: ${variant.file.name}\n带上下文精校译文: ${res.translatedText}",
                extraNotes = "${variant.file.name} · ${threads}核"
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SingleModuleBenchResult(
                moduleId = "mt_7b",
                moduleName = "9. Hy-MT3-7B 离线精校",
                status = BenchStatus.FAILED,
                errorMessage = t.message ?: t::class.java.simpleName
            )
        } finally {
            withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { mtEngine.release() }
                System.gc()
                runCatching { mtEngine.trimNativeMemory() }
            }
        }
    }

    /**
     * SM8850 (Oryon) 全链路性能审计与 P9 ASR + P8 Hy-MT3-1.8B 串联实测：
     * - 测前严清常驻模型并保持前后台互斥；
     * - 针对 1.8B 三档（优先 DKApp 版）遍历 threads={2,4,6,8} 与 7B threads={4,6,8}，采集 Prefill/TTFT/Decode P50 & Min、
     *   /proc/self/stat (minflt/majflt)、Total PSS 与 /proc/meminfo (MemAvailable/SwapCached)；
     * - 若使用 Piper 合成奥胡斯生存句音频，先落盘再彻底卸载 Piper，再执行 P9+P8 双段端到端串联测量。
     */
    suspend fun runSm8850FullAuditSuite(
        customAudioUri: Uri? = null,
        preferredPrimaryQuant: String = "Q8_0",
        onProgress: (String) -> Unit
    ): Sm8850AuditSummary = withContext(Dispatchers.Default) {
        val auditSentences = listOf(
            "Billetten til Aarhus H koster 95 kr. (ca. $14 USD) i appen.",
            "Vi mødes klokken halv fire i uge 42 ved Aarhus Universitet, og budgettet er halvfems tusind kroner.",
            "Husk at tjekke ind med dit Rejsekort på Letbanen inden klokken halv ti, ellers får du en bøde på 750 kr.",
            "Hvis du bliver syg efter klokken fire, skal du ringe til Lægevagten i Region Midtjylland før du tager på skadestuen.",
            "Lejligheden på Trøjborg koster syvoghalvfjerds hundrede kroner om måneden plus aconto varme og vand."
        )
        val mtRows = mutableListOf<Sm8850ThreadBenchRow>()
        val e2eRows = mutableListOf<P9P8E2eBenchRow>()
        val notesBuilder = StringBuilder()
        val socName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.orEmpty().ifBlank { Build.HARDWARE.orEmpty() }
        } else {
            Build.HARDWARE.orEmpty()
        }
        Log.i(AUDIT_LOG_TAG, "DEVICE_INFO model=${Build.MODEL} manufacturer=${Build.MANUFACTURER} soc=$socName sdk=${Build.VERSION.SDK_INT}")
        notesBuilder.append("Device=${Build.MODEL} ($socName); ")

        try {
            // Step 1: 1.8B 全部量化档位 (Q8_0 / Q4_K_M / IQ4_XS) x threads {2,4,6,8}
            val raw18b = registry.discoverAllGgufVariants()
            val target18b = raw18b.groupBy { it.quantizationTag }.values.map { it.first() }
            for (variant in target18b) {
                releaseAllEnginesForAudit()
                onProgress("加载 ${variant.file.name} (${variant.quantizationTag})...")
                val loadMs = mtEngine.load(variant.file, nCtx = 2048, nThreads = 4)
                for (t in listOf(2, 4, 6, 8)) {
                    onProgress("压测 ${variant.quantizationTag} · ${t} 核 (5句)...")
                    val row = benchmarkMtMatrixRow(
                        modelFile = variant.file,
                        quantTag = variant.quantizationTag,
                        loadMs = loadMs,
                        threads = t,
                        sentences = auditSentences
                    )
                    mtRows += row
                    Log.i(
                        AUDIT_LOG_TAG,
                        "MT_ROW model=${row.modelName} quant=${row.quantTag} threads=${row.threads} " +
                            "loadMs=${"%.1f".format(row.loadMs)} prefillMs=${"%.1f".format(row.avgPrefillMs)} " +
                            "prefillTps=${"%.1f".format(row.avgPrefillTps)} ttftMs=${"%.1f".format(row.avgTtftMs)} " +
                            "decodeP50=${"%.1f".format(row.decodeTpsP50)} decodeMin=${"%.1f".format(row.decodeTpsMin)} " +
                            "dMinflt=${row.deltaMinflt} dMajflt=${row.deltaMajflt} pssMb=${"%.1f".format(row.totalPssMb)} " +
                            "vmRssMb=${"%.1f".format(row.vmRssMb)} memAvailMb=${"%.0f".format(row.memAvailableMb)} " +
                            "swapCachedMb=${"%.1f".format(row.swapCachedMb)} dollarOut=\"${row.sampleDollarOutput}\""
                    )
                }
            }

            // Step 2: 7B 全部已部署变体（Q4_K_M / Q6_K / Q8_0 等）换页与带宽上限排查
            val refine7bVariants = registry.discoverAllRefine7bGgufVariants()
            if (refine7bVariants.isNotEmpty()) {
                val sample7b = auditSentences.take(3)
                for (refine7b in refine7bVariants) {
                    releaseAllEnginesForAudit()
                    val availBytes = SystemMemoryProbe.readAvailablePhysicalBytes(context)
                    if (availBytes > 0L && availBytes < refine7b.sizeBytes + 1_200_000_000L) {
                        val availMb = availBytes / (1024 * 1024)
                        val fileMb = refine7b.sizeBytes / (1024 * 1024)
                        notesBuilder.append("跳过 7B ${refine7b.quantizationTag}（可用物理内存 ${availMb}MB 不足文件 ${fileMb}MB + 1200MB 安全余量）；")
                        Log.w(AUDIT_LOG_TAG, "SKIP_7B quant=${refine7b.quantizationTag} availMb=$availMb fileMb=$fileMb")
                        continue
                    }
                    onProgress("加载 7B ${refine7b.quantizationTag} (${refine7b.file.name}) 做换页与核数审计...")
                    val load7bMs = mtEngine.load(refine7b.file, nCtx = 2048, nThreads = 4)
                    for (t in listOf(4, 6, 8)) {
                        onProgress("压测 7B ${refine7b.quantizationTag} · ${t} 核...")
                        val row = benchmarkMtMatrixRow(
                            modelFile = refine7b.file,
                            quantTag = "7B_${refine7b.quantizationTag}",
                            loadMs = load7bMs,
                            threads = t,
                            sentences = sample7b
                        )
                        mtRows += row
                        Log.i(
                            AUDIT_LOG_TAG,
                            "MT_7B_ROW model=${row.modelName} quant=${row.quantTag} threads=${row.threads} " +
                                "loadMs=${"%.1f".format(row.loadMs)} prefillMs=${"%.1f".format(row.avgPrefillMs)} " +
                                "prefillTps=${"%.1f".format(row.avgPrefillTps)} ttftMs=${"%.1f".format(row.avgTtftMs)} " +
                                "decodeP50=${"%.1f".format(row.decodeTpsP50)} decodeMin=${"%.1f".format(row.decodeTpsMin)} " +
                                "dMinflt=${row.deltaMinflt} dMajflt=${row.deltaMajflt} pssMb=${"%.1f".format(row.totalPssMb)} " +
                                "vmRssMb=${"%.1f".format(row.vmRssMb)} memAvailMb=${"%.0f".format(row.memAvailableMb)} " +
                                "swapCachedMb=${"%.1f".format(row.swapCachedMb)}"
                        )
                    }
                }
            } else {
                notesBuilder.append("设备端未检测到 mt_hymt3_7b GGUF；")
            }

            // Step 3: 准备 Piper 奥胡斯生存句音频 -> 落盘后彻底卸载 Piper，防止污染 P9+P8 PSS
            releaseAllEnginesForAudit()
            val piperWavFile = File(context.cacheDir, "bench_aarhus_piper.wav")
            val ttsDir = registry.resolveSlotDir(ModelSlot.TTS)
            if (PiperTtsEngine.resolveModelFiles(ttsDir) != null) {
                onProgress("生成 Piper 奥胡斯生存句标准测试音频...")
                piperEngine.load(ttsDir, numThreads = 2)
                val syn = piperEngine.synthesize(
                    "Aarhus Universitet, Rejsekort, Lægevagten, vi mødes klokken halv ti, og billetten koster femoghalvfems kroner."
                )
                if (syn.samples.isNotEmpty()) {
                    write16kMonoWav(syn.samples, syn.sampleRate, piperWavFile)
                }
                piperEngine.release()
                System.gc()
                mtEngine.trimNativeMemory()
                delay(250)
            }

            // Step 4: P9 pianissimo-da INT8 + P8 1.8B 端到端串联
            val asrDir = registry.resolveSlotDir(ModelSlot.ASR)
            val primaryMt = registry.resolvePreferredGguf(preferredPrimaryQuant)
            if (PianissimoAsrEngine.resolveModelFiles(asrDir) != null && primaryMt != null) {
                onProgress("加载 P9 ASR + P8 ${primaryMt.quantizationTag} 串联测试...")
                val asrThreads = 4
                val e2eMtThreads = 4
                asrEngine.load(asrDir, asrThreads)
                mtEngine.load(primaryMt.file, nCtx = 2048, nThreads = e2eMtThreads)
                mtEngine.warmupPrefix(HyMt3PromptBuilder.TARGET_CHINESE, emptyList())

                val clips = buildList {
                    runCatching { WavAudioLoader.loadFromAsset(context, "benchmark/sample_da_speech.wav") }
                        .getOrNull()?.let { add("builtin:sample_da_speech.wav" to it) }
                    if (piperWavFile.isFile && piperWavFile.length() > 44L) {
                        runCatching { WavAudioLoader.decodeUriTo16kMono(context, Uri.fromFile(piperWavFile)) }
                            .getOrNull()?.let { add("piper:aarhus_survival.wav" to it) }
                    }
                    val extCustom = registry.externalModelsRoot()?.let { File(it, "bench_custom_da.wav") }
                        ?.takeIf { it.isFile && it.length() > 44L }
                    val extraUri = customAudioUri ?: extCustom?.let { Uri.fromFile(it) }
                    if (extraUri != null) {
                        runCatching { WavAudioLoader.decodeUriTo16kMono(context, extraUri) }
                            .getOrNull()?.let { add("custom:${extraUri.lastPathSegment ?: "audio.wav"}" to it) }
                    }
                }

                for ((clipLabel, decoded) in clips) {
                    onProgress("P9+P8 串联: $clipLabel...")
                    val pcm = if (decoded.samples.size > 16_000 * 30) {
                        decoded.samples.copyOf(16_000 * 30)
                    } else {
                        decoded.samples
                    }
                    val decOut = asrEngine.decode(asrDir, pcm, decoded.sampleRate, asrThreads)
                    val mtInput = if (decOut.text.isNotBlank()) {
                        DanishEntityEngine.normalizeClockTrapsForMt(decOut.text)
                    } else {
                        "Vi mødes klokken halv ti ved Aarhus Universitet."
                    }
                    val mtRes = mtEngine.translate(
                        sourceText = mtInput,
                        targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                        glossary = emptyList(),
                        usePrefixCache = true,
                        maxTokens = 256,
                        priorityHigh = true
                    )
                    val memNow = SystemTelemetryCollector.sampleMemory()
                    val firstTokMs = decOut.decodeMs + mtRes.ttftMs
                    val totalE2eMs = decOut.decodeMs + mtRes.prefillMs + mtRes.decodeMs
                    val row = P9P8E2eBenchRow(
                        clipLabel = clipLabel,
                        audioDurationMs = decOut.audioDurationMs,
                        asrMs = decOut.decodeMs,
                        asrRtf = decOut.rtf,
                        recognizedText = decOut.text,
                        mtQuantTag = primaryMt.quantizationTag,
                        mtThreads = e2eMtThreads,
                        mtPrefillMs = mtRes.prefillMs,
                        mtTtftMs = mtRes.ttftMs,
                        mtDecodeMs = mtRes.decodeMs,
                        mtTps = mtRes.tokensPerSec,
                        firstTokenE2eMs = firstTokMs,
                        totalE2eMs = totalE2eMs,
                        translatedText = mtRes.translatedText,
                        totalPssMb = memNow.totalPssKb / 1024.0,
                        vmRssMb = memNow.vmRssKb / 1024.0
                    )
                    e2eRows += row
                    Log.i(
                        AUDIT_LOG_TAG,
                        "E2E_ROW clip=${row.clipLabel} durMs=${row.audioDurationMs} asrMs=${"%.1f".format(row.asrMs)} " +
                            "rtf=${"%.4f".format(row.asrRtf)} mtQuant=${row.mtQuantTag} mtPrefillMs=${"%.1f".format(row.mtPrefillMs)} " +
                            "mtTtftMs=${"%.1f".format(row.mtTtftMs)} mtDecodeMs=${"%.1f".format(row.mtDecodeMs)} " +
                            "mtTps=${"%.1f".format(row.mtTps)} firstTokenMs=${"%.1f".format(row.firstTokenE2eMs)} " +
                            "totalE2eMs=${"%.1f".format(row.totalE2eMs)} pssMb=${"%.1f".format(row.totalPssMb)} " +
                            "vmRssMb=${"%.1f".format(row.vmRssMb)} asrText=\"${row.recognizedText}\" mtText=\"${row.translatedText}\""
                    )
                }
            } else {
                notesBuilder.append("P9 ASR 或 P8 1.8B 槽位未就绪，跳过串联实测；")
            }

            val rows18b = mtRows.filter { !it.quantTag.startsWith("7B_") }
            val primaryRows = rows18b.filter { it.quantTag == preferredPrimaryQuant }.ifEmpty { rows18b }
            val bestIdleRow = primaryRows.maxByOrNull { it.decodeTpsP50 }
            val bestIdleThreads = (bestIdleRow?.threads ?: 6).coerceIn(4, 8)
            val recThreads = 4

            Log.i(
                AUDIT_LOG_TAG,
                "AUDIT_SUMMARY recThreads=$recThreads idleThreads=$bestIdleThreads " +
                    "bestModel=${bestIdleRow?.modelName ?: "none"} bestP50=${"%.1f".format(bestIdleRow?.decodeTpsP50 ?: 0.0)}"
            )
            Sm8850AuditSummary(
                mtRows = mtRows,
                e2eRows = e2eRows,
                recommendedRecordingThreads = recThreads,
                recommendedIdleThreads = bestIdleThreads,
                notes = notesBuilder.toString().trim()
            )
        } finally {
            withContext(kotlinx.coroutines.NonCancellable) {
                releaseAllEnginesForAudit()
            }
        }
    }

    private suspend fun benchmarkMtMatrixRow(
        modelFile: File,
        quantTag: String,
        loadMs: Double,
        threads: Int,
        sentences: List<String>
    ): Sm8850ThreadBenchRow {
        mtEngine.setThreads(threads)
        mtEngine.warmupPrefix(HyMt3PromptBuilder.TARGET_CHINESE, emptyList())
        val pf0 = SystemTelemetryCollector.samplePageFaultsAndMemInfo()
        val prefillMsList = mutableListOf<Double>()
        val prefillTpsList = mutableListOf<Double>()
        val ttftMsList = mutableListOf<Double>()
        val decodeTpsList = mutableListOf<Double>()
        var dollarOut = ""

        sentences.forEachIndexed { idx, s ->
            val normalized = DanishEntityEngine.normalizeClockTrapsForMt(s)
            val res = mtEngine.translate(
                sourceText = normalized,
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                glossary = emptyList(),
                usePrefixCache = true,
                maxTokens = 192,
                priorityHigh = true
            )
            if (idx == 0) {
                dollarOut = res.translatedText
            }
            prefillMsList += res.prefillMs
            if (res.prefillMs > 0.0) {
                prefillTpsList += (res.promptTokens * 1000.0) / res.prefillMs
            }
            ttftMsList += res.ttftMs
            decodeTpsList += res.tokensPerSec
        }
        val pf1 = SystemTelemetryCollector.samplePageFaultsAndMemInfo()
        val mem = SystemTelemetryCollector.sampleMemory()
        val sortedTps = decodeTpsList.sorted()
        val p50Tps = if (sortedTps.isEmpty()) 0.0 else sortedTps[sortedTps.size / 2]
        val minTps = sortedTps.firstOrNull() ?: 0.0

        return Sm8850ThreadBenchRow(
            modelName = modelFile.name,
            quantTag = quantTag,
            threads = threads,
            loadMs = loadMs,
            avgPrefillMs = prefillMsList.averageOrZero(),
            avgPrefillTps = prefillTpsList.averageOrZero(),
            avgTtftMs = ttftMsList.averageOrZero(),
            decodeTpsP50 = p50Tps,
            decodeTpsMin = minTps,
            deltaMinflt = (pf1.minflt - pf0.minflt).coerceAtLeast(0L),
            deltaMajflt = (pf1.majflt - pf0.majflt).coerceAtLeast(0L),
            totalPssMb = mem.totalPssKb / 1024.0,
            vmRssMb = mem.vmRssKb / 1024.0,
            memAvailableMb = pf1.memAvailableKb / 1024.0,
            swapCachedMb = pf1.swapCachedKb / 1024.0,
            sampleDollarOutput = dollarOut
        )
    }

    private suspend fun releaseAllEnginesForAudit() {
        runCatching { asrEngine.release() }
        runCatching { xAsrEngine.release() }
        runCatching { senseVoiceEngine.release() }
        runCatching { camppEngine.release() }
        runCatching { piperEngine.release() }
        runCatching { mtEngine.release() }
        runCatching { gemmaEmbeddingEngine?.unload() }
        runCatching { xiaomiOcrEngine?.unload() }
        System.gc()
        runCatching { mtEngine.trimNativeMemory() }
        delay(250)
    }

    private fun List<Double>.averageOrZero(): Double = if (isEmpty()) 0.0 else sum() / size

    companion object {
        const val AUDIT_LOG_TAG = "DKAppAuditBench"
    }

    private fun write16kMonoWav(samples: FloatArray, srcRate: Int, outFile: File) {
        val dstRate = 16_000
        val resampled = if (srcRate == dstRate) {
            samples
        } else {
            val ratio = srcRate.toDouble() / dstRate.toDouble()
            val outLen = (samples.size / ratio).toInt().coerceAtLeast(1)
            FloatArray(outLen) { i ->
                val p = i * ratio
                val i0 = p.toInt().coerceIn(0, samples.lastIndex)
                val i1 = min(i0 + 1, samples.lastIndex)
                val frac = (p - i0).toFloat()
                samples[i0] * (1f - frac) + samples[i1] * frac
            }
        }
        val dataSize = resampled.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + dataSize)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(dstRate)
            putInt(dstRate * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray())
            putInt(dataSize)
        }
        val pcm = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
        for (f in resampled) {
            pcm.putShort((f.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        }
        outFile.parentFile?.mkdirs()
        FileOutputStream(outFile).use { fos ->
            fos.write(header.array())
            fos.write(pcm.array())
        }
    }
}
