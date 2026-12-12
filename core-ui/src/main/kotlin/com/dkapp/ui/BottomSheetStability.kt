package com.dkapp.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity

/**
 * Intercepts leftover upward scroll/fling overscroll so it never leaks into
 * Material 3's ModalBottomSheet AnchoredDraggableState while keeping downward
 * swipe-to-dismiss gestures untouched.
 */
internal object ConsumeUpwardSheetOverscrollConnection : NestedScrollConnection {
    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource
    ): Offset = if (available.y < 0f) Offset(0f, available.y) else Offset.Zero

    override suspend fun onPostFling(
        consumed: Velocity,
        available: Velocity
    ): Velocity = if (available.y < 0f) Velocity(0f, available.y) else Velocity.Zero
}

/**
 * Prevents upward scroll/fling overscroll inside scrollable bottom sheet
 * content from triggering ModalBottomSheet bounce loops (b/285847707, b/486562294).
 */
fun Modifier.consumeUpwardSheetOverscroll(): Modifier =
    nestedScroll(ConsumeUpwardSheetOverscrollConnection)
