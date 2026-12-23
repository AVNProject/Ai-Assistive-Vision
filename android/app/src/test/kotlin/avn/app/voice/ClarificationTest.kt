package avn.app.voice

import avn.contracts.ActionPlan
import avn.contracts.PlanStep
import avn.contracts.PlanStepItem
import avn.contracts.Transcript
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Answers by exact text; anything unknown gets the "which app?" question, like an ambiguous /intent reply. */
private class TableRouter(private val table: Map<String, ActionPlan>) : IntentRouter {
    val seen = mutableListOf<String>()

    override suspend fun route(transcript: Transcript): ActionPlan {
        seen += transcript.text
        return table[transcript.text]
            ?: ActionPlan(emptyList(), false, clarification = "Which app do you want to open?")
    }
}

class ClarificationTest {
    private val stt = FakeSttEngine(silentVoiceLog)
    private val said = mutableListOf<String>()
    private val logged = mutableListOf<Map<String, Any?>>()
    private val openWhatsApp = ActionPlan(listOf(PlanStepItem(PlanStep.LAUNCH_APP, "WhatsApp")), false)
    private val goBack = ActionPlan(listOf(PlanStepItem(PlanStep.BACK)), false)
    private val inner = TableRouter(
        mapOf("go back" to goBack, "open it whatsapp" to openWhatsApp, "open whatsapp" to openWhatsApp)
    )
    private val router = ClarifyingIntentRouter(
        inner,
        stt,
        { said += it },
        ClarifyConfig(lowConfidence = 0.5, replyTimeoutMs = 100),
        { _, _, f -> logged += f }
    )

    private fun route(text: String, confidence: Double = 0.9) = runBlocking {
        router.route(Transcript(text, confidence, "en"))
    }

    @Test
    fun clearCommandPassesStraightThrough() {
        assertEquals(goBack, route("go back"))
        assertTrue(said.isEmpty())
        assertEquals(0, stt.listenCount)
    }

    @Test
    fun lowConfidenceIsReadBackAndYesRoutesIt() {
        stt.enqueue(SttScript.Say("yes"))
        assertEquals(goBack, route("go back", confidence = 0.3))
        assertEquals(listOf("Did you say: go back?"), said)
    }

    @Test
    fun lowConfidenceAndNoGivesUpWithoutRouting() {
        stt.enqueue(SttScript.Say("no"))
        val plan = route("go back", confidence = 0.3)
        assertTrue(plan.steps.isEmpty())
        assertEquals(ClarifyingIntentRouter.GIVE_UP, plan.clarification)
        assertTrue(inner.seen.isEmpty())
    }

    @Test
    fun zeroConfidenceMeansUnknownNotLow() {
        assertEquals(goBack, route("go back", confidence = 0.0))
        assertTrue(said.isEmpty())
    }

    @Test
    fun ambiguousCommandAsksOneQuestionAndTheReplyResolvesIt() {
        stt.enqueue(SttScript.Say("whatsapp"))
        val plan = route("open it")
        assertEquals(openWhatsApp, plan)
        assertEquals(listOf("Which app do you want to open?"), said)
        assertEquals(listOf("open it", "whatsapp", "open it whatsapp"), inner.seen)
    }

    @Test
    fun secondFailureGivesUpAfterTwoTurns() {
        stt.enqueue(SttScript.Say("the green one"), SttScript.Say("you know"), SttScript.Say("whatsapp"))
        val plan = route("open it")
        assertEquals(ClarifyingIntentRouter.GIVE_UP, plan.clarification)
        assertEquals(ClarifyingIntentRouter.MAX_TURNS, stt.listenCount)
    }

    @Test
    fun silenceOrNoToTheQuestionGivesUp() {
        stt.enqueue(SttScript.Hang)
        assertEquals(ClarifyingIntentRouter.GIVE_UP, route("open it").clarification)
        stt.clearScript()
        stt.enqueue(SttScript.Say("no"))
        assertEquals(ClarifyingIntentRouter.GIVE_UP, route("open it").clarification)
    }

    @Test
    fun statementClarificationIsNotTurnedIntoAQuestion() {
        val offline = ClarifyingIntentRouter(
            TableRouter(mapOf("x" to ActionPlan(emptyList(), false, clarification = "I can't do that offline."))),
            stt,
            { said += it }
        )
        val plan = runBlocking { offline.route(Transcript("x", 0.9, "en")) }
        assertEquals("I can't do that offline.", plan.clarification)
        assertTrue(said.isEmpty())
    }

    @Test
    fun lowConfidenceThenQuestionStillStopsAtTwoTurns() {
        stt.enqueue(SttScript.Say("yes"), SttScript.Say("the blue one"), SttScript.Say("whatsapp"))
        val plan = route("open it", confidence = 0.3)
        assertEquals(ClarifyingIntentRouter.GIVE_UP, plan.clarification)
        assertEquals(2, stt.listenCount)
    }

    @Test
    fun logsNeverContainWords() {
        stt.enqueue(SttScript.Say("whatsapp"))
        route("open it")
        assertFalse(logged.toString().contains("whatsapp", ignoreCase = true))
    }

    @Test
    fun configLoads() {
        assertEquals(ClarifyConfig(0.5, 6_000), ClarifyConfig.load())
    }
}
