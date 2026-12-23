package com.dkapp.session

import com.dkapp.data.repo.preservePinnedFailureReasons
import com.dkapp.data.repo.selectRetryableFailedUtterances

import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.QuickPhraseEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.repo.QuickPhraseCachePolicy
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.SpokenLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C05 / C07 / C10 / C15 针对性单元测试（基于项目已有语料与纯状态逻辑，无新增依赖）。
 */
class DailySessionC05C07C10C15Test {

    // ==================== C05：空译防误完成与失败句安全重试 ====================

    @Test
    fun c05_blankAndWhitespaceTranslationsNeverCompleteAsDone() {
        val emptyOutcome = resolveLiveTranslationOutcome(rawTranslation = "", pinnedError = null)
        assertEquals(TranslationStates.FAILED, emptyOutcome.translationState)
        assertEquals("", emptyOutcome.chineseTranslation)
        assertEquals(FAILURE_REASON_BLANK_TRANSLATION, emptyOutcome.failureReason)
        assertTrue(emptyOutcome.isBlankFailure)

        val wsOutcome = resolveLiveTranslationOutcome(rawTranslation = "   \n\t ", pinnedError = "db lock")
        assertEquals(TranslationStates.FAILED, wsOutcome.translationState)
        assertEquals("", wsOutcome.chineseTranslation)
        assertEquals("PINNED_ENTITIES_FAILED:db lock;BLANK_TRANSLATION", wsOutcome.failureReason)
        assertTrue(wsOutcome.isBlankFailure)

        val okOutcome = resolveLiveTranslationOutcome(rawTranslation = "我们可以先确认一下第42周交付吗？", pinnedError = null)
        assertEquals(TranslationStates.DONE, okOutcome.translationState)
        assertEquals("我们可以先确认一下第42周交付吗？", okOutcome.chineseTranslation)
        assertNull(okOutcome.failureReason)
        assertFalse(okOutcome.isBlankFailure)
    }

    @Test
    fun c05_requeueOnlySelectsFailedEmptyTranslationRowsAndPreservesPinnedReason() {
        val weekCorpus = "Kan vi lige bekræfte, hvilken uge vi leverer i?"
        val blankFailed = sampleUtterance(
            id = "u_blank",
            danish = weekCorpus,
            translation = "",
            state = TranslationStates.FAILED,
            failureReason = "PINNED_ENTITIES_FAILED:sqlite busy;BLANK_TRANSLATION"
        )
        val exceptionFailed = sampleUtterance(
            id = "u_err",
            danish = "Vi mødes i uge 42 på 1. sal.",
            translation = "",
            state = TranslationStates.FAILED,
            failureReason = "MT OOM"
        )
        val failedWithExistingText = sampleUtterance(
            id = "u_has_text",
            danish = "Prisen er 94 kroner.",
            translation = "价格是94克朗。",
            state = TranslationStates.FAILED,
            failureReason = "LATER_ERROR"
        )
        val doneRow = sampleUtterance(
            id = "u_done",
            danish = "Undskyld, hvor ligger toilettet?",
            translation = "请问厕所在哪里？",
            state = TranslationStates.DONE,
            failureReason = null
        )

        val selected = selectRetryableFailedUtterances(
            listOf(blankFailed, exceptionFailed, failedWithExistingText, doneRow)
        )
        assertEquals(listOf("u_blank", "u_err"), selected.map { it.id })
        assertEquals("PINNED_ENTITIES_FAILED:sqlite busy", preservePinnedFailureReasons(blankFailed.failureReason))
        assertNull(preservePinnedFailureReasons(exceptionFailed.failureReason))
    }

    // ==================== C07：切语与引擎就绪代际竞态 ====================

