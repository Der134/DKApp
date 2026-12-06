package com.dkapp.session

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.dkapp.nlp.GlossaryEntry
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 会前准备页（新建会议入口）：
 * - 自定义会议标题与即时 OCR 拍照导入本场临时术语；
 * - 勾选 / 新增 / 删除永久术语表；
 * - 配置点名触发词与「试震一下」低强度双脉冲测试；
 * - 检查 ColorOS / Android 电池白名单状态，避免长会息屏被杀后台；
 * - 一键开录并挂载 CAM++ 说话人声纹模型。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PreMeetingScreen(
    coordinator: DailySessionCoordinator,
    hasMicPermission: Boolean,
    onRequestMicPermission: () -> Unit,
    onBack: () -> Unit,
    onMeetingStarted: () -> Unit
) {
    val state by coordinator.uiState.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val defaultTitle = remember {
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        "项目会议 ${fmt.format(Date())}"
    }
    var meetingTitle by remember { mutableStateOf(defaultTitle) }
    var alertKeywordsText by remember(state.settings.alertKeywordsRaw) {
        mutableStateOf(state.settings.alertKeywordsRaw)
    }
    val tempSessionTerms = remember { mutableStateListOf<GlossaryEntry>() }
    val stagedAttachments = remember { mutableStateListOf<File>() }
    val ocrScope = androidx.compose.runtime.rememberCoroutineScope()
    var showOcrSheet by remember { mutableStateOf(false) }
    var showAddPersistentDialog by remember { mutableStateOf(false) }

    var isBatteryUnrestricted by remember {
        mutableStateOf(checkIgnoringBatteryOptimizations(context))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isBatteryUnrestricted = checkIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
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
                        text = "会前准备 · 会议模式",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.width(56.dp))
                }
            }
        },
        bottomBar = {
            Surface(tonalElevation = 6.dp) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Button(
                        onClick = {
                            if (!hasMicPermission) {
                                onRequestMicPermission()
                                return@Button
                            }
                            val checkedPersistent = state.permanentGlossary.filter { it.enabledByDefault }
                            coordinator.startNewMeetingSession(
                                title = meetingTitle.ifBlank { defaultTitle },
                                selectedPersistentTerms = checkedPersistent,
                                tempSessionTerms = tempSessionTerms.toList(),
                                alertKeywordsRaw = alertKeywordsText,
                                preMeetingAttachments = stagedAttachments.toList(),
                                forceRestart = true
                            )
                            onMeetingStarted()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF0F766E),
                            contentColor = Color.White
                        )
                    ) {
                        Text(
                            text = if (hasMicPermission) "开始会议实时听译（激活声纹聚类）" else "授予麦克风权限以开会",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. 会议主题
            OutlinedTextField(
                value = meetingTitle,
                onValueChange = { meetingTitle = it },
                label = { Text("会议名称（将用于历史归档与导出文件名）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            // 2. 拍照 / 相册识别术语（OCR）
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("白板 / 议程拍照取词", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                            Text(
                                "纯离线 ML Kit 提取人名/缩写并热注入 ASR 模糊纠错与 Hy-MT3 提示词",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = { showOcrSheet = true },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Text("拍照/识图", fontSize = 12.sp)
                        }
                    }

                    if (stagedAttachments.isNotEmpty()) {
                        Text(
                            text = "已归档白板/议程原图附件 ${stagedAttachments.size} 张（开会后随 ZIP 一并导出）",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (tempSessionTerms.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            tempSessionTerms.toList().forEach { entry ->
                                val label = buildString {
                                    append(entry.danishTerm)
                                    entry.preferredChinese?.let { append(" → ").append(it) }
                                    append(" ×")
                                }
                                FilterChip(
                                    selected = true,
                                    onClick = { tempSessionTerms.remove(entry) },
                                    label = { Text(label, fontSize = 12.sp) }
                                )
                            }
                        }
                    }
                }
            }

            // 3. 永久术语表选择与增删
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "常用术语库 (${state.permanentGlossary.count { it.enabledByDefault }}/${state.permanentGlossary.size} 启用)",
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp
                        )
                        TextButton(onClick = { showAddPersistentDialog = true }) {
                            Text("+ 添加常用词")
                        }
                    }

                    if (state.permanentGlossary.isEmpty()) {
                        Text(
                            "暂无自定义永久术语（默认已内置 Øresundsbroen、MitID、København 兜底）。",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        state.permanentGlossary.forEach { term ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Checkbox(
                                        checked = term.enabledByDefault,
                                        onCheckedChange = { checked ->
                                            coordinator.setGlossaryTermEnabled(term.id, checked)
                                        }
                                    )
                                    Column {
                                        Text(
                                            text = buildString {
                                                append(term.danishTerm)
                                                if (term.preferredChinese.isNotBlank()) {
                                                    append(" → ").append(term.preferredChinese)
                                                }
                                            },
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                }
                                TextButton(onClick = { coordinator.deleteGlossaryTerm(term.id) }) {
                                    Text("删", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                        }
                    }
                }
            }

            // 4. 点名触发词与 O-Haptics 轻震测试
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("点名轻震触发词", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                        OutlinedButton(
                            onClick = { coordinator.testKeywordHapticAlert() },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.height(32.dp)
                        ) {
                            Text("试震一下", fontSize = 12.sp)
                        }
                    }
                    OutlinedTextField(
                        value = alertKeywordsText,
                        onValueChange = {
                            alertKeywordsText = it
                            coordinator.updateAlertKeywords(it)
                        },
                        label = { Text("输入名字、项目词或重点中文词（逗号/换行分隔）") },
                        placeholder = { Text("例如: Wei, levering, budget, 交付") },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        "识别到任意触发词时自动发送柔和双脉冲轻震，并强制置顶提醒横幅（内置 8 秒防扰冷却）。",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // 5. ColorOS / 系统电池优化自检卡片
            val statusColor = if (isBatteryUnrestricted) Color(0xFF059669) else Color(0xFFD97706)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = statusColor.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, statusColor.copy(alpha = 0.45f))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isBatteryUnrestricted) "后台保活就绪（已豁免电池优化）" else "建议关闭后台省电限制",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = statusColor
                        )
                        Text(
                            text = if (isBatteryUnrestricted) {
                                "长时间会议息屏期间将稳健持续录麦与本地推理。"
                            } else {
                                "OPPO / ColorOS 长会建议在电池优化中选择「不限制」，防止息屏后断流。"
                            },
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                context.startActivity(intent)
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(if (isBatteryUnrestricted) "查看" else "去放行", fontSize = 12.sp)
                    }
                }
            }
        }
    }

    if (showOcrSheet) {
        GlossaryOcrSheet(
            title = "会前识图注入术语",
            defaultSavePersistent = false,
            onRecognizeUri = { uri -> coordinator.recognizeGlossaryImage(uri) },
            onImageCaptured = { uri ->
                ocrScope.launch {
                    coordinator.stagePreMeetingAttachment(uri)?.let { file ->
                        stagedAttachments += file
                    }
                }
            },
            onConfirmTerms = { entries, savePersistent ->
                for (entry in entries) {
                    tempSessionTerms.removeAll { it.danishTerm.equals(entry.danishTerm, ignoreCase = true) }
                    tempSessionTerms += entry
                    if (savePersistent) {
                        coordinator.saveGlossaryTerm(
                            danish = entry.danishTerm,
                            chinese = entry.preferredChinese ?: "",
                            aliasesCsv = entry.aliases.joinToString(","),
                            persistent = true
                        )
                    }
                }
            },
            onDismiss = { showOcrSheet = false }
        )
    }

    if (showAddPersistentDialog) {
        AddPersistentTermDialog(
            onConfirm = { da, zh, aliases ->
                coordinator.saveGlossaryTerm(da, zh, aliases, persistent = true)
                showAddPersistentDialog = false
            },
            onDismiss = { showAddPersistentDialog = false }
        )
    }
}

@Composable
private fun AddPersistentTermDialog(
    onConfirm: (danish: String, chinese: String, aliases: String) -> Unit,
    onDismiss: () -> Unit
) {
    var da by remember { mutableStateOf("") }
    var zh by remember { mutableStateOf("") }
    var aliases by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加常用丹麦语术语") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = da,
                    onValueChange = { da = it },
                    label = { Text("丹麦语词汇（如 Øresundsbroen）") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = zh,
                    onValueChange = { zh = it },
                    label = { Text("首选中文翻译") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = aliases,
                    onValueChange = { aliases = it },
                    label = { Text("易识别错别名（逗号分隔，可选）") },
                    singleLine = true
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(da, zh, aliases) },
                enabled = da.isNotBlank()
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

private fun checkIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}
