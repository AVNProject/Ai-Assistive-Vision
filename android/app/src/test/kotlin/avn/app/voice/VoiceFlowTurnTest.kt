package avn.app.voice

import avn.app.core.AppPriorityEngine
import avn.app.core.logging.JsonLinesLogger
import avn.contracts.ActionPlan
import avn.contracts.PlanStep
import avn.contracts.PlanStepItem
import avn.contracts.Transcript
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** An operation that ignores cancellation, like a blocking call: it ends only when the test says so. */
private class LateCalls<T> {
    private val waiting = CopyOnWriteArrayList<Continuation<T>>()

    suspend fun await(): T = suspendCoroutine { waiting += it }

    fun awaitStarted(count: Int) = runBlocking { withTimeout(2_000) { while (waiting.size < count) delay(2) } }

    fun finish(index: Int, value: T) = waiting[index].resume(value)

    fun fail(index: Int) = waiting[index].resumeWithException(IllegalStateException("late failure"))
}

/**
 * WS14-04: a cancelled turn whose operation completes late must not touch the turn that replaced it. Speech goes
 * through the real priority engine into [FakeSpeaker].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceFlowTurnTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val speaker = FakeSpeaker(silentVoiceLog, autoFinish = false)
    private val engine = AppPriorityEngine(speaker, JsonLinesLogger(RuntimeEnvironment.getApplication()), scope = scope)
    private val listens = LateCalls<Transcript?>()
    private val routes = LateCalls<ActionPlan>()
    private val routed = CopyOnWriteArrayList<String>()
    private val executed = CopyOnWriteArrayList<ActionPlan>()
    private val flow = VoiceFlow(
        FakeWakeWord(silentVoiceLog),
        object : SttEngine {
            override suspend fun listen(timeoutMs: Long) = listens.await()
        },
        object : IntentRouter {
            override suspend fun route(transcript: Transcript): ActionPlan {
                routed += transcript.text
                return routes.await()
            }
        },
        object : ActionRouter {
            override suspend fun execute(plan: ActionPlan) {
                executed += plan
            }
        },
        engine,
        scope,
        VoiceFlowConfig(listenTimeoutMs = 2_000, speakingTimeoutMs = 2_000)
    )

    @After
    fun tearDown() = scope.cancel()

    private fun heard(text: String) = Transcript(text, 0.9, "en")

    private fun answer(text: String) = ActionPlan(emptyList(), false, clarification = text)

    private fun awaitState(target: VoiceState) =
        runBlocking { withTimeout(2_000) { flow.state.first { it == target } } }

    /** Long enough for a late result to do damage if nothing guards it. */
    private fun settle() = runBlocking { delay(100) }

    private fun wake() = assertTrue(flow.onWake(WakeEvent(0, 1f)))

    private fun cancelAndWakeAgainWhileListening() {
        wake()
        listens.awaitStarted(1)
        flow.cancel()
        wake()
        listens.awaitStarted(2)
    }

    private fun finishSpeaking() {
        val id = speaker.currentUtteranceId!!
        speaker.finishCurrent()
        engine.onUtteranceFinished(id)
        flow.speechFinished()
    }

    @Test
    fun lateTranscriptOfACancelledTurnDoesNotMoveTheNewTurn() {
        cancelAndWakeAgainWhileListening()
        listens.finish(0, heard("old command"))
        settle()
        assertEquals(VoiceState.LISTENING, flow.state.value)
        assertTrue(routed.isEmpty())

        listens.finish(1, heard("new command"))
        routes.awaitStarted(1)
        assertEquals(listOf("new command"), routed.toList())
        assertEquals(VoiceState.ROUTING, flow.state.value)
    }

    @Test
    fun lateSilenceOrFailureOfACancelledTurnSaysNothingAndKeepsTheNewTurn() {
        cancelAndWakeAgainWhileListening()
        listens.finish(0, null)
        settle()
        assertEquals(VoiceState.LISTENING, flow.state.value)

        flow.cancel()
        wake()
        listens.awaitStarted(3)
        listens.fail(1)
        settle()
        assertEquals(VoiceState.LISTENING, flow.state.value)
        speaker.assertNothingSpoken()
    }

    @Test
    fun latePlanOfACancelledTurnIsNeitherRunNorCleanedUpOverTheNewTurn() {
        wake()
        listens.awaitStarted(1)
        listens.finish(0, heard("open whatsapp"))
        routes.awaitStarted(1)
        flow.cancel()
        wake()
        listens.awaitStarted(2)
        routes.finish(0, ActionPlan(listOf(PlanStepItem(PlanStep.BACK)), false, "Going back."))
        settle()
        assertEquals(VoiceState.LISTENING, flow.state.value)
        assertTrue(executed.isEmpty())
        speaker.assertNothingSpoken()
    }

    @Test
    fun theAnswerReachesTheSpeakerAndTheTurnEndsWhenItFinishes() {
        wake()
        listens.awaitStarted(1)
        listens.finish(0, heard("open it"))
        routes.awaitStarted(1)
        routes.finish(0, answer("Which app?"))
        awaitState(VoiceState.SPEAKING)
        runBlocking { withTimeout(2_000) { while (!speaker.isSpeaking) delay(2) } }
        assertEquals(VoiceState.SPEAKING, flow.state.value)
        finishSpeaking()
        awaitState(VoiceState.IDLE)
        assertEquals(listOf("Which app?"), speaker.spokenTexts)
        speaker.assertNoOverlap()
    }
}
