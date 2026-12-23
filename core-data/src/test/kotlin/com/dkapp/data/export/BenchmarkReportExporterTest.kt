package com.dkapp.data.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchmarkReportExporterTest {

    @Test
    fun `toMarkdown includes zh-en lightweight ASR comparison and stress engine config`() {
        val xasr = ZhEnAsrBenchDetail(
            engineId = "xasr",
            engineName = "X-ASR 480ms INT8",
            modeLabel = "真流式 (160ms块)",
            loadMs = 180.0,
            totalInferMs = 210.0,
            audioDurationMs = 6740L,
            rtf = 0.031,
            chunkLatencyP50Ms = 4.2,
            chunkLatencyP95Ms = 8.9,
            nativeRssDeltaKb = 220 * 1024,
            totalPssDeltaKb = 215 * 1024,
            peakNativeRssKb = 450 * 1024,
            unloadedNativeRssDropKb = 210 * 1024,
            outputText = "Welcome to X-ASR streaming test."
        )
        val stressCfg = StressTestConfig(
            asrEngineMode = "XASR_ZH_EN",
            asrThreads = 4
        )
        val report = BenchmarkReport(
            deviceManufacturer = "OPPO",
            deviceModel = "Find X9 Ultra",
            socHardware = "Snapdragon 8 Elite",
            androidVersion = "16",
            sdkInt = 36,
            generatedAtIso = "2026-12-06T19:00:00Z",
            singleResults = emptyList(),
            mtComparison = null,
            stressConfig = stressCfg,
            stressMinutes = listOf(
                StressMinuteSnapshot(
                    minuteIndex = 1, elapsedSec = 60, roundsCompleted = 0, asrThreads = 4, mtThreads = 4,
                    asrP50Ms = 0.0, asrP95Ms = 0.0, asrAvgRtf = 0.0, mtAvgTtftMs = 0.0, mtAvgTps = 0.0,
                    totalPssPeakKb = 0, nativeRssPeakKb = 0, batteryTempC = 0f, thermalStatusLabel = "UNKNOWN",
                    batteryLevelPct = 0, thermalThrottled = false, simulatedScreenOff = false
                )
            ),
            zhEnComparison = ZhEnAsrComparisonResult(xAsrStreaming = xasr, senseVoiceOffline = null)
        )

        val error = "M4A 编码器封口失败"
        val failed = report.copy(stressErrorMessage = error)
        assertEquals(error, BenchmarkReportExporter.toJson(failed).getString("stressErrorMessage"))
        assertTrue(BenchmarkReportExporter.toMarkdown(failed).contains(error))
        assertTrue(!BenchmarkReportExporter.toMarkdown(failed).contains("M4A 落盘大小"))
        assertTrue(BenchmarkReportExporter.toMarkdown(failed.copy(stressMinutes = emptyList())).contains(error))

        assertEquals("XASR_ZH_EN", stressCfg.asrEngineMode)
        val md = BenchmarkReportExporter.toMarkdown(report)
        val reviewed = report.copy(stressMinutes = listOf(
            report.stressMinutes.single().copy(weekReviewCount = 1, clockReviewCount = 3)
        ))
        val reviewMd = BenchmarkReportExporter.toMarkdown(reviewed)
        assertTrue(reviewMd.contains("周次需人工核对 1 次"))
        assertTrue(reviewMd.contains("钟点需人工核对 3 次"))
        assertTrue(reviewMd.contains("有效译文 0"))
        assertTrue(md.contains("循环样本"))
        assertTrue(md.contains("有效译文 0"))
        assertTrue(md.contains("未测"))
        assertTrue(md.contains("中英轻量 ASR 对比"))
        assertTrue(md.contains("X-ASR 480ms INT8"))
        assertTrue(md.contains("0.0310"))
        assertTrue(md.contains("210.0 MB"))
        assertTrue(md.contains("Welcome to X-ASR streaming test."))
    }
}
