package com.dkapp.dictionary

import android.content.Intent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.dkapp.data.db.WordbookEntryEntity
import com.dkapp.data.repo.SessionRepository
import com.dkapp.ui.DkTheme
import com.dkapp.ui.DkType
import com.dkapp.ui.consumeUpwardSheetOverscroll
import kotlinx.coroutines.launch
import java.io.File

private enum class WordbookListFilter {
    DUE,
    ALL,
    DA,
    EN,
    FROM_SESSION
}

/**
 * 生词本管理与零分配 3D 翻转 SRS 闪卡工作台：
 * - 支持 SRS 到期统计、批量导入翻译术语表、导出 Markdown / CSV / Anki .tsv；
 * - 闪卡支持标准离线发音（1.0x/0.72x + UK/US）与历史听译 M4A 句子原声切片回听及跳回原会话复盘。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun WordbookAndFlashcardSheet(
    startInFlashcards: Boolean,
    wordbookRepository: WordbookRepository,
    audioController: DictionaryAudioController,
    sessionRepository: SessionRepository?,
    onOpenWordDetail: (String) -> Unit,
    onJumpToSessionReview: (sessionId: String, utteranceId: String?) -> Unit,
    onNotifyGlossaryUpdated: () -> Unit,
    onDismiss: () -> Unit
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val allEntries by wordbookRepository.observeAllWordbook().collectAsState(initial = emptyList())
    val audioState by audioController.uiState.collectAsState()
    var flashcardMode by remember { mutableStateOf(startInFlashcards) }
    var listFilter by remember { mutableStateOf(WordbookListFilter.ALL) }
    var statusNotice by remember { mutableStateOf<String?>(null) }
    var showExportFormats by remember { mutableStateOf(false) }

    val nowMs = System.currentTimeMillis()
    val dueEntries = remember(allEntries) {
        allEntries.filter { it.nextReviewAtMs <= System.currentTimeMillis() }
            .sortedBy { it.nextReviewAtMs }
    }
    val filteredList = remember(allEntries, listFilter) {
        val now = System.currentTimeMillis()
        when (listFilter) {
            WordbookListFilter.DUE -> allEntries.filter { it.nextReviewAtMs <= now }
            WordbookListFilter.ALL -> allEntries
            WordbookListFilter.DA -> allEntries.filter { it.lang.equals("da", ignoreCase = true) }
            WordbookListFilter.EN -> allEntries.filter { it.lang.equals("en", ignoreCase = true) }
            WordbookListFilter.FROM_SESSION -> allEntries.filter { !it.sourceSessionId.isNullOrBlank() }
        }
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
                .heightIn(max = 690.dp)
                .consumeUpwardSheetOverscroll()
                .padding(horizontal = 18.dp, vertical = 6.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // 顶部模式切换 + 关闭
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = !flashcardMode,
                        onClick = { flashcardMode = false },
                        label = { Text("${s.dictWordbookTitle} (${allEntries.size})", fontSize = 12.5.sp) }
                    )
                    FilterChip(
                        selected = flashcardMode,
                        onClick = { flashcardMode = true },
                        label = { Text("${s.dictFlashcardTitle} (${dueEntries.size})", fontSize = 12.5.sp) }
                    )
                }
                TextButton(onClick = onDismiss) { Text(s.close, color = c.inkMuted) }
            }

            statusNotice?.let { msg ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = c.ok.copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = msg,
                        fontSize = 12.sp,
                        color = c.ok,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }

            if (flashcardMode) {
                val deck = if (dueEntries.isNotEmpty()) dueEntries else allEntries
                var cardIdx by remember { mutableIntStateOf(0) }
                val safeCard = deck.getOrNull(cardIdx.coerceIn(0, (deck.size - 1).coerceAtLeast(0)))
                var isFlipped by remember(safeCard?.id) { mutableStateOf(false) }
                var cardAudioFile by remember(safeCard?.sourceSessionId) { mutableStateOf<File?>(null) }

                LaunchedEffect(safeCard?.sourceSessionId) {
                    val sid = safeCard?.sourceSessionId
                    cardAudioFile = if (!sid.isNullOrBlank() && sessionRepository != null && (safeCard.sourceStartMs >= 0L)) {
                        sessionRepository.getSession(sid)?.audioPath
                            ?.takeIf { it.isNotBlank() }
                            ?.let { File(it) }
                            ?.takeIf { it.exists() && it.length() > 0L }
                    } else null
                }

                if (safeCard == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(s.wordbookEmpty, fontSize = 14.sp, color = c.inkMuted)
                    }
                } else {
                    if (dueEntries.isEmpty()) {
                        Text(
                            text = "✓ ${s.dictFlashcardAllDone}",
                            fontSize = 12.5.sp,
                            color = c.ok
                        )
                    }
                    val density = LocalDensity.current.density
                    val rotY by animateFloatAsState(
                        targetValue = if (isFlipped) 180f else 0f,
                        animationSpec = tween(durationMillis = 360),
                        label = "flashcard_flip"
                    )

                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = c.s2,
                        border = BorderStroke(1.dp, c.pillBorder),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 290.dp)
                            .graphicsLayer {
                                rotationY = rotY
                                cameraDistance = 12f * density
                            }
                            .clip(RoundedCornerShape(18.dp))
                            .clickable { isFlipped = !isFlipped }
                    ) {
                        if (rotY <= 90f) {
                            // 卡片正面
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(20.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Text(
                                    text = "${safeCard.lang.uppercase()} · ${safeCard.pos}",
                                    style = DkType.monoMeta.copy(fontSize = 11.5.sp),
                                    color = c.inkMuted
                                )
                                Text(
                                    text = safeCard.lemma,
                                    fontFamily = FontFamily.Serif,
                                    fontSize = 30.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = c.ink,
                                    textAlign = TextAlign.Center
                                )
                                safeCard.ipa?.takeIf { it.isNotBlank() }?.let { ipa ->
                                    Text(ipa, style = DkType.monoMeta.copy(fontSize = 14.sp), color = c.inkSecondary)
                                }
                                if (safeCard.sourceSentence.isNotBlank()) {
                                    val cloze = remember(safeCard.sourceSentence, safeCard.lemma) {
                                        safeCard.sourceSentence.replace(safeCard.lemma, "_____", ignoreCase = true)
                                    }
                                    Text(
                                        text = "“$cloze”",
                                        fontFamily = FontFamily.Serif,
                                        fontSize = 13.5.sp,
                                        fontStyle = FontStyle.Italic,
                                        color = c.inkSecondary,
                                        textAlign = TextAlign.Center
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            audioController.speakWordOrSentence(safeCard.lemma, safeCard.lang, tag = "fc_${safeCard.lemma}")
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent),
                                        modifier = Modifier.heightIn(min = 40.dp)
                                    ) {
                                        Text("🔊 ${s.dictSpeakBtn}", fontSize = 12.5.sp)
                                    }
                                    OutlinedButton(
                                        onClick = { audioController.toggleSlowMode() },
                                        border = BorderStroke(1.dp, if (audioState.slowMode) c.warm else c.pillBorder),
                                        modifier = Modifier.heightIn(min = 40.dp)
                                    ) {
                                        Text(
                                            text = if (audioState.slowMode) s.dictSpeedSlow else s.dictSpeedNormal,
                                            fontSize = 12.sp,
                                            color = if (audioState.slowMode) c.warm else c.inkSecondary
                                        )
                                    }
                                    val af = cardAudioFile
                                    if (af != null && safeCard.sourceStartMs >= 0L) {
                                        OutlinedButton(
                                            onClick = {
                                                audioController.playOriginalSnippet(
                                                    audioFile = af,
                                                    startMs = safeCard.sourceStartMs,
                                                    endMs = safeCard.sourceEndMs,
                                                    tag = "fc_clip_${safeCard.id}"
                                                )
                                            },
                                            border = BorderStroke(1.dp, c.pillBorder),
                                            modifier = Modifier.heightIn(min = 40.dp)
                                        ) {
                                            Text(s.dictOriginalClipBtn, fontSize = 12.sp, color = c.ink)
                                        }
                                    }
                                }
                                Spacer(Modifier.height(4.dp))
                                Text(s.flashcardTapReveal, fontSize = 11.5.sp, color = c.inkMuted)
                            }
                        } else {
                            // 卡片背面（修正 180° 镜像）
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .graphicsLayer { rotationY = 180f }
                                    .padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = safeCard.lemma,
                                        fontFamily = FontFamily.Serif,
                                        fontSize = 22.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = c.ink
                                    )
                                    DanishGenderBadge(safeCard.gender)
                                }
                                if (safeCard.zhSummary.isNotBlank()) {
                                    Text(safeCard.zhSummary, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = c.ink)
                                }
                                if (safeCard.enSummary.isNotBlank()) {
                                    Text(safeCard.enSummary, fontSize = 13.5.sp, color = c.inkSecondary)
                                }
                                if (safeCard.contextTranslation.isNotBlank()) {
                                    Text(
                                        text = "${s.dictContextMeaningTitle}: ${safeCard.contextTranslation}",
                                        fontSize = 13.sp,
                                        color = c.accent
                                    )
                                }
                                if (safeCard.sourceSentence.isNotBlank()) {
                                    Text(
                                        text = "“${safeCard.sourceSentence}”",
                                        fontFamily = FontFamily.Serif,
                                        fontSize = 13.sp,
                                        color = c.inkMuted
                                    )
                                }
                                if (!safeCard.sourceSessionId.isNullOrBlank()) {
                                    Text(
                                        text = s.wordbookJumpSessionBtn,
                                        fontSize = 12.5.sp,
                                        color = c.accent,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .clickable {
                                                onDismiss()
                                                onJumpToSessionReview(safeCard.sourceSessionId!!, safeCard.sourceUtteranceId)
                                            }
                                            .padding(vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }

                    // 三档 SRS 按钮（固定等高，真实调用 WordbookSrsScheduler 计算下一跳复习间隔预览）
                    val againLbl = "${s.flashcardAgainWord} (${WordbookSrsScheduler.previewNextIntervalLabel(safeCard, WordbookReviewGrade.AGAIN)})"
                    val hardLbl = "${s.flashcardHardWord} (${WordbookSrsScheduler.previewNextIntervalLabel(safeCard, WordbookReviewGrade.HARD)})"
                    val goodLbl = "${s.flashcardGoodWord} (${WordbookSrsScheduler.previewNextIntervalLabel(safeCard, WordbookReviewGrade.GOOD)})"
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    wordbookRepository.reviewEntry(safeCard, WordbookReviewGrade.AGAIN)
                                    isFlipped = false
                                    if (deck.size > 1) cardIdx = (cardIdx + 1) % deck.size
                                }
                            },
                            border = BorderStroke(1.dp, c.warm),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(54.dp)
                        ) {
                            SrsGradeButtonLabel(againLbl, c.warm)
                        }
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    wordbookRepository.reviewEntry(safeCard, WordbookReviewGrade.HARD)
                                    isFlipped = false
                                    if (deck.size > 1) cardIdx = (cardIdx + 1) % deck.size
                                }
                            },
                            border = BorderStroke(1.dp, c.pillBorder),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(54.dp)
                        ) {
                            SrsGradeButtonLabel(hardLbl, c.ink)
                        }
                        Button(
                            onClick = {
                                scope.launch {
                                    wordbookRepository.reviewEntry(safeCard, WordbookReviewGrade.GOOD)
                                    isFlipped = false
                                    if (deck.size > 1) cardIdx = (cardIdx + 1) % deck.size
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(54.dp)
                        ) {
                            SrsGradeButtonLabel(goodLbl, c.onAccent)
                        }
                    }
                }
            } else {
                // 生词本列表模式
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val tabs = listOf(
                        WordbookListFilter.DUE to "${s.wordbookFilterDue} (${allEntries.count { it.nextReviewAtMs <= nowMs }})",
                        WordbookListFilter.ALL to s.wordbookFilterAll,
                        WordbookListFilter.DA to s.dictFilterDa,
                        WordbookListFilter.EN to s.dictFilterEn,
                        WordbookListFilter.FROM_SESSION to s.wordbookFilterFromSession
                    )
                    tabs.forEach { (flt, lbl) ->
                        FilterChip(
                            selected = listFilter == flt,
                            onClick = { listFilter = flt },
                            label = { Text(lbl, fontSize = 11.5.sp) }
                        )
                    }
                }

                if (filteredList.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    filteredList.forEach { e ->
                                        val zh = e.contextTranslation.ifBlank {
                                            e.zhSummary.split("；", ";").firstOrNull().orEmpty()
                                        }
                                        if (zh.isNotBlank()) {
                                            wordbookRepository.pushTermToGlossary(e.lemma, zh)
                                        }
                                    }
                                    onNotifyGlossaryUpdated()
                                    statusNotice = "${s.wordbookBatchGlossaryBtn}: ${filteredList.size}"
                                }
                            },
                            border = BorderStroke(1.dp, c.pillBorder),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = 38.dp)
                        ) {
                            Text(s.wordbookBatchGlossaryBtn, fontSize = 12.sp, color = c.ink)
                        }
                        OutlinedButton(
                            onClick = { showExportFormats = !showExportFormats },
                            border = BorderStroke(1.dp, c.pillBorder),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = 38.dp)
                        ) {
                            Text(s.wordbookExportBtn, fontSize = 12.sp, color = c.accent)
                        }
                    }

                    if (showExportFormats) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            WordbookExportFormat.entries.forEach { fmt ->
                                OutlinedButton(
                                    onClick = {
                                        val exportDir = File(context.cacheDir, "exports")
                                        val f = WordbookExporter.exportToFile(exportDir, filteredList, fmt)
                                        statusNotice = s.wordbookExportedFmt.format(fmt.name, f.name)
                                        runCatching {
                                            val uri = FileProvider.getUriForFile(
                                                context,
                                                "${context.packageName}.fileprovider",
                                                f
                                            )
                                            val intent = Intent(Intent.ACTION_SEND).apply {
                                                type = fmt.mimeType
                                                putExtra(Intent.EXTRA_STREAM, uri)
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            context.startActivity(Intent.createChooser(intent, s.wordbookExportBtn))
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text(".${fmt.extension}", style = DkType.monoMeta.copy(fontSize = 12.sp))
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(thickness = 0.5.dp, color = c.divider)

                if (filteredList.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(s.wordbookEmpty, fontSize = 14.sp, color = c.inkMuted)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(filteredList, key = { it.id }) { item ->
                            WordbookRow(
                                item = item,
                                onOpenDetail = {
                                    onDismiss()
                                    onOpenWordDetail(item.lemma)
                                },
                                onSpeak = {
                                    audioController.speakWordOrSentence(item.lemma, item.lang, tag = "wb_${item.id}")
                                },
                                onJumpSession = {
                                    val sid = item.sourceSessionId
                                    if (!sid.isNullOrBlank()) {
                                        onDismiss()
                                        onJumpToSessionReview(sid, item.sourceUtteranceId)
                                    }
                                },
                                onDelete = {
                                    scope.launch { wordbookRepository.deleteWordbookEntry(item.id) }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WordbookRow(
    item: WordbookEntryEntity,
    onOpenDetail: () -> Unit,
    onSpeak: () -> Unit,
    onJumpSession: () -> Unit,
    onDelete: () -> Unit
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = c.s2,
        border = BorderStroke(1.dp, c.divider),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onOpenDetail)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = item.lemma,
                    fontFamily = FontFamily.Serif,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.ink,
                    modifier = Modifier.weight(1f, fill = false)
                )
                DanishGenderBadge(item.gender)
                Text(
                    text = "🔊",
                    fontSize = 14.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onSpeak)
                        .padding(4.dp)
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = s.reviewRenameBtnShort,
                    fontSize = 11.5.sp,
                    color = c.inkMuted,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onDelete)
                        .padding(4.dp)
                )
            }
            if (item.zhSummary.isNotBlank()) {
                Text(item.zhSummary, fontSize = 13.5.sp, color = c.inkSecondary)
            }
            if (item.sourceSentence.isNotBlank()) {
                Text(
                    text = "“${item.sourceSentence}”",
                    fontSize = 12.sp,
                    fontStyle = FontStyle.Italic,
                    color = c.inkMuted
                )
            }
            if (!item.sourceSessionId.isNullOrBlank()) {
                Text(
                    text = s.wordbookJumpSessionBtn,
                    fontSize = 12.sp,
                    color = c.accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onJumpSession)
                        .padding(vertical = 2.dp)
                )
            }
        }
    }
}

@Composable
private fun SrsGradeButtonLabel(fullText: String, color: androidx.compose.ui.graphics.Color) {
    val openIdx = fullText.indexOf('(')
    val main = if (openIdx > 0) fullText.substring(0, openIdx).trim() else fullText
    val sub = if (openIdx > 0) fullText.substring(openIdx).trim() else ""
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = main,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            color = color,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
        if (sub.isNotEmpty()) {
            Text(
                text = sub,
                fontSize = 10.5.sp,
                color = color.copy(alpha = 0.82f),
                maxLines = 1,
                softWrap = false
            )
        }
    }
}
