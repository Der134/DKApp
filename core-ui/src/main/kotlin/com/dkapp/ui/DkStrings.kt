package com.dkapp.ui

import androidx.compose.runtime.Immutable

enum class AppUiLanguage(val code: String) {
    ZH("zh"),
    EN("en");

    companion object {
        fun fromCode(raw: String?): AppUiLanguage =
            if (raw.equals(EN.code, ignoreCase = true)) EN else ZH
    }
}

@Immutable
interface DkStrings {
    val language: AppUiLanguage
    // Common
    val back: String
    val close: String
    val cancel: String
    val save: String
    val delete: String
    val confirm: String
    val gotIt: String
    val refresh: String
    val share: String
    val okReady: String
    val missing: String
    val optional: String
    val builtIn: String
    val notImported: String
    // Languages & sources & themes
    val langDaName: String
    val langZhName: String
    val langEnName: String
    val langZhEnName: String
    val langDaShort: String
    val langZhShort: String
    val langEnShort: String
    val langZhEnShort: String
    val sourceMic: String
    val sourcePlayback: String
    val sourceCallSpeaker: String
    val themeTitanium: String
    val themeObsidianGold: String
    val themeDaylight: String
    // Top bar & Daily stage
    val modeDailyShort: String
    val modeMeetingCampp: String
    val modeMeetingLoading: String
    val nrShortBadge: String
    val cdOverlayButton: String
    val cdMoreControls: String
    val noticeAsrMuted: String
    val noticeWarmingModels: String
    val captureBlockVoipPlayback: String
    val captureBlockMicSilenced: String
    val captureBlockMediaProtected: String
    val thermalPausePrefix: String
    val thermalPauseSuffix: String
    val keywordAlertPrefix: String
    val emptyNeedMicTitle: String
    val emptyListeningPrefix: String
    val emptyIdleReady: String
    val emptySubtitleOffline: String
    val emptyGrantMicButton: String
    val emptyStartDailyButton: String
    val emptyPreMeetingButton: String
    val pinnedBarLabel: String
    val pinnedFoldedSuffix: String
    val sameLangBadge: String
    val keywordBadge: String
    val redecodingLabel: String
    val redecodeLabel: String
    val pendingTranslation: String
    val emptyTranslationPlaceholder: String
    val checkClockInSource: String
    val checkWeekInSource: String
    val checkNumberInSource: String
    val liveDraftBadge: String
    val scrollToBottom: String
    val scrollToBottomUnseen: String
    // Bottom dock & SilkOrb
    val orbCdGrantStart: String
    val orbCdStart: String
    val orbCdPause: String
    val orbCdResume: String
    val statusListening: String
    val statusPaused: String
    val statusWaitPerm: String
    val statusStandby: String
    val endAndReviewBtn: String
    val endSessionBtn: String
    val dockSlowGlyph: String
    val dockSlowLabel: String
    val dockOcrGlyph: String
    val dockOcrLabel: String
    val dockFinishGlyph: String
    val dockFinishLabel: String
    val dockClusteringLabel: String
    val dockPromptDaLabel: String
    val dockPromptEnLabel: String
    // Control drawer (⋯)
    val drawerLanguageSection: String
    val drawerLangZh: String
    val drawerLangEn: String
    val drawerThemeSection: String
    val drawerAudioSection: String
    val drawerSessionSection: String
    val drawerPreMeetingTitle: String
    val drawerPreMeetingSub: String
    val drawerUpgradeMeetingTitle: String
    val drawerUpgradeMeetingSub: String
    val drawerStarSession: String
    val drawerOutdoorNrTitle: String
    val drawerOutdoorNrSub: String
    val drawerNavSection: String
    val drawerHistoryRow: String
    val drawerSettingsRow: String
    val drawerEngineSection: String
    val drawerZeroNetTag: String
    val drawerEndAndReview: String
    val drawerEndSession: String
    val xasrStreamLabel: String
    // Language Picker Sheet
    val langSheetTitle: String
    val langSheetSrcHeader: String
    val langSheetDstHeader: String
    val langSheetSwapPrefix: String
    val langSheetApplyPrefix: String
    // Entity & Speaker dialogs
    val entityDialogTitlePrefix: String
    val entityRawLabel: String
    val entityNormalizedLabel: String
    val entityCnyApproxLabel: String
    val entityClockTrapHint: String
    val renameSpeakerTitlePrefix: String
    val renameSpeakerHint: String
    val renameSpeakerLabel: String
    val renameSpeakerConfirm: String
    val runtimeOcrTitle: String
    // Slow Replay Sheet
    val slowReplayTitleFmt: String
    val routeHeadset: String
    val routeEarpiece: String
    val routeSpeaker: String
    val speedLabel: String
    val switchEarpiece: String
    val switchSpeaker: String
    val replayAgainPlaying: String
    val replayAgainIdle: String
    val collapseBtn: String
    // Prompt Speak Sheet
    val promptTitleFmt: String
    val promptRestoreFlip: String
    val promptFlip180: String
    val promptDirZhDa: String
    val promptDirZhEn: String
    val promptGeneratingFmt: String
    val promptEmptyHint: String
    val promptEarPractice: String
    val promptReading: String
    val promptPlayToOther: String
    val promptTtsDaOnlyHint: String
    val promptInputPlaceholder: String
    val promptTranslateBtnFmt: String
    val promptSavePhraseBtn: String
    val promptCatAll: String
    val promptCatDaily: String
    val promptCatTravel: String
    val promptCatDining: String
    val promptCatMedical: String
    val promptCatMeeting: String
    // Pre-Meeting Screen
    val preMeetingTitle: String
    val preMeetingStartBtn: String
    val preMeetingNeedMicBtn: String
    val preMeetingTitleLabel: String
    val preMeetingDefaultPrefix: String
    val preMeetingOcrTitle: String
    val preMeetingOcrSub: String
    val preMeetingOcrBtn: String
    val preMeetingAttachmentsFmt: String
    val preMeetingGlossaryHeaderFmt: String
    val preMeetingAddTermBtn: String
    val preMeetingGlossaryEmpty: String
    val preMeetingKeywordsTitle: String
    val preMeetingTestVibrate: String
    val preMeetingKeywordsLabel: String
    val preMeetingKeywordsPlaceholder: String
    val preMeetingKeywordsHint: String
    val preMeetingBatteryOkTitle: String
    val preMeetingBatteryWarnTitle: String
    val preMeetingBatteryOkSub: String
    val preMeetingBatteryWarnSub: String
    val preMeetingBatteryWarnSubHyperOs: String
    val preMeetingBatteryWarnSubGeneric: String
    val preMeetingBatteryOkSubHyperOs: String
    val preMeetingBatteryView: String
    val preMeetingBatteryAllow: String
    val addTermTitle: String
    val addTermDaLabel: String
    val addTermZhLabel: String
    val addTermAliasLabel: String
    // Glossary OCR Sheet
    val ocrDefaultTitle: String
    val ocrTakePhoto: String
    val ocrPickGallery: String
    val ocrProcessing: String
    val ocrFailPrefix: String
    val ocrDoneHintFmt: String
    val ocrNoNouns: String
    val ocrRawExcerptPrefix: String
    val ocrRefineHeader: String
    val ocrTermLabel: String
    val ocrZhLabel: String
    val ocrAliasLabel: String
    val ocrAddManual: String
    val ocrSavePersistent: String
    val ocrConfirmInjectFmt: String
    // Settings & Onboarding
    val settingsBackDaily: String
    val settingsTitle: String
    val settingsLangCardTitle: String
    val settingsLangCardSub: String
    val settingsIconsCardTitle: String
    val settingsIconsCardSub: String
    val settingsThemeCardTitle: String
    val settingsVoiceprintTitle: String
    val voiceprintFiveSec: String
    val voiceprintRecordingHint: String
    val voiceprintEnrolledHint: String
    val voiceprintIdleHint: String
    val voiceprintBusySessionHint: String
    val voiceprintBtnRecording: String
    val voiceprintBtnReenroll: String
    val voiceprintBtnStart: String
    val voiceprintBtnClear: String
    val settingsQuantTitle: String
    val settingsQuantSub: String
    val settingsQuantQ8: String
    val settingsQuantQ4: String
    val settingsQuantIq4: String
    val settingsAsrTitle: String
    val settingsAsrSub: String
    val settingsAsrXasr: String
    val settingsAsrSenseVoice: String
    val settingsCurrentPairPrefix: String
    val settingsPrefsTitle: String
    val settingsRateLabel: String
    val settingsAutoStartTitle: String
    val settingsAutoStartSub: String
    val settingsLaunchModeTitle: String
    val settingsLaunchModeSub: String
    val settingsLaunchAutoTitle: String
    val settingsLaunchAutoSub: String
    val settingsLaunchStandbyTitle: String
    val settingsLaunchStandbySub: String
    val themeShortTitanium: String
    val themeShortObsidian: String
    val themeShortDaylight: String
    val settingsDefaultNrTitle: String
    val settingsDefaultNrSub: String
    val settingsModelsTitle: String
    val settingsBenchmarkTitle: String
    val settingsBenchmarkSub: String
    val settingsBenchmarkBtn: String
    val onboardingTitle: String
    val onboardingSub: String
    val onboardingImportBtn: String
    val onboardingRecheckBtn: String
    // Session History Screen
    val historyTitle: String
    val historyNewMeeting: String
    val historyImportAudio: String
    val historyImportingAudioFmt: String
    val historyImportAudioDoneFmt: String
    val historyImportAudioFailFmt: String
    val historyBadgeImported: String
    val historySearchPlaceholder: String
    val historyTabAll: String
    val historyTabMeeting: String
    val historyTabDaily: String
    val historyTabStarred: String
    val historyEmptyNoData: String
    val historyEmptyNoMatch: String
    val historyEmptyHint: String
    val historyBadgeMeeting: String
    val historyBadgeDaily: String
    val historyTextOnly: String
    val historyStarred: String
    val historyStar: String
    val historyDeleteTitle: String
    val historyDeleteBodyFmt: String
    val historyDeleteConfirm: String
    val historySemanticSectionTitle: String
    val historySemanticIndexingFmt: String
    // Session Review Screen
    val reviewBackHistory: String
    val reviewLoading: String
    val reviewRefinedBadgeFmt: String
    val reviewMetaFmt: String
    val reviewReclusterBtn: String
    val reviewReclusteringBtn: String
    val reviewRefine7bBtn: String
    val reviewRefining7bBtn: String
    val reviewExportBtn: String
    val reviewReclusterDoneFmt: String
    val reviewReclusterFailPrefix: String
    val reviewReclusteringNotice: String
    val reviewReclusterDialogTitle: String
    val reviewReclusterCountLabel: String
    val reviewReclusterAuto: String
    val reviewReclusterCountFmt: String
    val reviewReclusterFromM4aToggle: String
    val reviewReclusterFromM4aHint: String
    val reviewReclusterStartBtn: String
    val reviewReclusterProgressFmt: String
    val reviewRefineRunningDefault: String
    val reviewRefineCancelled: String
    val reviewNoAudioToast: String
    val reviewAllSpeakersFmt: String
    val reviewRenameBtn: String
    val reviewLineByLineHeader: String
    val reviewShowDraftToggle: String
    val reviewEmptySession: String
    val reviewEmptyFilter: String
    val reviewEditTitleDialog: String
    val reviewRenameSpeakerTitleFmt: String
    val reviewSpeakerNameLabel: String
    val reviewSaveLockBtn: String
    val reviewRefineDialogTitle: String
    val reviewRefineDetectedFmt: String
    val reviewRefineExplainFmt: String
    val reviewRefineMissing7b: String
    val reviewStartRefineBtn: String
    val reviewExportTitle: String
    val reviewExportSub: String
    val reviewExportedFmt: String
    val reviewExportFailPrefix: String
    val reviewShareTitlePrefix: String
    val reviewShareImagePrefix: String
    val reviewWhiteboardTag: String
    val reviewPlayingTag: String
    val reviewRefineAgain: String
    val reviewRefineSingle: String
    val reviewSameAsDraft: String
    val reviewIncompleteMt: String
    val reviewNoAudioFooter: String
    val reviewPauseAudio: String
    val reviewPlayAudio: String
    val reviewRenameBtnShort: String
    // Benchmark Lab Screen
    val benchTitle: String
    val benchTabModels: String
    val benchTabSingle: String
    val benchTabStress: String
    val benchModelsCardTitle: String
    val benchVadBuiltIn: String
    val benchImportFolderBtn: String
    val benchImportFilesBtn: String
    val benchQuantTitle: String
    val benchVerifyShaBtn: String
    val benchSingleTitleFmt: String
    val benchPickDaAudio: String
    val benchPickedDaAudio: String
    val benchResetDaAudio: String
    val benchPickImage: String
    val benchPickedImage: String
    val benchResetImage: String
    val benchRunAllBtn: String
    val benchRunAllRunning: String
    val benchCompareQ4Q8Btn: String
    val benchCompareRunning: String
    val benchRun7bBtn: String
    val benchRun7bRunning: String
    val benchRunSm8850AuditBtn: String
    val benchSm8850AuditRunning: String
    val benchZhEnTitleFmt: String
    val benchPickZhEnAudio: String
    val benchPickedZhEnAudio: String
    val benchResetZhEnAudio: String
    val benchRunXAsr: String
    val benchRunSenseVoice: String
    val benchRunZhEnCompare: String
    val benchStressStart: String
    val benchStressStop: String
    val benchExportJson: String
    val benchExportMd: String
    // P6 Navigation Tabs & Dictionary / Flashcards / OCR / ProcessText
    val navTabLive: String
    val navTabDict: String
    val navTabHistory: String
    val cdQuickLookup: String
    val cdOpenSettings: String
    val dictSearchPlaceholder: String
    val dictFilterAll: String
    val dictFilterDa: String
    val dictFilterEn: String
    val dictFilterSaved: String
    val dictWordbookTitle: String
    val dictWordbookMetaFmt: String
    val dictFlashcardTitle: String
    val dictFlashcardDueFmt: String
    val dictFlashcardAllDone: String
    val dictTopicsHeader: String
    val dictTopicTransit: String
    val dictTopicDining: String
    val dictTopicShopping: String
    val dictTopicAcademic: String
    val dictTopicEmergency: String
    val dictHistoryHeader: String
    val dictClearHistory: String
    val dictStarterBannerTitle: String
    val dictStarterBannerBody: String
    val dictImportDbBtn: String
    val dictCopyAdbBtn: String
    val dictImportingHint: String
    val dictImportSuccessFmt: String
    val dictLoadedBannerFmt: String
    val dictVectorIndexReadyFmt: String
    val dictConceptChip: String
    val dictConceptMissingEmb: String
    val dictConceptMissingModel: String
    val dictImportEmbButton: String
    val dictConceptSearchingHint: String
    val dictNoResultHint: String
    val dictFallbackMtBtn: String
    val dictFallbackMtTitle: String
    val dictInflectionBannerFmt: String
    val dictCompoundTitle: String
    val dictAffixTitle: String
    val dictInflectionTableTitle: String
    val dictEtymologyTitle: String
    val dictRelatedTitle: String
    val dictSensesTitle: String
    val dictTranslateToZh: String
    val dictTranslatingZh: String
    val dictContextMeaningTitle: String
    val dictContextTranslateBtn: String
    val dictSpeedNormal: String
    val dictSpeedSlow: String
    val dictSpeakBtn: String
    val dictOriginalClipBtn: String
    val dictEarpieceNotice: String
    val dictSwitchSpeakerBtn: String
    val dictSaveWord: String
    val dictSavedWord: String
    val dictAddGlossaryBtn: String
    val dictGlossaryDialogTitle: String
    val dictGlossaryTargetLabel: String
    val dictGlossaryConfirm: String
    val dictGlossaryAddedFmt: String
    val dictFullEntryBtn: String
    val dictPhrasePillPrefix: String
    val dictCjkSpanHint: String
    val dictOcrLookupBtn: String
    val dictOcrLookupTitle: String
    val dictOcrHint: String
    val dictOcrLinesHeader: String
    val dictOcrNoText: String
    val wordbookFilterDue: String
    val wordbookFilterAll: String
    val wordbookFilterFromSession: String
    val wordbookBatchGlossaryBtn: String
    val wordbookExportBtn: String
    val wordbookExportedFmt: String
    val wordbookJumpSessionBtn: String
    val wordbookEmpty: String
    val flashcardTapReveal: String
    val flashcardAgainBtn: String
    val flashcardHardBtn: String
    val flashcardGoodBtn: String
    val flashcardAgainWord: String
    val flashcardHardWord: String
    val flashcardGoodWord: String
    val dictPosSwitchPrefix: String
    val ocrSaveWordShort: String
    val ocrSavedWordShort: String
    val dictOcrModeVlm: String
    val dictOcrModeFast: String
    val dictOcrVlmRunning: String
    val dictOcrFullSectionTitle: String
    val dictOcrCopyTextBtn: String
    val dictOcrCopiedToast: String
    val dictOcrTranslateZhBtn: String
    val dictOcrTranslateEnBtn: String
    val dictOcrTranslating: String
    val processTextTitle: String
    val promptTtsRouteHeadset: String
    val promptTtsRouteEarpiece: String
    val promptTtsRouteSpeakerMuted: String
    val promptTtsRouteSpeakerIdle: String
    val liveFocusModeToggle: String
    val liveSplitPaneToggle: String
    val liveToolTabLookup: String
    val liveToolTabPrompt: String
    val liveToolTabOcr: String
    val historySelectSessionHint: String
    val historyEmptyDetailTitle: String
    val dictEmptyDetailHint: String
    val reviewRefineLiveRecordingWarning: String
    val isEnglish: Boolean get() = language == AppUiLanguage.EN

