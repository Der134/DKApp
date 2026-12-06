package com.dkapp.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SpeakerClusteringEngineTest {

    private fun orthogonalBase(dim: Int, seed: Int): FloatArray {
        val rng = Random(seed)
        val arr = FloatArray(dim) { (rng.nextFloat() - 0.5f) * 2f }
        return SpeakerClusteringEngine.l2Normalize(arr)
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
        val tracker = SpeakerClusteringEngine.OnlineTracker(similarityThreshold = 0.62f)

        val r1 = tracker.assign(noisySample(spk1, 0.08f, 1))
        assertEquals("A", r1.clusterId)

        // 短句（null embedding）沿用上一说话人 A
        val shortRes = tracker.assign(null)
        assertEquals("A", shortRes.clusterId)

        val r2 = tracker.assign(noisySample(spk2, 0.08f, 2))
        assertEquals("B", r2.clusterId)

        val r3 = tracker.assign(noisySample(spk1, 0.08f, 3))
        assertEquals("A", r3.clusterId)
    }

    @Test
    fun `hac refinement merges split speaker clusters and preserves user locked labels`() {
        val spkAlice = orthogonalBase(512, 101)
        val spkBob = orthogonalBase(512, 202)

        // 模拟会中 Bob 因离麦远近分裂成 B 和 C，同时用户锁定了 Alice (A)
        val utterances = listOf(
            SpeakerClusterInput("u1", 1, "A", noisySample(spkAlice, 0.1f, 1)),
            SpeakerClusterInput("u2", 2, "B", noisySample(spkBob, 0.1f, 2)),
            SpeakerClusterInput("u3", 3, "C", noisySample(spkBob, 0.12f, 3)),
            SpeakerClusterInput("u4", 4, "C", null) // 短句
        )
        val speakers = listOf(
            SpeakerMeta("A", "Alice", "#0284C7", isUserLocked = true),
            SpeakerMeta("B", "说话人 B", "#059669", isUserLocked = false),
            SpeakerMeta("C", "说话人 C", "#D97706", isUserLocked = false)
        )

        val refined = SpeakerClusteringEngine.refineSpeakersHac(utterances, speakers)

        // u1 保持锁定的 Alice("A")
        assertEquals("A", refined.utteranceToCluster["u1"])
        // u2, u3 与短句 u4 合并为同一个说话人（B 或 C），且不应分裂为 2 个
        val bobCluster = refined.utteranceToCluster["u2"]!!
        assertTrue(bobCluster == "B" || bobCluster == "C")
        assertEquals(bobCluster, refined.utteranceToCluster["u3"])
        assertEquals(bobCluster, refined.utteranceToCluster["u4"])
        assertEquals(2, refined.speakers.size)
        assertEquals("Alice", refined.speakers.first { it.clusterId == "A" }.displayName)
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
                embedding = noisySample(bases[spkIdx], 0.03f, i + 500)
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
        // 日常模式遗留记录全员都标为 "A"，无锁定时 HAC 应从单例聚类自动拆出 3 位说话人
        val utts = listOf(
            SpeakerClusterInput("u0", 0, "A", noisySample(spk1, 0.03f, 1)),
            SpeakerClusterInput("u1", 1, "A", noisySample(spk2, 0.03f, 2)),
            SpeakerClusterInput("u2", 2, "A", noisySample(spk1, 0.03f, 3)),
            SpeakerClusterInput("u3", 3, "A", noisySample(spk3, 0.03f, 4)),
            SpeakerClusterInput("u4", 4, "A", noisySample(spk2, 0.03f, 5))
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
