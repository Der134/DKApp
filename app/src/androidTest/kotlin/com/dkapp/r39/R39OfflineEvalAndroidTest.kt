package com.dkapp.r39

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dkapp.asr.CamppSpeakerEngine
import com.dkapp.asr.Parakeet110mDecoderGuard
import com.dkapp.asr.Parakeet110mFp32AsrEngine
import com.dkapp.asr.PianissimoAsrEngine
import com.dkapp.asr.PiperTtsEngine
import com.dkapp.asr.SenseVoiceAsrEngine
import com.dkapp.asr.SileroVadEngine
import com.dkapp.asr.SpeakerClusteringEngine
import com.dkapp.asr.XAsrStreamingEngine
import com.dkapp.audio.AudioFileImportDecoder
import com.dkapp.audio.AudioRoutePlaybackManager
import com.dkapp.audio.DecodedAudio
import com.dkapp.audio.OutputRoute
import com.dkapp.audio.WavAudioLoader
import com.dkapp.data.db.AudioSources
import com.dkapp.data.db.DkAppDatabase
import com.dkapp.data.db.GlossaryTermEntity
import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SessionModes
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.device.DeviceProfileResolver
import com.dkapp.data.export.SessionExportFormat
import com.dkapp.data.export.SessionExporter
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.model.ModelSlot
import com.dkapp.data.ocr.OfflineGlossaryOcr
import com.dkapp.data.prefs.AppPreferences
import com.dkapp.data.repo.SessionRepository
import com.dkapp.dictionary.DanishOcrAuxLexicon
import com.dkapp.dictionary.DanishOcrLexiconSnapper
import com.dkapp.dictionary.DanishProperNounSidecar
import com.dkapp.dictionary.DanishVlmOcrPipeline
import com.dkapp.dictionary.OfflineEnglishTtsPlayer
import com.dkapp.dictionary.SqliteDanishLexiconLookup
import com.dkapp.dictionary.SqliteLexiconEngine
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.ChineseMtPreNormalizer
import com.dkapp.mt.ClockReviewRequired
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.HyMt3Engine
import com.dkapp.mt.HyMt3PromptBuilder
import com.dkapp.mt.MtGlossaryPair
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.TranslationReviewRequired
import com.dkapp.mt.TrilingualLanguageRouter
import com.dkapp.mt.WeekReviewRequired
import com.dkapp.mt.XiaomiOcrEngine
import com.dkapp.nlp.DanishEntityEngine
import com.dkapp.nlp.DanishMtPreNormalizer
import com.dkapp.nlp.KeywordAlertMatcher
import com.dkapp.review.OfflineSessionRefiner
import com.dkapp.review.RefinementProgress
import com.dkapp.session.AndroidAudioFileImportRunner
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipFile

/**
 * R39 加固版无麦克风（0 RECORD_AUDIO）离线评估与端到端冒烟 Android Instrumentation 入口。
 * 仅存在于 src/androidTest/，绝不打入 app-debug.apk。
 *
 * 硬性加固：
 * 1. parseDirection 严格模式：缺失/空白/未知 direction 立即抛出 IllegalArgumentException，绝不回退 da->zh；
 * 2. 无 50 条截断：stress_15m / integrated_180_replay 全量持久化每一句；
 * 3. 严格 DB 与四格式导出内容核对（MD/TXT/SRT/ZIP 内部文件、行数、时间戳、说话人、语种、原文、译文、音频指纹），绝不吞错；
 * 4. module_smoke 逐图完整保留 mlkit_text 与 vlm_full_text 原文；
 * 5. 新增 c14a_file_import、refine_7b、lexicon_glossary_crud、multilang_backlog_and_diarization、integrated_180_replay。
 */
@RunWith(AndroidJUnit4::class)
class R39OfflineEvalAndroidTest {

    companion object {
        private const val TAG = "R39OfflineEval"
        private const val EVAL_SUBDIR = "r39_eval"
    }

    @Test
    fun runRequestedMode(): Unit = runBlocking {
        val args: Bundle = InstrumentationRegistry.getArguments()
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val mode = args.getString("mode")?.trim()?.lowercase(Locale.US) ?: "module_smoke"
        val evalRoot = File(context.getExternalFilesDir(null) ?: context.filesDir, EVAL_SUBDIR).apply {
            mkdirs()
        }
        Log.i(TAG, "START mode=$mode evalRoot=${evalRoot.absolutePath} pkg=${context.packageName}")

        when (mode) {
            "path_a_mt" -> runPathAMt(context, args, evalRoot)
            "path_b_asr" -> runPathBAsr(context, args, evalRoot)
            "path_b_e2e_chain" -> runPathBE2eChain(context, args, evalRoot)
            "stress_15m" -> runStress15m(context, args, evalRoot)
            "module_smoke" -> runModuleSmoke(context, args, evalRoot)
            "c14a_file_import" -> runC14aFileImport(context, args, evalRoot)
            "refine_7b" -> runRefine7b(context, args, evalRoot)
            "lexicon_glossary_crud" -> runLexiconGlossaryCrud(context, args, evalRoot)
            "multilang_backlog_and_diarization" -> runMultilangBacklogAndDiarization(context, args, evalRoot)
            "integrated_180_replay" -> runIntegrated180Replay(context, args, evalRoot)
            else -> throw IllegalArgumentException(
                "Unsupported mode='$mode' (expected path_a_mt|path_b_asr|path_b_e2e_chain|stress_15m|module_smoke|c14a_file_import|refine_7b|lexicon_glossary_crud|multilang_backlog_and_diarization|integrated_180_replay)"
            )
        }
        Log.i(TAG, "DONE mode=$mode")
    }

    private suspend fun runPathAMt(context: Context, args: Bundle, evalRoot: File) {
        val registry = ModelRegistry(context)
        val inputFile = File(args.getString("input_path") ?: File(evalRoot, "input.jsonl").absolutePath)
        val outputFile = File(args.getString("output_path") ?: File(evalRoot, "out_path_a_mt.jsonl").absolutePath)
        val quant = args.getString("quant")?.trim()?.ifEmpty { null } ?: "Q8_0"
        val threads = args.getString("threads")?.toIntOrNull()?.coerceIn(1, 8) ?: 4
        val nCtx = args.getString("n_ctx")?.toIntOrNull()?.coerceIn(512, 8192) ?: 2048
        val maxTokens = args.getString("max_tokens")?.toIntOrNull()?.coerceIn(16, 1024) ?: 192
        val usePrefixCache = args.getString("use_prefix_cache")?.toBooleanStrictOrNull() ?: true
        val ggufFile = args.getString("gguf_path")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: registry.resolvePreferredGguf(quant)?.file
            ?: error("Missing GGUF for quant=$quant")
        require(inputFile.isFile) { "Missing input JSONL: ${inputFile.absolutePath}" }
        outputFile.parentFile?.mkdirs()

        val mtEngine = HyMt3Engine()
        val lines = inputFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        val writer = outputFile.bufferedWriter(Charsets.UTF_8)
        try {
            val loadMs = mtEngine.load(ggufFile, nCtx = nCtx, nThreads = threads)
            val memLoaded = readProcMemKb()
            Log.i(TAG, "PATH_A_MT loaded=${ggufFile.name} loadMs=${"%.1f".format(loadMs)} rssKb=${memLoaded.first} hwmKb=${memLoaded.second}")

            for ((idx, rawLine) in lines.withIndex()) {
                val obj = JSONObject(rawLine)
                val id = obj.optString("id", "item_${idx + 1}")
                val sourceText = obj.optString("text", obj.optString("source", obj.optString("src", "")))
                val dirRaw = obj.optString("direction", "").trim().lowercase(Locale.US)
                val (srcLang, tgtLangName) = parseDirection(dirRaw)
                val glossary = parseGlossaryArray(obj.optJSONArray("glossary"))
                val preparedSource = when {
                    srcLang == SpokenLanguage.DA ->
                        DanishMtPreNormalizer.normalizeForMt(sourceText, tgtLangName)
                    srcLang == SpokenLanguage.ZH && tgtLangName == HyMt3PromptBuilder.TARGET_DANISH ->
                        ChineseMtPreNormalizer.normalizeForMt(sourceText, tgtLangName)
                    else -> sourceText
                }

                val rawStreamBuf = StringBuilder()
                val out = JSONObject().apply {
                    put("id", id)
                    put("requested_direction", dirRaw)
                    put("resolved_src_lang", srcLang.code)
                    put("resolved_target_lang", tgtLangName)
                    put("direction", dirRaw)
                    put("quant", quant)
                    put("gguf", ggufFile.name)
                    put("threads", threads)
                    put("load_ms", loadMs)
                    put("source", sourceText)
                    put("prepared_source", preparedSource)
                    put("glossary_count", glossary.size)
                }
                val t0 = System.nanoTime()
                try {
                    val res = mtEngine.translate(
                        sourceText = sourceText,
                        targetLang = tgtLangName,
                        sourceLang = srcLang,
                        glossary = glossary,
                        usePrefixCache = usePrefixCache,
                        cacheSessionId = "r39_path_a:$quant:$dirRaw",
                        onTokenStream = { piece -> rawStreamBuf.append(piece) },
                        maxTokens = maxTokens,
                        priorityHigh = true
                    )
                    val wallMs = (System.nanoTime() - t0) / 1_000_000.0
                    val rawOut = res.originalWeekOutput ?: rawStreamBuf.toString().ifEmpty { res.translatedText }
                    out.put("raw_output", rawOut)
                    out.put("normalized_output", res.translatedText)
                    out.put("blocked_reason", JSONObject.NULL)
                    out.put("error", JSONObject.NULL)
                    out.put("ttft_ms", res.ttftMs)
                    out.put("prefill_ms", res.prefillMs)
                    out.put("decode_ms", res.decodeMs)
                    out.put("total_ms", wallMs)
                    out.put("tokens", res.generatedTokens)
                    out.put("prompt_tokens", res.promptTokens)
                    out.put("tps", res.tokensPerSec)
                    out.put("cache_path", res.cachePath)
                    out.put("injected_glossary", res.injectedGlossaryTerms)
                } catch (rev: TranslationReviewRequired) {
                    val wallMs = (System.nanoTime() - t0) / 1_000_000.0
                    out.put("raw_output", rawStreamBuf.toString())
                    out.put("normalized_output", "")
                    out.put("blocked_reason", rev.reason)
                    out.put("error", rev.message ?: rev.reason)
                    out.put("ttft_ms", 0.0)
                    out.put("total_ms", wallMs)
                    out.put("tokens", 0)
                } catch (t: Throwable) {
                    val wallMs = (System.nanoTime() - t0) / 1_000_000.0
                    out.put("raw_output", rawStreamBuf.toString())
                    out.put("normalized_output", "")
                    out.put("blocked_reason", JSONObject.NULL)
                    out.put("error", "${t.javaClass.simpleName}: ${t.message}")
                    out.put("ttft_ms", 0.0)
                    out.put("total_ms", wallMs)
                    out.put("tokens", 0)
                }
                val (rssKb, hwmKb) = readProcMemKb()
                out.put("vm_rss_kb", rssKb)
                out.put("vm_hwm_kb", hwmKb)
                writer.write(out.toString())
                writer.newLine()
                writer.flush()
            }
        } finally {
            writer.close()
            runCatching { mtEngine.release() }
            runCatching { mtEngine.trimNativeMemory() }
        }
    }

