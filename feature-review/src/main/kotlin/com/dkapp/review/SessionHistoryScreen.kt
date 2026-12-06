package com.dkapp.review

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SessionModes
import com.dkapp.data.repo.SessionRepository
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class HistoryFilterTab(val label: String) {
    ALL("全部"),
    MEETING("会议"),
    DAILY("日常"),
    STARRED("星标")
}

/**
 * 历史会话与会议归档列表页：
 * - 按全部 / 会议 / 日常 / 星标筛选与标题关键词搜索；
 * - 标明 M4A 原声是否在盘（日常非星标音频超 7 天清理后仅留文稿）；
 * - 支持一键星标保护、删除确认及跳转会后复盘。
 */
@Composable
fun SessionHistoryScreen(
    repository: SessionRepository,
    onBack: () -> Unit,
    onOpenSession: (String) -> Unit,
    onOpenPreMeeting: () -> Unit
) {
    val sessions by repository.observeAllSessions().collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()

    var selectedTab by remember { mutableStateOf(HistoryFilterTab.ALL) }
    var searchQuery by remember { mutableStateOf("") }
    var sessionPendingDelete by remember { mutableStateOf<SessionEntity?>(null) }

    val dateFmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

    val filteredSessions = remember(sessions, selectedTab, searchQuery) {
        val q = searchQuery.trim().lowercase()
        sessions.filter { s ->
            val tabOk = when (selectedTab) {
                HistoryFilterTab.ALL -> true
                HistoryFilterTab.MEETING -> s.mode == SessionModes.MEETING
                HistoryFilterTab.DAILY -> s.mode == SessionModes.DAILY
                HistoryFilterTab.STARRED -> s.isStarred
            }
            val queryOk = q.isEmpty() || s.title.lowercase().contains(q)
            tabOk && queryOk
        }
    }

    Scaffold(
        topBar = {
            Surface(tonalElevation = 2.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    TextButton(onClick = onBack) { Text("返回") }
                    Text(
                        text = "历史会话与会议记录",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    OutlinedButton(
                        onClick = onOpenPreMeeting,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(34.dp)
                    ) {
                        Text("新建会议", fontSize = 12.sp)
                    }
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("按会议/对话标题搜索...", fontSize = 13.sp) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HistoryFilterTab.entries.forEach { tab ->
                    FilterChip(
                        selected = selectedTab == tab,
                        onClick = { selectedTab = tab },
                        label = { Text(tab.label, fontSize = 12.sp) }
                    )
                }
            }

            if (filteredSessions.isEmpty()) {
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
                            text = if (sessions.isEmpty()) "暂无本地会话记录" else "没有匹配的记录",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "开始日常听译或新建会议后，所有双语文本与 M4A 录音均将永久归档于本地。",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 16.dp)
                ) {
                    items(filteredSessions, key = { it.id }) { session ->
                        val hasAudio = remember(session.audioPath) {
                            val p = session.audioPath
                            !p.isNullOrBlank() && File(p).let { it.exists() && it.length() > 0L }
                        }
                        SessionHistoryCard(
                            session = session,
                            formattedTime = dateFmt.format(Date(session.createdAt)),
                            hasAudio = hasAudio,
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

    sessionPendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { sessionPendingDelete = null },
            title = { Text("确认删除会话？") },
            text = { Text("将永久删除「${target.title}」的字幕、实体记录与关联 M4A 原声文件，此操作不可恢复。") },
            confirmButton = {
                Button(
                    onClick = {
                        sessionPendingDelete = null
                        scope.launch { repository.deleteSession(target.id) }
                    }
                ) { Text("确认删除") }
            },
            dismissButton = {
                TextButton(onClick = { sessionPendingDelete = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun SessionHistoryCard(
    session: SessionEntity,
    formattedTime: String,
    hasAudio: Boolean,
    onClick: () -> Unit,
    onToggleStar: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val isMeeting = session.mode == SessionModes.MEETING
    val modeColor = if (isMeeting) Color(0xFF0F766E) else Color(0xFF2563EB)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.50f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = modeColor.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, modeColor.copy(alpha = 0.45f))
                    ) {
                        Text(
                            text = if (isMeeting) "会议" else "日常",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = modeColor,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        text = session.title,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(Modifier.width(6.dp))
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (hasAudio) Color(0xFF059669).copy(alpha = 0.14f)
                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                ) {
                    Text(
                        text = if (hasAudio) "有原声 M4A" else "仅文本",
                        fontSize = 11.sp,
                        color = if (hasAudio) Color(0xFF059669) else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "$formattedTime · 时长 ${formatReviewMmSs(session.durationMs)}",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = onToggleStar,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = if (session.isStarred) "已星标" else "星标",
                            fontSize = 12.sp,
                            color = if (session.isStarred) Color(0xFFD97706) else MaterialTheme.colorScheme.primary
                        )
                    }
                    TextButton(
                        onClick = onDeleteClick,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text("删除", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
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