    @Test
    fun c07_languageSwitchClearsOldReadinessImmediatelyAndBlocksStaleWarmup() {
        val coordinator = EngineReadinessCoordinator(
            initialSource = SpokenLanguage.DA,
            initialTarget = SpokenLanguage.ZH,
            initialAsr = ActiveAsrKind.PIANISSIMO_DA
        )

        val initTicket = coordinator.beginSwitch(
            source = SpokenLanguage.DA,
            target = SpokenLanguage.ZH,
            desiredAsr = ActiveAsrKind.PIANISSIMO_DA,
            preserveLoadedAsrIfMatching = false
        )
        assertTrue(initTicket.needReloadAsr)
        assertTrue(coordinator.markAsrReady(initTicket.epoch, ActiveAsrKind.PIANISSIMO_DA))
        assertTrue(coordinator.markMtReady(initTicket.epoch, SpokenLanguage.ZH))
        assertTrue(coordinator.isReadyFor(SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PIANISSIMO_DA))

        // 切向 ZH->DA（需切换至 X-ASR）：发布新语向当下旧丹麦语就绪态必须立刻失效
        val switchToZhTicket = coordinator.beginSwitch(
            source = SpokenLanguage.ZH,
            target = SpokenLanguage.DA,
            desiredAsr = ActiveAsrKind.XASR_ZH_EN,
            preserveLoadedAsrIfMatching = true
        )
        assertTrue(switchToZhTicket.needReloadAsr)
        assertFalse(coordinator.isAsrReady())
        assertFalse(coordinator.isAsrReadyFor(ActiveAsrKind.PIANISSIMO_DA))
        assertFalse(coordinator.isAsrReadyFor(ActiveAsrKind.XASR_ZH_EN))
        assertFalse(coordinator.isMtReady())
        assertNull(coordinator.currentEpochForReadyAsr(ActiveAsrKind.XASR_ZH_EN))

        // 过时的旧代际预热完成不得回写就绪态
        assertFalse(coordinator.markAsrReady(initTicket.epoch, ActiveAsrKind.PIANISSIMO_DA))
        assertFalse(coordinator.markMtReady(initTicket.epoch, SpokenLanguage.ZH))
        assertFalse(coordinator.isAsrReady())

        // 再次快速切至 EN->DA（同 X-ASR，但上一轮尚未加载完成）：仍必须重载且不得复用未就绪状态
        val switchToEnTicket = coordinator.beginSwitch(
            source = SpokenLanguage.EN,
            target = SpokenLanguage.DA,
            desiredAsr = ActiveAsrKind.XASR_ZH_EN,
            preserveLoadedAsrIfMatching = true
        )
        assertTrue(switchToEnTicket.needReloadAsr)
        assertFalse(coordinator.markAsrReady(switchToZhTicket.epoch, ActiveAsrKind.XASR_ZH_EN))
        assertTrue(coordinator.markAsrReady(switchToEnTicket.epoch, ActiveAsrKind.XASR_ZH_EN))
        assertTrue(coordinator.markMtReady(switchToEnTicket.epoch, SpokenLanguage.DA))
        assertTrue(coordinator.isReadyFor(SpokenLanguage.EN, SpokenLanguage.DA, ActiveAsrKind.XASR_ZH_EN))
    }

    @Test
    fun c07_sameAsrTargetChangePreservesAsrButInvalidatesMtUntilConfirmed() {
        val coordinator = EngineReadinessCoordinator(
            initialSource = SpokenLanguage.DA,
            initialTarget = SpokenLanguage.ZH,
            initialAsr = ActiveAsrKind.PIANISSIMO_DA
        )
        val t1 = coordinator.beginSwitch(SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PIANISSIMO_DA, false)
        assertTrue(coordinator.markAsrReady(t1.epoch, ActiveAsrKind.PIANISSIMO_DA))
        assertTrue(coordinator.markMtReady(t1.epoch, SpokenLanguage.ZH))

        val t2 = coordinator.beginSwitch(SpokenLanguage.DA, SpokenLanguage.EN, ActiveAsrKind.PIANISSIMO_DA, true)
        assertFalse(t2.needReloadAsr)
        assertTrue(t2.needConfirmMt)
        assertTrue(coordinator.isAsrReadyFor(ActiveAsrKind.PIANISSIMO_DA))
        assertFalse(coordinator.isMtReadyFor(SpokenLanguage.ZH))
        assertFalse(coordinator.isMtReadyFor(SpokenLanguage.EN))
        assertTrue(coordinator.markMtReady(t2.epoch, SpokenLanguage.EN))
        assertTrue(coordinator.isReadyFor(SpokenLanguage.DA, SpokenLanguage.EN, ActiveAsrKind.PIANISSIMO_DA))
    }

    // ==================== C10：快捷短语语言缓存与 TTS 门控 ====================

