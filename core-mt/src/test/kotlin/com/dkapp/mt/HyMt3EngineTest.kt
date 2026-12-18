package com.dkapp.mt

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HyMt3EngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeBridge : NativeLlamaBridge {
        var warmupCalls = 0
        var translateCalls = mutableListOf<Pair<String, Boolean>>()
        var failNextWithError: String? = null
        var throwInOnToken: RuntimeException? = null
        var throwInOnMetrics: RuntimeException? = null

        override fun nativeInit(modelPath: String, nCtx: Int, nThreads: Int): Long = 42L
        override fun nativeSetThreads(handle: Long, nThreads: Int) {}
        override fun nativeWarmupPrefix(handle: Long, prefix: String): Double {
            warmupCalls++
            return 10.0
        }

        override fun nativeTranslate(
            handle: Long,
            promptOrSuffix: String,
            usePrefixCache: Boolean,
            maxTokens: Int,
            sink: TranslateSink
        ) {
            translateCalls += promptOrSuffix to usePrefixCache
            throwInOnToken?.let { ex ->
                throwInOnToken = null
                sink.onToken("partial")
                throw ex
            }
            val err = failNextWithError
            if (err != null) {
                failNextWithError = null
                sink.onMetrics(10, 0, 1.0, 1.0, 0.0, 0.0, "", err)
                return
            }
            throwInOnMetrics?.let { ex ->
                throwInOnMetrics = null
                throw ex
            }
            sink.onMetrics(10, 5, 1.0, 2.0, 3.0, 50.0, "你好", null)
        }

        override fun nativeRelease(handle: Long) {}
        override fun nativeTrimMemory() {}
    }

    @Test
    fun `warmedPrefix is cleared on native error, callback exception and raw prompt`() = runBlocking {
        val model = tempFolder.newFile("fake.gguf").apply { writeBytes(ByteArray(2048) { 1 }) }
        val bridge = FakeBridge()
        val engine = HyMt3Engine(bridge)
        engine.load(model, nCtx = 1024, nThreads = 2)

        // 1. 首次成功复用缓存 -> warmedPrefix 保留
        val r1 = engine.translate("Hej verden", HyMt3PromptBuilder.TARGET_CHINESE, sourceLang = SpokenLanguage.DA, usePrefixCache = true)
        assertTrue(r1.usedPrefixCache)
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
        assertTrue(r3.usedPrefixCache)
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
        engine.translate("Vi mødes halv otte og betaler tres kr.", HyMt3PromptBuilder.TARGET_CHINESE, sourceLang = SpokenLanguage.DA, glossary = glossary, usePrefixCache = false)
        assertTrue(bridge.translateCalls.last().first.endsWith("Vi mødes kl. 07:30 og betaler 60 kr."))
        assertEquals(1, lemmaCalls)
        assertEquals(1, exonymCalls)

        engine.translate("Vi mødes halv otte og betaler tres kr.", HyMt3PromptBuilder.TARGET_ENGLISH, sourceLang = SpokenLanguage.DA, glossary = glossary, usePrefixCache = false)
        assertTrue(bridge.translateCalls.last().first.endsWith("Vi mødes kl. 07:30 og betaler 60 kr."))
    }
}
