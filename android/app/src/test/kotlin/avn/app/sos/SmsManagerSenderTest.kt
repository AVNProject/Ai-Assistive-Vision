package avn.app.sos

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class ScriptedTransport(var permission: Boolean = true, var code: Int? = SmsResultCodes.OK) : SmsTransport {
    val sent = mutableListOf<Pair<String, String>>()

    override fun hasPermission() = permission

    override suspend fun send(to: String, text: String): Int {
        sent += to to text
        return code ?: awaitCancellation()
    }
}

class SmsManagerSenderTest {
    private val team = "+201000000001"
    private val transport = ScriptedTransport()
    private val logged = mutableListOf<Map<String, Any?>>()
    private val sender = SmsManagerSender(
        transport,
        allowedNumbers = { SmsRecipients.parseAllowed("$team, 01000000002") },
        resultTimeoutMs = 100,
        log = { _, _, f -> logged += f }
    )

    private fun send(to: String = team, text: String = SosMessage.build(SosLocation.Unavailable)) =
        runBlocking { sender.send(to, text) }

    @Test
    fun teamNumberIsSent() {
        assertEquals(SmsResult.Sent, send())
        assertEquals(team, transport.sent.single().first)
    }

    @Test
    fun numberFormattingDoesNotMatter() {
        assertEquals(SmsResult.Sent, send("+20 100-000-0001"))
        assertEquals(SmsResult.Sent, send("00201000000001"))
    }

    @Test
    fun unknownNumberIsRefusedAndNothingIsSent() {
        assertEquals(SmsResult.Failed("not_allowed"), send("+201999999999"))
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun emergencyNumbersAreBlockedEvenIfInSettings() {
        val risky = SmsManagerSender(transport, allowedNumbers = { setOf("122", "112", "911") })
        for (number in listOf("122", "112", "911", "123", "+911")) {
            assertEquals(number, SmsResult.Failed("not_allowed"), runBlocking { risky.send(number, "x") })
        }
        assertTrue(transport.sent.isEmpty())
        assertTrue(SmsRecipients.parseAllowed("122, 911, $team").all { !SmsRecipients.isEmergencyNumber(it) })
        assertEquals(setOf(team), SmsRecipients.parseAllowed("122, 911, $team, 12345"))
    }

    @Test
    fun noPermissionIsReportedNotThrown() {
        transport.permission = false
        assertEquals(SmsResult.Failed("no_permission"), send())
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun radioResultsMapToReasons() {
        transport.code = SmsResultCodes.NO_SERVICE
        assertEquals(SmsResult.Failed("no_signal"), send())
        transport.code = SmsResultCodes.RADIO_OFF
        assertEquals(SmsResult.Failed("radio_off"), send())
        transport.code = SmsResultCodes.GENERIC_FAILURE
        assertEquals(SmsResult.Failed("send_failed"), send())
    }

    @Test
    fun noResultFromTheRadioTimesOut() {
        transport.code = null
        assertEquals(SmsResult.Failed("timeout"), send())
    }

    @Test
    fun messageCarriesTheLocationLinkAccuracyAndAge() {
        val fresh = SosMessage.build(FakeSosLocationFixer.SAMPLE_FIX)
        assertTrue(fresh.startsWith(SosMessage.PREFIX))
        assertTrue(fresh.contains("https://maps.google.com/?q=30.044400,31.235700"))
        assertTrue(fresh.contains("about 5 m, just now"))
        val old = SosMessage.build(FakeSosLocationFixer.SAMPLE_FIX.copy(ageMs = 180_000))
        assertTrue(old.contains("3 min old"))
        assertTrue(SosMessage.build(SosLocation.Unavailable).contains("not available"))
    }

    @Test
    fun logsNeverContainTheNumberOrText() {
        send(text = SosMessage.build(FakeSosLocationFixer.SAMPLE_FIX))
        val all = logged.toString()
        assertFalse(all.contains("1000000001"))
        assertFalse(all.contains("maps.google"))
    }
}
