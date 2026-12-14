package com.dkapp.dictionary

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dkapp.data.repo.SessionRepository
import com.dkapp.mt.GemmaEmbeddingEngine
import com.dkapp.mt.HyMt3PromptBuilder
import com.dkapp.ui.DkTheme
import com.dkapp.ui.DkThemeQuickSwitcher
import com.dkapp.ui.DkThemeVariant
import com.dkapp.ui.DkType
import com.dkapp.ui.DkWindowWidthTier
import com.dkapp.ui.LocalWindowWidthTier
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * P6 完整离线词典工作台：
 * - 智能全语种搜索头（丹/英/中反查 + 变位还原 + ae/oe/aa 容错 + 复合词拆解 + 拍图识词）；
 * - 生词本与 SRS 闪卡双入口卡片 + 92 词丹麦五大高频实战场景词单 + 最近查词历史；
 * - 未导入外部 187.84MB 词库时内置 92 词引导表防空屏，并支持 SAF 直选 .db / 流式解压 .db.gz；
 * - 通过 SaveableStateHolder 保活滚动与搜索状态，同时兼容 1.0x / 1.3x 中英双语显示。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DictionaryScreen(
    lexiconEngine: SqliteLexiconEngine,
    wordbookRepository: WordbookRepository,
    lexiconImporter: LexiconImporter,
    audioController: DictionaryAudioController,
    aiHelper: DictionaryAiHelper,
    sessionRepository: SessionRepository,
    embeddingEngine: GemmaEmbeddingEngine? = null,
    vlmOcrPipeline: DanishVlmOcrPipeline? = null,
    properNounSidecar: DanishProperNounSidecar? = null,
    isRecordingActiveProvider: () -> Boolean = { false },
    externalQueryRequest: String? = null,
    onConsumeExternalQueryRequest: () -> Unit = {},
    onSelectTheme: (DkThemeVariant) -> Unit = {},
    onJumpToSessionReview: (sessionId: String, utteranceId: String?) -> Unit,
    onNotifyGlossaryUpdated: () -> Unit
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val widthTier = LocalWindowWidthTier.current
    val isExpandedTier = widthTier == DkWindowWidthTier.EXPANDED
    val isMediumTier = widthTier == DkWindowWidthTier.MEDIUM

    val dbInfo by lexiconEngine.dbInfo.collectAsState()
    val stats by wordbookRepository.observeStats().collectAsState(initial = WordbookStats())
    val recentHistory by wordbookRepository.observeRecentHistory(50).collectAsState(initial = emptyList())
    val savedWordbook by wordbookRepository.observeAllWordbook().collectAsState(initial = emptyList())

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var langFilterName by rememberSaveable { mutableStateOf(DictLangFilter.ALL.name) }
    val langFilter = remember(langFilterName) {
        DictLangFilter.entries.firstOrNull { it.name == langFilterName } ?: DictLangFilter.ALL
    }
    var selectedTopicKey by rememberSaveable { mutableStateOf(SurvivalTopic.TRANSIT.key) }
    val selectedTopic = remember(selectedTopicKey) {
        SurvivalTopic.fromKey(selectedTopicKey) ?: SurvivalTopic.TRANSIT
    }

    var searchOutcome by remember { mutableStateOf<LexiconSearchOutcome?>(null) }
    var topicItems by remember { mutableStateOf<List<TopicWordItem>>(emptyList()) }
    val detailStack = remember { mutableStateListOf<Pair<LexiconEntry, CompoundAnalysis?>>() }

    var showOcrSheet by remember { mutableStateOf(false) }
    var showWordbookSheet by remember { mutableStateOf(false) }
    var startWordbookInFlashcards by remember { mutableStateOf(false) }

    var importStatus by remember { mutableStateOf<String?>(null) }
    var isImporting by remember { mutableStateOf(false) }
    var conceptModeEnabled by rememberSaveable { mutableStateOf(false) }
    var isSemanticSearching by remember { mutableStateOf(false) }
    var aiFallbackTranslation by remember { mutableStateOf("") }
    var isAiTranslating by remember { mutableStateOf(false) }

    suspend fun openEntryByQuery(query: String, pushDetail: Boolean = true) {
        val clean = query.trim()
        if (clean.isEmpty()) return
        val outcome = lexiconEngine.search(clean, DictLangFilter.ALL, limit = 15)
        searchOutcome = outcome
        val first = outcome.results.firstOrNull()
        if (first != null && pushDetail) {
            wordbookRepository.addSearchHistory(first)
            detailStack += (first to outcome.compoundAnalysis)
        }
    }

    // 处理外部拉起/Spotlight「完整词条 →」直达词条详情
    LaunchedEffect(externalQueryRequest) {
        val req = externalQueryRequest?.trim()
        if (!req.isNullOrEmpty()) {
            searchQuery = req
            detailStack.clear()
            openEntryByQuery(req, pushDetail = true)
            onConsumeExternalQueryRequest()
        }
    }

    // 实时搜索防抖（80ms 常规检索 + Q2 空闲智能语义兜底 / 手动概念双路合并）
    LaunchedEffect(
        searchQuery,
        langFilter,
        dbInfo.isFullDbLoaded,
        dbInfo.isVectorIndexLoaded,
        conceptModeEnabled
    ) {
        aiFallbackTranslation = ""
        isSemanticSearching = false
        val clean = searchQuery.trim()
        if (clean.isEmpty()) {
            searchOutcome = null
            return@LaunchedEffect
        }
        if (langFilter == DictLangFilter.SAVED) {
            return@LaunchedEffect
        }
        delay(80L)
        val base = lexiconEngine.search(clean, langFilter, limit = 30)
        searchOutcome = base

        val hasEmb = dbInfo.isVectorIndexLoaded
        val hasEmbedModel = embeddingEngine?.isModelAvailable() == true
        if (!hasEmb || !hasEmbedModel || langFilter == DictLangFilter.EN) {
            return@LaunchedEffect
        }

        val cjkCount = clean.count { ch -> ch in '\u4E00'..'\u9FFF' }
        val latinCount = clean.count { ch ->
            ch in 'a'..'z' || ch in 'A'..'Z' || ch in '\u00C0'..'\u024F'
        }
        val shouldAutoFallback = !conceptModeEnabled &&
            !isRecordingActiveProvider() &&
            base.results.size < 3 &&
            (cjkCount >= 3 || latinCount >= 5)

        if (!conceptModeEnabled && !shouldAutoFallback) {
            return@LaunchedEffect
        }

        // 统一总防抖：手动模式约 180ms、自动兜底 220ms
        delay(if (conceptModeEnabled) 100L else 140L)
        isSemanticSearching = true
        val semT0 = System.nanoTime()
        val semHits = runCatching {
            val qVec = embeddingEngine?.embedQuery(clean) ?: return@runCatching emptyList()
            lexiconEngine.semanticSearch(qVec, langFilter, limit = 20, minCosine = 0.34f)
        }.getOrDefault(emptyList())
        val semMs = (System.nanoTime() - semT0) / 1_000_000.0
        isSemanticSearching = false

        if (semHits.isNotEmpty()) {
            val merged = LinkedHashMap<Long, LexiconEntry>(base.results.size + semHits.size)
            val semScoreMap = semHits.associate { it.id to it.semanticScore }
            base.results.forEach { existing ->
                val sc = semScoreMap[existing.id]
                merged[existing.id] = if (sc != null) existing.copy(semanticScore = sc) else existing
            }
            semHits.forEach { hit ->
                if (!merged.containsKey(hit.id)) {
                    merged[hit.id] = hit
                }
            }
            val sortedMerged = merged.values.sortedWith(
                compareBy<LexiconEntry> {
                    if (it.matchTier.priority <= DictMatchTier.INFLECTION.priority) 0 else 1
                }.thenByDescending { it.semanticScore ?: -1f }
                    .thenBy { it.matchTier.priority }
                    .thenBy { it.freqRank }
            )
            searchOutcome = base.copy(
                results = sortedMerged,
                elapsedMs = base.elapsedMs + semMs
            )
        }
    }

    // 加载当前丹麦实战场景词单
    LaunchedEffect(selectedTopic, dbInfo.isFullDbLoaded) {
        topicItems = lexiconEngine.listTopicItems(selectedTopic)
    }

    val importPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            isImporting = true
            importStatus = s.dictImportingHint
            scope.launch {
                runCatching {
                    lexiconImporter.importFromUri(uri) { msg -> importStatus = msg }
                }.onSuccess { res ->
                    importStatus = s.dictImportSuccessFmt.format(res.info.daCount, res.info.enCount)
                }.onFailure { err ->
                    importStatus = err.message ?: "Import failed"
                }
                isImporting = false
            }
        }
    }

    val embImportPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            isImporting = true
            importStatus = s.dictImportingHint
            scope.launch {
                runCatching {
                    lexiconImporter.importVectorIndexFromUri(uri) { msg -> importStatus = msg }
                }.onSuccess { res ->
                    importStatus = s.dictVectorIndexReadyFmt.format(res.vectorCount)
                }.onFailure { err ->
                    importStatus = err.message ?: "Import .emb failed"
                }
                isImporting = false
            }
        }
    }

    val reportTextInputFocus = com.dkapp.ui.LocalTextInputFocusReporter.current
    DisposableEffect(Unit) {
        onDispose { reportTextInputFocus(false) }
    }
    val topDetail = detailStack.lastOrNull()
    var defaultPreviewDetail by remember { mutableStateOf<Pair<LexiconEntry, CompoundAnalysis?>?>(null) }

    LaunchedEffect(isExpandedTier, searchQuery, detailStack.size, recentHistory, topicItems, dbInfo.isFullDbLoaded) {
        if (!isExpandedTier || searchQuery.isNotBlank() || detailStack.isNotEmpty()) return@LaunchedEffect
        val firstTopic = topicItems.firstOrNull()
        val firstHistory = recentHistory.firstOrNull()
        val entry: LexiconEntry? = when {
            firstHistory != null -> lexiconEngine.search(firstHistory.lemma, DictLangFilter.ALL, limit = 1).results.firstOrNull()
            firstTopic != null -> lexiconEngine.getEntryById(firstTopic.entryId)
                ?: lexiconEngine.search(firstTopic.lemma, DictLangFilter.ALL, limit = 1).results.firstOrNull()
            else -> null
        }
        defaultPreviewDetail = entry?.let { it to null }
    }

    BackHandler(enabled = !isExpandedTier && detailStack.isNotEmpty()) {
        detailStack.removeAt(detailStack.lastIndex)
    }

    val renderDetailPane: @Composable (Pair<LexiconEntry, CompoundAnalysis?>, Boolean, Modifier) -> Unit =
        { detail, showHeaderBar, paneModifier ->
            Column(modifier = paneModifier.background(c.bg)) {
                if (showHeaderBar) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(c.s1)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = s.back,
                            style = DkType.meta.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                            color = c.accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { detailStack.removeAt(detailStack.lastIndex) }
                                .padding(horizontal = 6.dp, vertical = 6.dp)
                        )
                        Text(
                            text = detail.first.lemma,
                            fontFamily = FontFamily.Serif,
                            fontSize = 14.sp,
                            color = c.inkSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(horizontal = 10.dp)
                        )
                        TextButton(
                            onClick = { detailStack.clear() },
                            modifier = Modifier.heightIn(min = 36.dp)
                        ) {
                            Text(s.close, fontSize = 12.sp, color = c.inkMuted)
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp, color = c.divider)
                }

                var siblingEntries by remember(detail.first.id) { mutableStateOf<List<LexiconEntry>>(emptyList()) }
                LaunchedEffect(detail.first.id) {
                    siblingEntries = lexiconEngine.findHomographEntries(detail.first.lang, detail.first.lemma)
                }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 18.dp, vertical = 14.dp)
                ) {
                    DictionaryEntryDetailView(
                        entry = detail.first,
                        lookupContext = LookupContext(),
                        compoundAnalysis = detail.second,
                        wordbookRepository = wordbookRepository,
                        audioController = audioController,
                        aiHelper = aiHelper,
                        sessionRepository = sessionRepository,
                        siblingEntries = siblingEntries,
                        onSelectSiblingEntry = { sib ->
                            if (detailStack.isNotEmpty()) {
                                detailStack[detailStack.lastIndex] = (sib to detail.second)
                            } else {
                                detailStack += (sib to detail.second)
                            }
                        },
                        onJumpToWord = { target ->
                            scope.launch { openEntryByQuery(target, pushDetail = true) }
                        },
                        onNotifyGlossaryUpdated = onNotifyGlossaryUpdated,
                        compactHeader = false
                    )
                    Spacer(Modifier.height(24.dp))
                }
            }
        }

    val renderBrowseListPane: @Composable (Modifier) -> Unit = { listModifier ->
        Column(
            modifier = listModifier.background(c.bg)
        ) {
            // 搜索头 + 拍图入口 + 语种过滤
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text(s.dictSearchPlaceholder, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                Text(
                                    text = "✕",
                                    color = c.inkMuted,
                                    modifier = Modifier
                                        .clickable { searchQuery = "" }
                                        .padding(horizontal = 10.dp)
                                )
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .onFocusChanged { reportTextInputFocus(it.isFocused) }
                    )

                    OutlinedButton(
                        onClick = { showOcrSheet = true },
                        border = BorderStroke(1.dp, c.pillBorder),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.heightIn(min = 52.dp)
                    ) {
                        Text("📷 ${s.dictOcrLookupBtn}", fontSize = 12.5.sp, color = c.ink)
                    }
                }

                // 语种/范围过滤胶囊
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val filters = listOf(
                        DictLangFilter.ALL to s.dictFilterAll,
                        DictLangFilter.DA to s.dictFilterDa,
                        DictLangFilter.EN to s.dictFilterEn,
                        DictLangFilter.SAVED to "${s.dictFilterSaved} (${stats.totalCount})"
                    )
                    filters.forEach { (flt, lbl) ->
                        FilterChip(
                            selected = langFilter == flt,
                            onClick = { langFilterName = flt.name },
                            label = { Text(lbl, fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = c.accent.copy(alpha = 0.16f),
                                selectedLabelColor = c.accent
                            )
                        )
                    }
                    FilterChip(
                        selected = conceptModeEnabled,
                        onClick = { conceptModeEnabled = !conceptModeEnabled },
                        label = { Text(s.dictConceptChip, fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = c.accent.copy(alpha = 0.22f),
                            selectedLabelColor = c.accent
                        )
                    )
                }
            }

            // 三套主题配色快捷切换胶囊（北极冷钛 / 曜石暖金 / 户外日光）
            DkThemeQuickSwitcher(
                currentVariant = c.variant,
                onSelectTheme = onSelectTheme,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
            )

            // 离线数据库状态 / 导入引导卡
            if (!dbInfo.isFullDbLoaded || importStatus != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = c.s1,
                    border = BorderStroke(1.dp, c.pillBorder),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (!dbInfo.isFullDbLoaded) {
                            Text(s.dictStarterBannerTitle, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = c.accent)
                            Text(s.dictStarterBannerBody, fontSize = 11.5.sp, lineHeight = 16.sp, color = c.inkMuted)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { importPickerLauncher.launch(arrayOf("*/*")) },
                                    enabled = !isImporting,
                                    colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.heightIn(min = 38.dp)
                                ) {
                                    Text(s.dictImportDbBtn, fontSize = 12.sp)
                                }
                                OutlinedButton(
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(
                                            ClipData.newPlainText(
                                                "dk_lexicon_push",
                                                "powershell -File scripts/push_dictionary_db.ps1"
                                            )
                                        )
                                        importStatus = "已复制推库命令到剪贴板"
                                    },
                                    border = BorderStroke(1.dp, c.pillBorder),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.heightIn(min = 38.dp)
                                ) {
                                    Text(s.dictCopyAdbBtn, fontSize = 12.sp, color = c.inkSecondary)
                                }
                            }
                        }
                        importStatus?.let { st ->
                            Text(st, fontSize = 12.sp, color = if (isImporting) c.accent else c.ok)
                        }
                    }
                }
            } else {
                val baseBanner = s.dictLoadedBannerFmt.format(dbInfo.daCount, dbInfo.enCount)
                val fullBanner = if (dbInfo.isVectorIndexLoaded) {
                    "$baseBanner · ${s.dictVectorIndexReadyFmt.format(dbInfo.vectorCount)}"
                } else baseBanner
                Text(
                    text = fullBanner,
                    style = DkType.monoMeta.copy(fontSize = 11.sp),
                    color = c.inkMuted,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp)
                )
            }

            // 点亮 🧠 概念搜词但缺失 .emb 或 EmbeddingGemma 2 模型时的轻提示与一键导入入口（Q4）
            val embedModelReady = embeddingEngine?.isModelAvailable() == true
            if (conceptModeEnabled && (!dbInfo.isVectorIndexLoaded || !embedModelReady)) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = c.s1,
                    border = BorderStroke(1.dp, c.pillBorder),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (!dbInfo.isVectorIndexLoaded) {
                            Text(s.dictConceptMissingEmb, fontSize = 12.sp, color = c.warm)
                            OutlinedButton(
                                onClick = { embImportPickerLauncher.launch(arrayOf("*/*")) },
                                enabled = !isImporting,
                                border = BorderStroke(1.dp, c.accent),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.heightIn(min = 38.dp)
                            ) {
                                Text(s.dictImportEmbButton, fontSize = 12.sp, color = c.accent)
                            }
                        } else {
                            Text(s.dictConceptMissingModel, fontSize = 12.sp, color = c.warm)
                        }
                    }
                }
            } else if (isSemanticSearching) {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.5.dp, color = c.accent)
                    Text(s.dictConceptSearchingHint, fontSize = 11.5.sp, color = c.accent)
                }
            }

            // 内容列表区：搜索态 / Saved 过滤态 / 空首页
            val cleanQ = searchQuery.trim()
            if (langFilter == DictLangFilter.SAVED) {
                val filteredSaved = remember(savedWordbook, cleanQ) {
                    if (cleanQ.isEmpty()) savedWordbook
                    else savedWordbook.filter {
                        it.lemma.contains(cleanQ, ignoreCase = true) || it.zhSummary.contains(cleanQ, ignoreCase = true)
                    }
                }
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = s.dictWordbookMetaFmt.format(stats.totalCount, stats.dueCount),
                                fontSize = 12.5.sp,
                                color = c.inkSecondary
                            )
                            TextButton(
                                onClick = {
                                    startWordbookInFlashcards = true
                                    showWordbookSheet = true
                                }
                            ) {
                                Text("🃏 ${s.dictFlashcardTitle}", fontSize = 12.5.sp, color = c.accent)
                            }
                        }
                    }
                    if (filteredSaved.isEmpty()) {
                        item {
                            Text(s.wordbookEmpty, fontSize = 13.5.sp, color = c.inkMuted, modifier = Modifier.padding(top = 24.dp))
                        }
                    } else {
                        items(filteredSaved, key = { it.id }) { wb ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = c.s1,
                                border = BorderStroke(1.dp, c.divider),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { scope.launch { openEntryByQuery(wb.lemma, pushDetail = true) } }
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(wb.lemma, fontFamily = FontFamily.Serif, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = c.ink)
                                        DanishGenderBadge(wb.gender)
                                        Spacer(Modifier.weight(1f))
                                        Text(
                                            text = "🔊",
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .clickable { audioController.speakWordOrSentence(wb.lemma, wb.lang) }
                                                .padding(4.dp)
                                        )
                                    }
                                    if (wb.zhSummary.isNotBlank()) {
                                        Text(wb.zhSummary, fontSize = 13.sp, color = c.inkSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (cleanQ.isNotEmpty()) {
                val res = searchOutcome
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    res?.compoundAnalysis?.let { comp ->
                        if (comp.segments.isNotEmpty() || comp.affixes.isNotEmpty()) {
                            item(key = "compound_hdr") {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = c.s1,
                                    border = BorderStroke(1.dp, c.accent.copy(alpha = 0.35f)),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (comp.segments.isNotEmpty()) {
                                            Text(s.dictCompoundTitle, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.accent)
                                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                comp.segments.forEach { seg ->
                                                    Surface(
                                                        shape = RoundedCornerShape(8.dp),
                                                        color = if (seg.isConnector) c.warm.copy(alpha = 0.14f) else c.s2,
                                                        border = BorderStroke(1.dp, c.pillBorder),
                                                        modifier = if (!seg.isConnector) {
                                                            Modifier
                                                                .clip(RoundedCornerShape(8.dp))
                                                                .clickable { scope.launch { openEntryByQuery(seg.text, pushDetail = true) } }
                                                        } else Modifier
                                                    ) {
                                                        Text(
                                                            text = if (seg.isConnector) "+${seg.text}+" else "${seg.text} · ${seg.entry?.zhSummary?.substringBefore("；").orEmpty()}",
                                                            fontSize = 12.sp,
                                                            color = if (seg.isConnector) c.warm else c.ink,
                                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        comp.affixes.forEach { af ->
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
                    }

                    val hits = res?.results.orEmpty()
                    items(hits, key = { "${it.id}_${it.matchedInflectionForm.orEmpty()}" }) { item ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = c.s1,
                            border = BorderStroke(1.dp, c.divider),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    scope.launch {
                                        val full = lexiconEngine.getEntryById(item.id)?.copy(
                                            matchedInflectionForm = item.matchedInflectionForm,
                                            matchedInflectionTag = item.matchedInflectionTag,
                                            matchTier = item.matchTier,
                                            semanticScore = item.semanticScore
                                        ) ?: item
                                        wordbookRepository.addSearchHistory(full)
                                        val comp = if (full.lang == "da" && full.lemma.length >= 6) {
                                            lexiconEngine.analyzeCompoundSync(full.lemma)
                                        } else null
                                        detailStack += (full to comp)
                                    }
                                }
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (!item.matchedInflectionForm.isNullOrBlank()) {
                                    Text(
                                        text = s.dictInflectionBannerFmt.format(
                                            item.matchedInflectionForm,
                                            item.lemma,
                                            item.matchedInflectionTag?.ifBlank { "-" } ?: "-"
                                        ),
                                        fontSize = 11.5.sp,
                                        color = c.accent
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    FlowRow(
                                        modifier = Modifier.weight(1f),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            text = item.lemma,
                                            fontFamily = FontFamily.Serif,
                                            fontSize = 17.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = c.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.align(Alignment.CenterVertically)
                                        )
                                        DanishGenderBadge(
                                            gender = item.gender,
                                            modifier = Modifier.align(Alignment.CenterVertically)
                                        )
                                        Text(
                                            text = "${item.lang.uppercase()} · ${item.pos}",
                                            style = DkType.monoMeta.copy(fontSize = 11.sp),
                                            color = c.inkMuted,
                                            maxLines = 1,
                                            modifier = Modifier.align(Alignment.CenterVertically)
                                        )
                                    }
                                    item.semanticScore?.let { sc ->
                                        val pct = (sc.coerceIn(0f, 1f) * 100f).roundToInt()
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = c.accent.copy(alpha = 0.16f),
                                            border = BorderStroke(0.5.dp, c.accent.copy(alpha = 0.45f))
                                        ) {
                                            Text(
                                                text = "🧠 $pct%",
                                                style = DkType.monoMeta.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
                                                color = c.accent,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                    Text(
                                        text = "🔊",
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .clickable { audioController.speakWordOrSentence(item.lemma, item.lang) }
                                            .padding(4.dp)
                                    )
                                }
                                if (item.zhSummary.isNotBlank()) {
                                    Text(
                                        text = item.zhSummary,
                                        fontSize = 13.5.sp,
                                        color = c.inkSecondary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (item.enSummary.isNotBlank()) {
                                    Text(
                                        text = item.enSummary,
                                        fontSize = 12.sp,
                                        color = c.inkMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }

                    // 查无整词或用户输入多词长句 -> Hy-MT3 端侧直译兜底卡片
                    if (res != null && (hits.isEmpty() || cleanQ.count { it == ' ' } >= 2)) {
                        item(key = "mt_fallback") {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = c.s2,
                                border = BorderStroke(1.dp, c.pillBorder),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(s.dictFallbackMtTitle, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = c.accent)
                                    if (aiFallbackTranslation.isNotBlank()) {
                                        Text(aiFallbackTranslation, fontSize = 15.sp, color = c.ink)
                                    }
                                    Button(
                                        enabled = !isAiTranslating,
                                        onClick = {
                                            isAiTranslating = true
                                            aiFallbackTranslation = ""
                                            val target = if (LexiconQueryNormalizer.containsCjk(cleanQ)) {
                                                HyMt3PromptBuilder.TARGET_DANISH
                                            } else {
                                                HyMt3PromptBuilder.TARGET_CHINESE
                                            }
                                            scope.launch {
                                                aiHelper.streamSentenceTranslation(cleanQ, target)
                                                    .catch { err -> aiFallbackTranslation = err.message ?: "Error" }
                                                    .collect { piece -> aiFallbackTranslation = piece }
                                                isAiTranslating = false
                                            }
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent),
                                        modifier = Modifier.heightIn(min = 40.dp)
                                    ) {
                                        if (isAiTranslating) {
                                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 1.5.dp, color = c.onAccent)
                                            Spacer(Modifier.size(6.dp))
                                            Text(s.dictTranslatingZh, fontSize = 12.sp)
                                        } else {
                                            Text(s.dictFallbackMtBtn, fontSize = 12.sp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                // 词典首页：生词本/闪卡双入口 + 丹麦五大场景词单 + 最近查词历史
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // 顶部双入口卡片
                    item(key = "home_cards") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = c.s1,
                                border = BorderStroke(1.dp, c.pillBorder),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable {
                                        startWordbookInFlashcards = false
                                        showWordbookSheet = true
                                    }
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text("🗂️ ${s.dictWordbookTitle}", fontSize = 14.5.sp, fontWeight = FontWeight.Medium, color = c.ink)
                                    Text(
                                        text = s.dictWordbookMetaFmt.format(stats.totalCount, stats.dueCount),
                                        fontSize = 12.sp,
                                        color = c.inkSecondary
                                    )
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = c.s1,
                                border = BorderStroke(1.dp, if (stats.dueCount > 0) c.accent.copy(alpha = 0.5f) else c.pillBorder),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable {
                                        startWordbookInFlashcards = true
                                        showWordbookSheet = true
                                    }
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text("🃏 ${s.dictFlashcardTitle}", fontSize = 14.5.sp, fontWeight = FontWeight.Medium, color = c.ink)
                                    Text(
                                        text = if (stats.dueCount > 0) s.dictFlashcardDueFmt.format(stats.dueCount) else s.dictFlashcardAllDone,
                                        fontSize = 12.sp,
                                        color = if (stats.dueCount > 0) c.accent else c.inkSecondary
                                    )
                                }
                            }
                        }
                    }

                    // 五大丹麦场景词单切换栏
                    item(key = "topics_bar") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = s.dictTopicsHeader,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.inkSecondary
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val topicSpecs = listOf(
                                    SurvivalTopic.TRANSIT to s.dictTopicTransit,
                                    SurvivalTopic.DINING to s.dictTopicDining,
                                    SurvivalTopic.SHOPPING to s.dictTopicShopping,
                                    SurvivalTopic.ACADEMIC to s.dictTopicAcademic,
                                    SurvivalTopic.EMERGENCY to s.dictTopicEmergency
                                )
                                topicSpecs.forEach { (tp, lbl) ->
                                    FilterChip(
                                        selected = selectedTopic == tp,
                                        onClick = { selectedTopicKey = tp.key },
                                        label = { Text(lbl, fontSize = 12.sp) },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = c.accent.copy(alpha = 0.16f),
                                            selectedLabelColor = c.accent
                                        )
                                    )
                                }
                            }
                        }
                    }

                    items(topicItems, key = { "tp_${it.topic.key}_${it.entryId}_${it.sortOrder}" }) { tItem ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = c.s1,
                            border = BorderStroke(1.dp, c.divider),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    scope.launch {
                                        val full = lexiconEngine.getEntryById(tItem.entryId)
                                        if (full != null) {
                                            wordbookRepository.addSearchHistory(full)
                                            detailStack += (full to null)
                                        } else {
                                            openEntryByQuery(tItem.lemma, pushDetail = true)
                                        }
                                    }
                                }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = tItem.lemma,
                                            fontFamily = FontFamily.Serif,
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = c.ink
                                        )
                                        DanishGenderBadge(tItem.gender)
                                        tItem.ipa?.takeIf { it.isNotBlank() }?.let { ipaStr ->
                                            Text(ipaStr, style = DkType.monoMeta.copy(fontSize = 11.sp), color = c.inkMuted, maxLines = 1)
                                        }
                                    }
                                    val note = if (s.isEnglish) {
                                        tItem.sceneNoteEn.ifBlank { tItem.enSummary }
                                    } else {
                                        tItem.sceneNoteZh.ifBlank { tItem.zhSummary }
                                    }
                                    if (note.isNotBlank()) {
                                        Text(note, fontSize = 12.5.sp, color = c.inkSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                Text(
                                    text = "🔊",
                                    fontSize = 15.sp,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { audioController.speakWordOrSentence(tItem.lemma, "da") }
                                        .padding(6.dp)
                                )
                            }
                        }
                    }

                    // 最近查词历史
                    if (recentHistory.isNotEmpty()) {
                        item(key = "history_hdr") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(s.dictHistoryHeader, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = c.inkSecondary)
                                Text(
                                    text = s.dictClearHistory,
                                    fontSize = 12.sp,
                                    color = c.inkMuted,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { scope.launch { wordbookRepository.clearSearchHistory() } }
                                        .padding(4.dp)
                                )
                            }
                        }
                        items(recentHistory.take(15), key = { "hist_${it.id}" }) { h ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        scope.launch { openEntryByQuery(h.lemma, pushDetail = true) }
                                    }
                                    .padding(horizontal = 6.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = h.lemma,
                                    fontFamily = FontFamily.Serif,
                                    fontSize = 15.sp,
                                    color = c.ink
                                )
                                Text(
                                    text = h.summary,
                                    fontSize = 12.5.sp,
                                    color = c.inkMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    when {
        isExpandedTier -> {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .background(c.bg)
            ) {
                renderBrowseListPane(
                    Modifier
                        .width(420.dp)
                        .fillMaxHeight()
                )
                VerticalDivider(thickness = 0.5.dp, color = c.divider)
                val activePaneDetail = topDetail ?: defaultPreviewDetail
                if (activePaneDetail != null) {
                    renderDetailPane(
                        activePaneDetail,
                        topDetail != null,
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = s.dictEmptyDetailHint,
                            fontSize = 14.sp,
                            color = c.inkMuted
                        )
                    }
                }
            }
        }

        isMediumTier -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(c.bg),
                contentAlignment = Alignment.TopCenter
            ) {
                val mediumMod = Modifier
                    .widthIn(max = 720.dp)
                    .fillMaxSize()
                if (topDetail != null) {
                    renderDetailPane(topDetail, true, mediumMod)
                } else {
                    renderBrowseListPane(mediumMod)
                }
            }
        }

        else -> {
            if (topDetail != null) {
                renderDetailPane(topDetail, true, Modifier.fillMaxSize())
            } else {
                renderBrowseListPane(Modifier.fillMaxSize())
            }
        }
    }

    if (showOcrSheet) {
        OcrWordLookupSheet(
            lexiconEngine = lexiconEngine,
            wordbookRepository = wordbookRepository,
            audioController = audioController,
            aiHelper = aiHelper,
            sessionRepository = sessionRepository,
            vlmOcrPipeline = vlmOcrPipeline,
            properNounSidecar = properNounSidecar,
            onExpandToFullDict = { q ->
                showOcrSheet = false
                searchQuery = q
                scope.launch { openEntryByQuery(q, pushDetail = true) }
            },
            onNotifyGlossaryUpdated = onNotifyGlossaryUpdated,
            onDismiss = { showOcrSheet = false }
        )
    }

    if (showWordbookSheet) {
        WordbookAndFlashcardSheet(
            startInFlashcards = startWordbookInFlashcards,
            wordbookRepository = wordbookRepository,
            audioController = audioController,
            sessionRepository = sessionRepository,
            onOpenWordDetail = { lemma ->
                showWordbookSheet = false
                scope.launch { openEntryByQuery(lemma, pushDetail = true) }
            },
            onJumpToSessionReview = { sid, uid ->
                showWordbookSheet = false
                onJumpToSessionReview(sid, uid)
            },
            onNotifyGlossaryUpdated = onNotifyGlossaryUpdated,
            onDismiss = { showWordbookSheet = false }
        )
    }
}
