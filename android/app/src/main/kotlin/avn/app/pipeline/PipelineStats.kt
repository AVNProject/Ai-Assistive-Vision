package avn.app.pipeline

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Live numbers for a processed frame: boxes, tracks and events, plus the rolling FPS at the
 * time of that frame. See [PipelineStatsHolder]. */
data class PipelineStats(val detections: Int = 0, val tracks: Int = 0, val events: Int = 0, val fps: Float = 0f)

/**
 * WS05-09/AVN-10 step 3: the debug screen's only window into the continuous [DetectionPipeline]
 * loop, which otherwise only writes JSON log lines (never readable live). Updated once per
 * processed frame; a dropped-while-busy frame (see [DetectionPipeline.processFrame]) leaves the
 * last published value alone rather than guessing at one.
 */
@Singleton
class PipelineStatsHolder @Inject constructor() {
    private val _stats = MutableStateFlow(PipelineStats())
    val stats: StateFlow<PipelineStats> = _stats.asStateFlow()

    // null, not 0L, marks "no window open yet" -- a real frame can legitimately arrive at t=0.
    private var windowStartMs: Long? = null
    private var framesInWindow = 0
    private var lastFps = 0f

    /** FPS is frames *processed* per second over a rolling 1-second wall-clock window -- how
     * fast the pipeline is actually keeping up, not the camera's nominal capture rate. */
    fun record(detections: Int, tracks: Int, events: Int, nowMs: Long = System.currentTimeMillis()) {
        val start = windowStartMs ?: nowMs.also { windowStartMs = it }
        framesInWindow++
        val elapsed = nowMs - start
        if (elapsed >= 1000) {
            lastFps = framesInWindow * 1000f / elapsed
            framesInWindow = 0
            windowStartMs = nowMs
        }
        _stats.value = PipelineStats(detections, tracks, events, lastFps)
    }
}
