package com.dkapp.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dkapp.data.db.QuickPhraseEntity
import com.dkapp.data.repo.QuickPhraseCachePolicy
import com.dkapp.mt.SpokenLanguage
import com.dkapp.ui.DkTheme
import com.dkapp.ui.consumeUpwardSheetOverscroll

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PromptSpeakSheet(
    prompt: PromptSpeakState,
    quickPhrases: List<QuickPhraseEntity>,
    onChineseChange: (String) -> Unit,
    onTargetLangSelected: (SpokenLanguage) -> Unit,
    onTranslate: () -> Unit,
    onToggleFlip180: () -> Unit,
    onCategorySelected: (String) -> Unit,
    onQuickPhraseSelected: (QuickPhraseEntity) -> Unit,
    onSaveCustomPhrase: () -> Unit,
    onPlayTts: (playToOtherPerson: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val s = DkTheme.strings
    val reportTextInputFocus = com.dkapp.ui.LocalTextInputFocusReporter.current
    DisposableEffect(Unit) {
        onDispose { reportTextInputFocus(false) }
    }
    val categories = listOf("全部", "日常", "出行", "餐饮", "就医", "会议")
    val filteredPhrases = if (prompt.selectedCategory == "全部") {
        quickPhrases
    } else {
        quickPhrases.filter { it.category == prompt.selectedCategory }
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = Modifier.statusBarsPadding(),
        contentWindowInsets = { WindowInsets.navigationBars }
    ) {
        PromptSpeakPanelContent(
            prompt = prompt,
            quickPhrases = quickPhrases,
            onChineseChange = onChineseChange,
            onTargetLangSelected = onTargetLangSelected,
            onTranslate = onTranslate,
            onToggleFlip180 = onToggleFlip180,
            onCategorySelected = onCategorySelected,
            onQuickPhraseSelected = onQuickPhraseSelected,
            onSaveCustomPhrase = onSaveCustomPhrase,
            onPlayTts = onPlayTts,
            onDismiss = onDismiss,
            showDismissButton = true,
            modifier = Modifier
                .fillMaxWidth()
                .consumeUpwardSheetOverscroll()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .navigationBarsPadding()
        )
    }
}

@Composable
fun PromptSpeakPanelContent(
    prompt: PromptSpeakState,
    quickPhrases: List<QuickPhraseEntity>,
    onChineseChange: (String) -> Unit,
    onTargetLangSelected: (SpokenLanguage) -> Unit,
    onTranslate: () -> Unit,
    onToggleFlip180: () -> Unit,
    onCategorySelected: (String) -> Unit,
    onQuickPhraseSelected: (QuickPhraseEntity) -> Unit,
    onSaveCustomPhrase: () -> Unit,
    onPlayTts: (playToOtherPerson: Boolean) -> Unit,
    onDismiss: () -> Unit,
    showDismissButton: Boolean = true,
    modifier: Modifier = Modifier
) {
    val s = DkTheme.strings
    val reportTextInputFocus = com.dkapp.ui.LocalTextInputFocusReporter.current
    DisposableEffect(Unit) {
        onDispose { reportTextInputFocus(false) }
    }
    val categories = listOf("全部", "日常", "出行", "餐饮", "就医", "会议")
    val filteredPhrases = if (prompt.selectedCategory == "全部") {
        quickPhrases
    } else {
        quickPhrases.filter { it.category == prompt.selectedCategory }
    }
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = s.promptTitleFmt.format(s.langName(prompt.targetLang.code)),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onToggleFlip180) {
                    Text(if (prompt.isFlipped180) s.promptRestoreFlip else s.promptFlip180)
                }
                if (showDismissButton) {
                    TextButton(onClick = onDismiss) { Text(s.close) }
                }
            }
        }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(SpokenLanguage.DA to s.promptDirZhDa, SpokenLanguage.EN to s.promptDirZhEn).forEach { (lang, label) ->
                    FilterChip(
                        selected = prompt.targetLang == lang,
                        onClick = { onTargetLangSelected(lang) },
                        label = { Text(label, fontSize = 12.sp) }
                    )
                }
            }

            // 超大字号高对比丹麦语展示卡（支持一键 180° 上下翻转递给对方看）
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = Color(0xFF0F172A),
                border = BorderStroke(1.5.dp, Color(0xFF14B8A6).copy(alpha = 0.6f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        rotationZ = if (prompt.isFlipped180) 180f else 0f
                    }
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = when {
                            prompt.isTranslating && prompt.danishOutput.isBlank() -> s.promptGeneratingFmt.format(s.langName(prompt.targetLang.code))
                            prompt.danishOutput.isNotBlank() -> prompt.danishOutput
                            else -> s.promptEmptyHint
                        },
                        fontSize = 24.sp,
                        lineHeight = 32.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    if (prompt.chineseInput.isNotBlank()) {
                        Text(
                            text = prompt.chineseInput,
                            fontSize = 13.sp,
                            color = Color(0xFF94A3B8)
                        )
                    }
                }
            }

            if (canPlayDanishPromptTts(
                    targetLang = prompt.targetLang,
                    outputLang = prompt.outputLang,
                    outputText = prompt.danishOutput,
                    isTranslating = prompt.isTranslating
                ) && prompt.isTtsAvailable
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (prompt.hasEarpiece || prompt.headsetConnected) {
                        OutlinedButton(
                            onClick = { onPlayTts(false) },
                            enabled = !prompt.isSynthesizingOrPlaying,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(s.promptEarPractice)
                        }
                    }
                    Button(
                        onClick = { onPlayTts(true) },
                        enabled = !prompt.isSynthesizingOrPlaying,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0F766E))
                    ) {
                        Text(if (prompt.isSynthesizingOrPlaying) s.promptReading else s.promptPlayToOther)
                    }
                }
            } else if (!prompt.isTranslating && prompt.targetLang != SpokenLanguage.DA && prompt.danishOutput.isNotBlank()) {
                Text(
                    text = s.promptTtsDaOnlyHint,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            val localizedRouteNote = when (prompt.ttsRouteHint) {
                PromptTtsRouteHint.HEADSET -> s.promptTtsRouteHeadset
                PromptTtsRouteHint.EARPIECE -> s.promptTtsRouteEarpiece
                PromptTtsRouteHint.SPEAKER_MUTED -> s.promptTtsRouteSpeakerMuted
                PromptTtsRouteHint.SPEAKER_IDLE -> s.promptTtsRouteSpeakerIdle
                null -> prompt.ttsRouteNote
            }
            if (localizedRouteNote.isNotBlank() && prompt.isSynthesizingOrPlaying) {
                Text(
                    text = localizedRouteNote,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (!prompt.errorMessage.isNullOrBlank()) {
                Text(
                    text = prompt.errorMessage,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.error
                )
            }

            // 中文输入框 + 翻译 + 收藏短语
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = prompt.chineseInput,
                    onValueChange = onChineseChange,
                    placeholder = { Text(s.promptInputPlaceholder) },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier
                        .weight(1f)
                        .onFocusChanged { reportTextInputFocus(it.isFocused) }
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Button(
                        onClick = onTranslate,
                        enabled = prompt.chineseInput.isNotBlank() && !prompt.isTranslating
                    ) {
                        Text(s.promptTranslateBtnFmt.format(s.langShort(prompt.targetLang.code)))
                    }
                    if (canSavePromptPhrase(
                            chineseInput = prompt.chineseInput,
                            outputText = prompt.danishOutput,
                            targetLang = prompt.targetLang,
                            outputLang = prompt.outputLang,
                            isTranslating = prompt.isTranslating
                        )
                    ) {
                        TextButton(onClick = onSaveCustomPhrase) {
                            Text(s.promptSavePhraseBtn, fontSize = 11.sp)
                        }
                    }
                }
            }

            // 离线常用快捷短语库（分类胶囊 + 一键点选）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                categories.forEach { cat ->
                    FilterChip(
                        selected = prompt.selectedCategory == cat,
                        onClick = { onCategorySelected(cat) },
                        label = { Text(s.promptCategoryLabel(cat), fontSize = 12.sp) }
                    )
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 210.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(filteredPhrases, key = { it.id }) { phrase ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onQuickPhraseSelected(phrase) }
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Text(
                                text = "[${s.promptCategoryLabel(phrase.category)}] ${phrase.chineseText}",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            val cachedCode = QuickPhraseCachePolicy.resolveCachedLanguageCode(phrase)
                            val cachedPreview = when {
                                cachedCode == null -> "[?] ${phrase.cachedDanishText}"
                                cachedCode != prompt.targetLang.code -> "[${cachedCode.uppercase()}] ${phrase.cachedDanishText}"
                                else -> phrase.cachedDanishText
                            }
                            Text(
                                text = cachedPreview,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
    }
}