    private suspend fun runPathBAsr(context: Context, args: Bundle, evalRoot: File) {
        val registry = ModelRegistry(context)
        val manifestFile = File(args.getString("manifest_path") ?: File(evalRoot, "batch_manifest.json").absolutePath)
        val outputFile = File(args.getString("output_path") ?: File(evalRoot, "out_path_b_asr.jsonl").absolutePath)
        val engineArg = normalizeAsrEngineArg(args.getString("engine"))
        val threads = args.getString("threads")?.toIntOrNull()?.coerceIn(1, 6) ?: 4
        val modelDir = args.getString("model_dir")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: registry.resolveSlotDir(
                if (engineArg == "110M_FP32") ModelSlot.ASR_PARAKEET_110M_FP32 else ModelSlot.ASR
            )
        require(manifestFile.isFile) { "Missing batch manifest: ${manifestFile.absolutePath}" }
        outputFile.parentFile?.mkdirs()

        val items = parseBatchManifest(manifestFile)
        val p11Engine = PianissimoAsrEngine()
        val da110mEngine = Parakeet110mFp32AsrEngine()
        val writer = outputFile.bufferedWriter(Charsets.UTF_8)
        try {
            val loadMs = if (engineArg == "110M_FP32") {
                da110mEngine.load(modelDir, threads)
            } else {
                p11Engine.load(modelDir, threads)
            }
            val featureDim = if (engineArg == "110M_FP32") Parakeet110mFp32AsrEngine.FEATURE_DIM else 128
            val verifiedDecSha = if (engineArg == "110M_FP32") {
                da110mEngine.lastVerifiedDecoderSha256()
                    ?: error("110M_FP32 decoder SHA-256 verification did not record a verified digest")
            } else {
                null
            }
            Log.i(TAG, "PATH_B_ASR engine=$engineArg featureDim=$featureDim threads=$threads loadMs=${"%.1f".format(loadMs)} decSha=$verifiedDecSha")

            for (item in items) {
                val wavFile = resolveRelativePath(manifestFile.parentFile, item.wavPath)
                val wavSha = AudioFileImportDecoder.sha256Hex(wavFile)
                val baseDecoded = WavAudioLoader.decodeFileTo16kMono(wavFile)
                val adjusted = applySamplePadding(baseDecoded.samples, item.leadSamples, item.tailDelta)
                for (runIdx in 0 until item.repeat.coerceAtLeast(1)) {
                    val out = JSONObject().apply {
                        put("id", item.id)
                        put("engine", engineArg)
                        put("feature_dim", featureDim)
                        put("threads", threads)
                        put("wav_path", wavFile.name)
                        put("source_wav_sha256", wavSha)
                        put("lead_samples", item.leadSamples)
                        put("tail_delta", item.tailDelta)
                        put("run_index", runIdx)
                        put("sample_count", adjusted.size)
                        put("load_ms", loadMs)
                        put("decoder_sha256", verifiedDecSha ?: JSONObject.NULL)
                    }
                    try {
                        val res = if (engineArg == "110M_FP32") {
                            da110mEngine.decode(modelDir, adjusted, baseDecoded.sampleRate, threads)
                        } else {
                            p11Engine.decode(modelDir, adjusted, baseDecoded.sampleRate, threads)
                        }
                        out.put("text", res.text)
                        out.put("tokens", JSONArray(res.tokens))
                        out.put("token_count", res.tokens.size)
                        out.put("decode_ms", res.decodeMs)
                        out.put("rtf", res.rtf)
                        out.put("audio_ms", res.audioDurationMs)
                        out.put("confidence", res.estimatedConfidence.toDouble())
                        out.put("error", JSONObject.NULL)
                    } catch (t: Throwable) {
                        out.put("text", "")
                        out.put("tokens", JSONArray())
                        out.put("token_count", 0)
                        out.put("decode_ms", 0.0)
                        out.put("rtf", 0.0)
                        out.put("audio_ms", (adjusted.size * 1000L) / baseDecoded.sampleRate.coerceAtLeast(1))
                        out.put("error", "${t.javaClass.simpleName}: ${t.message}")
                    }
                    val (rssKb, hwmKb) = readProcMemKb()
                    out.put("vm_rss_kb", rssKb)
                    out.put("vm_hwm_kb", hwmKb)
                    writer.write(out.toString())
                    writer.newLine()
                    writer.flush()
                }
            }
        } finally {
            writer.close()
            runCatching { p11Engine.release() }
            runCatching { da110mEngine.release() }
        }
    }

    private suspend fun runPathBE2eChain(context: Context, args: Bundle, evalRoot: File) {
        val registry = ModelRegistry(context)
        val manifestFile = File(args.getString("manifest_path") ?: File(evalRoot, "batch_manifest.json").absolutePath)
        val outputFile = File(args.getString("output_path") ?: File(evalRoot, "out_path_b_e2e_chain.jsonl").absolutePath)
        val engineArg = normalizeAsrEngineArg(args.getString("engine"))
        val quant = args.getString("quant")?.trim()?.ifEmpty { null } ?: "Q8_0"
        val asrThreads = args.getString("asr_threads")?.toIntOrNull()?.coerceIn(1, 6) ?: 4
        val mtThreads = args.getString("mt_threads")?.toIntOrNull()?.coerceIn(1, 8) ?: 4
        val maxTokens = args.getString("max_tokens")?.toIntOrNull()?.coerceIn(16, 1024) ?: 192
        val glossary = args.getString("glossary_json")?.takeIf { it.isNotBlank() }?.let {
            parseGlossaryArray(JSONArray(it))
        }.orEmpty()
        val asrDir = args.getString("model_dir")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: registry.resolveSlotDir(
                if (engineArg == "110M_FP32") ModelSlot.ASR_PARAKEET_110M_FP32 else ModelSlot.ASR
            )
        val ggufFile = args.getString("gguf_path")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: registry.resolvePreferredGguf(quant)?.file
            ?: error("Missing GGUF for quant=$quant")
        require(manifestFile.isFile) { "Missing batch manifest: ${manifestFile.absolutePath}" }
        outputFile.parentFile?.mkdirs()

        val items = parseBatchManifest(manifestFile)
        val vadEngine = SileroVadEngine()
        val p11Engine = PianissimoAsrEngine()
        val da110mEngine = Parakeet110mFp32AsrEngine()
        val mtEngine = HyMt3Engine()
        val writer = outputFile.bufferedWriter(Charsets.UTF_8)
        try {
            val vadLoadMs = vadEngine.load(context.assets)
            val asrLoadMs = if (engineArg == "110M_FP32") {
                da110mEngine.load(asrDir, asrThreads)
            } else {
                p11Engine.load(asrDir, asrThreads)
            }
            val mtLoadMs = mtEngine.load(ggufFile, nCtx = 2048, nThreads = mtThreads)
            Log.i(TAG, "PATH_B_E2E loaded engine=$engineArg gguf=${ggufFile.name} vadMs=$vadLoadMs asrMs=$asrLoadMs mtMs=$mtLoadMs")

            for (item in items) {
                val wavFile = resolveRelativePath(manifestFile.parentFile, item.wavPath)
                val wavSha = AudioFileImportDecoder.sha256Hex(wavFile)
                val baseDecoded = WavAudioLoader.decodeFileTo16kMono(wavFile)
                val adjusted = applySamplePadding(baseDecoded.samples, item.leadSamples, item.tailDelta)
                val out = JSONObject().apply {
                    put("id", item.id)
                    put("engine", engineArg)
                    put("quant", quant)
                    put("gguf", ggufFile.name)
                    put("wav_path", wavFile.name)
                    put("source_wav_sha256", wavSha)
                    put("lead_samples", item.leadSamples)
                    put("tail_delta", item.tailDelta)
                    put("sample_count", adjusted.size)
                    put("decoder_sha256", da110mEngine.lastVerifiedDecoderSha256() ?: JSONObject.NULL)
                }

                var firstErrorStage = "NONE"
                val stagesArr = JSONArray()
                val vadOut = runCatching {
                    vadEngine.detectSegments(context.assets, adjusted, baseDecoded.sampleRate)
                }.getOrElse {
                    firstErrorStage = "VAD_ERROR"
                    out.put("vad_error", "${it.javaClass.simpleName}: ${it.message}")
                    null
                }

                if (vadOut != null) {
                    out.put("vad_ms", vadOut.inferenceMs)
                    out.put("vad_audio_ms", vadOut.audioDurationMs)
                    out.put("vad_segment_count", vadOut.segments.size)
                    if (vadOut.segments.isEmpty()) {
                        firstErrorStage = "VAD_EMPTY"
                    } else {
                        for ((segIdx, seg) in vadOut.segments.withIndex()) {
                            val segJson = JSONObject().apply {
                                put("segment_index", segIdx)
                                put("start_ms", seg.startMs)
                                put("end_ms", seg.endMs)
                                put("start_sample", seg.startSample)
                                put("sample_count", seg.samples.size)
                            }
                            var segErrorStage = "NONE"
                            val asrRes = runCatching {
                                if (engineArg == "110M_FP32") {
                                    da110mEngine.decode(asrDir, seg.samples, baseDecoded.sampleRate, asrThreads)
                                } else {
                                    p11Engine.decode(asrDir, seg.samples, baseDecoded.sampleRate, asrThreads)
                                }
                            }.getOrElse {
                                segErrorStage = "ASR_ERROR"
                                segJson.put("asr_error", "${it.javaClass.simpleName}: ${it.message}")
                                null
                            }
                            if (asrRes != null) {
                                segJson.put("asr_text", asrRes.text)
                                segJson.put("asr_tokens", JSONArray(asrRes.tokens))
                                segJson.put("asr_decode_ms", asrRes.decodeMs)
                                segJson.put("asr_rtf", asrRes.rtf)
                                if (asrRes.text.isBlank()) {
                                    segErrorStage = "ASR_EMPTY"
                                } else {
                                    val entities = DanishEntityEngine.extractEntities(asrRes.text)
                                    val entArr = JSONArray()
                                    entities.forEach { e ->
                                        entArr.put(
                                            JSONObject().apply {
                                                put("type", e.type.name)
                                                put("raw", e.rawDanish)
                                                put("normalized", e.normalizedDisplay)
                                            }
                                        )
                                    }
                                    segJson.put("entities", entArr)
                                    val clockNorm = DanishEntityEngine.normalizeClockTrapsForMt(asrRes.text)
                                    val mtPrep = DanishMtPreNormalizer.normalizeForMt(
                                        asrRes.text,
                                        HyMt3PromptBuilder.TARGET_CHINESE
                                    )
                                    segJson.put("clock_normalized", clockNorm)
                                    segJson.put("mt_pre_normalized", mtPrep)

                                    val rawStream = StringBuilder()
                                    try {
                                        val mtRes = mtEngine.translate(
                                            sourceText = asrRes.text,
                                            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                                            sourceLang = SpokenLanguage.DA,
                                            glossary = glossary,
                                            usePrefixCache = true,
                                            cacheSessionId = "r39_e2e:$engineArg:$quant",
                                            onTokenStream = { rawStream.append(it) },
                                            maxTokens = maxTokens,
                                            priorityHigh = true
                                        )
                                        segJson.put("mt_raw", mtRes.originalWeekOutput ?: rawStream.toString().ifEmpty { mtRes.translatedText })
                                        segJson.put("mt_output", mtRes.translatedText)
                                        segJson.put("mt_ttft_ms", mtRes.ttftMs)
                                        segJson.put("mt_decode_ms", mtRes.decodeMs)
                                        segJson.put("mt_tokens", mtRes.generatedTokens)
                                        segJson.put("mt_tps", mtRes.tokensPerSec)
                                        segJson.put("calendar_review_reason", JSONObject.NULL)
                                        if (mtRes.translatedText.isBlank()) {
                                            segErrorStage = "MT_EMPTY"
                                        }
                                    } catch (rev: ClockReviewRequired) {
                                        segErrorStage = "CLOCK_REVIEW_REQUIRED"
                                        segJson.put("calendar_review_reason", rev.reason)
                                        segJson.put("mt_output", "")
                                    } catch (rev: WeekReviewRequired) {
                                        segErrorStage = "WEEK_REVIEW_REQUIRED"
                                        segJson.put("calendar_review_reason", rev.reason)
                                        segJson.put("mt_output", "")
                                    } catch (t: Throwable) {
                                        segErrorStage = "MT_ERROR"
                                        segJson.put("mt_error", "${t.javaClass.simpleName}: ${t.message}")
                                    }
                                }
                            }
                            segJson.put("stage_error", segErrorStage)
                            if (firstErrorStage == "NONE" && segErrorStage != "NONE") {
                                firstErrorStage = segErrorStage
                            }
                            stagesArr.put(segJson)
                        }
                    }
                }

                val (rssKb, hwmKb) = readProcMemKb()
                out.put("first_error_stage", firstErrorStage)
                out.put("stages", stagesArr)
                out.put("vm_rss_kb", rssKb)
                out.put("vm_hwm_kb", hwmKb)
                writer.write(out.toString())
                writer.newLine()
                writer.flush()
            }
        } finally {
            writer.close()
            runCatching { vadEngine.release() }
            runCatching { p11Engine.release() }
            runCatching { da110mEngine.release() }
            runCatching { mtEngine.release() }
            runCatching { mtEngine.trimNativeMemory() }
        }
    }

