package com.dkapp.session

/**
 * 会话期息屏节能与热节流决策器（纯 Kotlin 逻辑，方便单测验证）：
 * - 亮屏且正常温度：保留实时预览与用户配置 MT 线程数；
 * - 息屏态：暂停 1.5s/流式灰字预览并将 Hy-MT3 降为至多 2 核后台补译；
 * - 温度 >= SEVERE (4)：暂停实时 MT 写入 PENDING 待补译，100% 保底 M4A 录音与断句不断流。
 */
data class PowerThermalDecision(
    val allowLivePreview: Boolean,
    val effectiveMtThreads: Int,
    val pauseLiveMt: Boolean
)

object SessionPowerThermalPolicy {
    const val THERMAL_STATUS_MODERATE = 3
    const val THERMAL_STATUS_SEVERE = 4

    fun evaluate(
        isScreenOff: Boolean,
        thermalStatus: Int,
        configuredMtThreads: Int
    ): PowerThermalDecision {
        val clamped = configuredMtThreads.coerceIn(1, 8)
        val severe = thermalStatus >= THERMAL_STATUS_SEVERE
        val moderate = thermalStatus >= THERMAL_STATUS_MODERATE
        val effectiveThreads = when {
            severe || isScreenOff -> minOf(clamped, 2)
            moderate -> minOf(clamped, 3)
            else -> clamped
        }
        return PowerThermalDecision(
            allowLivePreview = !isScreenOff && !severe,
            effectiveMtThreads = effectiveThreads,
            pauseLiveMt = severe
        )
    }

    fun resolveIdleMtThreads(
        configuredIdleThreads: Int,
        isScreenOff: Boolean = false,
        thermalStatus: Int = 0
    ): Int {
        val clamped = configuredIdleThreads.coerceIn(1, 8)
        return when {
            thermalStatus >= THERMAL_STATUS_SEVERE -> minOf(clamped, 2)
            isScreenOff -> minOf(clamped, 4)
            thermalStatus >= THERMAL_STATUS_MODERATE -> minOf(clamped, 4)
            else -> clamped
        }
    }
}
