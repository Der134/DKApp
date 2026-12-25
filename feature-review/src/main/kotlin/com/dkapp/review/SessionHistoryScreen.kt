package com.dkapp.review

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SessionModes
import com.dkapp.data.repo.DeleteSessionResult
import com.dkapp.data.repo.SessionRepository
import com.dkapp.ui.DkTheme
import com.dkapp.ui.DkType
import com.dkapp.ui.DkWindowWidthTier
import com.dkapp.ui.LocalTextInputFocusReporter
import com.dkapp.ui.LocalWindowWidthTier
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private enum class HistoryFilterTab {
    ALL,
    MEETING,
    DAILY,
    STARRED;

    fun label(s: com.dkapp.ui.DkStrings): String = when (this) {
        ALL -> s.historyTabAll
        MEETING -> s.historyTabMeeting
        DAILY -> s.historyTabDaily
        STARRED -> s.historyTabStarred
    }
}

/**
 * 历史会话与会议归档列表页（适配 DkTheme 三套主题、双语及 tabular numerals）。
 */
@Composable
fun SessionHistoryScreen(
    repository: SessionRepository,
    onBack: () -> Unit,
    onOpenSession: (String) -> Unit,
    onOpenPreMeeting: () -> Unit,
    embeddedInMainTabs: Boolean = false,
    semanticSearchManager: SessionSemanticSearchManager? = null,
    selectedSessionId: String? = null,
    onSessionDeleted: (String) -> Unit = {},
    onOpenSessionAtUtterance: (sessionId: String, utteranceId: String) -> Unit = { sid, _ -> onOpenSession(sid) },
    onImportAudioClick: (() -> Unit)? = null,
    isImportingAudio: Boolean = false,
    importStatusMessage: String? = null
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val reportTextInputFocus = LocalTextInputFocusReporter.current
    DisposableEffect(Unit) {
        onDispose { reportTextInputFocus(false) }
    }
    val widthTier = LocalWindowWidthTier.current
    val isMediumTier = widthTier == DkWindowWidthTier.MEDIUM && !embeddedInMainTabs
    val sessions by repository.observeAllSessions().collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    val emptyIndexingFlow = remember { MutableStateFlow(SemanticIndexingState()) }
    val indexingState by (semanticSearchManager?.indexingState ?: emptyIndexingFlow).collectAsState()

    var selectedTab by remember { mutableStateOf(HistoryFilterTab.ALL) }
    var searchQuery by remember { mutableStateOf("") }
    var sessionPendingDelete by remember { mutableStateOf<SessionEntity?>(null) }
    var deleteErrorMessage by remember { mutableStateOf<String?>(null) }
    var semanticHits by remember { mutableStateOf<List<SemanticUtteranceHit>>(emptyList()) }
    var isSearchingSemantic by remember { mutableStateOf(false) }

    val dateFmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

    val tabFilteredSessionIds = remember(sessions, selectedTab) {
        sessions.filter { item ->
            when (selectedTab) {
                HistoryFilterTab.ALL -> true
                HistoryFilterTab.MEETING -> item.mode == SessionModes.MEETING
                HistoryFilterTab.DAILY -> item.mode == SessionModes.DAILY
                HistoryFilterTab.STARRED -> item.isStarred
            }
        }.map { it.id }.toSet()
    }

    LaunchedEffect(sessions.size, semanticSearchManager) {
        semanticSearchManager?.triggerBackgroundIndexing()
    }

    LaunchedEffect(searchQuery, selectedTab, sessions.size, semanticSearchManager) {
        val clean = searchQuery.trim()
        if (clean.isEmpty() || semanticSearchManager == null) {
            semanticHits = emptyList()
            isSearchingSemantic = false
            return@LaunchedEffect
        }
        delay(220L)
        isSearchingSemantic = true
        semanticHits = runCatching {
            semanticSearchManager.searchUtterances(
                rawQuery = clean,
                allowedSessionIds = tabFilteredSessionIds,
                limit = 20
            )
        }.getOrDefault(emptyList())
        isSearchingSemantic = false
    }

    val filteredSessions = remember(sessions, selectedTab, searchQuery) {
        val q = searchQuery.trim().lowercase()
        sessions.filter { item ->
            val tabOk = item.id in tabFilteredSessionIds
            val queryOk = q.isEmpty() || item.title.lowercase().contains(q)
            tabOk && queryOk
        }
    }

    Scaffold(
        containerColor = c.bg,
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(c.s1)
                    .then(if (embeddedInMainTabs) Modifier else Modifier.statusBarsPadding())
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = if (embeddedInMainTabs) 8.dp else 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    if (!embeddedInMainTabs) {
                        Text(
                            text = s.back,
                            style = DkType.meta.copy(fontSize = 13.sp),
                            color = c.inkSecondary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClick = onBack)
                                .padding(horizontal = 6.dp, vertical = 6.dp)
                        )
                    }
                    Text(
                        text = s.historyTitle,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.ink
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (onImportAudioClick != null) {
                            OutlinedButton(
                                onClick = onImportAudioClick,
                                enabled = !isImportingAudio,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                border = BorderStroke(1.dp, c.pillBorder),
                                modifier = Modifier.heightIn(min = 38.dp)
                            ) {
                                Text(s.historyImportAudio, fontSize = 12.sp, color = c.ink)
                            }
                        }
                        OutlinedButton(
                            onClick = onOpenPreMeeting,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            border = BorderStroke(1.dp, c.pillBorder),
                            modifier = Modifier.heightIn(min = 38.dp)
                        ) {
                            Text(s.historyNewMeeting, fontSize = 12.sp, color = c.ink)
                        }
                    }
                }
                HorizontalDivider(thickness = 0.5.dp, color = c.divider)
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(c.bg)
                .padding(innerPadding)
                .navigationBarsPadding(),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (isMediumTier) Modifier.widthIn(max = 720.dp) else Modifier)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text(s.historySearchPlaceholder, fontSize = 13.sp, color = c.inkMuted) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { reportTextInputFocus(it.isFocused) }
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HistoryFilterTab.entries.forEach { tab ->
                    FilterChip(
                        selected = selectedTab == tab,
                        onClick = { selectedTab = tab },
                        label = { Text(tab.label(s), fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = c.accent.copy(alpha = 0.22f),
                            selectedLabelColor = c.ink
                        )
                    )
                }
            }

            if (!importStatusMessage.isNullOrBlank()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = c.s2,
                    border = BorderStroke(0.5.dp, c.divider)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (isImportingAudio) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 1.6.dp, color = c.accent)
                        }
                        Text(
                            text = importStatusMessage,
                            fontSize = 12.sp,
                            color = c.inkSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (indexingState.isIndexing) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.5.dp, color = c.accent)
                    Text(
                        text = s.historySemanticIndexingFmt.format(indexingState.completed, indexingState.total),
                        fontSize = 11.5.sp,
                        color = c.accent
                    )
                }
            }

            if (filteredSessions.isEmpty() && semanticHits.isEmpty() && !isSearchingSemantic) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = if (sessions.isEmpty()) s.historyEmptyNoData else s.historyEmptyNoMatch,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                            color = c.ink
                        )
                        Text(
                            text = s.historyEmptyHint,
                            fontSize = 12.sp,
                            color = c.inkMuted
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 16.dp)
                ) {
                    if (isSearchingSemantic && semanticHits.isEmpty()) {
                        item(key = "sem_searching") {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(vertical = 4.dp)
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 1.5.dp, color = c.accent)
                                Text(s.dictConceptSearchingHint, fontSize = 12.sp, color = c.accent)
                            }
                        }
                    }

                    if (semanticHits.isNotEmpty()) {
                        item(key = "sem_section_hdr") {
                            Text(
                                text = s.historySemanticSectionTitle,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = c.accent,
                                modifier = Modifier.padding(top = 2.dp, bottom = 2.dp)
                            )
                        }
                        items(semanticHits, key = { "sem_${it.utteranceId}" }) { hit ->
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .clickable { onOpenSessionAtUtterance(hit.sessionId, hit.utteranceId) },
                                shape = RoundedCornerShape(16.dp),
                                color = c.s1,
                                border = BorderStroke(1.dp, c.accent.copy(alpha = 0.35f))
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = "${hit.sessionTitle} · [${formatReviewMmSs(hit.startMs)}]",
                                            style = DkType.monoMeta.copy(fontSize = 11.5.sp),
                                            color = c.inkMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        hit.semanticScore?.let { sc ->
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
                                    }
                                    if (hit.danishText.isNotBlank()) {
                                        Text(
                                            text = hit.danishText,
                                            fontSize = 13.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = c.ink,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (hit.translationText.isNotBlank()) {
                                        Text(
                                            text = hit.translationText,
                                            fontSize = 12.5.sp,
                                            color = c.inkSecondary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }

                    items(filteredSessions, key = { it.id }) { session ->
                        val hasAudio = remember(session.audioPath) {
                            val p = session.audioPath
                            !p.isNullOrBlank() && File(p).let { it.exists() && it.length() > 0L }
                        }
                        SessionHistoryCard(
                            session = session,
                            formattedTime = dateFmt.format(Date(session.createdAt)),
                            hasAudio = hasAudio,
                            isSelected = (selectedSessionId == session.id),
                            onClick = { onOpenSession(session.id) },
                            onToggleStar = {
                                scope.launch {
                                    repository.toggleStarred(session.id, !session.isStarred)
                                }
                            },
                            onDeleteClick = { sessionPendingDelete = session }
                        )
                    }
                }
            }
        }
        }
    }

    sessionPendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { sessionPendingDelete = null },
            title = { Text(s.historyDeleteTitle) },
            text = { Text(s.historyDeleteBodyFmt.format(target.title)) },
            confirmButton = {
                Button(
                    onClick = {
                        sessionPendingDelete = null
                        scope.launch {
                            when (val res = repository.deleteSession(target.id)) {
                                DeleteSessionResult.Deleted, DeleteSessionResult.AlreadyDeleted -> {
                                    onSessionDeleted(target.id)
                                }
                                is DeleteSessionResult.Refused -> {
                                    deleteErrorMessage = res.reason
                                }
                                is DeleteSessionResult.Failed -> {
                                    deleteErrorMessage = res.reason
                                }
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = c.warm, contentColor = c.onAccent)
                ) { Text(s.historyDeleteConfirm) }
            },
            dismissButton = {
                TextButton(onClick = { sessionPendingDelete = null }) { Text(s.cancel) }
            }
        )
    }

    deleteErrorMessage?.let { errText ->
        AlertDialog(
            onDismissRequest = { deleteErrorMessage = null },
            title = { Text(s.historyDeleteTitle) },
            text = { Text(errText) },
            confirmButton = {
                TextButton(onClick = { deleteErrorMessage = null }) { Text(s.confirm) }
            }
        )
    }
}

