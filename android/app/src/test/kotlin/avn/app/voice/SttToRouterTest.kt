package avn.app.voice

import avn.contracts.ActionPlan
import avn.contracts.Event
import avn.contracts.PlanStep
import avn.contracts.SpeechCandidate
import avn.contracts.Transcript
import avn.engine.EngineInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WS12-07 (AVN-158): STT output reaches the intent router through VoiceFlow. The same test runs with
 * FakeSttEngine and with AndroidSttEngine on a scripted recognizer: swapping them is one constructor argument,
 * which is what the `stt` DI seam does in the app.
 */
class SttToRouterTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() = scope.cancel()

    private class CountingRouter(private val inner: IntentRouter) : IntentRouter {
        val seen = mutableListOf<Transcript>()

        override suspend fun route(transcript: Transcript): ActionPlan {
            synchronized(seen) { seen += transcript }
            return inner.route(transcript)
        }
    }

    private class Recorder :
        ActionRouter,
        EngineInput {
        val plans = mutableListOf<ActionPlan>()
        val said = mutableListOf<String>()

        override suspend fun execute(plan: ActionPlan) {
            synchronized(plans) { plans += plan }
        }

        override fun submit(event: Event) = Unit

        override fun submit(candidate: SpeechCandidate) {
            synchronized(said) { said += candidate.text }
        }
    }

    /** One recognizer session per reaction; partials first, then the final result. */
    private class Recognizer(vararg sessions: (RecognizerCallback) -> Unit) : RecognizerBackend {
        private val queue = ArrayDeque(sessions.toList())
        override val isAvailable = true

        override fun start(language: String, callback: RecognizerCallback) {
            queue.removeFirstOrNull()?.invoke(callback)
        }

        override fun release() = Unit
    }

    private fun runTurn(stt: SttEngine): Triple<CountingRouter, Recorder, List<String>> {
        val logged = mutableListOf<String>()
        val router = CountingRouter(RuleIntentRouter(FakeLocalCommandHandler()))
        val recorder = Recorder()
        val flow = VoiceFlow(
            FakeWakeWord(silentVoiceLog),
            stt,
            router,
            recorder,
            recorder,
            scope,
            VoiceFlowConfig(listenTimeoutMs = 300, speakingTimeoutMs = 200),
            log = { _, _, fields -> synchronized(logged) { logged += fields.toString() } }
        )
        flow.onWake(WakeEvent(0, 1f))
        runBlocking {
            delay(20)
            withTimeout(3_000) { flow.state.first { it == VoiceState.IDLE } }
        }
        return Triple(router, recorder, logged)
    }

    @Test
    fun realEngineFinalTranscriptReachesTheRouterOnce() {
        val stt = AndroidSttEngine(
            Recognizer({ cb ->
                cb.onPartial("go")
                cb.onPartial("go ba")
                cb.onFinal(listOf("go back"), listOf(0.88f))
            })
        )
        val (router, recorder, _) = runTurn(stt)
        assertEquals(listOf("go back"), router.seen.map { it.text })
        assertTrue(router.seen.single().isFinal)
        assertEquals(listOf(PlanStep.BACK), recorder.plans.single().steps.map { it.step })
    }

    @Test
    fun fakeEngineTakesTheSamePath() {
        val stt = FakeSttEngine(silentVoiceLog).apply { enqueue(SttScript.Say("go back", partials = listOf("go"))) }
        val (router, recorder, _) = runTurn(stt)
        assertEquals(listOf("go back"), router.seen.map { it.text })
        assertEquals(listOf(PlanStep.BACK), recorder.plans.single().steps.map { it.step })
    }

    @Test
    fun emergencyPhraseRoutesToSosThroughTheRealEngine() {
        val stt = AndroidSttEngine(Recognizer({ it.onFinal(listOf("help"), listOf(0.6f)) }))
        val (_, recorder, _) = runTurn(stt)
        assertEquals(listOf(PlanStep.SOS), recorder.plans.single().steps.map { it.step })
    }

    @Test
    fun recognizerErrorIsSpokenAndNothingIsRouted() {
        val stt = AndroidSttEngine(Recognizer({ it.onError(RecognizerErrors.NETWORK) }))
        val (router, recorder, _) = runTurn(stt)
        assertTrue(router.seen.isEmpty())
        assertEquals(listOf(SttMessages.finalMessage(SttFailure.NETWORK)), recorder.said)
    }

    @Test
    fun logsCarryConfidenceNotText() {
        val stt = AndroidSttEngine(Recognizer({ it.onFinal(listOf("open whatsapp"), listOf(0.75f)) }))
        val (_, _, logged) = runTurn(stt)
        assertTrue(logged.any { it.contains("confidence=0.75") })
        assertFalse(logged.any { it.contains("whatsapp") })
    }
}