    fun langShort(code: String): String = when (code.lowercase()) {
        "da" -> langDaShort
        "zh" -> langZhShort
        "en" -> langEnShort
        "zh_en" -> langZhEnShort
        else -> code.uppercase()
    }

    fun langName(code: String): String = when (code.lowercase()) {
        "da" -> langDaName
        "zh" -> langZhName
        "en" -> langEnName
        "zh_en" -> langZhEnName
        else -> code
    }

    fun langPairBadge(srcCode: String, dstCode: String): String =
        "${langShort(srcCode)} → ${langShort(dstCode)}"

    fun audioSourceLabel(sourceKey: String): String = when (sourceKey) {
        "PLAYBACK" -> sourcePlayback
        "CALL_SPEAKER" -> sourceCallSpeaker
        else -> sourceMic
    }

    fun themeLabel(variant: DkThemeVariant): String = when (variant) {
        DkThemeVariant.TITANIUM -> themeTitanium
        DkThemeVariant.OBSIDIAN_GOLD -> themeObsidianGold
        DkThemeVariant.DAYLIGHT -> themeDaylight
    }

    fun themeShortLabel(variant: DkThemeVariant): String = when (variant) {
        DkThemeVariant.TITANIUM -> themeShortTitanium
        DkThemeVariant.OBSIDIAN_GOLD -> themeShortObsidian
        DkThemeVariant.DAYLIGHT -> themeShortDaylight
    }

    fun posShortLabel(pos: String): String {
        val low = pos.trim().lowercase()
        if (isEnglish) return low.ifBlank { pos }
        return when (low) {
            "noun", "n" -> "名词"
            "verb", "v" -> "动词"
            "adj", "adjective" -> "形容词"
            "adv", "adverb" -> "副词"
            "prep", "preposition" -> "介词"
            "conj", "conjunction" -> "连词"
            "pron", "pronoun" -> "代词"
            "num", "numeral" -> "数词"
            "name", "proper noun" -> "专名"
            "intj", "interjection" -> "感叹词"
            "phrase" -> "短语"
            else -> pos
        }
    }

    fun promptCategoryLabel(category: String): String = when (category) {
        "全部" -> promptCatAll
        "日常" -> promptCatDaily
        "出行" -> promptCatTravel
        "餐饮" -> promptCatDining
        "就医" -> promptCatMedical
        "会议" -> promptCatMeeting
        else -> category
    }
}

