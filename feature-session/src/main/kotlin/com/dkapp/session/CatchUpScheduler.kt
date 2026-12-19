package com.dkapp.session

import com.dkapp.mt.ActiveAsrKind
import com.dkapp.mt.EngineLease
import com.dkapp.mt.MtGlossaryPair
import com.dkapp.mt.SpokenLanguage
import com.dkapp.nlp.GlossaryEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal enum class CatchUpExecutionState {
    IDLE,
    RUNNING,
    CANCEL_REQUESTED,
    DETACHED_NATIVE_BUSY
}

internal sealed class CatchUpCancelResult {
    data object AlreadyIdle : CatchUpCancelResult()
    data object Completed : CatchUpCancelResult()
    data class TimedOutStillBusy(
        val detachedToken: Long,
        val activeAsrKind: ActiveAsrKind?,
        val usingMt: Boolean
    ) : CatchUpCancelResult()
}

internal enum class CatchUpRunOutcome {
    DONE,
    PAUSED_OR_DEFERRED
}

internal sealed class CatchUpLeaseAttempt {
    data class Acquired(val lease: EngineLease?) : CatchUpLeaseAttempt()
    data object Busy : CatchUpLeaseAttempt()
}

internal data class ParsedGlossarySnapshot(
    val entries: List<GlossaryEntry>,
    val mtPairs: List<MtGlossaryPair>
)

/**
 * 纯 Kotlin 术语快照解析器（S02/S03）：兼容 `[{"da":"...","zh":"..."}]`，
 * 避免 JVM 单测环境下触发 `org.json` stub 异常；解析失败安全返回空快照。
 */
internal fun parseGlossarySnapshotForCatchUp(json: String?): ParsedGlossarySnapshot {
    if (json.isNullOrBlank()) return ParsedGlossarySnapshot(emptyList(), emptyList())
    val entries = mutableListOf<GlossaryEntry>()
    val mtPairs = mutableListOf<MtGlossaryPair>()
    val trimmed = json.trim()
    if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
        return ParsedGlossarySnapshot(emptyList(), emptyList())
    }
    val objRegex = Regex("""\{([^{}]*)\}""")
    val pairRegex = Regex(""""(da|zh)"\s*:\s*"((?:\\.|[^"\\])*)"""")
    for (m in objRegex.findAll(trimmed)) {
        val body = m.groupValues[1]
        var da: String? = null
        var zh: String? = null
        for (pm in pairRegex.findAll(body)) {
            val key = pm.groupValues[1]
            val value = unescapeJsonString(pm.groupValues[2])
            if (key == "da") da = value else if (key == "zh") zh = value
        }
        val cleanDa = da?.trim().orEmpty()
        if (cleanDa.isNotEmpty()) {
            val cleanZh = zh?.trim()?.takeIf { it.isNotEmpty() }
            entries += GlossaryEntry(cleanDa, cleanZh, emptyList())
            if (cleanZh != null) {
                mtPairs += MtGlossaryPair(cleanDa, cleanZh)
            }
        }
    }
    return ParsedGlossarySnapshot(entries, mtPairs)
}

private fun unescapeJsonString(raw: String): String {
    if ('\\' !in raw) return raw
    val sb = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        if (c == '\\' && i + 1 < raw.length) {
            when (val next = raw[i + 1]) {
                '"' -> { sb.append('"'); i += 2 }
                '\\' -> { sb.append('\\'); i += 2 }
                '/' -> { sb.append('/'); i += 2 }
                'b' -> { sb.append('\b'); i += 2 }
                'f' -> { sb.append('\u000C'); i += 2 }
                'n' -> { sb.append('\n'); i += 2 }
                'r' -> { sb.append('\r'); i += 2 }
                't' -> { sb.append('\t'); i += 2 }
                'u' -> {
                    if (i + 5 < raw.length) {
                        val hex = raw.substring(i + 2, i + 6)
                        val code = hex.toIntOrNull(16)
                        if (code != null) {
                            sb.append(code.toChar())
                            i += 6
                        } else {
                            sb.append(c); i++
                        }
                    } else {
                        sb.append(c); i++
                    }
                }
                else -> { sb.append(next); i += 2 }
            }
        } else {
            sb.append(c)
            i++
        }
    }
    return sb.toString()
}

/**
 * 并发安全的补处理单消费者调度器（S02 / S03）：
 * - 单锁串行化入队、消费者启动与退出判断，杜绝退出窗口丢任务与双消费者竞态；
 * - 按 `isEligible` 筛选可运行会话，防止不可运行历史会话阻塞队后活跃会话；
 * - 显式区分 `IDLE` / `RUNNING` / `CANCEL_REQUESTED` / `DETACHED_NATIVE_BUSY`，
 *   超时未退出的原生推理转入 `detachedJobs` 持续追踪，禁止误判取消完成或无保护释放共享引擎。
 */
