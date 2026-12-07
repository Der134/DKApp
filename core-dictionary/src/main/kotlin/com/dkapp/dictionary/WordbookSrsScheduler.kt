package com.dkapp.dictionary

import com.dkapp.data.db.WordbookEntryEntity
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 轻量级间隔重复（SRS）调度器：
 * - AGAIN（重记）：间隔回退至约 10 分钟（0.007d），进入 LEARNING；
 * - HARD（模糊）：首次 1 天，其后 x1.2；
 * - GOOD（掌握）：1 天 -> 3 天 -> 7 天 -> round(interval * easeFactor)，>= 7 天晋升 MASTERED。
 */
object WordbookSrsScheduler {

    const val STATE_NEW = 0
    const val STATE_LEARNING = 1
    const val STATE_MASTERED = 2

    private const val ONE_DAY_MS = 24L * 60L * 60L * 1000L
    private const val TEN_MINUTES_MS = 10L * 60L * 1000L

    data class ScheduleResult(
        val masteryState: Int,
        val intervalDays: Double,
        val easeFactor: Double,
        val reviewCount: Int,
        val lastReviewedAtMs: Long,
        val nextReviewAtMs: Long
    )

    fun schedule(
        entry: WordbookEntryEntity,
        grade: WordbookReviewGrade,
        nowMs: Long = System.currentTimeMillis()
    ): ScheduleResult {
        val ef = entry.easeFactor.coerceIn(1.3, 2.8)
        val prevInterval = entry.intervalDays.coerceAtLeast(0.0)
        val nextCount = entry.reviewCount + 1

        return when (grade) {
            WordbookReviewGrade.AGAIN -> {
                ScheduleResult(
                    masteryState = STATE_LEARNING,
                    intervalDays = 0.007,
                    easeFactor = max(1.3, ef - 0.2),
                    reviewCount = nextCount,
                    lastReviewedAtMs = nowMs,
                    nextReviewAtMs = nowMs + TEN_MINUTES_MS
                )
            }

            WordbookReviewGrade.HARD -> {
                val nextDays = if (prevInterval < 0.5) 1.0 else max(1.0, prevInterval * 1.2)
                ScheduleResult(
                    masteryState = STATE_LEARNING,
                    intervalDays = nextDays,
                    easeFactor = max(1.3, ef - 0.15),
                    reviewCount = nextCount,
                    lastReviewedAtMs = nowMs,
                    nextReviewAtMs = nowMs + (nextDays * ONE_DAY_MS).toLong()
                )
            }

            WordbookReviewGrade.GOOD -> {
                val nextDays = when {
                    entry.reviewCount <= 0 || prevInterval < 0.5 -> 1.0
                    prevInterval < 2.5 -> 3.0
                    prevInterval < 6.5 -> 7.0
                    else -> min(180.0, (prevInterval * ef).roundToInt().coerceAtLeast(7).toDouble())
                }
                val newState = if (nextDays >= 7.0) STATE_MASTERED else STATE_LEARNING
                ScheduleResult(
                    masteryState = newState,
                    intervalDays = nextDays,
                    easeFactor = min(2.8, ef + 0.1),
                    reviewCount = nextCount,
                    lastReviewedAtMs = nowMs,
                    nextReviewAtMs = nowMs + (nextDays * ONE_DAY_MS).toLong()
                )
            }
        }
    }

    /**
     * 实时预览点击某一评分档位后的真实下一次复习间隔短标签（如 `10m` / `1d` / `3d` / `7d` / `21d`）。
     */
    fun previewNextIntervalLabel(entry: WordbookEntryEntity, grade: WordbookReviewGrade): String {
        if (grade == WordbookReviewGrade.AGAIN) return "10m"
        val next = schedule(entry, grade, nowMs = 0L)
        return formatIntervalDays(next.intervalDays)
    }

    fun formatIntervalDays(intervalDays: Double): String {
        if (intervalDays < 0.05) return "10m"
        val days = intervalDays.roundToInt().coerceAtLeast(1)
        return "${days}d"
    }
}
