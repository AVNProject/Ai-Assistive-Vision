package avn.app.voice

import avn.app.core.AppPriorityEngine
import avn.app.core.logging.JsonLinesLogger
import avn.contracts.Event
import avn.contracts.EventType
import avn.contracts.Level
import avn.contracts.Source
import avn.contracts.SpeechCandidate
import avn.engine.Decision
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Plays one utterance chunk at a time, like the platform engine, until the test says it is done. */
private class PlayingBackend : TtsBackend {
    lateinit var listener: TtsBackendListener
    val heard = mutableListOf<String>()
    private val queue = ArrayDeque<Pair<String, String>>()

    override fun init(listener: TtsBackendListener, onReady: (Boolean) -> Unit) {
        this.listener = listener
        onReady(true)
    }

    override fun speak(text: String, utteranceId: String, flush: Boolean): Boolean {
        if (flush) queue.clear()
        queue.addLast(text to utteranceId)
        if (queue.size == 1) begin()
        return true
    }

    override fun stop() = queue.clear()

    override fun shutdown() = queue.clear()

    val playing: String? get() = queue.firstOrNull()?.first

    fun finishCurrent() {
        val (_, id) = queue.removeFirst()
        // The next one starts before the callback of the last one is delivered, as on a phone.
        if (queue.isNotEmpty()) begin()
        listener.onDone(id)
    }

    fun finishAll() {
        while (queue.isNotEmpty()) finishCurrent()
    }

    private fun begin() {
        val (text, id) = queue.first()
        heard += text
        listener.onStart(id)
    }
}

/**
 * WS13-08 (AVN-218): the failure modes of `tests/voice/TtsDeviceChecklist.md` that need the whole chain: the real
 * priority engine, the real [AndroidTtsEngine] and [HeadsetSpeechPolicy], with only the platform voice replaced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TtsFailureModesTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val backend = PlayingBackend()
    private val speaker = AndroidTtsEngine(backend, { error("the voice works in these tests") })
    private val engine = AppPriorityEngine(speaker, JsonLinesLogger(RuntimeEnvironment.getApplication()), scope = scope)
    private var vibrations = 0
    private val headset = HeadsetSpeechPolicy(engine, { vibrations++ }, clock = { 0 }).apply { onHeadsetChanged(true) }

    @After
    fun tearDown() = scope.cancel()

    private fun answer(text: String) =
        engine.submit(SpeechCandidate(text, Source.VOICE, EventType.SYSTEM_NOTICE, userRequested = true))

    /** SOS speech is the one candidate type the engine ranks Critical. */
    private fun critical(text: String) =
        engine.submit(SpeechCandidate(text, Source.SYSTEM, EventType.SOS_COUNTDOWN, timeSensitive = true))

    @Test
    fun theChecklistEventsHaveTheLevelsItSaysAndAreAllSpoken() {
        val file = File(System.getProperty("avn.repoRoot"), "tests/voice/tts_events.json")
        val events = Json.parseToJsonElement(file.readText()).jsonObject
        val expected = mapOf("warning_1" to Level.WARNING, "warning_2" to Level.WARNING, "critical" to Level.CRITICAL)
        for ((name, level) in expected) {
            engine.submit(Json.decodeFromJsonElement(Event.serializer(), events.getValue(name)))
            backend.finishAll()
            val decision = engine.decisions.value.last()
            assertEquals(name, level, decision.level)
            assertEquals(name, Decision.SPOKEN, decision.decision)
        }
        assertEquals(expected.size, backend.heard.size)
    }

    @Test
    fun aNewRequestIsSpokenAfterACriticalInterrupt() {
        answer("A long answer.")
        assertEquals("A long answer.", backend.playing)
        critical("Sending SOS in 10 seconds.")
        assertEquals("Sending SOS in 10 seconds.", backend.playing)
        assertEquals(Level.CRITICAL, engine.decisions.value.last { it.level != null }.level)
        backend.finishAll()
        assertFalse(speaker.isSpeaking)
        answer("Another answer.")
        assertEquals("Another answer.", backend.playing)
    }

    @Test
    fun disconnectWhileSpeakingKeepsTheSpeechAndQueuesTheNotice() {
        answer("First sentence. Second sentence.")
        headset.onHeadsetChanged(false)
        assertEquals(1, vibrations)
        assertEquals("the sentence is not cut", "First sentence.", backend.playing)
        backend.finishAll()
        assertEquals(
            listOf("First sentence.", "Second sentence.") + SentenceChunker.split(HeadsetSpeechPolicy.DISCONNECTED)
                .map { it.text },
            backend.heard
        )
        assertFalse(speaker.isSpeaking)
    }

    @Test
    fun aCriticalAfterADisconnectIsStillSpoken() {
        headset.onHeadsetChanged(false)
        critical("Sending SOS in 10 seconds.")
        assertTrue("Sending SOS in 10 seconds." in backend.heard)
        assertEquals("Sending SOS in 10 seconds.", backend.playing)
    }
}
