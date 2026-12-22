package avn.app.sos

import avn.app.voice.VoiceLog
import avn.app.voice.silentVoiceLog
import kotlinx.coroutines.withTimeoutOrNull

/** The SOS text. Location as a maps link plus its accuracy and age, so the reader knows how much to trust it. */
object SosMessage {
    const val PREFIX = "AVN SOS: I need help."

    fun build(location: SosLocation): String = when (location) {
        is SosLocation.Fix -> {
            val age = if (location.ageMs < 60_000) "just now" else "${location.ageMs / 60_000} min old"
            "$PREFIX My location: ${location.mapsLink} (about ${location.accuracyM.toInt()} m, $age)."
        }
        SosLocation.Unavailable -> "$PREFIX My location is not available right now."
    }
}

/**
 * Numbers SOS may text. Development and demo use team phones from settings only; emergency services are blocked in
 * code in every build (android/CLAUDE.md). The full allow-list policy is WS21-07; this is the floor it builds on.
 */
object SmsRecipients {
    /** Egypt and common international emergency numbers. Never texted, whatever settings say. */
    private val EMERGENCY = setOf("112", "122", "123", "125", "126", "128", "180", "911", "999", "000", "110", "117")

    fun normalize(number: String): String = number.filter { it.isDigit() || it == '+' }.let {
        if (it.startsWith("00")) "+" + it.drop(2) else it
    }

    fun isEmergencyNumber(number: String): Boolean {
        val digits = normalize(number).removePrefix("+")
        return digits in EMERGENCY || digits.length <= SHORT_CODE_MAX
    }

    /** Team numbers from the settings value (comma separated), minus anything that is an emergency number. */
    fun parseAllowed(setting: String?): Set<String> = setting.orEmpty()
        .split(',')
        .map(::normalize)
        .filter { it.isNotEmpty() && !isEmergencyNumber(it) }
        .toSet()

    /** Short codes (premium, carrier, emergency) are never valid contacts. */
    private const val SHORT_CODE_MAX = 5
}

/** Result codes of one SMS send, mirroring `SmsManager.RESULT_ERROR_*` so the mapping is testable on the JVM. */
object SmsResultCodes {
    const val OK = -1 // Activity.RESULT_OK
    const val GENERIC_FAILURE = 1
    const val RADIO_OFF = 2
    const val NULL_PDU = 3
    const val NO_SERVICE = 4

    /** Short, loggable reasons; WS21-09 turns them into spoken sentences. */
    fun reason(code: Int): String = when (code) {
        RADIO_OFF -> "radio_off"
        NO_SERVICE -> "no_signal"
        NULL_PDU -> "bad_message"
        else -> "send_failed"
    }
}

/** The platform side: sends the parts and reports the first failing result code, or [SmsResultCodes.OK]. */
interface SmsTransport {
    fun hasPermission(): Boolean

    suspend fun send(to: String, text: String): Int
}

/**
 * WS21-06 (AVN-285): the real [SmsSender] on `SmsManager` (through [PlatformSmsTransport]).
 *
 * - Sends only to [allowedNumbers] (team phones from settings, emergency numbers removed); anything else is refused
 *   with `not_allowed` and nothing is sent.
 * - No SEND_SMS permission: `no_permission`, nothing sent, never a crash.
 * - Waits for the radio's "sent" result up to [resultTimeoutMs]; no answer is `timeout`.
 * - Logs carry the outcome and text length only, never the number or the text.
 */
class SmsManagerSender(
    private val transport: SmsTransport,
    private val allowedNumbers: suspend () -> Set<String>,
    private val resultTimeoutMs: Long = DEFAULT_RESULT_TIMEOUT_MS,
    private val log: VoiceLog = silentVoiceLog
) : SmsSender {
    override suspend fun send(to: String, text: String): SmsResult {
        val number = SmsRecipients.normalize(to)
        val result = when {
            SmsRecipients.isEmergencyNumber(number) || number !in allowedNumbers() -> SmsResult.Failed("not_allowed")
            !transport.hasPermission() -> SmsResult.Failed("no_permission")
            else -> {
                val code = runCatching { withTimeoutOrNull(resultTimeoutMs) { transport.send(number, text) } }
                    .getOrElse { error ->
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        SmsResultCodes.GENERIC_FAILURE
                    }
                when (code) {
                    null -> SmsResult.Failed("timeout")
                    SmsResultCodes.OK -> SmsResult.Sent
                    else -> SmsResult.Failed(SmsResultCodes.reason(code))
                }
            }
        }
        log(
            "sms",
            "send",
            mapOf(
                "result" to if (result is SmsResult.Failed) result.reason else "sent",
                "chars" to text.length
            )
        )
        return result
    }

    companion object {
        const val DEFAULT_RESULT_TIMEOUT_MS = 30_000L
    }
}