    @Test
    fun c10_quickPhraseCacheSeparatesDaEnAndLegacyUnknown() {
        val builtInDa = QuickPhraseEntity(
            id = "qp_14",
            category = "会议",
            chineseText = "我们可以先确认一下第几周交付吗？",
            cachedDanishText = "Kan vi lige bekræfte, hvilken uge vi leverer i?",
            sortOrder = 14
        )
        val customEnId = QuickPhraseCachePolicy.buildCustomPhraseId("en", 1700000001000L, "ab12")
        val customEn = QuickPhraseEntity(
            id = customEnId,
            category = "会议",
            chineseText = "我们可以先确认一下第几周交付吗？",
            cachedDanishText = "Can we confirm which week we will deliver in?",
            sortOrder = 1001
        )
        val legacyUnknown = QuickPhraseEntity(
            id = "custom_1700000000000",
            category = "日常",
            chineseText = "不好意思，请您再说一遍，说慢一点可以吗？",
            cachedDanishText = "Sorry, could you repeat that a bit more slowly?",
            sortOrder = 1000
        )

        assertEquals("da", QuickPhraseCachePolicy.resolveCachedLanguageCode(builtInDa))
        assertEquals("en", QuickPhraseCachePolicy.resolveCachedLanguageCode(customEn))
        assertNull(QuickPhraseCachePolicy.resolveCachedLanguageCode(legacyUnknown))

        // DA 目标命中内置丹麦语短语：允许显示并允许丹麦语朗读
        val daHit = decideQuickPhraseApply(builtInDa.chineseText, builtInDa.cachedDanishText, SpokenLanguage.DA, SpokenLanguage.DA)
        assertEquals(builtInDa.cachedDanishText, daHit.outputText)
        assertEquals(SpokenLanguage.DA, daHit.outputLang)
        assertNull(daHit.errorMessage)
        assertTrue(canPlayDanishPromptTts(SpokenLanguage.DA, daHit.outputLang, daHit.outputText))
        assertTrue(canSavePromptPhrase(daHit.chineseInput, daHit.outputText, SpokenLanguage.DA, daHit.outputLang))
        assertFalse(canPlayDanishPromptTts(SpokenLanguage.DA, daHit.outputLang, daHit.outputText, isTranslating = true))
        assertFalse(canSavePromptPhrase(daHit.chineseInput, daHit.outputText, SpokenLanguage.DA, daHit.outputLang, isTranslating = true))

        // EN 目标点击内置丹麦语短语：禁止把丹麦语误填为英语
        val daToEnMismatch = decideQuickPhraseApply(builtInDa.chineseText, builtInDa.cachedDanishText, SpokenLanguage.DA, SpokenLanguage.EN)
        assertEquals("", daToEnMismatch.outputText)
        assertNull(daToEnMismatch.outputLang)
        assertNotNull(daToEnMismatch.errorMessage)
        assertFalse(canPlayDanishPromptTts(SpokenLanguage.EN, daToEnMismatch.outputLang, builtInDa.cachedDanishText))
        assertFalse(canSavePromptPhrase(daToEnMismatch.chineseInput, builtInDa.cachedDanishText, SpokenLanguage.EN, daToEnMismatch.outputLang))

        // DA 目标点击自定义英语短语或历史未标注短语：禁止误填和丹麦语 TTS 错播
        val enToDaMismatch = decideQuickPhraseApply(customEn.chineseText, customEn.cachedDanishText, SpokenLanguage.EN, SpokenLanguage.DA)
        assertEquals("", enToDaMismatch.outputText)
        assertNull(enToDaMismatch.outputLang)
        assertFalse(canPlayDanishPromptTts(SpokenLanguage.DA, SpokenLanguage.EN, customEn.cachedDanishText))

        val legacyMismatch = decideQuickPhraseApply(legacyUnknown.chineseText, legacyUnknown.cachedDanishText, null, SpokenLanguage.DA)
        assertEquals("", legacyMismatch.outputText)
        assertNull(legacyMismatch.outputLang)
        assertNotNull(legacyMismatch.errorMessage)
        assertFalse(canPlayDanishPromptTts(SpokenLanguage.DA, legacyMismatch.outputLang, legacyUnknown.cachedDanishText))

        // EN 目标命中自定义英语短语：允许显示与收藏，但禁止丹麦语 TTS
        val enHit = decideQuickPhraseApply(customEn.chineseText, customEn.cachedDanishText, SpokenLanguage.EN, SpokenLanguage.EN)
        assertEquals(customEn.cachedDanishText, enHit.outputText)
        assertEquals(SpokenLanguage.EN, enHit.outputLang)
        assertFalse(canPlayDanishPromptTts(SpokenLanguage.EN, enHit.outputLang, enHit.outputText))
        assertTrue(canSavePromptPhrase(enHit.chineseInput, enHit.outputText, SpokenLanguage.EN, enHit.outputLang))
    }

    // ==================== C15：快捷开关拒录与前台服务防残留 ====================

