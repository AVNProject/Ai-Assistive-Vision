package avn.app.voice

import avn.contracts.Level
import avn.contracts.SpeechRequest
import avn.engine.SpeechOutput
import avn.engine.UtteranceEvent

/** Callbacks from the platform engine, keyed by platform utterance id. They may arrive on any thread. */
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
 * The real [SpeechOutput] on Android's offline `TextToSpeech`.
 *
 * WS13-02 (AVN-162):
 * - Only the engine calls it (android/CLAUDE.md rule 2); it is bound through the `tts` seam in WS13-07.
 * - Requests that arrive before the platform engine is ready wait in a small pending list.
 * - If the platform engine cannot start (none installed, init error), it never crashes: each request
 *   triggers [NoTtsFallback] and is reported finished at once, so the engine never waits forever.
 * - Logs carry ids, level and length only, never the text.
 *
 * WS13-04 (AVN-164):
 * - Critical flushes whatever is speaking or queued and speaks at once; every other level is queued in order.
 * - Each request is spoken as sentence chunks ([SentenceChunker]), so an interruption reports
 *   [UtteranceEvent.Interrupted.resumeFromChar] = the start of the sentence that was playing.
 * - The listener set by [setUtteranceListener] gets Started once, then Finished or Interrupted once.
 */
class AndroidTtsEngine(
    private val backend: TtsBackend,
    private val fallback: NoTtsFallback,
    private val log: VoiceLog = silentVoiceLog
) : SpeechOutput {
    enum class State { INITIALIZING, READY, FAILED, SHUT_DOWN }

    private class Playing(val request: SpeechRequest, val chunks: List<Chunk>) {
        var nextDone = 0
        var started = false

        val resumeFrom: Int get() = chunks.getOrNull(nextDone)?.start ?: 0
    }

    private val lock = Any()
    private var state = State.INITIALIZING
    private val pending = ArrayDeque<SpeechRequest>()

    /** Handed to the platform and not yet finished, in play order. The first one is playing. */
    private val inFlight = LinkedHashMap<String, Playing>()
    private var listener: ((UtteranceEvent) -> Unit)? = null

    init {
        backend.init(PlatformListener(), ::onInit)
    }

    val currentState: State get() = synchronized(lock) { state }

    override val isSpeaking: Boolean get() = synchronized(lock) { inFlight.isNotEmpty() || pending.isNotEmpty() }

    override fun setUtteranceListener(listener: ((UtteranceEvent) -> Unit)?) {
        synchronized(lock) { this.listener = listener }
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
            val target = inFlight[utteranceId] ?: return@synchronized
            // The platform can only drop its whole queue: stop everything and hand the others back in order,
            // each from its first unfinished sentence.
            val keep = inFlight.values.filter { it !== target }
            backend.stop()
            inFlight.clear()
            events += UtteranceEvent.Interrupted(utteranceId, target.resumeFrom)
            keep.forEach { resend(it, events) }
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
        val playing = Playing(request, SentenceChunker.split(request.text))
        inFlight[request.utteranceId] = playing
        send(playing, from = 0, flush = flush, events = events)
    }

    /** Caller holds [lock]. Hands an already started request back to the platform from its unfinished sentence. */
    private fun resend(playing: Playing, events: MutableList<UtteranceEvent>) {
        inFlight[playing.request.utteranceId] = playing
        send(playing, from = playing.nextDone, flush = false, events = events)
    }

    private fun send(playing: Playing, from: Int, flush: Boolean, events: MutableList<UtteranceEvent>) {
        val id = playing.request.utteranceId
        for (index in from until playing.chunks.size) {
            val ok = backend.speak(playing.chunks[index].text, platformId(id, index), flush && index == from)
            if (!ok) {
                log("tts", "speak_refused", mapOf("utterance" to id))
                inFlight.remove(id)
                if (!playing.started) events += UtteranceEvent.Started(id)
                events += UtteranceEvent.Finished(id)
                return
            }
        }
        if (playing.chunks.isEmpty()) {
            inFlight.remove(id)
            events += UtteranceEvent.Started(id)
            events += UtteranceEvent.Finished(id)
        }
    }

    /** Caller holds [lock]. Cuts the platform and reports every handed-over utterance as interrupted. */
    private fun interruptAll(events: MutableList<UtteranceEvent>) {
        if (inFlight.isEmpty()) return
        backend.stop()
        inFlight.values.forEach { events += UtteranceEvent.Interrupted(it.request.utteranceId, it.resumeFrom) }
        inFlight.clear()
    }

    private fun emit(events: List<UtteranceEvent>) {
        if (events.isEmpty()) return
        val target = synchronized(lock) { listener } ?: return
        events.forEach(target)
    }

    private inner class PlatformListener : TtsBackendListener {
        override fun onStart(platformUtteranceId: String) {
            val id = requestId(platformUtteranceId)
            val fire = synchronized(lock) {
                val playing = inFlight[id] ?: return@synchronized false
                (!playing.started).also { playing.started = true }
            }
            if (fire) emit(listOf(UtteranceEvent.Started(id)))
        }

        override fun onDone(platformUtteranceId: String) = chunkDone(platformUtteranceId, error = false)

        override fun onError(platformUtteranceId: String) = chunkDone(platformUtteranceId, error = true)

        private fun chunkDone(platformUtteranceId: String, error: Boolean) {
            val id = requestId(platformUtteranceId)
            val index = chunkIndex(platformUtteranceId)
            val events = mutableListOf<UtteranceEvent>()
            synchronized(lock) {
                // Already reported (stopped or flushed by us): the platform's late callback is ignored.
                val playing = inFlight[id] ?: return
                if (index != playing.nextDone) return
                if (error) log("tts", "utterance_error", mapOf("utterance" to id, "chunk" to index))
                if (!playing.started) {
                    playing.started = true
                    events += UtteranceEvent.Started(id)
                }
                playing.nextDone++
                if (playing.nextDone == playing.chunks.size) {
                    inFlight.remove(id)
                    events += UtteranceEvent.Finished(id)
                }
            }
            emit(events)
        }
    }

    companion object {
        const val MAX_PENDING = 8
        private const val SEPARATOR = '#'

        fun platformId(requestId: String, chunk: Int) = "$requestId$SEPARATOR$chunk"

        private fun requestId(platformId: String) = platformId.substringBeforeLast(SEPARATOR)

        private fun chunkIndex(platformId: String) = platformId.substringAfterLast(SEPARATOR).toIntOrNull() ?: -1
    }
}

