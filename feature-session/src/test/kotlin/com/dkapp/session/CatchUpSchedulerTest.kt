package com.dkapp.session

import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.EngineOwner
import com.dkapp.mt.LiveAcquireResult
import com.dkapp.mt.SpokenLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CatchUpSchedulerTest {

    @Test
    fun `exit check race barrier never strands concurrently enqueued request`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val beforeSecondCheck = CompletableDeferred<Unit>()
            val secondEnqueued = CompletableDeferred<Unit>()
            val checkCount = AtomicInteger(0)
            val processed = CopyOnWriteArrayList<String>()

            val scheduler = CatchUpScheduler(
                scope = scope,
                dispatcher = Dispatchers.Default,
                canRunAny = { true },
                isEligible = { true },
                runRequest = { _, req ->
                    processed += req.sessionId
                    CatchUpRunOutcome.DONE
                }
            )
            scheduler.onBeforeExitCheck = {
                if (checkCount.incrementAndGet() == 2) {
                    // 旧消费者已完成第一次任务，正处于退出检查前窗口
                    beforeSecondCheck.complete(Unit)
                    secondEnqueued.await()
                }
            }

            scheduler.enqueueAndStart("s1")
            withTimeout(3_000L) { beforeSecondCheck.await() }
            // 在旧消费者准备退出窗口内插入 s2
            scheduler.enqueueAndStart("s2")
            secondEnqueued.complete(Unit)

            withTimeout(3_000L) {
                while (processed.size < 2 || scheduler.executionState() != CatchUpExecutionState.IDLE) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(listOf("s1", "s2"), processed.toList())
            assertEquals(0, scheduler.pendingCount())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `concurrent multi-caller enqueue never launches duplicate consumers`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val activeNow = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val processed = Collections.synchronizedSet(mutableSetOf<String>())
            val startGate = CountDownLatch(1)

            val scheduler = CatchUpScheduler(
                scope = scope,
                dispatcher = Dispatchers.Default,
                canRunAny = { true },
                isEligible = { true },
                runRequest = { _, req ->
                    val cur = activeNow.incrementAndGet()
                    maxConcurrent.accumulateAndGet(cur, ::maxOf)
                    processed += req.sessionId
                    activeNow.decrementAndGet()
                    CatchUpRunOutcome.DONE
                }
            )
            val callers = (1..16).map { idx ->
                async(Dispatchers.Default) {
                    startGate.await()
                    scheduler.enqueueAndStart("s_$idx")
                }
            }
            startGate.countDown()
            callers.forEach { it.await() }

            withTimeout(3_000L) {
                while (processed.size < 16 || scheduler.executionState() != CatchUpExecutionState.IDLE) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(1, maxConcurrent.get())
            assertEquals(16, processed.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `same and different session enqueues while running are preserved without drops`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val enteredA = CompletableDeferred<Unit>()
            val releaseA = CompletableDeferred<Unit>()
            val seen = CopyOnWriteArrayList<Pair<String, Set<String>>>()
            val aRuns = AtomicInteger(0)

            val scheduler = CatchUpScheduler(
                scope = scope,
                dispatcher = Dispatchers.Default,
                canRunAny = { true },
                isEligible = { true },
                runRequest = { _, req ->
                    seen += req.sessionId to req.rangeOverrides.keys.toSet()
                    if (req.sessionId == "A" && aRuns.incrementAndGet() == 1) {
                        enteredA.complete(Unit)
                        releaseA.await()
                    }
                    CatchUpRunOutcome.DONE
                }
            )
            scheduler.enqueueAndStart("A")
            withTimeout(3_000L) { enteredA.await() }
            scheduler.enqueueAndStart("A", mapOf("r2" to (SpokenLanguage.DA to SpokenLanguage.ZH)))
            scheduler.enqueueAndStart("B", mapOf("r3" to (SpokenLanguage.EN to SpokenLanguage.ZH)))
            releaseA.complete(Unit)

            withTimeout(3_000L) {
                while (seen.size < 3 || scheduler.executionState() != CatchUpExecutionState.IDLE) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(2, seen.count { it.first == "A" })
            assertTrue(seen.any { it.first == "A" && "r2" in it.second })
            assertTrue(seen.any { it.first == "B" && "r3" in it.second })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `historical session B ahead of active session A never starves A and runs once A ends`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val activeSessionId = java.util.concurrent.atomic.AtomicReference<String?>("A")
            val processed = CopyOnWriteArrayList<String>()

            val scheduler = CatchUpScheduler(
                scope = scope,
                dispatcher = Dispatchers.Default,
                canRunAny = { true },
                isEligible = { req ->
                    val act = activeSessionId.get()
                    act == null || act == req.sessionId
                },
                runRequest = { _, req ->
                    processed += req.sessionId
                    CatchUpRunOutcome.DONE
                }
            )
            scheduler.enqueue("B")
            scheduler.enqueue("A")
            scheduler.kickIfEligible()

            withTimeout(3_000L) {
                while (processed.isEmpty() || scheduler.executionState() != CatchUpExecutionState.IDLE) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(listOf("A"), processed.toList())
            assertTrue(scheduler.hasPending("B"))

            // 正式录音 A 结束后重新调度 -> B 立即可执行
            activeSessionId.set(null)
            scheduler.kickIfEligible()
            withTimeout(3_000L) {
                while (processed.size < 2 || scheduler.executionState() != CatchUpExecutionState.IDLE) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(listOf("A", "B"), processed.toList())
            assertEquals(0, scheduler.pendingCount())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `mid-run exception re-enqueues failed session and continues remaining sessions without busy loop`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val processed = CopyOnWriteArrayList<String>()
            val errors = CopyOnWriteArrayList<String>()
            val failOnce = AtomicBoolean(true)

            val scheduler = CatchUpScheduler(
                scope = scope,
                dispatcher = Dispatchers.Default,
                canRunAny = { true },
                isEligible = { true },
                runRequest = { _, req ->
                    if (req.sessionId == "S_ERR" && failOnce.compareAndSet(true, false)) {
                        throw IllegalStateException("boom")
                    }
                    processed += req.sessionId
                    CatchUpRunOutcome.DONE
                },
                onError = { sid, _, _ -> errors += sid }
            )
            scheduler.enqueue("S_ERR")
            scheduler.enqueue("S_OK")
            scheduler.kickIfEligible()

            withTimeout(3_000L) {
                while (processed.size < 1 || scheduler.executionState() != CatchUpExecutionState.IDLE) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(listOf("S_ERR"), errors.toList())
            assertEquals(listOf("S_OK"), processed.toList())
            assertTrue("异常任务必须保留在队列中待下次重试", scheduler.hasPending("S_ERR"))

            scheduler.kickIfEligible()
            withTimeout(3_000L) {
                while (processed.size < 2 || scheduler.executionState() != CatchUpExecutionState.IDLE) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(listOf("S_OK", "S_ERR"), processed.toList())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `L3 pause and resume stops without busy loop and per-session glossary parser isolates sessions`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val thermalL3 = AtomicBoolean(true)
            val runs = AtomicInteger(0)
            val scheduler = CatchUpScheduler(
                scope = scope,
                dispatcher = Dispatchers.Default,
                canRunAny = { !thermalL3.get() },
                isEligible = { true },
                runRequest = { _, _ ->
                    runs.incrementAndGet()
                    CatchUpRunOutcome.DONE
                }
            )
            scheduler.enqueueAndStart("S_L3", overrideSourceLang = SpokenLanguage.EN, overrideTargetLang = SpokenLanguage.ZH)
            assertEquals(CatchUpExecutionState.IDLE, scheduler.executionState())
            assertEquals(0, runs.get())
            assertTrue(scheduler.hasPending("S_L3"))

            thermalL3.set(false)
            scheduler.kickIfEligible()
            withTimeout(3_000L) {
                while (runs.get() < 1 || scheduler.executionState() != CatchUpExecutionState.IDLE) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(1, runs.get())

            // 纯 Kotlin 术语快照解析（无 org.json 依赖，隔离跨会话术语）
            val parsed = parseGlossarySnapshotForCatchUp("""[{"da":"Øresundsbroen","zh":"厄勒海峡大桥"},{"da":"Køb \"A\"","zh":"买A"}]""")
            assertEquals(2, parsed.entries.size)
            assertEquals("Øresundsbroen", parsed.mtPairs[0].sourceDanish)
            assertEquals("买A", parsed.mtPairs[1].targetChinese)
            assertTrue(parseGlossarySnapshotForCatchUp("malformed").entries.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cancel before timeout completes cleanly and preserves request in queue`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val scheduler = CatchUpScheduler(
                scope = scope,
                dispatcher = Dispatchers.Default,
                canRunAny = { true },
                isEligible = { true },
                runRequest = { _, _ ->
                    started.complete(Unit)
                    gate.await()
                    CatchUpRunOutcome.DONE
                }
            )
            scheduler.enqueueAndStart("S_C")
            withTimeout(3_000L) { started.await() }
            val res = scheduler.cancelAndAwait(timeoutMs = 2_000L)
            assertEquals(CatchUpCancelResult.Completed, res)
            assertEquals(CatchUpExecutionState.IDLE, scheduler.executionState())
            assertFalse(scheduler.hasDetachedBusy())
            assertTrue("取消的任务必须保留在队列中", scheduler.hasPending("S_C"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `S03 non-cancellable native inference times out as detached busy, blocks unsafe reload, and ignores late callback`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val nativeEntered = CompletableDeferred<Unit>()
            val nativeRelease = CompletableDeferred<Unit>()
            val drainedLatch = CountDownLatch(1)
            val lateUiWrites = AtomicInteger(0)
            val newSessionAsrLoaded = AtomicBoolean(false)
            val order = CopyOnWriteArrayList<String>()

            lateinit var scheduler: CatchUpScheduler
            scheduler = CatchUpScheduler(
                scope = scope,
                dispatcher = Dispatchers.Default,
                canRunAny = { true },
                isEligible = { true },
                runRequest = { token, req ->
                    if (req.sessionId == "OLD_DA") {
                        scheduler.setActiveNativeEngine(token, ActiveAsrKind.PIANISSIMO_DA, usingMt = false)
                        try {
                            withContext(NonCancellable) {
                                nativeEntered.complete(Unit)
                                nativeRelease.await()
                                order += "old_native_exit"
                            }
                        } finally {
                            // 迟到回调不得污染新会话 UI 状态
                            if (!scheduler.isTokenDetached(token)) {
                                lateUiWrites.incrementAndGet()
                            }
                            scheduler.setActiveNativeEngine(token, null, usingMt = false)
                        }
                    } else {
                        order += "new_${req.sessionId}"
                    }
                    CatchUpRunOutcome.DONE
                },
                onDetachedDrained = { drainedLatch.countDown() }
            )

            scheduler.enqueueAndStart("OLD_DA")
            withTimeout(3_000L) { nativeEntered.await() }

            // 模拟新会话启动：有限超时返回 TimedOutStillBusy，绝不冒充取消完成
            val res = scheduler.cancelAndAwait(timeoutMs = 50L)
            assertTrue("预期超时返回 TimedOutStillBusy，实际=$res", res is CatchUpCancelResult.TimedOutStillBusy)
            val busy = res as CatchUpCancelResult.TimedOutStillBusy
            assertEquals(ActiveAsrKind.PIANISSIMO_DA, busy.activeAsrKind)
            assertEquals(CatchUpExecutionState.DETACHED_NATIVE_BUSY, scheduler.executionState())
            assertTrue(scheduler.hasDetachedBusy())
            assertTrue(scheduler.isTokenDetached(busy.detachedToken))

            // 模拟新会话切换到不同引擎 SENSEVOICE_ZH_EN：必须先等 awaitAllDetached()
            val switcher = launch(Dispatchers.Default) {
                scheduler.awaitAllDetached()
                order += "switch_to_sensevoice"
                newSessionAsrLoaded.set(true)
            }
            // 新录音期间再次请求补处理 -> 必须入队等待旧任务安全退出
            scheduler.enqueueAndStart("NEW_SV")
            assertFalse("旧原生调用未退出前严禁重载引擎", newSessionAsrLoaded.get())
            assertTrue(scheduler.hasPending("NEW_SV"))

            // 放行旧原生调用 -> 依次完成退出、解除阻塞、通知 drained、再执行新请求
            nativeRelease.complete(Unit)
            assertTrue(drainedLatch.await(3, TimeUnit.SECONDS))
            withTimeout(3_000L) { switcher.join() }
            withTimeout(3_000L) {
                while (scheduler.executionState() != CatchUpExecutionState.IDLE || scheduler.pendingCount() > 0) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(0, lateUiWrites.get())
            assertTrue(order.indexOf("old_native_exit") < order.indexOf("switch_to_sensevoice"))
            assertTrue(order.indexOf("old_native_exit") < order.indexOf("new_NEW_SV"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `T02 TOCTOU barrier blocks catch-up when 7B acquires after eligibility check and auto-resumes on release`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val arbiter = EngineExclusiveArbiter()
        try {
            val pausedBeforeLease = CompletableDeferred<Unit>()
            val proceedToLease = CompletableDeferred<Unit>()
            val catchUpRuns = AtomicInteger(0)

            val scheduler = CatchUpScheduler(
                scope = scope,
                dispatcher = Dispatchers.Default,
                canRunAny = { !arbiter.isExclusiveNonLiveActive() },
                isEligible = { true },
                runRequest = { _, _ ->
                    catchUpRuns.incrementAndGet()
                    CatchUpRunOutcome.DONE
                },
                acquireLease = {
                    arbiter.tryAcquire(EngineOwner.CATCH_UP)
                        ?.let { CatchUpLeaseAttempt.Acquired(it) }
                        ?: CatchUpLeaseAttempt.Busy
                },
                releaseLease = { arbiter.release(it) }
            )
            scheduler.onBeforeAcquireLease = {
                if (catchUpRuns.get() == 0 && !pausedBeforeLease.isCompleted) {
                    pausedBeforeLease.complete(Unit)
                    proceedToLease.await()
                }
            }
            arbiter.addOnAvailableListener { scheduler.kickIfEligible() }

            scheduler.enqueueAndStart("H1")
            withTimeout(3_000L) { pausedBeforeLease.await() }

            // 7B 在补处理通过资格检查后、拿租约前成功抢占
            val refineLease = arbiter.tryAcquire(EngineOwner.REFINE_7B)
            assertTrue(refineLease != null)
            proceedToLease.complete(Unit)

            withTimeout(3_000L) {
                while (scheduler.executionState() != CatchUpExecutionState.IDLE) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals("7B 持有期间补处理严禁执行", 0, catchUpRuns.get())
            assertTrue("H1 必须保留在队列中", scheduler.hasPending("H1"))

            // 7B 释放租约后自动唤醒补处理执行
            arbiter.release(refineLease)
            withTimeout(3_000L) {
                while (catchUpRuns.get() < 1 || scheduler.executionState() != CatchUpExecutionState.IDLE) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(1, catchUpRuns.get())
            assertEquals(EngineOwner.NONE, arbiter.currentOwner())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `T02 catch-up holds arbiter across load and translate, excludes Benchmark and 7B, and handles exceptions`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val arbiter = EngineExclusiveArbiter()
        try {
            val loadedModel = java.util.concurrent.atomic.AtomicReference("NONE")
            val atTranslateBarrier = CompletableDeferred<Unit>()
            val releaseTranslate = CompletableDeferred<Unit>()
            val modelAtTranslate = java.util.concurrent.atomic.AtomicReference("")
            var throwOnce = AtomicBoolean(true)
            val completed = CopyOnWriteArrayList<String>()

            val scheduler = CatchUpScheduler(
                scope = scope,
                dispatcher = Dispatchers.Default,
                canRunAny = { !arbiter.isExclusiveNonLiveActive() },
                isEligible = { true },
                runRequest = { _, req ->
                    loadedModel.set("1.8B")
                    if (req.sessionId == "H_LOAD") {
                        atTranslateBarrier.complete(Unit)
                        releaseTranslate.await()
                        modelAtTranslate.set(loadedModel.get())
                    } else if (req.sessionId == "H_ERR" && throwOnce.compareAndSet(true, false)) {
                        throw IllegalStateException("translate boom")
                    }
                    completed += req.sessionId
                    CatchUpRunOutcome.DONE
                },
                acquireLease = {
                    arbiter.tryAcquire(EngineOwner.CATCH_UP)
                        ?.let { CatchUpLeaseAttempt.Acquired(it) }
                        ?: CatchUpLeaseAttempt.Busy
                },
                releaseLease = { arbiter.release(it) }
            )
            arbiter.addOnAvailableListener { scheduler.kickIfEligible() }

            // 1. 补处理加载完 1.8B 尚未翻译时，7B 与 Benchmark 均不得进入
            scheduler.enqueueAndStart("H_LOAD")
            withTimeout(3_000L) { atTranslateBarrier.await() }
            assertEquals(EngineOwner.CATCH_UP, arbiter.currentOwner())
            assertTrue(arbiter.tryAcquire(EngineOwner.REFINE_7B) == null)
            assertTrue(arbiter.tryAcquire(EngineOwner.BENCHMARK) == null)
            releaseTranslate.complete(Unit)

            withTimeout(3_000L) {
                while ("H_LOAD" !in completed || scheduler.executionState() != CatchUpExecutionState.IDLE) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals("1.8B", modelAtTranslate.get())
            assertEquals(EngineOwner.NONE, arbiter.currentOwner())

            // 2. Benchmark / 7B 运行期间入队的历史补处理自动排队，释放后恢复
            val benchLease = arbiter.tryAcquire(EngineOwner.BENCHMARK)!!
            scheduler.enqueueAndStart("H_AFTER_BENCH")
            assertEquals(0, completed.count { it == "H_AFTER_BENCH" })
            arbiter.release(benchLease)
            withTimeout(3_000L) {
                while ("H_AFTER_BENCH" !in completed || scheduler.executionState() != CatchUpExecutionState.IDLE) {
                    kotlinx.coroutines.yield()
                }
            }

            // 3. 同时竞争 BENCHMARK 与 CATCH_UP：最大并发持有者严格为 1
            val startGate = CountDownLatch(1)
            val activeOwners = AtomicInteger(0)
            val maxConcurrentOwners = AtomicInteger(0)
            val benchJob = async(Dispatchers.Default) {
                startGate.await()
                val l = arbiter.tryAcquire(EngineOwner.BENCHMARK)
                if (l != null) {
                    val cur = activeOwners.incrementAndGet()
                    maxConcurrentOwners.accumulateAndGet(cur, ::maxOf)
                    activeOwners.decrementAndGet()
                    arbiter.release(l)
                    true
                } else false
            }
            val cuJob = async(Dispatchers.Default) {
                startGate.await()
                val l = arbiter.tryAcquire(EngineOwner.CATCH_UP)
                if (l != null) {
                    val cur = activeOwners.incrementAndGet()
                    maxConcurrentOwners.accumulateAndGet(cur, ::maxOf)
                    activeOwners.decrementAndGet()
                    arbiter.release(l)
                    true
                } else false
            }
            startGate.countDown()
            benchJob.await(); cuJob.await()
            assertEquals(1, maxConcurrentOwners.get())

            // 4. 补处理异常退出后租约立即释放，7B 立即可获取
            scheduler.enqueueAndStart("H_ERR")
            withTimeout(3_000L) {
                while (scheduler.executionState() != CatchUpExecutionState.IDLE) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(EngineOwner.NONE, arbiter.currentOwner())
            val rLease = arbiter.tryAcquire(EngineOwner.REFINE_7B)
            assertTrue(rLease != null)
            arbiter.release(rLease)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `T02 live reservation, detached transfer, stale release and live same-session catch-up stay exclusive`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val arbiter = EngineExclusiveArbiter()
        try {
            val activeSid = java.util.concurrent.atomic.AtomicReference<String?>(null)
            var liveLease: com.dkapp.mt.EngineLease? = null
            val entered = CompletableDeferred<Unit>()
            val releaseNative = CompletableDeferred<Unit>()
            val ownerWhenDrained = java.util.concurrent.atomic.AtomicReference<EngineOwner>()
            val sameSessionRuns = CopyOnWriteArrayList<String>()

            lateinit var scheduler: CatchUpScheduler
            scheduler = CatchUpScheduler(
                scope = scope,
                dispatcher = Dispatchers.Default,
                canRunAny = { !arbiter.isExclusiveNonLiveActive() },
                isEligible = { req ->
                    val act = activeSid.get()
                    act == null || act == req.sessionId
                },
                runRequest = { token, req ->
                    if (req.sessionId == "OLD_NATIVE") {
                        withContext(NonCancellable) {
                            entered.complete(Unit)
                            releaseNative.await()
                        }
                    } else {
                        sameSessionRuns += req.sessionId
                    }
                    CatchUpRunOutcome.DONE
                },
                acquireLease = { req ->
                    val act = activeSid.get()
                    if (act != null && act == req.sessionId) {
                        if (arbiter.isHeldBy(liveLease)) CatchUpLeaseAttempt.Acquired(null) else CatchUpLeaseAttempt.Busy
                    } else if (act == null) {
                        arbiter.tryAcquire(EngineOwner.CATCH_UP)
                            ?.let { CatchUpLeaseAttempt.Acquired(it) }
                            ?: CatchUpLeaseAttempt.Busy
                    } else CatchUpLeaseAttempt.Busy
                },
                releaseLease = { arbiter.release(it) }
            )

            // 1. 历史补处理阻塞于原生调用时，新录音取得预订（阻塞 7B/Benchmark）且超时保持 CATCH_UP 租约
            scheduler.enqueueAndStart("OLD_NATIVE")
            withTimeout(3_000L) { entered.await() }
            val liveAttempt = arbiter.tryAcquireOrReserveLive()
            assertTrue(liveAttempt is LiveAcquireResult.ReservedAwaitingCatchUp)
            val reservation = (liveAttempt as LiveAcquireResult.ReservedAwaitingCatchUp).reservation
            val cancelRes = scheduler.cancelAndAwait(timeoutMs = 50L)
            assertTrue(cancelRes is CatchUpCancelResult.TimedOutStillBusy)
            val oldToken = (cancelRes as CatchUpCancelResult.TimedOutStillBusy).detachedToken
            assertEquals(EngineOwner.CATCH_UP, arbiter.currentOwner())
            assertTrue(arbiter.tryAcquire(EngineOwner.REFINE_7B) == null)
            assertTrue(arbiter.tryAcquire(EngineOwner.BENCHMARK) == null)

            val claimer = launch(Dispatchers.Default) {
                scheduler.awaitAllDetached()
                ownerWhenDrained.set(arbiter.currentOwner())
                liveLease = arbiter.claimReservedLive(reservation)
            }
            releaseNative.complete(Unit)
            withTimeout(3_000L) { claimer.join() }
            assertEquals(EngineOwner.NONE, ownerWhenDrained.get())
            assertTrue(liveLease != null && arbiter.isLiveSessionActive())
            assertTrue(scheduler.isTokenDetached(oldToken))

            // 2. 活跃录音 A 同会话补处理在 LIVE_SESSION 租约下可执行（不自死锁），历史会话 B 暂留队列
            activeSid.set("LIVE_A")
            scheduler.enqueue("HIST_B")
            scheduler.enqueue("LIVE_A")
            scheduler.kickIfEligible()
            withTimeout(3_000L) {
                while ("LIVE_A" !in sameSessionRuns || scheduler.executionState() != CatchUpExecutionState.IDLE) {
                    kotlinx.coroutines.yield()
                }
            }
            assertTrue(scheduler.hasPending("HIST_B"))
            assertFalse("HIST_B" in sameSessionRuns)
            assertTrue(arbiter.isLiveSessionActive())

            // 3. 模拟停录时存在 detached 同会话原生任务：tryTransferToCatchUp + attachLeaseToDetachedOrKeep 持续阻断 7B/Benchmark
            val entered3 = CompletableDeferred<Unit>()
            val release3 = CompletableDeferred<Unit>()
            val scheduler3 = CatchUpScheduler(
                scope = scope,
                dispatcher = Dispatchers.Default,
                canRunAny = { true },
                isEligible = { true },
                runRequest = { _, _ ->
                    withContext(NonCancellable) {
                        entered3.complete(Unit)
                        release3.await()
                    }
                    CatchUpRunOutcome.DONE
                },
                releaseLease = { arbiter.release(it) }
            )
            scheduler3.enqueueAndStart("SAME_DETACH")
            withTimeout(3_000L) { entered3.await() }
            assertTrue(scheduler3.cancelAndAwait(50L) is CatchUpCancelResult.TimedOutStillBusy)
            val staleLive = liveLease
            val transferred = arbiter.tryTransferToCatchUp(liveLease)!!
            liveLease = null
            assertTrue(scheduler3.attachLeaseToDetachedOrKeep(transferred))
            // 迟到释放旧 live 租约不得影响转移后的 CATCH_UP 租约
            arbiter.release(staleLive)
            assertEquals(EngineOwner.CATCH_UP, arbiter.currentOwner())
            assertTrue(arbiter.tryAcquire(EngineOwner.REFINE_7B) == null)
            assertTrue(arbiter.tryAcquire(EngineOwner.BENCHMARK) == null)
            release3.complete(Unit)
            withTimeout(3_000L) { scheduler3.awaitAllDetached() }
            assertEquals(EngineOwner.NONE, arbiter.currentOwner())
            val afterBench = arbiter.tryAcquire(EngineOwner.BENCHMARK)
            assertTrue(afterBench != null)
            arbiter.release(afterBench)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `T02 awaitAllDetached waits until transferred lease release callback finishes outside lock`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val arbiter = EngineExclusiveArbiter()
        try {
            val enteredNative = CompletableDeferred<Unit>()
            val releaseNative = CompletableDeferred<Unit>()
            val enteredRelease = CompletableDeferred<Unit>()
            val allowReleaseFinish = CompletableDeferred<Unit>()
            val liveLease = arbiter.tryAcquire(EngineOwner.LIVE_SESSION)!!

            val scheduler = CatchUpScheduler(
                scope = scope,
                dispatcher = Dispatchers.Default,
                canRunAny = { true },
                isEligible = { true },
                runRequest = { _, _ ->
                    withContext(NonCancellable) {
                        enteredNative.complete(Unit)
                        releaseNative.await()
                    }
                    CatchUpRunOutcome.DONE
                },
                releaseLease = { lease ->
                    if (lease != null) {
                        enteredRelease.complete(Unit)
                        runBlocking { allowReleaseFinish.await() }
                        arbiter.release(lease)
                    }
                }
            )

            scheduler.enqueueAndStart("DETACH_REL")
            withTimeout(3_000L) { enteredNative.await() }
            assertTrue(scheduler.cancelAndAwait(50L) is CatchUpCancelResult.TimedOutStillBusy)
            val transferred = arbiter.tryTransferToCatchUp(liveLease)!!
            assertTrue(scheduler.attachLeaseToDetachedOrKeep(transferred))

            val awaitJob = launch(Dispatchers.Default) {
                scheduler.awaitAllDetached()
            }
            // 原生任务退出，但锁外 releaseLease 仍在执行中
            releaseNative.complete(Unit)
            withTimeout(3_000L) { enteredRelease.await() }
            assertFalse("releaseLease 完成前 awaitAllDetached 不得提前返回", awaitJob.isCompleted)
            assertTrue("releaseLease 完成前 hasDetachedBusy 必须仍为 true", scheduler.hasDetachedBusy())
            assertEquals(EngineOwner.CATCH_UP, arbiter.currentOwner())

            // 放行 releaseLease -> awaitAllDetached 立即完成且仲裁器已空闲
            allowReleaseFinish.complete(Unit)
            withTimeout(3_000L) { awaitJob.join() }
            assertFalse(scheduler.hasDetachedBusy())
            assertEquals(EngineOwner.NONE, arbiter.currentOwner())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `T02 kickIfEligible during Busy return window retries without stranding queued request`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val arbiter = EngineExclusiveArbiter()
        try {
            val sawBusy = CompletableDeferred<Unit>()
            val resumeAfterBusy = CompletableDeferred<Unit>()
            val runs = AtomicInteger(0)
            val benchLease = arbiter.tryAcquire(EngineOwner.BENCHMARK)!!

            val scheduler = CatchUpScheduler(
                scope = scope,
                dispatcher = Dispatchers.Default,
                // 允许消费者启动进入锁外 acquireLease 并命中 Busy，以确定性复现 Busy 返回窗口
                canRunAny = { true },
                isEligible = { true },
                runRequest = { _, _ ->
                    runs.incrementAndGet()
                    CatchUpRunOutcome.DONE
                },
                acquireLease = {
                    arbiter.tryAcquire(EngineOwner.CATCH_UP)
                        ?.let { CatchUpLeaseAttempt.Acquired(it) }
                        ?: CatchUpLeaseAttempt.Busy
                },
                releaseLease = { arbiter.release(it) }
            )
            scheduler.onAfterAcquireLease = { _, attempt ->
                if (attempt is CatchUpLeaseAttempt.Busy && !sawBusy.isCompleted) {
                    sawBusy.complete(Unit)
                    resumeAfterBusy.await()
                }
            }
            arbiter.addOnAvailableListener { scheduler.kickIfEligible() }

            scheduler.enqueueAndStart("H_RETRY")
            withTimeout(3_000L) { sawBusy.await() }
            // 在 Busy 返回后、重新入锁前释放 BENCHMARK（触发 kickIfEligible 时 consumerActive 仍为 true）
            arbiter.release(benchLease)
            resumeAfterBusy.complete(Unit)

            withTimeout(3_000L) {
                while (runs.get() < 1 || scheduler.executionState() != CatchUpExecutionState.IDLE) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(1, runs.get())
            assertEquals(0, scheduler.pendingCount())
            assertEquals(EngineOwner.NONE, arbiter.currentOwner())
        } finally {
            scope.cancel()
        }
    }
}
