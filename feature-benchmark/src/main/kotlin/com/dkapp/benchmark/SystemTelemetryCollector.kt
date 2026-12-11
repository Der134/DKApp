package com.dkapp.benchmark

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Debug
import android.os.PowerManager
import com.dkapp.data.export.MemorySnapshot
import com.dkapp.data.export.ProcPageFaultSnapshot
import com.dkapp.data.export.ThermalSnapshot
import java.io.File

/**
 * 真实 C++ 物理内存与温度采样器：
 * 严禁使用 Runtime.getRuntime().totalMemory()（仅反映 JVM 堆）。
 * 同时读取 Debug.getMemoryInfo() (totalPss/nativePss) 与 /proc/self/status (VmRSS/VmHWM)，
 * 以及 BatteryManager.EXTRA_TEMPERATURE (/10.0 °C) 与 PowerManager.currentThermalStatus。
 */
object SystemTelemetryCollector {

    fun sampleMemory(): MemorySnapshot {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)

        var vmRssKb = 0
        var vmHwmKb = 0
        runCatching {
            File("/proc/self/status").forEachLine { line ->
                when {
                    line.startsWith("VmRSS:") -> vmRssKb = parseProcKb(line)
                    line.startsWith("VmHWM:") -> vmHwmKb = parseProcKb(line)
                }
            }
        }
        return MemorySnapshot(
            totalPssKb = info.totalPss,
            nativePssKb = info.nativePss,
            dalvikPssKb = info.dalvikPss,
            vmRssKb = vmRssKb,
            vmHwmKb = vmHwmKb
        )
    }

    fun sampleThermal(context: Context): ThermalSnapshot {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val rawTemp = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val tempC = rawTemp / 10.0f
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val status = pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        return ThermalSnapshot(
            batteryTempC = tempC,
            thermalStatus = status,
            thermalStatusLabel = thermalStatusName(status),
            batteryLevelPct = pct
        )
    }

    fun thermalStatusName(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }

    fun isThermalSevereOrAbove(status: Int): Boolean {
        return status >= PowerManager.THERMAL_STATUS_SEVERE
    }

    fun samplePageFaultsAndMemInfo(): ProcPageFaultSnapshot {
        val statLine = runCatching { File("/proc/self/stat").readText(Charsets.UTF_8) }.getOrNull().orEmpty()
        val (minflt, majflt) = parseProcStatFaults(statLine)
        val (memAvailKb, swapCachedKb) = runCatching {
            File("/proc/meminfo").useLines { parseMemInfoAvailableAndSwap(it) }
        }.getOrDefault(0L to 0L)
        return ProcPageFaultSnapshot(
            minflt = minflt,
            majflt = majflt,
            memAvailableKb = memAvailKb,
            swapCachedKb = swapCachedKb
        )
    }

    /**
     * 解析 `/proc/self/stat`：截断最后一个 `)` 避开含空格/括号的 comm，取第 10 项 minflt (index 7) 与第 12 项 majflt (index 9)。
     */
    fun parseProcStatFaults(statLine: String): Pair<Long, Long> {
        if (!statLine.contains(')')) return 0L to 0L
        val afterComm = statLine.substringAfterLast(')').trim()
        if (afterComm.isEmpty()) return 0L to 0L
        val fields = afterComm.split(Regex("\\s+"))
        val minflt = fields.getOrNull(7)?.toLongOrNull() ?: 0L
        val majflt = fields.getOrNull(9)?.toLongOrNull() ?: 0L
        return minflt to majflt
    }

    fun parseMemInfoAvailableAndSwap(lines: Sequence<String>): Pair<Long, Long> {
        var memAvailKb = 0L
        var swapCachedKb = 0L
        for (line in lines) {
            when {
                line.startsWith("MemAvailable:") -> memAvailKb = parseProcLongKb(line)
                line.startsWith("SwapCached:") -> swapCachedKb = parseProcLongKb(line)
            }
        }
        return memAvailKb to swapCachedKb
    }

    private fun parseProcKb(line: String): Int {
        return Regex("""(\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun parseProcLongKb(line: String): Long {
        return Regex("""(\d+)""").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
    }
}