/** One sentence of a request and where it starts in the request text. */
data class Chunk(val text: String, val start: Int)

/**
 * Splits text into sentences for TTS (WS-13 "chunk long reading text"). Long sentences are cut at a space
 * so no chunk exceeds [MAX_CHARS] (below the platform limit of 4000).
 */
object SentenceChunker {
    const val MAX_CHARS = 400
    private val END = Regex("""(?<=[.!?؟])\s+""")

    fun split(text: String): List<Chunk> {
        val chunks = mutableListOf<Chunk>()
        var start = 0
        for (match in END.findAll(text)) {
            add(text, start, match.range.first, chunks)
            start = match.range.last + 1
        }
        add(text, start, text.length, chunks)
        return chunks
    }

    private fun add(text: String, from: Int, to: Int, out: MutableList<Chunk>) {
        var start = from
        while (start < to && text[start].isWhitespace()) start++
        while (to - start > MAX_CHARS) {
            val space = text.lastIndexOf(' ', start + MAX_CHARS).takeIf { it > start } ?: (start + MAX_CHARS)
            out += Chunk(text.substring(start, space), start)
            start = space
            while (start < to && text[start].isWhitespace()) start++
        }
        val piece = text.substring(start, to).trimEnd()
        if (piece.isNotEmpty()) out += Chunk(piece, start)
    }
}
