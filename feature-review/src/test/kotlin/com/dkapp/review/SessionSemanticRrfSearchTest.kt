package com.dkapp.review

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionSemanticRrfSearchTest {

    @Test
    fun `computeTextHash changes when refined translation, title or model identity updates`() {
        val h1 = SessionSemanticSearchManager.computeTextHash("Vi mødes kl. 10", "十点见", "晨会", "modelA|100|abc")
        val h2 = SessionSemanticSearchManager.computeTextHash("Vi mødes kl. 10", "我们十点整见面", "晨会", "modelA|100|abc")
        val h3 = SessionSemanticSearchManager.computeTextHash("Vi mødes kl. 10", "十点见", "周会", "modelA|100|abc")
        val h4 = SessionSemanticSearchManager.computeTextHash("Vi mødes kl. 10", "十点见", "晨会", "modelB|200|def")
        assertTrue(h1.length == 64)
        assertTrue(h1 != h2)
        assertTrue(h1 != h3)
        assertTrue(h1 != h4)
    }

    @Test
    fun `hybrid RRF boosts dual-hit utterances, filters below minCosine, and sorts deterministically`() {
        val literal = listOf("u_lit_only", "u_both")
        val semantic = listOf(
            "u_both" to 0.72f,
            "u_sem_only" to 0.88f,
            "u_noise" to 0.29f // below 0.33f threshold
        )

        val fused = SessionSemanticSearchManager.fuseHybridRrf(
            literalRankedIds = literal,
            semanticHits = semantic,
            k = 60,
            minCosine = 0.33f,
            limit = 20
        )

        val ids = fused.map { it.id }
        // u_both hits literal rank 2 (1/62) + semantic rank 2 (1/62) -> ~0.03226, outranking single-path 1/61
        assertEquals(listOf("u_both", "u_sem_only", "u_lit_only"), ids)
        assertNull(fused.firstOrNull { it.id == "u_noise" })
        assertEquals(0.72f, fused[0].semanticScore)
        assertEquals(0.88f, fused[1].semanticScore)
        assertNull(fused[2].semanticScore)
    }
}
