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
import com.dkapp.mt.EngineLease
import com.dkapp.mt.GemmaEmbeddingEngine
import com.dkapp.mt.ClockReviewRequired
import com.dkapp.mt.HyMt3Engine
import com.dkapp.mt.NumberReviewRequired
import com.dkapp.mt.TranslationReviewRequired
import com.dkapp.mt.WeekReviewRequired
import com.dkapp.mt.HyMt3PromptBuilder
import com.dkapp.mt.MtGlossaryPair
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.XiaomiOcrEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
    private val vlmOcrPipeline: DanishVlmOcrPipeline? = null,
    private val parakeet110mEngine: Parakeet110mFp32AsrEngine = Parakeet110mFp32AsrEngine()
) {

    suspend fun runAll(
        customAudioUri: Uri?,
        customImageUri: Uri?,
        selectedGgufFile: File?,
        asrThreads: Int,
        mtThreads: Int,
        camppThreads: Int,
        customZhEnAudioUri: Uri? = null,
        benchmarkLease: EngineLease? = null,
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
            check(decoded.samples.isNotEmpty()) { "音频样本为空" }
            val mem0 = SystemTelemetryCollector.sampleMemory()
            val loadMs = vadEngine.load(context.assets)
            val vadOut = vadEngine.detectSegments(context.assets, decoded.samples, decoded.sampleRate)
            val mem1 = SystemTelemetryCollector.sampleMemory()
            val hasSpeechSegments = vadOut.segments.isNotEmpty()
            val segSummary = vadOut.segments.joinToString("\n") {
                "  • [${it.startMs}ms - ${it.endMs}ms] (${it.samples.size} samples)"
            }.ifEmpty { "  <未检测到人声片段（可能为纯静音或漏检，不记为通过）>" }
            SingleModuleBenchResult(
                moduleId = "vad",
                moduleName = "1. Silero VAD v5",
                status = if (hasSpeechSegments) BenchStatus.PASSED else BenchStatus.SKIPPED,
                loadMs = loadMs + vadOut.loadMs,
                inferenceMs = vadOut.inferenceMs,
                primaryMetricLabel = "RTF %.4f · %d段".format(vadOut.rtf, vadOut.segments.size),
                totalPssDeltaKb = (mem1.totalPssKb - mem0.totalPssKb).coerceAtLeast(0),
                nativeRssDeltaKb = (mem1.vmRssKb - mem0.vmRssKb).coerceAtLeast(0),
                peakNativeRssKb = mem1.vmRssKb,
                outputText = "音频时长 ${vadOut.audioDurationMs}ms, 切分 ${vadOut.segments.size} 段:\n$segSummary",
                extraNotes = if (hasSpeechSegments) "" else "证据不足：未检测到人声片段",
                errorMessage = if (hasSpeechSegments) null else "证据不足：未检测到人声片段，未记为通过"
            )
        }.getOrElse {
            SingleModuleBenchResult("vad", "1. Silero VAD v5", BenchStatus.FAILED, errorMessage = it.message)
        }
        update(vadRes)

        // 2. KlangAI/pianissimo-da INT8 ASR
        update(SingleModuleBenchResult("asr", "2. pianissimo-da INT8 ASR", BenchStatus.RUNNING))
        var asrActualDanishText: String? = null
        val asrRes = runCatching {
            check(decoded.samples.isNotEmpty()) { "音频样本为空" }
            val asrDir = registry.resolveSlotDir(ModelSlot.ASR)
            parakeet110mEngine.release()
            xAsrEngine.release()
            senseVoiceEngine.release()
            val mem0 = SystemTelemetryCollector.sampleMemory()
            val loadMs = asrEngine.load(asrDir, asrThreads)
            val targetPcm = if (decoded.samples.size > 16_000 * 30) {
                decoded.samples.copyOf(16_000 * 30)
            } else {
                decoded.samples
            }
            val decOut = asrEngine.decode(asrDir, targetPcm, decoded.sampleRate, asrThreads)
            val mem1 = SystemTelemetryCollector.sampleMemory()
            val isNonBlank = decOut.text.isNotBlank()
            if (isNonBlank) {
                asrActualDanishText = decOut.text
            }
            val entities = if (isNonBlank) DanishEntityEngine.extractEntities(decOut.text) else emptyList()
            val entitySummary = if (entities.isEmpty()) "无触发实体" else entities.joinToString(", ") {
                "${it.normalizedDisplay}${it.cnyApprox?.let { c -> " ($c)" } ?: ""}"
            }
            SingleModuleBenchResult(
                moduleId = "asr",
                moduleName = "2. pianissimo-da INT8 ASR",
                status = if (isNonBlank) BenchStatus.PASSED else BenchStatus.FAILED,
                loadMs = loadMs,
                inferenceMs = decOut.decodeMs,
                primaryMetricLabel = if (isNonBlank) {
                    "RTF %.4f · %d核".format(decOut.rtf, asrThreads)
                } else {
                    "空输出 · RTF %.4f · %d核".format(decOut.rtf, asrThreads)
                },
                totalPssDeltaKb = (mem1.totalPssKb - mem0.totalPssKb).coerceAtLeast(0),
                nativeRssDeltaKb = (mem1.vmRssKb - mem0.vmRssKb).coerceAtLeast(0),
                peakNativeRssKb = mem1.vmRssKb,
                outputText = "丹麦语转写: \"${decOut.text.ifBlank { "<空输出>" }}\"\n实体解析: $entitySummary" +
                    if (isNonBlank) "" else "\n状态说明: ASR 返回空输出，未冒充为预设句送入 MT",
                errorMessage = if (isNonBlank) null else "ASR 返回空输出（请确认导入真实丹麦语人声 WAV）",
                extraNotes = "置信度 %.2f · 音频 %dms".format(decOut.estimatedConfidence, decOut.audioDurationMs)
            )
        }.getOrElse {
            SingleModuleBenchResult("asr", "2. pianissimo-da INT8 ASR", BenchStatus.FAILED, errorMessage = it.message)
        }
        update(asrRes)

        // 3. CAM++ 声纹特征提取
        update(SingleModuleBenchResult("campp", "3. CAM++ 向量有效性与短句保护（未验身份）", BenchStatus.RUNNING))
        val camppRes = runCatching {
            check(decoded.samples.isNotEmpty()) { "音频样本为空" }
            val spkDir = registry.resolveSlotDir(ModelSlot.SPEAKER)
            val mem0 = SystemTelemetryCollector.sampleMemory()
            val loadMs = camppEngine.load(spkDir, camppThreads)
            val minSegSamples = (decoded.sampleRate * 0.8).toInt().coerceAtLeast(1)
            val abComparable = decoded.samples.size >= minSegSamples * 2
            val embA = if (abComparable) {
                val half = decoded.samples.size / 2
                val sliceA = decoded.samples.copyOfRange(0, half)
                camppEngine.extractEmbedding(spkDir, sliceA, decoded.sampleRate, camppThreads)
            } else null
            val embB = if (abComparable) {
                val half = decoded.samples.size / 2
                val sliceB = decoded.samples.copyOfRange(half, decoded.samples.size)
                camppEngine.extractEmbedding(spkDir, sliceB, decoded.sampleRate, camppThreads)
            } else null
            // 短句(<0.8s)保护规则单独校验，不与有效向量或相似度混判
            val shortLen = min(decoded.samples.size, (decoded.sampleRate * 0.5).toInt().coerceAtLeast(1))
            val shortGuardChecked = shortLen < minSegSamples
            val shortGuard = if (shortGuardChecked) {
                camppEngine.extractEmbedding(spkDir, decoded.samples.copyOf(shortLen), decoded.sampleRate, camppThreads)
            } else null
            val mem1 = SystemTelemetryCollector.sampleMemory()
            val outcome = evaluateCamppCheck(
                embA = embA?.embedding,
                embB = embB?.embedding,
                abComparable = abComparable,
                shortGuardChecked = shortGuardChecked,
                shortGuardEmbedding = shortGuard?.embedding,
                shortGuardSkippedReason = shortGuard?.skippedReason,
                similarityFn = { a, b -> CamppSpeakerEngine.cosineSimilarity(a, b) }
            )
            val simText = outcome.similarity?.let { "%.4f".format(it) } ?: "不可用"
            val shortText = when {
                !shortGuardChecked -> "未校验（音频不足以构造 <0.8s 样本）"
                outcome.shortGuardOk -> "通过（已跳过: ${shortGuard?.skippedReason}）"
                else -> "失败（未跳过，embeddingNonNull=${shortGuard?.embedding != null}, reason=${shortGuard?.skippedReason ?: "null"}）"
            }
            val inferMs = (embA?.extractMs ?: 0.0) + (embB?.extractMs ?: 0.0)
            SingleModuleBenchResult(
                moduleId = "campp",
                moduleName = "3. CAM++ 向量有效性与短句保护（未验身份）",
                status = outcome.status,
                loadMs = loadMs,
                inferenceMs = inferMs,
                primaryMetricLabel = if (outcome.similarity != null) {
                    "dim=${outcome.vectorDim} · sim=%.3f".format(outcome.similarity)
                } else {
                    "dim=${outcome.vectorDim} · sim=N/A"
                },
                totalPssDeltaKb = (mem1.totalPssKb - mem0.totalPssKb).coerceAtLeast(0),
                nativeRssDeltaKb = (mem1.vmRssKb - mem0.vmRssKb).coerceAtLeast(0),
                peakNativeRssKb = mem1.vmRssKb,
                outputText = buildString {
                    appendLine("片段A/B 余弦相似度: $simText (dim=${outcome.vectorDim}, 可比=${outcome.abComparable})")
                    appendLine("短句(<0.8s)保护单列: $shortText")
                    if (outcome.issues.isNotEmpty()) {
                        appendLine("问题: ${outcome.issues.joinToString("; ")}")
                    }
                    if (outcome.notes.isNotEmpty()) {
                        append("说明: ${outcome.notes.joinToString("; ")}")
                    }
                },
                errorMessage = outcome.issues.joinToString("; ").ifBlank {
                    if (outcome.status == BenchStatus.SKIPPED) outcome.notes.joinToString("; ") else null
                },
                extraNotes = outcome.notes.joinToString(" · ")
            )
        }.getOrElse {
            SingleModuleBenchResult("campp", "3. CAM++ 向量有效性与短句保护（未验身份）", BenchStatus.FAILED, errorMessage = it.message)
        }
        update(camppRes)

        // 4. Hy-MT3-1.8B GGUF
        update(SingleModuleBenchResult("mt", "4. Hy-MT3-1.8B 离线翻译", BenchStatus.RUNNING))
        val mtRes = runCatching {
            val overview = registry.scanOverview(selectedGgufFile?.absolutePath)
            val gguf = selectedGgufFile
                ?: overview.selectedGgufPath?.let { File(it) }
                ?: error("未找到 Hy-MT3-1.8B *.gguf 模型")
            val mtInputText = asrActualDanishText ?: CANONICAL_WEEK42_SAMPLE_DA
            val mtInputSource = if (asrActualDanishText != null) {
                "ASR实际转写"
            } else {
                "内置第42周基准句（ASR空输出或失败，未冒充转写）"
            }
            val detail = benchmarkSingleGguf(
                ggufFile = gguf,
                sampleDanish = mtInputText,
                mtThreads = mtThreads,
                inputSourceLabel = mtInputSource
            )
            val eval = evaluateMtQuantDetail(
                coldUsedPrefixCache = detail.coldUsedPrefixCache,
                coldOutput = detail.coldDaToZhOutput,
                warmOutput = detail.daToZhOutput,
                zhToDaOutput = detail.zhToDaOutput
            )
            val memNow = SystemTelemetryCollector.sampleMemory()
            SingleModuleBenchResult(
                moduleId = "mt",
                moduleName = "4. Hy-MT3-1.8B (${detail.variantTag})",
                status = if (eval.passed) BenchStatus.PASSED else BenchStatus.FAILED,
                loadMs = detail.loadMs,
                inferenceMs = detail.warmTotalMs,
                primaryMetricLabel = if (eval.passed) {
                    "TTFT %.0fms · %.1f tok/s".format(detail.warmTtftMs, detail.tokensPerSec)
                } else {
                    "未通过 · TTFT %.0fms · %.1f tok/s".format(detail.warmTtftMs, detail.tokensPerSec)
                },
                totalPssDeltaKb = detail.totalPssDeltaKb,
                nativeRssDeltaKb = detail.nativeRssDeltaKb,
                peakNativeRssKb = memNow.vmRssKb,
                outputText = buildString {
                    val normalizedForMt = HyMt3Engine.prepareMtSource(mtInputText.trim(), HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA)
                    appendLine("输入来源: ${detail.inputSourceLabel}")
                    appendLine("实际送入原文: ${detail.sentDanishSource}")
                    appendLine("MT预归一化送入: ${if (normalizedForMt != mtInputText.trim()) normalizedForMt else "（与原文一致）"}")
                    appendLine("丹→中 (冷启动, usedPrefixCache=${detail.coldUsedPrefixCache}, TTFT=${"%.1f".format(detail.coldTtftMs)}ms): ${detail.coldDaToZhOutput.ifBlank { "<空输出>" }}")
                    appendLine("丹→中 (第二次, usedPrefixCache=${detail.warmUsedPrefixCache}, 复用 ${detail.cachedPrefixTokens} 词元, TTFT=${"%.1f".format(detail.warmTtftMs)}ms): ${detail.daToZhOutput.ifBlank { "<空输出>" }}")
                    appendLine("中→丹 实际送入: ${detail.sentZhToDaSource}")
                    append("中→丹 实际返回: ${detail.zhToDaOutput.ifBlank { "<空输出>" }}")
                },
                errorMessage = if (eval.passed) null else eval.issues.joinToString("; "),
                extraNotes = "${detail.fileName} · ${mtThreads}核 · ${detail.inputSourceLabel}"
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
            val nonBlank = out.fullText.isNotBlank()
            SingleModuleBenchResult(
                moduleId = "ocr",
                moduleName = "6. ML Kit Latin 离线 OCR",
                status = if (nonBlank) BenchStatus.SKIPPED else BenchStatus.FAILED,
                loadMs = out.initMs,
                inferenceMs = out.recognizeMs,
                primaryMetricLabel = if (nonBlank) {
                    "${out.candidateProperNouns.size} 专名候选 · æøå=${out.containsDanishLetters}"
                } else {
                    "空输出"
                },
                totalPssDeltaKb = out.totalPssDeltaKb,
                nativeRssDeltaKb = out.nativeRssDeltaKb,
                peakNativeRssKb = memNow.vmRssKb,
                outputText = "专名候选: ${out.candidateProperNouns.joinToString(", ")}\n完整识别文本:\n${out.fullText.ifBlank { "<空输出>" }}",
                errorMessage = if (nonBlank) null else "ML Kit OCR 返回空文本",
                extraNotes = "仅运行与非空检查；无基准真值（待固定原图核对）"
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
                parakeet110mEngine.release()
                senseVoiceEngine.release()
                mtEngine.release()
                System.gc()
                delay(150)

                val (zhEnAudio, audioLabel) = loadZhEnAudio(customZhEnAudioUri)
                check(zhEnAudio.samples.isNotEmpty()) { "中英测试音频为空" }
                val detail = benchmarkXAsr(
                    modelDir = xDir,
                    samples = zhEnAudio.samples,
                    sampleRate = zhEnAudio.sampleRate,
                    threads = asrThreads,
                    chunkSizeMs = 160
                )
                val nonBlank = detail.outputText.isNotBlank()
                SingleModuleBenchResult(
                    moduleId = "xasr",
                    moduleName = "7. X-ASR 480ms 中英流式 (含卸载回落)",
                    status = if (nonBlank) BenchStatus.PASSED else BenchStatus.FAILED,
                    loadMs = detail.loadMs,
                    inferenceMs = detail.totalInferMs,
                    primaryMetricLabel = if (nonBlank) {
                        "RTF %.4f · P50 %.1fms · 回落 %.1fMB".format(
                            detail.rtf,
                            detail.chunkLatencyP50Ms,
                            detail.unloadedNativeRssDropKb / 1024.0
                        )
                    } else {
                        "空输出 · RTF %.4f · 回落 %.1fMB".format(
                            detail.rtf,
                            detail.unloadedNativeRssDropKb / 1024.0
                        )
                    },
                    totalPssDeltaKb = detail.totalPssDeltaKb,
                    nativeRssDeltaKb = detail.nativeRssDeltaKb,
                    peakNativeRssKb = detail.peakNativeRssKb,
                    unloadedNativeRssDropKb = detail.unloadedNativeRssDropKb,
                    outputText = "音频源: $audioLabel (${detail.audioDurationMs}ms)\n中英转写: \"${detail.outputText.ifBlank { "<空输出>" }}\"\n资源释放(独立报告): 回落 ${"%.1f".format(detail.unloadedNativeRssDropKb / 1024.0)}MB (阈值未配置)",
                    errorMessage = if (nonBlank) null else "X-ASR 返回空输出",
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
                parakeet110mEngine.release()
                xAsrEngine.release()
                mtEngine.release()
                System.gc()
                delay(150)

                val (zhEnAudio, audioLabel) = loadZhEnAudio(customZhEnAudioUri)
                check(zhEnAudio.samples.isNotEmpty()) { "中英测试音频为空" }
                val detail = benchmarkSenseVoice(
                    modelDir = svDir,
                    samples = zhEnAudio.samples,
                    sampleRate = zhEnAudio.sampleRate,
                    language = "auto",
                    threads = asrThreads
                )
                val nonBlank = detail.outputText.isNotBlank()
                SingleModuleBenchResult(
                    moduleId = "sensevoice",
                    moduleName = "8. SenseVoice INT8 中英 (含卸载回落)",
                    status = if (nonBlank) BenchStatus.PASSED else BenchStatus.FAILED,
                    loadMs = detail.loadMs,
                    inferenceMs = detail.totalInferMs,
                    primaryMetricLabel = if (nonBlank) {
                        "RTF %.4f · %.0fms · 回落 %.1fMB".format(
                            detail.rtf,
                            detail.totalInferMs,
                            detail.unloadedNativeRssDropKb / 1024.0
                        )
                    } else {
                        "空输出 · RTF %.4f · 回落 %.1fMB".format(
                            detail.rtf,
                            detail.unloadedNativeRssDropKb / 1024.0
                        )
                    },
                    totalPssDeltaKb = detail.totalPssDeltaKb,
                    nativeRssDeltaKb = detail.nativeRssDeltaKb,
                    peakNativeRssKb = detail.peakNativeRssKb,
                    unloadedNativeRssDropKb = detail.unloadedNativeRssDropKb,
                    outputText = "音频源: $audioLabel (${detail.audioDurationMs}ms)\n中英转写: \"${detail.outputText.ifBlank { "<空输出>" }}\"\n资源释放(独立报告): 回落 ${"%.1f".format(detail.unloadedNativeRssDropKb / 1024.0)}MB (阈值未配置)",
                    errorMessage = if (nonBlank) null else "SenseVoice 返回空输出",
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
                val loadMs = engine.ensureLoaded(benchmarkLease = benchmarkLease)
                require(loadMs >= 0.0) { "EmbeddingGemma 2 加载失败: ${ggufFile.name}" }

                DkemMappedVectorIndex.open(embFile, verifyCrc32 = true).use { idx ->
                    val q1 = "退瓶子押金"
                    val encT0 = System.nanoTime()
                    val v1 = engine.embedQuery(q1, benchmarkLease = benchmarkLease) ?: error("查询编码失败: $q1")
                    val enc1Ms = (System.nanoTime() - encT0) / 1_000_000.0
                    val scanT0 = System.nanoTime()
                    val hits1 = idx.searchTopK(v1, topK = 10, minCosine = 0.25f)
                    val scan1Ms = (System.nanoTime() - scanT0) / 1_000_000.0

                    val q2 = "看病黄卡"
                    val encT1 = System.nanoTime()
                    val v2 = engine.embedQuery(q2, benchmarkLease = benchmarkLease) ?: error("查询编码失败: $q2")
                    val enc2Ms = (System.nanoTime() - encT1) / 1_000_000.0
                    val scanT1 = System.nanoTime()
                    val hits2 = idx.searchTopK(v2, topK = 10, minCosine = 0.25f)
                    val scan2Ms = (System.nanoTime() - scanT1) / 1_000_000.0

                    val memPeak = SystemTelemetryCollector.sampleMemory()

                    val entryMap = lexiconEngine?.lookupEntriesByIds((hits1 + hits2).map { it.entryId }) ?: emptyMap()
                    val entryLemmaById = entryMap.mapValues { it.value.lemma }
                    val top1Labels = hits1.take(3).map { h ->
                        val lemma = entryLemmaById[h.entryId] ?: "#${h.entryId}"
                        lemma to h.cosine
                    }
                    val top2Labels = hits2.take(3).map { h ->
                        val lemma = entryLemmaById[h.entryId] ?: "#${h.entryId}"
                        lemma to h.cosine
                    }

                    // D03：召回核对与资源释放彻底分离；空映射记证据不足；沿用第一名相似度下限
                    val q1Eval = evaluateLexiconRecallQuery(
                        query = q1,
                        hitIdsAndCosines = hits1.map { it.entryId to it.cosine },
                        entryLemmaById = entryLemmaById,
                        expectedLemmas = DEFAULT_Q1_BOTTLE_LEMMAS,
                        topN = 3,
                        minTop1Cosine = 0.50f
                    )
                    val q2Eval = evaluateLexiconRecallQuery(
                        query = q2,
                        hitIdsAndCosines = hits2.map { it.entryId to it.cosine },
                        entryLemmaById = entryLemmaById,
                        expectedLemmas = DEFAULT_Q2_CARD_LEMMAS,
                        topN = 3,
                        minTop1Cosine = 0.45f
                    )
                    val recallStatus = combineRecallStatuses(q1Eval, q2Eval)

                    engine.unload()
                    System.gc()
                    runCatching { mtEngine.trimNativeMemory() }
                    delay(200)
                    val memAfter = SystemTelemetryCollector.sampleMemory()
                    val dropKb = (memPeak.vmRssKb - memAfter.vmRssKb).coerceAtLeast(0)
                    val avgEncMs = (enc1Ms + enc2Ms) / 2.0
                    val avgScanMs = (scan1Ms + scan2Ms) / 2.0

                    fun fmtTop(items: List<Pair<String, Float>>): String =
                        items.joinToString(", ") { (w, s) -> "$w(${"%.0f%%".format(s * 100f)})" }

                    val recallError = when (recallStatus) {
                        BenchStatus.PASSED -> null
                        else -> "q1[${q1Eval.status.name}]: ${q1Eval.reason}; q2[${q2Eval.status.name}]: ${q2Eval.reason}"
                    }
                    SingleModuleBenchResult(
                        moduleId = "embedding_gemma2",
                        moduleName = "9. EmbeddingGemma 2 (270M Q8_0 + DKEM 256d)",
                        status = recallStatus,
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
                            "词条映射数: ${entryMap.size} (lexiconEngine=${if (lexiconEngine != null) "已接入" else "未接入"})\n" +
                            "召回校验(独立判定): q1=${q1Eval.status.name} (${q1Eval.reason}) | q2=${q2Eval.status.name} (${q2Eval.reason})\n" +
                            "查询1 \"$q1\" Top-3: ${fmtTop(top1Labels)}\n" +
                            "查询2 \"$q2\" Top-3: ${fmtTop(top2Labels)}\n" +
                            "资源释放(独立报告，不参与召回判定): 卸载后 VmRSS 回落 ${"%.1f".format(dropKb / 1024.0)}MB (PSS ${memPeak.totalPssKb / 1024}→${memAfter.totalPssKb / 1024}MB；回落阈值未配置)",
                        errorMessage = recallError,
                        extraNotes = "${ggufFile.name} · ${embFile.name} · 第一名相似度下限 0.50 / 0.45，内存回落单列"
                    )
                }
            }
        }.getOrElse { err ->
            if (err is CancellationException) {
                withContext(NonCancellable) { runCatching { gemmaEmbeddingEngine?.unload() } }
                throw err
            }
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
        update(SingleModuleBenchResult("xiaomi_ocr_0", "10. Xiaomi-OCR-0 合成图全文五行核对", BenchStatus.RUNNING))
        val vlmOcrRes = runCatching {
            val ocrModel = registry.resolveOcrModelFile()
            val ocrMmproj = registry.resolveOcrMmprojFile()
            val engine = xiaomiOcrEngine
            if (ocrModel == null || ocrMmproj == null || engine == null) {
                SingleModuleBenchResult(
                    moduleId = "xiaomi_ocr_0",
                    moduleName = "10. Xiaomi-OCR-0 合成图全文五行核对",
                    status = BenchStatus.SKIPPED,
                    extraNotes = "未检测到 Xiaomi-OCR-0 GGUF 或 mmproj（可运行 scripts/push_p8_p9_assets.ps1）"
                )
            } else {
                releaseAllEnginesForAudit()
                val res = OcrBenchmarkRunner.runP12VlmBench(engine, benchmarkLease = benchmarkLease)
                val audit = res.fieldAudit ?: OcrBenchmarkRunner.evaluateP12SyntheticOcr(res.fullText)
                val passed = audit.passed
                val failSummary = buildList {
                    if (!audit.nonBlank) add("返回空文本")
                    audit.failedChecks.forEach { add("${it.name}(${it.detail})") }
                }.joinToString("; ")
                SingleModuleBenchResult(
                    moduleId = "xiaomi_ocr_0",
                    moduleName = "10. Xiaomi-OCR-0 合成图全文五行核对",
                    status = if (passed) BenchStatus.PASSED else BenchStatus.FAILED,
                    loadMs = res.loadMs,
                    inferenceMs = res.recognizeMs,
                    primaryMetricLabel = "推理 %.0fms · 行%d/%d · 回落 %.1fMB".format(
                        res.recognizeMs,
                        audit.lineChecks.count { it.matched },
                        audit.lineChecks.size,
                        res.unloadedNativeRssDropKb / 1024.0
                    ),
                    peakNativeRssKb = res.peakNativeRssKb,
                    unloadedNativeRssDropKb = res.unloadedNativeRssDropKb,
                    outputText = buildString {
                        appendLine("裁切(ROI): 检测到 ${res.roiDetectedCount} 个区域（当前 runner 未保存单区域裁切图与区域OCR文本）")
                        appendLine("识别全文(未截断):")
                        appendLine(res.fullText.ifBlank { "<空输出>" })
                        appendLine("词库纠正文本: 未执行（runP12VlmBench 仅调用 XiaomiOcrEngine.recognizeRgb）")
                        appendLine("翻译文本: 未执行（runP12VlmBench 仅调用 XiaomiOcrEngine.recognizeRgb）")
                        appendLine("分字段核对:")
                        appendLine(audit.formatSummary())
                        appendLine("包含丹麦语 æ/ø/å (仅参考，不单独判过): ${res.containsDanishSpecialChars}")
                        append("资源释放(独立报告，不参与OCR判定): 卸载后 VmRSS 回落 ${"%.1f".format(res.unloadedNativeRssDropKb / 1024.0)}MB (PSS ${res.peakTotalPssKb / 1024}→${res.unloadedTotalPssKb / 1024}MB；回落阈值未配置)")
                    },
                    errorMessage = if (passed) null else "Xiaomi-OCR-0 分字段核对未通过: $failSummary",
                    extraNotes = "${ocrModel.name} + ${ocrMmproj.name} · 未覆盖:方向/裁切文本/纠正/翻译 · 回落阈值未配置"
                )
            }
        }.getOrElse { err ->
            if (err is CancellationException) {
                withContext(NonCancellable) { runCatching { xiaomiOcrEngine?.unload() } }
                throw err
            }
            runCatching { xiaomiOcrEngine?.unload() }
            SingleModuleBenchResult(
                moduleId = "xiaomi_ocr_0",
                moduleName = "10. Xiaomi-OCR-0 合成图全文五行核对",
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
        parakeet110mEngine.release()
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
        parakeet110mEngine.release()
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
            parakeet110mEngine.release()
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
        mtThreads: Int,
        inputSourceLabel: String = if (sampleDanishText.isBlank() || sampleDanishText.trim() == CANONICAL_WEEK42_SAMPLE_DA) {
            "内置第42周基准句"
        } else {
            "外部传入样本"
        }
    ): MtComparisonResult = withContext(Dispatchers.Default) {
        val variants = registry.discoverAllGgufVariants()
        val q4File = variants.firstOrNull { it.quantizationTag == "Q4_K_M" }?.file
            ?: variants.firstOrNull { it.quantizationTag.startsWith("Q4") }?.file
        val q8File = variants.firstOrNull { it.quantizationTag == "Q8_0" }?.file
            ?: variants.firstOrNull { it.quantizationTag.startsWith("Q8") }?.file

        if (q4File == null && q8File == null) {
            return@withContext MtComparisonResult(null, null, "mt_hymt3_1.8b 目录内未找到 Q4_K_M 或 Q8_0 GGUF 文件")
        }

        val resolvedSourceLabel = if (sampleDanishText.isBlank()) "内置第42周基准句" else inputSourceLabel
        val daText = sampleDanishText.trim().ifBlank { CANONICAL_WEEK42_SAMPLE_DA }
        val issues = mutableListOf<String>()

        mtEngine.release()
        System.gc()
        delay(200)
        val q4Detail = q4File?.let { file ->
            try {
                val detail = benchmarkSingleGguf(file, daText, mtThreads, inputSourceLabel = resolvedSourceLabel)
                val eval = evaluateMtQuantDetail(
                    coldUsedPrefixCache = detail.coldUsedPrefixCache,
                    coldOutput = detail.coldDaToZhOutput,
                    warmOutput = detail.daToZhOutput,
                    zhToDaOutput = detail.zhToDaOutput
                )
                if (!eval.passed) {
                    issues += "${detail.variantTag}: ${eval.issues.joinToString("; ")}"
                }
                detail
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                issues += "Q4(${file.name}): ${t.message ?: t::class.java.simpleName}"
                null
            }
        }
        mtEngine.release()
        System.gc()
        delay(200)
        val q8Detail = q8File?.let { file ->
            try {
                val detail = benchmarkSingleGguf(file, daText, mtThreads, inputSourceLabel = resolvedSourceLabel)
                val eval = evaluateMtQuantDetail(
                    coldUsedPrefixCache = detail.coldUsedPrefixCache,
                    coldOutput = detail.coldDaToZhOutput,
                    warmOutput = detail.daToZhOutput,
                    zhToDaOutput = detail.zhToDaOutput
                )
                if (!eval.passed) {
                    issues += "${detail.variantTag}: ${eval.issues.joinToString("; ")}"
                }
                detail
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                issues += "Q8(${file.name}): ${t.message ?: t::class.java.simpleName}"
                null
            }
        }
        MtComparisonResult(q4Detail, q8Detail, issues.joinToString(" | ").ifBlank { null })
    }

    private suspend fun benchmarkSingleGguf(
        ggufFile: File,
        sampleDanish: String,
        mtThreads: Int,
        inputSourceLabel: String = "外部传入样本"
    ): MtQuantBenchDetail {
        val glossary = listOf(
            MtGlossaryPair("Øresundsbroen", "厄勒海峡大桥"),
            MtGlossaryPair("MitID", "丹麦数字身份")
        )
        val mem0 = SystemTelemetryCollector.sampleMemory()
        val loadMs = mtEngine.load(ggufFile, nCtx = 2048, nThreads = mtThreads)

        val scope = "benchmark:" + System.nanoTime()
        val coldRes = mtEngine.translate(
            sourceText = sampleDanish,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA,
            glossary = glossary,
            usePrefixCache = true,
            cacheSessionId = scope,
            onTokenStream = {},
            maxTokens = 256
        )

        val warmRes = mtEngine.translate(
            sourceText = sampleDanish,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA,
            glossary = glossary,
            usePrefixCache = true,
            cacheSessionId = scope,
            onTokenStream = {},
            maxTokens = 256
        )

        val zhToDa = mtEngine.translate(
            sourceText = CANONICAL_ZH_TO_DA_SAMPLE,
            targetLang = HyMt3PromptBuilder.TARGET_DANISH,
            sourceLang = SpokenLanguage.ZH,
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
            daToZhOutput = warmRes.translatedText,
            coldDaToZhOutput = coldRes.translatedText,
            cachedPrefixTokens = warmRes.cachedPrefixTokens,
            prefixWarmupMs = warmRes.prefixWarmupMs,
            zhToDaOutput = zhToDa.translatedText,
            coldFirstCallbackMs = coldRes.firstCallbackMs,
            warmFirstCallbackMs = warmRes.firstCallbackMs,
            coldCachePath = coldRes.cachePath,
            warmCachePath = warmRes.cachePath,
            coldUsedPrefixCache = coldRes.usedPrefixCache,
            warmUsedPrefixCache = warmRes.usedPrefixCache,
            inputSourceLabel = inputSourceLabel,
            sentDanishSource = sampleDanish,
            sentZhToDaSource = CANONICAL_ZH_TO_DA_SAMPLE
        )
    }

    /**
     * Hy-MT3-7B 离线上下文精校专项体检（严格互斥：测前释放全套 ASR/CAM++/1.8B MT，测后释放并校验回落）。
     * 默认使用与 Q4/Q8 相同的第 42 周基准句，保留实际送入与实际返回文本。
     */
    suspend fun runRefine7bSingleBench(
        mtThreads: Int,
        sampleDanishText: String = CANONICAL_WEEK42_SAMPLE_DA,
        inputSourceLabel: String = if (sampleDanishText.isBlank() || sampleDanishText.trim() == CANONICAL_WEEK42_SAMPLE_DA) "内置第42周基准句" else "外部传入样本"
    ): SingleModuleBenchResult = withContext(Dispatchers.Default) {
        val variant = registry.resolvePreferredRefine7bGguf()
            ?: return@withContext SingleModuleBenchResult(
                moduleId = "mt_7b",
                moduleName = "9. Hy-MT3-7B 离线精校",
                status = BenchStatus.SKIPPED,
                errorMessage = "未检测到 Hy-MT3-7B GGUF（请运行 scripts/download_and_push_hymt3_7b.ps1 拉取并推送至 mt_hymt3_7b/）",
                extraNotes = "未导入 Hy-MT3-7B 模型"
            )

        val source = sampleDanishText.trim().ifBlank { CANONICAL_WEEK42_SAMPLE_DA }
        val resolvedSourceLabel = if (sampleDanishText.isBlank()) "内置第42周基准句" else inputSourceLabel
        var preparedSource: String? = null
        val backgroundContext = resolveRefine7bBackgroundContext(source)
        var rawOutput = ""
        var loadMs = 0.0
        var inferMs = 0.0
        var ttftMs = 0.0
        var tokensPerSec = 0.0
        var pssDeltaKb = 0
        var rssDeltaKb = 0
        var peakRssKb = 0
        var peakPssKb = 0
        var afterPssKb = 0
        var dropKb: Int? = null
        val threads = mtThreads.coerceIn(2, 8)

        fun buildOutputText(): String = buildString {
            appendLine("模型: ${variant.file.name}")
            appendLine("输入来源: $resolvedSourceLabel")
            appendLine("实际送入原文: $source")
            val normalizedLabel = when (val prepared = preparedSource) {
                null -> "（未执行）"
                source -> "（与原文一致）"
                else -> prepared
            }
            appendLine("MT预归一化送入: $normalizedLabel")
            appendLine("前文背景: $backgroundContext")
            appendLine("实际返回: ${rawOutput.ifBlank { "<空输出>" }}")
            val dropSnapshot = dropKb
            if (dropSnapshot != null) {
                append("资源释放(独立报告): 卸载后 VmRSS 回落 ${"%.1f".format(dropSnapshot / 1024.0)}MB (PSS ${peakPssKb / 1024}→${afterPssKb / 1024}MB；回落阈值未配置)")
            }
        }

        try {
            val normalizedSource = HyMt3Engine.prepareMtSource(source, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA)
            preparedSource = normalizedSource
            asrEngine.release()
            parakeet110mEngine.release()
            xAsrEngine.release()
            senseVoiceEngine.release()
            camppEngine.release()
            piperEngine.release()
            mtEngine.release()
            System.gc()
            mtEngine.trimNativeMemory()
            delay(250)

            val memBase = SystemTelemetryCollector.sampleMemory()
            loadMs = mtEngine.load(variant.file, nCtx = 2048, nThreads = threads)
            val terms = listOf(
                MtGlossaryPair("Øresundsbroen", "厄勒海峡大桥"),
                MtGlossaryPair("København", "哥本哈根")
            )
            val prompt = HyMt3PromptBuilder.buildContextRefinementPrompt(
                sourceText = normalizedSource,
                backgroundContext = backgroundContext,
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                glossary = terms
            )
            val res = mtEngine.translateWithRawPrompt(prompt, maxTokens = 256, priorityHigh = true)
            rawOutput = res.translatedText
            inferMs = res.prefillMs + res.decodeMs
            ttftMs = res.ttftMs
            tokensPerSec = res.tokensPerSec
            val memPeak = SystemTelemetryCollector.sampleMemory()
            peakRssKb = memPeak.vmRssKb
            peakPssKb = memPeak.totalPssKb
            pssDeltaKb = (memPeak.totalPssKb - memBase.totalPssKb).coerceAtLeast(0)
            rssDeltaKb = (memPeak.vmRssKb - memBase.vmRssKb).coerceAtLeast(0)

            mtEngine.release()
            System.gc()
            mtEngine.trimNativeMemory()
            delay(250)
            val memAfter = SystemTelemetryCollector.sampleMemory()
            afterPssKb = memAfter.totalPssKb
            dropKb = (memPeak.vmRssKb - memAfter.vmRssKb).coerceAtLeast(0)

            check(rawOutput.isNotBlank()) { "Hy-MT3-7B 返回空输出" }
            HyMt3Engine.verifyRefinedWeek(source, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, rawOutput, terms)

            SingleModuleBenchResult(
                moduleId = "mt_7b",
                moduleName = "9. Hy-MT3-7B (${variant.quantizationTag} 上下文精校)",
                status = BenchStatus.PASSED,
                loadMs = loadMs,
                inferenceMs = inferMs,
                primaryMetricLabel = "TTFT %.0fms · %.1f tok/s · 回落 %.1fMB".format(
                    ttftMs,
                    tokensPerSec,
                    (dropKb ?: 0) / 1024.0
                ),
                totalPssDeltaKb = pssDeltaKb,
                nativeRssDeltaKb = rssDeltaKb,
                peakNativeRssKb = peakRssKb,
                unloadedNativeRssDropKb = dropKb,
                outputText = buildOutputText(),
                extraNotes = "${variant.file.name} · ${threads}核 · $resolvedSourceLabel · 回落阈值未配置"
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SingleModuleBenchResult(
                moduleId = "mt_7b",
                moduleName = "9. Hy-MT3-7B (${variant.quantizationTag} 上下文精校)",
                status = BenchStatus.FAILED,
                loadMs = loadMs,
                inferenceMs = inferMs,
                totalPssDeltaKb = pssDeltaKb,
                nativeRssDeltaKb = rssDeltaKb,
                peakNativeRssKb = peakRssKb,
                unloadedNativeRssDropKb = dropKb,
                outputText = buildOutputText(),
                errorMessage = t.message ?: t::class.java.simpleName,
                extraNotes = "${variant.file.name} · ${threads}核 · $resolvedSourceLabel"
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
                parakeet110mEngine.release()
                xAsrEngine.release()
                senseVoiceEngine.release()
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
                    if (decOut.text.isBlank()) {
                        notesBuilder.append("$clipLabel ASR 转写为空，已跳过 E2E 串联（禁止备用句代填）；")
                        Log.w(AUDIT_LOG_TAG, "E2E_SKIP_EMPTY_ASR clip=$clipLabel durMs=${decOut.audioDurationMs} asrMs=${"%.1f".format(decOut.decodeMs)}")
                        continue
                    }
                    val mtInput = decOut.text
                    val mtRes = try {
                        mtEngine.translate(
                            sourceText = mtInput,
                            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                            sourceLang = SpokenLanguage.DA,
                            glossary = emptyList(),
                            usePrefixCache = true,
                            maxTokens = 256,
                            priorityHigh = true
                        )
                    } catch (e: TranslationReviewRequired) {
                        val label = when (e) {
                            is ClockReviewRequired -> "钟点"
                            is WeekReviewRequired -> "周次"
                            is NumberReviewRequired -> "数字/金额"
                        }
                        notesBuilder.appendLine("$clipLabel ${label}需人工核对，未计入串联耗时（${e.reason}）")
                        continue
                    }
                    if (mtRes.translatedText.isBlank()) {
                        notesBuilder.append("$clipLabel MT 返回空输出，未计入有效 E2E 串联；")
                        Log.w(AUDIT_LOG_TAG, "E2E_SKIP_EMPTY_MT clip=$clipLabel asrText=\"${decOut.text}\"")
                        continue
                    }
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
        var reviewCount = 0
        var clockReviewCount = 0

        sentences.forEachIndexed { idx, s ->
            val res = try {
                mtEngine.translate(
                    sourceText = s,
                    targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                    sourceLang = SpokenLanguage.DA,
                    glossary = emptyList(),
                    usePrefixCache = true,
                    maxTokens = 192,
                    priorityHigh = true
                )
            } catch (e: TranslationReviewRequired) {
                when (e) {
                    is ClockReviewRequired -> clockReviewCount++
                    is WeekReviewRequired -> reviewCount++
                    is NumberReviewRequired -> reviewCount++
                }
                Log.w(AUDIT_LOG_TAG, "MT sample $idx excluded: ${e.reason}")
                return@forEachIndexed
            }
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
            weekReviewCount = reviewCount,
            clockReviewCount = clockReviewCount,
            sampleDollarOutput = dollarOut
        )
    }

    private suspend fun releaseAllEnginesForAudit() {
        runCatching { asrEngine.release() }
        runCatching { parakeet110mEngine.release() }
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
        const val CANONICAL_WEEK42_SAMPLE_DA =
            "Vi mødes klokken halv fire i uge 42 ved Øresundsbroen, og prisen er fireoghalvfems kroner."
        const val CANONICAL_ZH_TO_DA_SAMPLE = "请问去哥本哈根中央车站怎么走？"
        val DEFAULT_Q1_BOTTLE_LEMMAS: Set<String> =
            setOf("pant")
        val DEFAULT_Q2_CARD_LEMMAS = setOf("sundhedskort", "sygesikringsbevis")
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

internal data class CamppEvalOutcome(
    val status: BenchStatus,
    val similarity: Float?,
    val vectorDim: Int,
    val shortGuardOk: Boolean,
    val abComparable: Boolean,
    val issues: List<String>,
    val notes: List<String>
)

internal fun isValidSpeakerEmbedding(vec: FloatArray?): Boolean {
    if (vec == null || vec.isEmpty()) return false
    var hasNonZero = false
    for (v in vec) {
        if (!v.isFinite()) return false
        if (v != 0f) hasNonZero = true
    }
    return hasNonZero
}

internal fun evaluateCamppCheck(
    embA: FloatArray?,
    embB: FloatArray?,
    abComparable: Boolean,
    shortGuardChecked: Boolean,
    shortGuardEmbedding: FloatArray?,
    shortGuardSkippedReason: String?,
    similarityFn: (FloatArray, FloatArray) -> Float
): CamppEvalOutcome {
    val issues = mutableListOf<String>()
    val notes = mutableListOf<String>()
    val shortGuardOk = if (!shortGuardChecked) {
        notes += "短句(<0.8s)保护未校验（音频采样不足）"
        true
    } else {
        val skipped = shortGuardEmbedding == null && !shortGuardSkippedReason.isNullOrBlank()
        if (!skipped) {
            issues += "短句(<0.8s)保护未触发"
        }
        skipped
    }

    if (!abComparable) {
        notes += "音频总长不足以切分两段互不重叠 >=0.8s 片段，未复制片段自比"
        return CamppEvalOutcome(
            status = if (issues.isNotEmpty()) BenchStatus.FAILED else BenchStatus.SKIPPED,
            similarity = null,
            vectorDim = 0,
            shortGuardOk = shortGuardOk,
            abComparable = false,
            issues = issues,
            notes = notes
        )
    }

    val validA = isValidSpeakerEmbedding(embA)
    val validB = isValidSpeakerEmbedding(embB)
    if (!validA) issues += "片段A声纹向量为空、非有限或全零"
    if (!validB) issues += "片段B声纹向量为空、非有限或全零"
    val dim = embA?.size ?: embB?.size ?: 0
    val sim = if (validA && validB) {
        if (embA!!.size != embB!!.size) {
            issues += "片段A/B声纹向量维度不一致 (${embA.size} vs ${embB.size})"
            null
        } else {
            val raw = similarityFn(embA, embB)
            if (raw.isFinite()) raw else {
                issues += "片段A/B余弦相似度非有限值 ($raw)"
                null
            }
        }
    } else {
        null
    }
    notes += "同人/异人相似度阈值: 留空未配置；未提供异人配对样本"
    return CamppEvalOutcome(
        status = if (issues.isEmpty()) BenchStatus.PASSED else BenchStatus.FAILED,
        similarity = sim,
        vectorDim = dim,
        shortGuardOk = shortGuardOk,
        abComparable = true,
        issues = issues,
        notes = notes
    )
}

internal data class MtEvalOutcome(
    val passed: Boolean,
    val issues: List<String>
)

internal fun evaluateMtQuantDetail(
    coldUsedPrefixCache: Boolean,
    coldOutput: String,
    warmOutput: String,
    zhToDaOutput: String
): MtEvalOutcome {
    val issues = mutableListOf<String>()
    if (coldUsedPrefixCache) issues += "冷启动意外命中前缀缓存"
    if (coldOutput.isBlank()) issues += "冷启动丹→中返回为空"
    if (warmOutput.isBlank()) issues += "第二次丹→中返回为空"
    if (zhToDaOutput.isBlank()) issues += "中→丹返回为空"
    return MtEvalOutcome(passed = issues.isEmpty(), issues = issues)
}

internal fun resolveRefine7bBackgroundContext(source: String): String {
    val lower = source.lowercase()
    return when {
        lower.contains("uge 42") -> "[前文·Lars] Kan vi levere i uge 43? Budgettet er stramt i København."
        lower.contains("uge 43") -> "[前文·Lars] Kan vi levere i uge 42? Budgettet er stramt i København."
        else -> "[前文·Lars] Budgettet er stramt i København."
    }
}

internal data class LexiconRecallOutcome(
    val query: String,
    val status: BenchStatus,
    val top1Cosine: Float?,
    val matchedLemma: String?,
    val resolvedCount: Int,
    val totalHits: Int,
    val reason: String
)

internal fun <ID> evaluateLexiconRecallQuery(
    query: String,
    hitIdsAndCosines: List<Pair<ID, Float>>,
    entryLemmaById: Map<ID, String?>,
    expectedLemmas: Set<String>?,
    topN: Int = 10,
    minTop1Cosine: Float? = null
): LexiconRecallOutcome {
    val topHits = hitIdsAndCosines.take(topN)
    if (topHits.isEmpty()) {
        return LexiconRecallOutcome(
            query = query,
            status = BenchStatus.FAILED,
            top1Cosine = null,
            matchedLemma = null,
            resolvedCount = 0,
            totalHits = 0,
            reason = "无召回结果"
        )
    }
    val top1Cosine = topHits.first().second
    val resolvedPairs = topHits.mapNotNull { (id, _) ->
        entryLemmaById[id]?.takeIf { it.isNotBlank() }?.let { id to it }
    }
    val resolvedCount = resolvedPairs.size
    val cosineFailed = !top1Cosine.isFinite() || minTop1Cosine != null && top1Cosine < minTop1Cosine
    if (cosineFailed) {
        return LexiconRecallOutcome(
            query = query, status = BenchStatus.FAILED, top1Cosine = top1Cosine,
            matchedLemma = null, resolvedCount = resolvedCount, totalHits = topHits.size,
            reason = "第一名相似度无效或未达下限 ($top1Cosine / $minTop1Cosine)"
        )
    }
    if (resolvedCount == 0) {
        return LexiconRecallOutcome(
            query = query,
            status = BenchStatus.SKIPPED,
            top1Cosine = top1Cosine,
            matchedLemma = null,
            resolvedCount = 0,
            totalHits = topHits.size,
            reason = "证据不足：词条映射为空或未解析到任何命中词条"
        )
    }
    if (expectedLemmas.isNullOrEmpty()) {
        return LexiconRecallOutcome(
            query = query,
            status = BenchStatus.SKIPPED,
            top1Cosine = top1Cosine,
            matchedLemma = null,
            resolvedCount = resolvedCount,
            totalHits = topHits.size,
            reason = "证据不足：预期目标词条留空未核定，暂不判召回通过"
        )
    }
    val normalizedExpected = expectedLemmas.map { it.lowercase() }.toSet()
    val matchedLemma = resolvedPairs
        .firstOrNull { (_, lemma) -> lemma.lowercase() in normalizedExpected }
        ?.second
    val unresolvedCount = topHits.size - resolvedCount


    return when {
        matchedLemma == null && unresolvedCount > 0 -> LexiconRecallOutcome(
            query = query,
            status = BenchStatus.SKIPPED,
            top1Cosine = top1Cosine,
            matchedLemma = null,
            resolvedCount = resolvedCount,
            totalHits = topHits.size,
            reason = "证据不足：已解析 $resolvedCount/${topHits.size} 条且未命中预期词条，其余未解析"
        )
        matchedLemma == null -> LexiconRecallOutcome(
            query = query,
            status = BenchStatus.FAILED,
            top1Cosine = top1Cosine,
            matchedLemma = null,
            resolvedCount = resolvedCount,
            totalHits = topHits.size,
            reason = "Top-${topHits.size} 未命中预期目标词条"
        )
        else -> LexiconRecallOutcome(
            query = query,
            status = BenchStatus.PASSED,
            top1Cosine = top1Cosine,
            matchedLemma = matchedLemma,
            resolvedCount = resolvedCount,
            totalHits = topHits.size,
            reason = "Top-${topHits.size} 命中 '$matchedLemma'（相似度阈值: ${minTop1Cosine?.toString() ?: "留空未配置"}）"
        )
    }
}

internal fun combineRecallStatuses(vararg outcomes: LexiconRecallOutcome): BenchStatus {
    if (outcomes.any { it.status == BenchStatus.FAILED }) return BenchStatus.FAILED
    if (outcomes.any { it.status == BenchStatus.SKIPPED }) return BenchStatus.SKIPPED
    return BenchStatus.PASSED
}
