package avn.app.pipeline

import org.junit.Assert.assertEquals
import org.junit.Test

/** WS05-09/AVN-10 step 3: "show boxes count and FPS on the debug screen." */
class PipelineStatsHolderTest {
    @Test
    fun publishesDetectionAndTrackCountsImmediately() {
        val holder = PipelineStatsHolder()

        holder.record(detections = 3, tracks = 2, events = 1, nowMs = 0L)

        val stats = holder.stats.value
        assertEquals(3, stats.detections)
        assertEquals(2, stats.tracks)
        assertEquals(1, stats.events)
    }

    @Test
    fun fpsStaysZeroWithinTheFirstWindow() {
        val holder = PipelineStatsHolder()

        holder.record(detections = 1, tracks = 1, events = 0, nowMs = 0L)
        holder.record(detections = 1, tracks = 1, events = 0, nowMs = 500L)

        assertEquals(0f, holder.stats.value.fps)
    }

    @Test
    fun fpsIsFramesProcessedPerSecondOverARollingWindow() {
        val holder = PipelineStatsHolder()

        // 5 frames processed inside a 1-second window -> 5 fps, reported once the window closes.
        holder.record(detections = 0, tracks = 0, events = 0, nowMs = 0L)
        holder.record(detections = 0, tracks = 0, events = 0, nowMs = 200L)
        holder.record(detections = 0, tracks = 0, events = 0, nowMs = 400L)
        holder.record(detections = 0, tracks = 0, events = 0, nowMs = 600L)
        holder.record(detections = 0, tracks = 0, events = 0, nowMs = 1000L)

        assertEquals(5f, holder.stats.value.fps)
    }

    @Test
    fun startsAtZeroBeforeAnyFrameIsRecorded() {
        val holder = PipelineStatsHolder()

        val stats = holder.stats.value

        assertEquals(PipelineStats(), stats)
    }
}
