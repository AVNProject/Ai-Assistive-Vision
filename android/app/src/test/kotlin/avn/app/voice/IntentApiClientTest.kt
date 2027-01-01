package avn.app.voice

import avn.app.data.api.ApiClient
import avn.app.data.api.ApiResult
import avn.app.data.api.BackendClient
import avn.app.data.api.BackendConfig
import avn.app.data.api.Endpoint
import avn.app.data.api.FallbackMessages
import avn.contracts.ActionPlan
import avn.contracts.PlanStep
import avn.contracts.Transcript
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** WS14-07: /intent against a local server replaying the contract fixtures, plus untrusted LLM plans. */
class IntentApiClientTest {
    private val repo = File(System.getProperty("avn.repoRoot"))
    private val server = MockWebServer()
    private val logged = mutableListOf<Map<String, Any?>>()

    private fun fixture(name: String) = File(repo, "contracts/fixtures/api/$name").readText()

    private fun reply(name: String) = MockResponse.Builder().code(200).body(fixture(name)).build()

    private fun client(online: Boolean = true, context: IntentContext = IntentContext()) = IntentApiClient(
        api = BackendClient(BackendConfig(server.url("/").toString(), "test-key", 1_000), consent = { true }),
        isOnline = { online },
        context = { context },
        log = { _, _, f -> logged += f }
    )

    private fun said(text: String) = Transcript(text, 0.9, "en")

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.close()

    @Test
    fun okFixtureBecomesAValidatedPlan() = runBlocking {
        server.enqueue(reply("intent.ok.json"))
        val plan = client().plan(said("open whatsapp and read my new messages"))
        assertEquals(listOf(PlanStep.LAUNCH_APP, PlanStep.WAIT, PlanStep.READ_SCREEN), plan.steps.map { it.step })
        assertEquals("Opening WhatsApp.", plan.spokenAck)
    }

    @Test
    fun requestCarriesTextAndContextLikeTheFixture() = runBlocking {
        server.enqueue(reply("intent.ok.json"))
        client(
            context = IntentContext(mode = "idle", language = "en")
        ).plan(said("open whatsapp and read my new messages"))
        val request = server.takeRequest()
        assertEquals("/intent", request.url.encodedPath)
        val sent = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
        val expected = Json.parseToJsonElement(fixture("intent.request.json")).jsonObject
        assertEquals(expected["text"], sent["text"])
        assertEquals(expected["context"]!!.jsonObject["mode"], sent["context"]!!.jsonObject["mode"])
    }

    @Test
    fun clarificationFixtureIsSpokenNotRun() = runBlocking {
        server.enqueue(reply("intent.clarification.json"))
        val plan = client().plan(said("open it"))
        assertTrue(plan.steps.isEmpty())
        assertEquals("Which app do you want to open?", plan.clarification)
    }

    @Test
    fun fallbackEnvelopeGivesItsSpokenMessage() = runBlocking {
        server.enqueue(reply("intent.fallback.json"))
        server.enqueue(reply("intent.fallback.json"))
        val plan = client().plan(said("do the thing"))
        assertTrue(plan.steps.isEmpty())
        assertEquals(FallbackMessages.INTENT, plan.clarification)
    }

