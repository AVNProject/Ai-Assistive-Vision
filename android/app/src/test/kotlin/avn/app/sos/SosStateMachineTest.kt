package avn.app.sos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A clock and timer the test moves by hand. */
private class ManualTime {
    var now = 1_000L
    private val due = mutableListOf<Triple<Long, () -> Unit, BooleanArray>>()

    val timer = SosTimer { delayMs, action ->
        val cancelled = booleanArrayOf(false)
        due += Triple(now + delayMs, action, cancelled)
        SosTimer.Cancellable { cancelled[0] = true }
    }

    fun advance(ms: Long) {
        now += ms
        val ready = due.filter { it.first <= now }
        due.removeAll(ready)
        ready.filterNot { it.third[0] }.forEach { it.second() }
    }
}

class SosStateMachineTest {
    private val time = ManualTime()
    private val sends = mutableListOf<SosTrigger>()
    private val logged = mutableListOf<Map<String, Any?>>()
    private val sos = SosStateMachine(
        config = SosConfig(countdownMs = 10_000),
        timer = time.timer,
        clock = { time.now },
        log = { _, _, fields -> logged += fields },
        onSendRequested = { sends += it }
    )

    @Test
    fun countdownRunsThenSendsOnce() {
        assertTrue(sos.trigger(SosTrigger.KEYWORD))
        assertEquals(SosState.Countdown(SosTrigger.KEYWORD, 1_000, 11_000), sos.state.value)
        time.advance(9_999)
        assertTrue(sends.isEmpty())
        time.advance(1)
        assertEquals(listOf(SosTrigger.KEYWORD), sends)
        assertEquals(SosState.Sending(SosTrigger.KEYWORD), sos.state.value)
        sos.sendFinished(ok = true)
        assertEquals(SosState.Sent, sos.state.value)
        time.advance(60_000)
        assertEquals(1, sends.size)
    }

    @Test
    fun cancelInsideTheWindowStopsTheSend() {
        sos.trigger(SosTrigger.INTENT)
        time.advance(5_000)
        assertTrue(sos.cancel())
        time.advance(20_000)
        assertTrue(sends.isEmpty())
        assertEquals(SosState.Cancelled, sos.state.value)
    }

    @Test
    fun doubleTriggerIsIgnoredDuringCountdownAndSending() {
        sos.trigger(SosTrigger.KEYWORD)
        time.advance(3_000)
        assertFalse(sos.trigger(SosTrigger.INTENT))
        time.advance(7_000)
        assertFalse(sos.trigger(SosTrigger.BUTTON))
        assertEquals(listOf(SosTrigger.KEYWORD), sends)
    }

    @Test
    fun secondTriggerDoesNotResetTheCountdown() {
        sos.trigger(SosTrigger.KEYWORD)
        time.advance(8_000)
        sos.trigger(SosTrigger.KEYWORD)
        time.advance(2_000)
        assertEquals(1, sends.size)
    }

    @Test
    fun cannotCancelOnceSending() {
        sos.trigger(SosTrigger.KEYWORD)
        time.advance(10_000)
        assertFalse(sos.cancel())
        assertTrue(sos.state.value is SosState.Sending)
    }

    @Test
    fun failedSendIsReportedWithItsReason() {
        sos.trigger(SosTrigger.KEYWORD)
        time.advance(10_000)
        sos.sendFinished(ok = false, reason = "no_signal")
        assertEquals(SosState.Failed("no_signal"), sos.state.value)
    }

    @Test
    fun canTriggerAgainAfterEveryEndState() {
        sos.trigger(SosTrigger.KEYWORD)
        sos.cancel()
        assertTrue(sos.trigger(SosTrigger.KEYWORD))
        time.advance(10_000)
        sos.sendFinished(ok = false)
        assertTrue(sos.trigger(SosTrigger.KEYWORD))
        time.advance(10_000)
        sos.sendFinished(ok = true)
        assertTrue(sos.trigger(SosTrigger.KEYWORD))
        assertTrue(sos.state.value is SosState.Countdown)
        assertEquals(2, sends.size)
    }

    @Test
    fun lateTimerFromACancelledCountdownDoesNothing() {
        val stubborn = mutableListOf<() -> Unit>()
        val machine = SosStateMachine(
            timer = { _, action ->
                stubborn += action
                SosTimer.Cancellable { }
            },
            onSendRequested = { sends += it }
        )
        machine.trigger(SosTrigger.KEYWORD)
        machine.cancel()
        machine.trigger(SosTrigger.KEYWORD)
        stubborn.first()()
        assertTrue(sends.isEmpty())
        stubborn.last()()
        assertEquals(1, sends.size)
    }

    @Test
    fun resultOutsideSendingAndCancelOutsideCountdownAreIgnored() {
        sos.sendFinished(ok = true)
        assertFalse(sos.cancel())
        assertEquals(SosState.Idle, sos.state.value)
    }

    @Test
    fun resetReturnsToIdleOnlyWhenFinished() {
        sos.trigger(SosTrigger.KEYWORD)
        sos.reset()
        assertTrue(sos.isActive)
        sos.cancel()
        sos.reset()
        assertEquals(SosState.Idle, sos.state.value)
    }

    @Test
    fun everyTransitionIsLoggedWithoutContent() {
        sos.trigger(SosTrigger.KEYWORD)
        time.advance(10_000)
        sos.sendFinished(ok = true)
        val transitions = logged.filter { it.containsKey("to") }.map { it["from"] to it["to"] }
        assertEquals(listOf("idle" to "countdown", "countdown" to "sending", "sending" to "sent"), transitions)
        val allowed = setOf("from", "to", "source", "state", "reason")
        assertTrue(logged.flatMap { it.keys }.all { it in allowed })
    }

    @Test
    fun configLoadsFromResourceAndRejectsUnsafeValues() {
        assertEquals(10_000L, SosConfig.load().countdownMs)
        assertEquals(SosConfig.DEFAULT, SosConfig.load("/config/missing.json"))
        val tooShort = runCatching { SosConfig(countdownMs = 500) }
        assertTrue(tooShort.isFailure)
    }
}
