package com.dkapp.session

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * 轻量透明 MediaProjection 授权代理 Activity：
 * - 严格遵守 Android 14/15/16+ 铁律：仅向系统弹出授权框，拿到有效 `resultCode + resultData` 后
 *   立即交给 `AudioSessionService` 升级 FGS Type 为 `MICROPHONE | MEDIA_PROJECTION` 并销毁自身；
 * - 一次性令牌用完即弃，切离 PLAYBACK 后禁止复用，再次切回必重拉本页重新授权。
 */
class MediaProjectionConsentActivity : ComponentActivity() {

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            AudioSessionService.upgradeToMediaProjection(this, result.resultCode, data)
        } else {
            val provider = application as? DailySessionDependenciesProvider
            provider?.dailySessionCoordinator?.onMediaProjectionConsentDenied()
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val provider = application as? DailySessionDependenciesProvider
        if (!shouldAllowAudioForegroundLaunch(provider?.isMicCaptureDisabled == true)) {
            provider?.dailySessionCoordinator?.onMediaProjectionConsentDenied()
            finish()
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    companion object {
        fun launch(context: Context) {
            val provider = context.applicationContext as? DailySessionDependenciesProvider
            if (!shouldAllowAudioForegroundLaunch(provider?.isMicCaptureDisabled == true)) {
                provider?.dailySessionCoordinator?.onMediaProjectionConsentDenied()
                return
            }
            val intent = Intent(context, MediaProjectionConsentActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