object DkStringsZh : DkStrings {
    override val language = AppUiLanguage.ZH
    override val back = "← 返回"
    override val close = "关闭"
    override val cancel = "取消"
    override val save = "保存"
    override val delete = "删除"
    override val confirm = "确认"
    override val gotIt = "知道了"
    override val refresh = "刷新"
    override val share = "分享原图"
    override val okReady = "就绪"
    override val missing = "缺失"
    override val optional = "可选"
    override val builtIn = "已内置"
    override val notImported = "未导入"
    override val langDaName = "丹麦语"
    override val langZhName = "中文"
    override val langEnName = "英语"
    override val langZhEnName = "中英混说"
    override val langDaShort = "丹"
    override val langZhShort = "中"
    override val langEnShort = "英"
    override val langZhEnShort = "中/英"
    override val sourceMic = "麦克风"
    override val sourcePlayback = "系统内录"
    override val sourceCallSpeaker = "免提通话"
    override val themeTitanium = "北极冷钛"
    override val themeObsidianGold = "曜石暖金"
    override val themeDaylight = "户外日光"
    override val modeDailyShort = "日常"
    override val modeMeetingCampp = "会议 · CAM++"
    override val modeMeetingLoading = "会议 · 挂载中"
    override val nrShortBadge = "抗噪"
    override val cdOverlayButton = "悬浮窗"
    override val cdMoreControls = "更多控制"
    override val noticeAsrMuted = "外放播放中 · 实时识别已自动静音防回录"
    override val noticeWarmingModels = "离线声学/翻译引擎预热中..."
    override val captureBlockVoipPlayback = "检测到通话通道 (Discord/微信等 VoIP)：Android 系统策略禁止第三方内录通话音频，建议在电脑/另一台设备外放通话并用本机「免提通话」模式采集"
    override val captureBlockMicSilenced = "当前另有通话应用占用麦克风，系统已将本机实时采集静音；通话结束后自动恢复"
    override val captureBlockMediaProtected = "系统内录连续 3 秒仅收到静音帧：目标应用可能启用了防内录保护 (allowAudioPlaybackCapture=false) 或正处于静音"
    override val thermalPausePrefix = "设备温控保护中 · 已保底 M4A 录音并暂存 "
    override val thermalPauseSuffix = " 句待降温补译"
    override val keywordAlertPrefix = "点名提醒 · 「%s」"
    override val emptyNeedMicTitle = "需要麦克风权限以开启日常听译"
    override val emptyListeningPrefix = "正在聆听%s..."
    override val emptyIdleReady = "准备就绪 · 轻触下方丝光球开始"
    override val emptySubtitleOffline = "100% 纯离线端侧推理 · 中/英/丹三语互译 · halv 时钟陷阱 · uge 周数与 DKK 折算"
    override val emptyGrantMicButton = "授予麦克风权限并开录"
    override val emptyStartDailyButton = "开始日常听译"
    override val emptyPreMeetingButton = "会前准备"
    override val pinnedBarLabel = "实参"
    override val pinnedFoldedSuffix = "已折叠 %d 条会议重点"
    override val sameLangBadge = "同语 · 免译"
    override val keywordBadge = "点名"
    override val redecodingLabel = "扩窗精解中..."
    override val redecodeLabel = "重解此句"
    override val pendingTranslation = "离线翻译中..."
    override val emptyTranslationPlaceholder = "（无译文输出）"
    override val checkClockInSource = "钟点不完整，请核对丹麦语原文"
    override val checkWeekInSource = "周次需人工核对，请对照丹麦语原文"
    override val checkNumberInSource = "数字或金额需人工核对，请对照丹麦语原文"
    override val liveDraftBadge = "实时 · 进行中"
    override val scrollToBottom = "回到底部"
    override val scrollToBottomUnseen = "回到底部 (%d)"
    override val orbCdGrantStart = "授权并开始"
    override val orbCdStart = "开始听译"
    override val orbCdPause = "暂停听译"
    override val orbCdResume = "继续听译"
    override val statusListening = "聆听"
    override val statusPaused = "暂停"
    override val statusWaitPerm = "待授权"
    override val statusStandby = "待机"
    override val endAndReviewBtn = "结束并复盘"
    override val endSessionBtn = "结束本场"
    override val dockSlowGlyph = "8″"
    override val dockSlowLabel = "慢放\n救急"
    override val dockOcrGlyph = "OCR"
    override val dockOcrLabel = "补拍\n白板"
    override val dockFinishGlyph = "Fin"
    override val dockFinishLabel = "完成\n复盘"
    override val dockClusteringLabel = "聚类\n精修中"
    override val dockPromptDaLabel = "说丹麦语\n大字提词"
    override val dockPromptEnLabel = "说英语\n大字提词"
    override val drawerLanguageSection = "界面语言"
    override val drawerLangZh = "中文"
    override val drawerLangEn = "English"
    override val drawerThemeSection = "外观主题"
    override val drawerAudioSection = "采集音源"
    override val drawerSessionSection = "本场"
    override val drawerPreMeetingTitle = "会前准备 · 新建会议"
    override val drawerPreMeetingSub = "拍照提取议程术语，预设发言人与提醒词"
    override val drawerUpgradeMeetingTitle = "转为会议"
    override val drawerUpgradeMeetingSub = "挂载 CAM++ 声纹聚类，底栏切换为补拍 / 复盘"
    override val drawerStarSession = "星标本场"
    override val drawerOutdoorNrTitle = "户外抗噪"
    override val drawerOutdoorNrSub = "80 Hz 高通防风 · 抬高 VAD 门限"
    override val drawerNavSection = "前往"
    override val drawerHistoryRow = "历史与复盘"
    override val drawerSettingsRow = "设置与端侧引擎"
    override val drawerEngineSection = "引擎"
    override val drawerZeroNetTag = "0 网络权限"
    override val drawerEndAndReview = "停止并复盘"
    override val drawerEndSession = "结束本场"
    override val xasrStreamLabel = "X-ASR 流式 480ms"
    override val langSheetTitle = "三语听译方向（中 · 英 · 丹）"
    override val langSheetSrcHeader = "源语言（自动互斥切换 ASR 引擎）"
    override val langSheetDstHeader = "目标语言（同语时自动跳过 MT）"
    override val langSheetSwapPrefix = "⇄ 互换方向 (%s → %s)"
    override val langSheetApplyPrefix = "切换为 %s"
    override val entityDialogTitlePrefix = "丹麦语确定性解析 (%s)"
    override val entityRawLabel = "原始识别表达: %s"
    override val entityNormalizedLabel = "标准换算结果: %s"
    override val entityCnyApproxLabel = "离线参考折算: %s（1 DKK ≈ %s CNY）"
    override val entityClockTrapHint = "时钟规则提示：丹麦语 halv <N> 指「(N-1):30」，送入 Hy-MT3 前已在内部副本自动预归一化以防直译偏差。"
    override val renameSpeakerTitlePrefix = "标记说话人真实姓名 (%s)"
    override val renameSpeakerHint = "改名后将锁定该声纹簇与全部历史句归属，会后 HAC 全局声纹精修亦不会覆盖。"
    override val renameSpeakerLabel = "发言人名称"
    override val renameSpeakerConfirm = "确认并锁定"
    override val runtimeOcrTitle = "会中补拍白板 / 注入新词"
    override val slowReplayTitleFmt = "8 秒慢放救急（%.1f 秒原声）"
    override val routeHeadset = "耳机直出 · 不停录"
    override val routeEarpiece = "听筒贴耳 · 防串扰"
    override val routeSpeaker = "外放中 · 识别已静音"
    override val speedLabel = "倍速:"
    override val switchEarpiece = "切回听筒"
    override val switchSpeaker = "切外放"
    override val replayAgainPlaying = "重头再听"
    override val replayAgainIdle = "再听一遍"
    override val collapseBtn = "收起"
    override val promptTitleFmt = "说%s · 大字提词"
    override val promptRestoreFlip = "还原方向"
    override val promptFlip180 = "180°翻转"
    override val promptDirZhDa = "中文 → 丹麦语"
    override val promptDirZhEn = "中文 → 英语"
    override val promptGeneratingFmt = "正在高优先级插队生成地道%s..."
    override val promptEmptyHint = "在下方输入中文或点选常用短语"
    override val promptEarPractice = "耳听跟读"
    override val promptReading = "朗读中..."
    override val promptPlayToOther = "放给对方听"
    override val promptTtsDaOnlyHint = "提示：离线 Piper 语音合成目前仅内置丹麦语发音库，英语可直接使用上方大字卡展示。"
    override val promptInputPlaceholder = "输入你想说的中文..."
    override val promptTranslateBtnFmt = "译%s"
    override val promptSavePhraseBtn = "存为短语"
    override val promptCatAll = "全部"
    override val promptCatDaily = "日常"
    override val promptCatTravel = "出行"
    override val promptCatDining = "餐饮"
    override val promptCatMedical = "就医"
    override val promptCatMeeting = "会议"
    override val preMeetingTitle = "会前准备 · 会议模式"
    override val preMeetingStartBtn = "开始会议实时听译（激活声纹聚类）"
    override val preMeetingNeedMicBtn = "授予麦克风权限以开会"
    override val preMeetingTitleLabel = "会议名称（将用于历史归档与导出文件名）"
    override val preMeetingDefaultPrefix = "项目会议 "
    override val preMeetingOcrTitle = "白板 / 议程拍照取词"
    override val preMeetingOcrSub = "纯离线 ML Kit 提取人名/缩写并热注入 ASR 模糊纠错与 Hy-MT3 提示词"
    override val preMeetingOcrBtn = "拍照/识图"
    override val preMeetingAttachmentsFmt = "已归档白板/议程原图附件 %d 张（开会后随 ZIP 一并导出）"
    override val preMeetingGlossaryHeaderFmt = "常用术语库 (%d/%d 启用)"
    override val preMeetingAddTermBtn = "+ 添加常用词"
    override val preMeetingGlossaryEmpty = "暂无自定义永久术语（默认已内置 Øresundsbroen、MitID、København 兜底）。"
    override val preMeetingKeywordsTitle = "点名轻震触发词"
    override val preMeetingTestVibrate = "试震一下"
    override val preMeetingKeywordsLabel = "输入名字、项目词或重点中文词（逗号/换行分隔）"
    override val preMeetingKeywordsPlaceholder = "例如: Wei, levering, budget, 交付"
    override val preMeetingKeywordsHint = "识别到任意触发词时自动发送柔和双脉冲轻震，并强制置顶提醒横幅（内置 8 秒防扰冷却）。"
    override val preMeetingBatteryOkTitle = "后台保活就绪（已豁免电池优化）"
    override val preMeetingBatteryWarnTitle = "建议关闭后台省电限制"
    override val preMeetingBatteryOkSub = "长时间会议息屏期间将稳健持续录麦与本地推理。"
    override val preMeetingBatteryWarnSub = "OPPO / ColorOS 长会建议在电池优化中选择「不限制」，防止息屏后断流。"
    override val preMeetingBatteryWarnSubHyperOs = "小米 HyperOS 4.0 长会/分屏保活清单：① 电池策略设为「无限制」；② 最近任务下拉加锁；③ 开启自启动与悬浮窗权限；④ 允许「后台弹出界面」并保留前台通知。"
    override val preMeetingBatteryWarnSubGeneric = "长时会议建议在系统电池优化中将本应用设为「无限制」，并保留前台通知防止息屏断流。"
    override val preMeetingBatteryOkSubHyperOs = "已豁免电池优化；HyperOS 4.0 长会建议同步在最近任务加锁并开启自启动、悬浮窗及后台弹出界面权限。"
    override val preMeetingBatteryView = "查看"
    override val preMeetingBatteryAllow = "去放行"
    override val addTermTitle = "添加常用丹麦语术语"
    override val addTermDaLabel = "丹麦语词汇（如 Øresundsbroen）"
    override val addTermZhLabel = "首选中文翻译"
    override val addTermAliasLabel = "易识别错别名（逗号分隔，可选）"
    override val ocrDefaultTitle = "拍照 / 识图注入会议术语"
    override val ocrTakePhoto = "拍照识词（支持长焦）"
    override val ocrPickGallery = "相册选图识别"
    override val ocrProcessing = "正在离线识别图像中的丹麦语术语..."
    override val ocrFailPrefix = "离线 OCR 识别失败: "
    override val ocrDoneHintFmt = "离线 OCR 用时 %.0f ms · 点选要注入的候选词（点按可填入下方精修中文释义）"
    override val ocrNoNouns = "未提取到大写专名/缩写，可在下方手动补录。"
    override val ocrRawExcerptPrefix = "原始文本摘录: "
    override val ocrRefineHeader = "精修术语 / 别名绑定（可选）"
    override val ocrTermLabel = "丹麦语词条"
    override val ocrZhLabel = "指定中文译法"
    override val ocrAliasLabel = "ASR 易混错别名（逗号分隔）"
    override val ocrAddManual = "+ 添加"
    override val ocrSavePersistent = "同时保存到永久常用术语库"
    override val ocrConfirmInjectFmt = "确认注入词表 (%d 项)"
    override val settingsBackDaily = "← 日常听译"
    override val settingsTitle = "设置与端侧引擎"
    override val settingsLangCardTitle = "界面语言 / Language"
    override val settingsLangCardSub = "即时零重启切换中英文界面；不影响丹麦语/中英离线模型与提示词。"
    override val settingsIconsCardTitle = "桌面图标 · 丹麦设计系列 (7 款)"
    override val settingsIconsCardSub = "基于 activity-alias 无缝切换，保持后台录音不掉线。"
    override val settingsThemeCardTitle = "外观气质与室外可读性（零位图纯代码渲染）"
    override val settingsVoiceprintTitle = "本人声纹 · 免提通话"
    override val voiceprintFiveSec = "5 秒"
    override val voiceprintRecordingHint = "正在采集 · 请以自然音量朗读 5 秒"
    override val voiceprintEnrolledHint = "已校准本人声纹（CAM++ 余弦 ≥ 0.56 跳过自声译文与穿透占位）"
    override val voiceprintIdleHint = "尚未录入（仅在「免提通话」模式下弱化本机发言）"
    override val voiceprintBusySessionHint = "当前正在实时听译中，请先返回主界面点击「结束本场」后再录入 5 秒本人声纹。"
    override val voiceprintBtnRecording = "采集中..."
    override val voiceprintBtnReenroll = "重新录制 5 秒声纹"
    override val voiceprintBtnStart = "录制 5 秒本人声纹"
    override val voiceprintBtnClear = "清除"
    override val settingsQuantTitle = "Hy-MT3-1.8B 默认量化权重"
    override val settingsQuantSub = "OPPO Find X9 Ultra 真机实测 Q8_0 首字更低、生成更快；缺失时自动回退至 Q4_K_M。"
    override val settingsQuantQ8 = "Q8_0 (推荐优先)"
    override val settingsQuantQ4 = "Q4_K_M (省内存)"
    override val settingsQuantIq4 = "IQ4_XS (超轻极速)"
    override val settingsAsrTitle = "中英听写默认引擎（与丹麦语严格互斥）"
    override val settingsAsrSub = "X-ASR 480ms 为真流式边说边出字（RTF ~0.06）；SenseVoice 为整段离线高精版（RTF ~0.03）。"
    override val settingsAsrXasr = "X-ASR 480ms 真流式"
    override val settingsAsrSenseVoice = "SenseVoice INT8 高精"
    override val settingsCurrentPairPrefix = "当前默认听译方向："
    override val settingsPrefsTitle = "日常换算与启动偏好"
    override val settingsRateLabel = "1 DKK 折合 CNY"
    override val settingsAutoStartTitle = "冷启动直进日常即开即录"
    override val settingsAutoStartSub = "跳过首屏菜单，1 秒内开始采集与识别"
    override val settingsLaunchModeTitle = "打开应用时默认状态"
    override val settingsLaunchModeSub = "决定启动时立即开录听译，还是保持静默待机（纯查词更省电）"
    override val settingsLaunchAutoTitle = "🎙️ 自动开始聆听"
    override val settingsLaunchAutoSub = "冷启动即开即录，1 秒内进入实时听译"
    override val settingsLaunchStandbyTitle = "⏸️ 自动待机"
    override val settingsLaunchStandbySub = "点按开录 · 纯查词省电"
    override val themeShortTitanium = "北极冷钛"
    override val themeShortObsidian = "曜石暖金"
    override val themeShortDaylight = "户外日光"
    override val settingsDefaultNrTitle = "默认启用「户外抗噪」"
    override val settingsDefaultNrSub = "80Hz 高通防风滤波 + 抬高 VAD 门限"
    override val settingsModelsTitle = "端侧离线模型状态（100% 物理零联网）"
    override val settingsBenchmarkTitle = "性能体检与压测实验室（Benchmark Lab）"
    override val settingsBenchmarkSub = "完整保留 M1 单体体检、Q4/Q8 同屏对比、SAF 模型导入、15 分钟模拟会议温控压测与报告导出功能。"
    override val settingsBenchmarkBtn = "进入性能体检（Benchmark Lab）"
    override val onboardingTitle = "欢迎使用 DKApp 纯离线丹麦语听译"
    override val onboardingSub = "本应用严守零联网隐私红线，核心大模型需先存放至本机专属目录或通过 SAF 导入（ASR INT8、Hy-MT3 GGUF、CAM++）。"
    override val onboardingImportBtn = "前往模型管理（SAF 一键导入模型）"
    override val onboardingRecheckBtn = "已放好模型 · 重新检测进入"
    override val historyTitle = "历史会话"
    override val historyNewMeeting = "新建会议"
    override val historyImportAudio = "导入音频"
    override val historyImportingAudioFmt = "正在离线转写 %d/%d 段..."
    override val historyImportAudioDoneFmt = "已导入音频：%d 段（指纹 %s）"
    override val historyImportAudioFailFmt = "音频导入失败：%s"
    override val historyBadgeImported = "导入"
    override val historySearchPlaceholder = "按会议/对话标题搜索..."
    override val historyTabAll = "全部"
    override val historyTabMeeting = "会议"
    override val historyTabDaily = "日常"
    override val historyTabStarred = "星标"
    override val historyEmptyNoData = "暂无本地会话记录"
    override val historyEmptyNoMatch = "没有匹配的记录"
    override val historyEmptyHint = "开始日常听译或新建会议后，所有双语文本与 M4A 录音均将永久归档于本地。"
    override val historyBadgeMeeting = "会议"
    override val historyBadgeDaily = "日常"
    override val historyTextOnly = "仅文本"
    override val historyStarred = "✦ 已星标"
    override val historyStar = "星标"
    override val historyDeleteTitle = "确认删除会话？"
    override val historyDeleteBodyFmt = "将永久删除「%s」的字幕、实体记录与关联 M4A 原声文件，此操作不可恢复。"
    override val historyDeleteConfirm = "确认删除"
    override val historySemanticSectionTitle = "跨语种语义命中原句"
    override val historySemanticIndexingFmt = "正在后台建立语义索引 %d/%d..."
    override val reviewBackHistory = "← 历史"
    override val reviewLoading = "复盘加载中..."
    override val reviewRefinedBadgeFmt = "7B 精校 %d/%d"
    override val reviewMetaFmt = "时长 %s · %d 位发言人 · %d 句"
    override val reviewReclusterBtn = "重聚声纹"
    override val reviewReclusteringBtn = "聚类中..."
    override val reviewRefine7bBtn = "7B 离线精校"
    override val reviewRefining7bBtn = "7B 精校中..."
    override val reviewExportBtn = "导出"
    override val reviewReclusterDoneFmt = "全局声纹聚类完成：%d 位说话人（耗时 %d ms）"
    override val reviewReclusterFailPrefix = "声纹重聚失败: "
    override val reviewReclusteringNotice = "正在执行全局声纹层次聚类..."
    override val reviewReclusterDialogTitle = "重新聚类说话人"
    override val reviewReclusterCountLabel = "参与说话人人数（保留本人 SELF 与手动锁定标签）"
    override val reviewReclusterAuto = "自动判断"
    override val reviewReclusterCountFmt = "%d 人"
    override val reviewReclusterFromM4aToggle = "从原始 M4A 重提纯净声纹"
    override val reviewReclusterFromM4aHint = "剥离 0.70s 首尾静音并清洗 <1.25s 短句脏向量"
    override val reviewReclusterStartBtn = "开始重聚"
    override val reviewReclusterProgressFmt = "正在提取纯净声纹 %d/%d..."
    override val reviewRefineRunningDefault = "Hy-MT3-7B 上下文精校执行中..."
    override val reviewRefineCancelled = "已取消 7B 离线精校，已完成句已保留并释放内存"
    override val reviewNoAudioToast = "原声 M4A 文件不存在，仅支持文稿查阅与导出"
    override val reviewAllSpeakersFmt = "全部 (%d)"
    override val reviewRenameBtn = "改名"
    override val reviewLineByLineHeader = "逐句对照"
    override val reviewShowDraftToggle = "显示 1.8B 初译"
    override val reviewEmptySession = "该会话暂无字幕内容"
    override val reviewEmptyFilter = "当前筛选下无发言段落"
    override val reviewEditTitleDialog = "修改会话标题"
    override val reviewRenameSpeakerTitleFmt = "重命名并锁定说话人 (%s)"
    override val reviewSpeakerNameLabel = "说话人姓名"
    override val reviewSaveLockBtn = "保存锁定"
    override val reviewRefineDialogTitle = "Hy-MT3-7B 离线上下文精校"
    override val reviewRefineDetectedFmt = "检测到离线精校权重：%s（%s）"
    override val reviewRefineExplainFmt = "精校过程严格互斥：将先卸载所有常驻语音与 1.8B 翻译模型以腾出内存，再结合「前2句 + 后1句」语境与术语表重译全篇 %d 句，完成后立即自动释放 7B 内存。"
    override val reviewRefineMissing7b = "未检测到 Hy-MT3-7B GGUF 模型。\n请在电脑终端运行 scripts/download_and_push_hymt3_7b.ps1 下载 Hy-MT3-7B-Q4_K_M.gguf（~5.1GB）并推送到设备 mt_hymt3_7b/ 目录。"
    override val reviewStartRefineBtn = "开始 7B 精校"
    override val reviewExportTitle = "离线导出会后记录"
    override val reviewExportSub = "所有文件均生成在本地沙盒 exports/ 目录，无云端传输。"
    override val reviewExportedFmt = "已导出: %s (%d KB)"
    override val reviewExportFailPrefix = "导出失败: "
    override val reviewShareTitlePrefix = "分享/导出 "
    override val reviewShareImagePrefix = "分享原图 "
    override val reviewWhiteboardTag = "白板"
    override val reviewPlayingTag = "播放中"
    override val reviewRefineAgain = "7B · 重译"
    override val reviewRefineSingle = "7B 精校"
    override val reviewSameAsDraft = "与初译一致"
    override val reviewIncompleteMt = "（未完成翻译）"
    override val reviewNoAudioFooter = "当前记录仅保留文稿（M4A 原声已被清理或未生成）"
    override val reviewPauseAudio = "暂停"
    override val reviewPlayAudio = "播放原声"
    override val reviewRenameBtnShort = "删"
    override val benchTitle = "DKApp M1 性能实验室"
    override val benchTabModels = "模型管理"
    override val benchTabSingle = "单体体检"
    override val benchTabStress = "并发压测"
    override val benchModelsCardTitle = "纯离线模型状态与目录（零 INTERNET 权限）"
    override val benchVadBuiltIn = "已内置 APK (silero_vad.onnx)"
    override val benchImportFolderBtn = "SAF 导入整个 models 目录"
    override val benchImportFilesBtn = "选择文件导入"
    override val benchQuantTitle = "Hy-MT3-1.8B GGUF 量化切换"
    override val benchVerifyShaBtn = "校验当前 GGUF SHA-256"
    override val benchSingleTitleFmt = "全模型单体体检（当前 ASR=%d核, MT=%d核）"
    override val benchPickDaAudio = "换丹麦语音频"
    override val benchPickedDaAudio = "已选丹麦语音频"
    override val benchResetDaAudio = "恢复丹麦样本"
    override val benchPickImage = "换自定义图片"
    override val benchPickedImage = "已选自定义图"
    override val benchResetImage = "恢复内置PNG"
    override val benchRunAllBtn = "一键全量 9 模块体检"
    override val benchRunAllRunning = "体检运行中..."
    override val benchCompareQ4Q8Btn = "Hy-MT3 Q4/Q8 对比"
    override val benchCompareRunning = "对比运行中..."
    override val benchRun7bBtn = "单测 Hy-MT3-7B 精校"
    override val benchRun7bRunning = "7B 精校单测中..."
    override val benchRunSm8850AuditBtn = "SM8850 线程梯度 & P9+P8 压测"
    override val benchSm8850AuditRunning = "SM8850 审计压测中..."
    override val benchZhEnTitleFmt = "中英轻量化 ASR 专项跑分（sherpa-onnx INT8 · %d 核）"
    override val benchPickZhEnAudio = "换中英音频"
    override val benchPickedZhEnAudio = "已选中英音频"
    override val benchResetZhEnAudio = "恢复内置中英样本"
    override val benchRunXAsr = "单跑 X-ASR"
    override val benchRunSenseVoice = "单跑 SenseVoice"
    override val benchRunZhEnCompare = "X-ASR vs SenseVoice 对比"
    override val benchStressStart = "启动 15 分钟会议模拟压测"
    override val benchStressStop = "停止压测"
    override val benchExportJson = "导出 JSON"
    override val benchExportMd = "导出 Markdown"
    override val navTabLive = "听译"
    override val navTabDict = "词典"
    override val navTabHistory = "历史"
    override val cdQuickLookup = "半屏极速查词"
    override val cdOpenSettings = "打开设置"
    override val dictSearchPlaceholder = "查丹麦语、英语、变位或中文释义..."
    override val dictFilterAll = "全部"
    override val dictFilterDa = "丹麦语"
    override val dictFilterEn = "英语"
    override val dictFilterSaved = "生词本"
    override val dictWordbookTitle = "生词本"
    override val dictWordbookMetaFmt = "共 %d 词 · 待复习 %d"
    override val dictFlashcardTitle = "SRS 闪卡"
    override val dictFlashcardDueFmt = "今日待复习 %d 词"
    override val dictFlashcardAllDone = "今日待复习已全部完成"
    override val dictTopicsHeader = "丹麦实战五大场景词单"
    override val dictTopicTransit = "交通 DSB"
    override val dictTopicDining = "餐饮菜单"
    override val dictTopicShopping = "超市退税"
    override val dictTopicAcademic = "学术会议"
    override val dictTopicEmergency = "急诊应急"
    override val dictHistoryHeader = "最近查词"
    override val dictClearHistory = "清空"
    override val dictStarterBannerTitle = "内置 92 词丹麦场景引导表已就绪"
    override val dictStarterBannerBody = "支持导入全量只读离线库（28.5 万词 · 19 万变位 · Seed-X 精译），可直选 .db 或自动解压 .db.gz。"
    override val dictImportDbBtn = "导入 .db / .db.gz"
    override val dictCopyAdbBtn = "复制推库命令"
    override val dictImportingHint = "正在校验并导入词库..."
    override val dictImportSuccessFmt = "已导入全量词库：%d 丹麦语 + %d 英语"
    override val dictLoadedBannerFmt = "全量离线库已挂载 · 丹 %d / 英 %d"
    override val dictVectorIndexReadyFmt = "%,d 语义索引已挂载"
    override val dictConceptChip = "🧠 概念搜词"
    override val dictConceptMissingEmb = "尚未导入 256d 语义索引 (dk_lexicon_da_256d.emb)，请一键导入后开启概念反查。"
    override val dictConceptMissingModel = "尚未检测到 EmbeddingGemma 2 (270M Q8_0) 向量模型，请运行 push_p8_p9_assets.ps1 推送或通过 Benchmark Lab 导入。"
    override val dictImportEmbButton = "导入 .emb 向量索引"
    override val dictConceptSearchingHint = "正在执行端侧语义概念联想..."
    override val dictNoResultHint = "词库未收录该整句或新造词，可使用端侧 Hy-MT3 离线直译"
    override val dictFallbackMtBtn = "✨ Hy-MT3 离线翻译"
    override val dictFallbackMtTitle = "Hy-MT3 端侧离线直译"
    override val dictInflectionBannerFmt = "变位还原：%s → %s（%s）"
    override val dictCompoundTitle = "复合词结构拆解"
    override val dictAffixTitle = "高频词缀辅助记忆"
    override val dictInflectionTableTitle = "完整词形变位表"
    override val dictEtymologyTitle = "词源演变"
    override val dictRelatedTitle = "派生与关联词"
    override val dictSensesTitle = "双语释义与例句"
    override val dictTranslateToZh = "✨ 译中文"
    override val dictTranslatingZh = "翻译中..."
    override val dictContextMeaningTitle = "当前语境精译（Hy-MT3）"
    override val dictContextTranslateBtn = "✨ 结合原句译出句中含义"
    override val dictSpeedNormal = "1.0×"
    override val dictSpeedSlow = "0.72× 慢"
    override val dictSpeakBtn = "发音"
    override val dictOriginalClipBtn = "🎙️ 原声切片"
    override val dictEarpieceNotice = "后台录音中 · 已走听筒私密播报"
    override val dictSwitchSpeakerBtn = "切外放"
    override val dictSaveWord = "收生词"
    override val dictSavedWord = "已收藏"
    override val dictAddGlossaryBtn = "入术语表"
    override val dictGlossaryDialogTitle = "注入 Hy-MT3 翻译术语表"
    override val dictGlossaryTargetLabel = "期望中文译名"
    override val dictGlossaryConfirm = "确认注入并生效"
    override val dictGlossaryAddedFmt = "已注入术语表：%s → %s"
    override val dictFullEntryBtn = "完整词条 →"
    override val dictPhrasePillPrefix = "短语: "
    override val dictCjkSpanHint = "点选调节中文切词："
    override val dictOcrLookupBtn = "拍图"
    override val dictOcrLookupTitle = "拍图识词 · 菜单 / 路牌 / 信件"
    override val dictOcrHint = "点击图片上的高亮词框或下方整行文字即可查词"
    override val dictOcrLinesHeader = "识别文本行（点按行内单词即查）"
    override val dictOcrNoText = "未识别到清晰拉丁文字"
    override val wordbookFilterDue = "待复习"
    override val wordbookFilterAll = "全部"
    override val wordbookFilterFromSession = "来自听译"
    override val wordbookBatchGlossaryBtn = "全部入术语表"
    override val wordbookExportBtn = "导出词本"
    override val wordbookExportedFmt = "已导出 %s (%s)"
    override val wordbookJumpSessionBtn = "跳回原会话复盘 →"
    override val wordbookEmpty = "生词本暂无符合条件词条"
    override val flashcardTapReveal = "点击卡片翻转查看释义与原句"
    override val flashcardAgainBtn = "重记 (10m)"
    override val flashcardHardBtn = "模糊 (1d)"
    override val flashcardGoodBtn = "掌握 (推进)"
    override val flashcardAgainWord = "重记"
    override val flashcardHardWord = "模糊"
    override val flashcardGoodWord = "掌握"
    override val dictPosSwitchPrefix = "词性切换"
    override val ocrSaveWordShort = "收词"
    override val ocrSavedWordShort = "已收"
    override val dictOcrModeVlm = "✨ 精识"
    override val dictOcrModeFast = "⚡ 极速"
    override val dictOcrVlmRunning = "正在运行 Xiaomi-OCR-0 离线精识与词库纠偏..."
    override val dictOcrFullSectionTitle = "全文精识与离线整段翻译"
    override val dictOcrCopyTextBtn = "复制全文"
    override val dictOcrCopiedToast = "已复制文本到剪贴板"
    override val dictOcrTranslateZhBtn = "🌐 离线全文译为中文"
    override val dictOcrTranslateEnBtn = "English"
    override val dictOcrTranslating = "正在调用 Hy-MT3 分段离线翻译（视觉引擎已卸载）..."
    override val processTextTitle = "DKApp 离线划词速查"
    override val promptTtsRouteHeadset = "耳机跟读中（前台收音保持不断）"
    override val promptTtsRouteEarpiece = "听筒贴耳跟读中（防串入麦克风）"
    override val promptTtsRouteSpeakerMuted = "外放朗读中（实时收音已自动静音防回录）"
    override val promptTtsRouteSpeakerIdle = "外放朗读中"
    override val liveFocusModeToggle = "专注模式"
    override val liveSplitPaneToggle = "工具工作台"
    override val liveToolTabLookup = "速查"
    override val liveToolTabPrompt = "提词"
    override val liveToolTabOcr = "白板识词"
    override val historySelectSessionHint = "请在左侧选择一条会话记录以查看逐句译文、声纹聚类与 7B 上下文精校。"
    override val historyEmptyDetailTitle = "未选择会话"
    override val dictEmptyDetailHint = "点按左侧任意词条，或输入丹麦语/英语/中文即可在此查看完整百科、变形与例句。"
    override val reviewRefineLiveRecordingWarning = "当前后台正在进行实时听译，开始 7B 离线精校将自动结束本次录音并释放实时引擎。"
}

