package com.dkapp.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SpeakerClusteringEngineTest {

    private fun orthogonalBase(dim: Int, seed: Int): FloatArray {
        val rng = Random(seed)
        val arr = FloatArray(dim) { (rng.nextFloat() - 0.5f) * 2f }
        return SpeakerClusteringEngine.l2Normalize(arr)
    }

    private fun mixWithBase(base: FloatArray, ortho: FloatArray, targetCos: Float): FloatArray {
        val sinPart = kotlin.math.sqrt((1f - targetCos * targetCos).coerceAtLeast(0f))
        val out = FloatArray(base.size) { i -> base[i] * targetCos + ortho[i] * sinPart }
        return SpeakerClusteringEngine.l2Normalize(out)
    }

    private fun noisySample(base: FloatArray, noiseScale: Float, seed: Int): FloatArray {
        val rng = Random(seed)
        val arr = FloatArray(base.size) { i -> base[i] + (rng.nextFloat() - 0.5f) * noiseScale }
        return SpeakerClusteringEngine.l2Normalize(arr)
    }

    @Test
    fun `online tracker clusters voices and inherits short utterances`() {
        val spk1 = orthogonalBase(512, 11)
        val spk2 = orthogonalBase(512, 99)
        val tracker = SpeakerClusteringEngine.OnlineTracker(
            similarityThreshold = 0.40f,
            probationConfirmCount = 1
        )

        val r1 = tracker.assign(noisySample(spk1, 0.08f, 1))
        assertEquals("A", r1.clusterId)

        val shortRes = tracker.assign(null)
        assertEquals("A", shortRes.clusterId)

        val r2 = tracker.assign(noisySample(spk2, 0.08f, 2))
        assertEquals("B", r2.clusterId)

        val r3 = tracker.assign(noisySample(spk1, 0.08f, 3))
        assertEquals("A", r3.clusterId)
    }

    @Test
    fun `online probation pool absorbs single outlier and promotes two consistent turns`() {
        val spkA = orthogonalBase(512, 10)
        val outlierNoise = orthogonalBase(512, 20)
        val spkB = orthogonalBase(512, 30)
        val tracker = SpeakerClusteringEngine.OnlineTracker(
            similarityThreshold = 0.40f,
            probationAttachThreshold = 0.42f,
            probationConfirmCount = 2
        )

        assertEquals("A", tracker.assign(spkA, durationMs = 2_400L).clusterId)

        // Single gray-zone noisy cough should NOT fragment speaker A into a permanent phantom speaker B
        val outlierRes = tracker.assign(outlierNoise, durationMs = 1_300L)
        assertFalse(outlierRes.isNewCluster)
        assertEquals("A", outlierRes.clusterId)

        // Real-room match at ~0.46 cosine still attaches cleanly to A (would have split at old 0.62 threshold)
        val roomDriftA = mixWithBase(spkA, orthogonalBase(512, 44), targetCos = 0.46f)
        val attachRes = tracker.assign(roomDriftA, durationMs = 2_000L)
        assertFalse(attachRes.isNewCluster)
        assertEquals("A", attachRes.clusterId)

        // Two consistent turns from spkB pass probation and promote to B
        val bTurn1 = tracker.assign(noisySample(spkB, 0.04f, 51), durationMs = 2_100L)
        assertFalse(bTurn1.isNewCluster)
        val bTurn2 = tracker.assign(noisySample(spkB, 0.04f, 52), durationMs = 2_300L)
        assertTrue(bTurn2.isNewCluster)
        assertEquals("B", bTurn2.clusterId)
    }

    @Test
    fun `hac refinement merges split speaker clusters and preserves user locked labels`() {
        val spkAlice = orthogonalBase(512, 101)
        val spkBob = orthogonalBase(512, 202)
        val bobFarMic = mixWithBase(spkBob, orthogonalBase(512, 203), targetCos = 0.46f)

        val utterances = listOf(
            SpeakerClusterInput("u1", 1, "A", noisySample(spkAlice, 0.08f, 1), durationMs = 2_200L),
            SpeakerClusterInput("u2", 2, "B", noisySample(spkBob, 0.08f, 2), durationMs = 2_400L),
            SpeakerClusterInput("u3", 3, "C", bobFarMic, durationMs = 1_800L),
            SpeakerClusterInput("u4", 4, "C", null, durationMs = 600L)
        )
        val speakers = listOf(
            SpeakerMeta("A", "Alice", "#0284C7", isUserLocked = true),
            SpeakerMeta("B", "说话人 B", "#059669", isUserLocked = false),
            SpeakerMeta("C", "说话人 C", "#D97706", isUserLocked = false)
        )

        val refined = SpeakerClusteringEngine.refineSpeakersHac(utterances, speakers)

        assertEquals("A", refined.utteranceToCluster["u1"])
        val bobCluster = refined.utteranceToCluster["u2"]!!
        assertEquals("B", bobCluster)
        assertEquals("B", refined.utteranceToCluster["u3"])
        assertEquals("B", refined.utteranceToCluster["u4"])
        assertEquals(2, refined.speakers.size)
        assertEquals("Alice", refined.speakers.first { it.clusterId == "A" }.displayName)
    }

    @Test
    fun `hac micro cluster reabsorbs into major cluster and compacts labels A B without gaps`() {
        val spkA = orthogonalBase(512, 401)
        val spkB = orthogonalBase(512, 402)
        // SpkA slightly off-axis micro-turn (cos = 0.30 < 0.41 mergeThreshold, >= 0.25 microReattachThreshold)
        val spkADrift = mixWithBase(spkA, orthogonalBase(512, 403), targetCos = 0.30f)

        val utterances = listOf(
            SpeakerClusterInput("u1", 1, "A", noisySample(spkA, 0.04f, 1), durationMs = 2_500L),
            SpeakerClusterInput("u2", 2, "A", noisySample(spkA, 0.04f, 2), durationMs = 2_400L),
            SpeakerClusterInput("u3", 3, "D", spkADrift, durationMs = 1_400L),
            SpeakerClusterInput("u4", 4, "E", noisySample(spkB, 0.04f, 3), durationMs = 2_200L),
            SpeakerClusterInput("u5", 5, "E", noisySample(spkB, 0.04f, 4), durationMs = 2_100L)
        )
        val refined = SpeakerClusteringEngine.refineSpeakersHac(utterances, emptyList())

        assertEquals(2, refined.speakers.size)
        assertEquals(listOf("A", "B"), refined.speakers.map { it.clusterId })
        assertEquals("A", refined.utteranceToCluster["u3"])
        assertEquals("B", refined.utteranceToCluster["u4"])
    }

    @Test
    fun `hac supports exact target speaker count K while preserving SELF`() {
        val spkSelf = orthogonalBase(512, 500)
        val spk1 = orthogonalBase(512, 501)
        val spk2 = orthogonalBase(512, 502)
        val spk3 = orthogonalBase(512, 503)

        val utterances = listOf(
            SpeakerClusterInput("u0", 0, "SELF", spkSelf, durationMs = 2_000L),
            SpeakerClusterInput("u1", 1, "A", noisySample(spk1, 0.03f, 1), durationMs = 2_100L),
            SpeakerClusterInput("u2", 2, "B", noisySample(spk2, 0.03f, 2), durationMs = 2_100L),
            SpeakerClusterInput("u3", 3, "C", noisySample(spk3, 0.03f, 3), durationMs = 2_100L)
        )
        val metas = listOf(
            SpeakerMeta("SELF", "我 (本人)", "#64748B", isUserLocked = true, isSelfVoice = true)
        )

        val resK2 = SpeakerClusteringEngine.refineSpeakersHac(utterances, metas, targetSpeakerCount = 2)
        assertEquals("SELF", resK2.utteranceToCluster["u0"])
        val distinctNonSelf = setOf(
            resK2.utteranceToCluster["u1"],
            resK2.utteranceToCluster["u2"],
            resK2.utteranceToCluster["u3"]
        )
        assertEquals(1, distinctNonSelf.size)
        assertEquals(2, resK2.speakers.size)
    }

    @Test
    fun `hac runs under 500ms on 200 utterances`() {
        val bases = List(6) { idx -> orthogonalBase(512, 1000 + idx * 37) }
        val utts = List(200) { i ->
            val spkIdx = i % bases.size
            val cid = SpeakerClusteringEngine.clusterIdForIndex(i % 12)
            SpeakerClusterInput(
                utteranceId = "u_$i",
                seqIndex = i,
                currentClusterId = cid,
                embedding = noisySample(bases[spkIdx], 0.03f, i + 500),
                durationMs = 2_000L
            )
        }
        val metas = List(12) { idx ->
            val cid = SpeakerClusteringEngine.clusterIdForIndex(idx)
            SpeakerMeta(cid, "说话人 $cid", SpeakerClusteringEngine.colorForClusterId(cid))
        }
        val res = SpeakerClusteringEngine.refineSpeakersHac(utts, metas)
        assertTrue("Expected < 500ms, got ${res.elapsedMs}ms", res.elapsedMs < 500L)
        assertEquals(6, res.speakers.size)
    }

    @Test
    fun `hac splits pre-merged unlocked daily cluster into distinct speakers`() {
        val spk1 = orthogonalBase(512, 301)
        val spk2 = orthogonalBase(512, 302)
        val spk3 = orthogonalBase(512, 303)
        val utts = listOf(
            SpeakerClusterInput("u0", 0, "A", noisySample(spk1, 0.03f, 1), durationMs = 2_000L),
            SpeakerClusterInput("u1", 1, "A", noisySample(spk2, 0.03f, 2), durationMs = 2_000L),
            SpeakerClusterInput("u2", 2, "A", noisySample(spk1, 0.03f, 3), durationMs = 2_000L),
            SpeakerClusterInput("u3", 3, "A", noisySample(spk3, 0.03f, 4), durationMs = 2_000L),
            SpeakerClusterInput("u4", 4, "A", noisySample(spk2, 0.03f, 5), durationMs = 2_000L)
        )
        val metas = listOf(SpeakerMeta("A", "说话人 A", "#0284C7", isUserLocked = false))
        val res = SpeakerClusteringEngine.refineSpeakersHac(utts, metas)

        assertEquals(3, res.speakers.size)
        assertEquals(res.utteranceToCluster["u0"], res.utteranceToCluster["u2"])
        assertEquals(res.utteranceToCluster["u1"], res.utteranceToCluster["u4"])
        assertTrue(res.utteranceToCluster["u0"] != res.utteranceToCluster["u1"])
        assertTrue(res.utteranceToCluster["u1"] != res.utteranceToCluster["u3"])
    }
}
