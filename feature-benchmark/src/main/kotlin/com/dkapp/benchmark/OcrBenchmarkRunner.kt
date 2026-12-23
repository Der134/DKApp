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
import com.dkapp.mt.EngineLease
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

data class P12OcrFieldCheck(
    val name: String,
    val expected: String,
    val matched: Boolean,
    val detail: String,
    val covered: Boolean = true
)

data class P12OcrFieldAudit(
    val nonBlank: Boolean,
    val lineChecks: List<P12OcrFieldCheck>,
    val amountCheck: P12OcrFieldCheck,
    val decimalCheck: P12OcrFieldCheck,
    val directionCheck: P12OcrFieldCheck,
    val tailLineCheck: P12OcrFieldCheck,
    val emailCheck: P12OcrFieldCheck,
    val phoneCheck: P12OcrFieldCheck
) {
    val allChecks: List<P12OcrFieldCheck>
        get() = lineChecks + listOf(amountCheck, decimalCheck, directionCheck, tailLineCheck, emailCheck, phoneCheck)

    val failedChecks: List<P12OcrFieldCheck>
        get() = allChecks.filter { it.covered && !it.matched }

    val passed: Boolean
        get() = nonBlank && failedChecks.isEmpty()

    fun formatSummary(): String = buildString {
        appendLine("非空检查: ${if (nonBlank) "OK" else "FAIL"}")
        lineChecks.forEach { c ->
            appendLine("  [${if (c.matched) "OK" else "FAIL"}] ${c.name}: ${c.detail} (期望: ${c.expected})")
        }
        listOf(amountCheck, decimalCheck, directionCheck, tailLineCheck, emailCheck, phoneCheck).forEach { c ->
            val tag = if (!c.covered) "N/A" else if (c.matched) "OK" else "FAIL"
            appendLine("  [$tag] ${c.name}: ${c.detail} (期望: ${c.expected})")
        }
    }.trimEnd()
}

data class OcrP12VlmBenchResult(
    val loadMs: Double,
    val recognizeMs: Double,
    val fullText: String,
    val containsDanishSpecialChars: Boolean,
    val roiDetectedCount: Int,
    val peakNativeRssKb: Int,
    val unloadedNativeRssDropKb: Int,
    val peakTotalPssKb: Int,
    val unloadedTotalPssKb: Int,
    val fieldAudit: P12OcrFieldAudit? = null
)

/**
 * 纯离线 ML Kit Latin 文字识别体检（内置 16.0.1 模型，不依赖 GMS 网络下载）及 P12 Xiaomi-OCR-0 VLM 体检。
 */
object OcrBenchmarkRunner {

    private val danishSpecialCharRegex = Regex("""[æøåÆØÅ]""")
    private val tokenSplitRegex = Regex("""[^\p{L}\p{N}-]+""")
    private val horizontalSpaceRegex = Regex("""[ \t]+""")
    private val p12AmountRegex = Regex("""(?<![\d.,])85,00[ \t]*kr\.(?![\w.,])""")
    private val p12DecimalRegex = Regex("""(?<![\d.,])85,00(?![\d.,])""")
    private val p12EmailRegex = Regex("""(?<![A-Za-z0-9._%+-])naturogmiljo@aarhus\.dk(?![A-Za-z0-9.-])""")
    private val p12PhoneRegex = Regex("""(?<!\d)8940[ \t]+2000(?!\d)""")

    val SYNTHETIC_P12_LINES: List<String> = listOf(
        "Øresundsvej · Brød & Smør",
        "Påskefrokost med rødspætte og løg",
        "Afgang klokken halv fire · 85,00 kr.",
        "Århus Havn · Lægevagten døgnåben",
        "Kontakt: naturogmiljo@aarhus.dk · Tlf 8940 2000"
    )

    internal fun normalizeOcrLine(line: String): String =
        line.trim().replace(horizontalSpaceRegex, " ")

