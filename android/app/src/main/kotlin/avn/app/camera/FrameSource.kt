package avn.app.camera

import android.graphics.Bitmap
import androidx.lifecycle.LifecycleOwner
import avn.app.core.logging.JsonLinesLogger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow

/** In memory only. Frames are never written to disk. */
class Frame(val bitmap: Bitmap?, val rotationDegrees: Int, val timestampMs: Long)

interface FrameSource {
    /** Attach the camera to the foreground activity. Fakes intentionally do nothing. */
    fun bind(lifecycleOwner: LifecycleOwner)

    /** Drop-oldest: a slow consumer never back-pressures the camera. */
    fun frames(): Flow<Frame>

    suspend fun captureStill(): Frame?
}

/**
 * Fake in-memory source for tests. The normal debug app binds [CameraXFrameSource]. It sends no
 * frames, but like the real camera its stream stays open, so a test can count who is listening.
 */
@Singleton
class FakeFrameSource @Inject constructor(private val log: JsonLinesLogger) : FrameSource {
    private val stream = MutableSharedFlow<Frame>()

    /** Everyone who asked for the camera, in order. */
    val owners = mutableListOf<LifecycleOwner>()

    /** How many frame loops are running now. */
    val loops: Int get() = stream.subscriptionCount.value

    /** Set it to make the stream fail to open. */
    var framesFailure: RuntimeException? = null

    override fun bind(lifecycleOwner: LifecycleOwner) {
        owners += lifecycleOwner
    }

    override fun frames(): Flow<Frame> = framesFailure?.let { throw it } ?: stream

    override suspend fun captureStill(): Frame? {
        log.log("camera", "fake_capture_still")
        return null
    }
}
