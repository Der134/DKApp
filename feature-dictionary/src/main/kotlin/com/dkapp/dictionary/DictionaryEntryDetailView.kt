package com.dkapp.dictionary

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dkapp.data.repo.SessionRepository
import com.dkapp.ui.DkTheme
import com.dkapp.ui.DkType
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DanishGenderBadge(gender: String?, modifier: Modifier = Modifier) {
    val g = gender?.trim().orEmpty()
    if (g.isEmpty()) return
    val c = DkTheme.colors
    // 严格遵守视觉规范：en 共性 -> 冷钛青 c.accent；et 中性 -> 暖琥珀 c.warm；双性 -> inkSecondary
    val badgeColor = when {
        g == "en" -> c.accent
        g == "et" -> c.warm
        else -> c.inkSecondary
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = badgeColor.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.45f)),
        modifier = modifier
    ) {
        Text(
            text = g,
            style = DkType.monoMeta.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
            color = badgeColor,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DictionaryEntryDetailView(
    entry: LexiconEntry,
    lookupContext: LookupContext,
    compoundAnalysis: CompoundAnalysis?,
    wordbookRepository: WordbookRepository,
    audioController: DictionaryAudioController,
    aiHelper: DictionaryAiHelper,
    sessionRepository: SessionRepository? = null,
    siblingEntries: List<LexiconEntry> = emptyList(),
    onSelectSiblingEntry: ((LexiconEntry) -> Unit)? = null,
    onJumpToWord: (String) -> Unit,
    onNotifyGlossaryUpdated: () -> Unit,
    compactHeader: Boolean = false
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val scope = rememberCoroutineScope()
    val audioState by audioController.uiState.collectAsState()

    var isSaved by remember(entry.id, entry.lemma) { mutableStateOf(false) }
    var contextTranslation by remember(entry.id, lookupContext.sourceSentence) { mutableStateOf("") }
    var isTranslatingContext by remember { mutableStateOf(false) }
    var sessionAudioFile by remember(lookupContext.sourceSessionId) { mutableStateOf<File?>(null) }

    val exampleTranslations = remember(entry.id, entry.lemma) { mutableStateMapOf<String, String>() }
    var translatingExampleKey by remember { mutableStateOf<String?>(null) }
    var inflExpanded by remember(entry.id) { mutableStateOf(entry.inflections.size <= 6) }
    var showGlossaryDialog by remember { mutableStateOf(false) }
    var glossaryStatusBanner by remember(entry.id) { mutableStateOf<String?>(null) }
    var lastSpokenSourceText by remember { mutableStateOf<String?>(null) }
    var lastSpokenIsClip by remember { mutableStateOf(false) }

    LaunchedEffect(entry.id, entry.lemma, lookupContext.sourceSessionId) {
        val saved = wordbookRepository.findSavedEntry(entry.lang, entry.lemma)
        isSaved = (saved != null)
        if (saved != null) {
            if (saved.contextTranslation.isNotBlank() && contextTranslation.isBlank()) {
                contextTranslation = saved.contextTranslation
            }
            runCatching {
                val obj = JSONObject(saved.exampleTranslationsJson)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optString(k)
                    if (v.isNotBlank()) exampleTranslations[k] = v
                }
            }
        }
        val sid = lookupContext.sourceSessionId
        if (!sid.isNullOrBlank() && sessionRepository != null && lookupContext.sourceStartMs >= 0L) {
            val sess = sessionRepository.getSession(sid)
            val path = sess?.audioPath
            sessionAudioFile = if (!path.isNullOrBlank()) File(path).takeIf { it.exists() && it.length() > 0L } else null
        } else {
            sessionAudioFile = null
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. 屈折变位命中横幅
        if (!entry.matchedInflectionForm.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = c.accent.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, c.accent.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = s.dictInflectionBannerFmt.format(
                        entry.matchedInflectionForm,
                        entry.lemma,
                        entry.matchedInflectionTag?.ifBlank { "-" } ?: "-"
                    ),
                    fontSize = 12.5.sp,
                    color = c.accent,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }

        // 1.5 同形异词性独立主词条快捷切换胶囊（如 møde 名词 et <-> 动词 at）
        if (siblingEntries.size > 1 && onSelectSiblingEntry != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = s.dictPosSwitchPrefix,
                    style = DkType.monoMeta.copy(fontSize = 11.sp),
                    color = c.inkMuted
                )
                siblingEntries.forEach { sib ->
                    val selected = (sib.id == entry.id)
                    val marker = when {
                        sib.lang.equals("da", ignoreCase = true) && sib.pos.equals("verb", ignoreCase = true) -> "at"
                        !sib.gender.isNullOrBlank() -> sib.gender.orEmpty()
                        else -> null
                    }
                    val pillText = if (!marker.isNullOrBlank()) {
                        "${s.posShortLabel(sib.pos)} · $marker"
                    } else {
                        s.posShortLabel(sib.pos)
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (selected) c.accent.copy(alpha = 0.18f) else c.s2,
                        border = BorderStroke(1.dp, if (selected) c.accent else c.pillBorder),
                        modifier = Modifier
                            .heightIn(min = 36.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .clickable { if (!selected) onSelectSiblingEntry(sib) }
                    ) {
                        Text(
                            text = pillText,
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) c.ink else c.inkSecondary,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                        )
                    }
                }
            }
        }

        // 2. 词头英雄区
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = entry.lemma,
                    fontFamily = FontFamily.Serif,
                    fontSize = if (compactHeader) 24.sp else 28.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.ink,
                    modifier = Modifier.weight(1f, fill = false)
                )
                DanishGenderBadge(entry.gender)
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = c.pillBg,
                    border = BorderStroke(1.dp, c.pillBorder)
                ) {
                    Text(
                        text = "${entry.lang.uppercase()} · ${entry.pos}",
                        style = DkType.monoMeta.copy(fontSize = 11.sp),
                        color = c.inkSecondary,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
            }

            if (!entry.ipa.isNullOrBlank() || entry.tags.isNotBlank()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    entry.ipa?.takeIf { it.isNotBlank() }?.let { ipaStr ->
                        Text(
                            text = ipaStr,
                            style = DkType.monoMeta.copy(fontSize = 13.sp),
                            color = c.inkSecondary
                        )
                    }
                    if (entry.tags.isNotBlank()) {
                        Text(
                            text = entry.tags,
                            style = DkType.monoMeta.copy(fontSize = 11.sp),
                            color = c.inkMuted
                        )
                    }
                }
            }
        }

        // 3. 动作控制胶囊行（发音 + 1.0x/0.72x + UK/US + 原声切片 + 收藏 + 入术语表）
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val isSpeakingHead = audioState.isSpeaking && audioState.activeTag == "head_${entry.lemma}"
            Button(
                onClick = {
                    if (isSpeakingHead) {
                        audioController.stopAll()
                    } else {
                        lastSpokenSourceText = entry.lemma
                        lastSpokenIsClip = false
                        audioController.speakWordOrSentence(
                            text = entry.lemma,
                            lang = entry.lang,
                            tag = "head_${entry.lemma}"
                        )
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isSpeakingHead) c.warm else c.accent,
                    contentColor = c.onAccent
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.heightIn(min = 40.dp)
            ) {
                Text(
                    text = if (isSpeakingHead) "■ ${s.dictSpeakBtn}" else "🔊 ${s.dictSpeakBtn}",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            OutlinedButton(
                onClick = { audioController.toggleSlowMode() },
                border = BorderStroke(1.dp, if (audioState.slowMode) c.warm else c.pillBorder),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.heightIn(min = 40.dp)
            ) {
                Text(
                    text = if (audioState.slowMode) s.dictSpeedSlow else s.dictSpeedNormal,
                    style = DkType.monoMeta.copy(fontSize = 12.sp),
                    color = if (audioState.slowMode) c.warm else c.inkSecondary
                )
            }

            if (entry.lang.equals("en", ignoreCase = true)) {
                OutlinedButton(
                    onClick = { audioController.toggleEnglishAccent() },
                    border = BorderStroke(1.dp, c.pillBorder),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.heightIn(min = 40.dp)
                ) {
                    Text(
                        text = audioState.englishAccent.name,
                        style = DkType.monoMeta.copy(fontSize = 12.sp),
                        color = c.ink
                    )
                }
            }

            val audioF = sessionAudioFile
            if (audioF != null && lookupContext.sourceStartMs >= 0L) {
                val isPlayingClip = audioState.isSpeaking && audioState.activeTag == "clip_${lookupContext.sourceUtteranceId}"
                OutlinedButton(
                    onClick = {
                        if (isPlayingClip) {
                            audioController.stopAll()
                        } else {
                            lastSpokenSourceText = null
                            lastSpokenIsClip = true
                            audioController.playOriginalSnippet(
                                audioFile = audioF,
                                startMs = lookupContext.sourceStartMs,
                                endMs = lookupContext.sourceEndMs,
                                tag = "clip_${lookupContext.sourceUtteranceId}"
                            )
                        }
                    },
                    border = BorderStroke(1.dp, if (isPlayingClip) c.accent else c.pillBorder),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.heightIn(min = 40.dp)
                ) {
                    Text(
                        text = if (isPlayingClip) "■ ${s.dictOriginalClipBtn}" else s.dictOriginalClipBtn,
                        fontSize = 12.sp,
                        color = if (isPlayingClip) c.accent else c.ink
                    )
                }
            }

            OutlinedButton(
                onClick = {
                    scope.launch {
                        isSaved = wordbookRepository.toggleSaveEntry(entry, lookupContext, contextTranslation)
                    }
                },
                border = BorderStroke(1.dp, if (isSaved) c.warm else c.pillBorder),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.heightIn(min = 40.dp)
            ) {
                Text(
                    text = if (isSaved) "★ ${s.dictSavedWord}" else "☆ ${s.dictSaveWord}",
                    fontSize = 12.sp,
                    color = if (isSaved) c.warm else c.ink
                )
            }

            OutlinedButton(
                onClick = { showGlossaryDialog = true },
                border = BorderStroke(1.dp, c.pillBorder),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.heightIn(min = 40.dp)
            ) {
                Text(
                    text = "📌 ${s.dictAddGlossaryBtn}",
                    fontSize = 12.sp,
                    color = c.ink
                )
            }
        }

        // 静音防社死听筒提示条 + 外放覆盖按钮
        AnimatedVisibility(visible = audioState.showEarpiecePrivacyNotice) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = c.s2,
                border = BorderStroke(1.dp, c.pillBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = s.dictEarpieceNotice,
                        fontSize = 12.sp,
                        color = c.inkSecondary,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = {
                            val af = sessionAudioFile
                            if (lastSpokenIsClip && af != null && lookupContext.sourceStartMs >= 0L) {
                                audioController.playOriginalSnippet(
                                    audioFile = af,
                                    startMs = lookupContext.sourceStartMs,
                                    endMs = lookupContext.sourceEndMs,
                                    tag = "clip_${lookupContext.sourceUtteranceId}",
                                    forceSpeaker = true
                                )
                            } else {
                                audioController.speakWordOrSentence(
                                    text = lastSpokenSourceText ?: entry.lemma,
                                    lang = entry.lang,
                                    tag = "head_${entry.lemma}",
                                    forceSpeaker = true
                                )
                            }
                        },
                        modifier = Modifier.heightIn(min = 36.dp)
                    ) {
                        Text(s.dictSwitchSpeakerBtn, fontSize = 12.sp, color = c.warm)
                    }
                }
            }
        }

        audioState.noticeMessage?.let { note ->
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = c.warm.copy(alpha = 0.14f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(note, fontSize = 12.sp, color = c.warm, modifier = Modifier.weight(1f))
                    TextButton(onClick = { audioController.clearNotice() }) {
                        Text(s.close, fontSize = 11.5.sp, color = c.ink)
                    }
                }
            }
        }

        glossaryStatusBanner?.let { banner ->
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = c.ok.copy(alpha = 0.14f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = banner,
                    fontSize = 12.sp,
                    color = c.ok,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                )
            }
        }

        // 4. 语境解词（来自字幕或拍图上下文时展示）
        if (lookupContext.sourceSentence.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = c.s2,
                border = BorderStroke(1.dp, c.pillBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = s.dictContextMeaningTitle,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.accent
                    )
                    Text(
                        text = "“${lookupContext.sourceSentence}”",
                        fontFamily = if (entry.lang == "da" || entry.lang == "en") FontFamily.Serif else FontFamily.SansSerif,
                        fontSize = 13.sp,
                        fontStyle = FontStyle.Italic,
                        color = c.inkSecondary
                    )
                    if (contextTranslation.isNotBlank()) {
                        Text(
                            text = contextTranslation,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = c.ink
                        )
                    } else {
                        OutlinedButton(
                            onClick = {
                                if (!isTranslatingContext) {
                                    isTranslatingContext = true
                                    scope.launch {
                                        runCatching {
                                            aiHelper.translateWordInContextToZh(entry.lemma, lookupContext.sourceSentence)
                                        }.onSuccess { res ->
                                            contextTranslation = res
                                            wordbookRepository.cacheContextTranslation(entry.lang, entry.lemma, res)
                                        }.onFailure { err ->
                                            contextTranslation = err.message ?: "Translation failed"
                                        }
                                        isTranslatingContext = false
                                    }
                                }
                            },
                            enabled = !isTranslatingContext,
                            modifier = Modifier.heightIn(min = 38.dp)
                        ) {
                            if (isTranslatingContext) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 1.5.dp)
                                Spacer(Modifier.size(6.dp))
                                Text(s.dictTranslatingZh, fontSize = 12.sp)
                            } else {
                                Text(s.dictContextTranslateBtn, fontSize = 12.sp, color = c.accent)
                            }
                        }
                    }
                }
            }
        }

        // 5. 复合词拆解与高频词缀辅助
        if (compoundAnalysis != null && (compoundAnalysis.segments.isNotEmpty() || compoundAnalysis.affixes.isNotEmpty())) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = c.s1,
                border = BorderStroke(1.dp, c.pillBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (compoundAnalysis.segments.isNotEmpty()) {
                        Text(s.dictCompoundTitle, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.accent)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            compoundAnalysis.segments.forEach { seg ->
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (seg.isConnector) c.warm.copy(alpha = 0.14f) else c.s2,
                                    border = BorderStroke(1.dp, c.pillBorder),
                                    modifier = if (!seg.isConnector) {
                                        Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable { onJumpToWord(seg.text) }
                                    } else Modifier
                                ) {
                                    Text(
                                        text = if (seg.isConnector) "+${seg.text}+" else "${seg.text} (${seg.entry?.zhSummary?.substringBefore("；").orEmpty()})",
                                        fontSize = 12.sp,
                                        color = if (seg.isConnector) c.warm else c.ink,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }
                    }
                    if (compoundAnalysis.affixes.isNotEmpty()) {
                        Text(s.dictAffixTitle, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.inkSecondary)
                        compoundAnalysis.affixes.forEach { af ->
                            Text(
                                text = "• ${af.affix} — ${if (s.isEnglish) af.roleEn else af.roleZh}",
                                fontSize = 12.sp,
                                color = c.inkMuted
                            )
                        }
                    }
                }
            }
        }

        // 6. 可折叠 COR / Kaikki 完整词形变位矩阵
        if (entry.inflections.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = c.s1,
                border = BorderStroke(1.dp, c.pillBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 36.dp)
                            .clickable { inflExpanded = !inflExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "${s.dictInflectionTableTitle} (${entry.inflections.size})",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = c.inkSecondary
                        )
                        Text(
                            text = if (inflExpanded) "▾" else "▸",
                            fontSize = 12.sp,
                            color = c.inkMuted
                        )
                    }
                    AnimatedVisibility(visible = inflExpanded) {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            entry.inflections.forEach { fm ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = fm.form,
                                        fontFamily = FontFamily.Serif,
                                        fontSize = 14.sp,
                                        color = c.ink,
                                        modifier = Modifier.weight(0.46f)
                                    )
                                    Text(
                                        text = fm.tag.ifBlank { "-" },
                                        style = DkType.monoMeta.copy(fontSize = 11.sp),
                                        color = c.inkMuted,
                                        modifier = Modifier.weight(0.54f)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 7. 完整双语义项与原版例句
        Text(
            text = s.dictSensesTitle,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            color = c.inkSecondary
        )
        val displaySenses = if (entry.senses.isNotEmpty()) {
            entry.senses
        } else {
            listOf(LexiconSense(entry.pos, entry.zhSummary, entry.enSummary))
        }
        displaySenses.forEachIndexed { idx, sense ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                val cachedGlossTr = exampleTranslations["__sense_$idx"]
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Text(
                        text = "${idx + 1}.",
                        style = DkType.monoMeta.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                        color = c.accent
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        val zhText = sense.zh.ifBlank { cachedGlossTr.orEmpty() }
                        if (zhText.isNotBlank()) {
                            Text(
                                text = zhText,
                                fontSize = 15.sp,
                                lineHeight = 22.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.ink
                            )
                        }
                        if (sense.en.isNotBlank()) {
                            Text(
                                text = sense.en,
                                fontSize = 13.5.sp,
                                lineHeight = 20.sp,
                                color = c.inkSecondary
                            )
                        }
                        if (zhText.isBlank() && sense.en.isNotBlank()) {
                            val key = "__sense_$idx"
                            val busy = (translatingExampleKey == key)
                            Text(
                                text = if (busy) s.dictTranslatingZh else s.dictTranslateToZh,
                                fontSize = 12.sp,
                                color = c.accent,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable(enabled = !busy) {
                                        translatingExampleKey = key
                                        scope.launch {
                                            runCatching { aiHelper.translateExampleOrGlossToZh(sense.en) }
                                                .onSuccess { tr -> exampleTranslations[key] = tr }
                                            translatingExampleKey = null
                                        }
                                    }
                                    .padding(vertical = 2.dp)
                            )
                        }
                    }
                }

                // 例句流
                sense.examples.forEach { ex ->
                    val cachedExTr = exampleTranslations[ex.src]
                    val finalExTr = ex.tr.ifBlank { cachedExTr.orEmpty() }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = c.s1,
                        border = BorderStroke(1.dp, c.divider),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 18.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = ex.src,
                                    fontFamily = FontFamily.Serif,
                                    fontSize = 13.5.sp,
                                    lineHeight = 19.sp,
                                    color = c.ink,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = "🔊",
                                    fontSize = 14.sp,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable {
                                            lastSpokenSourceText = ex.src
                                            lastSpokenIsClip = false
                                            audioController.speakWordOrSentence(ex.src, entry.lang, tag = "ex_${ex.src.hashCode()}")
                                        }
                                        .padding(4.dp)
                                )
                            }
                            if (finalExTr.isNotBlank()) {
                                Text(
                                    text = finalExTr,
                                    fontSize = 12.5.sp,
                                    lineHeight = 18.sp,
                                    color = c.inkSecondary
                                )
                            } else {
                                val busy = (translatingExampleKey == ex.src)
                                Text(
                                    text = if (busy) s.dictTranslatingZh else s.dictTranslateToZh,
                                    fontSize = 12.sp,
                                    color = c.accent,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable(enabled = !busy) {
                                            translatingExampleKey = ex.src
                                            scope.launch {
                                                runCatching { aiHelper.translateExampleOrGlossToZh(ex.src) }
                                                    .onSuccess { tr ->
                                                        exampleTranslations[ex.src] = tr
                                                        wordbookRepository.cacheExampleTranslation(entry.lang, entry.lemma, ex.src, tr)
                                                    }
                                                translatingExampleKey = null
                                            }
                                        }
                                        .padding(vertical = 2.dp)
                                )
                            }
                        }
                    }
                }
                if (idx < displaySenses.lastIndex) {
                    HorizontalDivider(thickness = 0.5.dp, color = c.divider)
                }
            }
        }

        // 8. 词源与关联派生词
        if (!entry.etymology.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = c.s1,
                border = BorderStroke(1.dp, c.divider),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(s.dictEtymologyTitle, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.inkSecondary)
                    Text(entry.etymology!!, fontSize = 12.5.sp, lineHeight = 18.sp, color = c.inkMuted)
                }
            }
        }

        if (entry.related.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(s.dictRelatedTitle, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.inkSecondary)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    entry.related.forEach { rel ->
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = c.pillBg,
                            border = BorderStroke(1.dp, c.pillBorder),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable { onJumpToWord(rel) }
                        ) {
                            Text(
                                text = rel,
                                fontFamily = FontFamily.Serif,
                                fontSize = 12.5.sp,
                                color = c.ink,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    if (showGlossaryDialog) {
        var targetZh by remember(entry.lemma) {
            mutableStateOf(entry.zhSummary.split("；", ";", "，").firstOrNull()?.trim().orEmpty())
        }
        AlertDialog(
            onDismissRequest = { showGlossaryDialog = false },
            title = { Text(s.dictGlossaryDialogTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(entry.lemma, fontFamily = FontFamily.Serif, fontSize = 18.sp, fontWeight = FontWeight.Medium)
                    OutlinedTextField(
                        value = targetZh,
                        onValueChange = { targetZh = it },
                        label = { Text(s.dictGlossaryTargetLabel) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val finalZh = targetZh.trim()
                        if (finalZh.isNotEmpty()) {
                            scope.launch {
                                wordbookRepository.pushTermToGlossary(entry.lemma, finalZh)
                                onNotifyGlossaryUpdated()
                                glossaryStatusBanner = s.dictGlossaryAddedFmt.format(entry.lemma, finalZh)
                            }
                            showGlossaryDialog = false
                        }
                    }
                ) {
                    Text(s.dictGlossaryConfirm)
                }
            },
            dismissButton = {
                TextButton(onClick = { showGlossaryDialog = false }) { Text(s.cancel) }
            }
        )
    }
}