    /**
     * 按合成基准图的 5 行真值逐项核对：行序与文本、金额、丹麦语小数逗号、方向(未覆盖)、尾行/邮箱/电话。
     * 不将特殊字符命中或内存回落混入 OCR 准确率判定。
     */
    fun evaluateP12SyntheticOcr(fullText: String): P12OcrFieldAudit {
        val nonBlank = fullText.isNotBlank()
        val actualLines = fullText.lines()
            .map { normalizeOcrLine(it) }
            .filter { it.isNotEmpty() }

        val lineChecks = SYNTHETIC_P12_LINES.mapIndexed { idx, expected ->
            val matched = actualLines.getOrNull(idx) == expected
            P12OcrFieldCheck(
                name = "行${idx + 1}", expected = expected, matched = matched,
                detail = if (matched) "按行匹配" else "行序或内容错误"
            )
        }

        val amountOk = p12AmountRegex.containsMatchIn(fullText)
        val decimalOk = p12DecimalRegex.containsMatchIn(fullText)
        val expectedTail = SYNTHETIC_P12_LINES.last()
        val actualTail = actualLines.lastOrNull()
        val tailOk = actualLines.size == SYNTHETIC_P12_LINES.size && actualTail == expectedTail
        val emailOk = p12EmailRegex.containsMatchIn(fullText)
        val phoneOk = p12PhoneRegex.containsMatchIn(fullText)

        return P12OcrFieldAudit(
            nonBlank = nonBlank,
            lineChecks = lineChecks,
            amountCheck = P12OcrFieldCheck(
                name = "金额",
                expected = "85,00 kr.",
                matched = amountOk,
                detail = if (amountOk) "完整匹配" else "未完整匹配或被改写"
            ),
            decimalCheck = P12OcrFieldCheck(
                name = "小数",
                expected = "85,00",
                matched = decimalOk,
                detail = if (decimalOk) "保留丹麦语逗号小数" else "小数缺失、改点或边界错误"
            ),
            directionCheck = P12OcrFieldCheck(
                name = "方向",
                expected = "未配置",
                matched = false,
                detail = "未覆盖（当前合成图无方向字段，需固定含方向非盲原图）",
                covered = false
            ),
            tailLineCheck = P12OcrFieldCheck(
                name = "尾行",
                expected = expectedTail,
                matched = tailOk,
                detail = if (tailOk) "末非空行完整匹配" else "实际末行: ${actualTail ?: "<空>"}"
            ),
            emailCheck = P12OcrFieldCheck(
                name = "尾行邮箱",
                expected = "naturogmiljo@aarhus.dk",
                matched = emailOk,
                detail = if (emailOk) "完整匹配" else "未匹配或边界错误"
            ),
            phoneCheck = P12OcrFieldCheck(
                name = "尾行电话",
                expected = "8940 2000",
                matched = phoneOk,
                detail = if (phoneOk) "完整匹配" else "未匹配或边界错误"
            )
        )
    }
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

        canvas.drawText(SYNTHETIC_P12_LINES[0], 64f, 120f, titlePaint)
        canvas.drawText(SYNTHETIC_P12_LINES[1], 64f, 220f, bodyPaint)
        canvas.drawText(SYNTHETIC_P12_LINES[2], 64f, 300f, bodyPaint)
        canvas.drawText(SYNTHETIC_P12_LINES[3], 64f, 380f, bodyPaint)
        canvas.drawText(SYNTHETIC_P12_LINES[4], 64f, 650f, footerPaint)
        return bmp
    }

    suspend fun runP12VlmBench(
        engine: XiaomiOcrEngine,
        benchmarkLease: EngineLease? = null
    ): OcrP12VlmBenchResult = withContext(Dispatchers.Default) {
        val bmp = createSyntheticP12BenchmarkBitmap()
        val mem0 = SystemTelemetryCollector.sampleMemory()
        val loadMs = engine.ensureLoaded(benchmarkLease = benchmarkLease)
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
            val outText = engine.recognizeRgb(
                rgb,
                w,
                h,
                maxPredictTokens = 256,
                benchmarkLease = benchmarkLease
            ) ?: error("Xiaomi-OCR-0 推理返回空结果")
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
                unloadedTotalPssKb = memAfter.totalPssKb,
                fieldAudit = evaluateP12SyntheticOcr(outText)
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
