package com.dkapp.dictionary

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dkapp.data.repo.SessionRepository
import com.dkapp.mt.HyMt3PromptBuilder
import com.dkapp.ui.DkTheme
import com.dkapp.ui.consumeUpwardSheetOverscroll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object ProperNounUiPolicy {
    fun shouldPinAboveCommonEntry(rawQuery: String): Boolean {
        val trimmed = rawQuery.trim()
        val firstLetter = trimmed.firstOrNull { it.isLetter() } ?: return false
        if (firstLetter.isUpperCase()) return true
        val letters = trimmed.filter { it.isLetter() }
        return letters.isNotEmpty() && letters.all { it.isUpperCase() }
    }

    fun formatLicenseBadge(sourceLicense: String): String =
        sourceLicense.trim().ifEmpty { "CC0" }
}

/**
 * 半屏 Spotlight / 字幕点词 / OCR 点词 / 系统全局划词共享的轻量速查弹窗：
 * - 自动运行 [PhraseSnapper] 提供 `[短语: ...] / [单词]` 一键切换胶囊；
 * - 从中文译文点入时展示中文切词调节胶囊并触发 `zh_tokens` 双向反查；
 * - 支持原地点击关联/复合词根压栈浏览及一键「完整词条 →」切入完整词典工作台。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DictionaryQuickLookupSheet(
    initialQuery: String,
    initialContext: LookupContext = LookupContext(),
    isCjkTap: Boolean = false,
    lexiconEngine: SqliteLexiconEngine,
    wordbookRepository: WordbookRepository,
    audioController: DictionaryAudioController,
    aiHelper: DictionaryAiHelper,
    sessionRepository: SessionRepository? = null,
    properNounSidecar: DanishProperNounSidecar? = null,
    onExpandToFullDict: (String) -> Unit,
    onNotifyGlossaryUpdated: () -> Unit,
    onDismiss: () -> Unit
) {
    val c = DkTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = Modifier.statusBarsPadding(),
        containerColor = c.s1,
        contentWindowInsets = { WindowInsets.navigationBars }
    ) {
        DictionaryQuickLookupContent(
            initialQuery = initialQuery,
            initialContext = initialContext,
            isCjkTap = isCjkTap,
            lexiconEngine = lexiconEngine,
            wordbookRepository = wordbookRepository,
            audioController = audioController,
            aiHelper = aiHelper,
            sessionRepository = sessionRepository,
            properNounSidecar = properNounSidecar,
            onExpandToFullDict = onExpandToFullDict,
            onNotifyGlossaryUpdated = onNotifyGlossaryUpdated,
            onDismiss = onDismiss,
            embeddedInSidePane = false,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 640.dp)
                .consumeUpwardSheetOverscroll()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 6.dp)
                .navigationBarsPadding()
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DictionaryQuickLookupContent(
    initialQuery: String,
    initialContext: LookupContext = LookupContext(),
    isCjkTap: Boolean = false,
    lexiconEngine: SqliteLexiconEngine,
    wordbookRepository: WordbookRepository,
    audioController: DictionaryAudioController,
    aiHelper: DictionaryAiHelper,
    sessionRepository: SessionRepository? = null,
    properNounSidecar: DanishProperNounSidecar? = null,
    onExpandToFullDict: (String) -> Unit,
    onNotifyGlossaryUpdated: () -> Unit,
    onDismiss: () -> Unit,
    embeddedInSidePane: Boolean = false,
    requestFocusSignal: Int = 0,
    modifier: Modifier = Modifier
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val reportTextInputFocus = com.dkapp.ui.LocalTextInputFocusReporter.current

    DisposableEffect(Unit) {
        onDispose { reportTextInputFocus(false) }
    }

    var searchQuery by remember(initialQuery) { mutableStateOf(initialQuery.trim()) }
    var outcome by remember { mutableStateOf<LexiconSearchOutcome?>(null) }
    var selectedEntry by remember { mutableStateOf<LexiconEntry?>(null) }
    var properNounMatches by remember { mutableStateOf<List<ProperNounMatch>>(emptyList()) }
    var phraseCandidates by remember { mutableStateOf<List<PhraseCandidate>>(emptyList()) }
    val cjkCandidates = remember(initialQuery, initialContext.lineTokens, isCjkTap) {
        if (isCjkTap) initialContext.lineTokens else emptyList()
    }
    var aiFallbackTranslation by remember { mutableStateOf("") }
    var isAiTranslating by remember { mutableStateOf(false) }

    val historyStack = remember { mutableStateListOf<String>() }

    LaunchedEffect(requestFocusSignal) {
        if (requestFocusSignal > 0) {
            runCatching { focusRequester.requestFocus() }
        }
    }

    suspend fun runLookup(q: String) {
        val clean = q.trim()
        aiFallbackTranslation = ""
        if (clean.isEmpty()) {
            outcome = null
            selectedEntry = null
            properNounMatches = emptyList()
            return
        }
        val (res, pnHits) = coroutineScope {
            val lexJob = async { lexiconEngine.search(clean, DictLangFilter.ALL, limit = 16) }
            val pnJob = async(Dispatchers.IO) {
                properNounSidecar?.lookupForUiSync(clean).orEmpty()
            }
            lexJob.await() to pnJob.await()
        }
        outcome = res
        selectedEntry = res.results.firstOrNull()
        properNounMatches = pnHits
        res.results.firstOrNull()?.let { wordbookRepository.addSearchHistory(it) }
    }

    LaunchedEffect(initialQuery, initialContext.tokenIndex) {
        val cleanInit = initialQuery.trim()
        if (cleanInit.isNotEmpty() && !isCjkTap && initialContext.lineTokens.isNotEmpty() && initialContext.tokenIndex >= 0) {
            val detected = withContext(Dispatchers.IO) {
                lexiconEngine.detectPhraseCandidatesSync(cleanInit, initialContext)
            }
            phraseCandidates = detected
            val firstChoice = detected.firstOrNull { it.isPhrase && it.hitEntry != null }?.text ?: cleanInit
            searchQuery = firstChoice
            runLookup(firstChoice)
        } else {
            phraseCandidates = emptyList()
            if (cleanInit.isNotEmpty()) {
                runLookup(cleanInit)
            }
        }
    }

        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // 顶部：标题/返回栈 + 完整词条入口
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (historyStack.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                val prev = historyStack.removeAt(historyStack.lastIndex)
                                searchQuery = prev
                                scope.launch { runLookup(prev) }
                            }
                        ) {
                            Text(s.back, fontSize = 12.5.sp, color = c.accent)
                        }
                    } else {
                        Text(
                            text = s.processTextTitle,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = c.inkSecondary
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (searchQuery.isNotBlank()) {
                        TextButton(onClick = { onExpandToFullDict(searchQuery) }) {
                            Text(s.dictFullEntryBtn, fontSize = 12.5.sp, color = c.accent)
                        }
                    }
                    if (!embeddedInSidePane) {
                        TextButton(onClick = onDismiss) {
                            Text(s.close, fontSize = 12.5.sp, color = c.inkMuted)
                        }
                    }
                }
            }

            // 搜索输入框
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { next ->
                    searchQuery = next
                    scope.launch { runLookup(next) }
                },
                placeholder = { Text(s.dictSearchPlaceholder, fontSize = 13.sp) },
                singleLine = true,
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        Text(
                            text = "✕",
                            color = c.inkMuted,
                            modifier = Modifier
                                .clickable {
                                    searchQuery = ""
                                    outcome = null
                                    selectedEntry = null
                                }
                                .padding(horizontal = 10.dp)
                        )
                    }
                },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .onFocusChanged { reportTextInputFocus(it.isFocused) }
            )

            // 短语 vs 单词切换胶囊（如 [i stedet for] / [stedet]）
            if (phraseCandidates.size > 1) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    phraseCandidates.forEach { cand ->
                        val active = searchQuery.equals(cand.text, ignoreCase = true)
                        FilterChip(
                            selected = active,
                            onClick = {
                                searchQuery = cand.text
                                scope.launch { runLookup(cand.text) }
                            },
                            label = {
                                Text(
                                    text = if (cand.isPhrase) "${s.dictPhrasePillPrefix}${cand.text}" else cand.text,
                                    fontSize = 12.sp
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = c.accent.copy(alpha = 0.16f),
                                selectedLabelColor = c.accent
                            )
                        )
                    }
                }
            }

            // 中文译文点入调节切词胶囊
            if (cjkCandidates.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(s.dictCjkSpanHint, fontSize = 11.5.sp, color = c.inkMuted)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        cjkCandidates.forEach { seg ->
                            val active = searchQuery == seg
                            FilterChip(
                                selected = active,
                                onClick = {
                                    searchQuery = seg
                                    scope.launch { runLookup(seg) }
                                },
                                label = { Text(seg, fontSize = 12.sp) }
                            )
                        }
                    }
                }
            }

            // 多个候选词条速选条
            val hits = outcome?.results.orEmpty()
            if (hits.size > 1) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    hits.take(6).forEach { cand ->
                        val active = (selectedEntry?.id == cand.id)
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (active) c.accent.copy(alpha = 0.16f) else c.s2,
                            border = BorderStroke(1.dp, if (active) c.accent else c.pillBorder),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable { selectedEntry = cand }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = cand.lemma,
                                    fontFamily = FontFamily.Serif,
                                    fontSize = 12.5.sp,
                                    color = if (active) c.accent else c.ink
                                )
                                cand.gender?.let { g ->
                                    Text(
                                        text = g,
                                        fontSize = 10.5.sp,
                                        color = if (g == "en") c.accent else c.warm
                                    )
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(thickness = 0.5.dp, color = c.divider)

            val activeEntry = selectedEntry
            val pinProperNounTop = ProperNounUiPolicy.shouldPinAboveCommonEntry(searchQuery)
            if (properNounMatches.isNotEmpty() && (activeEntry == null || pinProperNounTop)) {
                ProperNounBadgeSection(matches = properNounMatches)
            }
            if (activeEntry != null) {
                var siblingEntries by remember(activeEntry.id) { mutableStateOf<List<LexiconEntry>>(emptyList()) }
                LaunchedEffect(activeEntry.id) {
                    siblingEntries = lexiconEngine.findHomographEntries(activeEntry.lang, activeEntry.lemma)
                }
                DictionaryEntryDetailView(
                    entry = activeEntry,
                    lookupContext = initialContext,
                    compoundAnalysis = outcome?.compoundAnalysis,
                    wordbookRepository = wordbookRepository,
                    audioController = audioController,
                    aiHelper = aiHelper,
                    sessionRepository = sessionRepository,
                    siblingEntries = siblingEntries,
                    onSelectSiblingEntry = { sib -> selectedEntry = sib },
                    onJumpToWord = { target ->
                        historyStack += searchQuery
                        searchQuery = target
                        scope.launch { runLookup(target) }
                    },
                    onNotifyGlossaryUpdated = onNotifyGlossaryUpdated,
                    compactHeader = true
                )
                if (properNounMatches.isNotEmpty() && !pinProperNounTop) {
                    ProperNounBadgeSection(matches = properNounMatches)
                }
            } else if (outcome?.compoundAnalysis != null) {
                val comp = outcome!!.compoundAnalysis!!
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = c.s2,
                    border = BorderStroke(1.dp, c.pillBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(s.dictCompoundTitle, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = c.accent)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            comp.segments.forEach { seg ->
                                OutlinedButton(
                                    enabled = !seg.isConnector,
                                    onClick = {
                                        historyStack += searchQuery
                                        searchQuery = seg.text
                                        scope.launch { runLookup(seg.text) }
                                    }
                                ) {
                                    Text(if (seg.isConnector) "+${seg.text}+" else "${seg.text} · ${seg.entry?.zhSummary?.substringBefore("；").orEmpty()}")
                                }
                            }
                        }
                    }
                }
            } else if (searchQuery.isNotBlank() && properNounMatches.isEmpty()) {
                // Hy-MT3 整词/整句离线兜底翻译
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = c.s2,
                    border = BorderStroke(1.dp, c.pillBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(s.dictNoResultHint, fontSize = 13.sp, color = c.inkSecondary)
                        if (aiFallbackTranslation.isNotBlank()) {
                            Text(
                                text = aiFallbackTranslation,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.ink
                            )
                        }
                        Button(
                            enabled = !isAiTranslating,
                            onClick = {
                                isAiTranslating = true
                                aiFallbackTranslation = ""
                                val target = if (LexiconQueryNormalizer.containsCjk(searchQuery)) {
                                    HyMt3PromptBuilder.TARGET_DANISH
                                } else {
                                    HyMt3PromptBuilder.TARGET_CHINESE
                                }
                                scope.launch {
                                    aiHelper.streamSentenceTranslation(searchQuery, target)
                                        .catch { err -> aiFallbackTranslation = err.message ?: "Error" }
                                        .collect { piece -> aiFallbackTranslation = piece }
                                    isAiTranslating = false
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent),
                            modifier = Modifier.heightIn(min = 42.dp)
                        ) {
                            if (isAiTranslating) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 1.5.dp, color = c.onAccent)
                                Spacer(Modifier.size(8.dp))
                                Text(s.dictTranslatingZh, fontSize = 12.5.sp)
                            } else {
                                Text(s.dictFallbackMtBtn, fontSize = 12.5.sp)
                            }
                        }
                    }
                }
            }
        }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProperNounBadgeSection(matches: List<ProperNounMatch>) {
    val c = DkTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        matches.forEach { m ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = c.accent.copy(alpha = 0.08f),
                border = BorderStroke(1.dp, c.accent.copy(alpha = 0.28f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = m.displayName,
                            fontFamily = FontFamily.Serif,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = c.ink
                        )
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = c.accent.copy(alpha = 0.16f)
                        ) {
                            Text(
                                text = m.categoryZh,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.accent,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = c.s2,
                            border = BorderStroke(0.5.dp, c.pillBorder)
                        ) {
                            Text(
                                text = ProperNounUiPolicy.formatLicenseBadge(m.sourceLicense),
                                fontSize = 10.5.sp,
                                color = c.inkMuted,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                        if (m.matchedGenitiveFallback) {
                            Text(
                                text = "属格还原",
                                fontSize = 10.5.sp,
                                color = c.warm
                            )
                        }
                    }
                    if (!m.zhExonym.isNullOrBlank()) {
                        Text(
                            text = "常见中文译名：${m.zhExonym}",
                            fontSize = 13.sp,
                            color = c.inkSecondary
                        )
                    }
                }
            }
        }
    }
}