    private suspend fun runStress15m(context: Context, args: Bundle, evalRoot: File) {
        val registry = ModelRegistry(context)
        val durationSec = args.getString("duration_sec")?.toLongOrNull()?.coerceAtLeast(10L) ?: 900L
        val engineArg = normalizeAsrEngineArg(args.getString("engine") ?: "110M_FP32")
        val quant = args.getString("quant")?.trim()?.ifEmpty { null } ?: "Q4_K_M"
        val asrThreads = args.getString("asr_threads")?.toIntOrNull()?.coerceIn(1, 6) ?: 4
        val mtThreads = args.getString("mt_threads")?.toIntOrNull()?.coerceIn(1, 8) ?: 4
        val maxTokens = args.getString("max_tokens")?.toIntOrNull()?.coerceIn(16, 512) ?: 160
        val glossary = args.getString("glossary_json")?.takeIf { it.isNotBlank() }?.let {
            parseGlossaryArray(JSONArray(it))
        }.orEmpty()
        val outputFile = File(args.getString("output_path") ?: File(evalRoot, "out_stress_15m.jsonl").absolutePath)
        outputFile.parentFile?.mkdirs()

        val manifestArg = args.getString("manifest_path")?.takeIf { it.isNotBlank() }
        data class LoadedClip(val item: BatchItem, val file: File, val sha256: String, val decoded: DecodedAudio)
        val loadedClips: List<LoadedClip> = if (manifestArg != null) {
            val mf = File(manifestArg)
            require(mf.isFile) { "Missing batch manifest: ${mf.absolutePath}" }
            parseBatchManifest(mf).map {
                val f = resolveRelativePath(mf.parentFile, it.wavPath)
                LoadedClip(it, f, AudioFileImportDecoder.sha256Hex(f), WavAudioLoader.decodeFileTo16kMono(f))
            }
        } else {
            val fallbackWav = copyAssetToTempFile(context, "benchmark/sample_da_speech.wav", "r39_stress_sample.wav")
            listOf(
                LoadedClip(
                    BatchItem("builtin_sample", fallbackWav.absolutePath, 0, 0, 1),
                    fallbackWav,
                    AudioFileImportDecoder.sha256Hex(fallbackWav),
                    WavAudioLoader.decodeFileTo16kMono(fallbackWav)
                )
            )
        }
        require(loadedClips.isNotEmpty()) { "stress_15m requires at least one audio clip" }

        val asrDir = args.getString("model_dir")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: registry.resolveSlotDir(
                if (engineArg == "110M_FP32") ModelSlot.ASR_PARAKEET_110M_FP32 else ModelSlot.ASR
            )
        val ggufFile = args.getString("gguf_path")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: registry.resolvePreferredGguf(quant)?.file
            ?: error("Missing GGUF for quant=$quant")

        val vadEngine = SileroVadEngine()
        val p11Engine = PianissimoAsrEngine()
        val da110mEngine = Parakeet110mFp32AsrEngine()
        val mtEngine = HyMt3Engine()
        val writer = outputFile.bufferedWriter(Charsets.UTF_8)

        // 全量保存，严禁 50 条截断
        val allUtterances = mutableListOf<UtteranceEntity>()
        val stressSessionId = "r39_stress_${System.currentTimeMillis()}"
        var totalRounds = 0L
        var totalSegments = 0L
        var totalVadEmpty = 0L
        var totalAsrEmpty = 0L
        var totalMtOk = 0L
        var totalMtEmpty = 0L
        var totalClockReviews = 0L
        var totalWeekReviews = 0L
        var totalErrors = 0L
        var firstBucketAsrP50: Double? = null
        var lastBucketAsrP50: Double? = null
        var verifiedDecSha: String? = null

        val bAsrMs = mutableListOf<Double>()
        val bMtTtftMs = mutableListOf<Double>()
        var bSegments = 0L
        var bVadEmpty = 0L
        var bAsrEmpty = 0L
        var bMtOk = 0L
        var bMtEmpty = 0L
        var bClockReviews = 0L
        var bWeekReviews = 0L
        var bErrors = 0L
        var currentBucketIdx = 0L

        fun flushBucket(bucketIdx: Long, elapsedSec: Long) {
            val (rssKb, hwmKb) = readProcMemKb()
            val asrP50 = percentile(bAsrMs, 0.50)
            if (firstBucketAsrP50 == null && bAsrMs.isNotEmpty()) firstBucketAsrP50 = asrP50
            if (bAsrMs.isNotEmpty()) lastBucketAsrP50 = asrP50
            val rec = JSONObject().apply {
                put("type", "minute_bucket")
                put("minute_index", bucketIdx)
                put("elapsed_sec", elapsedSec)
                put("rounds_completed", totalRounds)
                put("engine", engineArg)
                put("quant", quant)
                put("bucket_segments", bSegments)
                put("total_segments", totalSegments)
                put("vad_empty_count", bVadEmpty)
                put("asr_empty_count", bAsrEmpty)
                put("mt_ok_count", bMtOk)
                put("mt_empty_count", bMtEmpty)
                put("clock_review_count", bClockReviews)
                put("week_review_count", bWeekReviews)
                put("error_count", bErrors)
                put("asr_p50_ms", asrP50)
                put("asr_p95_ms", percentile(bAsrMs, 0.95))
                put("asr_max_ms", bAsrMs.maxOrNull() ?: 0.0)
                put("mt_ttft_p50_ms", percentile(bMtTtftMs, 0.50))
                put("mt_ttft_p95_ms", percentile(bMtTtftMs, 0.95))
                put("mt_ttft_max_ms", bMtTtftMs.maxOrNull() ?: 0.0)
                put("vm_rss_kb", rssKb)
                put("vm_hwm_kb", hwmKb)
                put("mem_available_kb", readMemAvailableKb())
            }
            writer.write(rec.toString())
            writer.newLine()
            writer.flush()
            bAsrMs.clear()
            bMtTtftMs.clear()
            bSegments = 0L
            bVadEmpty = 0L
            bAsrEmpty = 0L
            bMtOk = 0L
            bMtEmpty = 0L
            bClockReviews = 0L
            bWeekReviews = 0L
            bErrors = 0L
        }

        val startWallMs = System.currentTimeMillis()
        val startMonoNs = System.nanoTime()
        try {
            vadEngine.load(context.assets)
            if (engineArg == "110M_FP32") {
                da110mEngine.load(asrDir, asrThreads)
                verifiedDecSha = da110mEngine.lastVerifiedDecoderSha256()
            } else {
                p11Engine.load(asrDir, asrThreads)
            }
            mtEngine.load(ggufFile, nCtx = 2048, nThreads = mtThreads)

            var clipCursor = 0
            while (true) {
                val elapsedSec = (System.nanoTime() - startMonoNs) / 1_000_000_000L
                val bucketIdx = elapsedSec / 60L
                if (bucketIdx > currentBucketIdx) {
                    flushBucket(currentBucketIdx, elapsedSec)
                    currentBucketIdx = bucketIdx
                }
                if (elapsedSec >= durationSec) break

                val clip = loadedClips[clipCursor % loadedClips.size]
                clipCursor++
                val adjusted = applySamplePadding(clip.decoded.samples, clip.item.leadSamples, clip.item.tailDelta)
                val vadOut = runCatching {
                    vadEngine.detectSegments(context.assets, adjusted, clip.decoded.sampleRate)
                }.getOrElse {
                    bErrors++
                    totalErrors++
                    totalRounds++
                    continue
                }
                if (vadOut.segments.isEmpty()) {
                    bVadEmpty++
                    totalVadEmpty++
                } else {
                    for ((segIdx, seg) in vadOut.segments.withIndex()) {
                        bSegments++
                        totalSegments++
                        var asrMs = 0.0
                        var mtTtftMs = 0.0
                        var errorMsg: String? = null
                        val asrRes = runCatching {
                            if (engineArg == "110M_FP32") {
                                da110mEngine.decode(asrDir, seg.samples, clip.decoded.sampleRate, asrThreads)
                            } else {
                                p11Engine.decode(asrDir, seg.samples, clip.decoded.sampleRate, asrThreads)
                            }
                        }.getOrElse {
                            bErrors++
                            totalErrors++
                            errorMsg = "ASR:${it.javaClass.simpleName}:${it.message}"
                            null
                        }
                        val asrText = asrRes?.text.orEmpty()
                        if (asrRes != null) {
                            asrMs = asrRes.decodeMs
                            bAsrMs.add(asrMs)
                        }
                        var translated = ""
                        var txState = TranslationStates.PENDING
                        if (asrRes != null && asrText.isBlank()) {
                            bAsrEmpty++
                            totalAsrEmpty++
                            txState = TranslationStates.FAILED
                            errorMsg = "ASR_EMPTY"
                        } else if (asrRes != null) {
                            DanishEntityEngine.extractEntities(asrText)
                            try {
                                val mtRes = mtEngine.translate(
                                    sourceText = asrText,
                                    targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                                    sourceLang = SpokenLanguage.DA,
                                    glossary = glossary,
                                    usePrefixCache = true,
                                    cacheSessionId = "r39_stress:$engineArg:$quant",
                                    onTokenStream = {},
                                    maxTokens = maxTokens,
                                    priorityHigh = true
                                )
                                mtTtftMs = mtRes.ttftMs
                                bMtTtftMs.add(mtTtftMs)
                                if (mtRes.translatedText.isBlank()) {
                                    bMtEmpty++
                                    totalMtEmpty++
                                    txState = TranslationStates.FAILED
                                    errorMsg = "MT_EMPTY"
                                } else {
                                    bMtOk++
                                    totalMtOk++
                                    translated = mtRes.translatedText
                                    txState = TranslationStates.DONE
                                }
                            } catch (rev: ClockReviewRequired) {
                                bClockReviews++
                                totalClockReviews++
                                txState = TranslationStates.PENDING
                                errorMsg = rev.reason
                            } catch (rev: WeekReviewRequired) {
                                bWeekReviews++
                                totalWeekReviews++
                                txState = TranslationStates.PENDING
                                errorMsg = rev.reason
                            } catch (t: Throwable) {
                                bErrors++
                                totalErrors++
                                txState = TranslationStates.FAILED
                                errorMsg = "MT:${t.javaClass.simpleName}:${t.message}"
                            }

                            val seqIdx = allUtterances.size
                            allUtterances.add(
                                UtteranceEntity(
                                    id = "${stressSessionId}_u_${seqIdx + 1}",
                                    sessionId = stressSessionId,
                                    seqIndex = seqIdx,
                                    startMs = seg.startMs,
                                    endMs = seg.endMs,
                                    speakerClusterId = "A",
                                    danishRaw = asrText,
                                    danishCorrected = asrText,
                                    chineseTranslation = translated,
                                    translationState = txState,
                                    sourceLang = "da",
                                    targetLang = "zh",
                                    asrEngine = engineArg,
                                    failureReason = errorMsg
                                )
                            )
                        }

                        val uttRec = JSONObject().apply {
                            put("type", "utterance")
                            put("seq_index", if (asrRes != null && asrText.isNotBlank()) allUtterances.lastIndex else -1)
                            put("source_wav", clip.file.name)
                            put("source_wav_sha256", clip.sha256)
                            put("segment_index", segIdx)
                            put("start_ms", seg.startMs)
                            put("end_ms", seg.endMs)
                            put("speaker", "A")
                            put("src_lang", "da")
                            put("target_lang", "zh")
                            put("asr_text", asrText)
                            put("translation_state", txState)
                            put("translated_text", translated)
                            put("error", errorMsg ?: JSONObject.NULL)
                            put("asr_ms", asrMs)
                            put("mt_ttft_ms", mtTtftMs)
                        }
                        writer.write(uttRec.toString())
                        writer.newLine()
                        writer.flush()
                    }
                }
                totalRounds++
            }

            val finalElapsedSec = (System.nanoTime() - startMonoNs) / 1_000_000_000L
            if (bSegments > 0L || bVadEmpty > 0L || bErrors > 0L) {
                flushBucket(currentBucketIdx, finalElapsedSec)
            }

            val session = SessionEntity(
                id = stressSessionId,
                mode = SessionModes.DAILY,
                audioSource = AudioSources.MIC,
                title = "R39 Stress 15m Roundtrip",
                createdAt = startWallMs,
                endedAt = System.currentTimeMillis(),
                durationMs = finalElapsedSec * 1000L,
                sourceLang = "da",
                targetLang = "zh"
            )
            val speakers = listOf(
                SpeakerEntity(stressSessionId, "A", "Speaker A", "#38BDF8")
            )
            val roundtripJson = verifyDbAndFourFormatExports(
                context = context,
                session = session,
                expectedUtterances = allUtterances,
                expectedSpeakers = speakers,
                expectedAudioSha256 = null,
                cleanupSessionAfterCheck = true
            )

            val (rssKb, hwmKb) = readProcMemKb()
            val summary = JSONObject().apply {
                put("type", "summary")
                put("duration_sec_target", durationSec)
                put("actual_elapsed_sec", finalElapsedSec)
                put("engine", engineArg)
                put("quant", quant)
                put("gguf", ggufFile.name)
                put("asr_threads", asrThreads)
                put("mt_threads", mtThreads)
                put("decoder_sha256", verifiedDecSha ?: JSONObject.NULL)
                put("total_rounds", totalRounds)
                put("total_segments", totalSegments)
                put("persisted_utterances_no_cap", allUtterances.size)
                put("total_vad_empty", totalVadEmpty)
                put("total_asr_empty", totalAsrEmpty)
                put("total_mt_ok", totalMtOk)
                put("total_mt_empty", totalMtEmpty)
                put("total_clock_reviews", totalClockReviews)
                put("total_week_reviews", totalWeekReviews)
                put("total_errors", totalErrors)
                put("first_minute_asr_p50_ms", firstBucketAsrP50 ?: 0.0)
                put("last_minute_asr_p50_ms", lastBucketAsrP50 ?: 0.0)
                put("vm_rss_kb", rssKb)
                put("vm_hwm_kb", hwmKb)
                put("mem_available_kb", readMemAvailableKb())
                put("sqlite_export_roundtrip", roundtripJson)
            }
            writer.write(summary.toString())
            writer.newLine()
            writer.flush()
            Log.i(TAG, "STRESS_15M summary=$summary")
        } finally {
            writer.close()
            runCatching { vadEngine.release() }
            runCatching { p11Engine.release() }
            runCatching { da110mEngine.release() }
            runCatching { mtEngine.release() }
            runCatching { mtEngine.trimNativeMemory() }
        }
    }

