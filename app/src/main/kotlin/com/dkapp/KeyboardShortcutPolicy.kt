package com.dkapp

import android.view.KeyEvent

enum class DkShortcutAction {
    NONE,
    TOGGLE_RECORDING,
    OPEN_LOOKUP,
    OPEN_PROMPT,
    HANDLE_ESCAPE
}

/**
 * 纯 Kotlin 外接键盘快捷键分发策略：
 * - 废除 `Ctrl + Space`（避免与 Android/HyperOS 系统切换输入法冲突），改用 `Ctrl + Shift + S` 兜底启停；
 * - 预览阶段 (`onPreviewKeyEvent`) 拦截 `Ctrl+Shift+S` / `Ctrl+K` / `Ctrl+P` / `Esc`；
 * - 冒泡阶段 (`onKeyEvent`) 仅在 Live 主Tab、无任何弹窗、无输入焦点、且未被子按钮/Chip 消费时响应裸 `Space`。
 */
object KeyboardShortcutPolicy {

    fun resolvePreviewShortcut(
        keyCode: Int,
        isActionDown: Boolean,
        repeatCount: Int,
        isCtrlPressed: Boolean,
        isShiftPressed: Boolean,
        isAltPressed: Boolean,
        isMetaPressed: Boolean
    ): DkShortcutAction {
        if (!isActionDown || repeatCount != 0) return DkShortcutAction.NONE
        if (isAltPressed || isMetaPressed) return DkShortcutAction.NONE

        return when {
            keyCode == KeyEvent.KEYCODE_ESCAPE && !isCtrlPressed && !isShiftPressed ->
                DkShortcutAction.HANDLE_ESCAPE
            isCtrlPressed && isShiftPressed && keyCode == KeyEvent.KEYCODE_S ->
                DkShortcutAction.TOGGLE_RECORDING
            isCtrlPressed && !isShiftPressed && keyCode == KeyEvent.KEYCODE_K ->
                DkShortcutAction.OPEN_LOOKUP
            isCtrlPressed && !isShiftPressed && keyCode == KeyEvent.KEYCODE_P ->
                DkShortcutAction.OPEN_PROMPT
            else -> DkShortcutAction.NONE
        }
    }

    fun resolveBubbledBareSpace(
        keyCode: Int,
        isActionDown: Boolean,
        repeatCount: Int,
        isCtrlPressed: Boolean,
        isShiftPressed: Boolean,
        isAltPressed: Boolean,
        isMetaPressed: Boolean,
        inLiveMainTab: Boolean,
        hasBlockingOverlay: Boolean,
        isTextInputFocused: Boolean
    ): DkShortcutAction {
        if (!isActionDown || repeatCount != 0) return DkShortcutAction.NONE
        if (keyCode != KeyEvent.KEYCODE_SPACE) return DkShortcutAction.NONE
        if (isCtrlPressed || isShiftPressed || isAltPressed || isMetaPressed) return DkShortcutAction.NONE
        if (!inLiveMainTab || hasBlockingOverlay || isTextInputFocused) return DkShortcutAction.NONE
        return DkShortcutAction.TOGGLE_RECORDING
    }
}
