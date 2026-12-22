package avn.app.core

import android.content.Context
import avn.app.core.logging.JsonLinesLogger
import avn.app.voice.FakeSpeaker
import avn.contracts.DistanceBand
import avn.contracts.Event
import avn.contracts.EventType
import avn.contracts.Level
import avn.contracts.Side
import avn.contracts.Source
import avn.contracts.SpeechCandidate
import avn.engine.Clock
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * WS13-07: the engine drives a speaker that takes time to talk (FakeSpeaker with autoFinish off stands in
 * for AndroidTtsEngine, both report the same UtteranceEvents). The engine must wait for Finished, let
 * Critical cut in, and never overlap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EngineToTtsTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val log = JsonLinesLogger(context)
    private val speaker = FakeSpeaker(log).apply { autoFinish = false }
    private val clock = object : Clock {
        var now = 1_000L
        override fun nowMillis() = now
    }
    private val engine = AppPriorityEngine(speaker, log, clock)

    private fun car(id: String, side: Side) = Event(
        id = id,
        timestamp = clock.now,
        source = Source.CAMERA,
        type = EventType.VEHICLE_APPROACHING,
        label = "car",
        side = side,
        distanceBand = DistanceBand.NEAR,
        confidence = 0.9,
        risk = 0
    )

    private fun answer(text: String, id: String) = SpeechCandidate(
        text = text,
        source = Source.VOICE,
        type = EventType.SCENE_ANSWER,
        userRequested = true,
        eventId = id
    )

    @Test
    fun engineWaitsForFinishedBeforeTheNextUtterance() {
        engine.submit(answer("There is a table in front of you.", "ans_1"))
        engine.submit(answer("The door is to your left.", "ans_2"))
        assertEquals(1, speaker.requests.size)

        speaker.finishCurrent()

        assertEquals(2, speaker.requests.size)
        speaker.assertSpokeInOrder("There is a table in front of you.", "The door is to your left.")
        speaker.assertNoOverlap()
    }

    @Test
    fun criticalInterruptsAnAnswerWithoutOverlap() {
        engine.submit(answer("There is a table in front of you.", "ans_1"))
        val answerId = speaker.currentUtteranceId!!

        clock.now += 50
        engine.submit(car("evt_car", Side.LEFT))

        speaker.assertInterrupted(answerId)
        assertEquals(Level.CRITICAL, speaker.requests.last().request.level)
        speaker.assertNoOverlap()
    }

    @Test
    fun nothingIsLeftSpeakingAfterEveryUtteranceFinishes() {
        engine.submit(answer("One.", "ans_1"))
        engine.submit(answer("Two.", "ans_2"))
        repeat(4) { speaker.finishCurrent() }
        assertNull(speaker.currentUtteranceId)
        assertTrue(speaker.requests.size >= 2)
    }

    /** "Check no other class calls TextToSpeech" (WS13-07 step 3), enforced on every build. */
    @Test
    fun onlyPlatformTtsBackendTouchesTextToSpeech() {
        val root = File(System.getProperty("avn.repoRoot") ?: "..", "android/app/src/main")
        val users = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file -> file.readLines().any { it.startsWith("import android.speech.tts") } }
            .map { it.name }
            .toList()
        assertEquals(listOf("PlatformTtsBackend.kt"), users)
    }
}
