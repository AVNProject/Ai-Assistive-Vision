package avn.app.voice

import avn.contracts.Transcript
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withTimeoutOrNull

/** Callbacks from one recognition session. They may arrive on any thread. */
interface RecognizerCallback {
    fun onPartial(text: String)

    /** Best hypothesis first. [confidences] may be empty when the recognizer gives none. */
    fun onFinal(hypotheses: List<String>, confidences: List<Float>)

    /** A `SpeechRecognizer.ERROR_*` code. */
    fun onError(code: Int)
}

/**
 * The few things [AndroidSttEngine] needs from `android.speech.SpeechRecognizer`, so every rule runs as a plain JVM
 * test. [PlatformRecognizerBackend] is the real one.
 */
interface RecognizerBackend {
    /** False when no recognizer exists on this phone. */
    val isAvailable: Boolean

    /** Opens one session. [language] is a BCP-47 tag such as `en-US`. */
    fun start(language: String, callback: RecognizerCallback)

    /** Ends the session and releases the recognizer and the mic. Safe to call twice. */
    fun release()
}

/** `SpeechRecognizer.ERROR_*` codes, copied so the mapping is testable on the JVM. */
object RecognizerErrors {
    const val NETWORK_TIMEOUT = 1
    const val NETWORK = 2
    const val AUDIO = 3
    const val SERVER = 4
    const val CLIENT = 5
    const val SPEECH_TIMEOUT = 6
    const val NO_MATCH = 7
    const val RECOGNIZER_BUSY = 8
    const val INSUFFICIENT_PERMISSIONS = 9
    const val TOO_MANY_REQUESTS = 10
    const val SERVER_DISCONNECTED = 11
    const val LANGUAGE_NOT_SUPPORTED = 12
    const val LANGUAGE_UNAVAILABLE = 13

    fun toFailure(code: Int): SttFailure = when (code) {
        NO_MATCH -> SttFailure.NO_MATCH
        SPEECH_TIMEOUT -> SttFailure.SILENCE
        RECOGNIZER_BUSY, TOO_MANY_REQUESTS -> SttFailure.BUSY
        INSUFFICIENT_PERMISSIONS -> SttFailure.NO_PERMISSION
        NETWORK, NETWORK_TIMEOUT, SERVER, SERVER_DISCONNECTED -> SttFailure.NETWORK
        AUDIO -> SttFailure.AUDIO
        LANGUAGE_NOT_SUPPORTED, LANGUAGE_UNAVAILABLE -> SttFailure.UNAVAILABLE
        else -> SttFailure.OTHER
    }
}

/**
 * WS12-04 (AVN-90): the real [SttEngine] on Android's `SpeechRecognizer`, English, on-device preferred.
 *
 * - One session per [listen], opened only when the voice flow asks (after the wake word) and released on every
 *   exit: result, error, timeout or cancellation. The recognizer never stays open.
 * - Returns the best hypothesis as a final [Transcript] with its confidence (0 when the recognizer gives none).
 *   Partial hypotheses go to [partials] only; they never come back from [listen].
 * - Returns null on silence, error or timeout, and sets [lastFailure] so the caller can say what went wrong (WS12-06).
 * - Logs carry lengths, confidence and failure codes, never the words.
 */
class AndroidSttEngine(
    private val backend: RecognizerBackend,
    private val language: String = "en-US",
    private val log: VoiceLog = silentVoiceLog
) : SttEngine {
    private val partialFlow = MutableSharedFlow<String>(extraBufferCapacity = BUFFERED_PARTIALS)

    /** Partial hypotheses of the session in progress (WS12-05 builds on this). */
    val partials: Flow<String> = partialFlow.asSharedFlow()

    @Volatile
    override var lastFailure: SttFailure = SttFailure.NONE
        private set

    override suspend fun listen(timeoutMs: Long): Transcript? {
        lastFailure = SttFailure.NONE
        if (!backend.isAvailable) {
            lastFailure = SttFailure.UNAVAILABLE
            log("stt", "unavailable", emptyMap())
            return null
        }
        val outcome = CompletableDeferred<Outcome>()
        try {
            backend.start(
                language,
                object : RecognizerCallback {
                    override fun onPartial(text: String) {
                        if (!outcome.isCompleted && text.isNotBlank()) partialFlow.tryEmit(text)
                    }

                    override fun onFinal(hypotheses: List<String>, confidences: List<Float>) {
                        outcome.complete(Outcome.Heard(hypotheses, confidences))
                    }

                    override fun onError(code: Int) {
                        outcome.complete(Outcome.Error(code))
                    }
                }
            )
            val result = withTimeoutOrNull(timeoutMs) { outcome.await() }
            return finish(result)
        } finally {
            backend.release()
        }
    }

    private fun finish(result: Outcome?): Transcript? = when (result) {
        null -> {
            lastFailure = SttFailure.SILENCE
            log("stt", "timeout", emptyMap())
            null
        }
        is Outcome.Error -> {
            lastFailure = RecognizerErrors.toFailure(result.code)
            log("stt", "error", mapOf("code" to result.code, "failure" to lastFailure))
            null
        }
        is Outcome.Heard -> {
            val text = result.hypotheses.firstOrNull()?.trim().orEmpty()
            if (text.isEmpty()) {
                lastFailure = SttFailure.SILENCE
                log("stt", "empty_result", emptyMap())
                null
            } else {
                val confidence = result.confidences.firstOrNull()?.toDouble()?.coerceIn(0.0, 1.0) ?: 0.0
                log("stt", "final", mapOf("chars" to text.length, "confidence" to confidence))
                Transcript(text = text, confidence = confidence, language = language.substringBefore('-'))
            }
        }
    }

    private sealed interface Outcome {
        data class Heard(val hypotheses: List<String>, val confidences: List<Float>) : Outcome

        data class Error(val code: Int) : Outcome
    }

    private companion object {
        const val BUFFERED_PARTIALS = 16
    }
}
