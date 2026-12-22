package avn.app.voice

import avn.contracts.Level
import avn.contracts.SpeechRequest
import avn.engine.SpeechOutput

/** Progress of one utterance, reported back to the engine (WS-13 "UtteranceStarted/Finished/Interrupted"). */
sealed interface UtteranceEvent {
    val utteranceId: String

    data class Started(override val utteranceId: String) : UtteranceEvent

    data class Finished(override val utteranceId: String) : UtteranceEvent

    data class Interrupted(override val utteranceId: String) : UtteranceEvent
}

/** Callbacks from the platform engine. They may arrive on any thread. */
interface TtsBackendListener {
    fun onStart(utteranceId: String)

    fun onDone(utteranceId: String)

    fun onError(utteranceId: String)
}

/**
 * The few things [AndroidTtsEngine] needs from `android.speech.tts.TextToSpeech`. Keeping them behind this
 * interface lets every rule of the wrapper run as a plain JVM test ([PlatformTtsBackend] is the real one).
 */
interface TtsBackend {
    /** Starts the platform engine. [onReady] gets false when no TTS engine is installed or it failed to start. */
    fun init(listener: TtsBackendListener, onReady: (Boolean) -> Unit)

    /** False if the platform refused the request. [flush] drops whatever is playing or queued first. */
    fun speak(text: String, utteranceId: String, flush: Boolean): Boolean

    /** Cuts the current utterance and drops the platform queue. */
    fun stop()

    fun shutdown()
}

/** What the user gets when there is no voice at all: a vibration, so an alert is never silent. */
fun interface NoTtsFallback {
    fun signal(request: SpeechRequest)
}

/**
 * WS13-02 (AVN-162): the real [SpeechOutput] on Android's offline `TextToSpeech`.
 *
 * - Only the engine calls it (android/CLAUDE.md rule 2); it is bound through the `tts` seam in WS13-07.
 * - Critical flushes whatever is speaking or queued and speaks at once; every other level is queued.
 * - Requests that arrive before the platform engine is ready wait in a small pending list.
 * - If the platform engine cannot start (none installed, init error), it never crashes: each request
 *   triggers [NoTtsFallback] and is reported finished at once, so the engine never waits forever.
 * - Every utterance reports [UtteranceEvent]s to [listeners]: Started, then Finished or Interrupted, once.
 * - Logs carry ids, level and length only, never the text.
 */
