package com.dkapp.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dkapp.data.db.QuickPhraseEntity
import com.dkapp.mt.SpokenLanguage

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
    val categories = listOf("全部", "日常", "出行", "餐饮", "就医", "会议")
    val filteredPhrases = if (prompt.selectedCategory == "全部") {
        quickPhrases
    } else {
        quickPhrases.filter { it.category == prompt.selectedCategory }
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "说${prompt.targetLang.displayName} · 大字提词",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onToggleFlip180) {
                        Text(if (prompt.isFlipped180) "还原方向" else "180°翻转")
                    }
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(SpokenLanguage.DA to "中文 → 丹麦语", SpokenLanguage.EN to "中文 → 英语").forEach { (lang, label) ->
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
                            prompt.isTranslating && prompt.danishOutput.isBlank() -> "正在高优先级插队生成地道${prompt.targetLang.displayName}..."
                            prompt.danishOutput.isNotBlank() -> prompt.danishOutput
                            else -> "在下方输入中文或点选常用短语"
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

            if (prompt.targetLang == SpokenLanguage.DA && prompt.isTtsAvailable && prompt.danishOutput.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = { onPlayTts(false) },
                        enabled = !prompt.isSynthesizingOrPlaying,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("耳听跟读")
                    }
                    Button(
                        onClick = { onPlayTts(true) },
                        enabled = !prompt.isSynthesizingOrPlaying,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0F766E))
                    ) {
                        Text(if (prompt.isSynthesizingOrPlaying) "朗读中..." else "放给对方听")
                    }
                }
            } else if (prompt.targetLang != SpokenLanguage.DA && prompt.danishOutput.isNotBlank()) {
                Text(
                    text = "提示：离线 Piper 语音合成目前仅内置丹麦语发音库，英语可直接使用上方大字卡展示。",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (prompt.ttsRouteNote.isNotBlank() && prompt.isSynthesizingOrPlaying) {
                Text(
                    text = prompt.ttsRouteNote,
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
                    placeholder = { Text("输入你想说的中文...") },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.weight(1f)
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Button(
                        onClick = onTranslate,
                        enabled = prompt.chineseInput.isNotBlank() && !prompt.isTranslating
                    ) {
                        Text("译${prompt.targetLang.displayName}")
                    }
                    if (prompt.danishOutput.isNotBlank()) {
                        TextButton(onClick = onSaveCustomPhrase) {
                            Text("存为短语", fontSize = 11.sp)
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
                        label = { Text(cat, fontSize = 12.sp) }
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
                                text = "[${phrase.category}] ${phrase.chineseText}",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = phrase.cachedDanishText,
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
}