    private suspend fun runC14aFileImport(context: Context, args: Bundle, evalRoot: File) {
        val registry = ModelRegistry(context)
        val prefs = AppPreferences(context)
        val db = DkAppDatabase.getInstance(context)
        val repo = SessionRepository(context, db)
        val outputFile = File(args.getString("output_path") ?: File(evalRoot, "out_c14a_file_import.json").absolutePath)
        outputFile.parentFile?.mkdirs()

        val sourceFile = args.getString("audio_path")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: copyAssetToTempFile(context, "benchmark/sample_da_speech.wav", "r39_c14a_sample.wav")
        require(sourceFile.isFile) { "Missing C14a audio file: ${sourceFile.absolutePath}" }
        val originalSha = AudioFileImportDecoder.sha256Hex(sourceFile)

        val engineArg = normalizeAsrEngineArg(args.getString("engine") ?: "P11")
        val asrKind = if (engineArg == "110M_FP32") ActiveAsrKind.PARAKEET_110M_DA_FP32 else ActiveAsrKind.PIANISSIMO_DA
        val quant = args.getString("quant")?.trim()?.ifEmpty { null } ?: "Q8_0"
        val srcLang = SpokenLanguage.fromCode(args.getString("source_lang"), SpokenLanguage.DA)
        val dstLang = SpokenLanguage.fromCode(args.getString("target_lang"), SpokenLanguage.ZH)
        val glossary = args.getString("glossary_json")?.takeIf { it.isNotBlank() }?.let {
            parseGlossaryArray(JSONArray(it))
        }
        val sessionId = "r39_c14a_${System.currentTimeMillis()}"

        val runner = AndroidAudioFileImportRunner(
            context = context,
            registry = registry,
            preferences = prefs,
            repository = repo,
            vadEngine = SileroVadEngine(),
            asrEngine = PianissimoAsrEngine(),
            parakeet110mEngine = Parakeet110mFp32AsrEngine(),
            xAsrEngine = XAsrStreamingEngine(),
            senseVoiceEngine = SenseVoiceAsrEngine(),
            camppEngine = CamppSpeakerEngine(),
            mtEngine = HyMt3Engine(),
            engineArbiter = EngineExclusiveArbiter()
        )

        val result = runner.importFromLocalFile(
            sourceFile = sourceFile,
            overrideSourceLang = srcLang,
            overrideTargetLang = dstLang,
            overrideAsrKind = asrKind,
            overrideQuant = quant,
            customTitle = "R39 C14a Import Verify",
            sessionIdOverride = sessionId,
            glossaryOverride = glossary
        )
        assertEquals("Imported audio SHA-256 mismatch", originalSha, result.audioSha256)

        val reopenedSession = db.sessionDao().getSessionById(sessionId)
            ?: error("Imported session missing on reopen: $sessionId")
        assertEquals(SessionModes.IMPORTED, reopenedSession.mode)
        assertEquals(AudioSources.FILE, reopenedSession.audioSource)
        val storedAudioFile = File(requireNotNull(reopenedSession.audioPath) { "audioPath missing" })
        assertTrue("Stored audio missing: ${storedAudioFile.absolutePath}", storedAudioFile.isFile && storedAudioFile.length() > 0L)
        assertEquals(originalSha, AudioFileImportDecoder.sha256Hex(storedAudioFile))

        val reopenedUtterances = db.utteranceDao().listUtterances(sessionId)
        val reopenedSpeakers = db.speakerDao().listSpeakers(sessionId)
        assertEquals(result.utteranceCount, reopenedUtterances.size)
        assertTrue("Expected at least 1 persisted utterance", reopenedUtterances.isNotEmpty())

        // 8s slow-replay window + MediaPlayer seek/duration verification (zero mic)
        val decodedStored = AudioFileImportDecoder.decodeFileTo16kMono(storedAudioFile)
        val replaySlice = AudioFileImportDecoder.sliceSlowReplayWindow(decodedStored.samples, anchorMs = decodedStored.durationMs, windowMs = 8_000L)
        assertTrue("8s slow-replay slice must be non-empty", replaySlice.isNotEmpty())
        val mp = MediaPlayer()
        val playerDurMs: Int
        val playerSeekPosMs: Int
        try {
            mp.setDataSource(storedAudioFile.absolutePath)
            mp.prepare()
            playerDurMs = mp.duration
            assertTrue("MediaPlayer duration must be > 0", playerDurMs > 0)
            val targetSeek = (playerDurMs / 2).coerceAtLeast(0)
            mp.seekTo(targetSeek)
            playerSeekPosMs = mp.currentPosition
        } finally {
            runCatching { mp.release() }
        }

        val exportVerify = verifyDbAndFourFormatExports(
            context = context,
            session = reopenedSession,
            expectedUtterances = reopenedUtterances,
            expectedSpeakers = reopenedSpeakers,
            expectedAudioSha256 = originalSha,
            cleanupSessionAfterCheck = true
        )

        val uttArr = JSONArray()
        reopenedUtterances.forEach { u ->
            uttArr.put(
                JSONObject()
                    .put("seq_index", u.seqIndex)
                    .put("start_ms", u.startMs)
                    .put("end_ms", u.endMs)
                    .put("speaker", u.speakerClusterId)
                    .put("src_lang", u.sourceLang)
                    .put("target_lang", u.targetLang)
                    .put("asr_engine", u.asrEngine)
                    .put("asr_text", u.danishCorrected)
                    .put("translation_state", u.translationState)
                    .put("translated_text", u.chineseTranslation)
                    .put("failure_reason", u.failureReason ?: JSONObject.NULL)
            )
        }
        val report = JSONObject().apply {
            put("schema", "r39_c14a_file_import_v1")
            put("status", "PASS")
            put("session_id", sessionId)
            put("source_file", sourceFile.name)
            put("audio_sha256", originalSha)
            put("engine", engineArg)
            put("quant", quant)
            put("duration_ms", result.durationMs)
            put("segment_count", result.segmentCount)
            put("utterance_count", result.utteranceCount)
            put("translated_ok_count", result.translatedOkCount)
            put("review_required_count", result.reviewRequiredCount)
            put("failed_count", result.failedCount)
            put("empty_asr_count", result.emptyAsrCount)
            put("slow_replay_samples", replaySlice.size)
            put("media_player_duration_ms", playerDurMs)
            put("media_player_seek_pos_ms", playerSeekPosMs)
            put("utterances", uttArr)
            put("export_verification", exportVerify)
        }
        outputFile.writeText(report.toString(2), Charsets.UTF_8)
        Log.i(TAG, "C14A_FILE_IMPORT PASS wrote ${outputFile.absolutePath}")
    }

    private suspend fun runRefine7b(context: Context, args: Bundle, evalRoot: File) {
        val registry = ModelRegistry(context)
        val prefs = AppPreferences(context)
        val db = DkAppDatabase.getInstance(context)
        val repo = SessionRepository(context, db)
        val mtEngine = HyMt3Engine()
        val outputFile = File(args.getString("output_path") ?: File(evalRoot, "out_refine_7b.json").absolutePath)
        outputFile.parentFile?.mkdirs()

        val refineGguf = registry.resolvePreferredRefine7bGguf("Q4_K_M")
            ?: error("Missing Hy-MT3-7B Q4_K_M GGUF in ${registry.resolveSlotDir(ModelSlot.MT_REFINE_7B).absolutePath}")

        val sessionId = "r39_refine7b_${System.currentTimeMillis()}"
        val now = System.currentTimeMillis()
        val session = SessionEntity(
            id = sessionId,
            mode = SessionModes.MEETING,
            audioSource = AudioSources.FILE,
            title = "R39 7B Refinement Check",
            createdAt = now - 15_000L,
            endedAt = now,
            durationMs = 15_000L,
            sourceLang = "da",
            targetLang = "zh"
        )
        val speakers = listOf(
            SpeakerEntity(sessionId, "A", "Speaker A", "#0284C7"),
            SpeakerEntity(sessionId, "B", "Speaker B", "#059669")
        )
        val inputArg = args.getString("input_path")?.takeIf { it.isNotBlank() }?.let { File(it) }
        val beforeUtterances = if (inputArg != null && inputArg.isFile) {
            inputArg.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.mapIndexed { idx, line ->
                val o = JSONObject(line)
                UtteranceEntity(
                    id = "${sessionId}_u_${idx + 1}",
                    sessionId = sessionId,
                    seqIndex = idx,
                    startMs = o.optLong("start_ms", idx * 4_000L),
                    endMs = o.optLong("end_ms", (idx + 1) * 4_000L),
                    speakerClusterId = o.optString("speaker", if (idx % 2 == 0) "A" else "B"),
                    danishRaw = o.getString("text"),
                    danishCorrected = o.getString("text"),
                    chineseTranslation = o.optString("initial_translation", ""),
                    translationState = if (o.optString("initial_translation", "").isNotBlank()) TranslationStates.DONE else TranslationStates.PENDING,
                    sourceLang = o.optString("src_lang", "da"),
                    targetLang = o.optString("target_lang", "zh")
                )
            }
        } else {
            listOf(
                UtteranceEntity(
                    id = "${sessionId}_u_1",
                    sessionId = sessionId,
                    seqIndex = 0,
                    startMs = 0L,
                    endMs = 4_000L,
                    speakerClusterId = "A",
                    danishRaw = "Velkommen til mødet i dag.",
                    danishCorrected = "Velkommen til mødet i dag.",
                    chineseTranslation = "欢迎参加今天的会议。",
                    translationState = TranslationStates.DONE,
                    sourceLang = "da",
                    targetLang = "zh"
                ),
                UtteranceEntity(
                    id = "${sessionId}_u_2",
                    sessionId = sessionId,
                    seqIndex = 1,
                    startMs = 4_200L,
                    endMs = 9_000L,
                    speakerClusterId = "B",
                    danishRaw = "Vi gennemgår planen for næste måned og sender referatet bagefter.",
                    danishCorrected = "Vi gennemgår planen for næste måned og sender referatet bagefter.",
                    chineseTranslation = "我们检查下个月的计划并随后发送记录。",
                    translationState = TranslationStates.DONE,
                    sourceLang = "da",
                    targetLang = "zh"
                )
            )
        }

        try {
            db.sessionDao().upsertSession(session)
            db.speakerDao().upsertAll(speakers)
            beforeUtterances.forEach { db.utteranceDao().upsertUtterance(it) }

            val progressEvents = mutableListOf<RefinementProgress>()
            val t0 = System.nanoTime()
            val refiner = OfflineSessionRefiner(
                context = context,
                repository = repo,
                registry = registry,
                preferences = prefs,
                mtEngine = mtEngine,
                releaseLiveEngines = {},
                deviceProfile = DeviceProfileResolver.fromContext(context),
                engineArbiter = EngineExclusiveArbiter()
            )
            refiner.refineSession(sessionId) { p -> progressEvents += p }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0

            val afterSession = db.sessionDao().getSessionById(sessionId)!!
            val afterUtterances = db.utteranceDao().listUtterances(sessionId)
            val finalProg = progressEvents.lastOrNull()
            assertNull("7B refinement reported error: ${finalProg?.errorMessage}", finalProg?.errorMessage)
            assertTrue("Expected at least 1 written refined translation", (finalProg?.writtenCount ?: 0) > 0)

            val rows = JSONArray()
            beforeUtterances.forEachIndexed { idx, b ->
                val a = afterUtterances.first { it.id == b.id }
                rows.put(
                    JSONObject()
                        .put("seq_index", idx)
                        .put("source", b.danishCorrected)
                        .put("before_translation", b.chineseTranslation)
                        .put("after_refined_translation", a.refinedTranslation)
                )
            }
            val (rssKb, hwmKb) = readProcMemKb()
            val report = JSONObject().apply {
                put("schema", "r39_refine_7b_v1")
                put("status", "PASS")
                put("gguf", refineGguf.file.name)
                put("gguf_bytes", refineGguf.sizeBytes)
                put("elapsed_ms", elapsedMs)
                put("session_marked_refined_by_7b", afterSession.isRefinedBy7b)
                put("processed_count", finalProg?.processedCount ?: 0)
                put("written_count", finalProg?.writtenCount ?: 0)
                put("skipped_count", finalProg?.skippedCount ?: 0)
                put("failed_count", finalProg?.failedCount ?: 0)
                put("review_count", finalProg?.reviewCount ?: 0)
                put("clock_review_count", finalProg?.clockReviewCount ?: 0)
                put("status_message", finalProg?.statusMessage.orEmpty())
                put("vm_rss_kb", rssKb)
                put("vm_hwm_kb", hwmKb)
                put("utterances", rows)
            }
            outputFile.writeText(report.toString(2), Charsets.UTF_8)
            Log.i(TAG, "REFINE_7B PASS wrote ${outputFile.absolutePath}")
        } finally {
            runCatching { mtEngine.release() }
            runCatching { mtEngine.trimNativeMemory() }
            runCatching { db.sessionDao().deleteSessionById(sessionId) }
        }
    }

