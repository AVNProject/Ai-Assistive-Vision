package avn.app.voice

import avn.app.navigation.Navigation
import avn.contracts.ActionPlan
import avn.contracts.Event
import avn.contracts.EventType
import avn.contracts.NavState
import avn.contracts.PlanStep
import avn.contracts.PlanStepItem
import avn.contracts.SpeechCandidate
import avn.engine.EngineInput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class SaidRecorder : EngineInput {
    val said = mutableListOf<SpeechCandidate>()

    override fun submit(event: Event) = Unit

    override fun submit(candidate: SpeechCandidate) {
        said += candidate
    }
}

class ActionDispatcherTest {
    private val engine = SaidRecorder()
    private val stubs = StubHandlers()
    private val logged = mutableListOf<Map<String, Any?>>()
    private val dispatcher = ActionDispatcher.of(engine, { _, _, f -> logged += f }, *stubs.all())

    private fun run(vararg steps: Pair<PlanStep, String?>) =
        runBlocking { dispatcher.execute(ActionPlan(steps.map { PlanStepItem(it.first, it.second) }, false)) }

    @Test
    fun everyWhitelistedStepHasExactlyOneHandler() {
        assertEquals(PlanStep.entries.toSet(), dispatcher.handledSteps)
        val owned = StepOwner.entries.flatMap { it.steps }
        assertEquals(owned.size, owned.toSet().size)
    }

    @Test
    fun eachStepReachesItsOwnerOnce() {
        for (step in PlanStep.entries) {
            stubs.calls.clear()
            run(step to "x")
            assertEquals(step.name, 1, stubs.calls.size)
            assertTrue(step.name, step in stubs.calls.single().first.steps)
        }
    }

    @Test
    fun resultsAreSpokenThroughTheEngineWithTheirType() {
        val describing = ActionDispatcher(
            engine,
            mapOf(PlanStep.DESCRIBE to StepHandler { StepResult.Say("A door.", EventType.SCENE_ANSWER) })
        )
        runBlocking { describing.execute(ActionPlan(listOf(PlanStepItem(PlanStep.DESCRIBE)), false)) }
        val spoken = engine.said.single()
        assertEquals(EventType.SCENE_ANSWER, spoken.type)
        assertTrue(spoken.userRequested)
    }

    @Test
    fun multiStepPlanRunsInOrder() {
        val ran = mutableListOf<PlanStep>()
        val working = StepHandler {
            ran += it.step
            StepResult.Done
        }
        val steps = listOf(PlanStep.LAUNCH_APP, PlanStep.WAIT, PlanStep.READ_SCREEN)
        runBlocking {
            ActionDispatcher(engine, steps.associateWith { working })
                .execute(ActionPlan(steps.map { PlanStepItem(it) }, false))
        }
        assertEquals(steps, ran)
    }

    @Test
    fun everyStubSaysItIsUnavailable() {
        for (step in PlanStep.entries) {
            engine.said.clear()
            logged.clear()
            run(step to "x")
            assertEquals(step.name, 1, engine.said.size)
            assertTrue(step.name, engine.said.single().text.contains("not connected yet"))
            assertEquals(step.name, "unavailable", logged.single()["result"])
        }
    }

    @Test
    fun sosStubSaysThatNoHelpWasRequested() {
        run(PlanStep.SOS to null)
        val spoken = engine.said.single()
        assertEquals("SOS is not connected yet. No message was sent.", spoken.text)
        assertTrue(spoken.userRequested)
    }

    @Test
    fun unavailableStepStopsThePlan() {
        run(PlanStep.LAUNCH_APP to "WhatsApp", PlanStep.WAIT to null, PlanStep.READ_SCREEN to null)
        assertEquals(listOf(PlanStep.LAUNCH_APP), stubs.calls.map { it.second.step })
        assertEquals(listOf("Controlling apps is not connected yet."), engine.said.map { it.text })
    }

    @Test
    fun unhandledStepSpeaksAFallbackAndStops() {
        val partial = ActionDispatcher.of(
            engine,
            silentVoiceLog,
            StepOwner.SCREEN.steps to stubs.handlerFor(StepOwner.SCREEN)
        )
        runBlocking {
            partial.execute(
                ActionPlan(listOf(PlanStepItem(PlanStep.DESCRIBE), PlanStepItem(PlanStep.BACK)), false)
            )
        }
        assertEquals(listOf(ActionDispatcher.UNHANDLED), engine.said.map { it.text })
        assertTrue(stubs.calls.isEmpty())
    }

    @Test
    fun failedStepSpeaksItsMessageAndSkipsTheRest() {
        val failing = ActionDispatcher(
            engine,
            mapOf(
                PlanStep.LAUNCH_APP to StepHandler { StepResult.Failed("I can't find that app.") },
                PlanStep.READ_SCREEN to StepHandler { error("must not run") }
            )
        )
        runBlocking {
            failing.execute(
                ActionPlan(listOf(PlanStepItem(PlanStep.LAUNCH_APP, "Nope"), PlanStepItem(PlanStep.READ_SCREEN)), false)
            )
        }
        assertEquals(listOf("I can't find that app."), engine.said.map { it.text })
    }

    @Test
    fun throwingHandlerIsSpokenNotCrashed() {
        val broken = ActionDispatcher(engine, mapOf(PlanStep.BACK to StepHandler { error("boom") }))
        runBlocking { broken.execute(ActionPlan(listOf(PlanStepItem(PlanStep.BACK)), false)) }
        assertEquals(listOf(ActionDispatcher.STEP_FAILED), engine.said.map { it.text })
    }

    @Test
    fun twoHandlersForOneStepIsRejected() {
        val result = runCatching {
            ActionDispatcher.registryOf(
                setOf(PlanStep.BACK) to StepHandler { StepResult.Done },
                setOf(PlanStep.BACK) to StepHandler { StepResult.Done }
            )
        }
        assertTrue(result.isFailure)
    }

    @Test
    fun emptyPlanDoesNothing() {
        runBlocking { dispatcher.execute(ActionPlan(emptyList(), false)) }
        assertTrue(engine.said.isEmpty())
    }

    @Test
    fun logsNeverContainArgs() {
        run(PlanStep.NAVIGATE to "Mona's house")
        assertFalse(logged.toString().contains("Mona"))
    }

    private class ScriptedNavigation(private val ok: Boolean) : Navigation {
        val started = mutableListOf<String>()
        override val state: StateFlow<NavState> = MutableStateFlow(NavState())

        override suspend fun start(destination: String): Boolean {
            started += destination
            return ok
        }

        override fun cancel() = Unit
    }

    @Test
    fun navigateStartsTheRouteOrSpeaksWhyNot() {
        val nav = ScriptedNavigation(ok = true)
        runBlocking {
            assertEquals(
                StepResult.Done,
                NavigationStepHandler(nav).handle(PlanStepItem(PlanStep.NAVIGATE, "pharmacy"))
            )
        }
        assertEquals(listOf("pharmacy"), nav.started)
        val missing = runBlocking { NavigationStepHandler(nav).handle(PlanStepItem(PlanStep.NAVIGATE, " ")) }
        assertEquals(StepResult.Failed(NavigationStepHandler.NO_DESTINATION), missing)
        val notFound =
            runBlocking {
                NavigationStepHandler(ScriptedNavigation(ok = false)).handle(PlanStepItem(PlanStep.NAVIGATE, "x"))
            }
        assertEquals(StepResult.Failed(NavigationStepHandler.NOT_FOUND), notFound)
    }
}
