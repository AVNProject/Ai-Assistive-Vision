package avn.app.voice

import avn.contracts.ActionPlan
import avn.contracts.Event
import avn.contracts.PlanStep
import avn.contracts.PlanStepItem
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

/** Collects what the flow asks the engine to say. */
private class RecordingEngine : EngineInput {
    val said = mutableListOf<String>()

    override fun submit(event: Event) = Unit

    override fun submit(candidate: SpeechCandidate) {
        synchronized(said) { said += candidate.text }
    }
}

private class ScriptedRouter(var plan: ActionPlan = ActionPlan(emptyList(), false)) : IntentRouter {
    val routed = mutableListOf<Transcript>()
    var throwNext = false

    override suspend fun route(transcript: Transcript): ActionPlan {
        routed += transcript
        if (throwNext) error("router broke")
        return plan
    }
}

private class RecordingActions : ActionRouter {
    val executed = mutableListOf<ActionPlan>()

    override suspend fun execute(plan: ActionPlan) {
        executed += plan
    }
}

class VoiceFlowTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val wake = FakeWakeWord(silentVoiceLog)
    private val stt = FakeSttEngine(silentVoiceLog)
    private val router = ScriptedRouter()
    private val actions = RecordingActions()
    private val engine = RecordingEngine()
    private val reported = mutableListOf<Pair<Boolean, Boolean>>()
    private val states = mutableListOf<VoiceState>()
    private val logged = mutableListOf<Map<String, Any?>>()
    private val events = mutableListOf<String>()
    private val flow = VoiceFlow(
        wake, stt, router, actions, engine, scope,
        VoiceFlowConfig(listenTimeoutMs = 300, speakingTimeoutMs = 300),
        { l, s -> synchronized(reported) { reported += l to s } },
        { _, event, fields ->
            synchronized(logged) {
                logged += fields
                events += event
            }
            if (event == "state") synchronized(states) { states += fields["to"] as VoiceState }
        }
    )

    @After
    fun tearDown() = scope.cancel()

    private fun awaitIdle() = runBlocking {
        delay(20)
        withTimeout(2_000) { flow.state.first { it == VoiceState.IDLE } }
    }

    private fun awaitState(target: VoiceState) = runBlocking {
        withTimeout(2_000) { flow.state.first { it == target } }
    }

    private fun plan(vararg steps: PlanStep, ack: String? = null, confirm: Boolean = false) =
        ActionPlan(steps.map { PlanStepItem(it) }, confirm, ack)

    @Test
    fun wakeListensRoutesOnceActsAndReturnsToIdle() {
        stt.enqueue(SttScript.Say("what's around me"))
        router.plan = plan(PlanStep.DESCRIBE, ack = "Looking.")
        assertTrue(flow.onWake(WakeEvent(0, 1f)))
        awaitIdle()
        assertEquals(1, router.routed.size)
        assertEquals(1, actions.executed.size)
        assertEquals(listOf("Looking."), engine.said)
        assertEquals(
            listOf(VoiceState.LISTENING, VoiceState.ROUTING, VoiceState.ACTING, VoiceState.IDLE),
            states
        )
    }

    @Test
    fun clarificationIsSpokenAndNothingRuns() {
        stt.enqueue(SttScript.Say("blah"))
        router.plan = ActionPlan(emptyList(), false, clarification = "Say it another way.")
        flow.onWake(WakeEvent(0, 1f))
        awaitState(VoiceState.SPEAKING)
        flow.speechFinished()
        awaitIdle()
        assertEquals(listOf("Say it another way."), engine.said)
        assertTrue(actions.executed.isEmpty())
    }

    @Test
    fun wakeWhileBusyIsIgnored() {
        stt.enqueue(SttScript.Hang)
        assertTrue(flow.onWake(WakeEvent(0, 1f)))
        assertFalse(flow.onWake(WakeEvent(1, 1f)))
        awaitIdle()
        assertEquals(SttWithFallback.MAX_ATTEMPTS, stt.listenCount)
    }

    @Test
    fun silenceAsksOnceThenGivesUpAndReturnsToIdle() {
        stt.enqueue(SttScript.Silence, SttScript.Hang)
        flow.onWake(WakeEvent(0, 1f))
        awaitIdle()
        assertEquals(
            listOf(SttMessages.ASK_AGAIN_SILENCE, SttMessages.finalMessage(SttFailure.SILENCE)),
            engine.said
        )
        assertTrue(router.routed.isEmpty())
    }

    @Test
    fun repeatAfterSilenceIsRoutedOnce() {
        stt.enqueue(SttScript.Silence, SttScript.Say("go back"))
        router.plan = plan(PlanStep.BACK)
        flow.onWake(WakeEvent(0, 1f))
        awaitIdle()
        assertEquals(listOf("go back"), router.routed.map { it.text })
        assertEquals(listOf(SttMessages.ASK_AGAIN_SILENCE), engine.said)
    }

    @Test
    fun partialTranscriptNeverReachesTheRouter() {
        val partialOnly = object : SttEngine {
            override suspend fun listen(timeoutMs: Long) = Transcript("open what", 0.5, "en", isFinal = false)
        }
        val strict = VoiceFlow(wake, partialOnly, router, actions, engine, scope, VoiceFlowConfig(300, 300))
        strict.onWake(WakeEvent(0, 1f))
        runBlocking {
            delay(20)
            withTimeout(2_000) { strict.state.first { it == VoiceState.IDLE } }
        }
        assertTrue(router.routed.isEmpty())
    }

    @Test
    fun cancelReturnsToIdleAtOnce() {
        stt.enqueue(SttScript.Hang)
        flow.onWake(WakeEvent(0, 1f))
        flow.cancel()
        assertEquals(VoiceState.IDLE, flow.state.value)
        assertTrue(engine.said.isEmpty())
        assertTrue(flow.onWake(WakeEvent(1, 1f)))
    }

    @Test
    fun criticalDuringListeningAbortsTheListen() {
        stt.enqueue(SttScript.Hang)
        flow.onWake(WakeEvent(0, 1f))
        flow.onCriticalAlert()
        assertEquals(VoiceState.IDLE, flow.state.value)
        runBlocking { delay(50) }
        assertTrue(router.routed.isEmpty())
    }

    @Test
    fun criticalOutsideListeningChangesNothing() {
        stt.enqueue(SttScript.Say("open whatsapp"))
        router.plan = ActionPlan(emptyList(), false, clarification = "Which app?")
        flow.onWake(WakeEvent(0, 1f))
        awaitState(VoiceState.SPEAKING)
        flow.onCriticalAlert()
        assertEquals(VoiceState.SPEAKING, flow.state.value)
    }

    @Test
    fun speakingTimesOutIfNobodyReportsTheEnd() {
        stt.enqueue(SttScript.Say("blah"))
        router.plan = ActionPlan(emptyList(), false, clarification = "Again?")
        flow.onWake(WakeEvent(0, 1f))
        awaitIdle()
        assertTrue("speaking_timeout" in synchronized(logged) { events.toList() })
    }

    @Test
    fun planThatNeedsConfirmationIsNotRun() {
        stt.enqueue(SttScript.Say("tap send"))
        router.plan = plan(PlanStep.TAP_LABEL, confirm = true)
        flow.onWake(WakeEvent(0, 1f))
        awaitIdle()
        assertTrue(actions.executed.isEmpty())
        assertEquals(listOf(VoiceFlow.NEEDS_CONFIRMATION), engine.said)
    }

    @Test
    fun routerFailureIsSpokenNotThrown() {
        stt.enqueue(SttScript.Say("open whatsapp"))
        router.throwNext = true
        flow.onWake(WakeEvent(0, 1f))
        awaitIdle()
        assertEquals(listOf(VoiceFlow.SOMETHING_WENT_WRONG), engine.said)
    }

    @Test
    fun contextReportsListeningAndSpeaking() {
        stt.enqueue(SttScript.Say("blah"))
        router.plan = ActionPlan(emptyList(), false, clarification = "Again?")
        flow.onWake(WakeEvent(0, 1f))
        awaitState(VoiceState.SPEAKING)
        flow.speechFinished()
        awaitIdle()
        assertTrue((true to false) in reported)
        assertTrue((false to true) in reported)
        assertEquals(false to false, reported.last())
    }

    @Test
    fun wakeWordFlowStartsTurns() {
        stt.enqueue(SttScript.Silence)
        flow.start()
        runBlocking { delay(50) }
        assertTrue(wake.isRunning)
        wake.trigger()
        runBlocking { withTimeout(2_000) { while (stt.listenCount == 0) delay(5) } }
        awaitIdle()
        flow.stop()
        assertFalse(wake.isRunning)
    }

    @Test
    fun logsNeverContainTheTranscript() {
        stt.enqueue(SttScript.Say("call my sister Mona"))
        flow.onWake(WakeEvent(0, 1f))
        awaitIdle()
        assertFalse(synchronized(logged) { logged.toString() }.contains("Mona"))
    }

    @Test
    fun configLoadsFromResource() {
        assertEquals(VoiceFlowConfig(8_000, 30_000), VoiceFlowConfig.load())
        assertEquals(VoiceFlowConfig.DEFAULT, VoiceFlowConfig.load("/config/missing.json"))
    }
}