@Composable
private fun SessionHistoryCard(
    session: SessionEntity,
    formattedTime: String,
    hasAudio: Boolean,
    isSelected: Boolean = false,
    onClick: () -> Unit,
    onToggleStar: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val c = DkTheme.colors
    val s = DkTheme.strings
    val reportTextInputFocus = LocalTextInputFocusReporter.current
    DisposableEffect(Unit) {
        onDispose { reportTextInputFocus(false) }
    }
    val isMeeting = session.mode == SessionModes.MEETING
    val isImported = session.mode == SessionModes.IMPORTED
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = if (isSelected) c.s2 else c.s1,
        border = BorderStroke(if (isSelected) 1.2.dp else 0.5.dp, if (isSelected) c.accent.copy(alpha = 0.65f) else c.divider)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (isMeeting) c.accent.copy(alpha = 0.16f) else c.pillBg,
                        border = BorderStroke(
                            1.dp,
                            if (isMeeting) c.accent.copy(alpha = 0.40f) else c.pillBorder
                        )
                    ) {
                        Text(
                            text = when {
                                isMeeting -> s.historyBadgeMeeting
                                isImported -> s.historyBadgeImported
                                else -> s.historyBadgeDaily
                            },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (isMeeting || isImported) c.accent else c.inkSecondary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        text = session.title,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (hasAudio) "M4A" else s.historyTextOnly,
                    style = DkType.monoMeta.copy(fontSize = 11.sp),
                    color = if (hasAudio) c.accent else c.inkMuted
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "$formattedTime · ${formatReviewMmSs(session.durationMs)}",
                    style = DkType.monoMeta.copy(fontSize = 12.sp),
                    color = c.inkMuted
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = onToggleStar,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = if (session.isStarred) s.historyStarred else s.historyStar,
                            fontSize = 12.sp,
                            color = if (session.isStarred) c.accent else c.inkSecondary
                        )
                    }
                    TextButton(
                        onClick = onDeleteClick,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(s.delete, fontSize = 12.sp, color = c.warm)
                    }
                }
            }
        }
    }
}

internal fun formatReviewMmSs(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    return "%02d:%02d".format(sec / 60L, sec % 60L)
}
