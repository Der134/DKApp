package com.dkapp.session

import com.dkapp.data.db.ProcessingStates
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.SpokenLanguage
import com.dkapp.nlp.DanishEntity
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 线程安全的统一采集采样时间基跟踪器（生产者端原子戳记）：
 * - 修复外放静音期跳过 archiveRingBuffer 的累计漂移，并修复双队列拥塞丢帧导致的下游时间轴前移；
 * - [advanceRange] 在采集回调瞬间原子分配 `[startSample, endSample)`，供编码队列与 VAD/ASR 队列共享。
 */
internal class AudioTimelineTracker(
    private val sampleRate: Int = 16_000
) {
    private val totalSamples = AtomicLong(0L)

    fun reset() {
        totalSamples.set(0L)
    }

    fun advance(sampleCount: Int): Long {
        if (sampleCount <= 0) return totalSamples.get()
        return totalSamples.addAndGet(sampleCount.toLong())
    }

    fun advanceRange(sampleCount: Int): Pair<Long, Long> {
        if (sampleCount <= 0) {
            val cur = totalSamples.get()
            return cur to cur
        }
        val end = totalSamples.addAndGet(sampleCount.toLong())
        return (end - sampleCount.toLong()) to end
    }

    fun totalSamplesWritten(): Long = totalSamples.get()

    fun sampleToMs(sampleIndex: Long): Long =
        ((sampleIndex.coerceAtLeast(0L) * 1000L) / sampleRate).coerceAtLeast(0L)
}

/**
 * 停录三态互斥对账器（§6.3）：
 * 每个已接收片段按 (sessionId, seqIndex) 严格落入以下互斥且完整的三态之一：
 * - COMMITTED（已提交）
 * - BLANK_OR_FAILED（明确空白或失败，失败须有原因）
 * - PENDING_AUDIO（已持久保存待处理）
 */
internal data class SegmentReconciliationEntry(
    val sessionId: String,
    val seqIndex: Int,
    val state: String,
    val reason: String? = null
)

internal class SegmentReconciler {
    private val entries = ConcurrentHashMap<Pair<String, Int>, SegmentReconciliationEntry>()

    fun recordReceived(sessionId: String, seqIndex: Int) {
        entries.putIfAbsent(
            sessionId to seqIndex,
            SegmentReconciliationEntry(sessionId, seqIndex, ProcessingStates.PENDING_AUDIO, "RECEIVED")
        )
    }

    fun markCommitted(sessionId: String, seqIndex: Int) {
        entries[sessionId to seqIndex] = SegmentReconciliationEntry(
            sessionId, seqIndex, ProcessingStates.COMMITTED, null
        )
    }

    fun markBlankOrFailed(sessionId: String, seqIndex: Int, reason: String) {
        require(reason.isNotBlank()) { "BLANK_OR_FAILED 必须提供明确原因" }
        entries[sessionId to seqIndex] = SegmentReconciliationEntry(
            sessionId, seqIndex, ProcessingStates.BLANK_OR_FAILED, reason
        )
    }

    fun markPendingAudio(sessionId: String, seqIndex: Int, reason: String) {
        entries[sessionId to seqIndex] = SegmentReconciliationEntry(
            sessionId, seqIndex, ProcessingStates.PENDING_AUDIO, reason
        )
    }

    fun snapshot(sessionId: String): List<SegmentReconciliationEntry> =
        entries.values.filter { it.sessionId == sessionId }.sortedBy { it.seqIndex }

    fun clearSession(sessionId: String) {
        entries.keys.removeIf { it.first == sessionId }
    }
}

/**
 * 采样点划界的逐段语言归属边界表（D04）：
 * 同一会议切换语言时保持 sessionId 不变、录音不断流，跨界语音片段按采样边界切分为前后两段独立归属。
 */
internal data class LanguageBoundary(
    val startSample: Long,
    val sourceLang: SpokenLanguage,
    val targetLang: SpokenLanguage,
    val asrEngine: ActiveAsrKind
)

internal data class SampleLanguageRange(
    val startSample: Long,
    val endSample: Long,
    val sourceLang: SpokenLanguage,
    val targetLang: SpokenLanguage,
    val asrEngine: ActiveAsrKind
)

