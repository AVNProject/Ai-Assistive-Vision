package avn.app.sos

import avn.app.voice.VoiceLog
import avn.app.voice.silentVoiceLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** WS21-02 states (architecture.md WS-21: idle, countdown, sending, sent, failed, cancelled). */
sealed interface SosState {
    data object Idle : SosState

    /** [endsAtMs] is when sending starts unless cancelled. */
    data class Countdown(val source: SosTrigger, val startedAtMs: Long, val endsAtMs: Long) : SosState

    data class Sending(val source: SosTrigger) : SosState

    data object Sent : SosState

    data object Cancelled : SosState

    /** [reason] is a short code (no number, no message text), safe to log. */
    data class Failed(val reason: String) : SosState
}

/** Numbers for [SosStateMachine], from `config/sos.json` (PROPOSED). */
data class SosConfig(val countdownMs: Long) {
    init {
        require(countdownMs in MIN_COUNTDOWN_MS..MAX_COUNTDOWN_MS) {
            "countdownMs must be between $MIN_COUNTDOWN_MS and $MAX_COUNTDOWN_MS"
        }
    }

    companion object {
        const val MIN_COUNTDOWN_MS = 3_000L
        const val MAX_COUNTDOWN_MS = 30_000L
        val DEFAULT = SosConfig(countdownMs = 10_000L)

        fun load(resourcePath: String = "/config/sos.json"): SosConfig {
            val text = SosConfig::class.java.getResourceAsStream(resourcePath)
                ?.bufferedReader()
                ?.use { it.readText() }
                ?: return DEFAULT
            return runCatching { parse(text) }.getOrDefault(DEFAULT)
        }

        fun parse(json: String) =
            SosConfig(countdownMs = Json.parseToJsonElement(json).jsonObject.getValue("countdownMs").jsonPrimitive.long)
    }
}

/** Runs [action] once after [delayMs] unless the returned handle is cancelled. Injected so tests own time. */
fun interface SosTimer {
    fun schedule(delayMs: Long, action: () -> Unit): Cancellable

    fun interface Cancellable {
        fun cancel()
    }
}

/**
 * WS21-02 (AVN-281): the SOS state machine with its countdown and cancel window. Pure logic: no SMS, no
 * location, no speech. WS21-08 wires [onSendRequested] to location + SMS and reports back with
 * [sendFinished], and speaks each state through the engine.
 *
 * - `trigger` in Idle, Sent, Cancelled or Failed starts a countdown of [SosConfig.countdownMs].
 * - A second trigger during Countdown or Sending is ignored (double trigger never sends twice).
 * - `cancel` during Countdown stops it; nothing is sent. Once Sending starts it can no longer be cancelled.
 * - When the countdown ends, [onSendRequested] is called exactly once and the state is Sending until
 *   [sendFinished] reports Sent or Failed.
 * - Every transition is logged with the state name, source and reason code only, never numbers or text.
 *
 * Thread-safe: voice, keyword spotter and the timer may call it from different threads.
 */
class SosStateMachine(
    private val config: SosConfig = SosConfig.DEFAULT,
    private val timer: SosTimer,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: VoiceLog = silentVoiceLog,
    private val onSendRequested: (SosTrigger) -> Unit
) {
    private val lock = Any()
    private val mutableState = MutableStateFlow<SosState>(SosState.Idle)
    private var pendingTimer: SosTimer.Cancellable? = null

    /** Generation of the current countdown, so a late timer from a cancelled countdown does nothing. */
    private var generation = 0

    val state: StateFlow<SosState> = mutableState.asStateFlow()

    /** True while a trigger would be ignored (the engine's `sosActive` context flag). */
    val isActive: Boolean get() = state.value.let { it is SosState.Countdown || it is SosState.Sending }

    /** Returns true if this call started a countdown. */
    fun trigger(source: SosTrigger): Boolean {
        synchronized(lock) {
            val current = mutableState.value
            if (current is SosState.Countdown || current is SosState.Sending) {
                log("sos", "trigger_ignored", mapOf("source" to source, "state" to current.name()))
                return false
            }
            val now = clock()
            val gen = ++generation
            move(SosState.Countdown(source, now, now + config.countdownMs), mapOf("source" to source))
            pendingTimer = timer.schedule(config.countdownMs) { onCountdownEnded(gen) }
            return true
        }
    }

    /** Returns true if this call stopped a countdown. */
    fun cancel(): Boolean {
        synchronized(lock) {
            if (mutableState.value !is SosState.Countdown) {
                log("sos", "cancel_ignored", mapOf("state" to mutableState.value.name()))
                return false
            }
            generation++
            pendingTimer?.cancel()
            pendingTimer = null
            move(SosState.Cancelled)
            return true
        }
    }

    /** Called by the sender once the SMS attempt is over. [reason] is a short code, for example `no_signal`. */
    fun sendFinished(ok: Boolean, reason: String = "send_failed") {
        synchronized(lock) {
            if (mutableState.value !is SosState.Sending) {
                log("sos", "result_ignored", mapOf("state" to mutableState.value.name()))
                return
            }
            move(if (ok) SosState.Sent else SosState.Failed(reason), if (ok) emptyMap() else mapOf("reason" to reason))
        }
    }

    /** Back to Idle after a finished SOS, for example once its result was spoken. Ignored while active. */
    fun reset() {
        synchronized(lock) {
            if (!isActive && mutableState.value != SosState.Idle) move(SosState.Idle)
        }
    }

    private fun onCountdownEnded(gen: Int) {
        val source: SosTrigger
        synchronized(lock) {
            val current = mutableState.value
            if (gen != generation || current !is SosState.Countdown) return
            pendingTimer = null
            source = current.source
            move(SosState.Sending(source), mapOf("source" to source))
        }
        // Outside the lock: the sender may call sendFinished straight away.
        onSendRequested(source)
    }

    /** Caller holds [lock]. */
    private fun move(next: SosState, fields: Map<String, Any?> = emptyMap()) {
        val from = mutableState.value
        mutableState.value = next
        log("sos", "state", mapOf("from" to from.name(), "to" to next.name()) + fields)
    }

    private fun SosState.name(): String = when (this) {
        SosState.Idle -> "idle"
        is SosState.Countdown -> "countdown"
        is SosState.Sending -> "sending"
        SosState.Sent -> "sent"
        SosState.Cancelled -> "cancelled"
        is SosState.Failed -> "failed"
    }
}