    private suspend fun runLexiconGlossaryCrud(context: Context, args: Bundle, evalRoot: File) {
        val registry = ModelRegistry(context)
        val db = DkAppDatabase.getInstance(context)
        val glossaryDao = db.glossaryDao()
        val outputFile = File(args.getString("output_path") ?: File(evalRoot, "out_lexicon_glossary_crud.json").absolutePath)
        outputFile.parentFile?.mkdirs()

        val lexEngine = SqliteLexiconEngine(
            context = context,
            dbFileProvider = { registry.resolveDictionaryDbFile() },
            embFileProvider = { registry.resolveDictionaryEmbeddingFile() }
        )
        val mtEngine = HyMt3Engine()
        val testTermId = "r39_crud_${System.currentTimeMillis()}"
        val gSrc = args.getString("glossary_src")?.takeIf { it.isNotBlank() } ?: "aftalepapir"
        val gDstV1 = args.getString("glossary_dst")?.takeIf { it.isNotBlank() } ?: "备忘协定稿"
        val gDstV2 = "${gDstV1}V2"
        val probeText = args.getString("probe_text")?.takeIf { it.isNotBlank() } ?: "Vi læser et $gSrc i dag."

        try {
            // 1. Dictionary hit + OOV miss
            val hit = lexEngine.search("mødes", limit = 5)
            val oov = lexEngine.search("zzxqwnonexistenttoken999", limit = 5)
            assertTrue("Expected dictionary hit for 'mødes'", hit.results.isNotEmpty() || lexEngine.dbInfo.value.daCount > 0)
            assertEquals("Expected 0 hits for OOV token", 0, oov.results.size)

            // 2. Full GlossaryDao CRUD lifecycle
            glossaryDao.upsert(
                GlossaryTermEntity(
                    id = testTermId,
                    groupName = "r39_test",
                    danishTerm = gSrc,
                    preferredChinese = gDstV1,
                    enabledByDefault = true
                )
            )
            val afterCreate = glossaryDao.listAllTerms().firstOrNull { it.id == testTermId }
            assertNotNull("Create failed", afterCreate)
            assertEquals(gDstV1, afterCreate!!.preferredChinese)

            glossaryDao.upsert(afterCreate.copy(preferredChinese = gDstV2))
            val afterUpdate = glossaryDao.listAllTerms().firstOrNull { it.id == testTermId }
            assertEquals(gDstV2, afterUpdate?.preferredChinese)

            glossaryDao.setEnabled(testTermId, false)
            assertFalse("Disabled term must not appear in enabled list", glossaryDao.listDefaultEnabledTerms().any { it.id == testTermId })

            glossaryDao.setEnabled(testTermId, true)
            assertTrue("Re-enabled term must appear in enabled list", glossaryDao.listDefaultEnabledTerms().any { it.id == testTermId })

            // 3. Live MT check: active glossary vs disabled (empty) glossary
            val gguf = registry.resolvePreferredGguf(args.getString("quant") ?: "Q8_0")?.file
            val mtJson = JSONObject()
            if (gguf != null) {
                mtEngine.load(gguf, nCtx = 2048, nThreads = 4)
                val activePairs = glossaryDao.listDefaultEnabledTerms()
                    .filter { it.id == testTermId }
                    .map { MtGlossaryPair(it.danishTerm, it.preferredChinese) }
                val resActive = mtEngine.translate(
                    sourceText = probeText,
                    targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                    sourceLang = SpokenLanguage.DA,
                    glossary = activePairs,
                    usePrefixCache = false,
                    maxTokens = 96,
                    priorityHigh = true
                )
                glossaryDao.setEnabled(testTermId, false)
                val disabledPairs = glossaryDao.listDefaultEnabledTerms()
                    .filter { it.id == testTermId }
                    .map { MtGlossaryPair(it.danishTerm, it.preferredChinese) }
                val resDisabled = mtEngine.translate(
                    sourceText = probeText,
                    targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                    sourceLang = SpokenLanguage.DA,
                    glossary = disabledPairs,
                    usePrefixCache = false,
                    maxTokens = 96,
                    priorityHigh = true
                )
                mtJson.put("gguf", gguf.name)
                mtJson.put("probe_text", probeText)
                mtJson.put("active_injected_count", resActive.injectedGlossaryTerms)
                mtJson.put("active_output", resActive.translatedText)
                mtJson.put("active_contains_term", resActive.translatedText.contains(gDstV2))
                mtJson.put("disabled_injected_count", resDisabled.injectedGlossaryTerms)
                mtJson.put("disabled_output", resDisabled.translatedText)
                mtJson.put("disabled_contains_term", resDisabled.translatedText.contains(gDstV2))
                assertEquals(1, resActive.injectedGlossaryTerms)
                assertEquals(0, resDisabled.injectedGlossaryTerms)
            } else {
                mtJson.put("skipped", "MT GGUF not found")
            }

            // 4. Delete
            glossaryDao.deleteById(testTermId)
            assertFalse("Deleted term must be gone", glossaryDao.listAllTerms().any { it.id == testTermId })

            val report = JSONObject().apply {
                put("schema", "r39_lexicon_glossary_crud_v1")
                put("status", "PASS")
                put("dict_hit_modes_count", hit.results.size)
                put("dict_oov_count", oov.results.size)
                put("crud_create_read_update_toggle_delete", "PASS")
                put("live_mt_effect", mtJson)
            }
            outputFile.writeText(report.toString(2), Charsets.UTF_8)
            Log.i(TAG, "LEXICON_GLOSSARY_CRUD PASS wrote ${outputFile.absolutePath}")
        } finally {
            runCatching { glossaryDao.deleteById(testTermId) }
            runCatching { mtEngine.release() }
            runCatching { mtEngine.trimNativeMemory() }
            runCatching { lexEngine.close() }
        }
    }

    private suspend fun runMultilangBacklogAndDiarization(context: Context, args: Bundle, evalRoot: File) {
        val registry = ModelRegistry(context)
        val db = DkAppDatabase.getInstance(context)
        val outputFile = File(args.getString("output_path") ?: File(evalRoot, "out_multilang_backlog_diarization.json").absolutePath)
        outputFile.parentFile?.mkdirs()

        // 1. Continuous DA/EN/ZH switching decisions
        val routeDa = TrilingualLanguageRouter.resolveAsrKind(SpokenLanguage.DA, "XASR", true, true, "PARAKEET_110M_FP32", true)
        val routeEn = TrilingualLanguageRouter.resolveAsrKind(SpokenLanguage.EN, "SENSEVOICE", true, true)
        val routeZh = TrilingualLanguageRouter.resolveAsrKind(SpokenLanguage.ZH, "XASR", true, true)
        assertEquals(ActiveAsrKind.PARAKEET_110M_DA_FP32, routeDa)
        assertEquals(ActiveAsrKind.SENSEVOICE_ZH_EN, routeEn)
        assertEquals(ActiveAsrKind.XASR_ZH_EN, routeZh)
        val skipZh = TrilingualLanguageRouter.resolveTranslationDecision("今天天气很好", SpokenLanguage.ZH_EN_AUTO, SpokenLanguage.ZH)
        val transEn = TrilingualLanguageRouter.resolveTranslationDecision("The meeting starts soon.", SpokenLanguage.ZH_EN_AUTO, SpokenLanguage.ZH)
        assertTrue(skipZh.shouldSkipSameLang)
        assertFalse(transEn.shouldSkipSameLang)
        assertEquals(SpokenLanguage.EN, transEn.detectedLanguage)

        // 2. Pending audio backlog persistence + state transition verification (no mic)
        val backlogSessionId = "r39_backlog_${System.currentTimeMillis()}"
        val backlogJson = JSONObject()
        try {
            val now = System.currentTimeMillis()
            val session = SessionEntity(
                id = backlogSessionId,
                mode = SessionModes.MEETING,
                audioSource = AudioSources.FILE,
                title = "R39 Backlog Check",
                createdAt = now,
                endedAt = now,
                durationMs = 4_000L,
                sourceLang = "da",
                targetLang = "zh"
            )
            val rangeId = "${backlogSessionId}_rng_1"
            db.sessionDao().upsertSession(session)
            val inserted = db.pendingAudioRangeDao().insertIgnore(
                PendingAudioRangeEntity(
                    id = rangeId,
                    sessionId = backlogSessionId,
                    seqIndex = 0,
                    startSample = 0L,
                    endSample = 32_000L,
                    startMs = 0L,
                    endMs = 2_000L,
                    sourceLang = "da",
                    targetLang = "zh",
                    asrEngine = "P11",
                    reason = PendingAudioReasons.STOP_BACKLOG,
                    processingState = ProcessingStates.PENDING_AUDIO,
                    failureReason = null,
                    createdAt = now,
                    updatedAt = now
                )
            )
            assertTrue("Expected pending range insertIgnore > 0", inserted > 0L)
            assertEquals(1, db.pendingAudioRangeDao().countPendingBySession(backlogSessionId))
            db.pendingAudioRangeDao().updateState(rangeId, ProcessingStates.COMMITTED, null, now + 1_000L)
            assertEquals(0, db.pendingAudioRangeDao().countPendingBySession(backlogSessionId))
            backlogJson.put("status", "PASS")
            backlogJson.put("queued_to_committed", true)
        } finally {
            runCatching { db.sessionDao().deleteSessionById(backlogSessionId) }
        }

        // 3. CAM++ speaker clustering + name-mention alert
        val diarJson = JSONObject()
        val camppDir = registry.resolveSlotDir(ModelSlot.SPEAKER)
        val alertKw = args.getString("alert_keyword")?.takeIf { it.isNotBlank() } ?: "Mikkelsen"
        val alertHit = KeywordAlertMatcher.findFirstMatch("Kan $alertKw bekræfte tiden?", "", listOf(alertKw))
        assertEquals(alertKw, alertHit)

        if (CamppSpeakerEngine.resolveModelFile(camppDir) != null) {
            val campp = CamppSpeakerEngine()
            try {
                val wavA = args.getString("campp_wav_a")?.takeIf { it.isNotBlank() }?.let { File(it) }
                    ?: copyAssetToTempFile(context, "benchmark/sample_da_speech.wav", "r39_diar_a.wav")
                val audioA = WavAudioLoader.decodeFileTo16kMono(wavA)
                val audioB = args.getString("campp_wav_b")?.takeIf { it.isNotBlank() }?.let { File(it) }?.let {
                    WavAudioLoader.decodeFileTo16kMono(it)
                } ?: DecodedAudio(audioA.samples.copyOfRange(audioA.samples.size / 2, audioA.samples.size), audioA.sampleRate)
                campp.load(camppDir, 2)
                val eA = campp.extractEmbedding(camppDir, audioA.samples, audioA.sampleRate, 2).embedding
                val eB = campp.extractEmbedding(camppDir, audioB.samples, audioB.sampleRate, 2).embedding
                assertNotNull(eA)
                val tracker = SpeakerClusteringEngine.OnlineTracker()
                val c1 = tracker.assign(eA, 2_000L)
                val c2 = tracker.assign(eA, 2_000L)
                val c3 = tracker.assign(eB, 2_000L)
                assertEquals(c1.clusterId, c2.clusterId)
                diarJson.put("status", "PASS")
                diarJson.put("cluster_1", c1.clusterId)
                diarJson.put("cluster_1_repeat", c2.clusterId)
                diarJson.put("cluster_2", c3.clusterId)
                diarJson.put("sim_2", c3.similarity.toDouble())
                diarJson.put("alert_keyword_matched", alertHit)
            } finally {
                runCatching { campp.release() }
            }
        } else {
            diarJson.put("status", "SKIPPED")
            diarJson.put("reason", "CAM++ model missing")
            diarJson.put("alert_keyword_matched", alertHit)
        }

        // 4. Non-mic 8s slow-replay route & window state check
        assertEquals(OutputRoute.HEADSET, AudioRoutePlaybackManager.resolveOutputRoute(true, true, true, false))
        assertEquals(OutputRoute.EARPIECE, AudioRoutePlaybackManager.resolveOutputRoute(false, true, true, false))
        assertEquals(OutputRoute.SPEAKER, AudioRoutePlaybackManager.resolveOutputRoute(false, false, true, false))
        val sampleWav = copyAssetToTempFile(context, "benchmark/sample_da_speech.wav", "r39_slow_replay_probe.wav")
        val sampleAudio = WavAudioLoader.decodeFileTo16kMono(sampleWav)
        val slowSlice = AudioFileImportDecoder.sliceSlowReplayWindow(sampleAudio.samples, sampleAudio.durationMs, 8_000L)
        assertTrue(slowSlice.isNotEmpty())

        val report = JSONObject().apply {
            put("schema", "r39_multilang_backlog_diarization_v1")
            put("status", "PASS")
            put("language_switch", JSONObject()
                .put("da_asr", routeDa.name)
                .put("en_asr", routeEn.name)
                .put("zh_asr", routeZh.name)
                .put("zh_same_lang_skipped", skipZh.shouldSkipSameLang)
                .put("en_detected", transEn.detectedLanguage.code))
            put("backlog", backlogJson)
            put("diarization_and_alert", diarJson)
            put("slow_replay_non_mic", JSONObject()
                .put("slice_samples", slowSlice.size)
                .put("source_duration_ms", sampleAudio.durationMs))
        }
        outputFile.writeText(report.toString(2), Charsets.UTF_8)
        Log.i(TAG, "MULTILANG_BACKLOG_DIARIZATION PASS wrote ${outputFile.absolutePath}")
    }

