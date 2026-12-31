package avn.app.voice

import avn.app.core.AppPriorityEngine
import avn.app.core.logging.JsonLinesLogger
import avn.contracts.ActionPlan
import avn.contracts.EventType
import avn.contracts.Source
import avn.contracts.SpeechCandidate
import avn.contracts.Transcript
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * WS11-06 (AVN-84): the real wake word loop, voice flow and priority engine together. Only the edges are fake: the
 * room's sound, the three networks, speech recognition and the voice ([FakeSpeaker]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WakeToFlowTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val room = RoomSource()
    private val models = LoudnessModels()
    private val speaker = FakeSpeaker(silentVoiceLog, autoFinish = false)
    private val engine = AppPriorityEngine(speaker, JsonLinesLogger(RuntimeEnvironment.getApplication()), scope = scope)
    private val button = FakeWakeWord(silentVoiceLog)
    private val wakeWord = RealWakeWord(
        AudioCapture(room, scope, chunkSamples = 160),
        { models },
        {},
        scope,
        WakeWordConfig(cooldownMs = 0, pollMs = 1, retryMs = 20),
        manual = button.wakes
    )
    private val listens = CopyOnWriteArrayList<CompletableDeferred<Transcript?>>()
    private val micOpenAtListen = CopyOnWriteArrayList<Boolean>()
    private val ignored = AtomicInteger()
    private val flow = VoiceFlow(
        wakeWord,
        ListenWhenQuiet(
            object : SttEngine {
                override suspend fun listen(timeoutMs: Long): Transcript? {
                    micOpenAtListen += room.isOpen
                    return CompletableDeferred<Transcript?>().also { listens += it }.await()
                }
            },
            engine.speakingNow
        ),
        object : IntentRouter {
            override suspend fun route(transcript: Transcript) =
                ActionPlan(emptyList(), false, clarification = "You said ${transcript.text}.")
        },
        object : ActionRouter {
            override suspend fun execute(plan: ActionPlan) = Unit
        },
        engine,
        scope,
        VoiceFlowConfig(listenTimeoutMs = 60_000, speakingTimeoutMs = 60_000),
        log = { _, event, _ -> if (event == "wake_ignored") ignored.incrementAndGet() },
        speakingNow = engine.speakingNow
    )

    @After
    fun tearDown() = scope.cancel()

    private fun waitFor(what: String, condition: () -> Boolean) = runBlocking {
        runCatching { withTimeout(5_000) { while (!condition()) delay(2) } }.onFailure {
            throw AssertionError("never happened: $what; flow=${flow.state.value} wake=${wakeWord.status.value}")
        }
        Unit
    }

    private fun awaitState(state: VoiceState) = waitFor("$state") { flow.state.value == state }

    private fun awaitWake(status: WakeStatus) = waitFor("$status") { wakeWord.status.value == status }

    /** Real time in which a wrong reaction would show. */
    private fun settle() = runBlocking { delay(80) }

    private fun saysPhrase() {
        room.phrase = true
        awaitState(VoiceState.LISTENING)
        room.phrase = false
    }

    private fun speaks(text: String, type: EventType = EventType.SYSTEM_NOTICE) = engine.submit(
        SpeechCandidate(text, Source.SYSTEM, type, userRequested = true, timeSensitive = true)
    )

    @Test
    fun thePhraseStartsListeningWithTheMicAlreadyFree() {
        flow.start()
        awaitWake(WakeStatus.LISTENING)
        saysPhrase()
        waitFor("listen") { listens.size == 1 }
        assertEquals(listOf(false), micOpenAtListen)
        settle()
        assertFalse("speech recognition owns the mic now", room.isOpen)
    }

    @Test
    fun aWholeTurnEndsWithTheSpeechAndTheWakeWordHearsAgain() {
        flow.start()
        saysPhrase()
        waitFor("listen") { listens.size == 1 }
        listens[0].complete(Transcript("hello", 0.9, "en"))
        awaitState(VoiceState.SPEAKING)
        speaker.assertSpoke("You said hello.")

        // The answer comes out of the speaker and the phrase is in it.
        room.phrase = true
        settle()
        assertEquals(VoiceState.SPEAKING, flow.state.value)
        assertEquals(WakeStatus.PAUSED, wakeWord.status.value)
        room.phrase = false
        settle()

        speaker.finishCurrent()
        awaitState(VoiceState.IDLE)
        awaitWake(WakeStatus.LISTENING)
        settle()
        assertEquals("our own speech must not start a turn", 1, listens.size)
        saysPhrase()
        waitFor("second listen") { listens.size == 2 }
    }

    @Test
    fun theWakeWordIsPausedWhileAnyoneElseSpeaks() {
        flow.start()
        awaitWake(WakeStatus.LISTENING)
        speaks("Headset disconnected.")
        awaitWake(WakeStatus.PAUSED)
        assertTrue("a short pause keeps the mic", room.isOpen)
        room.phrase = true
        settle()
        assertEquals(VoiceState.IDLE, flow.state.value)
        room.phrase = false
        settle()
        speaker.finishCurrent()
        awaitWake(WakeStatus.LISTENING)
        saysPhrase()
    }

    @Test
    fun aWakeThatArrivesDuringSpeechIsIgnoredEvenIfThePauseWasLate() {
        flow.start()
        awaitWake(WakeStatus.LISTENING)
        speaks("Headset disconnected.")
        assertFalse(flow.onWake(WakeEvent(0, 1f)))
        assertEquals(1, ignored.get())
        speaker.finishCurrent()
        assertTrue(flow.onWake(WakeEvent(0, 1f)))
    }

    @Test
    fun itStaysPausedBetweenQueuedUtterances() {
        flow.start()
        awaitWake(WakeStatus.LISTENING)
        speaks("One.")
        speaks("Two.")
        awaitWake(WakeStatus.PAUSED)
        speaker.finishCurrent()
        settle()
        assertEquals("Two.", engine.speakingNow.value?.text)
        assertEquals(WakeStatus.PAUSED, wakeWord.status.value)
        speaker.finishCurrent()
        awaitWake(WakeStatus.LISTENING)
    }

    @Test
    fun aCriticalEndsTheListenAndIsSpoken() {
        flow.start()
        saysPhrase()
        waitFor("listen") { listens.size == 1 }
        speaks("Sending SOS in 10 seconds.", EventType.SOS_COUNTDOWN)
        awaitState(VoiceState.IDLE)
        assertEquals("Sending SOS in 10 seconds.", engine.speakingNow.value?.text)
        awaitWake(WakeStatus.PAUSED)
        speaker.finishCurrent()
        awaitWake(WakeStatus.LISTENING)
    }

    @Test
    fun aSpeakerThatFinishesAtOnceDoesNotLeaveTheTurnWaiting() {
        speaker.autoFinish = true
        flow.start()
        saysPhrase()
        waitFor("listen") { listens.size == 1 }
        listens[0].complete(null)
        waitFor("second listen") { listens.size == 2 }
        listens[1].complete(null)
        awaitState(VoiceState.IDLE)
        speaker.assertSpoke(SttMessages.finalMessage(SttFailure.SILENCE))
        awaitWake(WakeStatus.LISTENING)
    }

    @Test
    fun theMicOpensForTheRepeatOnlyAfterTheQuestionWasSpoken() {
        flow.start()
        saysPhrase()
        waitFor("listen") { listens.size == 1 }
        listens[0].complete(null)
        waitFor("question") { engine.speakingNow.value?.text == SttMessages.ASK_AGAIN_SILENCE }
        settle()
        assertEquals("it would hear our own question", 1, listens.size)
        speaker.finishCurrent()
        waitFor("second listen") { listens.size == 2 }
        assertEquals(listOf(false, false), micOpenAtListen)
        listens[1].complete(Transcript("hello", 0.9, "en"))
        awaitState(VoiceState.SPEAKING)
        speaker.assertSpoke("You said hello.")
    }

    @Test
    fun endlessSpeechDoesNotKeepTheUserFromBeingHeard() = runBlocking {
        speaks("One.")
        val stt = object : SttEngine {
            override suspend fun listen(timeoutMs: Long) = Transcript("hello", 0.9, "en")

            override val lastFailure = SttFailure.BUSY
        }
        val quiet = ListenWhenQuiet(stt, engine.speakingNow, maxWaitMs = 50)
        assertEquals("hello", withTimeout(2_000) { quiet.listen(1_000) }?.text)
        assertEquals(SttFailure.BUSY, quiet.lastFailure)
    }

    @Test
    fun theDebugButtonGoesThroughTheSameFlow() {
        flow.start()
        awaitWake(WakeStatus.LISTENING)
        assertTrue(button.trigger())
        awaitState(VoiceState.LISTENING)
    }

    @Test
    fun stoppingTheFlowReleasesTheMic() {
        flow.start()
        awaitWake(WakeStatus.LISTENING)
        flow.stop()
        assertEquals(WakeStatus.STOPPED, wakeWord.status.value)
        assertFalse(room.isOpen)
        flow.start()
        saysPhrase()
    }
}
