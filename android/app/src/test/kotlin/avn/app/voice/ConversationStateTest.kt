package avn.app.voice

import avn.contracts.ActionPlan
import avn.contracts.PlanStep
import avn.contracts.PlanStepItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationStateTest {
    private var now = 1_000L
    private val state = ConversationState(clock = { now }, ttlMs = 60_000, maxFollowUps = 2)
    private val resolver = FollowUpResolver(state)
    private val openWhatsApp = ActionPlan(
        listOf(PlanStepItem(PlanStep.LAUNCH_APP, "WhatsApp"), PlanStepItem(PlanStep.READ_SCREEN)),
        false
    )

    @Test
    fun planBecomesTheContext() {
        state.recordPlan(openWhatsApp)
        val c = state.current!!
        assertEquals(PlanStep.READ_SCREEN, c.lastIntent)
        assertEquals("WhatsApp", c.currentApp)
    }

    @Test
    fun contextServesTwoFollowUpsThenExpires() {
        state.recordPlan(openWhatsApp)
        assertTrue(resolver.resolve("scroll down") is FollowUpResolver.Resolution.Plan)
        assertTrue(resolver.resolve("scroll down") is FollowUpResolver.Resolution.Plan)
        assertNull(resolver.resolve("scroll down"))
        assertNull(state.current)
    }

    @Test
    fun contextExpiresAfterTheTimeout() {
        state.recordPlan(openWhatsApp)
        now += 60_001
        assertNull(state.current)
        assertNull(resolver.resolve("scroll down"))
    }

    @Test
    fun readItAgainRepeatsTheLastAnswer() {
        state.recordAnswer("You have two new messages.")
        assertEquals(
            FollowUpResolver.Resolution.Repeat("You have two new messages."),
            resolver.resolve("Read it again.")
        )
    }

    @Test
    fun unresolvedFollowUpKeepsTheRemainingAllowance() {
        state.recordAnswer("You have two new messages.")
        repeat(3) { assertNull(resolver.resolve("scroll down")) }
        assertNull(resolver.resolve("read the screen again"))
        repeat(2) { assertTrue(resolver.resolve("read it again") is FollowUpResolver.Resolution.Repeat) }
        assertNull(resolver.resolve("read it again"))
    }

    @Test
    fun repeatWithNoAnswerKeepsTheRemainingAllowance() {
        state.recordPlan(openWhatsApp)
        repeat(3) { assertNull(resolver.resolve("read it again")) }
        repeat(2) { assertTrue(resolver.resolve("scroll down") is FollowUpResolver.Resolution.Plan) }
        assertNull(resolver.resolve("scroll down"))
    }

    @Test
    fun scrollFollowUpStaysInTheCurrentApp() {
        state.recordPlan(openWhatsApp)
        val plan = (resolver.resolve("scroll up") as FollowUpResolver.Resolution.Plan).plan
        assertEquals(listOf(PlanStep.SCROLL, PlanStep.READ_SCREEN), plan.steps.map { it.step })
        assertEquals("up", plan.steps.first().arg)
    }

    @Test
    fun noContextMeansNotAFollowUp() {
        assertNull(resolver.resolve("scroll down"))
        assertNull(resolver.resolve("read it again"))
    }

    @Test
    fun ordinaryCommandsAreNotFollowUps() {
        state.recordPlan(openWhatsApp)
        assertNull(resolver.resolve("open facebook"))
        assertEquals("WhatsApp", state.current?.currentApp)
    }

    @Test
    fun newCommandResetsTheFollowUpCount() {
        state.recordPlan(openWhatsApp)
        resolver.resolve("scroll down")
        resolver.resolve("scroll down")
        state.recordPlan(ActionPlan(listOf(PlanStepItem(PlanStep.LAUNCH_APP, "Facebook")), false))
        assertTrue(resolver.resolve("scroll down") is FollowUpResolver.Resolution.Plan)
        assertEquals("Facebook", state.current?.currentApp)
    }

    @Test
    fun clearOnRequestForgetsEverything() {
        state.recordPlan(openWhatsApp)
        state.recordAnswer("Private text")
        state.clear()
        assertNull(state.current)
        assertNull(resolver.resolve("read it again"))
    }

    @Test
    fun contextIsAttachedBesideThePlan() {
        state.recordPlan(openWhatsApp)
        val next = ActionPlan(listOf(PlanStepItem(PlanStep.SUMMARIZE)), false)
        val attached = state.attach(next)
        assertEquals(next, attached.plan)
        assertEquals("WhatsApp", attached.context?.currentApp)
        assertEquals("WhatsApp", state.attach(next).context?.currentApp)
    }

    @Test
    fun recentEventsNamesStepAndAppButNeverTheAnswer() {
        state.recordPlan(openWhatsApp)
        state.recordAnswer("Mona says hi")
        state.recordLocationState("navigating")
        val recent = state.current!!.recentEvents()
        assertEquals("last command: read_screen; app: WhatsApp; navigation: navigating", recent)
        assertFalse(recent.contains("Mona"))
        assertTrue(recent.length <= ConversationContext.MAX_RECENT_EVENTS)
    }

    @Test
    fun contextHoldsTextFieldsOnly() {
        val fields = ConversationContext::class.java.declaredFields
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.type }
        val allowed = setOf(String::class.java, java.lang.Long.TYPE, PlanStep::class.java)
        assertTrue(fields.toString(), fields.all { it in allowed })
    }
}
