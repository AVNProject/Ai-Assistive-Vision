package avn.engine

import avn.contracts.SpeechRequest

/**
 * Progress of one utterance, reported by the speaker to the engine (WS13-04).
 * Every request gets [Started] once, then exactly one of [Finished] or [Interrupted].
 */
sealed interface UtteranceEvent {
    val utteranceId: String

    data class Started(override val utteranceId: String) : UtteranceEvent

    data class Finished(override val utteranceId: String) : UtteranceEvent

    /**
     * [resumeFromChar] is where the sentence that was playing starts in the request text, so the engine can
     * re-queue "from the current sentence" (architecture.md section 5) with `text.substring(resumeFromChar)`.
     */
    data class Interrupted(override val utteranceId: String, val resumeFromChar: Int = 0) : UtteranceEvent
}

/** Called by the engine only. */
interface SpeechOutput {
    val isSpeaking: Boolean

    /** Critical requests flush and speak at once; every other level is queued behind what is playing. */
    fun speak(request: SpeechRequest)

    /** Cuts one utterance (or, with null, everything). Same as [interrupt] and [flush]. */
    fun stop(utteranceId: String? = null)

    /** Cuts one utterance; the rest of the queue keeps its order. */
    fun interrupt(utteranceId: String) = stop(utteranceId)

    /** Cuts what is playing and drops the queue. */
    fun flush() = stop(null)

    /**
     * Registers the engine's progress callback (the "onDone" hook). A speaker that finishes everything at once,
     * such as a test fake with nothing to wait for, may ignore it: the engine then treats `isSpeaking == false`
     * as finished.
     */
    fun setUtteranceListener(listener: ((UtteranceEvent) -> Unit)?) {}
}
