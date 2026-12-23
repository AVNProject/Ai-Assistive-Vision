package avn.app.voice

import avn.app.navigation.Navigation
import avn.contracts.ActionPlan
import avn.contracts.EventType
import avn.contracts.PlanStep
import avn.contracts.PlanStepItem
import avn.contracts.Source
import avn.contracts.SpeechCandidate
import avn.engine.EngineInput
import kotlinx.coroutines.CancellationException

/** What one step produced. */
sealed interface StepResult {
    /** Done; nothing to say (the module speaks its own results through the engine, e.g. navigation cues). */
    data object Done : StepResult

    /** Done; [text] is spoken. [type] lets the engine rank it (scene answer, screen summary, text result...). */
    data class Say(val text: String, val type: EventType = EventType.SYSTEM_NOTICE) : StepResult

    /** Could not run; [message] is spoken and the rest of the plan is skipped. */
    data class Failed(val message: String) : StepResult

    /** Nothing is connected to do this yet; [message] says so and the rest of the plan is skipped. */
    data class Unavailable(val message: String) : StepResult
}

/** One owner module's side of a plan step. */
fun interface StepHandler {
    suspend fun handle(item: PlanStepItem): StepResult
}

/**
 * WS14-06 (AVN-224): runs a validated [ActionPlan] step by step, each step on exactly one [StepHandler].
 *
 * - Every whitelisted step has one owner (see [StepOwner]); registering two handlers for one step is an error.
 * - Results become [SpeechCandidate]s through [EngineInput]: nothing here speaks directly (rule 2).
 * - A step with no handler, an unavailable or failed step, or a handler that throws speaks one fallback and stops the plan, so the
 *   user never hears half a plan run silently.
 * - Confirmation is not handled here: plans with `requiresConfirmation` are held back before they arrive (WS14-09).
 * - Logs carry step names and outcomes, never args (an arg can be a destination or a contact name).
 */
class ActionDispatcher(
    private val engine: EngineInput,
    handlers: Map<PlanStep, StepHandler>,
    private val log: VoiceLog = silentVoiceLog
) : ActionRouter {
    private val registry: Map<PlanStep, StepHandler> = handlers.toMap()

    val handledSteps: Set<PlanStep> get() = registry.keys

    override suspend fun execute(plan: ActionPlan) {
        for ((index, item) in plan.steps.withIndex()) {
            val handler = registry[item.step]
            if (handler == null) {
                log("dispatcher", "unhandled", mapOf("step" to item.step.name, "index" to index))
                say(UNHANDLED)
                return
            }
            val result = try {
                handler.handle(item)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("dispatcher", "handler_threw", mapOf("step" to item.step.name, "error" to e.javaClass.simpleName))
                StepResult.Failed(STEP_FAILED)
            }
            log("dispatcher", "step", mapOf("step" to item.step.name, "index" to index, "result" to result.label()))
            when (result) {
                StepResult.Done -> Unit
                is StepResult.Say -> say(result.text, result.type)
                is StepResult.Failed -> {
                    say(result.message)
                    return
                }
                is StepResult.Unavailable -> {
                    say(result.message)
                    return
                }
            }
        }
    }

    private fun say(text: String, type: EventType = EventType.SYSTEM_NOTICE) =
        engine.submit(SpeechCandidate(text = text, source = Source.VOICE, type = type, userRequested = true))

    private fun StepResult.label() = when (this) {
        StepResult.Done -> "done"
        is StepResult.Say -> "say"
        is StepResult.Failed -> "failed"
        is StepResult.Unavailable -> "unavailable"
    }

    companion object {
        const val UNHANDLED = "I can't do that yet."
        const val STEP_FAILED = "Sorry, that didn't work."

        /** Builds a dispatcher and checks every step has at most one owner. */
        fun of(engine: EngineInput, log: VoiceLog = silentVoiceLog, vararg owners: Pair<Set<PlanStep>, StepHandler>) =
            ActionDispatcher(engine, registryOf(*owners), log)

        fun registryOf(vararg owners: Pair<Set<PlanStep>, StepHandler>): Map<PlanStep, StepHandler> {
            val map = mutableMapOf<PlanStep, StepHandler>()
            for ((steps, handler) in owners) {
                for (step in steps) require(map.put(step, handler) == null) { "two handlers for $step" }
            }
            return map
        }
    }
}

/**
 * Which module owns which step (architecture.md WS-14 consumers: WS-17, 18, 20, 21, 07, 15). Face enrolment is not a
 * whitelisted step (it is a local command), so it has no owner here.
 */
enum class StepOwner(val steps: Set<PlanStep>) {
    SCREEN(setOf(PlanStep.LAUNCH_APP, PlanStep.WAIT, PlanStep.SCROLL, PlanStep.BACK, PlanStep.TAP_LABEL)),
    READ(setOf(PlanStep.READ_SCREEN, PlanStep.SUMMARIZE)),
    NAVIGATE(setOf(PlanStep.NAVIGATE)),
    SOS(setOf(PlanStep.SOS)),
    DESCRIBE(setOf(PlanStep.DESCRIBE)),
    ASK(setOf(PlanStep.ASK))
}

/**
 * Stub handlers for every owner, so the voice flow runs end to end before the modules exist. Each one records what it
 * got and answers [StepResult.Unavailable]: it did nothing, so it always says so. Real handlers replace them one owner at a time.
 */
class StubHandlers {
    val calls = mutableListOf<Pair<StepOwner, PlanStepItem>>()

    fun handlerFor(owner: StepOwner) = StepHandler { item ->
        synchronized(calls) { calls += owner to item }
        StepResult.Unavailable(
            when (owner) {
                StepOwner.SCREEN -> "Controlling apps is not connected yet."
                StepOwner.READ -> "Screen reading is not connected yet."
                StepOwner.NAVIGATE -> "Navigation is not connected yet."
                // Silence here could leave the user waiting for help that was never requested.
                StepOwner.SOS -> "SOS is not connected yet. No message was sent."
                StepOwner.DESCRIBE -> "Scene description is not connected yet."
                StepOwner.ASK -> "Answering questions is not connected yet."
            }
        )
    }

    fun all(): Array<Pair<Set<PlanStep>, StepHandler>> =
        StepOwner.entries.map { it.steps to handlerFor(it) }.toTypedArray()
}

/** WS-20's handler for `navigate`: starts the route; turn cues are spoken by navigation itself through the engine. */
class NavigationStepHandler(private val navigation: Navigation) : StepHandler {
    override suspend fun handle(item: PlanStepItem): StepResult {
        val destination = item.arg?.takeIf { it.isNotBlank() } ?: return StepResult.Failed(NO_DESTINATION)
        return if (navigation.start(destination)) StepResult.Done else StepResult.Failed(NOT_FOUND)
    }

    companion object {
        const val NO_DESTINATION = "Where do you want to go?"
        const val NOT_FOUND = "I couldn't find a route there."
    }
}
