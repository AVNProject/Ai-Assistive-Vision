package avn.app.voice

import avn.app.voice.AndroidTtsEngine.Companion.platformId
import avn.contracts.Level
import avn.contracts.Source
import avn.contracts.SpeechRequest
import avn.engine.UtteranceEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stands in for `TextToSpeech`: records calls and lets the test fire the platform callbacks. */
private class ScriptedBackend(var refuse: Boolean = false) : TtsBackend {
    lateinit var listener: TtsBackendListener
    lateinit var ready: (Boolean) -> Unit
    val spoken = mutableListOf<Triple<String, String, Boolean>>()
    var stops = 0
    var shutdowns = 0

    override fun init(listener: TtsBackendListener, onReady: (Boolean) -> Unit) {
        this.listener = listener
        ready = onReady
    }

    override fun speak(text: String, utteranceId: String, flush: Boolean): Boolean {
        if (refuse) return false
        spoken += Triple(utteranceId, text, flush)
        return true
    }

    override fun stop() {
        stops++
    }

    override fun shutdown() {
        shutdowns++
    }

    val ids get() = spoken.map { it.first }

    /** Plays every chunk of [id] to the end. */
    fun finish(id: String, chunks: Int = 1) = repeat(chunks) {
        listener.onStart(platformId(id, it))
        listener.onDone(platformId(id, it))
    }
}

class AndroidTtsEngineTest {
    private val backend = ScriptedBackend()
    private val vibrated = mutableListOf<String>()
    private val logged = mutableListOf<Pair<String, Map<String, Any?>>>()
    private val tts = AndroidTtsEngine(backend, { vibrated += it.utteranceId }, { _, e, f -> logged += e to f })
    private val events = mutableListOf<UtteranceEvent>().also { list -> tts.setUtteranceListener { list += it } }

    private fun req(id: String, level: Level = Level.INFO, text: String = "Text for $id.") =
        SpeechRequest(id, text, level, Source.SYSTEM, interruptible = level != Level.CRITICAL)

    // ---- WS13-02 ----

    @Test
    fun requestsWaitForInitThenPlayInOrder() {
        tts.speak(req("a"))
        tts.speak(req("b"))
        assertTrue(backend.spoken.isEmpty())
        assertTrue(tts.isSpeaking)
        backend.ready(true)
        assertEquals(listOf("a#0", "b#0"), backend.ids)
        assertEquals(AndroidTtsEngine.State.READY, tts.currentState)
    }

    @Test
    fun callbacksReportStartedThenFinishedOnce() {
        backend.ready(true)
        tts.speak(req("a"))
        backend.listener.onStart("a#0")
        backend.listener.onStart("a#0")
        backend.listener.onDone("a#0")
        backend.listener.onDone("a#0")
        assertEquals(listOf(UtteranceEvent.Started("a"), UtteranceEvent.Finished("a")), events)
        assertFalse(tts.isSpeaking)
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
        assertFalse(logged.joinToString { it.toString() }.contains("Sara"))
    }

    // ---- WS13-04 ----

    @Test
    fun criticalInterruptsCurrentSpeechAndFlushes() {
        backend.ready(true)
        tts.speak(req("info"))
        tts.speak(req("warn", Level.WARNING))
        backend.listener.onStart("info#0")
        tts.speak(req("crit", Level.CRITICAL))
        assertEquals(Triple("crit#0", "Text for crit.", true), backend.spoken.last())
        assertEquals(1, backend.stops)
        assertTrue(UtteranceEvent.Interrupted("info") in events)
        assertTrue(UtteranceEvent.Interrupted("warn") in events)
    }

    @Test
    fun samePriorityKeepsQueueOrderAndIsNotFlushed() {
        backend.ready(true)
        tts.speak(req("a", Level.WARNING))
        tts.speak(req("b", Level.WARNING))
        tts.speak(req("c", Level.WARNING))
        assertEquals(listOf("a#0", "b#0", "c#0"), backend.ids)
        assertTrue(backend.spoken.none { it.third })
        backend.finish("a")
        backend.finish("b")
        backend.finish("c")
        assertEquals(listOf("a", "b", "c"), events.filterIsInstance<UtteranceEvent.Finished>().map { it.utteranceId })
    }

