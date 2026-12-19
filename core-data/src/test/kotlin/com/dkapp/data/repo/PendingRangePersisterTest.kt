package com.dkapp.data.repo

import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.ProcessingStates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PendingRangePersisterTest {

    private class FakePersistStore(
        var throwOnInsert: Throwable? = null,
        var throwOnCountUpdate: Throwable? = null
    ) : PendingRangePersistStore {
        val rows = linkedMapOf<String, PendingAudioRangeEntity>()
        var lastCount: Int = -1

        override suspend fun insertIgnore(range: PendingAudioRangeEntity): Boolean {
            throwOnInsert?.let { throw it }
            if (range.id in rows) return false
            rows[range.id] = range
            return true
        }

        override suspend fun getById(id: String): PendingAudioRangeEntity? = rows[id]

        override suspend fun countPendingRanges(sessionId: String): Int =
            rows.values.count { it.sessionId == sessionId && it.processingState == ProcessingStates.PENDING_AUDIO }

        override suspend fun countPendingUtterances(sessionId: String): Int = 1

        override suspend fun updatePendingCatchUpCount(sessionId: String, count: Int) {
            throwOnCountUpdate?.let { throw it }
            lastCount = count
        }
    }

    private fun makeRange(
        id: String = "rng_1",
        startSample: Long = 0L,
        endSample: Long = 32_000L,
        sourceLang: String? = "da",
        reason: String = PendingAudioReasons.THERMAL_L3
    ) = PendingAudioRangeEntity(
        id = id,
        sessionId = "s1",
        seqIndex = 1,
        startSample = startSample,
        endSample = endSample,
        startMs = startSample / 16L,
        endMs = endSample / 16L,
        sourceLang = sourceLang,
        targetLang = "zh",
        asrEngine = "PIANISSIMO_DA",
        reason = reason,
        processingState = ProcessingStates.PENDING_AUDIO,
        failureReason = null,
        createdAt = 100L,
        updatedAt = 100L
    )

    @Test
    fun `inserts new row and syncs pendingCatchUpCount`() = runBlocking {
        val store = FakePersistStore()
        val persister = PendingRangePersister(store)
        val res = persister.persist(makeRange())
        assertTrue(res is PendingRangePersistResult.Inserted)
        assertTrue(res.isPersisted)
        assertTrue((res as PendingRangePersistResult.Inserted).countSynced)
        assertEquals(2, store.lastCount)
    }

    @Test
    fun `returns AlreadyExistsIdentical when same id has identical payload`() = runBlocking {
        val store = FakePersistStore()
        val persister = PendingRangePersister(store)
        val r = makeRange()
        assertTrue(persister.persist(r) is PendingRangePersistResult.Inserted)
        val res2 = persister.persist(r.copy(createdAt = 999L, updatedAt = 999L))
        assertTrue(res2 is PendingRangePersistResult.AlreadyExistsIdentical)
        assertTrue(res2.isPersisted)
    }

    @Test
    fun `returns Conflict when same id has divergent content`() = runBlocking {
        val store = FakePersistStore()
        val persister = PendingRangePersister(store)
        assertTrue(persister.persist(makeRange(sourceLang = "da")) is PendingRangePersistResult.Inserted)
        val conflict = persister.persist(makeRange(sourceLang = "en"))
        assertTrue(conflict is PendingRangePersistResult.Conflict)
        assertFalse(conflict.isPersisted)
    }

    @Test
    fun `distinguishes retryable IO error, fatal error, and rethrows CancellationException`() = runBlocking {
        val store = FakePersistStore(throwOnInsert = IOException("disk full"))
        val persister = PendingRangePersister(store)
        val retryable = persister.persist(makeRange())
        assertTrue(retryable is PendingRangePersistResult.RetryableFailure)
        assertFalse(retryable.isPersisted)

        store.throwOnInsert = IllegalArgumentException("bad range")
        val fatal = persister.persist(makeRange("rng_2"))
        assertTrue(fatal is PendingRangePersistResult.FatalFailure)
        assertFalse(fatal.isPersisted)

        store.throwOnInsert = CancellationException("cancelled")
        var cancelled = false
        try {
            persister.persist(makeRange("rng_3"))
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("CancellationException 必须继续传播", cancelled)
    }

    @Test
    fun `reports countSynced false when row inserted but pendingCatchUpCount update fails`() = runBlocking {
        val store = FakePersistStore(throwOnCountUpdate = IOException("count write failed"))
        val persister = PendingRangePersister(store)
        val res = persister.persist(makeRange())
        assertTrue(res is PendingRangePersistResult.Inserted)
        val ins = res as PendingRangePersistResult.Inserted
        assertTrue(ins.isPersisted)
        assertFalse(ins.countSynced)
        assertTrue(ins.countError!!.contains("count write failed"))
        assertTrue(store.rows.containsKey("rng_1"))
    }
}
