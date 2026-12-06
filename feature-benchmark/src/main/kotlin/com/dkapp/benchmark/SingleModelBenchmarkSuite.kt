package com.dkapp.benchmark

import android.content.Context
import android.net.Uri
import com.dkapp.asr.CamppSpeakerEngine
import com.dkapp.asr.PianissimoAsrEngine
import com.dkapp.asr.PiperTtsEngine
import com.dkapp.asr.SenseVoiceAsrEngine
import com.dkapp.asr.SileroVadEngine
import com.dkapp.asr.TtsSynthesisResult
import com.dkapp.asr.XAsrStreamingEngine
import com.dkapp.audio.WavAudioLoader
import com.dkapp.data.export.BenchStatus
import com.dkapp.data.export.MtComparisonResult
import com.dkapp.data.export.MtQuantBenchDetail
import com.dkapp.data.export.SingleModuleBenchResult
import com.dkapp.data.export.ZhEnAsrBenchDetail
import com.dkapp.data.export.ZhEnAsrComparisonResult
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.model.ModelSlot
import com.dkapp.nlp.DanishEntityEngine
import com.dkapp.mt.HyMt3Engine
import com.dkapp.mt.HyMt3PromptBuilder
import com.dkapp.mt.MtGlossaryPair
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
    private val piperEngine: PiperTtsEngine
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

        val tag = when {
            ggufFile.name.contains("Q8_0", ignoreCase = true) -> "Q8_0"
            ggufFile.name.contains("Q4_K_M", ignoreCase = true) -> "Q4_K_M"
            else -> ggufFile.nameWithoutExtension
        }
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
            val threads = mtThreads.coerceIn(2, 6)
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
        } catch (t: Throwable) {
            SingleModuleBenchResult(
                moduleId = "mt_7b",
                moduleName = "9. Hy-MT3-7B 离线精校",
                status = BenchStatus.FAILED,
                errorMessage = t.message ?: t::class.java.simpleName
            )
        } finally {
            runCatching { mtEngine.release() }
            System.gc()
            runCatching { mtEngine.trimNativeMemory() }
        }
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
