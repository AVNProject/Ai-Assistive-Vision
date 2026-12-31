package avn.app.voice

import avn.app.voice.OpenWakeWordPipeline.Companion.FRAME_SAMPLES
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/** What [RealWakeWord] is doing, for `AppState.moduleHealth` ("wakeword"). */
enum class WakeStatus { STOPPED, LISTENING, PAUSED, MODELS_MISSING, MIC_UNAVAILABLE, FAILED }

/**
 * WS11-05 (AVN-83): the wake phrase on openWakeWord (TD-002), fed by the shared [AudioCapture].
 *
 * - Every 80 ms of audio gets a score; [WakeWordConfig.patienceFrames] in a row at [WakeWordConfig.threshold] wake.
 *   A short [Earcon] plays and one [WakeEvent] is emitted; [WakeWordConfig.cooldownMs] stops a second one.
 * - [pause] ignores audio; with `releaseMic` it also closes the mic, which the platform recognizer needs for itself.
 *   After [resume] the audio from before the pause is forgotten.
 * - Soft failures: missing models, a busy mic and inference errors become a [status]; the last two are retried.
 * - [manual] wakes (the Debug button) always pass, so the demo's fallback works with the real engine bound too.
 * - Audio stays in memory. Logs carry scores and times only.
 */
class RealWakeWord(
    private val capture: AudioCapture,
    private val loadModels: () -> WakeModels,
    private val earcon: Earcon,
    private val scope: CoroutineScope,
    private val config: WakeWordConfig = WakeWordConfig(),
    manual: Flow<WakeEvent> = emptyFlow(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: VoiceLog = silentVoiceLog
) : WakeWord {
    private val detected = MutableSharedFlow<WakeEvent>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private val mutableStatus = MutableStateFlow(WakeStatus.STOPPED)

    /** Guards [loop], [paused] and opening the mic, so a pause can never be followed by a late open. */
    private val lock = Any()
    private var loop: Job? = null
    private var paused = false

    /** Counts pauses, so the loop also notices one that began and ended between two looks. */
    @Volatile
    private var pauses = 0

    override val wakes: Flow<WakeEvent> = merge(detected, manual)

    val status: StateFlow<WakeStatus> = mutableStatus.asStateFlow()

    override fun start() {
        synchronized(lock) {
            if (loop?.isActive == true) return
            loop = scope.launch(Dispatchers.Default) { run() }
        }
    }

    override fun stop() {
        synchronized(lock) {
            loop?.cancel()
            loop = null
            capture.stop()
            setStatus(WakeStatus.STOPPED)
        }
    }

    override fun pause(releaseMic: Boolean) {
        synchronized(lock) {
            paused = true
            pauses++
            if (releaseMic && capture.isCapturing) capture.stop()
            if (loop != null) setStatus(WakeStatus.PAUSED)
        }
    }

    override fun resume() {
        synchronized(lock) { paused = false }
    }

    private suspend fun run() {
        // Throwable on purpose: a phone without the native library throws an Error, and the app must still start.
        val models = runCatching(loadModels).getOrElse {
            log("wakeword", "models_unavailable", mapOf("error" to it.javaClass.simpleName))
            setStatus(WakeStatus.MODELS_MISSING)
            return
        }
        models.use {
            while (true) {
                try {
                    listen(OpenWakeWordPipeline(it))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("wakeword", "inference_failed", mapOf("error" to e.javaClass.simpleName))
                    setStatus(WakeStatus.FAILED)
                    delay(config.retryMs)
                }
            }
        }
    }

    private suspend fun listen(pipeline: OpenWakeWordPipeline) {
        val frame = ShortArray(FRAME_SAMPLES)
        var filled = 0
        var reader: PcmRingBuffer.Reader? = null
        var dropped = 0L
        var streak = 0
        var lastWakeAtMs: Long? = null
        var pausesSeen = pauses
        while (true) {
            kotlin.coroutines.coroutineContext.ensureActive()
            if (pauses != pausesSeen) {
                pausesSeen = pauses
                reader = null
            }
            if (reader != null && capture.status == CaptureStatus.READ_ERROR) {
                // The mic was lost mid-stream (often another app took it): wait instead of reopening in a tight loop.
                reader = null
                setStatus(WakeStatus.MIC_UNAVAILABLE)
                delay(config.retryMs)
            }
            when (openMic()) {
                WakeStatus.LISTENING -> Unit
                WakeStatus.PAUSED -> {
                    reader = null
                    delay(config.pollMs)
                    continue
                }
                else -> {
                    reader = null
                    delay(config.retryMs)
                    continue
                }
            }
            val source = reader ?: capture.buffer.newReader().also {
                reader = it
                dropped = 0
                filled = 0
                streak = 0
                pipeline.reset()
            }
            val samples = source.read(FRAME_SAMPLES - filled)
            if (source.dropped > dropped) {
                // The phone was too slow and audio was lost: do not join what is on each side of the gap.
                log("wakeword", "audio_lost", mapOf("ms" to (source.dropped - dropped) / SAMPLES_PER_MS))
                dropped = source.dropped
                filled = 0
                streak = 0
                pipeline.reset()
            }
            samples.copyInto(frame, filled)
            filled += samples.size
            if (filled < FRAME_SAMPLES) {
                delay(config.pollMs)
                continue
            }
            filled = 0

            val startedAt = System.nanoTime()
            val score = pipeline.process(frame)
            streak = if (score >= config.threshold) streak + 1 else 0
            val now = clock()
            val cooling = lastWakeAtMs?.let { now - it < config.cooldownMs } ?: false
            if (streak < config.patienceFrames || cooling) continue
            streak = 0
            if (!wake(now, score)) continue
            lastWakeAtMs = now
            val inferenceMs = (System.nanoTime() - startedAt) / NANOS_PER_MS
            // From the end of the frame that woke us to the event: work done plus audio already waiting behind it.
            val waitingMs = source.pending / SAMPLES_PER_MS
            log(
                "wakeword",
                "wake",
                mapOf("score" to score, "inference_ms" to inferenceMs, "latency_ms" to maxOf(inferenceMs, waitingMs))
            )
        }
    }

    /** Opens the mic unless paused. Returns LISTENING, PAUSED or MIC_UNAVAILABLE. */
    private fun openMic(): WakeStatus = synchronized(lock) {
        val next = when {
            paused -> WakeStatus.PAUSED
            capture.isCapturing || capture.start() -> WakeStatus.LISTENING
            else -> WakeStatus.MIC_UNAVAILABLE
        }
        setStatus(next)
        next
    }

    /** False if a pause arrived while this frame was being scored. */
    private fun wake(atMs: Long, score: Float): Boolean {
        synchronized(lock) { if (paused) return false }
        // Outside the lock: whoever receives the wake may call pause() from another thread at once.
        runCatching { earcon.play() }
            .onFailure { log("wakeword", "earcon_failed", mapOf("error" to it.javaClass.simpleName)) }
        return detected.tryEmit(WakeEvent(atMs, score))
    }

    private fun setStatus(next: WakeStatus) {
        if (mutableStatus.value == next) return
        mutableStatus.value = next
        log("wakeword", "status", mapOf("status" to next.name))
    }

    private companion object {
        const val SAMPLES_PER_MS = CAPTURE_SAMPLE_RATE / 1_000
        const val NANOS_PER_MS = 1_000_000
    }
}
