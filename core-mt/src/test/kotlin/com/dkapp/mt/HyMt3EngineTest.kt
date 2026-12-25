package com.dkapp.mt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HyMt3EngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun liveTextBelongsOnlyToItsRequestAndHidesSplitControlMarkers() {
        val preview = LiveTranslationText()
        val pending = LiveTranslationText()
        preview("会议")
        assertEquals("会议", preview.text.value)
        assertEquals("", pending.text.value)
        pending("会议持续")
        preview("将持续两个小时。")
        pending("两个小时。")
        assertEquals("会议将持续两个小时。", preview.text.value)
        assertEquals("会议持续两个小时。", pending.text.value)
        for (marker in listOf("<｜hy_place▁holder▁no▁2｜>", "<｜hy_Assistant｜>", "<|eos|>", "<|extra_0|>", "<|startoftext|>")) {
            marker.forEach { part ->
                pending(part.toString())
                assertEquals("会议持续两个小时。", pending.text.value)
            }
        }
    }

    @Test
    fun liveTextDoesNotFreezeAfterLiteralLessThanSplitAcrossChunks() {
        val live = LiveTranslationText()
        live("decodeMs ")
        assertEquals("decodeMs", live.text.value)
        live("<")
        assertEquals("decodeMs", live.text.value)
        live(" ")
        assertEquals("decodeMs <", live.text.value)
        live("300 ")
        assertEquals("decodeMs < 300", live.text.value)
        live("ms")
        assertEquals("decodeMs < 300 ms", live.text.value)
    }

    private class FakeBridge : NativeLlamaBridge {
        var warmupCalls = 0
        var warmedPrefixes = mutableListOf<String>()
        var lastInputReuse = false
        var translateCalls = mutableListOf<Pair<String, Boolean>>()
        var failNextWithError: String? = null
        var throwInOnToken: RuntimeException? = null
        var throwInOnMetrics: RuntimeException? = null
        var throwInWarmup: RuntimeException? = null
        var initCalls = 0
        var lastCtx = 0
        var releaseCalls = 0
        val setThreadsCalls = mutableListOf<Int>()
        var throwInSetThreads: RuntimeException? = null
        var nextWarmupMs: Double? = null
        var nextCachedTokens: Int? = null
        var nextCacheResultOverride: Int? = null
        var simulateFallbackOnce = false
        var nextPromptTokens = 10
        var candidate = "你好"

        override fun nativeInit(modelPath: String, nCtx: Int, nThreads: Int): Long {
            lastCtx = nCtx
            initCalls++
            return 42L + initCalls
        }
        override fun nativeSetThreads(handle: Long, nThreads: Int) {
            throwInSetThreads?.let { ex ->
                throwInSetThreads = null
                throw ex
            }
            setThreadsCalls += nThreads
        }
        private var pending = false
        override fun nativeWarmupPrefix(handle: Long, prefix: String, prepareOnly: Boolean): Double {
            pending = prepareOnly
            warmupCalls++
            warmedPrefixes += prefix
            throwInWarmup?.let { ex ->
                throwInWarmup = null
                throw ex
            }
            val override = nextWarmupMs
            if (override != null) {
                nextWarmupMs = null
                return override
            }
            return 10.0
        }

        override fun nativeTranslateScoped(
            handle: Long,
            promptOrSuffix: String,
            usePrefixCache: Boolean,
            inputReuse: IntArray?,
            maxTokens: Int,
            sink: TranslateSink
        ): Int {
            lastInputReuse = inputReuse != null
            translateCalls += promptOrSuffix to usePrefixCache
            throwInOnToken?.let { ex ->
                throwInOnToken = null
                sink.onToken("partial")
                throw ex
            }
            val err = failNextWithError
            if (err != null) {
                failNextWithError = null
                sink.onMetrics(nextPromptTokens, 0, 1.0, 1.0, 0.0, 0.0, "", err)
                return 0
            }
            throwInOnMetrics?.let { ex ->
                throwInOnMetrics = null
                throw ex
            }
            val override = nextCacheResultOverride
            if (override != null) {
                nextCacheResultOverride = null
                pending = false
                nextCachedTokens = null
                sink.onToken(candidate)
                sink.onMetrics(nextPromptTokens, 5, 1.0, 2.0, 3.0, 50.0, candidate, null)
                return override
            }
            val fallback = simulateFallbackOnce
            if (fallback) {
                simulateFallbackOnce = false
            }
            val reused = when {
                !usePrefixCache || fallback -> 0
                pending -> -1
                else -> nextCachedTokens ?: 24
            }
            pending = false
            nextCachedTokens = null
            sink.onToken(candidate)
            sink.onMetrics(nextPromptTokens, 5, 1.0, 2.0, 3.0, 50.0, candidate, null)
            return reused
        }

        override fun nativeRelease(handle: Long) {
            releaseCalls++
        }
        override fun nativeTrimMemory() {}
    }

    @Test
    fun onlyLiveNamedSingleLanguageMayExtendInput() = runBlocking {
        val model = tempFolder.newFile("bridge.gguf").apply { writeBytes(byteArrayOf(1)) }
        val bridge = FakeBridge()
        val engine = HyMt3Engine(bridge)
        engine.load(model)
        val source = "Toget er 15 minutter forsinket."
        suspend fun live(scope: String?, lang: SpokenLanguage? = SpokenLanguage.DA, cache: Boolean = true) =
            engine.translate(source, sourceLang = lang, usePrefixCache = cache,
                cacheSessionId = scope, reuseLiveInput = true)
        for (scope in listOf(null, "", "   ")) {
            live(scope)
            assertFalse(bridge.lastInputReuse)
        }
        for (lang in listOf(null, SpokenLanguage.ZH_EN_AUTO)) {
            live("meeting-1", lang)
            assertFalse(bridge.lastInputReuse)
        }
        live("meeting-1", cache = false)
        assertFalse(bridge.lastInputReuse)
        live("meeting-1")
        assertTrue(bridge.lastInputReuse)
        bridge.nextCacheResultOverride = -1
        assertEquals("INVALID_CODE", live("meeting-1").cachePath)
        assertEquals("SEED", live("meeting-1").cachePath)
        engine.translateWithRawPrompt(source)
        assertFalse(bridge.lastInputReuse)
        assertEquals("SEED", live("meeting-1").cachePath)
        engine.release()
    }

    @Test
    fun weekReviewDoesNotLeakOrPreventTheNextTranslation() = runBlocking {
        val model = tempFolder.newFile("bridge.gguf").apply { writeBytes(byteArrayOf(1)) }
        val bridge = FakeBridge()
        val engine = HyMt3Engine(bridge)
        engine.load(model)
        val published = mutableListOf<String>()
        val source = "Vi mødes i uge toogfyrre."
        bridge.candidate = "我们在 24 号见面。"
        try {
            engine.translate(source, sourceLang = SpokenLanguage.DA, cacheSessionId = "meeting-1", reuseLiveInput = true) { published.add(it) }
            error("Expected manual review")
        } catch (e: WeekReviewRequired) {
            assertEquals("WEEK_LABEL", e.reason)
        }
        assertFalse(bridge.lastInputReuse)
        assertTrue(published.isEmpty())
        bridge.candidate = "我们在第 42 周见面。"
        val next = engine.translate(source, sourceLang = SpokenLanguage.DA, cacheSessionId = "meeting-1", reuseLiveInput = true) { published.add(it) }
        assertFalse(bridge.lastInputReuse)
        assertTrue(next.usedPrefixCache)
        assertEquals(listOf(bridge.candidate), published)
        engine.release()
    }

    @Test
    fun `warmedPrefix is cleared on native error, callback exception and raw prompt`() = runBlocking {
        val model = tempFolder.newFile("fake.gguf").apply { writeBytes(ByteArray(2048) { 1 }) }
        val bridge = FakeBridge()
        val engine = HyMt3Engine(bridge)
        engine.load(model, nCtx = 1024, nThreads = 2)

        // 1. 首次完整预填充建立缓存 -> warmedPrefix 保留
        val r1 = engine.translate("Hej verden", HyMt3PromptBuilder.TARGET_CHINESE, sourceLang = SpokenLanguage.DA, usePrefixCache = true)
        assertFalse(r1.usedPrefixCache)
        assertEquals(1, bridge.warmupCalls)

        // 2. 第二次同语向命中缓存 -> 不重新 warmup
        val r2 = engine.translate("God dag", HyMt3PromptBuilder.TARGET_CHINESE, sourceLang = SpokenLanguage.DA, usePrefixCache = true)
        assertTrue(r2.usedPrefixCache)
        assertEquals(1, bridge.warmupCalls)

        // 3. 原生错误 -> 必须清空 warmedPrefix，下次重试必须重新 warmup
        bridge.failNextWithError = "Decode 解码失败 (rc=-1)"
        var caught = false
        try {
            engine.translate("Fejl", HyMt3PromptBuilder.TARGET_CHINESE, sourceLang = SpokenLanguage.DA, usePrefixCache = true)
        } catch (_: IllegalStateException) {
            caught = true
        }
        assertTrue(caught)
        val r3 = engine.translate("Prøv igen", HyMt3PromptBuilder.TARGET_CHINESE, sourceLang = SpokenLanguage.DA, usePrefixCache = true)
        assertFalse(r3.usedPrefixCache)
        assertEquals(2, bridge.warmupCalls)

        // 4. onToken 回调抛错 -> 必须清空 warmedPrefix，下次重试重新 warmup
        bridge.throwInOnToken = RuntimeException("ui closed")
        caught = false
        try {
            engine.translate(
                "Boom",
                HyMt3PromptBuilder.TARGET_CHINESE,
                sourceLang = SpokenLanguage.DA,
                usePrefixCache = true,
                onTokenStream = { error("not used") }
            )
        } catch (_: RuntimeException) {
            caught = true
        }
        assertTrue(caught)
        engine.translate("After boom", HyMt3PromptBuilder.TARGET_CHINESE, sourceLang = SpokenLanguage.DA, usePrefixCache = true)
        assertEquals(3, bridge.warmupCalls)

        // 5. translateWithRawPrompt -> 必须清空 warmedPrefix
        val rawRes = engine.translateWithRawPrompt("RAW PROMPT")
        assertFalse(rawRes.usedPrefixCache)
        engine.translate("After raw", HyMt3PromptBuilder.TARGET_CHINESE, sourceLang = SpokenLanguage.DA, usePrefixCache = true)
        assertEquals(4, bridge.warmupCalls)
    }

    @Test
    fun `danish prenorm lemma resolver and exonym lookup run strictly for DA source`() = runBlocking {
        val model = tempFolder.newFile("fake_lang.gguf").apply { writeBytes(ByteArray(2048) { 1 }) }
        val bridge = FakeBridge()
        var lemmaCalls = 0
        var exonymCalls = 0
        val engine = HyMt3Engine(bridge)
        engine.glossaryLemmaResolver = GlossaryHitFilter.LemmaResolver { forms ->
            lemmaCalls++
            forms.associateWith { setOf(it) }
        }
        engine.exonymLookup = GlossaryHitFilter.ExonymLookup {
            exonymCalls++
            emptyMap()
        }
        engine.load(model, nCtx = 1024, nThreads = 2)

        val glossary = listOf(MtGlossaryPair("hund", "狗"))

        // EN / ZH / null 均不得触发丹麦语预处理、词形还原与 exonym 查询
        engine.translate("Douglas firs halv otte", HyMt3PromptBuilder.TARGET_CHINESE, sourceLang = SpokenLanguage.EN, glossary = glossary, usePrefixCache = false)
        assertFalse(bridge.lastInputReuse)
        assertTrue(bridge.translateCalls.last().first.endsWith("Douglas firs halv otte"))
        engine.translate("halv otte 下午", HyMt3PromptBuilder.TARGET_ENGLISH, sourceLang = SpokenLanguage.ZH, glossary = glossary, usePrefixCache = false)
        assertTrue(bridge.translateCalls.last().first.endsWith("halv otte 下午"))
        engine.translate("halv otte Douglas firs", HyMt3PromptBuilder.TARGET_CHINESE, sourceLang = null, glossary = glossary, usePrefixCache = false)
        assertTrue(bridge.translateCalls.last().first.endsWith("halv otte Douglas firs"))
        assertEquals(0, lemmaCalls)
        assertEquals(0, exonymCalls)

        // DA -> DA 同样不改写
        engine.translate("halv otte tres", HyMt3PromptBuilder.TARGET_DANISH, sourceLang = SpokenLanguage.DA, glossary = glossary, usePrefixCache = false)
        assertTrue(bridge.translateCalls.last().first.endsWith("halv otte tres"))

        // DA -> ZH / DA -> EN 精确执行一次预处理；DA -> ZH 才调 lemma/exonym
        bridge.candidate = "我们 07:30 见面，支付 60 克朗。"
        engine.translate("Vi mødes halv otte og betaler tres kr.", HyMt3PromptBuilder.TARGET_CHINESE, sourceLang = SpokenLanguage.DA, glossary = glossary, usePrefixCache = false)
        assertTrue(bridge.translateCalls.last().first.endsWith("Vi mødes kl. 07:30 og betaler 60 kr."))
        assertEquals(1, lemmaCalls)
        assertEquals(1, exonymCalls)

        bridge.candidate = "We meet at 07:30 and pay 60 kroner."
        engine.translate("Vi mødes halv otte og betaler tres kr.", HyMt3PromptBuilder.TARGET_ENGLISH, sourceLang = SpokenLanguage.DA, glossary = glossary, usePrefixCache = false)
        assertTrue(bridge.translateCalls.last().first.endsWith("Vi mødes kl. 07:30 og betaler 60 kr."))
    }

    @Test
    fun `bridge glossary prefix cache reuses repeated exact prefix and isolates key dimensions`() = runBlocking {
        // 注：此处使用 FakeBridge 仅验证前缀缓存协议与失效逻辑，不代表实际设备性能。
        val model = tempFolder.newFile("fake_bridge.gguf").apply { writeBytes(ByteArray(2048) { 1 }) }
        val bridge = FakeBridge()
        val engine = HyMt3Engine(bridge)
        engine.load(model, nCtx = 1024, nThreads = 2)

        val storebaelt = MtGlossaryPair("Storebæltsbroen", "大贝尔特桥")
        val oresund = MtGlossaryPair("Øresundsbroen", "厄勒海峡大桥")
        val glossary = listOf(storebaelt, oresund)
        val emptyPrefix = HyMt3PromptBuilder.buildStaticPrefix(HyMt3PromptBuilder.TARGET_CHINESE, emptyList(), SpokenLanguage.DA)
        val storebaeltPrefix = HyMt3PromptBuilder.buildStaticPrefix(HyMt3PromptBuilder.TARGET_CHINESE, listOf(storebaelt), SpokenLanguage.DA)
        val oresundPrefix = HyMt3PromptBuilder.buildStaticPrefix(HyMt3PromptBuilder.TARGET_CHINESE, listOf(oresund), SpokenLanguage.DA)
        val orderABPrefix = HyMt3PromptBuilder.buildStaticPrefix(HyMt3PromptBuilder.TARGET_CHINESE, listOf(storebaelt, oresund), SpokenLanguage.DA)
        val orderBAPrefix = HyMt3PromptBuilder.buildStaticPrefix(HyMt3PromptBuilder.TARGET_CHINESE, listOf(oresund, storebaelt), SpokenLanguage.DA)

        // 1. warmupPrefix 必须保持空术语通用预热，不得注入未命中术语
        engine.warmupPrefix(HyMt3PromptBuilder.TARGET_CHINESE, glossary, sourceLang = SpokenLanguage.DA)
        assertEquals(1, bridge.warmupCalls)
        assertEquals(emptyPrefix, bridge.warmedPrefixes.last())
        assertFalse(bridge.warmedPrefixes.last().contains("Storebæltsbroen"))

        // 2. 首个空术语请求可借用通用预热，完成后绑定至 meeting-1，后续 meeting-2 不得跨会话复用
        bridge.nextPromptTokens = 6
        bridge.nextCachedTokens = 18
        val empty1 = engine.translate(
            sourceText = "God morgen",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA,
            glossary = glossary,
            usePrefixCache = true,
            cacheSessionId = "meeting-1"
        )
        assertEquals(1, bridge.warmupCalls)
        assertTrue(empty1.usedPrefixCache)
        assertEquals(18, empty1.cachedPrefixTokens)
        assertEquals(6, empty1.promptTokens)
        assertEquals(0.0, empty1.prefixWarmupMs, 0.0)
        assertEquals(emptyPrefix + "God morgen", bridge.translateCalls.last().first)

        val empty2 = engine.translate(
            sourceText = "God dag",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA,
            glossary = glossary,
            usePrefixCache = true,
            cacheSessionId = "meeting-2"
        )
        assertEquals(2, bridge.warmupCalls)
        assertFalse(empty2.usedPrefixCache)
        assertEquals(0, empty2.cachedPrefixTokens)
        assertEquals(10.0, empty2.prefixWarmupMs, 0.0)

        // 3. 同一有效桥名重复翻译：首次按完整输入建缓存，二次直接复用且始终传递完整前缀+源句
        val src1 = "Storebæltsbroen er lukket på grund af blæst."
        val src2 = "Storebæltsbroen åbner igen."
        bridge.nextPromptTokens = 12
        bridge.nextCachedTokens = 30
        val b1 = engine.translate(
            sourceText = src1,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA,
            glossary = glossary,
            usePrefixCache = true,
            cacheSessionId = "meeting-1"
        )
        assertEquals(3, bridge.warmupCalls)
        assertEquals(storebaeltPrefix, bridge.warmedPrefixes.last())
        assertEquals(storebaeltPrefix + src1, bridge.translateCalls.last().first)
        assertTrue(bridge.translateCalls.last().second)
        assertFalse(b1.usedPrefixCache)
        assertEquals(1, b1.injectedGlossaryTerms)
        assertEquals(0, b1.cachedPrefixTokens)
        assertEquals(12, b1.promptTokens)
        assertEquals(10.0, b1.prefixWarmupMs, 0.0)

        bridge.nextPromptTokens = 7
        bridge.nextCachedTokens = 30
        val b2 = engine.translate(
            sourceText = src2,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA,
            glossary = glossary,
            usePrefixCache = true,
            cacheSessionId = "meeting-1"
        )
        assertEquals(3, bridge.warmupCalls)
        assertEquals(storebaeltPrefix + src2, bridge.translateCalls.last().first)
        assertTrue(bridge.translateCalls.last().second)
        assertTrue(b2.usedPrefixCache)
        assertEquals(1, b2.injectedGlossaryTerms)
        assertEquals(30, b2.cachedPrefixTokens)
        assertEquals(7, b2.promptTokens)
        assertEquals(0.0, b2.prefixWarmupMs, 0.0)

        // 4. 切换桥名 -> 失配并预热对应精确前缀
        val oresundSrc = "Øresundsbroen har lang kø."
        engine.translate(
            sourceText = oresundSrc,
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA,
            glossary = glossary,
            usePrefixCache = true,
            cacheSessionId = "meeting-1"
        )
        assertEquals(4, bridge.warmupCalls)
        assertEquals(oresundPrefix, bridge.warmedPrefixes.last())
        assertEquals(oresundPrefix + oresundSrc, bridge.translateCalls.last().first)

        // 5. 术语出现顺序变化 -> 前缀不同，必须重新预热
        val orderAB = "Storebæltsbroen og Øresundsbroen er åbne."
        val orderBA = "Øresundsbroen og Storebæltsbroen er åbne."
        engine.translate(orderAB, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true, cacheSessionId = "meeting-1")
        assertEquals(5, bridge.warmupCalls)
        assertEquals(orderABPrefix, bridge.warmedPrefixes.last())
        engine.translate(orderBA, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true, cacheSessionId = "meeting-1")
        assertEquals(6, bridge.warmupCalls)
        assertEquals(orderBAPrefix, bridge.warmedPrefixes.last())

        // 6. 同桥名译文变更 -> 失配重新预热
        val editedGlossary = listOf(MtGlossaryPair("Storebæltsbroen", "大贝尔特大桥"))
        val editedPrefix = HyMt3PromptBuilder.buildStaticPrefix(HyMt3PromptBuilder.TARGET_CHINESE, editedGlossary, SpokenLanguage.DA)
        engine.translate(src2, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true, cacheSessionId = "meeting-1")
        assertEquals(7, bridge.warmupCalls)
        engine.translate(src2, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, editedGlossary, usePrefixCache = true, cacheSessionId = "meeting-1")
        assertEquals(8, bridge.warmupCalls)
        assertEquals(editedPrefix, bridge.warmedPrefixes.last())

        // 7. 同桥名跨会话（meeting-1 -> meeting-2 -> 默认 null 作用域）禁止复用；默认作用域内连续调用可复用
        engine.translate(src2, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, editedGlossary, usePrefixCache = true, cacheSessionId = "meeting-2")
        assertEquals(9, bridge.warmupCalls)
        engine.translate(src2, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, editedGlossary, usePrefixCache = true, cacheSessionId = null, reuseLiveInput = true)
        assertFalse(bridge.lastInputReuse)
        assertEquals(10, bridge.warmupCalls)
        engine.translate(src1, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, editedGlossary, usePrefixCache = true)
        assertEquals(10, bridge.warmupCalls)

        // 8. 同前缀不同源语（DA -> EN -> null）禁止复用；不同目标语言（ZH -> EN）重新预热
        engine.translate(src1, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.EN, editedGlossary, usePrefixCache = true)
        assertEquals(11, bridge.warmupCalls)
        engine.translate(src1, HyMt3PromptBuilder.TARGET_CHINESE, null, editedGlossary, usePrefixCache = true)
        assertEquals(12, bridge.warmupCalls)
        engine.translate(src1, HyMt3PromptBuilder.TARGET_ENGLISH, SpokenLanguage.DA, editedGlossary, usePrefixCache = true)
        assertEquals(13, bridge.warmupCalls)
    }

    @Test
    fun `prefix cache invalidates on warmup failure, fallback, disable, reload, cancel, metrics error and raw`() = runBlocking {
        // 注：此处使用 FakeBridge 仅验证回退与失效行为，不代表实际设备性能。
        val modelA = tempFolder.newFile("fake_a.gguf").apply { writeBytes(ByteArray(2048) { 1 }) }
        val modelB = tempFolder.newFile("fake_b.gguf").apply { writeBytes(ByteArray(2048) { 2 }) }
        val bridge = FakeBridge()
        val engine = HyMt3Engine(bridge)
        engine.load(modelA, nCtx = 1024, nThreads = 2)

        val storebaelt = MtGlossaryPair("Storebæltsbroen", "大贝尔特桥")
        val glossary = listOf(storebaelt)
        val expectedPrefix = HyMt3PromptBuilder.buildStaticPrefix(HyMt3PromptBuilder.TARGET_CHINESE, glossary, SpokenLanguage.DA)
        val src = "Storebæltsbroen er åben."

        // 先建立有效桥名缓存
        val initRes = engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true)
        assertEquals(1, bridge.warmupCalls)
        assertFalse(initRes.usedPrefixCache)

        // 1. 显式预热失败不得保留旧状态
        bridge.nextWarmupMs = -3.0
        var caught = false
        try {
            engine.warmupPrefix(HyMt3PromptBuilder.TARGET_CHINESE)
        } catch (_: IllegalStateException) {
            caught = true
        }
        assertTrue(caught)
        assertEquals(2, bridge.warmupCalls)
        engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true)
        assertEquals(3, bridge.warmupCalls)

        // 2. JNI 回退（返回 0）必须如实报告未复用并清空缓存状态，下次重试重新预热
        bridge.simulateFallbackOnce = true
        bridge.nextPromptTokens = 35
        val fallbackRes = engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true)
        assertFalse(fallbackRes.usedPrefixCache)
        assertEquals(0, fallbackRes.cachedPrefixTokens)
        assertEquals(35, fallbackRes.promptTokens)
        assertEquals(3, bridge.warmupCalls)
        assertEquals(expectedPrefix + src, bridge.translateCalls.last().first)

        val afterFallback = engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true)
        assertEquals(4, bridge.warmupCalls)
        assertFalse(afterFallback.usedPrefixCache)
        assertEquals(10.0, afterFallback.prefixWarmupMs, 0.0)

        // 3. 禁用缓存（usePrefixCache = false）仍传完整前缀+源句并清空已有缓存
        val disabledRes = engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = false)
        assertFalse(disabledRes.usedPrefixCache)
        assertEquals(0, disabledRes.cachedPrefixTokens)
        assertEquals(0.0, disabledRes.prefixWarmupMs, 0.0)
        assertEquals(expectedPrefix + src, bridge.translateCalls.last().first)
        assertFalse(bridge.translateCalls.last().second)

        // 4. translate 内预热失败（如模板不支持 -4.0）不抛错，安全走完整无复用路径
        bridge.nextWarmupMs = -4.0
        val warmupFailRes = engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true)
        assertEquals(5, bridge.warmupCalls)
        assertFalse(warmupFailRes.usedPrefixCache)
        assertEquals(0, warmupFailRes.cachedPrefixTokens)
        assertEquals(0.0, warmupFailRes.prefixWarmupMs, 0.0)
        assertEquals(expectedPrefix + src, bridge.translateCalls.last().first)
        assertFalse(bridge.translateCalls.last().second)

        // 5. 模型重载清空缓存
        engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true)
        assertEquals(6, bridge.warmupCalls)
        engine.load(modelB, nCtx = 1024, nThreads = 2)
        engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true)
        assertEquals(7, bridge.warmupCalls)

        // 6. 取消（CancellationException）清空缓存
        bridge.throwInOnToken = CancellationException("cancelled")
        var cancelled = false
        try {
            engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true)
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true)
        assertEquals(8, bridge.warmupCalls)

        // 7. onMetrics 异常清空缓存
        bridge.throwInOnMetrics = RuntimeException("metrics boom")
        var metricsErr = false
        try {
            engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true)
        } catch (_: RuntimeException) {
            metricsErr = true
        }
        assertTrue(metricsErr)
        engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true)
        assertEquals(9, bridge.warmupCalls)

        // 8. raw 路径不复用、报告 0 缓存并清空缓存
        val rawPrompt = "RAW Øresundsbroen prompt"
        val rawRes = engine.translateWithRawPrompt(rawPrompt)
        assertFalse(rawRes.usedPrefixCache)
        assertEquals(0, rawRes.cachedPrefixTokens)
        assertEquals(0.0, rawRes.prefixWarmupMs, 0.0)
        assertEquals(rawPrompt, bridge.translateCalls.last().first)
        assertFalse(bridge.translateCalls.last().second)
        engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true)
        assertEquals(10, bridge.warmupCalls)
    }

    @Test
    fun `comparable timing and cache path labels reflect hit seed miss disabled raw empty and week`() = runBlocking {
        val model = tempFolder.newFile("fake_timing.gguf").apply { writeBytes(ByteArray(2048) { 1 }) }
        val bridge = FakeBridge()
        val engine = HyMt3Engine(bridge)
        engine.load(model, nCtx = 2048, nThreads = 3)

        val storebaelt = MtGlossaryPair("Storebæltsbroen", "大贝尔特桥")
        val glossary = listOf(storebaelt)

        val emptyRes = engine.translate("   ", HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, cacheSessionId = "meeting-1")
        assertEquals("EMPTY", emptyRes.cachePath)
        assertEquals(3, emptyRes.threadCount)
        assertNull(emptyRes.firstCallbackMs)
        assertTrue(emptyRes.gateWaitMs >= 0.0)
        assertTrue(emptyRes.wallTotalMs >= 0.0)

        engine.warmupPrefix(HyMt3PromptBuilder.TARGET_CHINESE, sourceLang = SpokenLanguage.DA)
        val genericHit = engine.translate(
            sourceText = "God morgen",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA,
            glossary = glossary,
            usePrefixCache = true,
            cacheSessionId = "meeting-1",
            onTokenStream = {}
        )
        assertEquals("HIT_GENERIC", genericHit.cachePath)
        assertTrue(genericHit.usedPrefixCache)
        assertEquals(3, genericHit.threadCount)
        assertTrue(genericHit.prepareMs >= 0.0)
        assertTrue(genericHit.wallTotalMs >= 0.0)
        assertNotNull(genericHit.firstCallbackMs)

        val seedRes = engine.translate(
            sourceText = "Storebæltsbroen er lukket på grund af blæst.",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA,
            glossary = glossary,
            usePrefixCache = true,
            cacheSessionId = "meeting-1",
            reuseLiveInput = true
        )
        assertTrue(bridge.lastInputReuse)
        assertEquals("SEED", seedRes.cachePath)
        assertFalse(seedRes.usedPrefixCache)
        assertEquals(0, seedRes.cachedPrefixTokens)
        assertEquals(10.0, seedRes.prefixWarmupMs, 0.0)
        assertNull(seedRes.firstCallbackMs)

        val hitRes = engine.translate(
            sourceText = "Storebæltsbroen åbner igen.",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA,
            glossary = glossary,
            usePrefixCache = true,
            cacheSessionId = "meeting-1"
        )
        assertFalse(bridge.lastInputReuse)
        assertEquals(0, hitRes.additionalCachedTokens)
        assertEquals("HIT", hitRes.cachePath)
        assertTrue(hitRes.usedPrefixCache)
        assertEquals(24, hitRes.cachedPrefixTokens)
        assertEquals(0.0, hitRes.prefixWarmupMs, 0.0)

        bridge.simulateFallbackOnce = true
        val missRes = engine.translate(
            sourceText = "Storebæltsbroen åbner igen.",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA,
            glossary = glossary,
            usePrefixCache = true,
            cacheSessionId = "meeting-1"
        )
        assertEquals("MISS_FALLBACK", missRes.cachePath)
        assertFalse(missRes.usedPrefixCache)
        assertEquals(0, missRes.cachedPrefixTokens)

        val disabledRes = engine.translate(
            sourceText = "Storebæltsbroen åbner igen.",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA,
            glossary = glossary,
            usePrefixCache = false,
            cacheSessionId = "meeting-1"
        )
        assertEquals("DISABLED", disabledRes.cachePath)
        assertFalse(disabledRes.usedPrefixCache)
        assertEquals(0.0, disabledRes.prefixWarmupMs, 0.0)

        bridge.nextWarmupMs = -4.0
        val warmupFailRes = engine.translate(
            sourceText = "Storebæltsbroen åbner igen.",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA,
            glossary = glossary,
            usePrefixCache = true,
            cacheSessionId = "meeting-1"
        )
        assertEquals("WARMUP_FAILED", warmupFailRes.cachePath)
        assertFalse(warmupFailRes.usedPrefixCache)
        assertEquals(0.0, warmupFailRes.prefixWarmupMs, 0.0)

        engine.setThreads(2)
        bridge.throwInSetThreads = RuntimeException("set threads failed")
        var threadErr = false
        try {
            engine.setThreads(4)
        } catch (_: RuntimeException) {
            threadErr = true
        }
        assertTrue(threadErr)

        val rawRes = engine.translateWithRawPrompt("RAW Øresundsbroen prompt", onTokenStream = {})
        assertEquals("RAW", rawRes.cachePath)
        assertEquals(2, rawRes.threadCount)
        assertNotNull(rawRes.firstCallbackMs)

        val published = mutableListOf<String>()
        val display = LiveTranslationText()
        bridge.candidate = "我们在 24 号见面。"
        var weekRejected = false
        try {
            engine.translate(
                sourceText = "Vi mødes i uge toogfyrre.",
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                sourceLang = SpokenLanguage.DA,
                cacheSessionId = "meeting-1",
                onTokenStream = { display(it); published.add(it) }
            )
        } catch (_: WeekReviewRequired) {
            weekRejected = true
        }
        assertTrue(weekRejected)
        assertTrue(published.isEmpty())
        assertEquals("", display.text.value)

        bridge.candidate = "我们在第 42 周见面。"
        val weekOk = engine.translate(
            sourceText = "Vi mødes i uge toogfyrre.",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA,
            cacheSessionId = "meeting-1",
            onTokenStream = { display(it); published.add(it) }
        )
        assertEquals(weekOk.translatedText, display.text.value)
        assertEquals("HIT", weekOk.cachePath)
        assertEquals(2, weekOk.threadCount)
        assertNotNull(weekOk.firstCallbackMs)
        assertEquals(listOf("我们在第 42 周见面。"), published)
    }

    @Test
    fun `explicit Danish amounts buffer live stream until verified and track false friend hints separately`() = runBlocking {
        val model = tempFolder.newFile("fake_amt.gguf").apply { writeBytes(ByteArray(2048) { 1 }) }
        val bridge = FakeBridge()
        val engine = HyMt3Engine(bridge)
        engine.load(model, nCtx = 2048, nThreads = 2)

        val published = mutableListOf<String>()
        bridge.candidate = "价格是95克朗。"
        val mismatchErr = runCatching {
            engine.translate(
                sourceText = "En bolle koster 94 kr.",
                targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
                sourceLang = SpokenLanguage.DA,
                glossary = emptyList(),
                usePrefixCache = false,
                onTokenStream = { published.add(it) }
            )
        }.exceptionOrNull()
        assertTrue(mismatchErr is NumberReviewRequired)
        assertEquals("AMOUNT_MISMATCH", (mismatchErr as NumberReviewRequired).reason)
        assertTrue("onTokenStream must receive zero pieces on AMOUNT_MISMATCH", published.isEmpty())

        bridge.candidate = "一个小圆面包价格是94丹麦克朗。"
        val ok = engine.translate(
            sourceText = "En bolle koster 94 kr.",
            targetLang = HyMt3PromptBuilder.TARGET_CHINESE,
            sourceLang = SpokenLanguage.DA,
            glossary = emptyList(),
            usePrefixCache = false,
            onTokenStream = { published.add(it) }
        )
        assertEquals(0, ok.injectedGlossaryTerms)
        assertEquals(1, ok.injectedFalseFriendHints)
        assertEquals(listOf(bridge.candidate), published)
    }

    @Test
    fun `unexpected native cache return codes fail closed and invalidate warmedPrefix`() = runBlocking {
        val model = tempFolder.newFile("fake_codes.gguf").apply { writeBytes(ByteArray(2048) { 1 }) }
        val bridge = FakeBridge()
        val engine = HyMt3Engine(bridge)
        engine.load(model, nCtx = 2048, nThreads = 3)

        val glossary = listOf(MtGlossaryPair("Øresundsbroen", "厄勒海峡大桥"))
        val src = "Øresundsbroen har lang kø."

        bridge.nextCacheResultOverride = -2
        val badNeg = engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true, cacheSessionId = "P8-tablet")
        assertEquals("INVALID_CODE", badNeg.cachePath)
        assertFalse(badNeg.usedPrefixCache)
        assertEquals(0, badNeg.cachedPrefixTokens)
        assertEquals(1, bridge.warmupCalls)

        // !alreadyWarm 时返回 > 0 违背 prepareOnly 协议，必须 fail-closed 并重新预热
        bridge.nextCacheResultOverride = 24
        val badColdHit = engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true, cacheSessionId = "P8-tablet")
        assertEquals("INVALID_CODE", badColdHit.cachePath)
        assertFalse(badColdHit.usedPrefixCache)
        assertEquals(0, badColdHit.cachedPrefixTokens)
        assertEquals(2, bridge.warmupCalls)

        val recovered = engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true, cacheSessionId = "P8-tablet")
        assertEquals("SEED", recovered.cachePath)
        assertEquals(3, bridge.warmupCalls)
    }

    @Test
    fun `load invalidates handle and prefix cache when nCtx or file changes and reuses otherwise`() = runBlocking {
        val model = tempFolder.newFile("fake_reload.gguf").apply { writeBytes(ByteArray(2048) { 1 }) }
        val bridge = FakeBridge()
        val engine = HyMt3Engine(bridge)
        val glossary = listOf(MtGlossaryPair("Storebæltsbroen", "大贝尔特桥"))
        val src = "Storebæltsbroen er åben."

        engine.load(model, nCtx = 2048, nThreads = 2)
        assertEquals(1, bridge.initCalls)
        assertEquals(0, bridge.releaseCalls)

        val first = engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true, cacheSessionId = "meeting-1")
        assertEquals("SEED", first.cachePath)
        assertEquals(1, bridge.warmupCalls)

        assertEquals(0.0, engine.load(model, nCtx = 2048, nThreads = 2), 0.0)
        assertEquals(1, bridge.initCalls)
        assertEquals(0, bridge.releaseCalls)
        val hitSame = engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true, cacheSessionId = "meeting-1")
        assertEquals("HIT", hitSame.cachePath)
        assertEquals(1, bridge.warmupCalls)

        assertEquals(0.0, engine.load(model, nCtx = 2048, nThreads = 3), 0.0)
        assertEquals(1, bridge.initCalls)
        assertEquals(0, bridge.releaseCalls)
        assertEquals(listOf(3), bridge.setThreadsCalls)
        val hitThreads = engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true, cacheSessionId = "meeting-1")
        assertEquals("HIT", hitThreads.cachePath)
        assertEquals(3, hitThreads.threadCount)
        assertEquals(1, bridge.warmupCalls)

        engine.load(model, nCtx = 1024, nThreads = 3)
        assertEquals(2, bridge.initCalls)
        assertEquals(1, bridge.releaseCalls)
        val afterCtx = engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true, cacheSessionId = "meeting-1")
        assertEquals("SEED", afterCtx.cachePath)
        assertEquals(2, bridge.warmupCalls)

        model.writeBytes(ByteArray(4096) { 2 })
        engine.load(model, nCtx = 1024, nThreads = 3)
        assertEquals(3, bridge.initCalls)
        assertEquals(2, bridge.releaseCalls)
        val afterFileChange = engine.translate(src, HyMt3PromptBuilder.TARGET_CHINESE, SpokenLanguage.DA, glossary, usePrefixCache = true, cacheSessionId = "meeting-1")
        assertEquals("SEED", afterFileChange.cachePath)
        assertEquals(3, bridge.warmupCalls)

        engine.load(model, nCtx = 256)
        assertEquals(512, bridge.lastCtx)
        assertEquals(0.0, engine.load(model, nCtx = 512), 0.0)
        assertEquals(4, bridge.initCalls)
    }

    @Test
    fun `translateWithRawPrompt supports Plan B whole-meeting summary lifecycle with nCtx 4096`() = runBlocking {
        val bridge = FakeBridge()
        val summaryPayload = """{"conclusions":[{"id":"c1","text":"批准计划。","polarity":"AFFIRMATIVE","certainty":"CONFIRMED","sourceUtteranceIds":["u1"]}],"actionItems":[],"withdrawnItems":[],"openQuestions":[]}"""
        bridge.candidate = summaryPayload
        val engine = HyMt3Engine(bridge)
        val model = java.io.File.createTempFile("hymt3_planb_test", ".gguf").apply {
            deleteOnExit()
            writeBytes(ByteArray(2048) { 7 })
        }

        engine.load(model, nCtx = 4096, nThreads = 4)
        assertEquals(4096, bridge.lastCtx)
        assertTrue(engine.isLoaded())

        val result = engine.translateWithRawPrompt(
            fullPrompt = "生成整场会议摘要 JSON",
            maxTokens = 1024,
            priorityHigh = false
        )
        assertEquals("RAW", result.cachePath)
        assertFalse(result.usedPrefixCache)
        assertEquals(summaryPayload, result.translatedText)

        engine.release()
        engine.trimNativeMemory()
        assertFalse(engine.isLoaded())
        assertEquals(1, bridge.releaseCalls)
    }
}
