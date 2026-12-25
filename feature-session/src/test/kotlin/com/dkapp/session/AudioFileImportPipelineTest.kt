package com.dkapp.session

import com.dkapp.asr.AsrDecodeResult
import com.dkapp.asr.VadSegment
import com.dkapp.audio.DecodedAudio
import com.dkapp.audio.ImportedAudioAsset
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.ClockReviewRequired
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.EngineOwner
import com.dkapp.mt.MtGlossaryPair
import com.dkapp.mt.MtTranslationResult
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.WeekReviewRequired
import com.dkapp.nlp.DanishEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AudioFileImportPipelineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `processes segments end to end preserving ambiguity guards and releasing arbiter`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val audioFile = tempFolder.newFile("imported_s1.wav").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val asset = ImportedAudioAsset(
            file = audioFile,
            sha256Hex = "a".repeat(64),
            decodedAudio = DecodedAudio(FloatArray(16_000 * 6), 16_000, 6_000L),
            originalDisplayName = "demo_call.wav",
            sizeBytes = 4L
        )
        val savedUtterances = mutableListOf<UtteranceEntity>()
        val savedSpeakers = mutableListOf<SpeakerEntity>()
        val savedEntities = mutableMapOf<String, List<DanishEntity>>()
        var finishedDuration = -1L
        var released = false
        var preparedKind: ActiveAsrKind? = null

        val segs = listOf(
            VadSegment(0L, 1_000L, FloatArray(16_000), 0L),
            VadSegment(1_200L, 2_200L, FloatArray(16_000), 19_200L),
            VadSegment(2_400L, 3_400L, FloatArray(16_000), 38_400L),
            VadSegment(3_600L, 4_600L, FloatArray(16_000), 57_600L)
        )
        val texts = listOf(
            "Vi mødes kl. 09:00.",
            "",
            "Vi mødes i uge 42-43.",
            "Klokken er halv."
        )
        var asrCall = 0
        val processor = AudioFileImportProcessor(
            arbiter = arbiter,
            vadSegmenter = object : AudioImportVadSegmenter {
                override suspend fun detect(samples: FloatArray, sampleRate: Int): List<VadSegment> = segs
            },
            asrDecoder = object : AudioImportAsrDecoder {
                override suspend fun decode(kind: ActiveAsrKind, samples: FloatArray, sampleRate: Int, threads: Int): AsrDecodeResult {
                    assertEquals(ActiveAsrKind.PARAKEET_110M_DA_FP32, kind)
                    val txt = texts[asrCall++]
                    return AsrDecodeResult(txt, listOf(txt), 1_000L, 12.0, 0.012, 0.9f)
                }
            },
            mtTranslator = object : AudioImportMtTranslator {
                override suspend fun translate(
                    sourceText: String,
                    targetLang: String,
                    sourceLang: SpokenLanguage,
                    glossary: List<MtGlossaryPair>,
                    cacheSessionId: String
                ): MtTranslationResult {
                    if (sourceText.contains("42-43")) throw WeekReviewRequired("AMBIGUOUS_SOURCE")
                    if (sourceText.contains("halv.")) throw ClockReviewRequired()
                    return MtTranslationResult("我们九点见。", 10, 5, 5.0, 10.0, 20.0, 25.0, false)
                }
            },
            speakerExtractor = object : AudioImportSpeakerExtractor {
                override suspend fun extractEmbedding(samples: FloatArray, sampleRate: Int): FloatArray = floatArrayOf(1f, 0f)
            },
            persistence = object : AudioImportPersistence {
                override suspend fun createImportedSession(
                    sessionId: String,
                    audioFile: java.io.File,
                    audioSha256Hex: String,
                    durationMs: Long,
                    title: String,
                    sourceLang: String,
                    targetLang: String,
                    glossarySnapshotJson: String,
                    originalFileName: String
                ) {
                    assertEquals("demo_call", title)
                    assertEquals("a".repeat(64), audioSha256Hex)
                }

                override suspend fun upsertSpeaker(speaker: SpeakerEntity) {
                    savedSpeakers += speaker
                }

                override suspend fun upsertUtterance(utterance: UtteranceEntity) {
                    savedUtterances += utterance
                }

                override suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>) {
                    savedEntities[utteranceId] = entities
                }

                override suspend fun listDefaultGlossaryPairs(): List<MtGlossaryPair> = emptyList()

                override suspend fun finishImportedSession(sessionId: String, durationMs: Long) {
                    finishedDuration = durationMs
                }
            },
            prepareEngines = { preparedKind = it },
            releaseEngines = { released = true }
        )

        val result = processor.processAsset(
            sessionId = "imp_unit_1",
            asset = asset,
            activeAsrKind = ActiveAsrKind.PARAKEET_110M_DA_FP32,
            sourceLang = SpokenLanguage.DA,
            targetLang = SpokenLanguage.ZH,
            asrThreads = 4
        )

        assertEquals(ActiveAsrKind.PARAKEET_110M_DA_FP32, preparedKind)
        assertTrue(released)
        assertEquals(EngineOwner.NONE, arbiter.currentOwner())
        assertEquals(4, result.segmentCount)
        assertEquals(3, result.utteranceCount)
        assertEquals(1, result.emptyAsrCount)
        assertEquals(1, result.translatedOkCount)
        assertEquals(2, result.reviewRequiredCount)
        assertEquals(0, result.failedCount)
        assertEquals(6_000L, finishedDuration)
        assertEquals(1, savedSpeakers.size)
        assertEquals(TranslationStates.DONE, savedUtterances[0].translationState)
        assertEquals(TranslationStates.PENDING, savedUtterances[1].translationState)
        assertEquals("AMBIGUOUS_SOURCE", savedUtterances[1].failureReason)
        assertEquals(TranslationStates.PENDING, savedUtterances[2].translationState)
        assertEquals("INCOMPLETE_CLOCK", savedUtterances[2].failureReason)
        assertTrue(savedUtterances.all { it.asrEngine == ActiveAsrKind.PARAKEET_110M_DA_FP32.name })
    }

    @Test
    fun `rejects import when exclusive arbiter is held by live session`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val liveLease = arbiter.tryAcquire(EngineOwner.LIVE_SESSION)
        val audioFile = tempFolder.newFile("imported_s2.wav").apply { writeBytes(byteArrayOf(1, 2)) }
        val asset = ImportedAudioAsset(audioFile, "b".repeat(64), DecodedAudio(FloatArray(16_000), 16_000, 1_000L), "x.wav", 2L)
        var created = false

        val processor = AudioFileImportProcessor(
            arbiter = arbiter,
            vadSegmenter = object : AudioImportVadSegmenter {
                override suspend fun detect(samples: FloatArray, sampleRate: Int): List<VadSegment> = emptyList()
            },
            asrDecoder = object : AudioImportAsrDecoder {
                override suspend fun decode(kind: ActiveAsrKind, samples: FloatArray, sampleRate: Int, threads: Int): AsrDecodeResult =
                    error("should not run")
            },
            mtTranslator = object : AudioImportMtTranslator {
                override suspend fun translate(
                    sourceText: String,
                    targetLang: String,
                    sourceLang: SpokenLanguage,
                    glossary: List<MtGlossaryPair>,
                    cacheSessionId: String
                ): MtTranslationResult = error("should not run")
            },
            speakerExtractor = null,
            persistence = object : AudioImportPersistence {
                override suspend fun createImportedSession(
                    sessionId: String,
                    audioFile: java.io.File,
                    audioSha256Hex: String,
                    durationMs: Long,
                    title: String,
                    sourceLang: String,
                    targetLang: String,
                    glossarySnapshotJson: String,
                    originalFileName: String
                ) { created = true }
                override suspend fun upsertSpeaker(speaker: SpeakerEntity) {}
                override suspend fun upsertUtterance(utterance: UtteranceEntity) {}
                override suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>) {}
                override suspend fun listDefaultGlossaryPairs(): List<MtGlossaryPair> = emptyList()
                override suspend fun finishImportedSession(sessionId: String, durationMs: Long) {}
            }
        )

        var threw = false
        try {
            processor.processAsset("imp_busy", asset, ActiveAsrKind.PIANISSIMO_DA, SpokenLanguage.DA, SpokenLanguage.ZH, 4)
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertFalse(created)
        arbiter.release(liveLease)
    }

    @Test
    fun `glossary exception releases arbiter cleanly and allows immediate re-import and other owners`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val audioFile = tempFolder.newFile("imported_glossary_err.wav").apply { writeBytes(byteArrayOf(1, 2)) }
        val asset = ImportedAudioAsset(audioFile, "c".repeat(64), DecodedAudio(FloatArray(16_000), 16_000, 1_000L), "g.wav", 2L)
        var failGlossary = true
        var abortedArgs: Triple<String, Boolean, Int>? = null
        var releaseCalls = 0

        val processor = AudioFileImportProcessor(
            arbiter = arbiter,
            vadSegmenter = object : AudioImportVadSegmenter {
                override suspend fun detect(samples: FloatArray, sampleRate: Int): List<VadSegment> = emptyList()
            },
            asrDecoder = object : AudioImportAsrDecoder {
                override suspend fun decode(kind: ActiveAsrKind, samples: FloatArray, sampleRate: Int, threads: Int): AsrDecodeResult =
                    error("should not run")
            },
            mtTranslator = object : AudioImportMtTranslator {
                override suspend fun translate(
                    sourceText: String,
                    targetLang: String,
                    sourceLang: SpokenLanguage,
                    glossary: List<MtGlossaryPair>,
                    cacheSessionId: String
                ): MtTranslationResult = error("should not run")
            },
            speakerExtractor = null,
            persistence = object : AudioImportPersistence {
                override suspend fun createImportedSession(
                    sessionId: String,
                    audioFile: java.io.File,
                    audioSha256Hex: String,
                    durationMs: Long,
                    title: String,
                    sourceLang: String,
                    targetLang: String,
                    glossarySnapshotJson: String,
                    originalFileName: String
                ) {}
                override suspend fun upsertSpeaker(speaker: SpeakerEntity) {}
                override suspend fun upsertUtterance(utterance: UtteranceEntity) {}
                override suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>) {}
                override suspend fun listDefaultGlossaryPairs(): List<MtGlossaryPair> {
                    if (failGlossary) throw RuntimeException("glossary DB locked")
                    return emptyList()
                }
                override suspend fun finishImportedSession(sessionId: String, durationMs: Long) {}
            },
            releaseEngines = { releaseCalls++ },
            onImportAborted = { sid, created, count -> abortedArgs = Triple(sid, created, count) }
        )

        val err = runCatching {
            processor.processAsset("imp_gl_fail", asset, ActiveAsrKind.PIANISSIMO_DA, SpokenLanguage.DA, SpokenLanguage.ZH, 4)
        }.exceptionOrNull()
        assertTrue(err is RuntimeException)
        assertEquals(EngineOwner.NONE, arbiter.currentOwner())
        assertEquals(0, releaseCalls)
        assertEquals(Triple("imp_gl_fail", false, 0), abortedArgs)

        val refineLease = arbiter.tryAcquire(EngineOwner.REFINE_7B)
        assertTrue(refineLease != null)
        arbiter.release(refineLease)

        failGlossary = false
        val okRes = processor.processAsset("imp_gl_ok", asset, ActiveAsrKind.PIANISSIMO_DA, SpokenLanguage.DA, SpokenLanguage.ZH, 4)
        assertEquals("imp_gl_ok", okRes.sessionId)
        assertEquals(EngineOwner.NONE, arbiter.currentOwner())
    }

    @Test
    fun `engine busy invokes onImportAborted with false and zero`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val liveLease = arbiter.tryAcquire(EngineOwner.LIVE_SESSION)
        val audioFile = tempFolder.newFile("imported_busy_cb.wav").apply { writeBytes(byteArrayOf(1, 2)) }
        val asset = ImportedAudioAsset(audioFile, "d".repeat(64), DecodedAudio(FloatArray(16_000), 16_000, 1_000L), "b.wav", 2L)
        var abortedArgs: Triple<String, Boolean, Int>? = null

        val processor = AudioFileImportProcessor(
            arbiter = arbiter,
            vadSegmenter = object : AudioImportVadSegmenter {
                override suspend fun detect(samples: FloatArray, sampleRate: Int): List<VadSegment> = emptyList()
            },
            asrDecoder = object : AudioImportAsrDecoder {
                override suspend fun decode(kind: ActiveAsrKind, samples: FloatArray, sampleRate: Int, threads: Int): AsrDecodeResult =
                    error("should not run")
            },
            mtTranslator = object : AudioImportMtTranslator {
                override suspend fun translate(
                    sourceText: String,
                    targetLang: String,
                    sourceLang: SpokenLanguage,
                    glossary: List<MtGlossaryPair>,
                    cacheSessionId: String
                ): MtTranslationResult = error("should not run")
            },
            speakerExtractor = null,
            persistence = object : AudioImportPersistence {
                override suspend fun createImportedSession(
                    sessionId: String,
                    audioFile: java.io.File,
                    audioSha256Hex: String,
                    durationMs: Long,
                    title: String,
                    sourceLang: String,
                    targetLang: String,
                    glossarySnapshotJson: String,
                    originalFileName: String
                ) {}
                override suspend fun upsertSpeaker(speaker: SpeakerEntity) {}
                override suspend fun upsertUtterance(utterance: UtteranceEntity) {}
                override suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>) {}
                override suspend fun listDefaultGlossaryPairs(): List<MtGlossaryPair> = emptyList()
                override suspend fun finishImportedSession(sessionId: String, durationMs: Long) {}
            },
            onImportAborted = { sid, created, count -> abortedArgs = Triple(sid, created, count) }
        )

        val err = runCatching {
            processor.processAsset("imp_busy_2", asset, ActiveAsrKind.PIANISSIMO_DA, SpokenLanguage.DA, SpokenLanguage.ZH, 4)
        }.exceptionOrNull()
        assertTrue(err is IllegalStateException)
        assertEquals(Triple("imp_busy_2", false, 0), abortedArgs)
        arbiter.release(liveLease)
    }

    @Test
    fun `prepareEngines failure releases arbiter and allows immediate recovery`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val audioFile = tempFolder.newFile("imported_prep_fail.wav").apply { writeBytes(byteArrayOf(1, 2)) }
        val asset = ImportedAudioAsset(audioFile, "e".repeat(64), DecodedAudio(FloatArray(16_000), 16_000, 1_000L), "p.wav", 2L)
        var failPrep = true
        var released = 0
        var abortedArgs: Triple<String, Boolean, Int>? = null

        val processor = AudioFileImportProcessor(
            arbiter = arbiter,
            vadSegmenter = object : AudioImportVadSegmenter {
                override suspend fun detect(samples: FloatArray, sampleRate: Int): List<VadSegment> = emptyList()
            },
            asrDecoder = object : AudioImportAsrDecoder {
                override suspend fun decode(kind: ActiveAsrKind, samples: FloatArray, sampleRate: Int, threads: Int): AsrDecodeResult =
                    error("should not run")
            },
            mtTranslator = object : AudioImportMtTranslator {
                override suspend fun translate(
                    sourceText: String,
                    targetLang: String,
                    sourceLang: SpokenLanguage,
                    glossary: List<MtGlossaryPair>,
                    cacheSessionId: String
                ): MtTranslationResult = error("should not run")
            },
            speakerExtractor = null,
            persistence = object : AudioImportPersistence {
                override suspend fun createImportedSession(
                    sessionId: String,
                    audioFile: java.io.File,
                    audioSha256Hex: String,
                    durationMs: Long,
                    title: String,
                    sourceLang: String,
                    targetLang: String,
                    glossarySnapshotJson: String,
                    originalFileName: String
                ) {}
                override suspend fun upsertSpeaker(speaker: SpeakerEntity) {}
                override suspend fun upsertUtterance(utterance: UtteranceEntity) {}
                override suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>) {}
                override suspend fun listDefaultGlossaryPairs(): List<MtGlossaryPair> = emptyList()
                override suspend fun finishImportedSession(sessionId: String, durationMs: Long) {}
            },
            prepareEngines = {
                if (failPrep) throw IllegalStateException("missing GGUF")
            },
            releaseEngines = { released++ },
            onImportAborted = { sid, created, count -> abortedArgs = Triple(sid, created, count) }
        )

        val err = runCatching {
            processor.processAsset("imp_prep_fail", asset, ActiveAsrKind.PIANISSIMO_DA, SpokenLanguage.DA, SpokenLanguage.ZH, 4)
        }.exceptionOrNull()
        assertTrue(err is IllegalStateException)
        assertEquals(1, released)
        assertEquals(EngineOwner.NONE, arbiter.currentOwner())
        assertEquals(Triple("imp_prep_fail", false, 0), abortedArgs)

        val liveLease = arbiter.tryAcquire(EngineOwner.LIVE_SESSION)
        assertTrue(liveLease != null)
        arbiter.release(liveLease)

        failPrep = false
        val ok = processor.processAsset("imp_prep_ok", asset, ActiveAsrKind.PIANISSIMO_DA, SpokenLanguage.DA, SpokenLanguage.ZH, 4)
        assertEquals("imp_prep_ok", ok.sessionId)
        assertEquals(2, released)
    }

    @Test
    fun `mid-stream cancellation and asr error release engines and skip finishImportedSession`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val audioFile = tempFolder.newFile("imported_mid_err.wav").apply { writeBytes(byteArrayOf(1, 2)) }
        val asset = ImportedAudioAsset(audioFile, "f".repeat(64), DecodedAudio(FloatArray(16_000 * 3), 16_000, 3_000L), "m.wav", 2L)
        val segs = listOf(
            VadSegment(0L, 1_000L, FloatArray(16_000), 0L),
            VadSegment(1_200L, 2_200L, FloatArray(16_000), 19_200L)
        )
        var mode = "cancel"
        var call = 0
        var released = 0
        var finished = 0
        var abortedArgs: Triple<String, Boolean, Int>? = null

        val processor = AudioFileImportProcessor(
            arbiter = arbiter,
            vadSegmenter = object : AudioImportVadSegmenter {
                override suspend fun detect(samples: FloatArray, sampleRate: Int): List<VadSegment> = segs
            },
            asrDecoder = object : AudioImportAsrDecoder {
                override suspend fun decode(kind: ActiveAsrKind, samples: FloatArray, sampleRate: Int, threads: Int): AsrDecodeResult {
                    call++
                    if (call == 2) {
                        if (mode == "cancel") throw CancellationException("preempted")
                        if (mode == "fail") throw IllegalStateException("ASR crash")
                    }
                    return AsrDecodeResult("Hej verden", listOf("Hej verden"), 1_000L, 10.0, 0.01, 0.9f)
                }
            },
            mtTranslator = object : AudioImportMtTranslator {
                override suspend fun translate(
                    sourceText: String,
                    targetLang: String,
                    sourceLang: SpokenLanguage,
                    glossary: List<MtGlossaryPair>,
                    cacheSessionId: String
                ): MtTranslationResult = MtTranslationResult("你好世界", 5, 4, 4.0, 8.0, 16.0, 20.0, false)
            },
            speakerExtractor = null,
            persistence = object : AudioImportPersistence {
                override suspend fun createImportedSession(
                    sessionId: String,
                    audioFile: java.io.File,
                    audioSha256Hex: String,
                    durationMs: Long,
                    title: String,
                    sourceLang: String,
                    targetLang: String,
                    glossarySnapshotJson: String,
                    originalFileName: String
                ) {}
                override suspend fun upsertSpeaker(speaker: SpeakerEntity) {}
                override suspend fun upsertUtterance(utterance: UtteranceEntity) {}
                override suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>) {}
                override suspend fun listDefaultGlossaryPairs(): List<MtGlossaryPair> = emptyList()
                override suspend fun finishImportedSession(sessionId: String, durationMs: Long) { finished++ }
            },
            releaseEngines = { released++ },
            onImportAborted = { sid, created, count -> abortedArgs = Triple(sid, created, count) }
        )

        val cancelErr = runCatching {
            processor.processAsset("imp_cancel", asset, ActiveAsrKind.PIANISSIMO_DA, SpokenLanguage.DA, SpokenLanguage.ZH, 4)
        }.exceptionOrNull()
        assertTrue(cancelErr is CancellationException)
        assertEquals(0, finished)
        assertEquals(1, released)
        assertEquals(EngineOwner.NONE, arbiter.currentOwner())
        assertEquals(Triple("imp_cancel", true, 1), abortedArgs)

        mode = "fail"
        call = 0
        val asrErr = runCatching {
            processor.processAsset("imp_asr_fail", asset, ActiveAsrKind.PIANISSIMO_DA, SpokenLanguage.DA, SpokenLanguage.ZH, 4)
        }.exceptionOrNull()
        assertTrue(asrErr is IllegalStateException)
        assertEquals(0, finished)
        assertEquals(2, released)
        assertEquals(EngineOwner.NONE, arbiter.currentOwner())
        assertEquals(Triple("imp_asr_fail", true, 1), abortedArgs)

        mode = "ok"
        call = 0
        val recovered = processor.processAsset("imp_recovered", asset, ActiveAsrKind.PIANISSIMO_DA, SpokenLanguage.DA, SpokenLanguage.ZH, 4)
        assertEquals(2, recovered.utteranceCount)
        assertEquals(1, finished)
    }

    @Test
    fun `safeDeleteUnreferencedCopy deletes only imported files strictly inside recordingsDir`() {
        val recordingsDir = tempFolder.newFolder("recordings")
        val outsideDir = tempFolder.newFolder("outside")

        val validImported = java.io.File(recordingsDir, "imported_abc.wav").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val nonImported = java.io.File(recordingsDir, "rec_existing.m4a").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val outsideImported = java.io.File(outsideDir, "imported_other.wav").apply { writeBytes(byteArrayOf(7, 8, 9)) }

        assertTrue(safeDeleteUnreferencedCopy(validImported, recordingsDir))
        assertFalse(validImported.exists())

        assertFalse(safeDeleteUnreferencedCopy(nonImported, recordingsDir))
        assertTrue(nonImported.exists())

        assertFalse(safeDeleteUnreferencedCopy(outsideImported, recordingsDir))
        assertTrue(outsideImported.exists())
    }

    @Test
    fun `handleImportedSessionAbort deletes empty session and marks partial session failed`() = runBlocking {
        // 1. Neither created nor exists -> deletes unreferenced copy only
        var deletedSession = 0
        var markedFailed = 0
        var deletedCopy = 0
        handleImportedSessionAbort(
            sessionId = "imp_none",
            sessionCreated = false,
            utteranceCount = 0,
            getSessionExists = { false },
            deleteSession = { deletedSession++ },
            markRecoveryFailed = { markedFailed++ },
            deleteUnreferencedCopy = { deletedCopy++; true }
        )
        assertEquals(0, deletedSession)
        assertEquals(0, markedFailed)
        assertEquals(1, deletedCopy)

        // 2. Empty session with sessionCreated=false but existing row -> deletes row and copy
        var rowPresent = true
        deletedSession = 0; markedFailed = 0; deletedCopy = 0
        handleImportedSessionAbort(
            sessionId = "imp_empty_existing",
            sessionCreated = false,
            utteranceCount = 0,
            getSessionExists = { rowPresent },
            deleteSession = { deletedSession++; rowPresent = false },
            markRecoveryFailed = { markedFailed++ },
            deleteUnreferencedCopy = { deletedCopy++; true }
        )
        assertEquals(1, deletedSession)
        assertEquals(0, markedFailed)
        assertEquals(1, deletedCopy)

        // 3. Empty session with sessionCreated=true -> deletes row and copy
        rowPresent = true
        deletedSession = 0; markedFailed = 0; deletedCopy = 0
        handleImportedSessionAbort(
            sessionId = "imp_empty_created",
            sessionCreated = true,
            utteranceCount = 0,
            getSessionExists = { rowPresent },
            deleteSession = { deletedSession++; rowPresent = false },
            markRecoveryFailed = { markedFailed++ },
            deleteUnreferencedCopy = { deletedCopy++; true }
        )
        assertEquals(1, deletedSession)
        assertEquals(0, markedFailed)
        assertEquals(1, deletedCopy)

        // 4. Partial utterances (>0) -> leaves endedAt null & marks recoveryState FAILED, keeps copy
        rowPresent = true
        deletedSession = 0; markedFailed = 0; deletedCopy = 0
        handleImportedSessionAbort(
            sessionId = "imp_partial",
            sessionCreated = true,
            utteranceCount = 2,
            getSessionExists = { rowPresent },
            deleteSession = { deletedSession++ },
            markRecoveryFailed = { markedFailed++ },
            deleteUnreferencedCopy = { deletedCopy++; true }
        )
        assertEquals(0, deletedSession)
        assertEquals(1, markedFailed)
        assertEquals(0, deletedCopy)
    }

    @Test
    fun `ensureImportSessionIdAvailable rejects duplicate override session id`() = runBlocking {
        val dupErr = runCatching {
            ensureImportSessionIdAvailable(
                sessionId = "imp_dup",
                hasOverride = true,
                sessionExists = { it == "imp_dup" }
            )
        }.exceptionOrNull()
        assertTrue(dupErr is IllegalArgumentException)
        assertEquals("Session already exists: imp_dup", dupErr?.message)

        // Non-override or unused override succeeds
        ensureImportSessionIdAvailable("imp_new", hasOverride = true, sessionExists = { false })
        ensureImportSessionIdAvailable("imp_dup", hasOverride = false, sessionExists = { true })
    }

    @Test
    fun `handleImportedSessionAbort preserves copy on DB query or delete failure`() = runBlocking {
        // 1. getSessionExists throws -> do NOT delete copy or session
        var deletedSession = 0
        var markedFailed = 0
        var deletedCopy = 0
        var deletedMeta = 0
        handleImportedSessionAbort(
            sessionId = "imp_exists_err",
            sessionCreated = false,
            utteranceCount = 0,
            getSessionExists = { throw IllegalStateException("DB locked") },
            deleteSession = { deletedSession++ },
            markRecoveryFailed = { markedFailed++ },
            deleteUnreferencedCopy = { deletedCopy++; true },
            getPersistedUtteranceCount = { 0 },
            deleteImportMetadata = { deletedMeta++; true }
        )
        assertEquals(0, deletedSession)
        assertEquals(0, markedFailed)
        assertEquals(0, deletedCopy)
        assertEquals(0, deletedMeta)

        // 2. getPersistedUtteranceCount throws while session exists -> mark FAILED, preserve copy & meta
        deletedSession = 0; markedFailed = 0; deletedCopy = 0; deletedMeta = 0
        handleImportedSessionAbort(
            sessionId = "imp_count_err",
            sessionCreated = true,
            utteranceCount = 0,
            getSessionExists = { true },
            deleteSession = { deletedSession++ },
            markRecoveryFailed = { markedFailed++ },
            deleteUnreferencedCopy = { deletedCopy++; true },
            getPersistedUtteranceCount = { throw IllegalStateException("count query failed") },
            deleteImportMetadata = { deletedMeta++; true }
        )
        assertEquals(0, deletedSession)
        assertEquals(1, markedFailed)
        assertEquals(0, deletedCopy)
        assertEquals(0, deletedMeta)

        // 3. DB already has persisted utterances (>0) even though local count is 0 -> preserve copy & mark FAILED
        deletedSession = 0; markedFailed = 0; deletedCopy = 0; deletedMeta = 0
        handleImportedSessionAbort(
            sessionId = "imp_db_nonempty",
            sessionCreated = true,
            utteranceCount = 0,
            getSessionExists = { true },
            deleteSession = { deletedSession++ },
            markRecoveryFailed = { markedFailed++ },
            deleteUnreferencedCopy = { deletedCopy++; true },
            getPersistedUtteranceCount = { 3 },
            deleteImportMetadata = { deletedMeta++; true }
        )
        assertEquals(0, deletedSession)
        assertEquals(1, markedFailed)
        assertEquals(0, deletedCopy)
        assertEquals(0, deletedMeta)

        // 4. deleteSession throws -> mark FAILED, preserve copy & meta
        deletedSession = 0; markedFailed = 0; deletedCopy = 0; deletedMeta = 0
        handleImportedSessionAbort(
            sessionId = "imp_del_err",
            sessionCreated = true,
            utteranceCount = 0,
            getSessionExists = { true },
            deleteSession = { throw IllegalStateException("delete failed") },
            markRecoveryFailed = { markedFailed++ },
            deleteUnreferencedCopy = { deletedCopy++; true },
            getPersistedUtteranceCount = { 0 },
            deleteImportMetadata = { deletedMeta++; true }
        )
        assertEquals(1, markedFailed)
        assertEquals(0, deletedCopy)
        assertEquals(0, deletedMeta)

        // 5. Post-delete getSessionExists throws -> do NOT delete copy or meta
        var existsCall = 0
        deletedSession = 0; markedFailed = 0; deletedCopy = 0; deletedMeta = 0
        handleImportedSessionAbort(
            sessionId = "imp_post_exists_err",
            sessionCreated = true,
            utteranceCount = 0,
            getSessionExists = {
                existsCall++
                if (existsCall == 1) true else throw IllegalStateException("post check failed")
            },
            deleteSession = { deletedSession++ },
            markRecoveryFailed = { markedFailed++ },
            deleteUnreferencedCopy = { deletedCopy++; true },
            getPersistedUtteranceCount = { 0 },
            deleteImportMetadata = { deletedMeta++; true }
        )
        assertEquals(1, deletedSession)
        assertEquals(0, deletedCopy)
        assertEquals(0, deletedMeta)

        // 6. Normal zero-utterance abort with confirmed DB count == 0 cleans session + meta + copy
        var rowPresent = true
        deletedSession = 0; markedFailed = 0; deletedCopy = 0; deletedMeta = 0
        handleImportedSessionAbort(
            sessionId = "imp_clean_abort",
            sessionCreated = true,
            utteranceCount = 0,
            getSessionExists = { rowPresent },
            deleteSession = { deletedSession++; rowPresent = false },
            markRecoveryFailed = { markedFailed++ },
            deleteUnreferencedCopy = { deletedCopy++; true },
            getPersistedUtteranceCount = { 0 },
            deleteImportMetadata = { deletedMeta++; true }
        )
        assertEquals(1, deletedSession)
        assertEquals(0, markedFailed)
        assertEquals(1, deletedMeta)
        assertEquals(1, deletedCopy)
    }

    @Test
    fun `upsertUtterance success followed by replacePinnedEntities failure reports utteranceCount 1`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val audioFile = tempFolder.newFile("imported_pin_fail.wav").apply { writeBytes(byteArrayOf(1, 2)) }
        val asset = ImportedAudioAsset(audioFile, "a".repeat(64), DecodedAudio(FloatArray(16_000), 16_000, 1_000L), "pin.wav", 2L)
        var abortedArgs: Triple<String, Boolean, Int>? = null
        var upserted = 0

        val processor = AudioFileImportProcessor(
            arbiter = arbiter,
            vadSegmenter = object : AudioImportVadSegmenter {
                override suspend fun detect(samples: FloatArray, sampleRate: Int): List<VadSegment> =
                    listOf(VadSegment(0L, 1_000L, FloatArray(16_000), 0L))
            },
            asrDecoder = object : AudioImportAsrDecoder {
                override suspend fun decode(kind: ActiveAsrKind, samples: FloatArray, sampleRate: Int, threads: Int): AsrDecodeResult =
                    AsrDecodeResult("Vi mødes kl. 09:00.", listOf("Vi mødes kl. 09:00."), 1_000L, 10.0, 0.01, 0.9f)
            },
            mtTranslator = object : AudioImportMtTranslator {
                override suspend fun translate(
                    sourceText: String,
                    targetLang: String,
                    sourceLang: SpokenLanguage,
                    glossary: List<MtGlossaryPair>,
                    cacheSessionId: String
                ): MtTranslationResult = MtTranslationResult("我们九点见。", 5, 4, 4.0, 8.0, 16.0, 20.0, false)
            },
            speakerExtractor = null,
            persistence = object : AudioImportPersistence {
                override suspend fun createImportedSession(
                    sessionId: String,
                    audioFile: java.io.File,
                    audioSha256Hex: String,
                    durationMs: Long,
                    title: String,
                    sourceLang: String,
                    targetLang: String,
                    glossarySnapshotJson: String,
                    originalFileName: String
                ) {}
                override suspend fun upsertSpeaker(speaker: SpeakerEntity) {}
                override suspend fun upsertUtterance(utterance: UtteranceEntity) { upserted++ }
                override suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>) {
                    throw IllegalStateException("pinned entity insert failed")
                }
                override suspend fun listDefaultGlossaryPairs(): List<MtGlossaryPair> = emptyList()
                override suspend fun finishImportedSession(sessionId: String, durationMs: Long) {}
            },
            onImportAborted = { sid, created, count -> abortedArgs = Triple(sid, created, count) }
        )

        val err = runCatching {
            processor.processAsset("imp_pin_fail", asset, ActiveAsrKind.PIANISSIMO_DA, SpokenLanguage.DA, SpokenLanguage.ZH, 4)
        }.exceptionOrNull()
        assertTrue(err is IllegalStateException)
        assertEquals(1, upserted)
        assertEquals(Triple("imp_pin_fail", true, 1), abortedArgs)
        assertEquals(EngineOwner.NONE, arbiter.currentOwner())
    }

    @Test
    fun `failure after first utterance keeps recoverable session and imported audio copy`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val recordingsDir = tempFolder.newFolder("recordings_a")
        val audioFile = java.io.File(recordingsDir, "imported_s_a.wav").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val asset = ImportedAudioAsset(audioFile, "a".repeat(64), DecodedAudio(FloatArray(16_000 * 3), 16_000, 3_000L), "a.wav", 4L)
        var sessionExists = false
        var endedAt: Long? = null
        var recoveryState = "NONE"
        val persistedUtterances = mutableListOf<UtteranceEntity>()
        var asrCall = 0

        val processor = AudioFileImportProcessor(
            arbiter = arbiter,
            vadSegmenter = object : AudioImportVadSegmenter {
                override suspend fun detect(samples: FloatArray, sampleRate: Int): List<VadSegment> = listOf(
                    VadSegment(0L, 1_000L, FloatArray(16_000), 0L),
                    VadSegment(1_200L, 2_200L, FloatArray(16_000), 19_200L)
                )
            },
            asrDecoder = object : AudioImportAsrDecoder {
                override suspend fun decode(kind: ActiveAsrKind, samples: FloatArray, sampleRate: Int, threads: Int): AsrDecodeResult {
                    asrCall++
                    if (asrCall == 2) throw IllegalStateException("second segment ASR boom")
                    return AsrDecodeResult("Godmorgen.", listOf("Godmorgen."), 1_000L, 10.0, 0.01, 0.9f)
                }
            },
            mtTranslator = object : AudioImportMtTranslator {
                override suspend fun translate(
                    sourceText: String,
                    targetLang: String,
                    sourceLang: SpokenLanguage,
                    glossary: List<MtGlossaryPair>,
                    cacheSessionId: String
                ): MtTranslationResult = MtTranslationResult("早上好。", 4, 3, 3.0, 6.0, 12.0, 20.0, false)
            },
            speakerExtractor = null,
            persistence = object : AudioImportPersistence {
                override suspend fun createImportedSession(
                    sessionId: String,
                    audioFile: java.io.File,
                    audioSha256Hex: String,
                    durationMs: Long,
                    title: String,
                    sourceLang: String,
                    targetLang: String,
                    glossarySnapshotJson: String,
                    originalFileName: String
                ) {
                    sessionExists = true
                    endedAt = null
                }
                override suspend fun upsertSpeaker(speaker: SpeakerEntity) {}
                override suspend fun upsertUtterance(utterance: UtteranceEntity) { persistedUtterances += utterance }
                override suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>) {}
                override suspend fun listDefaultGlossaryPairs(): List<MtGlossaryPair> = emptyList()
                override suspend fun finishImportedSession(sessionId: String, durationMs: Long) { endedAt = 3_000L }
            },
            onImportAborted = { sid, created, uttCount ->
                handleImportedSessionAbort(
                    sessionId = sid,
                    sessionCreated = created,
                    utteranceCount = uttCount,
                    getSessionExists = { sessionExists },
                    deleteSession = { sessionExists = false; persistedUtterances.clear() },
                    markRecoveryFailed = { recoveryState = "FAILED" },
                    deleteUnreferencedCopy = { safeDeleteUnreferencedCopy(audioFile, recordingsDir) },
                    getPersistedUtteranceCount = { persistedUtterances.size }
                )
            }
        )

        val err = runCatching {
            processor.processAsset("imp_recover_a", asset, ActiveAsrKind.PIANISSIMO_DA, SpokenLanguage.DA, SpokenLanguage.ZH, 4)
        }.exceptionOrNull()
        assertTrue(err is IllegalStateException)
        assertEquals("second segment ASR boom", err?.message)
        assertTrue(sessionExists)
        assertEquals(null, endedAt)
        assertEquals("FAILED", recoveryState)
        assertEquals(1, persistedUtterances.size)
        assertTrue("Imported audio copy must be kept for recovery", audioFile.exists())
        assertEquals(EngineOwner.NONE, arbiter.currentOwner())
    }

    @Test
    fun `session delete failure during zero-utterance abort preserves original exception and audio copy`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val recordingsDir = tempFolder.newFolder("recordings_b")
        val audioFile = java.io.File(recordingsDir, "imported_s_b.wav").apply { writeBytes(byteArrayOf(5, 6, 7)) }
        val asset = ImportedAudioAsset(audioFile, "b".repeat(64), DecodedAudio(FloatArray(16_000), 16_000, 1_000L), "b.wav", 3L)
        var sessionExists = true
        var markedFailed = false

        val processor = AudioFileImportProcessor(
            arbiter = arbiter,
            vadSegmenter = object : AudioImportVadSegmenter {
                override suspend fun detect(samples: FloatArray, sampleRate: Int): List<VadSegment> =
                    listOf(VadSegment(0L, 1_000L, FloatArray(16_000), 0L))
            },
            asrDecoder = object : AudioImportAsrDecoder {
                override suspend fun decode(kind: ActiveAsrKind, samples: FloatArray, sampleRate: Int, threads: Int): AsrDecodeResult =
                    throw IllegalStateException("original ASR error")
            },
            mtTranslator = object : AudioImportMtTranslator {
                override suspend fun translate(
                    sourceText: String,
                    targetLang: String,
                    sourceLang: SpokenLanguage,
                    glossary: List<MtGlossaryPair>,
                    cacheSessionId: String
                ): MtTranslationResult = error("should not run")
            },
            speakerExtractor = null,
            persistence = object : AudioImportPersistence {
                override suspend fun createImportedSession(
                    sessionId: String,
                    audioFile: java.io.File,
                    audioSha256Hex: String,
                    durationMs: Long,
                    title: String,
                    sourceLang: String,
                    targetLang: String,
                    glossarySnapshotJson: String,
                    originalFileName: String
                ) { sessionExists = true }
                override suspend fun upsertSpeaker(speaker: SpeakerEntity) {}
                override suspend fun upsertUtterance(utterance: UtteranceEntity) {}
                override suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>) {}
                override suspend fun listDefaultGlossaryPairs(): List<MtGlossaryPair> = emptyList()
                override suspend fun finishImportedSession(sessionId: String, durationMs: Long) {}
            },
            onImportAborted = { sid, created, uttCount ->
                handleImportedSessionAbort(
                    sessionId = sid,
                    sessionCreated = created,
                    utteranceCount = uttCount,
                    getSessionExists = { sessionExists },
                    deleteSession = { throw RuntimeException("SQLite disk full on delete") },
                    markRecoveryFailed = { markedFailed = true },
                    deleteUnreferencedCopy = { safeDeleteUnreferencedCopy(audioFile, recordingsDir) },
                    getPersistedUtteranceCount = { 0 }
                )
            }
        )

        val err = runCatching {
            processor.processAsset("imp_del_fail_b", asset, ActiveAsrKind.PIANISSIMO_DA, SpokenLanguage.DA, SpokenLanguage.ZH, 4)
        }.exceptionOrNull()
        assertTrue(err is IllegalStateException)
        assertEquals("original ASR error", err?.message)
        assertTrue(markedFailed)
        assertTrue(sessionExists)
        assertTrue("Imported audio copy must NOT be deleted when session delete fails", audioFile.exists())
        assertEquals(EngineOwner.NONE, arbiter.currentOwner())
    }

    @Test
    fun `cancellation releases arbiter cleanly without deleting persisted utterances`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val recordingsDir = tempFolder.newFolder("recordings_c")
        val audioFile = java.io.File(recordingsDir, "imported_s_c.wav").apply { writeBytes(byteArrayOf(9, 8, 7)) }
        val asset = ImportedAudioAsset(audioFile, "c".repeat(64), DecodedAudio(FloatArray(16_000 * 3), 16_000, 3_000L), "c.wav", 3L)
        var sessionExists = false
        var recoveryState = "NONE"
        val persistedUtterances = mutableListOf<UtteranceEntity>()
        var asrCall = 0

        val processor = AudioFileImportProcessor(
            arbiter = arbiter,
            vadSegmenter = object : AudioImportVadSegmenter {
                override suspend fun detect(samples: FloatArray, sampleRate: Int): List<VadSegment> = listOf(
                    VadSegment(0L, 1_000L, FloatArray(16_000), 0L),
                    VadSegment(1_200L, 2_200L, FloatArray(16_000), 19_200L)
                )
            },
            asrDecoder = object : AudioImportAsrDecoder {
                override suspend fun decode(kind: ActiveAsrKind, samples: FloatArray, sampleRate: Int, threads: Int): AsrDecodeResult {
                    asrCall++
                    if (asrCall == 2) throw CancellationException("user cancelled import")
                    return AsrDecodeResult("Hej.", listOf("Hej."), 1_000L, 10.0, 0.01, 0.9f)
                }
            },
            mtTranslator = object : AudioImportMtTranslator {
                override suspend fun translate(
                    sourceText: String,
                    targetLang: String,
                    sourceLang: SpokenLanguage,
                    glossary: List<MtGlossaryPair>,
                    cacheSessionId: String
                ): MtTranslationResult = MtTranslationResult("你好。", 3, 2, 2.0, 5.0, 10.0, 20.0, false)
            },
            speakerExtractor = null,
            persistence = object : AudioImportPersistence {
                override suspend fun createImportedSession(
                    sessionId: String,
                    audioFile: java.io.File,
                    audioSha256Hex: String,
                    durationMs: Long,
                    title: String,
                    sourceLang: String,
                    targetLang: String,
                    glossarySnapshotJson: String,
                    originalFileName: String
                ) { sessionExists = true }
                override suspend fun upsertSpeaker(speaker: SpeakerEntity) {}
                override suspend fun upsertUtterance(utterance: UtteranceEntity) { persistedUtterances += utterance }
                override suspend fun replacePinnedEntities(sessionId: String, utteranceId: String, entities: List<DanishEntity>) {}
                override suspend fun listDefaultGlossaryPairs(): List<MtGlossaryPair> = emptyList()
                override suspend fun finishImportedSession(sessionId: String, durationMs: Long) {}
            },
            onImportAborted = { sid, created, uttCount ->
                handleImportedSessionAbort(
                    sessionId = sid,
                    sessionCreated = created,
                    utteranceCount = uttCount,
                    getSessionExists = { sessionExists },
                    deleteSession = { sessionExists = false; persistedUtterances.clear() },
                    markRecoveryFailed = { recoveryState = "FAILED" },
                    deleteUnreferencedCopy = { safeDeleteUnreferencedCopy(audioFile, recordingsDir) },
                    getPersistedUtteranceCount = { persistedUtterances.size }
                )
            }
        )

        val err = runCatching {
            processor.processAsset("imp_cancel_c", asset, ActiveAsrKind.PIANISSIMO_DA, SpokenLanguage.DA, SpokenLanguage.ZH, 4)
        }.exceptionOrNull()
        assertTrue(err is CancellationException)
        assertEquals(EngineOwner.NONE, arbiter.currentOwner())
        assertTrue(sessionExists)
        assertEquals("FAILED", recoveryState)
        assertEquals(1, persistedUtterances.size)
        assertTrue(audioFile.exists())
        val nextLease = arbiter.tryAcquire(EngineOwner.LIVE_SESSION)
        assertTrue("Arbiter must be acquirable immediately after cancellation", nextLease != null)
        arbiter.release(nextLease)
    }

    @Test
    fun `short audio under 8s does not pad slow replay slice and preserves exact duration`() {
        val fiveSecSamples = FloatArray(16_000 * 5) { idx -> if (idx % 2 == 0) 0.1f else -0.1f }
        val sliced = com.dkapp.audio.AudioFileImportDecoder.sliceSlowReplayWindow(
            samples = fiveSecSamples,
            anchorMs = 5_000L,
            windowMs = 8_000L,
            sampleRate = 16_000
        )
        assertEquals(16_000 * 5, sliced.size)
        assertTrue("Audio shorter than 8s must stay < 8s", sliced.size < 16_000 * 8)
    }
}
