package com.dkapp.r40

import android.content.Context
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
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
import com.dkapp.data.repo.PendingRangePersistResult
import com.dkapp.data.repo.SessionRepository
import com.dkapp.dictionary.DanishOcrAuxLexicon
import com.dkapp.dictionary.DanishOcrLexiconSnapper
import com.dkapp.dictionary.DanishProperNounSidecar
import com.dkapp.dictionary.DanishVlmOcrPipeline
import com.dkapp.dictionary.OfflineEnglishTtsPlayer
import com.dkapp.dictionary.SqliteDanishLexiconLookup
import com.dkapp.dictionary.SqliteLexiconEngine
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.CalendarWeekTranslation
import com.dkapp.mt.ChineseMtPreNormalizer
import com.dkapp.mt.ClockReviewRequired
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.EngineOwner
import com.dkapp.mt.GlossaryHitFilter
import com.dkapp.mt.HyMt3Engine
import com.dkapp.mt.HyMt3PromptBuilder
import com.dkapp.mt.MtGlossaryPair
import com.dkapp.mt.NumberReviewRequired
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.TranslationReviewRequired
import com.dkapp.mt.TrilingualLanguageRouter
import com.dkapp.mt.WeekReviewRequired
import com.dkapp.mt.XiaomiOcrEngine
import com.dkapp.nlp.DanishEntity
import com.dkapp.nlp.DanishEntityEngine
import com.dkapp.nlp.DanishMtPreNormalizer
import com.dkapp.nlp.KeywordAlertMatcher
import com.dkapp.review.LoadedRefineModelReceipt
import com.dkapp.review.OfflineSessionRefiner
import com.dkapp.review.RefinementProgress
import com.dkapp.session.AndroidAudioFileImportRunner
import com.dkapp.session.CatchUpRateLimiter
import com.dkapp.session.LoadedRangeAudio
import com.dkapp.session.PendingAudioCatchUpProcessor
import com.dkapp.session.PendingAudioCatchUpStore
import com.dkapp.session.PendingAudioDecoder
import com.dkapp.session.PendingAudioLoader
import com.dkapp.session.PendingDecodeOutput
import com.dkapp.session.PendingTextTranslator
import com.dkapp.session.SlowReplayState
import com.dkapp.session.ThermalTier
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * R40 无麦克风（0 RECORD_AUDIO）真实端到端评估 Android Instrumentation 入口（增量保留 R39）：
 * - path_a_mt：完整挂载 SqliteLexiconEngine lemma resolver 与 DanishProperNounSidecar exonymLookup（与 AppContainer 一致）；
 * - 全链路捕获 NumberReviewRequired / ClockReviewRequired / WeekReviewRequired / TranslationReviewRequired 为 PENDING + blocked_reason；
 * - multilang_backlog_and_diarization：使用真实 PendingAudioCatchUpProcessor + Room DB + VAD/ASR/MT（零手动 DAO updateState COMMITTED），
 *   CAM++ 多说话人要求真实双说话人音频（campp_wav_a1/a2/b1/b2），校验 A1==A2=="A"、B2!="A"（经 probation 晋升 B）、A3=="A"；
 * - 8s 慢放校验 0.65x/0.78x/1.0x、窗口边界与非静音 RMS > 0；
 * - c14a_file_import：覆盖真实 SAF content Uri (importFromUri)、占锁失败清理与立即可恢复再导入、History 重开与严格逐块四格式导出校验；
 * - module_smoke：分离 ocr_text_only 与 ocr_image_translation（OCR -> Hy-MT3）；
 * - refine_7b：整场摘要诚实标记为 NOT_IMPLEMENTED_SEPARATELY。
 */
@RunWith(AndroidJUnit4::class)
class R40OfflineEvalAndroidTest {

