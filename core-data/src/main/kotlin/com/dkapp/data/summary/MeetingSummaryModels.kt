package com.dkapp.data.summary

import org.json.JSONArray
import org.json.JSONObject

const val SUMMARY_SCHEMA_VERSION = "dkapp_session_summary_b_v1"
const val TOKEN_ESTIMATE_METHOD_HEURISTIC = "HEURISTIC_MULTILINGUAL_CHAR_ESTIMATE"
const val WHOLE_MEETING_SCOPE_NOTICE =
    "本摘要为整场会议摘要（Plan B，独立存储），不等同于逐句 Hy-MT3-7B 上下文精校译文。"

enum class SummaryPolarity {
    AFFIRMATIVE,
    NEGATED,
    UNDETERMINED
}

enum class SummaryCertainty {
    CONFIRMED,
    TENTATIVE,
    UNDETERMINED
}

enum class SummaryItemStatus {
    ACTIVE,
    WITHDRAWN
}

data class SummaryEntry(
    val id: String,
    val text: String,
    val polarity: SummaryPolarity,
    val certainty: SummaryCertainty,
    val status: SummaryItemStatus = SummaryItemStatus.ACTIVE,
    val sourceUtteranceIds: List<String>,
    val supersedesUtteranceIds: List<String> = emptyList(),
    val withdrawnByUtteranceIds: List<String> = emptyList(),
    val topic: String = "",
    val note: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("text", text)
        .put("polarity", polarity.name)
        .put("certainty", certainty.name)
        .put("status", status.name)
        .put("sourceUtteranceIds", stringListToJson(sourceUtteranceIds))
        .put("supersedesUtteranceIds", stringListToJson(supersedesUtteranceIds))
        .put("withdrawnByUtteranceIds", stringListToJson(withdrawnByUtteranceIds))
        .put("topic", topic)
        .put("note", note)

    companion object {
        fun fromJson(json: JSONObject): SummaryEntry = SummaryEntry(
            id = json.requireNonBlankString("id"),
            text = json.requireNonBlankString("text"),
            polarity = parseEnum("polarity", json.requireNonBlankString("polarity")),
            certainty = parseEnum("certainty", json.requireNonBlankString("certainty")),
            status = parseEnum("status", json.optNonBlankString("status") ?: SummaryItemStatus.ACTIVE.name),
            sourceUtteranceIds = json.requireStringList("sourceUtteranceIds"),
            supersedesUtteranceIds = json.optStringList("supersedesUtteranceIds"),
            withdrawnByUtteranceIds = json.optStringList("withdrawnByUtteranceIds"),
            topic = json.optString("topic", ""),
            note = json.optString("note", "")
        )
    }
}

data class ActionItemEntry(
    val id: String,
    val text: String,
    val owner: String = "未定",
    val ownerGroundedIn: List<String> = emptyList(),
    val dueText: String = "",
    val polarity: SummaryPolarity = SummaryPolarity.AFFIRMATIVE,
    val certainty: SummaryCertainty = SummaryCertainty.CONFIRMED,
    val status: SummaryItemStatus = SummaryItemStatus.ACTIVE,
    val sourceUtteranceIds: List<String>,
    val supersedesUtteranceIds: List<String> = emptyList(),
    val withdrawnByUtteranceIds: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("text", text)
        .put("owner", owner)
        .put("ownerGroundedIn", stringListToJson(ownerGroundedIn))
        .put("dueText", dueText)
        .put("polarity", polarity.name)
        .put("certainty", certainty.name)
        .put("status", status.name)
        .put("sourceUtteranceIds", stringListToJson(sourceUtteranceIds))
        .put("supersedesUtteranceIds", stringListToJson(supersedesUtteranceIds))
        .put("withdrawnByUtteranceIds", stringListToJson(withdrawnByUtteranceIds))

    companion object {
        fun fromJson(json: JSONObject): ActionItemEntry = ActionItemEntry(
            id = json.requireNonBlankString("id"),
            text = json.requireNonBlankString("text"),
            owner = json.optString("owner", "未定").trim().ifEmpty { "未定" },
            ownerGroundedIn = json.optStringList("ownerGroundedIn"),
            dueText = json.optString("dueText", ""),
            polarity = parseEnum("polarity", json.requireNonBlankString("polarity")),
            certainty = parseEnum("certainty", json.requireNonBlankString("certainty")),
            status = parseEnum("status", json.optNonBlankString("status") ?: SummaryItemStatus.ACTIVE.name),
            sourceUtteranceIds = json.requireStringList("sourceUtteranceIds"),
            supersedesUtteranceIds = json.optStringList("supersedesUtteranceIds"),
            withdrawnByUtteranceIds = json.optStringList("withdrawnByUtteranceIds")
        )
    }
}

