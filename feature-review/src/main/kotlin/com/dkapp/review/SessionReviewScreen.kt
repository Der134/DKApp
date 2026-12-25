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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.dkapp.asr.CamppSpeakerEngine
import com.dkapp.asr.SpeakerClusteringEngine
import com.dkapp.audio.AudioPlaybackState
import com.dkapp.audio.SessionAudioPlayer
import com.dkapp.audio.VoiceprintAudioTrimmer
import com.dkapp.audio.WavAudioLoader
import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PinnedEntityRecord
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.RecoveryStates
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.repo.RecordingSegmentAuditor
import com.dkapp.data.device.DeviceProfile
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.export.SessionExportFormat
import com.dkapp.data.export.SessionExporter
import com.dkapp.data.export.ZipAudioArchiveStatus
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.model.ModelSlot
import com.dkapp.data.prefs.AppPreferences
import com.dkapp.data.repo.SessionRepository
import com.dkapp.data.summary.MeetingSummaryDocument
import com.dkapp.data.summary.SessionSummaryExporter
import com.dkapp.data.summary.SessionSummaryStore
import com.dkapp.review.summary.OfflineMeetingSummaryCoordinator
import com.dkapp.review.summary.OfflineSummaryResult
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.HyMt3Engine
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.TrilingualLanguageRouter
import com.dkapp.nlp.DanishEntity
import com.dkapp.nlp.DanishEntityEngine
import com.dkapp.ui.DkEntityPill
import com.dkapp.ui.DkRenderThrottlePolicy
import com.dkapp.ui.DkShimmerProgressBar
import com.dkapp.ui.DkTappableWordText
import com.dkapp.ui.DkTheme
import com.dkapp.ui.DkType
import com.dkapp.ui.LocalRenderThrottlePolicy
import com.dkapp.ui.WordTapEvent
import com.dkapp.ui.consumeUpwardSheetOverscroll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 复盘页分段语向展示与未知语向列表截断控制辅助器（C11）：
 * 逐句读取分段自身语向，避免整场语向覆盖单句标签与实体提取，并支持展开第 6 条及后续未知段。
 */
object ReviewSegmentDisplayHelper {
    const val DEFAULT_UNKNOWN_LANG_PREVIEW_COUNT = 5

    fun shouldExtractDanishEntities(utt: UtteranceEntity): Boolean {
        return SpokenLanguage.fromCodeOrNull(utt.sourceLang) == SpokenLanguage.DA
    }

    fun resolveUtteranceIsLatin(
        text: String,
        utteranceSourceLangCode: String?,
        sessionSourceLangCode: String?
    ): Boolean {
        val segmentSource = SpokenLanguage.fromCodeOrNull(utteranceSourceLangCode)
        return when (segmentSource) {
            SpokenLanguage.ZH -> false
            SpokenLanguage.DA, SpokenLanguage.EN -> true
            SpokenLanguage.ZH_EN_AUTO, null -> {
                val fallback = SpokenLanguage.fromCode(sessionSourceLangCode ?: "", SpokenLanguage.DA)
                TrilingualLanguageRouter.detectDominantLanguage(text, fallback) != SpokenLanguage.ZH
            }
        }
    }

    fun formatUtteranceLangLabel(
        sourceLangCode: String?,
        targetLangCode: String?,
        isSameLang: Boolean,
        isEnglish: Boolean
    ): String {
        val src = SpokenLanguage.fromCodeOrNull(sourceLangCode)
        val dst = SpokenLanguage.fromCodeOrNull(targetLangCode)
        val srcText = src?.let(::shortLangCode) ?: if (isEnglish) "Unknown" else "未知"
        return when {
            isSameLang || (src != null && dst == src) -> srcText
            dst != null -> "$srcText→${shortLangCode(dst)}"
            else -> srcText
        }
    }

    fun <T> selectVisibleUnknownLangItems(
        items: List<T>,
        expanded: Boolean,
        previewCount: Int = DEFAULT_UNKNOWN_LANG_PREVIEW_COUNT
    ): List<T> {
        if (expanded || items.size <= previewCount) return items
        return items.take(previewCount)
    }

    private fun shortLangCode(lang: SpokenLanguage): String = when (lang) {
        SpokenLanguage.DA -> "DA"
        SpokenLanguage.EN -> "EN"
        SpokenLanguage.ZH -> "ZH"
        SpokenLanguage.ZH_EN_AUTO -> "ZH/EN"
    }
}