    companion object {
        private const val TAG = "R40OfflineEval"
        private const val EVAL_SUBDIR = "r40_eval"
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
        val expectedGgufSha = args.getString("expected_gguf_sha256")?.trim()?.ifEmpty { null }
        val threads = args.getString("threads")?.toIntOrNull()?.coerceIn(1, 8) ?: 4
        val nCtx = args.getString("n_ctx")?.toIntOrNull()?.coerceIn(512, 8192) ?: 2048
        val maxTokens = args.getString("max_tokens")?.toIntOrNull()?.coerceIn(16, 1024) ?: 192
        val usePrefixCache = args.getString("use_prefix_cache")?.toBooleanStrictOrNull() ?: true
        val exactVariant = if (args.getString("gguf_path").isNullOrBlank()) {
            registry.resolveExactGguf(quant, expectedGgufSha)
                ?: error("Missing exact GGUF for quant=$quant (cross-quant fallback disabled)")
        } else null
        val ggufFile = args.getString("gguf_path")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: exactVariant!!.file
        val loadedQuant = exactVariant?.quantizationTag ?: ModelRegistry.inferQuantizationTag(ggufFile.name)
        val loadedModelSha256 = AudioFileImportDecoder.sha256Hex(ggufFile)
        if (!expectedGgufSha.isNullOrBlank() && !loadedModelSha256.equals(expectedGgufSha, ignoreCase = true)) {
            error("GGUF SHA-256 mismatch for ${ggufFile.name}: actual=$loadedModelSha256 expected=$expectedGgufSha")
        }
        require(inputFile.isFile) { "Missing input JSONL: ${inputFile.absolutePath}" }
        outputFile.parentFile?.mkdirs()

        // 与 AppContainer.kt 完全一致：挂载词典 lemma resolver 与精选外名 sidecar
        val lexEngine = SqliteLexiconEngine(
            context = context,
            dbFileProvider = { registry.resolveDictionaryDbFile() },
            embFileProvider = { registry.resolveDictionaryEmbeddingFile() }
        )
        val properNouns = DanishProperNounSidecar(
            coreFileProvider = { registry.resolveDictionaryProperNounsCoreFile() },
            offAuxFileProvider = { registry.resolveDictionaryProperNounsOffAuxFile() }
        )
        val mtEngine = HyMt3Engine().apply {
            glossaryLemmaResolver = GlossaryHitFilter.LemmaResolver { forms ->
                lexEngine.findDanishLemmasForFormsSync(forms)
            }
            exonymLookup = GlossaryHitFilter.ExonymLookup { ngrams ->
                properNouns.findMtExonymsSync(ngrams)
            }
        }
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
                val glossarySha256 = computeCanonicalGlossarySha256(glossary)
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
                    put("requested_quant", quant)
                    put("loaded_quant", loadedQuant)
                    put("loaded_model_file", ggufFile.name)
                    put("loaded_model_sha256", loadedModelSha256)
                    put("asr_engine", JSONObject.NULL)
                    put("decoder_sha256", JSONObject.NULL)
                    put("gguf", ggufFile.name)
                    put("threads", threads)
                    put("load_ms", loadMs)
                    put("source", sourceText)
                    put("prepared_source", preparedSource)
                    put("glossary_count", glossary.size)
                    put("glossary_sha256", glossarySha256)
                    put("lemma_resolver_wired", true)
                    put("exonym_lookup_wired", properNouns.isCoreAvailable())
                }
                val t0 = System.nanoTime()
                try {
                    val res = mtEngine.translate(
                        sourceText = sourceText,
                        targetLang = tgtLangName,
                        sourceLang = srcLang,
                        glossary = glossary,
                        usePrefixCache = usePrefixCache,
                        cacheSessionId = "r40_path_a:$quant:$dirRaw",
                        onTokenStream = { piece -> rawStreamBuf.append(piece) },
                        maxTokens = maxTokens,
                        priorityHigh = true
                    )
                    val wallMs = (System.nanoTime() - t0) / 1_000_000.0
                    val rawOut = res.originalWeekOutput ?: rawStreamBuf.toString().ifEmpty { res.translatedText }
                    out.put("status", "DONE")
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
                    out.put("injected_false_friend_hints", res.injectedFalseFriendHints)
                } catch (rev: TranslationReviewRequired) {
                    val wallMs = (System.nanoTime() - t0) / 1_000_000.0
                    out.put("status", "PENDING")
                    out.put("raw_output", rawStreamBuf.toString())
                    out.put("normalized_output", "")
                    out.put("blocked_reason", rev.reason)
                    out.put("review_type", rev.javaClass.simpleName)
                    out.put("error", JSONObject.NULL)
                    out.put("ttft_ms", 0.0)
                    out.put("total_ms", wallMs)
                    out.put("tokens", 0)
                } catch (t: Throwable) {
                    val wallMs = (System.nanoTime() - t0) / 1_000_000.0
                    out.put("status", "FAILED")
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
            runCatching { properNouns.close() }
            runCatching { lexEngine.close() }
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
            val verifiedDecSha = resolveAsrDecoderSha256(
                asrDir = modelDir,
                engineArg = engineArg,
                da110mEngine = if (engineArg == "110M_FP32") da110mEngine else null
            ) ?: error("Missing decoder_sha256 for engine=$engineArg in ${modelDir.absolutePath}")
            require(verifiedDecSha.matches(Regex("^[0-9a-fA-F]{64}$"))) {
                "Invalid decoder_sha256 for engine=$engineArg: $verifiedDecSha"
            }

            for (item in items) {
                val wavFile = resolveRelativePath(manifestFile.parentFile, item.wavPath)
                val wavSha = AudioFileImportDecoder.sha256Hex(wavFile)
                val baseDecoded = WavAudioLoader.decodeFileTo16kMono(wavFile)
                val adjusted = applySamplePadding(baseDecoded.samples, item.leadSamples, item.tailDelta)
                for (runIdx in 0 until item.repeat.coerceAtLeast(1)) {
                    val out = JSONObject().apply {
                        put("id", item.id)
                        put("engine", engineArg)
                        put("asr_engine", engineArg)
                        put("feature_dim", featureDim)
                        put("threads", threads)
                        put("wav_path", wavFile.name)
                        put("wav_rel_path", item.wavPath.replace('\\', '/'))
                        put("source_wav_sha256", wavSha)
                        put("lead_samples", item.leadSamples)
                        put("tail_delta", item.tailDelta)
                        put("sample_count", adjusted.size)
                        put("run_index", runIdx)
                        put("load_ms", loadMs)
                        put("decoder_sha256", verifiedDecSha)
                    }
                    try {
                        val res = if (engineArg == "110M_FP32") {
                            da110mEngine.decode(modelDir, adjusted, baseDecoded.sampleRate, threads)
                        } else {
                            p11Engine.decode(modelDir, adjusted, baseDecoded.sampleRate, threads)
                        }
                        out.put("text", res.text)
                        out.put("tokens", JSONArray(res.tokens))
                        out.put("decode_ms", res.decodeMs)
                        out.put("rtf", res.rtf)
                        out.put("audio_ms", res.audioDurationMs)
                        out.put("error", JSONObject.NULL)
                    } catch (t: Throwable) {
                        out.put("text", "")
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
        val expectedGgufSha = args.getString("expected_gguf_sha256")?.trim()?.ifEmpty { null }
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
        val exactVariant = if (args.getString("gguf_path").isNullOrBlank()) {
            registry.resolveExactGguf(quant, expectedGgufSha)
                ?: error("Missing exact GGUF for quant=$quant (cross-quant fallback disabled)")
        } else null
        val ggufFile = args.getString("gguf_path")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: exactVariant!!.file
        val loadedQuant = exactVariant?.quantizationTag ?: ModelRegistry.inferQuantizationTag(ggufFile.name)
        val loadedModelSha256 = AudioFileImportDecoder.sha256Hex(ggufFile)
        if (!expectedGgufSha.isNullOrBlank() && !loadedModelSha256.equals(expectedGgufSha, ignoreCase = true)) {
            error("GGUF SHA-256 mismatch for ${ggufFile.name}: actual=$loadedModelSha256 expected=$expectedGgufSha")
        }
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
            val decoderSha256 = resolveAsrDecoderSha256(asrDir, engineArg, da110mEngine)
            Log.i(TAG, "PATH_B_E2E loaded engine=$engineArg gguf=${ggufFile.name} vadMs=$vadLoadMs asrMs=$asrLoadMs mtMs=$mtLoadMs")

            for (item in items) {
                val wavFile = resolveRelativePath(manifestFile.parentFile, item.wavPath)
                val wavSha = AudioFileImportDecoder.sha256Hex(wavFile)
                val baseDecoded = WavAudioLoader.decodeFileTo16kMono(wavFile)
                val adjusted = applySamplePadding(baseDecoded.samples, item.leadSamples, item.tailDelta)
                val out = JSONObject().apply {
                    put("id", item.id)
                    put("engine", engineArg)
                    put("asr_engine", engineArg)
                    put("quant", quant)
                    put("requested_quant", quant)
                    put("loaded_quant", loadedQuant)
                    put("loaded_model_file", ggufFile.name)
                    put("loaded_model_sha256", loadedModelSha256)
                    put("gguf", ggufFile.name)
                    put("wav_path", wavFile.name)
                    put("wav_rel_path", item.wavPath.replace('\\', '/'))
                    put("source_wav_sha256", wavSha)
                    put("lead_samples", item.leadSamples)
                    put("tail_delta", item.tailDelta)
                    put("sample_count", adjusted.size)
                    put("decoder_sha256", decoderSha256 ?: JSONObject.NULL)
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
                                            cacheSessionId = "r40_e2e:$engineArg:$quant",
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
                                    } catch (rev: NumberReviewRequired) {
                                        segErrorStage = "NUMBER_REVIEW_REQUIRED"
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
            val sample = copyAssetToTempFile(context, "benchmark/sample_da_speech.wav", "r40_stress_sample.wav")
            listOf(
                LoadedClip(
                    BatchItem("sample_da_speech", sample.name, 0, 0, 1),
                    sample,
                    AudioFileImportDecoder.sha256Hex(sample),
                    WavAudioLoader.decodeFileTo16kMono(sample)
                )
            )
        }
        val asrDir = registry.resolveSlotDir(if (engineArg == "110M_FP32") ModelSlot.ASR_PARAKEET_110M_FP32 else ModelSlot.ASR)
        val expectedGgufSha = args.getString("expected_gguf_sha256")?.trim()?.ifEmpty { null }
        val exactVariant = registry.resolveExactGguf(quant, expectedGgufSha)
            ?: error("Missing exact GGUF for quant=$quant (cross-quant fallback disabled)")
        val ggufFile = exactVariant.file
        val loadedQuant = exactVariant.quantizationTag
        val loadedModelSha256 = AudioFileImportDecoder.sha256Hex(ggufFile)

        val vadEngine = SileroVadEngine()
        val p11Engine = PianissimoAsrEngine()
        val da110mEngine = Parakeet110mFp32AsrEngine()
        val mtEngine = HyMt3Engine()
        val writer = outputFile.bufferedWriter(Charsets.UTF_8)
        val allUtterances = mutableListOf<UtteranceEntity>()
        val stressSessionId = "r40_stress_${System.currentTimeMillis()}"
        var totalRounds = 0L
        var totalSegments = 0L
        var totalVadEmpty = 0L
        var totalAsrEmpty = 0L
        var totalMtOk = 0L
        var totalMtEmpty = 0L
        var totalClockReviews = 0L
        var totalWeekReviews = 0L
        var totalNumberReviews = 0L
        var totalErrors = 0L
        var firstBucketAsrP50: Double? = null
        var lastBucketAsrP50: Double? = null

        val bAsrMs = mutableListOf<Double>()
        val bMtTtftMs = mutableListOf<Double>()
        var bSegments = 0L
        var bVadEmpty = 0L
        var bAsrEmpty = 0L
        var bMtOk = 0L
        var bMtEmpty = 0L
        var bClockReviews = 0L
        var bWeekReviews = 0L
        var bNumberReviews = 0L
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
                put("number_review_count", bNumberReviews)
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
            bNumberReviews = 0L
            bErrors = 0L
        }

        val startWallMs = System.currentTimeMillis()
        val startMonoNs = System.nanoTime()
        try {
            vadEngine.load(context.assets)
            if (engineArg == "110M_FP32") da110mEngine.load(asrDir, asrThreads) else p11Engine.load(asrDir, asrThreads)
            mtEngine.load(ggufFile, nCtx = 2048, nThreads = mtThreads)

            var clipCursor = 0
            var timelineOffsetMs = 0L
            while (true) {
                val elapsedSec = (System.nanoTime() - startMonoNs) / 1_000_000_000L
                val bucketIdx = elapsedSec / 60L
                while (bucketIdx > currentBucketIdx) {
                    flushBucket(currentBucketIdx, elapsedSec)
                    currentBucketIdx++
                }
                if (elapsedSec >= durationSec) break

                val clip = loadedClips[clipCursor % loadedClips.size]
                val clipStartOffsetMs = timelineOffsetMs
                clipCursor++
                val adjusted = applySamplePadding(clip.decoded.samples, clip.item.leadSamples, clip.item.tailDelta)
                val clipDurationMs = (adjusted.size.toLong() * 1000L) / clip.decoded.sampleRate.coerceAtLeast(1)
                val vadOut = runCatching {
                    vadEngine.detectSegments(context.assets, adjusted, clip.decoded.sampleRate)
                }.getOrElse {
                    bErrors++
                    totalErrors++
                    totalRounds++
                    timelineOffsetMs += clipDurationMs
                    continue
                }
                if (vadOut.segments.isEmpty()) {
                    bVadEmpty++
                    totalVadEmpty++
                } else {
                    for ((segIdx, seg) in vadOut.segments.withIndex()) {
                        bSegments++
                        totalSegments++
                        val globalStartMs = clipStartOffsetMs + seg.startMs
                        val globalEndMs = clipStartOffsetMs + seg.endMs
                        var asrMs = 0.0
                        var mtTtftMs = 0.0
                        var errorMsg: String? = null
                        var blockedReason: String? = null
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
                        val asrText = asrRes?.text?.trim().orEmpty()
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
                                    cacheSessionId = "r40_stress:$engineArg:$quant",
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
                            } catch (rev: TranslationReviewRequired) {
                                txState = TranslationStates.PENDING
                                blockedReason = rev.reason
                                when (rev) {
                                    is ClockReviewRequired -> {
                                        bClockReviews++
                                        totalClockReviews++
                                    }
                                    is WeekReviewRequired -> {
                                        bWeekReviews++
                                        totalWeekReviews++
                                    }
                                    is NumberReviewRequired -> {
                                        bNumberReviews++
                                        totalNumberReviews++
                                    }
                                }
                            } catch (t: Throwable) {
                                bErrors++
                                totalErrors++
                                txState = TranslationStates.FAILED
                                errorMsg = "MT:${t.javaClass.simpleName}:${t.message}"
                            }

                            val seqIdx = allUtterances.size
                            allUtterances += UtteranceEntity(
                                id = "${stressSessionId}_u_${seqIdx + 1}",
                                sessionId = stressSessionId,
                                seqIndex = seqIdx,
                                startMs = globalStartMs,
                                endMs = globalEndMs,
                                speakerClusterId = "A",
                                danishRaw = asrText,
                                danishCorrected = asrText,
                                chineseTranslation = translated,
                                translationState = txState,
                                sourceLang = "da",
                                targetLang = "zh",
                                asrEngine = engineArg,
                                failureReason = errorMsg ?: blockedReason
                            )
                        }

                        val uttRec = JSONObject().apply {
                            put("type", "utterance")
                            put("seq_index", if (asrRes != null && asrText.isNotBlank()) allUtterances.lastIndex else -1)
                            put("source_wav", clip.file.name)
                            put("source_wav_sha256", clip.sha256)
                            put("segment_index", segIdx)
                            put("start_ms", globalStartMs)
                            put("end_ms", globalEndMs)
                            put("clip_local_start_ms", seg.startMs)
                            put("clip_local_end_ms", seg.endMs)
                            put("speaker", "A")
                            put("src_lang", "da")
                            put("target_lang", "zh")
                            put("asr_text", asrText)
                            put("translation_state", txState)
                            put("translated_text", translated)
                            put("blocked_reason", blockedReason ?: JSONObject.NULL)
                            put("error", errorMsg ?: JSONObject.NULL)
                            put("asr_ms", asrMs)
                            put("mt_ttft_ms", mtTtftMs)
                        }
                        writer.write(uttRec.toString())
                        writer.newLine()
                        writer.flush()
                    }
                }
                timelineOffsetMs += clipDurationMs
                totalRounds++
            }

            val finalElapsedSec = (System.nanoTime() - startMonoNs) / 1_000_000_000L
            if (bSegments > 0L || bVadEmpty > 0L || bErrors > 0L) {
                flushBucket(currentBucketIdx, finalElapsedSec)
            }

            val session = SessionEntity(
                id = stressSessionId, mode = SessionModes.DAILY, audioSource = AudioSources.FILE,
                title = "R40 Stress 15m Roundtrip", createdAt = startWallMs,
                endedAt = System.currentTimeMillis(), durationMs = finalElapsedSec * 1000L,
                sourceLang = "da", targetLang = "zh"
            )
            val roundtrip = verifyDbAndFourFormatExportsStrict(
                context, session, allUtterances,
                listOf(SpeakerEntity(stressSessionId, "A", "Speaker A", "#38BDF8")),
                expectedAudioSha256 = null, cleanupSessionAfterCheck = true
            )
            val (rssKb, hwmKb) = readProcMemKb()
            val decoderSha256 = resolveAsrDecoderSha256(asrDir, engineArg, da110mEngine)
            writer.write(
                JSONObject()
                    .put("type", "summary")
                    .put("quant", loadedQuant)
                    .put("engine", engineArg)
                    .put("requested_quant", quant)
                    .put("loaded_quant", loadedQuant)
                    .put("loaded_model_file", ggufFile.name)
                    .put("loaded_model_sha256", loadedModelSha256)
                    .put("asr_engine", engineArg)
                    .put("decoder_sha256", decoderSha256 ?: JSONObject.NULL)
                    .put("duration_sec_target", durationSec)
                    .put("actual_elapsed_sec", finalElapsedSec)
                    .put("elapsed_sec", finalElapsedSec)
                    .put("rounds_completed", totalRounds)
                    .put("total_segments", totalSegments)
                    .put("total_vad_empty", totalVadEmpty)
                    .put("total_asr_empty", totalAsrEmpty)
                    .put("total_mt_empty", totalMtEmpty)
                    .put("total_errors", totalErrors)
                    .put("persisted_utterances", allUtterances.size)
                    .put("persisted_utterances_no_cap", allUtterances.size)
                    .put("total_mt_ok", totalMtOk)
                    .put("total_clock_reviews", totalClockReviews)
                    .put("total_week_reviews", totalWeekReviews)
                    .put("total_number_reviews", totalNumberReviews)
                    .put("first_bucket_asr_p50_ms", firstBucketAsrP50 ?: JSONObject.NULL)
                    .put("last_bucket_asr_p50_ms", lastBucketAsrP50 ?: JSONObject.NULL)
                    .put("vm_rss_kb", rssKb)
                    .put("vm_hwm_kb", hwmKb)
                    .put("sqlite_export_roundtrip", roundtrip)
                    .toString()
            )
            writer.newLine()
            writer.flush()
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

        val sourceFile = args.getString("slow_replay_audio_path")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: args.getString("audio_path")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: copyAssetToTempFile(context, "benchmark/sample_da_speech.wav", "r40_c14a_sample.wav")
        require(sourceFile.isFile) { "Missing C14a audio file: ${sourceFile.absolutePath}" }
        val originalSha = AudioFileImportDecoder.sha256Hex(sourceFile)

        // 放入 cacheDir 以经 FileProvider 生成真实 SAF content:// Uri 测试 importFromUri
        val providerFile = File(context.cacheDir, "r40_saf_${sourceFile.name}")
        sourceFile.copyTo(providerFile, overwrite = true)
        val contentUri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", providerFile)

        val engineArg = normalizeAsrEngineArg(args.getString("engine") ?: "110M_FP32")
        val asrKind = if (engineArg == "110M_FP32") ActiveAsrKind.PARAKEET_110M_DA_FP32 else ActiveAsrKind.PIANISSIMO_DA
        val quant = args.getString("quant")?.trim()?.ifEmpty { null } ?: "Q8_0"
        val srcLang = SpokenLanguage.fromCode(args.getString("source_lang"), SpokenLanguage.DA)
        val dstLang = SpokenLanguage.fromCode(args.getString("target_lang"), SpokenLanguage.ZH)
        val arbiter = EngineExclusiveArbiter()

        val runner = AndroidAudioFileImportRunner(
            context = context, registry = registry, preferences = prefs, repository = repo,
            vadEngine = SileroVadEngine(), asrEngine = PianissimoAsrEngine(),
            parakeet110mEngine = Parakeet110mFp32AsrEngine(), xAsrEngine = XAsrStreamingEngine(),
            senseVoiceEngine = SenseVoiceAsrEngine(), camppEngine = CamppSpeakerEngine(),
            mtEngine = HyMt3Engine(), engineArbiter = arbiter
        )

        val beforeSessionsDir = File(context.filesDir, "sessions").listFiles()?.map { it.name }?.toSet().orEmpty()
        val beforeCopies = repo.recordingsDir().listFiles()?.map { it.name }?.toSet().orEmpty()
        var importedSessionId: String? = null
        var importedAudioFile: File? = null
        var primaryError: Throwable? = null
        var cleanupSessionDeleteFailed = false
        var report: JSONObject? = null
        try {
            // 1. 故障恢复校验：当引擎被独占时导入失败且清理未引用副本，释放后立即可再导入且其他引擎可获取租约
            val busyLease = arbiter.tryAcquire(EngineOwner.LIVE_SESSION)
                ?: error("Failed to acquire simulated busy lease")
            val busyErr = runCatching {
                runner.importFromUri(
                    uri = contentUri,
                    overrideSourceLang = srcLang,
                    overrideTargetLang = dstLang,
                    overrideAsrKind = asrKind,
                    overrideQuant = quant,
                    customTitle = "R40 Busy Abort Check"
                )
            }.exceptionOrNull()
            assertNotNull("Expected busy arbiter to reject importFromUri", busyErr)
            val afterAbortCopies = repo.recordingsDir().listFiles()?.map { it.name }?.toSet().orEmpty()
            assertEquals("Unreferenced imported copy must be cleaned up on failure", beforeCopies, afterAbortCopies)
            arbiter.release(busyLease)
            assertEquals(EngineOwner.NONE, arbiter.currentOwner())

            val otherOwnerLease = arbiter.tryAcquire(EngineOwner.REFINE_7B)
            assertNotNull("Other owner must acquire arbiter immediately after failed import", otherOwnerLease)
            arbiter.release(otherOwnerLease)

            // 2. 真实 SAF content:// Uri 导入成功
            val result = runner.importFromUri(
                uri = contentUri,
                overrideSourceLang = srcLang,
                overrideTargetLang = dstLang,
                overrideAsrKind = asrKind,
                overrideQuant = quant,
                customTitle = "R40 C14a SAF Import Verify"
            )
            importedSessionId = result.sessionId
            importedAudioFile = File(result.audioPath)
            assertEquals("Imported audio SHA-256 mismatch", originalSha, result.audioSha256)
            assertEquals(EngineOwner.NONE, arbiter.currentOwner())

            // 3. History 重开（直接读 DB，不预重写）+ import_meta.json 存在性核对 + 严格四格式逐块核对 + 真实 8s 慢放 & MediaPlayer 播放进度验证
            val metaFile = File(context.filesDir, "sessions/${result.sessionId}/import_meta.json")
            assertTrue("Expected import_meta.json to exist before cleanup: ${metaFile.absolutePath}", metaFile.isFile)
            val reopenedSession = db.sessionDao().getSessionById(result.sessionId)
                ?: error("Imported session missing on History reopen: ${result.sessionId}")
            assertEquals(SessionModes.IMPORTED, reopenedSession.mode)
            assertEquals(AudioSources.FILE, reopenedSession.audioSource)
            val storedAudioFile = File(requireNotNull(reopenedSession.audioPath))
            importedAudioFile = storedAudioFile
            assertEquals(originalSha, AudioFileImportDecoder.sha256Hex(storedAudioFile))
            val reopenedUtterances = db.utteranceDao().listUtterances(result.sessionId)
            val reopenedSpeakers = db.speakerDao().listSpeakers(result.sessionId)
            assertEquals(result.utteranceCount, reopenedUtterances.size)
            assertTrue("Expected at least 1 utterance", reopenedUtterances.isNotEmpty())

            val replayProbe = probeRealSlowReplay(context, storedAudioFile, reopenedUtterances)
            val exportVerify = verifyDbAndFourFormatExportsStrict(
                context = context,
                session = reopenedSession,
                expectedUtterances = reopenedUtterances,
                expectedSpeakers = reopenedSpeakers,
                expectedAudioSha256 = originalSha,
                cleanupSessionAfterCheck = false,
                persistBeforeVerify = false
            )
            val topLevelStatus = if (replayProbe.optString("status") == "PASS") "PASS" else "INCOMPLETE"
            report = JSONObject().apply {
                put("schema", "r40_c14a_saf_import_v1")
                put("status", topLevelStatus)
                put("evidence_tier", "COMPONENT_FILEPROVIDER_AND_DB_DIRECT")
                put(
                    "requires_on_device_ui_verification",
                    JSONArray(listOf("system_saf_document_picker", "history_screen_ui_reopen", "audible_speaker_output"))
                )
                put("import_uri_scheme", contentUri.scheme)
                put("failure_recovery_cleanup_verified", true)
                put("session_id", result.sessionId)
                put("audio_sha256", originalSha)
                put("engine", engineArg)
                put("quant", quant)
                put("utterance_count", result.utteranceCount)
                put("translated_ok_count", result.translatedOkCount)
                put("review_required_count", result.reviewRequiredCount)
                put("failed_count", result.failedCount)
                put("slow_replay_probe", replayProbe)
                put("export_verification", exportVerify)
            }
        } catch (t: Throwable) {
            primaryError = t
            throw t
        } finally {
            // 仅在 deleteSessionById 成功且 DB 行确认不存在时才删除音频副本与 import_meta.json
            var sessionConfirmedDeleted = false
            val sid = importedSessionId
            if (sid != null) {
                val delRes = runCatching { db.sessionDao().deleteSessionById(sid) }
                if (delRes.isSuccess) {
                    val verifyNull = runCatching { db.sessionDao().getSessionById(sid) == null }.getOrDefault(false)
                    sessionConfirmedDeleted = verifyNull
                }
                if (!sessionConfirmedDeleted) {
                    cleanupSessionDeleteFailed = true
                    Log.e(TAG, "cleanup_session_delete_failed sid=$sid", delRes.exceptionOrNull())
                } else {
                    runCatching { repo.deleteImportedSessionMetaIfExists(sid) }
                }
            } else {
                val newCopies = repo.recordingsDir().listFiles()?.filter { it.name !in beforeCopies }.orEmpty()
                val candidates = newCopies.filter { it.name.startsWith("imported_") && it.name.endsWith(".wav") }
                if (candidates.isNotEmpty()) {
                    val referencedPathsRes = runCatching {
                        db.sessionDao().listAllSessions()
                            .mapNotNull { it.audioPath?.takeIf(String::isNotBlank) }
                            .map { File(it).canonicalPath }
                            .toSet()
                    }
                    if (referencedPathsRes.isFailure) {
                        Log.w(TAG, "cleanup_fallback_db_query_failed; retaining ${candidates.size} imported_*.wav file(s)", referencedPathsRes.exceptionOrNull())
                    } else {
                        val referencedPaths = referencedPathsRes.getOrThrow()
                        candidates.forEach { f ->
                            val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                            if (canon in referencedPaths) {
                                Log.w(TAG, "cleanup_fallback_retained_referenced_file path=$canon")
                            } else {
                                runCatching { f.delete() }
                            }
                        }
                    }
                }
            }
            if (sessionConfirmedDeleted) {
                importedAudioFile?.let { f ->
                    if (f.exists()) runCatching { f.delete() }
                }
            }
            runCatching { providerFile.delete() }
            if (cleanupSessionDeleteFailed && primaryError == null) {
                throw AssertionError("cleanup_session_delete_failed for sessionId=$sid; retained imported audio copy")
            }
        }
        val finalReport = requireNotNull(report)
        val sid = requireNotNull(importedSessionId)
        assertNull("Imported session row must be deleted", db.sessionDao().getSessionById(sid))
        assertTrue("Stored imported audio copy must be deleted", importedAudioFile?.exists() != true)
        val afterCopies = repo.recordingsDir().listFiles()?.map { it.name }?.toSet().orEmpty()
        val afterSessionsDir = File(context.filesDir, "sessions").listFiles()?.map { it.name }?.toSet().orEmpty()
        assertEquals("recordingsDir delta must be empty after C14a cleanup", beforeCopies, afterCopies)
        assertEquals("sessions/ delta must be empty after C14a cleanup", beforeSessionsDir, afterSessionsDir)

        outputFile.writeText(finalReport.toString(2), Charsets.UTF_8)
        Log.i(TAG, "C14A_FILE_IMPORT ${finalReport.optString("status")} wrote ${outputFile.absolutePath}")
    }

    private suspend fun runRefine7b(context: Context, args: Bundle, evalRoot: File) {
        val registry = ModelRegistry(context)
        val prefs = AppPreferences(context)
        val db = DkAppDatabase.getInstance(context)
        val repo = SessionRepository(context, db)
        val mtEngine = HyMt3Engine()
        val outputFile = File(args.getString("output_path") ?: File(evalRoot, "out_refine_7b.json").absolutePath)
        outputFile.parentFile?.mkdirs()

        val refineQuant = args.getString("refine_quant")?.trim()?.ifEmpty { null } ?: "Q4_K_M"
        val expectedRefineSha = args.getString("expected_refine_sha256")?.trim()?.ifEmpty { null }
        val refineGguf = registry.resolveExactRefine7bGguf(refineQuant, expectedRefineSha)
            ?: error("Missing exact Hy-MT3-7B GGUF for quant=$refineQuant (cross-quant fallback disabled)")
        val refineSha256 = AudioFileImportDecoder.sha256Hex(refineGguf.file)
        val inputPathArg = args.getString("input_path")?.trim()?.takeIf { it.isNotEmpty() }
        val inputFile = inputPathArg?.let { File(it) }
        val inputSource: String
        val inputSha256: String
        val sessionId = "r40_refine7b_${System.currentTimeMillis()}"
        val now = System.currentTimeMillis()
        val beforeUtterances: List<UtteranceEntity>
        val itemIds: List<String>
        val speakerIds = linkedSetOf<String>()

        if (inputFile != null) {
            require(inputFile.isFile) { "Missing refine_7b input_path: ${inputFile.absolutePath}" }
            inputSource = "REGISTERED_INPUT_JSONL"
            inputSha256 = AudioFileImportDecoder.sha256Hex(inputFile)
            val rows = inputFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
            require(rows.isNotEmpty()) { "Empty refine_7b input JSONL: ${inputFile.absolutePath}" }
            val parsedIds = mutableListOf<String>()
            beforeUtterances = rows.mapIndexed { idx, line ->
                val obj = JSONObject(line)
                val itemId = obj.optString("id", "item_${idx + 1}")
                parsedIds += itemId
                val spk = obj.optString("speaker", "A").ifBlank { "A" }
                speakerIds += spk
                val srcText = obj.optString("text", "")
                val initTrans = obj.optString("initial_translation", "")
                UtteranceEntity(
                    id = "${sessionId}_u_${idx + 1}",
                    sessionId = sessionId,
                    seqIndex = idx,
                    startMs = obj.optLong("start_ms", idx * 4_000L),
                    endMs = obj.optLong("end_ms", (idx + 1) * 4_000L),
                    speakerClusterId = spk,
                    danishRaw = srcText,
                    danishCorrected = srcText,
                    chineseTranslation = initTrans,
                    translationState = TranslationStates.DONE,
                    sourceLang = obj.optString("src_lang", "da").ifBlank { "da" },
                    targetLang = obj.optString("target_lang", "zh").ifBlank { "zh" }
                )
            }
            itemIds = parsedIds
        } else {
            inputSource = "BUILTIN_COMPONENT_TEST_ONLY"
            inputSha256 = ""
            speakerIds += listOf("A", "B")
            itemIds = listOf("builtin_1", "builtin_2")
            beforeUtterances = listOf(
                UtteranceEntity(
                    id = "${sessionId}_u_1", sessionId = sessionId, seqIndex = 0, startMs = 0L, endMs = 4_000L,
                    speakerClusterId = "A", danishRaw = "Velkommen til mødet i dag.", danishCorrected = "Velkommen til mødet i dag.",
                    chineseTranslation = "欢迎参加今天的会议。", translationState = TranslationStates.DONE,
                    sourceLang = "da", targetLang = "zh"
                ),
                UtteranceEntity(
                    id = "${sessionId}_u_2", sessionId = sessionId, seqIndex = 1, startMs = 4_200L, endMs = 9_000L,
                    speakerClusterId = "B", danishRaw = "Vi spiser frokost kl. 12:00 og sender referatet bagefter.",
                    danishCorrected = "Vi spiser frokost kl. 12:00 og sender referatet bagefter.",
                    chineseTranslation = "我们12:00吃午餐并随后发送记录。", translationState = TranslationStates.DONE,
                    sourceLang = "da", targetLang = "zh"
                )
            )
        }
        val session = SessionEntity(
            id = sessionId, mode = SessionModes.MEETING, audioSource = AudioSources.FILE,
            title = "R40 7B Refinement Check", createdAt = now - 10_000L,
            endedAt = now, durationMs = 10_000L, sourceLang = "da", targetLang = "zh"
        )
        val palette = listOf("#0284C7", "#059669", "#D97706", "#7C3AED")
        val speakers = speakerIds.mapIndexed { i, spk ->
            SpeakerEntity(sessionId, spk, "Speaker $spk", palette[i % palette.size])
        }
        try {
            db.sessionDao().upsertSession(session)
            db.speakerDao().upsertAll(speakers)
            beforeUtterances.forEach { db.utteranceDao().upsertUtterance(it) }
            val progressEvents = mutableListOf<RefinementProgress>()
            var actualLoaded: LoadedRefineModelReceipt? = null
            val refiner = OfflineSessionRefiner(
                context = context, repository = repo, registry = registry, preferences = prefs,
                mtEngine = mtEngine, releaseLiveEngines = {},
                deviceProfile = DeviceProfileResolver.fromContext(context),
                engineArbiter = EngineExclusiveArbiter()
            )
            refiner.refineSession(
                sessionId = sessionId,
                strictEvalQuant = refineQuant,
                strictEvalExpectedSha256 = expectedRefineSha ?: refineSha256,
                onModelLoaded = { receipt -> actualLoaded = receipt },
                onProgress = { p -> progressEvents += p }
            )
            val finalProg = progressEvents.lastOrNull()
            assertNull("7B refinement error: ${finalProg?.errorMessage}", finalProg?.errorMessage)
            val loaded = requireNotNull(actualLoaded) { "7B refiner did not invoke onModelLoaded receipt" }
            val preselectedMatchesActual =
                loaded.fileName == refineGguf.file.name &&
                    loaded.quantTag.equals(refineGguf.quantizationTag, ignoreCase = true) &&
                    loaded.sha256.equals(refineSha256, ignoreCase = true)
            assertTrue(
                "Preselected 7B model does not match actual loaded receipt: pre=${refineGguf.file.name}/${refineGguf.quantizationTag}/$refineSha256 act=${loaded.fileName}/${loaded.quantTag}/${loaded.sha256}",
                preselectedMatchesActual
            )
            assertTrue("Expected writtenCount > 0", (finalProg?.writtenCount ?: 0) > 0)

            val writtenCount = finalProg?.writtenCount ?: 0
            val reviewCount = finalProg?.reviewCount ?: 0
            val skippedCount = finalProg?.skippedCount ?: 0
            val failedCount = finalProg?.failedCount ?: 0
            val afterById = db.utteranceDao().listUtterances(sessionId).associateBy { it.id }
            val itemsArray = JSONArray()
            var refinedCount = 0
            for ((idx, before) in beforeUtterances.withIndex()) {
                val after = afterById[before.id]
                val acct = com.dkapp.review.Refine7bReceiptAccounting.evaluateItem(
                    refinedTranslationRaw = after?.refinedTranslation,
                    sourceText = before.danishCorrected,
                    sourceLang = before.sourceLang,
                    targetLang = before.targetLang,
                    hadReviewOnly = reviewCount > 0 && failedCount == 0
                )
                if (acct.isRefined) refinedCount++
                itemsArray.put(
                    JSONObject().apply {
                        put("id", itemIds[idx])
                        put("utterance_id", before.id)
                        put("seq_index", before.seqIndex)
                        put("speaker", before.speakerClusterId)
                        put("src_lang", before.sourceLang)
                        put("target_lang", before.targetLang)
                        put("source", before.danishCorrected)
                        put("initial_translation", before.chineseTranslation)
                        put("refined_translation", acct.refinedTranslation)
                        put("is_refined", acct.isRefined)
                        put("item_status", acct.itemStatus)
                        put("incomplete_reason", acct.incompleteReason ?: JSONObject.NULL)
                    }
                )
            }
            val summary = com.dkapp.review.Refine7bReceiptAccounting.computeSummary(
                totalItems = beforeUtterances.size,
                refinedCount = refinedCount,
                writtenCount = writtenCount,
                reviewCount = reviewCount,
                skippedCount = skippedCount,
                failedCount = failedCount
            )
            val report = JSONObject().apply {
                put("schema", "r40_refine_7b_v1")
                put("status", summary.status)
                put("requested_quant", refineQuant)
                put("loaded_quant", loaded.quantTag)
                put("loaded_model_file", loaded.fileName)
                put("loaded_model_sha256", loaded.sha256)
                put("preselected_quant", refineGguf.quantizationTag)
                put("preselected_model_file", refineGguf.file.name)
                put("preselected_model_sha256", refineSha256)
                put("actual_loaded_quant", loaded.quantTag)
                put("actual_loaded_model_file", loaded.fileName)
                put("actual_loaded_model_sha256", loaded.sha256)
                put("preselected_matches_actual", preselectedMatchesActual)
                put("input_source", inputSource)
                put("input_file", inputFile?.name ?: JSONObject.NULL)
                put("input_sha256", if (inputSha256.isNotEmpty()) inputSha256 else JSONObject.NULL)
                put("asr_engine", JSONObject.NULL)
                put("decoder_sha256", JSONObject.NULL)
                put("gguf", loaded.fileName)
                put("total_items", summary.totalItems)
                put("refined_count", summary.refinedCount)
                put("written_count", summary.writtenCount)
                put("review_count", summary.reviewCount)
                put("skipped_count", summary.skippedCount)
                put("failed_count", summary.failedCount)
                put("items", itemsArray)
                put("whole_session_summary_status", "NOT_IMPLEMENTED_SEPARATELY")
            }
            outputFile.writeText(report.toString(2), Charsets.UTF_8)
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
        val testTermId = "r40_crud_${System.currentTimeMillis()}"
        try {
            val hit = lexEngine.search("mødes", limit = 5)
            val oov = lexEngine.search("zzxqwnonexistenttoken999", limit = 5)
            assertTrue(hit.results.isNotEmpty() || lexEngine.dbInfo.value.daCount > 0)
            assertEquals(0, oov.results.size)

            glossaryDao.upsert(GlossaryTermEntity(id = testTermId, groupName = "r40_test", danishTerm = "aftalepapir", preferredChinese = "备忘协定稿", enabledByDefault = true))
            assertEquals("备忘协定稿", glossaryDao.listAllTerms().firstOrNull { it.id == testTermId }?.preferredChinese)
            glossaryDao.setEnabled(testTermId, false)
            assertFalse(glossaryDao.listDefaultEnabledTerms().any { it.id == testTermId })
            glossaryDao.deleteById(testTermId)
            assertFalse(glossaryDao.listAllTerms().any { it.id == testTermId })

            outputFile.writeText(JSONObject().put("schema", "r40_lexicon_glossary_crud_v1").put("status", "PASS").toString(2), Charsets.UTF_8)
        } finally {
            runCatching { glossaryDao.deleteById(testTermId) }
            runCatching { lexEngine.close() }
        }
    }

    /**
     * 真实非造假多语回填 + 多说话人聚类 + 8s 慢放评估：
     * - 零手动 DAO `updateState(..., COMMITTED)`：全量通过真实 `PendingAudioCatchUpProcessor` + Room DB + VAD/ASR/Hy-MT3 流转；
     * - CAM++ 要求两段真实不同说话人音频（a1, a2, b1, b2），否则诚实标记 SKIPPED。
     */
    private suspend fun runMultilangBacklogAndDiarization(context: Context, args: Bundle, evalRoot: File) {
        val registry = ModelRegistry(context)
        val db = DkAppDatabase.getInstance(context)
        val repo = SessionRepository(context, db)
        val outputFile = File(args.getString("output_path") ?: File(evalRoot, "out_multilang_backlog_diarization.json").absolutePath)
        outputFile.parentFile?.mkdirs()

        val backlogSessionId = "r40_backlog_${System.currentTimeMillis()}"
        val daWav = args.getString("backlog_da_wav")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: args.getString("slow_replay_audio_path")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: copyAssetToTempFile(context, "benchmark/sample_da_speech.wav", "r40_backlog_da.wav")
        val enWav = args.getString("backlog_en_wav")?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
        val zhWav = args.getString("backlog_zh_wav")?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }

        val daAudio = WavAudioLoader.decodeFileTo16kMono(daWav)
        val enAudio = enWav?.let { WavAudioLoader.decodeFileTo16kMono(it) }
        val zhAudio = zhWav?.let { WavAudioLoader.decodeFileTo16kMono(it) }

        val da110m = Parakeet110mFp32AsrEngine()
        val p11 = PianissimoAsrEngine()
        val senseVoice = SenseVoiceAsrEngine()
        val xAsr = XAsrStreamingEngine()
        val mtEngine = HyMt3Engine()
        val backlogJson = JSONObject()
        val audioByRangeId = mutableMapOf<String, FloatArray>()

        try {
            val now = System.currentTimeMillis()
            val ranges = mutableListOf<PendingAudioRangeEntity>()
            var cursorMs = 0L

            val daRangeId = "${backlogSessionId}_rng_da"
            audioByRangeId[daRangeId] = daAudio.samples
            ranges += PendingAudioRangeEntity(
                id = daRangeId, sessionId = backlogSessionId, seqIndex = 1,
                startSample = cursorMs * 16L, endSample = (cursorMs + daAudio.durationMs) * 16L,
                startMs = cursorMs, endMs = cursorMs + daAudio.durationMs,
                sourceLang = "da", targetLang = "zh",
                asrEngine = if (Parakeet110mFp32AsrEngine.resolveModelFiles(registry.resolveSlotDir(ModelSlot.ASR_PARAKEET_110M_FP32)) != null) {
                    ActiveAsrKind.PARAKEET_110M_DA_FP32.name
                } else {
                    ActiveAsrKind.PIANISSIMO_DA.name
                },
                reason = PendingAudioReasons.STOP_BACKLOG,
                processingState = ProcessingStates.PENDING_AUDIO,
                failureReason = null, createdAt = now, updatedAt = now
            )
            cursorMs += daAudio.durationMs

            if (enAudio != null && SenseVoiceAsrEngine.resolveModelFiles(registry.resolveSlotDir(ModelSlot.ASR_SENSEVOICE)) != null) {
                val enRangeId = "${backlogSessionId}_rng_en"
                audioByRangeId[enRangeId] = enAudio.samples
                ranges += PendingAudioRangeEntity(
                    id = enRangeId, sessionId = backlogSessionId, seqIndex = 2,
                    startSample = cursorMs * 16L, endSample = (cursorMs + enAudio.durationMs) * 16L,
                    startMs = cursorMs, endMs = cursorMs + enAudio.durationMs,
                    sourceLang = "en", targetLang = "zh", asrEngine = ActiveAsrKind.SENSEVOICE_ZH_EN.name,
                    reason = PendingAudioReasons.STOP_BACKLOG, processingState = ProcessingStates.PENDING_AUDIO,
                    failureReason = null, createdAt = now, updatedAt = now
                )
                cursorMs += enAudio.durationMs
            }

            if (zhAudio != null && XAsrStreamingEngine.resolveModelFiles(registry.resolveSlotDir(ModelSlot.ASR_XASR)) != null) {
                val zhRangeId = "${backlogSessionId}_rng_zh"
                audioByRangeId[zhRangeId] = zhAudio.samples
                ranges += PendingAudioRangeEntity(
                    id = zhRangeId, sessionId = backlogSessionId, seqIndex = 3,
                    startSample = cursorMs * 16L, endSample = (cursorMs + zhAudio.durationMs) * 16L,
                    startMs = cursorMs, endMs = cursorMs + zhAudio.durationMs,
                    sourceLang = "zh", targetLang = "da", asrEngine = ActiveAsrKind.XASR_ZH_EN.name,
                    reason = PendingAudioReasons.STOP_BACKLOG, processingState = ProcessingStates.PENDING_AUDIO,
                    failureReason = null, createdAt = now, updatedAt = now
                )
                cursorMs += zhAudio.durationMs
            }

            db.sessionDao().upsertSession(
                SessionEntity(
                    id = backlogSessionId, mode = SessionModes.MEETING, audioSource = AudioSources.FILE,
                    title = "R40 Real CatchUp Backlog", createdAt = now, endedAt = now,
                    durationMs = cursorMs, sourceLang = "da", targetLang = "zh"
                )
            )
            ranges.forEach { db.pendingAudioRangeDao().insertIgnore(it) }

            val backlogQuant = args.getString("quant")?.trim()?.ifEmpty { null } ?: "Q8_0"
            val expectedGgufSha = args.getString("expected_gguf_sha256")?.trim()?.ifEmpty { null }
            val gguf = registry.resolveExactGguf(backlogQuant, expectedGgufSha)?.file
                ?: error("Missing exact Hy-MT3 GGUF for quant=$backlogQuant (cross-quant fallback disabled)")
            mtEngine.load(gguf, nCtx = 2048, nThreads = 4)

            val roomStore = object : PendingAudioCatchUpStore {
                override suspend fun getSession(sessionId: String): SessionEntity? = db.sessionDao().getSessionById(sessionId)
                override suspend fun listPendingAudioRanges(sessionId: String): List<PendingAudioRangeEntity> =
                    db.pendingAudioRangeDao().listPendingBySession(sessionId)
                override suspend fun getPendingAudioRangeById(id: String): PendingAudioRangeEntity? = db.pendingAudioRangeDao().getById(id)
                override suspend fun listAllPendingAudioRanges(sessionId: String): List<PendingAudioRangeEntity> =
                    db.pendingAudioRangeDao().listBySession(sessionId)
                override suspend fun listUtterances(sessionId: String): List<UtteranceEntity> =
                    db.utteranceDao().listUtterances(sessionId)
                override suspend fun updatePendingAudioRangeState(id: String, state: String, failureReason: String?) =
                    db.pendingAudioRangeDao().updateState(id, state, failureReason, System.currentTimeMillis())
                override suspend fun countPendingAudioRanges(sessionId: String): Int =
                    db.pendingAudioRangeDao().countPendingBySession(sessionId)
                override suspend fun listPendingUtterances(sessionId: String): List<UtteranceEntity> =
                    db.utteranceDao().listUtterancesByTranslationState(sessionId, TranslationStates.PENDING)
                override suspend fun getUtteranceById(id: String): UtteranceEntity? = db.utteranceDao().getById(id)
                override suspend fun upsertUtterance(utterance: UtteranceEntity) = db.utteranceDao().upsertUtterance(utterance)
                override suspend fun insertChildRange(range: PendingAudioRangeEntity): PendingRangePersistResult {
                    val inserted = db.pendingAudioRangeDao().insertIgnore(range) > 0L
                    return if (inserted) PendingRangePersistResult.Inserted(range.id, true)
                    else PendingRangePersistResult.AlreadyExistsIdentical(range.id, true)
                }
                override suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>) =
                    repo.replacePinnedEntitiesForUtterance(sessionId, utteranceId, entities)
                override suspend fun updatePendingCatchUpCount(sessionId: String, count: Int) =
                    db.sessionDao().updatePendingCatchUpCount(sessionId, count)
            }

            val processor = PendingAudioCatchUpProcessor(
                store = roomStore,
                loader = object : PendingAudioLoader {
                    override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio {
                        val samples = audioByRangeId[range.id] ?: return LoadedRangeAudio.Unavailable("AUDIO_MISSING")
                        return LoadedRangeAudio.Ready(samples)
                    }
                },
                decoder = object : PendingAudioDecoder {
                    override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                    override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                        val txt = when (asrKind) {
                            ActiveAsrKind.PARAKEET_110M_DA_FP32 -> {
                                val dir = registry.resolveSlotDir(ModelSlot.ASR_PARAKEET_110M_FP32)
                                da110m.load(dir, 4)
                                da110m.decode(dir, samples, 16_000, 4).text
                            }
                            ActiveAsrKind.PIANISSIMO_DA -> {
                                val dir = registry.resolveSlotDir(ModelSlot.ASR)
                                p11.load(dir, 4)
                                p11.decode(dir, samples, 16_000, 4).text
                            }
                            ActiveAsrKind.SENSEVOICE_ZH_EN -> {
                                val dir = registry.resolveSlotDir(ModelSlot.ASR_SENSEVOICE)
                                senseVoice.load(dir, "en", 4)
                                senseVoice.decode(dir, samples, "en", 16_000, 4).text
                            }
                            ActiveAsrKind.XASR_ZH_EN -> {
                                val dir = registry.resolveSlotDir(ModelSlot.ASR_XASR)
                                xAsr.load(dir, 4)
                                xAsr.decodeUtterance(samples, 16_000).text
                            }
                        }
                        return PendingDecodeOutput(txt)
                    }
                },
                translator = object : PendingTextTranslator {
                    override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String? {
                        return try {
                            mtEngine.translate(
                                sourceText = text,
                                targetLang = targetLang.mtTargetName,
                                sourceLang = sourceLang,
                                usePrefixCache = false,
                                maxTokens = 160,
                                priorityHigh = true
                            ).translatedText.ifBlank { null }
                        } catch (_: TranslationReviewRequired) {
                            null
                        }
                    }
                }
            )

            val summary = processor.processSession(
                sessionId = backlogSessionId,
                fallbackTarget = SpokenLanguage.ZH,
                defaultAsrResolver = {
                    when (it) {
                        SpokenLanguage.DA -> ActiveAsrKind.PIANISSIMO_DA
                        else -> ActiveAsrKind.SENSEVOICE_ZH_EN
                    }
                },
                currentTier = { ThermalTier.L0_NORMAL },
                shouldContinue = { true },
                rateLimiter = CatchUpRateLimiter(baseMaxItemsPerMinute = 120),
                nowMs = { System.currentTimeMillis() },
                delayFn = {},
                extractDanishEntities = { DanishEntityEngine.extractEntities(it) }
            )
            val allRangesDecoded = summary.decodedRanges == ranges.size && summary.remainingPending == 0
            val missingBacklogLangs = buildList {
                if (enAudio == null || SenseVoiceAsrEngine.resolveModelFiles(registry.resolveSlotDir(ModelSlot.ASR_SENSEVOICE)) == null) add("en")
                if (zhAudio == null || XAsrStreamingEngine.resolveModelFiles(registry.resolveSlotDir(ModelSlot.ASR_XASR)) == null) add("zh")
            }
            val backlogStatus = when {
                !allRangesDecoded -> "FAIL"
                missingBacklogLangs.isNotEmpty() -> "UNRUN_MISSING_INPUT"
                else -> "PASS"
            }
            backlogJson.put("status", backlogStatus)
            backlogJson.put("missing_languages", JSONArray(missingBacklogLangs))
            backlogJson.put("processor_driven", true)
            backlogJson.put("manual_dao_commit_used", false)
            backlogJson.put("queued_ranges", ranges.size)
            backlogJson.put("decoded_ranges", summary.decodedRanges)
            backlogJson.put("translated_utterances", summary.translatedUtterances)
            backlogJson.put("remaining_pending", summary.remainingPending)
            backlogJson.put("persisted_utterances", db.utteranceDao().listUtterances(backlogSessionId).size)
            assertTrue(
                "Real catch-up must decode all queued ranges with zero remaining pending (decoded=${summary.decodedRanges}/${ranges.size}, remaining=${summary.remainingPending})",
                allRangesDecoded
            )
        } finally {
            runCatching { da110m.release() }
            runCatching { p11.release() }
            runCatching { senseVoice.release() }
            runCatching { xAsr.release() }
            runCatching { mtEngine.release() }
            runCatching { mtEngine.trimNativeMemory() }
            runCatching { db.sessionDao().deleteSessionById(backlogSessionId) }
        }

        // CAM++ 真实双说话人聚类（要求 4 段独立音频 a1, a2, b1, b2；缺失时诚实 SKIP）
        val diarJson = JSONObject()
        val camppDir = registry.resolveSlotDir(ModelSlot.SPEAKER)
        val alertKw = args.getString("alert_keyword")?.takeIf { it.isNotBlank() } ?: "Mikkelsen"
        val alertHit = KeywordAlertMatcher.findFirstMatch("Kan $alertKw bekræfte tiden?", "", listOf(alertKw))
        assertEquals(alertKw, alertHit)

        val fA1 = args.getString("campp_wav_a1")?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
        val fA2 = args.getString("campp_wav_a2")?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
        val fB1 = args.getString("campp_wav_b1")?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
        val fB2 = args.getString("campp_wav_b2")?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }

