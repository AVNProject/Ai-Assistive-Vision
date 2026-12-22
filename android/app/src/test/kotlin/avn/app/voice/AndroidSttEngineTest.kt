package avn.app.voice

import avn.contracts.Transcript
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stands in for `SpeechRecognizer`: answers each session with the next scripted reaction. */
private class ScriptedRecognizer(override val isAvailable: Boolean = true) : RecognizerBackend {
    val reactions = ArrayDeque<(RecognizerCallback) -> Unit>()
    var starts = 0
    var releases = 0
    var lastLanguage: String? = null

    @Volatile var open = false

    override fun start(language: String, callback: RecognizerCallback) {
        starts++
        open = true
        lastLanguage = language
        reactions.removeFirstOrNull()?.invoke(callback)
    }

    override fun release() {
        releases++
        open = false
    }
}

/** WS-12 demo commands (docs/intents.md), as the recognizer would return them. */
private val DEMO_COMMANDS = listOf(
    "what's around me",
    "read this",
    "open whatsapp",
    "read the screen",
    "scroll down",
    "go back",
    "take me to the nearest pharmacy",
    "help",
    "cancel",
    "repeat"
)

class AndroidSttEngineTest {
    private val backend = ScriptedRecognizer()
    private val logged = mutableListOf<Map<String, Any?>>()
    private val stt = AndroidSttEngine(backend, log = { _, _, f -> logged += f })

    private fun listen(timeoutMs: Long = 500): Transcript? = runBlocking { stt.listen(timeoutMs) }

    @Test
    fun returnsTheBestHypothesisWithConfidenceAsFinal() {
        backend.reactions += { it.onFinal(listOf("open whatsapp", "open what's up"), listOf(0.92f, 0.4f)) }
        val transcript = listen()!!
        assertEquals(Transcript("open whatsapp", 0.92f.toDouble(), "en", isFinal = true), transcript)
        assertEquals(SttFailure.NONE, stt.lastFailure)
        assertEquals("en-US", backend.lastLanguage)
    }

    @Test
    fun everyDemoCommandComesBackAsATranscript() {
        DEMO_COMMANDS.forEach { command -> backend.reactions += { it.onFinal(listOf(command), listOf(0.8f)) } }
        val heard = DEMO_COMMANDS.map { listen()?.text }
        assertEquals(DEMO_COMMANDS, heard)
        assertEquals(DEMO_COMMANDS.size, backend.releases)
    }

    @Test
    fun missingConfidenceIsZeroNotACrash() {
        backend.reactions += { it.onFinal(listOf("go back"), emptyList()) }
        assertEquals(0.0, listen()!!.confidence, 0.0)
    }

    @Test
    fun partialsGoToTheFlowNotToTheCaller() = runBlocking {
        backend.reactions += { cb ->
            cb.onPartial("take me")
            cb.onFinal(listOf("take me home"), listOf(0.7f))
        }
        val firstPartial = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { stt.partials.first() }
        val transcript = stt.listen(500)
        assertEquals("take me home", transcript!!.text)
        assertTrue(transcript.isFinal)
        assertEquals("take me", withTimeout(1_000) { firstPartial.await() })
    }

    @Test
    fun errorReturnsNullWithAMappedFailureAndReleases() {
        backend.reactions += { it.onError(RecognizerErrors.RECOGNIZER_BUSY) }
        assertNull(listen())
        assertEquals(SttFailure.BUSY, stt.lastFailure)
        assertFalse(backend.open)
    }

    @Test
    fun timeoutReturnsNullAsSilenceAndReleases() {
        assertNull(listen(timeoutMs = 50))
        assertEquals(SttFailure.SILENCE, stt.lastFailure)
        assertEquals(1, backend.releases)
    }

    @Test
    fun emptyResultIsSilence() {
        backend.reactions += { it.onFinal(listOf("  "), listOf(0.9f)) }
        assertNull(listen())
        assertEquals(SttFailure.SILENCE, stt.lastFailure)
    }

    @Test
    fun noRecognizerOnThePhoneIsUnavailableWithoutOpeningASession() {
        val none = AndroidSttEngine(ScriptedRecognizer(isAvailable = false))
        assertNull(runBlocking { none.listen(100) })
        assertEquals(SttFailure.UNAVAILABLE, none.lastFailure)
    }

    @Test
    fun cancellingTheCallerReleasesTheRecognizer() = runBlocking {
        val job = async(Dispatchers.Default) { stt.listen(10_000) }
        withTimeout(1_000) { while (!backend.open) delay(5) }
        job.cancel()
        withTimeout(1_000) { while (backend.open) delay(5) }
        assertEquals(1, backend.releases)
    }

    @Test
    fun errorCodesMapToFailures() {
        val expected = mapOf(
            RecognizerErrors.NO_MATCH to SttFailure.NO_MATCH,
            RecognizerErrors.SPEECH_TIMEOUT to SttFailure.SILENCE,
            RecognizerErrors.RECOGNIZER_BUSY to SttFailure.BUSY,
            RecognizerErrors.TOO_MANY_REQUESTS to SttFailure.BUSY,
            RecognizerErrors.INSUFFICIENT_PERMISSIONS to SttFailure.NO_PERMISSION,
            RecognizerErrors.NETWORK to SttFailure.NETWORK,
            RecognizerErrors.NETWORK_TIMEOUT to SttFailure.NETWORK,
            RecognizerErrors.SERVER to SttFailure.NETWORK,
            RecognizerErrors.SERVER_DISCONNECTED to SttFailure.NETWORK,
            RecognizerErrors.AUDIO to SttFailure.AUDIO,
            RecognizerErrors.LANGUAGE_NOT_SUPPORTED to SttFailure.UNAVAILABLE,
            RecognizerErrors.LANGUAGE_UNAVAILABLE to SttFailure.UNAVAILABLE,
            RecognizerErrors.CLIENT to SttFailure.OTHER,
            99 to SttFailure.OTHER
        )
        expected.forEach { (code, failure) -> assertEquals("code $code", failure, RecognizerErrors.toFailure(code)) }
    }

    @Test
    fun logsNeverContainTheWords() {
        backend.reactions += { it.onFinal(listOf("call my sister Mona"), listOf(0.9f)) }
        listen()
        assertFalse(logged.toString().contains("Mona"))
    }
}
