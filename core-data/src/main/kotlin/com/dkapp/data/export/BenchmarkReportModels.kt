package com.dkapp.data.export

data class MemorySnapshot(
    val totalPssKb: Int,
    val nativePssKb: Int,
    val dalvikPssKb: Int,
    val vmRssKb: Int,
    val vmHwmKb: Int
)

data class ThermalSnapshot(
    val batteryTempC: Float,
    val thermalStatus: Int,
    val thermalStatusLabel: String,
    val batteryLevelPct: Int
)

enum class BenchStatus {
    PENDING,
    RUNNING,
    PASSED,
    SKIPPED,
    FAILED
}

data class SingleModuleBenchResult(
    val moduleId: String,
    val moduleName: String,
    val status: BenchStatus,
    val loadMs: Double = 0.0,
    val inferenceMs: Double = 0.0,
    val primaryMetricLabel: String = "",
    val totalPssDeltaKb: Int = 0,
    val nativeRssDeltaKb: Int = 0,
    val peakNativeRssKb: Int = 0,
    val unloadedNativeRssDropKb: Int? = null,
    val outputText: String = "",
    val extraNotes: String = "",
    val errorMessage: String? = null
)

data class MtQuantBenchDetail(
    val variantTag: String,
    val fileName: String,
    val loadMs: Double,
    val coldTtftMs: Double,
    val warmTtftMs: Double,
    val coldTotalMs: Double,
    val warmTotalMs: Double,
    val tokensPerSec: Double,
    val nativeRssDeltaKb: Int,
    val totalPssDeltaKb: Int,
    val daToZhOutput: String,
    val zhToDaOutput: String,
    val coldDaToZhOutput: String = "",
    val cachedPrefixTokens: Int = 0,
    val prefixWarmupMs: Double = 0.0,
    val coldUsedPrefixCache: Boolean = false,
    val warmUsedPrefixCache: Boolean = false,
    val inputSourceLabel: String = "",
    val sentDanishSource: String = "",
    val sentZhToDaSource: String = "",
    val coldFirstCallbackMs: Double? = null,
    val warmFirstCallbackMs: Double? = null,
    val coldCachePath: String = "",
    val warmCachePath: String = ""
)

data class MtComparisonResult(
    val q4: MtQuantBenchDetail?,
    val q8: MtQuantBenchDetail?,
    val errorMessage: String? = null
)

data class ZhEnAsrBenchDetail(
    val engineId: String,
    val engineName: String,
    val modeLabel: String,
    val loadMs: Double,
    val totalInferMs: Double,
    val audioDurationMs: Long,
    val rtf: Double,
    val chunkLatencyP50Ms: Double,
    val chunkLatencyP95Ms: Double,
    val nativeRssDeltaKb: Int,
    val totalPssDeltaKb: Int,
    val peakNativeRssKb: Int,
    val unloadedNativeRssDropKb: Int,
    val outputText: String
)

data class ZhEnAsrComparisonResult(
    val xAsrStreaming: ZhEnAsrBenchDetail?,
    val senseVoiceOffline: ZhEnAsrBenchDetail?,
    val errorMessage: String? = null
)

data class StressTestConfig(
    val targetMinutes: Int = 15,
    val asrThreads: Int = 4,
    val mtThreads: Int = 3,
    val camppThreads: Int = 2,
    val enableSpeakerEmbedding: Boolean = true,
    val enablePreviewReDecode: Boolean = true,
    val enableM4aEncoding: Boolean = true,
    val simulateScreenOffThrottle: Boolean = false,
    val asrEngineMode: String = "PIANISSIMO_DA"
)

data class StressMinuteSnapshot(
    val minuteIndex: Int,
    val elapsedSec: Long,
    val roundsCompleted: Int,
    val asrThreads: Int,
    val mtThreads: Int,
    val asrP50Ms: Double,
    val asrP95Ms: Double,
    val asrAvgRtf: Double,
    val mtAvgTtftMs: Double,
    val mtAvgTps: Double,
    val totalPssPeakKb: Int,
    val nativeRssPeakKb: Int,
    val batteryTempC: Float,
    val thermalStatusLabel: String,
    val batteryLevelPct: Int,
    val thermalThrottled: Boolean,
    val simulatedScreenOff: Boolean,
    val weekReviewCount: Int = 0,
    val mtCompletedCount: Int = 0,
    val emptyVadCount: Int = 0,
    val emptyAsrCount: Int = 0,
    val emptyMtCount: Int = 0,
    val vadSegmentCount: Int = 0,
    val mtAvgFirstCallbackMs: Double? = null,
    val mtCacheHitCount: Int = 0,
    val isSyntheticSampleLoop: Boolean = true,
    val clockReviewCount: Int = 0
)

data class BenchmarkReport(
    val deviceManufacturer: String,
    val deviceModel: String,
    val socHardware: String,
    val androidVersion: String,
    val sdkInt: Int,
    val generatedAtIso: String,
    val singleResults: List<SingleModuleBenchResult>,
    val mtComparison: MtComparisonResult?,
    val stressConfig: StressTestConfig?,
    val stressMinutes: List<StressMinuteSnapshot>,
    val stressTotalM4aBytes: Long = 0L,
    val zhEnComparison: ZhEnAsrComparisonResult? = null,
    val sm8850Audit: Sm8850AuditSummary? = null,
    val stressErrorMessage: String? = null
)

data class ProcPageFaultSnapshot(
    val minflt: Long,
    val majflt: Long,
    val memAvailableKb: Long,
    val swapCachedKb: Long
)

data class Sm8850ThreadBenchRow(
    val modelName: String,
    val quantTag: String,
    val threads: Int,
    val loadMs: Double,
    val avgPrefillMs: Double,
    val avgPrefillTps: Double,
    val avgTtftMs: Double,
    val decodeTpsP50: Double,
    val decodeTpsMin: Double,
    val deltaMinflt: Long,
    val deltaMajflt: Long,
    val totalPssMb: Double,
    val vmRssMb: Double,
    val memAvailableMb: Double,
    val swapCachedMb: Double,
    val sampleDollarOutput: String = "",
    val weekReviewCount: Int = 0,
    val clockReviewCount: Int = 0
)

data class P9P8E2eBenchRow(
    val clipLabel: String,
    val audioDurationMs: Long,
    val asrMs: Double,
    val asrRtf: Double,
    val recognizedText: String,
    val mtQuantTag: String,
    val mtThreads: Int,
    val mtPrefillMs: Double,
    val mtTtftMs: Double,
    val mtDecodeMs: Double,
    val mtTps: Double,
    val firstTokenE2eMs: Double,
    val totalE2eMs: Double,
    val translatedText: String,
    val totalPssMb: Double,
    val vmRssMb: Double
)

data class Sm8850AuditSummary(
    val mtRows: List<Sm8850ThreadBenchRow>,
    val e2eRows: List<P9P8E2eBenchRow>,
    val recommendedRecordingThreads: Int,
    val recommendedIdleThreads: Int,
    val notes: String = ""
)
