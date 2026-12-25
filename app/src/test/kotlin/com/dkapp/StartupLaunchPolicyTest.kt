package com.dkapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupLaunchPolicyTest {

    @Test
    fun `standby mode never auto-starts session or prompts mic dialog on cold launch`() {
        val withPerm = StartupLaunchPolicy.decideColdLaunch(
            launchedFromTileOverlay = false,
            hasExternalDictQuery = false,
            isModelOnboarding = false,
            isSessionRunning = false,
            autoStartRecording = false,
            hasMicPermission = true
        )
        assertEquals(StartupLaunchPolicy.ColdLaunchAction.STANDBY, withPerm)

        val withoutPerm = StartupLaunchPolicy.decideColdLaunch(
            launchedFromTileOverlay = false,
            hasExternalDictQuery = false,
            isModelOnboarding = false,
            isSessionRunning = false,
            autoStartRecording = false,
            hasMicPermission = false
        )
        assertEquals(StartupLaunchPolicy.ColdLaunchAction.STANDBY, withoutPerm)
    }

    @Test
    fun `auto-start mode launches session when permitted or requests mic when missing`() {
        val ready = StartupLaunchPolicy.decideColdLaunch(
            launchedFromTileOverlay = false,
            hasExternalDictQuery = false,
            isModelOnboarding = false,
            isSessionRunning = false,
            autoStartRecording = true,
            hasMicPermission = true
        )
        assertEquals(StartupLaunchPolicy.ColdLaunchAction.START_DAILY_SESSION, ready)

        val needPerm = StartupLaunchPolicy.decideColdLaunch(
            launchedFromTileOverlay = false,
            hasExternalDictQuery = false,
            isModelOnboarding = false,
            isSessionRunning = false,
            autoStartRecording = true,
            hasMicPermission = false
        )
        assertEquals(StartupLaunchPolicy.ColdLaunchAction.REQUEST_MIC_FOR_DAILY, needPerm)
    }

    @Test
    fun `external process text launch suppresses auto recording even when autoStart is enabled`() {
        val action = StartupLaunchPolicy.decideColdLaunch(
            launchedFromTileOverlay = false,
            hasExternalDictQuery = true,
            isModelOnboarding = false,
            isSessionRunning = false,
            autoStartRecording = true,
            hasMicPermission = true
        )
        assertEquals(StartupLaunchPolicy.ColdLaunchAction.STANDBY, action)
    }

    @Test
    fun `tile overlay launch requests overlay or mic permission regardless of autoStart`() {
        assertEquals(
            StartupLaunchPolicy.ColdLaunchAction.LAUNCH_OVERLAY,
            StartupLaunchPolicy.decideColdLaunch(
                launchedFromTileOverlay = true,
                hasExternalDictQuery = false,
                isModelOnboarding = false,
                isSessionRunning = false,
                autoStartRecording = false,
                hasMicPermission = true
            )
        )
        assertEquals(
            StartupLaunchPolicy.ColdLaunchAction.REQUEST_MIC_FOR_OVERLAY,
            StartupLaunchPolicy.decideColdLaunch(
                launchedFromTileOverlay = true,
                hasExternalDictQuery = false,
                isModelOnboarding = false,
                isSessionRunning = false,
                autoStartRecording = false,
                hasMicPermission = false
            )
        )
    }

    @Test
    fun `permission grant starts daily only in auto-start mode or when user tapped SilkOrb`() {
        assertFalse(
            StartupLaunchPolicy.shouldStartDailyAfterMicConsent(
                granted = true,
                pendingOverlayAfterConsent = false,
                inMainLiveTab = true,
                isSessionRunning = false,
                autoStartRecording = false,
                userInitiatedStartFromOrb = false
            )
        )
        assertTrue(
            StartupLaunchPolicy.shouldStartDailyAfterMicConsent(
                granted = true,
                pendingOverlayAfterConsent = false,
                inMainLiveTab = true,
                isSessionRunning = false,
                autoStartRecording = false,
                userInitiatedStartFromOrb = true
            )
        )
        assertTrue(
            StartupLaunchPolicy.shouldStartDailyAfterMicConsent(
                granted = true,
                pendingOverlayAfterConsent = false,
                inMainLiveTab = true,
                isSessionRunning = false,
                autoStartRecording = true,
                userInitiatedStartFromOrb = false
            )
        )
    }

    @Test
    fun `micCaptureDisabled forces standby on cold launch and blocks consent start`() {
        assertEquals(
            StartupLaunchPolicy.ColdLaunchAction.STANDBY,
            StartupLaunchPolicy.decideColdLaunch(
                launchedFromTileOverlay = true,
                hasExternalDictQuery = false,
                isModelOnboarding = false,
                isSessionRunning = false,
                autoStartRecording = true,
                hasMicPermission = true,
                micCaptureDisabled = true
            )
        )
        assertEquals(
            StartupLaunchPolicy.ColdLaunchAction.STANDBY,
            StartupLaunchPolicy.decideColdLaunch(
                launchedFromTileOverlay = false,
                hasExternalDictQuery = false,
                isModelOnboarding = false,
                isSessionRunning = false,
                autoStartRecording = true,
                hasMicPermission = true,
                micCaptureDisabled = true
            )
        )
        assertEquals(
            StartupLaunchPolicy.ColdLaunchAction.STANDBY,
            StartupLaunchPolicy.decideColdLaunch(
                launchedFromTileOverlay = false,
                hasExternalDictQuery = false,
                isModelOnboarding = false,
                isSessionRunning = false,
                autoStartRecording = true,
                hasMicPermission = false,
                micCaptureDisabled = true
            )
        )
        assertFalse(
            StartupLaunchPolicy.shouldStartDailyAfterMicConsent(
                granted = true,
                pendingOverlayAfterConsent = false,
                inMainLiveTab = true,
                isSessionRunning = false,
                autoStartRecording = true,
                userInitiatedStartFromOrb = true,
                micCaptureDisabled = true
            )
        )
    }
}
