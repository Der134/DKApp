package com.dkapp.mt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineArbiterAndGateTest {

    @Test
    fun `EngineExclusiveArbiter enforces mutual exclusion and ignores stale lease release`() {
        val arbiter = EngineExclusiveArbiter()
        val live = arbiter.tryAcquire(EngineOwner.LIVE_SESSION)
        assertNotNull(live)
        assertTrue(arbiter.isLiveSessionActive())
        assertNull(arbiter.tryAcquire(EngineOwner.REFINE_7B))
        assertNull(arbiter.tryAcquire(EngineOwner.BENCHMARK))

        arbiter.release(live)
        assertEquals(EngineOwner.NONE, arbiter.currentOwner())

        val refine = arbiter.tryAcquire(EngineOwner.REFINE_7B)
        assertNotNull(refine)
        assertTrue(arbiter.isExclusive7bActive())
        assertTrue(arbiter.isExclusiveNonLiveActive())
        // 过期租约不得释放当前 7B 租约
        arbiter.release(live)
        assertTrue(arbiter.isExclusive7bActive())

        arbiter.release(refine)
        assertEquals(EngineOwner.NONE, arbiter.currentOwner())
    }

    @Test
    fun `PriorityEngineGate keeps high-priority preemption ahead of normal queue`() = runBlocking {
        val gate = PriorityEngineGate()
        val order = mutableListOf<String>()
        val holderStarted = CompletableDeferred<Unit>()
        val releaseHolder = CompletableDeferred<Unit>()

        val holder = launch {
            gate.withGate(highPriority = false) {
                holderStarted.complete(Unit)
                releaseHolder.await()
            }
        }
        holderStarted.await()

        val n1 = launch {
            gate.withGate(highPriority = false) { order += "normal-1" }
        }
        delay(20)
        val h1 = launch {
            gate.withGate(highPriority = true) { order += "high-1" }
        }
        delay(20)
        val n2 = launch {
            gate.withGate(highPriority = false) { order += "normal-2" }
        }
        delay(20)
        releaseHolder.complete(Unit)

        holder.join(); n1.join(); h1.join(); n2.join()
        assertEquals(listOf("high-1", "normal-1", "normal-2"), order)
    }

    @Test
    fun `PriorityEngineGate handles waiting and running cancellation without leaking busy state`() = runBlocking {
        val gate = PriorityEngineGate()
        val started = CompletableDeferred<Unit>()
        val block = CompletableDeferred<Unit>()

        val holder = launch {
            gate.withGate(highPriority = false) {
                started.complete(Unit)
                block.await()
            }
        }
        started.await()

        val cancelledWaiter = launch {
            gate.withGate(highPriority = true) {
                error("should have been cancelled while waiting")
            }
        }
        delay(20)
        cancelledWaiter.cancel()
        cancelledWaiter.join()

        // 取消持有者后门控必须立即可用（无 busy=true 泄漏）
        holder.cancel()
        holder.join()

        val after = async {
            gate.withGate(highPriority = false) { "ok" }
        }
        assertEquals("ok", after.await())
    }

    @Test
    fun `T02 CATCH_UP exclusivity, live reservation preemption, atomic transfer and listener notifications`() {
        val arbiter = EngineExclusiveArbiter()
        var availableNotifications = 0
        val listener: () -> Unit = { availableNotifications++ }
        arbiter.addOnAvailableListener(listener)

        // 1. CATCH_UP blocks REFINE_7B, BENCHMARK and second CATCH_UP while keeping isExclusiveNonLiveActive() == false
        val catchUp = arbiter.tryAcquire(EngineOwner.CATCH_UP)
        assertNotNull(catchUp)
        assertTrue(arbiter.isCatchUpActive())
        assertTrue(!arbiter.isExclusiveNonLiveActive())
        assertTrue(arbiter.isHeldBy(catchUp))
        assertNull(arbiter.tryAcquire(EngineOwner.REFINE_7B))
        assertNull(arbiter.tryAcquire(EngineOwner.BENCHMARK))
        assertNull(arbiter.tryAcquire(EngineOwner.CATCH_UP))

        // 2. Live recording reserves ahead of 7B/Benchmark; releasing CATCH_UP does NOT notify idle while reserved
        val resAttempt = arbiter.tryAcquireOrReserveLive()
        assertTrue(resAttempt is LiveAcquireResult.ReservedAwaitingCatchUp)
        val reservation = (resAttempt as LiveAcquireResult.ReservedAwaitingCatchUp).reservation
        assertTrue(arbiter.hasLiveReservation())
        assertTrue(arbiter.tryAcquireOrReserveLive() is LiveAcquireResult.Blocked)
        arbiter.release(catchUp)
        assertEquals(0, availableNotifications)
        assertNull(arbiter.tryAcquire(EngineOwner.REFINE_7B))
        assertNull(arbiter.tryAcquire(EngineOwner.BENCHMARK))
        assertNull(arbiter.tryAcquire(EngineOwner.CATCH_UP))

        // 3. Stale reservation cancel is ignored; valid reservation claims LIVE_SESSION
        arbiter.cancelLiveReservation(LiveReservation(token = -999L))
        assertTrue(arbiter.hasLiveReservation())
        val live = arbiter.claimReservedLive(reservation)
        assertNotNull(live)
        assertTrue(arbiter.isLiveSessionActive())
        assertTrue(!arbiter.hasLiveReservation())

        // 4. Atomic transfer LIVE_SESSION -> CATCH_UP issues new token; stale LIVE lease release is ignored
        val transferred = arbiter.tryTransferToCatchUp(live)
        assertNotNull(transferred)
        assertTrue(arbiter.isCatchUpActive())
        assertTrue(!arbiter.isHeldBy(live))
        arbiter.release(live)
        assertTrue(arbiter.isCatchUpActive())
        assertEquals(0, availableNotifications)

        // 5. Releasing transferred CATCH_UP notifies listener outside lock and frees arbiter
        arbiter.release(transferred)
        assertEquals(EngineOwner.NONE, arbiter.currentOwner())
        assertEquals(1, availableNotifications)

        // 6. Cancel reservation while idle notifies listener
        val cu2 = arbiter.tryAcquire(EngineOwner.CATCH_UP)
        val r2 = (arbiter.tryAcquireOrReserveLive() as LiveAcquireResult.ReservedAwaitingCatchUp).reservation
        arbiter.release(cu2)
        assertEquals(1, availableNotifications)
        arbiter.cancelLiveReservation(r2)
        assertEquals(2, availableNotifications)
        arbiter.removeOnAvailableListener(listener)
    }
}
