package com.dkapp.dictionary

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import com.dkapp.data.ocr.EdgeMicroTextRoiDetector
import com.dkapp.data.ocr.OcrLayoutResult
import com.dkapp.data.ocr.OcrWordBox
import com.dkapp.data.ocr.OfflineGlossaryOcr
import com.dkapp.data.ocr.OfflineOcrExtraction
import com.dkapp.data.ocr.RoiZone
import com.dkapp.mt.XiaomiOcrEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class P12OcrResult(
    val fullText: String,
    val lines: List<String>,
    val alignedLayout: OcrLayoutResult,
    val engineBadge: String,
    val usedVlm: Boolean,
    val prefillAndDecodeMs: Double,
    val roiCount: Int,
    val lexiconSnaps: List<String>
)

/**
 * P12 双通道高精离线视觉 OCR 协调门面：
 * - 第一阶段 (~60ms)：ML Kit 快速提取词框骨架与原始行，确保即时交互；
 * - 第二阶段 (非录音态且 Xiaomi-OCR-0 就绪)：1008px ViT 主图识别 + 色度边缘微字 ROI 补识 + 真机词库变音符吸附；
 * - 实时录音态自动零中断回退轻量 ML Kit 通道。
 */
class DanishVlmOcrPipeline(
    private val xiaomiOcrEngine: XiaomiOcrEngine,
    private val lexiconSnapper: DanishOcrLexiconSnapper
) {

    fun isVlmAvailable(): Boolean = xiaomiOcrEngine.isModelAvailable()

    fun isRecordingActive(): Boolean = !xiaomiOcrEngine.isAllowedToRunVlm()

    suspend fun unloadVlm() {
        xiaomiOcrEngine.unload()
    }

    suspend fun recognizeFastLayout(context: Context, uri: Uri): OcrLayoutResult =
        OfflineGlossaryOcr.extractLayoutFromImageUri(context, uri)

    suspend fun recognizeHighPrecision(
        context: Context,
        uri: Uri,
        fastLayout: OcrLayoutResult? = null,
        allowRoi: Boolean = true
    ): P12OcrResult = withContext(Dispatchers.Default) {
        val baseLayout = fastLayout ?: OfflineGlossaryOcr.extractLayoutFromImageUri(context, uri)
        if (!xiaomiOcrEngine.isAllowedToRunVlm()) {
            val snap = lexiconSnapper.snapDocument(baseLayout.lines.joinToString("\n"))
            val badge = "⚡ 录音护航轻量识词"
            return@withContext P12OcrResult(
                fullText = snap.snappedText,
                lines = snap.snappedText.lines().filter { it.isNotBlank() },
                alignedLayout = alignVlmTextOntoLayout(baseLayout, snap.snappedText, baseLayout.elapsedMs),
                engineBadge = badge,
                usedVlm = false,
                prefillAndDecodeMs = baseLayout.elapsedMs,
                roiCount = 0,
                lexiconSnaps = snap.changes
            )
        }
        if (!xiaomiOcrEngine.isModelAvailable()) {
            val raw = baseLayout.lines.joinToString("\n")
            return@withContext P12OcrResult(
                fullText = raw,
                lines = baseLayout.lines,
                alignedLayout = baseLayout,
                engineBadge = "⚡ 基础轻量识词",
                usedVlm = false,
                prefillAndDecodeMs = baseLayout.elapsedMs,
                roiCount = 0,
                lexiconSnaps = emptyList()
            )
        }

        val t0 = System.nanoTime()
        var fullTextRaw: String? = null
        var roiCount = 0
        val upright: Bitmap = withContext(Dispatchers.IO) {
            EdgeMicroTextRoiDetector.decodeUprightBitmap(context, uri, maxLongEdge = 1600)
        }
        try {
            val scaledFull = EdgeMicroTextRoiDetector.scaleAndAlignBitmap(
                source = upright,
                maxLongEdge = EdgeMicroTextRoiDetector.DEFAULT_FULL_MAX_EDGE,
                alignMultiple = EdgeMicroTextRoiDetector.DEFAULT_ALIGN_MULTIPLE
            )
            val fullW = scaledFull.width
            val fullH = scaledFull.height
            val fullRgb = try {
                EdgeMicroTextRoiDetector.bitmapToRgb888Bytes(scaledFull)
            } finally {
                if (scaledFull !== upright) scaledFull.recycle()
            }
            fullTextRaw = xiaomiOcrEngine.recognizeRgb(
                rgbBytes = fullRgb,
                width = fullW,
                height = fullH,
                maxPredictTokens = XiaomiOcrEngine.DEFAULT_FULL_MAX_TOKENS
            )

            if (fullTextRaw != null && allowRoi) {
                val alnumCount = EdgeMicroTextRoiDetector.foldForDedup(fullTextRaw).count { it != ' ' }
                val runRoi = EdgeMicroTextRoiDetector.shouldRunRoiPass(fullTextRaw)
                Log.i("DKAppP12Ocr", "ROI_GATE run=$runRoi alnum=$alnumCount")
                val rois = if (runRoi) EdgeMicroTextRoiDetector.detectMicroTextRois(upright) else emptyList()
                if (rois.isNotEmpty()) {
                    val roiOutputs = ArrayList<Pair<RoiZone, String>>(rois.size)
                    for (roi in rois) {
                        val roiBmp = EdgeMicroTextRoiDetector.cropUpscaleAndStretchRoi(
                            sourceUpright = upright,
                            roi = roi,
                            maxLongEdge = EdgeMicroTextRoiDetector.DEFAULT_ROI_MAX_EDGE,
                            alignMultiple = EdgeMicroTextRoiDetector.DEFAULT_ALIGN_MULTIPLE
                        )
                        val roiW = roiBmp.width
                        val roiH = roiBmp.height
                        val roiRgb = try {
                            EdgeMicroTextRoiDetector.bitmapToRgb888Bytes(roiBmp)
                        } finally {
                            roiBmp.recycle()
                        }
                        val roiText = xiaomiOcrEngine.recognizeRgb(
                            rgbBytes = roiRgb,
                            width = roiW,
                            height = roiH,
                            maxPredictTokens = XiaomiOcrEngine.DEFAULT_ROI_MAX_TOKENS
                        )
                        if (!roiText.isNullOrBlank()) {
                            roiOutputs.add(roi.zone to roiText)
                        }
                    }
                    roiCount = rois.size
                    fullTextRaw = EdgeMicroTextRoiDetector.mergeFullAndRoiTexts(fullTextRaw, roiOutputs)
                }
            }
        } finally {
            if (!upright.isRecycled) upright.recycle()
        }

        if (fullTextRaw == null) {
            val fallback = baseLayout.lines.joinToString("\n")
            return@withContext P12OcrResult(
                fullText = fallback,
                lines = baseLayout.lines,
                alignedLayout = baseLayout,
                engineBadge = "⚡ 基础轻量识词",
                usedVlm = false,
                prefillAndDecodeMs = baseLayout.elapsedMs,
                roiCount = 0,
                lexiconSnaps = emptyList()
            )
        }

        val snap = lexiconSnapper.snapDocument(fullTextRaw)
        val totalMs = (System.nanoTime() - t0) / 1_000_000.0
        val cleanLines = snap.snappedText.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
        val aligned = alignVlmTextOntoLayout(baseLayout, snap.snappedText, totalMs)
        val badge = "✨ Xiaomi-OCR-0 离线精识 (含 ${snap.changes.size} 处词库纠偏 · ${"%.1f".format(totalMs / 1000.0)}s)"
        Log.i(
            "DKAppP12Ocr",
            "VLM_DONE ms=%.1f rois=%d snaps=%d words=%d lines=%d"
                .format(totalMs, roiCount, snap.changes.size, aligned.words.size, cleanLines.size)
        )
        P12OcrResult(
            fullText = snap.snappedText,
            lines = cleanLines,
            alignedLayout = aligned,
            engineBadge = badge,
            usedVlm = true,
            prefillAndDecodeMs = totalMs,
            roiCount = roiCount,
            lexiconSnaps = snap.changes
        )
    }

    suspend fun recognizeForGlossary(context: Context, uri: Uri): OfflineOcrExtraction {
        if (xiaomiOcrEngine.isAllowedToRunVlm() && xiaomiOcrEngine.isModelAvailable()) {
            val fast = runCatching { recognizeFastLayout(context, uri) }.getOrNull()
            val vlmRes = runCatching { recognizeHighPrecision(context, uri, fastLayout = fast, allowRoi = true) }.getOrNull()
            if (vlmRes != null && vlmRes.usedVlm && vlmRes.fullText.isNotBlank()) {
                val nouns = OfflineGlossaryOcr.extractProperNounCandidates(vlmRes.fullText)
                return OfflineOcrExtraction(
                    fullText = vlmRes.fullText,
                    candidateProperNouns = nouns,
                    elapsedMs = vlmRes.prefillAndDecodeMs
                )
            }
        }
        return OfflineGlossaryOcr.extractFromImageUri(context, uri)
    }

    companion object {
        private val TOKEN_TRIM_CHARS = charArrayOf(',', '.', '!', '?', ';', ':', '(', ')', '"', '\'', '«', '»')

        /**
         * 将高精度 VLM + 词库纠偏文本按行对齐至 ML Kit 原图坐标框（更新错读词文本），
         * 同时完整保留 ML Kit 漏检的强反光/铁锈/微字页脚行（供底部可点词流与全文译卡使用）。
         */
        fun alignVlmTextOntoLayout(
            baseLayout: OcrLayoutResult,
            vlmText: String,
            elapsedMs: Double
        ): OcrLayoutResult {
            val vlmLines = vlmText.replace("\r\n", "\n")
                .split('\n')
                .map { it.trim() }
                .filter { it.isNotBlank() }
            if (vlmLines.isEmpty()) return baseLayout

            val mlBoxesByLine = baseLayout.words.groupBy { it.lineText }
            val usedMlLines = HashSet<String>()
            val mergedWords = ArrayList<OcrWordBox>(baseLayout.words.size + 32)

            for (vLine in vlmLines) {
                val cleanTokens = vLine.split(Regex("""\s+"""))
                    .map { it.trim(*TOKEN_TRIM_CHARS) }
                    .filter { it.isNotEmpty() }
                if (cleanTokens.isEmpty()) continue

                val bestMlLine = mlBoxesByLine.keys
                    .filter { it !in usedMlLines }
                    .maxByOrNull { lineSimilarity(it, vLine) }
                    ?.takeIf { lineSimilarity(it, vLine) >= 0.35f }

                if (bestMlLine != null) {
                    usedMlLines.add(bestMlLine)
                    val boxes = mlBoxesByLine[bestMlLine].orEmpty()
                    cleanTokens.forEachIndexed { idx, tok ->
                        val refBox = boxes.getOrNull(idx) ?: boxes.lastOrNull()
                        if (refBox != null) {
                            mergedWords.add(
                                refBox.copy(
                                    text = tok,
                                    lineText = vLine,
                                    lineTokens = cleanTokens,
                                    tokenIndex = idx
                                )
                            )
                        }
                    }
                } else {
                    // Unmatched VLM line (e.g. ML Kit missed micro/rusted/reflective line): preserve for bottom token chips
                    cleanTokens.forEachIndexed { idx, tok ->
                        mergedWords.add(
                            OcrWordBox(
                                text = tok,
                                leftNorm = 0f,
                                topNorm = 0f,
                                rightNorm = 0f,
                                bottomNorm = 0f,
                                lineText = vLine,
                                lineTokens = cleanTokens,
                                tokenIndex = idx
                            )
                        )
                    }
                }
            }

            return OcrLayoutResult(
                imageWidth = baseLayout.imageWidth,
                imageHeight = baseLayout.imageHeight,
                words = mergedWords,
                lines = vlmLines,
                elapsedMs = elapsedMs
            )
        }

        private fun lineSimilarity(a: String, b: String): Float {
            val fa = a.lowercase().filter { it.isLetterOrDigit() }
            val fb = b.lowercase().filter { it.isLetterOrDigit() }
            if (fa.isEmpty() || fb.isEmpty()) return 0f
            val setA = fa.chunked(2).toSet()
            val setB = fb.chunked(2).toSet()
            val inter = setA.intersect(setB).size
            val union = setA.union(setB).size.coerceAtLeast(1)
            return inter.toFloat() / union.toFloat()
        }
    }
}
