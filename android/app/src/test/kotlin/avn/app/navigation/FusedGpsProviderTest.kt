package avn.app.navigation

import avn.app.core.logging.JsonLinesLogger
import avn.contracts.Event
import avn.contracts.SpeechCandidate
import avn.engine.EngineInput
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** WS20-04 on a scripted GPS. Only the "signal lost" tests wait for real, for a fraction of a second. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FusedGpsProviderTest {
    private class ScriptedGps(
        var permission: Boolean = true,
        var fresh: LocationFix? = null,
        var hangs: Boolean = false,
        var cachedFix: LocationFix? = null
    ) : GpsBackend {
        val fixes = MutableSharedFlow<LocationFix>(extraBufferCapacity = 64)
        val intervals = CopyOnWriteArrayList<Long>()

        override fun hasPermission() = permission

        override fun updates(intervalMs: Long): Flow<LocationFix> = fixes.onStart { intervals += intervalMs }

        override suspend fun current(): LocationFix? = if (hangs) awaitCancellation() else fresh

        override fun cached() = cachedFix
    }

    private val said = CopyOnWriteArrayList<String>()
    private val engine = object : EngineInput {
        override fun submit(event: Event) = Unit

        override fun submit(candidate: SpeechCandidate) {
            said += candidate.text
        }
    }
    private val gps = ScriptedGps()
    private val got = CopyOnWriteArrayList<LocationFix>()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val now = 1_000_000L

    private fun provider(config: GpsConfig = GpsConfig()) =
        FusedGpsProvider(gps, engine, JsonLinesLogger(RuntimeEnvironment.getApplication()), config) { now }

    /** [north] metres from the start point, [atS] seconds in. */
    private fun fix(atS: Int, north: Double = 0.0, accuracy: Float = 5f) =
        LocationFix(30.0 + north / 111_195.0, 31.0, accuracy, atS * 1_000L)

    private fun collect(source: LocationSource) = scope.launch { source.locations().collect { got += it } }

    private fun waitUntil(condition: () -> Boolean) = runBlocking {
        withTimeout(3_000) { while (!condition()) delay(5) }
    }

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun aWalkGetsEveryFixAtOnePerSecond() {
        collect(provider())
        val walk = (0..30).map { fix(it, north = it * 1.3) }
        walk.forEach { gps.fixes.tryEmit(it) }
        assertEquals(walk, got.toList())
        assertEquals(listOf(1_000L), gps.intervals.toList())
        assertTrue(said.isEmpty())
    }

    @Test
    fun inaccurateFixesAreDropped() {
        collect(provider())
        gps.fixes.tryEmit(fix(0, accuracy = 80f))
        gps.fixes.tryEmit(fix(1, accuracy = 0f))
        gps.fixes.tryEmit(fix(2, accuracy = 30f))
        assertEquals(listOf(fix(2, accuracy = 30f)), got.toList())
    }

    @Test
    fun standingStillLowersTheRateAndWalkingRaisesItAgain() {
        collect(provider())
        (0..20).forEach { gps.fixes.tryEmit(fix(it, north = if (it % 2 == 0) 0.0 else 4.0)) }
        assertEquals(listOf(1_000L, 3_000L), gps.intervals.toList())
        gps.fixes.tryEmit(fix(23, north = 12.0))
        assertEquals(listOf(1_000L, 3_000L, 1_000L), gps.intervals.toList())
    }

    @Test
    fun noPermissionIsSpokenAndEndsTheStream() = runBlocking {
        gps.permission = false
        assertTrue(provider().locations().toList().isEmpty())
        assertEquals(listOf(FusedGpsProvider.NO_PERMISSION), said.toList())
        assertTrue(gps.intervals.isEmpty())
    }

    @Test
    fun aLostSignalIsSpokenOnceAndSoIsItsReturn() {
        collect(provider(GpsConfig(noFixAfterMs = 60)))
        waitUntil { said.isNotEmpty() }
        // Bad fixes do not count as a signal.
        gps.fixes.tryEmit(fix(1, accuracy = 200f))
        runBlocking { delay(150) }
        assertEquals(listOf(FusedGpsProvider.NO_SIGNAL), said.toList())
        gps.fixes.tryEmit(fix(2))
        assertEquals(FusedGpsProvider.SIGNAL_BACK, said[1])
        assertEquals(1, got.size)
    }

    @Test
    fun startFixTakesAGoodFreshFix() = runBlocking {
        gps.fresh = fix(1)
        assertEquals(fix(1), provider().startFix())
        assertTrue(said.isEmpty())
    }

    @Test
    fun startFixUsesOnlyARecentCachedFix() = runBlocking {
        gps.fresh = fix(1, accuracy = 500f)
        gps.cachedFix = fix(1).copy(timestampMs = now - 59_000)
        assertEquals(gps.cachedFix, provider().startFix())
        gps.cachedFix = fix(1).copy(timestampMs = now - 61_000)
        assertNull(provider().startFix())
        assertEquals(listOf(FusedGpsProvider.NO_SIGNAL), said.toList())
    }

    @Test
    fun startFixWithoutPermissionSaysWhy() = runBlocking {
        gps.permission = false
        assertNull(provider().startFix())
        assertEquals(listOf(FusedGpsProvider.NO_PERMISSION), said.toList())
    }

    @Test
    fun sosGetsARoughOrOldFixSilently() = runBlocking {
        gps.fresh = fix(1, accuracy = 500f)
        assertEquals(gps.fresh, provider().lastKnown())
        gps.fresh = null
        gps.cachedFix = fix(1).copy(timestampMs = 0)
        assertEquals(gps.cachedFix, provider().lastKnown())
        gps.permission = false
        assertNull(provider().lastKnown())
        assertTrue(said.isEmpty())
    }

    @Test
    fun aHangingGpsFallsBackToTheCachedFixInTime() = runBlocking {
        gps.hangs = true
        gps.cachedFix = fix(1)
        assertEquals(fix(1), provider(GpsConfig(freshFixTimeoutMs = 30)).lastKnown())
    }

    @Test
    fun configLoadsAndRejectsNonsense() {
        val shipped = javaClass.getResourceAsStream("/config/gps.json")!!.bufferedReader().readText()
        assertEquals(GpsConfig(), GpsConfig.parse(shipped))
        assertEquals(1_500L, GpsConfig.parse(shipped.replace("1000", "1500")).movingIntervalMs)
        assertEquals(GpsConfig(), GpsConfig.load("/config/missing.json"))
        assertThrows(IllegalArgumentException::class.java) { GpsConfig(movingIntervalMs = 5_000) }
        assertThrows(IllegalArgumentException::class.java) { GpsConfig(maxAccuracyM = 0f) }
    }
}
