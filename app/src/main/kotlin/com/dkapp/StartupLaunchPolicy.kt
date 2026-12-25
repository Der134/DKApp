package com.dkapp

/**
 * 纯 Kotlin 冷启动与权限回调策略（单测可直测，不依赖 Android Framework）：
 * - 当开启「自动待机」(autoStartRecording == false) 或从外部跨应用划词查词 (EXTRA_OPEN_DICT_QUERY) 进入时：
 *   不触发 startNewDailySession()，不预热声学引擎，也不在启动瞬间强弹麦克风权限弹窗；
 * - 仅当从快捷磁贴启动悬浮窗，或用户在自动开始模式下处于 Live 主页、或点击 SilkOrb 主动请求开录时才拉起采集。
 */
object StartupLaunchPolicy {

    enum class ColdLaunchAction {
        LAUNCH_OVERLAY,
        REQUEST_MIC_FOR_OVERLAY,
        START_DAILY_SESSION,
        REQUEST_MIC_FOR_DAILY,
        STANDBY
    }

    fun decideColdLaunch(
        launchedFromTileOverlay: Boolean,
        hasExternalDictQuery: Boolean,
        isModelOnboarding: Boolean,
        isSessionRunning: Boolean,
        autoStartRecording: Boolean,
        hasMicPermission: Boolean,
        micCaptureDisabled: Boolean = false
    ): ColdLaunchAction {
        if (micCaptureDisabled) {
            return ColdLaunchAction.STANDBY
        }
        if (launchedFromTileOverlay) {
            return if (hasMicPermission) {
                ColdLaunchAction.LAUNCH_OVERLAY
            } else {
                ColdLaunchAction.REQUEST_MIC_FOR_OVERLAY
            }
        }
        if (hasExternalDictQuery || isModelOnboarding || isSessionRunning || !autoStartRecording) {
            return ColdLaunchAction.STANDBY
        }
        return if (hasMicPermission) {
            ColdLaunchAction.START_DAILY_SESSION
        } else {
            ColdLaunchAction.REQUEST_MIC_FOR_DAILY
        }
    }

    fun shouldStartDailyAfterMicConsent(
        granted: Boolean,
        pendingOverlayAfterConsent: Boolean,
        inMainLiveTab: Boolean,
        isSessionRunning: Boolean,
        autoStartRecording: Boolean,
        userInitiatedStartFromOrb: Boolean,
        micCaptureDisabled: Boolean = false
    ): Boolean {
        if (micCaptureDisabled || !granted || pendingOverlayAfterConsent || !inMainLiveTab || isSessionRunning) {
            return false
        }
        return userInitiatedStartFromOrb || autoStartRecording
    }
}
