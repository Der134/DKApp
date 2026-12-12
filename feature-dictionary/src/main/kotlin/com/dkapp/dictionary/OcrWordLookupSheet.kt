package com.dkapp.dictionary

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dkapp.data.ocr.OcrLayoutResult
import com.dkapp.data.ocr.OcrWordBox
import com.dkapp.data.ocr.OfflineGlossaryOcr
import com.dkapp.data.repo.SessionRepository
import com.dkapp.ui.DkTheme
import com.dkapp.ui.consumeUpwardSheetOverscroll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 拍图识词（菜单 / 路牌 / 信件）：
 * - 直接复用纯离线 ML Kit 拉丁文 OCR [OfflineGlossaryOcr.extractLayoutFromImageUri]；
 * - 原图上叠加标准化坐标可点选词框，同时底部展示识别文本行词块，所见即所得点哪查哪。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun OcrWordLookupSheet(
    lexiconEngine: SqliteLexiconEngine,
    wordbookRepository: WordbookRepository,
    audioController: DictionaryAudioController,
    aiHelper: DictionaryAiHelper,
    sessionRepository: SessionRepository?,
    onExpandToFullDict: (String) -> Unit,
    onNotifyGlossaryUpdated: () -> Unit,
    onDismiss: () -> Unit
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var pendingCameraUri by remember { mutableStateOf<Uri?>(null) }
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var ocrLayout by remember { mutableStateOf<OcrLayoutResult?>(null) }
    var isProcessing by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var selectedBox by remember { mutableStateOf<OcrWordBox?>(null) }

    fun handleUri(uri: Uri) {
        scope.launch {
            isProcessing = true
            errorMsg = null
            selectedBox = null
            runCatching {
                val bmp = withContext(Dispatchers.IO) { decodeUprightBitmap(context, uri, 1280) }
                val layout = OfflineGlossaryOcr.extractLayoutFromImageUri(context, uri)
                bmp to layout
            }.onSuccess { (bmp, layout) ->
                previewBitmap = bmp
                ocrLayout = layout
            }.onFailure { err ->
                errorMsg = err.message ?: "OCR failed"
            }
            isProcessing = false
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { ok ->
        val uri = pendingCameraUri
        if (ok && uri != null) {
            handleUri(uri)
        }
    }

    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) handleUri(uri)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = Modifier.statusBarsPadding(),
        containerColor = c.s1,
        contentWindowInsets = { WindowInsets.navigationBars }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 680.dp)
                .consumeUpwardSheetOverscroll()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 6.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(s.dictOcrLookupTitle, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = c.ink)
                TextButton(onClick = onDismiss) { Text(s.close, color = c.inkMuted) }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = {
                        val (uri, _) = OfflineGlossaryOcr.createCameraCaptureUri(context)
                        pendingCameraUri = uri
                        cameraLauncher.launch(uri)
                    },
                    enabled = !isProcessing,
                    colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                ) {
                    Text(s.ocrTakePhoto, fontSize = 12.5.sp, maxLines = 2)
                }
                OutlinedButton(
                    onClick = { galleryLauncher.launch(arrayOf("image/*")) },
                    enabled = !isProcessing,
                    border = BorderStroke(1.dp, c.pillBorder),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                ) {
                    Text(s.ocrPickGallery, fontSize = 12.5.sp, maxLines = 2, color = c.ink)
                }
            }

            if (isProcessing) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 1.5.dp, color = c.accent)
                    Text(s.ocrProcessing, fontSize = 13.sp, color = c.inkSecondary)
                }
            }

            errorMsg?.let { err ->
                Text(err, fontSize = 12.sp, color = c.warm)
            }

            val bmp = previewBitmap
            val layout = ocrLayout
            if (bmp != null && layout != null) {
                Text(s.dictOcrHint, fontSize = 12.sp, color = c.inkSecondary)
                val aspect = (layout.imageWidth.toFloat() / layout.imageHeight.coerceAtLeast(1)).coerceIn(0.45f, 2.2f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(aspect)
                        .clip(RoundedCornerShape(12.dp))
                ) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.FillBounds,
                        modifier = Modifier.fillMaxSize()
                    )
                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(layout) {
                                detectTapGestures { pos ->
                                    val nx = pos.x / size.width.toFloat().coerceAtLeast(1f)
                                    val ny = pos.y / size.height.toFloat().coerceAtLeast(1f)
                                    val hit = layout.words.firstOrNull { box ->
                                        nx in (box.leftNorm - 0.015f)..(box.rightNorm + 0.015f) &&
                                            ny in (box.topNorm - 0.015f)..(box.bottomNorm + 0.015f)
                                    }
                                    if (hit != null) {
                                        selectedBox = hit
                                    }
                                }
                            }
                    ) {
                        val accentColor = c.accent
                        val warmColor = c.warm
                        layout.words.forEach { box ->
                            val isSel = (box == selectedBox)
                            val strokeCol = if (isSel) warmColor else accentColor.copy(alpha = 0.78f)
                            val fillCol = if (isSel) warmColor.copy(alpha = 0.24f) else accentColor.copy(alpha = 0.12f)
                            val left = box.leftNorm * size.width
                            val top = box.topNorm * size.height
                            val w = ((box.rightNorm - box.leftNorm) * size.width).coerceAtLeast(4f)
                            val h = ((box.bottomNorm - box.topNorm) * size.height).coerceAtLeast(4f)
                            val cr = CornerRadius(4.dp.toPx(), 4.dp.toPx())
                            drawRoundRect(color = fillCol, topLeft = Offset(left, top), size = Size(w, h), cornerRadius = cr)
                            drawRoundRect(
                                color = strokeCol,
                                topLeft = Offset(left, top),
                                size = Size(w, h),
                                cornerRadius = cr,
                                style = Stroke(width = if (isSel) 2.dp.toPx() else 1.dp.toPx())
                            )
                        }
                    }
                }

                // 底部整行单词流切换区（大字号/偏斜小字号保底）
                Text(s.dictOcrLinesHeader, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = c.inkSecondary)
                if (layout.words.isEmpty()) {
                    Text(s.dictOcrNoText, fontSize = 12.5.sp, color = c.inkMuted)
                } else {
                    val groupedLines = remember(layout) {
                        layout.words.groupBy { it.lineText }
                    }
                    groupedLines.entries.forEach { (lineText, boxes) ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = c.s2,
                            border = BorderStroke(1.dp, c.divider),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    boxes.forEach { box ->
                                        val isSel = (box == selectedBox)
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = if (isSel) c.accent.copy(alpha = 0.18f) else c.s1,
                                            border = BorderStroke(1.dp, if (isSel) c.accent else c.pillBorder),
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable { selectedBox = box }
                                        ) {
                                            Text(
                                                text = box.text,
                                                fontFamily = FontFamily.Serif,
                                                fontSize = 13.5.sp,
                                                color = if (isSel) c.accent else c.ink,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = lineText,
                                    fontSize = 11.5.sp,
                                    color = c.inkMuted
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    selectedBox?.let { box ->
        DictionaryQuickLookupSheet(
            initialQuery = box.text,
            initialContext = LookupContext(
                sourceSentence = box.lineText,
                lineTokens = box.lineTokens,
                tokenIndex = box.tokenIndex
            ),
            isCjkTap = false,
            lexiconEngine = lexiconEngine,
            wordbookRepository = wordbookRepository,
            audioController = audioController,
            aiHelper = aiHelper,
            sessionRepository = sessionRepository,
            onExpandToFullDict = { q ->
                selectedBox = null
                onDismiss()
                onExpandToFullDict(q)
            },
            onNotifyGlossaryUpdated = onNotifyGlossaryUpdated,
            onDismiss = { selectedBox = null }
        )
    }
}

private fun decodeUprightBitmap(context: android.content.Context, uri: Uri, maxDimPx: Int): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    val longSide = maxOf(bounds.outWidth, bounds.outHeight)
    while (longSide / sample > maxDimPx) sample *= 2

    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    val raw = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        ?: error("Unable to decode image")

    val orientation = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            ExifInterface(stream).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }
    }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

    val degrees = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
    }
    if (degrees == 0f) return raw
    val m = Matrix().apply { postRotate(degrees) }
    val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
    if (rotated != raw) raw.recycle()
    return rotated
}
