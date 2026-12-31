package avn.app.voice

import avn.contracts.SpeechRequest
import avn.contracts.Transcript
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * WS11-06: opens the microphone only once the phone has stopped speaking. Without it "Please say that again" and the
 * yes/no questions would be the first thing speech recognition hears.
 *
 * The wait ends after [maxWaitMs]: with alerts one after another the user still gets their turn.
 */
class ListenWhenQuiet(
    private val stt: SttEngine,
    private val speakingNow: StateFlow<SpeechRequest?>,
    private val maxWaitMs: Long = DEFAULT_MAX_WAIT_MS
) : SttEngine by stt {
    override suspend fun listen(timeoutMs: Long): Transcript? {
        withTimeoutOrNull(maxWaitMs) { speakingNow.first { it == null } }
        return stt.listen(timeoutMs)
    }

    private companion object {
        const val DEFAULT_MAX_WAIT_MS = 10_000L
    }
}
