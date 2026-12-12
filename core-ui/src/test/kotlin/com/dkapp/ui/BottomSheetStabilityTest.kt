package com.dkapp.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class BottomSheetStabilityTest {

    @Test
    fun onPostScroll_consumesOnlyNegativeVerticalOverscroll() {
        val upward = ConsumeUpwardSheetOverscrollConnection.onPostScroll(
            consumed = Offset.Zero,
            available = Offset(12f, -45f),
            source = NestedScrollSource.UserInput
        )
        assertEquals(Offset(0f, -45f), upward)

        val zero = ConsumeUpwardSheetOverscrollConnection.onPostScroll(
            consumed = Offset.Zero,
            available = Offset(12f, 0f),
            source = NestedScrollSource.UserInput
        )
        assertEquals(Offset.Zero, zero)

        val downward = ConsumeUpwardSheetOverscrollConnection.onPostScroll(
            consumed = Offset.Zero,
            available = Offset(12f, 45f),
            source = NestedScrollSource.UserInput
        )
        assertEquals(Offset.Zero, downward)
    }

    @Test
    fun onPostFling_consumesOnlyNegativeVerticalVelocity() = runBlocking {
        val upward = ConsumeUpwardSheetOverscrollConnection.onPostFling(
            consumed = Velocity.Zero,
            available = Velocity(100f, -5000f)
        )
        assertEquals(Velocity(0f, -5000f), upward)

        val zero = ConsumeUpwardSheetOverscrollConnection.onPostFling(
            consumed = Velocity.Zero,
            available = Velocity(100f, 0f)
        )
        assertEquals(Velocity.Zero, zero)

        val downward = ConsumeUpwardSheetOverscrollConnection.onPostFling(
            consumed = Velocity.Zero,
            available = Velocity(100f, 3000f)
        )
        assertEquals(Velocity.Zero, downward)
    }
}
