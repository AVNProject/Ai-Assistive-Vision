package avn.app.voice

import avn.contracts.Transcript

/** What the user hears for each [SttFailure] (WS12-06). Every failure has its own sentence; none is silent. */
object SttMessages {
    const val ASK_AGAIN_SILENCE = "I didn't hear anything. Please say it again."
    const val ASK_AGAIN_NO_MATCH = "Sorry, I didn't catch that. Please say it again."

    fun finalMessage(failure: SttFailure): String = when (failure) {
        SttFailure.SILENCE -> "I still didn't hear anything. Say the wake word when you're ready."
        SttFailure.NO_MATCH -> "I still couldn't understand. Say the wake word and try different words."
        SttFailure.BUSY -> "Speech recognition is busy. Please try again in a moment."
        SttFailure.NETWORK -> "Speech recognition needs the internet right now, and there's no connection."
        SttFailure.UNAVAILABLE ->
            "Offline English speech is not installed. Please download it in the phone's speech settings."
        SttFailure.NO_PERMISSION -> "I need microphone permission to hear you. Please allow it in settings."
        SttFailure.AUDIO -> "I can't use the microphone right now. Another app may be using it."
        SttFailure.OTHER, SttFailure.NONE -> "Speech recognition failed. Please try again."
    }
}

/**
 * WS12-06 (AVN-157): one voice command with the "ask once to repeat" rule (architecture.md WS-12).
 *
 * - Silence or no-match: the user is asked once to repeat, and one more listen runs. Never more than 2 listens.
 * - Busy, no network, missing offline pack, no permission, audio: no retry; the matching sentence is spoken.
 * - Every failure ends with a spoken sentence through [say] (the engine), never silence.
 * - The recognizer releases the mic after each listen (see [AndroidSttEngine]); this class adds no audio handling.
 */
class SttWithFallback(
    private val stt: SttEngine,
    private val say: (String) -> Unit,
    private val log: VoiceLog = silentVoiceLog
) {
    /** A final transcript, or null after the fallback sentence was spoken. */
    suspend fun listen(timeoutMs: Long): Transcript? {
        for (attempt in 1..MAX_ATTEMPTS) {
            val transcript = stt.listen(timeoutMs)
            if (transcript != null && transcript.isFinal && transcript.text.isNotBlank()) return transcript
            val failure = stt.lastFailure.takeIf { it != SttFailure.NONE } ?: SttFailure.SILENCE
            log("stt", "failed", mapOf("attempt" to attempt, "failure" to failure))
            val retryable = failure == SttFailure.SILENCE || failure == SttFailure.NO_MATCH
            if (retryable && attempt < MAX_ATTEMPTS) {
                val askAgain = when (failure) {
                    SttFailure.NO_MATCH -> SttMessages.ASK_AGAIN_NO_MATCH
                    else -> SttMessages.ASK_AGAIN_SILENCE
                }
                say(askAgain)
                continue
            }
            say(SttMessages.finalMessage(failure))
            return null
        }
        return null
    }

    companion object {
        /** "No retry loop over 2" (board acceptance). */
        const val MAX_ATTEMPTS = 2
    }
}