object DkStringsEn : DkStrings {
    override val language = AppUiLanguage.EN
    override val back = "← Back"
    override val close = "Close"
    override val cancel = "Cancel"
    override val save = "Save"
    override val delete = "Delete"
    override val confirm = "Confirm"
    override val gotIt = "Got it"
    override val refresh = "Refresh"
    override val share = "Share Image"
    override val okReady = "Ready"
    override val missing = "Missing"
    override val optional = "Optional"
    override val builtIn = "Built-in"
    override val notImported = "Not imported"
    override val langDaName = "Danish"
    override val langZhName = "Chinese"
    override val langEnName = "English"
    override val langZhEnName = "ZH/EN Mix"
    override val langDaShort = "DA"
    override val langZhShort = "ZH"
    override val langEnShort = "EN"
    override val langZhEnShort = "ZH/EN"
    override val sourceMic = "Mic"
    override val sourcePlayback = "System Audio"
    override val sourceCallSpeaker = "Speakerphone"
    override val themeTitanium = "Arctic Titanium"
    override val themeObsidianGold = "Obsidian Gold"
    override val themeDaylight = "Daylight"
    override val modeDailyShort = "Daily"
    override val modeMeetingCampp = "Meeting · CAM++"
    override val modeMeetingLoading = "Meeting · Loading"
    override val nrShortBadge = "NR"
    override val cdOverlayButton = "Floating Overlay"
    override val cdMoreControls = "More Controls"
    override val noticeAsrMuted = "Speaker active · Live ASR muted to prevent echo"
    override val noticeWarmingModels = "Warming offline acoustic & MT engines..."
    override val captureBlockVoipPlayback = "VoIP call audio detected (Discord/WhatsApp/etc.): Android blocks third-party System Audio capture of VOICE_COMMUNICATION streams. Put the call on speaker on another device and use Speakerphone mode here."
    override val captureBlockMicSilenced = "Another call app holds the mic; Android has silenced DKApp capture until the call ends."
    override val captureBlockMediaProtected = "System Audio received 3s of digital silence: target app may disallow playback capture or be muted."
    override val thermalPausePrefix = "Thermal protection active · M4A safe, "
    override val thermalPauseSuffix = " queued for catch-up MT"
    override val keywordAlertPrefix = "Keyword Alert · \"%s\""
    override val emptyNeedMicTitle = "Microphone permission required to start live captions"
    override val emptyListeningPrefix = "Listening (%s)..."
    override val emptyIdleReady = "Ready · Tap the orb below to listen"
    override val emptySubtitleOffline = "100% offline on-device · DA / ZH / EN · halv clock & uge weeks · DKK rate"
    override val emptyGrantMicButton = "Grant Mic & Start"
    override val emptyStartDailyButton = "Start Daily Mode"
    override val emptyPreMeetingButton = "Pre-Meeting"
    override val pinnedBarLabel = "Entities"
    override val pinnedFoldedSuffix = "%d pinned entities collapsed"
    override val sameLangBadge = "Same Lang"
    override val keywordBadge = "Alert"
    override val redecodingLabel = "Redecoding..."
    override val redecodeLabel = "Re-decode"
    override val pendingTranslation = "Translating offline..."
    override val emptyTranslationPlaceholder = "(No translation)"
    override val checkClockInSource = "Incomplete time. Check the Danish text."
    override val checkWeekInSource = "Check the week number against the Danish text."
    override val checkNumberInSource = "Check the number or amount against the Danish text."
    override val liveDraftBadge = "Live · Streaming"
    override val scrollToBottom = "Latest"
    override val scrollToBottomUnseen = "Latest (%d)"
    override val orbCdGrantStart = "Grant & Start"
    override val orbCdStart = "Start Listening"
    override val orbCdPause = "Pause"
    override val orbCdResume = "Resume"
    override val statusListening = "Live"
    override val statusPaused = "Paused"
    override val statusWaitPerm = "Perm Needed"
    override val statusStandby = "Standby"
    override val endAndReviewBtn = "End & Review"
    override val endSessionBtn = "End Session"
    override val dockSlowGlyph = "8″"
    override val dockSlowLabel = "8s Slow\nReplay"
    override val dockOcrGlyph = "OCR"
    override val dockOcrLabel = "Snap\nBoard"
    override val dockFinishGlyph = "Fin"
    override val dockFinishLabel = "Finish &\nReview"
    override val dockClusteringLabel = "Refining\nSpeakers"
    override val dockPromptDaLabel = "Prompt\nin Danish"
    override val dockPromptEnLabel = "Prompt\nin English"
    override val drawerLanguageSection = "LANGUAGE"
    override val drawerLangZh = "中文"
    override val drawerLangEn = "English"
    override val drawerThemeSection = "THEME"
    override val drawerAudioSection = "AUDIO SOURCE"
    override val drawerSessionSection = "SESSION"
    override val drawerPreMeetingTitle = "Pre-Meeting · New Meeting"
    override val drawerPreMeetingSub = "OCR glossary capture, speakers & keyword alerts"
    override val drawerUpgradeMeetingTitle = "Switch to Meeting"
    override val drawerUpgradeMeetingSub = "Enable CAM++ speaker clustering & OCR dock"
    override val drawerStarSession = "Star This Session"
    override val drawerOutdoorNrTitle = "Outdoor Noise Filter"
    override val drawerOutdoorNrSub = "80 Hz high-pass · Raised VAD threshold"
    override val drawerNavSection = "NAVIGATE"
    override val drawerHistoryRow = "History & Review"
    override val drawerSettingsRow = "Settings & Engines"
    override val drawerEngineSection = "ENGINES"
    override val drawerZeroNetTag = "0 Network Perm"
    override val drawerEndAndReview = "Stop & Review"
    override val drawerEndSession = "End Session"
    override val xasrStreamLabel = "X-ASR Stream 480ms"
    override val langSheetTitle = "Trilingual Direction (DA · ZH · EN)"
    override val langSheetSrcHeader = "Source (switches ASR engine cleanly)"
    override val langSheetDstHeader = "Target (same language skips MT)"
    override val langSheetSwapPrefix = "⇄ Swap (%s → %s)"
    override val langSheetApplyPrefix = "Apply %s"
    override val entityDialogTitlePrefix = "Deterministic Entity (%s)"
    override val entityRawLabel = "Raw Transcript: %s"
    override val entityNormalizedLabel = "Normalized Value: %s"
    override val entityCnyApproxLabel = "Offline Reference: %s (1 DKK ≈ %s CNY)"
    override val entityClockTrapHint = "Clock note: Danish halv <N> means (N-1):30, pre-normalized in an internal copy before Hy-MT3."
    override val renameSpeakerTitlePrefix = "Label Speaker (%s)"
    override val renameSpeakerHint = "Locks this voiceprint cluster across past lines; post-meeting HAC clustering won't overwrite it."
    override val renameSpeakerLabel = "Speaker Name"
    override val renameSpeakerConfirm = "Confirm & Lock"
    override val runtimeOcrTitle = "Snap Board / Inject Glossary"
    override val slowReplayTitleFmt = "8s Slow Replay (%.1fs clip)"
    override val routeHeadset = "Headset · Recording Active"
    override val routeEarpiece = "Earpiece · Anti-Crosstalk"
    override val routeSpeaker = "Speaker · ASR Muted"
    override val speedLabel = "Speed:"
    override val switchEarpiece = "Use Earpiece"
    override val switchSpeaker = "Use Speaker"
    override val replayAgainPlaying = "Restart"
    override val replayAgainIdle = "Replay"
    override val collapseBtn = "Done"
    override val promptTitleFmt = "Prompt · %s Card"
    override val promptRestoreFlip = "Unflip"
    override val promptFlip180 = "Flip 180°"
    override val promptDirZhDa = "ZH → Danish"
    override val promptDirZhEn = "ZH → English"
    override val promptGeneratingFmt = "Generating idiomatic %s at priority..."
    override val promptEmptyHint = "Enter Chinese below or tap a quick phrase"
    override val promptEarPractice = "Practice in Ear"
    override val promptReading = "Speaking..."
    override val promptPlayToOther = "Play Out Loud"
    override val promptTtsDaOnlyHint = "Note: Offline Piper TTS currently bundles Danish voice only; show English card directly."
    override val promptInputPlaceholder = "Type Chinese to translate..."
    override val promptTranslateBtnFmt = "To %s"
    override val promptSavePhraseBtn = "Save Phrase"
    override val promptCatAll = "All"
    override val promptCatDaily = "Daily"
    override val promptCatTravel = "Travel"
    override val promptCatDining = "Dining"
    override val promptCatMedical = "Medical"
    override val promptCatMeeting = "Meeting"
    override val preMeetingTitle = "Pre-Meeting · Setup"
    override val preMeetingStartBtn = "Start Meeting (Enable CAM++ Speakers)"
    override val preMeetingNeedMicBtn = "Grant Mic Permission to Start"
    override val preMeetingTitleLabel = "Meeting Title (used for archive & export filenames)"
    override val preMeetingDefaultPrefix = "Meeting "
    override val preMeetingOcrTitle = "Whiteboard / Agenda OCR"
    override val preMeetingOcrSub = "Offline ML Kit extracts names/acronyms for ASR & Hy-MT3 glossary hints"
    override val preMeetingOcrBtn = "Scan"
    override val preMeetingAttachmentsFmt = "%d original photos staged (bundled into ZIP export)"
    override val preMeetingGlossaryHeaderFmt = "Glossary (%d/%d active)"
    override val preMeetingAddTermBtn = "+ Add Term"
    override val preMeetingGlossaryEmpty = "No custom persistent terms yet (Øresundsbroen, MitID, København built in)."
    override val preMeetingKeywordsTitle = "Keyword Haptic Alerts"
    override val preMeetingTestVibrate = "TestBuzz"
    override val preMeetingKeywordsLabel = "Names or project terms (comma / newline separated)"
    override val preMeetingKeywordsPlaceholder = "e.g. Wei, levering, budget"
    override val preMeetingKeywordsHint = "Sends a soft dual haptic pulse & sticky banner on match (8s cooldown)."
    override val preMeetingBatteryOkTitle = "Background Keep-Alive Ready"
    override val preMeetingBatteryWarnTitle = "Disable Battery Optimization"
    override val preMeetingBatteryOkSub = "Recording & local inference stay resilient during long screen-off meetings."
    override val preMeetingBatteryWarnSub = "Select 'Unrestricted' in battery settings on ColorOS for screen-off sessions."
    override val preMeetingBatteryWarnSubHyperOs = "Xiaomi HyperOS 4.0 keep-alive checklist: 1) Battery 'No restrictions'; 2) Lock app in Recents; 3) Enable Auto-start & Display over other apps; 4) Allow 'Display pop-up windows in background' & keep foreground notification."
    override val preMeetingBatteryWarnSubGeneric = "Set battery optimization to 'Unrestricted' and keep the foreground notification active for long meetings."
    override val preMeetingBatteryOkSubHyperOs = "Battery optimization exempted. On HyperOS 4.0, also lock in Recents and allow Auto-start, Overlay, and background pop-ups for long sessions."
    override val preMeetingBatteryView = "View"
    override val preMeetingBatteryAllow = "Allow"
    override val addTermTitle = "Add Persistent Glossary Term"
    override val addTermDaLabel = "Danish term (e.g. Øresundsbroen)"
    override val addTermZhLabel = "Preferred Chinese"
    override val addTermAliasLabel = "ASR error aliases (comma separated, optional)"
    override val ocrDefaultTitle = "OCR Scan · Inject Meeting Glossary"
    override val ocrTakePhoto = "Camera (Telephoto OK)"
    override val ocrPickGallery = "Pick Photo"
    override val ocrProcessing = "Extracting terms offline via ML Kit..."
    override val ocrFailPrefix = "Offline OCR failed: "
    override val ocrDoneHintFmt = "Offline OCR %.0f ms · Tap terms to include (selects & pre-fills editor below)"
    override val ocrNoNouns = "No capitalized proper nouns found; add manually below."
    override val ocrRawExcerptPrefix = "Raw OCR text: "
    override val ocrRefineHeader = "Refine Term / Bind Alias (Optional)"
    override val ocrTermLabel = "Source Term"
    override val ocrZhLabel = "Target Translation"
    override val ocrAliasLabel = "ASR Confusion Aliases (comma)"
    override val ocrAddManual = "+ Add"
    override val ocrSavePersistent = "Also save to persistent glossary"
    override val ocrConfirmInjectFmt = "Inject Glossary (%d items)"
    override val settingsBackDaily = "← Live"
    override val settingsTitle = "Settings & Engines"
    override val settingsLangCardTitle = "Language / 界面语言"
    override val settingsLangCardSub = "Zero-restart live switch; keeps Danish / ZH-EN offline models & prompts untouched."
    override val settingsIconsCardTitle = "App Icon · Danish Collection (7)"
    override val settingsIconsCardSub = "Seamless activity-alias switching without interrupting active recording."
    override val settingsThemeCardTitle = "Visual Theme & Daylight Readability"
    override val settingsVoiceprintTitle = "Self Voiceprint · Speakerphone"
    override val voiceprintFiveSec = "5 sec"
    override val voiceprintRecordingHint = "Recording · Speak naturally for 5 seconds"
    override val voiceprintEnrolledHint = "Voiceprint calibrated (CAM++ cos ≥ 0.56 suppresses self subtitles)"
    override val voiceprintIdleHint = "Not enrolled (mutes self echo only in Speakerphone mode)"
    override val voiceprintBusySessionHint = "Stop the active session first before enrolling a 5-second voiceprint."
    override val voiceprintBtnRecording = "Capturing..."
    override val voiceprintBtnReenroll = "Re-record 5s Voiceprint"
    override val voiceprintBtnStart = "Record 5s Voiceprint"
    override val voiceprintBtnClear = "Clear"
    override val settingsQuantTitle = "Hy-MT3-1.8B Preferred Quantization"
    override val settingsQuantSub = "Q8_0 gives lower TTFT on Find X9 Ultra; falls back to Q4_K_M if missing."
    override val settingsQuantQ8 = "Q8_0 (Recommended)"
    override val settingsQuantQ4 = "Q4_K_M (Compact)"
    override val settingsQuantIq4 = "IQ4_XS (Ultra-Light)"
    override val settingsAsrTitle = "ZH / EN ASR Engine (Exclusive with Danish)"
    override val settingsAsrSub = "X-ASR 480ms streams live tokens (RTF ~0.06); SenseVoice gives high-accuracy pass (RTF ~0.03)."
    override val settingsAsrXasr = "X-ASR 480ms Stream"
    override val settingsAsrSenseVoice = "SenseVoice INT8"
    override val settingsCurrentPairPrefix = "Default Direction: "
    override val settingsPrefsTitle = "Currency & Startup Preferences"
    override val settingsRateLabel = "1 DKK to CNY"
    override val settingsAutoStartTitle = "Auto-Start Listening on Launch"
    override val settingsAutoStartSub = "Enter Daily mode directly and capture audio within 1s"
    override val settingsLaunchModeTitle = "Launch Behavior"
    override val settingsLaunchModeSub = "Start listening right away, or launch into quiet battery-saving standby"
    override val settingsLaunchAutoTitle = "🎙️ Auto-Start Listening"
    override val settingsLaunchAutoSub = "Auto-capture live audio within 1s"
    override val settingsLaunchStandbyTitle = "⏸️ Standby on Launch"
    override val settingsLaunchStandbySub = "Tap orb to listen · battery saver"
    override val themeShortTitanium = "Titanium"
    override val themeShortObsidian = "Obsidian"
    override val themeShortDaylight = "Daylight"
    override val settingsDefaultNrTitle = "Default Outdoor Noise Reduction"
    override val settingsDefaultNrSub = "80 Hz wind filter + raised VAD threshold"
    override val settingsModelsTitle = "On-Device Offline Models (Zero Network)"
    override val settingsBenchmarkTitle = "Benchmark & Stress Lab"
    override val settingsBenchmarkSub = "M1 single-module checks, Q4 vs Q8 comparison, SAF import & 15-min thermal stress test."
    override val settingsBenchmarkBtn = "Open Benchmark Lab"
    override val onboardingTitle = "DKApp Offline Danish Interpreter"
    override val onboardingSub = "Zero network permissions. Import or push ASR INT8, Hy-MT3 GGUF & CAM++ models into the app directory."
    override val onboardingImportBtn = "Open Model Manager (SAF Import)"
    override val onboardingRecheckBtn = "Models Ready · Recheck & Enter"
    override val historyTitle = "Session History"
    override val historyNewMeeting = "New Meeting"
    override val historyImportAudio = "Import Audio"
    override val historyImportingAudioFmt = "Transcribing %d/%d..."
    override val historyImportAudioDoneFmt = "Imported audio: %d segments (SHA %s)"
    override val historyImportAudioFailFmt = "Audio import failed: %s"
    override val historyBadgeImported = "Imported"
    override val historySearchPlaceholder = "Search sessions by title..."
    override val historyTabAll = "All"
    override val historyTabMeeting = "Meeting"
    override val historyTabDaily = "Daily"
    override val historyTabStarred = "Starred"
    override val historyEmptyNoData = "No local sessions recorded yet"
    override val historyEmptyNoMatch = "No matching sessions"
    override val historyEmptyHint = "Transcripts, entities, whiteboard scans and M4A audio stay 100% local on device."
    override val historyBadgeMeeting = "Meeting"
    override val historyBadgeDaily = "Daily"
    override val historyTextOnly = "Text Only"
    override val historyStarred = "✦ Starred"
    override val historyStar = "Star"
    override val historyDeleteTitle = "Delete Session?"
    override val historyDeleteBodyFmt = "Permanently remove \"%s\", including subtitles, entities and M4A audio. This cannot be undone."
    override val historyDeleteConfirm = "Delete"
    override val historySemanticSectionTitle = "Cross-Lingual Semantic Matches"
    override val historySemanticIndexingFmt = "Indexing semantic vectors %d/%d..."
    override val reviewBackHistory = "← History"
    override val reviewLoading = "Loading session..."
    override val reviewRefinedBadgeFmt = "7B Refined %d/%d"
    override val reviewMetaFmt = "%s · %d speakers · %d lines"
    override val reviewReclusterBtn = "Re-cluster"
    override val reviewReclusteringBtn = "Clustering..."
    override val reviewRefine7bBtn = "7B Refine"
    override val reviewRefining7bBtn = "Refining 7B..."
    override val reviewExportBtn = "Export"
    override val reviewReclusterDoneFmt = "HAC speaker clustering done: %d speakers (%d ms)"
    override val reviewReclusterFailPrefix = "Clustering failed: "
    override val reviewReclusteringNotice = "Running global HAC speaker clustering..."
    override val reviewReclusterDialogTitle = "Re-cluster Speakers"
    override val reviewReclusterCountLabel = "Speaker Count (keeps SELF & manually locked names)"
    override val reviewReclusterAuto = "Auto"
    override val reviewReclusterCountFmt = "%d"
    override val reviewReclusterFromM4aToggle = "Re-extract clean voiceprints from M4A"
    override val reviewReclusterFromM4aHint = "Trims 0.70s silence & clears short <1.25s polluted vectors"
    override val reviewReclusterStartBtn = "Re-cluster Now"
    override val reviewReclusterProgressFmt = "Re-extracting clean voiceprints %d/%d..."
    override val reviewRefineRunningDefault = "Running Hy-MT3-7B context refinement..."
    override val reviewRefineCancelled = "Cancelled 7B refinement; completed lines kept & memory released"
    override val reviewNoAudioToast = "M4A audio unavailable; transcript review & export only"
    override val reviewAllSpeakersFmt = "All (%d)"
    override val reviewRenameBtn = "Rename"
    override val reviewLineByLineHeader = "TRANSCRIPT"
    override val reviewShowDraftToggle = "Show 1.8B draft"
    override val reviewEmptySession = "No transcript lines in this session"
    override val reviewEmptyFilter = "No lines for selected speaker"
    override val reviewEditTitleDialog = "Edit Session Title"
    override val reviewRenameSpeakerTitleFmt = "Rename & Lock Speaker (%s)"
    override val reviewSpeakerNameLabel = "Speaker Name"
    override val reviewSaveLockBtn = "Save & Lock"
    override val reviewRefineDialogTitle = "Hy-MT3-7B Offline Context Refinement"
    override val reviewRefineDetectedFmt = "Found 7B model: %s (%s)"
    override val reviewRefineExplainFmt = "Strictly exclusive execution: unloads ASR & 1.8B models, refines all %d lines with [-2, +1] context & glossary, then unloads 7B automatically."
    override val reviewRefineMissing7b = "Hy-MT3-7B GGUF not found.\nPush Hy-MT3-7B-Q4_K_M.gguf (~5.1 GB) into mt_hymt3_7b/ via scripts/download_and_push_hymt3_7b.ps1."
    override val reviewStartRefineBtn = "Start 7B Refinement"
    override val reviewExportTitle = "Export Session Offline"
    override val reviewExportSub = "All files are written to local sandbox exports/ with zero cloud upload."
    override val reviewExportedFmt = "Exported: %s (%d KB)"
    override val reviewExportFailPrefix = "Export failed: "
    override val reviewShareTitlePrefix = "Share "
    override val reviewShareImagePrefix = "Share Image "
    override val reviewWhiteboardTag = "Board"
    override val reviewPlayingTag = "Playing"
    override val reviewRefineAgain = "7B · Retry"
    override val reviewRefineSingle = "7B Refine"
    override val reviewSameAsDraft = "Matches 1.8B draft"
    override val reviewIncompleteMt = "(Translation pending)"
    override val reviewNoAudioFooter = "Transcript only (M4A audio missing or cleared)"
    override val reviewPauseAudio = "Pause"
    override val reviewPlayAudio = "Play M4A"
    override val reviewRenameBtnShort = "Del"
    override val benchTitle = "DKApp M1 Benchmark Lab"
    override val benchTabModels = "Models"
    override val benchTabSingle = "Single Suite"
    override val benchTabStress = "Stress Test"
    override val benchModelsCardTitle = "Offline Models & Directories (Zero INTERNET)"
    override val benchVadBuiltIn = "Bundled in APK (silero_vad.onnx)"
    override val benchImportFolderBtn = "SAF Import Entire models/ Folder"
    override val benchImportFilesBtn = "Import Slot Files"
    override val benchQuantTitle = "Hy-MT3-1.8B GGUF Quantization"
    override val benchVerifyShaBtn = "Verify GGUF SHA-256"
    override val benchSingleTitleFmt = "Single-Module Suite (ASR=%dT, MT=%dT)"
    override val benchPickDaAudio = "Pick DA Audio"
    override val benchPickedDaAudio = "Custom DA Audio"
    override val benchResetDaAudio = "Reset Sample"
    override val benchPickImage = "Pick Image"
    override val benchPickedImage = "Custom Image"
    override val benchResetImage = "Reset PNG"
    override val benchRunAllBtn = "Run All 9 Modules"
    override val benchRunAllRunning = "Running suite..."
    override val benchCompareQ4Q8Btn = "Compare Q4 vs Q8"
    override val benchCompareRunning = "Comparing..."
    override val benchRun7bBtn = "Test Hy-MT3-7B"
    override val benchRun7bRunning = "Testing 7B..."
    override val benchRunSm8850AuditBtn = "SM8850 Thread & P9+P8 Audit"
    override val benchSm8850AuditRunning = "Running SM8850 Audit..."
    override val benchZhEnTitleFmt = "ZH/EN Light ASR Suite (sherpa-onnx INT8 · %dT)"
    override val benchPickZhEnAudio = "Pick ZH/EN Audio"
    override val benchPickedZhEnAudio = "Custom ZH/EN"
    override val benchResetZhEnAudio = "Reset Sample"
    override val benchRunXAsr = "Run X-ASR"
    override val benchRunSenseVoice = "Run SenseVoice"
    override val benchRunZhEnCompare = "Compare X-ASR vs SenseVoice"
    override val benchStressStart = "Start 15-Min Meeting Stress"
    override val benchStressStop = "Stop Stress Test"
    override val benchExportJson = "Export JSON"
    override val benchExportMd = "Export Markdown"
    override val navTabLive = "Live"
    override val navTabDict = "Dict"
    override val navTabHistory = "History"
    override val cdQuickLookup = "Spotlight Dictionary Lookup"
    override val cdOpenSettings = "Open Settings"
    override val dictSearchPlaceholder = "Search Danish, English, inflections or Chinese..."
    override val dictFilterAll = "All"
    override val dictFilterDa = "Danish"
    override val dictFilterEn = "English"
    override val dictFilterSaved = "Saved"
    override val dictWordbookTitle = "Wordbook"
    override val dictWordbookMetaFmt = "%d saved · %d due"
    override val dictFlashcardTitle = "SRS Cards"
    override val dictFlashcardDueFmt = "%d due today"
    override val dictFlashcardAllDone = "All due cards reviewed"
    override val dictTopicsHeader = "Denmark Survival Word Decks"
    override val dictTopicTransit = "Transit DSB"
    override val dictTopicDining = "Dining Menu"
    override val dictTopicShopping = "Supermarket"
    override val dictTopicAcademic = "Meetings"
    override val dictTopicEmergency = "Medical / ER"
    override val dictHistoryHeader = "Recent Lookups"
    override val dictClearHistory = "Clear"
    override val dictStarterBannerTitle = "92-word Denmark starter deck ready"
    override val dictStarterBannerBody = "Import the full offline lexicon (285k entries, 190k inflections) via .db or compressed .db.gz."
    override val dictImportDbBtn = "Import .db / .db.gz"
    override val dictCopyAdbBtn = "Copy adb cmd"
    override val dictImportingHint = "Verifying & importing lexicon..."
    override val dictImportSuccessFmt = "Lexicon loaded: %d Danish + %d English"
    override val dictLoadedBannerFmt = "Full Offline DB · DA %d / EN %d"
    override val dictVectorIndexReadyFmt = "%,d semantic vectors"
    override val dictConceptChip = "🧠 Concept"
    override val dictConceptMissingEmb = "256d vector index (dk_lexicon_da_256d.emb) not imported yet."
    override val dictConceptMissingModel = "EmbeddingGemma 2 (270M Q8_0) GGUF missing. Push via push_p8_p9_assets.ps1 or Benchmark Lab."
    override val dictImportEmbButton = "Import .emb Index"
    override val dictConceptSearchingHint = "Running on-device semantic concept search..."
    override val dictNoResultHint = "No exact dictionary match. Use on-device Hy-MT3 offline translation:"
    override val dictFallbackMtBtn = "✨ Translate with Hy-MT3"
    override val dictFallbackMtTitle = "Hy-MT3 Offline Translation"
    override val dictInflectionBannerFmt = "Inflection: %s → %s (%s)"
    override val dictCompoundTitle = "Compound Breakdown"
    override val dictAffixTitle = "Danish Affix Hints"
    override val dictInflectionTableTitle = "Inflection Matrix"
    override val dictEtymologyTitle = "Etymology"
    override val dictRelatedTitle = "Derived & Related"
    override val dictSensesTitle = "Senses & Examples"
    override val dictTranslateToZh = "✨ To ZH"
    override val dictTranslatingZh = "Translating..."
    override val dictContextMeaningTitle = "Context Meaning (Hy-MT3)"
    override val dictContextTranslateBtn = "✨ Explain in Sentence Context"
    override val dictSpeedNormal = "1.0×"
    override val dictSpeedSlow = "0.72× Slow"
    override val dictSpeakBtn = "Speak"
    override val dictOriginalClipBtn = "🎙️ Source Clip"
    override val dictEarpieceNotice = "Recording active · playing via earpiece"
    override val dictSwitchSpeakerBtn = "Speaker"
    override val dictSaveWord = "Save"
    override val dictSavedWord = "Saved"
    override val dictAddGlossaryBtn = "Glossary"
    override val dictGlossaryDialogTitle = "Add to Hy-MT3 Glossary"
    override val dictGlossaryTargetLabel = "Preferred Chinese"
    override val dictGlossaryConfirm = "Inject & Apply"
    override val dictGlossaryAddedFmt = "Added to glossary: %s → %s"
    override val dictFullEntryBtn = "Full Entry →"
    override val dictPhrasePillPrefix = "Phrase: "
    override val dictCjkSpanHint = "Adjust Chinese span:"
    override val dictOcrLookupBtn = "Photo"
    override val dictOcrLookupTitle = "Photo Word Lookup · Signs / Menus"
    override val dictOcrHint = "Tap any highlighted box on the photo or tap a word below"
    override val dictOcrLinesHeader = "Detected Lines (tap any word)"
    override val dictOcrNoText = "No readable Latin text detected"
    override val wordbookFilterDue = "Due"
    override val wordbookFilterAll = "All"
    override val wordbookFilterFromSession = "From Live"
    override val wordbookBatchGlossaryBtn = "Push All to Glossary"
    override val wordbookExportBtn = "Export"
    override val wordbookExportedFmt = "Exported %s (%s)"
    override val wordbookJumpSessionBtn = "Jump to Session Review →"
    override val wordbookEmpty = "No saved words match current filter"
    override val flashcardTapReveal = "Tap card to flip for meaning & context"
    override val flashcardAgainBtn = "Again (10m)"
    override val flashcardHardBtn = "Hard (1d)"
    override val flashcardGoodBtn = "Good (Advance)"
    override val flashcardAgainWord = "Again"
    override val flashcardHardWord = "Hard"
    override val flashcardGoodWord = "Good"
    override val dictPosSwitchPrefix = "POS"
    override val ocrSaveWordShort = "Save"
    override val ocrSavedWordShort = "Saved"
    override val dictOcrModeVlm = "✨ Accurate"
    override val dictOcrModeFast = "⚡ Fast"
    override val dictOcrVlmRunning = "Running Xiaomi-OCR-0 & lexicon snapping..."
    override val dictOcrFullSectionTitle = "Full Text & Offline Translation"
    override val dictOcrCopyTextBtn = "Copy Text"
    override val dictOcrCopiedToast = "Copied to clipboard"
    override val dictOcrTranslateZhBtn = "🌐 Translate All → 中文"
    override val dictOcrTranslateEnBtn = "English"
    override val dictOcrTranslating = "Streaming Hy-MT3 translation (vision engine unloaded)..."
    override val processTextTitle = "DKApp Instant Lookup"
    override val promptTtsRouteHeadset = "Playing via headset (live capture active)"
    override val promptTtsRouteEarpiece = "Playing via earpiece (echo-isolated)"
    override val promptTtsRouteSpeakerMuted = "Playing on speaker (live ASR muted)"
    override val promptTtsRouteSpeakerIdle = "Playing on speaker"
    override val liveFocusModeToggle = "Focus"
    override val liveSplitPaneToggle = "Workbench"
    override val liveToolTabLookup = "Lookup"
    override val liveToolTabPrompt = "Prompt"
    override val liveToolTabOcr = "OCR"
    override val historySelectSessionHint = "Select a session on the left to inspect utterances, speakers, and 7B refinement."
    override val historyEmptyDetailTitle = "No Session Selected"
    override val dictEmptyDetailHint = "Tap any entry on the left or search Danish / English / Chinese to inspect full senses here."
    override val reviewRefineLiveRecordingWarning = "Live listening is currently active. Starting 7B refinement will automatically stop the active recording session and release live engines."
}

fun stringsForLanguage(language: AppUiLanguage): DkStrings = when (language) {
    AppUiLanguage.ZH -> DkStringsZh
    AppUiLanguage.EN -> DkStringsEn
}
