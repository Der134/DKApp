package com.dkapp.session

import com.dkapp.audio.AudioFileImportDecoder
import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.repo.PendingRangePersistResult
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.SpokenLanguage
import com.dkapp.nlp.DanishEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class PendingAudioCatchUpRealPipelineTest {

    private class InMemoryCatchUpStore(
        initialSession: SessionEntity,
        initialRanges: List<PendingAudioRangeEntity>
    ) : PendingAudioCatchUpStore {
        var session: SessionEntity = initialSession
        val ranges = initialRanges.associateBy { it.id }.toMutableMap()
        val utterances = mutableMapOf<String, UtteranceEntity>()

        override suspend fun getSession(sessionId: String): SessionEntity? = session.takeIf { it.id == sessionId }
        override suspend fun listPendingAudioRanges(sessionId: String): List<PendingAudioRangeEntity> =
            ranges.values.filter { it.sessionId == sessionId && it.processingState == ProcessingStates.PENDING_AUDIO }
                .sortedBy { it.startMs }
        override suspend fun getPendingAudioRangeById(id: String): PendingAudioRangeEntity? = ranges[id]
        override suspend fun listAllPendingAudioRanges(sessionId: String): List<PendingAudioRangeEntity> =
            ranges.values.filter { it.sessionId == sessionId }.sortedBy { it.startSample }
        override suspend fun listUtterances(sessionId: String): List<UtteranceEntity> =
            utterances.values.filter { it.sessionId == sessionId }
                .sortedWith(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs }.thenBy { it.id })
        override suspend fun updatePendingAudioRangeState(id: String, state: String, failureReason: String?) {
            val cur = ranges[id] ?: return
            ranges[id] = cur.copy(processingState = state, failureReason = failureReason)
        }
        override suspend fun countPendingAudioRanges(sessionId: String): Int =
            ranges.values.count { it.sessionId == sessionId && it.processingState == ProcessingStates.PENDING_AUDIO }
        override suspend fun listPendingUtterances(sessionId: String): List<UtteranceEntity> =
            utterances.values.filter { it.sessionId == sessionId && it.translationState == TranslationStates.PENDING }
        override suspend fun getUtteranceById(id: String): UtteranceEntity? = utterances[id]
        override suspend fun upsertUtterance(utterance: UtteranceEntity) { utterances[utterance.id] = utterance }
        override suspend fun insertChildRange(range: PendingAudioRangeEntity): PendingRangePersistResult {
            ranges[range.id] = range
            return PendingRangePersistResult.Inserted(range.id, true)
        }
        override suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>) {}
        override suspend fun updatePendingCatchUpCount(sessionId: String, count: Int) {
            session = session.copy(pendingCatchUpCount = count)
        }
    }

    @Test
    fun `real catch-up processor executes continuous DA to EN to ZH timeline switches without manual DAO commits`() = runBlocking {
        val timeline = LanguageTimelineRegistry()
        timeline.reset(SpokenLanguage.DA, SpokenLanguage.ZH, ActiveAsrKind.PARAKEET_110M_DA_FP32)
        timeline.recordSwitch(4_000L * 16L, SpokenLanguage.EN, SpokenLanguage.ZH, ActiveAsrKind.SENSEVOICE_ZH_EN)
        timeline.recordSwitch(8_000L * 16L, SpokenLanguage.ZH, SpokenLanguage.DA, ActiveAsrKind.XASR_ZH_EN)

        val slices = timeline.sliceRanges(
            startSample = 0L,
            endSample = 12_000L * 16L,
            fallbackSource = SpokenLanguage.DA,
            fallbackTarget = SpokenLanguage.ZH,
            fallbackAsr = ActiveAsrKind.PARAKEET_110M_DA_FP32
        )
        assertEquals(3, slices.size)

        val pendingEntities = slices.mapIndexed { idx, s ->
            PendingAudioRangeEntity(
                id = "rng_real_${idx + 1}",
                sessionId = "s_real",
                seqIndex = idx + 1,
                startSample = s.startSample,
                endSample = s.endSample,
                startMs = s.startSample / 16L,
                endMs = s.endSample / 16L,
                sourceLang = s.sourceLang.code,
                targetLang = s.targetLang.code,
                asrEngine = s.asrEngine.name,
                reason = PendingAudioReasons.STOP_BACKLOG,
                processingState = ProcessingStates.PENDING_AUDIO,
                failureReason = null,
                createdAt = 1_000L,
                updatedAt = 1_000L
            )
        }
        val store = InMemoryCatchUpStore(
            initialSession = SessionEntity(
                id = "s_real", mode = "MEETING", audioSource = "FILE", title = "Real Timeline",
                createdAt = 1_000L, endedAt = 13_000L, durationMs = 12_000L, audioPath = "/fake/s_real.wav",
                sourceLang = "da", targetLang = "zh"
            ),
            initialRanges = pendingEntities
        )
        val observedEngines = mutableListOf<Pair<ActiveAsrKind, SpokenLanguage>>()
        val processor = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio =
                    LoadedRangeAudio.Ready(FloatArray((range.endSample - range.startSample).toInt()) { 0.1f })
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                    observedEngines += asrKind to sourceLang
                    return PendingDecodeOutput(
                        when (sourceLang) {
                            SpokenLanguage.DA -> "Vi mødes ved molen."
                            SpokenLanguage.EN -> "The bus leaves at nine."
                            else -> "我们明天早上九点出发。"
                        }
                    )
                }
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String =
                    "[${sourceLang?.code}->${targetLang.code}] $text"
            }
        )

        val summary = processor.processSession(
            sessionId = "s_real",
            fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = {
                when (it) {
                    SpokenLanguage.DA -> ActiveAsrKind.PARAKEET_110M_DA_FP32
                    SpokenLanguage.EN -> ActiveAsrKind.SENSEVOICE_ZH_EN
                    else -> ActiveAsrKind.XASR_ZH_EN
                }
            },
            currentTier = { ThermalTier.L0_NORMAL },
            shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(baseMaxItemsPerMinute = 120),
            nowMs = { 5_000L },
            delayFn = {}
        )

        assertEquals(3, summary.decodedRanges)
        assertEquals(3, summary.translatedUtterances)
        assertEquals(0, summary.remainingPending)
        assertTrue(store.ranges.values.all { it.processingState == ProcessingStates.COMMITTED })
        assertEquals(
            listOf(
                ActiveAsrKind.PARAKEET_110M_DA_FP32 to SpokenLanguage.DA,
                ActiveAsrKind.SENSEVOICE_ZH_EN to SpokenLanguage.EN,
                ActiveAsrKind.XASR_ZH_EN to SpokenLanguage.ZH
            ),
            observedEngines
        )
        val utts = store.listUtterances("s_real")
        assertEquals(listOf("da", "en", "zh"), utts.map { it.sourceLang })
        assertEquals(listOf("zh", "zh", "da"), utts.map { it.targetLang })
    }

    @Test
    fun `8s slow-replay window bounds and supported speeds are exact`() {
        val sampleRate = 16_000
        val twelveSeconds = FloatArray(12 * sampleRate) { idx ->
            (0.25 * sin(2.0 * Math.PI * 440.0 * idx / sampleRate)).toFloat()
        }
        val sliceEnd = AudioFileImportDecoder.sliceSlowReplayWindow(twelveSeconds, anchorMs = 12_000L, windowMs = 8_000L)
        assertEquals(8 * sampleRate, sliceEnd.size)
        val rmsEnd = kotlin.math.sqrt(sliceEnd.map { it.toDouble() * it.toDouble() }.average())
        assertTrue("8s replay slice must be non-silent", rmsEnd > 0.05)

        val sliceShort = AudioFileImportDecoder.sliceSlowReplayWindow(
            FloatArray(3 * sampleRate) { 0.1f },
            anchorMs = 3_000L,
            windowMs = 8_000L
        )
        assertEquals(3 * sampleRate, sliceShort.size)

        val sliceEarly = AudioFileImportDecoder.sliceSlowReplayWindow(twelveSeconds, anchorMs = 2_000L, windowMs = 8_000L)
        assertEquals(8 * sampleRate, sliceEarly.size)

        val supportedSpeeds = listOf(0.65f, 0.78f, 1.0f)
        for (spd in supportedSpeeds) {
            val st = SlowReplayState(speed = spd)
            assertEquals(spd, st.speed, 0.0001f)
            assertEquals(spd, spd.coerceIn(0.65f, 1.25f), 0.0001f)
        }
    }
}
