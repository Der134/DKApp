package com.dkapp.data

import com.dkapp.data.db.UtteranceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class CoreDataModelsTest {

    @Test
    fun `utterance entity equality compares embeddingBlob by content`() {
        val u1 = UtteranceEntity(
            id = "u1",
            sessionId = "s1",
            seqIndex = 1,
            startMs = 0L,
            endMs = 1500L,
            danishRaw = "halv fire",
            danishCorrected = "halv fire",
            embeddingBlob = byteArrayOf(1, 2, 3, 4)
        )
        val u2 = u1.copy(embeddingBlob = byteArrayOf(1, 2, 3, 4))
        val u3 = u1.copy(embeddingBlob = byteArrayOf(1, 2, 3, 5))

        assertEquals(u1, u2)
        assertEquals(u1.hashCode(), u2.hashCode())
        assertNotEquals(u1, u3)
    }
}
