package avn.app.voice

import avn.contracts.ActionPlan
import avn.contracts.EventType
import avn.contracts.Level
import avn.contracts.Source
import avn.contracts.SpeechCandidate
import avn.contracts.SpeechRequest
import avn.engine.EngineInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** WS14-04 states: one owner, so wake, STT, intent and speech never overlap. */
enum class VoiceState { IDLE, LISTENING, ROUTING, ACTING, SPEAKING }

/** Numbers for [VoiceFlow], from `config/voice.json` (PROPOSED). */
data class VoiceFlowConfig(
    /** Longest a [SttEngine.listen] call may take after the wake word. */
    val listenTimeoutMs: Long,
    /** Longest the flow waits in Speaking for [VoiceFlow.speechFinished] before going back to Idle anyway. */
    val speakingTimeoutMs: Long
) {
    init {
        require(listenTimeoutMs > 0 && speakingTimeoutMs > 0) { "timeouts must be positive" }
    }

    companion object {
        val DEFAULT = VoiceFlowConfig(listenTimeoutMs = 8_000, speakingTimeoutMs = 30_000)

        fun load(resourcePath: String = "/config/voice.json"): VoiceFlowConfig {
            val text = VoiceFlowConfig::class.java.getResourceAsStream(resourcePath)
                ?.bufferedReader()
                ?.use { it.readText() }
                ?: return DEFAULT
            return runCatching { parse(text) }.getOrDefault(DEFAULT)
        }

        fun parse(json: String): VoiceFlowConfig {
            val root = Json.parseToJsonElement(json).jsonObject
            return VoiceFlowConfig(
                listenTimeoutMs = root.getValue("listenTimeoutMs").jsonPrimitive.long,
                speakingTimeoutMs = root.getValue("speakingTimeoutMs").jsonPrimitive.long
            )
        }
    }
}

/**
 * Where the flow reports `listening` and `speaking` (WS14-04 step 4). It is a hook, not [EngineInput.updateContext]
 * directly, because that call takes every context flag with a default of false: calling it with only `listening`
 * would clear `navigationActive` and `sosActive` set by other modules. The wiring task merges these two flags into
 * the app's full context before calling the engine.
 */
fun interface VoiceContextSink {
    fun report(listening: Boolean, speaking: Boolean)
}

/**
 * WS14-04 (AVN-222): the voice turn, from wake to speech, as one state machine.
 *
 * Idle -(wake)-> Listening -(final transcript)-> Routing -(plan)-> Acting -(something to say)-> Speaking -> Idle.
 * - A wake while not Idle is ignored (no overlapping turns).
 * - Only a final transcript reaches the router, once (WS12-07). Listening goes through [SttWithFallback]: silence or
 *   no-match asks once to repeat, every other failure speaks its own sentence, then the turn ends.
 * - The plan's [ActionPlan.spokenAck] is spoken first, then [ActionRouter.execute] runs. A plan with no steps
 *   speaks its clarification. A plan that needs confirmation is not run here: the confirmation flow is WS14-09.
 * - [cancel] (the "cancel" command, a debug button) and every timeout return to Idle.
 * - [onCriticalAlert] while Listening aborts the listen (architecture.md section 5: "Critical while listening:
 *   abort listening, speak, re-prompt"); the user wakes again to retry.
 * - Every step of a turn first checks that its [Turn] is still the current one. A cancelled turn whose operation
 *   completes late therefore says nothing, runs nothing and cannot move or clean up the turn that replaced it.
 * - Speech goes to the engine as [SpeechCandidate]s; the flow never calls the speaker (android/CLAUDE.md rule 2).
 * - WS11-06: with [speakingNow] the flow also keeps the phone from hearing itself. A wake while anything is spoken is
 *   ignored; the wake word is paused during a turn and during all speech, and lets go of the microphone before
 *   [SttEngine.listen]; the turn ends when the engine has nothing left to say; a Critical aborts the listen.
 * - Logs carry states and counts, never transcript text.
 */