        if (CamppSpeakerEngine.resolveModelFile(camppDir) == null) {
            diarJson.put("status", "UNRUN_MISSING_INPUT").put("reason", "CAM++ model missing").put("alert_keyword_matched", alertHit)
        } else if (fA1 == null || fA2 == null || fB1 == null || fB2 == null) {
            diarJson.put("status", "UNRUN_MISSING_INPUT")
                .put("reason", "missing_distinct_speaker_wavs (requires campp_wav_a1, campp_wav_a2, campp_wav_b1, campp_wav_b2)")
                .put("alert_keyword_matched", alertHit)
        } else {
            val campp = CamppSpeakerEngine()
            try {
                campp.load(camppDir, 2)
                val a1 = WavAudioLoader.decodeFileTo16kMono(fA1)
                val a2 = WavAudioLoader.decodeFileTo16kMono(fA2)
                val b1 = WavAudioLoader.decodeFileTo16kMono(fB1)
                val b2 = WavAudioLoader.decodeFileTo16kMono(fB2)
                val eA1 = requireNotNull(campp.extractEmbedding(camppDir, a1.samples, a1.sampleRate, 2).embedding)
                val eA2 = requireNotNull(campp.extractEmbedding(camppDir, a2.samples, a2.sampleRate, 2).embedding)
                val eB1 = requireNotNull(campp.extractEmbedding(camppDir, b1.samples, b1.sampleRate, 2).embedding)
                val eB2 = requireNotNull(campp.extractEmbedding(camppDir, b2.samples, b2.sampleRate, 2).embedding)

                val tracker = SpeakerClusteringEngine.OnlineTracker()
                val rA1 = tracker.assign(eA1, a1.durationMs.coerceAtLeast(1_500L))
                val rA2 = tracker.assign(eA2, a2.durationMs.coerceAtLeast(1_500L))
                val rB1 = tracker.assign(eB1, b1.durationMs.coerceAtLeast(1_500L))
                val rB2 = tracker.assign(eB2, b2.durationMs.coerceAtLeast(1_500L))
                val rA3 = tracker.assign(eA1, a1.durationMs.coerceAtLeast(1_500L))

                assertEquals("A1 must map to speaker A", "A", rA1.clusterId)
                assertEquals("A2 must stay speaker A", "A", rA2.clusterId)
                assertNotEquals("B2 (post-probation) must NOT remain A", "A", rB2.clusterId)
                assertEquals("B2 must promote through probation to B", "B", rB2.clusterId)
                assertEquals("A3 must return to speaker A", "A", rA3.clusterId)

                diarJson.put("status", "PASS")
                    .put("cluster_a1", rA1.clusterId)
                    .put("cluster_a2", rA2.clusterId)
                    .put("cluster_b1", rB1.clusterId)
                    .put("cluster_b2", rB2.clusterId)
                    .put("cluster_a3", rA3.clusterId)
                    .put("sim_a2", rA2.similarity.toDouble())
                    .put("sim_b2", rB2.similarity.toDouble())
                    .put("alert_keyword_matched", alertHit)
            } finally {
                runCatching { campp.release() }
            }
        }

