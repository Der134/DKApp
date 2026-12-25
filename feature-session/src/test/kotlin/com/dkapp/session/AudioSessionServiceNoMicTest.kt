package com.dkapp.session

import com.dkapp.mt.ClockReviewRequired
import com.dkapp.mt.NumberReviewRequired
import com.dkapp.mt.WeekReviewRequired
import com.dkapp.ui.DkStringsEn
import com.dkapp.ui.DkStringsZh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioSessionServiceNoMicTest {

    @Test
    fun `micCaptureDisabled always prevents AudioSessionService from staying alive`() {
        assertFalse(
            shouldKeepAudioServiceOnStart(
                hasMicPermission = true,
                hasCoordinator = true,
                isCoreModelsReady = true,
                isSessionRunning = true,
                canStartOrIsStarting = true,
                micCaptureDisabled = true
            )
        )
        assertFalse(
            shouldKeepAudioServiceOnStart(
                hasMicPermission = true,
                hasCoordinator = true,
                isCoreModelsReady = true,
                isSessionRunning = false,
                canStartOrIsStarting = true,
                micCaptureDisabled = true
            )
        )
        assertFalse(shouldAllowAudioForegroundLaunch(micCaptureDisabled = true))
        assertTrue(shouldAllowAudioForegroundLaunch(micCaptureDisabled = false))
    }

    @Test
    fun `normal build keeps AudioSessionService when mic permission and readiness hold`() {
        assertTrue(
            shouldKeepAudioServiceOnStart(
                hasMicPermission = true,
                hasCoordinator = true,
                isCoreModelsReady = true,
                isSessionRunning = false,
                canStartOrIsStarting = true,
                micCaptureDisabled = false
            )
        )
        assertFalse(
            shouldKeepAudioServiceOnStart(
                hasMicPermission = false,
                hasCoordinator = true,
                isCoreModelsReady = true,
                isSessionRunning = false,
                canStartOrIsStarting = true,
                micCaptureDisabled = false
            )
        )
    }

    @Test
    fun `resolveReviewPrompt localizes both exception messages and reason codes`() {
        assertEquals(DkStringsZh.checkClockInSource, resolveReviewPrompt(ClockReviewRequired.MESSAGE, DkStringsZh))
        assertEquals(DkStringsEn.checkClockInSource, resolveReviewPrompt("INCOMPLETE_CLOCK", DkStringsEn))
        assertEquals(DkStringsZh.checkWeekInSource, resolveReviewPrompt(WeekReviewRequired.MESSAGE, DkStringsZh))
        assertEquals(DkStringsEn.checkWeekInSource, resolveReviewPrompt("AMBIGUOUS_SOURCE", DkStringsEn))
        assertEquals(DkStringsZh.checkNumberInSource, resolveReviewPrompt(NumberReviewRequired.MESSAGE, DkStringsZh))
        assertEquals(DkStringsEn.checkNumberInSource, resolveReviewPrompt("AMOUNT_MISMATCH", DkStringsEn))
        assertEquals(DkStringsEn.checkNumberInSource, resolveReviewPrompt("MALFORMED_DANISH_NUMERAL", DkStringsEn))
        assertNull(resolveReviewPrompt(null, DkStringsEn))
        assertNull(resolveReviewPrompt("MT_EMPTY", DkStringsEn))
    }
}
