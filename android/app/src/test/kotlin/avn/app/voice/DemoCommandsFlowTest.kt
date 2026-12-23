package avn.app.voice

import avn.app.core.AppPriorityEngine
import avn.app.core.logging.JsonLinesLogger
import avn.contracts.PlanStep
import avn.contracts.SpeechCandidate
import avn.engine.EngineInput
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

/**
 * WS14-10 (AVN-228): the voice lines of demo scenarios 1, 7, 8 and 9 (docs/demo-script.md), from the wake word to
 * the speaker. Real: [VoiceFlow], [RuleIntentRouter], [ActionDispatcher], the priority engine. Fake: wake word,
 * speech recognition, the speaker, and the modules behind each step: screen control and SOS act without speaking,
 * the others are the app's [StubHandlers].
 *
 * Each command appends one line to `build/reports/demo-commands.jsonl`. Its times are laptop times with fakes: they
 * show the flow adds no delay of its own and say nothing about a phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DemoCommandsFlowTest {
    private data class Demo(
        val scenario: Int,
        val phrase: String,
        val steps: List<Pair<PlanStep, String?>> = emptyList(),
        val local: LocalCommand? = null,
        val says: List<String> = emptyList()
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val logger = JsonLinesLogger(RuntimeEnvironment.getApplication())

    /** A fresh app per command, so the engine's cooldowns never carry over between two of them. */
    private inner class Rig {
        val wake = FakeWakeWord(silentVoiceLog)
        val stt = FakeSttEngine(silentVoiceLog)
        val speaker = FakeSpeaker(silentVoiceLog)
        val local = FakeLocalCommandHandler()
        val stubs = StubHandlers()
        private val priority = AppPriorityEngine(speaker, logger, scope = scope)

        /** The fake speaker finishes at once, so the turn's speech is over when submit returns. */
        private val engine = object : EngineInput by priority {
            override fun submit(candidate: SpeechCandidate) {
                priority.submit(candidate)
                flow.speechFinished()
            }
        }
        val flow: VoiceFlow = VoiceFlow(
            wake,
            stt,
            RuleIntentRouter(local, isOnline = { false }),
            ActionDispatcher.of(engine, silentVoiceLog, *modules()),
            engine,
            scope
        )

        private fun modules() = StepOwner.entries.map { owner ->
            val stub = stubs.handlerFor(owner)
            val acts = owner == StepOwner.SCREEN || owner == StepOwner.SOS
            owner.steps to StepHandler { item -> stub.handle(item).let { if (acts) StepResult.Done else it } }
        }.toTypedArray()

        fun hear(phrase: String): Long = runBlocking {
            stt.enqueue(SttScript.Say(phrase))
            val startedAt = System.nanoTime()
            check(flow.onWake(WakeEvent(0L, 1f))) { "wake ignored" }
            withTimeout(5_000) { flow.state.first { it == VoiceState.IDLE } }
            (System.nanoTime() - startedAt) / 1_000_000
        }
    }

    @After
    fun tearDown() = scope.cancel()

    private val demo = listOf(
        Demo(1, "What's around me?", listOf(PlanStep.DESCRIBE to null), says = listOf(SCENE)),
        Demo(
            7,
            "Take me to the nearest pharmacy.",
            listOf(PlanStep.NAVIGATE to "nearest pharmacy"),
            says = listOf("Getting directions to Nearest Pharmacy.", "Navigation is not connected yet.")
        ),
        Demo(7, "Stop navigation.", local = LocalCommand.STOP_NAVIGATION),
        Demo(8, "Open WhatsApp and read my new messages.", OPEN_AND_READ, says = listOf("Opening WhatsApp.", SCREEN)),
        Demo(8, "Read my new messages.", OPEN_AND_READ, says = listOf("Opening WhatsApp.", SCREEN)),
        Demo(8, "Scroll down.", listOf(PlanStep.SCROLL to "down"), says = listOf("Scrolling down.")),
        Demo(8, "Summarize these.", listOf(PlanStep.SUMMARIZE to null), says = listOf("Summarizing.", SCREEN)),
        Demo(8, "Open Facebook.", listOf(PlanStep.LAUNCH_APP to "Facebook"), says = listOf("Opening Facebook.")),
        // The countdown is the SOS module's own speech, so the voice flow stays silent.
        Demo(9, "Help, SOS.", listOf(PlanStep.SOS to null)),
        Demo(9, "Cancel.", local = LocalCommand.CANCEL)
    )

    @Test
    fun tenDemoCommandsRunFromWakeToSpeechOffline() {
        assertEquals(10, demo.size)
        val evidence = File("build/reports/demo-commands.jsonl").apply {
            parentFile?.mkdirs()
            writeText("")
        }
        for (command in demo) {
            val rig = Rig()
            val ms = rig.hear(command.phrase)
            assertEquals(command.phrase, command.steps, rig.stubs.calls.map { it.second.step to it.second.arg })
            assertEquals(command.phrase, listOfNotNull(command.local), rig.local.commands.map { it.first })
            assertEquals(command.phrase, command.says, rig.speaker.spokenTexts)
            rig.speaker.assertNoOverlap()
            val intent = command.local?.name ?: command.steps.joinToString("+") { it.first.name }
            evidence.appendText(
                """{"scenario":${command.scenario},"intent":"$intent","spoken":${command.says.size},"ms":$ms}""" + "\n"
            )
        }
        assertEquals(demo.size, evidence.readLines().size)
    }

    @Test
    fun theWakeWordItselfStartsATurn() = runBlocking {
        val rig = Rig()
        rig.stt.enqueue(SttScript.Say("What's around me?"))
        rig.flow.start()
        withTimeout(5_000) {
            while (rig.speaker.spokenTexts.isEmpty()) {
                rig.wake.trigger()
                kotlinx.coroutines.delay(10)
            }
        }
        rig.speaker.assertSpoke(SCENE)
        rig.flow.stop()
    }

    @Test
    fun commandsOneAfterAnotherEachGetTheirOwnTurn() {
        val rig = Rig()
        listOf("Open WhatsApp and read my new messages.", "Scroll down.", "SOS!").forEach { rig.hear(it) }
        assertEquals(
            listOf(PlanStep.LAUNCH_APP, PlanStep.WAIT, PlanStep.READ_SCREEN, PlanStep.SCROLL, PlanStep.SOS),
            rig.stubs.calls.map { it.second.step }
        )
        rig.speaker.assertNoOverlap()
    }

    /**
     * One line of the demo script matches no rule today. It is pinned here so the gap is visible and this test
     * fails, to be updated, once a rule is added. See tests/e2e/voice-demo-commands.md.
     */
    @Test
    fun aKnownGapIsSpokenAndDoesNothing() {
        val rig = Rig()
        rig.hear("Open Facebook and summarize this post.")
        assertTrue(rig.stubs.calls.isEmpty())
        assertEquals(listOf("I can't do that offline."), rig.speaker.spokenTexts)
    }

    private companion object {
        const val SCENE = "Scene description is not connected yet."
        const val SCREEN = "Screen reading is not connected yet."
        val OPEN_AND_READ =
            listOf(PlanStep.LAUNCH_APP to "WhatsApp", PlanStep.WAIT to null, PlanStep.READ_SCREEN to null)
    }
}
