package com.dkapp.mt

import java.util.concurrent.atomic.AtomicLong

/**
 * 全局独占引擎仲裁器（DK-V3-01 / DK-V1-01）：
 * 协调实时听译会话、7B 会后精校与 Benchmark/压测三类互斥任务，
 * 防止精校期间被词典/语义索引/OCR/Piper 抢占或复用 7B 句柄，也防止压测抢占活跃录音引擎。
 */
enum class EngineOwner {
    NONE,
    LIVE_SESSION,
    REFINE_7B,
    BENCHMARK
}

data class EngineLease(
    val owner: EngineOwner,
    val token: Long
)

class EngineExclusiveArbiter {
    private val lock = Any()
    private val nextToken = AtomicLong(0L)
    private var activeLease: EngineLease? = null

    fun tryAcquire(owner: EngineOwner): EngineLease? {
        require(owner != EngineOwner.NONE) { "Cannot acquire NONE owner" }
        synchronized(lock) {
            if (activeLease != null) return null
            val lease = EngineLease(owner = owner, token = nextToken.incrementAndGet())
            activeLease = lease
            return lease
        }
    }

    fun release(lease: EngineLease?) {
        if (lease == null) return
        synchronized(lock) {
            if (activeLease?.token == lease.token) {
                activeLease = null
            }
        }
    }

    fun currentOwner(): EngineOwner = synchronized(lock) { activeLease?.owner ?: EngineOwner.NONE }

    fun isExclusive7bActive(): Boolean = currentOwner() == EngineOwner.REFINE_7B

    fun isLiveSessionActive(): Boolean = currentOwner() == EngineOwner.LIVE_SESSION

    fun isBenchmarkActive(): Boolean = currentOwner() == EngineOwner.BENCHMARK

    fun isExclusiveNonLiveActive(): Boolean {
        val o = currentOwner()
        return o == EngineOwner.REFINE_7B || o == EngineOwner.BENCHMARK
    }
}
