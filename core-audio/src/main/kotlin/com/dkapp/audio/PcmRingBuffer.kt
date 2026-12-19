package com.dkapp.audio

import kotlin.math.min

/**
 * 16 kHz 单声道内存环形缓冲区（默认容量 15 秒 = 240,000 采样点）。
 * 用于在采集线程零阻塞写入，以及会中「8秒慢放救急」零磁盘寻道读取。
 */
class PcmRingBuffer(
    val sampleRate: Int = 16_000,
    capacitySeconds: Int = 15
) {
    private val capacity: Int = sampleRate * capacitySeconds
    private val buffer = FloatArray(capacity)

    @Volatile
    private var writePos: Long = 0L

    private val lock = Any()

    fun clear() {
        synchronized(lock) {
            writePos = 0L
            buffer.fill(0f)
        }
    }

    fun write(samples: FloatArray, offset: Int = 0, length: Int = samples.size - offset) {
        if (length <= 0) return
        synchronized(lock) {
            var remaining = length
            var srcIdx = offset
            while (remaining > 0) {
                val dstIdx = (writePos % capacity).toInt()
                val chunk = min(remaining, capacity - dstIdx)
                System.arraycopy(samples, srcIdx, buffer, dstIdx, chunk)
                writePos += chunk
                srcIdx += chunk
                remaining -= chunk
            }
        }
    }

    fun writePcm16(samples: ShortArray, offset: Int = 0, length: Int = samples.size - offset) {
        if (length <= 0) return
        val floats = FloatArray(length)
        for (i in 0 until length) {
            floats[i] = samples[offset + i] / 32768f
        }
        write(floats, 0, length)
    }

    /**
     * 读取最近 [seconds] 秒的音频样本；若当前已写入不足则按实际长度返回。
     */
    fun readLastSeconds(seconds: Float): FloatArray {
        val requested = (seconds * sampleRate).toInt().coerceAtLeast(0)
        synchronized(lock) {
            val available = min(writePos, capacity.toLong()).toInt()
            val count = min(requested, available)
            if (count <= 0) return FloatArray(0)

            val out = FloatArray(count)
            val endPos = writePos
            val startPos = endPos - count
            val startIdx = ((startPos % capacity) + capacity) % capacity
            val firstPart = min(count, capacity - startIdx.toInt())
            System.arraycopy(buffer, startIdx.toInt(), out, 0, firstPart)
            if (firstPart < count) {
                System.arraycopy(buffer, 0, out, firstPart, count - firstPart)
            }
            return out
        }
    }

    /**
     * 按全局采样点区间 `[startSample, endSample)` 从环形缓冲中直接截取音频；
     * 若目标片段已滑出环形缓冲容量，则返回 null，交由上层从 M4A 回退解码。
     */
    fun readRangeByAbsoluteSamples(startSample: Long, endSample: Long): FloatArray? {
        if (endSample <= startSample) return null
        synchronized(lock) {
            val earliest = maxOf(0L, writePos - capacity.toLong())
            if (endSample <= earliest) return null
            val clampedStart = maxOf(startSample, earliest)
            val clampedEnd = min(endSample, writePos)
            val count = (clampedEnd - clampedStart).toInt()
            if (count <= 0) return null

            val out = FloatArray(count)
            val startIdx = ((clampedStart % capacity) + capacity) % capacity
            val firstPart = min(count, capacity - startIdx.toInt())
            System.arraycopy(buffer, startIdx.toInt(), out, 0, firstPart)
            if (firstPart < count) {
                System.arraycopy(buffer, 0, out, firstPart, count - firstPart)
            }
            return out
        }
    }

    /**
     * 严格区间读取：若目标区间有任意部分已滑出环形缓冲或尚未写入，则返回 null（避免静默截断造成时间轴错位）。
     */
    fun readExactRangeByAbsoluteSamples(startSample: Long, endSample: Long): FloatArray? {
        if (endSample <= startSample) return null
        synchronized(lock) {
            val earliest = maxOf(0L, writePos - capacity.toLong())
            if (startSample < earliest || endSample > writePos) return null
            val count = (endSample - startSample).toInt()
            if (count <= 0) return null
            val out = FloatArray(count)
            val startIdx = ((startSample % capacity) + capacity) % capacity
            val firstPart = min(count, capacity - startIdx.toInt())
            System.arraycopy(buffer, startIdx.toInt(), out, 0, firstPart)
            if (firstPart < count) {
                System.arraycopy(buffer, 0, out, firstPart, count - firstPart)
            }
            return out
        }
    }

    fun totalSamplesWritten(): Long = writePos

    /**
     * 零分配推进静音占位采样（S01）：支持任意超长（> 60 秒）丢帧缺口，保持绝对采样时间轴精确对齐。
     */
    fun advanceSilence(count: Long) {
        if (count <= 0L) return
        synchronized(lock) {
            if (count >= capacity.toLong()) {
                buffer.fill(0f)
                writePos += count
                return
            }
            var remaining = count.toInt()
            while (remaining > 0) {
                val dstIdx = (writePos % capacity).toInt()
                val chunk = min(remaining, capacity - dstIdx)
                buffer.fill(0f, dstIdx, dstIdx + chunk)
                writePos += chunk
                remaining -= chunk
            }
        }
    }
}
