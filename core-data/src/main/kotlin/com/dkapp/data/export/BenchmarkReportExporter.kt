package com.dkapp.data.export

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ExportedReportFiles(
    val jsonFile: File,
    val markdownFile: File
)

/**
 * 将 M1 Benchmark Lab 实测数据导出为结构化 JSON 与人类可读 Markdown 报告。
 */
object BenchmarkReportExporter {

    fun export(context: Context, report: BenchmarkReport): ExportedReportFiles {
        val reportsDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "reports").apply {
            mkdirs()
        }
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val jsonFile = File(reportsDir, "benchmark_$ts.json")
        val mdFile = File(reportsDir, "benchmark_$ts.md")

        jsonFile.writeText(toJson(report).toString(2), Charsets.UTF_8)
        mdFile.writeText(toMarkdown(report), Charsets.UTF_8)
        return ExportedReportFiles(jsonFile, mdFile)
    }

    fun buildShareIntent(context: Context, file: File, mimeType: String): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun toJson(report: BenchmarkReport): JSONObject {
        return JSONObject().apply {
            put("deviceManufacturer", report.deviceManufacturer)
            put("deviceModel", report.deviceModel)
            put("socHardware", report.socHardware)
            put("androidVersion", report.androidVersion)
            put("sdkInt", report.sdkInt)
            put("generatedAtIso", report.generatedAtIso)
            put("stressTotalM4aBytes", report.stressTotalM4aBytes)

            put("singleResults", JSONArray().apply {
                report.singleResults.forEach { r ->
                    put(JSONObject().apply {
                        put("moduleId", r.moduleId)
                        put("moduleName", r.moduleName)
                        put("status", r.status.name)
                        put("loadMs", r.loadMs)
                        put("inferenceMs", r.inferenceMs)
                        put("primaryMetricLabel", r.primaryMetricLabel)
                        put("totalPssDeltaKb", r.totalPssDeltaKb)
                        put("nativeRssDeltaKb", r.nativeRssDeltaKb)
                        put("peakNativeRssKb", r.peakNativeRssKb)
                        if (r.unloadedNativeRssDropKb != null) {
                            put("unloadedNativeRssDropKb", r.unloadedNativeRssDropKb)
                        }
                        put("outputText", r.outputText)
                        put("extraNotes", r.extraNotes)
                        if (r.errorMessage != null) put("errorMessage", r.errorMessage)
                    })
                }
            })

            report.mtComparison?.let { cmp ->
                put("mtComparison", JSONObject().apply {
                    cmp.q4?.let { put("q4", quantToJson(it)) }
                    cmp.q8?.let { put("q8", quantToJson(it)) }
                    cmp.errorMessage?.let { put("errorMessage", it) }
                })
            }

            report.zhEnComparison?.let { zhEn ->
                put("zhEnComparison", JSONObject().apply {
                    zhEn.xAsrStreaming?.let { put("xAsrStreaming", zhEnDetailToJson(it)) }
                    zhEn.senseVoiceOffline?.let { put("senseVoiceOffline", zhEnDetailToJson(it)) }
                    zhEn.errorMessage?.let { put("errorMessage", it) }
                })
            }

            report.stressConfig?.let { cfg ->
                put("stressConfig", JSONObject().apply {
                    put("targetMinutes", cfg.targetMinutes)
                    put("initialAsrThreads", cfg.asrThreads)
                    put("initialMtThreads", cfg.mtThreads)
                    put("camppThreads", cfg.camppThreads)
                    put("enableSpeakerEmbedding", cfg.enableSpeakerEmbedding)
                    put("enablePreviewReDecode", cfg.enablePreviewReDecode)
                    put("enableM4aEncoding", cfg.enableM4aEncoding)
                    put("asrEngineMode", cfg.asrEngineMode)
                })
            }

            put("stressMinutes", JSONArray().apply {
                report.stressMinutes.forEach { m ->
                    put(JSONObject().apply {
                        put("minuteIndex", m.minuteIndex)
                        put("elapsedSec", m.elapsedSec)
                        put("roundsCompleted", m.roundsCompleted)
                        put("asrThreads", m.asrThreads)
                        put("mtThreads", m.mtThreads)
                        put("asrP50Ms", m.asrP50Ms)
                        put("asrP95Ms", m.asrP95Ms)
                        put("asrAvgRtf", m.asrAvgRtf)
                        put("mtAvgTtftMs", m.mtAvgTtftMs)
                        put("mtAvgTps", m.mtAvgTps)
                        put("totalPssPeakKb", m.totalPssPeakKb)
                        put("nativeRssPeakKb", m.nativeRssPeakKb)
                        put("batteryTempC", m.batteryTempC.toDouble())
                        put("thermalStatusLabel", m.thermalStatusLabel)
                        put("batteryLevelPct", m.batteryLevelPct)
                        put("thermalThrottled", m.thermalThrottled)
                        put("simulatedScreenOff", m.simulatedScreenOff)
                    })
                }
            })
        }
    }

    private fun quantToJson(d: MtQuantBenchDetail): JSONObject = JSONObject().apply {
        put("variantTag", d.variantTag)
        put("fileName", d.fileName)
        put("loadMs", d.loadMs)
        put("coldTtftMs", d.coldTtftMs)
        put("warmTtftMs", d.warmTtftMs)
        put("coldTotalMs", d.coldTotalMs)
        put("warmTotalMs", d.warmTotalMs)
        put("tokensPerSec", d.tokensPerSec)
        put("nativeRssDeltaKb", d.nativeRssDeltaKb)
        put("totalPssDeltaKb", d.totalPssDeltaKb)
        put("daToZhOutput", d.daToZhOutput)
        put("zhToDaOutput", d.zhToDaOutput)
    }

    private fun zhEnDetailToJson(d: ZhEnAsrBenchDetail): JSONObject = JSONObject().apply {
        put("engineId", d.engineId)
        put("engineName", d.engineName)
        put("modeLabel", d.modeLabel)
        put("loadMs", d.loadMs)
        put("totalInferMs", d.totalInferMs)
        put("audioDurationMs", d.audioDurationMs)
        put("rtf", d.rtf)
        put("chunkLatencyP50Ms", d.chunkLatencyP50Ms)
        put("chunkLatencyP95Ms", d.chunkLatencyP95Ms)
        put("nativeRssDeltaKb", d.nativeRssDeltaKb)
        put("totalPssDeltaKb", d.totalPssDeltaKb)
        put("peakNativeRssKb", d.peakNativeRssKb)
        put("unloadedNativeRssDropKb", d.unloadedNativeRssDropKb)
        put("outputText", d.outputText)
    }

    fun toMarkdown(report: BenchmarkReport): String {
        val sb = StringBuilder()
        sb.appendLine("# DKApp M1 真机跑分与并发压测报告")
        sb.appendLine()
        sb.appendLine("- **生成时间**：${report.generatedAtIso}")
        sb.appendLine("- **设备型号**：${report.deviceManufacturer} ${report.deviceModel} (${report.socHardware})")
        sb.appendLine("- **系统版本**：Android ${report.androidVersion} (API ${report.sdkInt})")
        sb.appendLine()

        sb.appendLine("## 1. 全模型单体体检（6 大模块）")
        sb.appendLine()
        sb.appendLine("| 模块 | 状态 | 加载耗时 | 推理耗时 | 核心指标 | VmRSS 增量 | PSS 增量 | 备注 |")
        sb.appendLine("| :--- | :--- | ---: | ---: | :--- | ---: | ---: | :--- |")
        for (r in report.singleResults) {
            val rssMb = "%.1f MB".format(r.nativeRssDeltaKb / 1024.0)
            val pssMb = "%.1f MB".format(r.totalPssDeltaKb / 1024.0)
            val dropInfo = r.unloadedNativeRssDropKb?.let { "卸载回落 %.1f MB; ".format(it / 1024.0) } ?: ""
            sb.appendLine(
                "| ${r.moduleName} | ${r.status.name} | ${"%.1f".format(r.loadMs)} ms | ${"%.1f".format(r.inferenceMs)} ms | ${r.primaryMetricLabel} | $rssMb | $pssMb | $dropInfo${r.extraNotes.ifEmpty { r.errorMessage ?: "" }} |"
            )
        }
        sb.appendLine()
        for (r in report.singleResults.filter { it.outputText.isNotBlank() }) {
            sb.appendLine("### ${r.moduleName} 实测输出")
            sb.appendLine("```text")
            sb.appendLine(r.outputText)
            sb.appendLine("```")
        }

        report.mtComparison?.let { cmp ->
            sb.appendLine("## 2. Hy-MT3-1.8B Q4_K_M vs Q8_0 对比")
            sb.appendLine()
            sb.appendLine("| 量化 | 文件名 | 加载 | 冷TTFT | KV复用TTFT | 生成速率 | VmRSS 增量 | 丹→中译文 |")
            sb.appendLine("| :--- | :--- | ---: | ---: | ---: | ---: | ---: | :--- |")
            listOfNotNull(cmp.q4, cmp.q8).forEach { q ->
                sb.appendLine(
                    "| ${q.variantTag} | ${q.fileName} | ${"%.0f".format(q.loadMs)} ms | ${"%.1f".format(q.coldTtftMs)} ms | ${"%.1f".format(q.warmTtftMs)} ms | ${"%.1f".format(q.tokensPerSec)} tok/s | ${"%.1f".format(q.nativeRssDeltaKb / 1024.0)} MB | ${q.daToZhOutput.replace("\n", " ")} |"
                )
            }
            sb.appendLine()
        }

        report.zhEnComparison?.let { zhEn ->
            sb.appendLine("## 2B. 中英轻量 ASR 对比 (X-ASR 480ms 真流式 vs SenseVoice INT8)")
            sb.appendLine()
            sb.appendLine("| 引擎 | 模式 | 加载 | 推理耗时 | RTF | 块 P50/P95 | VmRSS 增量 | 卸载回落 | 识别文本 |")
            sb.appendLine("| :--- | :--- | ---: | ---: | ---: | :---: | ---: | ---: | :--- |")
            listOfNotNull(zhEn.xAsrStreaming, zhEn.senseVoiceOffline).forEach { q ->
                sb.appendLine(
                    "| ${q.engineName} | ${q.modeLabel} | ${"%.0f".format(q.loadMs)} ms | ${"%.1f".format(q.totalInferMs)} ms | ${"%.4f".format(q.rtf)} | ${"%.1f".format(q.chunkLatencyP50Ms)}/${"%.1f".format(q.chunkLatencyP95Ms)} ms | ${"%.1f".format(q.nativeRssDeltaKb / 1024.0)} MB | ${"%.1f".format(q.unloadedNativeRssDropKb / 1024.0)} MB | ${q.outputText.replace("\n", " ")} |"
                )
            }
            sb.appendLine()
        }

        if (report.stressMinutes.isNotEmpty()) {
            sb.appendLine("## 3. 模拟会议并发与温控压测时序（共 ${report.stressMinutes.size} 分钟）")
            sb.appendLine()
            report.stressConfig?.let {
                sb.appendLine("- **初始配比**：ASR=${it.asrThreads}核, MT=${it.mtThreads}核, CAM++=${it.camppThreads}核 | M4A 落盘大小：${"%.2f".format(report.stressTotalM4aBytes / (1024.0 * 1024.0))} MB")
                sb.appendLine()
            }
            sb.appendLine("| 分钟 | 核数(ASR/MT) | ASR P50/P95 | ASR RTF | MT TTFT | MT tok/s | 峰值VmRSS | 峰值PSS | 电池温度 | 热状态 | 电量 |")
            sb.appendLine("| ---: | :---: | :---: | ---: | ---: | ---: | ---: | ---: | ---: | :--- | ---: |")
            for (m in report.stressMinutes) {
                sb.appendLine(
                    "| ${m.minuteIndex} | ${m.asrThreads}/${m.mtThreads} | ${"%.0f".format(m.asrP50Ms)}/${"%.0f".format(m.asrP95Ms)} ms | ${"%.3f".format(m.asrAvgRtf)} | ${"%.0f".format(m.mtAvgTtftMs)} ms | ${"%.1f".format(m.mtAvgTps)} | ${"%.0f".format(m.nativeRssPeakKb / 1024.0)} MB | ${"%.0f".format(m.totalPssPeakKb / 1024.0)} MB | ${"%.1f".format(m.batteryTempC)} °C | ${m.thermalStatusLabel}${if (m.thermalThrottled) "(降级)" else ""} | ${m.batteryLevelPct}% |"
                )
            }
        }
        return sb.toString()
    }
}
