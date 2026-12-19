package com.dkapp.data.repo

import com.dkapp.data.db.PendingAudioRangeEntity
import kotlinx.coroutines.CancellationException

/**
 * 待处理音频区间持久化结果（R05：严禁吞掉 DB 异常或伪造内存已保存标记）。
 */
sealed class PendingRangePersistResult {
    abstract val rangeId: String
    abstract val isPersisted: Boolean

    data class Inserted(
        override val rangeId: String,
        val countSynced: Boolean,
        val countError: String? = null
    ) : PendingRangePersistResult() {
        override val isPersisted: Boolean get() = true
    }

    data class AlreadyExistsIdentical(
        override val rangeId: String,
        val countSynced: Boolean,
        val countError: String? = null
    ) : PendingRangePersistResult() {
        override val isPersisted: Boolean get() = true
    }

    data class Conflict(
        override val rangeId: String,
        val reason: String
    ) : PendingRangePersistResult() {
        override val isPersisted: Boolean get() = false
    }

    data class RetryableFailure(
        override val rangeId: String,
        val reason: String
    ) : PendingRangePersistResult() {
        override val isPersisted: Boolean get() = false
    }

    data class FatalFailure(
        override val rangeId: String,
        val reason: String
    ) : PendingRangePersistResult() {
        override val isPersisted: Boolean get() = false
    }
}

interface PendingRangePersistStore {
    suspend fun insertIgnore(range: PendingAudioRangeEntity): Boolean
    suspend fun getById(id: String): PendingAudioRangeEntity?
    suspend fun countPendingRanges(sessionId: String): Int
    suspend fun countPendingUtterances(sessionId: String): Int
    suspend fun updatePendingCatchUpCount(sessionId: String, count: Int)
}

/**
 * 强校验、区分幂等已存在 / 内容冲突 / 可重试失败 / 不可恢复失败 / 计数同步失败的持久化器。
 */
class PendingRangePersister(
    private val store: PendingRangePersistStore
) {
    suspend fun persist(range: PendingAudioRangeEntity): PendingRangePersistResult {
        val inserted = try {
            store.insertIgnore(range)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return classifyFailure(range.id, t)
        }

        if (!inserted) {
            val existing = try {
                store.getById(range.id)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                return classifyFailure(range.id, t)
            }
            if (existing == null) {
                return PendingRangePersistResult.RetryableFailure(
                    range.id,
                    "insertIgnore 未插入且回查未找到同 ID 记录"
                )
            }
            val identical = existing.sessionId == range.sessionId &&
                existing.startSample == range.startSample &&
                existing.endSample == range.endSample &&
                existing.sourceLang == range.sourceLang &&
                existing.targetLang == range.targetLang &&
                existing.asrEngine == range.asrEngine &&
                existing.reason == range.reason
            if (!identical) {
                return PendingRangePersistResult.Conflict(
                    range.id,
                    "同 ID 记录内容不一致: existing=(${existing.sessionId},${existing.startSample}-${existing.endSample},${existing.sourceLang},${existing.reason}) " +
                        "vs incoming=(${range.sessionId},${range.startSample}-${range.endSample},${range.sourceLang},${range.reason})"
                )
            }
            val (synced, countErr) = syncPendingCount(range.sessionId)
            return PendingRangePersistResult.AlreadyExistsIdentical(range.id, synced, countErr)
        }

        val (synced, countErr) = syncPendingCount(range.sessionId)
        return PendingRangePersistResult.Inserted(range.id, synced, countErr)
    }

    private suspend fun syncPendingCount(sessionId: String): Pair<Boolean, String?> {
        return try {
            val total = store.countPendingRanges(sessionId) + store.countPendingUtterances(sessionId)
            store.updatePendingCatchUpCount(sessionId, total)
            true to null
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            false to (t.message ?: t.javaClass.simpleName)
        }
    }

    private fun classifyFailure(rangeId: String, t: Throwable): PendingRangePersistResult {
        val msg = t.message ?: t.javaClass.simpleName
        return if (t is IllegalArgumentException || t is SecurityException) {
            PendingRangePersistResult.FatalFailure(rangeId, msg)
        } else {
            PendingRangePersistResult.RetryableFailure(rangeId, msg)
        }
    }
}
