package com.dkapp.overlay

import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.dkapp.session.AudioSessionService
import com.dkapp.session.DailySessionDependenciesProvider

/**
 * 下拉控制中心「DK 悬浮字幕」快捷磁贴：
 * - 严格遵守 Android 14–16 (targetSdk = 36) 红线：禁止调用已废弃的 `startActivityAndCollapse(Intent)`，
 *   必须使用 `startActivityAndCollapse(PendingIntent)`（API 34+）拉起主界面/授权页；
 * - 若在锁屏或后台直接拉起麦克风前台服务触发 `ForegroundServiceStartNotAllowedException`，
 *   优雅捕获并回退为通过 `PendingIntent` 拉起主界面（携带 `EXTRA_LAUNCH_OVERLAY`）。
 */
class DkOverlayTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTileState()
    }

    override fun onClick() {
        super.onClick()
        val provider = application as? DailySessionDependenciesProvider
        val coord = provider?.dailySessionCoordinator

        if (!Settings.canDrawOverlays(this) || coord == null || !coord.hasMicPermission()) {
            launchMainActivityForOverlay()
            return
        }

        try {
            if (!coord.uiState.value.isSessionRunning) {
                AudioSessionService.startService(this)
                coord.startNewDailySession()
            }
            OverlaySubtitleService.startExpanded(this)
            updateTileActive(active = true)
        } catch (err: Throwable) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && err is ForegroundServiceStartNotAllowedException) {
                launchMainActivityForOverlay()
            } else {
                launchMainActivityForOverlay()
            }
        }
    }

    private fun launchMainActivityForOverlay() {
        val intent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(EXTRA_LAUNCH_OVERLAY, true)
        } ?: return

        val pending = PendingIntent.getActivity(
            this,
            REQ_CODE_TILE_LAUNCH,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refreshTileState() {
        val provider = application as? DailySessionDependenciesProvider
        val active = provider?.dailySessionCoordinator?.uiState?.value?.isSessionRunning == true
        updateTileActive(active)
    }

    private fun updateTileActive(active: Boolean) {
        val tile = qsTile ?: return
        val provider = application as? DailySessionDependenciesProvider
        val isEn = provider?.appPreferences?.current()?.uiLanguage.equals("en", ignoreCase = true)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (isEn) "DK Subtitles" else "DK 悬浮字幕"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                isEn && active -> "Listening"
                isEn -> "Tap to start"
                active -> "听译运行中"
                else -> "点击开启"
            }
        }
        tile.updateTile()
    }

    companion object {
        const val EXTRA_LAUNCH_OVERLAY = "extra_launch_overlay"
        private const val REQ_CODE_TILE_LAUNCH = 4301
    }
}
