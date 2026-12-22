package avn.app.sos

import avn.app.voice.VoiceLog
import avn.app.voice.silentVoiceLog
import avn.contracts.EventType
import avn.contracts.Source
import avn.contracts.SpeechCandidate
import avn.engine.EngineInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** [SosTimer] on coroutines, for the app. Tests use a manual timer. */
class CoroutineSosTimer(private val scope: CoroutineScope) : SosTimer {
    override fun schedule(delayMs: Long, action: () -> Unit): SosTimer.Cancellable {
        val job = scope.launch {
            delay(delayMs)
            action()
        }
        return SosTimer.Cancellable { job.cancel() }
    }
}

/** What SOS says. All of it goes to the engine as `sos_countdown` speech, the only speech allowed during SOS. */
object SosSpeech {
    fun countdown(seconds: Long) = "Sending SOS in $seconds seconds. Say cancel to stop."

    const val CANCELLED = "SOS cancelled."
    const val NO_CONTACTS = "SOS failed. No emergency contacts are set up."

    fun sent(count: Int) = if (count == 1) "SOS sent to 1 contact." else "SOS sent to $count contacts."

    fun failed(reason: String) = when (reason) {
        "no_permission" -> "SOS failed. The app is not allowed to send text messages."
        "no_signal", "radio_off" -> "SOS failed. There is no mobile signal."
        else -> "SOS failed. The message could not be sent."
    }

    const val NO_LOCATION_NOTE = " Your location was not available."
}

/**
 * WS21-08 (AVN-287): one trigger runs the whole SOS flow on the phone, offline.
 *
 * trigger -> [SosStateMachine] countdown spoken as Critical (`sos_countdown`) -> cancel window ->
 * [SosLocationFixer] (bounded) -> [SmsSender] to every team contact -> result spoken -> back to idle.
 *
 * - Each part is a seam: fake or real location, fake or `SmsManager` SMS, `FakeSpeaker` or TTS behind the engine.
 * - The send is blocked when the recipient policy fails ([SmsSender] returns `not_allowed`) or there are no contacts.
 * - Success = at least one SMS sent. A missing location still sends (the text says so).
 * - [onActiveChanged] reports SOS active for `AppState.sosActive`. Logs carry states, counts and reasons only.
 * - `/sos` push (WS21-11) and the full failure handling (WS21-09) are separate tasks.
 */
class SosService(
    private val engine: EngineInput,
    private val location: SosLocationFixer,
    private val sms: SmsSender,
    private val contacts: suspend () -> Set<String>,
    private val scope: CoroutineScope,
    config: SosConfig = SosConfig.DEFAULT,
    timer: SosTimer = CoroutineSosTimer(scope),
    clock: () -> Long = System::currentTimeMillis,
    private val onActiveChanged: (Boolean) -> Unit = {},
    private val log: VoiceLog = silentVoiceLog
) : Sos {
    private val countdownSeconds = config.countdownMs / 1_000
    val machine = SosStateMachine(config, timer, clock, log) { source -> scope.launch { send(source) } }

    override fun trigger(source: SosTrigger) {
        if (!machine.trigger(source)) return
        onActiveChanged(true)
        say(SosSpeech.countdown(countdownSeconds))
    }

    override fun cancel() {
        if (!machine.cancel()) return
        say(SosSpeech.CANCELLED)
        finish()
    }

    private suspend fun send(source: SosTrigger) {
        try {
            val recipients = contacts()
            if (recipients.isEmpty()) {
                machine.sendFinished(ok = false, reason = "no_contacts")
                say(SosSpeech.NO_CONTACTS)
                return
            }
            val fix = location.fetch()
            val text = SosMessage.build(fix)
            val results = recipients.map { sms.send(it, text) }
            val sent = results.count { it == SmsResult.Sent }
            log("sos", "send_done", mapOf("source" to source, "sent" to sent, "of" to recipients.size))
            if (sent > 0) {
                machine.sendFinished(ok = true)
                val note = if (fix is SosLocation.Unavailable) SosSpeech.NO_LOCATION_NOTE else ""
                say(SosSpeech.sent(sent) + note)
            } else {
                val reason = (results.firstOrNull() as? SmsResult.Failed)?.reason ?: "send_failed"
                machine.sendFinished(ok = false, reason = reason)
                say(SosSpeech.failed(reason))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("sos", "send_threw", mapOf("error" to e.javaClass.simpleName))
            machine.sendFinished(ok = false, reason = "send_failed")
            say(SosSpeech.failed("send_failed"))
        } finally {
            finish()
        }
    }

    private fun finish() {
        machine.reset()
        onActiveChanged(false)
    }

    private fun say(text: String) = engine.submit(
        SpeechCandidate(text = text, source = Source.SYSTEM, type = EventType.SOS_COUNTDOWN, timeSensitive = true)
    )
}
