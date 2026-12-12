package com.dkapp.data.device

import android.app.ActivityManager
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import java.io.File

enum class DeviceFormFactor {
    PHONE,
    TABLET
}

enum class OemRomFamily {
    HYPEROS,
    COLOROS,
    GENERIC
}

data class DeviceHardwareSnapshot(
    val model: String,
    val manufacturer: String,
    val socModel: String,
    val smallestScreenWidthDp: Int,
    val hasEarpiece: Boolean,
    val cpuCoreCount: Int
)

/**
 * 设备硬件与 OEM 系统运行档案（用于统一调控声学路由、辅助引擎 TTL、核数上限与温控档位）：
 * - 手机（如 OPPO Find X9 Ultra）：保留 250ms 听筒/外放保护、180s/120s TTL、6 核辅助上限；
 * - 平板（如 Xiaomi Pad 7S Pro 12.5 / 玄戒 O1）：无听筒默认 350ms 6 扬 4 麦残响保护、延长 300s/240s TTL、
 *   生产态锁回黄金 6 核上限（2×X925 + 4×A725@3.04GHz，避开 1.89/1.80GHz 小核拖累）与更宽裕的 12.5 寸机身温控线程。
 *   （Benchmark 扫频套件独立遍历 {2, 4, 6, 8} / {4, 6, 8}，不受生产态 6 核上限影响。）
 */
data class DeviceProfile(
    val formFactor: DeviceFormFactor,
    val oemRom: OemRomFamily,
    val socModel: String,
    val isXringO1: Boolean,
    val hasEarpiece: Boolean,
    val speakerEchoGuardMs: Long,
    val embeddingIdleUnloadMs: Long,
    val ocrIdleUnloadMs: Long,
    val maxAuxiliaryThreads: Int,
    val thermalModerateLiveMtThreads: Int,
    val thermalModerateIdleMtThreads: Int,
    val ocrLoadSafeAvailMemBytes: Long,
    val embeddingLoadSafeAvailMemBytes: Long,
    val refine7bHeadroomBufferBytes: Long,
    val defaultRefine7bQuant: String
)

object DeviceProfileResolver {

    fun resolve(snapshot: DeviceHardwareSnapshot): DeviceProfile {
        val modelUpper = snapshot.model.trim().uppercase()
        val mfgLower = snapshot.manufacturer.trim().lowercase()
        val socUpper = snapshot.socModel.trim().uppercase()

        val isTablet = snapshot.smallestScreenWidthDp >= 600 || modelUpper == "25053RP5CC"
        val formFactor = if (isTablet) DeviceFormFactor.TABLET else DeviceFormFactor.PHONE

        val oemRom = when {
            mfgLower.contains("xiaomi") || mfgLower.contains("redmi") || mfgLower.contains("poco") ->
                OemRomFamily.HYPEROS
            mfgLower.contains("oppo") || mfgLower.contains("oneplus") || mfgLower.contains("realme") ->
                OemRomFamily.COLOROS
            else -> OemRomFamily.GENERIC
        }

        val isXringO1 = socUpper.contains("O1") ||
            socUpper.contains("XRING") ||
            modelUpper == "25053RP5CC"

        // 实测玄戒 O1 8 核会拖入 1.89/1.80GHz 小核导致 1.8B/7B 全线掉速 30%~36%，生产态统一锁回黄金 6 核
        val maxAuxThreads = 6

        return DeviceProfile(
            formFactor = formFactor,
            oemRom = oemRom,
            socModel = snapshot.socModel.ifBlank { "UNKNOWN" },
            isXringO1 = isXringO1,
            hasEarpiece = snapshot.hasEarpiece,
            speakerEchoGuardMs = if (!snapshot.hasEarpiece || isTablet) 350L else 250L,
            embeddingIdleUnloadMs = if (isTablet) 300_000L else 180_000L,
            ocrIdleUnloadMs = if (isTablet) 240_000L else 120_000L,
            maxAuxiliaryThreads = maxAuxThreads,
            thermalModerateLiveMtThreads = if (isTablet) 4 else 3,
            thermalModerateIdleMtThreads = if (isTablet) 6 else 4,
            ocrLoadSafeAvailMemBytes = 2_500_000_000L,
            embeddingLoadSafeAvailMemBytes = 2_000_000_000L,
            refine7bHeadroomBufferBytes = 1_500_000_000L,
            defaultRefine7bQuant = "Q4_K_M"
        )
    }

    fun fromContext(context: Context): DeviceProfile {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val hasEarpiece = detectHasEarpiece(am)
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.orEmpty().ifBlank { Build.HARDWARE.orEmpty() }
        } else {
            Build.HARDWARE.orEmpty()
        }
        val snapshot = DeviceHardwareSnapshot(
            model = Build.MODEL.orEmpty(),
            manufacturer = Build.MANUFACTURER.orEmpty(),
            socModel = soc,
            smallestScreenWidthDp = appCtx.resources.configuration.smallestScreenWidthDp,
            hasEarpiece = hasEarpiece,
            cpuCoreCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        )
        return resolve(snapshot)
    }

    private fun detectHasEarpiece(audioManager: AudioManager?): Boolean {
        if (audioManager == null) return true
        val outputs = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
        if (outputs != null && outputs.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val comm = runCatching { audioManager.availableCommunicationDevices }.getOrNull()
            if (comm != null && comm.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }) {
                return true
            }
        }
        return false
    }
}

/**
 * 主动物理可用内存探测器（优先读取 `/proc/meminfo` 的 `MemAvailable`，避免受 Android 14+ 停发 `TRIM_MEMORY_RUNNING_*` 影响）。
 */
object SystemMemoryProbe {

    fun parseMemAvailableKb(memInfoText: String): Long? {
        for (line in memInfoText.lineSequence()) {
            if (line.startsWith("MemAvailable:")) {
                val kb = line.removePrefix("MemAvailable:")
                    .trim()
                    .split(Regex("\\s+"))
                    .firstOrNull()
                    ?.toLongOrNull()
                if (kb != null && kb > 0L) {
                    return kb
                }
            }
        }
        return null
    }

    fun readAvailablePhysicalBytes(context: Context): Long {
        val procKb = runCatching {
            val f = File("/proc/meminfo")
            if (f.canRead()) {
                f.bufferedReader().use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        val parsed = parseMemAvailableKb(line)
                        if (parsed != null) return@runCatching parsed
                        line = reader.readLine()
                    }
                }
            }
            null
        }.getOrNull()

        if (procKb != null && procKb > 0L) {
            return procKb * 1024L
        }

        return runCatching {
            val actMgr = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            actMgr?.getMemoryInfo(mi)
            mi.availMem
        }.getOrDefault(0L)
    }
}
