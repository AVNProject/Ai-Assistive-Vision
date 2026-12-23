package avn.app.voice

import avn.contracts.ActionPlan
import avn.contracts.PlanStep

/** A spoken reply to a yes/no question. */
enum class YesNo {
    YES,
    NO,
    UNCLEAR;

    companion object {
        private val YES_WORDS = setOf(
            "yes", "yeah", "yep", "yup", "sure", "ok", "okay", "confirm", "go ahead", "do it", "please do",
            "aywa", "ah", "نعم", "ايوه", "أيوه", "اه", "تمام"
        )
        private val NO_WORDS = setOf(
            "no", "nope", "nah", "cancel", "stop", "don't", "do not", "never mind", "la", "لا", "لأ", "الغي", "إلغاء"
        )

        /** Whole-reply match after trimming punctuation, so "yes please" is yes but "yes no" is unclear. */
        fun parse(text: String?): YesNo {
            val s = text.orEmpty().lowercase().replace(
                Regex("""[^\p{L}\p{N}' ]"""),
                " "
            ).trim().replace(Regex("\\s+"), " ")
            if (s.isEmpty()) return UNCLEAR
            val yes = YES_WORDS.any { s == it || s.startsWith("$it ") }
            val no = NO_WORDS.any { s == it || s.startsWith("$it ") || s.endsWith(" $it") }
            return when {
                yes && !no -> YES
                no && !yes -> NO
                else -> UNCLEAR
            }
        }
    }
}

/**
 * WS14-09: which plans need a spoken yes first.
 * - Anything the validator or the rules flagged (`requires_confirmation`, risky tap labels).
 * - Opening an app (board acceptance: opening an app by mistake must not happen silently).
 * - Never SOS: its spoken countdown is its cancel window (architecture.md WS-21), not this prompt.
 */
object ConfirmationPolicy {
    fun needsConfirmation(plan: ActionPlan): Boolean {
        if (plan.steps.isEmpty() || plan.steps.any { it.step == PlanStep.SOS }) return false
        return plan.requiresConfirmation || plan.steps.any { it.step == PlanStep.LAUNCH_APP }
    }

    /** One short question naming the action, never more than the step's own argument. */
    fun prompt(plan: ActionPlan): String {
        val tap = plan.steps.firstOrNull { it.step == PlanStep.TAP_LABEL }?.arg
        val app = plan.steps.firstOrNull { it.step == PlanStep.LAUNCH_APP }?.arg
        val action = when {
            tap != null -> "Tap $tap"
            app != null -> "Open $app"
            else -> "Should I go ahead"
        }
        return "$action? Say yes or no."
    }
}

/**
 * WS14-09 (AVN-227): asks a yes/no question by voice and waits for the answer.
 * - Yes runs; no, silence, a timeout or any listen failure cancels ("Cancelled.").
 * - An unclear reply is asked once more ("Please say yes or no."); unclear again cancels. At most 2 listens.
 * - Speech goes through [say] (the engine). Logs carry the outcome only, never the reply.
 */
class ConfirmationManager(
    private val stt: SttEngine,
    private val say: (String) -> Unit,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val log: VoiceLog = silentVoiceLog
) {
    suspend fun confirm(prompt: String): Boolean {
        say(prompt)
        repeat(MAX_LISTENS) { attempt ->
            val reply = stt.listen(timeoutMs)?.takeIf { it.isFinal }
            when (YesNo.parse(reply?.text)) {
                YesNo.YES -> return done(true, "yes")
                YesNo.NO -> return done(false, "no")
                YesNo.UNCLEAR -> {
                    if (reply == null) return done(false, "silence")
                    if (attempt < MAX_LISTENS - 1) say(ASK_YES_NO)
                }
            }
        }
        return done(false, "unclear")
    }

    private fun done(confirmed: Boolean, outcome: String): Boolean {
        log("confirm", "answer", mapOf("outcome" to outcome))
        if (!confirmed) say(CANCELLED)
        return confirmed
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 6_000L
        const val MAX_LISTENS = 2
        const val ASK_YES_NO = "Please say yes or no."
        const val CANCELLED = "Cancelled."
    }
}

/**
 * Puts the confirmation in front of any [ActionRouter]: plans that [ConfirmationPolicy] flags run only after a yes.
 * The confirmed plan is handed on with `requiresConfirmation = false`, so it is never asked twice.
 */
class ConfirmingActionRouter(private val inner: ActionRouter, private val confirmation: ConfirmationManager) :
    ActionRouter {
    override suspend fun execute(plan: ActionPlan) {
        if (!ConfirmationPolicy.needsConfirmation(plan)) {
            inner.execute(plan)
            return
        }
        if (confirmation.confirm(
                ConfirmationPolicy.prompt(plan)
            )
        ) {
            inner.execute(plan.copy(requiresConfirmation = false))
        }
    }
}
