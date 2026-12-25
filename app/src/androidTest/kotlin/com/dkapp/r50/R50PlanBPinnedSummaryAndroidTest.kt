package com.dkapp.r50

import android.content.Context
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.db.SessionModes
import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.model.ModelRegistry
import com.dkapp.data.summary.SessionSummaryStore
import com.dkapp.mt.EngineExclusiveArbiter
import com.dkapp.mt.HyMt3Engine
import com.dkapp.review.summary.ApprovedModelIdentityRecord
import com.dkapp.review.summary.OfflineMeetingSummaryCoordinator
import com.dkapp.review.summary.PlanBPinnedVerificationEntry
import com.dkapp.review.summary.PlanBPinnedVerificationRequest
import com.dkapp.review.summary.SummaryGenerationConfig
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 隔离 Plan B 指定模型真机验证入口（仅编译检查，获批真机时通过 `am instrument` 调用）。
 *
 * 注意：`com.dkapp.r50.R50PlanBPinnedSummaryAndroidTest` 是测试类名；
 * 实际 instrumentation 包名由 Gradle 属性 `-PdkappResearchAppId` 决定（例如 `com.dkapp.iso.r52.test`）。
 * `-e planb_approved_record_json` 为必填项；缺失、不可读、非法 JSON 或未核准记录时，
 * 会在加载任何模型之前（`loadCalls == 0`）直接失败并写出结构化失败回执 `planb_pinned_receipt.json`。
 * ```
 * adb shell am instrument -w -e class com.dkapp.r50.R50PlanBPinnedSummaryAndroidTest \
 *   -e planb_expected_slot mt_refine_7b \
 *   -e planb_expected_quant Q4_K_M \
 *   -e planb_expected_sha256 <64hex> \
 *   -e planb_approved_record_json <path> \
 *   -e planb_input_json <path> \
 *   -e planb_out_dir <dir> \
 *   <researchAppId>.test/androidx.test.runner.AndroidJUnitRunner
 * ```
 */
@RunWith(AndroidJUnit4::class)
class R50PlanBPinnedSummaryAndroidTest {