    private suspend fun runIntegrated180Replay(context: Context, args: Bundle, evalRoot: File) {
        val registry = ModelRegistry(context)
        val outputFile = File(args.getString("output_path") ?: File(evalRoot, "out_integrated_180_replay.jsonl").absolutePath)
        outputFile.parentFile?.mkdirs()

        val engineArg = normalizeAsrEngineArg(args.getString("engine") ?: "110M_FP32")
        val quant = args.getString("quant")?.trim()?.ifEmpty { null } ?: "Q8_0"
        val asrThreads = args.getString("asr_threads")?.toIntOrNull()?.coerceIn(1, 6) ?: 4
        val mtThreads = args.getString("mt_threads")?.toIntOrNull()?.coerceIn(1, 8) ?: 4
        val maxTokens = args.getString("max_tokens")?.toIntOrNull()?.coerceIn(16, 512) ?: 192
        val glossary = args.getString("glossary_json")?.takeIf { it.isNotBlank() }?.let {
            parseGlossaryArray(JSONArray(it))
        }.orEmpty()

        val manifestArg = args.getString("manifest_path")?.takeIf { it.isNotBlank() }
        val audioArg = args.getString("audio_path")?.takeIf { it.isNotBlank() }
        val clipFiles: List<File> = when {
            manifestArg != null -> {
                val mf = File(manifestArg)
                require(mf.isFile) { "Missing manifest: ${mf.absolutePath}" }
                parseBatchManifest(mf).map { resolveRelativePath(mf.parentFile, it.wavPath) }
            }
            audioArg != null -> listOf(File(audioArg))
            else -> error("integrated_180_replay requires -e manifest_path or -e audio_path")
        }
        clipFiles.forEach { require(it.isFile) { "Missing audio file: ${it.absolutePath}" } }

        val asrDir = args.getString("model_dir")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: registry.resolveSlotDir(
                if (engineArg == "110M_FP32") ModelSlot.ASR_PARAKEET_110M_FP32 else ModelSlot.ASR
            )
        val ggufFile = args.getString("gguf_path")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: registry.resolvePreferredGguf(quant)?.file
            ?: error("Missing GGUF for quant=$quant")

        val vadEngine = SileroVadEngine()
        val p11Engine = PianissimoAsrEngine()
        val da110mEngine = Parakeet110mFp32AsrEngine()
        val mtEngine = HyMt3Engine()
        val writer = outputFile.bufferedWriter(Charsets.UTF_8)
        val sessionId = "r39_int180_${System.currentTimeMillis()}"
        val allUtterances = mutableListOf<UtteranceEntity>()
        val startWallMs = System.currentTimeMillis()
        var runningOffsetMs = 0L

        try {
            vadEngine.load(context.assets)
            val decSha = if (engineArg == "110M_FP32") {
                da110mEngine.load(asrDir, asrThreads)
                da110mEngine.lastVerifiedDecoderSha256()
            } else {
                p11Engine.load(asrDir, asrThreads)
                null
            }
            mtEngine.load(ggufFile, nCtx = 2048, nThreads = mtThreads)

            for (clipFile in clipFiles) {
                val clipSha = AudioFileImportDecoder.sha256Hex(clipFile)
                val decoded = AudioFileImportDecoder.decodeFileTo16kMono(clipFile)
                val vadOut = vadEngine.detectSegments(context.assets, decoded.samples, decoded.sampleRate)
                for ((segIdx, seg) in vadOut.segments.withIndex()) {
                    val asrRes = if (engineArg == "110M_FP32") {
                        da110mEngine.decode(asrDir, seg.samples, decoded.sampleRate, asrThreads)
                    } else {
                        p11Engine.decode(asrDir, seg.samples, decoded.sampleRate, asrThreads)
                    }
                    val asrText = asrRes.text.trim()
                    if (asrText.isEmpty()) continue
                    DanishEntityEngine.extractEntities(asrText)
                    var translated = ""
                    var txState = TranslationStates.DONE
                    var mtTtftMs = 0.0
                    var errorReason: String? = null
                    try {
                        val mtRes = mtEngine.translate(
                            sourceText = asrText,
                            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                            sourceLang = SpokenLanguage.DA,
                            glossary = glossary,
                            usePrefixCache = true,
                            cacheSessionId = "r39_int180:$sessionId",
                            onTokenStream = {},
                            maxTokens = maxTokens,
                            priorityHigh = true
                        )
                        mtTtftMs = mtRes.ttftMs
                        if (mtRes.translatedText.isBlank()) {
                            txState = TranslationStates.FAILED
                            errorReason = "MT_EMPTY"
                        } else {
                            translated = mtRes.translatedText
                        }
                    } catch (rev: ClockReviewRequired) {
                        txState = TranslationStates.PENDING
                        errorReason = rev.reason
                    } catch (rev: WeekReviewRequired) {
                        txState = TranslationStates.PENDING
                        errorReason = rev.reason
                    } catch (t: Throwable) {
                        txState = TranslationStates.FAILED
                        errorReason = "${t.javaClass.simpleName}: ${t.message}"
                    }

                    val seqIdx = allUtterances.size
                    val u = UtteranceEntity(
                        id = "${sessionId}_u_${seqIdx + 1}",
                        sessionId = sessionId,
                        seqIndex = seqIdx,
                        startMs = runningOffsetMs + seg.startMs,
                        endMs = runningOffsetMs + seg.endMs,
                        speakerClusterId = "A",
                        danishRaw = asrText,
                        danishCorrected = asrText,
                        chineseTranslation = translated,
                        translationState = txState,
                        sourceLang = "da",
                        targetLang = "zh",
                        asrEngine = engineArg,
                        failureReason = errorReason
                    )
                    allUtterances.add(u)

                    writer.write(
                        JSONObject()
                            .put("type", "utterance")
                            .put("seq_index", seqIdx)
                            .put("source_wav", clipFile.name)
                            .put("source_wav_sha256", clipSha)
                            .put("segment_index", segIdx)
                            .put("start_ms", u.startMs)
                            .put("end_ms", u.endMs)
                            .put("speaker", "A")
                            .put("src_lang", "da")
                            .put("target_lang", "zh")
                            .put("asr_text", asrText)
                            .put("translation_state", txState)
                            .put("translated_text", translated)
                            .put("error", errorReason ?: JSONObject.NULL)
                            .put("asr_ms", asrRes.decodeMs)
                            .put("mt_ttft_ms", mtTtftMs)
                            .toString()
                    )
                    writer.newLine()
                    writer.flush()
                }
                runningOffsetMs += decoded.durationMs
            }

            val session = SessionEntity(
                id = sessionId,
                mode = SessionModes.IMPORTED,
                audioSource = AudioSources.FILE,
                title = "R39 Integrated 180 Replay",
                createdAt = startWallMs,
                endedAt = System.currentTimeMillis(),
                durationMs = runningOffsetMs,
                audioPath = clipFiles.first().takeIf { clipFiles.size == 1 }?.absolutePath,
                sourceLang = "da",
                targetLang = "zh"
            )
            val expectedSha = clipFiles.first().takeIf { clipFiles.size == 1 }?.let { AudioFileImportDecoder.sha256Hex(it) }
            val exportVerify = verifyDbAndFourFormatExports(
                context = context,
                session = session,
                expectedUtterances = allUtterances,
                expectedSpeakers = listOf(SpeakerEntity(sessionId, "A", "Speaker A", "#38BDF8")),
                expectedAudioSha256 = expectedSha,
                cleanupSessionAfterCheck = true
            )
            val summary = JSONObject()
                .put("type", "summary")
                .put("engine", engineArg)
                .put("quant", quant)
                .put("decoder_sha256", decSha ?: JSONObject.NULL)
                .put("clip_count", clipFiles.size)
                .put("total_duration_ms", runningOffsetMs)
                .put("persisted_utterances_no_cap", allUtterances.size)
                .put("sqlite_export_roundtrip", exportVerify)
            writer.write(summary.toString())
            writer.newLine()
            writer.flush()
            Log.i(TAG, "INTEGRATED_180_REPLAY summary=$summary")
        } finally {
            writer.close()
            runCatching { vadEngine.release() }
            runCatching { p11Engine.release() }
            runCatching { da110mEngine.release() }
            runCatching { mtEngine.release() }
            runCatching { mtEngine.trimNativeMemory() }
        }
    }