    @Test
    fun onDoneFiresOncePerRequestEvenWithManySentences() {
        backend.ready(true)
        tts.speak(req("long", text = "First one. Second one! Third one?"))
        assertEquals(listOf("long#0", "long#1", "long#2"), backend.ids)
        backend.finish("long", chunks = 3)
        assertEquals(listOf(UtteranceEvent.Started("long"), UtteranceEvent.Finished("long")), events)
    }

    @Test
    fun interruptionReportsTheSentenceToResumeFrom() {
        backend.ready(true)
        val text = "Turn left. Then walk ten meters. Then stop."
        tts.speak(req("nav", Level.WARNING, text))
        backend.listener.onStart("nav#0")
        backend.listener.onDone("nav#0")
        backend.listener.onStart("nav#1")
        tts.speak(req("crit", Level.CRITICAL))
        val cut = events.filterIsInstance<UtteranceEvent.Interrupted>().single()
        assertEquals("Then walk ten meters. Then stop.", text.substring(cut.resumeFromChar))
    }

    @Test
    fun flushStopsEverythingAndIgnoresLatePlatformCallbacks() {
        backend.ready(true)
        tts.speak(req("a"))
        backend.listener.onStart("a#0")
        tts.flush()
        backend.listener.onDone("a#0")
        assertEquals(listOf(UtteranceEvent.Started("a"), UtteranceEvent.Interrupted("a")), events)
        assertFalse(tts.isSpeaking)
    }

    @Test
    fun interruptOneKeepsTheOthersInOrder() {
        backend.ready(true)
        tts.speak(req("a"))
        tts.speak(req("b"))
        tts.speak(req("c"))
        backend.spoken.clear()
        tts.interrupt("a")
        assertEquals(listOf("b#0", "c#0"), backend.ids)
        assertEquals(listOf(UtteranceEvent.Interrupted("a")), events)
    }

    @Test
    fun interruptOfUnknownIdDoesNothing() {
        backend.ready(true)
        tts.speak(req("a"))
        tts.interrupt("zzz")
        assertEquals(0, backend.stops)
        assertTrue(events.isEmpty())
    }

    @Test
    fun criticalBeforeInitDropsPendingNonCritical() {
        tts.speak(req("info"))
        tts.speak(req("crit", Level.CRITICAL))
        backend.ready(true)
        assertEquals(listOf("crit#0"), backend.ids)
        assertTrue(UtteranceEvent.Interrupted("info") in events)
    }

    @Test
    fun chunkerSplitsSentencesAndCapsLength() {
        assertEquals(
            listOf(SpeechChunk("Hi there.", 0), SpeechChunk("How are you?", 10)),
            SentenceChunker.split("Hi there. How are you?").map { SpeechChunk(it.text, it.start) }
        )
        val long = List(200) { "word" }.joinToString(" ")
        val chunks = SentenceChunker.split(long)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.text.length <= SentenceChunker.MAX_CHARS })
        assertEquals(long, chunks.joinToString(" ") { it.text })
        assertTrue(SentenceChunker.split("   ").isEmpty())
    }

    private data class SpeechChunk(val text: String, val start: Int)

    @Test
    fun fakeSpeakerReportsTheSameEvents() {
        val fake = FakeSpeaker(silentVoiceLog, { 0L }, autoFinish = false)
        val seen = mutableListOf<UtteranceEvent>()
        fake.setUtteranceListener { seen += it }
        fake.speak(req("info"))
        fake.speak(req("crit", Level.CRITICAL))
        fake.finishCurrent()
        assertEquals(
            listOf(
                UtteranceEvent.Started("info"),
                UtteranceEvent.Interrupted("info"),
                UtteranceEvent.Started("crit"),
                UtteranceEvent.Finished("crit")
            ),
            seen
        )
    }
}
