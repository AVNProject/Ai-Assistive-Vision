package avn.app.voice

import avn.contracts.ActionPlan
import avn.contracts.PlanStep
import avn.contracts.PlanStepItem

/**
 * What the last command left behind, for follow-ups like "read it again" or "scroll down" (WS14-05).
 * Text only, in memory only: never audio, frames, screenshots or images.
 */
data class ConversationContext(
    val lastIntent: PlanStep?,
    /** The last answer spoken to the user, so "read it again" can repeat it. */
    val lastAnswer: String?,
    /** App opened by the last plan (launch_app arg), so "scroll down" stays in it. */
    val currentApp: String?,
    /** Short navigation state, e.g. "navigating" or "arrived". Never coordinates. */
    val locationState: String?,
    val updatedAtMs: Long
) {
    /**
     * `recent_events` for `POST /intent` (contract: at most 300 characters). Names the last step and app only;
     * the last answer can be private (a message read aloud), so it is not sent.
     */
    fun recentEvents(): String = buildList {
        lastIntent?.let { add("last command: ${it.name.lowercase()}") }
        currentApp?.let { add("app: $it") }
        locationState?.let { add("navigation: $it") }
    }.joinToString("; ").take(MAX_RECENT_EVENTS)

    companion object {
        const val MAX_RECENT_EVENTS = 300
    }
}

/** A plan with the context it was made in (ActionPlan itself is frozen contract, so context travels beside it). */
data class ContextualPlan(val plan: ActionPlan, val context: ConversationContext?)

/**
 * WS14-05 (AVN-223): holds the [ConversationContext] for follow-ups.
 *
 * - Expires [ttlMs] after the last update, or after [maxFollowUps] follow-ups have used it (board: 2).
 * - [clear] forgets everything ("forget that", settings, or the app going to the background).
 * - Thread-safe; logs carry booleans and counts only.
 */
class ConversationState(
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxFollowUps: Int = DEFAULT_MAX_FOLLOW_UPS,
    private val log: VoiceLog = silentVoiceLog
) {
    private val lock = Any()
    private var context: ConversationContext? = null
    private var followUpsLeft = 0

    /** The live context, or null when there is none or it expired. Does not use up a follow-up. */
    val current: ConversationContext? get() = synchronized(lock) { liveOrNull() }

    /** A new command ran: it becomes the context, and the follow-up count starts again. */
    fun recordPlan(plan: ActionPlan) = synchronized(lock) {
        if (plan.steps.isEmpty()) return@synchronized
        val previous = liveOrNull()
        val app = plan.steps.lastOrNull { it.step == PlanStep.LAUNCH_APP }?.arg ?: previous?.currentApp
        context = ConversationContext(
            lastIntent = plan.steps.last().step,
            lastAnswer = previous?.lastAnswer,
            currentApp = app,
            locationState = previous?.locationState,
            updatedAtMs = clock()
        )
        followUpsLeft = maxFollowUps
        log("context", "plan", mapOf("has_app" to (app != null)))
    }

    fun recordAnswer(text: String) = synchronized(lock) {
        val base = liveOrNull() ?: empty()
        context = base.copy(lastAnswer = text, updatedAtMs = clock())
        if (followUpsLeft == 0) followUpsLeft = maxFollowUps
    }

    fun recordLocationState(state: String?) = synchronized(lock) {
        val base = liveOrNull() ?: empty()
        context = base.copy(locationState = state, updatedAtMs = clock())
        if (followUpsLeft == 0) followUpsLeft = maxFollowUps
    }

    /**
     * Resolves a follow-up against the live context. One use is counted only when [resolve] returns something, so a
     * follow-up that cannot be answered leaves the allowance alone. Null when unresolved, expired or used up.
     */
    fun <T : Any> useForFollowUp(resolve: (ConversationContext) -> T?): T? = synchronized(lock) {
        val live = liveOrNull() ?: return@synchronized null
        val resolved = resolve(live) ?: return@synchronized null
        followUpsLeft--
        log("context", "follow_up", mapOf("left" to followUpsLeft))
        if (followUpsLeft <= 0) context = null
        resolved
    }

    fun clear() = synchronized(lock) {
        context = null
        followUpsLeft = 0
        log("context", "cleared", emptyMap())
    }

    /** Attaches the live context to [plan] without using up a follow-up. */
    fun attach(plan: ActionPlan) = ContextualPlan(plan, current)

    /** Caller holds [lock]. */
    private fun liveOrNull(): ConversationContext? {
        val c = context ?: return null
        if (clock() - c.updatedAtMs > ttlMs || followUpsLeft <= 0) {
            context = null
            return null
        }
        return c
    }

    private fun empty() = ConversationContext(null, null, null, null, clock())

    companion object {
        const val DEFAULT_TTL_MS = 60_000L
        const val DEFAULT_MAX_FOLLOW_UPS = 2
    }
}

/**
 * Turns follow-up phrases into plans or answers using the context. Returns null when the phrase is not a follow-up
 * or there is no live context, so the normal router handles it.
 */
class FollowUpResolver(private val state: ConversationState) {
    sealed interface Resolution {
        /** Say this again (the last answer). */
        data class Repeat(val text: String) : Resolution

        data class Plan(val plan: ActionPlan) : Resolution
    }

    fun resolve(text: String): Resolution? {
        val s = text.lowercase().trim().trimEnd('.', '!', '?')
        val kind = when (s) {
            in REPEAT -> Kind.REPEAT
            in SCROLL_DOWN -> Kind.SCROLL_DOWN
            in SCROLL_UP -> Kind.SCROLL_UP
            in READ_AGAIN_SCREEN -> Kind.READ_SCREEN
            else -> return null
        }
        return state.useForFollowUp { resolve(kind, it) }
    }

    private fun resolve(kind: Kind, context: ConversationContext): Resolution? = when (kind) {
        Kind.REPEAT -> context.lastAnswer?.let(Resolution::Repeat)
        Kind.SCROLL_DOWN, Kind.SCROLL_UP -> context.currentApp?.let {
            Resolution.Plan(
                ActionPlan(
                    listOf(
                        PlanStepItem(PlanStep.SCROLL, if (kind == Kind.SCROLL_DOWN) "down" else "up"),
                        PlanStepItem(PlanStep.READ_SCREEN)
                    ),
                    false
                )
            )
        }
        Kind.READ_SCREEN -> context.currentApp?.let {
            Resolution.Plan(ActionPlan(listOf(PlanStepItem(PlanStep.READ_SCREEN)), false))
        }
    }

    private enum class Kind { REPEAT, SCROLL_DOWN, SCROLL_UP, READ_SCREEN }

    private companion object {
        val REPEAT = setOf("read it again", "say that again", "say it again", "repeat that", "what did you say")
        val SCROLL_DOWN = setOf("scroll down", "next", "more", "show more")
        val SCROLL_UP = setOf("scroll up", "previous", "go up")
        val READ_AGAIN_SCREEN = setOf("read the screen again", "read it from the top")
    }
}
