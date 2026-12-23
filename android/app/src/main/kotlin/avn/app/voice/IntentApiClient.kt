package avn.app.voice

import avn.app.data.api.ApiClient
import avn.app.data.api.ApiResult
import avn.app.data.api.Endpoint
import avn.contracts.ActionPlan
import avn.contracts.ActionPlanValidator
import avn.contracts.Transcript
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** `context` of `POST /intent` (docs/api-contract.md section 5). Mode values come from the contract. */
data class IntentContext(
    val mode: String = "idle",
    val navigationActive: Boolean = false,
    val language: String = "en",
    /** Short summary of what was said recently, capped at [MAX_RECENT] characters by the contract. */
    val recentEvents: String? = null
) {
    fun toJson(): JsonObject = JsonObject(
        buildMap {
            put("mode", JsonPrimitive(mode))
            put("navigation_active", JsonPrimitive(navigationActive))
            put("language", JsonPrimitive(language))
            recentEvents?.takeIf { it.isNotBlank() }?.let { put("recent_events", JsonPrimitive(it.take(MAX_RECENT))) }
        }
    )

    companion object {
        const val MAX_RECENT = 300
        val MODES = setOf("idle", "walking", "navigating", "reading", "screen")
    }
}

/**
 * WS14-07 (AVN-225): the phone side of `POST /intent`, used by [RuleIntentRouter] only when no rule matched.
 *
 * - Offline: no request at all; returns the "can't do that offline" clarification.
 * - One call through [ApiClient] (consent, X-API-Key, single retry, envelope parsing live there), bounded by
 *   [budgetMs] (5 s, board acceptance) end to end: when it runs out the request
 *   is aborted, whether it is the first attempt or the retry.
 * - The returned plan is untrusted LLM output: it goes through [ActionPlanValidator.parse] (step whitelist,
 *   risky-tap confirmation), never through a plain JSON decode.
 * - Any failure (timeout, fallback envelope, garbage) becomes a plan with a spoken clarification, never an exception.
 * - Logs carry request id, step counts and outcome, never the command text.
 */
class IntentApiClient(
    private val api: ApiClient,
    private val isOnline: () -> Boolean = { true },
    private val context: () -> IntentContext = { IntentContext() },
    private val budgetMs: Long = BUDGET_MS,
    private val log: VoiceLog = silentVoiceLog
) : CloudIntent {
    override suspend fun plan(transcript: Transcript): ActionPlan {
        if (!isOnline()) {
            log("intent_api", "offline_skip", emptyMap())
            return clarify(OFFLINE)
        }
        val body = JsonObject(
            mapOf("text" to JsonPrimitive(transcript.text.take(MAX_TEXT)), "context" to context().toJson())
        )
        val result = withTimeoutOrNull(budgetMs) { api.call(Endpoint.INTENT, body) }
        return when (result) {
            null -> {
                log("intent_api", "timeout", mapOf("budget_ms" to budgetMs))
                clarify(TIMEOUT)
            }
            is ApiResult.Fallback -> {
                log("intent_api", "fallback", mapOf("request_id" to result.requestId, "code" to result.code))
                clarify(result.message)
            }
            is ApiResult.Success -> {
                val validated = ActionPlanValidator.parse(result.data.toString())
                log(
                    "intent_api",
                    "plan",
                    mapOf(
                        "request_id" to result.requestId,
                        "steps" to validated.plan.steps.size,
                        "dropped" to validated.droppedSteps.size,
                        "forced_confirmation" to validated.forcedConfirmation
                    )
                )
                validated.plan
            }
        }
    }

    private fun clarify(message: String) = ActionPlan(emptyList(), false, null, message)

    companion object {
        const val BUDGET_MS = 5_000L

        /** Backend cap on `text` (backend/app/schemas/api.py IntentRequest). Trimmed so a long command is never a 400. */
        const val MAX_TEXT = 300
        const val OFFLINE = "I can't do that offline."
        const val TIMEOUT = "That took too long. Please try again."
    }
}
