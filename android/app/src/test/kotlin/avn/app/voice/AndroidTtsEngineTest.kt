package avn.app.voice

import avn.contracts.Level
import avn.contracts.Source
import avn.contracts.SpeechRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stands in for `TextToSpeech`: records calls and lets the test fire the platform callbacks. */
private class ScriptedBackend(var refuse: Boolean = false) : TtsBackend {
    lateinit var listener: TtsBackendListener
    lateinit var ready: (Boolean) -> Unit
    val spoken = mutableListOf<Pair<String, Boolean>>()
    var stops = 0
    var shutdowns = 0

    override fun init(listener: TtsBackendListener, onReady: (Boolean) -> Unit) {
        this.listener = listener
        ready = onReady
    }

    override fun speak(text: String, utteranceId: String, flush: Boolean): Boolean {
        if (refuse) return false
        spoken += utteranceId to flush
        return true
    }

    override fun stop() {
        stops++
    }

    override fun shutdown() {
        shutdowns++
    }
}

class AndroidTtsEngineTest {
    private val backend = ScriptedBackend()
    private val vibrated = mutableListOf<String>()
    private val logged = mutableListOf<Pair<String, Map<String, Any?>>>()
    private val tts = AndroidTtsEngine(backend, { vibrated += it.utteranceId }, { _, e, f -> logged += e to f })
    private val events = mutableListOf<UtteranceEvent>().also { list -> tts.addListener { list += it } }

    private fun req(id: String, level: Level = Level.INFO, text: String = "Text for $id.") =
        SpeechRequest(id, text, level, Source.SYSTEM, interruptible = level != Level.CRITICAL)

    @Test
    fun requestsWaitForInitThenPlayInOrder() {
        tts.speak(req("a"))
        tts.speak(req("b"))
        assertTrue(backend.spoken.isEmpty())
        assertTrue(tts.isSpeaking)
        backend.ready(true)
        assertEquals(listOf("a" to false, "b" to false), backend.spoken)
        assertEquals(AndroidTtsEngine.State.READY, tts.currentState)
    }

    @Test
    fun criticalFlushesAndInterruptsEverythingHandedOver() {
        backend.ready(true)
        tts.speak(req("info"))
        tts.speak(req("warn", Level.WARNING))
        backend.listener.onStart("info")
        tts.speak(req("crit", Level.CRITICAL))
        assertEquals("crit" to true, backend.spoken.last())
        assertEquals(1, backend.stops)
        assertTrue(UtteranceEvent.Interrupted("info") in events)
        assertTrue(UtteranceEvent.Interrupted("warn") in events)
    }

    @Test
    fun nonCriticalIsQueuedNotFlushed() {
        backend.ready(true)
        tts.speak(req("a", Level.WARNING))
        tts.speak(req("b"))
        assertEquals(listOf("a" to false, "b" to false), backend.spoken)
        assertEquals(0, backend.stops)
    }

    @Test
    fun callbacksReportStartedThenFinishedOnce() {
        backend.ready(true)
        tts.speak(req("a"))
        backend.listener.onStart("a")
        backend.listener.onStart("a")
        backend.listener.onDone("a")
        backend.listener.onDone("a")
        assertEquals(listOf(UtteranceEvent.Started("a"), UtteranceEvent.Finished("a")), events)
        assertFalse(tts.isSpeaking)
    }

    @Test
    fun stopAllReportsInterruptedAndIgnoresLatePlatformCallbacks() {
        backend.ready(true)
        tts.speak(req("a"))
        backend.listener.onStart("a")
        tts.stop(null)
        backend.listener.onDone("a")
        assertEquals(listOf(UtteranceEvent.Started("a"), UtteranceEvent.Interrupted("a")), events)
        assertFalse(tts.isSpeaking)
    }

    @Test
    fun stopOneKeepsTheOthersInOrder() {
        backend.ready(true)
        tts.speak(req("a"))
        tts.speak(req("b"))
        tts.speak(req("c"))
        backend.spoken.clear()
        tts.stop("a")
        assertEquals(listOf("b" to false, "c" to false), backend.spoken)
        assertEquals(listOf(UtteranceEvent.Interrupted("a")), events)
    }

    @Test
    fun stopOfUnknownIdDoesNothing() {
        backend.ready(true)
        tts.speak(req("a"))
        tts.stop("zzz")
        assertEquals(0, backend.stops)
        assertTrue(events.isEmpty())
    }

    @Test
    fun initFailureVibratesAndFinishesInsteadOfCrashing() {
        tts.speak(req("waiting"))
        backend.ready(false)
        tts.speak(req("later", Level.CRITICAL))
        assertEquals(listOf("waiting", "later"), vibrated)
        assertEquals(AndroidTtsEngine.State.FAILED, tts.currentState)
        assertTrue(UtteranceEvent.Finished("waiting") in events)
        assertTrue(UtteranceEvent.Finished("later") in events)
        assertFalse(tts.isSpeaking)
    }

    @Test
    fun refusedRequestIsFinishedNotStuck() {
        backend.ready(true)
        backend.refuse = true
        tts.speak(req("a"))
        assertEquals(listOf(UtteranceEvent.Started("a"), UtteranceEvent.Finished("a")), events)
        assertFalse(tts.isSpeaking)
    }

    @Test
    fun criticalBeforeInitDropsPendingNonCritical() {
        tts.speak(req("info"))
        tts.speak(req("crit", Level.CRITICAL))
        backend.ready(true)
        assertEquals(listOf("crit" to false), backend.spoken)
        assertTrue(UtteranceEvent.Interrupted("info") in events)
    }

    @Test
    fun pendingListIsBounded() {
        repeat(AndroidTtsEngine.MAX_PENDING + 2) { tts.speak(req("p$it")) }
        backend.ready(true)
        assertEquals(AndroidTtsEngine.MAX_PENDING, backend.spoken.size)
        assertTrue(UtteranceEvent.Interrupted("p0") in events)
    }

    @Test
    fun shutdownReleasesPlatformAndLaterRequestsFallBack() {
        backend.ready(true)
        tts.speak(req("a"))
        tts.shutdown()
        tts.speak(req("b"))
        assertEquals(1, backend.shutdowns)
        assertTrue(UtteranceEvent.Interrupted("a") in events)
        assertEquals(listOf("b"), vibrated)
    }

    @Test
    fun logsNeverContainTheText() {
        backend.ready(true)
        tts.speak(req("a", text = "Private message from Sara"))
        val all = logged.joinToString { it.toString() }
        assertFalse(all.contains("Sara"))
    }
}
