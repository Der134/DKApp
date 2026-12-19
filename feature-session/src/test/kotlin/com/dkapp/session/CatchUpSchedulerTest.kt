package com.dkapp.session

import com.dkapp.mt.ActiveAsrKind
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
}