    @Test
    fun offlineSkipsTheCall() = runBlocking {
        val plan = client(online = false).plan(said("open whatsapp"))
        assertEquals(IntentApiClient.OFFLINE, plan.clarification)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun slowBackendIsCutAtTheBudgetWithAFallback() = runBlocking {
        val slow = object : ApiClient {
            override suspend fun call(endpoint: Endpoint, body: JsonObject?): ApiResult {
                delay(10_000)
                error("never")
            }
        }
        val started = System.currentTimeMillis()
        val plan = IntentApiClient(slow, budgetMs = 100).plan(said("open whatsapp"))
        assertTrue(System.currentTimeMillis() - started < 2_000)
        assertEquals(IntentApiClient.TIMEOUT, plan.clarification)
        assertEquals(5_000L, IntentApiClient.BUDGET_MS)
    }

    /** The real client's own timeout is 5 s here, so only the budget can end these calls early. */
    private fun planWithRealClient(budgetMs: Long): Pair<ActionPlan, Long> = runBlocking {
        val real = BackendClient(BackendConfig(server.url("/").toString(), "test-key"), consent = { true })
        val started = System.nanoTime()
        val plan = IntentApiClient(real, budgetMs = budgetMs).plan(said("open whatsapp"))
        plan to (System.nanoTime() - started) / 1_000_000
    }

    @Test
    fun realClientBlockedOnASlowServerIsCutAtTheBudget() {
        server.enqueue(reply("intent.ok.json").newBuilder().headersDelay(4, TimeUnit.SECONDS).build())
        val (plan, ms) = planWithRealClient(budgetMs = 500)
        assertEquals(IntentApiClient.TIMEOUT, plan.clarification)
        assertTrue("took $ms ms", ms < 2_000)
    }

    @Test
    fun budgetCoversTheRetryAfterADroppedConnection() {
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
        server.enqueue(reply("intent.ok.json").newBuilder().headersDelay(4, TimeUnit.SECONDS).build())
        val (plan, ms) = planWithRealClient(budgetMs = 1_000)
        assertEquals(IntentApiClient.TIMEOUT, plan.clarification)
        assertEquals(2, server.requestCount)
        assertTrue("took $ms ms", ms < 2_500)
    }

    @Test
    fun untrustedPlansAreValidatedNotDecoded() = runBlocking {
        val dir = File(repo, "tests/fixtures/plans/untrusted")
        val files = dir.listFiles { f -> f.extension == "json" }!!.sortedBy { it.name }
        assertTrue(files.isNotEmpty())
        for (file in files) {
            val data = Json.parseToJsonElement(file.readText())
            val api = object : ApiClient {
                override suspend fun call(endpoint: Endpoint, body: JsonObject?) = ApiResult.Success(data, "req_x")
            }
            val plan = IntentApiClient(api).plan(said("anything"))
            val stepsOk = plan.steps.all { it.step in PlanStep.entries }
            assertTrue(file.name, stepsOk)
            if (plan.steps.any { it.step == PlanStep.TAP_LABEL }) assertTrue(file.name, plan.requiresConfirmation)
            if (plan.steps.isEmpty()) assertTrue(file.name, plan.clarification != null)
        }
    }

    @Test
    fun garbageDataNeverThrows() = runBlocking {
        val api = object : ApiClient {
            override suspend fun call(endpoint: Endpoint, body: JsonObject?) =
                ApiResult.Success(Json.parseToJsonElement("[1,2,3]"), "req_g")
        }
        val plan = IntentApiClient(api).plan(said("anything"))
        assertTrue(plan.steps.isEmpty())
        assertTrue(plan.clarification != null)
    }

    @Test
    fun longCommandAndRecentEventsAreTrimmedToTheContractCaps() = runBlocking {
        server.enqueue(reply("intent.ok.json"))
        client(context = IntentContext(recentEvents = "x".repeat(1_000))).plan(said("a".repeat(1_000)))
        val sent = Json.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
        assertEquals(IntentApiClient.MAX_TEXT, sent["text"]!!.jsonPrimitive.content.length)
        assertEquals(
            IntentContext.MAX_RECENT,
            sent["context"]!!.jsonObject["recent_events"]!!.jsonPrimitive.content.length
        )
    }

    @Test
    fun ruleRouterUsesTheClientOnlyWhenNoRuleMatches() = runBlocking {
        server.enqueue(reply("intent.ok.json"))
        val router = RuleIntentRouter(FakeLocalCommandHandler(), cloud = client())
        val local = router.route(said("go back"))
        assertEquals(0, server.requestCount)
        assertEquals(listOf(PlanStep.BACK), local.steps.map { it.step })
        val cloud: ActionPlan = router.route(said("tell me a joke about cats"))
        assertEquals(1, server.requestCount)
        assertFalse(cloud.steps.isEmpty())
    }

    @Test
    fun logsNeverContainTheCommand() = runBlocking {
        server.enqueue(reply("intent.ok.json"))
        client().plan(said("message my sister Mona"))
        assertFalse(logged.toString().contains("Mona"))
        assertNull(logged.firstOrNull { it.containsKey("text") })
    }
}