    @Test
    fun c15_tileAndServiceRejectMissingModelsDeniedMicAndPreventResidue() {
        assertEquals(
            TileOverlayAction.LAUNCH_MAIN_ACTIVITY,
            decideTileClickAction(
                canDrawOverlays = true,
                hasCoordinator = true,
                hasMicPermission = true,
                isCoreModelsReady = false,
                isSessionRunning = false,
                isSessionStarting = false,
                isStartBlockedByExclusiveTask = false
            )
        )
        assertEquals(
            TileOverlayAction.LAUNCH_MAIN_ACTIVITY,
            decideTileClickAction(
                canDrawOverlays = true,
                hasCoordinator = true,
                hasMicPermission = false,
                isCoreModelsReady = true,
                isSessionRunning = false,
                isSessionStarting = false,
                isStartBlockedByExclusiveTask = false
            )
        )
        assertEquals(
            TileOverlayAction.LAUNCH_MAIN_ACTIVITY,
            decideTileClickAction(
                canDrawOverlays = true,
                hasCoordinator = true,
                hasMicPermission = true,
                isCoreModelsReady = true,
                isSessionRunning = false,
                isSessionStarting = false,
                isStartBlockedByExclusiveTask = true
            )
        )
        assertEquals(
            TileOverlayAction.AWAIT_STARTING_EXPAND_OVERLAY,
            decideTileClickAction(
                canDrawOverlays = true,
                hasCoordinator = true,
                hasMicPermission = true,
                isCoreModelsReady = true,
                isSessionRunning = false,
                isSessionStarting = true,
                isStartBlockedByExclusiveTask = false
            )
        )
        assertEquals(
            TileOverlayAction.START_SESSION_AND_OVERLAY,
            decideTileClickAction(
                canDrawOverlays = true,
                hasCoordinator = true,
                hasMicPermission = true,
                isCoreModelsReady = true,
                isSessionRunning = false,
                isSessionStarting = false,
                isStartBlockedByExclusiveTask = false
            )
        )

        assertFalse(
            shouldKeepAudioServiceOnStart(
                hasMicPermission = true,
                hasCoordinator = true,
                isCoreModelsReady = false,
                isSessionRunning = false,
                canStartOrIsStarting = false
            )
        )
        assertTrue(
            shouldKeepAudioServiceOnStart(
                hasMicPermission = true,
                hasCoordinator = true,
                isCoreModelsReady = true,
                isSessionRunning = false,
                canStartOrIsStarting = true
            )
        )
        assertTrue(
            shouldAutoStopAudioService(
                wasActive = true,
                isSessionRunning = false,
                isRecordingActive = false,
                isSessionStarting = false,
                idleTimedOut = false
            )
        )
        assertFalse(
            shouldAutoStopAudioService(
                wasActive = false,
                isSessionRunning = false,
                isRecordingActive = false,
                isSessionStarting = true,
                idleTimedOut = true
            )
        )
        assertTrue(
            shouldAutoStopAudioService(
                wasActive = false,
                isSessionRunning = false,
                isRecordingActive = false,
                isSessionStarting = false,
                idleTimedOut = true
            )
        )
    }

    @Test
    fun c15_expiredPreparationCannotOpenCaptureAndOpeningCannotExpire() {
        val start = SessionStartGuard()
        assertTrue(start.begin())
        assertTrue(start.expireIdle())
        assertFalse(start.claimCapture())
        assertFalse(start.begin())
        assertTrue(start.expireIdle())
        assertFalse(start.claimCapture())
        start.finish()
        assertFalse(start.expireIdle())
        assertTrue(start.begin())
        assertTrue(start.claimCapture())
        assertFalse(start.expireIdle())
        start.finish()
        assertFalse(start.isStarting())
    }

    private fun sampleUtterance(
        id: String,
        danish: String,
        translation: String,
        state: String,
        failureReason: String?
    ) = UtteranceEntity(
        id = id,
        sessionId = "s_test",
        seqIndex = 1,
        startMs = 0L,
        endMs = 2_000L,
        speakerClusterId = "A",
        danishRaw = danish,
        danishCorrected = danish,
        chineseTranslation = translation,
        translationState = state,
        avgConfidence = 0.9f,
        isLowConfidence = false,
        isKeywordAlerted = false,
        embeddingBlob = null,
        sourceLang = "da",
        targetLang = "zh",
        asrEngine = ActiveAsrKind.PIANISSIMO_DA.name,
        processingState = ProcessingStates.COMMITTED,
        failureReason = failureReason
    )
}