    @Test
    fun runPinnedPlanBSummaryVerification() = runBlocking {
        val args: Bundle = InstrumentationRegistry.getArguments()
        val targetContext: Context = InstrumentationRegistry.getInstrumentation().targetContext

        val expectedSlot = args.getString("planb_expected_slot")?.trim().orEmpty()
        val expectedQuant = args.getString("planb_expected_quant")?.trim().orEmpty()
        val approvedSha256 = args.getString("planb_expected_sha256")?.trim().orEmpty()
        val inputJsonPath = args.getString("planb_input_json")?.trim().orEmpty()
        val outDirPath = args.getString("planb_out_dir")?.trim().orEmpty()
        val confirmAndExport = args.getString("planb_confirm_and_export")?.equals("true", ignoreCase = true) ?: false
        val approvedRecordJsonPath = args.getString("planb_approved_record_json")?.trim().orEmpty()
        val verificationScope = if (confirmAndExport) {
            PlanBPinnedVerificationEntry.SCOPE_FULL_CONFIRM_AND_EXPORT
        } else {
            PlanBPinnedVerificationEntry.SCOPE_STAGE_ONLY
        }

        require(outDirPath.isNotEmpty()) { "Missing required instrumentation arg: planb_out_dir" }
        val outDir = File(outDirPath).apply { mkdirs() }
        val startNs = System.nanoTime()

        fun failWithReceipt(
            sessionId: String,
            failureCode: String,
            failureMessage: String,
            stage: String = "APPROVAL_RECORD_CHECK"
        ): Nothing {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            val receipt = JSONObject().apply {
                put("sessionId", sessionId)
                put("passed", false)
                put("verificationScope", verificationScope)
                put("confirmAndExportRequested", confirmAndExport)
                put("pendingStagedOk", false)
                put("confirmedOk", false)
                put("diskReadBackOk", false)
                put("exportOk", false)
                put("fullLifecyclePassed", false)
                put("elapsedMs", elapsedMs)
                put("expectedSlot", expectedSlot)
                put("expectedQuantTag", expectedQuant)
                put("approvedSha256", approvedSha256)
                put("failureCode", failureCode)
                put("failureMessage", failureMessage)
                put("loadCalls", 0)
                put("actualModel", JSONObject().apply {
                    put("sourceSlot", JSONObject.NULL)
                    put("fileName", JSONObject.NULL)
                    put("quantTag", JSONObject.NULL)
                    put("sha256", JSONObject.NULL)
                })
                put("failureSite", JSONObject().apply {
                    put("stage", stage)
                    put("failureCode", failureCode)
                    put("failureMessage", failureMessage)
                    put("rejectedReasons", JSONArray())
                    put("rawGeneratedOutputs", JSONArray())
                    put("sourceSlot", JSONObject.NULL)
                    put("fileName", JSONObject.NULL)
                    put("quantTag", JSONObject.NULL)
                    put("sha256", JSONObject.NULL)
                })
            }
            File(outDir, "planb_pinned_receipt.json").writeText(receipt.toString(2), Charsets.UTF_8)
            assertTrue("Pinned verification failed: $failureCode - $failureMessage", false)
            throw AssertionError("Pinned verification failed: $failureCode - $failureMessage")
        }

        if (approvedRecordJsonPath.isEmpty()) {
            failWithReceipt(
                sessionId = "unknown",
                failureCode = "PINNED_APPROVAL_RECORD_MISSING",
                failureMessage = "Missing required instrumentation arg: planb_approved_record_json"
            )
        }
        val approvedRecordFile = File(approvedRecordJsonPath)
        if (!approvedRecordFile.isFile || !approvedRecordFile.canRead()) {
            failWithReceipt(
                sessionId = "unknown",
                failureCode = "PINNED_APPROVAL_RECORD_UNREADABLE",
                failureMessage = "ApprovedModelIdentityRecord file not readable: $approvedRecordJsonPath"
            )
        }
        val approvedModelRecord = try {
            ApprovedModelIdentityRecord.loadFromFile(approvedRecordFile)
        } catch (t: Throwable) {
            failWithReceipt(
                sessionId = "unknown",
                failureCode = "PINNED_APPROVAL_RECORD_INVALID",
                failureMessage = t.message ?: "Invalid ApprovedModelIdentityRecord JSON"
            )
        }

        require(inputJsonPath.isNotEmpty()) { "Missing required instrumentation arg: planb_input_json" }

        val inputFile = File(inputJsonPath)
        require(inputFile.isFile && inputFile.canRead()) { "Input JSON not readable: $inputJsonPath" }
        val inputRoot = JSONObject(inputFile.readText(Charsets.UTF_8))

        val sessionId = inputRoot.optString("sessionId", "r50_planb_pinned")
        val sessionTitle = inputRoot.optString("title", "R50 Plan B Pinned Summary")
        val session = SessionEntity(
            id = sessionId,
            mode = SessionModes.MEETING,
            audioSource = inputRoot.optString("audioSource", "FILE"),
            title = sessionTitle,
            createdAt = inputRoot.optLong("createdAt", System.currentTimeMillis()),
            durationMs = inputRoot.optLong("durationMs", 0L),
            sourceLang = inputRoot.optString("sourceLang", "da"),
            targetLang = inputRoot.optString("targetLang", "zh")
        )

        val uttsArr: JSONArray = inputRoot.optJSONArray("utterances") ?: JSONArray()
        val utterances = buildList {
            for (i in 0 until uttsArr.length()) {
                val o = uttsArr.getJSONObject(i)
                val startMs = o.optLong("startMs", o.optLong("ms", i * 3_000L))
                val endMs = o.optLong("endMs", startMs + 3_000L)
                add(
                    UtteranceEntity(
                        id = o.getString("id"),
                        sessionId = sessionId,
                        seqIndex = o.optInt("seqIndex", o.optInt("sequence", i + 1)),
                        startMs = startMs,
                        endMs = endMs,
                        speakerClusterId = o.optString("speakerClusterId", o.optString("cluster", "A")),
                        danishRaw = o.optString("danishRaw", o.optString("source", "")),
                        danishCorrected = o.optString("danishCorrected", o.optString("source", "")),
                        chineseTranslation = o.optString("chineseTranslation", o.optString("translation", "")),
                        refinedTranslation = o.optString("refinedTranslation", "")
                    )
                )
            }
        }

        val speakersArr: JSONArray = inputRoot.optJSONArray("speakers") ?: JSONArray()
        val speakers = buildList {
            for (i in 0 until speakersArr.length()) {
                val o = speakersArr.getJSONObject(i)
                add(
                    SpeakerEntity(
                        sessionId = sessionId,
                        clusterId = o.getString("clusterId"),
                        displayName = o.optString("displayName", o.getString("clusterId")),
                        colorHex = o.optString("colorHex", "#0284C7"),
                        isUserLocked = o.optBoolean("isUserLocked", o.optBoolean("renamedByUser", false))
                    )
                )
            }
        }

        val storeDir = File(outDir, "summary_store").apply { mkdirs() }
        val exportDir = File(outDir, "exports").apply { mkdirs() }

        val registry = ModelRegistry(targetContext)
        val mtEngine = HyMt3Engine()
        val engineArbiter = EngineExclusiveArbiter()
        val summaryStore = SessionSummaryStore(storeDir)

        val coordinator = PlanBPinnedVerificationEntry.createCoordinator(
            registry = registry,
            mtEngine = mtEngine,
            engineArbiter = engineArbiter,
            summaryStore = summaryStore,
            loadSessionData = { sid -> if (sid == sessionId) Triple(session, utterances, speakers) else null },
            releaseLiveEngines = {},
            nCtx = 4096,
            maxTokens = 1024
        )

        val outcome = PlanBPinnedVerificationEntry.runPinnedVerification(
            coordinator = coordinator,
            request = PlanBPinnedVerificationRequest(
                sessionId = sessionId,
                expectedSlot = expectedSlot,
                expectedQuantTag = expectedQuant,
                approvedSha256 = approvedSha256,
                exportDir = exportDir,
                confirmAndExportIfPassed = confirmAndExport,
                config = SummaryGenerationConfig(),
                approvedModelRecord = approvedModelRecord
            )
        )
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        val perCallJson = JSONArray().apply {
            for (c in outcome.perCallTelemetry) {
                put(
                    JSONObject().apply {
                        put("chunkIndex", c.chunkIndex)
                        put("chunkCount", c.chunkCount)
                        put("estimatedPromptTokens", c.estimatedPromptTokens)
                        put("actualInputTokens", c.actualInputTokens ?: JSONObject.NULL)
                        put("actualOutputTokens", c.actualOutputTokens ?: JSONObject.NULL)
                        put("tokenCountStatus", c.tokenCountStatus)
                        put("prefillMs", c.prefillMs ?: JSONObject.NULL)
                        put("decodeMs", c.decodeMs ?: JSONObject.NULL)
                        put("tokensPerSec", c.tokensPerSec ?: JSONObject.NULL)
                        put("truncationLikely", c.truncationLikely)
                        put("rawOutput", c.rawOutput)
                    }
                )
            }
        }
        val rawOutputsJson = JSONArray().apply {
            outcome.rawGeneratedOutputs.forEach { put(it) }
        }
        val failureSiteJson = outcome.failureSite?.let { fs ->
            JSONObject().apply {
                put("stage", fs.stage)
                put("failureCode", fs.failureCode)
                put("failureMessage", fs.failureMessage)
                put("rejectedReasons", JSONArray().apply { fs.rejectedReasons.forEach { put(it) } })
                put("rawGeneratedOutputs", JSONArray().apply { fs.rawGeneratedOutputs.forEach { put(it) } })
                put("sourceSlot", fs.sourceSlot ?: JSONObject.NULL)
                put("fileName", fs.fileName ?: JSONObject.NULL)
                put("quantTag", fs.quantTag ?: JSONObject.NULL)
                put("sha256", fs.sha256 ?: JSONObject.NULL)
            }
        }

        val receipt = JSONObject().apply {
            put("sessionId", sessionId)
            put("passed", outcome.passed)
            put("verificationScope", outcome.verificationScope)
            put("confirmAndExportRequested", outcome.confirmAndExportRequested)
            put("pendingStagedOk", outcome.pendingStagedOk)
            put("confirmedOk", outcome.confirmedOk)
            put("diskReadBackOk", outcome.diskReadBackOk)
            put("exportOk", outcome.exportOk)
            put("fullLifecyclePassed", outcome.fullLifecyclePassed)
            put("elapsedMs", elapsedMs)
            put("expectedSlot", expectedSlot)
            put("expectedQuantTag", expectedQuant)
            put("approvedSha256", approvedSha256)
            put("failureCode", outcome.failureCode ?: JSONObject.NULL)
            put("failureMessage", outcome.failureMessage ?: JSONObject.NULL)
            put("actualModel", JSONObject().apply {
                put("sourceSlot", outcome.sourceSlot ?: JSONObject.NULL)
                put("fileName", outcome.fileName ?: JSONObject.NULL)
                put("quantTag", outcome.quantTag ?: JSONObject.NULL)
                put("sha256", outcome.sha256 ?: JSONObject.NULL)
            })
            put("pendingDigest", outcome.pendingDigest ?: JSONObject.NULL)
            put("confirmedDigest", outcome.confirmedDigest ?: JSONObject.NULL)
            put("tokenEstimateMethod", outcome.tokenEstimateMethod ?: JSONObject.NULL)
            put("estimatedMaxChunkTokens", outcome.estimatedMaxChunkTokens ?: JSONObject.NULL)
            put("actualInputTokens", outcome.actualInputTokens ?: JSONObject.NULL)
            put("actualOutputTokens", outcome.actualOutputTokens ?: JSONObject.NULL)
            put("tokenCountStatus", outcome.tokenCountStatus ?: JSONObject.NULL)
            put("perCallTelemetry", perCallJson)
            put("rawGeneratedOutputs", rawOutputsJson)
            put("truncationOccurred", outcome.truncationOccurred ?: JSONObject.NULL)
            put("chunkCount", outcome.chunkCount ?: JSONObject.NULL)
            put("generationMode", outcome.generationMode ?: JSONObject.NULL)
            put("confirmed", outcome.confirmed)
            put("diskReadBackMatched", outcome.diskReadBackMatched)
            put("exportedSummaryPath", outcome.exportedSummaryFile?.absolutePath ?: JSONObject.NULL)
            put("exportedSummarySha256", outcome.exportedSummarySha256 ?: JSONObject.NULL)
            put("failureSite", failureSiteJson ?: JSONObject.NULL)
        }

        val receiptFile = File(outDir, "planb_pinned_receipt.json")
        receiptFile.writeText(receipt.toString(2), Charsets.UTF_8)

        assertTrue("Pinned verification failed: ${outcome.failureCode} - ${outcome.failureMessage}", outcome.passed)
    }
}
