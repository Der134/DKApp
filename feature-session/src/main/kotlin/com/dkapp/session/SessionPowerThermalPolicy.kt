package com.dkapp.session

import android.os.PowerManager

/**
 * 温控保护档位（严格遵循 Q3 与 SPEC）：
 * - L0_NORMAL：系统热状态 NONE 且电池温度 < 39.0°C（亮屏）
 * - L1_SCREEN_OFF：息屏且未达 L2/L3
 * - L2_LIGHT_MODERATE：LIGHT(1) / MODERATE(2) 或电池温度 >= 39.0°C（关闭 1.5s 预览、限制 MT 线程、暂缓声纹）
 * - L3_SEVERE：SEVERE(3)+ 或电池温度 >= 43.0°C（暂停实时 ASR、MT 与声纹，持续 M4A 纯录并落盘带语向待处理区间）
 */
enum class ThermalTier {
    L0_NORMAL,
    L1_SCREEN_OFF,
    L2_LIGHT_MODERATE,
    L3_SEVERE
}

/**
 * 会话期息屏节能与完整热节流决策结果。
 */
data class PowerThermalDecision(
    val tier: ThermalTier,
    val allowLivePreview: Boolean,
    val effectiveMtThreads: Int,
    val pauseLiveMt: Boolean,
    val pauseLiveAsr: Boolean = false,
    val allowVoiceprint: Boolean = true
)

data class ThermalPolicyProfile(
    val moderateLiveCap: Int = 3,
    val moderateIdleCap: Int = 4,
    val screenOffLiveCap: Int = 2,
    val screenOffIdleCap: Int = 4,
    val severeCap: Int = 2
)

/**
 * 降温滞回与防抖参数（默认值仅作安全初值；正式值待双机 4A/4B 实测标定，见方案 §10.4 / §13.4）。
 */
data class ThermalHysteresisConfig(
    val l2ExitTempTenthsC: Int = 375,
    val l3ExitTempTenthsC: Int = 410,
    val dwellMs: Long = 15_000L,
    val maxCatchUpItemsPerMinute: Int = 30
)

/**
 * 温控纯录优先级守卫（方案 §10.5）：
 * 用户暂停、结束会话或内录授权失效的优先级严格高于持续纯录；
 * 降温不得自动切回麦克风或自动恢复采集。
 */
object ThermalPureRecordGuard {
    fun shouldRecordPureAudio(
        tier: ThermalTier,
        isSessionRunning: Boolean,
        isPaused: Boolean,
        needsAudioSourceSelection: Boolean
    ): Boolean {
        return tier == ThermalTier.L3_SEVERE &&
            isSessionRunning &&
            !isPaused &&
            !needsAudioSourceSelection
    }

    fun shouldAutoResumeCaptureOnCooldown(): Boolean = false

    fun shouldAllowCatchUp(
        isSessionRunning: Boolean,
        isPaused: Boolean,
        needsAudioSourceSelection: Boolean,
        pauseLiveMt: Boolean
    ): Boolean {
        return isSessionRunning &&
            !isPaused &&
            !needsAudioSourceSelection &&
            !pauseLiveMt
    }
}

object SessionPowerThermalPolicy {
    const val THERMAL_STATUS_NONE = PowerManager.THERMAL_STATUS_NONE
    const val THERMAL_STATUS_LIGHT = PowerManager.THERMAL_STATUS_LIGHT
    const val THERMAL_STATUS_MODERATE = PowerManager.THERMAL_STATUS_MODERATE
    const val THERMAL_STATUS_SEVERE = PowerManager.THERMAL_STATUS_SEVERE

    /** 电池温度阈值（单位：0.1°C，对应 BatteryManager.EXTRA_TEMPERATURE） */
    const val BATTERY_TEMP_L2_TENTHS_C = 390
    const val BATTERY_TEMP_L3_TENTHS_C = 430

    val DEFAULT_PHONE_PROFILE = ThermalPolicyProfile()
    val DEFAULT_HYSTERESIS_CONFIG = ThermalHysteresisConfig()

