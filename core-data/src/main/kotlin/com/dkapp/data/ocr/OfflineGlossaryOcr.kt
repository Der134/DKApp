package com.dkapp.data.ocr

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class OfflineOcrExtraction(
    val fullText: String,
    val candidateProperNouns: List<String>,
    val elapsedMs: Double
)

/**
 * 纯离线会前/会中拍照术语提取器：
 * - 复用内置版 com.google.mlkit:text-recognition:16.0.1（零 GMS 联网依赖、零额外 APK 体积）；
 * - 配合原生相机 TakePicture (支持 Find X9 Ultra 长焦平滑变焦拍摄投影/白板) 与 SAF 相册选图使用。
 */
object OfflineGlossaryOcr {

    private val danishSpecialCharRegex = Regex("""[æøåÆØÅ]""")
    private val tokenSplitRegex = Regex("""[^\p{L}\p{N}-]+""")
    private val commonDanishStopwords = setOf(
        "og", "i", "det", "at", "en", "et", "til", "på", "med", "som", "for", "af",
        "vi", "er", "har", "den", "ikke", "fra", "om", "kan", "men", "ved", "kl",
        "uge", "timer", "time", "kr", "emne", "kontakt", "budget", "levering", "dato",
        "side", "punkt", "agenda", "møde", "projekt", "status"
    )

    fun createCameraCaptureUri(context: Context): Pair<Uri, File> {
        val file = File(context.cacheDir, "glossary_cap_${System.currentTimeMillis()}.jpg")
        file.parentFile?.mkdirs()
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return uri to file
    }

    suspend fun extractFromImageUri(context: Context, imageUri: Uri): OfflineOcrExtraction =
        withContext(Dispatchers.Default) {
            val t0 = System.nanoTime()
            val image = InputImage.fromFilePath(context, imageUri)
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            try {
                val result = suspendCancellableCoroutine { cont ->
                    recognizer.process(image)
                        .addOnSuccessListener { txt -> cont.resume(txt) }
                        .addOnFailureListener { err -> cont.resumeWithException(err) }
                }
                val fullText = result.text.trim()
                val candidates = extractProperNounCandidates(fullText)
                val ms = (System.nanoTime() - t0) / 1_000_000.0
                OfflineOcrExtraction(fullText, candidates, ms)
            } finally {
                runCatching { recognizer.close() }
            }
        }

    fun extractProperNounCandidates(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val out = linkedSetOf<String>()
        text.split(tokenSplitRegex)
            .map { it.trim('-') }
            .filter { it.length >= 2 }
            .forEach { token ->
                val lower = token.lowercase()
                if (lower in commonDanishStopwords) return@forEach
                val startsUpper = token.first().isUpperCase() && token.length >= 3
                val isAcronym = token.length in 2..8 &&
                    token.all { it.isUpperCase() || it.isDigit() } &&
                    token.any { it.isLetter() }
                val hasDanishChar = danishSpecialCharRegex.containsMatchIn(token) && token.length >= 3
                if (startsUpper || isAcronym || hasDanishChar) {
                    out += token
                }
            }
        return out.toList()
    }
}
