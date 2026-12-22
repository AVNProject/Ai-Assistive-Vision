package avn.app.voice

import avn.contracts.Event
import avn.contracts.SpeechCandidate
import avn.engine.EngineInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadsetSpeechPolicyTest {
    private var now = 0L
    private var vibrations = 0
    private val said = mutableListOf<SpeechCandidate>()
    private val engine = object : EngineInput {
        override fun submit(event: Event) = Unit

        override fun submit(candidate: SpeechCandidate) {
            said += candidate
        }
    }
    private val policy = HeadsetSpeechPolicy(engine, { vibrations++ }, { now }, noticeCooldownMs = 30_000)

    @Test
    fun disconnectVibratesAndTellsTheUserOnce() {
        policy.onHeadsetChanged(true)
        policy.onHeadsetChanged(false)
        assertEquals(1, vibrations)
        assertEquals(listOf(HeadsetSpeechPolicy.DISCONNECTED), said.map { it.text })
        assertTrue(said.single().timeSensitive)
    }

    @Test
    fun startingWithoutAHeadsetSaysNothing() {
        policy.onHeadsetChanged(false)
        policy.onHeadsetChanged(false)
        assertEquals(0, vibrations)
        assertTrue(said.isEmpty())
    }

    @Test
    fun connectingIsSilent() {
        policy.onHeadsetChanged(false)
        policy.onHeadsetChanged(true)
        assertEquals(0, vibrations)
        assertTrue(said.isEmpty())
    }

    @Test
    fun flappingBluetoothDoesNotRepeatTheSentence() {
        policy.onHeadsetChanged(true)
        policy.onHeadsetChanged(false)
        now += 5_000
        policy.onHeadsetChanged(true)
        policy.onHeadsetChanged(false)
        assertEquals(2, vibrations)
        assertEquals(1, said.size)
    }

    @Test
    fun aLaterDisconnectIsToldAgain() {
        policy.onHeadsetChanged(true)
        policy.onHeadsetChanged(false)
        now += 31_000
        policy.onHeadsetChanged(true)
        policy.onHeadsetChanged(false)
        assertEquals(2, said.size)
    }
}
