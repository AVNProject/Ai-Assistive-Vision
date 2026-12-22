package avn.app.sos

import avn.contracts.Event
import avn.contracts.EventType
import avn.contracts.SpeechCandidate
import avn.engine.EngineInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WS21-08: the whole SOS flow with fakes for location, SMS and speech, then with the real SmsManagerSender
 * on a scripted transport. Time is driven by hand.
 */
class SosServiceTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val team = "+201000000001"
    private val said = mutableListOf<SpeechCandidate>()
    private val engine = object : EngineInput {
        override fun submit(event: Event) = Unit

        override fun submit(candidate: SpeechCandidate) {
            synchronized(said) { said += candidate }
        }
    }
    private var now = 0L
    private val pending = mutableListOf<Pair<Long, () -> Unit>>()
    private val timer = SosTimer { delayMs, action ->
        val entry = (now + delayMs) to action
        pending += entry
        SosTimer.Cancellable { pending.remove(entry) }
    }
    private val location = FakeSosLocationFixer()
    private val sms = FakeSmsSender({ _, _, _ -> })
    private val active = mutableListOf<Boolean>()
    private var contacts = setOf(team)

    private fun service(sender: SmsSender = sms) = SosService(
        engine, location, sender, { contacts }, scope,
        config = SosConfig(countdownMs = 10_000), timer = timer, clock = { now },
        onActiveChanged = { synchronized(active) { active += it } }
    )

    private fun advance(ms: Long) {
        now += ms
        val due = pending.filter { it.first <= now }
        pending.removeAll(due)
        due.forEach { it.second() }
    }

    private fun texts() = synchronized(said) { said.map { it.text } }

    private fun awaitIdle(sos: SosService) = runBlocking {
        withTimeout(2_000) { while (sos.machine.state.value != SosState.Idle) delay(5) }
    }

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun triggerCountsDownSendsAndSpeaksTheResult() {
        val sos = service()
        sos.trigger(SosTrigger.KEYWORD)
        assertEquals(listOf(SosSpeech.countdown(10)), texts())
        sms.assertNothingSent()
        advance(10_000)
        awaitIdle(sos)
        sms.assertSentTo(team)
        assertTrue(sms.sent.single().text.contains("maps.google.com"))
        assertEquals(SosSpeech.sent(1), texts().last())
        assertEquals(listOf(true, false), active)
    }

    @Test
    fun allSosSpeechIsSosCountdownSoTheEngineLetsItThrough() {
        val sos = service()
        sos.trigger(SosTrigger.INTENT)
        advance(10_000)
        awaitIdle(sos)
        assertTrue(said.all { it.type == EventType.SOS_COUNTDOWN })
    }

    @Test
    fun cancelInTheWindowSendsNothing() {
        val sos = service()
        sos.trigger(SosTrigger.KEYWORD)
        advance(4_000)
        sos.cancel()
        advance(30_000)
        sms.assertNothingSent()
        assertEquals(SosSpeech.CANCELLED, texts().last())
        assertEquals(SosState.Idle, sos.machine.state.value)
    }

    @Test
    fun doubleTriggerSpeaksOneCountdownAndSendsOnce() {
        val sos = service()
        sos.trigger(SosTrigger.KEYWORD)
        sos.trigger(SosTrigger.INTENT)
        advance(10_000)
        awaitIdle(sos)
        assertEquals(1, texts().count { it == SosSpeech.countdown(10) })
        assertEquals(1, sms.sent.size)
    }

    @Test
    fun noContactsFailsAndSaysSo() {
        contacts = emptySet()
        val sos = service()
        sos.trigger(SosTrigger.KEYWORD)
        advance(10_000)
        awaitIdle(sos)
        assertEquals(SosSpeech.NO_CONTACTS, texts().last())
    }

    @Test
    fun missingLocationStillSends() {
        location.fallback = SosLocation.Unavailable
        val sos = service()
        sos.trigger(SosTrigger.KEYWORD)
        advance(10_000)
        awaitIdle(sos)
        assertTrue(sms.sent.single().text.contains("not available"))
        assertEquals(SosSpeech.sent(1) + SosSpeech.NO_LOCATION_NOTE, texts().last())
    }

    @Test
    fun smsFailureIsSpokenWithItsReason() {
        sms.failNext("no_signal")
        val sos = service()
        sos.trigger(SosTrigger.KEYWORD)
        advance(10_000)
        awaitIdle(sos)
        assertEquals(SosSpeech.failed("no_signal"), texts().last())
    }

    @Test
    fun policyFailureBlocksTheSendWithTheRealSender() {
        val transport = object : SmsTransport {
            val sent = mutableListOf<String>()

            override fun hasPermission() = true

            override suspend fun send(to: String, text: String): Int {
                sent += to
                return SmsResultCodes.OK
            }
        }
        contacts = setOf("122")
        val real = SmsManagerSender(transport, allowedNumbers = { contacts })
        val sos = service(real)
        sos.trigger(SosTrigger.KEYWORD)
        advance(10_000)
        awaitIdle(sos)
        assertTrue(transport.sent.isEmpty())
        assertFalse(texts().last().startsWith("SOS sent"))
    }

    @Test
    fun realSenderToATeamPhoneSucceeds() {
        val transport = object : SmsTransport {
            override fun hasPermission() = true

            override suspend fun send(to: String, text: String) = SmsResultCodes.OK
        }
        val real = SmsManagerSender(transport, allowedNumbers = { SmsRecipients.parseAllowed(team) })
        val sos = service(real)
        sos.trigger(SosTrigger.BUTTON)
        advance(10_000)
        awaitIdle(sos)
        assertEquals(SosSpeech.sent(1), texts().last())
    }
}
