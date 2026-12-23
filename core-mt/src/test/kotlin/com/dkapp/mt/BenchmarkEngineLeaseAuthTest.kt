package com.dkapp.mt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 使用真实生产引擎与仲裁器（modelFileProvider 计数后返回 null，止于原生加载之前），
 * 区分锁前提前拒绝（guard=0, provider=0）、锁内复查拒绝（guard=1, provider=0）与可达锁内加载点（guard=1, provider=1）。
 */
class BenchmarkEngineLeaseAuthTest {

    private class ProbeCounters {
        val guard = AtomicInteger(0)
        val provider = AtomicInteger(0)

        fun snapshot(): Pair<Int, Int> = guard.get() to provider.get()

        inline fun assertDelta(
            label: String,
            expectedGuard: Int,
            expectedProvider: Int,
            block: () -> Unit
        ) {
            val (g0, p0) = snapshot()
            block()
            val (g1, p1) = snapshot()
            assertEquals("$label guard delta", expectedGuard, g1 - g0)
            assertEquals("$label provider delta", expectedProvider, p1 - p0)
        }
    }

    private fun newGemma(
        arbiter: EngineExclusiveArbiter,
        counters: ProbeCounters,
        isRecording: () -> Boolean = { false },
        onGuard: () -> Unit = {},
        onProvider: () -> File? = { null }
    ) = GemmaEmbeddingEngine(
        modelFileProvider = {
            counters.provider.incrementAndGet()
            onProvider()
        },
        isRecordingActiveProvider = isRecording,
        idleUnloadMs = 0L,
        onBeforeLoadGuard = {
            counters.guard.incrementAndGet()
            onGuard()
        },
        isAllowedToRunProvider = { arbiter.isAllowedForAuxiliary(it) }
    )

    private fun newOcr(
        arbiter: EngineExclusiveArbiter,
        counters: ProbeCounters,
        isRecording: () -> Boolean = { false },
        onGuard: () -> Unit = {},
        onProvider: () -> File? = { null }
    ) = XiaomiOcrEngine(
        modelFileProvider = {
            counters.provider.incrementAndGet()
            onProvider()
        },
        mmprojFileProvider = { null },
        isRecordingActiveProvider = isRecording,
        idleUnloadMs = 0L,
        onBeforeLoadGuard = {
            counters.guard.incrementAndGet()
            onGuard()
        },
        isAllowedToRunExtraProvider = { arbiter.isAllowedForAuxiliary(it) }
    )

    @Test
    fun `Valid BENCHMARK lease reaches in-lock provider while external calls are rejected early`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val gCnt = ProbeCounters()
        val oCnt = ProbeCounters()
        val gemma = newGemma(arbiter, gCnt)
        val ocr = newOcr(arbiter, oCnt)

        val lease = arbiter.tryAcquire(EngineOwner.BENCHMARK)!!
        assertTrue(arbiter.isExclusiveNonLiveActive())
        assertTrue(arbiter.isHeldByBenchmark(lease))

        // 外部无租约调用提前拒绝（embedDocument 始终走普通无租约入口）
        gCnt.assertDelta("ext gemma ensureLoaded", 0, 0) { assertTrue(gemma.ensureLoaded() == -1.0) }
        gCnt.assertDelta("ext gemma embedQuery", 0, 0) { assertNull(gemma.embedQuery("退瓶子押金")) }
        gCnt.assertDelta("ext gemma embedDocument", 0, 0) { assertNull(gemma.embedDocument("pant", "flaskeautomat")) }
        assertFalse(ocr.isAllowedToRunVlm())
        oCnt.assertDelta("ext ocr ensureLoaded", 0, 0) { assertTrue(ocr.ensureLoaded() == -1.0) }
        oCnt.assertDelta("ext ocr recognizeRgb", 0, 0) { assertNull(ocr.recognizeRgb(ByteArray(3), 1, 1, 256)) }

        // 本轮真实 BENCHMARK 租约逐个入口可达锁内 modelFileProvider（返回 null 止于 JNI 前）
        gCnt.assertDelta("auth gemma ensureLoaded", 1, 1) { assertTrue(gemma.ensureLoaded(lease) == -1.0) }
        gCnt.assertDelta("auth gemma embedQuery q1", 1, 1) { assertNull(gemma.embedQuery("退瓶子押金", benchmarkLease = lease)) }
        gCnt.assertDelta("auth gemma embedQuery q2", 1, 1) { assertNull(gemma.embedQuery("看病黄卡", benchmarkLease = lease)) }
        assertTrue(ocr.isAllowedToRunVlm(lease))
        oCnt.assertDelta("auth ocr ensureLoaded", 1, 1) { assertTrue(ocr.ensureLoaded(lease) == -1.0) }
        oCnt.assertDelta("auth ocr recognizeRgb", 1, 1) { assertNull(ocr.recognizeRgb(ByteArray(3), 1, 1, 256, lease)) }

