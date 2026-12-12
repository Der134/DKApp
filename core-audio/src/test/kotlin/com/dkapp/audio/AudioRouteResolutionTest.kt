package com.dkapp.audio

import android.media.AudioDeviceInfo
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioRouteResolutionTest {

    @Test
    fun `BLE speaker and external line or HDMI devices are NOT treated as full-duplex headsets`() {
        assertFalse(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_BLE_SPEAKER, Build.VERSION_CODES.TIRAMISU))
        assertFalse(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_BLE_BROADCAST, Build.VERSION_CODES.TIRAMISU))
        assertFalse(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_HDMI, Build.VERSION_CODES.TIRAMISU))
        assertFalse(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_HDMI_ARC, Build.VERSION_CODES.TIRAMISU))
        assertFalse(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_LINE_ANALOG, Build.VERSION_CODES.TIRAMISU))
        assertFalse(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_DOCK, Build.VERSION_CODES.TIRAMISU))
        assertFalse(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, Build.VERSION_CODES.TIRAMISU))
        assertFalse(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_HDMI_EARC, 37))
        assertFalse(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_DOCK_ANALOG, 37))
        assertFalse(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_MULTICHANNEL_GROUP, 37))
    }

    @Test
    fun `wired, BT, USB-C DAC, BLE headset and hearing aid ARE treated as full-duplex headsets`() {
        assertTrue(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADSET, Build.VERSION_CODES.TIRAMISU))
        assertTrue(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, Build.VERSION_CODES.TIRAMISU))
        assertTrue(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, Build.VERSION_CODES.TIRAMISU))
        assertTrue(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, Build.VERSION_CODES.TIRAMISU))
        assertTrue(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_USB_HEADSET, Build.VERSION_CODES.TIRAMISU))
        assertTrue(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_USB_DEVICE, Build.VERSION_CODES.TIRAMISU))
        assertTrue(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_HEARING_AID, Build.VERSION_CODES.TIRAMISU))
        assertTrue(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(AudioDeviceInfo.TYPE_BLE_HEADSET, Build.VERSION_CODES.TIRAMISU))
        assertTrue(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(33 /* TYPE_BLE_HEARING_AID */, 37))
        assertFalse(AudioRoutePlaybackManager.isFullDuplexHeadsetDeviceType(33 /* TYPE_BLE_HEARING_AID */, 36))
    }

    @Test
    fun `resolveOutputRoute handles tablet without earpiece and phone with earpiece`() {
        // Non-recording phone without headset -> SPEAKER (never downgrade to quiet earpiece)
        assertEquals(
            OutputRoute.SPEAKER,
            AudioRoutePlaybackManager.resolveOutputRoute(
                headsetConnected = false,
                hasEarpiece = true,
                isRecordingActive = false,
                forceSpeaker = false
            )
        )
        // Recording phone without headset -> EARPIECE
        assertEquals(
            OutputRoute.EARPIECE,
            AudioRoutePlaybackManager.resolveOutputRoute(
                headsetConnected = false,
                hasEarpiece = true,
                isRecordingActive = true,
                forceSpeaker = false
            )
        )
        // Recording tablet (no earpiece) without headset -> SPEAKER (triggers ASR mute guard)
        assertEquals(
            OutputRoute.SPEAKER,
            AudioRoutePlaybackManager.resolveOutputRoute(
                headsetConnected = false,
                hasEarpiece = false,
                isRecordingActive = true,
                forceSpeaker = false
            )
        )
        // Recording tablet with headset -> HEADSET (full-duplex)
        assertEquals(
            OutputRoute.HEADSET,
            AudioRoutePlaybackManager.resolveOutputRoute(
                headsetConnected = true,
                hasEarpiece = false,
                isRecordingActive = true,
                forceSpeaker = false
            )
        )
        // Recording tablet with headset + forceSpeaker -> SPEAKER
        assertEquals(
            OutputRoute.SPEAKER,
            AudioRoutePlaybackManager.resolveOutputRoute(
                headsetConnected = true,
                hasEarpiece = false,
                isRecordingActive = true,
                forceSpeaker = true
            )
        )
    }
}