internal class CatchUpScheduler(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val canRunAny: () -> Boolean,
    private val isEligible: (CatchUpRequest) -> Boolean,
    private val runRequest: suspend (token: Long, req: CatchUpRequest) -> CatchUpRunOutcome,
    private val onError: (sessionId: String, token: Long, error: Throwable) -> Unit = { _, _, _ -> },
    private val onDetachedDrained: () -> Unit = {},
    private val acquireLease: (CatchUpRequest) -> CatchUpLeaseAttempt = { CatchUpLeaseAttempt.Acquired(null) },
    private val releaseLease: (EngineLease?) -> Unit = {}
) {
    /** 测试用确定性调度钩子：在每次锁外退出检查前触发，用于复现退出窗口并发入队竞态。 */
    internal var onBeforeExitCheck: (suspend () -> Unit)? = null

    /** 测试用确定性调度钩子：在通过资格检查后、申请全局租约前触发，用于复现 T02 TOCTOU 竞态。 */
    internal var onBeforeAcquireLease: (suspend (CatchUpRequest) -> Unit)? = null

    /** 测试用确定性调度钩子：在锁外 `acquireLease()` 返回后、重新入锁前触发，用于复现 Busy 唤醒竞态。 */
    internal var onAfterAcquireLease: (suspend (CatchUpRequest, CatchUpLeaseAttempt) -> Unit)? = null

    private val lock = Any()
    private val queue = CatchUpRequestQueue()
    private var nextToken = 0L
    private var consumerActive = false
    private var kickRequested = false
    private var activeConsumerToken = 0L
    private var activeJob: Job? = null
    private var inFlightRequest: CatchUpRequest? = null
    private var state = CatchUpExecutionState.IDLE
    private val detachedJobs = LinkedHashMap<Long, Job>()
    private val nativeBusyByToken = HashMap<Long, Pair<ActiveAsrKind?, Boolean>>()
    private val tokenLeases = HashMap<Long, EngineLease>()
    private val detachedExtraLeases = ArrayList<EngineLease>()
    private var releasingLeasesCount = 0
    private var detachedDrainWaiter: CompletableDeferred<Unit>? = null

    private fun isDrainingDetachedLocked(): Boolean =
        detachedJobs.isNotEmpty() || detachedExtraLeases.isNotEmpty() || releasingLeasesCount > 0

    private fun releaseLeaseTracked(lease: EngineLease) {
        try {
            releaseLease(lease)
        } finally {
            synchronized(lock) {
                releasingLeasesCount = (releasingLeasesCount - 1).coerceAtLeast(0)
                if (!isDrainingDetachedLocked()) {
                    detachedDrainWaiter?.complete(Unit)
                    detachedDrainWaiter = null
                }
            }
        }
    }

    fun enqueue(
        sessionId: String,
        rangeOverrides: Map<String, Pair<SpokenLanguage, SpokenLanguage?>> = emptyMap(),
        rescan: Boolean = true,
        overrideSourceLang: SpokenLanguage? = null,
        overrideTargetLang: SpokenLanguage? = null
    ) {
        synchronized(lock) {
            queue.enqueue(sessionId, rangeOverrides, rescan, overrideSourceLang, overrideTargetLang)
        }
    }

    fun enqueueAndStart(
        sessionId: String,
        rangeOverrides: Map<String, Pair<SpokenLanguage, SpokenLanguage?>> = emptyMap(),
        rescan: Boolean = true,
        overrideSourceLang: SpokenLanguage? = null,
        overrideTargetLang: SpokenLanguage? = null
    ) {
        val jobToStart = synchronized(lock) {
            queue.enqueue(sessionId, rangeOverrides, rescan, overrideSourceLang, overrideTargetLang)
            maybeStartConsumerLocked()
        }
        jobToStart?.start()
    }

    fun kickIfEligible() {
        val jobToStart = synchronized(lock) {
            maybeStartConsumerLocked()
        }
        jobToStart?.start()
    }

    private fun maybeStartConsumerLocked(): Job? {
        pruneCompletedDetachedLocked()
        if (consumerActive) {
            kickRequested = true
            return null
        }
        if (isDrainingDetachedLocked() || !canRunAny()) return null
        if (!queue.hasEligible(isEligible)) return null

        val token = ++nextToken
        consumerActive = true
        kickRequested = false
        activeConsumerToken = token
        state = CatchUpExecutionState.RUNNING
        val job = scope.launch(context = dispatcher, start = CoroutineStart.LAZY) {
            consumeLoop(token)
        }
        activeJob = job
        return job
    }

    private suspend fun consumeLoop(token: Long) {
        val skippedThisPass = HashSet<String>()
        try {
            while (true) {
                onBeforeExitCheck?.invoke()
                val peeked = synchronized(lock) {
                    pruneCompletedDetachedLocked()
                    if (activeConsumerToken != token || detachedJobs.isNotEmpty() || releasingLeasesCount > 0 || !canRunAny()) {
                        if (activeConsumerToken == token) {
                            consumerActive = false
                            activeJob = null
                            activeConsumerToken = 0L
                            state = if (!isDrainingDetachedLocked()) {
                                CatchUpExecutionState.IDLE
                            } else {
                                CatchUpExecutionState.DETACHED_NATIVE_BUSY
                            }
                        }
                        null
                    } else {
                        val next = queue.peekNextEligible { isEligible(it) && it.sessionId !in skippedThisPass }
                        if (next == null) {
                            consumerActive = false
                            activeJob = null
                            activeConsumerToken = 0L
                            state = if (!isDrainingDetachedLocked()) {
                                CatchUpExecutionState.IDLE
                            } else {
                                CatchUpExecutionState.DETACHED_NATIVE_BUSY
                            }
                            null
                        } else {
                            kickRequested = false
                            next
                        }
                    }
                } ?: break

                // 锁外申请全局引擎租约（T02），严禁持状态锁执行外部回调或等待原生任务
                onBeforeAcquireLease?.invoke(peeked)
                val attempt = acquireLease(peeked)
                try {
                    onAfterAcquireLease?.invoke(peeked, attempt)
                } catch (t: Throwable) {
                    if (attempt is CatchUpLeaseAttempt.Acquired && attempt.lease != null) {
                        releaseLease(attempt.lease)
                    }
                    throw t
                }
                var leaseToDrop: EngineLease? = null
                var retryLoop = false
                val req: CatchUpRequest? = try {
                    synchronized(lock) {
                        when (attempt) {
                            CatchUpLeaseAttempt.Busy -> {
                                if (kickRequested &&
                                    activeConsumerToken == token &&
                                    !isDrainingDetachedLocked() &&
                                    canRunAny()
                                ) {
                                    kickRequested = false
                                    retryLoop = true
                                } else if (activeConsumerToken == token) {
                                    consumerActive = false
                                    activeJob = null
                                    activeConsumerToken = 0L
                                    state = if (!isDrainingDetachedLocked()) {
                                        CatchUpExecutionState.IDLE
                                    } else {
                                        CatchUpExecutionState.DETACHED_NATIVE_BUSY
                                    }
                                }
                                null
                            }
                            is CatchUpLeaseAttempt.Acquired -> {
                                val acquiredLease = attempt.lease
                                pruneCompletedDetachedLocked()
                                if (activeConsumerToken != token || detachedJobs.isNotEmpty() || releasingLeasesCount > 0 || !canRunAny()) {
                                    leaseToDrop = acquiredLease
                                    if (activeConsumerToken == token) {
                                        consumerActive = false
                                        activeJob = null
                                        activeConsumerToken = 0L
                                        state = if (!isDrainingDetachedLocked()) {
                                            CatchUpExecutionState.IDLE
                                        } else {
                                            CatchUpExecutionState.DETACHED_NATIVE_BUSY
                                        }
                                    }
                                    null
                                } else {
                                    val polled = queue.pollNextEligible {
                                        it.sessionId == peeked.sessionId &&
                                            isEligible(it) &&
                                            it.sessionId !in skippedThisPass
                                    }
                                    if (polled == null) {
                                        leaseToDrop = acquiredLease
                                        retryLoop = true
                                        null
                                    } else {
                                        if (acquiredLease != null) {
                                            tokenLeases[token] = acquiredLease
                                        }
                                        inFlightRequest = polled
                                        polled
                                    }
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (attempt is CatchUpLeaseAttempt.Acquired && attempt.lease != null) {
                        releaseLease(attempt.lease)
                    }
                    throw t
                }
                if (leaseToDrop != null) {
                    releaseLease(leaseToDrop)
                }
                if (retryLoop) {
                    continue
                }
                if (req == null) {
                    break
                }

                val outcome = try {
                    runRequest(token, req)
                } catch (ce: CancellationException) {
                    synchronized(lock) {
                        queue.enqueue(
                            req.sessionId,
                            req.rangeOverrides,
                            req.rescanRequested,
                            req.overrideSourceLang,
                            req.overrideTargetLang
                        )
                        if (inFlightRequest?.sessionId == req.sessionId) {
                            inFlightRequest = null
                        }
                    }
                    throw ce
                } catch (t: Throwable) {
                    synchronized(lock) {
                        queue.enqueue(
                            req.sessionId,
                            req.rangeOverrides,
                            req.rescanRequested,
                            req.overrideSourceLang,
                            req.overrideTargetLang
                        )
                        if (inFlightRequest?.sessionId == req.sessionId) {
                            inFlightRequest = null
                        }
                    }
                    skippedThisPass += req.sessionId
                    runCatching { onError(req.sessionId, token, t) }
                    continue
                } finally {
                    val leaseToRelease = synchronized(lock) {
                        tokenLeases.remove(token)?.also { releasingLeasesCount++ }
                    }
                    if (leaseToRelease != null) {
                        releaseLeaseTracked(leaseToRelease)
                    }
                }

                synchronized(lock) {
                    if (inFlightRequest?.sessionId == req.sessionId) {
                        inFlightRequest = null
                    }
                    if (outcome == CatchUpRunOutcome.PAUSED_OR_DEFERRED) {
                        queue.enqueue(
                            req.sessionId,
                            req.rangeOverrides,
                            req.rescanRequested,
                            req.overrideSourceLang,
                            req.overrideTargetLang
                        )
                        skippedThisPass += req.sessionId
                    }
                }
            }
        } finally {
            var drainedNow = false
            val leftoverLease: EngineLease?
            val extrasToRelease: List<EngineLease>
            synchronized(lock) {
                nativeBusyByToken.remove(token)
                leftoverLease = tokenLeases.remove(token)
                if (activeConsumerToken == token) {
                    inFlightRequest = null
                    consumerActive = false
                    activeJob = null
                    activeConsumerToken = 0L
                    state = if (!isDrainingDetachedLocked()) {
                        CatchUpExecutionState.IDLE
                    } else {
                        CatchUpExecutionState.DETACHED_NATIVE_BUSY
                    }
                }
                val wasDetached = detachedJobs.remove(token) != null
                if (detachedJobs.isEmpty() && !consumerActive && detachedExtraLeases.isNotEmpty()) {
                    extrasToRelease = ArrayList(detachedExtraLeases)
                    detachedExtraLeases.clear()
                } else {
                    extrasToRelease = emptyList()
                }
                releasingLeasesCount += (if (leftoverLease != null) 1 else 0) + extrasToRelease.size
                pruneCompletedDetachedLocked()
                if (wasDetached && detachedJobs.isEmpty()) {
                    if (!consumerActive && !isDrainingDetachedLocked()) {
                        state = CatchUpExecutionState.IDLE
                    }
                    drainedNow = true
                } else if (extrasToRelease.isNotEmpty() && detachedJobs.isEmpty()) {
                    drainedNow = true
                }
            }
            if (leftoverLease != null) {
                releaseLeaseTracked(leftoverLease)
            }
            for (extra in extrasToRelease) {
                releaseLeaseTracked(extra)
            }
            if (drainedNow) {
                // 严格在所有 CATCH_UP / 转移租约释放完成后再唤醒 awaitAllDetached 与回调
                synchronized(lock) {
                    if (!isDrainingDetachedLocked()) {
                        if (!consumerActive) {
                            state = CatchUpExecutionState.IDLE
                        }
                        detachedDrainWaiter?.complete(Unit)
                        detachedDrainWaiter = null
                    }
                }
                runCatching { onDetachedDrained() }
                kickIfEligible()
            }
        }
    }

    /**
     * 将停录时原子转移而来的 `CATCH_UP` 租约挂载至仍在退出的 detached 原生任务上，
     * 确保其完全退出前 7B/Benchmark 无法抢占共享引擎。
     */
    fun attachLeaseToDetachedOrKeep(lease: EngineLease): Boolean {
        return synchronized(lock) {
            pruneCompletedDetachedLocked()
            if (detachedJobs.isNotEmpty() || consumerActive) {
                detachedExtraLeases += lease
                true
            } else {
                false
            }
        }
    }

    private fun pruneCompletedDetachedLocked() {
        val it = detachedJobs.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value.isCompleted) {
                nativeBusyByToken.remove(e.key)
                it.remove()
            }
        }
        if (!isDrainingDetachedLocked()) {
            detachedDrainWaiter?.complete(Unit)
            detachedDrainWaiter = null
        }
    }

    fun setActiveNativeEngine(token: Long, asrKind: ActiveAsrKind?, usingMt: Boolean) {
        synchronized(lock) {
            if (asrKind == null && !usingMt) {
                nativeBusyByToken.remove(token)
            } else {
                nativeBusyByToken[token] = asrKind to usingMt
            }
        }
    }

    fun isTokenDetached(token: Long): Boolean = synchronized(lock) {
        token in detachedJobs || token != activeConsumerToken
    }

    fun hasDetachedBusy(): Boolean = synchronized(lock) {
        pruneCompletedDetachedLocked()
        isDrainingDetachedLocked()
    }

    fun executionState(): CatchUpExecutionState = synchronized(lock) {
        pruneCompletedDetachedLocked()
        state
    }

    fun pendingCount(): Int = synchronized(lock) { queue.size() }

    fun hasPending(sessionId: String): Boolean = synchronized(lock) { queue.hasPending(sessionId) }

    fun requestCancel() {
        val jobToCancel = synchronized(lock) {
            pruneCompletedDetachedLocked()
            val job = activeJob ?: return
            val tok = activeConsumerToken
            if (!job.isCompleted) {
                detachedJobs[tok] = job
            }
            consumerActive = false
            activeJob = null
            activeConsumerToken = 0L
            state = if (detachedJobs.isNotEmpty()) {
                CatchUpExecutionState.DETACHED_NATIVE_BUSY
            } else {
                CatchUpExecutionState.IDLE
            }
            job
        }
        jobToCancel.cancel()
    }

    suspend fun cancelAndAwait(timeoutMs: Long): CatchUpCancelResult {
        val (tok, job, existingDetached) = synchronized(lock) {
            pruneCompletedDetachedLocked()
            val j = activeJob
            val t = activeConsumerToken
            if (j != null) {
                state = CatchUpExecutionState.CANCEL_REQUESTED
                Triple(t, j, false)
            } else if (detachedJobs.isNotEmpty()) {
                val dt = detachedJobs.keys.first()
                Triple(dt, null, true)
            } else {
                return CatchUpCancelResult.AlreadyIdle
            }
        }
        if (existingDetached) {
            val drained = withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) {
                awaitAllDetached()
                true
            } ?: false
            return if (drained) {
                CatchUpCancelResult.Completed
            } else {
                synchronized(lock) {
                    pruneCompletedDetachedLocked()
                    val stillTok = detachedJobs.keys.firstOrNull()
                    if (stillTok == null) {
                        if (!consumerActive) state = CatchUpExecutionState.IDLE
                        CatchUpCancelResult.Completed
                    } else {
                        val busy = nativeBusyByToken[stillTok]
                        state = CatchUpExecutionState.DETACHED_NATIVE_BUSY
                        CatchUpCancelResult.TimedOutStillBusy(stillTok, busy?.first, busy?.second ?: false)
                    }
                }
            }
        }
        requireNotNull(job)
        job.cancel()
        val joined = if (timeoutMs <= 0L) {
            job.isCompleted
        } else {
            withTimeoutOrNull(timeoutMs) {
                job.cancelAndJoin()
                true
            } ?: false
        }
        if (joined || job.isCompleted) {
            synchronized(lock) {
                pruneCompletedDetachedLocked()
                if (activeConsumerToken == tok) {
                    consumerActive = false
                    activeJob = null
                    activeConsumerToken = 0L
                }
                if (!consumerActive && detachedJobs.isEmpty()) {
                    state = CatchUpExecutionState.IDLE
                }
            }
            return CatchUpCancelResult.Completed
        }
        return synchronized(lock) {
            pruneCompletedDetachedLocked()
            if (job.isCompleted) {
                if (activeConsumerToken == tok) {
                    consumerActive = false
                    activeJob = null
                    activeConsumerToken = 0L
                }
                if (!consumerActive && detachedJobs.isEmpty()) {
                    state = CatchUpExecutionState.IDLE
                }
                CatchUpCancelResult.Completed
            } else {
                detachedJobs[tok] = job
                if (activeConsumerToken == tok) {
                    consumerActive = false
                    activeJob = null
                    activeConsumerToken = 0L
                }
                state = CatchUpExecutionState.DETACHED_NATIVE_BUSY
                val busy = nativeBusyByToken[tok]
                CatchUpCancelResult.TimedOutStillBusy(tok, busy?.first, busy?.second ?: false)
            }
        }
    }

    suspend fun awaitAllDetached() {
        while (true) {
            val waiter = synchronized(lock) {
                pruneCompletedDetachedLocked()
                if (!isDrainingDetachedLocked()) return
                detachedDrainWaiter ?: CompletableDeferred<Unit>().also { detachedDrainWaiter = it }
            }
            waiter.await()
        }
    }
}
