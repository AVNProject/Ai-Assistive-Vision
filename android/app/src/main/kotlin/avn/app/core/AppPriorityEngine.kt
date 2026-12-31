package avn.app.core

import avn.app.core.logging.JsonLinesLogger
import avn.app.data.AlertLogger
import avn.app.data.FakeAlertLogger
import avn.contracts.Event
import avn.contracts.SpeechCandidate
import avn.contracts.SpeechRequest
import avn.engine.Clock
import avn.engine.DecisionRecord
import avn.engine.EngineInput
import avn.engine.PriorityEngine
import avn.engine.SpeechOutput
import avn.engine.SystemClock
import avn.engine.UtteranceEvent
import avn.engine.scenario.DecisionLog
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The app's [EngineInput]: engine v1 ([PriorityEngine], AVN-52) behind the one seam every producer
 * already uses. It replaces the Phase 2 stand-in `FakeEngineInput`, which only logged events.
 *
 * - Thread safety: [PriorityEngine] is plain single-threaded Kotlin, and producers (UI, camera,
 *   voice, navigation) call from different threads, so every call goes through one lock.
 * - Utterance completion (WS13-07): the engine listens to the speaker's [UtteranceEvent]s; Finished
 *   and Interrupted both end the utterance ([onUtteranceFinished]), which lets the next queued item
 *   play. An event that the speaker fires from inside an engine call (a Critical flush interrupts
 *   what was playing while the engine is still dispatching) is held until that call returns, so the
 *   engine is never re-entered mid-decision. A speaker that reports `isSpeaking = false` right after
 *   `speak()` (`FakeSpeaker` with autoFinish) is still treated as finished at once.
 * - Decisions: every [DecisionRecord] goes to the JSON-lines log (ids, decision and reason only,
 *   never text), to [decisions], and to [AlertLogger] (the Room alert log, WS03-05). Store writes
 *   run in [scope] in order, off the caller's thread; a failed write is logged without content and
 *   never blocks or breaks speech.
 */
@Singleton
class AppPriorityEngine internal constructor(
    private val speaker: SpeechOutput,
    private val log: JsonLinesLogger,
    clock: Clock = SystemClock,
    private val alertLogger: AlertLogger = FakeAlertLogger(),
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) : EngineInput {
    @Inject constructor(speaker: SpeechOutput, log: JsonLinesLogger, alertLogger: AlertLogger, scope: CoroutineScope) :
        this(speaker, log, SystemClock, alertLogger, scope)

    private val lock = Any()
    private val engine = PriorityEngine(
        clock = clock,
        speaker = speaker,
        log = DecisionLog { id, decision, reason ->
            log.log("engine", "decision", fields = mapOf("id" to id, "decision" to decision, "reason" to reason))
        }
    )
    private val mutableDecisions = MutableStateFlow<List<DecisionRecord>>(emptyList())

    // ponytail: drop-oldest buffer, so a stalled database loses old rows instead of blocking the engine.
    private val pendingWrites = Channel<DecisionRecord>(PENDING_WRITES, BufferOverflow.DROP_OLDEST)
    private var lastStored: DecisionRecord? = null
    private var insideEngine = false
    private val heldEnds = ArrayDeque<String>()

    init {
        speaker.setUtteranceListener(::onUtteranceEvent)
        scope.launch {
            for (record in pendingWrites) {
                try {
                    alertLogger.record(record)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.log("engine", "alert_log_write_failed", fields = mapOf("error" to e.javaClass.simpleName))
                }
            }
        }
    }

    private val mutableSpeakingNow = MutableStateFlow<SpeechRequest?>(null)

    /**
     * What is being spoken, or null when it is quiet (WS11-06: the wake word pauses on it, the voice flow waits for it).
     * It goes straight from one utterance to the next when more is queued, so null means the engine has nothing to say.
     */
    val speakingNow: StateFlow<SpeechRequest?> = mutableSpeakingNow.asStateFlow()

    /** Engine decisions, oldest first, bounded by `decisionLogSize` in `config/engine.json`. */
    val decisions: StateFlow<List<DecisionRecord>> = mutableDecisions.asStateFlow()

    override fun submit(event: Event) = synchronized(lock) {
        guarded { engine.submit(event) }
        settle()
    }

    override fun submit(candidate: SpeechCandidate) = synchronized(lock) {
        guarded { engine.submit(candidate) }
        settle()
    }

    override fun updateContext(
        listening: Boolean,
        speaking: Boolean,
        moving: Boolean,
        navigationActive: Boolean,
        offline: Boolean,
        sosActive: Boolean
    ) = synchronized(lock) {
        guarded { engine.updateContext(listening, speaking, moving, navigationActive, offline, sosActive) }
        settle()
    }

    /** An utterance ended or was stopped. Normally reached through the speaker's [UtteranceEvent]s. */
    fun onUtteranceFinished(utteranceId: String) = synchronized(lock) {
        if (insideEngine) {
            heldEnds.addLast(utteranceId)
            return@synchronized
        }
        guarded { engine.onUtteranceFinished(utteranceId) }
        settle()
    }

    private fun onUtteranceEvent(event: UtteranceEvent) {
        when (event) {
            is UtteranceEvent.Started -> Unit
            is UtteranceEvent.Finished -> onUtteranceFinished(event.utteranceId)
            is UtteranceEvent.Interrupted -> onUtteranceFinished(event.utteranceId)
        }
    }

    /** Caller holds [lock]. Runs [block] with speaker callbacks held back until it returns. */
    private inline fun guarded(block: () -> Unit) {
        insideEngine = true
        try {
            block()
        } finally {
            insideEngine = false
        }
    }

    private fun settle() {
        // Ends the speaker reported while the engine was busy. Each may let the next item play.
        var drained = 0
        while (heldEnds.isNotEmpty() && drained++ < MAX_INSTANT_FINISHES * 4) {
            val id = heldEnds.removeFirst()
            guarded { engine.onUtteranceFinished(id) }
        }
        // A speaker that never reports speaking has already finished whatever it was handed.
        var guard = 0
        while (!speaker.isSpeaking && guard++ < MAX_INSTANT_FINISHES) {
            val current = engine.speakingNow ?: break
            guarded { engine.onUtteranceFinished(current.utteranceId) }
        }
        heldEnds.clear()
        mutableSpeakingNow.value = engine.speakingNow
        val all = engine.decisions
        mutableDecisions.value = all
        // Records newer than the last one handed to the store. If that one already fell off the
        // bounded list, every record still in it is newer.
        val last = lastStored
        val start = if (last == null) 0 else all.indexOfLast { it === last } + 1
        for (i in start until all.size) pendingWrites.trySend(all[i])
        if (all.isNotEmpty()) lastStored = all.last()
    }

    private companion object {
        /** More than the queue can ever hold; only guards against a speaker that misreports. */
        const val MAX_INSTANT_FINISHES = 16

        /** Decisions waiting for the store; far more than one burst of events produces. */
        const val PENDING_WRITES = 256
    }
}
