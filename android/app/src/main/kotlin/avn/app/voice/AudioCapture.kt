package avn.app.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 16 kHz mono 16-bit PCM: what openWakeWord and the recognizers expect (TD-002, WS-11). */
const val CAPTURE_SAMPLE_RATE = 16_000

/**
 * Last N seconds of microphone audio, in memory only (WS-11 privacy rule: no audio is written anywhere).
 * One writer (the capture loop), any number of [Reader]s, each with its own position. A reader that falls
 * more than [capacity] samples behind skips to the oldest sample still held and is told how many it lost.
 */
class PcmRingBuffer(val capacity: Int) {
    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    private val lock = Any()
    private val samples = ShortArray(capacity)

    /** Samples ever written. The newest sample sits at `(written - 1) % capacity`. */
    private var written = 0L

    val totalWritten: Long get() = synchronized(lock) { written }

    fun write(source: ShortArray, count: Int = source.size) {
        require(count in 0..source.size) { "count out of range" }
        synchronized(lock) {
            // Only the last `capacity` samples of a huge write can survive.
            val skip = (count - capacity).coerceAtLeast(0)
            var offset = skip
            var position = ((written + skip) % capacity).toInt()
            while (offset < count) {
                val run = minOf(count - offset, capacity - position)
                System.arraycopy(source, offset, samples, position, run)
                offset += run
                position = (position + run) % capacity
            }
            written += count
        }
    }

    /** The newest [count] samples (fewer if not that many were written yet), oldest first. */
    fun latest(count: Int): ShortArray = synchronized(lock) {
        val n = minOf(count.toLong(), written, capacity.toLong()).toInt()
        copyOut(written - n, n)
    }

    fun clear() = synchronized(lock) {
        samples.fill(0)
        written = 0
    }

    /** A reader that starts at the newest sample: it sees only audio captured after it was made. */
    fun newReader(): Reader = Reader(totalWritten)

    /** Caller holds [lock]. Copies [n] samples starting at absolute index [from]. */
    private fun copyOut(from: Long, n: Int): ShortArray {
        val out = ShortArray(n)
        var position = (from % capacity).toInt()
        var offset = 0
        while (offset < n) {
            val run = minOf(n - offset, capacity - position)
            System.arraycopy(samples, position, out, offset, run)
            offset += run
            position = (position + run) % capacity
        }
        return out
    }

    inner class Reader internal constructor(private var position: Long) {
        /** Samples this reader lost because it fell more than [capacity] behind. */
        var dropped: Long = 0
            private set

        /** Samples written that this reader has not read yet. */
        val pending: Long get() = synchronized(lock) { (written - position).coerceAtLeast(0) }

        /** Everything new since the last read, up to [max] samples, oldest first. Empty if nothing is new. */
        fun read(max: Int = capacity): ShortArray = synchronized(lock) {
            // The buffer was cleared (capture stopped) since the last read: start again with the new audio.
            if (position > written) position = 0
            val oldest = (written - capacity).coerceAtLeast(0)
            if (position < oldest) {
                dropped += oldest - position
                position = oldest
            }
            val n = minOf((written - position).toInt(), max)
            val out = copyOut(position, n)
            position += n
            out
        }
    }
}

/** Where [AudioCapture] gets its samples. [AudioRecordSource] on the phone; a scripted source in tests. */
interface PcmSource {
    /** Opens the mic. False when it cannot (no permission, mic held by another app, no device). */
    fun open(): Boolean

    /** Blocks until some samples arrive. Returns the count, or a negative number on error. */
    fun read(buffer: ShortArray): Int

    /** Releases the mic. Safe to call twice. */
    fun close()
}

/** Health reported by [AudioCapture], for `AppState.moduleHealth` ("audio"). */
enum class CaptureStatus { STOPPED, CAPTURING, MIC_UNAVAILABLE, READ_ERROR }

/**
 * WS11-04 (AVN-82): the one microphone reader, shared by the wake word and STT, so the mic is opened once.
 *
 * - [start] opens the mic and fills a [PcmRingBuffer] holding the last [bufferSeconds] seconds.
 * - [stop] ends the loop and releases the mic; nothing is kept on disk, and [stop] clears the buffer.
 * - Failure is soft: a mic that cannot open or a read error ends capture with a [CaptureStatus], never a crash.
 * - Logs carry status and counts only.
 */
class AudioCapture(
    private val source: PcmSource,
    private val scope: CoroutineScope,
    bufferSeconds: Int = DEFAULT_BUFFER_SECONDS,
    private val log: VoiceLog = silentVoiceLog,
    private val chunkSamples: Int = CAPTURE_SAMPLE_RATE / 10
) {
    val buffer = PcmRingBuffer(bufferSeconds * CAPTURE_SAMPLE_RATE)

    private val lock = Any()
    private var loop: Job? = null

    @Volatile
    var status: CaptureStatus = CaptureStatus.STOPPED
        private set

    val isCapturing: Boolean get() = status == CaptureStatus.CAPTURING

    /** Returns false if the mic could not be opened. Calling it while capturing does nothing. */
    fun start(): Boolean {
        synchronized(lock) {
            if (loop?.isActive == true) return true
            if (!source.open()) {
                status = CaptureStatus.MIC_UNAVAILABLE
                log("audio", "mic_unavailable", emptyMap())
                return false
            }
            status = CaptureStatus.CAPTURING
            log("audio", "capture_started", emptyMap())
            loop = scope.launch(Dispatchers.IO) { pump() }
            return true
        }
    }

    fun stop() {
        val job = synchronized(lock) {
            val running = loop
            loop = null
            running
        }
        job?.cancel()
        source.close()
        buffer.clear()
        if (status == CaptureStatus.CAPTURING) status = CaptureStatus.STOPPED
        log("audio", "capture_stopped", emptyMap())
    }

    private suspend fun pump() {
        val chunk = ShortArray(chunkSamples)
        try {
            while (scope.isActive && kotlin.coroutines.coroutineContext.isActive) {
                val n = source.read(chunk)
                if (n < 0) {
                    // stop() released the mic under a blocked read: a clean stop, not an error.
                    if (!kotlin.coroutines.coroutineContext.isActive) break
                    status = CaptureStatus.READ_ERROR
                    log("audio", "read_error", mapOf("code" to n))
                    break
                }
                if (n > 0) buffer.write(chunk, n)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = CaptureStatus.READ_ERROR
            log("audio", "read_failed", mapOf("error" to e.javaClass.simpleName))
        } finally {
            if (status != CaptureStatus.CAPTURING) source.close()
        }
    }

    companion object {
        const val DEFAULT_BUFFER_SECONDS = 4
    }
}