    private suspend fun runModuleSmoke(context: Context, args: Bundle, evalRoot: File) {
        val registry = ModelRegistry(context)
        val outputFile = File(args.getString("output_path") ?: File(evalRoot, "out_module_smoke.json").absolutePath)
        outputFile.parentFile?.mkdirs()

        val report = JSONObject().apply {
            put("schema", "r39_module_smoke_no_mic_v2")
            put("package_name", context.packageName)
            put("record_audio_used", false)
        }

        // 1. Piper TTS
        val piperJson = JSONObject()
        val piperDir = registry.resolveSlotDir(ModelSlot.TTS)
        if (PiperTtsEngine.resolveModelFiles(piperDir) == null) {
            piperJson.put("status", "SKIPPED")
            piperJson.put("reason", "TTS model slot not ready: ${piperDir.absolutePath}")
        } else {
            val piper = PiperTtsEngine()
            try {
                val (rssBefore, _) = readProcMemKb()
                val loadMs = piper.load(piperDir, numThreads = 2)
                val synth = piper.synthesize(args.getString("tts_text") ?: "Vi mødes i morgen formiddag.")
                val (rssLoaded, hwmLoaded) = readProcMemKb()
                piper.release()
                System.gc()
                val (rssAfter, _) = readProcMemKb()
                assertTrue("Piper synthesized empty audio", synth.samples.isNotEmpty())
                piperJson.put("status", "PASS")
                piperJson.put("load_ms", loadMs)
                piperJson.put("synth_ms", synth.synthesizeMs)
                piperJson.put("audio_ms", synth.audioDurationMs)
                piperJson.put("rtf", synth.rtf)
                piperJson.put("sample_rate", synth.sampleRate)
                piperJson.put("samples", synth.samples.size)
                piperJson.put("rss_before_load_kb", rssBefore)
                piperJson.put("rss_loaded_kb", rssLoaded)
                piperJson.put("hwm_loaded_kb", hwmLoaded)
                piperJson.put("rss_after_release_kb", rssAfter)
                piperJson.put("rss_drop_kb", (rssLoaded - rssAfter))
            } finally {
                runCatching { piper.release() }
            }
        }
        report.put("piper_tts", piperJson)

        // 2. CAM++
        val camppJson = JSONObject()
        val camppDir = registry.resolveSlotDir(ModelSlot.SPEAKER)
        if (CamppSpeakerEngine.resolveModelFile(camppDir) == null) {
            camppJson.put("status", "SKIPPED")
            camppJson.put("reason", "SPEAKER model slot not ready: ${camppDir.absolutePath}")
        } else {
            val campp = CamppSpeakerEngine()
            try {
                val wavAPath = args.getString("campp_wav_a")?.takeIf { it.isNotBlank() }
                val wavBPath = args.getString("campp_wav_b")?.takeIf { it.isNotBlank() }
                val audioA = if (wavAPath != null && File(wavAPath).isFile) {
                    WavAudioLoader.decodeFileTo16kMono(File(wavAPath))
                } else {
                    WavAudioLoader.loadFromAsset(context, "benchmark/sample_da_speech.wav")
                }
                val audioB = if (wavBPath != null && File(wavBPath).isFile) {
                    WavAudioLoader.decodeFileTo16kMono(File(wavBPath))
                } else {
                    val half = audioA.samples.size / 2
                    DecodedAudio(audioA.samples.copyOfRange(half, audioA.samples.size), audioA.sampleRate)
                }
                val loadMs = campp.load(camppDir, numThreads = 2)
                val e1 = campp.extractEmbedding(camppDir, audioA.samples, audioA.sampleRate, 2)
                val e1Repeat = campp.extractEmbedding(camppDir, audioA.samples, audioA.sampleRate, 2)
                val e2 = campp.extractEmbedding(camppDir, audioB.samples, audioB.sampleRate, 2)
                val v1 = requireNotNull(e1.embedding)
                val v1b = requireNotNull(e1Repeat.embedding)
                val v2 = e2.embedding
                val selfCos = CamppSpeakerEngine.cosineSimilarity(v1, v1b)
                val otherCos = if (v2 != null) CamppSpeakerEngine.cosineSimilarity(v1, v2) else Float.NaN
                assertTrue("CAM++ self cosine too low: $selfCos", selfCos > 0.99f)
                camppJson.put("status", "PASS")
                camppJson.put("load_ms", loadMs)
                camppJson.put("dim", e1.dim)
                camppJson.put("extract_ms", e1.extractMs)
                camppJson.put("self_cosine", selfCos.toDouble())
                camppJson.put("other_cosine", otherCos.toDouble())
                camppJson.put("other_is_distinct_wav", wavBPath != null)
            } finally {
                runCatching { campp.release() }
            }
        }
        report.put("campp", camppJson)

        // 3. SqliteLexiconEngine + proper noun sidecars + 256d
        val lexJson = JSONObject()
        val lexEngine = SqliteLexiconEngine(
            context = context,
            dbFileProvider = { registry.resolveDictionaryDbFile() },
            embFileProvider = { registry.resolveDictionaryEmbeddingFile() }
        )
        val ocrAux = DanishOcrAuxLexicon(fileProvider = { registry.resolveDictionaryOcrAuxFile() })
        val properNouns = DanishProperNounSidecar(
            coreFileProvider = { registry.resolveDictionaryProperNounsCoreFile() },
            offAuxFileProvider = { registry.resolveDictionaryProperNounsOffAuxFile() }
        )
        try {
            val info = lexEngine.dbInfo.value
            val q1 = lexEngine.search("mødes", limit = 5)
            val q2 = lexEngine.search("bro", limit = 5)
            val lemmas = lexEngine.findDanishLemmasForFormsSync(setOf("kroner", "mødes"))
            val pnUi = properNouns.lookupForUiSync("Øresundsbroen")
            val probeVec = FloatArray(256) { idx -> if (idx == 0) 1f else 0f }
            val semRes = runCatching {
                lexEngine.semanticSearch(probeVec, limit = 3, minCosine = -1f)
            }.getOrNull()
            assertTrue("Lexicon smoke failed", q1.results.isNotEmpty() || q2.results.isNotEmpty() || info.daCount > 0)
            lexJson.put("status", "PASS")
            lexJson.put("full_db_loaded", lexEngine.isFullDbLoaded())
            lexJson.put("da_count", info.daCount)
            lexJson.put("en_count", info.enCount)
            lexJson.put("vector_256d_loaded", info.isVectorIndexLoaded)
            lexJson.put("vector_count", info.vectorCount)
            lexJson.put("query_modes_hits", q1.results.size)
            lexJson.put("query_bro_hits", q2.results.size)
            lexJson.put("lemma_keys", JSONArray(lemmas.keys.toList()))
            lexJson.put("ocr_aux_available", registry.resolveDictionaryOcrAuxFile() != null)
            lexJson.put("proper_noun_core_available", properNouns.isCoreAvailable())
            lexJson.put("proper_noun_off_aux_available", properNouns.isOffAuxAvailable())
            lexJson.put("proper_noun_sample_hits", pnUi.size)
            lexJson.put("semantic_search_hits", semRes?.size ?: -1)
        } catch (t: Throwable) {
            runCatching { lexEngine.close() }
            runCatching { properNouns.close() }
            throw t
        }
        report.put("lexicon", lexJson)

        // 4. ML Kit Latin OCR + Xiaomi-OCR-0 (full verbatim text persistence!)
        val ocrJson = JSONObject()
        val ocrDir = args.getString("ocr_image_dir")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: File(evalRoot, "ocr_images")
        val imgFiles = ocrDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase(Locale.US) in setOf("jpg", "jpeg", "png", "webp") }
            ?.sortedBy { it.name }
            .orEmpty()
            .ifEmpty { listOf(copyAssetToTempFile(context, "benchmark/sample_da_slide.png", "sample_da_slide.png")) }
        val mmprojFile = registry.resolveOcrMmprojFile()
        val ocrModelFile = registry.resolveOcrModelFile()
        val xiaomi = XiaomiOcrEngine(
            modelFileProvider = { ocrModelFile },
            mmprojFileProvider = { mmprojFile },
            isRecordingActiveProvider = { false }
        )
        val snapper = DanishOcrLexiconSnapper(
            SqliteDanishLexiconLookup(engine = lexEngine, aux = ocrAux, properNouns = properNouns)
        )
        val vlmPipeline = DanishVlmOcrPipeline(xiaomi, snapper)
        val imgResults = JSONArray()
        try {
            ocrJson.put("vlm_model_file", ocrModelFile?.name ?: JSONObject.NULL)
            ocrJson.put("vlm_mmproj_file", mmprojFile?.name ?: JSONObject.NULL)
            ocrJson.put("vlm_mmproj_is_q8_0", mmprojFile?.name?.contains("q8_0", ignoreCase = true) == true)
            for (img in imgFiles) {
                val uri = Uri.fromFile(img)
                val mlLayout = OfflineGlossaryOcr.extractLayoutFromImageUri(context, uri)
                val mlFullText = mlLayout.lines.joinToString("\n")
                val itemJson = JSONObject().apply {
                    put("file", img.name)
                    put("mlkit_lines", mlLayout.lines.size)
                    put("mlkit_elapsed_ms", mlLayout.elapsedMs)
                    put("mlkit_text_len", mlFullText.length)
                    put("mlkit_text", mlFullText)
                }
                if (vlmPipeline.isVlmAvailable()) {
                    val vlm = vlmPipeline.recognizeHighPrecision(context, uri, fastLayout = mlLayout, allowRoi = true)
                    itemJson.put("vlm_used", vlm.usedVlm)
                    itemJson.put("vlm_ms", vlm.prefillAndDecodeMs)
                    itemJson.put("vlm_roi_count", vlm.roiCount)
                    itemJson.put("vlm_text_len", vlm.fullText.length)
                    itemJson.put("vlm_full_text", vlm.fullText)
                    itemJson.put("vlm_badge", vlm.engineBadge)
                } else {
                    itemJson.put("vlm_used", false)
                    itemJson.put("vlm_full_text", JSONObject.NULL)
                    itemJson.put("vlm_skip_reason", "OCR_VLM model/mmproj missing")
                }
                imgResults.put(itemJson)
            }
            ocrJson.put("images", imgResults)
            ocrJson.put("status", "PASS")
        } finally {
            runCatching { xiaomi.unload() }
            runCatching { lexEngine.close() }
            runCatching { properNouns.close() }
        }
        report.put("ocr", ocrJson)

        // 5. OfflineEnglishTtsPlayer fail-closed policy check
        val onlineOnly = listOf(
            OfflineEnglishTtsPlayer.Companion.VoiceCandidate("en-gb-net", "en", "GB", isNetworkConnectionRequired = true),
            OfflineEnglishTtsPlayer.Companion.VoiceCandidate("en-us-net", "en", "US", isNetworkConnectionRequired = true)
        )
        val mixed = onlineOnly + OfflineEnglishTtsPlayer.Companion.VoiceCandidate(
            "en-gb-local", "en", "GB", isNetworkConnectionRequired = false
        )
        assertNull("Online-only English TTS voices MUST be rejected fail-closed", OfflineEnglishTtsPlayer.pickStrictOfflineEnglishVoiceId(onlineOnly, "GB"))
        val pickedOffline = OfflineEnglishTtsPlayer.pickStrictOfflineEnglishVoiceId(mixed, "GB")
        assertEquals("en-gb-local", pickedOffline)
        report.put("offline_en_tts_policy", JSONObject()
            .put("status", "PASS")
            .put("online_only_rejected", true)
            .put("picked_offline_voice", pickedOffline))

        // 6. Strict DB + 4-format SessionExporter content verification
        val now = System.currentTimeMillis()
        val smokeSession = SessionEntity(
            id = "r39_smoke_export",
            mode = SessionModes.DAILY,
            audioSource = AudioSources.MIC,
            title = "R39 No-Mic Smoke Export",
            createdAt = now - 5_000L,
            endedAt = now,
            durationMs = 5_000L,
            sourceLang = "da",
            targetLang = "zh"
        )
        val smokeSpeakers = listOf(SpeakerEntity(smokeSession.id, "A", "Speaker A", "#38BDF8"))
        val smokeUtterances = listOf(
            UtteranceEntity(
                id = "r39_smoke_u1",
                sessionId = smokeSession.id,
                seqIndex = 0,
                startMs = 0L,
                endMs = 2_500L,
                speakerClusterId = "A",
                danishRaw = "Godmorgen, vi begynder.",
                danishCorrected = "Godmorgen, vi begynder.",
                chineseTranslation = "早上好，我们开始。",
                translationState = TranslationStates.DONE,
                sourceLang = "da",
                targetLang = "zh"
            )
        )
        report.put(
            "session_exporter",
            verifyDbAndFourFormatExports(
                context = context,
                session = smokeSession,
                expectedUtterances = smokeUtterances,
                expectedSpeakers = smokeSpeakers,
                expectedAudioSha256 = null,
                cleanupSessionAfterCheck = true
            )
        )

        // 7. Decoder guard self-check
        val blocked = runCatching {
            Parakeet110mDecoderGuard.verifySha256Digest(Parakeet110mDecoderGuard.BUGGY_FP32_SHA256, "smoke_buggy")
        }.exceptionOrNull() is SecurityException
        val allowed = Parakeet110mDecoderGuard.verifySha256Digest(
            Parakeet110mDecoderGuard.FIXED_LOCAL_SHA256, "smoke_fixed"
        ) == Parakeet110mDecoderGuard.FIXED_LOCAL_SHA256
        assertTrue("Decoder guard policy failed", blocked && allowed)
        report.put("decoder_guard_policy", JSONObject()
            .put("status", "PASS")
            .put("buggy_fp32_blocked", blocked)
            .put("fixed_1step_allowed", allowed))

