package avn.app.voice

import avn.contracts.ActionPlan
import avn.contracts.Transcript
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** Numbers for [ClarifyingIntentRouter], from `config/intent_clarify.json` (PROPOSED). */
data class ClarifyConfig(
    /** Transcripts below this confidence are read back before acting. 0 means "the recognizer gave none". */
    val lowConfidence: Double,
    val replyTimeoutMs: Long
) {
    init {
        require(lowConfidence in 0.0..1.0) { "lowConfidence must be between 0 and 1" }
        require(replyTimeoutMs > 0) { "replyTimeoutMs must be positive" }
    }

    companion object {
        val DEFAULT = ClarifyConfig(lowConfidence = 0.5, replyTimeoutMs = 6_000)

        fun load(resourcePath: String = "/config/intent_clarify.json"): ClarifyConfig {
            val text = ClarifyConfig::class.java.getResourceAsStream(resourcePath)
                ?.bufferedReader()
                ?.use { it.readText() }
                ?: return DEFAULT
            return runCatching { parse(text) }.getOrDefault(DEFAULT)
        }

        fun parse(json: String): ClarifyConfig {
            val root = Json.parseToJsonElement(json).jsonObject
            return ClarifyConfig(
                lowConfidence = root.getValue("lowConfidence").jsonPrimitive.double,
                replyTimeoutMs = root.getValue("replyTimeoutMs").jsonPrimitive.long
            )
        }
    }
}

/** WS14-08: when to ask instead of act. */
object ClarificationPolicy {
    /** A recognizer that gives no confidence reports 0; that is "unknown", not "low". */
    fun isLowConfidence(transcript: Transcript, config: ClarifyConfig): Boolean =
        transcript.confidence > 0.0 && transcript.confidence < config.lowConfidence

    /** The router answered with a question ("Which app do you want to open?") rather than a statement. */
    fun asksAQuestion(plan: ActionPlan): Boolean =
        plan.steps.isEmpty() && plan.clarification?.trim()?.endsWith("?") == true
}

/**
 * WS14-08 (AVN-226): wraps any [IntentRouter] with a short spoken clarification, so the app asks instead of acting
 * wrongly.
 *
 * - Low-confidence transcript: "Did you say: <text>?" Yes routes it; no or silence gives up politely.
 * - The router answers with a question (ambiguous command, e.g. "Which app do you want to open?"): the question is
 *   spoken, the reply is routed on its own, then together with the original command if needed.
 * - At most 2 clarification turns per command; then a polite give-up sentence. Never a loop.
 * - Returns a plan like any router; the give-up sentence comes back as the plan's clarification for VoiceFlow to say.
 * - Logs carry turn counts and outcomes, never words.
 */
class ClarifyingIntentRouter(
    private val inner: IntentRouter,
    private val stt: SttEngine,
    private val say: (String) -> Unit,
    private val config: ClarifyConfig = ClarifyConfig.DEFAULT,
    private val log: VoiceLog = silentVoiceLog
) : IntentRouter {
    override suspend fun route(transcript: Transcript): ActionPlan {
        var turns = 0
        if (ClarificationPolicy.isLowConfidence(transcript, config)) {
            turns++
            say("Did you say: ${transcript.text}?")
            val answer = YesNo.parse(listen()?.text)
            if (answer != YesNo.YES) return giveUp("low_confidence_$answer", turns)
        }
        var plan = inner.route(transcript)
        while (ClarificationPolicy.asksAQuestion(plan) && turns < MAX_TURNS) {
            turns++
            say(plan.clarification!!)
            val reply = listen() ?: return giveUp("no_reply", turns)
            if (YesNo.parse(reply.text) == YesNo.NO) return giveUp("declined", turns)
            plan = inner.route(reply)
            if (ClarificationPolicy.asksAQuestion(plan)) {
                plan = inner.route(reply.copy(text = "${transcript.text} ${reply.text}"))
            }
        }
        if (ClarificationPolicy.asksAQuestion(plan)) return giveUp("still_unclear", turns)
        log("clarify", "resolved", mapOf("turns" to turns, "steps" to plan.steps.size))
        return plan
    }

    private suspend fun listen(): Transcript? = stt.listen(config.replyTimeoutMs)?.takeIf {
        it.isFinal &&
            it.text.isNotBlank()
    }

    private fun giveUp(reason: String, turns: Int): ActionPlan {
        log("clarify", "gave_up", mapOf("reason" to reason, "turns" to turns))
        return ActionPlan(emptyList(), false, null, GIVE_UP)
    }

    companion object {
        /** Board acceptance: never more than 2 turns. */
        const val MAX_TURNS = 2
        const val GIVE_UP = "Sorry, I still didn't get that. Say the wake word and try again."
    }
}
