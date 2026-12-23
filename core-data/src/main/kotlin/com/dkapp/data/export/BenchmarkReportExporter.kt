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
            report.stressErrorMessage?.let { put("stressErrorMessage", it) }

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
                        put("weekReviewCount", m.weekReviewCount)
                        put("totalPssPeakKb", m.totalPssPeakKb)
                        put("nativeRssPeakKb", m.nativeRssPeakKb)
                        put("batteryTempC", m.batteryTempC.toDouble())
                        put("thermalStatusLabel", m.thermalStatusLabel)
                        put("batteryLevelPct", m.batteryLevelPct)
                        put("thermalThrottled", m.thermalThrottled)
                        put("weekReviewCount", m.weekReviewCount)
                        put("clockReviewCount", m.clockReviewCount)
                        put("mtCompletedCount", m.mtCompletedCount)
                        put("emptyVadCount", m.emptyVadCount)
                        put("emptyAsrCount", m.emptyAsrCount)
                        put("emptyMtCount", m.emptyMtCount)
                        put("vadSegmentCount", m.vadSegmentCount)
                        put("isSyntheticSampleLoop", m.isSyntheticSampleLoop)
                        put("mtCacheHitCount", m.mtCacheHitCount)
                        put("mtAvgFirstCallbackMs", m.mtAvgFirstCallbackMs)
                        put("simulatedScreenOff", m.simulatedScreenOff)
                    })
                }
            })

            report.sm8850Audit?.let { audit ->
                put("sm8850Audit", JSONObject().apply {
                    put("recommendedRecordingThreads", audit.recommendedRecordingThreads)
                    put("recommendedIdleThreads", audit.recommendedIdleThreads)
                    put("notes", audit.notes)
                    put("mtRows", JSONArray().apply {
                        audit.mtRows.forEach { r ->
                            put(JSONObject().apply {
                                put("modelName", r.modelName)
                                put("quantTag", r.quantTag)
                                put("threads", r.threads)
                                put("loadMs", r.loadMs)
                                put("avgPrefillMs", r.avgPrefillMs)
                                put("avgPrefillTps", r.avgPrefillTps)
                                put("avgTtftMs", r.avgTtftMs)
                                put("decodeTpsP50", r.decodeTpsP50)
                                put("decodeTpsMin", r.decodeTpsMin)
                                put("deltaMinflt", r.deltaMinflt)
                                put("deltaMajflt", r.deltaMajflt)
                                put("totalPssMb", r.totalPssMb)
                                put("vmRssMb", r.vmRssMb)
                                put("memAvailableMb", r.memAvailableMb)
                                put("swapCachedMb", r.swapCachedMb)
                                put("sampleDollarOutput", r.sampleDollarOutput)
                                put("weekReviewCount", r.weekReviewCount)
                                put("clockReviewCount", r.clockReviewCount)
                            })
                        }
                    })
                    put("e2eRows", JSONArray().apply {
                        audit.e2eRows.forEach { e ->
                            put(JSONObject().apply {
                                put("clipLabel", e.clipLabel)
                                put("audioDurationMs", e.audioDurationMs)
                                put("asrMs", e.asrMs)
                                put("asrRtf", e.asrRtf)
                                put("recognizedText", e.recognizedText)
                                put("mtQuantTag", e.mtQuantTag)
                                put("mtThreads", e.mtThreads)
                                put("mtPrefillMs", e.mtPrefillMs)
                                put("mtTtftMs", e.mtTtftMs)
                                put("mtDecodeMs", e.mtDecodeMs)
                                put("mtTps", e.mtTps)
                                put("firstTokenE2eMs", e.firstTokenE2eMs)
                                put("totalE2eMs", e.totalE2eMs)
                                put("translatedText", e.translatedText)
                                put("totalPssMb", e.totalPssMb)
                                put("vmRssMb", e.vmRssMb)
                            })
                        }
                    })
                })
            }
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
        put("coldDaToZhOutput", d.coldDaToZhOutput)
        put("cachedPrefixTokens", d.cachedPrefixTokens)
        put("prefixWarmupMs", d.prefixWarmupMs)
        put("coldUsedPrefixCache", d.coldUsedPrefixCache)
        put("warmUsedPrefixCache", d.warmUsedPrefixCache)
        put("coldFirstCallbackMs", d.coldFirstCallbackMs)
        put("warmFirstCallbackMs", d.warmFirstCallbackMs)
        put("coldCachePath", d.coldCachePath)
        put("warmCachePath", d.warmCachePath)
        put("inputSourceLabel", d.inputSourceLabel)
        put("sentDanishSource", d.sentDanishSource)
        put("sentZhToDaSource", d.sentZhToDaSource)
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
            sb.appendLine("| 量化 | 文件名 | 加载 | 冷TTFT | 第二次TTFT / 复用词元 / 缓存路径 / 首个非空回调(毫秒) | 生成速率 | VmRSS 增量 | 丹→中译文 |")
            sb.appendLine("| :--- | :--- | ---: | ---: | ---: | ---: | ---: | :--- |")
            listOfNotNull(cmp.q4, cmp.q8).forEach { q ->
                sb.appendLine(
                    "| ${q.variantTag} | ${q.fileName} | ${"%.0f".format(q.loadMs)} ms | ${"%.1f".format(q.coldTtftMs)} ms | ${"%.1f".format(q.warmTtftMs)} ms / ${q.cachedPrefixTokens} / ${q.warmCachePath} / ${q.warmFirstCallbackMs ?: "未测"} | ${"%.1f".format(q.tokensPerSec)} tok/s | ${"%.1f".format(q.nativeRssDeltaKb / 1024.0)} MB | 首次 ${q.coldDaToZhOutput.replace("\n", " ")} / 第二次 ${q.daToZhOutput.replace("\n", " ")} |"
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

        report.stressErrorMessage?.let {
            sb.appendLine("**并发压测失败** $it")
            sb.appendLine()
        }
        if (report.stressMinutes.isNotEmpty()) {
            sb.appendLine("## 3. 模拟会议并发与温控压测时序（共 ${report.stressMinutes.size} 分钟）")
            sb.appendLine()
            val omitted = report.stressMinutes.sumOf { it.weekReviewCount }
            if (omitted > 0) sb.appendLine("周次需人工核对 $omitted 次，已从翻译均值中排除。")
            val clockOmitted = report.stressMinutes.sumOf { it.clockReviewCount }
            if (clockOmitted > 0) sb.appendLine("钟点需人工核对 $clockOmitted 次，已从翻译均值中排除。")
            report.stressConfig?.let {
                sb.appendLine("- **初始配比**：ASR=${it.asrThreads}核, MT=${it.mtThreads}核, CAM++=${it.camppThreads}核")
                if (report.stressErrorMessage == null && report.stressTotalM4aBytes > 0L) {
                    sb.appendLine("- M4A 落盘大小：${"%.2f".format(report.stressTotalM4aBytes / (1024.0 * 1024.0))} MB")
                }
                sb.appendLine()
            }
            sb.appendLine("| 分钟 | 核数(ASR/MT) | ASR P50/P95 | ASR RTF | MT TTFT / 首个非空回调(毫秒) | MT tok/s | 峰值VmRSS | 峰值PSS | 电池温度 | 热状态 | 电量 |")
            sb.appendLine("| ---: | :---: | :---: | ---: | ---: | ---: | ---: | ---: | ---: | :--- | ---: |")
            for (m in report.stressMinutes) {
                sb.appendLine(
                    "| ${m.minuteIndex} | ${m.asrThreads}/${m.mtThreads} | ${"%.0f".format(m.asrP50Ms)}/${"%.0f".format(m.asrP95Ms)} ms | ${"%.3f".format(m.asrAvgRtf)} | ${"%.0f".format(m.mtAvgTtftMs)} ms / ${m.mtAvgFirstCallbackMs ?: "未测"} | ${"%.1f".format(m.mtAvgTps)} | ${"%.0f".format(m.nativeRssPeakKb / 1024.0)} MB | ${"%.0f".format(m.totalPssPeakKb / 1024.0)} MB | ${"%.1f".format(m.batteryTempC)} °C | ${m.thermalStatusLabel}${if (m.thermalThrottled) "(降级)" else ""} | ${m.batteryLevelPct}% |"
                )
            }
            for (m in report.stressMinutes) {
                val source = if (m.isSyntheticSampleLoop) "循环样本" else "其他来源"
                sb.appendLine("- 第 ${m.minuteIndex} 分钟（$source）分段 ${m.vadSegmentCount}，有效译文 ${m.mtCompletedCount}，缓存命中 ${m.mtCacheHitCount}，空 VAD/ASR/MT ${m.emptyVadCount}/${m.emptyAsrCount}/${m.emptyMtCount}，周次待核 ${m.weekReviewCount}，钟点待核 ${m.clockReviewCount}")
            }
            sb.appendLine()
        }

        report.sm8850Audit?.let { audit ->
            sb.appendLine("## 4. SM8850 (Oryon) 线程梯度压测 & P9+P8 串联审计")
            sb.appendLine()
            sb.appendLine("- **建议配比**：录音态 `${audit.recommendedRecordingThreads}` 核 / 空闲独占态 `${audit.recommendedIdleThreads}` 核")
            if (audit.notes.isNotBlank()) {
                sb.appendLine("- **说明**：${audit.notes}")
            }
            sb.appendLine()
            if (audit.mtRows.isNotEmpty()) {
                val omitted = audit.mtRows.sumOf { it.weekReviewCount }
                if (omitted > 0) sb.appendLine("周次需人工核对 $omitted 次，已从线程测试统计中排除。")
                val clockOmitted = audit.mtRows.sumOf { it.clockReviewCount }
                if (clockOmitted > 0) sb.appendLine("钟点需人工核对 $clockOmitted 次，已从线程测试统计中排除。")
                sb.appendLine("| 模型 | 量化 | 核数 | Prefill(ms) | Prefill tok/s | TTFT(ms) | Decode P50/Min(tok/s) | Δminflt | Δmajflt | PSS(MB) | MemAvail(MB) | SwapCached(MB) |")
                sb.appendLine("| :--- | :--- | ---: | ---: | ---: | ---: | :---: | ---: | ---: | ---: | ---: | ---: |")
                for (r in audit.mtRows) {
                    sb.appendLine(
                        "| ${r.modelName} | ${r.quantTag} | ${r.threads} | ${"%.1f".format(r.avgPrefillMs)} | ${"%.1f".format(r.avgPrefillTps)} | ${"%.1f".format(r.avgTtftMs)} | ${"%.1f".format(r.decodeTpsP50)} / ${"%.1f".format(r.decodeTpsMin)} | ${r.deltaMinflt} | ${r.deltaMajflt} | ${"%.1f".format(r.totalPssMb)} | ${"%.0f".format(r.memAvailableMb)} | ${"%.1f".format(r.swapCachedMb)} |"
                    )
                }
                sb.appendLine()
            }
            if (audit.e2eRows.isNotEmpty()) {
                sb.appendLine("| 音频样本 | 时长(ms) | ASR耗时(ms) | ASR RTF | MT首字TTFT(ms) | 首字总延迟(ms) | 全句落地总延迟(ms) | 识别文本 | 译文 |")
                sb.appendLine("| :--- | ---: | ---: | ---: | ---: | ---: | ---: | :--- | :--- |")
                for (e in audit.e2eRows) {
                    sb.appendLine(
                        "| ${e.clipLabel} | ${e.audioDurationMs} | ${"%.1f".format(e.asrMs)} | ${"%.4f".format(e.asrRtf)} | ${"%.1f".format(e.mtTtftMs)} | ${"%.1f".format(e.firstTokenE2eMs)} | ${"%.1f".format(e.totalE2eMs)} | ${e.recognizedText} | ${e.translatedText} |"
                    )
                }
            }
        }
        return sb.toString()
    }
}
