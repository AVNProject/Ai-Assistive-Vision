package avn.app.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private fun ramp(from: Int, count: Int) = ShortArray(count) { (from + it).toShort() }

class PcmRingBufferTest {
    @Test
    fun latestReturnsNewestSamplesOldestFirst() {
        val ring = PcmRingBuffer(8)
        ring.write(ramp(1, 5))
        assertArrayEquals(ramp(3, 3), ring.latest(3))
        assertArrayEquals(ramp(1, 5), ring.latest(100))
    }

    @Test
    fun wrapAroundKeepsOnlyTheLastCapacitySamples() {
        val ring = PcmRingBuffer(8)
        ring.write(ramp(1, 6))
        ring.write(ramp(7, 6))
        assertArrayEquals(ramp(5, 8), ring.latest(8))
        assertEquals(12L, ring.totalWritten)
    }

    @Test
    fun writeLargerThanCapacityKeepsItsTail() {
        val ring = PcmRingBuffer(4)
        ring.write(ramp(1, 10))
        assertArrayEquals(ramp(7, 4), ring.latest(4))
    }

    @Test
    fun partialCountWritesOnlyThatMany() {
        val ring = PcmRingBuffer(4)
        ring.write(ramp(1, 4), count = 2)
        assertArrayEquals(ramp(1, 2), ring.latest(4))
    }

    @Test
    fun readerSeesOnlyNewAudioAndCountsWhatItMissed() {
        val ring = PcmRingBuffer(8)
        ring.write(ramp(1, 3))
        val reader = ring.newReader()
        assertEquals(0, reader.read().size)
        ring.write(ramp(4, 3))
        assertArrayEquals(ramp(4, 3), reader.read())
        ring.write(ramp(7, 12))
        assertArrayEquals(ramp(11, 8), reader.read())
        assertEquals(4L, reader.dropped)
    }

    @Test
    fun readersAreIndependentAndRespectMax() {
        val ring = PcmRingBuffer(16)
        val a = ring.newReader()
        val b = ring.newReader()
        ring.write(ramp(1, 6))
        assertArrayEquals(ramp(1, 4), a.read(max = 4))
        assertArrayEquals(ramp(5, 2), a.read())
        assertArrayEquals(ramp(1, 6), b.read())
    }

    @Test
    fun clearForgetsEverything() {
        val ring = PcmRingBuffer(4)
        ring.write(ramp(1, 4))
        ring.clear()
        assertEquals(0, ring.latest(4).size)
    }

    @Test
    fun aReaderHeldAcrossAClearStartsAgainInsteadOfCrashing() {
        val ring = PcmRingBuffer(8)
        val reader = ring.newReader()
        ring.write(ramp(1, 6))
        reader.read()
        ring.clear()
        assertEquals(0, reader.read().size)
        assertEquals(0L, reader.pending)
        ring.write(ramp(1, 3))
        assertEquals(3L, reader.pending)
        assertArrayEquals(ramp(1, 3), reader.read())
    }
}

/** Hands out a ramp of samples, then blocks briefly like a real mic. */
private class ScriptedSource(private val openOk: Boolean = true, private val failAfter: Int = Int.MAX_VALUE) :
    PcmSource {
    @Volatile var opened = false

    @Volatile var closes = 0
    private var reads = 0
    private var next = 0

    override fun open(): Boolean {
        opened = openOk
        return openOk
    }

    override fun read(buffer: ShortArray): Int {
        if (reads++ >= failAfter) return -3
        Thread.sleep(2)
        buffer.indices.forEach { buffer[it] = (next++ % Short.MAX_VALUE).toShort() }
        return buffer.size
    }

    override fun close() {
        if (opened) closes++
        opened = false
    }
}

class AudioCaptureTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun startFillsTheBufferAndStopReleasesTheMicAndForgetsAudio() = runBlocking {
        val source = ScriptedSource()
        val capture = AudioCapture(source, scope, bufferSeconds = 1, chunkSamples = 160)
        assertTrue(capture.start())
        assertTrue(capture.isCapturing)
        withTimeout(2_000) { while (capture.buffer.totalWritten < 1_000) delay(5) }
        capture.stop()
        assertFalse(source.opened)
        assertEquals(CaptureStatus.STOPPED, capture.status)
        assertEquals(0, capture.buffer.latest(10).size)
    }

    @Test
    fun micThatCannotOpenIsReportedNotThrown() {
        val capture = AudioCapture(ScriptedSource(openOk = false), scope)
        assertFalse(capture.start())
        assertEquals(CaptureStatus.MIC_UNAVAILABLE, capture.status)
    }

    @Test
    fun readErrorEndsCaptureAndReleasesTheMic() = runBlocking {
        val source = ScriptedSource(failAfter = 3)
        val capture = AudioCapture(source, scope, chunkSamples = 160)
        capture.start()
        withTimeout(2_000) { while (capture.status == CaptureStatus.CAPTURING) delay(5) }
        assertEquals(CaptureStatus.READ_ERROR, capture.status)
        assertFalse(source.opened)
    }

    @Test
    fun startTwiceOpensTheMicOnce() {
        val source = ScriptedSource()
        val capture = AudioCapture(source, scope)
        capture.start()
        capture.start()
        capture.stop()
        assertEquals(1, source.closes)
    }

    @Test
    fun bufferHoldsTheConfiguredSeconds() {
        val capture = AudioCapture(ScriptedSource(), scope, bufferSeconds = 3)
        assertEquals(3 * CAPTURE_SAMPLE_RATE, capture.buffer.capacity)
    }
}
