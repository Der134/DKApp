package com.dkapp.review.summary

import com.dkapp.data.db.SpeakerEntity
import com.dkapp.data.db.UtteranceEntity
import com.dkapp.data.summary.ActionItemEntry
import com.dkapp.data.summary.RejectedSummaryEntry
import com.dkapp.data.summary.SummaryCertainty
import com.dkapp.data.summary.SummaryEntry
import com.dkapp.data.summary.SummaryGroundingAuditReport
import com.dkapp.data.summary.SummaryItemStatus
import com.dkapp.data.summary.SummaryPolarity
import com.dkapp.nlp.DanishCalendarWeek
import com.dkapp.nlp.DanishEntityEngine
import com.dkapp.nlp.DanishNumberParser
import com.dkapp.nlp.EntityType
import java.math.BigDecimal
import java.time.LocalDate
import java.util.Locale

data class CandidateSummaryEntry(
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
)

data class CandidateActionItem(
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
)

data class CandidateMeetingSummary(
    val conclusions: List<CandidateSummaryEntry> = emptyList(),
    val actionItems: List<CandidateActionItem> = emptyList(),
    val withdrawnItems: List<CandidateSummaryEntry> = emptyList(),
    val openQuestions: List<CandidateSummaryEntry> = emptyList(),
    val malformedItems: List<RejectedSummaryEntry> = emptyList()
)

data class GroundingVerificationResult(
    val conclusions: List<SummaryEntry>,
    val actionItems: List<ActionItemEntry>,
    val withdrawnItems: List<SummaryEntry>,
    val openQuestions: List<SummaryEntry>,
    val rejectedItems: List<RejectedSummaryEntry>,
    val auditReport: SummaryGroundingAuditReport
)

/**
 * 整场会议摘要回指校验门控（Plan B）：
 * 强制校验每一条结论、待办、撤回与未决争议是否严格扎根于实际会话语句。
 * 复用 `core-danish-nlp` 的 `DanishEntityEngine`、`DanishCalendarWeek`、`DanishNumberParser`。
 */
object MeetingSummaryGroundingVerifier {

    const val REASON_UNGROUNDED_REJECTED = "UNGROUNDED_REJECTED"
    const val REASON_HALLUCINATED_NEW_FACT = "HALLUCINATED_NEW_FACT"
    const val REASON_UNGROUNDED_OWNER = "UNGROUNDED_OWNER"
    const val REASON_NEGATION_SCOPE_MISMATCH = "NEGATION_SCOPE_MISMATCH"
    const val REASON_CERTAINTY_OVERCLAIM = "CERTAINTY_OVERCLAIM"
    const val REASON_INVALID_SUPERSEDES = "INVALID_SUPERSEDES"
    const val REASON_INVALID_WITHDRAWAL = "INVALID_WITHDRAWAL"
    const val REASON_WITHDRAWN_IN_ACTIVE_SECTION = "WITHDRAWN_IN_ACTIVE_SECTION"
    const val REASON_OPEN_QUESTION_IN_CONFIRMED = "OPEN_QUESTION_IN_CONFIRMED"
    const val REASON_MALFORMED_ITEM = "MALFORMED_ITEM"
    const val REASON_CROSS_SESSION_UTTERANCE = "CROSS_SESSION_UTTERANCE"
    const val REASON_DUPLICATE_ENTRY_ID = "DUPLICATE_ENTRY_ID"
    const val REASON_DUPLICATE_ITEM = "DUPLICATE_ITEM"
    const val REASON_TEXT_FIELD_CONTRADICTION = "TEXT_FIELD_CONTRADICTION"
    const val REASON_SUPERSEDED_BY_LATER_UTTERANCE = "SUPERSEDED_BY_LATER_UTTERANCE"
    const val REASON_WITHDRAWN_BY_LATER_UTTERANCE = "WITHDRAWN_BY_LATER_UTTERANCE"
    const val REASON_HALLUCINATED_OBLIGATION = "HALLUCINATED_OBLIGATION"
    const val REASON_UNGROUNDED_ACTION_OR_OBJECT = "UNGROUNDED_ACTION_OR_OBJECT"
    const val REASON_UNGROUNDED_RECIPIENT = "UNGROUNDED_RECIPIENT"
    const val REASON_MISSING_COMMITMENT_COVERAGE = "MISSING_COMMITMENT_COVERAGE"
    const val REASON_EMPTY_SUMMARY_WITH_COMMITMENTS = "EMPTY_SUMMARY_WITH_COMMITMENTS"

    private const val UNASSIGNED_OWNER = "未定"

    private data class NormalizedAmount(val currency: String, val value: BigDecimal)
    private data class NormalizedClock(val hour: Int, val minute: Int)
    private data class NormalizedDate(val month: Int, val day: Int)

    private data class FactSet(
        val amounts: Set<NormalizedAmount>,
        val percentages: Set<BigDecimal>,
        val clocks: Set<NormalizedClock>,
        val weeks: Set<Int>,
        val dates: Set<NormalizedDate>,
        val bareNumbers: Set<BigDecimal>
    ) {
        fun isSubsetOf(source: FactSet): List<String> {
            val missing = mutableListOf<String>()
            for (amt in amounts) {
                if (amt !in source.amounts) {
                    missing += "amount=${amt.currency} ${amt.value.toPlainString()}"
                }
            }
            for (pct in percentages) {
                if (pct !in source.percentages) {
                    missing += "percent=${pct.toPlainString()}%"
                }
            }
            for (clk in clocks) {
                if (clk !in source.clocks) {
                    missing += "clock=${String.format(Locale.US, "%02d:%02d", clk.hour, clk.minute)}"
                }
            }
            for (wk in weeks) {
                if (wk !in source.weeks) {
                    missing += "week=$wk"
                }
            }
            for (d in dates) {
                if (d !in source.dates) {
                    missing += "date=${d.month}/${d.day}"
                }
            }
            for (num in bareNumbers) {
                if (num !in source.bareNumbers) {
                    missing += "number=${num.toPlainString()}"
                }
            }
            return missing
        }
    }

    private enum class VatInclusionState {
        NONE,
        INCLUDED,
        EXCLUDED,
        BOTH
    }

    private class AuditCounters {
        var totalCandidates = 0
        var accepted = 0
        var ungroundedRejected = 0
        var hallucinatedNewFact = 0
        var ungroundedOwner = 0
        var negationScopeMismatch = 0
        var certaintyOverclaim = 0
        var withdrawalViolation = 0
        var invalidSupersedes = 0
        var openQuestionLeak = 0
    }

    fun verify(
        utterances: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>,
        candidate: CandidateMeetingSummary,
        expectedSessionId: String? = null
    ): GroundingVerificationResult {
        val resolvedExpectedSessionId = resolveExpectedSessionId(utterances, expectedSessionId)
        val uttById = utterances.associateBy { it.id }
        val inSessionUtterances = if (resolvedExpectedSessionId != null) {
            utterances.filter { it.sessionId == resolvedExpectedSessionId }
        } else {
            utterances
        }
        val speakerByCluster = speakers.associateBy { it.clusterId }

        val acceptedConclusions = mutableListOf<SummaryEntry>()
        val acceptedActions = mutableListOf<ActionItemEntry>()
        val acceptedWithdrawn = mutableListOf<SummaryEntry>()
        val acceptedQuestions = mutableListOf<SummaryEntry>()
        val rejected = mutableListOf<RejectedSummaryEntry>()
        val counters = AuditCounters()
        val seenEntryIds = mutableSetOf<String>()

        data class AcceptedKey(
            val section: String,
            val normText: String,
            val normOwner: String,
            val temporalKey: String,
            val effectiveIds: Set<String>
        )
        val acceptedKeys = mutableListOf<AcceptedKey>()

        fun isNearDuplicate(candidateKey: AcceptedKey): Boolean {
            return acceptedKeys.any { prev ->
                if (prev.section != candidateKey.section) return@any false
                val sameText = candidateKey.normText.isNotEmpty() && prev.normText == candidateKey.normText
                val sourceOverlap = candidateKey.effectiveIds.isNotEmpty() &&
                    prev.effectiveIds.any { it in candidateKey.effectiveIds }
                if (sameText && sourceOverlap) return@any true
                if (candidateKey.section == "actionItems" &&
                    candidateKey.normOwner.isNotEmpty() &&
                    prev.normOwner == candidateKey.normOwner &&
                    prev.temporalKey == candidateKey.temporalKey &&
                    sameText
                ) {
                    return@any true
                }
                false
            }
        }

        for (malformed in candidate.malformedItems) {
            counters.totalCandidates++
            rejected += malformed
        }

        fun reject(
            id: String,
            section: String,
            text: String,
            reasonCode: String,
            detail: String,
            rawSourceIds: List<String>
        ) {
            rejected += RejectedSummaryEntry(
                id = id.ifBlank { "unknown_${rejected.size + 1}" },
                section = section,
                text = text,
                reasonCode = reasonCode,
                detail = detail,
                rawSourceUtteranceIds = rawSourceIds
            )
            when (reasonCode) {
                REASON_UNGROUNDED_REJECTED,
                REASON_CROSS_SESSION_UTTERANCE,
                REASON_DUPLICATE_ENTRY_ID,
                REASON_DUPLICATE_ITEM,
                REASON_EMPTY_SUMMARY_WITH_COMMITMENTS -> counters.ungroundedRejected++
                REASON_HALLUCINATED_NEW_FACT,
                REASON_HALLUCINATED_OBLIGATION,
                REASON_UNGROUNDED_ACTION_OR_OBJECT,
                REASON_UNGROUNDED_RECIPIENT -> counters.hallucinatedNewFact++
                REASON_UNGROUNDED_OWNER -> counters.ungroundedOwner++
                REASON_NEGATION_SCOPE_MISMATCH,
                REASON_TEXT_FIELD_CONTRADICTION -> counters.negationScopeMismatch++
                REASON_CERTAINTY_OVERCLAIM -> counters.certaintyOverclaim++
                REASON_INVALID_WITHDRAWAL,
                REASON_WITHDRAWN_IN_ACTIVE_SECTION,
                REASON_WITHDRAWN_BY_LATER_UTTERANCE -> counters.withdrawalViolation++
                REASON_INVALID_SUPERSEDES,
                REASON_SUPERSEDED_BY_LATER_UTTERANCE -> counters.invalidSupersedes++
                REASON_OPEN_QUESTION_IN_CONFIRMED -> counters.openQuestionLeak++
            }
        }

        fun checkCrossSession(
            id: String,
            section: String,
            text: String,
            utts: List<UtteranceEntity>,
            label: String,
            rawSourceIds: List<String>
        ): Boolean {
            if (resolvedExpectedSessionId == null) return true
            val foreign = utts.filter { it.sessionId != resolvedExpectedSessionId }
            if (foreign.isNotEmpty()) {
                reject(
                    id,
                    section,
                    text,
                    REASON_CROSS_SESSION_UTTERANCE,
                    "$label references utterance(s) from another session (expected='$resolvedExpectedSessionId'): " +
                        foreign.joinToString(", ") { "${it.id}@${it.sessionId}" },
                    rawSourceIds
                )
                return false
            }
            return true
        }

        fun checkCommonEntry(
            id: String,
            section: String,
            text: String,
            factCheckText: String,
            topic: String,
            ownerForScan: String?,
            polarity: SummaryPolarity,
            certainty: SummaryCertainty,
            status: SummaryItemStatus,
            sourceIds: List<String>,
            supersedesIds: List<String>,
            withdrawnByIds: List<String>
        ): List<UtteranceEntity>? {
            if (id.isBlank() || text.isBlank()) {
                reject(id, section, text, REASON_MALFORMED_ITEM, "Entry id or text is blank", sourceIds)
                return null
            }

            // 0. Duplicate ID guard across all 4 sections
            if (!seenEntryIds.add(id.trim())) {
                reject(
                    id,
                    section,
                    text,
                    REASON_DUPLICATE_ENTRY_ID,
                    "Duplicate entry id '$id' across summary sections",
                    sourceIds
                )
                return null
            }

            // 1. Withdrawal section isolation
            if (section == "conclusions" || section == "actionItems") {
                if (status == SummaryItemStatus.WITHDRAWN || withdrawnByIds.isNotEmpty()) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_WITHDRAWN_IN_ACTIVE_SECTION,
                        "Withdrawn item must be placed strictly in withdrawnItems, not active $section",
                        sourceIds
                    )
                    return null
                }
            }
            if (section == "openQuestions" && (status == SummaryItemStatus.WITHDRAWN || withdrawnByIds.isNotEmpty())) {
                reject(
                    id,
                    section,
                    text,
                    REASON_INVALID_WITHDRAWAL,
                    "Withdrawn item must be placed strictly in withdrawnItems, not openQuestions",
                    sourceIds
                )
                return null
            }
            if (section == "withdrawnItems" && status != SummaryItemStatus.WITHDRAWN) {
                reject(
                    id,
                    section,
                    text,
                    REASON_INVALID_WITHDRAWAL,
                    "Entry in withdrawnItems must have status=WITHDRAWN",
                    sourceIds
                )
                return null
            }

            // 2. Source utterance grounding (non-empty, ALL must exist, ALL must match sessionId)
            val cleanSourceIds = sourceIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (sourceIds.isEmpty() || cleanSourceIds.size != sourceIds.size || sourceIds.any { it.isBlank() }) {
                reject(
                    id,
                    section,
                    text,
                    REASON_UNGROUNDED_REJECTED,
                    "sourceUtteranceIds must be non-empty without blank or duplicate IDs",
                    sourceIds
                )
                return null
            }
            val missingSources = cleanSourceIds.filter { it !in uttById }
            if (missingSources.isNotEmpty()) {
                reject(
                    id,
                    section,
                    text,
                    REASON_UNGROUNDED_REJECTED,
                    "Referenced utterance IDs do not exist in session: $missingSources",
                    sourceIds
                )
                return null
            }
            val sourceUtts = cleanSourceIds.mapNotNull { uttById[it] }
            if (!checkCrossSession(id, section, text, sourceUtts, "sourceUtteranceIds", sourceIds)) {
                return null
            }

            // 3. supersedesUtteranceIds validation
            val cleanSupersedesIds = supersedesIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (supersedesIds.any { it.isBlank() } || cleanSupersedesIds.size != supersedesIds.size) {
                reject(
                    id,
                    section,
                    text,
                    REASON_INVALID_SUPERSEDES,
                    "supersedesUtteranceIds contains blank or duplicate IDs",
                    sourceIds
                )
                return null
            }
            val missingSupersedes = cleanSupersedesIds.filter { it !in uttById }
            if (missingSupersedes.isNotEmpty()) {
                reject(
                    id,
                    section,
                    text,
                    REASON_INVALID_SUPERSEDES,
                    "supersedesUtteranceIds not found in session: $missingSupersedes",
                    sourceIds
                )
                return null
            }
            val supersedesUtts = cleanSupersedesIds.mapNotNull { uttById[it] }
            if (!checkCrossSession(id, section, text, supersedesUtts, "supersedesUtteranceIds", sourceIds)) {
                return null
            }