data class RejectedSummaryEntry(
    val id: String,
    val section: String,
    val text: String,
    val reasonCode: String,
    val detail: String,
    val rawSourceUtteranceIds: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("section", section)
        .put("text", text)
        .put("reasonCode", reasonCode)
        .put("detail", detail)
        .put("rawSourceUtteranceIds", stringListToJson(rawSourceUtteranceIds))

    companion object {
        fun fromJson(json: JSONObject): RejectedSummaryEntry = RejectedSummaryEntry(
            id = json.requireNonBlankString("id"),
            section = json.requireNonBlankString("section"),
            text = json.optString("text", ""),
            reasonCode = json.requireNonBlankString("reasonCode"),
            detail = json.requireNonBlankString("detail"),
            rawSourceUtteranceIds = json.optStringList("rawSourceUtteranceIds")
        )
    }
}

data class SummaryGroundingAuditReport(
    val totalCandidateCount: Int,
    val acceptedCount: Int,
    val rejectedCount: Int,
    val ungroundedRejectedCount: Int,
    val hallucinatedNewFactCount: Int,
    val ungroundedOwnerCount: Int,
    val negationScopeMismatchCount: Int,
    val certaintyOverclaimCount: Int,
    val withdrawalViolationCount: Int,
    val invalidSupersedesCount: Int,
    val openQuestionLeakCount: Int,
    val passedStrictGate: Boolean,
    val noCommitmentsDetected: Boolean = false,
    val omittedCommitmentUtteranceIds: List<String> = emptyList(),
    val missingCommitmentCoverageCount: Int = 0
) {
    fun toJson(): JSONObject = JSONObject()
        .put("totalCandidateCount", totalCandidateCount)
        .put("acceptedCount", acceptedCount)
        .put("rejectedCount", rejectedCount)
        .put("ungroundedRejectedCount", ungroundedRejectedCount)
        .put("hallucinatedNewFactCount", hallucinatedNewFactCount)
        .put("ungroundedOwnerCount", ungroundedOwnerCount)
        .put("negationScopeMismatchCount", negationScopeMismatchCount)
        .put("certaintyOverclaimCount", certaintyOverclaimCount)
        .put("withdrawalViolationCount", withdrawalViolationCount)
        .put("invalidSupersedesCount", invalidSupersedesCount)
        .put("openQuestionLeakCount", openQuestionLeakCount)
        .put("passedStrictGate", passedStrictGate)
        .put("noCommitmentsDetected", noCommitmentsDetected)
        .put("omittedCommitmentUtteranceIds", stringListToJson(omittedCommitmentUtteranceIds))
        .put("missingCommitmentCoverageCount", missingCommitmentCoverageCount)

    companion object {
        fun fromJson(json: JSONObject): SummaryGroundingAuditReport = SummaryGroundingAuditReport(
            totalCandidateCount = json.requireNonNegativeInt("totalCandidateCount"),
            acceptedCount = json.requireNonNegativeInt("acceptedCount"),
            rejectedCount = json.requireNonNegativeInt("rejectedCount"),
            ungroundedRejectedCount = json.requireNonNegativeInt("ungroundedRejectedCount"),
            hallucinatedNewFactCount = json.requireNonNegativeInt("hallucinatedNewFactCount"),
            ungroundedOwnerCount = json.requireNonNegativeInt("ungroundedOwnerCount"),
            negationScopeMismatchCount = json.requireNonNegativeInt("negationScopeMismatchCount"),
            certaintyOverclaimCount = json.requireNonNegativeInt("certaintyOverclaimCount"),
            withdrawalViolationCount = json.requireNonNegativeInt("withdrawalViolationCount"),
            invalidSupersedesCount = json.requireNonNegativeInt("invalidSupersedesCount"),
            openQuestionLeakCount = json.requireNonNegativeInt("openQuestionLeakCount"),
            passedStrictGate = json.requireBoolean("passedStrictGate"),
            noCommitmentsDetected = json.optBooleanDefault("noCommitmentsDetected", false),
            omittedCommitmentUtteranceIds = json.optStringList("omittedCommitmentUtteranceIds"),
            missingCommitmentCoverageCount = json.optNonNegativeIntDefault("missingCommitmentCoverageCount", 0)
        )
    }
}

