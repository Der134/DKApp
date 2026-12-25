package com.dkapp.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DkStringsTest {

    @Test
    fun `language normalization handles en zh and invalid values`() {
        assertEquals(AppUiLanguage.EN, AppUiLanguage.fromCode("en"))
        assertEquals(AppUiLanguage.EN, AppUiLanguage.fromCode("EN"))
        assertEquals(AppUiLanguage.ZH, AppUiLanguage.fromCode("zh"))
        assertEquals(AppUiLanguage.ZH, AppUiLanguage.fromCode(null))
        assertEquals(AppUiLanguage.ZH, AppUiLanguage.fromCode("da"))
    }

    @Test
    fun `both ZH and EN dictionaries have non-blank entries`() {
        listOf(DkStringsZh, DkStringsEn).forEach { dict ->
            assertTrue(dict.settingsTitle.isNotBlank())
            assertTrue(dict.drawerLanguageSection.isNotBlank())
            assertTrue(dict.emptySubtitleOffline.isNotBlank())
            assertTrue(dict.reviewExportTitle.isNotBlank())
            assertTrue(dict.benchTitle.isNotBlank())
            assertTrue(dict.navTabLive.isNotBlank())
            assertTrue(dict.navTabDict.isNotBlank())
            assertTrue(dict.navTabHistory.isNotBlank())
            assertTrue(dict.processTextTitle.isNotBlank())
        }
        assertNotEquals(DkStringsZh.sourceMic, DkStringsEn.sourceMic)
        assertNotEquals(DkStringsZh.statusListening, DkStringsEn.statusListening)
        assertNotEquals(DkStringsZh.settingsIconsCardTitle, DkStringsEn.settingsIconsCardTitle)
    }

    @Test
    fun `language pair badge and source labels map cleanly in both languages`() {
        assertEquals("丹 → 中", DkStringsZh.langPairBadge("da", "zh"))
        assertEquals("DA → ZH", DkStringsEn.langPairBadge("da", "zh"))
        assertEquals("中/英 → 英", DkStringsZh.langPairBadge("zh_en", "en"))
        assertEquals("ZH/EN → EN", DkStringsEn.langPairBadge("zh_en", "en"))

        assertEquals("系统内录", DkStringsZh.audioSourceLabel("PLAYBACK"))
        assertEquals("System Audio", DkStringsEn.audioSourceLabel("PLAYBACK"))
        assertEquals("免提通话", DkStringsZh.audioSourceLabel("CALL_SPEAKER"))
        assertEquals("Speakerphone", DkStringsEn.audioSourceLabel("CALL_SPEAKER"))

        assertEquals("户外日光", DkStringsZh.themeShortLabel(DkThemeVariant.DAYLIGHT))
        assertEquals("Daylight", DkStringsEn.themeShortLabel(DkThemeVariant.DAYLIGHT))
        assertEquals("名词", DkStringsZh.posShortLabel("noun"))
        assertEquals("动词", DkStringsZh.posShortLabel("verb"))
        assertTrue(DkStringsZh.settingsLaunchStandbyTitle.isNotBlank())
        assertTrue(DkStringsEn.settingsLaunchStandbyTitle.isNotBlank())
        assertTrue(DkStringsZh.captureBlockVoipPlayback.isNotBlank())
        assertTrue(DkStringsEn.captureBlockVoipPlayback.isNotBlank())
        assertTrue(DkStringsZh.captureBlockMicSilenced.isNotBlank())
        assertTrue(DkStringsEn.captureBlockMicSilenced.isNotBlank())
        assertTrue(DkStringsZh.captureBlockMediaProtected.isNotBlank())
        assertTrue(DkStringsEn.captureBlockMediaProtected.isNotBlank())
        assertTrue(DkStringsZh.reviewReclusterDialogTitle.isNotBlank())
        assertTrue(DkStringsEn.reviewReclusterDialogTitle.isNotBlank())
        assertTrue(DkStringsZh.settingsQuantIq4.isNotBlank())
        assertTrue(DkStringsEn.settingsQuantIq4.isNotBlank())
        assertTrue(DkStringsZh.benchRunSm8850AuditBtn.isNotBlank())
        assertTrue(DkStringsEn.benchRunSm8850AuditBtn.isNotBlank())
        assertTrue(DkStringsZh.dictConceptChip.isNotBlank())
        assertTrue(DkStringsEn.dictConceptChip.isNotBlank())
        assertTrue(DkStringsZh.historySemanticSectionTitle.isNotBlank())
        assertTrue(DkStringsEn.historySemanticSectionTitle.isNotBlank())
        assertTrue(DkStringsZh.dictOcrTranslateZhBtn.isNotBlank())
        assertTrue(DkStringsEn.dictOcrTranslateZhBtn.isNotBlank())
        assertTrue(DkStringsZh.promptTtsRouteSpeakerMuted.isNotBlank())
        assertTrue(DkStringsEn.promptTtsRouteSpeakerMuted.isNotBlank())
        assertTrue(DkStringsZh.reviewRefineLiveRecordingWarning.isNotBlank())
        assertTrue(DkStringsEn.reviewRefineLiveRecordingWarning.isNotBlank())
        assertTrue(DkStringsZh.checkNumberInSource.isNotBlank())
        assertTrue(DkStringsEn.checkNumberInSource.isNotBlank())
        assertNotEquals(DkStringsZh.checkNumberInSource, DkStringsEn.checkNumberInSource)
    }
}
