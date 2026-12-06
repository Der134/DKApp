package com.dkapp.session

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 日常 / 会议双模式统一音频会话前台服务：
 * - 严格遵守 Android 14/15/16+ 红线：启动时仅传入 FOREGROUND_SERVICE_TYPE_MICROPHONE。
 * - 持有 PARTIAL_WAKE_LOCK 并在状态栏实时展示计时、状态与最近一句中文译文。
 */
class AudioSessionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val provider = application as? DailySessionDependenciesProvider
        val coordinator = provider?.dailySessionCoordinator

        when (intent?.action) {
            ACTION_PAUSE_RESUME -> {
                coordinator?.togglePauseResume()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                coordinator?.stopSession()
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                ensureChannel()
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    buildNotification(
                        title = "DKApp 离线听译已就绪",
                        content = "正在采集丹麦语语音...",
                        isPaused = false
                    ),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
                acquireWakeLock()
                observeCoordinatorState(coordinator)
            }
        }
        return START_NOT_STICKY
    }

    private fun observeCoordinatorState(coordinator: DailySessionCoordinator?) {
        if (coordinator == null) return
        observerJob?.cancel()
        observerJob = scope.launch {
            var lastText = ""
            var lastSec = -1L
            var lastPaused: Boolean? = null
            var wasRecording = false
            coordinator.uiState.collectLatest { state ->
                if (state.isRecordingActive) {
                    wasRecording = true
                } else if (wasRecording && !state.isSessionRunning) {
                    stopSelfCleanly()
                    return@collectLatest
                }
                val sec = state.elapsedMs / 1000L
                val previewZh = state.liveDraft?.chinesePreview?.takeIf { it.isNotBlank() }
                    ?: state.utterances.lastOrNull()?.entity?.chineseTranslation?.takeIf { it.isNotBlank() }
                    ?: "等待丹麦语发言..."
                if (sec != lastSec || previewZh != lastText || lastPaused != state.isPaused) {
                    lastSec = sec
                    lastText = previewZh
                    lastPaused = state.isPaused
                    val modeText = if (state.isMeetingUpgraded) "会议模式" else "日常听译"
                    val pauseTag = if (state.isPaused) " · 已暂停" else ""
                    val title = "$modeText · ${formatTimer(state.elapsedMs)}$pauseTag"
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIFICATION_ID, buildNotification(title, previewZh, state.isPaused))
                }
            }
        }
    }

    private fun stopSelfCleanly() {
        observerJob?.cancel()
        observerJob = null
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        observerJob?.cancel()
        scope.cancel()
        releaseWakeLock()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "DKApp 实时听译服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "用于保持日常对话与会议离线语音识别与 M4A 录盘不中断"
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, content: String, isPaused: Boolean): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPending = if (launchIntent != null) {
            PendingIntent.getActivity(
                this,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else null

        val pauseIntent = Intent(this, AudioSessionService::class.java).setAction(ACTION_PAUSE_RESUME)
        val pausePending = PendingIntent.getService(
            this,
            1,
            pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, AudioSessionService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPending)
            .addAction(
                if (isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                if (isPaused) "继续" else "暂停",
                pausePending
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "结束", stopPending)
            .build()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DKApp:AudioSession").apply {
            setReferenceCounted(false)
            acquire(3 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun formatTimer(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return "%02d:%02d".format(min, sec)
    }

    companion object {
        private const val CHANNEL_ID = "dkapp_audio_session"
        private const val NOTIFICATION_ID = 4201
        const val ACTION_START = "com.dkapp.session.ACTION_START"
        const val ACTION_PAUSE_RESUME = "com.dkapp.session.ACTION_PAUSE_RESUME"
        const val ACTION_STOP = "com.dkapp.session.ACTION_STOP"

        fun startService(context: Context) {
            val intent = Intent(context, AudioSessionService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopService(context: Context) {
            val intent = Intent(context, AudioSessionService::class.java)
            context.stopService(intent)
        }
    }
}
