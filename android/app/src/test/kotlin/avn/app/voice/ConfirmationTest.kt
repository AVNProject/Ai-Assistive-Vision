package avn.app.voice

import avn.contracts.ActionPlan
import avn.contracts.PlanStep
import avn.contracts.PlanStepItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfirmationTest {
    private val stt = FakeSttEngine(silentVoiceLog)
    private val said = mutableListOf<String>()
    private val logged = mutableListOf<Map<String, Any?>>()
    private val manager = ConfirmationManager(stt, { said += it }, timeoutMs = 100, log = { _, _, f -> logged += f })

    private val executed = mutableListOf<ActionPlan>()
    private val router = ConfirmingActionRouter(
        object : ActionRouter {
            override suspend fun execute(plan: ActionPlan) {
                executed += plan
            }
        },
        manager
    )

    private fun plan(step: PlanStep, arg: String? = null, confirm: Boolean = false) =
        ActionPlan(listOf(PlanStepItem(step, arg)), confirm)

    @Test
    fun yesNoParsing() {
        listOf("yes", "Yes.", "yeah sure", "ok", "go ahead", "aywa", "نعم").forEach {
            assertEquals(it, YesNo.YES, YesNo.parse(it))
        }
        listOf("no", "No!", "cancel", "never mind", "don't", "لا").forEach {
            assertEquals(it, YesNo.NO, YesNo.parse(it))
        }
        listOf("", null, "maybe", "yes no", "what").forEach { assertEquals("$it", YesNo.UNCLEAR, YesNo.parse(it)) }
    }

    @Test
    fun openAppAndRiskyTapNeedConfirmationButSosNever() {
        assertTrue(ConfirmationPolicy.needsConfirmation(plan(PlanStep.LAUNCH_APP, "WhatsApp")))
        assertTrue(ConfirmationPolicy.needsConfirmation(plan(PlanStep.TAP_LABEL, "Send", confirm = true)))
        assertFalse(ConfirmationPolicy.needsConfirmation(plan(PlanStep.SOS, confirm = true)))
        assertFalse(ConfirmationPolicy.needsConfirmation(plan(PlanStep.BACK)))
        assertFalse(ConfirmationPolicy.needsConfirmation(ActionPlan(emptyList(), true)))
    }

    @Test
    fun promptNamesTheAction() {
        assertEquals("Open WhatsApp? Say yes or no.", ConfirmationPolicy.prompt(plan(PlanStep.LAUNCH_APP, "WhatsApp")))
        assertEquals("Tap Send? Say yes or no.", ConfirmationPolicy.prompt(plan(PlanStep.TAP_LABEL, "Send")))
    }

    @Test
    fun yesRunsThePlanOnceWithoutAskingAgain() = runBlocking {
        stt.enqueue(SttScript.Say("yes"))
        router.execute(plan(PlanStep.LAUNCH_APP, "WhatsApp"))
        assertEquals(1, executed.size)
        assertFalse(executed.single().requiresConfirmation)
        assertEquals(listOf("Open WhatsApp? Say yes or no."), said)
    }

    @Test
    fun noCancels() = runBlocking {
        stt.enqueue(SttScript.Say("no"))
        router.execute(plan(PlanStep.LAUNCH_APP, "WhatsApp"))
        assertTrue(executed.isEmpty())
        assertEquals(ConfirmationManager.CANCELLED, said.last())
    }

    @Test
    fun silenceCancels() = runBlocking {
        stt.enqueue(SttScript.Hang)
        router.execute(plan(PlanStep.LAUNCH_APP, "WhatsApp"))
        assertTrue(executed.isEmpty())
        assertEquals(ConfirmationManager.CANCELLED, said.last())
    }

    @Test
    fun unclearAsksOnceMoreThenAccepts() = runBlocking {
        stt.enqueue(SttScript.Say("maybe"), SttScript.Say("yes"))
        router.execute(plan(PlanStep.LAUNCH_APP, "WhatsApp"))
        assertEquals(1, executed.size)
        assertTrue(ConfirmationManager.ASK_YES_NO in said)
    }

    @Test
    fun unclearTwiceCancelsAfterTwoListens() = runBlocking {
        stt.enqueue(SttScript.Say("maybe"), SttScript.Say("hmm"), SttScript.Say("yes"))
        router.execute(plan(PlanStep.LAUNCH_APP, "WhatsApp"))
        assertTrue(executed.isEmpty())
        assertEquals(ConfirmationManager.MAX_LISTENS, stt.listenCount)
    }

    @Test
    fun plansThatNeedNoConfirmationRunAtOnce() = runBlocking {
        router.execute(plan(PlanStep.BACK))
        router.execute(plan(PlanStep.SOS))
        assertEquals(2, executed.size)
        assertTrue(said.isEmpty())
        assertEquals(0, stt.listenCount)
    }

    @Test
    fun logsCarryTheOutcomeNotTheReply() = runBlocking {
        stt.enqueue(SttScript.Say("yes Mona"))
        manager.confirm("Open it? Say yes or no.")
        assertFalse(logged.toString().contains("Mona"))
    }
}
