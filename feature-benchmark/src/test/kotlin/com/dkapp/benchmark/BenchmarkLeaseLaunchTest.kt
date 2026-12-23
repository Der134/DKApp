package com.dkapp.benchmark

import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.EngineLease
import com.dkapp.mt.EngineOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 复用 BenchmarkLabController.runSingleModelSuite() 的共享内部启动/释放函数，
 * 验证抛错、运行中取消、启动前取消均释放租约且旧授权不会释放新一轮。
 */
class BenchmarkLeaseLaunchTest {

    @Test
    fun `launchWithBenchmarkLease forwards exact lease and releases on normal completion`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val lease = arbiter.tryAcquire(EngineOwner.BENCHMARK)!!
            var seenLease: EngineLease? = null
            var heldDuringBlock = false

            val job = launchWithBenchmarkLease(scope, arbiter, lease) { active ->
                seenLease = active
                heldDuringBlock = arbiter.isHeldByBenchmark(active)
            }
            withTimeout(3_000L) { job.join() }

            assertSame(lease, seenLease)
            assertTrue(heldDuringBlock)
            assertEquals(EngineOwner.NONE, arbiter.currentOwner())
            assertFalse(arbiter.isHeldByBenchmark(lease))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `launchWithBenchmarkLease releases lease when body throws`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        var uncaught: Throwable? = null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t -> uncaught = t })
        try {
            val lease = arbiter.tryAcquire(EngineOwner.BENCHMARK)!!
            val job = launchWithBenchmarkLease(scope, arbiter, lease) {
                throw IllegalStateException("simulated failure")
            }
            withTimeout(3_000L) { job.join() }

            assertTrue(uncaught is IllegalStateException)
            assertTrue(job.isCancelled)
            assertEquals(EngineOwner.NONE, arbiter.currentOwner())
            assertFalse(arbiter.isHeldByBenchmark(lease))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `launchWithBenchmarkLease releases lease on cancellation while running`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val lease = arbiter.tryAcquire(EngineOwner.BENCHMARK)!!
            val entered = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>()

            val job = launchWithBenchmarkLease(scope, arbiter, lease) {
                entered.complete(Unit)
                hold.await()
            }
            withTimeout(3_000L) { entered.await() }
            assertTrue(arbiter.isHeldByBenchmark(lease))

            withTimeout(3_000L) { job.cancelAndJoin() }
            assertEquals(EngineOwner.NONE, arbiter.currentOwner())
            assertFalse(arbiter.isHeldByBenchmark(lease))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `launchWithBenchmarkLease releases lease when scope is already cancelled before launch`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.cancel()

        val lease = arbiter.tryAcquire(EngineOwner.BENCHMARK)!!
        var ran = false
        val job = launchWithBenchmarkLease(scope, arbiter, lease) {
            ran = true
        }
        withTimeout(3_000L) { job.join() }

        assertFalse(ran)
        assertEquals(EngineOwner.NONE, arbiter.currentOwner())
        assertFalse(arbiter.isHeldByBenchmark(lease))
    }

    @Test
    fun `stale lease completion does not release a newer BENCHMARK round`() = runBlocking {
        val arbiter = EngineExclusiveArbiter()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val round1 = arbiter.tryAcquire(EngineOwner.BENCHMARK)!!
            val entered = CompletableDeferred<Unit>()
            val finishRound1 = CompletableDeferred<Unit>()

            val job1 = launchWithBenchmarkLease(scope, arbiter, round1) {
                entered.complete(Unit)
                finishRound1.await()
            }
            withTimeout(3_000L) { entered.await() }

            // 模拟上一轮租约已被释放且新一轮已获取，再让 job1 的 finally/invokeOnCompletion 执行
            arbiter.release(round1)
            val round2 = arbiter.tryAcquire(EngineOwner.BENCHMARK)!!
            finishRound1.complete(Unit)
            withTimeout(3_000L) { job1.join() }

            assertFalse(arbiter.isHeldByBenchmark(round1))
            assertTrue(arbiter.isHeldByBenchmark(round2))
            assertEquals(EngineOwner.BENCHMARK, arbiter.currentOwner())
            arbiter.release(round2)
        } finally {
            scope.cancel()
        }
    }
}