class AndroidTtsEngine(
    private val backend: TtsBackend,
    private val fallback: NoTtsFallback,
    private val log: VoiceLog = silentVoiceLog
) : SpeechOutput {
    enum class State { INITIALIZING, READY, FAILED, SHUT_DOWN }

    private val lock = Any()
    private var state = State.INITIALIZING
    private val pending = ArrayDeque<SpeechRequest>()

    /** Handed to the platform and not yet finished, in play order. The first one is playing. */
    private val inFlight = LinkedHashMap<String, SpeechRequest>()
    private val started = HashSet<String>()
    private val listeners = mutableListOf<(UtteranceEvent) -> Unit>()

    init {
        backend.init(PlatformListener(), ::onInit)
    }

    val currentState: State get() = synchronized(lock) { state }

    override val isSpeaking: Boolean get() = synchronized(lock) { inFlight.isNotEmpty() || pending.isNotEmpty() }

    fun addListener(listener: (UtteranceEvent) -> Unit) {
        synchronized(lock) { listeners.add(listener) }
    }

    override fun speak(request: SpeechRequest) {
        val events = mutableListOf<UtteranceEvent>()
        var useFallback = false
        synchronized(lock) {
            log(
                "tts",
                "speak",
                mapOf("utterance" to request.utteranceId, "level" to request.level, "chars" to request.text.length)
            )
            val critical = request.level == Level.CRITICAL
            when (state) {
                State.INITIALIZING -> {
                    if (critical) {
                        val dropped = pending.filter { it.level != Level.CRITICAL }
                        pending.removeAll(dropped)
                        dropped.forEach { events += UtteranceEvent.Interrupted(it.utteranceId) }
                    }
                    if (pending.size >= MAX_PENDING) {
                        events += UtteranceEvent.Interrupted(pending.removeFirst().utteranceId)
                    }
                    pending.addLast(request)
                }
                State.READY -> {
                    if (critical) interruptAll(events)
                    handOver(request, flush = critical, events)
                }
                State.FAILED, State.SHUT_DOWN -> {
                    useFallback = true
                    events += UtteranceEvent.Started(request.utteranceId)
                    events += UtteranceEvent.Finished(request.utteranceId)
                }
            }
        }
        if (useFallback) fallback.signal(request)
        emit(events)
    }

    /** `stop(null)` flushes everything. `stop(id)` cuts that utterance only; the rest keeps its order. */
    override fun stop(utteranceId: String?) {
        val events = mutableListOf<UtteranceEvent>()
        synchronized(lock) {
            log("tts", "stop", mapOf("utterance" to utteranceId))
            if (utteranceId == null) {
                while (pending.isNotEmpty()) events += UtteranceEvent.Interrupted(pending.removeFirst().utteranceId)
                interruptAll(events)
                return@synchronized
            }
            if (pending.removeAll { it.utteranceId == utteranceId }) {
                events += UtteranceEvent.Interrupted(utteranceId)
                return@synchronized
            }
            if (utteranceId !in inFlight) return@synchronized
            // The platform can only drop its whole queue, so stop everything and hand the others back in order.
            val keep = inFlight.values.filter { it.utteranceId != utteranceId }
            backend.stop()
            inFlight.clear()
            started.remove(utteranceId)
            events += UtteranceEvent.Interrupted(utteranceId)
            keep.forEach { handOver(it, flush = false, events) }
        }
        emit(events)
    }

    fun shutdown() {
        val events = mutableListOf<UtteranceEvent>()
        synchronized(lock) {
            while (pending.isNotEmpty()) events += UtteranceEvent.Interrupted(pending.removeFirst().utteranceId)
            interruptAll(events)
            state = State.SHUT_DOWN
        }
        backend.shutdown()
        emit(events)
    }

    private fun onInit(ok: Boolean) {
        val events = mutableListOf<UtteranceEvent>()
        val unspoken = mutableListOf<SpeechRequest>()
        synchronized(lock) {
            if (state != State.INITIALIZING) return
            state = if (ok) State.READY else State.FAILED
            log("tts", if (ok) "ready" else "init_failed", emptyMap())
            while (pending.isNotEmpty()) {
                val next = pending.removeFirst()
                if (ok) {
                    handOver(next, flush = false, events)
                } else {
                    unspoken += next
                    events += UtteranceEvent.Started(next.utteranceId)
                    events += UtteranceEvent.Finished(next.utteranceId)
                }
            }
        }
        unspoken.forEach(fallback::signal)
        emit(events)
    }

    /** Caller holds [lock]. */
    private fun handOver(request: SpeechRequest, flush: Boolean, events: MutableList<UtteranceEvent>) {
        inFlight[request.utteranceId] = request
        if (!backend.speak(request.text, request.utteranceId, flush)) {
            log("tts", "speak_refused", mapOf("utterance" to request.utteranceId))
            inFlight.remove(request.utteranceId)
            events += UtteranceEvent.Started(request.utteranceId)
            events += UtteranceEvent.Finished(request.utteranceId)
        }
    }

    /** Caller holds [lock]. Cuts the platform and reports every handed-over utterance as interrupted. */
    private fun interruptAll(events: MutableList<UtteranceEvent>) {
        if (inFlight.isEmpty()) return
        backend.stop()
        inFlight.keys.forEach { events += UtteranceEvent.Interrupted(it) }
        inFlight.clear()
        started.clear()
    }

    private fun emit(events: List<UtteranceEvent>) {
        if (events.isEmpty()) return
        val targets = synchronized(lock) { listeners.toList() }
        events.forEach { event -> targets.forEach { it(event) } }
    }

    private inner class PlatformListener : TtsBackendListener {
        override fun onStart(utteranceId: String) {
            val fire = synchronized(lock) { utteranceId in inFlight && started.add(utteranceId) }
            if (fire) emit(listOf(UtteranceEvent.Started(utteranceId)))
        }

        override fun onDone(utteranceId: String) = finish(utteranceId, error = false)

        override fun onError(utteranceId: String) = finish(utteranceId, error = true)

        private fun finish(utteranceId: String, error: Boolean) {
            val events = mutableListOf<UtteranceEvent>()
            synchronized(lock) {
                // Already reported (stopped or flushed by us): the platform's late callback is ignored.
                if (inFlight.remove(utteranceId) == null) return
                if (error) log("tts", "utterance_error", mapOf("utterance" to utteranceId))
                if (started.remove(utteranceId).not()) events += UtteranceEvent.Started(utteranceId)
                events += UtteranceEvent.Finished(utteranceId)
            }
            emit(events)
        }
    }

    companion object {
        const val MAX_PENDING = 8
    }
}
