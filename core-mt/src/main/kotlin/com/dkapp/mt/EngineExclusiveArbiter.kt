package com.dkapp.mt

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * 全局独占引擎仲裁器（DK-V3-01 / DK-V1-01 / T02）：
 * 协调实时听译会话、待处理音频后台补识别、7B 会后精校与 Benchmark/压测四类互斥任务，
 * 防止精校期间被词典/语义索引/OCR/Piper 抢占或复用 7B 句柄，也防止压测/精校与活跃录音或补处理并发切换/卸载共享引擎。
 */
enum class EngineOwner {
    NONE,
    LIVE_SESSION,
    CATCH_UP,
    REFINE_7B,
    BENCHMARK
}

data class EngineLease(
    val owner: EngineOwner,
    val token: Long
)

data class LiveReservation(
    val token: Long
)

sealed class LiveAcquireResult {
    data class Acquired(val lease: EngineLease) : LiveAcquireResult()
    data class ReservedAwaitingCatchUp(val reservation: LiveReservation) : LiveAcquireResult()
    data class Blocked(val owner: EngineOwner) : LiveAcquireResult()
}

class EngineExclusiveArbiter {
    private val lock = Any()
    private val nextToken = AtomicLong(0L)
    private var activeLease: EngineLease? = null
    private var liveReservation: LiveReservation? = null
    private val onAvailableListeners = CopyOnWriteArrayList<() -> Unit>()

    fun tryAcquire(owner: EngineOwner): EngineLease? {
        require(owner != EngineOwner.NONE) { "Cannot acquire NONE owner" }
        synchronized(lock) {
            if (activeLease != null || liveReservation != null) return null
            val lease = EngineLease(owner = owner, token = nextToken.incrementAndGet())
            activeLease = lease
            return lease
        }
    }

    /**
     * 实时录音优先申请：若当前空闲则立即授予；若当前仅由后台 `CATCH_UP` 持有则原子登记高优预订，
     * 防止 7B/Benchmark 在取消等待窗口内抢占；若由 7B/Benchmark/另一实时会话持有则返回 Blocked。
     */
    fun tryAcquireOrReserveLive(): LiveAcquireResult {
        synchronized(lock) {
            if (liveReservation != null) {
                return LiveAcquireResult.Blocked(EngineOwner.LIVE_SESSION)
            }
            val cur = activeLease
            return when {
                cur == null -> {
                    val lease = EngineLease(owner = EngineOwner.LIVE_SESSION, token = nextToken.incrementAndGet())
                    activeLease = lease
                    LiveAcquireResult.Acquired(lease)
                }
                cur.owner == EngineOwner.CATCH_UP -> {
                    val res = LiveReservation(token = nextToken.incrementAndGet())
                    liveReservation = res
                    LiveAcquireResult.ReservedAwaitingCatchUp(res)
                }
                else -> LiveAcquireResult.Blocked(cur.owner)
            }
        }
    }

    fun claimReservedLive(reservation: LiveReservation?): EngineLease? {
        if (reservation == null) return null
        synchronized(lock) {
            if (liveReservation?.token != reservation.token || activeLease != null) return null
            liveReservation = null
            val lease = EngineLease(owner = EngineOwner.LIVE_SESSION, token = nextToken.incrementAndGet())
            activeLease = lease
            return lease
        }
    }

    fun cancelLiveReservation(reservation: LiveReservation?) {
        if (reservation == null) return
        val becameIdle = synchronized(lock) {
            if (liveReservation?.token == reservation.token) {
                liveReservation = null
                activeLease == null
            } else {
                false
            }
        }
        if (becameIdle) {
            notifyAvailable()
        }
    }

    /**
     * 将当前持有的租约原子转移给 `CATCH_UP`（签发新令牌，旧令牌释放将被忽略）。
     */
    fun tryTransferToCatchUp(lease: EngineLease?): EngineLease? {
        if (lease == null) return null
        synchronized(lock) {
            if (activeLease?.token != lease.token) return null
            val transferred = EngineLease(owner = EngineOwner.CATCH_UP, token = nextToken.incrementAndGet())
            activeLease = transferred
            return transferred
        }
    }

    fun release(lease: EngineLease?) {
        if (lease == null) return
        val becameIdle = synchronized(lock) {
            if (activeLease?.token == lease.token) {
                activeLease = null
                liveReservation == null
            } else {
                false
            }
        }
        if (becameIdle) {
            notifyAvailable()
        }
    }

    fun currentOwner(): EngineOwner = synchronized(lock) { activeLease?.owner ?: EngineOwner.NONE }

    fun isExclusive7bActive(): Boolean = currentOwner() == EngineOwner.REFINE_7B

    fun isLiveSessionActive(): Boolean = currentOwner() == EngineOwner.LIVE_SESSION

    fun isCatchUpActive(): Boolean = currentOwner() == EngineOwner.CATCH_UP

    fun isBenchmarkActive(): Boolean = currentOwner() == EngineOwner.BENCHMARK

    fun hasLiveReservation(): Boolean = synchronized(lock) { liveReservation != null }

    fun isHeldBy(lease: EngineLease?): Boolean =
        lease != null && synchronized(lock) { activeLease?.token == lease.token }

    /**
     * 仅当 [lease] 为本仲裁器当前活跃的真实 [EngineOwner.BENCHMARK] 租约实例时返回 true；
     * 不改变原 [isHeldBy] 语义。
     */
    fun isHeldByBenchmark(lease: EngineLease?): Boolean =
        lease != null && synchronized(lock) {
            val cur = activeLease
            cur === lease && cur.owner == EngineOwner.BENCHMARK
        }

    /**
     * 辅助引擎统一门控：空授权沿用原独占保护，非空授权仅放行本轮真实 [EngineOwner.BENCHMARK] 租约（空闲亦拒绝无效授权）。
     */
    fun isAllowedForAuxiliary(lease: EngineLease?): Boolean =
        if (lease == null) !isExclusiveNonLiveActive() else isHeldByBenchmark(lease)

    fun isExclusiveNonLiveActive(): Boolean {
        val o = currentOwner()
        return o == EngineOwner.REFINE_7B || o == EngineOwner.BENCHMARK
    }

    fun addOnAvailableListener(listener: () -> Unit) {
        onAvailableListeners.addIfAbsent(listener)
    }

    fun removeOnAvailableListener(listener: () -> Unit) {
        onAvailableListeners.remove(listener)
    }

    private fun notifyAvailable() {
        for (listener in onAvailableListeners) {
            runCatching { listener() }
        }
    }
}