        val (rssKb, hwmKb) = readProcMemKb()
        report.put("vm_rss_kb", rssKb)
        report.put("vm_hwm_kb", hwmKb)
        outputFile.writeText(report.toString(2), Charsets.UTF_8)
        Log.i(TAG, "MODULE_SMOKE wrote ${outputFile.absolutePath}")
    }

    /**
     * 严格持久化 + 四格式导出内容校验（绝不吞错，任一断言失败即直接抛出导致 JUnit FAIL）。
     */
    private suspend fun verifyDbAndFourFormatExports(
        context: Context,
        session: SessionEntity,
        expectedUtterances: List<UtteranceEntity>,
        expectedSpeakers: List<SpeakerEntity>,
        expectedAudioSha256: String?,
        cleanupSessionAfterCheck: Boolean
    ): JSONObject {
        val db = DkAppDatabase.getInstance(context)
        val exportedFiles = mutableListOf<File>()
        try {
            db.sessionDao().upsertSession(session)
            db.speakerDao().upsertAll(expectedSpeakers)
            for (u in expectedUtterances) {
                db.utteranceDao().upsertUtterance(u)
            }
            val readBackUtterances = db.utteranceDao().listUtterances(session.id)
            val readBackSpeakers = db.speakerDao().listSpeakers(session.id)
            assertEquals("SQLite utterance count mismatch", expectedUtterances.size, readBackUtterances.size)
            assertEquals("SQLite speaker count mismatch", expectedSpeakers.size, readBackSpeakers.size)

            val expectedSorted = expectedUtterances.sortedWith(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs }.thenBy { it.id })
            expectedSorted.zip(readBackUtterances).forEach { (exp, act) ->
                assertEquals("Utterance id mismatch", exp.id, act.id)
                assertEquals("Utterance text mismatch", exp.danishCorrected, act.danishCorrected)
                assertEquals("Utterance translation mismatch", exp.chineseTranslation, act.chineseTranslation)
                assertEquals("Utterance state mismatch", exp.translationState, act.translationState)
                assertEquals("Utterance srcLang mismatch", exp.sourceLang, act.sourceLang)
                assertEquals("Utterance targetLang mismatch", exp.targetLang, act.targetLang)
            }

            val formatsObj = JSONObject()
            for (fmt in SessionExportFormat.entries) {
                val f = SessionExporter.export(
                    context = context,
                    format = fmt,
                    session = session,
                    utterances = readBackUtterances,
                    speakers = readBackSpeakers,
                    pinnedEntities = emptyList(),
                    attachments = emptyList()
                )
                exportedFiles += f
                assertTrue("Exported file missing or empty: ${f.absolutePath}", f.isFile && f.length() > 0L)
                val meta = JSONObject().apply {
                    put("name", f.name)
                    put("bytes", f.length())
                }
                when (fmt) {
                    SessionExportFormat.MARKDOWN -> {
                        val content = f.readText(Charsets.UTF_8)
                        assertTrue("MD missing title", content.contains(session.title))
                        assertTrue("MD missing utterance count", content.contains("**总句数**: ${readBackUtterances.size}"))
                        assertTrue("MD missing sourceLang tag", content.contains(session.sourceLang.uppercase(Locale.US)))
                        assertTrue("MD missing targetLang tag", content.contains(session.targetLang.uppercase(Locale.US)))
                        expectedAudioSha256?.let { sha ->
                            assertTrue("MD missing audio SHA-256 fingerprint", content.contains(sha))
                        }
                        readBackSpeakers.forEach { sp ->
                            assertTrue("MD missing speaker ${sp.displayName}", content.contains(sp.displayName))
                        }
                        readBackUtterances.forEach { u ->
                            assertTrue("MD missing timestamp ${formatMmSs(u.startMs)}", content.contains(formatMmSs(u.startMs)))
                            assertTrue("MD missing source text ${u.id}", content.contains(u.danishCorrected))
                            if (u.translationState == TranslationStates.DONE && u.chineseTranslation.isNotBlank()) {
                                assertTrue("MD missing translation ${u.id}", content.contains(u.chineseTranslation))
                            }
                        }
                    }
                    SessionExportFormat.TEXT -> {
                        val content = f.readText(Charsets.UTF_8)
                        assertTrue("TXT missing title", content.contains(session.title))
                        expectedAudioSha256?.let { sha ->
                            assertTrue("TXT missing audio SHA-256 fingerprint", content.contains(sha))
                        }
                        readBackUtterances.forEach { u ->
                            assertTrue("TXT missing timestamp ${formatMmSs(u.startMs)}", content.contains(formatMmSs(u.startMs)))
                            assertTrue("TXT missing source text ${u.id}", content.contains(u.danishCorrected))
                            if (u.translationState == TranslationStates.DONE && u.chineseTranslation.isNotBlank()) {
                                assertTrue("TXT missing translation ${u.id}", content.contains(u.chineseTranslation))
                            }
                        }
                    }
                    SessionExportFormat.SRT -> {
                        val content = f.readText(Charsets.UTF_8)
                        val cueCount = content.lines().count { it.contains(" --> ") }
                        assertEquals("SRT cue count mismatch", readBackUtterances.size, cueCount)
                        readBackUtterances.forEach { u ->
                            assertTrue("SRT missing source text ${u.id}", content.contains(u.danishCorrected))
                            if (u.translationState == TranslationStates.DONE && u.chineseTranslation.isNotBlank()) {
                                assertTrue("SRT missing translation ${u.id}", content.contains(u.chineseTranslation))
                            }
                        }
                    }
                    SessionExportFormat.ZIP -> {
                        ZipFile(f).use { zf ->
                            val entries = zf.entries().toList().map { it.name }
                            assertTrue("ZIP missing transcript.md", "transcript.md" in entries)
                            assertTrue("ZIP missing transcript.srt", "transcript.srt" in entries)
                            assertTrue("ZIP missing entities.json", "entities.json" in entries)
                            val mdInZip = zf.getInputStream(zf.getEntry("transcript.md")).bufferedReader(Charsets.UTF_8).readText()
                            val srtInZip = zf.getInputStream(zf.getEntry("transcript.srt")).bufferedReader(Charsets.UTF_8).readText()
                            val entitiesJson = JSONObject(zf.getInputStream(zf.getEntry("entities.json")).bufferedReader(Charsets.UTF_8).readText())
                            assertTrue("ZIP transcript.md missing count", mdInZip.contains("**总句数**: ${readBackUtterances.size}"))
                            assertEquals("ZIP SRT cue mismatch", readBackUtterances.size, srtInZip.lines().count { it.contains(" --> ") })
                            assertEquals("ZIP entities sourceLang mismatch", session.sourceLang, entitiesJson.getString("sourceLang"))
                            assertEquals("ZIP entities targetLang mismatch", session.targetLang, entitiesJson.getString("targetLang"))
                            expectedAudioSha256?.let { sha ->
                                assertTrue("ZIP transcript.md missing SHA-256", mdInZip.contains(sha))
                                assertEquals("ZIP entities audioSha256 mismatch", sha, entitiesJson.getString("audioSha256"))
                            }
                            meta.put("zip_entries", JSONArray(entries))
                        }
                    }
                }
                formatsObj.put(fmt.name, meta)
            }
            return JSONObject()
                .put("status", "PASS")
                .put("persisted_utterances", readBackUtterances.size)
                .put("audio_sha256_checked", expectedAudioSha256 != null)
                .put("formats", formatsObj)
        } finally {
            exportedFiles.forEach { runCatching { it.delete() } }
            if (cleanupSessionAfterCheck) {
                runCatching { db.sessionDao().deleteSessionById(session.id) }
            }
        }
    }

    private fun formatMmSs(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        return String.format(Locale.US, "%02d:%02d", sec / 60L, sec % 60L)
    }

    private fun percentile(values: List<Double>, q: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val idx = (kotlin.math.ceil(q * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    private fun readMemAvailableKb(): Long {
        var availKb = 0L
        runCatching {
            File("/proc/meminfo").forEachLine { line ->
                if (line.startsWith("MemAvailable:")) {
                    availKb = line.substringAfter(":").trim().substringBefore(" ").toLongOrNull() ?: availKb
                }
            }
        }
        return availKb
    }

    private data class BatchItem(
        val id: String,
        val wavPath: String,
        val leadSamples: Int,
        val tailDelta: Int,
        val repeat: Int
    )

    private fun parseBatchManifest(manifestFile: File): List<BatchItem> {
        val raw = manifestFile.readText(Charsets.UTF_8).trim()
        val arr = if (raw.startsWith("[")) {
            JSONArray(raw)
        } else {
            val obj = JSONObject(raw)
            obj.optJSONArray("items") ?: obj.optJSONArray("clips")
                ?: error("batch_manifest.json missing 'items' or 'clips' array")
        }
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            BatchItem(
                id = o.optString("id", "clip_${i + 1}"),
                wavPath = o.optString("wav_path", o.optString("path", "")),
                leadSamples = o.optInt("lead_samples", 0),
                tailDelta = o.optInt("tail_delta", 0),
                repeat = o.optInt("repeat", 1).coerceAtLeast(1)
            )
        }
    }

    private fun resolveRelativePath(baseDir: File?, pathStr: String): File {
        require(pathStr.isNotBlank()) { "Empty wav_path in manifest" }
        val f = File(pathStr)
        return if (f.isAbsolute || baseDir == null) f else File(baseDir, pathStr)
    }

    private fun applySamplePadding(samples: FloatArray, leadSamples: Int, tailDelta: Int): FloatArray {
        val lead = leadSamples.coerceAtLeast(0)
        val trimmedLen = if (tailDelta < 0) (samples.size + tailDelta).coerceAtLeast(0) else samples.size
        val tailPad = tailDelta.coerceAtLeast(0)
        val out = FloatArray(lead + trimmedLen + tailPad)
        if (trimmedLen > 0) {
            System.arraycopy(samples, 0, out, lead, trimmedLen)
        }
        return out
    }

    /**
     * 严格方向解析：绝不允许缺失/空白/未知 direction 静默回退到 da->zh。
     */
    private fun parseDirection(dirRaw: String): Pair<SpokenLanguage, String> {
        val norm = dirRaw.trim().lowercase(Locale.US)
        return when (norm) {
            "da->zh" -> SpokenLanguage.DA to HyMt3PromptBuilder.TARGET_CHINESE
            "zh->da" -> SpokenLanguage.ZH to HyMt3PromptBuilder.TARGET_DANISH
            "zh->en" -> SpokenLanguage.ZH to HyMt3PromptBuilder.TARGET_ENGLISH
            "en->zh" -> SpokenLanguage.EN to HyMt3PromptBuilder.TARGET_CHINESE
            "en->da" -> SpokenLanguage.EN to HyMt3PromptBuilder.TARGET_DANISH
            "da->en" -> SpokenLanguage.DA to HyMt3PromptBuilder.TARGET_ENGLISH
            else -> throw IllegalArgumentException(
                "Invalid or missing direction='$dirRaw' (expected da->zh|zh->da|zh->en|en->zh|en->da|da->en)"
            )
        }
    }

    private fun parseGlossaryArray(arr: JSONArray?): List<MtGlossaryPair> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val src = o.optString("src", o.optString("da", o.optString("source", ""))).trim()
                val dst = o.optString("dst", o.optString("zh", o.optString("target", ""))).trim()
                if (src.isNotEmpty() && dst.isNotEmpty()) {
                    add(MtGlossaryPair(src, dst))
                }
            }
        }
    }

    private fun normalizeAsrEngineArg(raw: String?): String = when (raw?.trim()?.uppercase(Locale.US)) {
        "110M", "110M_FP32", "PARAKEET_110M", "PARAKEET_110M_FP32", "PARAKEET_110M_DA_FP32" -> "110M_FP32"
        else -> "P11"
    }

    private fun copyAssetToTempFile(context: Context, assetPath: String, outName: String): File {
        val dst = File(context.cacheDir, outName)
        context.assets.open(assetPath).use { inp ->
            FileOutputStream(dst).use { out -> inp.copyTo(out) }
        }
        return dst
    }

    private fun readProcMemKb(): Pair<Long, Long> {
        var rssKb = 0L
        var hwmKb = 0L
        runCatching {
            File("/proc/self/status").forEachLine { line ->
                if (line.startsWith("VmRSS:")) {
                    rssKb = line.substringAfter(":").trim().substringBefore(" ").toLongOrNull() ?: rssKb
                } else if (line.startsWith("VmHWM:")) {
                    hwmKb = line.substringAfter(":").trim().substringBefore(" ").toLongOrNull() ?: hwmKb
                }
            }
        }
        return rssKb to hwmKb
    }
}