internal data class SlicedSegment(
    val startSample: Long,
    val endSample: Long,
    val sourceLang: SpokenLanguage,
    val targetLang: SpokenLanguage,
    val asrEngine: ActiveAsrKind,
    val samples: FloatArray
)

internal class LanguageTimelineRegistry {
    private val lock = Any()
    private val boundaries = mutableListOf<LanguageBoundary>()

    fun reset(source: SpokenLanguage, target: SpokenLanguage, asrEngine: ActiveAsrKind) {
        synchronized(lock) {
            boundaries.clear()
            boundaries.add(LanguageBoundary(0L, source, target, asrEngine))
        }
    }

    fun recordSwitch(atSample: Long, source: SpokenLanguage, target: SpokenLanguage, asrEngine: ActiveAsrKind) {
        synchronized(lock) {
            val safeSample = atSample.coerceAtLeast(0L)
            val last = boundaries.lastOrNull()
            if (last != null && last.startSample == safeSample) {
                boundaries[boundaries.lastIndex] = LanguageBoundary(safeSample, source, target, asrEngine)
            } else if (last != null && safeSample < last.startSample) {
                // 极少见迟到边界按采样点有序插入，保持不变量
                val idx = boundaries.indexOfFirst { it.startSample > safeSample }
                if (idx >= 0) {
                    boundaries.add(idx, LanguageBoundary(safeSample, source, target, asrEngine))
                } else {
                    boundaries.add(LanguageBoundary(safeSample, source, target, asrEngine))
                }
            } else {
                boundaries.add(LanguageBoundary(safeSample, source, target, asrEngine))
            }
        }
    }

    fun activeAt(sample: Long): LanguageBoundary? = synchronized(lock) {
        boundaries.lastOrNull { it.startSample <= sample } ?: boundaries.firstOrNull()
    }

    /**
     * 零拷贝区间切分（供 L3 温控纯录与队列丢帧持久化待处理音频区间使用）。
     */
    fun sliceRanges(
        startSample: Long,
        endSample: Long,
        fallbackSource: SpokenLanguage,
        fallbackTarget: SpokenLanguage,
        fallbackAsr: ActiveAsrKind
    ): List<SampleLanguageRange> {
        if (endSample <= startSample) return emptyList()
        val snap = synchronized(lock) { boundaries.toList() }
        if (snap.isEmpty()) {
            return listOf(SampleLanguageRange(startSample, endSample, fallbackSource, fallbackTarget, fallbackAsr))
        }
        val splits = snap.filter { it.startSample > startSample && it.startSample < endSample }
            .map { it.startSample }
            .distinct()
            .sorted()
        if (splits.isEmpty()) {
            val b = snap.lastOrNull { it.startSample <= startSample } ?: snap.first()
            return listOf(SampleLanguageRange(startSample, endSample, b.sourceLang, b.targetLang, b.asrEngine))
        }
        val out = mutableListOf<SampleLanguageRange>()
        var cur = startSample
        for (boundarySample in splits + endSample) {
            if (boundarySample <= cur) continue
            val b = snap.lastOrNull { it.startSample <= cur } ?: snap.first()
            out += SampleLanguageRange(cur, boundarySample, b.sourceLang, b.targetLang, b.asrEngine)
            cur = boundarySample
        }
        return out
    }