class VoiceFlow(
    private val wakeWord: WakeWord,
    private val stt: SttEngine,
    private val router: IntentRouter,
    private val actions: ActionRouter,
    private val engine: EngineInput,
    private val scope: CoroutineScope,
    private val config: VoiceFlowConfig = VoiceFlowConfig.DEFAULT,
    private val context: VoiceContextSink = VoiceContextSink { _, _ -> },
    private val log: VoiceLog = silentVoiceLog,
    /** What the engine is speaking (`AppPriorityEngine.speakingNow`). Null: the owner calls [speechFinished] itself. */
    private val speakingNow: StateFlow<SpeechRequest?>? = null
) {
    /** One wake-to-speech turn. Compared by identity, so a late one can never pass for the current one. */
    private class Turn {
        var job: Job? = null
        var speechDone: CompletableDeferred<Unit>? = null
    }

    private val lock = Any()
    private val mutableState = MutableStateFlow(VoiceState.IDLE)
    private var turn: Turn? = null
    private var wakeCollector: Job? = null
    private var speechCollector: Job? = null

    private enum class WakeMode { ON, PAUSED, MIC_RELEASED }

    private var wakeMode = WakeMode.ON

    val state: StateFlow<VoiceState> = mutableState.asStateFlow()

    fun start() {
        synchronized(lock) {
            if (wakeCollector != null) return
            wakeWord.start()
            wakeCollector = scope.launch { wakeWord.wakes.collect { onWake(it) } }
            speechCollector = speakingNow?.let { speech -> scope.launch { speech.collect(::onSpeech) } }
        }
        log("voice_flow", "started", emptyMap())
    }

    fun stop() {
        synchronized(lock) {
            wakeCollector?.cancel()
            wakeCollector = null
            speechCollector?.cancel()
            speechCollector = null
        }
        wakeWord.stop()
        cancel()
    }

    /** Returns true if this wake started a turn. */
    fun onWake(event: WakeEvent): Boolean {
        val job = synchronized(lock) {
            if (mutableState.value != VoiceState.IDLE) {
                log("voice_flow", "wake_ignored", mapOf("state" to mutableState.value))
                return false
            }
            if (speakingNow?.value != null) {
                log("voice_flow", "wake_ignored", mapOf("state" to "speech"))
                return false
            }
            move(VoiceState.LISTENING)
            val started = Turn()
            turn = started
            // Lazy, so the turn's first line never runs while the lock is held, on any dispatcher.
            scope.launch(start = CoroutineStart.LAZY) { runTurn(started) }.also { started.job = it }
        }
        job.start()
        log("voice_flow", "wake", mapOf("confidence" to event.confidence))
        return true
    }

    /** Ends whatever turn is running and goes back to Idle. */
    fun cancel() {
        val running = synchronized(lock) { turn.also { release() } }
        running?.job?.cancel()
    }

    /** A Critical alert is about to be spoken. Listening stops so the user hears it. */
    fun onCriticalAlert() {
        val listening = synchronized(lock) {
            if (mutableState.value != VoiceState.LISTENING) return
            turn.also { release() }
        }
        log("voice_flow", "listen_aborted_for_critical", emptyMap())
        listening?.job?.cancel()
    }

    /** The engine finished speaking this turn's answer. Only for an owner that gives no [speakingNow]. */
    fun speechFinished() {
        synchronized(lock) { turn?.speechDone }?.complete(Unit)
    }

    private suspend fun runTurn(me: Turn) {
        try {
            val transcript = SttWithFallback(stt, { say(me, it) }, log).listen(config.listenTimeoutMs)
            if (transcript == null) {
                // The fallback sentence was already spoken; wait for it like any answer.
                log("voice_flow", "no_transcript", mapOf("failure" to stt.lastFailure))
                awaitSpeechThenFinish(me)
                return
            }
            moveTo(me, VoiceState.ROUTING)
            log(
                "voice_flow",
                "transcript",
                mapOf(
                    "chars" to transcript.text.length,
                    "confidence" to transcript.confidence
                )
            )
            val plan = router.route(transcript)
            moveTo(me, VoiceState.ACTING)
            speakAndFinish(me, act(me, plan))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ensureCurrent(me)
            log("voice_flow", "turn_failed", mapOf("error" to e.javaClass.simpleName))
            speakAndFinish(me, SOMETHING_WENT_WRONG)
        }
    }

    /** Runs the plan and returns what to say, if anything. */
    private suspend fun act(me: Turn, plan: ActionPlan): String? {
        if (plan.steps.isEmpty()) return plan.clarification
        if (plan.requiresConfirmation) {
            log("voice_flow", "needs_confirmation", mapOf("steps" to plan.steps.size))
            return NEEDS_CONFIRMATION
        }
        plan.spokenAck?.let { say(me, it) }
        log("voice_flow", "execute", mapOf("steps" to plan.steps.size))
        actions.execute(plan)
        return null
    }

    private suspend fun speakAndFinish(me: Turn, text: String?) {
        if (text == null) {
            finishTurn(me)
            return
        }
        awaitSpeechThenFinish(me, text)
    }

    /** Enters Speaking, says [text] if given, and waits for the end of the speech or the speaking timeout. */
    private suspend fun awaitSpeechThenFinish(me: Turn, text: String? = null) {
        val done = CompletableDeferred<Unit>()
        val speech = speakingNow
        synchronized(lock) {
            ensureCurrent(me)
            me.speechDone = done
            move(VoiceState.SPEAKING)
        }
        text?.let { say(me, it) }
        // The engine has already taken the answer: if it is quiet now, the answer was spoken or suppressed.
        val ended = withTimeoutOrNull(config.speakingTimeoutMs) {
            if (speech == null) done.await() else speech.first { it == null }
            true
        }
        if (ended == null) {
            log("voice_flow", "speaking_timeout", emptyMap())
        }
        finishTurn(me)
    }

    private fun finishTurn(me: Turn) {
        synchronized(lock) { if (turn === me) release() }
    }

    private fun say(me: Turn, text: String) {
        ensureCurrent(me)
        engine.submit(
            SpeechCandidate(text = text, source = Source.VOICE, type = EventType.SYSTEM_NOTICE, userRequested = true)
        )
    }

    private fun moveTo(me: Turn, next: VoiceState) = synchronized(lock) {
        ensureCurrent(me)
        move(next)
    }

    /** Ends the coroutine of a turn that was cancelled or replaced while its operation was still running. */
    private fun ensureCurrent(me: Turn) {
        if (synchronized(lock) { turn !== me }) throw CancellationException("turn is over")
    }

    /** Forgets the current turn and goes to Idle. Caller holds [lock]. */
    private fun release() {
        turn = null
        if (mutableState.value != VoiceState.IDLE) move(VoiceState.IDLE)
    }

    /** Caller holds [lock]. */
    private fun move(next: VoiceState) {
        val from = mutableState.value
        mutableState.value = next
        log("voice_flow", "state", mapOf("from" to from, "to" to next))
        syncWakeWord()
        context.report(listening = next == VoiceState.LISTENING, speaking = next == VoiceState.SPEAKING)
    }

    private fun onSpeech(request: SpeechRequest?) {
        synchronized(lock) { syncWakeWord() }
        if (request?.level == Level.CRITICAL) onCriticalAlert()
    }

    /** Lets the wake word hear only when no turn runs and nothing is spoken. Caller holds [lock]. */
    private fun syncWakeWord() {
        val speech = speakingNow ?: return
        val next = when {
            // Speech recognition opens the microphone itself, so it has to be free before the listen starts.
            mutableState.value == VoiceState.LISTENING -> WakeMode.MIC_RELEASED
            mutableState.value != VoiceState.IDLE || speech.value != null -> WakeMode.PAUSED
            else -> WakeMode.ON
        }
        if (next == wakeMode) return
        wakeMode = next
        when (next) {
            WakeMode.ON -> wakeWord.resume()
            WakeMode.PAUSED -> wakeWord.pause()
            WakeMode.MIC_RELEASED -> wakeWord.pause(releaseMic = true)
        }
    }

    companion object {
        const val SOMETHING_WENT_WRONG = "Sorry, something went wrong. Please try again."
        const val NEEDS_CONFIRMATION = "That needs your confirmation, which is not available yet."
    }
}