data class MeetingSummaryDocument(
    val schemaVersion: String = SUMMARY_SCHEMA_VERSION,
    val sessionId: String,
    val sessionTitle: String,
    val generatedAtMs: Long,
    val backendId: String,
    val isWholeMeetingSummary: Boolean = true,
    val isPerUtteranceRefinement: Boolean = false,
    val scopeNotice: String = WHOLE_MEETING_SCOPE_NOTICE,
    val sourceUtteranceCount: Int,
    val conclusions: List<SummaryEntry> = emptyList(),
    val actionItems: List<ActionItemEntry> = emptyList(),
    val withdrawnItems: List<SummaryEntry> = emptyList(),
    val openQuestions: List<SummaryEntry> = emptyList(),
    val rejectedItems: List<RejectedSummaryEntry> = emptyList(),
    val auditReport: SummaryGroundingAuditReport,
    val chunkCount: Int = 1,
    val generationMode: String = "SINGLE_PASS",
    val coveredUtteranceIds: List<String> = emptyList(),
    val lastUtteranceCovered: Boolean = false,
    val estimatedMaxChunkTokens: Int = 0,
    val tokenEstimateMethod: String = TOKEN_ESTIMATE_METHOD_HEURISTIC,
    val truncationOccurred: Boolean = false
) {
    init {
        require(schemaVersion == SUMMARY_SCHEMA_VERSION) {
            "Unsupported summary schemaVersion: $schemaVersion (expected $SUMMARY_SCHEMA_VERSION)"
        }
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        require(isWholeMeetingSummary) {
            "MeetingSummaryDocument must set isWholeMeetingSummary = true (distinct from per-utterance 7B refinement)"
        }
        require(!isPerUtteranceRefinement) {
            "MeetingSummaryDocument must set isPerUtteranceRefinement = false (distinct from per-utterance 7B refinement)"
        }
        require(sourceUtteranceCount >= 0) { "sourceUtteranceCount must be >= 0" }
        require(chunkCount >= 1) { "chunkCount must be >= 1" }
        require(generationMode.isNotBlank()) { "generationMode must not be blank" }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("schemaVersion", schemaVersion)
        .put("sessionId", sessionId)
        .put("sessionTitle", sessionTitle)
        .put("generatedAtMs", generatedAtMs)
        .put("backendId", backendId)
        .put("isWholeMeetingSummary", isWholeMeetingSummary)
        .put("isPerUtteranceRefinement", isPerUtteranceRefinement)
        .put("scopeNotice", scopeNotice)
        .put("sourceUtteranceCount", sourceUtteranceCount)
        .put("chunkCount", chunkCount)
        .put("generationMode", generationMode)
        .put("coveredUtteranceIds", stringListToJson(coveredUtteranceIds))
        .put("lastUtteranceCovered", lastUtteranceCovered)
        .put("estimatedMaxChunkTokens", estimatedMaxChunkTokens)
        .put("tokenEstimateMethod", tokenEstimateMethod)
        .put("truncationOccurred", truncationOccurred)
        .put("conclusions", JSONArray().apply { conclusions.forEach { put(it.toJson()) } })
        .put("actionItems", JSONArray().apply { actionItems.forEach { put(it.toJson()) } })
        .put("withdrawnItems", JSONArray().apply { withdrawnItems.forEach { put(it.toJson()) } })
        .put("openQuestions", JSONArray().apply { openQuestions.forEach { put(it.toJson()) } })
        .put("rejectedItems", JSONArray().apply { rejectedItems.forEach { put(it.toJson()) } })
        .put("auditReport", auditReport.toJson())

    fun toJsonString(indentFactor: Int = 2): String = toJson().toString(indentFactor)

    companion object {
        fun fromJson(raw: String): MeetingSummaryDocument {
            val trimmed = raw.trim()
            require(trimmed.startsWith("{") && trimmed.endsWith("}")) {
                "Summary JSON payload must be a JSON object"
            }
            return fromJson(JSONObject(trimmed))
        }

        fun fromJson(json: JSONObject): MeetingSummaryDocument {
            val schema = json.requireNonBlankString("schemaVersion")
            require(schema == SUMMARY_SCHEMA_VERSION) {
                "Unsupported summary schemaVersion: $schema"
            }
            val isWhole = json.requireBoolean("isWholeMeetingSummary")
            val isRefine = json.requireBoolean("isPerUtteranceRefinement")
            require(isWhole && !isRefine) {
                "Document must be marked as whole-meeting summary (isWholeMeetingSummary=true, isPerUtteranceRefinement=false)"
            }
            val auditObj = json.optJSONObject("auditReport")
                ?: throw IllegalArgumentException("Missing required object field: auditReport")

            return MeetingSummaryDocument(
                schemaVersion = schema,
                sessionId = json.requireNonBlankString("sessionId"),
                sessionTitle = json.requireString("sessionTitle"),
                generatedAtMs = json.requireLong("generatedAtMs"),
                backendId = json.requireNonBlankString("backendId"),
                isWholeMeetingSummary = isWhole,
                isPerUtteranceRefinement = isRefine,
                scopeNotice = json.optNonBlankString("scopeNotice") ?: WHOLE_MEETING_SCOPE_NOTICE,
                sourceUtteranceCount = json.requireNonNegativeInt("sourceUtteranceCount"),
                conclusions = json.requireObjectList("conclusions", SummaryEntry::fromJson),
                actionItems = json.requireObjectList("actionItems", ActionItemEntry::fromJson),
                withdrawnItems = json.requireObjectList("withdrawnItems", SummaryEntry::fromJson),
                openQuestions = json.requireObjectList("openQuestions", SummaryEntry::fromJson),
                rejectedItems = json.requireObjectList("rejectedItems", RejectedSummaryEntry::fromJson),
                auditReport = SummaryGroundingAuditReport.fromJson(auditObj),
                chunkCount = json.optPositiveIntDefault("chunkCount", 1),
                generationMode = json.optNonBlankString("generationMode") ?: "SINGLE_PASS",
                coveredUtteranceIds = json.optStringList("coveredUtteranceIds"),
                lastUtteranceCovered = json.optBooleanDefault("lastUtteranceCovered", false),
                estimatedMaxChunkTokens = json.optNonNegativeIntDefault("estimatedMaxChunkTokens", 0),
                tokenEstimateMethod = json.optNonBlankString("tokenEstimateMethod") ?: TOKEN_ESTIMATE_METHOD_HEURISTIC,
                truncationOccurred = json.optBooleanDefault("truncationOccurred", false)
            )
        }
    }
}

private inline fun <reified T : Enum<T>> parseEnum(field: String, raw: String): T {
    return enumValues<T>().firstOrNull { it.name == raw }
        ?: throw IllegalArgumentException("Invalid enum value '$raw' for field '$field'")
}

private fun stringListToJson(items: List<String>): JSONArray =
    JSONArray().apply { items.forEach { put(it) } }

private fun JSONObject.requireString(field: String): String {
    if (!has(field) || isNull(field)) {
        throw IllegalArgumentException("Missing required field: $field")
    }
    val value = get(field)
    if (value !is String) {
        throw IllegalArgumentException("Field '$field' must be a string")
    }
    return value
}

private fun JSONObject.requireNonBlankString(field: String): String {
    val value = requireString(field)
    if (value.isBlank()) {
        throw IllegalArgumentException("Field '$field' must not be blank")
    }
    return value
}

private fun JSONObject.optNonBlankString(field: String): String? {
    if (!has(field) || isNull(field)) return null
    val value = get(field)
    if (value !is String) {
        throw IllegalArgumentException("Field '$field' must be a string")
    }
    return value.takeIf { it.isNotBlank() }
}

private fun JSONObject.requireBoolean(field: String): Boolean {
    if (!has(field) || isNull(field)) {
        throw IllegalArgumentException("Missing required field: $field")
    }
    val value = get(field)
    if (value !is Boolean) {
        throw IllegalArgumentException("Field '$field' must be a boolean")
    }
    return value
}

private fun JSONObject.optBooleanDefault(field: String, default: Boolean): Boolean {
    if (!has(field) || isNull(field)) return default
    val value = get(field)
    if (value !is Boolean) {
        throw IllegalArgumentException("Field '$field' must be a boolean")
    }
    return value
}

private fun JSONObject.requireLong(field: String): Long {
    if (!has(field) || isNull(field)) {
        throw IllegalArgumentException("Missing required field: $field")
    }
    val value = get(field)
    if (value !is Number || value is Double || value is Float) {
        throw IllegalArgumentException("Field '$field' must be an integer")
    }
    return value.toLong()
}

private fun JSONObject.requireNonNegativeInt(field: String): Int {
    val raw = requireLong(field)
    if (raw < 0L || raw > Int.MAX_VALUE.toLong()) {
        throw IllegalArgumentException("Field '$field' must be a non-negative Int: $raw")
    }
    return raw.toInt()
}

private fun JSONObject.optNonNegativeIntDefault(field: String, default: Int): Int {
    if (!has(field) || isNull(field)) return default
    val raw = requireLong(field)
    if (raw < 0L || raw > Int.MAX_VALUE.toLong()) {
        throw IllegalArgumentException("Field '$field' must be a non-negative Int: $raw")
    }
    return raw.toInt()
}

private fun JSONObject.optPositiveIntDefault(field: String, default: Int): Int {
    if (!has(field) || isNull(field)) return default
    val raw = requireLong(field)
    if (raw < 1L || raw > Int.MAX_VALUE.toLong()) {
        throw IllegalArgumentException("Field '$field' must be a positive Int: $raw")
    }
    return raw.toInt()
}

private fun JSONObject.requireStringList(field: String): List<String> {
    if (!has(field) || isNull(field)) {
        throw IllegalArgumentException("Missing required array field: $field")
    }
    val arr = get(field)
    if (arr !is JSONArray) {
        throw IllegalArgumentException("Field '$field' must be a string array")
    }
    return List(arr.length()) { idx ->
        val elem = arr.get(idx)
        if (elem !is String) {
            throw IllegalArgumentException("Element $idx of '$field' must be a string")
        }
        elem
    }
}

private fun JSONObject.optStringList(field: String): List<String> {
    if (!has(field) || isNull(field)) return emptyList()
    return requireStringList(field)
}

private fun <T> JSONObject.requireObjectList(field: String, mapper: (JSONObject) -> T): List<T> {
    if (!has(field) || isNull(field)) {
        throw IllegalArgumentException("Missing required array field: $field")
    }
    val arr = get(field)
    if (arr !is JSONArray) {
        throw IllegalArgumentException("Field '$field' must be an object array")
    }
    return List(arr.length()) { idx ->
        val elem = arr.get(idx)
        if (elem !is JSONObject) {
            throw IllegalArgumentException("Element $idx of '$field' must be a JSON object")
        }
        mapper(elem)
    }
}
