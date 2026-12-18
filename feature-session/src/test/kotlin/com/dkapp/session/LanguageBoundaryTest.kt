package com.dkapp.session

import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.SpokenLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LanguageBoundaryTest {

    @Test
    fun `fromCodeOrNull returns null for missing blank or unknown legacy language codes`() {
        assertNull(SpokenLanguage.fromCodeOrNull(null))
        assertNull(SpokenLanguage.fromCodeOrNull(""))
        assertNull(SpokenLanguage.fromCodeOrNull("   "))
        assertNull(SpokenLanguage.fromCodeOrNull("sv"))
        assertNull(SpokenLanguage.fromCodeOrNull("unknown"))

        assertEquals(SpokenLanguage.DA, SpokenLanguage.fromCodeOrNull("da"))
        assertEquals(SpokenLanguage.DA, SpokenLanguage.fromCodeOrNull("DA"))
        assertEquals(SpokenLanguage.ZH, SpokenLanguage.fromCodeOrNull("zh"))
        assertEquals(SpokenLanguage.EN, SpokenLanguage.fromCodeOrNull("en"))
        assertEquals(SpokenLanguage.ZH_EN_AUTO, SpokenLanguage.fromCodeOrNull("zh_en"))
    }

    @Test
    fun `language timeline slices mid-utterance switch at exact sample boundary`() {
        val timeline = LanguageTimelineRegistry()
        timeline.reset(
            source = SpokenLanguage.DA,
            target = SpokenLanguage.ZH,
            asrEngine = ActiveAsrKind.PIANISSIMO_DA
        )
        timeline.recordSwitch(
            atSample = 16_000L,
            source = SpokenLanguage.EN,
            target = SpokenLanguage.ZH,
            asrEngine = ActiveAsrKind.XASR_ZH_EN
        )

        val pcm = FloatArray(32_000) { it.toFloat() }
        val slices = timeline.sliceByBoundaries(
            startSample = 0L,
            endSample = 32_000L,
            samples = pcm,
            fallbackSource = SpokenLanguage.EN,
            fallbackTarget = SpokenLanguage.ZH,
            fallbackAsr = ActiveAsrKind.XASR_ZH_EN
        )

        assertEquals(2, slices.size)
        assertEquals(SpokenLanguage.DA, slices[0].sourceLang)
        assertEquals(ActiveAsrKind.PIANISSIMO_DA, slices[0].asrEngine)
        assertEquals(0L, slices[0].startSample)
        assertEquals(16_000L, slices[0].endSample)
        assertEquals(16_000, slices[0].samples.size)

        assertEquals(SpokenLanguage.EN, slices[1].sourceLang)
        assertEquals(ActiveAsrKind.XASR_ZH_EN, slices[1].asrEngine)
        assertEquals(16_000L, slices[1].startSample)
        assertEquals(32_000L, slices[1].endSample)
        assertEquals(16_000, slices[1].samples.size)
    }

    @Test
    fun `queued segment before switch keeps original DA attribution`() {
        val timeline = LanguageTimelineRegistry()
        timeline.reset(SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PIANISSIMO_DA)
        timeline.recordSwitch(32_000L, SpokenLanguage.EN, SpokenLanguage.ZH, ActiveAsrKind.XASR_ZH_EN)

        val slices = timeline.sliceByBoundaries(
            startSample = 8_000L,
            endSample = 24_000L,
            samples = FloatArray(16_000),
            fallbackSource = SpokenLanguage.EN,
            fallbackTarget = SpokenLanguage.ZH,
            fallbackAsr = ActiveAsrKind.XASR_ZH_EN
        )
        assertEquals(1, slices.size)
        assertEquals(SpokenLanguage.DA, slices[0].sourceLang)
        assertEquals(ActiveAsrKind.PIANISSIMO_DA, slices[0].asrEngine)
    }
}
