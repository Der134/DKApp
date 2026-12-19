package com.dkapp.session

import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.SpokenLanguage
import com.dkapp.nlp.DanishEntity
import com.dkapp.nlp.EntityType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingAudioCatchUpProcessorTest {

    private class FakeStore(
        initialSession: SessionEntity? = null,
        initialRanges: List<PendingAudioRangeEntity> = emptyList(),
        initialUtterances: List<UtteranceEntity> = emptyList()
    ) : PendingAudioCatchUpStore {
        var session: SessionEntity? = initialSession
        val ranges = initialRanges.associateBy { it.id }.toMutableMap()
        val utterances = initialUtterances.associateBy { it.id }.toMutableMap()
        val pinnedEntities = mutableMapOf<String, List<DanishEntity>>()
        var lastCatchUpCount: Int = -1

        override suspend fun getSession(sessionId: String): SessionEntity? = session?.takeIf { it.id == sessionId }

        override suspend fun listPendingAudioRanges(sessionId: String): List<PendingAudioRangeEntity> =
            ranges.values.filter { it.sessionId == sessionId && it.processingState == ProcessingStates.PENDING_AUDIO }
                .sortedBy { it.startMs }

        override suspend fun updatePendingAudioRangeState(id: String, state: String, failureReason: String?) {
            val cur = ranges[id] ?: return
            ranges[id] = cur.copy(processingState = state, failureReason = failureReason)
        }

        override suspend fun countPendingAudioRanges(sessionId: String): Int =
            ranges.values.count { it.sessionId == sessionId && it.processingState == ProcessingStates.PENDING_AUDIO }

        override suspend fun listPendingUtterances(sessionId: String): List<UtteranceEntity> =
            utterances.values.filter {
                it.sessionId == sessionId && it.translationState == TranslationStates.PENDING
            }.sortedBy { it.seqIndex }

        override suspend fun upsertUtterance(utterance: UtteranceEntity) {
            utterances[utterance.id] = utterance
        }

        override suspend fun replacePinnedEntities(
            sessionId: String,
            utteranceId: String,
            entities: List<DanishEntity>
        ) {
            pinnedEntities[utteranceId] = entities
        }

        override suspend fun updatePendingCatchUpCount(sessionId: String, count: Int) {
            lastCatchUpCount = count
            session = session?.takeIf { it.id == sessionId }?.copy(pendingCatchUpCount = count)
        }
    }

    private fun makeSession(id: String = "s1") = SessionEntity(
        id = id,
        mode = "DAILY",
        audioSource = "MIC",
        title = "Test",
        createdAt = 1000L,
        endedAt = 20_000L,
        durationMs = 19_000L,
        audioPath = "/fake/s1.m4a",
        sourceLang = "da",
        targetLang = "zh"
    )

    private fun makeRange(
        id: String,
        startMs: Long = 0L,
        endMs: Long = 5_000L,
        seqIndex: Int = 1,
        sourceLang: String? = "da",
        targetLang: String? = "zh",
        asrEngine: String? = "PIANISSIMO_DA",
        reason: String = PendingAudioReasons.THERMAL_L3
    ) = PendingAudioRangeEntity(
        id = id,
        sessionId = "s1",
        seqIndex = seqIndex,
        startSample = startMs * 16L,
        endSample = endMs * 16L,
        startMs = startMs,
        endMs = endMs,
        sourceLang = sourceLang,
        targetLang = targetLang,
        asrEngine = asrEngine,
        reason = reason,
        processingState = ProcessingStates.PENDING_AUDIO,
        failureReason = null,
        createdAt = 1000L,
        updatedAt = 1000L
    )

    @Test
    fun `decodes THERMAL_L3 STOP_BACKLOG RECOVERY idempotently and corrects DA only`() = runBlocking {
        val store = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(
                makeRange("r_da", startMs = 0L, endMs = 4_000L, seqIndex = 1, sourceLang = "da", reason = PendingAudioReasons.THERMAL_L3),
                makeRange("r_en", startMs = 4_000L, endMs = 8_000L, seqIndex = 2, sourceLang = "en", asrEngine = "SENSEVOICE_ZH_EN", reason = PendingAudioReasons.STOP_BACKLOG),
                makeRange("r_rec", startMs = 8_000L, endMs = 12_000L, seqIndex = 3, sourceLang = "da", reason = PendingAudioReasons.RECOVERY)
            )
        )
        val correctedInputs = mutableListOf<String>()
        val entityInputs = mutableListOf<String>()
        val translatedCalls = mutableListOf<Pair<String, SpokenLanguage?>>()

        val processor = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio =
                    LoadedRangeAudio.Ready(FloatArray(16_000))
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput =
                    PendingDecodeOutput(if (sourceLang == SpokenLanguage.DA) "halv fem" else "half past four")
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String? {
                    translatedCalls += text to sourceLang
                    return "zh:$text"
                }
            }
        )

        val dummyEntity = DanishEntity(
            type = EntityType.TIME,
            rawDanish = "halv fem",
            normalizedDisplay = "4:30",
            cnyApprox = null,
            numericValue = 4.5,
            startIndex = 0,
            endIndex = 8,
            shouldPin = true
        )

        val sum1 = processor.processSession(
            sessionId = "s1",
            fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { if (it == SpokenLanguage.DA) ActiveAsrKind.PIANISSIMO_DA else ActiveAsrKind.SENSEVOICE_ZH_EN },
            currentTier = { ThermalTier.L0_NORMAL },
            shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(baseMaxItemsPerMinute = 60),
            nowMs = { 10_000L },
            delayFn = {},
            correctDanish = { correctedInputs += it; "CORR:$it" },
            extractDanishEntities = { entityInputs += it; listOf(dummyEntity) }
        )

        assertEquals(3, sum1.decodedRanges)
        assertEquals(3, sum1.translatedUtterances)
        assertEquals(0, sum1.remainingPending)
        assertFalse(sum1.pausedForThermal)
        assertEquals(0, store.lastCatchUpCount)

        // 仅 DA 区间调用纠错与实体抽取
        assertEquals(listOf("halv fem", "halv fem"), correctedInputs)
        assertEquals(listOf("CORR:halv fem", "CORR:halv fem"), entityInputs)
        assertEquals("utt_rng_r_da_0", store.utterances.keys.first { it.contains("r_da") })
        assertEquals(2, store.pinnedEntities.size)
        assertTrue(store.pinnedEntities.containsKey("utt_rng_r_da_0"))
        assertTrue(store.pinnedEntities.containsKey("utt_rng_r_rec_0"))
        assertFalse(store.pinnedEntities.containsKey("utt_rng_r_en_0"))
        assertEquals(
            listOf("CORR:halv fem" to SpokenLanguage.DA, "half past four" to SpokenLanguage.EN, "CORR:halv fem" to SpokenLanguage.DA),
            translatedCalls
        )

        // 第二次调用保持幂等：无待处理区间，不重复产出语句
        val countBefore = store.utterances.size
        val sum2 = processor.processSession(
            sessionId = "s1",
            fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL },
            shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(baseMaxItemsPerMinute = 60),
            nowMs = { 20_000L },
            delayFn = {}
        )
        assertEquals(0, sum2.decodedRanges)
        assertEquals(0, sum2.translatedUtterances)
        assertEquals(0, sum2.remainingPending)
        assertEquals(countBefore, store.utterances.size)
    }

    @Test
    fun `unknown sourceLang remains pending until user explicitly overrides it`() = runBlocking {
        val store = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(makeRange("r_unk", sourceLang = null, asrEngine = null))
        )
        var decodeCalls = 0
        val processor = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio =
                    LoadedRangeAudio.Ready(FloatArray(16_000))
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                    decodeCalls++
                    return PendingDecodeOutput("hej verden")
                }
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String = "你好世界"
            }
        )

        // 第一次无覆盖：必须保持 PENDING_AUDIO 并标记 UNKNOWN_SOURCE_LANG_REQUIRES_USER
        val sum1 = processor.processSession(
            sessionId = "s1",
            fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL },
            shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(),
            nowMs = { 0L },
            delayFn = {}
        )
        assertEquals(0, decodeCalls)
        assertEquals(1, sum1.deferredRanges)
        assertEquals(1, sum1.remainingPending)
        assertEquals(ProcessingStates.PENDING_AUDIO, store.ranges["r_unk"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.UNKNOWN_SOURCE_LANG_REASON, store.ranges["r_unk"]?.failureReason)
        assertEquals(1, store.lastCatchUpCount)

        // 用户显式指定 DA 后成功补处理
        val sum2 = processor.processSession(
            sessionId = "s1",
            fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            overrideSourceLang = SpokenLanguage.DA,
            currentTier = { ThermalTier.L0_NORMAL },
            shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(),
            nowMs = { 10_000L },
            delayFn = {}
        )
        assertEquals(1, decodeCalls)
        assertEquals(1, sum2.decodedRanges)
        assertEquals(0, sum2.remainingPending)
        assertEquals(ProcessingStates.COMMITTED, store.ranges["r_unk"]?.processingState)
        assertNull(store.ranges["r_unk"]?.failureReason)
    }

    @Test
    fun `handles PendingFinalization Unavailable blank ASR and ENGINE_SWITCH_DEFERRED`() = runBlocking {
        val store = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(
                makeRange("r_fin", startMs = 0L, endMs = 2_000L, seqIndex = 1),
                makeRange("r_miss", startMs = 2_000L, endMs = 4_000L, seqIndex = 2),
                makeRange("r_blank", startMs = 4_000L, endMs = 6_000L, seqIndex = 3),
                makeRange("r_eng", startMs = 6_000L, endMs = 8_000L, seqIndex = 4, sourceLang = "en", asrEngine = "SENSEVOICE_ZH_EN")
            )
        )
        val processor = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio = when (range.id) {
                    "r_fin" -> LoadedRangeAudio.PendingFinalization
                    "r_miss" -> LoadedRangeAudio.Unavailable("AUDIO_MISSING")
                    else -> LoadedRangeAudio.Ready(FloatArray(16_000))
                }
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = asrKind == ActiveAsrKind.PIANISSIMO_DA
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput =
                    PendingDecodeOutput("   ")
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String? = null
            }
        )

        val sum = processor.processSession(
            sessionId = "s1",
            fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL },
            shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(),
            nowMs = { 0L },
            delayFn = {}
        )
        assertEquals(0, sum.decodedRanges)
        assertEquals(2, sum.blankOrFailedRanges)
        assertEquals(2, sum.deferredRanges)
        assertEquals(2, sum.remainingPending)
        assertEquals(ProcessingStates.PENDING_AUDIO, store.ranges["r_fin"]?.processingState)
        assertEquals(ProcessingStates.BLANK_OR_FAILED, store.ranges["r_miss"]?.processingState)
        assertEquals("AUDIO_MISSING", store.ranges["r_miss"]?.failureReason)
        assertEquals(ProcessingStates.BLANK_OR_FAILED, store.ranges["r_blank"]?.processingState)
        assertEquals("BLANK_ASR", store.ranges["r_blank"]?.failureReason)
        assertEquals(ProcessingStates.PENDING_AUDIO, store.ranges["r_eng"]?.processingState)
        assertEquals(PendingAudioReasons.ENGINE_SWITCH_DEFERRED, store.ranges["r_eng"]?.failureReason)
        assertEquals(2, store.lastCatchUpCount)
    }

    @Test
    fun `mid-range L3 interruption pauses safely and rate limiter delays on L2`() = runBlocking {
        val store = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(makeRange("r_long", startMs = 0L, endMs = 30_000L))
        )
        var chunkCalls = 0
        var now = 0L
        val delays = mutableListOf<Long>()
        var tier = ThermalTier.L2_LIGHT_MODERATE

        val processor = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio =
                    LoadedRangeAudio.Ready(FloatArray(16_000 * 30))
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                    chunkCalls++
                    if (chunkCalls == 2) {
                        tier = ThermalTier.L3_SEVERE
                    }
                    return PendingDecodeOutput("chunk $chunkCalls")
                }
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String = "zh:$text"
            },
            maxChunkSamples = 16_000 * 10
        )

        val sum = processor.processSession(
            sessionId = "s1",
            fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { tier },
            shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(baseMaxItemsPerMinute = 30),
            nowMs = { now },
            delayFn = { ms ->
                delays += ms
                now += ms
            }
        )

        assertTrue(sum.pausedForThermal)
        assertEquals(2, chunkCalls)
        // L2 半速 = 15 条/分钟 -> 间隔 4_000 ms
        assertEquals(listOf(4_000L), delays)
        assertEquals(ProcessingStates.PENDING_AUDIO, store.ranges["r_long"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.PAUSED_FOR_THERMAL_REASON, store.ranges["r_long"]?.failureReason)
        // remainingPending 包含 1 个未完成区间 + 2 条已落盘待译语句 = 3
        assertEquals(3, sum.remainingPending)
        assertEquals(3, store.lastCatchUpCount)
    }
}
