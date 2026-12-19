package com.dkapp.session

import com.dkapp.audio.SlicedAudioWindow
import com.dkapp.data.db.AudioSegmentEntity
import com.dkapp.data.db.AudioSegmentStates
import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.RecoveryStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.repo.SampleSpan
import kotlinx.coroutines.CancellationException
import java.io.IOException

internal interface AudioRangeSourcePort {
    fun isSessionActive(sessionId: String): Boolean
    fun isMergeInProgress(sessionId: String): Boolean
    fun hasVadDroppedFrames(sessionId: String): Boolean
    fun readExactRingBuffer(startSample: Long, endSample: Long): FloatArray?
    suspend fun getSession(sessionId: String): SessionEntity?
    suspend fun listAudioSegments(sessionId: String): List<AudioSegmentEntity>
    suspend fun listRecordedLossGaps(sessionId: String): List<SampleSpan>
    fun fileExists(path: String): Boolean
    fun decodeSampleWindow(path: String, startSample: Long, endSample: Long): SlicedAudioWindow
}

/**
 * 严格验证覆盖完整性的待处理音频区间加载器（R02）：
 * - 环形缓冲、主 M4A、分段拼接均严格校验 `[startSample, endSample)` 左闭右开完整覆盖；
 * - 缺失/损坏/解码异常/时长不足绝不拼接跳过或冒充 `Ready`；
 * - 合并进行中返回 `PendingFinalization`，可恢复 I/O 异常返回 `RetryableError`。
 */