    fun sliceByBoundaries(
        startSample: Long,
        endSample: Long,
        samples: FloatArray,
        fallbackSource: SpokenLanguage,
        fallbackTarget: SpokenLanguage,
        fallbackAsr: ActiveAsrKind
    ): List<SlicedSegment> {
        if (samples.isEmpty() || endSample <= startSample) return emptyList()
        val snap = synchronized(lock) { boundaries.toList() }
        if (snap.isEmpty()) {
            return listOf(
                SlicedSegment(startSample, endSample, fallbackSource, fallbackTarget, fallbackAsr, samples)
            )
        }
        val splits = snap.filter { it.startSample > startSample && it.startSample < endSample }
            .map { it.startSample }
            .distinct()
            .sorted()
        if (splits.isEmpty()) {
            val b = snap.lastOrNull { it.startSample <= startSample } ?: snap.first()
            return listOf(
                SlicedSegment(startSample, endSample, b.sourceLang, b.targetLang, b.asrEngine, samples)
            )
        }
        val out = mutableListOf<SlicedSegment>()
        var cur = startSample
        val totalSpan = (endSample - startSample).toDouble()
        for (boundarySample in splits + endSample) {
            if (boundarySample <= cur) continue
            val b = snap.lastOrNull { it.startSample <= cur } ?: snap.first()
            val fromIdx = (((cur - startSample) / totalSpan) * samples.size).toInt().coerceIn(0, samples.size)
            val toIdx = (((boundarySample - startSample) / totalSpan) * samples.size).toInt().coerceIn(fromIdx, samples.size)
            if (toIdx > fromIdx) {
                out += SlicedSegment(
                    startSample = cur,
                    endSample = boundarySample,
                    sourceLang = b.sourceLang,
                    targetLang = b.targetLang,
                    asrEngine = b.asrEngine,
                    samples = samples.copyOfRange(fromIdx, toIdx)
                )
            }
            cur = boundarySample
        }
        return out
    }
}

/**
 * 线程安全的 L3 温控纯录待处理区间追踪器（修复切语/滞后帧竞态导致的重叠或漏段）：
 * - 单锁维护 `activeStartSample` 与单调水位线 `highWaterSample`；
 * - 滞后帧传入小于水位线的 `startSample` 不会重开已刷盘区间。
 */
internal class ThermalL3RangeTracker {
    data class ClosedL3Range(val startSample: Long, val endSample: Long)

    private val lock = Any()
    private var activeStartSample: Long? = null
    private var highWaterSample: Long = 0L

    fun open(startSample: Long) {
        synchronized(lock) {
            if (activeStartSample != null) return
            val effectiveStart = maxOf(startSample.coerceAtLeast(0L), highWaterSample)
            activeStartSample = effectiveStart
        }
    }

    fun splitAt(boundarySample: Long, keepOpen: Boolean): ClosedL3Range? {
        synchronized(lock) {
            val start = activeStartSample
            val safeBoundary = boundarySample.coerceAtLeast(0L)
            if (start == null) {
                highWaterSample = maxOf(highWaterSample, safeBoundary)
                if (keepOpen) {
                    activeStartSample = highWaterSample
                }
                return null
            }
            val closed = if (safeBoundary > start) {
                ClosedL3Range(start, safeBoundary)
            } else {
                null
            }
            highWaterSample = maxOf(highWaterSample, maxOf(start, safeBoundary))
            activeStartSample = if (keepOpen) highWaterSample else null
            return closed
        }
    }

    fun close(endSample: Long): ClosedL3Range? = splitAt(endSample, keepOpen = false)

    fun reset() {
        synchronized(lock) {
            activeStartSample = null
            highWaterSample = 0L
        }
    }
}

internal sealed class MergeStopResult {
    data class Complete(val durationMs: Long, val segmentCount: Int) : MergeStopResult()
    data class Partial(
        val durationMs: Long,
        val segmentCount: Int,
        val gaps: List<com.dkapp.data.repo.SampleSpan>,
        val anomalies: List<String>
    ) : MergeStopResult()
    data class PendingRecovery(val reason: String, val retainedSegmentCount: Int) : MergeStopResult()
    data object NoAudio : MergeStopResult()
}

/**
 * 会话代际守卫（R05）：防止异步分段回调跨越会话重启污染新会话的语向、序号或状态。
 */
internal class SessionGenerationGuard {
    private val generation = java.util.concurrent.atomic.AtomicLong(0L)

    fun nextSessionGeneration(): Long = generation.incrementAndGet()
    fun current(): Long = generation.get()
    fun isCurrent(capturedGeneration: Long): Boolean = generation.get() == capturedGeneration
}

/**
 * 增量实体缓存（DK-V2-08）：避免长会话每次新增一句即全量重算 extractEntities O(n²)。
 */
internal class UtteranceEntityCache {
    private data class Key(val text: String, val sourceLang: String?, val rateBits: Long)
    private data class Entry(val key: Key, val entities: List<DanishEntity>)

