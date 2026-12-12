package com.dkapp.benchmark

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import com.dkapp.data.ocr.EdgeMicroTextRoiDetector
import com.dkapp.mt.XiaomiOcrEngine
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class OcrBenchResult(
    val initMs: Double,
    val recognizeMs: Double,
    val fullText: String,
    val candidateProperNouns: List<String>,
    val containsDanishLetters: Boolean,
    val nativeRssDeltaKb: Int,
    val totalPssDeltaKb: Int
)

data class OcrP12VlmBenchResult(
    val loadMs: Double,
    val recognizeMs: Double,
    val fullText: String,
    val containsDanishSpecialChars: Boolean,
    val roiDetectedCount: Int,
    val peakNativeRssKb: Int,
    val unloadedNativeRssDropKb: Int,
    val peakTotalPssKb: Int,
    val unloadedTotalPssKb: Int
)

/**
 * 纯离线 ML Kit Latin 文字识别体检（内置 16.0.1 模型，不依赖 GMS 网络下载）及 P12 Xiaomi-OCR-0 VLM 体检。
 */
object OcrBenchmarkRunner {

    private val danishSpecialCharRegex = Regex("""[æøåÆØÅ]""")
    private val tokenSplitRegex = Regex("""[^\p{L}\p{N}-]+""")
    private val commonDanishStopwords = setOf(
        "og", "i", "det", "at", "en", "et", "til", "på", "med", "som", "for", "af",
        "vi", "er", "har", "den", "ikke", "fra", "om", "kan", "men", "ved", "kl",
        "uge", "timer", "kr", "emne", "kontakt", "budget", "levering", "tegn-test"
    )

    suspend fun runOnAssetOrUri(
        context: Context,
        customImageUri: Uri? = null,
        assetPath: String = "benchmark/sample_da_slide.png"
    ): OcrBenchResult = withContext(Dispatchers.Default) {
        val bitmap = loadBitmap(context, customImageUri, assetPath)
        val memBefore = SystemTelemetryCollector.sampleMemory()

        val tInit0 = System.nanoTime()
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val initMs = (System.nanoTime() - tInit0) / 1_000_000.0

        try {
            val tInf0 = System.nanoTime()
            val visionImage = InputImage.fromBitmap(bitmap, 0)
            val textResult: Text = suspendCancellableCoroutine { cont ->
                recognizer.process(visionImage)
                    .addOnSuccessListener { result -> cont.resume(result) }
                    .addOnFailureListener { err -> cont.resumeWithException(err) }
            }
            val recMs = (System.nanoTime() - tInf0) / 1_000_000.0
            val memAfter = SystemTelemetryCollector.sampleMemory()

            val fullText = textResult.text.trim()
            val candidates = extractProperNounCandidates(fullText)
            OcrBenchResult(
                initMs = initMs,
                recognizeMs = recMs,
                fullText = fullText,
                candidateProperNouns = candidates,
                containsDanishLetters = danishSpecialCharRegex.containsMatchIn(fullText),
                nativeRssDeltaKb = (memAfter.vmRssKb - memBefore.vmRssKb).coerceAtLeast(0),
                totalPssDeltaKb = (memAfter.totalPssKb - memBefore.totalPssKb).coerceAtLeast(0)
            )
        } finally {
            runCatching { recognizer.close() }
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    fun extractProperNounCandidates(text: String): List<String> {
        val out = linkedSetOf<String>()
        text.split(tokenSplitRegex)
            .map { it.trim('-') }
            .filter { it.length >= 3 }
            .forEach { token ->
                val lower = token.lowercase()
                if (lower in commonDanishStopwords) return@forEach
                val startsUpper = token.first().isUpperCase()
                val isAcronym = token.length in 2..8 && token.all { it.isUpperCase() || it.isDigit() }
                val hasDanishChar = danishSpecialCharRegex.containsMatchIn(token)
                if (startsUpper || isAcronym || hasDanishChar) {
                    out += token
                }
            }
        return out.toList()
    }

    /**
     * 生成包含丹麦语 æ/ø/å 及底部小字页脚的高分辨率合成测试图，用于 BenchmarkLab #10 验证 Xiaomi-OCR-0 加载、推理、词形与卸载回落。
     */
    fun createSyntheticP12BenchmarkBitmap(): Bitmap {
        val w = 1008
        val h = 728
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(248, 249, 251))

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(18, 24, 34)
            textSize = 46f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(28, 36, 48)
            textSize = 36f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(55, 65, 80)
            textSize = 18f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }

        canvas.drawText("Øresundsvej · Brød & Smør", 64f, 120f, titlePaint)
        canvas.drawText("Påskefrokost med rødspætte og løg", 64f, 220f, bodyPaint)
        canvas.drawText("Afgang klokken halv fire · 85,00 kr.", 64f, 300f, bodyPaint)
        canvas.drawText("Århus Havn · Lægevagten døgnåben", 64f, 380f, bodyPaint)
        canvas.drawText("Kontakt: naturogmiljo@aarhus.dk · Tlf 8940 2000", 64f, 650f, footerPaint)
        return bmp
    }

