package com.dkapp.session

import com.dkapp.audio.SlicedAudioWindow
import com.dkapp.data.db.AudioSegmentEntity
import com.dkapp.data.db.AudioSegmentStates
import com.dkapp.data.db.PendingAudioRangeEntity
import com.dkapp.data.db.PendingAudioReasons
import com.dkapp.data.db.RecoveryStates
import com.dkapp.data.db.SessionEntity
import com.dkapp.data.repo.RecordingSegmentAuditor
import com.dkapp.data.repo.SampleSpan
import com.dkapp.data.repo.SampleSpanOps
import kotlinx.coroutines.CancellationException
import java.io.IOException

internal interface AudioRangeSourcePort {
    fun isSessionActive(sessionId: String): Boolean
    fun isMergeInProgress(sessionId: String): Boolean
    fun hasVadDroppedFrames(sessionId: String): Boolean
    fun isRingBufferCleanForRange(sessionId: String, startSample: Long, endSample: Long): Boolean =
        !hasVadDroppedFrames(sessionId)
    fun readExactRingBuffer(startSample: Long, endSample: Long): FloatArray?
    suspend fun getSession(sessionId: String): SessionEntity?
    suspend fun listAudioSegments(sessionId: String): List<AudioSegmentEntity>
    suspend fun listRecordedLossGaps(sessionId: String): List<SampleSpan>
    fun fileExists(path: String): Boolean
    fun decodeSampleWindow(path: String, startSample: Long, endSample: Long): SlicedAudioWindow
}

/**
 * 严格验证覆盖完整性的待处理音频区间加载器（R02 / S01）：
 * - 环形缓冲、主 M4A、分段拼接均严格校验 `[startSample, endSample)` 左闭右开有效覆盖；
 * - 显式扣除已知真实录音丢失区间（即使文件已补静音且时长完整，也绝不返回 `Ready`）；
 * - 环形缓冲保存可靠原始音频时允许用于补识别，但不会抹除磁盘录音丢失记录；
 * - 正常环境静音与 `PLAYBACK_MUTE_SILENCE` 不视为损失；
 * - 合并进行中返回 `PendingFinalization`，可恢复 I/O 异常返回 `RetryableError`。
 */
