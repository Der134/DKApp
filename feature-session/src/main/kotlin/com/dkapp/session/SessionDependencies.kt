package com.dkapp.session

import android.net.Uri
import com.dkapp.asr.CamppSpeakerEngine
import com.dkapp.asr.GtcrnDenoiserEngine
import com.dkapp.asr.Parakeet110mFp32AsrEngine
import com.dkapp.asr.PianissimoAsrEngine
import com.dkapp.asr.PiperTtsEngine
import com.dkapp.asr.SenseVoiceAsrEngine
import com.dkapp.asr.SileroVadEngine
import com.dkapp.asr.XAsrStreamingEngine
import com.dkapp.audio.AudioRoutePlaybackManager
import com.dkapp.data.device.DeviceProfile
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.ocr.OfflineOcrExtraction
import com.dkapp.data.prefs.AppPreferences
import com.dkapp.data.repo.SessionRepository
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.HyMt3Engine

interface DailySessionDependenciesProvider {
    val dailySessionCoordinator: DailySessionCoordinator
    val appPreferences: AppPreferences
    val isMicCaptureDisabled: Boolean
        get() = false
}

data class SessionEngineDependencies(
    val registry: ModelRegistry,
    val preferences: AppPreferences,
    val repository: SessionRepository,
    val vadEngine: SileroVadEngine,
    val asrEngine: PianissimoAsrEngine,
    val xAsrEngine: XAsrStreamingEngine,
    val senseVoiceEngine: SenseVoiceAsrEngine,
    val camppEngine: CamppSpeakerEngine,
    val mtEngine: HyMt3Engine,
    val piperEngine: PiperTtsEngine,
    val gtcrnEngine: GtcrnDenoiserEngine,
    val playbackManager: AudioRoutePlaybackManager,
    val deviceProfile: DeviceProfile? = null,
    val onReleaseAuxiliaryEngines: suspend () -> Unit = {},
    val onReleaseOcrEngine: suspend () -> Unit = {},
    val onRecognizeGlossaryImage: (suspend (Uri) -> OfflineOcrExtraction)? = null,
    val onSessionStoppedForIndexing: (String) -> Unit = {},
    val engineArbiter: EngineExclusiveArbiter = EngineExclusiveArbiter(),
    val onActiveSessionChanged: (String?) -> Unit = {},
    val parakeet110mEngine: Parakeet110mFp32AsrEngine = Parakeet110mFp32AsrEngine(),
    val isMicCaptureDisabled: Boolean = false
)