    private val cache = HashMap<String, Entry>()

    fun getOrCompute(
        utteranceId: String,
        text: String,
        sourceLang: String?,
        dkkToCnyRate: Double,
        extractor: (String, Double) -> List<DanishEntity>
    ): List<DanishEntity> {
        if (sourceLang != "da") {
            cache.remove(utteranceId)
            return emptyList()
        }
        val key = Key(text, sourceLang, dkkToCnyRate.toBits())
        val existing = cache[utteranceId]
        if (existing != null && existing.key == key) {
            return existing.entities
        }
        val computed = extractor(text, dkkToCnyRate)
        cache[utteranceId] = Entry(key, computed)
        return computed
    }

    fun retainOnly(activeIds: Set<String>) {
        cache.keys.retainAll(activeIds)
    }

    fun clear() {
        cache.clear()
    }
}

/**
 * 暂停态切源与内录授权失效/撤销状态机（DK-V2-03 / DK-V2-05 / D05）：
 * - 暂停期间切源绝不自动解除暂停；
 * - 迟到的授权回调不得改变已暂停/已切换状态；
 * - 内录授权拒绝或系统撤销时明确暂停并提示用户选择音源，严禁自动切回麦克风。
 */
internal data class CaptureControlState(
    val isSessionRunning: Boolean = false,
    val isPaused: Boolean = false,
    val activeAudioSource: String = "MIC",
    val needsAudioSourceSelection: Boolean = false,
    val pendingConsentRequestId: Long? = null,
    val statusMessage: String = ""
)

internal object CaptureSourceStateMachine {
    fun onMediaProjectionRequestStarted(state: CaptureControlState, requestId: Long): CaptureControlState =
        state.copy(
            pendingConsentRequestId = requestId,
            statusMessage = "等待系统内录授权（AudioPlaybackCapture）..."
        )

    fun onMediaProjectionGranted(
        state: CaptureControlState,
        requestId: Long
    ): Pair<CaptureControlState, Boolean> {
        if (!state.isSessionRunning) return state to false
        if (state.pendingConsentRequestId != null && state.pendingConsentRequestId != requestId) {
            return state to false
        }
        // 迟到回调若处于暂停态，保持暂停状态不变，仅切换已授权音源而不恢复采集
        return state.copy(
            activeAudioSource = "PLAYBACK",
            needsAudioSourceSelection = false,
            pendingConsentRequestId = null,
            statusMessage = if (state.isPaused) {
                "系统内录已就绪（当前仍保持暂停）"
            } else {
                "系统内录已激活 (AudioPlaybackCapture · 捕获媒体/网页音轨)"
            }
        ) to true
    }

    fun onMediaProjectionDeniedOrRevoked(
        state: CaptureControlState,
        requestId: Long? = null,
        revoked: Boolean = false
    ): CaptureControlState {
        if (requestId != null && state.pendingConsentRequestId != null && state.pendingConsentRequestId != requestId) {
            return state
        }
        // D05：严格暂停并提示用户选择音源，严禁自动切回麦克风
        return state.copy(
            isPaused = true,
            needsAudioSourceSelection = true,
            pendingConsentRequestId = null,
            statusMessage = if (revoked) {
                "系统内录已失效，已暂停收音，请手动选择音源（麦克风 / 重新授权内录）"
            } else {
                "未授予系统内录权限，已暂停收音，请手动选择音源（麦克风 / 重试内录）"
            }
        )
    }

    fun onExplicitSourceSelected(state: CaptureControlState, targetSource: String): CaptureControlState =
        state.copy(
            activeAudioSource = targetSource,
            needsAudioSourceSelection = false,
            pendingConsentRequestId = null
            // 显式保留 state.isPaused 不变
        )
}

/**
 * 语音段边界与队列溢出检查辅助（保证单段音频不产生负时长）。
 */
internal object AudioSegmentBounds {
    fun safeEndMs(startMs: Long, endMs: Long, minDurationMs: Long = 50L): Long =
        endMs.coerceAtLeast(startMs.coerceAtLeast(0L) + minDurationMs)
}