internal class PendingAudioRangeLoader(
    private val port: AudioRangeSourcePort,
    private val maxWindowSamples: Int = DEFAULT_MAX_WINDOW_SAMPLES
) : PendingAudioLoader {

    companion object {
        /** 单次加载窗上限（工程实现参数，30 s @ 16 kHz ≈ 1.92 MB），防止调用方误传入整段长录音触发大数组分配。 */
        const val DEFAULT_MAX_WINDOW_SAMPLES = 16_000 * 30
    }

    override suspend fun loadRangeAudio(
        sessionId: String,
        range: PendingAudioRangeEntity
    ): LoadedRangeAudio {
        val expectedSamplesLong = range.endSample - range.startSample
        if (expectedSamplesLong <= 0L) {
            return LoadedRangeAudio.Unavailable("INVALID_SAMPLE_RANGE")
        }
        val bound = maxWindowSamples.coerceAtLeast(1).toLong()
        if (expectedSamplesLong > bound || expectedSamplesLong > Int.MAX_VALUE.toLong()) {
            return LoadedRangeAudio.Unavailable("WINDOW_EXCEEDS_MAX_BOUND:$expectedSamplesLong>$bound")
        }
        val expectedSamples = expectedSamplesLong.toInt()
        if (port.isMergeInProgress(sessionId)) {
            return LoadedRangeAudio.PendingFinalization
        }

        val isCurrentActive = port.isSessionActive(sessionId)

        // 1. 若环形缓冲仍保留可验证原始音频，允许用于补识别（不抹除任何磁盘已知丢音记录）
        val canUseRingBuffer = isCurrentActive &&
            range.reason != PendingAudioReasons.FRAME_QUEUE_DROP &&
            port.isRingBufferCleanForRange(sessionId, range.startSample, range.endSample)
        if (canUseRingBuffer) {
            val buf = port.readExactRingBuffer(range.startSample, range.endSample)
            val stillClean = port.isRingBufferCleanForRange(sessionId, range.startSample, range.endSample)
            if (buf != null && buf.size == expectedSamples && stillClean) {
                return LoadedRangeAudio.Ready(buf)
            }
        }

        val session = port.getSession(sessionId)
            ?: return LoadedRangeAudio.Unavailable("SESSION_NOT_FOUND")
        val segments = port.listAudioSegments(sessionId)
            // 兼容磁盘孤段恢复写入的 FINALIZED_ESTIMATED，避免静默丢失原有补处理能力
            .filter {
                it.state == AudioSegmentStates.FINALIZED ||
                    it.state == AudioSegmentStates.FINALIZED_ESTIMATED ||
                    it.state == AudioSegmentStates.MERGED
            }
            .filter { it.endSample > range.startSample && it.startSample < range.endSample }
            .sortedWith(compareBy<AudioSegmentEntity> { it.startSample }.thenBy { it.segmentIndex })

        val rawLossGaps = port.listRecordedLossGaps(sessionId)
            .filter { RecordingSegmentAuditor.isLossGapReason(it.reason) }
        val mergedLossGaps = SampleSpanOps.normalize(
            SampleSpanOps.clamp(rawLossGaps, range.startSample, range.endSample),
            mergeAdjacent = true,
            mergeOnlySameReason = true
        )

        // 2. 若已结束且存在主 M4A，严格扣除已知真实丢失区间后验证完整覆盖
        val mainPath = session.audioPath
        val canUseMainAudio = session.endedAt != null &&
            !mainPath.isNullOrBlank() &&
            port.fileExists(mainPath) &&
            (session.recoveryState != RecoveryStates.RECOVERED_PARTIAL || segments.isEmpty())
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
                if (mainWindow.isComplete &&
                    mainWindow.samples.size == expectedSamples &&
                    mergedLossGaps.isEmpty()
                ) {
                    return LoadedRangeAudio.Ready(mainWindow.samples)
                }
                if (segments.isEmpty()) {
                    val diskMissing = mutableListOf<SampleSpan>()
                    val available = mutableListOf<CoveredAudioSlice>()
                    if (mainWindow.samples.isEmpty()) {
                        diskMissing += SampleSpan(range.startSample, range.endSample, PendingAudioReasons.AUDIO_GAP_MISSING)
                    } else {
                        if (mainWindow.coveredStartSample > range.startSample) {
                            diskMissing += SampleSpan(range.startSample, mainWindow.coveredStartSample, PendingAudioReasons.AUDIO_GAP_MISSING)
                        }
                        if (mainWindow.coveredEndSample < range.endSample) {
                            diskMissing += SampleSpan(mainWindow.coveredEndSample, range.endSample, PendingAudioReasons.AUDIO_GAP_MISSING)
                        }
                        val coveredSpan = listOf(SampleSpan(mainWindow.coveredStartSample, mainWindow.coveredEndSample))
                        val keptSpans = SampleSpanOps.subtract(coveredSpan, mergedLossGaps)
                        for (ks in keptSpans) {
                            val localStart = (ks.startSample - mainWindow.coveredStartSample).toInt()
                                .coerceIn(0, mainWindow.samples.size)
                            val localEnd = (ks.endSample - mainWindow.coveredStartSample).toInt()
                                .coerceIn(localStart, mainWindow.samples.size)
                            if (localEnd > localStart) {
                                val sub = if (localStart == 0 && localEnd == mainWindow.samples.size) {
                                    mainWindow.samples
                                } else {
                                    mainWindow.samples.copyOfRange(localStart, localEnd)
                                }
                                available += CoveredAudioSlice(ks.startSample, ks.startSample + sub.size, sub)
                            }
                        }
                    }
                    val allMissing = mergeLossAndDiskMissing(mergedLossGaps, diskMissing)
                    if (available.isEmpty()) {
                        return LoadedRangeAudio.Unavailable(
                            if (mergedLossGaps.isNotEmpty()) {
                                "RECORDED_LOSS_GAP:${mergedLossGaps.first().reason}"
                            } else {
                                "MAIN_AUDIO_EMPTY_OR_SHORT"
                            }
                        )
                    }
                    if (allMissing.isEmpty() && mergedLossGaps.isEmpty()) {
                        val merged = mergeContiguousSlices(available)
                        if (merged.size == 1 && merged.single().samples.size == expectedSamples) {
                            return LoadedRangeAudio.Ready(merged.single().samples)
                        }
                    }
                    return LoadedRangeAudio.Partial(
                        available = mergeContiguousSlices(available),
                        missing = allMissing
                    )
                }
            }
        }

        // 3. 分段逐一覆盖核验（检测首部、中间、尾部缺口，跳过重复/重叠区，扣除已知丢失占位静音）
        if (segments.isEmpty()) {
            return if (isCurrentActive) {
                LoadedRangeAudio.PendingFinalization
            } else {
                LoadedRangeAudio.Unavailable("NO_COVERING_SEGMENTS")
            }
        }

        val available = mutableListOf<CoveredAudioSlice>()
        val diskMissing = mutableListOf<SampleSpan>()
        var cursor = range.startSample
        var hadRetryable = false
        var lastRetryableReason = ""

        for (seg in segments) {
            if (cursor >= range.endSample) break
            if (seg.endSample <= cursor) continue // 重复或已被前段完全覆盖

            if (seg.startSample > cursor) {
                diskMissing += SampleSpan(cursor, minOf(seg.startSample, range.endSample), PendingAudioReasons.SEGMENT_MISSING)
                cursor = minOf(seg.startSample, range.endSample)
                if (cursor >= range.endSample) break
            }

            val reqStart = cursor
            val reqEnd = minOf(seg.endSample, range.endSample)
            val nonLossSubRanges = SampleSpanOps.subtract(
                listOf(SampleSpan(reqStart, reqEnd)),
                mergedLossGaps
            )
            if (nonLossSubRanges.isEmpty()) {
                // 整个请求子区间均属于已知真实丢失占位，直接跳过解码
                cursor = reqEnd
                continue
            }

            if (!port.fileExists(seg.filePath)) {
                diskMissing += SampleSpan(reqStart, reqEnd, PendingAudioReasons.SEGMENT_MISSING)
                cursor = reqEnd
                continue
            }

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
                diskMissing += SampleSpan(reqStart, reqEnd, PendingAudioReasons.SEGMENT_CORRUPT)
                cursor = reqEnd
                continue
            }

            if (win.samples.isEmpty()) {
                diskMissing += SampleSpan(reqStart, reqEnd, PendingAudioReasons.SEGMENT_CORRUPT)
                cursor = reqEnd
                continue
            }

            val actualStart = seg.startSample + win.coveredStartSample
            val actualEnd = seg.startSample + win.coveredEndSample
            if (actualStart > reqStart) {
                diskMissing += SampleSpan(reqStart, minOf(actualStart, reqEnd), PendingAudioReasons.SEGMENT_CORRUPT)
            }
            val sliceStart = maxOf(actualStart, reqStart)
            val sliceEnd = minOf(actualEnd, reqEnd)
            if (sliceEnd > sliceStart) {
                val expectedLocalLen = (sliceEnd - sliceStart).toInt()
                val rawOffset = (sliceStart - actualStart).toInt().coerceIn(0, win.samples.size)
                val availLen = minOf(expectedLocalLen, win.samples.size - rawOffset)
                if (availLen > 0) {
                    val decodedSpan = listOf(SampleSpan(sliceStart, sliceStart + availLen))
                    val keptSpans = SampleSpanOps.subtract(decodedSpan, mergedLossGaps)
                    for (ks in keptSpans) {
                        val subOff = rawOffset + (ks.startSample - sliceStart).toInt()
                        val subEnd = rawOffset + (ks.endSample - sliceStart).toInt()
                        if (subEnd > subOff && subOff >= 0 && subEnd <= win.samples.size) {
                            val subSamples = if (subOff == 0 && subEnd == win.samples.size) {
                                win.samples
                            } else {
                                win.samples.copyOfRange(subOff, subEnd)
                            }
                            available += CoveredAudioSlice(ks.startSample, ks.startSample + subSamples.size, subSamples)
                        }
                    }
                    if (sliceStart + availLen < reqEnd) {
                        diskMissing += SampleSpan(sliceStart + availLen, reqEnd, PendingAudioReasons.SEGMENT_CORRUPT)
                    }
                } else {
                    diskMissing += SampleSpan(reqStart, reqEnd, PendingAudioReasons.SEGMENT_CORRUPT)
                }
            }
            cursor = reqEnd
        }

        if (hadRetryable) {
            return LoadedRangeAudio.RetryableError("SEGMENT_READ_FAILED: $lastRetryableReason")
        }

        if (cursor < range.endSample) {
            val uncoveredTail = SampleSpanOps.subtract(
                listOf(SampleSpan(cursor, range.endSample, PendingAudioReasons.SEGMENT_MISSING)),
                mergedLossGaps
            )
            if (isCurrentActive && uncoveredTail.isNotEmpty()) {
                return LoadedRangeAudio.PendingFinalization
            }
            diskMissing += uncoveredTail
        }

        val allMissing = mergeLossAndDiskMissing(mergedLossGaps, diskMissing)
        if (available.isEmpty()) {
            return LoadedRangeAudio.Unavailable(
                if (mergedLossGaps.isNotEmpty()) {
                    "RECORDED_LOSS_GAP:${mergedLossGaps.first().reason}"
                } else {
                    "SEGMENTS_UNREADABLE_OR_EMPTY"
                }
            )
        }

        // 若无任何缺失且无已知丢失区间，合并为单个 Ready 数组
        if (allMissing.isEmpty() && mergedLossGaps.isEmpty()) {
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

        // 将相邻连续的可用切片合并，绝不跨越 missing 或已知丢失缺口
        return LoadedRangeAudio.Partial(
            available = mergeContiguousSlices(available),
            missing = allMissing
        )
    }

    private fun mergeLossAndDiskMissing(
        lossGaps: List<SampleSpan>,
        diskMissing: List<SampleSpan>
    ): List<SampleSpan> {
        val remainingDisk = SampleSpanOps.subtract(diskMissing, lossGaps)
        return SampleSpanOps.normalize(
            lossGaps + remainingDisk,
            mergeAdjacent = true,
            mergeOnlySameReason = true
        )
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
