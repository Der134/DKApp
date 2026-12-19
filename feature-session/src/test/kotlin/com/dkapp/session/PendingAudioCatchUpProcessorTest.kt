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
import org.junit.Assert.assertNotNull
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
                    LoadedRangeAudio.Ready(FloatArray((range.endSample - range.startSample).toInt()))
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
        val loadedStarts = mutableListOf<Long>()
        val processor = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio {
                    loadedStarts += range.startSample
                    return LoadedRangeAudio.Ready(FloatArray((range.endSample - range.startSample).toInt()))
                }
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
        assertFalse("已提交的第 0 块不得重新加载音频", 0L in loadedStarts)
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

    @Test
    fun `T01 bounded window loading handles short exact multi tail boundary-speech and boundary-gap`() = runBlocking {
        // 1. 短于一块(5s)、恰好一块(15s)、多块(45s)、短尾块(37s = 15+15+7)
        val chunkSamples = 16_000 * 15
        val store = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(
                makeRange("r_5s", 0L, 5_000L, seqIndex = 1),
                makeRange("r_15s", 10_000L, 25_000L, seqIndex = 2),
                makeRange("r_45s", 30_000L, 75_000L, seqIndex = 3),
                makeRange("r_37s", 80_000L, 117_000L, seqIndex = 4)
            )
        )
        val reqByRange = mutableMapOf<String, MutableList<Pair<Long, Long>>>()
        var maxReq = 0L
        val processor = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio {
                    val len = range.endSample - range.startSample
                    maxReq = maxOf(maxReq, len)
                    reqByRange.getOrPut(range.id) { mutableListOf() }.add(range.startSample to range.endSample)
                    return LoadedRangeAudio.Ready(FloatArray(len.toInt()) { i -> ((range.startSample + i) % 1000L) / 1000f })
                }
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput =
                    PendingDecodeOutput("len_${samples.size}")
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String = "zh:$text"
            },
            maxChunkSamples = chunkSamples
        )
        val sum = processor.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 0L }, delayFn = {}
        )
        assertEquals(4, sum.decodedRanges)
        assertEquals(0, sum.remainingPending)
        assertEquals(chunkSamples.toLong(), maxReq)
        assertEquals(1, reqByRange["r_5s"]!!.size)
        assertEquals(1, reqByRange["r_15s"]!!.size)
        assertEquals(3, reqByRange["r_45s"]!!.size)
        assertEquals(listOf(15 * 16_000L, 15 * 16_000L, 7 * 16_000L), reqByRange["r_37s"]!!.map { it.second - it.first })

        // 2. 跨块边界有效语音零丢失、零重叠 + 跨块边界真实缺口拆分不拼接且重启幂等
        val store2 = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(
                makeRange("r_cross_spk", 0L, 30_000L, seqIndex = 10),
                makeRange("r_cross_gap", 40_000L, 70_000L, seqIndex = 11)
            )
        )
        val capturedSamples = mutableListOf<Float>()
        val p2 = PendingAudioCatchUpProcessor(
            store = store2,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio {
                    val len = (range.endSample - range.startSample).toInt()
                    if (range.id == "r_cross_gap") {
                        val gapStart = 52_000L * 16L
                        val gapEnd = 58_000L * 16L
                        val gs = maxOf(range.startSample, gapStart)
                        val ge = minOf(range.endSample, gapEnd)
                        if (ge > gs) {
                            val avail = mutableListOf<CoveredAudioSlice>()
                            if (gs > range.startSample) avail += CoveredAudioSlice(range.startSample, gs, FloatArray((gs - range.startSample).toInt()))
                            if (ge < range.endSample) avail += CoveredAudioSlice(ge, range.endSample, FloatArray((range.endSample - ge).toInt()))
                            return LoadedRangeAudio.Partial(avail, listOf(SampleSpan(gs, ge, PendingAudioReasons.ENCODE_QUEUE_DROP)))
                        }
                    }
                    return LoadedRangeAudio.Ready(FloatArray(len) { idx -> (range.startSample + idx).toFloat() })
                }
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                    if (samples.firstOrNull() != 0f || samples.size == chunkSamples) {
                        capturedSamples.addAll(samples.toList())
                    }
                    return PendingDecodeOutput("ok")
                }
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String = "好"
            },
            maxChunkSamples = chunkSamples
        )
        val s2 = p2.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 0L }, delayFn = {}
        )
        // 验证 r_cross_spk 跨 15s 边界 [15s - 800, 15s + 800) 连续无重无漏
        val bStart = 15 * 16_000 - 800
        for (i in bStart until (15 * 16_000 + 800)) {
            assertEquals(i.toFloat(), capturedSamples[i], 0f)
        }
        assertEquals(ProcessingStates.BLANK_OR_FAILED, store2.ranges["r_cross_gap"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.SPLIT_PARTIAL_REASON, store2.ranges["r_cross_gap"]?.failureReason)
        assertTrue(s2.partialSplitRanges >= 1)
        assertEquals(2, store2.ranges.values.count { it.id.startsWith("gap_sub_r_cross_gap_") })
        // 重启幂等：重新执行不重复生成子区间或字幕
        val uttCountBefore = store2.utterances.size
        val rangeCountBefore = store2.ranges.size
        p2.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 10_000L }, delayFn = {}
        )
        assertEquals(uttCountBefore, store2.utterances.size)
        assertEquals(rangeCountBefore, store2.ranges.size)
    }

    @Test
    fun `T01 logical 15 30 60 120 minute bounded reads never hold full PCM or exceed chunk window`() = runBlocking {
        // 逻辑长度测试（复用单个 15s FloatArray 模拟，不分配 460MB 大数组；不代表真机内存或 120 分钟实测）
        val chunkSamples = 16_000 * 15
        val reusable = FloatArray(chunkSamples) { 0.1f }
        for (minutes in listOf(15, 30, 60, 120)) {
            val totalSec = minutes * 60L
            val store = FakeStore(
                initialSession = makeSession(),
                initialRanges = listOf(makeRange("r_${minutes}m", 0L, totalSec * 1_000L, seqIndex = 1))
            )
            var maxReqSamples = 0L
            var totalCoveredSamples = 0L
            var loadCalls = 0
            val activeChunks = java.util.concurrent.atomic.AtomicInteger(0)
            var maxConcurrentChunks = 0

            val processor = PendingAudioCatchUpProcessor(
                store = store,
                loader = object : PendingAudioLoader {
                    override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio {
                        val cur = activeChunks.incrementAndGet()
                        maxConcurrentChunks = maxOf(maxConcurrentChunks, cur)
                        val len = range.endSample - range.startSample
                        maxReqSamples = maxOf(maxReqSamples, len)
                        totalCoveredSamples += len
                        loadCalls++
                        activeChunks.decrementAndGet()
                        return LoadedRangeAudio.Ready(if (len.toInt() == reusable.size) reusable else FloatArray(len.toInt()))
                    }
                },
                decoder = object : PendingAudioDecoder {
                    override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                    override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput =
                        PendingDecodeOutput("m")
                },
                translator = object : PendingTextTranslator {
                    override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String = "译"
                },
                maxChunkSamples = chunkSamples
            )
            val sum = processor.processSession(
                sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
                defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
                currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
                rateLimiter = CatchUpRateLimiter(100_000), nowMs = { 0L }, delayFn = {}
            )
            val expectedChunks = (totalSec / 15L).toInt()
            assertEquals("minutes=$minutes", expectedChunks, loadCalls)
            assertEquals("minutes=$minutes", chunkSamples.toLong(), maxReqSamples)
            assertEquals("minutes=$minutes", 1, maxConcurrentChunks)
            assertEquals("minutes=$minutes", totalSec * 16_000L, totalCoveredSamples)
            assertEquals("minutes=$minutes", 1, sum.decodedRanges)
            assertEquals("minutes=$minutes", 0, sum.remainingPending)
        }
    }

    @Test
    fun `T01 unknown-lang 60m VAD screening is bounded and short-circuits on first speech chunk`() = runBlocking {
        val chunkSamples = 16_000 * 15
        val reusable = FloatArray(chunkSamples) { 0f }

        // A: 60 分钟全静音 -> 240 个有界窗口筛查后标记 SILENCE_NO_SPEECH
        val storeSil = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(
                makeRange("r_60_sil", 0L, 3_600_000L, seqIndex = 1, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_UNVERIFIED)
            )
        )
        var silLoads = 0
        var silMaxReq = 0L
        val pSil = PendingAudioCatchUpProcessor(
            store = storeSil,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio {
                    silLoads++
                    silMaxReq = maxOf(silMaxReq, range.endSample - range.startSample)
                    return LoadedRangeAudio.Ready(reusable)
                }
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun containsSpeech(samples: FloatArray): Boolean = false
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput =
                    error("should not run ASR on silence")
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String? = null
            },
            maxChunkSamples = chunkSamples
        )
        pSil.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 0L }, delayFn = {}
        )
        assertEquals(240, silLoads)
        assertEquals(chunkSamples.toLong(), silMaxReq)
        assertEquals(ProcessingStates.BLANK_OR_FAILED, storeSil.ranges["r_60_sil"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.SILENCE_NO_SPEECH_REASON, storeSil.ranges["r_60_sil"]?.failureReason)

        // B: 第 100 块（0-indexed）出现语音 -> 读取 101 块后立即短路，不再读取后续 139 块
        val storeSpk = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(
                makeRange("r_60_spk", 0L, 3_600_000L, seqIndex = 1, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_UNVERIFIED)
            )
        )
        var spkLoads = 0
        val pSpk = PendingAudioCatchUpProcessor(
            store = storeSpk,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio {
                    spkLoads++
                    return LoadedRangeAudio.Ready(reusable)
                }
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun containsSpeech(samples: FloatArray): Boolean = spkLoads == 101
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput =
                    error("unknown lang must not run ASR")
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String? = null
            },
            maxChunkSamples = chunkSamples
        )
        pSpk.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 0L }, delayFn = {}
        )
        assertEquals(101, spkLoads)
        assertEquals(ProcessingStates.PENDING_AUDIO, storeSpk.ranges["r_60_spk"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.UNKNOWN_SOURCE_LANG_REASON, storeSpk.ranges["r_60_spk"]?.failureReason)
    }

    private fun loadRealDaSlice(startSample: Long, endSample: Long): FloatArray {
        val candidates = listOf(
            java.io.File("../feature-benchmark/src/main/assets/benchmark/sample_da_speech.wav"),
            java.io.File("feature-benchmark/src/main/assets/benchmark/sample_da_speech.wav")
        )
        val wav = candidates.firstOrNull { it.exists() }
            ?: error("sample_da_speech.wav not found from user.dir=${System.getProperty("user.dir")}")
        assertEquals(171_556L, wav.length())
        val sliced = com.dkapp.audio.WavAudioLoader.decodeFileSampleWindowTo16kMono(wav, startSample, endSample)
        assertTrue(sliced.isComplete)
        assertEquals((endSample - startSample).toInt(), sliced.samples.size)
        assertTrue(sliced.samples.any { it != 0f })
        return sliced.samples
    }

    @Test
    fun `T03 ShortIntervalContextPlanner enforces allowlist without unaligned auto-commit and short ranges stay traceable`() = runBlocking {
        // 1. U02 更新：旧预期错误地假设在目标区间两侧存在未归属空白音频（[2000,2050) / [2180,2250)）时仍可扩展到相邻边界；
        //    新契约要求严格正白名单，无直接邻接可靠同语向覆盖时不得扩窗。
        val daUtt = UtteranceEntity(
            id = "u_da", sessionId = "s1", seqIndex = 1, startMs = 0L, endMs = 2_000L,
            speakerClusterId = "A", danishRaw = "ja", danishCorrected = "ja", chineseTranslation = "是",
            translationState = TranslationStates.DONE, avgConfidence = 0.9f, isLowConfidence = false,
            isKeywordAlerted = false, embeddingBlob = null, sourceLang = "da", processingState = ProcessingStates.COMMITTED
        )
        val enUtt = daUtt.copy(id = "u_en", seqIndex = 2, startMs = 2_250L, endMs = 4_000L, sourceLang = "en")
        val lossGap = PendingAudioRangeEntity(
            id = "g1", sessionId = "s1", seqIndex = 3, startSample = 1_900L * 16L, endSample = 2_000L * 16L,
            startMs = 1_900L, endMs = 2_000L, sourceLang = null, targetLang = null, asrEngine = null,
            reason = PendingAudioReasons.ENCODE_QUEUE_DROP, processingState = ProcessingStates.BLANK_OR_FAILED,
            failureReason = "RECORDING_GAP_DETECTED", createdAt = 0L, updatedAt = 0L
        )
        val win = ShortIntervalContextPlanner.computeSafeWindow(
            targetStart = 2_050L * 16L,
            targetEnd = 2_180L * 16L,
            confirmedSourceLang = SpokenLanguage.DA,
            utterances = listOf(daUtt, enUtt),
            allRanges = listOf(lossGap)
        )
        assertEquals(2_050L * 16L, win.startSample)
        assertEquals(2_180L * 16L, win.endSample)
        assertFalse(win.expanded)

        // 2. 四种短区间结果：纯静音、超短不可 VAD(<512)、短促有效语音(未知->指定DA)、邻接短区间仅按原区间独立识别且不按同文误删
        val rTiny = makeRange("r_tiny", 0L, 10L, seqIndex = 1, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED)
            .copy(startSample = 0L, endSample = 160L, failureReason = PendingAudioCatchUpProcessor.RECOVERY_SHORT_NEEDS_VAD_SCREEN_REASON)
        val rSil = makeRange("r_sh_sil", 1_000L, 1_120L, seqIndex = 2, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED)
            .copy(failureReason = PendingAudioCatchUpProcessor.RECOVERY_SHORT_NEEDS_VAD_SCREEN_REASON)
        val rSpk = makeRange("r_sh_spk", 2_000L, 2_150L, seqIndex = 3, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED)
            .copy(failureReason = PendingAudioCatchUpProcessor.RECOVERY_SHORT_NEEDS_VAD_SCREEN_REASON)
        val rAdj = makeRange("r_sh_dup", 3_000L, 3_150L, seqIndex = 4, sourceLang = "da", targetLang = "zh", asrEngine = "PIANISSIMO_DA", reason = PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED)
            .copy(failureReason = PendingAudioCatchUpProcessor.RECOVERY_SHORT_NEEDS_VAD_SCREEN_REASON)
        val adjUtt = daUtt.copy(id = "u_adj", seqIndex = 4, startMs = 2_800L, endMs = 3_000L, danishRaw = "ja", danishCorrected = "ja")

        val store = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(rTiny, rSil, rSpk, rAdj),
            initialUtterances = listOf(adjUtt)
        )
        var asrCalls = 0
        val decodedSizes = mutableListOf<Int>()
        val proc = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio =
                    LoadedRangeAudio.Ready(FloatArray((range.endSample - range.startSample).toInt()) { if (range.id == "r_sh_sil") 0f else 0.5f })
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun containsSpeech(samples: FloatArray): Boolean? = when {
                    samples.size < PendingAudioCatchUpProcessor.MIN_VAD_FRAME_SAMPLES -> null
                    samples.all { it == 0f } -> false
                    else -> true
                }
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                    asrCalls++
                    decodedSizes += samples.size
                    return PendingDecodeOutput(if (samples.size > 2_400) "ja" else "nej")
                }
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String = "zh:$text"
            }
        )
        proc.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 0L }, delayFn = {}
        )
        // U01-A 更新：旧预期将未知语向 <512 样本区间直接转为 BLANK_OR_FAILED/SHORT_TOO_SHORT_FOR_STANDALONE_ASR；
        // 新契约保持 PENDING_AUDIO + VAD_INSUFFICIENT_CONDITION:BELOW_FRAME_SIZE 以保留人工指定入口，仅人工指定语向后方可终止为不可独立识别。
        assertEquals(ProcessingStates.PENDING_AUDIO, store.ranges["r_tiny"]?.processingState)
        assertEquals("VAD_INSUFFICIENT_CONDITION:BELOW_FRAME_SIZE", store.ranges["r_tiny"]?.failureReason)
        assertNull(store.ranges["r_tiny"]?.sourceLang)
        assertEquals(0L, store.ranges["r_tiny"]?.startSample)
        assertEquals(160L, store.ranges["r_tiny"]?.endSample)
        assertEquals(PendingAudioCatchUpProcessor.SILENCE_NO_SPEECH_REASON, store.ranges["r_sh_sil"]?.failureReason)
        assertEquals(PendingAudioCatchUpProcessor.UNKNOWN_SOURCE_LANG_REASON, store.ranges["r_sh_spk"]?.failureReason)
        assertEquals(ProcessingStates.PENDING_AUDIO, store.ranges["r_sh_spk"]?.processingState)
        // U02 更新：旧预期错误地通过扩窗+同文去重丢弃 r_sh_dup；现仅解码原始 2,400 样本并提交原目标时间范围
        assertEquals(ProcessingStates.COMMITTED, store.ranges["r_sh_dup"]?.processingState)
        assertEquals(listOf(2_400), decodedSizes)
        assertEquals(2, store.utterances.size)
        assertEquals("ja", store.utterances["u_adj"]?.danishRaw)
        assertEquals("nej", store.utterances["utt_rng_r_sh_dup_0000"]?.danishRaw)
        assertEquals(3_000L, store.utterances["utt_rng_r_sh_dup_0000"]?.startMs)
        assertEquals(3_150L, store.utterances["utt_rng_r_sh_dup_0000"]?.endMs)
        assertEquals(1, asrCalls)

        // 用户为 r_tiny 与 r_sh_spk 指定 DA 后：r_tiny 不强行调用 ASR 并以 SHORT_TOO_SHORT_FOR_STANDALONE_ASR 结束；r_sh_spk 补识别产出新字幕
        store.ranges["r_tiny"] = store.ranges["r_tiny"]!!.copy(sourceLang = "da", targetLang = "zh", failureReason = null)
        store.ranges["r_sh_spk"] = store.ranges["r_sh_spk"]!!.copy(sourceLang = "da", targetLang = "zh", failureReason = null)
        proc.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 10_000L }, delayFn = {}
        )
        assertEquals(ProcessingStates.BLANK_OR_FAILED, store.ranges["r_tiny"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.SHORT_TOO_SHORT_FOR_STANDALONE_ASR_REASON, store.ranges["r_tiny"]?.failureReason)
        assertEquals("da", store.ranges["r_tiny"]?.sourceLang)
        assertEquals(2, asrCalls)
        assertNull(store.utterances["utt_rng_r_tiny_0000"])
        assertEquals(ProcessingStates.COMMITTED, store.ranges["r_sh_spk"]?.processingState)
        assertTrue(store.utterances.values.any { it.id == "utt_rng_r_sh_spk_0000" && it.startMs == 2_000L && it.endMs == 2_150L })
    }

    @Test
    fun `U01 ShortVadScreeningPolicy distinguishes below-frame min-speech short-window elevated-threshold silence and speech on real WAV slices`() {
        // 真实只读音频切片来自 feature-benchmark/src/main/assets/benchmark/sample_da_speech.wav（171,556 B / 85,756 帧）
        // 仅验证纯策略分类分支；hasSegments 为确定性模拟返回，不代表 Android sherpa-onnx 真实 Silero 模型准确率。
        val s160 = loadRealDaSlice(1_440L, 1_600L)
        val s511 = loadRealDaSlice(1_440L, 1_951L)
        val s512 = loadRealDaSlice(1_440L, 1_952L)
        val s513 = loadRealDaSlice(1_440L, 1_953L)
        val s80ms = loadRealDaSlice(1_440L, 2_720L)
        val s120ms = loadRealDaSlice(1_440L, 3_360L)
        val s150ms = loadRealDaSlice(1_440L, 3_840L)
        val s160ms = loadRealDaSlice(1_440L, 4_000L)
        val s199ms = loadRealDaSlice(1_440L, 4_624L)
        val s200ms = loadRealDaSlice(1_440L, 4_640L)
        val s201ms = loadRealDaSlice(1_440L, 4_656L)
        val sQuietTail150ms = loadRealDaSlice(83_356L, 85_756L)
        val s1000ms = loadRealDaSlice(1_440L, 17_440L)

        // < 512 样本
        assertEquals(
            SpeechScreenResult.InsufficientCondition(ShortVadScreeningPolicy.REASON_BELOW_FRAME_SIZE),
            ShortVadScreeningPolicy.classifyVadSegments(s160, hasSegments = true)
        )
        assertEquals(
            SpeechScreenResult.InsufficientCondition(ShortVadScreeningPolicy.REASON_BELOW_FRAME_SIZE),
            ShortVadScreeningPolicy.classifyVadSegments(s511, hasSegments = false)
        )
        // 512 附近与 80/120/150 ms (< minSpeechFullFrameSamples = 2,560)
        for (sl in listOf(s512, s513, s80ms, s120ms, s150ms, sQuietTail150ms)) {
            assertEquals(
                SpeechScreenResult.InsufficientCondition(ShortVadScreeningPolicy.REASON_BELOW_MIN_SPEECH_DURATION),
                ShortVadScreeningPolicy.classifyVadSegments(sl, hasSegments = false)
            )
        }
        // 160/199/200/201 ms (< minReliableSilenceSamples = 13,824 = 864 ms)
        for (sl in listOf(s160ms, s199ms, s200ms, s201ms)) {
            assertEquals(
                SpeechScreenResult.InsufficientCondition(ShortVadScreeningPolicy.REASON_SHORT_WINDOW_INCONCLUSIVE),
                ShortVadScreeningPolicy.classifyVadSegments(sl, hasSegments = false)
            )
        }
        // 199 ms 若检测到语音则仍有效识别为 SpeechDetected
        assertEquals(
            SpeechScreenResult.SpeechDetected,
            ShortVadScreeningPolicy.classifyVadSegments(s199ms, hasSegments = true)
        )
        // 1,000 ms（>= 864 ms）：默认阈值空结果可确认静音；室外高阈值 0.58f 仍判定条件不足
        assertEquals(
            SpeechScreenResult.ConfirmedSilence,
            ShortVadScreeningPolicy.classifyVadSegments(s1000ms, hasSegments = false, activeThreshold = 0.35f)
        )
        assertEquals(
            SpeechScreenResult.InsufficientCondition(ShortVadScreeningPolicy.REASON_ELEVATED_THRESHOLD),
            ShortVadScreeningPolicy.classifyVadSegments(s1000ms, hasSegments = false, activeThreshold = 0.58f)
        )
        assertEquals(
            SpeechScreenResult.SpeechDetected,
            ShortVadScreeningPolicy.classifyVadSegments(s1000ms, hasSegments = true, activeThreshold = 0.58f)
        )
        // 合成数字全零静音：>= 512 可确认静音，< 512 仍因帧长不足保持 InsufficientCondition
        assertEquals(
            SpeechScreenResult.ConfirmedSilence,
            ShortVadScreeningPolicy.classifyVadSegments(FloatArray(1_920) { 0f }, hasSegments = false)
        )
        assertEquals(
            SpeechScreenResult.ConfirmedSilence,
            ShortVadScreeningPolicy.classifyVadSegments(FloatArray(16_000) { 0f }, hasSegments = false)
        )
        assertEquals(
            SpeechScreenResult.InsufficientCondition(ShortVadScreeningPolicy.REASON_BELOW_FRAME_SIZE),
            ShortVadScreeningPolicy.classifyVadSegments(FloatArray(160) { 0f }, hasSegments = false)
        )
    }

    @Test
    fun `U01 short real-speech range with empty VAD stays PENDING_AUDIO until user assigns lang and never misclassifies as silence`() = runBlocking {
        // 输入音频为 sample_da_speech.wav 只读真实切片；VAD hasSegments=false 与 ASR 输出为确定性模拟分支
        val slice160 = loadRealDaSlice(1_440L, 1_600L)
        val slice511 = loadRealDaSlice(1_440L, 1_951L)
        val slice120 = loadRealDaSlice(1_440L, 3_360L)
        val slice199 = loadRealDaSlice(1_440L, 4_624L)
        val slice200 = loadRealDaSlice(1_440L, 4_640L)

        // 小于 1 ms 取整残差分类保持既有 SUB_MS_ROUNDING 行为不变
        assertEquals(
            com.dkapp.data.repo.RecordingSegmentAuditor.UnreconciledSpanKind.SUB_MS_ROUNDING,
            com.dkapp.data.repo.RecordingSegmentAuditor.classifyUnreconciledSpan(SampleSpan(0L, 8L, ""))
        )

        val r160 = makeRange("r_160", 0L, 10L, seqIndex = 1, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED)
            .copy(startSample = 0L, endSample = 160L, failureReason = PendingAudioCatchUpProcessor.RECOVERY_SHORT_NEEDS_VAD_SCREEN_REASON)
        val r511 = makeRange("r_511", 500L, 532L, seqIndex = 2, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED)
            .copy(startSample = 8_000L, endSample = 8_511L, failureReason = PendingAudioCatchUpProcessor.RECOVERY_SHORT_NEEDS_VAD_SCREEN_REASON)
        val r120 = makeRange("r_120", 1_000L, 1_120L, seqIndex = 3, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED)
            .copy(failureReason = PendingAudioCatchUpProcessor.RECOVERY_SHORT_NEEDS_VAD_SCREEN_REASON)
        val r199 = makeRange("r_199", 2_000L, 2_199L, seqIndex = 4, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED)
            .copy(failureReason = PendingAudioCatchUpProcessor.RECOVERY_SHORT_NEEDS_VAD_SCREEN_REASON)
        val r200 = makeRange("r_200", 3_000L, 3_200L, seqIndex = 5, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_UNVERIFIED)
            .copy(failureReason = PendingAudioCatchUpProcessor.RECOVERY_NEEDS_VAD_SCREEN_REASON)

        val uKeep = UtteranceEntity(
            id = "u_keep", sessionId = "s1", seqIndex = 6, startMs = 5_000L, endMs = 6_000L,
            speakerClusterId = "A", danishRaw = "raw en", danishCorrected = "Edited EN",
            chineseTranslation = "已修订英文", translationState = TranslationStates.DONE,
            avgConfidence = 0.9f, isLowConfidence = false, isKeywordAlerted = false,
            embeddingBlob = null, sourceLang = "en", targetLang = "zh", processingState = ProcessingStates.COMMITTED
        )

        val audioMap = mapOf(
            "r_160" to slice160,
            "r_511" to slice511,
            "r_120" to slice120,
            "r_199" to slice199,
            "r_200" to slice200
        )
        val store = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(r160, r511, r120, r199, r200),
            initialUtterances = listOf(uKeep)
        )
        var loads = 0
        var screens = 0
        var asrCalls = 0
        val decodedSizes = mutableListOf<Int>()
        val proc = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio {
                    loads++
                    return LoadedRangeAudio.Ready(audioMap.getValue(range.id))
                }
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun screenSpeech(samples: FloatArray): SpeechScreenResult {
                    screens++
                    return ShortVadScreeningPolicy.classifyVadSegments(samples, hasSegments = false)
                }
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                    asrCalls++
                    decodedSizes += samples.size
                    return if (samples.size == slice120.size) PendingDecodeOutput("ja") else PendingDecodeOutput("")
                }
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String = "是"
            }
        )

        // Pass 1：未知语向短窗（含 160 / 511 < 512）VAD 返空 -> 统一停泊 PENDING_AUDIO 与明确条件不足原因，绝不误标 SILENCE_NO_SPEECH
        val sum1 = proc.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 0L }, delayFn = {}
        )
        assertEquals(0, asrCalls)
        assertEquals(5, loads)
        assertEquals(5, screens)
        assertEquals(0, sum1.blankOrFailedRanges)
        assertEquals(5, sum1.deferredRanges)
        assertEquals(5, sum1.remainingPending)
        assertEquals(ProcessingStates.PENDING_AUDIO, store.ranges["r_160"]?.processingState)
        assertEquals("VAD_INSUFFICIENT_CONDITION:BELOW_FRAME_SIZE", store.ranges["r_160"]?.failureReason)
        assertNull(store.ranges["r_160"]?.sourceLang)
        assertEquals(0L, store.ranges["r_160"]?.startSample)
        assertEquals(160L, store.ranges["r_160"]?.endSample)
        assertEquals(0L, store.ranges["r_160"]?.startMs)
        assertEquals(10L, store.ranges["r_160"]?.endMs)
        assertEquals(ProcessingStates.PENDING_AUDIO, store.ranges["r_511"]?.processingState)
        assertEquals("VAD_INSUFFICIENT_CONDITION:BELOW_FRAME_SIZE", store.ranges["r_511"]?.failureReason)
        assertNull(store.ranges["r_511"]?.sourceLang)
        assertEquals(8_000L, store.ranges["r_511"]?.startSample)
        assertEquals(8_511L, store.ranges["r_511"]?.endSample)
        assertEquals(500L, store.ranges["r_511"]?.startMs)
        assertEquals(532L, store.ranges["r_511"]?.endMs)
        assertEquals(ProcessingStates.PENDING_AUDIO, store.ranges["r_120"]?.processingState)
        assertEquals("VAD_INSUFFICIENT_CONDITION:BELOW_MIN_SPEECH_DURATION", store.ranges["r_120"]?.failureReason)
        assertNull(store.ranges["r_120"]?.sourceLang)
        assertEquals(ProcessingStates.PENDING_AUDIO, store.ranges["r_199"]?.processingState)
        assertEquals("VAD_INSUFFICIENT_CONDITION:SHORT_WINDOW_INCONCLUSIVE", store.ranges["r_199"]?.failureReason)
        assertEquals(ProcessingStates.PENDING_AUDIO, store.ranges["r_200"]?.processingState)
        assertEquals("VAD_INSUFFICIENT_CONDITION:SHORT_WINDOW_INCONCLUSIVE", store.ranges["r_200"]?.failureReason)
        assertEquals("/fake/s1.m4a", store.session?.audioPath)
        assertEquals(1, store.utterances.size)
        // 验证与 DkAppDao.listPendingBySession + SessionReviewScreen.kt:526/581 一致的未知语向发现过滤条件
        val discoverableIds = store.listPendingAudioRanges("s1")
            .filter { SpokenLanguage.fromCodeOrNull(it.sourceLang) == null }
            .map { it.id }
            .toSet()
        assertEquals(setOf("r_160", "r_511", "r_120", "r_199", "r_200"), discoverableIds)

        // Pass 2：无人工操作重复恢复 -> 不重复加载音频或重复筛查，无无限重试
        val sum2 = proc.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 5_000L }, delayFn = {}
        )
        assertEquals(5, loads)
        assertEquals(5, screens)
        assertEquals(0, asrCalls)
        assertEquals(5, sum2.remainingPending)
        assertEquals(1, store.utterances.size)

        // Pass 3：人工为 160 / 511 / 120ms / 199ms 指定 DA（模拟 assignLanguageIfUnknown 清空 failureReason）；200ms 仍未知
        for (id in listOf("r_160", "r_511", "r_120", "r_199")) {
            store.ranges[id] = store.ranges[id]!!.copy(sourceLang = "da", targetLang = "zh", failureReason = null)
        }
        val sum3 = proc.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 10_000L }, delayFn = {}
        )
        assertEquals(2, asrCalls)
        assertEquals(listOf(slice120.size, slice199.size), decodedSizes)
        // <512 人工指定后不强行调用 ASR、不扩窗，以 SHORT_TOO_SHORT_FOR_STANDALONE_ASR 明确结束
        assertEquals(ProcessingStates.BLANK_OR_FAILED, store.ranges["r_160"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.SHORT_TOO_SHORT_FOR_STANDALONE_ASR_REASON, store.ranges["r_160"]?.failureReason)
        assertEquals("da", store.ranges["r_160"]?.sourceLang)
        assertEquals(0L, store.ranges["r_160"]?.startSample)
        assertEquals(160L, store.ranges["r_160"]?.endSample)
        assertNull(store.utterances["utt_rng_r_160_0000"])
        assertEquals(ProcessingStates.BLANK_OR_FAILED, store.ranges["r_511"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.SHORT_TOO_SHORT_FOR_STANDALONE_ASR_REASON, store.ranges["r_511"]?.failureReason)
        assertEquals("da", store.ranges["r_511"]?.sourceLang)
        assertEquals(8_000L, store.ranges["r_511"]?.startSample)
        assertEquals(8_511L, store.ranges["r_511"]?.endSample)
        assertNull(store.utterances["utt_rng_r_511_0000"])
        assertEquals(ProcessingStates.COMMITTED, store.ranges["r_120"]?.processingState)
        assertEquals("ja", store.utterances["utt_rng_r_120_0000"]?.danishRaw)
        assertEquals(1_000L, store.utterances["utt_rng_r_120_0000"]?.startMs)
        assertEquals(1_120L, store.utterances["utt_rng_r_120_0000"]?.endMs)
        // 199ms ASR 返空 -> 记 SHORT_BELOW_STANDALONE_ASR_BLANK，绝不冒充 COMMITTED 或 SILENCE_NO_SPEECH
        assertEquals(ProcessingStates.BLANK_OR_FAILED, store.ranges["r_199"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.SHORT_BLANK_ASR_REASON, store.ranges["r_199"]?.failureReason)
        assertEquals(ProcessingStates.PENDING_AUDIO, store.ranges["r_200"]?.processingState)
        assertNull(store.ranges["r_200"]?.sourceLang)
        assertEquals(1, sum3.remainingPending)
        assertEquals(2, store.utterances.size)
        // 既有已确认语向与人工修订保持不变
        assertEquals("en", store.utterances["u_keep"]?.sourceLang)
        assertEquals("Edited EN", store.utterances["u_keep"]?.danishCorrected)
        assertEquals("已修订英文", store.utterances["u_keep"]?.chineseTranslation)

        // Pass 4：再次恢复幂等，零新增字幕、零重复加载或额外 ASR 调用
        val sum4 = proc.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 15_000L }, delayFn = {}
        )
        assertEquals(9, loads)
        assertEquals(9, screens)
        assertEquals(2, asrCalls)
        assertEquals(2, store.utterances.size)
        assertEquals(1, sum4.remainingPending)
        assertEquals("Edited EN", store.utterances["u_keep"]?.danishCorrected)
        assertEquals(PendingAudioCatchUpProcessor.SHORT_TOO_SHORT_FOR_STANDALONE_ASR_REASON, store.ranges["r_160"]?.failureReason)
        assertEquals(PendingAudioCatchUpProcessor.SHORT_TOO_SHORT_FOR_STANDALONE_ASR_REASON, store.ranges["r_511"]?.failureReason)
    }

    @Test
    fun `U01 VAD detector error unavailable and cancellation stay distinct and retryable for unknown and assigned langs`() = runBlocking {
        val slice = loadRealDaSlice(1_440L, 4_640L) // 200 ms 真实切片
        val rUnkThrow = makeRange("r_unk_thr", 0L, 200L, seqIndex = 1, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_UNVERIFIED)
            .copy(failureReason = PendingAudioCatchUpProcessor.RECOVERY_NEEDS_VAD_SCREEN_REASON)
        val rUnkUnavail = makeRange("r_unk_una", 1_000L, 1_200L, seqIndex = 2, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_UNVERIFIED)
            .copy(failureReason = PendingAudioCatchUpProcessor.RECOVERY_NEEDS_VAD_SCREEN_REASON)
        val rDaErr = makeRange("r_da_err", 2_000L, 2_200L, seqIndex = 3, sourceLang = "da", targetLang = "zh", asrEngine = "PIANISSIMO_DA", reason = PendingAudioReasons.RECOVERY_UNVERIFIED)
            .copy(failureReason = PendingAudioCatchUpProcessor.RECOVERY_NEEDS_VAD_SCREEN_REASON)
        val rDaUnavail = makeRange("r_da_una", 3_000L, 3_200L, seqIndex = 4, sourceLang = "da", targetLang = "zh", asrEngine = "PIANISSIMO_DA", reason = PendingAudioReasons.RECOVERY_UNVERIFIED)
            .copy(failureReason = PendingAudioCatchUpProcessor.RECOVERY_NEEDS_VAD_SCREEN_REASON)

        val store = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(rUnkThrow, rUnkUnavail, rDaErr, rDaUnavail)
        )
        var mode = 0
        var asrCalls = 0
        val proc = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio =
                    LoadedRangeAudio.Ready(slice)
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun screenSpeech(samples: FloatArray): SpeechScreenResult {
                    if (mode == 0) {
                        throw IllegalStateException("vad_boom")
                    }
                    if (mode == 1) {
                        return SpeechScreenResult.Unavailable("LIVE_SESSION_ACTIVE")
                    }
                    if (mode == 2) {
                        return SpeechScreenResult.Error("oom")
                    }
                    if (mode == 3) {
                        throw CancellationException("cancel_now")
                    }
                    return SpeechScreenResult.SpeechDetected
                }
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                    asrCalls++
                    return PendingDecodeOutput("hej")
                }
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String = "嗨"
            }
        )

        // mode 0: 异常
        proc.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 0L }, delayFn = {}
        )
        assertEquals(0, asrCalls)
        for (id in listOf("r_unk_thr", "r_unk_una", "r_da_err", "r_da_una")) {
            assertEquals(ProcessingStates.PENDING_AUDIO, store.ranges[id]?.processingState)
            assertEquals("VAD_ERROR:vad_boom", store.ranges[id]?.failureReason)
        }

        // mode 1: 不可用
        mode = 1
        proc.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 1_000L }, delayFn = {}
        )
        assertEquals(0, asrCalls)
        for (id in listOf("r_unk_thr", "r_unk_una", "r_da_err", "r_da_una")) {
            assertEquals("VAD_UNAVAILABLE:LIVE_SESSION_ACTIVE", store.ranges[id]?.failureReason)
        }

        // mode 2: 显式 SpeechScreenResult.Error
        mode = 2
        proc.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 2_000L }, delayFn = {}
        )
        assertEquals("VAD_ERROR:oom", store.ranges["r_unk_thr"]?.failureReason)
        assertEquals("VAD_ERROR:oom", store.ranges["r_da_err"]?.failureReason)

        // mode 3: CancellationException 必须上抛不得吞掉
        mode = 3
        var cancelled = false
        try {
            proc.processSession(
                sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
                defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
                currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
                rateLimiter = CatchUpRateLimiter(600), nowMs = { 3_000L }, delayFn = {}
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)

        // mode 4: 检测器恢复后自动重试成功（未知语向保持待人工指定，已指定 DA 自动补识别）
        mode = 4
        proc.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 4_000L }, delayFn = {}
        )
        assertEquals(2, asrCalls)
        assertEquals(PendingAudioCatchUpProcessor.UNKNOWN_SOURCE_LANG_REASON, store.ranges["r_unk_thr"]?.failureReason)
        assertEquals(PendingAudioCatchUpProcessor.UNKNOWN_SOURCE_LANG_REASON, store.ranges["r_unk_una"]?.failureReason)
        assertEquals(ProcessingStates.COMMITTED, store.ranges["r_da_err"]?.processingState)
        assertEquals(ProcessingStates.COMMITTED, store.ranges["r_da_una"]?.processingState)
    }

    @Test
    fun `U01 elevated outdoor threshold retries when default returns and explicit digital silence stays silent idempotently`() = runBlocking {
        val slice1s = loadRealDaSlice(1_440L, 17_440L) // 1,000 ms 真实切片
        val rHigh = makeRange("r_high_th", 0L, 1_000L, seqIndex = 1, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_UNVERIFIED)
            .copy(failureReason = PendingAudioCatchUpProcessor.RECOVERY_NEEDS_VAD_SCREEN_REASON)
        val rZero = makeRange("r_zero_sil", 2_000L, 2_120L, seqIndex = 2, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED)
            .copy(failureReason = PendingAudioCatchUpProcessor.RECOVERY_SHORT_NEEDS_VAD_SCREEN_REASON)

        val store = FakeStore(initialSession = makeSession(), initialRanges = listOf(rHigh, rZero))
        var activeTh = 0.58f
        var zeroLoads = 0
        var highLoads = 0
        val proc = PendingAudioCatchUpProcessor(
            store = store,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio {
                    if (range.id == "r_zero_sil") {
                        zeroLoads++
                        return LoadedRangeAudio.Ready(FloatArray(1_920) { 0f })
                    }
                    highLoads++
                    return LoadedRangeAudio.Ready(slice1s)
                }
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun screenSpeech(samples: FloatArray): SpeechScreenResult =
                    ShortVadScreeningPolicy.classifyVadSegments(samples, hasSegments = false, activeThreshold = activeTh)
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput =
                    error("unknown lang must not run ASR")
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String? = null
            }
        )

        proc.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 0L }, delayFn = {}
        )
        assertEquals(ProcessingStates.PENDING_AUDIO, store.ranges["r_high_th"]?.processingState)
        assertEquals("VAD_INSUFFICIENT_CONDITION:ELEVATED_THRESHOLD", store.ranges["r_high_th"]?.failureReason)
        assertEquals(ProcessingStates.BLANK_OR_FAILED, store.ranges["r_zero_sil"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.SILENCE_NO_SPEECH_REASON, store.ranges["r_zero_sil"]?.failureReason)
        assertEquals(1, zeroLoads)
        assertEquals(1, highLoads)

        // 切回默认阈值 0.35f 后，ELEVATED_THRESHOLD 区间被重新筛查；纯静音不再重复读取
        activeTh = 0.35f
        proc.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 10_000L }, delayFn = {}
        )
        assertEquals(2, highLoads)
        assertEquals(1, zeroLoads)
        assertEquals(ProcessingStates.BLANK_OR_FAILED, store.ranges["r_high_th"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.SILENCE_NO_SPEECH_REASON, store.ranges["r_high_th"]?.failureReason)
        assertTrue(store.utterances.isEmpty())
    }

    @Test
    fun `U02 ShortIntervalContextPlanner enforces strict allowlist across all states loss gaps and partial overlaps`() {
        val targetStart = 2_000L * 16L
        val targetEnd = 2_150L * 16L

        fun utt(id: String, sMs: Long, eMs: Long, lang: String?, state: String = ProcessingStates.COMMITTED) = UtteranceEntity(
            id = id, sessionId = "s1", seqIndex = 1, startMs = sMs, endMs = eMs,
            speakerClusterId = "A", danishRaw = "x", danishCorrected = "x", chineseTranslation = "y",
            translationState = TranslationStates.DONE, avgConfidence = 0.9f, isLowConfidence = false,
            isKeywordAlerted = false, embeddingBlob = null, sourceLang = lang, processingState = state
        )

        fun rng(id: String, sMs: Long, eMs: Long, lang: String?, reason: String, state: String) = PendingAudioRangeEntity(
            id = id, sessionId = "s1", seqIndex = 1, startSample = sMs * 16L, endSample = eMs * 16L,
            startMs = sMs, endMs = eMs, sourceLang = lang, targetLang = null, asrEngine = null,
            reason = reason, processingState = state, failureReason = null, createdAt = 0L, updatedAt = 0L
        )

        // 1. 前后完全无已确认语向记录 -> 严禁扩窗
        val wNone = ShortIntervalContextPlanner.computeSafeWindow(
            targetStart, targetEnd, SpokenLanguage.DA, utterances = emptyList(), allRanges = emptyList()
        )
        assertFalse(wNone.expanded)
        assertEquals(targetStart, wNone.startSample)
        assertEquals(targetEnd, wNone.endSample)

        // 2. 左右均有可靠 COMMITTED 同语向记录且直接邻接 -> 可识别为扩窗但 autoCommitAllowed 必须为 false
        val daL = utt("uL", 0L, 2_000L, "da")
        val daR = utt("uR", 2_150L, 4_000L, "da")
        val wBoth = ShortIntervalContextPlanner.computeSafeWindow(
            targetStart, targetEnd, SpokenLanguage.DA, utterances = listOf(daL, daR), allRanges = emptyList()
        )
        assertTrue(wBoth.expanded)
        assertEquals(targetStart - 4_000L, wBoth.startSample)
        assertEquals(targetEnd + 4_000L, wBoth.endSample)
        assertFalse(wBoth.autoCommitAllowed)
        assertEquals(PendingAudioCatchUpProcessor.SHORT_CONTEXT_UNALIGNED_BLOCK_REASON, wBoth.blockReason)
        // 若存在 1 样本未归属缝隙，该侧禁止扩窗
        val daLGap = utt("uLgap", 0L, 2_000L, "da")
        val wGap1 = ShortIntervalContextPlanner.computeSafeWindow(
            targetStart + 1L, targetEnd, SpokenLanguage.DA, utterances = listOf(daLGap, daR), allRanges = emptyList()
        )
        assertEquals(targetStart + 1L, wGap1.startSample)
        assertEquals(targetEnd + 4_000L, wGap1.endSample)

        // 3. 左侧同语向 DA，右侧异语向 EN -> 仅左扩，绝不越入 EN
        val enR = utt("uEnR", 2_150L, 4_000L, "en")
        val wMix = ShortIntervalContextPlanner.computeSafeWindow(
            targetStart, targetEnd, SpokenLanguage.DA, utterances = listOf(daL, enR), allRanges = emptyList()
        )
        assertEquals(targetStart - 4_000L, wMix.startSample)
        assertEquals(targetEnd, wMix.endSample)
        assertFalse(wMix.autoCommitAllowed)

        // 4. 相邻未知语向覆盖 PENDING_AUDIO 与已结束态（BLANK_OR_FAILED / COMMITTED 缺语向）
        val unkPending = rng("r_unk_p", 1_900L, 2_000L, null, PendingAudioReasons.RECOVERY_UNVERIFIED, ProcessingStates.PENDING_AUDIO)
        val unkBlank = rng("r_unk_b", 2_150L, 2_250L, null, PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED, ProcessingStates.BLANK_OR_FAILED)
        val unkCommittedUtt = utt("u_unk_c", 2_150L, 2_250L, null, ProcessingStates.COMMITTED)
        val wUnk = ShortIntervalContextPlanner.computeSafeWindow(
            targetStart, targetEnd, SpokenLanguage.DA, utterances = listOf(daL, daR), allRanges = listOf(unkPending, unkBlank)
        )
        assertFalse(wUnk.expanded)
        val wUnkUtt = ShortIntervalContextPlanner.computeSafeWindow(
            targetStart, targetEnd, SpokenLanguage.DA, utterances = listOf(daL, daR, unkCommittedUtt), allRanges = emptyList()
        )
        assertEquals(targetStart - 4_000L, wUnkUtt.startSample)
        assertEquals(targetEnd, wUnkUtt.endSample)

        // 5. 相邻真实丢音缺口（ENCODE_QUEUE_DROP / AUDIO_GAP_MISSING）
        val dropL = rng("gL", 1_950L, 2_000L, "da", PendingAudioReasons.ENCODE_QUEUE_DROP, ProcessingStates.BLANK_OR_FAILED)
        val missR = rng("gR", 2_150L, 2_200L, "da", PendingAudioReasons.AUDIO_GAP_MISSING, ProcessingStates.BLANK_OR_FAILED)
        val wLoss = ShortIntervalContextPlanner.computeSafeWindow(
            targetStart, targetEnd, SpokenLanguage.DA, utterances = listOf(daL, daR), allRanges = listOf(dropL, missR)
        )
        assertFalse(wLoss.expanded)

        // 6. 目标区间与禁止边界部分重叠（左跨、右跨、同位真实缺口）
        val partLeftEn = utt("uPartL", 1_900L, 2_020L, "en")
        val wPartL = ShortIntervalContextPlanner.computeSafeWindow(
            targetStart, targetEnd, SpokenLanguage.DA, utterances = listOf(daL, daR, partLeftEn), allRanges = emptyList()
        )
        assertFalse(wPartL.expanded)
        assertEquals("TARGET_OVERLAPS_FORBIDDEN_BOUNDARY", wPartL.blockReason)

        val partRightDrop = rng("gPartR", 2_120L, 2_200L, null, PendingAudioReasons.ENCODE_QUEUE_DROP, ProcessingStates.BLANK_OR_FAILED)
        val wPartR = ShortIntervalContextPlanner.computeSafeWindow(
            targetStart, targetEnd, SpokenLanguage.DA, utterances = listOf(daL, daR), allRanges = listOf(partRightDrop)
        )
        assertFalse(wPartR.expanded)
        assertEquals("TARGET_OVERLAPS_FORBIDDEN_BOUNDARY", wPartR.blockReason)

        val colocatedGap = rng("gSame", 2_000L, 2_150L, null, PendingAudioReasons.ENCODE_QUEUE_DROP, ProcessingStates.BLANK_OR_FAILED)
        val wColoc = ShortIntervalContextPlanner.computeSafeWindow(
            targetStart, targetEnd, SpokenLanguage.DA, utterances = listOf(daL, daR), allRanges = listOf(colocatedGap), selfRangeId = "r_self"
        )
        assertFalse(wColoc.expanded)
        assertEquals("TARGET_OVERLAPS_FORBIDDEN_BOUNDARY", wColoc.blockReason)

        // 7 & 8. 扩窗输出仅含相邻文本或混合文本时，canAutoCommit 均必须返回 false
        assertFalse(ShortIntervalContextPlanner.canAutoCommit(wBoth, PendingDecodeOutput("god morgen")))
        assertFalse(ShortIntervalContextPlanner.canAutoCommit(wBoth, PendingDecodeOutput("god morgen tak")))
        assertTrue(ShortIntervalContextPlanner.canAutoCommit(wNone, PendingDecodeOutput("tak")))

        // 11. 人工给目标短区间指定 DA，不得据此推断无归属邻段属于 DA
        val selfAssigned = rng("r_self", 2_000L, 2_150L, "da", PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED, ProcessingStates.PENDING_AUDIO)
        val neighborUnk = rng("r_nb", 2_150L, 2_400L, null, PendingAudioReasons.RECOVERY_UNVERIFIED, ProcessingStates.PENDING_AUDIO)
        val wNoInfer = ShortIntervalContextPlanner.computeSafeWindow(
            targetStart, targetEnd, SpokenLanguage.DA, utterances = emptyList(), allRanges = listOf(selfAssigned, neighborUnk), selfRangeId = "r_self"
        )
        assertFalse(wNoInfer.expanded)
    }

    @Test
    fun `U02 processor disables expanded-context auto-commit blocks neighbor leakage preserves genuine repeats edits and idempotency`() = runBlocking {
        // 真实切片仅作非零输入载体；识别文本返回为确定性模拟分支
        val slice150ms = loadRealDaSlice(1_440L, 3_840L) // 2,400 samples
        val uLeft = UtteranceEntity(
            id = "u_left", sessionId = "s1", seqIndex = 1, startMs = 0L, endMs = 2_000L,
            speakerClusterId = "A", danishRaw = "god morgen", danishCorrected = "God morgen!",
            chineseTranslation = "早上好（人工修订）", translationState = TranslationStates.DONE,
            avgConfidence = 0.95f, isLowConfidence = false, isKeywordAlerted = false,
            embeddingBlob = null, sourceLang = "da", targetLang = "zh", processingState = ProcessingStates.COMMITTED
        )
        val uRight = uLeft.copy(
            id = "u_right", seqIndex = 3, startMs = 2_150L, endMs = 4_000L,
            danishRaw = "i dag", danishCorrected = "i dag", chineseTranslation = "今天"
        )
        val rAdjOnly = makeRange("r_adj_only", 2_000L, 2_150L, seqIndex = 2, sourceLang = "da", targetLang = "zh", asrEngine = "PIANISSIMO_DA", reason = PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED)
            .copy(failureReason = PendingAudioCatchUpProcessor.RECOVERY_SHORT_NEEDS_VAD_SCREEN_REASON)
        val rNbUnk = makeRange("r_nb_unk", 4_000L, 4_250L, seqIndex = 4, sourceLang = null, targetLang = null, asrEngine = null, reason = PendingAudioReasons.RECOVERY_UNVERIFIED)
            .copy(failureReason = PendingAudioCatchUpProcessor.UNKNOWN_SOURCE_LANG_REASON)

        // Case 7：若错误扩窗会返回邻句 "god morgen"；精确原始 2,400 样本返回 "" -> 不写入相邻文本
        val store7 = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(rAdjOnly, rNbUnk),
            initialUtterances = listOf(uLeft, uRight)
        )
        val loadedSpans7 = mutableListOf<Pair<Long, Long>>()
        val decodedSizes7 = mutableListOf<Int>()
        val proc7 = PendingAudioCatchUpProcessor(
            store = store7,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio {
                    loadedSpans7 += range.startSample to range.endSample
                    return LoadedRangeAudio.Ready(slice150ms)
                }
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun screenSpeech(samples: FloatArray): SpeechScreenResult = SpeechScreenResult.SpeechDetected
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                    decodedSizes7 += samples.size
                    return if (samples.size > 2_400) PendingDecodeOutput("god morgen") else PendingDecodeOutput("")
                }
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String = "zh:$text"
            }
        )
        proc7.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 0L }, delayFn = {}
        )
        assertEquals(listOf(32_000L to 34_400L), loadedSpans7)
        assertEquals(listOf(2_400), decodedSizes7)
        assertEquals(ProcessingStates.BLANK_OR_FAILED, store7.ranges["r_adj_only"]?.processingState)
        assertEquals(PendingAudioCatchUpProcessor.SHORT_BLANK_ASR_REASON, store7.ranges["r_adj_only"]?.failureReason)
        assertEquals(2, store7.utterances.size)
        // Case 10 & 11：人工修订邻句完好无损；邻近未知区间语向仍为 null 且未解码
        assertEquals("God morgen!", store7.utterances["u_left"]?.danishCorrected)
        assertEquals("早上好（人工修订）", store7.utterances["u_left"]?.chineseTranslation)
        assertNull(store7.ranges["r_nb_unk"]?.sourceLang)
        assertEquals(ProcessingStates.PENDING_AUDIO, store7.ranges["r_nb_unk"]?.processingState)

        // Case 8：若错误扩窗会返回混合文本 "god morgen tak"；精确原始 2,400 样本仅返回目标 "tak"
        val rMixed = rAdjOnly.copy(id = "r_mixed")
        val store8 = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(rMixed),
            initialUtterances = listOf(uLeft, uRight)
        )
        val decodedSizes8 = mutableListOf<Int>()
        val proc8 = PendingAudioCatchUpProcessor(
            store = store8,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio =
                    LoadedRangeAudio.Ready(slice150ms)
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun screenSpeech(samples: FloatArray): SpeechScreenResult = SpeechScreenResult.SpeechDetected
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                    decodedSizes8 += samples.size
                    return if (samples.size > 2_400) PendingDecodeOutput("god morgen tak") else PendingDecodeOutput("tak")
                }
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String = "谢谢"
            }
        )
        proc8.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 0L }, delayFn = {}
        )
        assertEquals(listOf(2_400), decodedSizes8)
        assertEquals("tak", store8.utterances["utt_rng_r_mixed_0000"]?.danishRaw)
        assertEquals(2_000L, store8.utterances["utt_rng_r_mixed_0000"]?.startMs)
        assertEquals(2_150L, store8.utterances["utt_rng_r_mixed_0000"]?.endMs)

        // Case 9 & 12：两次真实重复短语 "ja" 不得误删，且重复冷启动恢复幂等、不覆盖人工修改
        val uJaLeft = uLeft.copy(id = "u_ja_left", danishRaw = "ja", danishCorrected = "Ja (edited)", chineseTranslation = "对（已编辑）")
        val rRep = rAdjOnly.copy(id = "r_rep")
        val store9 = FakeStore(
            initialSession = makeSession(),
            initialRanges = listOf(rRep),
            initialUtterances = listOf(uJaLeft, uRight)
        )
        var repLoads = 0
        var repAsr = 0
        val proc9 = PendingAudioCatchUpProcessor(
            store = store9,
            loader = object : PendingAudioLoader {
                override suspend fun loadRangeAudio(sessionId: String, range: PendingAudioRangeEntity): LoadedRangeAudio {
                    repLoads++
                    return LoadedRangeAudio.Ready(slice150ms)
                }
            },
            decoder = object : PendingAudioDecoder {
                override fun canDecodeNow(asrKind: ActiveAsrKind): Boolean = true
                override suspend fun screenSpeech(samples: FloatArray): SpeechScreenResult = SpeechScreenResult.SpeechDetected
                override suspend fun decode(asrKind: ActiveAsrKind, sourceLang: SpokenLanguage, samples: FloatArray): PendingDecodeOutput {
                    repAsr++
                    return PendingDecodeOutput("ja")
                }
            },
            translator = object : PendingTextTranslator {
                override suspend fun translate(text: String, sourceLang: SpokenLanguage?, targetLang: SpokenLanguage): String = "是"
            }
        )
        proc9.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 0L }, delayFn = {}
        )
        assertEquals(3, store9.utterances.size)
        assertEquals("ja", store9.utterances["utt_rng_r_rep_0000"]?.danishRaw)
        assertEquals(2_000L, store9.utterances["utt_rng_r_rep_0000"]?.startMs)
        assertEquals(2_150L, store9.utterances["utt_rng_r_rep_0000"]?.endMs)
        assertEquals("Ja (edited)", store9.utterances["u_ja_left"]?.danishCorrected)
        assertEquals("对（已编辑）", store9.utterances["u_ja_left"]?.chineseTranslation)

        // 模拟重复恢复且用户已修改新生成的字幕 -> 零重复读/解，人工修改保留
        store9.utterances["utt_rng_r_rep_0000"] = store9.utterances["utt_rng_r_rep_0000"]!!.copy(
            danishCorrected = "Ja!"
        )
        val sumReplay = proc9.processSession(
            sessionId = "s1", fallbackTarget = SpokenLanguage.ZH,
            defaultAsrResolver = { ActiveAsrKind.PIANISSIMO_DA },
            currentTier = { ThermalTier.L0_NORMAL }, shouldContinue = { true },
            rateLimiter = CatchUpRateLimiter(600), nowMs = { 10_000L }, delayFn = {}
        )
        assertEquals(1, repLoads)
        assertEquals(1, repAsr)
        assertEquals(3, store9.utterances.size)
        assertEquals("Ja!", store9.utterances["utt_rng_r_rep_0000"]?.danishCorrected)
        assertEquals("Ja (edited)", store9.utterances["u_ja_left"]?.danishCorrected)
        assertEquals(0, sumReplay.remainingPending)
    }
}
