package com.dkapp.session

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.dkapp.data.db.AudioSources
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 日常 / 会议双模式统一音频会话前台服务：
 * - 严格遵守 Android 14/15/16+ 动态 FGS Type 红线：
 *   启动与麦克风/免提态仅传入 `FOREGROUND_SERVICE_TYPE_MICROPHONE`；
 *   仅在持有 `MediaProjectionConsentActivity` 返回的有效 `resultCode + resultData` 后，
 *   才先 `startForeground(..., MICROPHONE | MEDIA_PROJECTION)` 再调用 `getMediaProjection()`；
 * - 通知栏始终提供「展开悬浮窗 / 暂停 / 结束」快捷按钮作为穿透态必达唤醒兜底。
 */
class AudioSessionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null
    private var settingsObserverJob: Job? = null
    private var idleWatchdogJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var isProjectionForeground = false

    private fun isEnglishUi(): Boolean {
        val provider = application as? DailySessionDependenciesProvider
        return provider?.appPreferences?.current()?.uiLanguage.equals("en", ignoreCase = true)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val provider = application as? DailySessionDependenciesProvider
        val coordinator = provider?.dailySessionCoordinator
        val micCaptureDisabled = provider?.isMicCaptureDisabled == true

        if (micCaptureDisabled) {
            if (intent?.action == ACTION_UPGRADE_MEDIA_PROJECTION) {
                coordinator?.onMediaProjectionConsentDenied()
            }
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_PAUSE_RESUME -> {
                coordinator?.togglePauseResume()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                // 由 DailySessionCoordinator 优雅排空队列、落盘并完成收尾后调用 stopService，避免提前杀服务丢尾段（DK-V2-02）
                if (coordinator != null && coordinator.uiState.value.isSessionRunning) {
                    coordinator.stopSession()
                } else {
                    coordinator?.stopSession()
                    stopSelfCleanly()
                }
                return START_NOT_STICKY
            }
            ACTION_EXPAND_OVERLAY -> {
                OverlayControlBridge.requestExpandOverlay(this)
                return START_NOT_STICKY
            }
            ACTION_DOWNGRADE_TO_MIC -> {
                if (isProjectionForeground) {
                    isProjectionForeground = false
                    startForegroundCompat(includeMediaProjection = false, state = coordinator?.uiState?.value)
                }
                return START_NOT_STICKY
            }
            ACTION_UPGRADE_MEDIA_PROJECTION -> {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    coordinator?.onMediaProjectionConsentDenied()
                    return START_NOT_STICKY
                }
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    coordinator?.onMediaProjectionConsentDenied()
                    return START_NOT_STICKY
                }
                ensureChannel()
                // 先升级 Foreground Service Type 再调用 getMediaProjection()，严防 Android 14–16 SecurityException
                isProjectionForeground = true
                startForegroundCompat(includeMediaProjection = true, state = coordinator?.uiState?.value)
                acquireWakeLock()
                observeCoordinatorState(coordinator)

                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = runCatching { mpm.getMediaProjection(resultCode, resultData) }.getOrNull()
                if (projection == null) {
                    isProjectionForeground = false
                    startForegroundCompat(includeMediaProjection = false, state = coordinator?.uiState?.value)
                    coordinator?.onMediaProjectionConsentDenied()
                } else {
                    coordinator?.attachMediaProjection(projection)
                }
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                val keepService = shouldKeepAudioServiceOnStart(
                    hasMicPermission = hasMic,
                    hasCoordinator = coordinator != null,
                    isCoreModelsReady = coordinator?.isCoreModelsReady() == true,
                    isSessionRunning = coordinator?.uiState?.value?.isSessionRunning == true,
                    canStartOrIsStarting = coordinator?.canStartOrIsStarting() == true,
                    micCaptureDisabled = micCaptureDisabled
                )
                if (!keepService) {
                    ensureChannel()
                    runCatching { startForegroundCompat(includeMediaProjection = false, state = coordinator?.uiState?.value) }
                    stopSelfCleanly()
                    return START_NOT_STICKY
                }
                isProjectionForeground = false
                ensureChannel()
                startForegroundCompat(includeMediaProjection = false, state = coordinator?.uiState?.value)
                acquireWakeLock()
                observeCoordinatorState(coordinator)
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(includeMediaProjection: Boolean, state: DailySessionUiState?) {
        val fgsType = if (includeMediaProjection) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        val isEn = isEnglishUi()
        val title = if (state != null && state.isSessionRunning) {
            formatTitle(state, isEn)
        } else {
            if (isEn) "DKApp Offline Ready" else "DKApp 离线听译已就绪"
        }
        val content = state?.let { formatContent(it, isEn) }
            ?: if (isEn) "Capturing audio..." else "正在采集语音..."
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(title = title, content = content, isPaused = state?.isPaused == true, isEn = isEn),
            fgsType
        )
    }

    private fun observeCoordinatorState(coordinator: DailySessionCoordinator?) {
        if (coordinator == null) return
        val provider = application as? DailySessionDependenciesProvider
        if (settingsObserverJob?.isActive != true && provider != null) {
            settingsObserverJob = scope.launch {
                var lastEn = isEnglishUi()
                provider.appPreferences.settings.collectLatest { s ->
                    val curEn = s.uiLanguage.equals("en", ignoreCase = true)
                    if (curEn != lastEn) {
                        lastEn = curEn
                        val st = coordinator.uiState.value
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        nm.notify(
                            NOTIFICATION_ID,
                            buildNotification(formatTitle(st, curEn), formatContent(st, curEn), st.isPaused, curEn)
                        )
                    }
                }
            }
        }
        if (observerJob?.isActive == true) return
        observerJob = scope.launch {
            var lastText = ""
            var lastSec = -1L
            var lastPaused: Boolean? = null
            var lastSource = ""
            var lastBlock = CaptureBlockReason.NONE
            var lastEn = isEnglishUi()
            var wasActive = false
            coordinator.uiState.collectLatest { state ->
                if (state.isSessionRunning || state.isRecordingActive) {
                    wasActive = true
                    idleWatchdogJob?.cancel()
                    idleWatchdogJob = null
                } else if (shouldAutoStopAudioService(
                        wasActive = wasActive,
                        isSessionRunning = state.isSessionRunning,
                        isRecordingActive = state.isRecordingActive,
                        isSessionStarting = coordinator.isSessionStarting(),
                        idleTimedOut = false
                    )
                ) {
                    stopSelfCleanly()
                    return@collectLatest
                } else if (idleWatchdogJob?.isActive != true) {
                    idleWatchdogJob = scope.launch {
                        delay(START_IDLE_TIMEOUT_MS)
                        if (!isActive) return@launch
                        val cur = coordinator.uiState.value
                        if (!cur.isSessionRunning && !cur.isRecordingActive && coordinator.expireIdleStart()) {
                            stopSelfCleanly()
                            return@launch
                        }
                        if (shouldAutoStopAudioService(
                                wasActive = wasActive,
                                isSessionRunning = cur.isSessionRunning,
                                isRecordingActive = cur.isRecordingActive,
                                isSessionStarting = coordinator.isSessionStarting(),
                                idleTimedOut = true
                            )
                        ) {
                            stopSelfCleanly()
                        }
                    }
                }
                val isEn = isEnglishUi()
                val sec = state.elapsedMs / 1000L
                val previewZh = formatContent(state, isEn)
                if (
                    sec != lastSec ||
                    previewZh != lastText ||
                    lastPaused != state.isPaused ||
                    lastSource != state.activeAudioSource ||
                    lastBlock != state.captureBlockReason ||
                    isEn != lastEn
                ) {
                    lastSec = sec
                    lastText = previewZh
                    lastPaused = state.isPaused
                    lastSource = state.activeAudioSource
                    lastBlock = state.captureBlockReason
                    lastEn = isEn
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIFICATION_ID, buildNotification(formatTitle(state, isEn), previewZh, state.isPaused, isEn))
                }
            }
        }
    }

    private fun formatTitle(state: DailySessionUiState, isEn: Boolean): String {
        val modeText = if (isEn) {
            if (state.isMeetingUpgraded) "Meeting" else "Daily"
        } else {
            if (state.isMeetingUpgraded) "会议模式" else "日常听译"
        }
        val srcTag = if (isEn) {
            when (state.activeAudioSource) {
                AudioSources.PLAYBACK -> "System Audio"
                AudioSources.CALL_SPEAKER -> "Speakerphone"
                else -> "Mic"
            }
        } else {
            when (state.activeAudioSource) {
                AudioSources.PLAYBACK -> "系统内录"
                AudioSources.CALL_SPEAKER -> "免提通话"
                else -> "麦克风"
            }
        }
        val pauseTag = if (state.isPaused) (if (isEn) " · Paused" else " · 已暂停") else ""
        return "$modeText · $srcTag · ${formatTimer(state.elapsedMs)}$pauseTag"
    }

    private fun formatContent(state: DailySessionUiState, isEn: Boolean): String {
        val blockNote = when (state.captureBlockReason) {
            CaptureBlockReason.VOIP_PLAYBACK_BLOCKED ->
                if (isEn) "VoIP call blocked from System Audio capture — use external speaker + Speakerphone mode"
                else "通话音频受系统限制无法内录，建议另一台设备外放并用免提通话采集"
            CaptureBlockReason.MIC_SILENCED_BY_CALL ->
                if (isEn) "Another call app holds the mic; Android silenced capture"
                else "通话应用占用麦克风，系统已将本机采集静音"
            CaptureBlockReason.PLAYBACK_SILENT_DRM_OR_IDLE ->
                if (isEn) "System Audio silent for 3s (protected or muted app)"
                else "系统内录连续 3 秒静音（目标应用可能禁止内录）"
            CaptureBlockReason.NONE -> null
        }
        if (blockNote != null) return blockNote
        if (state.needsAudioSourceSelection) {
            return if (isEn) "System audio consent unavailable — paused. Please select an audio source."
            else "内录授权失效，已暂停收音，请手动选择音源"
        }
        if (state.isThermalAsrPaused && !state.isPaused) {
            return if (isEn) "Thermal pure-record protection active (M4A recording continuing)"
            else "温控纯录保底中（已暂停实时识别与翻译，M4A 持续录盘）"
        }
        return state.liveDraft?.chinesePreview?.takeIf { it.isNotBlank() }
            ?: state.liveDraft?.danishPreview?.takeIf { it.isNotBlank() && it != "..." }
            ?: state.utterances.lastOrNull()?.entity?.chineseTranslation?.takeIf { it.isNotBlank() }
            ?: if (isEn) "Listening (${state.sourceLang.code.uppercase()})..." else "等待${state.sourceLang.displayName}语音..."
    }

    private fun stopSelfCleanly() {
        idleWatchdogJob?.cancel()
        idleWatchdogJob = null
        observerJob?.cancel()
        observerJob = null
        settingsObserverJob?.cancel()
        settingsObserverJob = null
        isProjectionForeground = false
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        idleWatchdogJob?.cancel()
        idleWatchdogJob = null
        observerJob?.cancel()
        settingsObserverJob?.cancel()
        scope.cancel()
        isProjectionForeground = false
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
            description = "用于保持日常对话与会议离线语音识别、系统内录与 M4A 录盘不中断"
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, content: String, isPaused: Boolean, isEn: Boolean): Notification {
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

        val pausePending = PendingIntent.getService(
            this,
            1,
            Intent(this, AudioSessionService::class.java).setAction(ACTION_PAUSE_RESUME),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPending = PendingIntent.getService(
            this,
            2,
            Intent(this, AudioSessionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val overlayPending = PendingIntent.getService(
            this,
            3,
            Intent(this, AudioSessionService::class.java).setAction(ACTION_EXPAND_OVERLAY),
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
                android.R.drawable.ic_menu_view,
                if (isEn) "Overlay" else "展开悬浮窗",
                overlayPending
            )
            .addAction(
                if (isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                if (isEn) (if (isPaused) "Resume" else "Pause") else (if (isPaused) "继续" else "暂停"),
                pausePending
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, if (isEn) "Stop" else "结束", stopPending)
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
        private const val START_IDLE_TIMEOUT_MS = 3_000L
        const val ACTION_START = "com.dkapp.session.ACTION_START"
        const val ACTION_PAUSE_RESUME = "com.dkapp.session.ACTION_PAUSE_RESUME"
        const val ACTION_STOP = "com.dkapp.session.ACTION_STOP"
        const val ACTION_EXPAND_OVERLAY = "com.dkapp.session.ACTION_EXPAND_OVERLAY"
        const val ACTION_UPGRADE_MEDIA_PROJECTION = "com.dkapp.session.ACTION_UPGRADE_MEDIA_PROJECTION"
        const val ACTION_DOWNGRADE_TO_MIC = "com.dkapp.session.ACTION_DOWNGRADE_TO_MIC"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        fun startService(context: Context) {
            val provider = context.applicationContext as? DailySessionDependenciesProvider
            if (!shouldAllowAudioForegroundLaunch(provider?.isMicCaptureDisabled == true)) return
            val intent = Intent(context, AudioSessionService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun upgradeToMediaProjection(context: Context, resultCode: Int, resultData: Intent) {
            val provider = context.applicationContext as? DailySessionDependenciesProvider
            if (!shouldAllowAudioForegroundLaunch(provider?.isMicCaptureDisabled == true)) {
                provider?.dailySessionCoordinator?.onMediaProjectionConsentDenied()
                return
            }
            val intent = Intent(context, AudioSessionService::class.java)
                .setAction(ACTION_UPGRADE_MEDIA_PROJECTION)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, resultData)
            ContextCompat.startForegroundService(context, intent)
        }

        fun downgradeToMic(context: Context) {
            val intent = Intent(context, AudioSessionService::class.java).setAction(ACTION_DOWNGRADE_TO_MIC)
            context.startService(intent)
        }

        fun stopService(context: Context) {
            val intent = Intent(context, AudioSessionService::class.java)
            context.stopService(intent)
        }
    }
}
