package com.dkapp.review

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.dkapp.asr.CamppSpeakerEngine
import com.dkapp.asr.SpeakerClusteringEngine
import com.dkapp.audio.AudioPlaybackState
import com.dkapp.audio.SessionAudioPlayer
import com.dkapp.audio.WavAudioLoader
import com.dkapp.data.db.PinnedEntityRecord
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.export.SessionExportFormat
import com.dkapp.data.export.SessionExporter
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.model.ModelSlot
import com.dkapp.data.prefs.AppPreferences
import com.dkapp.data.repo.SessionRepository
import com.dkapp.mt.HyMt3Engine
import com.dkapp.nlp.DanishEntity
import com.dkapp.nlp.DanishEntityEngine
import com.dkapp.nlp.EntityType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 会后复盘与多格式导出详情页：
 * - 点击任意语句卡片毫秒级跳转并回放 M4A 原声，支持 0.75x / 1.0x / 1.25x 倍速与进度条拖拽；
 * - 说话人声纹筛查与重命名锁定，支持 < 0.5s 全局 HAC 层次聚类精修（缺失向量的旧录音可自动补提）；
 * - 顶部重点实体（时间 / 周数 / 金额）跳转条 + Markdown / TXT / SRT / ZIP 四格式导出与系统分享。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SessionReviewScreen(
    sessionId: String,
    repository: SessionRepository,
    audioPlayer: SessionAudioPlayer,
    registry: ModelRegistry,
    camppEngine: CamppSpeakerEngine,
    mtEngine: HyMt3Engine,
    preferences: AppPreferences,
    onReleaseLiveEngines: suspend () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val session by repository.observeSession(sessionId).collectAsState(initial = null)
    val utterances by repository.observeUtterances(sessionId).collectAsState(initial = emptyList())
    val speakers by repository.observeSpeakers(sessionId).collectAsState(initial = emptyList())
    val pinnedEntities by repository.observePinnedEntities(sessionId).collectAsState(initial = emptyList())
    val playback by audioPlayer.state.collectAsState()

    var selectedSpeakerFilter by remember { mutableStateOf<String?>(null) }
    var isPinnedExpanded by remember { mutableStateOf(true) }
    var highlightedUtteranceId by remember { mutableStateOf<String?>(null) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var isRefining by remember { mutableStateOf(false) }

    var showTitleEditDialog by remember { mutableStateOf(false) }
    var renamingSpeaker by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showExportSheet by remember { mutableStateOf(false) }
    var showRefineConfirmDialog by remember { mutableStateOf(false) }
    var refinementProgress by remember { mutableStateOf(RefinementProgress()) }
    var refinementJob by remember { mutableStateOf<Job?>(null) }
    val detected7bVariant = remember(showRefineConfirmDialog) { registry.resolvePreferredRefine7bGguf() }

    val sessionRefiner = remember(context, repository, registry, preferences, mtEngine) {
        OfflineSessionRefiner(
            context = context,
            repository = repository,
            registry = registry,
            preferences = preferences,
            mtEngine = mtEngine,
            releaseLiveEngines = onReleaseLiveEngines
        )
    }

    fun launch7bRefinement(targetUtteranceId: String? = null) {
        if (refinementProgress.isRunning) return
        refinementJob = scope.launch {
            sessionRefiner.refineSession(
                sessionId = sessionId,
                targetUtteranceId = targetUtteranceId
            ) { progress ->
                refinementProgress = progress
                if (!progress.isRunning) {
                    if (!progress.errorMessage.isNullOrBlank()) {
                        statusBanner = progress.errorMessage
                    } else if (progress.statusMessage.isNotBlank()) {
                        statusBanner = progress.statusMessage
                    }
                }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            refinementJob?.cancel()
            audioPlayer.stop()
        }
    }

    LaunchedEffect(highlightedUtteranceId) {
        if (highlightedUtteranceId != null) {
            delay(2_200L)
            highlightedUtteranceId = null
        }
    }

    val speakerMap = remember(speakers) { speakers.associateBy { it.clusterId } }
    val entitiesByUttId = remember(utterances, session?.sourceLang) {
        if (session?.sourceLang == "da") {
            utterances.associate { it.id to DanishEntityEngine.extractEntities(it.danishCorrected) }
        } else {
            emptyMap()
        }
    }
    val filteredUtterances = remember(utterances, selectedSpeakerFilter) {
        val f = selectedSpeakerFilter
        if (f == null) utterances else utterances.filter { it.speakerClusterId == f }
    }
    val audioFile = remember(session?.audioPath) {
        session?.audioPath?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
    }
    val attachments = remember(sessionId) { repository.listSessionAttachments(sessionId) }
    var inspectedAttachment by remember { mutableStateOf<File?>(null) }

    fun runGlobalHacRefinement() {
        if (isRefining) return
        scope.launch {
            isRefining = true
            statusBanner = null
            runCatching {
                val missingAllBlobs = utterances.isNotEmpty() && utterances.none { it.embeddingBlob != null }
                if (missingAllBlobs && audioFile != null) {
                    val spkDir = registry.resolveSlotDir(ModelSlot.SPEAKER)
                    withContext(Dispatchers.Default) {
                        for (u in utterances) {
                            val samples = WavAudioLoader.decodeFileWindowTo16kMono(audioFile, u.startMs, u.endMs)
                            if (samples.isNotEmpty()) {
                                val res = runCatching {
                                    camppEngine.extractEmbedding(spkDir, samples, 16_000, numThreads = 2)
                                }.getOrNull()
                                val emb = res?.embedding
                                if (emb != null) {
                                    repository.upsertUtterance(
                                        u.copy(embeddingBlob = SpeakerClusteringEngine.floatArrayToBytes(emb))
                                    )
                                }
                            }
                        }
                    }
                }
                val hacRes = repository.refineSessionSpeakersWithHac(sessionId)
                selectedSpeakerFilter = null
                statusBanner = "全局声纹聚类完成：${hacRes.speakers.size} 位说话人（耗时 ${hacRes.elapsedMs} ms）"
            }.onFailure { err ->
                statusBanner = "声纹重聚失败: ${err.message}"
            }
            isRefining = false
        }
    }

    Scaffold(
        topBar = {
            Surface(tonalElevation = 2.dp) {
                Column(modifier = Modifier.statusBarsPadding()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        TextButton(onClick = onBack) { Text("返回") }
                        Text(
                            text = session?.title ?: "复盘加载中...",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .clickable(enabled = session != null) { showTitleEditDialog = true }
                        )
                        if (session?.isRefinedBy7b == true) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = Color(0xFF059669).copy(alpha = 0.16f)
                            ) {
                                Text(
                                    text = "7B 已精校",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFF059669),
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        session?.let { s ->
                            OutlinedButton(
                                onClick = {
                                    scope.launch { repository.toggleStarred(s.id, !s.isStarred) }
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(32.dp)
                            ) {
                                Text(if (s.isStarred) "已星标" else "星标", fontSize = 12.sp)
                            }
                        }
                        OutlinedButton(
                            onClick = { runGlobalHacRefinement() },
                            enabled = !isRefining && !refinementProgress.isRunning && utterances.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            modifier = Modifier.height(32.dp)
                        ) {
                            Text(if (isRefining) "聚类中" else "重聚声纹", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = { showRefineConfirmDialog = true },
                            enabled = !refinementProgress.isRunning && utterances.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            modifier = Modifier.height(32.dp)
                        ) {
                            Text(
                                text = if (refinementProgress.isRunning) "7B 精校中..." else "7B 离线精校",
                                fontSize = 12.sp
                            )
                        }
                        Button(
                            onClick = { showExportSheet = true },
                            enabled = session != null,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                            modifier = Modifier.height(32.dp)
                        ) {
                            Text("导出", fontSize = 12.sp)
                        }
                    }
                }
            }
        },
        bottomBar = {
            ReviewAudioPlaybackBar(
                audioFile = audioFile,
                sessionDurationMs = session?.durationMs ?: 0L,
                playback = playback,
                onTogglePlayPause = {
                    val f = audioFile ?: return@ReviewAudioPlaybackBar
                    if (playback.activeFilePath == f.absolutePath) {
                        audioPlayer.togglePauseResume()
                    } else {
                        audioPlayer.seekAndPlay(f, 0L)
                    }
                },
                onSeekTo = { posMs ->
                    val f = audioFile ?: return@ReviewAudioPlaybackBar
                    if (playback.activeFilePath == f.absolutePath) {
                        audioPlayer.seekTo(posMs)
                    } else {
                        audioPlayer.seekAndPlay(f, posMs)
                    }
                },
                onSpeedSelect = { spd -> audioPlayer.setSpeed(spd) }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            val activeMessage = statusBanner ?: playback.errorMessage
            if (!activeMessage.isNullOrBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(activeMessage, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        TextButton(
                            onClick = { statusBanner = null },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) { Text("关闭", fontSize = 11.sp) }
                    }
                }
            }

            if (isRefining) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Text("正在执行全局声纹层次聚类...", fontSize = 12.sp)
                }
            }

            if (refinementProgress.isRunning) {
                Surface(
                    color = Color(0xFF059669).copy(alpha = 0.10f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = refinementProgress.statusMessage.ifBlank { "Hy-MT3-7B 离线精校执行中..." },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            TextButton(
                                onClick = {
                                    refinementJob?.cancel()
                                    refinementProgress = RefinementProgress(isRunning = false)
                                    statusBanner = "已取消 7B 离线精校，已完成句已保留并释放内存"
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) {
                                Text("取消精校", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                            }
                        }
                        if (refinementProgress.totalCount > 0) {
                            LinearProgressIndicator(
                                progress = {
                                    (refinementProgress.currentIndex.toFloat() / refinementProgress.totalCount.toFloat())
                                        .coerceIn(0f, 1f)
                                },
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }

            if (pinnedEntities.isNotEmpty()) {
                ReviewPinnedEntitiesBar(
                    pinned = pinnedEntities,
                    expanded = isPinnedExpanded,
                    onToggleExpand = { isPinnedExpanded = !isPinnedExpanded },
                    onJump = { uttId ->
                        selectedSpeakerFilter = null
                        val idx = utterances.indexOfFirst { it.id == uttId }
                        if (idx >= 0) {
                            highlightedUtteranceId = uttId
                            scope.launch { listState.animateScrollToItem(idx) }
                        }
                    },
                    onDismiss = { id -> scope.launch { repository.dismissPinnedEntity(id) } }
                )
            }

            if (attachments.isNotEmpty()) {
                ReviewAttachmentsStrip(
                    attachments = attachments,
                    onClickAttachment = { inspectedAttachment = it }
                )
            }

            if (speakers.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = selectedSpeakerFilter == null,
                        onClick = { selectedSpeakerFilter = null },
                        label = { Text("全部 (${utterances.size})", fontSize = 12.sp) }
                    )
                    speakers.forEach { spk ->
                        val count = utterances.count { it.speakerClusterId == spk.clusterId }
                        val spkColor = parseReviewHexColor(spk.colorHex, Color(0xFF0284C7))
                        FilterChip(
                            selected = selectedSpeakerFilter == spk.clusterId,
                            onClick = {
                                selectedSpeakerFilter = if (selectedSpeakerFilter == spk.clusterId) null else spk.clusterId
                            },
                            label = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("${spk.displayName} ($count)", fontSize = 12.sp, color = spkColor)
                                }
                            }
                        )
                    }
                    selectedSpeakerFilter?.let { cid ->
                        val currentName = speakerMap[cid]?.displayName ?: SpeakerClusteringEngine.defaultDisplayName(cid)
                        TextButton(
                            onClick = { renamingSpeaker = cid to currentName },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("改名", fontSize = 12.sp)
                        }
                    }
                }
            }

            if (filteredUtterances.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (utterances.isEmpty()) "该会话暂无字幕内容" else "当前筛选下无发言段落",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filteredUtterances, key = { it.id }) { utt ->
                        val isPlayingThis = playback.isPlaying &&
                            audioFile != null &&
                            playback.activeFilePath == audioFile.absolutePath &&
                            playback.positionMs in utt.startMs..utt.endMs.coerceAtLeast(utt.startMs + 250L)
                        ReviewUtteranceCard(
                            utt = utt,
                            speaker = speakerMap[utt.speakerClusterId],
                            entities = entitiesByUttId[utt.id].orEmpty(),
                            isPlaying = isPlayingThis,
                            isHighlighted = highlightedUtteranceId == utt.id,
                            hasAudio = audioFile != null,
                            canRefine7b = !refinementProgress.isRunning && utt.danishCorrected.isNotBlank(),
                            onCardClick = {
                                if (audioFile != null) {
                                    audioPlayer.seekAndPlay(audioFile, utt.startMs)
                                } else {
                                    statusBanner = "原声 M4A 文件不存在，仅支持文稿查阅与导出"
                                }
                            },
                            onSpeakerClick = { cid, name -> renamingSpeaker = cid to name },
                            onRefineSingleClick = { launch7bRefinement(targetUtteranceId = utt.id) }
                        )
                    }
                }
            }
        }
    }

    if (showTitleEditDialog && session != null) {
        var titleInput by remember(session!!.title) { mutableStateOf(session!!.title) }
        AlertDialog(
            onDismissRequest = { showTitleEditDialog = false },
            title = { Text("修改会话标题") },
            text = {
                OutlinedTextField(
                    value = titleInput,
                    onValueChange = { titleInput = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showTitleEditDialog = false
                        scope.launch { repository.updateSessionTitle(sessionId, titleInput) }
                    },
                    enabled = titleInput.isNotBlank()
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showTitleEditDialog = false }) { Text("取消") }
            }
        )
    }

    renamingSpeaker?.let { (cid, currentName) ->
        var nameInput by remember(cid) { mutableStateOf(currentName) }
        AlertDialog(
            onDismissRequest = { renamingSpeaker = null },
            title = { Text("重命名并锁定说话人 ($cid)") },
            text = {
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    label = { Text("说话人姓名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        renamingSpeaker = null
                        scope.launch { repository.renameSpeakerAndLock(sessionId, cid, nameInput) }
                    },
                    enabled = nameInput.isNotBlank()
                ) { Text("保存锁定") }
            },
            dismissButton = {
                TextButton(onClick = { renamingSpeaker = null }) { Text("取消") }
            }
        )
    }

    if (showRefineConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showRefineConfirmDialog = false },
            title = { Text("Hy-MT3-7B 离线上下文精校") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (detected7bVariant != null) {
                        Text("检测到离线精校权重：${detected7bVariant.file.name}（${ModelRegistry.formatBytes(detected7bVariant.sizeBytes)}）")
                        Text(
                            "精校过程严格互斥：将先卸载所有常驻语音与 1.8B 翻译模型以腾出内存，再结合「前2句 + 后1句」语境与术语表重译全篇 ${utterances.size} 句，完成后立即自动释放 7B 内存。",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Text(
                            "未检测到 Hy-MT3-7B GGUF 模型。\n请在电脑终端运行 scripts/download_and_push_hymt3_7b.ps1 下载 Hy-MT3-7B-Q4_K_M.gguf（~5.1GB）并推送到设备 mt_hymt3_7b/ 目录。",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                if (detected7bVariant != null) {
                    Button(
                        onClick = {
                            showRefineConfirmDialog = false
                            launch7bRefinement(targetUtteranceId = null)
                        }
                    ) { Text("开始 7B 精校") }
                }
            },
            dismissButton = {
                TextButton(onClick = { showRefineConfirmDialog = false }) { Text("关闭") }
            }
        )
    }

    if (showExportSheet && session != null) {
        val currentSession = session!!
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showExportSheet = false },
            sheetState = sheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "离线导出会后记录",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "所有文件均生成在本地沙盒 exports/ 目录，无云端传输。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                SessionExportFormat.entries.forEach { format ->
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                runCatching {
                                    val file = withContext(Dispatchers.IO) {
                                        SessionExporter.export(
                                            context = context,
                                            format = format,
                                            session = currentSession,
                                            utterances = utterances,
                                            speakers = speakers,
                                            pinnedEntities = pinnedEntities,
                                            attachments = attachments
                                        )
                                    }
                                    statusBanner = "已导出: ${file.name} (${(file.length() / 1024L).coerceAtLeast(1L)} KB)"
                                    showExportSheet = false
                                    runCatching {
                                        val shareIntent = SessionExporter.buildShareIntent(context, file, format)
                                        context.startActivity(Intent.createChooser(shareIntent, "分享/导出 ${file.name}"))
                                    }
                                }.onFailure { err ->
                                    statusBanner = "导出失败: ${err.message}"
                                    showExportSheet = false
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(format.label, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
        }
    }

    inspectedAttachment?.let { file ->
        AttachmentPreviewDialog(
            file = file,
            onShare = {
                runCatching {
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/*"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(intent, "分享原图 ${file.name}"))
                }
            },
            onDismiss = { inspectedAttachment = null }
        )
    }
}

@Composable
private fun ReviewAttachmentsStrip(
    attachments: List<File>,
    onClickAttachment: (File) -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "会议白板 / 议程原图附件 (${attachments.size} 张 · 点击查看大图)",
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(attachments, key = { it.absolutePath }) { file ->
                    val thumb by produceState<Bitmap?>(initialValue = null, key1 = file.absolutePath) {
                        value = withContext(Dispatchers.IO) { decodeSampledBitmap(file, maxDimPx = 220) }
                    }
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF1E293B))
                            .clickable { onClickAttachment(file) },
                        contentAlignment = Alignment.Center
                    ) {
                        val bmp = thumb
                        if (bmp != null) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = file.name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AttachmentPreviewDialog(
    file: File,
    onShare: () -> Unit,
    onDismiss: () -> Unit
) {
    val fullBmp by produceState<Bitmap?>(initialValue = null, key1 = file.absolutePath) {
        value = withContext(Dispatchers.IO) { decodeSampledBitmap(file, maxDimPx = 1600) }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color.Black.copy(alpha = 0.94f)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(16.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = file.name,
                        color = Color.White,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onShare) { Text("分享原图", color = Color(0xFF93C5FD)) }
                    TextButton(onClick = onDismiss) { Text("关闭", color = Color.White) }
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = fullBmp
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = file.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        CircularProgressIndicator(color = Color.White)
                    }
                }
            }
        }
    }
}

private fun decodeSampledBitmap(file: File, maxDimPx: Int): Bitmap? = runCatching {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, opts)
    var inSample = 1
    while ((opts.outWidth / inSample) > maxDimPx || (opts.outHeight / inSample) > maxDimPx) {
        inSample *= 2
    }
    BitmapFactory.decodeFile(
        file.absolutePath,
        BitmapFactory.Options().apply { inSampleSize = inSample }
    )
}.getOrNull()

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ReviewPinnedEntitiesBar(
    pinned: List<PinnedEntityRecord>,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onJump: (String) -> Unit,
    onDismiss: (String) -> Unit
) {
    Surface(
        tonalElevation = 1.dp,
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                modifier = Modifier.clickable(onClick = onToggleExpand)
            ) {
                Text(
                    text = if (expanded) "重点(${pinned.size}) ▾" else "重点(${pinned.size}) ▸",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
            if (expanded) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    pinned.forEach { rec ->
                        val label = buildString {
                            append(rec.normalizedDisplay)
                            if (!rec.cnyApprox.isNullOrBlank()) append(" ").append(rec.cnyApprox)
                        }
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.combinedClickable(
                                onClick = { onJump(rec.utteranceId) },
                                onLongClick = { onDismiss(rec.id) }
                            )
                        ) {
                            Text(
                                text = label,
                                fontSize = 11.sp,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            } else {
                Text(
                    text = "已折叠 ${pinned.size} 条核心实参",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReviewUtteranceCard(
    utt: UtteranceEntity,
    speaker: SpeakerEntity?,
    entities: List<DanishEntity>,
    isPlaying: Boolean,
    isHighlighted: Boolean,
    hasAudio: Boolean,
    canRefine7b: Boolean,
    onCardClick: () -> Unit,
    onSpeakerClick: (clusterId: String, currentName: String) -> Unit,
    onRefineSingleClick: () -> Unit
) {
    val spkColor = parseReviewHexColor(
        speaker?.colorHex ?: SpeakerClusteringEngine.colorForClusterId(utt.speakerClusterId),
        Color(0xFF0284C7)
    )
    val spkName = speaker?.displayName ?: SpeakerClusteringEngine.defaultDisplayName(utt.speakerClusterId)
    val border = when {
        isPlaying -> BorderStroke(2.dp, Color(0xFF059669))
        isHighlighted -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        utt.isKeywordAlerted -> BorderStroke(1.5.dp, Color(0xFFDC2626).copy(alpha = 0.7f))
        else -> null
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onCardClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isPlaying) Color(0xFF059669).copy(alpha = 0.10f)
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.50f)
        ),
        border = border
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = spkColor.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, spkColor.copy(alpha = 0.5f)),
                        modifier = Modifier.clickable { onSpeakerClick(utt.speakerClusterId, spkName) }
                    ) {
                        Text(
                            text = spkName,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = spkColor,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        text = "${formatReviewMmSs(utt.startMs)} – ${formatReviewMmSs(utt.endMs)}",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (utt.isKeywordAlerted) {
                        Text(
                            text = "点名",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFDC2626)
                        )
                    }
                }
                Text(
                    text = if (isPlaying) "播放中..." else if (hasAudio) "点按回听" else "无原声",
                    fontSize = 11.sp,
                    color = if (isPlaying) Color(0xFF059669) else MaterialTheme.colorScheme.primary
                )
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (utt.refinedTranslation.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = Color(0xFF059669).copy(alpha = 0.14f)
                    ) {
                        Text(
                            text = "Hy-MT3-7B 精校",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF059669),
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Text(
                    text = if (utt.refinedTranslation.isNotBlank()) "7B 重译此句" else "7B 精校此句",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (canRefine7b) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clickable(enabled = canRefine7b, onClick = onRefineSingleClick)
                )
            }

            Text(
                text = utt.danishCorrected,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.90f)
            )

            when {
                utt.refinedTranslation.isNotBlank() -> {
                    Text(
                        text = utt.refinedTranslation,
                        fontSize = 16.sp,
                        lineHeight = 23.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (utt.chineseTranslation.isNotBlank() && utt.chineseTranslation != utt.refinedTranslation) {
                        Text(
                            text = "1.8B 初译: ${utt.chineseTranslation}",
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                utt.translationState == TranslationStates.SAME_LANG -> {
                    Text(
                        text = "（原文即目标语 · 免译）",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                else -> {
                    Text(
                        text = utt.chineseTranslation.ifBlank { "（未完成翻译）" },
                        fontSize = 16.sp,
                        lineHeight = 23.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            if (entities.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    entities.forEach { ent ->
                        val chipColor = when (ent.type) {
                            EntityType.TIME -> Color(0xFF0284C7)
                            EntityType.WEEK_UGE -> Color(0xFF7C3AED)
                            EntityType.AMOUNT -> Color(0xFF059669)
                            EntityType.DATE -> Color(0xFF2563EB)
                            else -> Color(0xFF475569)
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = chipColor.copy(alpha = 0.12f)
                        ) {
                            Text(
                                text = ent.normalizedDisplay + (ent.cnyApprox?.let { " $it" } ?: ""),
                                fontSize = 11.sp,
                                color = chipColor,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReviewAudioPlaybackBar(
    audioFile: File?,
    sessionDurationMs: Long,
    playback: AudioPlaybackState,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSpeedSelect: (Float) -> Unit
) {
    Surface(tonalElevation = 6.dp) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
        ) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            if (audioFile == null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "当前记录仅保留文稿（M4A 原声已被清理或未生成）",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                val durMs = playback.durationMs.takeIf { it > 0L } ?: sessionDurationMs.coerceAtLeast(1_000L)
                var draggingPos by remember { mutableStateOf<Float?>(null) }
                val sliderVal = draggingPos ?: playback.positionMs.coerceIn(0L, durMs).toFloat()

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Slider(
                        value = sliderVal,
                        onValueChange = { draggingPos = it },
                        onValueChangeFinished = {
                            draggingPos?.let { target ->
                                onSeekTo(target.toLong())
                            }
                            draggingPos = null
                        },
                        valueRange = 0f..durMs.toFloat(),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = onTogglePlayPause,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                            modifier = Modifier.height(36.dp)
                        ) {
                            Text(if (playback.isPlaying) "暂停" else "播放原声", fontSize = 12.sp)
                        }

                        Text(
                            text = "${formatReviewMmSs(sliderVal.toLong())} / ${formatReviewMmSs(durMs)}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf(0.75f, 1.0f, 1.25f).forEach { spd ->
                                val selected = kotlin.math.abs(playback.speed - spd) < 0.05f
                                FilterChip(
                                    selected = selected,
                                    onClick = { onSpeedSelect(spd) },
                                    label = { Text("${spd}x", fontSize = 11.sp) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun parseReviewHexColor(hex: String, fallback: Color): Color =
    runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrDefault(fallback)
