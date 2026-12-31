package avn.app.navigation

import avn.app.voice.StepHandler
import avn.app.voice.StepResult
import avn.app.voice.VoiceLog
import avn.app.voice.silentVoiceLog
import avn.contracts.EventType
import avn.contracts.PlanStepItem
import avn.contracts.RouteResponse
import avn.contracts.Source
import avn.contracts.SpeechCandidate
import avn.engine.EngineInput
import kotlin.math.roundToInt

/**
 * WS20-10 (AVN-126): "take me to the nearest pharmacy" starts walking directions.
 *
 * The destination is confirmed by voice twice: the voice flow repeats what it heard ("Getting directions to ..."),
 * and when the route is loaded this says where it really leads ("Walking to El Ezaby Pharmacy, about 200 meters."),
 * before the first step. The second one matters for "nearest", where the user has not named a place.
 *
 * When nothing starts, the user always hears one sentence that fits the reason. Turns and arrival are spoken by
 * [Navigation]. Logs carry the outcome, never the place.
 */
class NavIntentHandler(
    private val navigation: Navigation,
    private val engine: EngineInput,
    private val log: VoiceLog = silentVoiceLog
) : StepHandler {
    override suspend fun handle(item: PlanStepItem): StepResult {
        val destination = item.arg?.trim()?.takeIf { it.isNotEmpty() } ?: return StepResult.Failed(NO_DESTINATION)
        val outcome = navigation.startWithReason(destination, ::confirm)
        log("navigation", "voice_start", mapOf("outcome" to outcome.javaClass.simpleName))
        return when (outcome) {
            NavStart.Started -> StepResult.Done
            NavStart.NoPosition -> StepResult.Failed(NOT_STARTED)
            NavStart.NoRoute -> StepResult.Failed(noRoute(destination))
            is NavStart.Refused -> StepResult.Failed(outcome.message)
        }
    }

    private fun confirm(route: RouteResponse) {
        val name = route.destinationName?.trim()?.takeIf { it.isNotEmpty() } ?: return
        engine.submit(
            SpeechCandidate(
                text = "Walking to $name, about ${spokenDistance(route.distanceM)}.",
                source = Source.NAVIGATION,
                type = EventType.SYSTEM_NOTICE,
                userRequested = true
            )
        )
    }

    companion object {
        const val NO_DESTINATION = "Where do you want to go?"

        /** Follows the location source's own reason, for example "No GPS. ...". */
        const val NOT_STARTED = "Directions did not start."

        fun noRoute(destination: String) =
            "I couldn't get directions to $destination. Check the name, or try again in a moment."

        /** Route distances may be spoken in meters (hazards never are). */
        internal fun spokenDistance(meters: Double): String = if (meters < KM) {
            "${(meters / TEN).roundToInt().coerceAtLeast(1) * TEN.toInt()} meters"
        } else {
            val tenths = (meters / HUNDRED).roundToInt()
            val text = if (tenths % 10 == 0) "${tenths / 10}" else "${tenths / 10}.${tenths % 10}"
            if (text == "1") "1 kilometer" else "$text kilometers"
        }

        private const val TEN = 10.0
        private const val HUNDRED = 100.0
        private const val KM = 995.0
    }
}
