package com.dkapp

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class KeyboardShortcutPolicyTest {

    @Test
    fun `ctrl space is disabled while ctrl shift s toggles recording`() {
        assertEquals(
            DkShortcutAction.NONE,
            KeyboardShortcutPolicy.resolvePreviewShortcut(
                keyCode = KeyEvent.KEYCODE_SPACE,
                isActionDown = true,
                repeatCount = 0,
                isCtrlPressed = true,
                isShiftPressed = false,
                isAltPressed = false,
                isMetaPressed = false
            )
        )
        assertEquals(
            DkShortcutAction.TOGGLE_RECORDING,
            KeyboardShortcutPolicy.resolvePreviewShortcut(
                keyCode = KeyEvent.KEYCODE_S,
                isActionDown = true,
                repeatCount = 0,
                isCtrlPressed = true,
                isShiftPressed = true,
                isAltPressed = false,
                isMetaPressed = false
            )
        )
        assertEquals(
            DkShortcutAction.OPEN_LOOKUP,
            KeyboardShortcutPolicy.resolvePreviewShortcut(
                keyCode = KeyEvent.KEYCODE_K,
                isActionDown = true,
                repeatCount = 0,
                isCtrlPressed = true,
                isShiftPressed = false,
                isAltPressed = false,
                isMetaPressed = false
            )
        )
        assertEquals(
            DkShortcutAction.OPEN_PROMPT,
            KeyboardShortcutPolicy.resolvePreviewShortcut(
                keyCode = KeyEvent.KEYCODE_P,
                isActionDown = true,
                repeatCount = 0,
                isCtrlPressed = true,
                isShiftPressed = false,
                isAltPressed = false,
                isMetaPressed = false
            )
        )
        assertEquals(
            DkShortcutAction.HANDLE_ESCAPE,
            KeyboardShortcutPolicy.resolvePreviewShortcut(
                keyCode = KeyEvent.KEYCODE_ESCAPE,
                isActionDown = true,
                repeatCount = 0,
                isCtrlPressed = false,
                isShiftPressed = false,
                isAltPressed = false,
                isMetaPressed = false
            )
        )
    }

    @Test
    fun `bare space requires live main tab, action down, repeat 0, and no modal or input focus`() {
        assertEquals(
            DkShortcutAction.TOGGLE_RECORDING,
            KeyboardShortcutPolicy.resolveBubbledBareSpace(
                keyCode = KeyEvent.KEYCODE_SPACE,
                isActionDown = true,
                repeatCount = 0,
                isCtrlPressed = false,
                isShiftPressed = false,
                isAltPressed = false,
                isMetaPressed = false,
                inLiveMainTab = true,
                hasBlockingOverlay = false,
                isTextInputFocused = false
            )
        )
        assertEquals(
            DkShortcutAction.NONE,
            KeyboardShortcutPolicy.resolveBubbledBareSpace(
                keyCode = KeyEvent.KEYCODE_SPACE,
                isActionDown = true,
                repeatCount = 1,
                isCtrlPressed = false,
                isShiftPressed = false,
                isAltPressed = false,
                isMetaPressed = false,
                inLiveMainTab = true,
                hasBlockingOverlay = false,
                isTextInputFocused = false
            )
        )
        assertEquals(
            DkShortcutAction.NONE,
            KeyboardShortcutPolicy.resolveBubbledBareSpace(
                keyCode = KeyEvent.KEYCODE_SPACE,
                isActionDown = true,
                repeatCount = 0,
                isCtrlPressed = false,
                isShiftPressed = false,
                isAltPressed = false,
                isMetaPressed = false,
                inLiveMainTab = false,
                hasBlockingOverlay = false,
                isTextInputFocused = false
            )
        )
        assertEquals(
            DkShortcutAction.NONE,
            KeyboardShortcutPolicy.resolveBubbledBareSpace(
                keyCode = KeyEvent.KEYCODE_SPACE,
                isActionDown = true,
                repeatCount = 0,
                isCtrlPressed = false,
                isShiftPressed = false,
                isAltPressed = false,
                isMetaPressed = false,
                inLiveMainTab = true,
                hasBlockingOverlay = true,
                isTextInputFocused = false
            )
        )
        assertEquals(
            DkShortcutAction.NONE,
            KeyboardShortcutPolicy.resolveBubbledBareSpace(
                keyCode = KeyEvent.KEYCODE_SPACE,
                isActionDown = true,
                repeatCount = 0,
                isCtrlPressed = false,
                isShiftPressed = false,
                isAltPressed = false,
                isMetaPressed = false,
                inLiveMainTab = true,
                hasBlockingOverlay = false,
                isTextInputFocused = true
            )
        )
    }
}
