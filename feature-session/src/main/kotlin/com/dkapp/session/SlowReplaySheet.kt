package com.dkapp.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dkapp.audio.OutputRoute
import com.dkapp.ui.DkTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SlowReplaySheet(
    replay: SlowReplayState,
    onSpeedSelected: (Float) -> Unit,
    onToggleSpeaker: () -> Unit,
    onReplayAgain: () -> Unit,
    onDismiss: () -> Unit
) {
    val s = DkTheme.strings
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = s.slowReplayTitleFmt.format(replay.durationMs / 1000f),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                val routeText = when (replay.activeRoute) {
                    OutputRoute.HEADSET -> s.routeHeadset
                    OutputRoute.EARPIECE -> s.routeEarpiece
                    OutputRoute.SPEAKER -> s.routeSpeaker
                }
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (replay.activeRoute == OutputRoute.SPEAKER) {
                        Color(0xFFF59E0B).copy(alpha = 0.2f)
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    }
                ) {
                    Text(
                        text = routeText,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // 对应这段 8 秒音频的双语内容
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = replay.pairedDanishText,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium
                    )
                    if (replay.pairedChineseText.isNotBlank()) {
                        Text(
                            text = replay.pairedChineseText,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            // 倍速切换
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(s.speedLabel, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                listOf(0.65f, 0.78f, 1.0f).forEach { spd ->
                    FilterChip(
                        selected = kotlin.math.abs(replay.speed - spd) < 0.02f,
                        onClick = { onSpeedSelected(spd) },
                        label = { Text("${spd}x") }
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (replay.hasEarpiece && !replay.headsetConnected) {
                    OutlinedButton(
                        onClick = onToggleSpeaker,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (replay.forceSpeaker) s.switchEarpiece else s.switchSpeaker)
                    }
                }
                Button(
                    onClick = onReplayAgain,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (replay.isPlaying) s.replayAgainPlaying else s.replayAgainIdle)
                }
                OutlinedButton(onClick = onDismiss) {
                    Text(s.collapseBtn)
                }
            }
            Spacer(Modifier.height(14.dp))
        }
    }
}
