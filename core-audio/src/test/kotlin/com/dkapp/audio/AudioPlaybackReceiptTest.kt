package com.dkapp.audio

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioPlaybackReceiptTest {

    @Test
    fun `executeVerifiedPlayback returns COMPLETED when all bytes written, speed verified, and head reaches end`() = runBlocking {
        val pcm = ByteArray(100)
        var writeCalls = 0
        var stopped = false
        var head = 0
        val receipt = AudioRoutePlaybackManager.executeVerifiedPlayback(
            route = OutputRoute.SPEAKER,
            pcmBytes = pcm,
            expectedFrames = 50,
            sampleRate = 16_000,
            requestedSpeed = 0.78f,
            pollIntervalMs = 1L,
            ops = object : AudioRoutePlaybackManager.VerifiedTrackOps {
                override fun writeChunk(bytes: ByteArray, offset: Int, length: Int): Int {
                    writeCalls++
                    return if (writeCalls == 1) 40 else length
                }

                override fun setAndReadSpeed(speed: Float): Float = 0.78f
                override fun play() {}
                override fun readHeadPosition(): Int {
                    head += 25
                    return head
                }

                override fun stopAndRelease() {
                    stopped = true
                }
            }
        )
        assertEquals(PlaybackCompletionStatus.COMPLETED, receipt.status)
        assertTrue(receipt.isCompleteSuccess)
        assertEquals(100, receipt.writtenBytes)
        assertEquals(50, receipt.finalHeadFrames)
        assertEquals(2, writeCalls)
        assertTrue(stopped)
    }

    @Test
    fun `executeVerifiedPlayback fails with PARTIAL_WRITE_FAILED when writeChunk stalls`() = runBlocking {
        val receipt = AudioRoutePlaybackManager.executeVerifiedPlayback(
            route = OutputRoute.EARPIECE,
            pcmBytes = ByteArray(100),
            expectedFrames = 50,
            sampleRate = 16_000,
            requestedSpeed = 0.78f,
            pollIntervalMs = 1L,
            ops = object : AudioRoutePlaybackManager.VerifiedTrackOps {
                private var first = true
                override fun writeChunk(bytes: ByteArray, offset: Int, length: Int): Int {
                    return if (first) {
                        first = false
                        30
                    } else {
                        0
                    }
                }

                override fun setAndReadSpeed(speed: Float): Float = speed
                override fun play() {}
                override fun readHeadPosition(): Int = 50
                override fun stopAndRelease() {}
            }
        )
        assertEquals(PlaybackCompletionStatus.PARTIAL_WRITE_FAILED, receipt.status)
        assertFalse(receipt.isCompleteSuccess)
        assertEquals(30, receipt.writtenBytes)
    }

    @Test
    fun `executeVerifiedPlayback fails with SPEED_CONFIG_FAILED on exception or wrong readback`() = runBlocking {
        val exReceipt = AudioRoutePlaybackManager.executeVerifiedPlayback(
            route = OutputRoute.SPEAKER,
            pcmBytes = ByteArray(64),
            expectedFrames = 32,
            sampleRate = 16_000,
            requestedSpeed = 0.78f,
            pollIntervalMs = 1L,
            ops = object : AudioRoutePlaybackManager.VerifiedTrackOps {
                override fun writeChunk(bytes: ByteArray, offset: Int, length: Int): Int = length
                override fun setAndReadSpeed(speed: Float): Float = throw IllegalStateException("speed unsupported")
                override fun play() {}
                override fun readHeadPosition(): Int = 32
                override fun stopAndRelease() {}
            }
        )
        assertEquals(PlaybackCompletionStatus.SPEED_CONFIG_FAILED, exReceipt.status)
        assertFalse(exReceipt.isCompleteSuccess)

        val wrongReadback = AudioRoutePlaybackManager.executeVerifiedPlayback(
            route = OutputRoute.SPEAKER,
            pcmBytes = ByteArray(64),
            expectedFrames = 32,
            sampleRate = 16_000,
            requestedSpeed = 0.78f,
            pollIntervalMs = 1L,
            ops = object : AudioRoutePlaybackManager.VerifiedTrackOps {
                override fun writeChunk(bytes: ByteArray, offset: Int, length: Int): Int = length
                override fun setAndReadSpeed(speed: Float): Float = 1.0f
                override fun play() {}
                override fun readHeadPosition(): Int = 32
                override fun stopAndRelease() {}
            }
        )
        assertEquals(PlaybackCompletionStatus.SPEED_CONFIG_FAILED, wrongReadback.status)
        assertFalse(wrongReadback.isCompleteSuccess)
        assertEquals(1.0f, wrongReadback.appliedSpeed)
    }

    @Test
    fun `executeVerifiedPlayback fails with HEAD_POSITION_READ_FAILED on exception or negative`() = runBlocking {
        val exReceipt = AudioRoutePlaybackManager.executeVerifiedPlayback(
            route = OutputRoute.HEADSET,
            pcmBytes = ByteArray(64),
            expectedFrames = 32,
            sampleRate = 16_000,
            requestedSpeed = 0.78f,
            pollIntervalMs = 1L,
            ops = object : AudioRoutePlaybackManager.VerifiedTrackOps {
                override fun writeChunk(bytes: ByteArray, offset: Int, length: Int): Int = length
                override fun setAndReadSpeed(speed: Float): Float = speed
                override fun play() {}
                override fun readHeadPosition(): Int = throw RuntimeException("HAL dead")
                override fun stopAndRelease() {}
            }
        )
        assertEquals(PlaybackCompletionStatus.HEAD_POSITION_READ_FAILED, exReceipt.status)
        assertFalse(exReceipt.isCompleteSuccess)

        val negReceipt = AudioRoutePlaybackManager.executeVerifiedPlayback(
            route = OutputRoute.HEADSET,
            pcmBytes = ByteArray(64),
            expectedFrames = 32,
            sampleRate = 16_000,
            requestedSpeed = 0.78f,
            pollIntervalMs = 1L,
            ops = object : AudioRoutePlaybackManager.VerifiedTrackOps {
                override fun writeChunk(bytes: ByteArray, offset: Int, length: Int): Int = length
                override fun setAndReadSpeed(speed: Float): Float = speed
                override fun play() {}
                override fun readHeadPosition(): Int = -1
                override fun stopAndRelease() {}
            }
        )
        assertEquals(PlaybackCompletionStatus.HEAD_POSITION_READ_FAILED, negReceipt.status)
        assertFalse(negReceipt.isCompleteSuccess)
    }

    @Test
    fun `executeVerifiedPlayback returns TIMED_OUT when head never reaches expected frames`() = runBlocking {
        var now = 0L
        val receipt = AudioRoutePlaybackManager.executeVerifiedPlayback(
            route = OutputRoute.SPEAKER,
            pcmBytes = ByteArray(64),
            expectedFrames = 32,
            sampleRate = 16_000,
            requestedSpeed = 1.0f,
            pollIntervalMs = 1L,
            extraTimeoutMs = 20L,
            clockMs = {
                now += 10L
                now
            },
            ops = object : AudioRoutePlaybackManager.VerifiedTrackOps {
                override fun writeChunk(bytes: ByteArray, offset: Int, length: Int): Int = length
                override fun setAndReadSpeed(speed: Float): Float = speed
                override fun play() {}
                override fun readHeadPosition(): Int = 10
                override fun stopAndRelease() {}
            }
        )
        assertEquals(PlaybackCompletionStatus.TIMED_OUT, receipt.status)
        assertFalse(receipt.isCompleteSuccess)
        assertEquals(10, receipt.finalHeadFrames)
    }

    @Test
    fun `executeVerifiedPlayback propagates CancellationException and releases track`() = runBlocking {
        var stopped = false
        val deferred = async {
            AudioRoutePlaybackManager.executeVerifiedPlayback(
                route = OutputRoute.SPEAKER,
                pcmBytes = ByteArray(64),
                expectedFrames = 32,
                sampleRate = 16_000,
                requestedSpeed = 1.0f,
                pollIntervalMs = 20L,
                extraTimeoutMs = 5_000L,
                ops = object : AudioRoutePlaybackManager.VerifiedTrackOps {
                    override fun writeChunk(bytes: ByteArray, offset: Int, length: Int): Int = length
                    override fun setAndReadSpeed(speed: Float): Float = speed
                    override fun play() {}
                    override fun readHeadPosition(): Int = 0
                    override fun stopAndRelease() {
                        stopped = true
                    }
                }
            )
        }
        delay(25L)
        deferred.cancel()
        val ex = runCatching { deferred.await() }.exceptionOrNull()
        assertTrue("Expected CancellationException, got $ex", ex is CancellationException)
        assertTrue(stopped)
    }
}