    suspend fun runP12VlmBench(
        engine: XiaomiOcrEngine
    ): OcrP12VlmBenchResult = withContext(Dispatchers.Default) {
        val bmp = createSyntheticP12BenchmarkBitmap()
        val mem0 = SystemTelemetryCollector.sampleMemory()
        val loadMs = engine.ensureLoaded()
        require(loadMs >= 0.0) { "Xiaomi-OCR-0 加载失败" }

        try {
            val scaled = EdgeMicroTextRoiDetector.scaleAndAlignBitmap(
                bmp,
                maxLongEdge = EdgeMicroTextRoiDetector.DEFAULT_FULL_MAX_EDGE,
                alignMultiple = EdgeMicroTextRoiDetector.DEFAULT_ALIGN_MULTIPLE
            )
            val w = scaled.width
            val h = scaled.height
            val rgb = try {
                EdgeMicroTextRoiDetector.bitmapToRgb888Bytes(scaled)
            } finally {
                if (scaled !== bmp) scaled.recycle()
            }
            val rois = EdgeMicroTextRoiDetector.detectMicroTextRois(bmp)
            val tInf0 = System.nanoTime()
            val outText = engine.recognizeRgb(rgb, w, h, maxPredictTokens = 256)
                ?: error("Xiaomi-OCR-0 推理返回空结果")
            val recMs = (System.nanoTime() - tInf0) / 1_000_000.0
            val memPeak = SystemTelemetryCollector.sampleMemory()

            engine.unload()
            System.gc()
            kotlinx.coroutines.delay(250)
            val memAfter = SystemTelemetryCollector.sampleMemory()
            val dropKb = (memPeak.vmRssKb - memAfter.vmRssKb).coerceAtLeast(0)

            OcrP12VlmBenchResult(
                loadMs = loadMs,
                recognizeMs = recMs,
                fullText = outText,
                containsDanishSpecialChars = danishSpecialCharRegex.containsMatchIn(outText),
                roiDetectedCount = rois.size,
                peakNativeRssKb = memPeak.vmRssKb.coerceAtLeast(mem0.vmRssKb),
                unloadedNativeRssDropKb = dropKb,
                peakTotalPssKb = memPeak.totalPssKb,
                unloadedTotalPssKb = memAfter.totalPssKb
            )
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
            runCatching { engine.unload() }
        }
    }

    private fun loadBitmap(context: Context, uri: Uri?, assetPath: String): Bitmap {
        val bmp = if (uri != null) {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        } else {
            context.assets.open(assetPath).use { BitmapFactory.decodeStream(it) }
        }
        return requireNotNull(bmp) { "无法解码测试图片" }
    }
}
