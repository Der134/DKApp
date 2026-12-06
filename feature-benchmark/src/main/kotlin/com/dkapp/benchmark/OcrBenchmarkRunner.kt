package com.dkapp.benchmark

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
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

/**
 * 纯离线 ML Kit Latin 文字识别体检（内置 16.0.1 模型，不依赖 GMS 网络下载）。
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

    private fun loadBitmap(context: Context, uri: Uri?, assetPath: String): Bitmap {
        val bmp = if (uri != null) {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        } else {
            context.assets.open(assetPath).use { BitmapFactory.decodeStream(it) }
        }
        return requireNotNull(bmp) { "无法解码测试图片" }
    }
}