internal class PendingAudioRangeLoader(
    private val port: AudioRangeSourcePort
) : PendingAudioLoader {

    override suspend fun loadRangeAudio(
        sessionId: String,
        range: PendingAudioRangeEntity
    ): LoadedRangeAudio {
        if (range.endSample <= range.startSample) {
            return LoadedRangeAudio.Unavailable("INVALID_SAMPLE_RANGE")
        }
        val expectedSamples = (range.endSample - range.startSample).toInt()
        if (port.isMergeInProgress(sessionId)) {
            return LoadedRangeAudio.PendingFinalization
        }

        val isCurrentActive = port.isSessionActive(sessionId)

        // 1. 仅在活跃会话、非丢帧静音污染路径下尝试零 I/O 严格环形缓冲读取
        val canUseRingBuffer = isCurrentActive &&
            range.reason != PendingAudioReasons.FRAME_QUEUE_DROP &&
            !(range.reason == PendingAudioReasons.THERMAL_L3 && port.hasVadDroppedFrames(sessionId))
        if (canUseRingBuffer) {
            val buf = port.readExactRingBuffer(range.startSample, range.endSample)
            if (buf != null && buf.size == expectedSamples) {
                return LoadedRangeAudio.Ready(buf)
            }
        }

        val session = port.getSession(sessionId)
            ?: return LoadedRangeAudio.Unavailable("SESSION_NOT_FOUND")
        val segments = port.listAudioSegments(sessionId)
            .filter { it.state == AudioSegmentStates.FINALIZED || it.state == AudioSegmentStates.MERGED }
            .filter { it.endSample > range.startSample && it.startSample < range.endSample }
            .sortedWith(compareBy<AudioSegmentEntity> { it.startSample }.thenBy { it.segmentIndex })
        val recordedLossGaps = port.listRecordedLossGaps(sessionId)
            .filter { it.endSample > range.startSample && it.startSample < range.endSample }

        // 2. 若已结束且存在主 M4A，仅在非已知缺口/部分恢复冲突时优先使用主 M4A，并严格校验完整覆盖
        val mainPath = session.audioPath
        val canUseMainAudio = session.endedAt != null &&
            !mainPath.isNullOrBlank() &&
            port.fileExists(mainPath) &&
            (session.recoveryState != RecoveryStates.RECOVERED_PARTIAL || (segments.isEmpty() && recordedLossGaps.isEmpty()))
        if (canUseMainAudio) {
            val mainWindow = try {
                port.decodeSampleWindow(mainPath!!, range.startSample, range.endSample)
            } catch (ce: CancellationException) {
                throw ce
            } catch (io: IOException) {
                if (segments.isEmpty()) {
                    return LoadedRangeAudio.RetryableError("MAIN_AUDIO_READ_FAILED: ${io.message ?: io.javaClass.simpleName}")
                }
                null
            } catch (t: Throwable) {
                if (segments.isEmpty()) {
                    return LoadedRangeAudio.Unavailable("MAIN_AUDIO_DECODE_ERROR: ${t.message ?: t.javaClass.simpleName}")
                }
                null
            }
            if (mainWindow != null) {
                if (mainWindow.isComplete && mainWindow.samples.size == expectedSamples) {
                    return LoadedRangeAudio.Ready(mainWindow.samples)
                }
                if (segments.isEmpty()) {
                    if (mainWindow.samples.isEmpty()) {
                        return LoadedRangeAudio.Unavailable("MAIN_AUDIO_EMPTY_OR_SHORT")
                    }
                    val miss = mutableListOf<SampleSpan>()
                    if (mainWindow.coveredStartSample > range.startSample) {
                        miss += SampleSpan(range.startSample, mainWindow.coveredStartSample, PendingAudioReasons.AUDIO_GAP_MISSING)
                    }
                    if (mainWindow.coveredEndSample < range.endSample) {
                        miss += SampleSpan(mainWindow.coveredEndSample, range.endSample, PendingAudioReasons.AUDIO_GAP_MISSING)
                    }
                    return LoadedRangeAudio.Partial(
                        available = listOf(
                            CoveredAudioSlice(
                                startSample = mainWindow.coveredStartSample,
                                endSample = mainWindow.coveredEndSample,
                                samples = mainWindow.samples
                            )
                        ),
                        missing = miss
                    )
                }
            }
        }

        // 3. 分段逐一覆盖核验（检测首部、中间、尾部缺口，跳过重复/重叠区，绝不跳过缺失段拼成连续语音）
        if (segments.isEmpty()) {
            return if (isCurrentActive) {
                LoadedRangeAudio.PendingFinalization
            } else {
                LoadedRangeAudio.Unavailable("NO_COVERING_SEGMENTS")
            }
        }

        val available = mutableListOf<CoveredAudioSlice>()
        val missing = mutableListOf<SampleSpan>()
        var cursor = range.startSample
        var hadRetryable = false
        var lastRetryableReason = ""

        for (seg in segments) {
            if (cursor >= range.endSample) break
            if (seg.endSample <= cursor) continue // 重复或已被前段完全覆盖

            if (seg.startSample > cursor) {
                missing += SampleSpan(cursor, minOf(seg.startSample, range.endSample), PendingAudioReasons.SEGMENT_MISSING)
                cursor = minOf(seg.startSample, range.endSample)
                if (cursor >= range.endSample) break
            }

            if (!port.fileExists(seg.filePath)) {
                val segEndClamped = minOf(seg.endSample, range.endSample)
                missing += SampleSpan(cursor, segEndClamped, PendingAudioReasons.SEGMENT_MISSING)
                cursor = segEndClamped
                continue
            }

            val reqStart = cursor
            val reqEnd = minOf(seg.endSample, range.endSample)
            val localStart = (reqStart - seg.startSample).coerceAtLeast(0L)
            val localEnd = (reqEnd - seg.startSample).coerceAtLeast(localStart)
            if (localEnd <= localStart) continue

            val win = try {
                port.decodeSampleWindow(seg.filePath, localStart, localEnd)
            } catch (ce: CancellationException) {
                throw ce
            } catch (io: IOException) {
                hadRetryable = true
                lastRetryableReason = io.message ?: io.javaClass.simpleName
                break
            } catch (_: Throwable) {
                missing += SampleSpan(reqStart, reqEnd, PendingAudioReasons.SEGMENT_CORRUPT)
                cursor = reqEnd
                continue
            }

            if (win.samples.isEmpty()) {
                missing += SampleSpan(reqStart, reqEnd, PendingAudioReasons.SEGMENT_CORRUPT)
                cursor = reqEnd
                continue
            }

            val actualStart = seg.startSample + win.coveredStartSample
            val actualEnd = seg.startSample + win.coveredEndSample
            if (actualStart > reqStart) {
                missing += SampleSpan(reqStart, minOf(actualStart, reqEnd), PendingAudioReasons.SEGMENT_CORRUPT)
            }
            val sliceStart = maxOf(actualStart, reqStart)
            val sliceEnd = minOf(actualEnd, reqEnd)
            if (sliceEnd > sliceStart) {
                val expectedLocalLen = (sliceEnd - sliceStart).toInt()
                val rawOffset = (sliceStart - actualStart).toInt().coerceIn(0, win.samples.size)
                val availLen = minOf(expectedLocalLen, win.samples.size - rawOffset)
                if (availLen > 0) {
                    val subSamples = if (rawOffset == 0 && availLen == win.samples.size) {
                        win.samples
                    } else {
                        win.samples.copyOfRange(rawOffset, rawOffset + availLen)
                    }
                    available += CoveredAudioSlice(sliceStart, sliceStart + availLen, subSamples)
                    if (sliceStart + availLen < reqEnd) {
                        missing += SampleSpan(sliceStart + availLen, reqEnd, PendingAudioReasons.SEGMENT_CORRUPT)
                    }
                } else {
                    missing += SampleSpan(reqStart, reqEnd, PendingAudioReasons.SEGMENT_CORRUPT)
                }
            }
            cursor = reqEnd
        }

        if (hadRetryable) {
            return LoadedRangeAudio.RetryableError("SEGMENT_READ_FAILED: $lastRetryableReason")
        }

        if (cursor < range.endSample) {
            if (isCurrentActive) {
                return LoadedRangeAudio.PendingFinalization
            }
            missing += SampleSpan(cursor, range.endSample, PendingAudioReasons.SEGMENT_MISSING)
        }

        if (available.isEmpty()) {
            return LoadedRangeAudio.Unavailable("SEGMENTS_UNREADABLE_OR_EMPTY")
        }

        // 若无任何缺失且可用切片连续完整覆盖 [startSample, endSample)，合并为单个 Ready 数组
        if (missing.isEmpty()) {
            val totalLen = available.sumOf { it.samples.size }
            if (totalLen == expectedSamples &&
                available.first().startSample == range.startSample &&
                available.last().endSample == range.endSample
            ) {
                val contiguous = if (available.size == 1) {
                    available.single().samples
                } else {
                    val merged = FloatArray(totalLen)
                    var pos = 0
                    for (slice in available) {
                        slice.samples.copyInto(merged, pos)
                        pos += slice.samples.size
                    }
                    merged
                }
                return LoadedRangeAudio.Ready(contiguous)
            }
            return LoadedRangeAudio.Unavailable("COVERAGE_LENGTH_MISMATCH")
        }

        // 将相邻连续的可用切片合并，减少拆分后子区间数量，但绝不跨越 missing 缺口
        val mergedAvailable = mergeContiguousSlices(available)
        return LoadedRangeAudio.Partial(available = mergedAvailable, missing = missing)
    }

    private fun mergeContiguousSlices(slices: List<CoveredAudioSlice>): List<CoveredAudioSlice> {
        if (slices.size <= 1) return slices
        val sorted = slices.sortedBy { it.startSample }
        val out = mutableListOf<CoveredAudioSlice>()
        var curGroup = mutableListOf(sorted.first())
        var curEnd = sorted.first().endSample
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            if (next.startSample == curEnd) {
                curGroup += next
                curEnd = next.endSample
            } else {
                out += concatGroup(curGroup)
                curGroup = mutableListOf(next)
                curEnd = next.endSample
            }
        }
        out += concatGroup(curGroup)
        return out
    }

    private fun concatGroup(group: List<CoveredAudioSlice>): CoveredAudioSlice {
        if (group.size == 1) return group.single()
        val total = group.sumOf { it.samples.size }
        val out = FloatArray(total)
        var pos = 0
        for (g in group) {
            g.samples.copyInto(out, pos)
            pos += g.samples.size
        }
        return CoveredAudioSlice(group.first().startSample, group.last().endSample, out)
    }
}