            val effectiveSourceUtts = if (status == SummaryItemStatus.ACTIVE && cleanSupersedesIds.isNotEmpty()) {
                sourceUtts.filter { it.id !in cleanSupersedesIds }
            } else {
                sourceUtts
            }
            if (cleanSupersedesIds.isNotEmpty()) {
                if (effectiveSourceUtts.isEmpty()) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_INVALID_SUPERSEDES,
                        "Item cannot cite only superseded utterances without a newer deciding utterance",
                        sourceIds
                    )
                    return null
                }
                val newestActive = effectiveSourceUtts
                    .maxWithOrNull(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs })!!
                val oldestSuperseded = supersedesUtts
                    .minWithOrNull(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs })!!
                val orderedOk = newestActive.seqIndex > oldestSuperseded.seqIndex ||
                    (newestActive.seqIndex == oldestSuperseded.seqIndex && newestActive.startMs >= oldestSuperseded.startMs)
                if (!orderedOk) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_INVALID_SUPERSEDES,
                        "Superseding utterance ${newestActive.id} precedes superseded utterance ${oldestSuperseded.id}",
                        sourceIds
                    )
                    return null
                }
            }

            // 4. withdrawnByUtteranceIds validation (mandatory for WITHDRAWN)
            val effectiveWithdrawnBy = withdrawnByIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val withdrawnUtts = if (status == SummaryItemStatus.WITHDRAWN) {
                if (withdrawnByIds.isEmpty() || effectiveWithdrawnBy.size != withdrawnByIds.size || withdrawnByIds.any { it.isBlank() }) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_INVALID_WITHDRAWAL,
                        "WITHDRAWN item must specify non-empty valid withdrawnByUtteranceIds",
                        sourceIds
                    )
                    return null
                }
                val missingWithdrawn = effectiveWithdrawnBy.filter { it !in uttById }
                if (missingWithdrawn.isNotEmpty()) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_INVALID_WITHDRAWAL,
                        "withdrawnByUtteranceIds not found in session: $missingWithdrawn",
                        sourceIds
                    )
                    return null
                }
                val wu = effectiveWithdrawnBy.mapNotNull { uttById[it] }
                if (!checkCrossSession(id, section, text, wu, "withdrawnByUtteranceIds", sourceIds)) {
                    return null
                }
                if (wu.none { hasWithdrawalCue(combinedText(it)) }) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_INVALID_WITHDRAWAL,
                        "withdrawnByUtteranceIds do not contain any withdrawal or cancellation cue",
                        sourceIds
                    )
                    return null
                }
                wu
            } else {
                emptyList()
            }

            // 5. Open-question isolation from confirmed conclusions
            if (section == "conclusions") {
                if (certainty == SummaryCertainty.UNDETERMINED ||
                    (certainty == SummaryCertainty.CONFIRMED && isOpenQuestionLike(text))
                ) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_OPEN_QUESTION_IN_CONFIRMED,
                        "Unresolved question or disputed item must be placed in openQuestions, not confirmed conclusions",
                        sourceIds
                    )
                    return null
                }
            }
            if (section == "openQuestions" && certainty == SummaryCertainty.CONFIRMED) {
                reject(
                    id,
                    section,
                    text,
                    REASON_OPEN_QUESTION_IN_CONFIRMED,
                    "openQuestions item must not claim certainty=CONFIRMED",
                    sourceIds
                )
                return null
            }

            // 6. Strict fact grounding: ACTIVE entries ground strictly in effectiveSourceUtts (excluding supersedesUtteranceIds).
            // Only WITHDRAWN entries may include sourceUtts + withdrawnByUtts.
            val groundingUttsForFacts = if (status == SummaryItemStatus.WITHDRAWN) {
                (sourceUtts + withdrawnUtts).distinctBy { it.id }
            } else {
                effectiveSourceUtts
            }
            val rawSourceFacts = extractFactsFromUtterances(groundingUttsForFacts)
            val sourceFacts = if (status == SummaryItemStatus.ACTIVE && cleanSupersedesIds.isNotEmpty() &&
                rawSourceFacts.dates.isEmpty() && rawSourceFacts.weeks.isEmpty() && rawSourceFacts.clocks.isEmpty()
            ) {
                val supersededFacts = extractFactsFromUtterances(supersedesUtts)
                rawSourceFacts.copy(
                    clocks = supersededFacts.clocks,
                    weeks = supersededFacts.weeks,
                    dates = supersededFacts.dates
                )
            } else {
                rawSourceFacts
            }
            val summaryFacts = extractFactsFromSummaryText(factCheckText)
            val missingFacts = summaryFacts.isSubsetOf(sourceFacts)
            if (missingFacts.isNotEmpty()) {
                reject(
                    id,
                    section,
                    text,
                    REASON_HALLUCINATED_NEW_FACT,
                    "Summary contains ungrounded facts: ${missingFacts.joinToString(", ")}",
                    sourceIds
                )
                return null
            }

            // 6b. High-risk commercial/legal obligation guard
            val summaryObligations = detectObligationCategories(factCheckText)
            if (summaryObligations.isNotEmpty()) {
                val sourceObligations = groundingUttsForFacts
                    .flatMap { detectObligationCategories(combinedText(it)) }
                    .toSet()
                val inventedObligations = summaryObligations - sourceObligations
                if (inventedObligations.isNotEmpty()) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_HALLUCINATED_OBLIGATION,
                        "Summary asserts ungrounded high-risk obligation(s): ${inventedObligations.sorted().joinToString(", ")}",
                        sourceIds
                    )
                    return null
                }
            }

            // 6c. Negation & VAT scope alignment (run before action-concept swap so polarity flips report NEGATION_SCOPE_MISMATCH)
            if (status == SummaryItemStatus.ACTIVE && section != "openQuestions") {
                val summaryVat = detectVatState(factCheckText)
                val sourceVat = detectVatState(effectiveSourceUtts.joinToString("\n") { combinedText(it) })
                if (summaryVat == VatInclusionState.INCLUDED && sourceVat == VatInclusionState.EXCLUDED ||
                    summaryVat == VatInclusionState.EXCLUDED && sourceVat == VatInclusionState.INCLUDED
                ) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_NEGATION_SCOPE_MISMATCH,
                        "VAT inclusion mismatch: summary=$summaryVat vs source=$sourceVat",
                        sourceIds
                    )
                    return null
                }

                val summaryPredNegated = hasPredicateNegation(factCheckText)
                val summaryVatExcludedOnly = !summaryPredNegated && summaryVat == VatInclusionState.EXCLUDED
                val sourcePredNegatedCount = effectiveSourceUtts.count {
                    hasPredicateNegationForPolarity(combinedText(it))
                }
                val sourceHasAnyPredicateNeg = effectiveSourceUtts.any { hasPredicateNegation(combinedText(it)) }
                val sourceAllPredicateNeg = sourcePredNegatedCount == effectiveSourceUtts.size

                when (polarity) {
                    SummaryPolarity.AFFIRMATIVE -> {
                        if (summaryPredNegated) {
                            reject(
                                id,
                                section,
                                text,
                                REASON_NEGATION_SCOPE_MISMATCH,
                                "Summary text contains negation cue while polarity=AFFIRMATIVE",
                                sourceIds
                            )
                            return null
                        }
                        if (sourceAllPredicateNeg) {
                            reject(
                                id,
                                section,
                                text,
                                REASON_NEGATION_SCOPE_MISMATCH,
                                "All cited utterances are negated while summary claims polarity=AFFIRMATIVE",
                                sourceIds
                            )
                            return null
                        }
                    }
                    SummaryPolarity.NEGATED -> {
                        val summaryHasNegCue = summaryPredNegated || summaryVatExcludedOnly
                        if (!summaryHasNegCue) {
                            reject(
                                id,
                                section,
                                text,
                                REASON_NEGATION_SCOPE_MISMATCH,
                                "Summary claims polarity=NEGATED without expressing negation in text",
                                sourceIds
                            )
                            return null
                        }
                        if (summaryPredNegated && !sourceHasAnyPredicateNeg) {
                            reject(
                                id,
                                section,
                                text,
                                REASON_NEGATION_SCOPE_MISMATCH,
                                "Cited utterances contain no predicate negation cue while summary asserts negated predicate",
                                sourceIds
                            )
                            return null
                        }
                        if (summaryVatExcludedOnly && sourceVat != VatInclusionState.EXCLUDED && sourceVat != VatInclusionState.BOTH) {
                            reject(
                                id,
                                section,
                                text,
                                REASON_NEGATION_SCOPE_MISMATCH,
                                "Cited utterances do not exclude VAT while summary claims VAT-excluded negation",
                                sourceIds
                            )
                            return null
                        }
                    }
                    SummaryPolarity.UNDETERMINED -> {
                        if (certainty == SummaryCertainty.CONFIRMED) {
                            reject(
                                id,
                                section,
                                text,
                                REASON_NEGATION_SCOPE_MISMATCH,
                                "Confirmed active entry must specify AFFIRMATIVE or NEGATED polarity",
                                sourceIds
                            )
                            return null
                        }
                    }
                }
            }

            // 6d. Core action & deliverable/object taxonomy alignment
            if (status == SummaryItemStatus.ACTIVE && section != "openQuestions") {
                val summaryActions = detectActionConcepts(factCheckText)
                val effectiveActions = groundingUttsForFacts
                    .flatMap { detectActionConcepts(combinedText(it)) }
                    .toSet()
                val scheduleShiftOnlyActions = setOf("EXTEND_RENEW")
                val nonScheduleEffectiveActions = effectiveActions - scheduleShiftOnlyActions
                val sourceActions = if (
                    nonScheduleEffectiveActions.isEmpty() &&
                    cleanSupersedesIds.isNotEmpty() &&
                    effectiveSourceUtts.any { hasRevisionCue(combinedText(it)) }
                ) {
                    // When a revising utterance only adjusts schedule/parameters/date/location without introducing
                    // a new or conflicting action concept, allow inheriting unchanged action concepts
                    // from the superseded utterance(s).
                    effectiveActions + supersedesUtts.flatMap { detectActionConcepts(combinedText(it)) }.toSet()
                } else {
                    effectiveActions
                }
                val ungroundedActions = summaryActions - sourceActions

                val summaryObjects = detectDeliverableConcepts(factCheckText)
                val deliverableGroundingUtts = if (
                    cleanSupersedesIds.isNotEmpty() ||
                    effectiveSourceUtts.any { hasRevisionCue(combinedText(it)) }
                ) {
                    // When revising an existing topic/price/deadline, allow keeping the deliverable name
                    // established in cited superseded utterances or earlier session utterances referencing a revision.
                    (sourceUtts + inSessionUtterances.filter { u ->
                        effectiveSourceUtts.any { eff -> isStrictlyAfter(eff, u) }
                    }).distinctBy { it.id }
                } else {
                    groundingUttsForFacts
                }
                val sourceObjects = deliverableGroundingUtts
                    .flatMap { detectDeliverableConcepts(combinedText(it)) }
                    .toSet()
                val ungroundedObjects = summaryObjects - sourceObjects

                if (ungroundedActions.isNotEmpty() || ungroundedObjects.isNotEmpty()) {
                    val details = buildList {
                        if (ungroundedActions.isNotEmpty()) add("action=${ungroundedActions.sorted().joinToString(",")}")
                        if (ungroundedObjects.isNotEmpty()) add("object=${ungroundedObjects.sorted().joinToString(",")}")
                    }.joinToString("; ")
                    reject(
                        id,
                        section,
                        text,
                        REASON_UNGROUNDED_ACTION_OR_OBJECT,
                        "Summary introduces ungrounded action/deliverable concept(s): $details",
                        sourceIds
                    )
                    return null
                }

                // 6e. Explicit recipient & external-party grounding.
                // When superseding an earlier utterance without introducing a conflicting recipient,
                // allow inheriting unchanged explicit destination/recipient entities from superseded utterances
                // (never allowing a superseded owner/subject to be repurposed as a recipient).
                val inheritedSupersededRecipients = if (
                    cleanSupersedesIds.isNotEmpty() &&
                    extractExplicitRecipients(
                        effectiveSourceUtts.joinToString("\n") { combinedText(it) },
                        ownerForScan
                    ).isEmpty()
                ) {
                    extractExplicitRecipients(
                        supersedesUtts.joinToString("\n") { combinedText(it) },
                        ownerForScan
                    ).map { it.lowercase(Locale.ROOT) }.toSet()
                } else {
                    emptySet()
                }
                val ungroundedRecipients = findUngroundedRecipients(
                    summaryText = factCheckText,
                    effectiveSourceUtts = groundingUttsForFacts,
                    ownerForScan = ownerForScan,
                    inheritedSupersededRecipients = inheritedSupersededRecipients
                )
                val summaryExternalParties = detectExternalPartyCategories(factCheckText)
                val sourceExternalParties = groundingUttsForFacts
                    .flatMap { detectExternalPartyCategories(combinedText(it)) }
                    .toSet()
                val ungroundedExternal = summaryExternalParties - sourceExternalParties
                if (ungroundedRecipients.isNotEmpty() || ungroundedExternal.isNotEmpty()) {
                    val details = buildList {
                        if (ungroundedRecipients.isNotEmpty()) add("recipient=${ungroundedRecipients.joinToString(",")}")
                        if (ungroundedExternal.isNotEmpty()) add("externalParty=${ungroundedExternal.sorted().joinToString(",")}")
                    }.joinToString("; ")
                    reject(
                        id,
                        section,
                        text,
                        REASON_UNGROUNDED_RECIPIENT,
                        "Summary introduces ungrounded recipient or external party: $details",
                        sourceIds
                    )
                    return null
                }

                // 6f. Explicit destination/location grounding with handover inheritance.
                // If superseding an earlier utterance AND effectiveSourceUtts has NO explicit location,
                // inherit unchanged explicit locations from supersedesUtts. If effectiveSourceUtts specifies
                // any location, do NOT inherit superseded locations.
                val effectiveSourceCombined = effectiveSourceUtts.joinToString("\n") { combinedText(it) }
                val effectiveSourceLocations = extractExplicitLocations(effectiveSourceCombined, ownerForScan)
                val scopedRevClauseForLoc = extractActiveRevisionOrWithdrawalClauses(effectiveSourceCombined)
                val scopedRevClauseLocations = if (scopedRevClauseForLoc.isNotBlank()) {
                    extractExplicitLocations(scopedRevClauseForLoc, ownerForScan)
                } else {
                    emptyList()
                }
                val isScopedRevisionWithOtherClause = cleanSupersedesIds.isNotEmpty() &&
                    hasRevisionCue(effectiveSourceCombined) &&
                    scopedRevClauseForLoc.isNotBlank() &&
                    scopedRevClauseForLoc != effectiveSourceCombined
                val locGroundingUtts = if (isScopedRevisionWithOtherClause) {
                    val lines = scopedRevClauseForLoc.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
                    listOf(
                        UtteranceEntity(
                            id = groundingUttsForFacts.firstOrNull()?.id ?: "",
                            sessionId = groundingUttsForFacts.firstOrNull()?.sessionId.orEmpty(),
                            seqIndex = 0,
                            startMs = 0L,
                            endMs = 0L,
                            speakerClusterId = "",
                            danishRaw = lines.joinToString("\n"),
                            danishCorrected = lines.joinToString("\n"),
                            chineseTranslation = "",
                            refinedTranslation = ""
                        )
                    )
                } else {
                    groundingUttsForFacts
                }
                val inheritedSupersededLocations = if (
                    cleanSupersedesIds.isNotEmpty() &&
                    (effectiveSourceLocations.isEmpty() ||
                        (hasRevisionCue(effectiveSourceCombined) && scopedRevClauseLocations.isEmpty()))
                ) {
                    extractExplicitLocations(
                        supersedesUtts.joinToString("\n") { combinedText(it) },
                        ownerForScan
                    ).map { it.lowercase(Locale.ROOT) }.toSet()
                } else {
                    emptySet()
                }
                val ungroundedLocations = findUngroundedLocations(
                    summaryText = factCheckText,
                    effectiveSourceUtts = locGroundingUtts,
                    ownerForScan = ownerForScan,
                    inheritedSupersededLocations = inheritedSupersededLocations
                )
                if (ungroundedLocations.isNotEmpty()) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_HALLUCINATED_NEW_FACT,
                        "Summary introduces ungrounded destination/location: ${ungroundedLocations.joinToString(",")}",
                        sourceIds
                    )
                    return null
                }

                // 6g. Proposition / tuple binding across uncited session utterances:
                // Reject if the candidate item asserts a location/proper place belonging to an uncited
                // utterance in the same session and absent from the cited utterance(s).
                val foreignUncitedLocations = findForeignLocationsFromUncitedUtterances(
                    summaryText = factCheckText,
                    citedUtts = groundingUttsForFacts,
                    supersedesUtts = supersedesUtts,
                    inSessionUtterances = inSessionUtterances,
                    ownerForScan = ownerForScan,
                    inheritedSupersededLocations = inheritedSupersededLocations
                )
                if (foreignUncitedLocations.isNotEmpty()) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_HALLUCINATED_NEW_FACT,
                        "Summary asserts location/entity from uncited utterance(s): ${foreignUncitedLocations.joinToString(",")}",
                        sourceIds
                    )
                    return null
                }

                // 6h. Scoped single-task revision date binding:
                // Prevent cross-task inheritance of a revised date both:
                // (1) when a multi-clause revising utterance updates task A and affirms task B is unchanged, and
                // (2) when an active item (with or without supersedesUtteranceIds) cites a revising utterance
                //     that targets another task in the session and borrows its revised date.
                if (effectiveSourceUtts.isNotEmpty()) {
                    val leakedDates = findCrossTaskRevisionDateLeak(
                        summaryFacts = summaryFacts,
                        summaryText = factCheckText,
                        topic = topic,
                        ownerForScan = ownerForScan,
                        effectiveSourceUtts = effectiveSourceUtts,
                        supersedesUtts = supersedesUtts,
                        inSessionUtterances = inSessionUtterances
                    )
                    if (leakedDates.isNotEmpty()) {
                        reject(
                            id,
                            section,
                            text,
                            REASON_HALLUCINATED_NEW_FACT,
                            "Summary applies revised date from another task's clause: ${leakedDates.joinToString(",")}",
                            sourceIds
                        )
                        return null
                    }
                }

                // 6i. Clause-level tuple binding (owner/task/date <-> location/recipient/date):
                // Detect cross-clause attribute swaps within a single multi-clause utterance or across
                // multiple cited utterances while preserving valid clause reordering and complementary fragments.
                val tupleMismatch = findClauseTupleBindingMismatch(
                    summaryFacts = summaryFacts,
                    summaryText = factCheckText,
                    topic = topic,
                    ownerForScan = ownerForScan,
                    effectiveSourceUtts = effectiveSourceUtts,
                    isRevision = cleanSupersedesIds.isNotEmpty()
                )
                if (tupleMismatch != null) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_HALLUCINATED_NEW_FACT,
                        "Summary violates clause-level tuple binding: $tupleMismatch",
                        sourceIds
                    )
                    return null
                }
            }

            // 7. Certainty fidelity (CONFIRMED rejected when all effective cited utterances are tentative/proposal-only)
            if (certainty == SummaryCertainty.CONFIRMED && status == SummaryItemStatus.ACTIVE && section != "openQuestions") {
                val allTentativeOnly = effectiveSourceUtts.isNotEmpty() &&
                    effectiveSourceUtts.all { isTentativeOnly(combinedText(it)) }
                if (allTentativeOnly) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_CERTAINTY_OVERCLAIM,
                        "Cannot mark CONFIRMED when all cited utterances are tentative or proposal-only",
                        sourceIds
                    )
                    return null
                }
            }

            // 8. Withdrawn polarity & cue validation
            if (status == SummaryItemStatus.WITHDRAWN) {
                if (polarity == SummaryPolarity.UNDETERMINED) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_NEGATION_SCOPE_MISMATCH,
                        "Withdrawn entry must specify explicit polarity (NEGATED or AFFIRMATIVE)",
                        sourceIds
                    )
                    return null
                }
                if (withdrawnUtts.none { hasWithdrawalCue(combinedText(it)) }) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_INVALID_WITHDRAWAL,
                        "Withdrawn entry lacks grounded withdrawal utterance",
                        sourceIds
                    )
                    return null
                }
                // Scoped partial withdrawal check: reject when a withdrawn item matches only an explicitly
                // preserved/unchanged clause of the cited withdrawnBy utterance and not its withdrawal clause.
                val itemTokensForWd = extractSalientTokens(listOf(factCheckText, topic).joinToString(" "))
                for (wUtt in withdrawnUtts) {
                    val wdClauses = mutableListOf<String>()
                    val keepClauses = mutableListOf<String>()
                    for (line in combinedText(wUtt).split('\n').map { it.trim() }.filter { it.isNotEmpty() }) {
                        for (cl in splitContrastiveClauses(line)) {
                            val isWd = hasWithdrawalCue(cl)
                            val isKeep = unchangedAffirmationCueRegex.containsMatchIn(cl)
                            if (isWd) {
                                wdClauses += cl
                            } else if (isKeep) {
                                keepClauses += cl
                            }
                        }
                    }
                    if (wdClauses.isEmpty() || keepClauses.isEmpty()) continue
                    val wdTokens = extractSalientTokens(wdClauses.joinToString("\n"))
                    val keepTokens = extractSalientTokens(keepClauses.joinToString("\n"))
                    val wdDistinct = wdTokens - keepTokens
                    val keepDistinct = keepTokens - wdTokens
                    if (itemTokensForWd.any { it in keepDistinct } && itemTokensForWd.none { it in wdDistinct }) {
                        reject(
                            id,
                            section,
                            text,
                            REASON_INVALID_WITHDRAWAL,
                            "Withdrawn entry falls outside scoped withdrawal clause (explicitly preserved in ${wUtt.id})",
                            sourceIds
                        )
                        return null
                    }
                }
            }

            // 9. Cited-set & whole-session withdrawal/negation/revision scan
            if (status == SummaryItemStatus.ACTIVE && (section == "conclusions" || section == "actionItems")) {
                val latestEffective = effectiveSourceUtts
                    .maxWithOrNull(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs })!!
                if (effectiveSourceUtts.size >= 2 &&
                    effectiveSourceUtts.any { hasUnpivotedWithdrawalCue(combinedText(it)) }
                ) {
                    val latestWithdrawal = effectiveSourceUtts
                        .filter { hasUnpivotedWithdrawalCue(combinedText(it)) }
                        .maxWithOrNull(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs })!!
                    val reinstatedAfterWithdrawal = isStrictlyAfter(latestEffective, latestWithdrawal) &&
                        !hasUnpivotedWithdrawalCue(combinedText(latestEffective)) &&
                        !hasPredicateNegationForPolarity(combinedText(latestEffective)) &&
                        !isTentativeOnly(combinedText(latestEffective)) &&
                        hasReinstateOrFreshCommitment(combinedText(latestEffective))
                    if (!reinstatedAfterWithdrawal) {
                        reject(
                            id,
                            section,
                            text,
                            REASON_WITHDRAWN_BY_LATER_UTTERANCE,
                            "Active item cites utterance containing withdrawal or cancellation cue without affirmative handover",
                            sourceIds
                        )
                        return null
                    }
                }
                if (polarity == SummaryPolarity.AFFIRMATIVE &&
                    effectiveSourceUtts.size >= 2 &&
                    hasPredicateNegationForPolarity(combinedText(latestEffective))
                ) {
                    reject(
                        id,
                        section,
                        text,
                        REASON_NEGATION_SCOPE_MISMATCH,
                        "Latest cited utterance ${latestEffective.id} negates earlier commitment while polarity=AFFIRMATIVE",
                        sourceIds
                    )
                    return null
                }
                val excludedIds = (effectiveSourceUtts.map { it.id } + cleanSupersedesIds).toSet()
                val laterUtts = inSessionUtterances.filter { u ->
                    u.id !in excludedIds && isStrictlyAfter(u, latestEffective)
                }
                val itemSalientTokens = extractSalientTokens(listOf(factCheckText, topic).joinToString(" "))
                for (later in laterUtts) {
                    val laterText = combinedText(later)
                    val isWithdrawLater = hasWithdrawalCue(laterText)
                    val isReviseLater = hasRevisionCue(laterText)
                    if (!isWithdrawLater && !isReviseLater) continue
                    val scopedLaterText = extractActiveRevisionOrWithdrawalClauses(laterText)
                    if (scopedLaterText.isBlank()) continue
                    val scopedWithdraw = hasWithdrawalCue(scopedLaterText)
                    val scopedRevise = hasRevisionCue(scopedLaterText)
                    if (!scopedWithdraw && !scopedRevise) continue
                    val laterFacts = extractFactsFromText(scopedLaterText, isSource = true)
                    val connects = connectsToActiveItem(
                        itemFacts = summaryFacts,
                        itemSalientTokens = itemSalientTokens,
                        itemTopic = topic,
                        itemOwner = ownerForScan,
                        laterText = scopedLaterText,
                        laterFacts = laterFacts,
                        itemRawText = listOf(factCheckText, topic).joinToString(" ")
                    )
                    if (!connects) continue
                    // If the later utterance explicitly splits into active (revise/withdraw) clauses and
                    // preserved/unchanged clauses, skip when the item matches only the preserved clause(s)
                    // (e.g. "Scrap North Meadow reset, keep Orchard Ridge" must not flag Orchard Ridge).
                    val laterUnchClauses = mutableListOf<String>()
                    val laterActClauses = mutableListOf<String>()
                    for (line in laterText.split('\n').map { it.trim() }.filter { it.isNotEmpty() }) {
                        for (cl in splitContrastiveClauses(line)) {
                            if (hasRevisionCue(cl) || hasWithdrawalCue(cl)) {
                                laterActClauses += cl
                            } else if (unchangedAffirmationCueRegex.containsMatchIn(cl)) {
                                laterUnchClauses += cl
                            }
                        }
                    }
                    if (laterActClauses.isNotEmpty() && laterUnchClauses.isNotEmpty()) {
                        val actJoined = laterActClauses.joinToString("\n")
                        val unchJoined = laterUnchClauses.joinToString("\n")
                        val itemLocs = extractExplicitLocations(factCheckText, ownerForScan)
                        val preservedByLocation = itemLocs.isNotEmpty() && itemLocs.any { loc ->
                            matchesOwnerInText(unchJoined, loc) && !matchesOwnerInText(actJoined, loc)
                        }
                        if (preservedByLocation) {
                            continue
                        }
                        val ownerToks = if (!ownerForScan.isNullOrBlank()) extractSalientTokens(ownerForScan) else emptySet()
                        val actToks = extractSalientTokens(actJoined) - ownerToks
                        val unchToks = extractSalientTokens(unchJoined) - ownerToks
                        val actDistinct = actToks - unchToks
                        val unchDistinct = unchToks - actToks
                        val itemToksNoOwner = itemSalientTokens - ownerToks
                        if (itemToksNoOwner.any { it in unchDistinct } && itemToksNoOwner.none { it in actDistinct }) {
                            continue
                        }
                        // Also handle ellipsis where the preserved clause omits the shared head noun
                        // (e.g. "把东楼空调主机改到6月9日，西楼还是6月4日") so the unchanged clause's
                        // own distinctive qualifier(s) are all present in this item and absent from actJoined.
                        val unchCoreDistinct = extractSalientTokens(
                            unchangedAffirmationCueRegex.replace(unchJoined, " ")
                        ) - ownerToks - actToks
                        if (unchCoreDistinct.isNotEmpty() &&
                            unchCoreDistinct.all { it in itemToksNoOwner } &&
                            unchCoreDistinct.none { it in actToks }
                        ) {
                            continue
                        }
                    }
                    if (scopedWithdraw) {
                        reject(
                            id,
                            section,
                            text,
                            REASON_WITHDRAWN_BY_LATER_UTTERANCE,
                            "Active item may be withdrawn by later in-session utterance ${later.id}",
                            sourceIds
                        )
                        return null
                    } else {
                        reject(
                            id,
                            section,
                            text,
                            REASON_SUPERSEDED_BY_LATER_UTTERANCE,
                            "Active item appears superseded or revised by later in-session utterance ${later.id}",
                            sourceIds
                        )
                        return null
                    }
                }
            }

            return effectiveSourceUtts
        }

        // Verify conclusions
        for (entry in candidate.conclusions) {
            counters.totalCandidates++
            val effectiveUtts = checkCommonEntry(
                id = entry.id,
                section = "conclusions",
                text = entry.text,
                factCheckText = entry.text,
                topic = entry.topic,
                ownerForScan = null,
                polarity = entry.polarity,
                certainty = entry.certainty,
                status = entry.status,
                sourceIds = entry.sourceUtteranceIds,
                supersedesIds = entry.supersedesUtteranceIds,
                withdrawnByIds = entry.withdrawnByUtteranceIds
            ) ?: continue

            val key = AcceptedKey(
                section = "conclusions",
                normText = normalizeForDedup(entry.text),
                normOwner = "",
                temporalKey = temporalKeyOf(extractFactsFromSummaryText(entry.text)),
                effectiveIds = effectiveUtts.map { it.id }.toSet()
            )
            if (isNearDuplicate(key)) {
                reject(
                    entry.id,
                    "conclusions",
                    entry.text,
                    REASON_DUPLICATE_ITEM,
                    "Duplicate or near-duplicate active conclusion",
                    entry.sourceUtteranceIds
                )
                continue
            }
            acceptedKeys += key

            acceptedConclusions += SummaryEntry(
                id = entry.id,
                text = entry.text.trim(),
                polarity = entry.polarity,
                certainty = entry.certainty,
                status = entry.status,
                sourceUtteranceIds = entry.sourceUtteranceIds,
                supersedesUtteranceIds = entry.supersedesUtteranceIds,
                withdrawnByUtteranceIds = emptyList(),
                topic = entry.topic.trim(),
                note = entry.note.trim()
            )
            counters.accepted++
        }

        // Verify action items (adds strict text-vs-field consistency + owner grounding + passive/negation check)
        for (item in candidate.actionItems) {
            counters.totalCandidates++
            val normalizedOwner = item.owner.trim().ifEmpty { UNASSIGNED_OWNER }
            val factCheckText = listOf(item.text, item.dueText).filter { it.isNotBlank() }.joinToString(" ")
            val effectiveUtts = checkCommonEntry(
                id = item.id,
                section = "actionItems",
                text = item.text,
                factCheckText = factCheckText,
                topic = "",
                ownerForScan = normalizedOwner.takeIf { it != UNASSIGNED_OWNER },
                polarity = item.polarity,
                certainty = item.certainty,
                status = item.status,
                sourceIds = item.sourceUtteranceIds,
                supersedesIds = item.supersedesUtteranceIds,
                withdrawnByIds = item.withdrawnByUtteranceIds
            ) ?: continue

            // Text vs dueText contradiction check
            if (item.dueText.isNotBlank()) {
                val textFacts = extractFactsFromSummaryText(item.text)
                val dueFacts = extractFactsFromSummaryText(item.dueText)
                val weekMismatch = dueFacts.weeks.isNotEmpty() && textFacts.weeks.isNotEmpty() && dueFacts.weeks != textFacts.weeks
                val dateMismatch = dueFacts.dates.isNotEmpty() && textFacts.dates.isNotEmpty() && dueFacts.dates != textFacts.dates
                val clockMismatch = dueFacts.clocks.isNotEmpty() && textFacts.clocks.isNotEmpty() && dueFacts.clocks != textFacts.clocks
                if (weekMismatch || dateMismatch || clockMismatch) {
                    reject(
                        item.id,
                        "actionItems",
                        item.text,
                        REASON_TEXT_FIELD_CONTRADICTION,
                        "dueText='${item.dueText}' contradicts temporal facts in action text='${item.text}'",
                        item.sourceUtteranceIds
                    )
                    continue
                }
            }

            // Text vs owner contradiction check
            if (normalizedOwner != UNASSIGNED_OWNER) {
                val explicitAssignees = extractExplicitAssignees(item.text, speakers)
                val differentAssignee = explicitAssignees.firstOrNull { !matchesOwnerName(it, normalizedOwner) }
                if (differentAssignee != null && !matchesOwnerInText(item.text, normalizedOwner)) {
                    reject(
                        item.id,
                        "actionItems",
                        item.text,
                        REASON_TEXT_FIELD_CONTRADICTION,
                        "owner='$normalizedOwner' contradicts explicit assignee '$differentAssignee' in action text",
                        item.sourceUtteranceIds
                    )
                    continue
                }
            }

            // Strict owner grounding (non-superseded, same session, not negated, not passive mention)
            val cleanSupersedesSet = item.supersedesUtteranceIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            if (normalizedOwner != UNASSIGNED_OWNER) {
                val cleanOwnerIds = item.ownerGroundedIn.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                if (item.ownerGroundedIn.isEmpty() || cleanOwnerIds.size != item.ownerGroundedIn.size || item.ownerGroundedIn.any { it.isBlank() }) {
                    reject(
                        item.id,
                        "actionItems",
                        item.text,
                        REASON_UNGROUNDED_OWNER,
                        "Assigned owner '$normalizedOwner' requires non-empty valid ownerGroundedIn utterance IDs",
                        item.sourceUtteranceIds
                    )
                    continue
                }
                val missingOwnerUtts = cleanOwnerIds.filter { it !in uttById }
                if (missingOwnerUtts.isNotEmpty()) {
                    reject(
                        item.id,
                        "actionItems",
                        item.text,
                        REASON_UNGROUNDED_OWNER,
                        "ownerGroundedIn IDs not found in session: $missingOwnerUtts",
                        item.sourceUtteranceIds
                    )
                    continue
                }
                val ownerUtts = cleanOwnerIds.mapNotNull { uttById[it] }
                if (!checkCrossSession(item.id, "actionItems", item.text, ownerUtts, "ownerGroundedIn", item.sourceUtteranceIds)) {
                    continue
                }
                val supersededOwnerIds = cleanOwnerIds.filter { it in cleanSupersedesSet }
                if (supersededOwnerIds.isNotEmpty()) {
                    val ownerPreservedByRevision = isOwnerPreservedAcrossRevision(
                        owner = normalizedOwner,
                        effectiveSourceUtts = effectiveUtts,
                        speakers = speakers
                    )
                    if (!ownerPreservedByRevision) {
                        reject(
                            item.id,
                            "actionItems",
                            item.text,
                            REASON_UNGROUNDED_OWNER,
                            "ownerGroundedIn references superseded utterance(s): $supersededOwnerIds",
                            item.sourceUtteranceIds
                        )
                        continue
                    }
                }
                val ownerGrounded = ownerUtts.any { u ->
                    val speakerName = speakerByCluster[u.speakerClusterId]?.displayName.orEmpty()
                    val fallbackSpeaker = "说话人 ${u.speakerClusterId}"
                    isOwnerActivelyGroundedInUtterance(u, speakerName, fallbackSpeaker, normalizedOwner, speakers)
                }
                if (!ownerGrounded) {
                    reject(
                        item.id,
                        "actionItems",
                        item.text,
                        REASON_UNGROUNDED_OWNER,
                        "Owner '$normalizedOwner' is not actively assigned (missing, negated, or passive mention only) in ownerGroundedIn=$cleanOwnerIds",
                        item.sourceUtteranceIds
                    )
                    continue
                }
            }

            val key = AcceptedKey(
                section = "actionItems",
                normText = normalizeForDedup(item.text),
                normOwner = if (normalizedOwner == UNASSIGNED_OWNER) "" else normalizedOwner.lowercase(Locale.ROOT),
                temporalKey = temporalKeyOf(extractFactsFromSummaryText(factCheckText)),
                effectiveIds = effectiveUtts.map { it.id }.toSet()
            )
            if (isNearDuplicate(key)) {
                reject(
                    item.id,
                    "actionItems",
                    item.text,
                    REASON_DUPLICATE_ITEM,
                    "Duplicate or near-duplicate active action item",
                    item.sourceUtteranceIds
                )
                continue
            }
            acceptedKeys += key

            acceptedActions += ActionItemEntry(
                id = item.id,
                text = item.text.trim(),
                owner = normalizedOwner,
                ownerGroundedIn = if (normalizedOwner == UNASSIGNED_OWNER) emptyList() else item.ownerGroundedIn,
                dueText = item.dueText.trim(),
                polarity = item.polarity,
                certainty = item.certainty,
                status = item.status,
                sourceUtteranceIds = item.sourceUtteranceIds,
                supersedesUtteranceIds = item.supersedesUtteranceIds,
                withdrawnByUtteranceIds = emptyList()
            )
            counters.accepted++
        }

        // Verify withdrawn items
        for (entry in candidate.withdrawnItems) {
            counters.totalCandidates++
            checkCommonEntry(
                id = entry.id,
                section = "withdrawnItems",
                text = entry.text,
                factCheckText = entry.text,
                topic = entry.topic,
                ownerForScan = null,
                polarity = entry.polarity,
                certainty = entry.certainty,
                status = entry.status,
                sourceIds = entry.sourceUtteranceIds,
                supersedesIds = entry.supersedesUtteranceIds,
                withdrawnByIds = entry.withdrawnByUtteranceIds
            ) ?: continue

            val key = AcceptedKey(
                section = "withdrawnItems",
                normText = normalizeForDedup(entry.text),
                normOwner = "",
                temporalKey = temporalKeyOf(extractFactsFromSummaryText(entry.text)),
                effectiveIds = entry.withdrawnByUtteranceIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            )
            if (isNearDuplicate(key)) {
                reject(
                    entry.id,
                    "withdrawnItems",
                    entry.text,
                    REASON_DUPLICATE_ITEM,
                    "Duplicate or near-duplicate withdrawn item",
                    entry.sourceUtteranceIds
                )
                continue
            }
            acceptedKeys += key

            acceptedWithdrawn += SummaryEntry(
                id = entry.id,
                text = entry.text.trim(),
                polarity = entry.polarity,
                certainty = entry.certainty,
                status = SummaryItemStatus.WITHDRAWN,
                sourceUtteranceIds = entry.sourceUtteranceIds,
                supersedesUtteranceIds = entry.supersedesUtteranceIds,
                withdrawnByUtteranceIds = entry.withdrawnByUtteranceIds,
                topic = entry.topic.trim(),
                note = entry.note.trim()
            )
            counters.accepted++
        }

        // Verify open questions
        for (entry in candidate.openQuestions) {
            counters.totalCandidates++
            val effectiveUtts = checkCommonEntry(
                id = entry.id,
                section = "openQuestions",
                text = entry.text,
                factCheckText = entry.text,
                topic = entry.topic,
                ownerForScan = null,
                polarity = entry.polarity,
                certainty = entry.certainty,
                status = entry.status,
                sourceIds = entry.sourceUtteranceIds,
                supersedesIds = entry.supersedesUtteranceIds,
                withdrawnByIds = entry.withdrawnByUtteranceIds
            ) ?: continue

            val key = AcceptedKey(
                section = "openQuestions",
                normText = normalizeForDedup(entry.text),
                normOwner = "",
                temporalKey = temporalKeyOf(extractFactsFromSummaryText(entry.text)),
                effectiveIds = effectiveUtts.map { it.id }.toSet()
            )
            if (isNearDuplicate(key)) {
                reject(
                    entry.id,
                    "openQuestions",
                    entry.text,
                    REASON_DUPLICATE_ITEM,
                    "Duplicate or near-duplicate open question",
                    entry.sourceUtteranceIds
                )
                continue
            }
            acceptedKeys += key

            acceptedQuestions += SummaryEntry(
                id = entry.id,
                text = entry.text.trim(),
                polarity = entry.polarity,
                certainty = entry.certainty,
                status = entry.status,
                sourceUtteranceIds = entry.sourceUtteranceIds,
                supersedesUtteranceIds = entry.supersedesUtteranceIds,
                withdrawnByUtteranceIds = emptyList(),
                topic = entry.topic.trim(),
                note = entry.note.trim()
            )
            counters.accepted++
        }

        // 9b. Cross-section contradiction guard:
        // The same task/claim must not appear in BOTH active (conclusions/actionItems) and withdrawnItems.
        // Explicitly preserves:
        //  (a) a task withdrawn earlier and explicitly restarted/reinstated by a later utterance;
        //  (b) two distinct tasks with the same owner or similar wording but different object/location (withdraw one, keep one).
        if (acceptedWithdrawn.isNotEmpty() && (acceptedActions.isNotEmpty() || acceptedConclusions.isNotEmpty())) {
            fun findContradictionDetail(
                activeId: String,
                activeSection: String,
                activeText: String,
                activeOwner: String?,
                activeSourceIds: List<String>,
                activeSupersedesIds: List<String>
            ): String? {
                val activeEffectiveUtts = activeSourceIds
                    .filter { it !in activeSupersedesIds }
                    .mapNotNull { uttById[it] }
                val latestActiveUtt = activeEffectiveUtts
                    .maxWithOrNull(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs })
                val activeNorm = normalizeForDedup(activeText)
                val activeOwnerTokens = if (!activeOwner.isNullOrBlank() && activeOwner != UNASSIGNED_OWNER) {
                    extractSalientTokens(activeOwner)
                } else {
                    emptySet()
                }
                val activeSalient = extractSalientTokens(activeText) - activeOwnerTokens
                val activeLocs = extractExplicitLocations(activeText, activeOwner).map { it.lowercase(Locale.ROOT) }.toSet()
                val activeObjects = detectDeliverableConcepts(activeText)

                for (w in acceptedWithdrawn) {
                    val wUtts = w.withdrawnByUtteranceIds.mapNotNull { uttById[it] }
                    val latestWithdrawalUtt = wUtts
                        .maxWithOrNull(compareBy<UtteranceEntity> { it.seqIndex }.thenBy { it.startMs })
                    // Positive case (a): explicitly reinstated/restarted by a later utterance after withdrawal
                    if (latestActiveUtt != null && latestWithdrawalUtt != null &&
                        isStrictlyAfter(latestActiveUtt, latestWithdrawalUtt) &&
                        !hasUnpivotedWithdrawalCue(combinedText(latestActiveUtt)) &&
                        !hasPredicateNegationForPolarity(combinedText(latestActiveUtt)) &&
                        hasReinstateOrFreshCommitment(combinedText(latestActiveUtt))
                    ) {
                        continue
                    }
                    if (w.withdrawnByUtteranceIds.any { it in activeSupersedesIds }) {
                        continue
                    }

                    val wNorm = normalizeForDedup(w.text)
                    if (activeNorm.isNotEmpty() && activeNorm == wNorm) {
                        return "Active $activeSection item '$activeId' duplicates withdrawn item '${w.id}'"
                    }

                    val sourceOverlap = activeSourceIds.any { it in w.sourceUtteranceIds }
                    if (!sourceOverlap) continue

                    val wLocs = extractExplicitLocations(listOf(w.text, w.topic).joinToString(" "), activeOwner)
                        .map { it.lowercase(Locale.ROOT) }.toSet()
                    // Positive case (b1): different explicit locations -> distinct tasks (withdraw one, keep one)
                    if (activeLocs.isNotEmpty() && wLocs.isNotEmpty() && activeLocs.none { al ->
                            wLocs.any { wl -> al.equals(wl, ignoreCase = true) || al.contains(wl, true) || wl.contains(al, true) }
                        }
                    ) {
                        continue
                    }

                    val wObjects = detectDeliverableConcepts(listOf(w.text, w.topic).joinToString(" "))
                    // Positive case (b2): different explicit deliverable objects -> distinct tasks
                    if (activeObjects.isNotEmpty() && wObjects.isNotEmpty() && activeObjects.none { it in wObjects }) {
                        continue
                    }

                    val wSalient = extractSalientTokens(listOf(w.text, w.topic).joinToString(" ")) - activeOwnerTokens
                    val shared = activeSalient.intersect(wSalient)
                    val topicTokens = if (w.topic.isNotBlank()) extractSalientTokens(w.topic) - activeOwnerTokens else emptySet()
                    val topicHit = topicTokens.isNotEmpty() && topicTokens.count { it in activeSalient } >= (topicTokens.size + 1) / 2
                    val minSize = minOf(activeSalient.size, wSalient.size)
                    val highOverlap = minSize > 0 && shared.size >= 2 && shared.size.toDouble() / minSize.toDouble() >= 0.5
                    if (topicHit || highOverlap) {
                        return "Active $activeSection item '$activeId' contradicts withdrawn item '${w.id}' (same task)"
                    }
                }
                return null
            }

            val contradictedActionIds = mutableSetOf<String>()
            val remainingActions = mutableListOf<ActionItemEntry>()
            for (a in acceptedActions) {
                val detail = findContradictionDetail(
                    activeId = a.id,
                    activeSection = "actionItems",
                    activeText = a.text,
                    activeOwner = a.owner,
                    activeSourceIds = a.sourceUtteranceIds,
                    activeSupersedesIds = a.supersedesUtteranceIds
                )
                if (detail != null) {
                    contradictedActionIds += a.id
                    reject(
                        id = a.id,
                        section = "actionItems",
                        text = a.text,
                        reasonCode = REASON_WITHDRAWN_IN_ACTIVE_SECTION,
                        detail = detail,
                        rawSourceIds = a.sourceUtteranceIds
                    )
                } else {
                    remainingActions += a
                }
            }
            if (contradictedActionIds.isNotEmpty()) {
                acceptedActions.clear()
                acceptedActions.addAll(remainingActions)
                counters.accepted -= contradictedActionIds.size
            }

            val contradictedConclusionIds = mutableSetOf<String>()
            val remainingConclusions = mutableListOf<SummaryEntry>()
            for (c in acceptedConclusions) {
                val detail = findContradictionDetail(
                    activeId = c.id,
                    activeSection = "conclusions",
                    activeText = c.text,
                    activeOwner = null,
                    activeSourceIds = c.sourceUtteranceIds,
                    activeSupersedesIds = c.supersedesUtteranceIds
                )
                if (detail != null) {
                    contradictedConclusionIds += c.id
                    reject(
                        id = c.id,
                        section = "conclusions",
                        text = c.text,
                        reasonCode = REASON_WITHDRAWN_IN_ACTIVE_SECTION,
                        detail = detail,
                        rawSourceIds = c.sourceUtteranceIds
                    )
                } else {
                    remainingConclusions += c
                }
            }
            if (contradictedConclusionIds.isNotEmpty()) {
                acceptedConclusions.clear()
                acceptedConclusions.addAll(remainingConclusions)
                counters.accepted -= contradictedConclusionIds.size
            }
        }

        // 10. Empty output guard when session contains clear commitments/decisions
        var noCommitmentsDetected = false
        val totalAccepted = acceptedConclusions.size + acceptedActions.size + acceptedWithdrawn.size + acceptedQuestions.size
        if (totalAccepted == 0 && rejected.isEmpty()) {
            if (sessionHasClearCommitments(inSessionUtterances)) {
                reject(
                    id = "empty_summary_guard",
                    section = "document",
                    text = "",
                    reasonCode = REASON_EMPTY_SUMMARY_WITH_COMMITMENTS,
                    detail = "Summary is completely empty despite explicit commitments, assignments, or decisions in the session",
                    rawSourceIds = emptyList()
                )
            } else {
                noCommitmentsDetected = true
            }
        }

        // 11. Completeness coverage audit (strictly separated from hallucinations!)
        val omittedCommitmentIds = if (totalAccepted > 0) {
            findOmittedCommitmentUtteranceIds(
                inSessionUtterances = inSessionUtterances,
                acceptedConclusions = acceptedConclusions,
                acceptedActions = acceptedActions,
                acceptedWithdrawn = acceptedWithdrawn,
                acceptedQuestions = acceptedQuestions
            )
        } else {
            emptyList()
        }
        if (omittedCommitmentIds.isNotEmpty()) {
            rejected += RejectedSummaryEntry(
                id = "coverage_gap",
                section = "coverage",
                text = "",
                reasonCode = REASON_MISSING_COMMITMENT_COVERAGE,
                detail = "Explicit un-superseded commitment utterance(s) omitted from summary: ${omittedCommitmentIds.joinToString(", ")}",
                rawSourceUtteranceIds = omittedCommitmentIds
            )
        }

        val passedStrictGate = rejected.isEmpty() &&
            omittedCommitmentIds.isEmpty() &&
            counters.ungroundedRejected == 0 &&
            counters.hallucinatedNewFact == 0 &&
            counters.ungroundedOwner == 0 &&
            counters.negationScopeMismatch == 0 &&
            counters.certaintyOverclaim == 0 &&
            counters.withdrawalViolation == 0 &&
            counters.invalidSupersedes == 0 &&
            counters.openQuestionLeak == 0

        val report = SummaryGroundingAuditReport(
            totalCandidateCount = counters.totalCandidates,
            acceptedCount = counters.accepted,
            rejectedCount = rejected.size,
            ungroundedRejectedCount = counters.ungroundedRejected,
            hallucinatedNewFactCount = counters.hallucinatedNewFact,
            ungroundedOwnerCount = counters.ungroundedOwner,
            negationScopeMismatchCount = counters.negationScopeMismatch,
            certaintyOverclaimCount = counters.certaintyOverclaim,
            withdrawalViolationCount = counters.withdrawalViolation,
            invalidSupersedesCount = counters.invalidSupersedes,
            openQuestionLeakCount = counters.openQuestionLeak,
            passedStrictGate = passedStrictGate,
            noCommitmentsDetected = noCommitmentsDetected,
            omittedCommitmentUtteranceIds = omittedCommitmentIds,
            missingCommitmentCoverageCount = omittedCommitmentIds.size
        )

        return GroundingVerificationResult(
            conclusions = acceptedConclusions,
            actionItems = acceptedActions,
            withdrawnItems = acceptedWithdrawn,
            openQuestions = acceptedQuestions,
            rejectedItems = rejected,
            auditReport = report
        )
    }

    private fun resolveExpectedSessionId(
        utterances: List<UtteranceEntity>,
        explicit: String?
    ): String? {
        if (!explicit.isNullOrBlank()) return explicit
        if (utterances.isEmpty()) return null
        val grouped = utterances.groupBy { it.sessionId }
        if (grouped.size == 1) return grouped.keys.first()
        return grouped.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, List<UtteranceEntity>>> { it.value.size }
                    .thenBy { entry -> entry.value.minOf { it.seqIndex } }
                    .thenBy { entry -> entry.value.minOf { it.startMs } }
                    .thenBy { it.key }
            )
            .first()
            .key
    }

    private fun isStrictlyAfter(candidate: UtteranceEntity, anchor: UtteranceEntity): Boolean =
        candidate.seqIndex > anchor.seqIndex ||
            (candidate.seqIndex == anchor.seqIndex && candidate.startMs > anchor.startMs)

    private fun normalizeForDedup(text: String): String =
        text.lowercase(Locale.ROOT).replace(dedupStripRegex, "")

    private fun temporalKeyOf(facts: FactSet): String = buildString {
        if (facts.weeks.isNotEmpty()) append("W:").append(facts.weeks.sorted().joinToString(",")).append('|')
        if (facts.dates.isNotEmpty()) append("D:").append(facts.dates.sortedWith(compareBy({ it.month }, { it.day })).joinToString(",") { "${it.month}/${it.day}" }).append('|')
        if (facts.clocks.isNotEmpty()) append("C:").append(facts.clocks.sortedWith(compareBy({ it.hour }, { it.minute })).joinToString(",") { "${it.hour}:${it.minute}" })
    }

    private fun detectObligationCategories(text: String): Set<String> {
        val found = mutableSetOf<String>()
        for ((category, regex) in highRiskObligationRegexes) {
            if (regex.containsMatchIn(text)) found += category
        }
        return found
    }

    private fun detectActionConcepts(text: String): Set<String> {
        val found = mutableSetOf<String>()
        for ((concept, regex) in actionConceptRegexes) {
            if (regex.containsMatchIn(text)) found += concept
        }
        return found
    }

    private fun detectDeliverableConcepts(text: String): Set<String> {
        val found = mutableSetOf<String>()
        for ((concept, regex) in deliverableConceptRegexes) {
            if (regex.containsMatchIn(text)) found += concept
        }
        return found
    }

    private fun detectExternalPartyCategories(text: String): Set<String> {
        val found = mutableSetOf<String>()
        for ((category, regex) in externalPartyRegexes) {
            if (regex.containsMatchIn(text)) found += category
        }
        return found
    }

    private fun extractExplicitRecipients(
        text: String,
        ownerForScan: String?
    ): List<String> {
        val candidates = mutableListOf<String>()
        for (regex in explicitRecipientRegexes) {
            for (m in regex.findAll(text)) {
                val raw = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.trim() ?: continue
                val lower = raw.lowercase(Locale.ROOT)
                if (raw.length < 2 || lower in genericAssigneeWords) continue
                if (lower in ignoredRecipientTokens) continue
                if (!ownerForScan.isNullOrBlank() && matchesOwnerName(raw, ownerForScan)) continue
                candidates += raw
            }
        }
        return candidates.distinctBy { it.lowercase(Locale.ROOT) }
    }

    private fun findUngroundedRecipients(
        summaryText: String,
        effectiveSourceUtts: List<UtteranceEntity>,
        ownerForScan: String?,
        inheritedSupersededRecipients: Set<String> = emptySet()
    ): List<String> {
        val sourceCombined = effectiveSourceUtts.joinToString("\n") { combinedText(it) }
        return extractExplicitRecipients(summaryText, ownerForScan)
            .filter { recipient ->
                !matchesOwnerInText(sourceCombined, recipient) &&
                    recipient.lowercase(Locale.ROOT) !in inheritedSupersededRecipients
            }
    }

    private fun extractExplicitLocations(
        text: String,
        ownerForScan: String?
    ): List<String> {
        val candidates = mutableListOf<String>()
        for (regex in explicitLocationRegexes) {
            for (m in regex.findAll(text)) {
                val raw = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.trim() ?: continue
                val stem = normalizeLocationStem(raw) ?: continue
                if (!ownerForScan.isNullOrBlank() && matchesOwnerName(stem, ownerForScan)) continue
                candidates += stem
            }
        }
        return candidates.distinctBy { it.lowercase(Locale.ROOT) }
    }

    private fun normalizeLocationStem(raw: String): String? {
        var s = raw.trim()
        if (s.isEmpty()) return null
        // Strip leading Chinese prepositions/particles that regex might capture
        s = s.replace(leadingZhLocationParticleRegex, "").trim()
        // Strip trailing generic facility suffixes to compare core place stem
        var prev: String
        do {
            prev = s
            s = s.replace(trailingFacilitySuffixRegex, "").trim()
        } while (s != prev && s.isNotEmpty())
        val lower = s.lowercase(Locale.ROOT)
        if (s.length < 2) return null
        if (lower in ignoredLocationTokens) return null
        if (lower in genericAssigneeWords) return null
        if (pureNumberOrTemporalLocationRegex.matches(s)) return null
        return s
    }

    private fun findUngroundedLocations(
        summaryText: String,
        effectiveSourceUtts: List<UtteranceEntity>,
        ownerForScan: String?,
        inheritedSupersededLocations: Set<String> = emptySet()
    ): List<String> {
        val sourceCombined = effectiveSourceUtts.joinToString("\n") { combinedText(it) }
        return extractExplicitLocations(summaryText, ownerForScan)
            .filter { loc ->
                !matchesOwnerInText(sourceCombined, loc) &&
                    loc.lowercase(Locale.ROOT) !in inheritedSupersededLocations
            }
    }

    private fun findForeignLocationsFromUncitedUtterances(
        summaryText: String,
        citedUtts: List<UtteranceEntity>,
        supersedesUtts: List<UtteranceEntity>,
        inSessionUtterances: List<UtteranceEntity>,
        ownerForScan: String?,
        inheritedSupersededLocations: Set<String>
    ): List<String> {
        val excludedIds = (citedUtts.map { it.id } + supersedesUtts.map { it.id }).toSet()
        val uncitedUtts = inSessionUtterances.filter { it.id !in excludedIds }
        if (uncitedUtts.isEmpty()) return emptyList()
        val citedCombined = (citedUtts + supersedesUtts).joinToString("\n") { combinedText(it) }
        val foreign = mutableListOf<String>()
        for (u in uncitedUtts) {
            val uncitedLocs = extractExplicitLocations(combinedText(u), ownerForScan)
            for (loc in uncitedLocs) {
                if (loc.lowercase(Locale.ROOT) in inheritedSupersededLocations) continue
                if (matchesOwnerInText(citedCombined, loc)) continue
                if (matchesOwnerInText(summaryText, loc)) {
                    foreign += "${loc}@${u.id}"
                }
            }
        }
        return foreign.distinct()
    }

    private fun findCrossTaskRevisionDateLeak(
        summaryFacts: FactSet,
        summaryText: String,
        topic: String,
        ownerForScan: String?,
        effectiveSourceUtts: List<UtteranceEntity>,
        supersedesUtts: List<UtteranceEntity>,
        inSessionUtterances: List<UtteranceEntity>
    ): List<String> {
        if (summaryFacts.dates.isEmpty()) return emptyList()
        val ownerTokens = if (!ownerForScan.isNullOrBlank()) extractSalientTokens(ownerForScan) else emptySet()
        val itemTokens = extractSalientTokens(listOf(summaryText, topic).joinToString(" ")) - ownerTokens
        val supersededDates = extractFactsFromUtterances(supersedesUtts).dates
        val leaked = mutableListOf<String>()

        // (1) Multi-clause revising utterance with explicit revision vs unchanged clauses
        if (supersedesUtts.isNotEmpty()) {
            for (revUtt in effectiveSourceUtts) {
                val lines = combinedText(revUtt).split('\n').map { it.trim() }.filter { it.isNotEmpty() }
                val revisedClauses = mutableListOf<String>()
                val unchangedClauses = mutableListOf<String>()
                for (line in lines) {
                    for (cl in splitContrastiveClauses(line)) {
                        val hasRev = hasRevisionCue(cl) || hasWithdrawalCue(cl)
                        val hasUnchanged = unchangedAffirmationCueRegex.containsMatchIn(cl)
                        if (hasRev) {
                            revisedClauses += cl
                        } else if (hasUnchanged) {
                            unchangedClauses += cl
                        }
                    }
                }
                if (revisedClauses.isEmpty() || unchangedClauses.isEmpty()) continue
                val revClauseText = revisedClauses.joinToString("\n")
                val unchClauseText = unchangedClauses.joinToString("\n")
                val revTokens = extractSalientTokens(revClauseText) - ownerTokens
                val unchTokens = extractSalientTokens(unchClauseText) - ownerTokens
                val revDistinct = revTokens - unchTokens
                val unchDistinct = unchTokens - revTokens
                val matchesUnchangedOnly = itemTokens.any { it in unchDistinct } && itemTokens.none { it in revDistinct }
                if (!matchesUnchangedOnly) continue
                val revClauseDates = extractFactsFromText(revClauseText, isSource = true).dates
                for (d in summaryFacts.dates) {
                    if (d in revClauseDates && d !in supersededDates) {
                        leaked += "date=${d.month}/${d.day}"
                    }
                }
            }
        }

        // (2) Single-task revising utterance cited alongside an unrelated task utterance (with or without supersedes)
        if (effectiveSourceUtts.size >= 2) {
            val revisingUtts = effectiveSourceUtts.filter { hasRevisionCue(combinedText(it)) }
            for (revUtt in revisingUtts) {
                val baseUtts = effectiveSourceUtts.filter { u -> u.id != revUtt.id && !isStrictlyAfter(u, revUtt) }
                if (baseUtts.isEmpty()) continue
                val revText = combinedText(revUtt)
                val revTokens = extractSalientTokens(revText) - ownerTokens
                if (revTokens.isEmpty()) continue
                val baseIds = baseUtts.map { it.id }.toSet()
                val baseDates = extractFactsFromUtterances(baseUtts).dates
                val revDates = extractFactsFromText(revText, isSource = true).dates
                val candidateNewDates = summaryFacts.dates.filter { it in revDates && it !in baseDates }
                if (candidateNewDates.isEmpty()) continue
                val itemOverlapWithRev = itemTokens.count { it in revTokens }
                if (itemOverlapWithRev > 0) continue
                val otherMatchingTaskExists = inSessionUtterances.any { other ->
                    if (other.id == revUtt.id || other.id in baseIds || isStrictlyAfter(other, revUtt)) return@any false
                    val otherTokens = extractSalientTokens(combinedText(other)) - ownerTokens
                    otherTokens.any { it in revTokens }
                }
                if (otherMatchingTaskExists) {
                    for (d in candidateNewDates) {
                        leaked += "date=${d.month}/${d.day}@${revUtt.id}"
                    }
                }
            }
        }

        return leaked.distinct()
    }

    private data class ClauseUnit(
        val uttId: String,
        val text: String,
        val dates: Set<NormalizedDate>,
        val locations: Set<String>,
        val recipients: Set<String>,
        val salientTokens: Set<String>
    )

    private fun buildClauseUnitsForLanguage(
        utterances: List<UtteranceEntity>,
        useChinese: Boolean
    ): List<ClauseUnit> {
        val units = mutableListOf<ClauseUnit>()
        for (u in utterances) {
            val raw = if (useChinese) {
                u.refinedTranslation.ifBlank { u.chineseTranslation }
            } else {
                u.danishCorrected.ifBlank { u.danishRaw }
            }
            if (raw.isBlank()) continue
            val parts = splitTaskClausesForBinding(raw, useChinese)
            for (p in parts) {
                val dates = extractFactsFromText(p, isSource = true).dates
                val locs = extractExplicitLocations(p, null).map { it.lowercase(Locale.ROOT) }.toSet()
                val recs = extractExplicitRecipients(p, null).map { it.lowercase(Locale.ROOT) }.toSet()
                val salient = extractSalientTokens(p)
                units += ClauseUnit(
                    uttId = u.id,
                    text = p,
                    dates = dates,
                    locations = locs,
                    recipients = recs,
                    salientTokens = salient
                )
            }
        }
        return units
    }

    private fun splitTaskClausesForBinding(text: String, useChinese: Boolean): List<String> {
        val splitter = if (useChinese) zhTaskClauseSplitRegex else latinTaskClauseSplitRegex
        val parts = splitter.split(text)
            .map { it.trim().trimEnd('，', ',', '；', ';', '。', '.') }
            .filter { it.length >= 4 }
        return if (parts.size >= 2) parts else listOf(text.trim())
    }

    private fun findClauseTupleBindingMismatch(
        summaryFacts: FactSet,
        summaryText: String,
        topic: String,
        ownerForScan: String?,
        effectiveSourceUtts: List<UtteranceEntity>,
        isRevision: Boolean
    ): String? {
        // Check within-utterance multi-clause units and across-utterance units
        val zhUnits = buildClauseUnitsForLanguage(effectiveSourceUtts, useChinese = true)
        val daUnits = buildClauseUnitsForLanguage(effectiveSourceUtts, useChinese = false)
        val uttLevelUnits = effectiveSourceUtts.map { u ->
            val t = combinedText(u)
            ClauseUnit(
                uttId = u.id,
                text = t,
                dates = extractFactsFromText(t, isSource = true).dates,
                locations = extractExplicitLocations(t, null).map { it.lowercase(Locale.ROOT) }.toSet(),
                recipients = extractExplicitRecipients(t, null).map { it.lowercase(Locale.ROOT) }.toSet(),
                salientTokens = extractSalientTokens(t)
            )
        }

        val ownerTokens = if (!ownerForScan.isNullOrBlank()) extractSalientTokens(ownerForScan) else emptySet()
        val summaryLocs = extractExplicitLocations(summaryText, ownerForScan)
        val summaryRecs = extractExplicitRecipients(summaryText, ownerForScan)
        val summaryDates = summaryFacts.dates
        val summarySalient = extractSalientTokens(listOf(summaryText, topic).joinToString(" ")) - ownerTokens

        fun checkAgainstUnits(units: List<ClauseUnit>): String? {
            if (units.size < 2) return null

            // (A) (owner, location) binding: candidate location appears in clause(s) lacking owner,
            // while another clause has owner AND its own competing location or task.
            if (!ownerForScan.isNullOrBlank() && summaryLocs.isNotEmpty()) {
                for (loc in summaryLocs) {
                    val locClauses = units.filter { matchesOwnerInText(it.text, loc) }
                    if (locClauses.isEmpty()) continue
                    if (locClauses.any { matchesOwnerInText(it.text, ownerForScan) }) continue
                    val ownerClauses = units.filter { matchesOwnerInText(it.text, ownerForScan) }
                    if (ownerClauses.isEmpty()) continue
                    val ownerHasCompetingLoc = ownerClauses.any { c ->
                        c.locations.any { otherLoc -> !otherLoc.equals(loc, ignoreCase = true) && !loc.contains(otherLoc, true) && !otherLoc.contains(loc, true) }
                    }
                    // Allow intra-utterance subject-ellipsis clauses (e.g. "Eigil does A in Loc1 and does B in Loc2")
                    // where the second clause shares the utterance with ownerClauses and names no competing person.
                    val isSameUttSubjectEllipsis = locClauses.all { lc ->
                        ownerClauses.any { oc -> oc.uttId == lc.uttId } &&
                            !hasCompetingPersonName(lc.text, ownerForScan, summaryLocs.map { it.lowercase(Locale.ROOT) }.toSet() + lc.locations)
                    }
                    if (ownerHasCompetingLoc && !isSameUttSubjectEllipsis) {
                        return "owner='$ownerForScan' bound to location='$loc' from a different task clause"
                    }
                }
            }

            // (B) (owner, date) binding (non-revision only, since revisions legitimately move a task's date)
            if (!isRevision && !ownerForScan.isNullOrBlank() && summaryDates.isNotEmpty()) {
                val ownerClauses = units.filter { matchesOwnerInText(it.text, ownerForScan) }
                if (ownerClauses.isNotEmpty()) {
                    for (d in summaryDates) {
                        val dateClauses = units.filter { d in it.dates }
                        if (dateClauses.isEmpty()) continue
                        if (dateClauses.any { matchesOwnerInText(it.text, ownerForScan) }) continue
                        val ownerHasOwnDifferentDate = ownerClauses.any { c ->
                            c.dates.isNotEmpty() && d !in c.dates
                        }
                        val isSameUttSubjectEllipsis = dateClauses.all { dc ->
                            ownerClauses.any { oc -> oc.uttId == dc.uttId } &&
                                !hasCompetingPersonName(dc.text, ownerForScan, summaryLocs.map { it.lowercase(Locale.ROOT) }.toSet() + dc.locations)
                        }
                        if (ownerHasOwnDifferentDate && !isSameUttSubjectEllipsis) {
                            return "owner='$ownerForScan' bound to date=${d.month}/${d.day} from a different task clause"
                        }
                    }
                }
            }

            // (C) (task/object salient tokens, recipient) binding for intra-speaker / same-day multi-task swaps
            if (summaryRecs.isNotEmpty()) {
                for (rec in summaryRecs) {
                    val recClauses = units.filter { matchesOwnerInText(it.text, rec) }
                    if (recClauses.isEmpty()) continue
                    val otherRecClauses = units.filter { c ->
                        !matchesOwnerInText(c.text, rec) &&
                            c.recipients.any { r -> !matchesOwnerName(r, rec) }
                    }
                    if (otherRecClauses.isEmpty()) continue
                    val recTokens = recClauses.flatMap { it.salientTokens }.toSet() - ownerTokens -
                        extractSalientTokens(rec)
                    val recOnlySummaryTokens = summarySalient - extractSalientTokens(rec)
                    val overlapWithRec = recOnlySummaryTokens.count { it in recTokens }
                    val bestOtherOverlap = otherRecClauses.maxOf { c ->
                        val otherClean = c.salientTokens - ownerTokens - c.recipients.flatMap { extractSalientTokens(it) }.toSet()
                        recOnlySummaryTokens.count { it in otherClean && it !in recTokens }
                    }
                    if (bestOtherOverlap >= 2 && bestOtherOverlap > overlapWithRec) {
                        return "recipient='$rec' bound to task/object from a different clause"
                    }
                }
            }

            // (D) (task/object salient tokens, location) binding across clauses with competing locations
            if (summaryLocs.isNotEmpty() && summarySalient.size >= 2) {
                for (loc in summaryLocs) {
                    val locClauses = units.filter { matchesOwnerInText(it.text, loc) }
                    if (locClauses.isEmpty()) continue
                    val otherLocClauses = units.filter { c ->
                        !matchesOwnerInText(c.text, loc) &&
                            c.locations.any { otherLoc -> !otherLoc.equals(loc, ignoreCase = true) && !loc.contains(otherLoc, true) && !otherLoc.contains(loc, true) }
                    }
                    if (otherLocClauses.isEmpty()) continue
                    val locTokens = locClauses.flatMap { it.salientTokens }.toSet() - ownerTokens -
                        extractSalientTokens(loc)
                    val summaryClean = summarySalient - extractSalientTokens(loc)
                    val overlapWithLoc = summaryClean.count { it in locTokens }
                    val bestOtherOverlap = otherLocClauses.maxOf { c ->
                        val otherClean = c.salientTokens - ownerTokens - c.locations.flatMap { extractSalientTokens(it) }.toSet()
                        summaryClean.count { it in otherClean && it !in locTokens }
                    }
                    if (bestOtherOverlap >= 2 && overlapWithLoc == 0) {
                        return "location='$loc' bound to task/object from a different clause"
                    }
                }
            }

            return null
        }

        // Check utterance-level first (for across-utterance swaps like R54S04/S06/S14), then clause-level
        checkAgainstUnits(uttLevelUnits)?.let { return it }
        checkAgainstUnits(zhUnits)?.let { return it }
        checkAgainstUnits(daUnits)?.let { return it }
        return null
    }

    private fun isOwnerPreservedAcrossRevision(
        owner: String,
        effectiveSourceUtts: List<UtteranceEntity>,
        speakers: List<SpeakerEntity>
    ): Boolean {
        if (effectiveSourceUtts.isEmpty()) return false
        for (rev in effectiveSourceUtts) {
            val revText = combinedText(rev)
            if (isOwnerNegatedInText(revText, owner) && !hasPositiveReassignmentToOwner(revText, owner)) {
                return false
            }
            val otherAssignees = extractExplicitAssignees(revText, speakers)
                .filter { !matchesOwnerName(it, owner) }
            if (otherAssignees.isNotEmpty()) {
                return false
            }
            if (hasUnpivotedWithdrawalCue(revText) && !hasReinstateOrFreshCommitment(revText)) {
                return false
            }
        }
        return true
    }

    private fun splitContrastiveClauses(line: String): List<String> {
        val parts = contrastiveClauseSplitRegex.split(line)
            .flatMap { seg ->
                if (unchangedAffirmationCueRegex.containsMatchIn(seg)) {
                    commaClauseSplitRegex.split(seg)
                } else {
                    listOf(seg)
                }
            }
            .map { it.trim().trimEnd('，', ',', '；', ';', '。', '.') }
            .filter { it.isNotEmpty() }
        return if (parts.isNotEmpty()) parts else listOf(line)
    }

    private fun extractActiveRevisionOrWithdrawalClauses(laterText: String): String {
        val lines = laterText.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val hasMultiClause = lines.any { splitContrastiveClauses(it).size > 1 }
        if (!hasMultiClause) return laterText
        val active = mutableListOf<String>()
        var sawUnchangedAffirmation = false
        for (line in lines) {
            val clauses = splitContrastiveClauses(line)
            if (clauses.size <= 1) {
                if (hasRevisionCue(line) || hasWithdrawalCue(line)) {
                    active += line
                }
                continue
            }
            for (cl in clauses) {
                val hasRevOrWithdraw = hasRevisionCue(cl) || hasWithdrawalCue(cl)
                val hasUnchanged = unchangedAffirmationCueRegex.containsMatchIn(cl)
                if (hasRevOrWithdraw) {
                    active += cl
                } else if (hasUnchanged) {
                    sawUnchangedAffirmation = true
                }
            }
        }
        return when {
            active.isNotEmpty() -> active.joinToString("\n")
            sawUnchangedAffirmation -> ""
            else -> laterText
        }
    }

    private fun hasReinstateOrFreshCommitment(text: String): Boolean {
        if (reinstateCueRegex.containsMatchIn(text)) return true
        if (commitmentActionRegex.containsMatchIn(text)) return true
        val facts = extractFactsFromText(text, isSource = true)
        return (facts.weeks.isNotEmpty() || facts.dates.isNotEmpty() || facts.clocks.isNotEmpty()) &&
            actionVerbForEmptyGuardRegex.containsMatchIn(text)
    }

    private fun isPastTenseOnlyObservation(text: String): Boolean {
        val hasPast = pastTenseObservationRegex.containsMatchIn(text)
        if (!hasPast) return false
        val hasFutureOrPresentCommit = nonPastCommitmentIndicatorRegex.containsMatchIn(text)
        return !hasFutureOrPresentCommit
    }

    private fun hasNamedProperSubject(text: String): Boolean {
        return latinCapitalizedNameRegex.findAll(text).any { m ->
            val name = m.groupValues[1]
            val lower = name.lowercase(Locale.ROOT)
            lower !in genericAssigneeWords &&
                lower !in danishMonthMap.keys &&
                lower !in ignoredSubjectWords
        }
    }

    private fun findOmittedCommitmentUtteranceIds(
        inSessionUtterances: List<UtteranceEntity>,
        acceptedConclusions: List<SummaryEntry>,
        acceptedActions: List<ActionItemEntry>,
        acceptedWithdrawn: List<SummaryEntry>,
        acceptedQuestions: List<SummaryEntry>
    ): List<String> {
        val citedIds = mutableSetOf<String>()
        val supersededIds = mutableSetOf<String>()
        for (c in acceptedConclusions) {
            citedIds += c.sourceUtteranceIds
            citedIds += c.supersedesUtteranceIds
            citedIds += c.withdrawnByUtteranceIds
            supersededIds += c.supersedesUtteranceIds
        }
        for (a in acceptedActions) {
            citedIds += a.sourceUtteranceIds
            citedIds += a.supersedesUtteranceIds
            citedIds += a.withdrawnByUtteranceIds
            supersededIds += a.supersedesUtteranceIds
        }
        for (w in acceptedWithdrawn) {
            citedIds += w.sourceUtteranceIds
            citedIds += w.supersedesUtteranceIds
            citedIds += w.withdrawnByUtteranceIds
            supersededIds += w.supersedesUtteranceIds
        }
        for (q in acceptedQuestions) {
            citedIds += q.sourceUtteranceIds
            citedIds += q.supersedesUtteranceIds
            citedIds += q.withdrawnByUtteranceIds
            supersededIds += q.supersedesUtteranceIds
        }

        val sessionHasExplicitTemporalAnchor = inSessionUtterances.any { u ->
            val f = extractFactsFromText(combinedText(u), isSource = true)
            f.weeks.isNotEmpty() || f.dates.isNotEmpty() || f.clocks.isNotEmpty()
        }

        val omitted = mutableListOf<String>()
        for (u in inSessionUtterances) {
            if (u.id in citedIds) {
                // Multi-owner clause-level coverage check: if a cited, un-superseded utterance assigns
                // distinct explicit commitments to 2+ owners across clauses, every active owner must be
                // represented in at least one accepted entry citing u.id.
                if (u.id !in supersededIds) {
                    val uText = combinedText(u)
                    if (!isOpenQuestionLike(uText) && !isTentativeOnly(uText) &&
                        !hasPredicateNegation(uText) && !hasWithdrawalCue(uText)
                    ) {
                        val clauseCommitments = extractMultiClauseCommitments(
                            u = u,
                            preferChinese = acceptedActions.any {
                                u.id in it.sourceUtteranceIds &&
                                    ((it.owner?.any { ch -> ch in '\u4e00'..'\u9fff' } == true) ||
                                        it.text.any { ch -> ch in '\u4e00'..'\u9fff' })
                            } || acceptedConclusions.any {
                                u.id in it.sourceUtteranceIds && it.text.any { ch -> ch in '\u4e00'..'\u9fff' }
                            }
                        )
                        if (clauseCommitments.size >= 2) {
                            val entriesCitingU = buildList<Pair<String?, String>> {
                                for (a in acceptedActions) {
                                    if (u.id in a.sourceUtteranceIds) add(a.owner to a.text)
                                }
                                for (c in acceptedConclusions) {
                                    if (u.id in c.sourceUtteranceIds) add(null to c.text)
                                }
                                for (w in acceptedWithdrawn) {
                                    if (u.id in w.sourceUtteranceIds) add(null to w.text)
                                }
                                for (q in acceptedQuestions) {
                                    if (u.id in q.sourceUtteranceIds) add(null to q.text)
                                }
                            }
                            val missingOwner = clauseCommitments.firstOrNull { cc ->
                                val owner = cc.actor
                                val clauseFacts = extractFactsFromText(cc.clauseText, isSource = true)
                                val clauseSalient = extractSalientTokens(cc.clauseText)
                                val withdrawnLater = inSessionUtterances.any { later ->
                                    if (later.id == u.id || !isStrictlyAfter(later, u)) return@any false
                                    val lt = extractActiveRevisionOrWithdrawalClauses(combinedText(later))
                                    if (lt.isBlank() || !hasWithdrawalCue(lt)) return@any false
                                    if (matchesOwnerOrPossessiveInText(lt, owner)) return@any true
                                    val laterFacts = extractFactsFromText(lt, isSource = true)
                                    connectsToActiveItem(
                                        itemFacts = clauseFacts,
                                        itemSalientTokens = clauseSalient,
                                        itemTopic = "",
                                        itemOwner = owner,
                                        laterText = lt,
                                        laterFacts = laterFacts,
                                        itemRawText = cc.clauseText
                                    )
                                }
                                if (withdrawnLater) return@firstOrNull false
                                val reassignedLater = inSessionUtterances.any { later ->
                                    if (later.id == u.id || !isStrictlyAfter(later, u)) return@any false
                                    val lt = extractActiveRevisionOrWithdrawalClauses(combinedText(later))
                                    if (lt.isBlank() || !hasRevisionCue(lt)) return@any false
                                    if (isOwnerNegatedInText(lt, owner)) return@any true
                                    if (!matchesOwnerOrPossessiveInText(lt, owner)) return@any false
                                    val hasNewOwner = hasCompetingPersonName(lt, owner, emptySet()) ||
                                        extractExplicitAssignees(lt, emptyList()).any { !matchesOwnerName(it, owner) }
                                    hasNewOwner
                                }
                                if (reassignedLater) return@firstOrNull false
                                entriesCitingU.none { (entryOwner, entryText) ->
                                    (entryOwner != null && matchesOwnerName(entryOwner, owner)) ||
                                        matchesOwnerOrPossessiveInText(entryText, owner)
                                }
                            }
                            if (missingOwner != null) {
                                omitted += u.id
                            }
                        }
                    }
                }
                continue
            }
            val text = combinedText(u)
            if (isOpenQuestionLike(text)) continue
            if (isTentativeOnly(text)) continue
            if (hasPredicateNegation(text) || hasWithdrawalCue(text)) continue
            val facts = extractFactsFromText(text, isSource = true)
            val hasTemporalAnchor = facts.weeks.isNotEmpty() || facts.dates.isNotEmpty() || facts.clocks.isNotEmpty() ||
                (sessionHasExplicitTemporalAnchor && sameDayAnaphoricAnchorRegex.containsMatchIn(text))
            val isExplicitCommitment = commitmentActionRegex.containsMatchIn(text) ||
                (hasTemporalAnchor && actionVerbForEmptyGuardRegex.containsMatchIn(text)) ||
                (!isOpenQuestionLike(text) && hasTemporalAnchor && hasNamedProperSubject(text) && !isPastTenseOnlyObservation(text))
            if (!isExplicitCommitment) continue

            // Exclude utterances clearly superseded or withdrawn by a later in-session utterance
            val salient = extractSalientTokens(text)
            val supersededOrWithdrawnLater = inSessionUtterances.any { later ->
                if (later.id == u.id || !isStrictlyAfter(later, u)) return@any false
                val laterText = combinedText(later)
                if (!hasWithdrawalCue(laterText) && !hasRevisionCue(laterText)) return@any false
                val scopedLaterText = extractActiveRevisionOrWithdrawalClauses(laterText)
                if (scopedLaterText.isBlank()) return@any false
                if (!hasWithdrawalCue(scopedLaterText) && !hasRevisionCue(scopedLaterText)) return@any false
                val laterFacts = extractFactsFromText(scopedLaterText, isSource = true)
                connectsToActiveItem(
                    itemFacts = facts,
                    itemSalientTokens = salient,
                    itemTopic = "",
                    itemOwner = null,
                    laterText = scopedLaterText,
                    laterFacts = laterFacts
                )
            }
            if (!supersededOrWithdrawnLater) {
                omitted += u.id
            }
        }
        return omitted
    }

    private fun hasRevisionCue(text: String): Boolean = revisionCueRegex.containsMatchIn(text)

    private fun extractSalientTokens(text: String): Set<String> {
        val tokens = mutableSetOf<String>()
        for (m in latinContentWordRegex.findAll(text.lowercase(Locale.ROOT))) {
            val w = m.value
            if (w !in latinStopwords) {
                tokens += if (w.length >= 6) w.take(5) else w
            }
        }
        val cjkMatches = cjkRunRegex.findAll(text)
        for (m in cjkMatches) {
            val run = m.value
            if (run.length < 2) continue
            for (i in 0..run.length - 2) {
                val bg = run.substring(i, i + 2)
                if (bg !in cjkStopBigrams) tokens += bg
            }
        }
        return tokens
    }

    private data class ClauseCommitment(val actor: String, val clauseText: String)

    private fun extractMultiClauseCommitments(
        u: UtteranceEntity,
        preferChinese: Boolean = true
    ): List<ClauseCommitment> {
        fun isValidOwnerCandidate(raw: String): Boolean {
            val clean = raw.trim()
            if (clean.length < 2) return false
            val lower = clean.lowercase(Locale.ROOT)
            return lower !in genericAssigneeWords &&
                lower !in ignoredLocationTokens &&
                lower !in danishMonthMap.keys &&
                lower !in ignoredSubjectWords &&
                lower !in ignoredPronounWithdrawalWords &&
                lower !in zhNonOwnerPrefixes &&
                !pureNumberOrTemporalLocationRegex.matches(clean)
        }

        val zhByActor = linkedMapOf<String, ClauseCommitment>()
        val zhText = u.refinedTranslation.ifBlank { u.chineseTranslation }
        if (zhText.isNotBlank()) {
            for (cl in splitTaskClausesForBinding(zhText, useChinese = true)) {
                if (hasPredicateNegation(cl) || hasWithdrawalCue(cl) || isTentativeOnly(cl)) continue
                if (!commitmentActionRegex.containsMatchIn(cl) && !actionVerbForEmptyGuardRegex.containsMatchIn(cl)) continue
                if (zhPassiveClausePrefixRegex.containsMatchIn(cl.trimStart())) continue
                val m = zhClauseCommitmentOwnerRegex.find(cl.trimStart())
                if (m != null) {
                    val candidate = m.groupValues[1].trim()
                    if (candidate.length in 2..3 && isValidOwnerCandidate(candidate)) {
                        zhByActor.putIfAbsent(candidate.lowercase(Locale.ROOT), ClauseCommitment(candidate, cl))
                    }
                }
            }
        }

        val latinByActor = linkedMapOf<String, ClauseCommitment>()
        val daText = u.danishCorrected.ifBlank { u.danishRaw }
        if (daText.isNotBlank()) {
            for (cl in splitTaskClausesForBinding(daText, useChinese = false)) {
                if (hasPredicateNegation(cl) || hasWithdrawalCue(cl) || isTentativeOnly(cl)) continue
                if (!commitmentActionRegex.containsMatchIn(cl) && !actionVerbForEmptyGuardRegex.containsMatchIn(cl)) continue
                if (latinPassiveClausePrefixRegex.containsMatchIn(cl.trimStart())) continue
                var matchedForClause: String? = null
                for (rx in explicitAssigneeRegexes) {
                    val m = rx.find(cl)
                    if (m != null) {
                        val candidate = m.groupValues[1].trim()
                        if (isValidOwnerCandidate(candidate) && hasNonPassiveMention(cl, candidate)) {
                            matchedForClause = candidate
                            break
                        }
                    }
                }
                if (matchedForClause == null) {
                    val svo = latinClauseSvoOwnerRegex.find(cl)
                    if (svo != null) {
                        val candidate = svo.groupValues[1].trim()
                        val verb = svo.groupValues[2].trim()
                        val verbIsAction = commitmentActionRegex.containsMatchIn(verb) ||
                            actionVerbForEmptyGuardRegex.containsMatchIn(verb)
                        if (verbIsAction && isValidOwnerCandidate(candidate) && hasNonPassiveMention(cl, candidate)) {
                            matchedForClause = candidate
                        }
                    }
                }
                if (matchedForClause == null) {
                    val v2 = danishClauseV2OwnerRegex.find(cl)
                    if (v2 != null) {
                        val verb = v2.groupValues[1].trim()
                        val candidate = v2.groupValues[2].trim()
                        val verbIsAction = commitmentActionRegex.containsMatchIn(verb) ||
                            actionVerbForEmptyGuardRegex.containsMatchIn(verb)
                        if (verbIsAction && isValidOwnerCandidate(candidate) && hasNonPassiveMention(cl, candidate)) {
                            matchedForClause = candidate
                        }
                    }
                }
                if (matchedForClause != null) {
                    latinByActor.putIfAbsent(matchedForClause.lowercase(Locale.ROOT), ClauseCommitment(matchedForClause, cl))
                }
            }
        }

        // Match the language script of the accepted summary entries first so a Danish summary
        // citing a Danish source is not checked against transliterated Chinese names in the MT field.
        return if (preferChinese) {
            when {
                zhByActor.size >= 2 -> zhByActor.values.toList()
                latinByActor.size >= 2 -> latinByActor.values.toList()
                else -> emptyList()
            }
        } else {
            when {
                latinByActor.size >= 2 -> latinByActor.values.toList()
                else -> emptyList()
            }
        }
    }

    private fun hasCompetingPersonName(
        text: String,
        owner: String,
        knownLocationsLower: Set<String>
    ): Boolean {
        val ownerLower = owner.trim().lowercase(Locale.ROOT)
        // Collect multi-word capitalized location continuations (e.g. "at Orchard Ridge") so the
        // trailing capitalized word of a place name is not misread as a competing person name.
        val multiWordLocLower = mutableSetOf<String>()
        for (m in multiWordLocationPhraseRegex.findAll(text)) {
            for (word in m.groupValues[1].split(Regex("""\s+"""))) {
                val clean = word.lowercase(Locale.ROOT)
                if (clean.length >= 2) multiWordLocLower += clean
            }
        }
        val allIgnoredLocations = knownLocationsLower + multiWordLocLower
        val hasLatinCompetitor = latinCapitalizedNameRegex.findAll(text).any { m ->
            val w = m.groupValues[1]
            val lower = w.lowercase(Locale.ROOT)
            lower != ownerLower &&
                lower !in allIgnoredLocations &&
                lower !in genericAssigneeWords &&
                lower !in danishMonthMap.keys &&
                lower !in ignoredSubjectWords &&
                lower !in ignoredLocationTokens
        }
        if (hasLatinCompetitor) return true
        // Also detect CJK subject names (e.g. mixed Danish-Chinese clauses like "..., og 袁野 renser ...")
        val trimmed = text.trimStart()
        val isZhEllipsisContinuation = zhSubjectEllipsisContinuationRegex.containsMatchIn(trimmed)
        if (!isZhEllipsisContinuation) {
            val cjkLeadingSubject = Regex("""^([\u4e00-\u9fff]{2,4})""").find(trimmed)?.groupValues?.get(1)
            if (cjkLeadingSubject != null &&
                !cjkLeadingSubject.equals(owner.trim(), ignoreCase = true) &&
                cjkLeadingSubject.lowercase(Locale.ROOT) !in knownLocationsLower &&
                cjkLeadingSubject !in ignoredLocationTokens &&
                cjkLeadingSubject !in genericAssigneeWords
            ) {
                return true
            }
        }
        return false
    }

    private fun connectsToActiveItem(
        itemFacts: FactSet,
        itemSalientTokens: Set<String>,
        itemTopic: String,
        itemOwner: String?,
        laterText: String,
        laterFacts: FactSet,
        itemRawText: String = itemTopic
    ): Boolean {
        val topicTrimmed = itemTopic.trim()
        if (topicTrimmed.length >= 2 && laterText.contains(topicTrimmed, ignoreCase = true)) {
            return true
        }
        // Location-scoped isolation (same-script only to avoid false mismatches between Danish names and Chinese transliterations):
        // if BOTH the active item and the scoped revision/withdrawal clause specify explicit locations in the same script
        // and they are completely disjoint, do NOT let a shared verb or owner falsely mark the other location's task as withdrawn/superseded.
        val itemLocs = extractExplicitLocations(itemRawText, itemOwner).map { it.lowercase(Locale.ROOT) }.toSet()
        val laterLocs = extractExplicitLocations(laterText, itemOwner).map { it.lowercase(Locale.ROOT) }.toSet()
        val itemLatinLocs = itemLocs.filter { s -> s.none { it in '\u4e00'..'\u9fff' } }.toSet()
        val itemCjkLocs = itemLocs.filter { s -> s.any { it in '\u4e00'..'\u9fff' } }.toSet()
        val laterLatinLocs = laterLocs.filter { s -> s.none { it in '\u4e00'..'\u9fff' } }.toSet()
        val laterCjkLocs = laterLocs.filter { s -> s.any { it in '\u4e00'..'\u9fff' } }.toSet()
        val latinDisjoint = itemLatinLocs.isNotEmpty() && laterLatinLocs.isNotEmpty() &&
            itemLatinLocs.none { il -> laterLatinLocs.any { ll -> il.equals(ll, true) || il.contains(ll, true) || ll.contains(il, true) } }
        val cjkDisjoint = itemCjkLocs.isNotEmpty() && laterCjkLocs.isNotEmpty() &&
            itemCjkLocs.none { il -> laterCjkLocs.any { ll -> il.contains(ll, true) || ll.contains(il, true) } }
        if (latinDisjoint || cjkDisjoint) {
            return false
        }
        val laterTokens = extractSalientTokens(laterText)
        val ownerTokens = if (!itemOwner.isNullOrBlank()) extractSalientTokens(itemOwner) else emptySet()
        val effectiveItemSalientTokens = itemSalientTokens - ownerTokens
        if (effectiveItemSalientTokens.isNotEmpty() && laterTokens.any { it in effectiveItemSalientTokens }) {
            return true
        }
        if (hasCompoundHeadOverlap(itemSalientRaw = itemRawText, itemTokens = effectiveItemSalientTokens, laterText = laterText)) {
            return true
        }
        if (!itemOwner.isNullOrBlank() && matchesOwnerInText(laterText, itemOwner)) {
            // Same-person multiple unrelated items guard (同人多项):
            // When laterText has ZERO salient-token overlap with the active item AND does not share
            // any fact (week/date/clock/amount/percent) AND has no pronoun/self-reference to a prior item,
            // do NOT falsely treat it as cancelling or revising an unrelated task by the same person.
            val sharesFact = (itemFacts.weeks.isNotEmpty() && laterFacts.weeks.any { it in itemFacts.weeks }) ||
                (itemFacts.dates.isNotEmpty() && laterFacts.dates.any { it in itemFacts.dates }) ||
                (itemFacts.clocks.isNotEmpty() && laterFacts.clocks.any { it in itemFacts.clocks }) ||
                (itemFacts.amounts.isNotEmpty() && laterFacts.amounts.any { it in itemFacts.amounts }) ||
                (itemFacts.percentages.isNotEmpty() && laterFacts.percentages.any { it in itemFacts.percentages })
            val hasPriorRefPronoun = colloquialPronounWithdrawalRegex.containsMatchIn(laterText) ||
                Regex("""(?iu)(?:\b(?:samme\s+opgave|denne\s+opgave|det\s+projekt|den\s+plan|same\s+task|this\s+task|that\s+plan)\b|该任务|这项任务|这个计划|同一任务|上述)""")
                    .containsMatchIn(laterText)
            val zeroSalientOverlap = effectiveItemSalientTokens.isNotEmpty() && laterTokens.none { it in effectiveItemSalientTokens }
            if (zeroSalientOverlap && !sharesFact && !hasPriorRefPronoun) {
                return false
            }
            return true
        }
        val overridesWeek = itemFacts.weeks.isNotEmpty() && laterFacts.weeks.isNotEmpty() &&
            laterFacts.weeks.none { it in itemFacts.weeks }
        val overridesDate = itemFacts.dates.isNotEmpty() && laterFacts.dates.isNotEmpty() &&
            laterFacts.dates.none { it in itemFacts.dates }
        val overridesClock = itemFacts.clocks.isNotEmpty() && laterFacts.clocks.isNotEmpty() &&
            laterFacts.clocks.none { it in itemFacts.clocks }
        val overridesAmount = itemFacts.amounts.isNotEmpty() && laterFacts.amounts.isNotEmpty() &&
            laterFacts.amounts.none { it in itemFacts.amounts }
        val overridesPercent = itemFacts.percentages.isNotEmpty() && laterFacts.percentages.isNotEmpty() &&
            laterFacts.percentages.none { it in itemFacts.percentages }
        if (overridesWeek || overridesDate || overridesClock || overridesAmount || overridesPercent) {
            // Do not blindly treat an independent owner's separate task on a different week/date as a revision
            val hasExplicitRevisionRef = !itemOwner.isNullOrBlank() &&
                Regex("""(?iu)(?:\bi\s+stedet\b|\binstead\b|改由|转为由|转由|换由|接手|替换|取代|替代|不再由)""")
                    .containsMatchIn(laterText)
            if (hasExplicitRevisionRef) return true
            return false
        }
        // Colloquial short withdrawal with pronoun reference ("glem det bare", "那算了", "forget it")
        // connects to the preceding active item when it names no conflicting owner.
        if (colloquialPronounWithdrawalRegex.containsMatchIn(laterText)) {
            if (itemOwner.isNullOrBlank() || matchesOwnerInText(laterText, itemOwner)) {
                return true
            }
            val otherNamed = latinCapitalizedNameRegex.findAll(laterText)
                .map { it.groupValues[1] }
                .filter { it.lowercase(Locale.ROOT) !in genericAssigneeWords }
                .filter { it.lowercase(Locale.ROOT) !in ignoredPronounWithdrawalWords }
                .toList()
            if (otherNamed.isEmpty()) return true
        }
        return false
    }

    private fun extractExplicitAssignees(text: String, speakers: List<SpeakerEntity>): List<String> {
        val found = mutableListOf<String>()
        for (regex in explicitAssigneeRegexes) {
            for (m in regex.findAll(text)) {
                val raw = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.trim() ?: continue
                if (raw.length >= 2 && raw.lowercase(Locale.ROOT) !in genericAssigneeWords) {
                    found += raw
                }
            }
        }
        for (sp in speakers) {
            val name = sp.displayName.trim()
            if (name.length < 2 || name.lowercase(Locale.ROOT) in genericAssigneeWords) continue
            if (isGenericSpeakerLabel(name)) continue
            if (matchesOwnerInText(text, name)) {
                // Only treat speaker name in text as an explicit assignee if it isn't purely passive
                if (hasNonPassiveMention(text, name)) {
                    found += name
                }
            }
        }
        return found.distinctBy { it.lowercase(Locale.ROOT) }
    }

    private fun isGenericSpeakerLabel(name: String): Boolean =
        genericSpeakerLabelRegex.matches(name.trim())

    private fun isOwnerNegatedInText(text: String, owner: String): Boolean {
        val escaped = Regex.escape(owner.trim())
        if (escaped.isEmpty()) return false
        val isCjk = owner.any { it in '\u4e00'..'\u9fff' }
        val leftB = if (isCjk) "" else """(?<![A-Za-zÀ-ÿÆØÅæøå0-9_])"""
        val rightB = if (isCjk) "" else """(?![A-Za-zÀ-ÿÆØÅæøå0-9_])"""
        val negPatterns = listOf(
            Regex("""(?iu)(?:不再由|不由|不是由|取消)\s*$escaped$rightB"""),
            Regex("""(?iu)$leftB$escaped\s*(?:不负责|不承担|不用|不需要|不再负责|不再承担)"""),
            Regex("""(?iu)(?:不是)\s*$escaped\s*(?:负责|承担)"""),
            Regex("""(?iu)\b(?:ikke(?:\s+længere)?|not|no\s+longer|instead\s+of|i\s+stedet\s+for)\s+$escaped$rightB"""),
            Regex("""(?iu)$leftB$escaped\s+(?:skal\s+ikke|er\s+ikke|har\s+ikke\s+ansvar|is\s+not|won't|will\s+not|doesn't)\b""")
        )
        return negPatterns.any { it.containsMatchIn(text) }
    }

    private fun hasPositiveReassignmentToOwner(text: String, owner: String): Boolean {
        val escaped = Regex.escape(owner.trim())
        val isCjk = owner.any { it in '\u4e00'..'\u9fff' }
        val leftB = if (isCjk) "" else """(?<![A-Za-zÀ-ÿÆØÅæøå0-9_])"""
        val rightB = if (isCjk) "" else """(?![A-Za-zÀ-ÿÆØÅæøå0-9_])"""
        val posPatterns = listOf(
            Regex("""(?iu)(?:改由|转为由|转由|换由)\s*$escaped$rightB"""),
            Regex("""(?iu)$leftB$escaped\s*(?:接手|负责|overtager|takes?\s+over)""")
        )
        val negRegex = Regex("""(?iu)(?:不再由|不由|不是由|ikke|not|no\s+longer)\s*$escaped$rightB""")
        return posPatterns.any { regex ->
            regex.findAll(text).any { m ->
                val before = text.substring((m.range.first - 6).coerceAtLeast(0), m.range.first)
                !negRegex.containsMatchIn(text.substring((m.range.first - 10).coerceAtLeast(0), m.range.last + 1)) &&
                    !before.contains("不") && !before.contains("ikke", ignoreCase = true) && !before.contains("not", ignoreCase = true)
            }
        }
    }

    private fun hasNonPassiveMention(text: String, owner: String): Boolean {
        val o = owner.trim()
        if (o.isEmpty()) return false
        val isCjk = o.any { it in '\u4e00'..'\u9fff' }
        val pattern = if (isCjk) {
            Regex(Regex.escape(o), RegexOption.IGNORE_CASE)
        } else {
            Regex("""(?iu)(?<![A-Za-zÀ-ÿÆØÅæøå0-9_])${Regex.escape(o)}(?![A-Za-zÀ-ÿÆØÅæøå0-9_])""")
        }
        val matches = pattern.findAll(text).toList()
        if (matches.isEmpty()) return false
        return matches.any { m ->
            val rawBefore = text.substring((m.range.first - 16).coerceAtLeast(0), m.range.first)
            val before = rawBefore.substringAfterLast('\n')
                .substringAfterLast('。')
                .substringAfterLast('.')
                .substringAfterLast('；')
                .substringAfterLast(';')
            val rawAfter = text.substring(m.range.last + 1, (m.range.last + 1 + 24).coerceAtMost(text.length))
            val after = rawAfter.substringBefore('\n')
                .substringBefore('。')
                .substringBefore('.')
                .substringBefore('；')
                .substringBefore(';')
            val precededByPassive = passivePrefixRegex.containsMatchIn(before)
            val followedByActiveVerb = activeVerbAfterOwnerRegex.containsMatchIn(after)
            val precededByActiveAssign = activeAssignPrefixRegex.containsMatchIn(before)
            !precededByPassive || followedByActiveVerb || precededByActiveAssign
        }
    }

    private fun isOwnerActivelyGroundedInUtterance(
        u: UtteranceEntity,
        speakerName: String,
        fallbackSpeaker: String,
        owner: String,
        speakers: List<SpeakerEntity>
    ): Boolean {
        val text = combinedText(u)
        if (isOwnerNegatedInText(text, owner) && !hasPositiveReassignmentToOwner(text, owner)) {
            return false
        }
        if (matchesOwnerInText(text, owner)) {
            return hasNonPassiveMention(text, owner)
        }
        val speakerMatches = matchesOwnerName(speakerName, owner) || matchesOwnerName(fallbackSpeaker, owner)
        if (!speakerMatches) return false
        // If speaker explicitly assigns the task to someone else, speaker != task owner.
        val otherAssignees = extractExplicitAssignees(text, speakers)
            .filter { !matchesOwnerName(it, owner) }
        if (otherAssignees.isNotEmpty()) return false
        return true
    }

    private fun sessionHasClearCommitments(inSessionUtterances: List<UtteranceEntity>): Boolean {
        if (inSessionUtterances.isEmpty()) return false
        return inSessionUtterances.any { u ->
            val t = combinedText(u)
            if (isTentativeOnly(t)) return@any false
            val hasDecision = confirmedCueRegex.containsMatchIn(t) && !negatedConfirmedCueRegex.containsMatchIn(t)
            val hasWithdrawal = hasWithdrawalCue(t)
            val hasAssignment = commitmentActionRegex.containsMatchIn(t)
            val facts = extractFactsFromText(t, isSource = true)
            val hasDeadlineWithVerb = (facts.weeks.isNotEmpty() || facts.dates.isNotEmpty() || facts.clocks.isNotEmpty()) &&
                actionVerbForEmptyGuardRegex.containsMatchIn(t)
            hasDecision || hasWithdrawal || hasAssignment || hasDeadlineWithVerb
        }
    }

    private fun combinedText(u: UtteranceEntity): String = listOf(
        u.danishRaw,
        u.danishCorrected,
        u.chineseTranslation,
        u.refinedTranslation
    ).filter { it.isNotBlank() }.joinToString("\n")

    private fun matchesOwnerName(candidate: String, owner: String): Boolean {
        val c = candidate.trim()
        val o = owner.trim()
        if (c.isEmpty() || o.isEmpty()) return false
        return c.equals(o, ignoreCase = true)
    }

    private fun matchesOwnerOrPossessiveInText(text: String, owner: String): Boolean {
        if (matchesOwnerInText(text, owner)) return true
        val o = owner.trim()
        if (o.length < 2 || o.any { it in '\u4e00'..'\u9fff' }) return false
        return Regex("""(?iu)(?<![A-Za-zÀ-ÿÆØÅæøå0-9_])${Regex.escape(o)}(?:'s|’s|s)(?![A-Za-zÀ-ÿÆØÅæøå0-9_])""")
            .containsMatchIn(text)
    }

    private fun matchesOwnerInText(text: String, owner: String): Boolean {
        val o = owner.trim()
        if (o.isEmpty()) return false
        return if (o.any { it in '\u4e00'..'\u9fff' || (it.code > 0x7F && !it.isLetter()) }) {
            text.contains(o, ignoreCase = true)
        } else {
            val regex = Regex("""(?iu)(?<![A-Za-zÀ-ÿÆØÅæøå0-9_])${Regex.escape(o)}(?![A-Za-zÀ-ÿÆØÅæøå0-9_])""")
            regex.containsMatchIn(text)
        }
    }

    private fun hasWithdrawalCue(text: String): Boolean =
        withdrawalCueRegex.containsMatchIn(
            taskCompletionIdiomRegex.replace(
                antiCancellationClarificationRegex.replace(
                    withdrawalReversalRegex.replace(text, " "),
                    " "
                ),
                " "
            )
        )

    private fun hasCompoundHeadOverlap(
        itemSalientRaw: String,
        itemTokens: Set<String>,
        laterText: String
    ): Boolean {
        val laterWords = latinContentWordRegex.findAll(laterText.lowercase(Locale.ROOT))
            .map { normalizeCompoundHead(it.value) }
            .filter { it.length >= 5 }
            .toSet()
        if (laterWords.isEmpty()) return false
        val itemCandidates = buildSet {
            addAll(itemTokens)
            for (m in latinContentWordRegex.findAll(itemSalientRaw.lowercase(Locale.ROOT))) {
                add(normalizeCompoundHead(m.value))
            }
        }
        return itemCandidates.any { itemWord ->
            val cleanItem = normalizeCompoundHead(itemWord)
            laterWords.any { lw ->
                (cleanItem.length > lw.length && cleanItem.endsWith(lw)) ||
                    (lw.length > cleanItem.length && cleanItem.length >= 5 && lw.endsWith(cleanItem))
            }
        }
    }

    private fun normalizeCompoundHead(word: String): String {
        val lower = word.lowercase(Locale.ROOT)
        return when {
            lower.length >= 8 && lower.endsWith("erne") -> lower.dropLast(4)
            lower.length >= 7 && lower.endsWith("ene") -> lower.dropLast(3)
            lower.length >= 7 && (lower.endsWith("en") || lower.endsWith("et")) -> lower.dropLast(2)
            else -> lower
        }
    }

    private fun hasUnpivotedWithdrawalCue(text: String): Boolean {
        val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return false
        return lines.any { line ->
            val postPivot = stripLeadingDiscourseRefusalBeforeRevision(line)
            hasWithdrawalCue(postPivot)
        }
    }

    private fun isOpenQuestionLike(text: String): Boolean =
        text.trim().endsWith('?') || text.trim().endsWith('？') || openQuestionCueRegex.containsMatchIn(text)

    private fun isTentativeOnly(text: String): Boolean {
        val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return false
        val clauses = lines.map { stripLeadingDiscourseRefusalBeforeRevision(it) }
        val hasEpistemicTentative = clauses.any { epistemicTentativeCueRegex.containsMatchIn(it) }
        val hasWeakDocNoun = clauses.any { weakDocumentNounCueRegex.containsMatchIn(it) }
        if (!hasEpistemicTentative && !hasWeakDocNoun) return false
        val hasConfirmed = clauses.any {
            confirmedCueRegex.containsMatchIn(it) && !negatedConfirmedCueRegex.containsMatchIn(it)
        }
        val hasDeontic = clauses.any { deonticProhibitionOrMandateRegex.containsMatchIn(it) }
        return if (hasEpistemicTentative) {
            !hasConfirmed
        } else {
            !hasConfirmed && !hasDeontic
        }
    }

    private fun detectVatState(text: String): VatInclusionState {
        val hasEx = vatExcludedRegex.containsMatchIn(text)
        val hasIn = vatIncludedRegex.containsMatchIn(text.let { vatExcludedRegex.replace(it, " ") })
        return when {
            hasEx && hasIn -> VatInclusionState.BOTH
            hasEx -> VatInclusionState.EXCLUDED
            hasIn -> VatInclusionState.INCLUDED
            else -> VatInclusionState.NONE
        }
    }

    private fun hasPredicateNegation(text: String): Boolean {
        val scrubbed = antiCancellationClarificationRegex.replace(
            vatExcludedRegex.replace(text, " "),
            " "
        )
        return predicateNegationRegex.containsMatchIn(scrubbed)
    }

    /**
     * Clause-level negation check for AFFIRMATIVE polarity alignment:
     * When a utterance starts with a brief discourse refusal answering a prior question
     * (e.g. "Nej, Nanna tager den i stedet...", "不够，改由Nanna接手...", "No, instead..."),
     * evaluate negation on the post-pivot revision clause rather than the leading refusal word.
     */
    private fun hasPredicateNegationForPolarity(text: String): Boolean {
        val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return false
        return lines.all { line ->
            val postPivot = stripLeadingDiscourseRefusalBeforeRevision(line)
            hasPredicateNegation(postPivot)
        }
    }

    private fun stripLeadingDiscourseRefusalBeforeRevision(clause: String): String {
        // 1. Check general contrastive handover pivot (e.g. "Nej, desværre ikke, men Karin tager opgaven...",
        //    "没有，可惜没空，不过Karin接下任务并改在12月18日测量。", "No, he can't, but Anna takes over...").
        //    Only shift to the post-pivot clause when the post-pivot clause itself contains an affirmative
        //    handover/reassignment/reschedule cue AND does NOT contain predicate negation.
        val pivotMatch = contrastivePivotRegex.findAll(clause).lastOrNull()
        if (pivotMatch != null) {
            val postPivot = clause.substring(pivotMatch.range.last + 1).trim()
            if (postPivot.isNotEmpty() &&
                affirmativeRevisionPivotRegex.containsMatchIn(postPivot) &&
                !hasPredicateNegation(postPivot)
            ) {
                return postPivot
            }
        }
        // 2. Fall back to leading discourse refusal word stripping.
        val m = leadingDiscourseRefusalRegex.find(clause) ?: return clause
        val remainder = clause.substring(m.range.last + 1).trim()
        if (remainder.isEmpty()) return clause
        return if (affirmativeRevisionPivotRegex.containsMatchIn(remainder)) remainder else clause
    }

    private fun extractFactsFromUtterances(utterances: List<UtteranceEntity>): FactSet {
        val amounts = mutableSetOf<NormalizedAmount>()
        val percentages = mutableSetOf<BigDecimal>()
        val clocks = mutableSetOf<NormalizedClock>()
        val weeks = mutableSetOf<Int>()
        val dates = mutableSetOf<NormalizedDate>()
        val bare = mutableSetOf<BigDecimal>()

        for (u in utterances) {
            val variants = listOf(u.danishRaw, u.danishCorrected, u.chineseTranslation, u.refinedTranslation)
                .filter { it.isNotBlank() }
                .distinct()
            for (v in variants) {
                val f = extractFactsFromText(v, isSource = true)
                amounts += f.amounts
                percentages += f.percentages
                clocks += f.clocks
                weeks += f.weeks
                dates += f.dates
                bare += f.bareNumbers
            }
        }
        return FactSet(amounts, percentages, clocks, weeks, dates, bare)
    }

    private fun extractFactsFromSummaryText(text: String): FactSet =
        extractFactsFromText(text, isSource = false)

    private fun extractFactsFromText(text: String, isSource: Boolean): FactSet {
        val amounts = mutableSetOf<NormalizedAmount>()
        val percentages = mutableSetOf<BigDecimal>()
        val clocks = mutableSetOf<NormalizedClock>()
        val weeks = mutableSetOf<Int>()
        val dates = mutableSetOf<NormalizedDate>()
        val bare = mutableSetOf<BigDecimal>()

        val masked = StringBuilder(text)
        fun maskRange(range: IntRange) {
            for (i in range.first.coerceAtLeast(0)..range.last.coerceAtMost(masked.lastIndex)) {
                masked[i] = ' '
            }
        }

        // 1. Reuse core-danish-nlp entities for Danish clock traps, ISO weeks, and dates
        val refDate = LocalDate.of(2026, 1, 1)
        val entities = DanishEntityEngine.extractEntities(text, referenceDate = refDate)
        for (entity in entities) {
            when (entity.type) {
                EntityType.TIME -> {
                    val parsed = parseNormalizedClockFromDisplay(entity.normalizedDisplay, entity.rawDanish)
                    clocks += parsed
                    maskRange(entity.startIndex until entity.endIndex)
                }
                EntityType.WEEK_UGE -> {
                    val w = weekNumFromRegex.find(entity.normalizedDisplay)?.groupValues?.get(1)?.toIntOrNull()
                    if (w != null && w in 1..53) {
                        weeks += w
                        maskRange(entity.startIndex until entity.endIndex)
                    }
                }
                EntityType.DATE -> {
                    val parsedDate = parseDateFromDanishEntity(entity.rawDanish)
                    if (parsedDate != null) {
                        dates += parsedDate
                        maskRange(entity.startIndex until entity.endIndex)
                    }
                }
                else -> Unit
            }
        }

        // 1b. Additional explicit clock patterns (24h, HH:MM, kl. HH.MM, Chinese X点Y分/半)
        val afterEntitiesClock = masked.toString()
        for (m in explicit24hClockRegex.findAll(afterEntitiesClock)) {
            val h = m.groupValues[1].toIntOrNull() ?: continue
            val min = m.groupValues[2].toIntOrNull() ?: continue
            if (h in 0..23 && min in 0..59) {
                clocks += NormalizedClock(h, min)
                if (isSource && h in 1..11 && !hasExplicitAmPmCue(afterEntitiesClock, m.range)) {
                    clocks += NormalizedClock(h + 12, min)
                }
                maskRange(m.range)
            }
        }
        val after24hClock = masked.toString()
        for (m in chineseClockRegex.findAll(after24hClock)) {
            val period = m.groupValues[1]
            val hourRaw = m.groupValues[2]
            val minRaw = m.groupValues[3]
            val halfFlag = m.groupValues[4]
            val hVal = parseArabicOrChineseInt(hourRaw) ?: continue
            val minVal = when {
                halfFlag == "半" -> 30
                minRaw.isNotBlank() -> parseArabicOrChineseInt(minRaw) ?: continue
                else -> 0
            }
            if (hVal !in 0..24 || minVal !in 0..59) continue
            val normalizedHour = hVal % 24
            when {
                period in setOf("下午", "晚上", "傍晚") && normalizedHour in 1..11 -> {
                    clocks += NormalizedClock(normalizedHour + 12, minVal)
                }
                period in setOf("上午", "早上", "凌晨", "清晨") && normalizedHour in 0..12 -> {
                    clocks += NormalizedClock(if (normalizedHour == 12) 0 else normalizedHour, minVal)
                }
                period == "中午" -> {
                    clocks += NormalizedClock(if (normalizedHour in 1..2) normalizedHour + 12 else normalizedHour, minVal)
                }
                normalizedHour in 13..23 || normalizedHour == 0 -> {
                    clocks += NormalizedClock(normalizedHour, minVal)
                }
                isSource -> {
                    clocks += NormalizedClock(normalizedHour, minVal)
                    if (normalizedHour in 1..11) {
                        clocks += NormalizedClock(normalizedHour + 12, minVal)
                    }
                }
                else -> {
                    // Bare 12h clock in summary without period: keep exact value as-is so 03:30 matches {03:30, 15:30}
                    clocks += NormalizedClock(normalizedHour, minVal)
                }
            }
            maskRange(m.range)
        }

        // 2. ISO Calendar weeks (reuse DanishCalendarWeek + Chinese/English patterns)
        val afterClocks = masked.toString()
        for (wm in DanishCalendarWeek.find(afterClocks)) {
            if (wm.valid && wm.number in 1..53) {
                weeks += wm.number
                maskRange(wm.range)
            }
        }
        val afterDaWeeks = masked.toString()
        for (m in zhOrEnWeekRegex.findAll(afterDaWeeks)) {
            val rawNum = m.groupValues[1].ifBlank { m.groupValues[2] }.ifBlank { m.groupValues[3] }
            val wk = parseArabicOrChineseInt(rawNum) ?: continue
            if (wk in 1..53) {
                weeks += wk
                maskRange(m.range)
            }
        }

        // 3. Dates (ISO YYYY-MM-DD, Chinese M月D日/号, Danish D. month, D/M)
        val afterWeeks = masked.toString()
        for (m in isoDateRegex.findAll(afterWeeks)) {
            val year = m.groupValues[1].toBigDecimalOrNull()
            val month = m.groupValues[2].toIntOrNull()
            val day = m.groupValues[3].toIntOrNull()
            if (month != null && day != null && month in 1..12 && day in 1..31) {
                dates += NormalizedDate(month, day)
                if (year != null) bare += year.stripTrailingZeros()
                maskRange(m.range)
            }
        }
        val afterIsoDate = masked.toString()
        for (m in zhDateRegex.findAll(afterIsoDate)) {
            val month = parseArabicOrChineseInt(m.groupValues[1]) ?: continue
            val day = parseArabicOrChineseInt(m.groupValues[2]) ?: continue
            if (month in 1..12 && day in 1..31) {
                dates += NormalizedDate(month, day)
                maskRange(m.range)
            }
        }
        val afterZhDate = masked.toString()
        for (m in daMonthDateRegex.findAll(afterZhDate)) {
            val day = m.groupValues[1].toIntOrNull() ?: continue
            val month = danishMonthMap[m.groupValues[2].lowercase(Locale.US)] ?: continue
            if (day in 1..31) {
                dates += NormalizedDate(month, day)
                m.groupValues[3].toBigDecimalOrNull()?.let { bare += it.stripTrailingZeros() }
                maskRange(m.range)
            }
        }
        val afterDaMonthDate = masked.toString()
        for (m in daSlashDateRegex.findAll(afterDaMonthDate)) {
            val day = m.groupValues[1].toIntOrNull() ?: continue
            val month = m.groupValues[2].toIntOrNull() ?: continue
            if (month in 1..12 && day in 1..31) {
                dates += NormalizedDate(month, day)
                maskRange(m.range)
            }
        }

        // 4. Percentages
        val afterDates = masked.toString()
        for (m in numericPercentRegex.findAll(afterDates)) {
            val value = parseFlexibleNumber(m.groupValues[1]) ?: continue
            percentages += value.normalizeDecimal()
            if (isSource) bare += value.normalizeDecimal()
            maskRange(m.range)
        }
        val afterNumPct = masked.toString()
        for (m in zhPercentRegex.findAll(afterNumPct)) {
            val value = parseChineseOrArabicDecimal(m.groupValues[1]) ?: continue
            percentages += value.normalizeDecimal()
            if (isSource) bare += value.normalizeDecimal()
            maskRange(m.range)
        }
        val afterZhPct = masked.toString()
        for (m in daWordPercentRegex.findAll(afterZhPct)) {
            val value = DanishNumberParser.parseSingleDanishWord(m.groupValues[1])?.toBigDecimal() ?: continue
            percentages += value.normalizeDecimal()
            if (isSource) bare += value.normalizeDecimal()
            maskRange(m.range)
        }

        // 5. Amounts with currency
        val afterPct = masked.toString()
        for (m in prefixCurrencyAmountRegex.findAll(afterPct)) {
            val curr = normalizeCurrency(m.groupValues[1]) ?: continue
            val baseVal = parseFlexibleNumber(m.groupValues[2]) ?: continue
            val mult = scaleMultiplier(m.groupValues[3])
            val total = baseVal.multiply(mult).normalizeDecimal()
            amounts += NormalizedAmount(curr, total)
            if (isSource) {
                bare += total
                if (curr == "ORE") amounts += NormalizedAmount("DKK", total.divide(BigDecimal(100)).normalizeDecimal())
            }
            maskRange(m.range)
        }
        val afterPrefixAmt = masked.toString()
        for (m in suffixCurrencyAmountRegex.findAll(afterPrefixAmt)) {
            val rawNum = m.groupValues[1]
            val scale = m.groupValues[2]
            val currToken = m.groupValues[3]
            val curr = normalizeCurrency(currToken) ?: continue
            val baseVal = parseFlexibleNumber(rawNum) ?: continue
            val mult = scaleMultiplier(scale)
            val total = baseVal.multiply(mult).normalizeDecimal()
            amounts += NormalizedAmount(curr, total)
            if (isSource) {
                bare += total
                if (curr == "ORE") amounts += NormalizedAmount("DKK", total.divide(BigDecimal(100)).normalizeDecimal())
            }
            maskRange(m.range)
        }
        val afterSuffixAmt = masked.toString()
        for (m in wordCurrencyAmountRegex.findAll(afterSuffixAmt)) {
            val phrase = m.groupValues[1].trim()
            val curr = normalizeCurrency(m.groupValues[2]) ?: continue
            val parsed = parseChineseOrDanishAmount(phrase) ?: continue
            val total = parsed.normalizeDecimal()
            amounts += NormalizedAmount(curr, total)
            if (isSource) {
                bare += total
                if (curr == "ORE") amounts += NormalizedAmount("DKK", total.divide(BigDecimal(100)).normalizeDecimal())
            }
            maskRange(m.range)
        }

        // 6. Remaining standalone / unit numbers
        val afterAmt = masked.toString()
        for (m in standaloneArabicNumberRegex.findAll(afterAmt)) {
            val baseVal = parseFlexibleNumber(m.groupValues[1]) ?: continue
            val mult = scaleMultiplier(m.groupValues[2])
            val total = baseVal.multiply(mult).normalizeDecimal()
            bare += total
            maskRange(m.range)
        }
        val afterArabic = masked.toString()
        for (m in danishCompoundNumberRegex.findAll(afterArabic)) {
            val parsed = DanishNumberParser.parseSingleDanishWord(m.value)?.toBigDecimal() ?: continue
            bare += parsed.normalizeDecimal()
            maskRange(m.range)
        }
        val afterDaWords = masked.toString()
        for (m in chineseQuantityNumberRegex.findAll(afterDaWords)) {
            val numRaw = m.groupValues[1].ifEmpty { m.groupValues[3] }
            val unit = m.groupValues[2].ifEmpty { m.groupValues[4] }
            if (numRaw == "一" && unit in ignoredOneUnits) continue
            val parsed = parseChineseDecimal(numRaw) ?: continue
            bare += parsed.normalizeDecimal()
            maskRange(m.range)
        }

        return FactSet(amounts, percentages, clocks, weeks, dates, bare)
    }

    private fun parseNormalizedClockFromDisplay(display: String, rawDanish: String): Set<NormalizedClock> {
        val m = explicit24hClockRegex.find(display) ?: return emptySet()
        val h = m.groupValues[1].toIntOrNull() ?: return emptySet()
        val min = m.groupValues[2].toIntOrNull() ?: return emptySet()
        if (h !in 0..23 || min !in 0..59) return emptySet()
        val out = mutableSetOf(NormalizedClock(h, min))
        val isHalvOrKvart = rawDanish.contains("halv", ignoreCase = true) ||
            rawDanish.contains("kvart", ignoreCase = true)
        if (isHalvOrKvart) {
            out += NormalizedClock((h + 12) % 24, min)
            if (h in 1..12) out += NormalizedClock(h % 12, min)
        }
        return out
    }

    private fun parseDateFromDanishEntity(raw: String): NormalizedDate? {
        daMonthDateRegex.find(raw)?.let { m ->
            val day = m.groupValues[1].toIntOrNull() ?: return null
            val month = danishMonthMap[m.groupValues[2].lowercase(Locale.US)] ?: return null
            if (day in 1..31) return NormalizedDate(month, day)
        }
        daSlashDateRegex.find(raw)?.let { m ->
            val day = m.groupValues[1].toIntOrNull() ?: return null
            val month = m.groupValues[2].toIntOrNull() ?: return null
            if (month in 1..12 && day in 1..31) return NormalizedDate(month, day)
        }
        return null
    }

    private fun hasExplicitAmPmCue(text: String, range: IntRange): Boolean {
        val prefix = text.substring((range.first - 6).coerceAtLeast(0), range.first)
        return amPmCueRegex.containsMatchIn(prefix)
    }

    private fun normalizeCurrency(raw: String): String? = when (raw.lowercase(Locale.US).trim()) {
        "kr", "kr.", "kroner", "dkk", "克朗", "丹麦克朗" -> "DKK"
        "øre" -> "ORE"
        "eur", "euro", "€", "欧元" -> "EUR"
        "usd", "$", "美元" -> "USD"
        "cny", "rmb", "¥", "￥", "人民币", "元", "块" -> "CNY"
        else -> null
    }

    private fun scaleMultiplier(scale: String): BigDecimal = when (scale.lowercase(Locale.US).trim()) {
        "k", "千", "tusind", "tusinde" -> BigDecimal(1_000)
        "万" -> BigDecimal(10_000)
        "m", "mio", "mio.", "million", "millioner" -> BigDecimal(1_000_000)
        "亿" -> BigDecimal(100_000_000)
        "mia", "mia.", "milliard", "milliarder" -> BigDecimal(1_000_000_000)
        else -> BigDecimal.ONE
    }

    private fun parseFlexibleNumber(raw: String): BigDecimal? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        val normalized = when {
            Regex("""^\d{1,3}(?:\.\d{3})+(?:,\d{1,2})?$""").matches(s) ->
                s.replace(".", "").replace(",", ".")
            Regex("""^\d{1,3}(?:,\d{3})+(?:\.\d{1,2})?$""").matches(s) ->
                s.replace(",", "")
            Regex("""^\d+,\d{1,2}$""").matches(s) ->
                s.replace(",", ".")
            Regex("""^\d+(?:\.\d{1,2})?$""").matches(s) -> s
            else -> return null
        }
        return normalized.toBigDecimalOrNull()
    }

    private fun parseChineseOrDanishAmount(phrase: String): BigDecimal? {
        if (phrase.any { it in "零〇一二三四五六七八九十百千万亿两壹贰叁肆伍陆柒捌玖拾佰仟点" }) {
            return parseChineseDecimal(phrase)
        }
        return DanishNumberParser.parsePhrase(phrase)?.let { BigDecimal.valueOf(it) }
    }

    private fun parseArabicOrChineseInt(raw: String): Int? {
        raw.toIntOrNull()?.let { return it }
        val dec = parseChineseDecimal(raw) ?: return null
        return if (dec.stripTrailingZeros().scale() <= 0) dec.toInt() else null
    }

    private fun parseChineseOrArabicDecimal(raw: String): BigDecimal? =
        parseFlexibleNumber(raw) ?: parseChineseDecimal(raw)

    private fun parseChineseDecimal(raw: String): BigDecimal? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        val parts = s.split('点')
        if (parts.size > 2) return null
        val intPart = parseChineseInteger(parts[0]) ?: return null
        if (parts.size == 1) return intPart
        val fracStr = parts[1].map { ch -> zhDigitMap[ch] ?: return null }.joinToString("")
        return BigDecimal("${intPart.toPlainString()}.$fracStr")
    }

    private fun parseChineseInteger(raw: String): BigDecimal? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        var total = 0L
        var section = 0L
        var current = 0L
        var seenAny = false
        for (ch in s) {
            val digit = zhDigitMap[ch]
            if (digit != null) {
                current = digit.toLong()
                seenAny = true
                continue
            }
            when (ch) {
                '十', '拾' -> {
                    section += (if (current == 0L) 1L else current) * 10L
                    current = 0L
                    seenAny = true
                }
                '百', '佰' -> {
                    section += (if (current == 0L) 1L else current) * 100L
                    current = 0L
                    seenAny = true
                }
                '千', '仟' -> {
                    section += (if (current == 0L) 1L else current) * 1000L
                    current = 0L
                    seenAny = true
                }
                '万' -> {
                    val block = section + current
                    total += (if (block == 0L) 1L else block) * 10_000L
                    section = 0L
                    current = 0L
                    seenAny = true
                }
                '亿' -> {
                    val block = section + current
                    total += (if (block == 0L) 1L else block) * 100_000_000L
                    section = 0L
                    current = 0L
                    seenAny = true
                }
                else -> return null
            }
        }
        if (!seenAny) return null
        return BigDecimal.valueOf(total + section + current)
    }

    private fun BigDecimal.normalizeDecimal(): BigDecimal {
        val stripped = this.stripTrailingZeros()
        return if (stripped.compareTo(BigDecimal.ZERO) == 0) BigDecimal.ZERO else BigDecimal(stripped.toPlainString())
    }

    private val zhDigitMap = mapOf(
        '零' to 0, '〇' to 0,
        '一' to 1, '壹' to 1,
        '二' to 2, '两' to 2, '贰' to 2,
        '三' to 3, '叁' to 3,
        '四' to 4, '肆' to 4,
        '五' to 5, '伍' to 5,
        '六' to 6, '陆' to 6,
        '七' to 7, '柒' to 7,
        '八' to 8, '捌' to 8,
        '九' to 9, '玖' to 9
    )

    private val danishMonthMap = mapOf(
        "januar" to 1, "january" to 1, "jan" to 1,
        "februar" to 2, "february" to 2, "feb" to 2,
        "marts" to 3, "march" to 3, "mar" to 3,
        "april" to 4, "apr" to 4,
        "maj" to 5, "may" to 5,
        "juni" to 6, "june" to 6, "jun" to 6,
        "juli" to 7, "july" to 7, "jul" to 7,
        "august" to 8, "aug" to 8,
        "september" to 9, "sep" to 9, "sept" to 9,
        "oktober" to 10, "october" to 10, "okt" to 10, "oct" to 10,
        "november" to 11, "nov" to 11,
        "december" to 12, "dec" to 12
    )

    private val ignoredOneUnits = setOf("个", "项", "条", "次", "点", "些", "样", "般", "定", "致", "起", "并")

    private val weekNumFromRegex = Regex("""(\d{1,2})""")
    private val explicit24hClockRegex = Regex("""(?<!\d)([01]?\d|2[0-3])[:：]([0-5]\d)(?!\d)""")
    private val chineseClockRegex = Regex(
        """(上午|早上|凌晨|清晨|中午|下午|晚上|傍晚)?([01]?\d|2[0-3]|[零〇一二两三四五六七八九十]{1,3})\s*点(?:\s*(\d{1,2}|[零〇一二三四五六七八九十]{1,3})\s*分?|(半))?"""
    )
    private val amPmCueRegex = Regex("""(上午|早上|凌晨|清晨|中午|下午|晚上|傍晚|am|pm)""", RegexOption.IGNORE_CASE)
    private val zhOrEnWeekRegex = Regex(
        """第\s*([0-9]{1,2}|[一二三四五六七八九十]{1,3})\s*周|(?<![\p{L}\p{N}])week\s+([0-9]{1,2})\b|(?<![为期持续长达每前后过这下上两三四])([0-9]{1,2})\s*周(?![内后前])""",
        RegexOption.IGNORE_CASE
    )
    private val isoDateRegex = Regex("""(?<!\d)(20\d{2})[-/](\d{1,2})[-/](\d{1,2})(?!\d)""")
    private val zhDateRegex = Regex("""(\d{1,2}|[一二三四五六七八九十]{1,3})\s*月\s*(\d{1,2}|[一二三四五六七八九十]{1,3})\s*[日号]""")
    private val daMonthDateRegex = Regex(
        """(?iu)\b(?:d\.\s*|den\s+)?(\d{1,2})\.?\s+(januar|january|jan|februar|february|feb|marts|march|mar|april|apr|maj|may|juni|june|jun|juli|july|jul|august|aug|september|sept?|oktober|october|okt|oct|november|nov|december|dec)(?:\s+(\d{4}))?\b"""
    )
    private val daSlashDateRegex = Regex("""(?<!\d)(\d{1,2})/(\d{1,2})(?!\d)""")
    private val numericPercentRegex = Regex(
        """(?iu)(\d{1,3}(?:[.,]\d{1,2})?)\s*(?:%|pct\.?|procent\b)"""
    )
    private val zhPercentRegex = Regex("""百分之([零〇一二三四五六七八九十百点]+|\d+(?:\.\d+)?)""")
    private val daWordPercentRegex = Regex("""(?iu)\b([a-zæøåé]+(?:og[a-zæøå]+)?)\s+procent\b""")

    private const val NUM_PATTERN = """\d{1,3}(?:\.\d{3})+(?:,\d{1,2})?|\d{1,3}(?:,\d{3})+(?:\.\d{1,2})?|\d+(?:[.,]\d{1,2})?"""
    private const val SCALE_PATTERN = """(?:tusind|tusinde|million|millioner|mio\.?|milliard|milliarder|mia\.?|k|m|万|千|亿)"""

    private val prefixCurrencyAmountRegex = Regex(
        """(?iu)(?<![\p{L}\p{N}])(dkk|kr\.?|eur|€|usd|\$|cny|rmb|¥|￥)\s*($NUM_PATTERN)(?:\s*($SCALE_PATTERN))?(?![\p{L}\d])"""
    )
    private val suffixCurrencyAmountRegex = Regex(
        """(?iu)(?<![\d.,])($NUM_PATTERN)(?:\s*($SCALE_PATTERN))?\s*(kr\.?(?!\p{L})|kroner\b|dkk\b|øre\b|eur\b|euro\b|€|usd\b|\$|cny\b|rmb\b|人民币|丹麦克朗|克朗|欧元|美元|(?<![美欧港澳台新日韩加])元|块)"""
    )
    private val wordCurrencyAmountRegex = Regex(
        """(?iu)([零〇一二两三四五六七八九十百千万亿壹贰叁肆伍陆柒捌玖拾佰仟点]+|[a-zæøåé]+(?:\s+[a-zæøåé]+){0,4})\s*(kr\.?(?!\p{L})|kroner\b|dkk\b|øre\b|eur\b|euro\b|usd\b|人民币|丹麦克朗|克朗|欧元|美元|(?<![美欧港澳台新日韩加])元|块)"""
    )
    private val standaloneArabicNumberRegex = Regex(
        """(?<![\d.,a-zA-Z])($NUM_PATTERN)(?:\s*($SCALE_PATTERN))?(?![\d])"""
    )
    private val danishCompoundNumberRegex = Regex(
        """(?iu)\b(?:[a-zæøåé]+og(?:tyve|tredive|fyrre|halvtreds|tres|halvfjerds|firs|halvfems)|halvtreds|halvfjerds|halvfems|fyrretyve|halvanden|halvtredje)\b"""
    )
    private val chineseQuantityNumberRegex = Regex(
        """([零〇一二两三四五六七八九十百千万亿]{2,})(天|日|周|月|年|小时|分钟|秒|件|台|套|箱|人|名|位|家|次|倍|吨|公斤|克|米|公里|千米|升|页|个|项|条)?|([一二两三四五六七八九])(天|日|周|月|年|小时|分钟|秒|件|台|套|箱|人|名|位|家|次|倍|吨|公斤|克|米|公里|千米|升|页|个|项|条)"""
    )

    private val vatExcludedRegex = Regex(
        """(?iu)(?:\b(?:ex\.?|ekskl\.?|excl\.?|excluding|uden)\s*(?:moms|vat)\b|不含增值税|不含税|未含税|除税)"""
    )
    private val vatIncludedRegex = Regex(
        """(?iu)(?:\b(?:inkl\.?|incl\.?|including|med)\s*(?:moms|vat)\b|含增值税|包含增值税|含税)"""
    )
    private val predicateNegationRegex = Regex(
        """(?iu)(?:\b(?:ikke(?:\s+må)?|må\s+ikke|skal\s+ikke|aldrig|ingen|intet|ingenting|hverken|næppe|ej|afviser|afvist|afslår|afslået|forbudt|nej|not|never|no|none|neither|reject(?:ed)?|refuse(?:d)?|decline(?:d)?|cannot|can't|won't|don't|doesn't|didn't|must\s+not|may\s+not|shall\s+not|forbidden\s+to)\b|不得|不准|不允许|严禁|无权|不用|不批准|不同意|不接受|不确认|不支持|不通过|不执行|不采用|不包含|不含|不包括|不承担|不负责|不会|不能|不可|不予|不是|并非|并未|没有|没批准|没同意|没通过|未批准|未同意|未通过|未确认|未包含|未能|绝不|决不|拒绝|反对|否认|禁止|免除|无需|不必|否决)"""
    )
    private val leadingDiscourseRefusalRegex = Regex(
        """(?iu)^\s*(?:nej|ikke\s+endnu|no|not\s+yet|nope|还没有|还没|尚未|暂未|暂时没有|不够|不行|不是|来不及|没时间|不)(?:\s*[,，、.。;；!！]|\s+)"""
    )
    private val contrastivePivotRegex = Regex(
        """(?iu)(?:(?<![A-Za-zÀ-ÿÆØÅæøå0-9_])(?:men|dog|så|but|however)(?![A-Za-zÀ-ÿÆØÅæøå0-9_])|不过|但是|但|而是)"""
    )
    private val affirmativeRevisionPivotRegex = Regex(
        """(?iu)(?:\b(?:i\s+stedet|overtager|overtage|tager\s+(?:opgaven|over|den|det)|instead|takes?\s+(?:over|the\s+task)|reassigned|rescheduled)\b|改由|改为|改成|改在|调整为|换成|转由|接手|接下)"""
    )
    private val taskCompletionIdiomRegex = Regex(
        """(?iu)(?:\b(?:lukk(?:er|e|et)|afslut(?:ter|te|tet))\s+(?:den|det|opgaven|denne\s+opgave)\s+(?:inden\s+fristen|i\s+tide|til\s+tiden|som\s+aftalt|på\s+plads)\b|\b(?:close(?:s|d)?|wrap(?:s|ped)?\s+up)\s+(?:it|that|this|the\s+task)(?:\s+out)?\s+(?:before\s+the\s+deadline|on\s+time|in\s+time|by\s+then)\b|(?:在截止(?:时间|日期)?前|按期|按时|如期)(?:完成|结项|关闭|收尾))"""
    )
    private val antiCancellationClarificationRegex = Regex(
        """(?iu)(?:(?:并非|并不是|不是|绝不是|绝非|不算)(?:取消|作废|撤回|撤销|放弃|终止)|\b(?:ikke|ej)\s+(?:en\s+)?(?:aflysning|annullering|tilbagetrækning|aflyst|annulleret|droppet)\b|\b(?:not|never)\s+(?:a\s+)?(?:cancellation|withdrawal|cancelled|canceled|withdrawn|dropped|scrapped)\b)"""
    )
    private val multiWordLocationPhraseRegex = Regex(
        """(?u)\b(?:[Aa]t|[Ii]n|[Tt]o|[Ff]rom|[Ii]|[Pp]å|[Vv]ed|[Ff]ra)\s+(?:the\s+)?([A-ZÆØÅ][a-zæøåé-]+(?:\s+[A-ZÆØÅ][a-zæøåé-]+)+)"""
    )
    private val zhClauseCommitmentOwnerRegex = Regex(
        """^(?:(?:并于|并在|于|在)?(?:\d{1,2}月\d{1,2}[日号]|同一天|当天|同日|该日|周[一二三四五六日天]|下周[一二三四五六日天]?|本周[一二三四五六日天]?)?\s*)([\u4e00-\u9fff]{2,3}?)(?=(?:\s*(?:于|在)?(?:\d{1,2}月\d{1,2}[日号]|同一天|当天|同日|该日|周[一二三四五六日天]|下周[一二三四五六日天]?|本周[一二三四五六日天]?)?\s*)?(?:在|于|将|也|同样|同时|负责|接手|承担|测试|检查|校验|校准|更换|检修|维修|完成|处理|提交|发送|确认|安装|清理|冲洗|刷漆|签发|签署|复核|验收|调试|部署|升级|修复|巡检|配置|保养|核验|排查|联系|落实|交付|安排|更新|测量|上传|分享|预订|归档|通知|核对|起草))"""
    )
    private val zhPassiveClausePrefixRegex = Regex(
        """^(?:并|且|同时|另外|然后)?\s*(?:抄送|知会|通知|告知|提醒|转告|发给|发送给|交给)"""
    )
    private val latinPassiveClausePrefixRegex = Regex(
        """(?iu)^\s*(?:cc|copy|notify|inform|alert|remind|tell|ask|send\s+(?:a\s+)?copy\s+to|informer|underret|giv\s+besked\s+til)\b"""
    )
    private val latinClauseSvoOwnerRegex = Regex(
        """(?u)^\s*(?:(?i:den|d\.|on|by|at|in|samme\s+dag|same\s+day|meanwhile|then|also|samtidig)\s+(?:(?i:the)\s+)?(?:\d{1,2}\.?\s+[A-Za-zæøåé]+|[A-Za-zæøåé]+\s+\d{1,2}|(?i:same\s+day|dag))\s*,?\s*)?([A-ZÆØÅ][a-zæøåé]{2,20})\s+(?:(?i:skal|vil|will|shall|also|også|samme\s+dag|same\s+day)\s+)?([a-zæøåé]{3,24})\b"""
    )
    private val danishClauseV2OwnerRegex = Regex(
        """(?u)^\s*(?:(?i:den|d\.|i|på|om|inden|før|samme\s+dag|samtidig|derefter|så)\s+(?:(?:\d{1,2}\.?\s+[A-Za-zæøåé]+)|(?:[a-zæøåé]+\s+){0,2}[a-zæøåé]+)\s+)?([a-zæøåé]{3,24})\s+([A-ZÆØÅ][a-zæøåé]{2,20})(?=\s+(?!(?i:i|på|ved|fra|til|af|med|om|og|eller|den|det|de|at|som|for|er|var|blev|ikke)\b)[a-zæøåé]{2,})"""
    )
    private val zhNonOwnerPrefixes = setOf(
        "我们", "你们", "他们", "大家", "团队", "公司", "对方", "部门", "双方", "各方", "人员",
        "项目", "计划", "方案", "任务", "工作", "会议", "合同",
        "预算", "报告", "设备", "测试", "系统", "同时", "另外", "然后", "随后", "接着", "并", "且",
        "改为", "改由", "改在", "改到", "调整", "推迟", "提前", "延期", "还是", "仍按", "保持",
        "取消", "撤回", "撤销", "保留", "继续", "重新", "最新", "原定", "原本", "已经", "刚说",
        "同一天", "当天", "同日", "该日", "抄送", "知会", "通知", "告知", "提醒"
    )
    private val withdrawalReversalRegex = Regex(
        """(?iu)(?:(?:撤回|撤销|取消|收回)(?:此前的?|原先的?|原来的?|该)?(?:取消|撤回|撤销|作废)|\b(?:annuller\w*|aflys\w*|ophæv\w*|træk\w*)\s+(?:den\s+|en\s+)?(?:aflysning\w*|annullering\w*)(?:\s+tilbage)?\b|\b(?:cancel|revoke|retract|undo|reverse|lift)\w*\s+(?:the\s+|that\s+|this\s+)?(?:cancellation|withdrawal|revocation)\b)"""
    )
    private val colloquialPronounWithdrawalRegex = Regex(
        """(?iu)(?:\b(?:glem\s+det(?:\s+bare)?|drop(?:pe|per|pede|pet)?\s+(?:det|den)(?:\s+bare)?|lad(?:er)?\s+(?:den|det)\s+(?:bare\s+)?(?:falde|ligge)|allerede\s+(?:hentet|ordner\s+sig|ordnet|løst|udført|fikset)|(?:tog|har\s+tag\w*)\s+allerede\b.{0,25}\bmed|parker(?:er|e|et)?\s+(?:vi\s+|jeg\s+|man\s+)?(?:den|det|planen|ideen|forslaget|projektet|sagen)|lukk(?:er|e|et)?\s+(?:vi\s+)?(?:sagen|den|det|planen|projektet)|lægg(?:er|e)\s+(?:vi\s+)?(?:.{0,40})\b(?:i\s+skuffen|på\s+hylden|død|til\s+side)|tag(?:er|e)\s+(?:vi\s+)?(?:.{0,40})\b(?:af\s+(?:listen|bordet|dagsordenen)|ud\s+af\s+planen)|smid(?:er|e|t)?\s+(?:.{0,35})\b(?:i\s+(?:skraldespanden|skraldespand|papirkurven|affald\w*|skrald\w*)|ud)\b|i\s+(?:skraldespanden|papirkurven)|vink(?:er|e)\s+(?:vi\s+)?farvel\s+til|streg(?:er|e)\s+(?:vi\s+)?(?:den|det|planen|punktet|forslaget)|vi\s+skipper|skipper|dropper|forget\s+(?:it|about\s+it)|never\s+mind|we(?:'ll|\s+will)?\s+skip|shelv(?:e|ed|ing)\s+(?:it|the\s+(?:plan|idea|proposal|project))|park(?:ing|ed)?\s+(?:it|the\s+(?:plan|idea|proposal|project))|close\s+the\s+(?:case|matter)|take\s+.{0,30}\boff\s+the\s+(?:list|table|agenda)|put\s+.{0,30}\bon\s+the\s+shelf|(?:throw|toss|chuck|dump)\w*\s+(?:.{0,35})\b(?:in(?:to)?\s+the\s+(?:bin|trash|garbage|waste\s*basket)|away|out)\b|let(?:'s|\s+us)\s+(?:bin|trash|ditch|scrap|chuck|toss|axe|kill|drop)\b|(?:bin|trash|ditch|axe)\s+(?:that|the|this|our|my|it)\b|scrap\s+(?:it|that|this|the)\b|drop\s+(?:it|that|this)\b|kill\s+(?:it|that|this)\b|call\s+it\s+off|pull\s+the\s+plug)\b|那算了|彻底搁置|搁置并结案|搁置算了|无限期搁置|束之高阁|就此作罢|作罢|结案|打消|从清单.{0,6}(?:删掉|删除|移除)|移出清单|移出计划|扔进垃圾桶|丢进垃圾桶|扔掉|丢掉|废掉|毙掉|划掉|不再推进|不予推进|不再考虑|彻底放弃|告别.{0,8}计划|直接砍掉|砍掉|算了|不用.{0,8}了|不要.{0,6}了|不办了|不弄了|别.{0,6}了)"""
    )
    private val latinCapitalizedNameRegex = Regex("""(?<![A-Za-zÀ-ÿÆØÅæøå0-9_])([A-ZÆØÅ][a-zæøåé]{2,})(?![A-Za-zÀ-ÿÆØÅæøå0-9_])""")
    private val ignoredPronounWithdrawalWords = setOf(
        "nå", "glem", "det", "bare", "drop", "droppe", "dropper", "lad", "ved", "vi", "skipper", "forget", "never", "mind", "okay", "ok", "fint",
        "nej", "ja", "men", "så", "forstået", "well", "no", "yes", "actually", "sorry", "wait",
        "eller", "altså", "hør",
        "kommunen", "styrelsen", "myndigheden", "ledelsen", "direktionen", "bestyrelsen",
        "afdelingen", "kontoret", "forvaltningen", "ministeriet", "retten", "kunden", "leverandøren",
        "municipality", "council", "authority", "management", "board", "department", "office",
        "ministry", "court", "customer", "client", "vendor", "supplier", "government"
    )
    private val withdrawalCueRegex = Regex(
        """(?iu)(?:\b(?:trække\w*\b.{0,40}\btilbage|trukket\b.{0,40}\btilbage|annuller\w*|aflys\w*|drop(?:pe|per|pede|pet)?\s+(?:det|den)(?:\s+bare)?|dropp\w*|dropper|frafald\w*|opgiv\w*|skrot\w*|parker(?:er|e|et)?\s+(?:vi\s+|jeg\s+|man\s+)?(?:den|det|planen|ideen|forslaget|projektet|sagen)|lukk(?:er|e|et)?\s+(?:vi\s+)?(?:sagen|den|det|planen|projektet)|lægg(?:er|e)\s+(?:vi\s+)?(?:.{0,40})\b(?:i\s+skuffen|på\s+hylden|død|til\s+side)|tag(?:er|e)\s+(?:vi\s+)?(?:.{0,40})\b(?:af\s+(?:listen|bordet|dagsordenen)|ud\s+af\s+planen)|smid(?:er|e|t)?\s+(?:.{0,35})\b(?:i\s+(?:skraldespanden|skraldespand|papirkurven|affald\w*|skrald\w*)|ud)\b|i\s+(?:skraldespanden|papirkurven)|vink(?:er|e)\s+(?:vi\s+)?farvel\s+til|streg(?:er|e)?\s+(?:vi\s+)?(?:kun|bare|det|den|planen|punktet|forslaget)\b|glem\s+det(?:\s+bare)?|lad(?:er)?\s+(?:den|det)\s+(?:bare\s+)?(?:falde|ligge)|allerede\s+(?:hentet|ordner\s+sig|ordnet|løst|udført|fikset)|(?:tog|har\s+tag\w*)\s+allerede\b.{0,25}\bmed|vi\s+skipper|skipper|skip\s+it|forget\s+(?:it|about\s+it)|never\s+mind|alligevel\s+ikke|skal\s+ikke\s+(?:længere|alligevel)|behøver\s+ikke\s+(?:længere|alligevel)|ikke\s+længere|withdraw\w*|cancel\w*|revoke\w*|drop\w*|scrap\w*|shelv(?:e|ed|ing)\s+(?:it|the\s+(?:plan|idea|proposal|project))|park(?:ing|ed)?\s+(?:it|the\s+(?:plan|idea|proposal|project))|close\s+the\s+(?:case|matter)|take\s+.{0,30}\boff\s+the\s+(?:list|table|agenda)|put\s+.{0,30}\bon\s+the\s+shelf|(?:throw|toss|chuck|dump)\w*\s+(?:.{0,35})\b(?:in(?:to)?\s+the\s+(?:bin|trash|garbage|waste\s*basket)|away|out)\b|let(?:'s|\s+us)\s+(?:bin|trash|ditch|scrap|chuck|toss|axe|kill|drop)\b|(?:bin|trash|ditch|axe)\s+(?:that|the|this|our|my|it)\b|scrap\s+(?:it|that|this|the)\b|call\s+it\s+off|pull\s+the\s+plug|no\s+longer\s+needed|won't\s+be\s+sent|not\s+needed\s+after\s+all)\b|撤回|取消|作废|撤销|收回|放弃|不再|终止|废除|驳回|彻底搁置|搁置并结案|搁置算了|无限期搁置|束之高阁|就此作罢|作罢|结案|打消|从清单.{0,6}(?:删掉|删除|移除)|移出清单|移出计划|扔进垃圾桶|丢进垃圾桶|扔掉|丢掉|废掉|毙掉|划掉|不再推进|不予推进|不再考虑|彻底放弃|告别.{0,8}计划|直接砍掉|砍掉|那算了|算了|不用.{0,8}了|不要.{0,6}了|不需要.{0,8}了|不必.{0,8}了|无需.{0,8}了|不发了|不做了|不办了|不弄了|别.{0,6}了)"""
    )
    private val openQuestionCueRegex = Regex(
        """(?iu)(?:\b(?:uafklaret|uenig\w*|åbent\s+spørgsmål|stadig\s+uklar|pending|disputed|unresolved|tbd)\b|未决|争议|待定|尚未达成一致|未达成一致|仍需讨论|有待确认|待确认|存在分歧|分歧)"""
    )
    private val epistemicTentativeCueRegex = Regex(
        """(?iu)(?:\b(?:måske|muligvis|foreslår|forslag|overvejer|eventuelt|evt\.?|kunne|ville|tænker|foreløbig\w*|afventer|ikke\s+besluttet|uafklaret|diskuter\w*|mit\s+bud|ved\s+(?:ikke\s+endnu|endnu\s+ikke)|er\s+(?:ikke\s+sikker|usikker|i\s+tvivl)|usikker\w*|uvist|ikke\s+(?:afklaret|fastlagt|sikkert|afgjort)|om\s+vi\s+skal|hvorvidt|(?:prøver|forsøger)\s+(?:måske|eventuelt|evt\.?)|kunne\s+(?:prøve|forsøge)|maybe|perhaps|possibly|propose\w*|suggest\w*|consider\w*|tentative\w*|might|could|pending|tbd|not\s+sure|unsure|uncertain|don['’]t\s+know\s+(?:yet\s+)?(?:if|whether)|doesn['’]t\s+know\s+(?:yet\s+)?(?:if|whether)|might\s+try|may\s+try|could\s+try|whether\s+to|depends\s+on)\b|也许|(?<!不)可能|建议|提议|考虑|或许|暂时|暂定|初步|先看看|待确认|待定|未决定|尚未决定|还没有决定|设想|倾向于|不确定|还不确定|尚未确定|还没确定|未确定|说不准|不好说|还不清楚|是否要|要不要|可能尝试|尝试一下|试试看|先试试|视情况|看情况)"""
    )
    private val weakDocumentNounCueRegex = Regex(
        """(?iu)(?:\b(?:udkast\w*|draft\w*)\b|草案|(?:初步|暂定|建议|备选|候选|临时|草拟)方案)"""
    )
    private val deonticProhibitionOrMandateRegex = Regex(
        """(?iu)(?:\b(?:må\s+ikke|skal\s+ikke|forbudt|must\s+not|may\s+not|shall\s+not|prohibited|forbidden)\b|不得|禁止|严禁|不准|不允许)"""
    )
    private val reinstateCueRegex = Regex(
        """(?iu)(?:重新确认|重新启动|恢复执行|重新安排|恢复办理|重新推进|撤回取消|撤销取消|取消撤销|\bgenoptag\w*|\bgenbekræft\w*|\bgenindfør\w*|\bkontra\s*:|\breconfirm\w*|\breinstate\w*|\brestart\w*|\bre-?open\w*|\bresum(?:e|es|ed|ing)\b|\b(?:cancel|revoke|retract|undo)\w*\s+(?:the\s+)?(?:cancellation|withdrawal)\b)"""
    )
    private val pastTenseObservationRegex = Regex(
        """(?iu)(?:\b(?:blev|var|havde|talte|diskuterede|was|were|had)\b|曾|此前说过|当时说过|讨论过)"""
    )
    private val nonPastCommitmentIndicatorRegex = Regex(
        """(?iu)(?:\b(?:skal|vil|tager|overtager|kører|sender|leverer|udsteder|afprøver|tester|will|shall)\b|将|要|改由|负责|接手)"""
    )
    private val ignoredSubjectWords = setOf(
        "det", "den", "der", "her", "har", "kan", "vil", "skal", "med", "fra", "til", "ved", "for", "som",
        "the", "this", "that", "there", "here", "and", "but", "not", "all", "for", "with", "from", "will",
        "mandag", "tirsdag", "onsdag", "torsdag", "fredag", "lørdag", "søndag",
        "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
        "uge", "week", "okay", "ok", "nej", "ja", "ikke", "ingen", "intet"
    )
    private val confirmedCueRegex = Regex(
        """(?iu)(?:\b(?:godkendt|godkender|vedtaget|besluttet|aftalt|bekræftet|bekræfter|endelig\w*|accepteret|fastlagt|approved|confirmed|agreed|decided|finalized|accepted)\b|已批准|批准|已同意|同意|已确认|确认|已决定|决定|达成一致|敲定|最终|正式通过|通过|接受|就这么定)"""
    )
    private val negatedConfirmedCueRegex = Regex(
        """(?iu)(?:\b(?:ikke\s+(?:godkendt|besluttet|aftalt|bekræftet|vedtaget)|not\s+(?:yet\s+)?(?:approved|confirmed|agreed|decided))\b|未批准|未同意|未确认|未决定|尚未决定|还没有决定|没有决定|不批准|不同意)"""
    )

    private val dedupStripRegex = Regex("""[\s\p{P}\p{S}]+""")

    private val highRiskObligationRegexes: List<Pair<String, Regex>> = listOf(
        "SIGN_CONTRACT" to Regex(
            """(?iu)(?:签署|签订|签约|签合同|签协议|签下|\bunderskriv\w*\s+(?:\p{L}+\s+)?(?:kontrakt|aftale)\w*|\bindgå\w*\s+(?:\p{L}+\s+)?(?:kontrakt|aftale)\w*|\bsign\w*\s+(?:the\s+)?(?:contract|agreement)\b)"""
        ),
        "PAY_DEPOSIT_OR_FEE" to Regex(
            """(?iu)(?:支付.{0,8}(?:保证金|押金|定金|违约金|费用|罚金|款项|预付款|尾款)|缴纳.{0,8}(?:保证金|押金|定金|罚金|费用)|结清.{0,8}(?:尾款|款项)|付款|\bbetal\w*\s+(?:\p{L}+\s+)?(?:depositum|gebyr|garanti|bøde|forudbetaling)\w*|\bpay\w*\s+(?:the\s+)?(?:deposit|guarantee|penalty|retainer|fee|balance)\b)"""
        ),
        "PROCURE_PURCHASE" to Regex(
            """(?iu)(?:采购|购买|下单|订购|\bindkøb\w*|\bkøb\w*\s+(?:\p{L}+\s+)?(?:ordre|vare)\w*|\bbestil\w*\s+ordre\w*|\bpurchas\w*|\bprocur\w*)"""
        ),
        "APPROVE_BUDGET_OR_DISBURSE" to Regex(
            """(?iu)(?:批款|拨款|批准.{0,8}预算|核准.{0,8}预算|放款|\bgodkend\w*\s+(?:\p{L}+\s+)?budget\w*|\budbetal\w*|\bdisburs\w*|\bapprove\w*\s+(?:the\s+)?budget\b)"""
        ),
        "LEGAL_INDEMNITY_WARRANTY" to Regex(
            """(?iu)(?:担保|赔偿|赔付|免责|连带责任|\bgaranti\w*|\berstatning\w*|\bindemnif\w*|\bliabilit\w*|\bwarrant\w*)"""
        )
    )

    private val actionConceptRegexes: List<Pair<String, Regex>> = listOf(
        "SEND_DELIVER" to Regex(
            """(?iu)(?:发送|发出|寄出|提交|递交|发(?=报告|发票|邮件|文件|资料|工资)|\bsend\w*|\bdeliver\w*|\bsubmit\w*|\bforward\w*)"""
        ),
        "DELETE_DESTROY" to Regex(
            """(?iu)(?:删除|删掉|销毁|清空|抹除|擦除|毁掉|\bslet\w*|\bdestruer\w*|\bfjern\w*|\bdelete\w*|\bdestroy\w*|\berase\w*|\bshred\w*)"""
        ),
        "PAYMENT_TRANSFER" to Regex(
            """(?iu)(?:付款|支付|转账|汇款|打款|结清|尾款|报销|打钱|\boverfør\w*|\bbetal\w*|\bafregn\w*|\btransfer\w*|\bpay\w*|\bsettle\w*)"""
        ),
        "REFUND" to Regex(
            """(?iu)(?:退款|退还|退回款项|退钱|\brefunder\w*|\btilbagebetal\w*|\brefund\w*)"""
        ),
        "SHIP_GOODS" to Regex(
            """(?iu)(?:发货|寄货|出货|派件|发运|\bafsend\w*\s+vare\w*|\blever\w*\s+vare\w*|\bship\w*(?:\s+(?:the\s+)?(?:goods|order|parcel))?)"""
        ),
        "CANCEL_EVENT" to Regex(
            """(?iu)(?:取消会议|取消项目|取消订单|取消计划|取消活动|\baflys\w*\s+(?:\p{L}+\s+)?(?:møde|projekt|ordre|plan)\w*|\bcancel\w*\s+(?:the\s+)?(?:meeting|project|order|plan)\b)"""
        ),
        "NOTIFY_INFORM" to Regex(
            """(?iu)(?:通知|告知|通报|提醒|\binformer\w*|\bgiv\w*\s+besked\b|\bunderret\w*|\bnoti(?:fy|fies|fied|fying)\b|\binform\w*|\balert\w*)"""
        ),
        "PENALIZE_FINE" to Regex(
            """(?iu)(?:罚款|处以罚款|处罚|罚金|扣款|\bbød\w*|\bstraff\w*|\bpålæg\w*\s+bøde\b|\bfin(?:e|ed|es|ing)\b|\bpenaliz\w*|\bpenalt\w*)"""
        ),
        "REVIEW_INSPECT" to Regex(
            """(?iu)(?:审阅|审核|检查|核查|核对|查看|复核|评估|测量|测定|\bgennemgå\w*|\bkontroller\w*|\btjek\w*|\bmål(?:e|er|te|t)\b|\breview\w*|\binspect\w*|\bcheck\w*|\bassess\w*|\bmeasur\w*)"""
        ),
        "APPROVE_AUTHORIZE" to Regex(
            """(?iu)(?:批准|核准|审批通过|准许|授权|签批|\bgodkend\w*|\bbevillig\w*|\bsigner(?:e|er|ede|et)\b|\bunderskriv\w*|\bunderskrevet\b|\bcountersign\w*|\bsign[- ]off\b|\bapprove\w*|\bauthoriz\w*|\bsanction\w*)"""
        ),
        "CALIBRATE_ADJUST" to Regex(
            """(?iu)(?:校准|调试|调校|标定|微调|\bkalibrer\w*|\bjuster\w*|\bcalibrat\w*|\badjust\w*|\btun(?:e|ed|es|ing)\b)"""
        ),
        "DISMANTLE_UNINSTALL" to Regex(
            """(?iu)(?:拆除|拆卸|拆解|卸载|\bafmonter\w*|\bnedtag\w*|\baffermonter\w*|\bafinstaller\w*|\bdismantl\w*|\buninstall\w*|\bteardown\b)"""
        ),
        "EXTEND_RENEW" to Regex(
            """(?iu)(?:续签|延长|延期|展期|续期|\bforlæng\w*|\bforny\w*|\bextend\w*|\brenew\w*)"""
        ),
        "TERMINATE_END" to Regex(
            """(?iu)(?:终止|结束|解除合同|解约|停用|\bopsig\w*|\bafslut\w*|\bterminer\w*|\bterminate\w*|\bend\s+(?:the\s+)?(?:contract|agreement|service|subscription)\b)"""
        ),
        "TRANSLATE" to Regex(
            """(?iu)(?:翻译|译为|译成|口译|笔译|\boversæt\w*|\btranslat\w*)"""
        ),
        "NOTARIZE_CERTIFY" to Regex(
            """(?iu)(?:公证|认证|鉴证|开具证明|\bnotariser\w*|\bcertificer\w*|\bbekræft\w*\s+officielt|\bnotariz\w*|\bcertif(?:y|ies|ied|ying|ication)\b)"""
        ),
        "COLLECT_RETRIEVE" to Regex(
            """(?iu)(?:回收|收集|取回|收回|归拢|\bindsaml\w*|\bafhent\w*|\bhjemtag\w*|\bcollect\w*|\bretriev\w*|\breclaim\w*)"""
        ),
        "AUCTION_SELL" to Regex(
            """(?iu)(?:拍卖|出售|变卖|转让出售|\bauktioner\w*|\bbortauktioner\w*|\bsælg\w*|\bauction\w*|\bsell\w*|\bsold\b)"""
        ),
        "INSTALL_MOUNT" to Regex(
            """(?iu)(?:安装|挂载|装机|装配|\binstaller\w*|\bmonter\w*|\bopsæt\w*|\binstall\w*|\bmount\w*)"""
        ),
        "ARCHIVE_STORE" to Regex(
            """(?iu)(?:归档|存档|封存|入库保存|\barkiver\w*|\bopbevar\w*|\bgem\w*\s+i\s+arkiv|\barchiv\w*|\bstore\w*)"""
        ),
        "OUTSOURCE" to Regex(
            """(?iu)(?:外包|委外|\boutsourc\w*|\budlicit\w*)"""
        ),
        "HIRE_RECRUIT" to Regex(
            """(?iu)(?:招聘|聘请|雇佣|录用|\bansæt\w*|\brekrutter\w*|\bhire\w*|\brecruit\w*)"""
        ),
        "PUBLISH_UPLOAD" to Regex(
            """(?iu)(?:发布|上传|公开上线|\boffentliggør\w*|\bupload\w*|\bpublicer\w*|\bpublish\w*)"""
        )
    )

    private val deliverableConceptRegexes: List<Pair<String, Regex>> = listOf(
        "REPORT" to Regex("""(?iu)(?:\brapport\w*|\breport\w*|报告)"""),
        "INVOICE" to Regex("""(?iu)(?:\bfaktura\w*|\binvoice\w*|发票)"""),
        "PAYROLL" to Regex("""(?iu)(?:\blønseddel\w*|\bløn\w*|\bpayroll\b|\bpayslip\w*|工资单|薪资|薪酬)"""),
        "CONTRACT" to Regex("""(?iu)(?:\bkontrakt\w*|\baftale\w*|\bcontract\w*|\bagreement\w*|合同|协议)"""),
        "BUDGET" to Regex("""(?iu)(?:\bbudget\w*|预算)"""),
        "ORIGINAL_DOCS" to Regex("""(?iu)(?:原始资料|原件|原始文件|\boriginal\w*)"""),
        "MEETING" to Regex("""(?iu)(?:\bmøde\w*|\bmeeting\w*|会议)"""),
        "GOODS_ORDER" to Regex("""(?iu)(?:\bvarer?\b|\bgoods\b|货物|商品|货品)"""),
        "PAYMENT_FUNDS" to Regex("""(?iu)(?:款项|尾款|保证金|押金|定金|款子|\bdepositum\b|\bfunds?\b|\bbalance\b)"""),
        "MINUTES_RECORD" to Regex("""(?iu)(?:会议纪要|纪要|会议记录|\bmødereferat\w*|\breferat\w*|\bminutes\b)"""),
        "TAX_FILING" to Regex("""(?iu)(?:税务申报表|纳税申报表|报税单|税务报表|报税|\bskatteangivelse\w*|\bmomsangivelse\w*|\bskat\w*\s+indberetning\w*|\btax\s+(?:return|filing|declaration)\w*)"""),
        "SCHEDULE_TIMELINE" to Regex("""(?iu)(?:时间表|日程表|排期|进度表|\btidsplan\w*|\bschedule\b|\btimeline\b)"""),
        "BROCHURE_MATERIAL" to Regex("""(?iu)(?:宣传册|宣传手册|宣传单|折页|\bbrochur\w*|\bpamphlet\w*)"""),
        "USER_MANUAL" to Regex("""(?iu)(?:用户手册|操作手册|使用手册|维护手册|安装手册|技术手册|(?<!宣传)手册|\b(?:user|operation|maintenance|installation)?\s*manual\w*|\bhandbog\w*|\bbrugsanvisning\w*|\bvejledning\w*)"""),
        "PRESS_RELEASE" to Regex("""(?iu)(?:新闻稿|通稿|\bpressemeddelelse\w*|\bpress\s+release\b)"""),
        "SPECIFICATION" to Regex("""(?iu)(?:规格书|技术规范|说明书|\bspecifikation\w*|\bspecification\w*)"""),
        "MAINTENANCE_PLAN" to Regex("""(?iu)(?:维护计划|保养计划|运维计划|维修计划|\bvedligeholdelsesplan\w*|\bserviceplan\w*|\bmaintenance\s+plan\w*)"""),
        "INSURANCE_POLICY" to Regex("""(?iu)(?:保险单|保单|保险合同|保险协议|\bforsikringspolice\w*|\bforsikring\w*|\binsurance\s+polic\w*|\binsurance\b)"""),
        "SOURCE_CODE" to Regex("""(?iu)(?:源代码|源码|代码库|\bkildekode\w*|\bsource\s+code\b)"""),
        "QUESTIONNAIRE" to Regex("""(?iu)(?:问卷|调查表|问卷调查|\bspørgeskema\w*|\bquestionnaire\w*|\bsurvey\w*)"""),
        "CHECKLIST" to Regex("""(?iu)(?:检查表|核对表|核查清单|清单|\btjekliste\w*|\bcheckliste\w*|\bchecklist\w*)"""),
        "ENERGY_CERTIFICATE" to Regex("""(?iu)(?:能效证书|能源证书|能源标签|\benergimærke\w*|\benergicertifikat\w*|\benergy\s+certificate\w*)"""),
        "UNIFORM_APPAREL" to Regex("""(?iu)(?:制服|工装|工作服|\buniform\w*|\barbejdstøj\w*)"""),
        "FEEDBACK_RECORD" to Regex("""(?iu)(?:反馈记录|反馈表|意见记录|客户反馈|\bfeedback\w*|\btilbagemelding\w*)""")
    )

    private val externalPartyRegexes: List<Pair<String, Regex>> = listOf(
        "EXTERNAL_PARTY" to Regex("""(?iu)(?:外部客户|外部人员|外部|\bekstern\w*|\bexternal\b)"""),
        "THIRD_PARTY" to Regex("""(?iu)(?:第三方|\btredjepart\w*|\bthird\s+part(?:y|ies)\b)"""),
        "CUSTOMER_CLIENT" to Regex("""(?iu)(?:客户|\bkunde\w*|\bclient\w*|\bcustomer\w*)"""),
        "SUPPLIER_VENDOR" to Regex("""(?iu)(?:供应商|\bleverandør\w*|\bsupplier\w*|\bvendor\w*)""")
    )

    private val explicitRecipientRegexes = listOf(
        Regex("""(?:发送给|发给|转给|寄给|交给)\s*([A-Za-zÀ-ÿÆØÅæøå][A-Za-zÀ-ÿÆØÅæøå0-9_.-]{1,24}|[\u4e00-\u9fff]{2,6})"""),
        Regex("""向\s*([A-Za-zÀ-ÿÆØÅæøå][A-Za-zÀ-ÿÆØÅæøå0-9_.-]{1,24}|[\u4e00-\u9fff]{2,6}?)(?=\s*(?:发送|发出|寄出|提交|递交|汇报|通报|交付|通知|转交|付款|转账|退款|确认))"""),
        Regex("""(?iu)\btil\s+([A-ZÆØÅ][A-Za-zÀ-ÿÆØÅæøå0-9_.-]{1,24}|(?:eksterne?\s+)?(?:kunder?|leverandører?|tredjeparter?))\b"""),
        Regex("""(?iu)\bto\s+(?:the\s+)?([A-Z][A-Za-z0-9_.-]{1,24}|(?:external\s+)?(?:clients?|customers?|vendors?|suppliers?|third\s+part(?:y|ies)))\b""")
    )

    private val ignoredRecipientTokens = setOf(
        "报告", "发票", "合同", "协议", "预算", "资料", "原件", "文件", "负责", "接手", "第", "本周", "下周", "明天", "后天",
        "report", "invoice", "contract", "budget", "uge", "week"
    )

    private val explicitLocationRegexes = listOf(
        Regex("""(?:运往|发往|送往|寄往|派往|调往|搬往|搬迁至|搬迁到|移至|送到|运到|寄到|发到|交付到|交付至|送至|发至|运至|前往)\s*([\u4e00-\u9fffA-Za-zÀ-ÿÆØÅæøå]{2,10}?)(?=[，。；,.;！!？?\s]|的|并|后|前|完成|进行|执行|处理|交付|安装|更换|校准|检查|测试|清扫|冲洗|刷漆|签发|$)"""),
        Regex("""(?:在|于|到|去|往|向|从|为|给|对|更换|校准|润滑|加油|加固|清洗|清洁|清理|清扫|冲洗|疏通|维修|检修|维护|保养|测试|检查|巡检|巡查|检测|安装|拆除|刷漆|配置|部署|升级|修复|处理|执行|完成|收集|交付|签发|核验|排查|勘查|勘测|盘点|搬运|清点|定稿|审核|核对|验收|查看|负责)\s*([\u4e00-\u9fff]{2,12}?)(?:走廊|冷库|备件库|建筑|部门|分仓|仓库|车间|办公室|大厅|门店|站点|泵站|场地|分部|中心|基地|设施|港口|码头|渡口|工地|加工厂|工厂|网点|分店|实验室|游泳馆|停车场|露台|门厅|灯塔|桥边|食堂|储罐|地下室|大门|广场|泵房|机房|库房|展厅|会议室|过道|通道|大楼|厂房|区域|分区|路段|水井|学校|诊所|医院|宿舍|档案室|收货处|工具棚|阁楼|样品库|站|库|井)"""),
        Regex("""(?u)\b(?:[Tt]il|[Ii]|[Pp]å|[Vv]ed|[Ff]ra)\s+(?:[a-zæøåé]+\s+)?(?:i|på)\s+([A-ZÆØÅ][A-Za-zÀ-ÿÆØÅæøå-]{1,24})(?![A-Za-zÀ-ÿÆØÅæøå-])"""),
        Regex("""(?u)\b(?:[Tt]il|[Ii]|[Pp]å|[Vv]ed)\s+([A-ZÆØÅ][A-Za-zÀ-ÿÆØÅæøå-]{1,24})(?![A-Za-zÀ-ÿÆØÅæøå-])"""),
        Regex("""(?u)\b(?:[Kk]ører|[Ss]ender|[Ll]everer|[Ff]lytter)\s+.{0,30}\btil\s+([A-ZÆØÅ][A-Za-zÀ-ÿÆØÅæøå-]{1,24})(?![A-Za-zÀ-ÿÆØÅæøå-])"""),
        Regex("""(?u)\b(?:[Tt]o|[Aa]t|[Ii]n)\s+(?:the\s+)?(?:branch|depot|warehouse|office|workshop|store|hall|site|facility|department|corridor|building|ramp|room|pump\s+house)\s+in\s+([A-Z][A-Za-z-]{1,24})\b"""),
        Regex("""(?u)\b(?:[Ii]n|[Aa]t|[Tt]o)\s+([A-Z][A-Za-z-]{1,24})\b""")
    )

    private val leadingZhLocationParticleRegex = Regex("""^(?:在|于|到|去|往|向|从|为|将|把|对|给|跟|和|与|由|改由|并|且|第|新|该|此|本|这|那|其|各|某|上述|日|号|周|月|年|前|后|完成|进行|执行|处理|更换|校准|润滑|加油|加固|清洗|清洁|清理|清扫|冲洗|疏通|维修|检修|维护|保养|测试|检查|巡检|巡查|检测|安装|拆除|刷漆|配置|部署|升级|修复|收集|交付|签发|核验|排查|勘查|勘测|盘点|搬运|清点|定稿|审核|核对|验收|查看|负责)+""")
    private val trailingFacilitySuffixRegex = Regex("""(?:的|走廊|冷库|备件库|建筑|部门|分仓|仓库|车间|办公室|大厅|门店|站点|泵站|场地|分部|中心|基地|设施|港口|码头|渡口|工地|加工厂|工厂|网点|分店|实验室|游泳馆|停车场|露台|门厅|灯塔|桥边|食堂|储罐|地下室|大门|广场|泵房|机房|库房|展厅|会议室|过道|通道|大楼|厂房|区域|分区|路段|水井|学校|诊所|医院|宿舍|档案室|收货处|工具棚|阁楼|样品库|站|库|井)$""")
    private val pureNumberOrTemporalLocationRegex = Regex("""^(?:\d+|第?\d+[周日号月年]|本周|下周|上周|今天|明天|后天|昨天|上午|下午|晚上|春季|夏季|秋季|冬季|明年|今年|去年|[一二三四五六七八九十百千万亿]+)$""")
    private val ignoredLocationTokens = setOf(
        "我们", "你们", "他们", "大家", "团队", "公司", "对方", "部门", "同事", "双方", "各方", "人员", "未定",
        "项目", "计划", "方案", "任务", "工作", "会议", "合同", "协议", "预算", "报告", "设备", "测试", "系统",
        "新", "旧", "原", "该", "此", "本", "上述", "所有", "全部", "整个", "其他", "访客", "施工", "应急", "消防",
        "安全", "临时", "固定", "主要", "核心", "总部", "分部", "地方", "地点", "现场", "这边", "那边", "这里", "那里",
        "january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december",
        "januar", "februar", "marts", "maj", "juni", "juli", "oktober",
        "mandag", "tirsdag", "onsdag", "torsdag", "fredag", "lørdag", "søndag",
        "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
        "uge", "week", "bred", "the", "this", "that", "here", "there"
    )

    private val zhTaskClauseSplitRegex = Regex(
        """[，；。;]+"""
    )
    private val latinTaskClauseSplitRegex = Regex(
        """(?iu)(?:,?\s+(?:og|mens|samtidig|and|while|but|men|dog|before)\b|;\s+|(?<!\d)\.\s+|,\s+(?=[A-ZÆØÅ]))"""
    )
    private val zhSubjectEllipsisContinuationRegex = Regex(
        """^(?:并|且|以及|同时|然后|再|还|另外|接着|随后|同时完成|并完成|完成|执行|进行|处理|负责|检查|核验|测试|校准|清洗|更换|安装|维修|粉刷|清理)"""
    )
    private val commaClauseSplitRegex = Regex("""[，,]""")
    private val contrastiveClauseSplitRegex = Regex(
        """(?iu)(?:[，,]\s*(?:(?:但是|但|不过|然而|而)|(?:men|dog|but|however)\b)|[；;。])"""
    )
    private val unchangedAffirmationCueRegex = Regex(
        """(?iu)(?:\b(?:ligger\s+fast|forbliver\s+(?:uændret|på)|bliver\s+(?:liggende\s+)?(?:den|på)|er\s+uændret|uændret|holder\s+fast|som\s+aftalt|som\s+planlagt|skal\s+(?:stadig|fortsat)|behold(?:er|es)?|remains?\s+(?:unchanged|on)|stays?\s+(?:fixed|unchanged|on)|keep\s+(?:the|that|this|[A-Za-z][A-Za-z-]*)|leav(?:e|es|ing)\s+.{0,45}\b(?:on|unchanged|fixed|as\s+is)|(?:must|should|shall)\s+still|still\s+needs?\s+to|no\s+change|unchanged|as\s+scheduled|as\s+planned|still\s+on)\b|保持不变|时间不变|日期不变|不变|不改|照常|照旧|维持不变|维持在|原定不变|按原计划|仍按原定|仍保持在|保持在|保持原|保留|留在|还是|仍为|仍旧|不动|仍要|仍须|还要|仍需|原样)"""
    )

    private val revisionCueRegex = Regex(
        """(?iu)(?:(?<![A-Za-zÀ-ÿÆØÅæøå0-9_])(?:ændr\w*|flyt\w*(?:\s+(?:samlet|begge|alle))?\s+til|skubb(?:es|et|er)?(?:\s+(?:samlet|begge|alle|frem|tilbage))?\s+til|rykk(?:es|et|er)?(?:\s+(?:samlet|begge|alle|frem|tilbage|ned|op))?\s+til|udsætt?er\s+.{0,40}\btil\b|overtager|overtage|i\s+stedet\s+for|erstatter|erstatte|ny\s+deadline|ny\s+dato|ny\s+frist|revider\w*|opdater\w*\s+(?:til|planen|aftalen|tidsplan\w*|deadline|frist\w*)|udskudt(?:\s+samlet)?\s+til|fremrykket(?:\s+samlet)?\s+til|changed\s+to|moved\s+to|(?:change|move|shift|push|reschedule|postpone|update|revise|reassign)(?:s|d|ed|ing)?\b.{0,40}\bto\b|pushed\s+(?:back\s+)?to|takes?\s+over|instead\s+of|replaces?|supersedes?|new\s+deadline|postponed\s+to|rescheduled\s+to|updated\s+to|reassigned\s+to|no\s+longer\s+by)\b|改为|改成|改在|改到|改至|调整到|调到|调至|挪到|挪至|移到|移至|延到|延至|顺延到|顺延至|推到|变更为|调整为|改由|转为由|转由|换由|接手|替换|取代|替代|不再由|推迟到|提前到|延期到|新截止|修正为|更新为|修改为|调整计划|变更计划|计划变更|更改计划)"""
    )

    private val latinContentWordRegex = Regex("""[a-zæøåé]{4,}""")
    private val latinStopwords = setOf(
        "ikke", "eller", "dette", "denne", "disse", "skal", "have", "blive", "bliver", "være", "vilje",
        "med", "fra", "til", "efter", "over", "under", "sammen", "noget", "nogen", "bare", "godt",
        "that", "this", "with", "from", "have", "will", "would", "could", "should", "been", "being",
        "there", "their", "about", "after", "before", "into", "over", "plan", "planen", "ændrer",
        "overtager", "sender", "leverer", "instead", "changed", "moved", "takes", "updated",
        "januar", "februar", "marts", "april", "juni", "juli", "august", "september", "oktober", "november", "december",
        "january", "february", "march", "june", "july", "october",
        "mandag", "tirsdag", "onsdag", "torsdag", "fredag", "lørdag", "søndag",
        "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"
    )
    private val cjkRunRegex = Regex("""[\u4e00-\u9fff]+""")
    private val cjkStopBigrams = setOf(
        "我们", "你们", "他们", "负责", "在第", "改由", "调整", "变更", "计划", "已经", "可以",
        "需要", "应该", "进行", "一个", "这个", "那个", "并在", "以及", "关于", "因为", "所以",
        "但是", "如果", "虽然", "现在", "之后", "之前", "暂时", "初步", "决定", "确认"
    )

    private val explicitAssigneeRegexes = listOf(
        Regex("""(?:改?由|交给|派给|指派给|安排)\s*([A-Za-zÀ-ÿÆØÅæøå][A-Za-zÀ-ÿÆØÅæøå0-9_.-]{1,24}|[\u4e00-\u9fff]{1,4}?)(?=\s*(?:负责|来|去|提交|发送|处理|完成|跟进|对接|接手|执行|联系|确认|整理|审核|发布|交付|编写|准备|签署|支付))"""),
        Regex("""([A-ZÆØÅ][A-Za-zÀ-ÿÆØÅæøå0-9_.-]{1,24})\s*(?:负责|接手|承担)"""),
        Regex("""(?u)\b([A-ZÆØÅ][A-Za-zÀ-ÿÆØÅæøå-]{1,24})\s+(?i:overtager|sender|leverer|skal\s+[A-Za-zÀ-ÿÆØÅæøå]+|håndterer|udarbejder|takes\s+over|will\s+(?:send|deliver|submit|prepare|handle)|sends|handles|owns|is\s+responsible)\b"""),
        Regex("""(?iu)\b(?:assigned\s+to|responsible\s*:\s*|owner\s*:\s*)\s*([A-ZÆØÅ][A-Za-zÀ-ÿÆØÅæøå-]{1,24})\b""")
    )

    private val genericAssigneeWords = setOf(
        "我", "你", "他", "她", "我们", "你们", "他们", "大家", "团队", "公司", "对方", "部门", "同事", "双方", "各方", "人员", "未定",
        "i", "we", "you", "he", "she", "they", "it", "team", "company", "everyone", "all", "tbd", "unassigned",
        "jeg", "du", "han", "hun", "vi", "de", "man", "det", "den", "alle", "holdet"
    )
    private val genericSpeakerLabelRegex = Regex("""(?iu)^(?:speaker\s*[a-z0-9_-]*|说话人\s*[a-z0-9_-]*)$""")

    private val passivePrefixRegex = Regex(
        """(?iu)(?:(?:给|向|告诉|问|询问|提到|提及|说起|见到|见过|联系|找|关于|与|和|跟|对|为)(?:了|过)?\s*$|\b(?:til|fra|om|med|hos|vedrørende|spørg\w*|nævn\w*|fortæl\w*|to|from|about|with|ask(?:ed)?|tell|told|mention(?:ed)?|met|see|cc|copy)\s*$)"""
    )
    private val activeAssignPrefixRegex = Regex(
        """(?iu)(?:(?:改?由|交给|派给|指派给|安排|让)\s*$|\b(?:assigned\s+to|owner\s*:\s*|responsible\s*:\s*)\s*$)"""
    )
    private val activeVerbAfterOwnerRegex = Regex(
        """(?iu)(?:^\s*(?:来|去|先)?(?:负责|接手|承担|提交|发送|完成|处理|跟进|对接|执行|确认|整理|审核|发布|交付|编写|准备|签署|支付)|\b(?:overtager|overtage|sender|leverer|skal|håndterer|udarbejder|tager|takes?\s+over|will|sends?|handles?|prepares?|submits?|owns?|is\s+responsible)\b)"""
    )

    private val sameDayAnaphoricAnchorRegex = Regex(
        """(?iu)(?:\b(?:samme\s+dag|den\s+samme\s+dag|i\s+løbet\s+af\s+samme\s+dag|(?:on\s+)?the\s+(?:very\s+)?same\s+day|that\s+same\s+day)\b|同一天|当天|同日|该日)"""
    )
    private val commitmentActionRegex = Regex(
        """(?iu)(?:\b(?:overtager|sender|udsender|udleverer|udsteder|fordeler|leverer|udarbejder|håndterer|bestil\w*|måler?|opdater\w*|kontroller\w*|tjek\w*|gemmer?|uploader?|rundsender?|trykker?|booker?|deler?|afleverer?|arkiverer?|informerer?|afprøv\w*|test\w*|kalibrer\w*|juster\w*|monter\w*|installer\w*|udskift\w*|skift\w*|servicer\w*|reparer\w*|efterse\w*|gennemskyl\w*|maler|fejer|kører|rengør\w*|opsæt\w*|nedtag\w*|afmonter\w*|konfigurer\w*|opgrader\w*|underskriv\w*|medunderskriv\w*|kontrasigner\w*|skriv(?:er|e)\s+under|betal\w*|overfør\w*|gennemfør\w*|udfører|skal\s+(?:sende|udsende|udlevere|udstede|fordele|levere|udarbejde|håndtere|lave|gennemgå|underskrive|medunderskrive|kontrasignere|betale|bestille|måle|opdatere|kontrollere|afprøve|teste|kalibrere|justere|montere|installere|udskifte|skifte|servicere|reparere|efterse|gennemskylle|male|feje|køre|rengøre|opsætte|nedtage|afmontere|konfigurere|opgradere|gennemføre|udføre)|takes?\s+over|is\s+responsible|assigned\s+to|issues?|distributes?|dispatches?|sends?\s+out|countersign\w*|co-?sign\w*|sign\s+off|will\s+(?:send|issue|distribute|dispatch|deliver|submit|prepare|handle|order|measure|update|check|upload|book|share|print|archive|notify|inspect|test|repair|install|replace|calibrate|configure|upgrade|execute|complete|countersign|co-?sign|acknowledge))\b|负责|改由|接手|接下|承担|提交|发送|发出|发放|派发|颁发|分发|下发|交付|订购|安排|更新|检查|测量|上传|分享|预订|印刷|归档|通知|审阅|传阅|核对|保存|整理|起草|交给|测试|检修|维修|维护|校准|安装|更换|拆除|清扫|清理|冲洗|刷漆|签发|签署|会签|复签|联签|签字|签收|核签|审签|背书|运送|寄送|配送|采购|验收|调试|部署|升级|修复|巡检|配置|处理|执行|完成|跟进|联系|落实|推动|核验|校验|排查|保养)"""
    )
    private val actionVerbForEmptyGuardRegex = Regex(
        """(?iu)(?:\b(?:sende|sender|udsende|udsender|udlevere|udleverer|udstede|udsteder|fordele|fordeler|levere|leverer|afholde|gennemgå|gennemgår|bestil\w*|måler?|opdater\w*|kontroller\w*|tjek\w*|gemmer?|uploader?|rundsender?|trykker?|booker?|deler?|afleverer?|arkiverer?|informerer?|afprøv\w*|test\w*|kalibrer\w*|juster\w*|monter\w*|installer\w*|udskift\w*|skift\w*|servicer\w*|reparer\w*|efterse\w*|gennemskyl\w*|maler|fejer|kører|rengør\w*|opsæt\w*|nedtag\w*|afmonter\w*|konfigurer\w*|opgrader\w*|underskriv\w*|medunderskriv\w*|kontrasigner\w*|skriv(?:er|e)\s+under|betal\w*|overfør\w*|gennemfør\w*|udfører|send\w*|sends?\s+out|issue(?:s|d)?|distribute(?:s|d)?|dispatch(?:es|ed)?|deliver\w*|submit\w*|review\w*|meet\w*|prepar\w*|due|deadline|order(?:s|ed|ing)?|measure(?:s|d)?|update(?:s|d)?|check(?:s|ed)?|upload(?:s|ed)?|book(?:s|ed)?|share(?:s|d)?|print(?:s|ed)?|archive(?:s|d)?|notif\w*|inspect(?:s|ed)?|test\w*|repair\w*|install\w*|replac\w*|calibrat\w*|configur\w*|upgrad\w*|execut\w*|complet\w*|paint\w*|clean\w*|lubricat\w*|greas\w*|flush\w*|servic\w*|handl\w*|verif\w*|audit\w*|confirm\w*|sign\w*|pay\w*|countersign\w*|co-?sign\w*|sign\s+off|acknowledge\w*)\b|发送|发出|发放|派发|颁发|分发|下发|提交|交付|复核|完成|开会|审核|截止|准备|整理|订购|安排|更新|检查|测量|上传|分享|预订|印刷|归档|通知|审阅|传阅|核对|保存|起草|交给|测试|检修|维修|维护|校准|安装|更换|拆除|清扫|清理|冲洗|刷漆|签发|签署|会签|复签|联签|签字|签收|核签|审签|背书|运送|寄送|配送|采购|验收|调试|部署|升级|修复|巡检|配置|处理|执行|跟进|联系|落实|推动|核验|校验|排查|保养)"""
    )
}
