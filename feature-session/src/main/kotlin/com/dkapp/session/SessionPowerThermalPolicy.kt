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
 * 降温滞回、防抖驻留与补处理限速参数。
 * **全部默认值为未标定候选安全初值（`isCalibrated = false`），待双机 4A/4B 实测标定后方可冻结。**
 */
data class ThermalHysteresisConfig(
    val l2ExitTempTenthsC: Int = 375,
    val l3ExitTempTenthsC: Int = 410,
    val dwellMs: Long = 15_000L,
    val maxCatchUpItemsPerMinute: Int = 30,
    val isCalibrated: Boolean = false
)

/**
 * 温控升降档滞回与驻留防抖状态机（纯 Kotlin，JVM 可测）：
 * - 升温（风险升高）立即生效，绝不滞后；
 * - 息屏唤醒 `L1 -> L0`（非热信号）立即生效；
 * - 降温（退出 L2/L3）必须同时满足温度回落至滞回出口线以下（若温度信号有效）且连续驻留 `dwellMs`。
 */
class ThermalHysteresisTracker(
    private val config: ThermalHysteresisConfig = SessionPowerThermalPolicy.DEFAULT_HYSTERESIS_CONFIG
) {
    private var currentTier: ThermalTier = ThermalTier.L0_NORMAL
    private var pendingDowngradeTier: ThermalTier? = null
    private var pendingDowngradeSinceMs: Long? = null

    @Synchronized
    fun currentTier(): ThermalTier = currentTier

    @Synchronized
    fun evaluate(
        isScreenOff: Boolean,
        thermalStatus: Int,
        configuredMtThreads: Int,
        nowMs: Long,
        profile: ThermalPolicyProfile = SessionPowerThermalPolicy.DEFAULT_PHONE_PROFILE,
        batteryTempTenthsC: Int? = null
    ): PowerThermalDecision {
        val raw = SessionPowerThermalPolicy.evaluate(
            isScreenOff = isScreenOff,
            thermalStatus = thermalStatus,
            configuredMtThreads = configuredMtThreads,
            profile = profile,
            batteryTempTenthsC = batteryTempTenthsC
        )
        val validTemp = batteryTempTenthsC?.takeIf { it != Int.MIN_VALUE && it > -100 && it < 1500 }

        val targetTier = raw.tier
        when {
            targetTier.ordinal >= currentTier.ordinal -> {
                // 升档或同档立即生效，同时清空降档驻留计时
                currentTier = targetTier
                pendingDowngradeTier = null
                pendingDowngradeSinceMs = null
            }
            currentTier == ThermalTier.L1_SCREEN_OFF && targetTier == ThermalTier.L0_NORMAL -> {
                // 非热信号亮屏唤醒立即恢复
                currentTier = ThermalTier.L0_NORMAL
                pendingDowngradeTier = null
                pendingDowngradeSinceMs = null
            }
            else -> {
                // 退出 L3/L2 必须满足滞回温度死区 + 连续驻留 dwellMs
                val blockedByTemp = when (currentTier) {
                    ThermalTier.L3_SEVERE -> validTemp != null && validTemp > config.l3ExitTempTenthsC
                    ThermalTier.L2_LIGHT_MODERATE -> validTemp != null && validTemp > config.l2ExitTempTenthsC
                    else -> false
                }
                if (blockedByTemp) {
                    pendingDowngradeTier = null
                    pendingDowngradeSinceMs = null
                } else {
                    val since = pendingDowngradeSinceMs
                    if (pendingDowngradeTier != targetTier || since == null) {
                        pendingDowngradeTier = targetTier
                        pendingDowngradeSinceMs = nowMs
                    } else if ((nowMs - since) >= config.dwellMs.coerceAtLeast(0L)) {
                        currentTier = targetTier
                        pendingDowngradeTier = null
                        pendingDowngradeSinceMs = null
                    }
                }
            }
        }
        return SessionPowerThermalPolicy.buildDecisionForTier(
            tier = currentTier,
            isScreenOff = isScreenOff,
            configuredMtThreads = configuredMtThreads,
            profile = profile
        )
    }

    @Synchronized
    fun pendingDowngradeRemainingMs(nowMs: Long): Long? {
        val since = pendingDowngradeSinceMs ?: return null
        if (pendingDowngradeTier == null) return null
        val elapsed = (nowMs - since).coerceAtLeast(0L)
        return (config.dwellMs.coerceAtLeast(0L) - elapsed).coerceAtLeast(0L)
    }

    @Synchronized
    fun reset() {
        currentTier = ThermalTier.L0_NORMAL
        pendingDowngradeTier = null
        pendingDowngradeSinceMs = null
    }
}

/**
 * 补处理限速器（候选默认 30 条/分钟，L2 半速，L3 禁止派发，待双机标定）。
 */
class CatchUpRateLimiter(
    private val baseMaxItemsPerMinute: Int = SessionPowerThermalPolicy.DEFAULT_HYSTERESIS_CONFIG.maxCatchUpItemsPerMinute
) {
    private var lastDispatchMs: Long? = null

    @Synchronized
    fun effectiveRatePerMinute(tier: ThermalTier): Int {
        val base = baseMaxItemsPerMinute.coerceAtLeast(1)
        return when (tier) {
            ThermalTier.L3_SEVERE -> 0
            ThermalTier.L2_LIGHT_MODERATE -> (base / 2).coerceAtLeast(1)
            ThermalTier.L1_SCREEN_OFF, ThermalTier.L0_NORMAL -> base
        }
    }

    @Synchronized
    fun computeDelayMs(nowMs: Long, tier: ThermalTier): Long {
        val rate = effectiveRatePerMinute(tier)
        if (rate <= 0) return Long.MAX_VALUE
        val last = lastDispatchMs ?: return 0L
        val intervalMs = (60_000L / rate).coerceAtLeast(1L)
        val elapsed = (nowMs - last).coerceAtLeast(0L)
        return (intervalMs - elapsed).coerceAtLeast(0L)
    }

    @Synchronized
    fun recordDispatch(nowMs: Long) {
        lastDispatchMs = nowMs
    }

    @Synchronized
    fun reset() {
        lastDispatchMs = null
    }
}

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

    internal fun buildDecisionForTier(
        tier: ThermalTier,
        isScreenOff: Boolean,
        configuredMtThreads: Int,
        profile: ThermalPolicyProfile = DEFAULT_PHONE_PROFILE
    ): PowerThermalDecision {
        val clamped = configuredMtThreads.coerceIn(1, 8)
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

    fun evaluate(
        isScreenOff: Boolean,
        thermalStatus: Int,
        configuredMtThreads: Int,
        profile: ThermalPolicyProfile = DEFAULT_PHONE_PROFILE,
        batteryTempTenthsC: Int? = null
    ): PowerThermalDecision {
        val tier = resolveTier(isScreenOff, thermalStatus, batteryTempTenthsC)
        return buildDecisionForTier(
            tier = tier,
            isScreenOff = isScreenOff,
            configuredMtThreads = configuredMtThreads,
            profile = profile
        )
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