    private fun resolveTier(
        isScreenOff: Boolean,
        thermalStatus: Int,
        batteryTempTenthsC: Int?
    ): ThermalTier {
        val validTemp = batteryTempTenthsC?.takeIf { it != Int.MIN_VALUE && it > -100 && it < 1500 }
        val statusTier = when {
            thermalStatus >= THERMAL_STATUS_SEVERE -> ThermalTier.L3_SEVERE
            thermalStatus >= THERMAL_STATUS_LIGHT -> ThermalTier.L2_LIGHT_MODERATE
            else -> ThermalTier.L0_NORMAL
        }
        val tempTier = when {
            validTemp != null && validTemp >= BATTERY_TEMP_L3_TENTHS_C -> ThermalTier.L3_SEVERE
            validTemp != null && validTemp >= BATTERY_TEMP_L2_TENTHS_C -> ThermalTier.L2_LIGHT_MODERATE
            else -> ThermalTier.L0_NORMAL
        }
        val strictThermal = if (statusTier.ordinal >= tempTier.ordinal) statusTier else tempTier
        return when {
            strictThermal == ThermalTier.L3_SEVERE -> ThermalTier.L3_SEVERE
            strictThermal == ThermalTier.L2_LIGHT_MODERATE -> ThermalTier.L2_LIGHT_MODERATE
            isScreenOff -> ThermalTier.L1_SCREEN_OFF
            else -> ThermalTier.L0_NORMAL
        }
    }

    fun evaluate(
        isScreenOff: Boolean,
        thermalStatus: Int,
        configuredMtThreads: Int,
        profile: ThermalPolicyProfile = DEFAULT_PHONE_PROFILE,
        batteryTempTenthsC: Int? = null
    ): PowerThermalDecision {
        val clamped = configuredMtThreads.coerceIn(1, 8)
        val tier = resolveTier(isScreenOff, thermalStatus, batteryTempTenthsC)
        return when (tier) {
            ThermalTier.L3_SEVERE -> PowerThermalDecision(
                tier = tier,
                allowLivePreview = false,
                effectiveMtThreads = minOf(clamped, profile.severeCap),
                pauseLiveMt = true,
                pauseLiveAsr = true,
                allowVoiceprint = false
            )
            ThermalTier.L2_LIGHT_MODERATE -> {
                val cap = if (isScreenOff) {
                    minOf(profile.moderateLiveCap, profile.screenOffLiveCap)
                } else {
                    profile.moderateLiveCap
                }
                PowerThermalDecision(
                    tier = tier,
                    allowLivePreview = false,
                    effectiveMtThreads = minOf(clamped, cap),
                    pauseLiveMt = false,
                    pauseLiveAsr = false,
                    allowVoiceprint = false
                )
            }
            ThermalTier.L1_SCREEN_OFF -> PowerThermalDecision(
                tier = tier,
                allowLivePreview = false,
                effectiveMtThreads = minOf(clamped, profile.screenOffLiveCap),
                pauseLiveMt = false,
                pauseLiveAsr = false,
                allowVoiceprint = true
            )
            ThermalTier.L0_NORMAL -> PowerThermalDecision(
                tier = tier,
                allowLivePreview = true,
                effectiveMtThreads = clamped,
                pauseLiveMt = false,
                pauseLiveAsr = false,
                allowVoiceprint = true
            )
        }
    }

    fun resolveIdleMtThreads(
        configuredIdleThreads: Int,
        isScreenOff: Boolean = false,
        thermalStatus: Int = 0,
        profile: ThermalPolicyProfile = DEFAULT_PHONE_PROFILE,
        batteryTempTenthsC: Int? = null
    ): Int {
        val clamped = configuredIdleThreads.coerceIn(1, 8)
        val tier = resolveTier(isScreenOff, thermalStatus, batteryTempTenthsC)
        return when (tier) {
            ThermalTier.L3_SEVERE -> minOf(clamped, profile.severeCap)
            ThermalTier.L2_LIGHT_MODERATE -> {
                val cap = if (isScreenOff) {
                    minOf(profile.moderateIdleCap, profile.screenOffIdleCap)
                } else {
                    profile.moderateIdleCap
                }
                minOf(clamped, cap)
            }
            ThermalTier.L1_SCREEN_OFF -> minOf(clamped, profile.screenOffIdleCap)
            ThermalTier.L0_NORMAL -> clamped
        }
    }
}
