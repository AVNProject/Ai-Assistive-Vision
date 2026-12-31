package avn.app.navigation

import avn.app.core.AppPriorityEngine
import avn.app.core.logging.JsonLinesLogger
import avn.app.data.api.ApiClient
import avn.app.data.api.ApiResult
import avn.app.data.api.Endpoint
import avn.app.data.api.FallbackMessages
import avn.app.sos.Sos
import avn.app.sos.SosTrigger
import avn.app.voice.ActionDispatcher
import avn.app.voice.FakeSpeaker
import avn.app.voice.RuleIntentRouter
import avn.app.voice.StepOwner
import avn.app.voice.StepResult
import avn.app.voice.VoiceLocalCommands
import avn.app.voice.silentVoiceLog
import avn.contracts.ActionPlan
import avn.contracts.ErrorCode
import avn.contracts.NavState
import avn.contracts.PlanStep
import avn.contracts.PlanStepItem
import avn.contracts.Transcript
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * WS20-10 (AVN-126) with typed commands: the real intent rules, dispatcher, navigation and priority engine. Only the
 * backend's answer (the frozen `route.ok.json`), the position and the voice are faked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NavIntentHandlerTest {
    private val logger = JsonLinesLogger(RuntimeEnvironment.getApplication())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val route = Json.parseToJsonElement(
        File(System.getProperty("avn.repoRoot"), "contracts/fixtures/api/route.ok.json").readText()
    ).jsonObject.getValue("data").jsonObject

    private val asked = mutableListOf<Pair<Endpoint, String>>()
    private var answer: ApiResult = ApiResult.Success(route, "req")
    private var position: LocationFix? = LocationFix(30.0444, 31.2357, 5f, 1_000)

    private val speaker = FakeSpeaker(silentVoiceLog)
    private val engine = AppPriorityEngine(speaker, logger, scope = scope)
    private val navigation = BackendNavigation(
        object : ApiClient {
            override suspend fun call(endpoint: Endpoint, body: JsonObject?): ApiResult {
                asked += endpoint to body!!.getValue("destination").jsonPrimitive.content
                return answer
            }
        },
        object : LocationSource {
            override fun locations(): Flow<LocationFix> = MutableSharedFlow()

            override suspend fun lastKnown() = position
        },
        RouteTracker(),
        TurnAnnouncer(engine),
        object : HapticCues {
            override fun pulse() = Unit
        },
        scope,
        logger
    )
    private val logged = mutableListOf<String>()
    private val dispatcher = ActionDispatcher.of(
        engine,
        silentVoiceLog,
        StepOwner.NAVIGATE.steps to
            NavIntentHandler(navigation, engine) { _, event, fields -> logged += "$event $fields" }
    )
    private var sosCancels = 0
    private val sos = object : Sos {
        override fun trigger(source: SosTrigger) = throw AssertionError("navigation must never start SOS")

        override fun cancel() {
            sosCancels++
        }
    }
    private val router =
        RuleIntentRouter(VoiceLocalCommands(navigation, sos, engine) { _, _, fields -> logged += "$fields" })

    @After
    fun tearDown() = scope.cancel()

    /** Types a command and runs its plan, like the Debug screen's text box. Returns everything spoken. */
    private fun type(command: String): List<String> = runBlocking {
        val plan = router.route(Transcript(command, 1.0, "en"))
        plan.clarification?.let { return@runBlocking listOf(it) }
        dispatcher.execute(plan)
        speaker.spokenTexts
    }

    @Test
    fun theDemoSentenceStartsTheRouteAndConfirmsWhereItLeadsBeforeTheFirstStep() {
        val spoken = type("Take me to the nearest pharmacy")
        assertTrue(navigation.state.value.active)
        assertEquals(
            listOf("Walking to Pharmacy (example), about 200 meters.", "Head north on the street"),
            spoken
        )
        assertEquals(listOf(Endpoint.ROUTE to "nearest pharmacy"), asked)
    }

    @Test
    fun everyWayToAskReachesTheSameEndpointWithThePlace() {
        listOf("navigate to Tahrir Square", "directions to Tahrir Square", "how do I get to Tahrir Square?")
            .forEach(::type)
        assertEquals(List(3) { Endpoint.ROUTE to "tahrir square" }, asked)
    }

    @Test
    fun anUnknownPlaceIsNamedInTheFallbackAndNothingStarts() {
        answer = ApiResult.Fallback(FallbackMessages.ROUTE, ErrorCode.PROVIDER_ERROR, "req")
        assertEquals(
            listOf("I couldn't get directions to atlantis. Check the name, or try again in a moment."),
            type("take me to atlantis")
        )
        assertFalse(navigation.state.value.active)
    }

    @Test
    fun aRefusedCallSaysItsOwnReason() {
        answer = ApiResult.Fallback(FallbackMessages.NO_CONSENT, null, null)
        assertEquals(listOf(FallbackMessages.NO_CONSENT), type("take me to the station"))
    }

    @Test
    fun withoutAPositionTheUserHearsThatNothingStartedAndNoCallIsMade() {
        position = null
        assertEquals(listOf(NavIntentHandler.NOT_STARTED), type("take me to the station"))
        assertTrue(asked.isEmpty())
    }

    @Test
    fun noPlaceAsksForOne() {
        assertEquals(listOf(NavIntentHandler.NO_DESTINATION), type("take me to"))
        runBlocking { dispatcher.execute(ActionPlan(listOf(PlanStepItem(PlanStep.NAVIGATE, " ")), false)) }
        assertEquals(listOf(NavIntentHandler.NO_DESTINATION), speaker.spokenTexts)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun aRouteWithoutANameGoesStraightToTheFirstStep() {
        answer = ApiResult.Success(JsonObject(route + ("destination_name" to JsonNull)), "req")
        assertEquals(listOf("Head north on the street"), type("take me to the station"))
    }

    @Test
    fun stopNavigationEndsTheRouteAndSaysSo() {
        type("take me to the station")
        assertEquals("Directions stopped.", type("stop navigation").last())
        assertFalse(navigation.state.value.active)
        assertEquals("There are no directions to stop.", type("stop navigation").last())
    }

    @Test
    fun cancelReachesTheSosCountdownAndNoLocalCommandIsSilent() {
        assertEquals("Okay.", type("cancel").last())
        assertEquals(1, sosCancels)
        assertEquals("Okay.", type("stop").last())
        assertEquals("stop talking is not a cancel", 1, sosCancels)
        assertEquals("I can't do that yet.", type("who is this").last())
        type("enroll Mona")
        assertFalse(logged.toString().contains("mona", ignoreCase = true))
    }

    @Test
    fun aFailedStartAfterATripDoesNotLeaveTheOldRouteRunning() {
        type("take me to the station")
        answer = ApiResult.Fallback(FallbackMessages.ROUTE, ErrorCode.TIMEOUT, "req")
        type("take me to atlantis")
        assertFalse(navigation.state.value.active)
    }

    @Test
    fun aNavigationThatOnlyKnowsYesOrNoStillGetsAnAnswer() = runBlocking {
        val simple = object : Navigation {
            override val state: StateFlow<NavState> = MutableStateFlow(NavState())

            override suspend fun start(destination: String) = false

            override fun cancel() = Unit
        }
        val result = NavIntentHandler(simple, engine).handle(PlanStepItem(PlanStep.NAVIGATE, "x"))
        assertEquals(StepResult.Failed(NavIntentHandler.noRoute("x")), result)
    }

    @Test
    fun theLogNeverNamesThePlace() {
        answer = ApiResult.Success(JsonObject(route + ("destination_name" to JsonPrimitive("Mona's house"))), "req")
        type("take me to Mona's house")
        assertEquals(1, logged.size)
        assertFalse(logged.toString().contains("mona", ignoreCase = true))
    }

    @Test
    fun distancesAreRoundedForTheEar() {
        val expected = mapOf(
            0.0 to "10 meters",
            4.0 to "10 meters",
            347.0 to "350 meters",
            994.0 to "990 meters",
            995.0 to "1 kilometer",
            1_249.0 to "1.2 kilometers",
            2_000.0 to "2 kilometers",
            12_340.0 to "12.3 kilometers"
        )
        assertEquals(expected, expected.mapValues { NavIntentHandler.spokenDistance(it.key) })
    }
}
