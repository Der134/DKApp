package com.dkapp.session

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dkapp.data.ocr.OfflineGlossaryOcr
import com.dkapp.data.ocr.OfflineOcrExtraction
import com.dkapp.nlp.GlossaryEntry
import com.dkapp.ui.DkTheme
import com.dkapp.ui.LocalTextInputFocusReporter
import com.dkapp.ui.consumeUpwardSheetOverscroll
import kotlinx.coroutines.launch

/**
 * 纯离线拍照 / 相册日程与白板术语提取弹窗：
 * - 调用系统原生相机（TakePicture 支持硬件长焦）或 SAF 选图；
 * - 经内置 ML Kit Latin OCR 提取丹麦语专有名词候选，支持微调释义与别名后即时热注入词表。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun GlossaryOcrSheet(
    title: String? = null,
    defaultSavePersistent: Boolean = false,
    onRecognizeUri: suspend (Uri) -> OfflineOcrExtraction,
    onImageCaptured: (Uri) -> Unit = {},
    onSaveTermToWordbook: ((danish: String, chinese: String) -> Unit)? = null,
    onConfirmTerms: (entries: List<GlossaryEntry>, savePersistent: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val s = DkTheme.strings
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = Modifier.statusBarsPadding(),
        contentWindowInsets = { WindowInsets.navigationBars }
    ) {
        GlossaryOcrPanelContent(
            title = title,
            defaultSavePersistent = defaultSavePersistent,
            onRecognizeUri = onRecognizeUri,
            onImageCaptured = onImageCaptured,
            onSaveTermToWordbook = onSaveTermToWordbook,
            onConfirmTerms = onConfirmTerms,
            onDismiss = onDismiss,
            showDismissButton = true,
            modifier = Modifier
                .fillMaxWidth()
                .consumeUpwardSheetOverscroll()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 6.dp)
                .navigationBarsPadding()
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GlossaryOcrPanelContent(
    title: String? = null,
    defaultSavePersistent: Boolean = false,
    onRecognizeUri: suspend (Uri) -> OfflineOcrExtraction,
    onImageCaptured: (Uri) -> Unit = {},
    onSaveTermToWordbook: ((danish: String, chinese: String) -> Unit)? = null,
    onConfirmTerms: (entries: List<GlossaryEntry>, savePersistent: Boolean) -> Unit,
    onDismiss: () -> Unit,
    showDismissButton: Boolean = true,
    modifier: Modifier = Modifier
) {
    val s = DkTheme.strings
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var pendingCameraUri by remember { mutableStateOf<Uri?>(null) }
    var isProcessing by remember { mutableStateOf(false) }
    var ocrResult by remember { mutableStateOf<OfflineOcrExtraction?>(null) }
    var ocrError by remember { mutableStateOf<String?>(null) }

    val selectedCandidates = remember { mutableStateListOf<String>() }
    val manualEntries = remember { mutableStateListOf<GlossaryEntry>() }

    var draftDanish by remember { mutableStateOf("") }
    var draftChinese by remember { mutableStateOf("") }
    var draftAliases by remember { mutableStateOf("") }
    var danishFocused by remember { mutableStateOf(false) }
    var chineseFocused by remember { mutableStateOf(false) }
    var aliasesFocused by remember { mutableStateOf(false) }
    val reportTextInputFocus = LocalTextInputFocusReporter.current
    LaunchedEffect(danishFocused, chineseFocused, aliasesFocused) {
        reportTextInputFocus(danishFocused || chineseFocused || aliasesFocused)
    }
    DisposableEffect(Unit) {
        onDispose { reportTextInputFocus(false) }
    }
    var savePersistent by remember { mutableStateOf(defaultSavePersistent) }
    val savedWordbookTerms = remember { mutableStateListOf<String>() }

    fun processImageUri(uri: Uri) {
        onImageCaptured(uri)
        scope.launch {
            isProcessing = true
            ocrError = null
            runCatching { onRecognizeUri(uri) }
                .onSuccess { res ->
                    ocrResult = res
                    selectedCandidates.clear()
                    selectedCandidates.addAll(res.candidateProperNouns.take(12))
                }
                .onFailure { err ->
                    ocrError = "${s.ocrFailPrefix}${err.message}"
                }
            isProcessing = false
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { ok ->
        val uri = pendingCameraUri
        if (ok && uri != null) {
            processImageUri(uri)
        }
    }

    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            processImageUri(uri)
        }
    }

    fun addManualDraftIfValid(): Boolean {
        val da = draftDanish.trim()
        if (da.isEmpty()) return false
        val zh = draftChinese.trim().ifBlank { null }
        val aliases = draftAliases.split(",", "，", "\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(da, ignoreCase = true) }
        manualEntries.removeAll { it.danishTerm.equals(da, ignoreCase = true) }
        manualEntries += GlossaryEntry(da, zh, aliases)
        draftDanish = ""
        draftChinese = ""
        draftAliases = ""
        return true
    }

        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title ?: s.ocrDefaultTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                if (showDismissButton) {
                    TextButton(onClick = onDismiss) { Text(s.cancel) }
                }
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
                    modifier = Modifier.weight(1f),
                    enabled = !isProcessing
                ) {
                    Text(s.ocrTakePhoto, fontSize = 13.sp)
                }
                OutlinedButton(
                    onClick = { galleryLauncher.launch(arrayOf("image/*")) },
                    modifier = Modifier.weight(1f),
                    enabled = !isProcessing
                ) {
                    Text(s.ocrPickGallery, fontSize = 13.sp)
                }
            }

            if (isProcessing) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(s.ocrProcessing, fontSize = 13.sp)
                }
            }

            ocrError?.let { err ->
                Text(err, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            }

            ocrResult?.let { res ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = s.ocrDoneHintFmt.format(res.elapsedMs),
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (res.candidateProperNouns.isEmpty()) {
                            Text(s.ocrNoNouns, fontSize = 12.sp)
                        } else {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                res.candidateProperNouns.forEach { term ->
                                    val selected = term in selectedCandidates
                                    FilterChip(
                                        selected = selected,
                                        onClick = {
                                            if (selected) {
                                                selectedCandidates.remove(term)
                                            } else {
                                                selectedCandidates.add(term)
                                                draftDanish = term
                                            }
                                        },
                                        label = { Text(term, fontSize = 12.sp) }
                                    )
                                }
                            }
                        }
                        if (res.fullText.isNotBlank()) {
                            Text(
                                text = "${s.ocrRawExcerptPrefix}${res.fullText.take(180).replace("\n", " ")}",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            HorizontalDivider()
            Text(s.ocrRefineHeader, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = draftDanish,
                    onValueChange = { draftDanish = it },
                    label = { Text(s.ocrTermLabel, fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier
                        .weight(1f)
                        .onFocusChanged { danishFocused = it.isFocused }
                )
                OutlinedTextField(
                    value = draftChinese,
                    onValueChange = { draftChinese = it },
                    label = { Text(s.ocrZhLabel, fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier
                        .weight(1f)
                        .onFocusChanged { chineseFocused = it.isFocused }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = draftAliases,
                    onValueChange = { draftAliases = it },
                    label = { Text(s.ocrAliasLabel, fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier
                        .weight(1f)
                        .onFocusChanged { aliasesFocused = it.isFocused }
                )
                OutlinedButton(
                    onClick = { addManualDraftIfValid() },
                    enabled = draftDanish.isNotBlank(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 14.dp)
                ) {
                    Text(s.ocrAddManual, fontSize = 12.sp)
                }
                if (onSaveTermToWordbook != null) {
                    val cleanDraft = draftDanish.trim()
                    val alreadySaved = cleanDraft.isNotEmpty() && savedWordbookTerms.any { it.equals(cleanDraft, ignoreCase = true) }
                    OutlinedButton(
                        onClick = {
                            if (cleanDraft.isNotEmpty()) {
                                onSaveTermToWordbook(cleanDraft, draftChinese.trim())
                                if (!alreadySaved) savedWordbookTerms += cleanDraft
                            }
                        },
                        enabled = cleanDraft.isNotEmpty(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 14.dp)
                    ) {
                        Text(if (alreadySaved) "★ ${s.ocrSavedWordShort}" else "☆ ${s.ocrSaveWordShort}", fontSize = 12.sp)
                    }
                }
            }

            if (onSaveTermToWordbook != null && selectedCandidates.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    selectedCandidates.forEach { term ->
                        val isSaved = savedWordbookTerms.any { it.equals(term, ignoreCase = true) }
                        FilterChip(
                            selected = isSaved,
                            onClick = {
                                onSaveTermToWordbook(term, "")
                                if (!isSaved) savedWordbookTerms += term
                            },
                            label = {
                                Text(
                                    text = if (isSaved) "★ $term" else "☆ ${s.ocrSaveWordShort} $term",
                                    fontSize = 11.5.sp
                                )
                            }
                        )
                    }
                }
            }

            if (manualEntries.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    manualEntries.toList().forEach { entry ->
                        val label = buildString {
                            append(entry.danishTerm)
                            entry.preferredChinese?.let { append(" → ").append(it) }
                            append(" ×")
                        }
                        FilterChip(
                            selected = true,
                            onClick = { manualEntries.remove(entry) },
                            label = { Text(label, fontSize = 12.sp) }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(s.ocrSavePersistent, fontSize = 13.sp)
                Switch(
                    checked = savePersistent,
                    onCheckedChange = { savePersistent = it }
                )
            }

            val totalMergedCount = remember(selectedCandidates.toList(), manualEntries.toList(), draftDanish) {
                val keys = linkedSetOf<String>()
                selectedCandidates.forEach { keys += it.lowercase() }
                manualEntries.forEach { keys += it.danishTerm.lowercase() }
                if (draftDanish.isNotBlank()) keys += draftDanish.trim().lowercase()
                keys.size
            }

            Button(
                onClick = {
                    addManualDraftIfValid()
                    val merged = linkedMapOf<String, GlossaryEntry>()
                    selectedCandidates.forEach { term ->
                        merged[term.lowercase()] = GlossaryEntry(term, null, emptyList())
                    }
                    manualEntries.forEach { entry ->
                        merged[entry.danishTerm.lowercase()] = entry
                    }
                    if (merged.isNotEmpty()) {
                        onConfirmTerms(merged.values.toList(), savePersistent)
                    }
                    onDismiss()
                },
                enabled = totalMergedCount > 0,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
            ) {
                Text(s.ocrConfirmInjectFmt.format(totalMergedCount), fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(8.dp))
        }
}
