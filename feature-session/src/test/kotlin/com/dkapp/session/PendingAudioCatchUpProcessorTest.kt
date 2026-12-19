package com.dkapp.session

import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.repo.PendingRangePersistResult
import com.dkapp.data.repo.SampleSpan
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.SpokenLanguage
import com.dkapp.nlp.DanishEntity
import com.dkapp.nlp.EntityType
import kotlinx.coroutines.CancellationException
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
            }.sortedWith(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs }.thenBy { it.id })

        override suspend fun getUtteranceById(id: String): UtteranceEntity? = utterances[id]

        override suspend fun upsertUtterance(utterance: UtteranceEntity) {
            utterances[utterance.id] = utterance
        }

        override suspend fun insertChildRange(range: PendingAudioRangeEntity): PendingRangePersistResult {
            if (range.id in ranges) return PendingRangePersistResult.AlreadyExistsIdentical(range.id, true)
            ranges[range.id] = range
            return PendingRangePersistResult.Inserted(range.id, true)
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
        assertEquals("utt_rng_r_da_0000", store.utterances.keys.first { it.contains("r_da") })
        assertEquals(2, store.pinnedEntities.size)
        assertTrue(store.pinnedEntities.containsKey("utt_rng_r_da_0000"))
        assertTrue(store.pinnedEntities.containsKey("utt_rng_r_rec_0000"))
        assertFalse(store.pinnedEntities.containsKey("utt_rng_r_en_0000"))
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

    @Test
    fun `explicitRangeOverrides never overwrites confirmed DA EN ZH segments`() = runBlocking {
        val store = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(
                makeRange("r_da", startMs = 0L, endMs = 2_000L, seqIndex = 1, sourceLang = "da", targetLang = "zh"),
                makeRange("r_en", startMs = 2_000L, endMs = 4_000L, seqIndex = 2, sourceLang = "en", targetLang = "zh", asrEngine = "SENSEVOICE_ZH_EN"),
                makeRange("r_zh", startMs = 4_000L, endMs = 6_000L, seqIndex = 3, sourceLang = "zh", targetLang = "da", asrEngine = "SENSEVOICE_ZH_EN"),
                makeRange("r_unk", startMs = 6_000L, endMs = 8_000L, seqIndex = 4, sourceLang = null, targetLang = null, asrEngine = null)
            )
        )
        val seen = mutableListOf<Pair<SpokenLanguage, Int>>()
        val processor = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio =
                    LoadedRangeAudio.Ready(FloatArray(16_000))
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                    seen += sourceLang to samples.size
                    return PendingDecodeOutput("ok_${sourceLang.code}")
                }
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String = "t:$text"
            }
        )

        val sum = processor.processSession(
            sessionId = "s1",
            fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { if (it == SpokenLanguage.DA) ActiveAsrKind.PIANISSIMO_DA else ActiveAsrKind.SENSEVOICE_ZH_EN },
            overrideSourceLang = SpokenLanguage.ZH, // 试图全局覆盖也不得篡改已确认 DA/EN
            explicitRangeOverrides = mapOf("r_unk" to (SpokenLanguage.EN to SpokenLanguage.ZH)),
            currentTier = { ThermalTier.L0_NORMAL },
            shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(60),
            nowMs = { 0L },
            delayFn = {}
        )
        assertEquals(4, sum.decodedRanges)
        assertEquals(listOf(SpokenLanguage.DA, SpokenLanguage.EN, SpokenLanguage.ZH, SpokenLanguage.EN), seen.map { it.first })
        assertEquals("da", store.utterances["utt_rng_r_da_0000"]?.sourceLang)
        assertEquals("en", store.utterances["utt_rng_r_en_0000"]?.sourceLang)
        assertEquals("zh", store.utterances["utt_rng_r_zh_0000"]?.sourceLang)
        assertEquals("en", store.utterances["utt_rng_r_unk_0000"]?.sourceLang)
    }

    @Test
    fun `chunk retry skips already committed utterances and rethrows CancellationException`() = runBlocking {
        val store = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(makeRange("r_big", startMs = 0L, endMs = 30_000L, seqIndex = 7))
        )
        // 预先写入用户已修订的第 0 块
        store.utterances["utt_rng_r_big_0000"] = UtteranceEntity(
            id = "utt_rng_r_big_0000", sessionId = "s1", seqIndex = 7, startMs = 0L, endMs = 10_000L,
            speakerClusterId = "A", danishRaw = "user_edited", danishCorrected = "user_edited",
            chineseTranslation = "用户修订", translationState = TranslationStates.DONE,
            avgConfidence = 1f, isLowConfidence = false, isKeywordAlerted = false, embeddingBlob = null,
            sourceLang = "da", targetLang = "zh", processingState = ProcessingStates.COMMITTED
        )
        var decodeCalls = 0
        val processor = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio =
                    LoadedRangeAudio.Ready(FloatArray(16_000 * 30))
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                    decodeCalls++
                    return PendingDecodeOutput("chunk_$decodeCalls")
                }
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String = "zh:$text"
            },
            maxChunkSamples = 16_000 * 10
        )
        val sum = processor.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(60), nowMs = { 0L }, delayFn = {}
        )
        assertEquals(2, decodeCalls) // 跳过已提交的第 0 块
        assertEquals("用户修订", store.utterances["utt_rng_r_big_0000"]?.chineseTranslation)
        // 验证按 (seqIndex, startMs, id) 排序确定性
        val ordered = store.utterances.values.sortedWith(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs }.thenBy { it.id })
        assertEquals(listOf("utt_rng_r_big_0000", "utt_rng_r_big_0001", "utt_rng_r_big_0002"), ordered.map { it.id })
        assertEquals(0, sum.remainingPending)

        // CancellationException 必须传播而不是被吞掉
        store.ranges["r_cancel"] = makeRange("r_cancel", startMs = 40_000L, endMs = 45_000L)
        val cancellingProcessor = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio =
                    LoadedRangeAudio.Ready(FloatArray(16_000))
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                    throw CancellationException("session started")
                }
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String? = null
            }
        )
        var cancelled = false
        try {
            cancellingProcessor.processSession(
                sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
                defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
                currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
                rateLimiter = CatchUpRateLimiter(60), nowMs = { 0L }, delayFn = {}
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("CancellationException 必须传播", cancelled)
    }

    @Test
    fun `splits Partial range into available and missing children without marking parent committed`() = runBlocking {
        val store = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(makeRange("r_part", startMs = 0L, endMs = 10_000L, seqIndex = 1))
        )
        val processor = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio {
                    return if (range.id == "r_part") {
                        LoadedRangeAudio.Partial(
                            available = listOf(
                                CoveredAudioSlice(0L, 4 * 16_000L, FloatArray(4 * 16_000)),
                                CoveredAudioSlice(6 * 16_000L, 10 * 16_000L, FloatArray(4 * 16_000))
                            ),
                            missing = listOf(SampleSpan(4 * 16_000L, 6 * 16_000L, PendingAudioReasons.SEGMENT_MISSING))
                        )
                    } else {
                        LoadedRangeAudio.Ready(FloatArray((range.endSample - range.startSample).toInt()))
                    }
                }
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput =
                    PendingDecodeOutput("ok")
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String = "好"
            }
        )
        val sum = processor.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(60), nowMs = { 0L }, delayFn = {}
        )
        assertEquals(1, sum.partialSplitRanges)
        assertEquals(2, sum.decodedRanges)
        assertEquals(ProcessingStates.BLANK_OR_FAILED, store.ranges["r_part"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.SPLIT_PARTIAL_REASON, store.ranges["r_part"]?.failureReason)
        assertEquals(
            ProcessingStates.BLANK_OR_FAILED,
            store.ranges.values.first { it.id.startsWith("gap_sub_r_part_") }.processingState
        )
    }

    @Test
    fun `CatchUpRequestQueue preserves concurrent A and B session requests and merges overrides`() {
        val q = CatchUpRequestQueue()
        q.enqueue("sessionA", rescan = true)
        q.enqueue("sessionB", mapOf("r1" to (SpokenLanguage.EN to SpokenLanguage.ZH)), rescan = true)
        q.enqueue("sessionA", mapOf("r2" to (SpokenLanguage.DA to null)), rescan = true)
        assertEquals(2, q.size())
        val first = q.pollNext()!!
        assertEquals("sessionA", first.sessionId)
        assertTrue("r2" in first.rangeOverrides)
        val second = q.pollNext()!!
        assertEquals("sessionB", second.sessionId)
        assertTrue("r1" in second.rangeOverrides)
        assertNull(q.pollNext())
    }

    @Test
    fun `Partial split guard prevents infinite recursion when loader returns non-shrinking slice`() = runBlocking {
        val store = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(makeRange("r_loop", startMs = 0L, endMs = 10_000L, seqIndex = 1))
        )
        var loadCalls = 0
        val processor = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio {
                    loadCalls++
                    // 故意返回与父区间等长的 Partial 切片，模拟异常重复拆分
                    return LoadedRangeAudio.Partial(
                        available = listOf(CoveredAudioSlice(range.startSample, range.endSample, FloatArray((range.endSample - range.startSample).toInt()))),
                        missing = emptyList()
                    )
                }
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput =
                    PendingDecodeOutput("never")
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String? = null
            }
        )
        val sum = processor.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(60), nowMs = { 0L }, delayFn = {}
        )
        assertEquals(1, loadCalls)
        assertEquals(0, sum.partialSplitRanges)
        assertEquals(1, sum.blankOrFailedRanges)
        assertEquals(ProcessingStates.BLANK_OR_FAILED, store.ranges["r_loop"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.PARTIAL_NO_PROGRESS_REASON, store.ranges["r_loop"]?.failureReason)
        assertEquals(1, store.ranges.size)
        assertTrue(store.utterances.isEmpty())
    }

    @Test
    fun `RECOVERY_UNVERIFIED screens pure silence without creating subtitles and holds speech with unknown lang`() = runBlocking {
        val store = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(
                makeRange("r_sil", startMs = 0L, endMs = 5_000L, seqIndex = 1, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_UNVERIFIED),
                makeRange("r_spk", startMs = 5_000L, endMs = 10_000L, seqIndex = 2, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_UNVERIFIED)
            )
        )
        var asrCalls = 0
        val processor = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio =
                    LoadedRangeAudio.Ready(FloatArray((range.endSample - range.startSample).toInt()) { if (range.id == "r_spk") 0.4f else 0f })
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun containsSpeech(samples: FloatArray): Boolean = samples.any { it != 0f }
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                    asrCalls++
                    return PendingDecodeOutput("hej verden")
                }
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String = "你好世界"
            }
        )
        val sum1 = processor.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(60), nowMs = { 0L }, delayFn = {}
        )
        assertEquals(0, asrCalls)
        assertEquals(1, sum1.blankOrFailedRanges)
        assertEquals(1, sum1.deferredRanges)
        assertEquals(ProcessingStates.BLANK_OR_FAILED, store.ranges["r_sil"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.SILENCE_NO_SPEECH_REASON, store.ranges["r_sil"]?.failureReason)
        assertEquals(ProcessingStates.PENDING_AUDIO, store.ranges["r_spk"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.UNKNOWN_SOURCE_LANG_REASON, store.ranges["r_spk"]?.failureReason)
        assertTrue(store.utterances.isEmpty())

        // 用户为有语音区间指定丹麦语后补识别成功一次
        store.ranges["r_spk"] = store.ranges["r_spk"]!!.copy(sourceLang = "da", targetLang = "zh")
        val sum2 = processor.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(60), nowMs = { 0L }, delayFn = {}
        )
        assertEquals(1, asrCalls)
        assertEquals(1, sum2.decodedRanges)
        assertEquals(0, sum2.remainingPending)
    }
}