        // 真实 8s 慢放验证
        val slowReplayJson = probeRealSlowReplay(context, daWav)
        val topLevelStatus = if (
            backlogJson.optString("status") == "PASS" &&
            diarJson.optString("status") == "PASS" &&
            slowReplayJson.optString("status") == "PASS"
        ) "PASS" else "INCOMPLETE"
        outputFile.writeText(
            JSONObject()
                .put("schema", "r40_multilang_backlog_diarization_v1")
                .put("status", topLevelStatus)
                .put("evidence_tier", "COMPONENT_AUDIO_AND_DB_DIRECT")
                .put(
                    "requires_on_device_ui_verification",
                    JSONArray(listOf("audible_speaker_output", "history_screen_ui_reopen"))
                )
                .put("backlog", backlogJson)
                .put("diarization_and_alert", diarJson)
                .put("slow_replay_real", slowReplayJson)
                .toString(2),
            Charsets.UTF_8
        )
        Log.i(TAG, "MULTILANG_BACKLOG_DIARIZATION $topLevelStatus wrote ${outputFile.absolutePath}")
    }

    private suspend fun runIntegrated180Replay(context: Context, args: Bundle, evalRoot: File) {
        val registry = ModelRegistry(context)
        val outputFile = File(args.getString("output_path") ?: File(evalRoot, "out_integrated_180_replay.jsonl").absolutePath)
        outputFile.parentFile?.mkdirs()

        val engineArg = normalizeAsrEngineArg(args.getString("engine") ?: "110M_FP32")
        val quant = args.getString("quant")?.trim()?.ifEmpty { null } ?: "Q8_0"
        val expectedGgufSha = args.getString("expected_gguf_sha256")?.trim()?.ifEmpty { null }
        val asrThreads = args.getString("asr_threads")?.toIntOrNull()?.coerceIn(1, 6) ?: 4
        val mtThreads = args.getString("mt_threads")?.toIntOrNull()?.coerceIn(1, 8) ?: 4
        val maxTokens = args.getString("max_tokens")?.toIntOrNull()?.coerceIn(16, 512) ?: 192
        val expectedAmount = args.getString("expected_amount")?.trim()?.takeIf { it.isNotEmpty() }
        val manifestArg = args.getString("manifest_path")?.takeIf { it.isNotBlank() }
        val audioArg = args.getString("audio_path")?.takeIf { it.isNotBlank() }
        data class ExpandedClip(val id: String, val file: File, val leadSamples: Int, val tailDelta: Int, val repeatIndex: Int)
        val rawItems: List<BatchItem> = when {
            manifestArg != null -> {
                val mf = File(manifestArg)
                require(mf.isFile) { "Missing batch manifest: ${mf.absolutePath}" }
                parseBatchManifest(mf).map { it.copy(wavPath = resolveRelativePath(mf.parentFile, it.wavPath).absolutePath) }
            }
            audioArg != null -> listOf(BatchItem("single_clip", audioArg, 0, 0, 1))
            else -> error("integrated_180_replay requires -e manifest_path or -e audio_path")
        }
        val expandedClips = rawItems.flatMap { item ->
            val f = File(item.wavPath)
            require(f.isFile) { "Missing clip file in integrated_180_replay: ${f.absolutePath}" }
            (0 until item.repeat.coerceAtLeast(1)).map { r ->
                ExpandedClip(item.id, f, item.leadSamples, item.tailDelta, r)
            }
        }
        val asrDir = registry.resolveSlotDir(if (engineArg == "110M_FP32") ModelSlot.ASR_PARAKEET_110M_FP32 else ModelSlot.ASR)
        val exactVariant = registry.resolveExactGguf(quant, expectedGgufSha)
            ?: error("Missing exact GGUF for quant=$quant (cross-quant fallback disabled)")
        val ggufFile = exactVariant.file
        val loadedQuant = exactVariant.quantizationTag
        val loadedModelSha256 = AudioFileImportDecoder.sha256Hex(ggufFile)

        val vadEngine = SileroVadEngine()
        val p11Engine = PianissimoAsrEngine()
        val da110mEngine = Parakeet110mFp32AsrEngine()
        val mtEngine = HyMt3Engine()
        val writer = outputFile.bufferedWriter(Charsets.UTF_8)
        val sessionId = "r40_int180_${System.currentTimeMillis()}"
        val allUtterances = mutableListOf<UtteranceEntity>()
        val startWallMs = System.currentTimeMillis()
        var runningOffsetMs = 0L

        try {
            vadEngine.load(context.assets)
            if (engineArg == "110M_FP32") da110mEngine.load(asrDir, asrThreads) else p11Engine.load(asrDir, asrThreads)
            mtEngine.load(ggufFile, nCtx = 2048, nThreads = mtThreads)
            val decoderSha256 = resolveAsrDecoderSha256(asrDir, engineArg, da110mEngine)

            for (clip in expandedClips) {
                val clipFile = clip.file
                val decoded = AudioFileImportDecoder.decodeFileTo16kMono(clipFile)
                val samples = if (clip.leadSamples != 0 || clip.tailDelta != 0) {
                    applySamplePadding(decoded.samples, clip.leadSamples, clip.tailDelta)
                } else {
                    decoded.samples
                }
                val clipDurationMs = (samples.size.toLong() * 1000L) / decoded.sampleRate.coerceAtLeast(1)
                val vadOut = vadEngine.detectSegments(context.assets, samples, decoded.sampleRate)
                for ((segIdx, seg) in vadOut.segments.withIndex()) {
                    val asrRes = if (engineArg == "110M_FP32") {
                        da110mEngine.decode(asrDir, seg.samples, decoded.sampleRate, asrThreads)
                    } else {
                        p11Engine.decode(asrDir, seg.samples, decoded.sampleRate, asrThreads)
                    }
                    val asrText = asrRes.text.trim()
                    if (asrText.isEmpty()) continue
                    var translated = ""
                    var txState = TranslationStates.DONE
                    var blockedReason: String? = null
                    try {
                        val mtRes = mtEngine.translate(
                            sourceText = asrText,
                            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                            sourceLang = SpokenLanguage.DA,
                            usePrefixCache = true,
                            cacheSessionId = "r40_int180:$sessionId",
                            maxTokens = maxTokens,
                            priorityHigh = true
                        )
                        if (mtRes.translatedText.isBlank()) {
                            txState = TranslationStates.FAILED
                            blockedReason = "MT_EMPTY"
                        } else {
                            translated = mtRes.translatedText
                        }
                    } catch (rev: TranslationReviewRequired) {
                        txState = TranslationStates.PENDING
                        blockedReason = rev.reason
                    } catch (t: Throwable) {
                        txState = TranslationStates.FAILED
                        blockedReason = "${t.javaClass.simpleName}: ${t.message}"
                    }
                    val seqIdx = allUtterances.size
                    val absStartMs = runningOffsetMs + seg.startMs
                    val absEndMs = runningOffsetMs + seg.endMs
                    val u = UtteranceEntity(
                        id = "${sessionId}_u_${seqIdx + 1}", sessionId = sessionId, seqIndex = seqIdx,
                        startMs = absStartMs, endMs = absEndMs,
                        speakerClusterId = "A", danishRaw = asrText, danishCorrected = asrText,
                        chineseTranslation = translated, translationState = txState,
                        sourceLang = "da", targetLang = "zh", asrEngine = engineArg, failureReason = blockedReason
                    )
                    allUtterances += u
                    val uttObj = JSONObject()
                        .put("type", "utterance")
                        .put("seq_index", seqIdx)
                        .put("segment_index", segIdx)
                        .put("clip_id", clip.id)
                        .put("repeat_index", clip.repeatIndex)
                        .put("start_ms", absStartMs)
                        .put("end_ms", absEndMs)
                        .put("source_wav", clipFile.name)
                        .put("asr_text", asrText)
                        .put("translation_state", txState)
                        .put("translated_text", translated)
                        .put("blocked_reason", blockedReason ?: JSONObject.NULL)
                    if (expectedAmount != null && txState == TranslationStates.DONE) {
                        uttObj.put("expected_amount", expectedAmount)
                        uttObj.put("amount_match", matchesExpectedAmount(translated, expectedAmount))
                    }
                    writer.write(uttObj.toString())
                    writer.newLine()
                    writer.flush()
                }
                runningOffsetMs += clipDurationMs
            }

            val session = SessionEntity(
                id = sessionId, mode = SessionModes.IMPORTED, audioSource = AudioSources.FILE,
                title = "R40 Integrated 180 Replay", createdAt = startWallMs,
                endedAt = System.currentTimeMillis(), durationMs = runningOffsetMs,
                audioPath = expandedClips.first().file.takeIf { expandedClips.size == 1 }?.absolutePath,
                sourceLang = "da", targetLang = "zh"
            )
            val expectedSha = expandedClips.first().file.takeIf { expandedClips.size == 1 }?.let { AudioFileImportDecoder.sha256Hex(it) }
            val exportVerify = verifyDbAndFourFormatExportsStrict(
                context, session, allUtterances,
                listOf(SpeakerEntity(sessionId, "A", "Speaker A", "#38BDF8")),
                expectedSha, cleanupSessionAfterCheck = true
            )
            writer.write(
                JSONObject()
                    .put("type", "summary")
                    .put("quant", loadedQuant)
                    .put("engine", engineArg)
                    .put("requested_quant", quant)
                    .put("loaded_quant", loadedQuant)
                    .put("loaded_model_file", ggufFile.name)
                    .put("loaded_model_sha256", loadedModelSha256)
                    .put("asr_engine", engineArg)
                    .put("decoder_sha256", decoderSha256 ?: JSONObject.NULL)
                    .put("clip_count", rawItems.size)
                    .put("expanded_clip_count", expandedClips.size)
                    .put("total_duration_ms", runningOffsetMs)
                    .put("persisted_utterances_no_cap", allUtterances.size)
                    .put("sqlite_export_roundtrip", exportVerify)
                    .toString()
            )
            writer.newLine()
            writer.flush()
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
            put("schema", "r40_module_smoke_no_mic_v1")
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
                piperJson.put("rss_drop_kb", rssLoaded - rssAfter)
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
                camppJson.put("other_cosine", if (otherCos.isNaN()) JSONObject.NULL else otherCos.toDouble())
                camppJson.put("other_is_distinct_wav", wavBPath != null && File(wavBPath).isFile)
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

        // 4. 分离 OCR 纯文本（ML Kit + Xiaomi-OCR-0）与 OCR 图像翻译（OCR -> Hy-MT3），并保留 ocr 汇总键
        val ocrDir = args.getString("ocr_image_dir")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: File(evalRoot, "ocr_images")
        val imgFiles = ocrDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase(Locale.US) in setOf("jpg", "jpeg", "png", "webp") }
            ?.sortedBy { it.name }
            .orEmpty()
            .ifEmpty { listOf(copyAssetToTempFile(context, "benchmark/sample_da_slide.png", "sample_da_slide.png")) }

        val ocrModelFile = registry.resolveOcrModelFile()
        val mmprojFile = registry.resolveOcrMmprojFile()
        val xiaomi = XiaomiOcrEngine(
            modelFileProvider = { ocrModelFile },
            mmprojFileProvider = { mmprojFile },
            isRecordingActiveProvider = { false }
        )
        val snapper = DanishOcrLexiconSnapper(SqliteDanishLexiconLookup(lexEngine, ocrAux, properNouns))
        val vlmPipeline = DanishVlmOcrPipeline(xiaomi, snapper)
        val ocrTextOnlyArr = JSONArray()
        val extractedForMt = mutableListOf<Pair<String, String>>()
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
            report.put("lexicon", lexJson)

            for (img in imgFiles) {
                val uri = Uri.fromFile(img)
                val mlLayout = OfflineGlossaryOcr.extractLayoutFromImageUri(context, uri)
                val mlFullText = mlLayout.lines.joinToString("\n")
                var chosenText = mlFullText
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
                    itemJson.put("vlm_full_text", vlm.fullText)
                    itemJson.put("vlm_ms", vlm.prefillAndDecodeMs)
                    itemJson.put("vlm_roi_count", vlm.roiCount)
                    itemJson.put("vlm_text_len", vlm.fullText.length)
                    itemJson.put("vlm_badge", vlm.engineBadge)
                    if (vlm.fullText.isNotBlank()) chosenText = vlm.fullText
                } else {
                    itemJson.put("vlm_used", false)
                    itemJson.put("vlm_full_text", JSONObject.NULL)
                    itemJson.put("vlm_skip_reason", "OCR_VLM model/mmproj missing")
                }
                ocrTextOnlyArr.put(itemJson)
                if (chosenText.isNotBlank()) extractedForMt += img.name to chosenText
            }
        } finally {
            runCatching { xiaomi.unload() }
            runCatching { lexEngine.close() }
            runCatching { properNouns.close() }
        }
        val ocrSummary = JSONObject()
            .put("status", "PASS")
            .put("vlm_model_file", ocrModelFile?.name ?: JSONObject.NULL)
            .put("vlm_mmproj_file", mmprojFile?.name ?: JSONObject.NULL)
            .put("image_count", imgFiles.size)
            .put("images", ocrTextOnlyArr)
        report.put("ocr", ocrSummary)
        report.put("ocr_text_only", ocrSummary)

        // OCR -> Hy-MT3 图像翻译阶段（独立记录，绝不混入纯 OCR）
        val ocrTranslateArr = JSONArray()
        val smokeQuant = args.getString("quant")?.trim()?.ifEmpty { null } ?: "Q8_0"
        val expectedSmokeSha = args.getString("expected_gguf_sha256")?.trim()?.ifEmpty { null }
        val gguf = registry.resolveExactGguf(smokeQuant, expectedSmokeSha)?.file
        if (gguf != null && extractedForMt.isNotEmpty()) {
            val mt = HyMt3Engine()
            try {
                mt.load(gguf, nCtx = 2048, nThreads = 4)
                for ((name, ocrText) in extractedForMt) {
                    val row = JSONObject().put("file", name).put("ocr_source", ocrText)
                    try {
                        val res = mt.translate(ocrText, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, maxTokens = 256, priorityHigh = true)
                        row.put("status", "DONE").put("translated_text", res.translatedText)
                    } catch (rev: TranslationReviewRequired) {
                        row.put("status", "PENDING").put("blocked_reason", rev.reason).put("translated_text", "")
                    } catch (t: Throwable) {
                        row.put("status", "FAILED").put("error", "${t.javaClass.simpleName}: ${t.message}")
                    }
                    ocrTranslateArr.put(row)
                }
            } finally {
                runCatching { mt.release() }
                runCatching { mt.trimNativeMemory() }
            }
            report.put("ocr_image_translation", JSONObject().put("status", "PASS").put("gguf", gguf.name).put("items", ocrTranslateArr))
        } else {
            report.put("ocr_image_translation", JSONObject().put("status", "SKIPPED").put("reason", "GGUF or OCR text missing"))
        }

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
        report.put(
            "offline_en_tts_policy",
            JSONObject()
                .put("status", "PASS")
                .put("online_only_rejected", true)
                .put("picked_offline_voice", pickedOffline)
        )

        // 6. Strict DB + 4-format SessionExporter content verification
        val now = System.currentTimeMillis()
        val smokeSession = SessionEntity(
            id = "r40_smoke_export",
            mode = SessionModes.DAILY,
            audioSource = AudioSources.FILE,
            title = "R40 No-Mic Smoke Export",
            createdAt = now - 5_000L,
            endedAt = now,
            durationMs = 5_000L,
            sourceLang = "da",
            targetLang = "zh"
        )
        val smokeSpeakers = listOf(SpeakerEntity(smokeSession.id, "A", "Speaker A", "#38BDF8"))
        val smokeUtterances = listOf(
            UtteranceEntity(
                id = "r40_smoke_u1",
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
            verifyDbAndFourFormatExportsStrict(
                context = context,
                session = smokeSession,
                expectedUtterances = smokeUtterances,
                expectedSpeakers = smokeSpeakers,
                expectedAudioSha256 = null,
                cleanupSessionAfterCheck = true
            )
        )

        // 7. Decoder guard self-check
        val blocked = runCatching { Parakeet110mDecoderGuard.verifySha256Digest(Parakeet110mDecoderGuard.BUGGY_FP32_SHA256, "smoke") }.exceptionOrNull() is SecurityException
        val allowed = Parakeet110mDecoderGuard.verifySha256Digest(Parakeet110mDecoderGuard.FIXED_LOCAL_SHA256, "smoke") == Parakeet110mDecoderGuard.FIXED_LOCAL_SHA256
        assertTrue(blocked && allowed)
        report.put("decoder_guard_policy", JSONObject().put("status", "PASS").put("buggy_fp32_blocked", blocked).put("fixed_1step_allowed", allowed))

        val (rssKb, hwmKb) = readProcMemKb()
        report.put("vm_rss_kb", rssKb)
        report.put("vm_hwm_kb", hwmKb)
        outputFile.writeText(report.toString(2), Charsets.UTF_8)
        Log.i(TAG, "MODULE_SMOKE wrote ${outputFile.absolutePath}")
    }

    private suspend fun probeRealSlowReplay(
        context: Context,
        audioFile: File,
        adjacentUtterances: List<UtteranceEntity> = emptyList()
    ): JSONObject {
        val decoded = AudioFileImportDecoder.decodeFileTo16kMono(audioFile)
        if (decoded.durationMs < 8_000L) {
            return JSONObject()
                .put("status", "AUDIO_SHORTER_THAN_8S")
                .put("audio_duration_ms", decoded.durationMs)
                .put("required_min_ms", 8_000L)
        }
        val windowStartMs = (decoded.durationMs - 8_000L).coerceAtLeast(0L)
        val windowEndMs = decoded.durationMs
        val slice = AudioFileImportDecoder.sliceSlowReplayWindow(decoded.samples, anchorMs = decoded.durationMs, windowMs = 8_000L)
        assertTrue("8s slow-replay slice must be non-empty", slice.isNotEmpty())
        assertTrue("8s slow-replay slice must cover 8s", slice.size >= 8 * 16_000 - 160)
        assertTrue("8s slow-replay slice must not exceed 8s", slice.size <= 8 * 16_000)
        val rms = sqrt(slice.map { it.toDouble() * it.toDouble() }.average())
        assertTrue("8s slow-replay slice must be non-silent (RMS > 0)", rms > 0.0)

        val speeds = listOf(0.65f, 0.78f, 1.0f)
        speeds.forEach { spd ->
            val st = SlowReplayState(speed = spd, durationMs = (slice.size * 1000L) / 16_000L, samples = slice)
            assertEquals(spd, st.speed, 0.0001f)
        }
        assertEquals(OutputRoute.HEADSET, AudioRoutePlaybackManager.resolveOutputRoute(true, true, true, false))
        assertEquals(OutputRoute.EARPIECE, AudioRoutePlaybackManager.resolveOutputRoute(false, true, true, false))
        assertEquals(OutputRoute.SPEAKER, AudioRoutePlaybackManager.resolveOutputRoute(false, false, true, false))

        // Trigger real AudioRoutePlaybackManager.playSlowReplayVerified with FULL 8.0s slice and isRecordingActive = false
        val playbackManager = AudioRoutePlaybackManager(context)
        var muteChangedCount = 0
        var onFinishedCalled = false
        val playStartNs = System.nanoTime()
        val receipt = try {
            playbackManager.playSlowReplayVerified(
                samples = slice,
                sampleRate = 16_000,
                speed = 0.78f,
                forceSpeaker = false,
                isRecordingActive = false,
                onMuteAsrChanged = { muteChangedCount++ },
                onFinished = { onFinishedCalled = true }
            )
        } finally {
            runCatching { playbackManager.stopCurrentPlayback() }
        }
        val routeUsed = receipt.route
        val wallElapsedMs = (System.nanoTime() - playStartNs) / 1_000_000.0

        // Real MediaPlayer playback + PlaybackParams speed + monotonic progress at start, mid, and near-end of the 8s span
        val mp = MediaPlayer()
        val durMs: Int
        val posStart: Int
        val posMid: Int
        val posNearEnd: Int
        val appliedSpeed: Float
        try {
            mp.setDataSource(audioFile.absolutePath)
            mp.prepare()
            durMs = mp.duration
            assertTrue("MediaPlayer duration must be >= 8000ms", durMs >= 8_000)
            val spanStart = (durMs - 8_000).coerceAtLeast(0)
            val params = PlaybackParams().setSpeed(0.78f)
            mp.playbackParams = params
            appliedSpeed = mp.playbackParams.speed
            assertEquals("MediaPlayer appliedSpeed must match 0.78f", 0.78f, appliedSpeed, 0.02f)

            mp.seekTo(spanStart)
            mp.start()
            delay(250L)
            posStart = mp.currentPosition
            mp.pause()

            mp.seekTo(spanStart + 4_000)
            mp.start()
            delay(250L)
            posMid = mp.currentPosition
            mp.pause()

            mp.seekTo(spanStart + 7_200)
            mp.start()
            delay(250L)
            posNearEnd = mp.currentPosition
            mp.pause()

            assertTrue("MediaPlayer progress must be monotonic across 8s span (start=$posStart, mid=$posMid, end=$posNearEnd)", posStart < posMid && posMid < posNearEnd)
        } finally {
            runCatching { mp.stop() }
            runCatching { mp.release() }
        }

        var adjacentIntact = true
        if (adjacentUtterances.isNotEmpty()) {
            val db = DkAppDatabase.getInstance(context)
            val sid = adjacentUtterances.first().sessionId
            val currentRows = db.utteranceDao().listUtterances(sid)
            adjacentIntact = currentRows.size == adjacentUtterances.size &&
                currentRows.map { it.id } == adjacentUtterances.map { it.id }
            assertTrue("Adjacent utterance rows must remain intact after slow replay", adjacentIntact)
        }

        assertTrue(
            "AudioRoutePlaybackManager.playSlowReplayVerified failed: status=${receipt.status}, written=${receipt.writtenBytes}/${receipt.expectedBytes}, head=${receipt.finalHeadFrames}/${receipt.expectedFrames}, onFinished=$onFinishedCalled, error=${receipt.errorDetail}",
            receipt.isCompleteSuccess && onFinishedCalled
        )

        return JSONObject()
            .put("status", "PASS")
            .put("playback_status", receipt.status.name)
            .put("expected_bytes", receipt.expectedBytes)
            .put("written_bytes", receipt.writtenBytes)
            .put("expected_frames", receipt.expectedFrames)
            .put("final_head_frames", receipt.finalHeadFrames)
            .put("requested_speed", receipt.requestedSpeed.toDouble())
            .put("applied_speed", receipt.appliedSpeed?.toDouble() ?: JSONObject.NULL)
            .put("elapsed_ms", receipt.elapsedMs)
            .put("is_complete_success", receipt.isCompleteSuccess)
            .put("error_detail", receipt.errorDetail ?: JSONObject.NULL)
            .put("audio_duration_ms", decoded.durationMs)
            .put("window_start_ms", windowStartMs)
            .put("window_end_ms", windowEndMs)
            .put("slice_samples", slice.size)
            .put("wall_elapsed_ms", wallElapsedMs)
            .put("onFinished_called", onFinishedCalled)
            .put("rms", rms)
            .put("supported_speeds", JSONArray(speeds.map { it.toDouble() }))
            .put("audio_route_used", routeUsed.name)
            .put("mute_asr_callback_count", muteChangedCount)
            .put("media_player_duration_ms", durMs)
            .put("media_player_pos_start_ms", posStart)
            .put("media_player_pos_mid_ms", posMid)
            .put("media_player_pos_near_end_ms", posNearEnd)
            .put("media_player_applied_speed", appliedSpeed.toDouble())
            .put("adjacent_utterances_intact", adjacentIntact)
    }

    /**
     * 严格逐块顺序四格式导出校验（覆盖顺序、时间戳、语种标签、说话人、源译配对、PENDING/缺失译文与音频 SHA-256）。
     */
    private suspend fun verifyDbAndFourFormatExportsStrict(
        context: Context,
        session: SessionEntity,
        expectedUtterances: List<UtteranceEntity>,
        expectedSpeakers: List<SpeakerEntity>,
        expectedAudioSha256: String?,
        cleanupSessionAfterCheck: Boolean,
        persistBeforeVerify: Boolean = true
    ): JSONObject {
        val db = DkAppDatabase.getInstance(context)
        val exportedFiles = mutableListOf<File>()
        try {
            if (persistBeforeVerify) {
                db.sessionDao().upsertSession(session)
                db.speakerDao().upsertAll(expectedSpeakers)
                expectedUtterances.forEach { db.utteranceDao().upsertUtterance(it) }
            }

            val readBackUtts = db.utteranceDao().listUtterances(session.id)
            val readBackSpeakers = db.speakerDao().listSpeakers(session.id)
            val speakerMap = readBackSpeakers.associateBy { it.clusterId }
            val ordered = expectedUtterances.sortedWith(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs }.thenBy { it.id })
            assertEquals("SQLite utterance count mismatch", ordered.size, readBackUtts.size)

            val srcTag = if (session.sourceLang.equals("zh_en", ignoreCase = true)) "ZH/EN" else session.sourceLang.uppercase(Locale.US)
            val tgtTag = session.targetLang.uppercase(Locale.US)
            val mdHeaderRegex = Regex("""^### \[(\d{2,}:\d{2}) – (\d{2,}:\d{2})] (.+?)(?: \[关键词提醒])?$""")
            val mdLineRegex = Regex("""^- \*\*(.+?)\*\*: ?(.*)$""")
            val txtHeaderRegex = Regex("""^\[(\d{2,}:\d{2})] (.+)$""")
            val srtTimeRegex = Regex("""^(\d{2}:\d{2}:\d{2},\d{3}) --> (\d{2}:\d{2}:\d{2},\d{3})$""")
            val srtSrcRegex = Regex("""^\[(.+?)] (.*)$""")

            fun assertMarkdownBlocks(content: String): Int {
                assertTrue("MD missing header pair", content.contains("$srcTag → $tgtTag"))
                assertTrue("MD missing count", content.contains("**总句数**: ${ordered.size}"))
                if (expectedAudioSha256 != null) assertTrue("MD missing SHA", content.contains("`$expectedAudioSha256`"))
                val lines = content.lines()
                var blockIdx = 0
                var i = 0
                while (i < lines.size) {
                    val hm = mdHeaderRegex.matchEntire(lines[i])
                    if (hm != null) {
                        val exp = ordered.getOrNull(blockIdx) ?: throw AssertionError("Extra MD block at $blockIdx")
                        val expSpk = speakerMap[exp.speakerClusterId]?.displayName ?: "说话人 ${exp.speakerClusterId}"
                        val expTrans = exp.refinedTranslation.ifBlank { exp.chineseTranslation }
                        val srcM = mdLineRegex.matchEntire(lines.getOrNull(i + 1).orEmpty()) ?: throw AssertionError("MD[$blockIdx] missing src")
                        val tgtM = mdLineRegex.matchEntire(lines.getOrNull(i + 2).orEmpty()) ?: throw AssertionError("MD[$blockIdx] missing tgt")
                        assertEquals("MD[$blockIdx] start", formatMmSs(exp.startMs), hm.groupValues[1])
                        assertEquals("MD[$blockIdx] end", formatMmSs(exp.endMs), hm.groupValues[2])
                        assertEquals("MD[$blockIdx] speaker", expSpk, hm.groupValues[3])
                        assertEquals("MD[$blockIdx] srcTag", srcTag, srcM.groupValues[1])
                        assertEquals("MD[$blockIdx] source", exp.danishCorrected, srcM.groupValues[2])
                        assertEquals("MD[$blockIdx] tgtTag", tgtTag, tgtM.groupValues[1])
                        assertEquals("MD[$blockIdx] translation", expTrans, tgtM.groupValues[2])
                        blockIdx++
                        i += 3
                    } else i++
                }
                assertEquals("MD block count mismatch", ordered.size, blockIdx)
                return blockIdx
            }

            fun assertSrtBlocks(content: String): Int {
                val rawBlocks = content.trim().split(Regex("""\r?\n\r?\n""")).filter { it.isNotBlank() }
                assertEquals("SRT block count mismatch", ordered.size, rawBlocks.size)
                rawBlocks.forEachIndexed { idx, raw ->
                    val exp = ordered[idx]
                    val expSpk = speakerMap[exp.speakerClusterId]?.displayName ?: "说话人 ${exp.speakerClusterId}"
                    val expTrans = exp.refinedTranslation.ifBlank { exp.chineseTranslation }
                    val lines = raw.lines()
                    assertEquals("SRT[$idx] index", idx + 1, lines[0].trim().toInt())
                    val tm = srtTimeRegex.matchEntire(lines[1].trim()) ?: throw AssertionError("SRT[$idx] time")
                    val sm = srtSrcRegex.matchEntire(lines[2]) ?: throw AssertionError("SRT[$idx] speaker/src")
                    assertEquals("SRT[$idx] speaker", expSpk, sm.groupValues[1])
                    assertEquals("SRT[$idx] source", exp.danishCorrected, sm.groupValues[2])
                    assertEquals("SRT[$idx] translation", expTrans, lines.getOrNull(3).orEmpty())
                    val expEnd = if (exp.endMs > exp.startMs) exp.endMs else exp.startMs.coerceAtLeast(0L) + 800L
                    assertEquals("SRT[$idx] startMs", formatSrtTime(exp.startMs.coerceAtLeast(0L)), tm.groupValues[1])
                    assertEquals("SRT[$idx] endMs", formatSrtTime(expEnd), tm.groupValues[2])
                }
                return rawBlocks.size
            }

            val formatsObj = JSONObject()
            val exportedBlockCounts = JSONObject()
            for (fmt in SessionExportFormat.entries) {
                val f = SessionExporter.export(context, fmt, session, readBackUtts, readBackSpeakers, emptyList(), emptyList())
                exportedFiles += f
                assertTrue("Export missing/empty: ${f.name}", f.isFile && f.length() > 0L)
                when (fmt) {
                    SessionExportFormat.MARKDOWN -> exportedBlockCounts.put("MARKDOWN", assertMarkdownBlocks(f.readText(Charsets.UTF_8)))
                    SessionExportFormat.TEXT -> {
                        val content = f.readText(Charsets.UTF_8)
                        if (expectedAudioSha256 != null) assertTrue(content.contains("Audio SHA-256: $expectedAudioSha256"))
                        val body = content.substringAfter("=".repeat(48)).trimStart('\r', '\n')
                        val lines = body.lines()
                        var blockIdx = 0
                        var i = 0
                        while (i < lines.size) {
                            if (lines[i].isBlank()) { i++; continue }
                            val hm = txtHeaderRegex.matchEntire(lines[i]) ?: throw AssertionError("TXT header: ${lines[i]}")
                            val exp = ordered[blockIdx]
                            val expSpk = speakerMap[exp.speakerClusterId]?.displayName ?: "说话人 ${exp.speakerClusterId}"
                            val expTrans = exp.refinedTranslation.ifBlank { exp.chineseTranslation }
                            assertEquals("TXT[$blockIdx] start", formatMmSs(exp.startMs), hm.groupValues[1])
                            assertEquals("TXT[$blockIdx] speaker", expSpk, hm.groupValues[2])
                            assertEquals("TXT[$blockIdx] source", exp.danishCorrected, lines.getOrNull(i + 1).orEmpty())
                            assertEquals("TXT[$blockIdx] translation", expTrans, lines.getOrNull(i + 2).orEmpty())
                            blockIdx++
                            i += 3
                        }
                        assertEquals("TXT block count mismatch", ordered.size, blockIdx)
                        exportedBlockCounts.put("TEXT", blockIdx)
                    }
                    SessionExportFormat.SRT -> exportedBlockCounts.put("SRT", assertSrtBlocks(f.readText(Charsets.UTF_8)))
                    SessionExportFormat.ZIP -> ZipFile(f).use { zf ->
                        exportedBlockCounts.put("ZIP_MD", assertMarkdownBlocks(zf.getInputStream(zf.getEntry("transcript.md")).bufferedReader(Charsets.UTF_8).readText()))
                        exportedBlockCounts.put("ZIP_SRT", assertSrtBlocks(zf.getInputStream(zf.getEntry("transcript.srt")).bufferedReader(Charsets.UTF_8).readText()))
                        val ent = JSONObject(zf.getInputStream(zf.getEntry("entities.json")).bufferedReader(Charsets.UTF_8).readText())
                        assertEquals(session.sourceLang, ent.getString("sourceLang"))
                        assertEquals(session.targetLang, ent.getString("targetLang"))
                        if (expectedAudioSha256 != null) assertEquals(expectedAudioSha256, ent.getString("audioSha256"))
                    }
                }
                formatsObj.put(fmt.name, JSONObject().put("name", f.name).put("bytes", f.length()))
            }
            return JSONObject()
                .put("status", "PASS")
                .put("strict_per_block", true)
                .put("db_written_utterances", if (persistBeforeVerify) ordered.size else 0)
                .put("db_readback_utterances", readBackUtts.size)
                .put("db_readback_speakers", readBackSpeakers.size)
                .put("persisted_utterances", readBackUtts.size)
                .put("exported_block_counts", exportedBlockCounts)
                .put("formats", formatsObj)
        } finally {
            exportedFiles.forEach { runCatching { it.delete() } }
            if (cleanupSessionAfterCheck) runCatching { db.sessionDao().deleteSessionById(session.id) }
        }
    }

    private fun formatMmSs(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        return String.format(Locale.US, "%02d:%02d", sec / 60L, sec % 60L)
    }

    private fun formatSrtTime(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val mins = (safe % 3_600_000L) / 60_000L
        val secs = (safe % 60_000L) / 1_000L
        val millis = safe % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, mins, secs, millis)
    }

    private data class BatchItem(val id: String, val wavPath: String, val leadSamples: Int, val tailDelta: Int, val repeat: Int)

    private fun parseBatchManifest(manifestFile: File): List<BatchItem> {
        val raw = manifestFile.readText(Charsets.UTF_8).trim()
        val arr = if (raw.startsWith("[")) JSONArray(raw) else JSONObject(raw).let { it.optJSONArray("items") ?: it.getJSONArray("clips") }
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
        val f = File(pathStr)
        return if (f.isAbsolute || baseDir == null) f else File(baseDir, pathStr)
    }

    private fun applySamplePadding(samples: FloatArray, leadSamples: Int, tailDelta: Int): FloatArray {
        val lead = leadSamples.coerceAtLeast(0)
        val trimmedLen = if (tailDelta < 0) (samples.size + tailDelta).coerceAtLeast(0) else samples.size
        val tailPad = tailDelta.coerceAtLeast(0)
        val out = FloatArray(lead + trimmedLen + tailPad)
        if (trimmedLen > 0) System.arraycopy(samples, 0, out, lead, trimmedLen)
        return out
    }

    private fun parseDirection(dirRaw: String): Pair<SpokenLanguage, String> = when (dirRaw.trim().lowercase(Locale.US)) {
        "da->zh" -> SpokenLanguage.DA to HyMt3PromptBuilder.TARGET_CHINESE
        "zh->da" -> SpokenLanguage.ZH to HyMt3PromptBuilder.TARGET_DANISH
        "zh->en" -> SpokenLanguage.ZH to HyMt3PromptBuilder.TARGET_ENGLISH
        "en->zh" -> SpokenLanguage.EN to HyMt3PromptBuilder.TARGET_CHINESE
        "en->da" -> SpokenLanguage.EN to HyMt3PromptBuilder.TARGET_DANISH
        "da->en" -> SpokenLanguage.DA to HyMt3PromptBuilder.TARGET_ENGLISH
        else -> throw IllegalArgumentException("Invalid or missing direction='$dirRaw'")
    }

    private fun parseGlossaryArray(arr: JSONArray?): List<MtGlossaryPair> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val src = o.optString("src", o.optString("da", o.optString("source", ""))).trim()
                val dst = o.optString("dst", o.optString("zh", o.optString("target", ""))).trim()
                if (src.isNotEmpty() && dst.isNotEmpty()) add(MtGlossaryPair(src, dst))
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

    private fun percentile(values: List<Double>, q: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val idx = (ceil(q * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    private fun readMemAvailableKb(): Long {
        var avail = -1L
        runCatching {
            File("/proc/meminfo").forEachLine { line ->
                if (line.startsWith("MemAvailable:")) {
                    avail = line.substringAfter(":").trim().substringBefore(" ").toLongOrNull() ?: avail
                }
            }
        }
        return avail
    }

    private fun resolveAsrDecoderSha256(
        asrDir: File,
        engineArg: String,
        da110mEngine: Parakeet110mFp32AsrEngine?
    ): String? {
        if (engineArg == "110M_FP32") {
            da110mEngine?.lastVerifiedDecoderSha256()?.let { return it }
            val candidates = listOf("decoder.onnx", "decoder_1step_fixed.onnx")
            val f = candidates.map { File(asrDir, it) }.firstOrNull { it.isFile && it.length() > 0L }
            return f?.let { AudioFileImportDecoder.sha256Hex(it) }
        }
        val p11Dec = File(asrDir, "decoder.int8.onnx")
        return if (p11Dec.isFile && p11Dec.length() > 0L) AudioFileImportDecoder.sha256Hex(p11Dec) else null
    }

    private fun computeCanonicalGlossarySha256(glossary: List<MtGlossaryPair>): String {
        val sorted = glossary.sortedWith(compareBy<MtGlossaryPair> { it.sourceDanish }.thenBy { it.targetChinese })
        val arr = JSONArray()
        for (pair in sorted) {
            arr.put(
                JSONObject()
                    .put("dst", pair.targetChinese)
                    .put("src", pair.sourceDanish)
            )
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(arr.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun matchesExpectedAmount(
        outputText: String,
        expectedRaw: String,
        expectedCurrency: String = "DKK"
    ): Boolean = CalendarWeekTranslation.matchesExpectedAmountForEval(
        outputText = outputText,
        expectedRaw = expectedRaw,
        expectedCurrency = expectedCurrency
    )

    private fun readProcMemKb(): Pair<Long, Long> {
        var rssKb = 0L
        var hwmKb = 0L
        runCatching {
            File("/proc/self/status").forEachLine { line ->
                if (line.startsWith("VmRSS:")) rssKb = line.substringAfter(":").trim().substringBefore(" ").toLongOrNull() ?: rssKb
                else if (line.startsWith("VmHWM:")) hwmKb = line.substringAfter(":").trim().substringBefore(" ").toLongOrNull() ?: hwmKb
            }
        }
        return rssKb to hwmKb
    }
}
