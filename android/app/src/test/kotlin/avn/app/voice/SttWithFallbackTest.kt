package avn.app.voice

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SttWithFallbackTest {
    private val stt = FakeSttEngine(silentVoiceLog)
    private val said = mutableListOf<String>()
    private val session = SttWithFallback(stt, { said += it })

    private fun listen() = runBlocking { session.listen(200) }

    @Test
    fun successNeedsNoSpeech() {
        stt.enqueue(SttScript.Say("go back"))
        assertEquals("go back", listen()?.text)
        assertTrue(said.isEmpty())
    }

    @Test
    fun silenceAsksOnceThenSucceeds() {
        stt.enqueue(SttScript.Silence, SttScript.Say("go back"))
        assertEquals("go back", listen()?.text)
        assertEquals(listOf(SttMessages.ASK_AGAIN_SILENCE), said)
    }

    @Test
    fun noMatchTwiceGivesUpAfterTwoListens() {
        stt.enqueue(SttScript.Fail(SttFailure.NO_MATCH), SttScript.Fail(SttFailure.NO_MATCH), SttScript.Say("never"))
        assertNull(listen())
        assertEquals(2, stt.listenCount)
        assertEquals(
            listOf(SttMessages.ASK_AGAIN_NO_MATCH, SttMessages.finalMessage(SttFailure.NO_MATCH)),
            said
        )
    }

    @Test
    fun timeoutCountsAsSilence() {
        stt.enqueue(SttScript.Hang, SttScript.Hang)
        assertNull(listen())
        assertEquals(SttMessages.finalMessage(SttFailure.SILENCE), said.last())
    }

    @Test
    fun hardFailuresAreNotRetried() {
        for (failure in listOf(SttFailure.BUSY, SttFailure.NETWORK, SttFailure.UNAVAILABLE, SttFailure.NO_PERMISSION)) {
            said.clear()
            stt.clearScript()
            val before = stt.listenCount
            stt.enqueue(SttScript.Fail(failure))
            assertNull(listen())
            assertEquals(1, stt.listenCount - before)
            assertEquals(listOf(SttMessages.finalMessage(failure)), said)
        }
    }

    @Test
    fun noMatchTimeoutBusyAndNoNetworkSoundDifferent() {
        val messages = listOf(SttFailure.NO_MATCH, SttFailure.SILENCE, SttFailure.BUSY, SttFailure.NETWORK)
            .map(SttMessages::finalMessage)
        assertEquals(messages.size, messages.toSet().size)
        val all = SttFailure.entries.filter { it != SttFailure.NONE }.map(SttMessages::finalMessage)
        assertEquals(all.size, all.toSet().size)
    }
}