        arbiter.release(lease)
        assertFalse(arbiter.isHeldByBenchmark(lease))
    }

    @Test
    fun `Forged copied cross-arbiter expired non-current and non-benchmark leases are rejected even when idle`() = runBlocking {
        val arbiter1 = EngineExclusiveArbiter()
        val arbiter2 = EngineExclusiveArbiter()
        val gCnt = ProbeCounters()
        val oCnt = ProbeCounters()
        val gemma = newGemma(arbiter1, gCnt)
        val ocr = newOcr(arbiter1, oCnt)

        val round1 = arbiter1.tryAcquire(EngineOwner.BENCHMARK)!!
        val otherSameToken = arbiter2.tryAcquire(EngineOwner.BENCHMARK)!!
        assertEquals(round1.owner, otherSameToken.owner)
        assertEquals(round1.token, otherSameToken.token)
        val forged = EngineLease(EngineOwner.BENCHMARK, round1.token)
        val copied = round1.copy()

        // 确认原 isHeldBy 仅比对 token 的既有语义未变
        assertTrue(arbiter1.isHeldBy(forged))
        assertFalse(arbiter1.isHeldByBenchmark(null))

        val invalidInRound1 = listOf(forged, copied, otherSameToken)
        for (bad in invalidInRound1) {
            assertFalse(arbiter1.isHeldByBenchmark(bad))
            gCnt.assertDelta("bad r1 gemma load", 0, 0) { assertTrue(gemma.ensureLoaded(bad) == -1.0) }
            gCnt.assertDelta("bad r1 gemma query", 0, 0) { assertNull(gemma.embedQuery("退瓶子押金", benchmarkLease = bad)) }
            assertFalse(ocr.isAllowedToRunVlm(bad))
            oCnt.assertDelta("bad r1 ocr load", 0, 0) { assertTrue(ocr.ensureLoaded(bad) == -1.0) }
            oCnt.assertDelta("bad r1 ocr rgb", 0, 0) { assertNull(ocr.recognizeRgb(ByteArray(3), 1, 1, 256, bad)) }
        }

        // 释放后进入空闲态：过期/假冒/复制/跨仲裁器授权仍全部拒绝
        arbiter1.release(round1)
        assertEquals(EngineOwner.NONE, arbiter1.currentOwner())
        for (bad in invalidInRound1 + round1) {
            gCnt.assertDelta("idle bad gemma load", 0, 0) { assertTrue(gemma.ensureLoaded(bad) == -1.0) }
            gCnt.assertDelta("idle bad gemma query", 0, 0) { assertNull(gemma.embedQuery("看病黄卡", benchmarkLease = bad)) }
            assertFalse(ocr.isAllowedToRunVlm(bad))
            oCnt.assertDelta("idle bad ocr rgb", 0, 0) { assertNull(ocr.recognizeRgb(ByteArray(3), 1, 1, 256, bad)) }
        }

        // 新一轮 round2 仅放行 round2，不放行上一轮 round1
        val round2 = arbiter1.tryAcquire(EngineOwner.BENCHMARK)!!
        gCnt.assertDelta("stale r1 during r2", 0, 0) { assertTrue(gemma.ensureLoaded(round1) == -1.0) }
        gCnt.assertDelta("valid r2", 1, 1) { assertTrue(gemma.ensureLoaded(round2) == -1.0) }
        oCnt.assertDelta("stale r1 ocr during r2", 0, 0) { assertNull(ocr.recognizeRgb(ByteArray(3), 1, 1, 256, round1)) }
        oCnt.assertDelta("valid r2 ocr", 1, 1) { assertNull(ocr.recognizeRgb(ByteArray(3), 1, 1, 256, round2)) }

        // 转移给 CATCH_UP 后两张租约均不能通过 BENCHMARK 门控
        val transferred = arbiter1.tryTransferToCatchUp(round2)!!
        gCnt.assertDelta("transferred old r2", 0, 0) { assertTrue(gemma.ensureLoaded(round2) == -1.0) }
        gCnt.assertDelta("transferred catchUp", 0, 0) { assertTrue(gemma.ensureLoaded(transferred) == -1.0) }
        arbiter1.release(transferred)

        // LIVE_SESSION / CATCH_UP / REFINE_7B 租约均不得作为 BENCHMARK 授权
        for (owner in listOf(EngineOwner.LIVE_SESSION, EngineOwner.CATCH_UP, EngineOwner.REFINE_7B)) {
            val l = arbiter1.tryAcquire(owner)!!
            gCnt.assertDelta("$owner gemma", 0, 0) { assertTrue(gemma.ensureLoaded(l) == -1.0) }
            assertFalse(ocr.isAllowedToRunVlm(l))
            oCnt.assertDelta("$owner ocr", 0, 0) { assertTrue(ocr.ensureLoaded(l) == -1.0) }
            arbiter1.release(l)
        }

        // 默认未配置仲裁器门控时：无租约放行，传入非空租约拒绝
        val defG = GemmaEmbeddingEngine(modelFileProvider = { gCnt.provider.incrementAndGet(); null }, idleUnloadMs = 0L)
        val defO = XiaomiOcrEngine(modelFileProvider = { oCnt.provider.incrementAndGet(); null }, mmprojFileProvider = { null }, idleUnloadMs = 0L)
        gCnt.assertDelta("default gemma non-null", 0, 0) { assertTrue(defG.ensureLoaded(round2) == -1.0) }
        gCnt.assertDelta("default gemma null", 0, 1) { assertTrue(defG.ensureLoaded() == -1.0) }
        oCnt.assertDelta("default ocr non-null", 0, 0) { assertTrue(defO.ensureLoaded(round2) == -1.0) }
        oCnt.assertDelta("default ocr null", 0, 1) { assertTrue(defO.ensureLoaded() == -1.0) }

        arbiter2.release(otherSameToken)
    }

    @Test
    fun `Revocation during guard and concurrent mutex wait are blocked by in-lock recheck`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val gCnt = ProbeCounters()
        val oCnt = ProbeCounters()
        var recording = false
        var guardHook: () -> Unit = {}
        val gemma = newGemma(arbiter, gCnt, isRecording = { recording }, onGuard = { guardHook() })
        val ocr = newOcr(arbiter, oCnt, isRecording = { recording }, onGuard = { guardHook() })

        // 1. 锁前通过、guard 期间撤销/替换/开始录音 -> 锁内复查拒绝（guard=1, provider=0）
        val l1 = arbiter.tryAcquire(EngineOwner.BENCHMARK)!!
        var replacement: EngineLease? = null
        guardHook = {
            arbiter.release(l1)
            replacement = arbiter.tryAcquire(EngineOwner.BENCHMARK)
        }
        gCnt.assertDelta("recheck gemma load replaced", 1, 0) { assertTrue(gemma.ensureLoaded(l1) == -1.0) }
        arbiter.release(replacement)

        val l2 = arbiter.tryAcquire(EngineOwner.BENCHMARK)!!
        guardHook = { arbiter.release(l2) }
        gCnt.assertDelta("recheck gemma query released", 1, 0) { assertNull(gemma.embedQuery("退瓶子押金", benchmarkLease = l2)) }

        val l3 = arbiter.tryAcquire(EngineOwner.BENCHMARK)!!
        guardHook = { arbiter.release(l3) }
        oCnt.assertDelta("recheck ocr load released", 1, 0) { assertTrue(ocr.ensureLoaded(l3) == -1.0) }

        val l4 = arbiter.tryAcquire(EngineOwner.BENCHMARK)!!
        guardHook = { recording = true }
        oCnt.assertDelta("recheck ocr rgb recording", 1, 0) { assertNull(ocr.recognizeRgb(ByteArray(3), 1, 1, 256, l4)) }
        recording = false
        arbiter.release(l4)

        // 2. 并发持锁期间状态切换：通过可取消带超时信号协调（不使用 delay）
        val holdStarted = CompletableDeferred<Unit>()
        val holdRelease = CountDownLatch(1)
        val waiterGuardDone = CompletableDeferred<Unit>()
        val cCnt = ProbeCounters()
        val concurrentArbiter = EngineExclusiveArbiter()
        var holderActive = true
        val concurrentGemma = newGemma(
            concurrentArbiter,
            cCnt,
            onGuard = {
                if (!holderActive) {
                    waiterGuardDone.complete(Unit)
                }
            },
            onProvider = {
                if (holderActive) {
                    holderActive = false
                    holdStarted.complete(Unit)
                    holdRelease.await(3, TimeUnit.SECONDS)
                }
                null
            }
        )

        val benchLease = concurrentArbiter.tryAcquire(EngineOwner.BENCHMARK)!!
        val holder = async(Dispatchers.Default) { concurrentGemma.embedQuery("退瓶子押金", benchmarkLease = benchLease) }
        withTimeout(3_000L) { holdStarted.await() }

        // 持锁且 BENCHMARK 活跃期间，外部无租约请求立即在锁前被拒绝
        assertNull(concurrentGemma.embedDocument("pant", "flaskeautomat"))
        assertNull(concurrentGemma.embedQuery("看病黄卡"))

        // 另一持有同轮租约的并发请求等待互斥锁；放锁前撤销租约 -> 锁内复查拒绝
        val waiter = async(Dispatchers.Default) { concurrentGemma.embedQuery("看病黄卡", benchmarkLease = benchLease) }
        withTimeout(3_000L) { waiterGuardDone.await() }
        concurrentArbiter.release(benchLease)
        holdRelease.countDown()

        assertNull(withTimeout(3_000L) { holder.await() })
        assertNull(withTimeout(3_000L) { waiter.await() })
        // guard: holder(1) + waiter(1) = 2；provider: 仅 holder(1)，waiter 被锁内复查拦下
        assertEquals(2, cCnt.guard.get())
        assertEquals(1, cCnt.provider.get())
    }

    @Test
    fun `Recording catch-up 7B and normal idle protections remain intact`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val gCnt = ProbeCounters()
        val oCnt = ProbeCounters()
        var recording = false
        val gemma = newGemma(arbiter, gCnt, isRecording = { recording })
        val ocr = newOcr(arbiter, oCnt, isRecording = { recording })

        // 空闲无租约正常可达
        gCnt.assertDelta("idle gemma load", 1, 1) { assertTrue(gemma.ensureLoaded() == -1.0) }
        gCnt.assertDelta("idle gemma query", 1, 1) { assertNull(gemma.embedQuery("退瓶子押金")) }
        gCnt.assertDelta("idle gemma doc", 1, 1) { assertNull(gemma.embedDocument("pant", "flaskeautomat")) }
        assertTrue(ocr.isAllowedToRunVlm())
        oCnt.assertDelta("idle ocr rgb", 1, 1) { assertNull(ocr.recognizeRgb(ByteArray(3), 1, 1, 256)) }

        // 录音态：Gemma 仍放行（2 核），Xiaomi-OCR-0 阻断
        val live = arbiter.tryAcquire(EngineOwner.LIVE_SESSION)!!
        recording = true
        gCnt.assertDelta("live gemma query", 1, 1) { assertNull(gemma.embedQuery("看病黄卡")) }
        assertFalse(ocr.isAllowedToRunVlm())
        oCnt.assertDelta("live ocr rgb", 0, 0) { assertNull(ocr.recognizeRgb(ByteArray(3), 1, 1, 256)) }
        arbiter.release(live)
        recording = false

        // 补处理 CATCH_UP：无租约仍放行，BENCHMARK 不能抢占
        val catchUp = arbiter.tryAcquire(EngineOwner.CATCH_UP)!!
        assertNull(arbiter.tryAcquire(EngineOwner.BENCHMARK))
        gCnt.assertDelta("catchUp gemma query", 1, 1) { assertNull(gemma.embedQuery("退瓶子押金")) }
        assertTrue(ocr.isAllowedToRunVlm())
        arbiter.release(catchUp)

        // 7B 精校：两引擎无租约均阻断
        val refine = arbiter.tryAcquire(EngineOwner.REFINE_7B)!!
        gCnt.assertDelta("7b gemma load", 0, 0) { assertTrue(gemma.ensureLoaded() == -1.0) }
        gCnt.assertDelta("7b gemma query", 0, 0) { assertNull(gemma.embedQuery("退瓶子押金")) }
        assertFalse(ocr.isAllowedToRunVlm())
        oCnt.assertDelta("7b ocr load", 0, 0) { assertTrue(ocr.ensureLoaded() == -1.0) }
        oCnt.assertDelta("7b ocr rgb", 0, 0) { assertNull(ocr.recognizeRgb(ByteArray(3), 1, 1, 256)) }
        arbiter.release(refine)

        // 防御纵深：若录音为 true，即使持有 BENCHMARK 租约也阻断 Xiaomi-OCR-0
        val bench = arbiter.tryAcquire(EngineOwner.BENCHMARK)!!
        recording = true
        assertFalse(ocr.isAllowedToRunVlm(bench))
        oCnt.assertDelta("recording overrides bench ocr", 0, 0) { assertNull(ocr.recognizeRgb(ByteArray(3), 1, 1, 256, bench)) }
        arbiter.release(bench)
    }
}