/**
 * 会后复盘与多格式导出详情页（P4 编辑式双层排版 + 7B 流光进度 + 白板胶片条灯箱）：
 * - 点击任意语句毫秒级跳转并回放 M4A 原声，支持 0.75x / 1.0x / 1.25x 倍速与进度条拖拽；
 * - Hy-MT3-7B 精校译文为主层，1.8B 初译可选对照为次层，支持单句重译、HAC 全局声纹重聚与四格式导出。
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
    onBack: () -> Unit,
    initialUtteranceId: String? = null,
    deviceProfile: DeviceProfile? = null,
    embeddedInDualPane: Boolean = false,
    isLiveRecordingActive: Boolean = false,
    onRefinementCompleted: (String) -> Unit = {},
    onRetryPendingCatchUp: (String) -> Unit = {},
    onAssignPendingRangeLanguage: (sessionId: String, rangeId: String, sourceLang: SpokenLanguage) -> Unit = { _, _, _ -> },
    engineArbiter: EngineExclusiveArbiter? = null,
    summaryStore: SessionSummaryStore? = null,
    summaryCoordinator: OfflineMeetingSummaryCoordinator? = null,
    onLookupWord: (
        event: WordTapEvent,
        sessionId: String,
        utteranceId: String,
        startMs: Long,
        endMs: Long,
        sourceSentence: String
    ) -> Unit = { _, _, _, _, _, _ -> }
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isFrozen = !lifecycleState.isAtLeast(Lifecycle.State.RESUMED)

    val session by repository.observeSession(sessionId).collectAsState(initial = null)
    val utterances by repository.observeUtterances(sessionId).collectAsState(initial = emptyList())
    val speakers by repository.observeSpeakers(sessionId).collectAsState(initial = emptyList())
    val pinnedEntities by repository.observePinnedEntities(sessionId).collectAsState(initial = emptyList())
    val allPendingRanges by repository.observePendingAudioRanges(sessionId).collectAsState(initial = emptyList())
    val playback by audioPlayer.state.collectAsState()

    var selectedSpeakerFilter by remember(sessionId) { mutableStateOf<String?>(null) }
    var isPinnedExpanded by remember(sessionId) { mutableStateOf(true) }
    var showAllUnknownLangItems by remember(sessionId) { mutableStateOf(false) }
    var showInitialDraft by remember(sessionId) { mutableStateOf(true) }
    var highlightedUtteranceId by remember(sessionId) { mutableStateOf<String?>(null) }
    var statusBanner by remember(sessionId) { mutableStateOf<String?>(null) }
    var isRefining by remember(sessionId) { mutableStateOf(false) }
    var showReclusterSheet by remember(sessionId) { mutableStateOf(false) }
    var reclusterProgressText by remember(sessionId) { mutableStateOf<String?>(null) }

    var showTitleEditDialog by remember(sessionId) { mutableStateOf(false) }
    var renamingSpeaker by remember(sessionId) { mutableStateOf<Pair<String, String>?>(null) }
    var showExportSheet by remember(sessionId) { mutableStateOf(false) }
    var showPlanBSummarySheet by remember(sessionId) { mutableStateOf(false) }
    var planBSummaryDoc by remember(sessionId) { mutableStateOf<MeetingSummaryDocument?>(null) }
    var planBPendingDoc by remember(sessionId) { mutableStateOf<MeetingSummaryDocument?>(null) }
    var planBPendingDigest by remember(sessionId) { mutableStateOf<String?>(null) }
    var planBExistingDigest by remember(sessionId) { mutableStateOf<String?>(null) }
    var planBDiffSummary by remember(sessionId) { mutableStateOf<String?>(null) }
    var planBLastModelInfo by remember(sessionId) { mutableStateOf<String?>(null) }
    var isPlanBSummaryRunning by remember(sessionId) { mutableStateOf(false) }
    var planBSummaryStatus by remember(sessionId) { mutableStateOf<String?>(null) }
    LaunchedEffect(sessionId, summaryStore, showPlanBSummarySheet) {
        if (summaryStore != null) {
            val loaded = withContext(Dispatchers.IO) {
                val confirmed = runCatching { summaryStore.load(sessionId) }.getOrNull()
                val pending = runCatching { summaryStore.loadPending(sessionId) }.getOrNull()
                val cDigest = runCatching { summaryStore.sha256Of(sessionId) }.getOrNull()
                val pDigest = runCatching { summaryStore.sha256PendingOf(sessionId) }.getOrNull()
                listOf(confirmed, pending, cDigest, pDigest)
            }
            val confirmed = loaded[0] as MeetingSummaryDocument?
            val pending = loaded[1] as MeetingSummaryDocument?
            planBSummaryDoc = confirmed
            planBPendingDoc = pending
            planBExistingDigest = loaded[2] as String?
            planBPendingDigest = loaded[3] as String?
            planBDiffSummary = pending?.let { OfflineMeetingSummaryCoordinator.buildDiffSummary(confirmed, it) }
        }
    }
    var showRefineConfirmDialog by remember(sessionId) { mutableStateOf(false) }
    var refinementProgress by remember(sessionId) { mutableStateOf(RefinementProgress()) }
    var refinementJob by remember(sessionId) { mutableStateOf<Job?>(null) }
    val prefRefine7b = preferences.current().preferredRefine7bQuant
        .takeIf { !it.equals("AUTO", ignoreCase = true) }
        ?: deviceProfile?.defaultRefine7bQuant
    val detected7bVariant = remember(sessionId, showRefineConfirmDialog, prefRefine7b) {
        registry.resolvePreferredRefine7bGguf(prefRefine7b)
    }

    val sessionRefiner = remember(context, repository, registry, preferences, mtEngine, deviceProfile, onRefinementCompleted, engineArbiter) {
        OfflineSessionRefiner(
            context = context,
            repository = repository,
            registry = registry,
            preferences = preferences,
            mtEngine = mtEngine,
            releaseLiveEngines = onReleaseLiveEngines,
            deviceProfile = deviceProfile,
            onRefinementCompleted = onRefinementCompleted,
            engineArbiter = engineArbiter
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

    DisposableEffect(sessionId) {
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

    LaunchedEffect(initialUtteranceId, utterances.size) {
        val targetId = initialUtteranceId
        if (!targetId.isNullOrBlank() && utterances.isNotEmpty()) {
            val idx = utterances.indexOfFirst { it.id == targetId }
            if (idx >= 0) {
                selectedSpeakerFilter = null
                highlightedUtteranceId = targetId
                listState.animateScrollToItem(idx)
            }
        }
    }

    val speakerMap = remember(speakers) { speakers.associateBy { it.clusterId } }
    val entitiesByUttId = remember(utterances) {
        utterances.mapNotNull { utt ->
            if (ReviewSegmentDisplayHelper.shouldExtractDanishEntities(utt)) {
                utt.id to DanishEntityEngine.extractEntities(utt.danishCorrected)
            } else {
                null
            }
        }.toMap()
    }
    val filteredUtterances = remember(utterances, selectedSpeakerFilter) {
        val f = selectedSpeakerFilter
        if (f == null) utterances else utterances.filter { it.speakerClusterId == f }
    }
    val audioFile = remember(session?.audioPath) {
        session?.audioPath?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
    }
    val attachments = remember(sessionId) { repository.listSessionAttachments(sessionId) }
    val hasRawSegmentsOnDisk by produceState(
        initialValue = false,
        key1 = sessionId,
        key2 = session?.recoveryState,
        key3 = session?.endedAt
    ) {
        value = withContext(Dispatchers.IO) {
            val segDir = File(context.filesDir, "sessions/$sessionId/segments")
            if (!segDir.exists() || !segDir.isDirectory) {
                false
            } else {
                val regex = Regex("seg_[0-9]{6,}\\.m4a")
                segDir.listFiles().orEmpty().any { it.isFile && it.length() > 0L && regex.matches(it.name) }
            }
        }
    }
    var inspectedAttachment by remember(sessionId) { mutableStateOf<File?>(null) }
    val refinedCount = remember(utterances) { utterances.count { it.refinedTranslation.isNotBlank() } }

    fun runGlobalHacRefinement(
        targetSpeakerCount: Int? = null,
        reextractFromM4a: Boolean = false
    ) {
        if (isRefining) return
        scope.launch {
            isRefining = true
            statusBanner = null
            var camppLoaded = false
            val spkDir = registry.resolveSlotDir(ModelSlot.SPEAKER)
            try {
                if (reextractFromM4a && audioFile != null && utterances.isNotEmpty()) {
                    val updatedBlobs = LinkedHashMap<String, ByteArray?>(utterances.size)
                    withContext(Dispatchers.Default) {
                        for ((idx, u) in utterances.withIndex()) {
                            reclusterProgressText = s.reviewReclusterProgressFmt.format(idx + 1, utterances.size)
                            val samples = WavAudioLoader.decodeFileWindowTo16kMono(audioFile, u.startMs, u.endMs)
                            val trim = VoiceprintAudioTrimmer.trimLeadingTrailingSilence(samples, sampleRate = 16_000)
                            if (trim.eligibleForVoiceprint) {
                                val res = runCatching {
                                    camppEngine.extractEmbedding(spkDir, trim.samples, 16_000, numThreads = 2)
                                }.getOrNull()
                                val emb = res?.embedding
                                if (emb != null) {
                                    camppLoaded = true
                                    updatedBlobs[u.id] = SpeakerClusteringEngine.floatArrayToBytes(emb)
                                } else {
                                    updatedBlobs[u.id] = null
                                }
                            } else {
                                updatedBlobs[u.id] = null
                            }
                        }
                    }
                    repository.updateUtteranceEmbeddingsBatch(updatedBlobs)
                }
                val hacRes = repository.refineSessionSpeakersWithHac(
                    sessionId = sessionId,
                    targetSpeakerCount = targetSpeakerCount
                )
                selectedSpeakerFilter = null
                statusBanner = s.reviewReclusterDoneFmt.format(hacRes.speakers.size, hacRes.elapsedMs)
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                statusBanner = "${s.reviewReclusterFailPrefix}${err.message}"
            } finally {
                if (camppLoaded) {
                    runCatching { camppEngine.release() }
                }
                reclusterProgressText = null
                isRefining = false
            }
        }
    }

    val activeThrottlePolicy = if (refinementProgress.isRunning) {
        DkRenderThrottlePolicy(minFrameIntervalMs = 33L)
    } else {
        LocalRenderThrottlePolicy.current
    }
    CompositionLocalProvider(LocalRenderThrottlePolicy provides activeThrottlePolicy) {
    Scaffold(
        containerColor = c.bg,
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(c.s1)
                    .then(if (embeddedInDualPane) Modifier else Modifier.statusBarsPadding())
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    if (!embeddedInDualPane) {
                        Text(
                            text = s.reviewBackHistory,
                            style = DkType.meta.copy(fontSize = 13.sp),
                            color = c.inkSecondary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClick = onBack)
                                .padding(horizontal = 4.dp, vertical = 6.dp)
                        )
                    } else {
                        Spacer(Modifier.width(1.dp))
                    }
                    if (session?.isRefinedBy7b == true) {
                        Text(
                            text = s.reviewRefinedBadgeFmt.format(refinedCount, utterances.size),
                            style = DkType.monoMeta.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                            color = c.accent
                        )
                    }
                }

                Text(
                    text = session?.title ?: s.reviewLoading,
                    fontFamily = FontFamily.Serif,
                    fontSize = 23.sp,
                    lineHeight = 29.sp,
                    color = c.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable(enabled = session != null) { showTitleEditDialog = true }
                )

                val sMeta = session
                if (sMeta != null) {
                    Text(
                        text = s.reviewMetaFmt.format(formatReviewMmSs(sMeta.durationMs), speakers.size.coerceAtLeast(1), utterances.size),
                        style = DkType.monoMeta.copy(fontSize = 12.sp),
                        color = c.inkMuted
                    )
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    session?.let { curSess ->
                        OutlinedButton(
                            onClick = { scope.launch { repository.toggleStarred(curSess.id, !curSess.isStarred) } },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            border = BorderStroke(1.dp, if (curSess.isStarred) c.accent else c.pillBorder),
                            modifier = Modifier.heightIn(min = 38.dp)
                        ) {
                            Text(
                                text = if (curSess.isStarred) s.historyStarred else s.historyStar,
                                fontSize = 12.sp,
                                color = if (curSess.isStarred) c.accent else c.inkSecondary
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = { showReclusterSheet = true },
                        enabled = !isRefining && !refinementProgress.isRunning && utterances.isNotEmpty(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        border = BorderStroke(1.dp, c.pillBorder),
                        modifier = Modifier.heightIn(min = 38.dp)
                    ) {
                        Text(if (isRefining) s.reviewReclusteringBtn else s.reviewReclusterBtn, fontSize = 12.sp, color = c.inkSecondary)
                    }
                    OutlinedButton(
                        onClick = { showRefineConfirmDialog = true },
                        enabled = !refinementProgress.isRunning && utterances.isNotEmpty(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        border = BorderStroke(1.dp, c.accent.copy(alpha = 0.45f)),
                        modifier = Modifier.heightIn(min = 38.dp)
                    ) {
                        Text(
                            text = if (refinementProgress.isRunning) s.reviewRefining7bBtn else s.reviewRefine7bBtn,
                            fontSize = 12.sp,
                            color = c.accent
                        )
                    }
                    if (summaryCoordinator != null) {
                        OutlinedButton(
                            onClick = { showPlanBSummarySheet = true },
                            enabled = !isPlanBSummaryRunning && !refinementProgress.isRunning && utterances.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            border = BorderStroke(1.dp, c.pillBorder),
                            modifier = Modifier.heightIn(min = 38.dp)
                        ) {
                            Text(
                                text = if (s.isEnglish) "Summary(B)" else "整场摘要(B)",
                                fontSize = 12.sp,
                                color = c.ink
                            )
                        }
                    }
                    Button(
                        onClick = { showExportSheet = true },
                        enabled = session != null,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = c.ink, contentColor = c.bg),
                        modifier = Modifier.heightIn(min = 38.dp)
                    ) {
                        Text(s.reviewExportBtn, fontSize = 12.sp, fontWeight = FontWeight.Medium)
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
                .background(c.bg)
                .padding(innerPadding)
        ) {
            val activeMessage = statusBanner ?: playback.errorMessage
            if (!activeMessage.isNullOrBlank()) {
                Surface(
                    color = c.s2,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(activeMessage, fontSize = 12.sp, color = c.inkSecondary, modifier = Modifier.weight(1f))
                        TextButton(
                            onClick = { statusBanner = null },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) { Text(s.close, fontSize = 12.sp, color = c.accent) }
                    }
                }
            }

            if (isRefining) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = c.accent)
                    Text(reclusterProgressText ?: s.reviewReclusteringNotice, fontSize = 12.sp, color = c.inkSecondary)
                }
            }

            // R04 复盘页轻量内联入口：仅在存在待处理/缺口区间或非完整恢复态时展示，不改动正常会话界面
            val pendingAudioItems = allPendingRanges.filter { it.processingState == ProcessingStates.PENDING_AUDIO }
            val gapItems = allPendingRanges.filter {
                it.processingState == ProcessingStates.BLANK_OR_FAILED &&
                    RecordingSegmentAuditor.isLossGapReason(it.reason)
            }
            val recoveryStateNow = session?.recoveryState
            val showRecoveryCard = pendingAudioItems.isNotEmpty() || gapItems.isNotEmpty() ||
                hasRawSegmentsOnDisk ||
                recoveryStateNow == RecoveryStates.RECOVERED_PARTIAL ||
                recoveryStateNow == RecoveryStates.PENDING_RECOVERY ||
                recoveryStateNow == RecoveryStates.FAILED
            if (showRecoveryCard) {
                Surface(
                    color = c.s2,
                    border = BorderStroke(0.5.dp, c.divider),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val titleText = when (recoveryStateNow) {
                                RecoveryStates.RECOVERED_PARTIAL -> if (s.isEnglish) {
                                    if (gapItems.isNotEmpty()) {
                                        "Main audio unverified · ${gapItems.size} known gap(s) (raw segments kept)"
                                    } else {
                                        "Main audio coverage unverified (raw segments kept)"
                                    }
                                } else {
                                    if (gapItems.isNotEmpty()) {
                                        "主文件有效覆盖未核实 · 已知缺口 ${gapItems.size} 处（封口原段已保留）"
                                    } else {
                                        "主文件有效覆盖未核实（封口原段已保留）"
                                    }
                                }
                                RecoveryStates.PENDING_RECOVERY -> if (s.isEnglish) {
                                    "Recording pending recovery · unverified (raw segments kept)"
                                } else {
                                    "录音待恢复 · 覆盖未核实（封口原段已保留）"
                                }
                                RecoveryStates.FAILED -> if (s.isEnglish) {
                                    "Recording recovery failed (transcript & available segments kept)"
                                } else {
                                    "录音恢复失败（既有字幕与可用原段已保留）"
                                }
                                else -> if (hasRawSegmentsOnDisk && pendingAudioItems.isEmpty() && gapItems.isEmpty()) {
                                    if (s.isEnglish) {
                                        "Raw segments retained (main audio coverage unverified)"
                                    } else {
                                        "存在封口原段（主文件覆盖未核实）"
                                    }
                                } else {
                                    "待补识别音频 ${pendingAudioItems.size} 段" + if (gapItems.isNotEmpty()) " · 缺口 ${gapItems.size} 处" else ""
                                }
                            }
                            Text(
                                text = titleText,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.ink,
                                modifier = Modifier.weight(1f)
                            )
                            if (pendingAudioItems.isNotEmpty()) {
                                OutlinedButton(
                                    onClick = {
                                        onRetryPendingCatchUp(sessionId)
                                        statusBanner = "已登记待处理音频补识别任务"
                                    },
                                    enabled = !isLiveRecordingActive,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.heightIn(min = 34.dp)
                                ) {
                                    Text("重试补处理", fontSize = 11.5.sp, color = c.accent)
                                }
                            }
                        }
                        if (hasRawSegmentsOnDisk ||
                            recoveryStateNow == RecoveryStates.RECOVERED_PARTIAL ||
                            recoveryStateNow == RecoveryStates.PENDING_RECOVERY
                        ) {
                            Text(
                                text = if (s.isEnglish) {
                                    "Main audio is unverified for full coverage. Export path: Export -> ZIP (saves under exports/ with raw segments, sample ranges, and gap notes)."
                                } else {
                                    "提示：当前主文件有效覆盖未核实。导出路径：点击右上「导出 → ZIP」（保存至应用目录 exports/，将一并携带封口原段、采样区间与缺口说明）。"
                                },
                                fontSize = 11.5.sp,
                                color = c.inkMuted
                            )
                        }
                        val unknownLangItems = pendingAudioItems.filter { SpokenLanguage.fromCodeOrNull(it.sourceLang) == null }
                        if (unknownLangItems.isNotEmpty()) {
                            val visibleUnknownItems = ReviewSegmentDisplayHelper.selectVisibleUnknownLangItems(
                                items = unknownLangItems,
                                expanded = showAllUnknownLangItems
                            )
                            val hiddenUnknownCount = (unknownLangItems.size - visibleUnknownItems.size).coerceAtLeast(0)
                            val unknownLangScrollState = rememberScrollState()
                            Text(
                                text = if (s.isEnglish) {
                                    "The ${unknownLangItems.size} segment(s) below have unknown language; assign one to queue catch-up (confirmed segments are unaffected):"
                                } else {
                                    "以下 ${unknownLangItems.size} 段语向未知，请手动指定后自动补识别（不会影响其他已确认片段）："
                                },
                                fontSize = 11.5.sp,
                                color = c.inkMuted
                            )
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(
                                        if (showAllUnknownLangItems &&
                                            unknownLangItems.size > ReviewSegmentDisplayHelper.DEFAULT_UNKNOWN_LANG_PREVIEW_COUNT
                                        ) {
                                            Modifier
                                                .heightIn(max = 260.dp)
                                                .verticalScroll(unknownLangScrollState)
                                        } else {
                                            Modifier
                                        }
                                    ),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                visibleUnknownItems.forEach { r ->
                                    key(r.id) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "${formatReviewMmSs(r.startMs)}–${formatReviewMmSs(r.endMs)}",
                                                style = DkType.monoMeta.copy(fontSize = 11.5.sp),
                                                color = c.inkSecondary
                                            )
                                            listOf(SpokenLanguage.DA to "DA", SpokenLanguage.EN to "EN", SpokenLanguage.ZH to "ZH").forEach { (lang, label) ->
                                                FilterChip(
                                                    selected = false,
                                                    enabled = !isLiveRecordingActive,
                                                    onClick = {
                                                        onAssignPendingRangeLanguage(sessionId, r.id, lang)
                                                        statusBanner = if (s.isEnglish) {
                                                            "Assigned ${formatReviewMmSs(r.startMs)}–${formatReviewMmSs(r.endMs)} as $label and queued catch-up"
                                                        } else {
                                                            "已将 ${formatReviewMmSs(r.startMs)}–${formatReviewMmSs(r.endMs)} 设为 $label 并入队补识别"
                                                        }
                                                    },
                                                    label = { Text(label, fontSize = 11.sp) }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (unknownLangItems.size > ReviewSegmentDisplayHelper.DEFAULT_UNKNOWN_LANG_PREVIEW_COUNT) {
                                TextButton(
                                    onClick = { showAllUnknownLangItems = !showAllUnknownLangItems },
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                    modifier = Modifier.heightIn(min = 32.dp)
                                ) {
                                    Text(
                                        text = if (showAllUnknownLangItems) {
                                            if (s.isEnglish) "Collapse to first 5" else "收起（仅显示前 5 段）"
                                        } else {
                                            if (s.isEnglish) {
                                                "Show all ${unknownLangItems.size} ($hiddenUnknownCount more)"
                                            } else {
                                                "展开全部 ${unknownLangItems.size} 段（另有 $hiddenUnknownCount 段）"
                                            }
                                        },
                                        fontSize = 11.5.sp,
                                        color = c.accent
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (refinementProgress.isRunning) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(c.s2)
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (s.isEnglish) {
                                s.reviewRefineRunningDefault
                            } else {
                                refinementProgress.statusMessage.ifBlank { s.reviewRefineRunningDefault }
                            },
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = c.ink,
                            modifier = Modifier.weight(1f)
                        )
                        if (refinementProgress.totalCount > 0) {
                            Text(
                                text = "${refinementProgress.currentIndex}/${refinementProgress.totalCount}",
                                style = DkType.monoMeta.copy(fontSize = 12.sp),
                                color = c.accent,
                                modifier = Modifier.padding(horizontal = 8.dp)
                            )
                        }
                        TextButton(
                            onClick = {
                                refinementJob?.cancel()
                                refinementProgress = RefinementProgress(isRunning = false)
                                statusBanner = s.reviewRefineCancelled
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(s.cancel, fontSize = 12.sp, color = c.warm)
                        }
                    }
                    DkShimmerProgressBar(
                        progress = if (refinementProgress.totalCount > 0) {
                            refinementProgress.currentIndex.toFloat() / refinementProgress.totalCount.toFloat()
                        } else null,
                        frozen = isFrozen,
                        accent = c.accent,
                        track = c.divider
                    )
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
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = selectedSpeakerFilter == null,
                        onClick = { selectedSpeakerFilter = null },
                        label = { Text(s.reviewAllSpeakersFmt.format(utterances.size), fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = c.accent.copy(alpha = 0.22f),
                            selectedLabelColor = c.ink
                        )
                    )
                    speakers.forEach { spk ->
                        val count = utterances.count { it.speakerClusterId == spk.clusterId }
                        FilterChip(
                            selected = selectedSpeakerFilter == spk.clusterId,
                            onClick = {
                                selectedSpeakerFilter = if (selectedSpeakerFilter == spk.clusterId) null else spk.clusterId
                            },
                            label = { Text("${spk.displayName} ($count)", fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = c.accent.copy(alpha = 0.22f),
                                selectedLabelColor = c.ink
                            )
                        )
                    }
                    selectedSpeakerFilter?.let { cid ->
                        val currentName = speakerMap[cid]?.displayName ?: SpeakerClusteringEngine.defaultDisplayName(cid)
                        TextButton(
                            onClick = { renamingSpeaker = cid to currentName },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(s.reviewRenameBtn, fontSize = 12.sp, color = c.accent)
                        }
                    }
                }
            }

            if (utterances.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = s.reviewLineByLineHeader,
                        style = DkType.meta.copy(fontSize = 12.sp, letterSpacing = 1.4.sp),
                        color = c.inkMuted
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.clickable { showInitialDraft = !showInitialDraft }
                    ) {
                        Text(
                            text = s.reviewShowDraftToggle,
                            fontSize = 12.sp,
                            color = c.inkSecondary
                        )
                        Switch(
                            checked = showInitialDraft,
                            onCheckedChange = { showInitialDraft = it }
                        )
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
                        text = if (utterances.isEmpty()) s.reviewEmptySession else s.reviewEmptyFilter,
                        color = c.inkMuted
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    val lastIdx = filteredUtterances.lastIndex
                    itemsIndexed(filteredUtterances, key = { _, it -> it.id }) { idx, utt ->
                        val isPlayingThis = playback.isPlaying &&
                            audioFile != null &&
                            playback.activeFilePath == audioFile.absolutePath &&
                            playback.positionMs in utt.startMs..utt.endMs.coerceAtLeast(utt.startMs + 250L)
                        ReviewUtteranceRow(
                            utt = utt,
                            speaker = speakerMap[utt.speakerClusterId],
                            sourceLangCode = session?.sourceLang,
                            entities = entitiesByUttId[utt.id].orEmpty(),
                            showInitialDraft = showInitialDraft,
                            isPlaying = isPlayingThis,
                            isHighlighted = highlightedUtteranceId == utt.id,
                            hasAudio = audioFile != null,
                            canRefine7b = !refinementProgress.isRunning && utt.danishCorrected.isNotBlank(),
                            onRowClick = {
                                if (audioFile != null) {
                                    audioPlayer.seekAndPlay(audioFile, utt.startMs)
                                } else {
                                    statusBanner = s.reviewNoAudioToast
                                }
                            },
                            onSpeakerClick = { cid, name -> renamingSpeaker = cid to name },
                            onRefineSingleClick = { launch7bRefinement(targetUtteranceId = utt.id) },
                            onWordTap = { ev ->
                                onLookupWord(
                                    ev,
                                    sessionId,
                                    utt.id,
                                    utt.startMs,
                                    utt.endMs,
                                    utt.danishCorrected
                                )
                            }
                        )
                        if (idx < lastIdx) {
                            HorizontalDivider(
                                modifier = Modifier.padding(top = 14.dp),
                                thickness = 0.5.dp,
                                color = c.divider
                            )
                        }
                    }
                }
            }
        }
    }

    if (showTitleEditDialog && session != null) {
        var titleInput by remember(session!!.title) { mutableStateOf(session!!.title) }
        AlertDialog(
            onDismissRequest = { showTitleEditDialog = false },
            title = { Text(s.reviewEditTitleDialog) },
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
                ) { Text(s.save) }
            },
            dismissButton = {
                TextButton(onClick = { showTitleEditDialog = false }) { Text(s.cancel) }
            }
        )
    }

    renamingSpeaker?.let { (cid, currentName) ->
        var nameInput by remember(cid) { mutableStateOf(currentName) }
        AlertDialog(
            onDismissRequest = { renamingSpeaker = null },
            title = { Text(s.reviewRenameSpeakerTitleFmt.format(cid)) },
            text = {
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    label = { Text(s.reviewSpeakerNameLabel) },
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
                ) { Text(s.reviewSaveLockBtn) }
            },
            dismissButton = {
                TextButton(onClick = { renamingSpeaker = null }) { Text(s.cancel) }
            }
        )
    }

    if (showRefineConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showRefineConfirmDialog = false },
            title = { Text(s.reviewRefineDialogTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isLiveRecordingActive) {
                        Text(
                            text = s.reviewRefineLiveRecordingWarning,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = c.warm
                        )
                    }
                    if (detected7bVariant != null) {
                        Text(s.reviewRefineDetectedFmt.format(detected7bVariant.file.name, ModelRegistry.formatBytes(detected7bVariant.sizeBytes)))
                        Text(
                            s.reviewRefineExplainFmt.format(utterances.size),
                            fontSize = 12.sp,
                            color = c.inkMuted
                        )
                    } else {
                        Text(
                            s.reviewRefineMissing7b,
                            fontSize = 13.sp,
                            color = c.warm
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
                    ) { Text(s.reviewStartRefineBtn) }
                }
            },
            dismissButton = {
                TextButton(onClick = { showRefineConfirmDialog = false }) { Text(s.close) }
            }
        )
    }

    if (showReclusterSheet) {
        val reclusterSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        var selectedCount by remember(showReclusterSheet) { mutableStateOf<Int?>(null) }
        val hasMissingBlobs = remember(utterances) { utterances.any { it.embeddingBlob == null } }
        var reextractM4a by remember(showReclusterSheet, audioFile) {
            mutableStateOf(audioFile != null && hasMissingBlobs)
        }
        ModalBottomSheet(
            onDismissRequest = { showReclusterSheet = false },
            sheetState = reclusterSheetState,
            modifier = Modifier.statusBarsPadding(),
            containerColor = c.s1,
            contentColor = c.ink,
            contentWindowInsets = { WindowInsets.navigationBars }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .consumeUpwardSheetOverscroll()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp)
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = s.reviewReclusterDialogTitle,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = c.ink
                    )
                    TextButton(onClick = { showReclusterSheet = false }) {
                        Text(s.cancel, color = c.inkMuted)
                    }
                }

                Text(
                    text = s.reviewReclusterCountLabel,
                    fontSize = 12.5.sp,
                    color = c.inkSecondary
                )

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val countOptions: List<Int?> = listOf(null, 2, 3, 4, 5)
                    countOptions.forEach { k ->
                        val isSel = selectedCount == k
                        FilterChip(
                            selected = isSel,
                            onClick = { selectedCount = k },
                            label = {
                                Text(
                                    text = if (k == null) s.reviewReclusterAuto else s.reviewReclusterCountFmt.format(k),
                                    fontSize = 13.sp
                                )
                            }
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = c.s2,
                    border = BorderStroke(0.5.dp, c.divider),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = s.reviewReclusterFromM4aToggle,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (audioFile != null) c.ink else c.inkMuted
                            )
                            Text(
                                text = if (audioFile != null) s.reviewReclusterFromM4aHint else s.reviewNoAudioToast,
                                fontSize = 11.5.sp,
                                color = c.inkMuted
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Switch(
                            checked = reextractM4a && audioFile != null,
                            enabled = audioFile != null,
                            onCheckedChange = { reextractM4a = it }
                        )
                    }
                }

                Button(
                    onClick = {
                        val k = selectedCount
                        val doReextract = reextractM4a && audioFile != null
                        showReclusterSheet = false
                        runGlobalHacRefinement(targetSpeakerCount = k, reextractFromM4a = doReextract)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 46.dp)
                ) {
                    Text(s.reviewReclusterStartBtn, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }

    if (showPlanBSummarySheet && summaryCoordinator != null) {
        val planBSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val uttById = remember(utterances) { utterances.associateBy { it.id } }
        fun formatRefIds(ids: List<String>): String {
            if (ids.isEmpty()) return "无"
            return ids.joinToString("、") { id ->
                val u = uttById[id]
                if (u != null) {
                    val sec = (u.startMs / 1000L).coerceAtLeast(0L)
                    "$id (${sec / 60L}:${(sec % 60L).toString().padStart(2, '0')})"
                } else {
                    id
                }
            }
        }
        ModalBottomSheet(
            onDismissRequest = { showPlanBSummarySheet = false },
            sheetState = planBSheetState,
            containerColor = c.s2,
            contentColor = c.ink
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 580.dp)
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "整场会议摘要（Plan B，独立于逐句 7B 精校）",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.ink
                )
                Text(
                    text = "已确认摘要存储于 summaries/<sessionId>.summary.json；待核草稿独立存于 .summary.pending.json，绝不覆盖此前确认稿，不修改 Room 原记录或四格式导出。",
                    fontSize = 12.sp,
                    color = c.inkMuted
                )
                planBSummaryStatus?.let { msg ->
                    Text(text = msg, fontSize = 12.sp, color = c.accent)
                }
                val confirmedDoc = planBSummaryDoc
                val pendingDoc = planBPendingDoc
                val displayDoc = pendingDoc ?: confirmedDoc
                if (pendingDoc != null) {
                    val gateOk = pendingDoc.auditReport.passedStrictGate &&
                        pendingDoc.auditReport.missingCommitmentCoverageCount == 0
                    Text(
                        text = if (gateOk) {
                            if (confirmedDoc != null) {
                                "状态：新草稿已通过严格校验，等待显式确认替换（原已确认摘要尚未被覆盖）"
                            } else {
                                "状态：新草稿已通过严格校验，等待显式确认为已确认摘要"
                            }
                        } else if (confirmedDoc != null) {
                            "状态：待核 / 未通过严格校验（已保留此前已确认摘要，下方展示最新待核草稿）"
                        } else {
                            "状态：待核 / 未通过严格校验（禁止作为已确认摘要导出）"
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.accent
                    )
                    planBDiffSummary?.takeIf { it.isNotBlank() }?.let { diff ->
                        Text(text = diff, fontSize = 12.sp, color = c.inkSecondary)
                    }
                    val digestText = buildString {
                        planBPendingDigest?.let { append("待确认SHA-256: ${it.take(12)}…") }
                        planBExistingDigest?.let {
                            if (isNotEmpty()) append(" | ")
                            append("原确认SHA-256: ${it.take(12)}…")
                        }
                        planBLastModelInfo?.let {
                            if (isNotEmpty()) append("\n")
                            append(it)
                        }
                    }
                    if (digestText.isNotBlank()) {
                        Text(text = digestText, fontSize = 11.5.sp, color = c.inkMuted)
                    }
                } else if (confirmedDoc != null && confirmedDoc.auditReport.passedStrictGate) {
                    Text(
                        text = "状态：已确认（通过严格回指与覆盖校验）",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.ink
                    )
                } else if (confirmedDoc != null) {
                    Text(
                        text = "状态：待核（未通过严格校验，禁止导出为已确认 summary.md）",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.accent
                    )
                }
                if (displayDoc != null) {
                    Text(
                        text = "模型/后端: ${displayDoc.backendId} | 模式: ${displayDoc.generationMode} (${displayDoc.chunkCount} 块) | 最大块Token估算: ${displayDoc.estimatedMaxChunkTokens} | 源句: ${displayDoc.sourceUtteranceCount}",
                        fontSize = 12.sp,
                        color = c.inkMuted
                    )
                    Text(
                        text = "结论 ${displayDoc.conclusions.size} | 待办 ${displayDoc.actionItems.size} | 已撤回 ${displayDoc.withdrawnItems.size} | 未决 ${displayDoc.openQuestions.size} | 拦截 ${displayDoc.rejectedItems.size} | 漏项 ${displayDoc.auditReport.missingCommitmentCoverageCount}",
                        fontSize = 12.sp,
                        color = c.ink
                    )
                    if (displayDoc.auditReport.noCommitmentsDetected) {
                        Text(
                            text = "提示：本场会话未检测到明确承诺、待办或决定。",
                            fontSize = 12.sp,
                            color = c.inkMuted
                        )
                    }

                    Text(text = "结论", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.ink)
                    if (displayDoc.conclusions.isEmpty()) {
                        Text(text = "暂无结论。", fontSize = 12.sp, color = c.inkMuted)
                    } else {
                        displayDoc.conclusions.forEach { item ->
                            Text(
                                text = "• ${item.text}\n  来源: ${formatRefIds(item.sourceUtteranceIds)}",
                                fontSize = 12.sp,
                                color = c.ink
                            )
                        }
                    }

                    Text(text = "待办", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.ink)
                    if (displayDoc.actionItems.isEmpty()) {
                        Text(text = "暂无待办。", fontSize = 12.sp, color = c.inkMuted)
                    } else {
                        displayDoc.actionItems.forEach { item ->
                            val due = item.dueText.takeIf { it.isNotBlank() }?.let { " | 期限: $it" }.orEmpty()
                            Text(
                                text = "• ${item.text} (负责人: ${item.owner}$due)\n  来源: ${formatRefIds(item.sourceUtteranceIds)}",
                                fontSize = 12.sp,
                                color = c.ink
                            )
                        }
                    }

                    Text(text = "已撤回", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.ink)
                    if (displayDoc.withdrawnItems.isEmpty()) {
                        Text(text = "暂无已撤回项。", fontSize = 12.sp, color = c.inkMuted)
                    } else {
                        displayDoc.withdrawnItems.forEach { item ->
                            Text(
                                text = "• ${item.text}\n  撤回依据: ${formatRefIds(item.withdrawnByUtteranceIds)}",
                                fontSize = 12.sp,
                                color = c.ink
                            )
                        }
                    }

                    Text(text = "未决项", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.ink)
                    if (displayDoc.openQuestions.isEmpty()) {
                        Text(text = "暂无未决项。", fontSize = 12.sp, color = c.inkMuted)
                    } else {
                        displayDoc.openQuestions.forEach { item ->
                            Text(
                                text = "• ${item.text}\n  来源: ${formatRefIds(item.sourceUtteranceIds)}",
                                fontSize = 12.sp,
                                color = c.ink
                            )
                        }
                    }

                    if (displayDoc.rejectedItems.isNotEmpty() || displayDoc.auditReport.omittedCommitmentUtteranceIds.isNotEmpty()) {
                        Text(text = "拦截 / 待核 / 漏项原因", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.accent)
                        if (displayDoc.auditReport.omittedCommitmentUtteranceIds.isNotEmpty()) {
                            Text(
                                text = "• 漏项未覆盖句: ${formatRefIds(displayDoc.auditReport.omittedCommitmentUtteranceIds)}",
                                fontSize = 12.sp,
                                color = c.accent
                            )
                        }
                        displayDoc.rejectedItems.forEach { rej ->
                            Text(
                                text = "• [${rej.reasonCode}] ${rej.text.ifBlank { rej.section }} — ${rej.detail}",
                                fontSize = 12.sp,
                                color = c.inkMuted
                            )
                        }
                    }
                } else {
                    Text(
                        text = "当前会话尚未生成整场会议摘要。",
                        fontSize = 12.sp,
                        color = c.inkMuted
                    )
                }
                Button(
                    onClick = {
                        if (isPlanBSummaryRunning) return@Button
                        scope.launch {
                            isPlanBSummaryRunning = true
                            planBSummaryStatus = "正在调用本地离线模型生成并校验整场摘要…"
                            try {
                                val res = withContext(Dispatchers.IO) {
                                    summaryCoordinator.generateAndSave(sessionId)
                                }
                                when (res) {
                                    is OfflineSummaryResult.Success -> {
                                        planBSummaryDoc = res.document
                                        planBPendingDoc = null
                                        planBPendingDigest = null
                                        planBExistingDigest = res.confirmedDigest
                                        planBDiffSummary = null
                                        planBSummaryStatus = "已确认保存: ${res.summaryFile.name} (通过=true)"
                                    }
                                    is OfflineSummaryResult.PendingConfirmation -> {
                                        planBSummaryDoc = res.preservedConfirmed
                                        planBPendingDoc = res.draft
                                        planBPendingDigest = res.pendingDigest
                                        planBExistingDigest = res.existingConfirmedDigest
                                        planBDiffSummary = res.diffSummary
                                        planBLastModelInfo = "模型: ${res.model.quantTag} (${res.model.sha256.take(12)}…)"
                                        planBSummaryStatus = "新草稿已暂存至 ${res.pendingFile.name}，尚未覆盖原已确认摘要；请核对后点击「确认替换已确认摘要」。"
                                    }
                                    is OfflineSummaryResult.NeedsReview -> {
                                        planBSummaryDoc = res.preservedConfirmed
                                        planBPendingDoc = res.draft
                                        planBPendingDigest = res.pendingDigest
                                        planBExistingDigest = res.existingConfirmedDigest
                                        planBDiffSummary = res.diffSummary
                                        planBLastModelInfo = "模型: ${res.model.quantTag} (${res.model.sha256.take(12)}…)"
                                        val keepMsg = if (res.preservedConfirmed != null) "，已保留此前确认稿" else ""
                                        planBSummaryStatus = "已写入待核草稿: ${res.pendingFile.name}$keepMsg（${res.reason}）"
                                    }
                                    is OfflineSummaryResult.Failed -> {
                                        planBSummaryStatus = "生成失败 [${res.code}]: ${res.message}"
                                    }
                                }
                            } catch (ce: CancellationException) {
                                planBSummaryStatus = "已取消整场摘要生成（未写入半成品）。"
                                throw ce
                            } finally {
                                isPlanBSummaryRunning = false
                            }
                        }
                    },
                    enabled = !isPlanBSummaryRunning && !refinementProgress.isRunning && utterances.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(if (isPlanBSummaryRunning) "生成中…" else "生成整场摘要")
                }
                if (pendingDoc != null) {
                    val canConfirmPending = pendingDoc.auditReport.passedStrictGate &&
                        pendingDoc.auditReport.missingCommitmentCoverageCount == 0 &&
                        !planBPendingDigest.isNullOrBlank()
                    Button(
                        onClick = {
                            val expectedPending = planBPendingDigest ?: return@Button
                            val expectedExisting = planBExistingDigest
                            scope.launch {
                                isPlanBSummaryRunning = true
                                try {
                                    val res = withContext(Dispatchers.IO) {
                                        summaryCoordinator.confirmPendingSummary(
                                            sessionId = sessionId,
                                            expectedPendingDigest = expectedPending,
                                            expectedExistingDigest = expectedExisting
                                        )
                                    }
                                    when (res) {
                                        is OfflineSummaryResult.Success -> {
                                            planBSummaryDoc = res.document
                                            planBPendingDoc = null
                                            planBPendingDigest = null
                                            planBExistingDigest = res.confirmedDigest
                                            planBDiffSummary = null
                                            planBSummaryStatus = "已显式确认并替换已确认摘要: ${res.summaryFile.name}"
                                        }
                                        is OfflineSummaryResult.Failed -> {
                                            planBSummaryStatus = "确认替换被拒绝 [${res.code}]: ${res.message}"
                                        }
                                        else -> Unit
                                    }
                                } finally {
                                    isPlanBSummaryRunning = false
                                }
                            }
                        },
                        enabled = canConfirmPending && !isPlanBSummaryRunning,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("确认替换已确认摘要")
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val deleted = withContext(Dispatchers.IO) {
                                    summaryCoordinator.deletePendingSummary(sessionId)
                                }
                                planBPendingDoc = null
                                planBPendingDigest = null
                                planBDiffSummary = null
                                planBSummaryStatus = if (deleted) {
                                    "已放弃待核草稿；原已确认摘要保持不变。"
                                } else {
                                    "无待核草稿可放弃。"
                                }
                            }
                        },
                        enabled = !isPlanBSummaryRunning,
                        border = BorderStroke(1.dp, c.pillBorder),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("放弃待核草稿")
                    }
                }
                OutlinedButton(
                    onClick = {
                        val activeDoc = planBSummaryDoc ?: return@OutlinedButton
                        if (activeDoc.sessionId != sessionId ||
                            !activeDoc.auditReport.passedStrictGate ||
                            activeDoc.auditReport.missingCommitmentCoverageCount > 0
                        ) return@OutlinedButton
                        scope.launch {
                            runCatching {
                                val exportFile = withContext(Dispatchers.IO) {
                                    val exportDir = File(context.filesDir, "exports")
                                    SessionSummaryExporter.exportSummaryMarkdown(
                                        exportDir = exportDir,
                                        prefix = "dkapp_${sessionId}_planb",
                                        document = activeDoc,
                                        utterances = utterances,
                                        speakers = speakers
                                    )
                                }
                                planBSummaryStatus = "已导出已确认 summary.md: exports/${exportFile.name}"
                            }.onFailure { err ->
                                planBSummaryStatus = "导出失败: ${err.message}"
                            }
                        }
                    },
                    enabled = confirmedDoc != null &&
                        confirmedDoc.sessionId == sessionId &&
                        confirmedDoc.auditReport.passedStrictGate &&
                        confirmedDoc.auditReport.missingCommitmentCoverageCount == 0 &&
                        !isPlanBSummaryRunning,
                    border = BorderStroke(1.dp, c.pillBorder),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("导出 summary.md（仅已确认稿）")
                }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val deleted = withContext(Dispatchers.IO) {
                                summaryCoordinator.deleteSummaryKeepingOriginal(sessionId)
                            }
                            planBSummaryDoc = null
                            planBSummaryStatus = if (deleted) {
                                "已仅删除已确认摘要文件；原记录与四格式导出保持完整。"
                            } else {
                                "无已确认摘要文件可删除。"
                            }
                        }
                    },
                    enabled = confirmedDoc != null && !isPlanBSummaryRunning,
                    border = BorderStroke(1.dp, c.pillBorder),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("仅删除已确认摘要（保留原记录）")
                }
            }
        }
    }

    if (showExportSheet && session != null) {
        val currentSession = session!!
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showExportSheet = false },
            sheetState = sheetState,
            containerColor = c.s2,
            contentColor = c.ink
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = s.reviewExportTitle,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.ink
                )
                Text(
                    text = s.reviewExportSub,
                    fontSize = 12.sp,
                    color = c.inkMuted
                )
                if (hasRawSegmentsOnDisk ||
                    currentSession.recoveryState == RecoveryStates.RECOVERED_PARTIAL ||
                    currentSession.recoveryState == RecoveryStates.PENDING_RECOVERY
                ) {
                    Text(
                        text = if (s.isEnglish) {
                            "Unverified/partial session: ZIP export includes available raw segments, sample ranges, known gaps, and risk notes (saved under exports/)."
                        } else {
                            "未核实/部分录音：导出 .zip 将同时携带封口原段、采样区间、已知缺口及风险提示（保存至 exports/）。"
                        },
                        fontSize = 11.5.sp,
                        color = c.warm
                    )
                }
                SessionExportFormat.entries.forEach { format ->
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                runCatching {
                                    val exportResult = withContext(Dispatchers.IO) {
                                        val segs = if (format == SessionExportFormat.ZIP) {
                                            repository.listAudioSegments(currentSession.id)
                                        } else emptyList()
                                        val ranges = if (format == SessionExportFormat.ZIP) {
                                            repository.listAllPendingAudioRanges(currentSession.id)
                                        } else emptyList()
                                        SessionExporter.exportWithResult(
                                            context = context,
                                            format = format,
                                            session = currentSession,
                                            utterances = utterances,
                                            speakers = speakers,
                                            pinnedEntities = pinnedEntities,
                                            attachments = attachments,
                                            audioSegments = segs,
                                            pendingAudioRanges = ranges
                                        )
                                    }
                                    val file = exportResult.file
                                    val exportPathText = "${file.parentFile?.name ?: "exports"}/${file.name}"
                                    val baseMsg = s.reviewExportedFmt.format(file.name, (file.length() / 1024L).coerceAtLeast(1L))
                                    val audioNotice = exportResult.audioSummary?.let { summary ->
                                        when (summary.status) {
                                            ZipAudioArchiveStatus.MAIN_AUDIO -> {
                                                val note = summary.statusNote?.takeIf { it.isNotBlank() }
                                                if (note != null) {
                                                    if (s.isEnglish) {
                                                        if (summary.archivedSegmentCount > 0) {
                                                            "Main audio unverified; archived with ${summary.archivedSegmentCount} raw segment(s). Check audio_status.json."
                                                        } else {
                                                            "Main audio coverage unverified / partial recovery. Check audio_status.json."
                                                        }
                                                    } else {
                                                        note
                                                    }
                                                } else {
                                                    null
                                                }
                                            }
                                            ZipAudioArchiveStatus.SEGMENTS_FALLBACK ->
                                                if (s.isEnglish) {
                                                    val skipNote = if (summary.skippedInvalidSegmentCount > 0) {
                                                        ", ${summary.skippedInvalidSegmentCount} skipped"
                                                    } else ""
                                                    "Partial audio: ${summary.archivedSegmentCount} unmerged segment(s)$skipNote"
                                                } else {
                                                    summary.statusNote
                                                }
                                            ZipAudioArchiveStatus.UNAVAILABLE ->
                                                if (s.isEnglish) {
                                                    val skipNote = if (summary.skippedInvalidSegmentCount > 0) {
                                                        " (${summary.skippedInvalidSegmentCount} skipped)"
                                                    } else ""
                                                    "Audio unavailable; transcript only$skipNote"
                                                } else {
                                                    summary.statusNote
                                                }
                                            ZipAudioArchiveStatus.NONE_RECORDED ->
                                                if (s.isEnglish) {
                                                    "No audio; transcript only"
                                                } else {
                                                    "无音频，仅含文稿"
                                                }
                                        }
                                    }
                                    statusBanner = if (!audioNotice.isNullOrBlank()) {
                                        "$audioNotice · $baseMsg ($exportPathText)"
                                    } else {
                                        "$baseMsg ($exportPathText)"
                                    }
                                    showExportSheet = false
                                    runCatching {
                                        val shareIntent = SessionExporter.buildShareIntent(context, file, format)
                                        context.startActivity(Intent.createChooser(shareIntent, "${s.reviewShareTitlePrefix}${file.name}"))
                                    }
                                }.onFailure { err ->
                                    statusBanner = "${s.reviewExportFailPrefix}${err.message}"
                                    showExportSheet = false
                                }
                            }
                        },
                        border = BorderStroke(1.dp, c.pillBorder),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        val fmtLabel = if (s.isEnglish) "${format.name} (.${format.extension})" else format.label
                        Text(fmtLabel, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.ink)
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
                    context.startActivity(Intent.createChooser(intent, "${s.reviewShareImagePrefix}${file.name}"))
                }
            },
            onDismiss = { inspectedAttachment = null }
        )
    }
    }
}

@Composable
private fun ReviewAttachmentsStrip(
    attachments: List<File>,
    onClickAttachment: (File) -> Unit
) {
    val c = DkTheme.colors
    // 统一做 35% 饱和度 / 80% 明度低刺激滤镜（零运行时高斯模糊）
    val filmFilter = remember {
        val satMatrix = ColorMatrix().apply { setToSaturation(0.35f) }
        val scaleMatrix = ColorMatrix(
            floatArrayOf(
                0.82f, 0f, 0f, 0f, 0f,
                0f, 0.82f, 0f, 0f, 0f,
                0f, 0f, 0.82f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        satMatrix.timesAssign(scaleMatrix)
        ColorFilter.colorMatrix(satMatrix)
    }
    val holeColor = c.ink.copy(alpha = 0.14f)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF0A0B0D))
            .drawBehind {
                val holeW = 6.dp.toPx()
                val holeH = 3.5.dp.toPx()
                val step = 13.dp.toPx()
                val topY = 4.dp.toPx()
                val bottomY = size.height - holeH - 4.dp.toPx()
                var x = 10.dp.toPx()
                while (x + holeW < size.width) {
                    drawRect(color = holeColor, topLeft = Offset(x, topY), size = Size(holeW, holeH))
                    drawRect(color = holeColor, topLeft = Offset(x, bottomY), size = Size(holeW, holeH))
                    x += step
                }
            }
            .padding(vertical = 12.dp)
    ) {
        LazyRow(
            contentPadding = PaddingValues(horizontal = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            itemsIndexed(attachments, key = { _, f -> f.absolutePath }) { index, file ->
                val thumb by produceState<Bitmap?>(initialValue = null, key1 = file.absolutePath) {
                    value = withContext(Dispatchers.IO) { decodeSampledBitmap(file, maxDimPx = 220) }
                }
                Column(
                    modifier = Modifier
                        .width(104.dp)
                        .clickable { onClickAttachment(file) },
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 104.dp, height = 70.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color(0xFF17191D)),
                        contentAlignment = Alignment.Center
                    ) {
                        val bmp = thumb
                        if (bmp != null) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = file.name,
                                contentScale = ContentScale.Crop,
                                colorFilter = filmFilter,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 1.5.dp,
                                color = c.accent
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "%02d".format(index + 1),
                            style = DkType.monoMeta.copy(fontSize = 11.sp),
                            color = c.inkMuted
                        )
                        Text(
                            text = DkTheme.strings.reviewWhiteboardTag,
                            fontSize = 11.sp,
                            color = c.inkMuted
                        )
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
                        style = DkType.monoMeta.copy(fontSize = 12.5.sp),
                        color = Color.White.copy(alpha = 0.72f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onShare) { Text(DkTheme.strings.share, color = DkTheme.colors.accent) }
                    TextButton(onClick = onDismiss) { Text(DkTheme.strings.close, color = Color.White) }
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
    val c = DkTheme.colors
    val s = DkTheme.strings
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .heightIn(min = 38.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = c.accent.copy(alpha = 0.14f),
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .clickable(onClick = onToggleExpand)
        ) {
            Text(
                text = if (expanded) "${s.pinnedBarLabel} ${pinned.size} ▾" else "${s.pinnedBarLabel} ${pinned.size} ▸",
                style = DkType.monoMeta.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                color = c.accent,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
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
                    DkEntityPill(
                        entityTypeName = rec.entityType,
                        primaryText = rec.normalizedDisplay,
                        secondaryText = rec.cnyApprox,
                        modifier = Modifier.combinedClickable(
                            onClick = { onJump(rec.utteranceId) },
                            onLongClick = { onDismiss(rec.id) }
                        )
                    )
                }
            }
        } else {
            Text(
                text = s.pinnedFoldedSuffix.format(pinned.size),
                fontSize = 12.sp,
                color = c.inkMuted
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReviewUtteranceRow(
    utt: UtteranceEntity,
    speaker: SpeakerEntity?,
    sourceLangCode: String?,
    entities: List<DanishEntity>,
    showInitialDraft: Boolean,
    isPlaying: Boolean,
    isHighlighted: Boolean,
    hasAudio: Boolean,
    canRefine7b: Boolean,
    onRowClick: () -> Unit,
    onSpeakerClick: (clusterId: String, currentName: String) -> Unit,
    onRefineSingleClick: () -> Unit,
    onWordTap: (WordTapEvent) -> Unit
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val spkName = speaker?.displayName ?: SpeakerClusteringEngine.defaultDisplayName(utt.speakerClusterId)
    val segmentSource = remember(utt.sourceLang) { SpokenLanguage.fromCodeOrNull(utt.sourceLang) }
    val isLatinSrc = remember(utt.danishCorrected, utt.sourceLang, sourceLangCode) {
        ReviewSegmentDisplayHelper.resolveUtteranceIsLatin(
            text = utt.danishCorrected,
            utteranceSourceLangCode = utt.sourceLang,
            sessionSourceLangCode = sourceLangCode
        )
    }
    val hasRefined = utt.refinedTranslation.isNotBlank()
    val isSameLang = utt.translationState == TranslationStates.SAME_LANG
    val langLabel = remember(utt.sourceLang, utt.targetLang, isSameLang, s.isEnglish) {
        ReviewSegmentDisplayHelper.formatUtteranceLangLabel(
            sourceLangCode = utt.sourceLang,
            targetLangCode = utt.targetLang,
            isSameLang = isSameLang,
            isEnglish = s.isEnglish
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (isHighlighted || isPlaying) {
                    Modifier
                        .background(c.accent.copy(alpha = 0.08f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                } else Modifier
            )
            .drawBehind {
                when {
                    isPlaying -> drawLine(
                        color = c.accent,
                        start = Offset(-10.dp.toPx(), 2.dp.toPx()),
                        end = Offset(-10.dp.toPx(), size.height - 2.dp.toPx()),
                        strokeWidth = 2.dp.toPx()
                    )
                    utt.isKeywordAlerted -> drawLine(
                        color = c.warm,
                        start = Offset(-10.dp.toPx(), 2.dp.toPx()),
                        end = Offset(-10.dp.toPx(), size.height - 2.dp.toPx()),
                        strokeWidth = 2.dp.toPx()
                    )
                }
            }
            .clickable(onClick = onRowClick),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FlowRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                itemVerticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = spkName,
                    style = DkType.meta.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                    color = if (isPlaying) c.accent else c.inkSecondary,
                    modifier = Modifier.clickable { onSpeakerClick(utt.speakerClusterId, spkName) }
                )
                Text(
                    text = "${formatReviewMmSs(utt.startMs)} – ${formatReviewMmSs(utt.endMs)}",
                    style = DkType.monoMeta.copy(fontSize = 11.5.sp),
                    color = c.inkMuted
                )
                Text(
                    text = langLabel,
                    style = DkType.monoMeta.copy(fontSize = 11.sp),
                    color = if (segmentSource == null) c.warm else c.inkMuted,
                    maxLines = 1,
                    softWrap = false
                )
                if (utt.isKeywordAlerted) {
                    Text(
                        text = s.keywordBadge,
                        style = DkType.meta.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                        color = c.warm
                    )
                }
                if (isSameLang) {
                    Text(
                        text = s.sameLangBadge,
                        style = DkType.meta.copy(fontSize = 11.sp),
                        color = c.inkMuted
                    )
                }
            }
            if (hasAudio && isPlaying) {
                Text(
                    text = s.reviewPlayingTag,
                    style = DkType.monoMeta.copy(fontSize = 11.5.sp),
                    color = c.accent
                )
            }
            Text(
                text = if (hasRefined) s.reviewRefineAgain else s.reviewRefineSingle,
                style = DkType.monoMeta.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                color = if (canRefine7b) c.accent else c.inkMuted,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(enabled = canRefine7b, onClick = onRefineSingleClick)
                    .padding(horizontal = 4.dp, vertical = 2.dp)
            )
        }

        // 原文（点击单词即查）
        DkTappableWordText(
            text = utt.danishCorrected,
            style = if (isLatinSrc) DkType.sourceHistoryLatin.copy(fontSize = 15.sp, lineHeight = 22.sp)
            else DkType.sourceHistoryCjk.copy(fontSize = 15.sp, lineHeight = 22.sp),
            color = if (isSameLang) c.ink else c.ink.copy(alpha = 0.78f),
            onWordTap = onWordTap
        )

        // 主层译文 + 1.8B 初译对照次层（亦支持点击中文反查）
        when {
            hasRefined -> {
                DkTappableWordText(
                    text = utt.refinedTranslation,
                    style = DkType.targetPrimary.copy(fontSize = 17.5.sp, lineHeight = 27.sp),
                    color = c.ink,
                    onWordTap = onWordTap
                )
                if (showInitialDraft && utt.chineseTranslation.isNotBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "1.8B",
                            style = DkType.monoMeta.copy(fontSize = 11.5.sp),
                            color = c.inkMuted
                        )
                        Text(
                            text = if (utt.chineseTranslation == utt.refinedTranslation) s.reviewSameAsDraft else utt.chineseTranslation,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            color = c.inkMuted,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
            isSameLang -> Unit
            else -> {
                DkTappableWordText(
                    text = utt.chineseTranslation.ifBlank { s.reviewIncompleteMt },
                    style = DkType.targetPrimary.copy(fontSize = 17.sp, lineHeight = 26.sp),
                    color = c.ink,
                    enabled = utt.chineseTranslation.isNotBlank(),
                    onWordTap = onWordTap
                )
            }
        }

        if (entities.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(top = 3.dp)
            ) {
                entities.forEach { ent ->
                    DkEntityPill(
                        type = ent.type,
                        primaryText = ent.normalizedDisplay,
                        secondaryText = ent.cnyApprox
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReviewAudioPlaybackBar(
    audioFile: File?,
    sessionDurationMs: Long,
    playback: AudioPlaybackState,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSpeedSelect: (Float) -> Unit
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    Surface(color = c.s1) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
        ) {
            HorizontalDivider(thickness = 0.5.dp, color = c.divider)
            if (audioFile == null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = s.reviewNoAudioFooter,
                        fontSize = 12.sp,
                        color = c.inkMuted
                    )
                }
            } else {
                val durMs = playback.durationMs.takeIf { it > 0L } ?: sessionDurationMs.coerceAtLeast(1_000L)
                var draggingPos by remember { mutableStateOf<Float?>(null) }
                val sliderVal = draggingPos ?: playback.positionMs.coerceIn(0L, durMs).toFloat()

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Slider(
                        value = sliderVal,
                        onValueChange = { draggingPos = it },
                        onValueChangeFinished = {
                            draggingPos?.let { target -> onSeekTo(target.toLong()) }
                            draggingPos = null
                        },
                        valueRange = 0f..durMs.toFloat(),
                        colors = SliderDefaults.colors(
                            thumbColor = c.accent,
                            activeTrackColor = c.accent,
                            inactiveTrackColor = c.divider
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        itemVerticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = onTogglePlayPause,
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = c.ink, contentColor = c.bg),
                                modifier = Modifier.heightIn(min = 38.dp)
                            ) {
                                Text(
                                    text = if (playback.isPlaying) s.reviewPauseAudio else s.reviewPlayAudio,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }

                            Text(
                                text = "${formatReviewMmSs(sliderVal.toLong())} / ${formatReviewMmSs(durMs)}",
                                style = DkType.timer.copy(fontSize = 12.sp),
                                color = c.inkSecondary,
                                maxLines = 1,
                                softWrap = false
                            )
                        }

                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = c.pillBg,
                            border = BorderStroke(1.dp, c.pillBorder)
                        ) {
                            Row(
                                modifier = Modifier.padding(2.dp),
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                listOf(0.75f to "0.75×", 1.0f to "1.0×", 1.25f to "1.25×").forEach { (spd, label) ->
                                    val selected = kotlin.math.abs(playback.speed - spd) < 0.05f
                                    Box(
                                        modifier = Modifier
                                            .heightIn(min = 32.dp)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (selected) c.accent.copy(alpha = 0.24f) else Color.Transparent)
                                            .clickable { onSpeedSelect(spd) }
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = label,
                                            style = DkType.monoMeta.copy(
                                                fontSize = 11.5.sp,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                            ),
                                            color = if (selected) c.ink else c.inkMuted,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
