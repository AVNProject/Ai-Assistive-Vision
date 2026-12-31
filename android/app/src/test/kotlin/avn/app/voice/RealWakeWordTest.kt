package avn.app.voice

import java.io.FileNotFoundException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RealWakeWordTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val room = RoomSource()
    private val models = LoudnessModels()
    private val beeps = AtomicInteger()
    private val logged = CopyOnWriteArrayList<Pair<String, Map<String, Any?>>>()
    private val events = CopyOnWriteArrayList<WakeEvent>()
    private val button = FakeWakeWord(silentVoiceLog)

    @Volatile private var now = 10_000L

    private fun engine(
        config: WakeWordConfig = WakeWordConfig(pollMs = 1, retryMs = 20),
        load: () -> WakeModels = { models },
        earcon: Earcon = Earcon { beeps.incrementAndGet() }
    ): RealWakeWord {
        val capture = AudioCapture(room, scope, chunkSamples = 160)
        val wake = RealWakeWord(
            capture,
            load,
            earcon,
            scope,
            config,
            manual = button.wakes,
            clock = { now },
            log = { _, event, fields -> logged += event to fields }
        )
        scope.launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { wake.wakes.collect(events::add) }
        return wake
    }

    @After
    fun tearDown() = scope.cancel()

    private fun waitFor(what: String, condition: () -> Boolean) = runBlocking {
        runCatching { withTimeout(5_000) { while (!condition()) delay(2) } }
            .onFailure { throw AssertionError("never happened: $what; log=$logged") }
        Unit
    }

    /** Long enough for the engine to have scored [frames] more frames. */
    private fun hear(frames: Int = 12) {
        val target = models.scored.get() + frames
        waitFor("$frames more frames") { models.scored.get() >= target }
    }

    @Test
    fun thePhraseWakesOnceWithABeepAndAConfidence() {
        val wake = engine()
        wake.start()
        hear()
        assertTrue(events.isEmpty())
        room.phrase = true
        waitFor("wake") { events.isNotEmpty() }
        hear()
        assertEquals(listOf(WakeEvent(10_000L, 0.9f)), events)
        assertEquals(1, beeps.get())
        val fields = logged.first { it.first == "wake" }.second
        assertEquals(setOf("score", "inference_ms", "latency_ms"), fields.keys)
    }

    @Test
    fun theSamePhraseCannotWakeAgainInsideTheCooldownButCanAfterIt() {
        val wake = engine()
        wake.start()
        room.phrase = true
        waitFor("first wake") { events.size == 1 }
        now += 1_999
        hear()
        assertEquals(1, events.size)
        now += 1
        waitFor("second wake") { events.size == 2 }
    }

    @Test
    fun sensitivityComesFromTheConfig() {
        val strict = engine(WakeWordConfig(threshold = 0.95f, pollMs = 1))
        strict.start()
        room.phrase = true
        hear(20)
        assertTrue(events.isEmpty())
        strict.stop()
    }

    @Test
    fun patienceNeedsSeveralFramesInARow() {
        val wake = engine(WakeWordConfig(patienceFrames = 1_000_000, pollMs = 1))
        wake.start()
        room.phrase = true
        hear(20)
        assertTrue(events.isEmpty())
    }

    @Test
    fun aPausedEngineHearsNothingAndForgetsWhatWasSaid() {
        val wake = engine()
        wake.start()
        hear()
        wake.pause()
        waitFor("pause") { wake.status.value == WakeStatus.PAUSED }
        assertTrue("the mic stays open for a short pause", room.isOpen)
        room.phrase = true
        runBlocking { delay(100) }
        room.phrase = false
        runBlocking { delay(20) }
        wake.resume()
        hear()
        assertTrue(events.isEmpty())
        room.phrase = true
        waitFor("wake after resume") { events.size == 1 }
    }

    @Test
    fun pausingForSpeechRecognitionFreesTheMicAndResumeTakesItBack() {
        val wake = engine()
        wake.start()
        hear()
        wake.pause(releaseMic = true)
        assertFalse(room.isOpen)
        runBlocking { delay(60) }
        assertFalse("nothing may reopen it during the pause", room.isOpen)
        wake.resume()
        hear()
        assertTrue(room.isOpen)
        assertEquals(2, room.opens.get())
    }

    @Test
    fun stopReleasesTheMicAndStartWorksAgain() {
        val wake = engine()
        wake.start()
        wake.start()
        hear()
        assertEquals(1, room.opens.get())
        wake.stop()
        assertFalse(room.isOpen)
        assertEquals(WakeStatus.STOPPED, wake.status.value)
        wake.start()
        hear()
        assertEquals(WakeStatus.LISTENING, wake.status.value)
    }

    @Test
    fun missingModelsAreAStatusNotACrashAndTheMicStaysClosed() = runBlocking {
        val wake = engine(load = { throw FileNotFoundException("wakeword_phrase.onnx") })
        wake.start()
        withTimeout(5_000) { wake.status.first { it == WakeStatus.MODELS_MISSING } }
        assertEquals(0, room.opens.get())
    }

    @Test
    fun aPhoneWithoutTheNativeLibraryIsAStatusNotACrash() = runBlocking {
        val wake = engine(load = { throw UnsatisfiedLinkError("onnxruntime4j_jni") })
        wake.start()
        withTimeout(5_000) { wake.status.first { it == WakeStatus.MODELS_MISSING } }
        assertEquals(0, room.opens.get())
    }

    @Test
    fun aBusyMicIsRetriedUntilItIsFree() {
        room.busy = true
        val wake = engine()
        wake.start()
        waitFor("busy") { wake.status.value == WakeStatus.MIC_UNAVAILABLE }
        room.busy = false
        hear()
        assertEquals(WakeStatus.LISTENING, wake.status.value)
    }

    @Test
    fun aMicLostWhileListeningComesBack() {
        val wake = engine()
        wake.start()
        hear()
        room.broken = true
        waitFor("reopened") { room.opens.get() == 2 }
        room.phrase = true
        waitFor("wake") { events.isNotEmpty() }
    }

    @Test
    fun anInferenceErrorIsRetried() {
        models.failures = 1
        val wake = engine()
        wake.start()
        waitFor("failure") { logged.any { it.first == "inference_failed" } }
        room.phrase = true
        waitFor("wake") { events.isNotEmpty() }
    }

    @Test
    fun aBrokenEarconDoesNotStopTheWake() {
        val wake = engine(earcon = { error("no audio track") })
        wake.start()
        room.phrase = true
        waitFor("wake") { events.isNotEmpty() }
    }

    @Test
    fun theDebugButtonStillWakesWithTheRealEngine() {
        engine().start()
        assertTrue(button.trigger())
        waitFor("manual wake") { events.size == 1 }
    }
}
