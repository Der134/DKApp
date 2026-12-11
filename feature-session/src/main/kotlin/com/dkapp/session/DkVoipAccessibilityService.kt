package com.dkapp.session

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import com.dkapp.audio.AudioCaptureSource
import com.dkapp.audio.MicAudioCapturer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

/**
 * 极简零隐私无障碍通话并发拾音服务：
 * - 不申请、不读取窗口内容 (`canRetrieveWindowContent=false`)，也不订阅任何界面事件 (`eventTypes=0`)；
 * - 仅在通话并发模式启用时挂载一枚不可点击/不可聚焦的极简 `TYPE_ACCESSIBILITY_OVERLAY` 可见微徽标，
 *   满足 Android "Sharing Audio Input (service UI on top)" 并发录音豁免条件；
 * - 通过自身 Service 上下文为 `AudioRecord.Builder.setContext(...)` 提供归属上下文，绕开通话静音隔离。
 */
class DkVoipAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo = (serviceInfo ?: AccessibilityServiceInfo()).apply {
            eventTypes = 0
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            notificationTimeout = 0L
        }
        activeInstance = this
        _isConnected.value = true
        Log.i(
            TAG,
            "service_connected uid=${Process.myUid()} eventTypes=${serviceInfo?.eventTypes} canRetrieve=${serviceInfo?.canRetrieveWindowContent}"
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        detachAnchorSync()
        if (activeInstance === this) {
            activeInstance = null
        }
        _isConnected.value = false
        Log.i(TAG, "service_disconnected action=onUnbind")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        detachAnchorSync()
        if (activeInstance === this) {
            activeInstance = null
        }
        _isConnected.value = false
        Log.i(TAG, "service_disconnected action=onDestroy")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DkVoipA11y"

        private val mainHandler = Handler(Looper.getMainLooper())
        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        @Volatile
        private var activeInstance: DkVoipAccessibilityService? = null

        @Volatile
        private var anchorView: TextView? = null

        fun isServiceEnabledInSettings(context: Context): Boolean {
            if (_isConnected.value) return true
            val enabled = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull() ?: return false
            val cn = ComponentName(context, DkVoipAccessibilityService::class.java)
            val full = cn.flattenToString().lowercase()
            val short = cn.flattenToShortString().lowercase()
            return enabled.split(':').any { entry ->
                val norm = entry.trim().lowercase()
                norm == full || norm == short
            }
        }

        fun openAccessibilitySettings(context: Context) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }

        fun openAppDetailsSettings(context: Context) {
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null)
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }

        fun setOverlayAnchorVisible(visible: Boolean, statusLabel: String = "VoIP") {
            val block = {
                val svc = activeInstance
                if (!visible || svc == null) {
                    detachAnchorSync()
                } else {
                    attachOrUpdateAnchorSync(svc, statusLabel)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                block()
            } else {
                mainHandler.post(block)
            }
        }

        fun createConcurrentCapturer(
            audioSource: Int = MediaRecorder.AudioSource.VOICE_RECOGNITION
        ): AudioCaptureSource? {
            val svc = activeInstance ?: return null
            val sourceTag = if (audioSource == MediaRecorder.AudioSource.UNPROCESSED) "UNPROCESSED" else "VOICE_REC"
            setOverlayAnchorVisible(true, statusLabel = "VoIP · $sourceTag")
            return MicAudioCapturer(
                sampleRate = 16_000,
                frameSize = 512,
                context = svc,
                speakerphoneMode = true,
                audioSource = audioSource,
                attributionContext = svc,
                touchAudioRouting = false
            )
        }

        private fun attachOrUpdateAnchorSync(
            svc: DkVoipAccessibilityService,
            statusLabel: String
        ) {
            val existing = anchorView
            if (existing != null && existing.isAttachedToWindow) {
                existing.text = "● $statusLabel"
                Log.i(TAG, "anchor_updated label=$statusLabel")
                return
            }
            detachAnchorSync()
            val wm = svc.getSystemService(WINDOW_SERVICE) as? WindowManager ?: return
            val density = svc.resources.displayMetrics.density
            val hPad = (7f * density).roundToInt()
            val vPad = (3f * density).roundToInt()
            val view = TextView(svc).apply {
                text = "● $statusLabel"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                alpha = 0.85f
                setPadding(hPad, vPad, hPad, vPad)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10f * density
                    setColor(0xB818222E.toInt())
                    setStroke((1f * density).roundToInt(), 0x6649D5FF)
                }
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = (16f * density).roundToInt()
                y = (44f * density).roundToInt()
            }
            runCatching {
                wm.addView(view, lp)
                anchorView = view
                Log.i(TAG, "anchor_attached label=$statusLabel")
            }.onFailure { err ->
                Log.w(TAG, "anchor_attach_failed: ${err.message}", err)
            }
        }

        private fun detachAnchorSync() {
            val view = anchorView ?: return
            anchorView = null
            val wm = (view.context.getSystemService(WINDOW_SERVICE) as? WindowManager)
                ?: (activeInstance?.getSystemService(WINDOW_SERVICE) as? WindowManager)
            if (wm != null) {
                runCatching { wm.removeViewImmediate(view) }
                    .onFailure { err -> Log.w(TAG, "anchor_detach_failed: ${err.message}") }
            }
            Log.i(TAG, "anchor_detached")
        }
    }
}
