package com.dkapp.session

import com.dkapp.data.db.ProcessingStates
import com.dkapp.data.db.TranslationStates
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.repo.PendingRangePersistResult
import com.dkapp.data.repo.SampleSpan
import com.dkapp.data.repo.SampleSpanOps
import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.SpokenLanguage
import com.dkapp.nlp.DanishEntity
import com.dkapp.nlp.DanishEntityEngine
import com.dkapp.nlp.EntityType
import kotlinx.coroutines.CancellationException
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

    fun snapshotBoundaries(): List<LanguageBoundary> = synchronized(lock) {
        boundaries.toList()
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
        fallbackAsr: ActiveAsrKind,
        snap: List<LanguageBoundary> = snapshotBoundaries()
    ): List<SlicedSegment> {
        if (samples.isEmpty() || endSample <= startSample) return emptyList()
        val span = endSample - startSample
        require(span == samples.size.toLong()) {
            "sliceByBoundaries 采样区间长度($span)与样本数(${samples.size})不一致"
        }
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
        for (boundarySample in splits + endSample) {
            if (boundarySample <= cur) continue
            val b = snap.lastOrNull { it.startSample <= cur } ?: snap.first()
            val fromIdx = (cur - startSample).toInt()
            val toIdx = (boundarySample - startSample).toInt()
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
internal const val LOW_CONFIDENCE_THRESHOLD = 0.55f

internal object AudioSegmentBounds {
    fun safeEndMs(startMs: Long, endMs: Long, minDurationMs: Long = 50L): Long =
        endMs.coerceAtLeast(startMs.coerceAtLeast(0L) + minDurationMs)
}

internal data class UtterancePinResult(
    val savedUtterance: UtteranceEntity,
    val pinnedError: String? = null
)

/**
 * C04：逐句定稿先落盘 utterance，成功后立即标记 COMMITTED 并触发 [onCommitted]；
 * 随后单独执行实体钉选，钉选失败不得回退为未提交或重复入队待补识别。
 */
internal suspend fun saveUtteranceThenPinEntities(
    utterance: UtteranceEntity,
    reconciler: SegmentReconciler,
    upsertUtterance: suspend (UtteranceEntity) -> Unit,
    replacePinnedEntities: suspend () -> Unit,
    onCommitted: (UtteranceEntity) -> Unit
): UtterancePinResult {
    upsertUtterance(utterance)
    reconciler.markCommitted(utterance.sessionId, utterance.seqIndex)
    onCommitted(utterance)
    return try {
        replacePinnedEntities()
        UtterancePinResult(savedUtterance = utterance, pinnedError = null)
    } catch (ce: CancellationException) {
        throw ce
    } catch (pinErr: Throwable) {
        UtterancePinResult(
            savedUtterance = utterance,
            pinnedError = pinErr.message ?: pinErr::class.java.simpleName
        )
    }
}

internal data class PreUpsertFailureResult(
    val persisted: Boolean,
    val rangeId: String?,
    val errorDetail: String?
)

/**
 * C04：首次落盘前异常（CancellationException 与普通异常）统一通过既有 persistPendingAudioRange 持久化；
 * 若持久化失败或抛错，不得假报成功，必须标记失败并触发可恢复状态与分段保留。
 */
internal suspend fun persistUncommittedSegmentFailure(
    sessionId: String,
    seqIndex: Int,
    reasonTag: String,
    reconciler: SegmentReconciler,
    persistRange: suspend (reason: String) -> PendingRangePersistResult,
    onPersistFailure: suspend (detail: String) -> Unit
): PreUpsertFailureResult {
    val pr = try {
        persistRange(reasonTag)
    } catch (ce: CancellationException) {
        val msg = ce.message ?: ce::class.java.simpleName
        val failDetail = "PERSIST_THREW:$msg"
        reconciler.markBlankOrFailed(sessionId, seqIndex, failDetail)
        onPersistFailure(failDetail)
        throw ce
    } catch (persistErr: Throwable) {
        val msg = persistErr.message ?: persistErr::class.java.simpleName
        val failDetail = "PERSIST_THREW:$msg"
        reconciler.markBlankOrFailed(sessionId, seqIndex, failDetail)
        onPersistFailure(failDetail)
        return PreUpsertFailureResult(persisted = false, rangeId = null, errorDetail = failDetail)
    }
    return if (pr.isPersisted) {
        reconciler.markPendingAudio(sessionId, seqIndex, reasonTag)
        PreUpsertFailureResult(persisted = true, rangeId = pr.rangeId, errorDetail = null)
    } else {
        val failDetail = "PERSIST_FAILED:${pr.rangeId}"
        reconciler.markBlankOrFailed(sessionId, seqIndex, failDetail)
        onPersistFailure(failDetail)
        PreUpsertFailureResult(persisted = false, rangeId = pr.rangeId, errorDetail = failDetail)
    }
}

internal data class ResolvedCommitAudioRange(
    val startSample: Long,
    val endSample: Long,
    val exactEndClamped: Long,
    val samples: FloatArray,
    val usedFallback: Boolean
)

/**
 * C02：仅保留与 `[maxOf(0, lastCommittedEndSample), endArchSample)` 的真实重叠区间，
 * 裁切已提交前半段及超出 `endArchSample` 的越界尾部，保证 `endSample - startSample == samples.size`；
 * 无重叠时返回 null。若扩窗完整读取成功且不跨丢帧缺口则返回扩窗样本，否则回退到裁切后的真实样本。
 */
internal fun resolveCommitAudioRange(
    epochSample: Long,
    segStartSample: Long,
    segSamples: FloatArray,
    endArchSample: Long,
    lastCommittedEndSample: Long,
    preRollSamples: Long = 5_120L,
    tailPadSamples: Long = 1_920L,
    lossGaps: List<SampleSpan> = emptyList(),
    languageBoundaries: List<LanguageBoundary> = emptyList(),
    readExact: (startSample: Long, endSample: Long) -> FloatArray?
): ResolvedCommitAudioRange? {
    if (segSamples.isEmpty()) return null
    val minAllowedStart = maxOf(0L, lastCommittedEndSample)
    val rawStart = epochSample + segStartSample
    val rawEnd = rawStart + segSamples.size.toLong()
    val effectiveStart = maxOf(rawStart, minAllowedStart)
    val effectiveEnd = minOf(rawEnd, endArchSample)
    if (effectiveEnd <= effectiveStart) return null
    val trimFront = (effectiveStart - rawStart).toInt()
    val trimEnd = (rawEnd - effectiveEnd).toInt()
    val trueSamples = if (trimFront == 0 && trimEnd == 0) {
        segSamples
    } else {
        segSamples.copyOfRange(trimFront, segSamples.size - trimEnd)
    }
    val safePre = preRollSamples.coerceAtLeast(0L)
    val safeTail = tailPadSamples.coerceAtLeast(0L)
    // 只限制补音，语音内部的切语点仍交给 sliceByBoundaries 拆分。
    val left = languageBoundaries.lastOrNull { it.startSample <= effectiveStart }?.startSample ?: 0L
    val right = languageBoundaries.firstOrNull { it.startSample >= effectiveEnd }?.startSample ?: endArchSample
    val paddedStart = maxOf(minAllowedStart, epochSample, left, effectiveStart - safePre)
    val paddedEnd = minOf(right, if (endArchSample - effectiveEnd < safeTail) endArchSample else effectiveEnd + safeTail)

    val canUsePadded = paddedEnd > paddedStart &&
        paddedStart <= effectiveStart &&
        paddedEnd >= effectiveEnd &&
        lossGaps.none { SampleSpanOps.overlaps(it.startSample, it.endSample, paddedStart, paddedEnd) }
    if (canUsePadded) {
        val expectedLen = paddedEnd - paddedStart
        if (expectedLen <= Int.MAX_VALUE.toLong()) {
            val padded = readExact(paddedStart, paddedEnd)
            if (padded != null && padded.size.toLong() == expectedLen) {
                return ResolvedCommitAudioRange(
                    startSample = paddedStart,
                    endSample = paddedEnd,
                    exactEndClamped = effectiveEnd,
                    samples = padded,
                    usedFallback = false
                )
            }
        }
    }
    return ResolvedCommitAudioRange(
        startSample = effectiveStart,
        endSample = effectiveEnd,
        exactEndClamped = effectiveEnd,
        samples = trueSamples,
        usedFallback = true
    )
}

/**
 * C03：VAD_ERROR 严格依据帧自身 `[frameStartSample, frameEndSample)` 与语言边界表分段，绝不取生产者当前位置。
 */
internal fun resolveVadErrorSlices(
    frameStartSample: Long,
    frameEndSample: Long,
    languageTimeline: LanguageTimelineRegistry,
    fallbackSource: SpokenLanguage,
    fallbackTarget: SpokenLanguage,
    fallbackAsr: ActiveAsrKind
): List<SampleLanguageRange> {
    val safeStart = frameStartSample.coerceAtLeast(0L)
    val safeEnd = frameEndSample.coerceAtLeast(safeStart)
    if (safeEnd <= safeStart) return emptyList()
    return languageTimeline.sliceRanges(
        startSample = safeStart,
        endSample = safeEnd,
        fallbackSource = fallbackSource,
        fallbackTarget = fallbackTarget,
        fallbackAsr = fallbackAsr
    )
}

internal sealed class RedecodeWindowResult {
    data class Ready(
        val startSample: Long,
        val endSample: Long,
        val samples: FloatArray,
        val expanded: Boolean
    ) : RedecodeWindowResult()

    data class Unavailable(val reason: String) : RedecodeWindowResult()
}

/**
 * C06：手动重识别安全窗口规划器：
 * - 严格要求目标 `[targetStartSample, targetEndSample)` 完整可用且无真实丢帧重叠；
 * - 仅在同语种、无丢帧缺口范围内向左右扩展上下文，严禁跨语言扩窗或仅用相邻句替代目标句。
 */
internal object RedecodeWindowPlanner {
    fun resolve(
        targetStartSample: Long,
        targetEndSample: Long,
        targetSourceLang: SpokenLanguage?,
        targetUtteranceId: String,
        paddingSamples: Long = 2 * 16_000L,
        boundaries: List<LanguageBoundary> = emptyList(),
        utterances: List<UtteranceEntity> = emptyList(),
        lossGaps: List<SampleSpan> = emptyList(),
        sampleRate: Int = 16_000,
        readExact: (startSample: Long, endSample: Long) -> FloatArray?
    ): RedecodeWindowResult {
        if (targetStartSample < 0L || targetEndSample <= targetStartSample) {
            return RedecodeWindowResult.Unavailable("INVALID_TARGET_RANGE")
        }
        if (lossGaps.any { SampleSpanOps.overlaps(it.startSample, it.endSample, targetStartSample, targetEndSample) }) {
            return RedecodeWindowResult.Unavailable("TARGET_OVERLAPS_LOSS_GAP")
        }

        val (safeStart, safeEnd) = resolveSafeBounds(
            targetStart = targetStartSample,
            targetEnd = targetEndSample,
            targetSourceLang = targetSourceLang,
            targetUtteranceId = targetUtteranceId,
            paddingSamples = paddingSamples,
            boundaries = boundaries,
            utterances = utterances,
            lossGaps = lossGaps,
            sampleRate = sampleRate
        ) ?: return RedecodeWindowResult.Unavailable("TARGET_LANGUAGE_CONFLICT")

        val candidates = linkedSetOf(
            safeStart to safeEnd,
            safeStart to targetEndSample,
            targetStartSample to safeEnd,
            targetStartSample to targetEndSample
        )
        for ((cs, ce) in candidates) {
            if (ce <= cs || cs > targetStartSample || ce < targetEndSample) continue
            val expectedLen = ce - cs
            if (expectedLen > Int.MAX_VALUE.toLong()) continue
            val samples = readExact(cs, ce)
            if (samples != null && samples.size.toLong() == expectedLen) {
                return RedecodeWindowResult.Ready(
                    startSample = cs,
                    endSample = ce,
                    samples = samples,
                    expanded = cs < targetStartSample || ce > targetEndSample
                )
            }
        }
        return RedecodeWindowResult.Unavailable("TARGET_AUDIO_INCOMPLETE_OR_EVICTED")
    }

    private fun resolveSafeBounds(
        targetStart: Long,
        targetEnd: Long,
        targetSourceLang: SpokenLanguage?,
        targetUtteranceId: String,
        paddingSamples: Long,
        boundaries: List<LanguageBoundary>,
        utterances: List<UtteranceEntity>,
        lossGaps: List<SampleSpan>,
        sampleRate: Int
    ): Pair<Long, Long>? {
        if (targetSourceLang == null) return targetStart to targetEnd
        val safePad = paddingSamples.coerceAtLeast(0L)
        var safeStart = (targetStart - safePad).coerceAtLeast(0L)
        var safeEnd = if (Long.MAX_VALUE - targetEnd < safePad) Long.MAX_VALUE else targetEnd + safePad

        if (boundaries.isNotEmpty()) {
            val sorted = boundaries.sortedBy { it.startSample }
            val hasInternalConflict = sorted.any {
                it.startSample > targetStart && it.startSample < targetEnd && it.sourceLang != targetSourceLang
            }
            val activeIdx = sorted.indexOfLast { it.startSample <= targetStart }
            if (hasInternalConflict || (activeIdx >= 0 && sorted[activeIdx].sourceLang != targetSourceLang)) {
                return null
            }
            val lastLeftDiffIdx = (activeIdx downTo 0).firstOrNull { sorted[it].sourceLang != targetSourceLang }
            if (lastLeftDiffIdx != null) {
                safeStart = maxOf(safeStart, sorted[lastLeftDiffIdx + 1].startSample.coerceAtMost(targetStart))
            }
            sorted.firstOrNull { it.startSample >= targetEnd && it.sourceLang != targetSourceLang }
                ?.let { safeEnd = minOf(safeEnd, it.startSample) }
        }

        for (u in utterances) {
            if (u.id == targetUtteranceId || u.endMs <= u.startMs) continue
            if (targetSourceLang != SpokenLanguage.DA && SpokenLanguage.fromCodeOrNull(u.sourceLang) == targetSourceLang) continue
            val uStart = (u.startMs * sampleRate.toLong()) / 1_000L
            val uEnd = (u.endMs * sampleRate.toLong()) / 1_000L
            when {
                uEnd <= targetStart -> safeStart = maxOf(safeStart, uEnd)
                uStart >= targetEnd -> safeEnd = minOf(safeEnd, uStart)
                else -> return targetStart to targetEnd
            }
        }

        for (g in lossGaps) {
            if (g.endSample <= g.startSample) continue
            if (g.endSample <= targetStart) safeStart = maxOf(safeStart, g.endSample)
            else if (g.startSample >= targetEnd) safeEnd = minOf(safeEnd, g.startSample)
        }
        return safeStart to safeEnd
    }
}

private val wholeHour = Regex("""(?iu)(?<![\p{L}\p{N}_])(?:kl\.?|klokken)[ \t\u00a0]+([01]?\d|2[0-3])\b(?![.:：]\d)""")
private val meridiem = Regex("""(?i)[ \t\u00a0]*(am|pm)\b""")

private fun redecodeTimes(text: String, entities: List<DanishEntity>): List<String> {
    val times = sortedMapOf<Int, String>()
    fun add(start: Int, end: Int, time: String) {
        val suffix = meridiem.matchAt(text, end)?.groupValues?.get(1).orEmpty()
        times[start] = time + suffix.lowercase()
    }
    for (e in entities) {
        if (e.type == EntityType.TIME) add(e.startIndex, e.endIndex, e.normalizedDisplay)
    }
    for (m in wholeHour.findAll(text)) {
        add(m.range.first, m.range.last + 1, m.groupValues[1].padStart(2, '0') + ":00")
    }
    return times.values.toList()
}

internal fun hasRedecodeClockConflict(existingText: String, newText: String, newEntities: List<DanishEntity>): Boolean {
    val previous = redecodeTimes(existingText, DanishEntityEngine.extractEntities(existingText, includeCnyApprox = false))
    return previous.isNotEmpty() && previous != redecodeTimes(newText, newEntities)
}

// ==================== C05：空译防误完成与失败句安全重试 ====================

internal const val FAILURE_REASON_BLANK_TRANSLATION = "BLANK_TRANSLATION"
internal const val FAILURE_PREFIX_PINNED_ENTITIES = "PINNED_ENTITIES_FAILED:"

internal fun combineFailureReasons(vararg reasons: String?): String? {
    val parts = reasons
        .mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
        .distinct()
    return if (parts.isEmpty()) null else parts.joinToString(";")
}

internal data class LiveTranslationOutcome(
    val chineseTranslation: String,
    val translationState: String,
    val failureReason: String?,
    val isBlankFailure: Boolean
)

/**
 * C05：实时翻译结果校验，空串或纯空白严禁写入 DONE，必须标记 FAILED 并记录显式原因。
 */
internal fun resolveLiveTranslationOutcome(
    rawTranslation: String,
    pinnedError: String?
): LiveTranslationOutcome {
    val pinnedTag = pinnedError?.trim()?.takeIf { it.isNotEmpty() }?.let { "$FAILURE_PREFIX_PINNED_ENTITIES$it" }
    return if (rawTranslation.isBlank()) {
        LiveTranslationOutcome(
            chineseTranslation = "",
            translationState = TranslationStates.FAILED,
            failureReason = combineFailureReasons(pinnedTag, FAILURE_REASON_BLANK_TRANSLATION),
            isBlankFailure = true
        )
    } else {
        LiveTranslationOutcome(
            chineseTranslation = rawTranslation,
            translationState = TranslationStates.DONE,
            failureReason = pinnedTag,
            isBlankFailure = false
        )
    }
}

// ==================== C07：切语与引擎就绪代际协调器 ====================

internal data class EngineSwitchTicket(
    val epoch: Long,
    val needReloadAsr: Boolean,
    val needConfirmMt: Boolean
)

internal data class EngineReadinessSnapshot(
    val epoch: Long,
    val sourceLang: SpokenLanguage,
    val targetLang: SpokenLanguage,
    val desiredAsrKind: ActiveAsrKind,
    val loadedAsrKind: ActiveAsrKind?,
    val asrReady: Boolean,
    val mtReady: Boolean,
    val mtTargetLang: SpokenLanguage?
)

/**
 * C07：以单一锁和单调代际 [epoch] 同步维护「期望语向/引擎」与「实际已就绪语向/引擎」，
 * 防止切语后旧 ASR/MT 就绪状态与新语向短暂并存，或过时预热任务回写就绪状态。
 */
internal class EngineReadinessCoordinator(
    initialSource: SpokenLanguage = SpokenLanguage.DA,
    initialTarget: SpokenLanguage = SpokenLanguage.ZH,
    initialAsr: ActiveAsrKind = ActiveAsrKind.PIANISSIMO_DA
) {
    private val lock = Any()
    private var epoch: Long = 0L
    private var sourceLang: SpokenLanguage = initialSource
    private var targetLang: SpokenLanguage = initialTarget
    private var desiredAsrKind: ActiveAsrKind = initialAsr
    private var loadedAsrKind: ActiveAsrKind? = null
    private var asrReady: Boolean = false
    private var mtReady: Boolean = false
    private var mtTargetLang: SpokenLanguage? = null

    fun invalidateAll(
        source: SpokenLanguage,
        target: SpokenLanguage,
        desiredAsr: ActiveAsrKind
    ): Long = synchronized(lock) {
        epoch += 1L
        sourceLang = source
        targetLang = target
        desiredAsrKind = desiredAsr
        loadedAsrKind = null
        asrReady = false
        mtReady = false
        mtTargetLang = null
        epoch
    }

    fun beginSwitch(
        source: SpokenLanguage,
        target: SpokenLanguage,
        desiredAsr: ActiveAsrKind,
        preserveLoadedAsrIfMatching: Boolean
    ): EngineSwitchTicket = synchronized(lock) {
        val nextEpoch = epoch + 1L
        epoch = nextEpoch
        val keepAsr = preserveLoadedAsrIfMatching && asrReady && loadedAsrKind == desiredAsr
        val keepMt = keepAsr &&
            sourceLang == source &&
            targetLang == target &&
            desiredAsrKind == desiredAsr &&
            mtReady &&
            mtTargetLang == target
        sourceLang = source
        targetLang = target
        desiredAsrKind = desiredAsr
        if (!keepAsr) {
            loadedAsrKind = null
            asrReady = false
        }
        if (!keepMt) {
            mtReady = false
            mtTargetLang = null
        }
        EngineSwitchTicket(
            epoch = nextEpoch,
            needReloadAsr = !keepAsr,
            needConfirmMt = !keepMt
        )
    }

    fun currentEpoch(): Long = synchronized(lock) { epoch }

    fun isEpochCurrent(expectedEpoch: Long): Boolean = synchronized(lock) { epoch == expectedEpoch }

    fun isAsrReady(): Boolean = synchronized(lock) { asrReady && loadedAsrKind == desiredAsrKind }

    fun isAsrReadyFor(asrKind: ActiveAsrKind): Boolean = synchronized(lock) {
        asrReady && loadedAsrKind == asrKind && desiredAsrKind == asrKind
    }

    fun currentEpochForReadyAsr(asrKind: ActiveAsrKind): Long? = synchronized(lock) {
        if (asrReady && loadedAsrKind == asrKind && desiredAsrKind == asrKind) epoch else null
    }

    fun isMtReady(): Boolean = synchronized(lock) { mtReady && mtTargetLang == targetLang }

    fun isMtReadyFor(target: SpokenLanguage): Boolean = synchronized(lock) {
        mtReady && mtTargetLang == target && targetLang == target
    }

    fun isReadyFor(source: SpokenLanguage, target: SpokenLanguage, asrKind: ActiveAsrKind): Boolean =
        synchronized(lock) {
            sourceLang == source &&
                targetLang == target &&
                desiredAsrKind == asrKind &&
                asrReady &&
                loadedAsrKind == asrKind &&
                mtReady &&
                mtTargetLang == target
        }

    fun markAsrReady(expectedEpoch: Long, asrKind: ActiveAsrKind): Boolean = synchronized(lock) {
        if (epoch != expectedEpoch || desiredAsrKind != asrKind) return@synchronized false
        loadedAsrKind = asrKind
        asrReady = true
        true
    }

    fun recordLoadedAsrStale(asrKind: ActiveAsrKind) = synchronized(lock) {
        loadedAsrKind = asrKind
        asrReady = false
    }

    fun clearAsrReady() = synchronized(lock) {
        loadedAsrKind = null
        asrReady = false
    }

    fun markMtReady(expectedEpoch: Long, target: SpokenLanguage): Boolean = synchronized(lock) {
        if (epoch != expectedEpoch || targetLang != target) return@synchronized false
        mtTargetLang = target
        mtReady = true
        true
    }

    fun markMtReadyIfMatchingTarget(target: SpokenLanguage): Boolean = synchronized(lock) {
        if (targetLang != target) return@synchronized false
        mtTargetLang = target
        mtReady = true
        true
    }

    fun clearMtReady() = synchronized(lock) {
        mtTargetLang = null
        mtReady = false
    }

    fun snapshot(): EngineReadinessSnapshot = synchronized(lock) {
        EngineReadinessSnapshot(
            epoch = epoch,
            sourceLang = sourceLang,
            targetLang = targetLang,
            desiredAsrKind = desiredAsrKind,
            loadedAsrKind = loadedAsrKind,
            asrReady = asrReady,
            mtReady = mtReady,
            mtTargetLang = mtTargetLang
        )
    }
}

// ==================== C10：提词快捷短语缓存语种校验 ====================

internal data class QuickPhraseApplyDecision(
    val chineseInput: String,
    val outputText: String,
    val outputLang: SpokenLanguage?,
    val errorMessage: String?
)

/**
 * C10：仅当快捷短语缓存语种与当前目标语种明确一致时才直接填入输出卡；
 * 跨语种或历史未标注语种均清空输出并提示重新翻译，避免英语/丹麦语错用与错播。
 */
internal fun decideQuickPhraseApply(
    phraseChinese: String,
    phraseCachedText: String,
    cachedLang: SpokenLanguage?,
    targetLang: SpokenLanguage
): QuickPhraseApplyDecision = when {
    cachedLang == targetLang -> QuickPhraseApplyDecision(
        chineseInput = phraseChinese,
        outputText = phraseCachedText,
        outputLang = cachedLang,
        errorMessage = null
    )
    cachedLang == null -> QuickPhraseApplyDecision(
        chineseInput = phraseChinese,
        outputText = "",
        outputLang = null,
        errorMessage = "该历史短语未记录语种，请点击「译」重新生成${targetLang.displayName}"
    )
    else -> QuickPhraseApplyDecision(
        chineseInput = phraseChinese,
        outputText = "",
        outputLang = null,
        errorMessage = "该短语仅缓存${cachedLang.displayName}，请点击「译」生成${targetLang.displayName}"
    )
}

internal fun canPlayDanishPromptTts(
    targetLang: SpokenLanguage,
    outputLang: SpokenLanguage?,
    outputText: String,
    isTranslating: Boolean = false
): Boolean = !isTranslating &&
    targetLang == SpokenLanguage.DA &&
    outputLang == SpokenLanguage.DA &&
    outputText.isNotBlank()

internal fun canSavePromptPhrase(
    chineseInput: String,
    outputText: String,
    targetLang: SpokenLanguage,
    outputLang: SpokenLanguage?,
    isTranslating: Boolean = false
): Boolean = !isTranslating &&
    chineseInput.isNotBlank() &&
    outputText.isNotBlank() &&
    outputLang != null &&
    outputLang == targetLang

// ==================== C15：快捷磁贴与前台服务防残留判定 ====================

enum class TileOverlayAction {
    LAUNCH_MAIN_ACTIVITY,
    START_SESSION_AND_OVERLAY,
    AWAIT_STARTING_EXPAND_OVERLAY,
    KEEP_RUNNING_EXPAND_OVERLAY
}

fun decideTileClickAction(
    canDrawOverlays: Boolean,
    hasCoordinator: Boolean,
    hasMicPermission: Boolean,
    isCoreModelsReady: Boolean,
    isSessionRunning: Boolean,
    isSessionStarting: Boolean,
    isStartBlockedByExclusiveTask: Boolean
): TileOverlayAction {
    if (!canDrawOverlays || !hasCoordinator || !hasMicPermission || !isCoreModelsReady) {
        return TileOverlayAction.LAUNCH_MAIN_ACTIVITY
    }
    if (isSessionRunning) {
        return TileOverlayAction.KEEP_RUNNING_EXPAND_OVERLAY
    }
    if (isSessionStarting) {
        return TileOverlayAction.AWAIT_STARTING_EXPAND_OVERLAY
    }
    if (isStartBlockedByExclusiveTask) {
        return TileOverlayAction.LAUNCH_MAIN_ACTIVITY
    }
    return TileOverlayAction.START_SESSION_AND_OVERLAY
}

internal fun shouldAllowAudioForegroundLaunch(micCaptureDisabled: Boolean): Boolean =
    !micCaptureDisabled

internal fun shouldKeepAudioServiceOnStart(
    hasMicPermission: Boolean,
    hasCoordinator: Boolean,
    isCoreModelsReady: Boolean,
    isSessionRunning: Boolean,
    canStartOrIsStarting: Boolean,
    micCaptureDisabled: Boolean = false
): Boolean = !micCaptureDisabled &&
    hasMicPermission &&
    hasCoordinator &&
    (isSessionRunning || (isCoreModelsReady && canStartOrIsStarting))

internal fun shouldAutoStopAudioService(
    wasActive: Boolean,
    isSessionRunning: Boolean,
    isRecordingActive: Boolean,
    isSessionStarting: Boolean,
    idleTimedOut: Boolean
): Boolean {
    if (isSessionRunning || isRecordingActive) return false
    if (wasActive) return true
    return idleTimedOut && !isSessionStarting
}

/** Idle service expiry and permission to open the capturer must be mutually exclusive. */
internal class SessionStartGuard {
    private enum class Phase { IDLE, PREPARING, OPENING, EXPIRED }
    private val phase = java.util.concurrent.atomic.AtomicReference(Phase.IDLE)

    fun begin() = phase.compareAndSet(Phase.IDLE, Phase.PREPARING)
    fun isStarting() = phase.get() != Phase.IDLE
    fun expireIdle() = phase.compareAndSet(Phase.PREPARING, Phase.EXPIRED) || expired()
    fun expired() = phase.get() == Phase.EXPIRED
    fun claimCapture() = phase.compareAndSet(Phase.PREPARING, Phase.OPENING)
    fun finish() = phase.set(Phase.IDLE)
}
