package avn.app.navigation

import avn.app.core.logging.JsonLinesLogger
import avn.contracts.EventType
import avn.contracts.Source
import avn.contracts.SpeechCandidate
import avn.engine.EngineInput
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** Numbers for [FusedGpsProvider], from `config/gps.json` (PROPOSED until the WS20 field walk). */
data class GpsConfig(
    val movingIntervalMs: Long = 1_000,
    val stationaryIntervalMs: Long = 3_000,
    /** Fixes with a larger radius than this are dropped from the live stream. */
    val maxAccuracyM: Float = 30f,
    /** Staying within this radius for [stationaryAfterMs] counts as standing still. */
    val stationaryRadiusM: Double = 8.0,
    val stationaryAfterMs: Long = 20_000,
    /** No usable fix for this long: tell the user, once. */
    val noFixAfterMs: Long = 15_000,
    val freshFixTimeoutMs: Long = 5_000,
    /** An older cached fix may be from another place, so navigation does not start from it. */
    val maxCachedAgeMs: Long = 60_000
) {
    init {
        require(movingIntervalMs in 1..stationaryIntervalMs) { "movingIntervalMs must be 1..stationaryIntervalMs" }
        require(maxAccuracyM > 0 && stationaryRadiusM > 0) { "distances must be positive" }
        require(stationaryAfterMs > 0 && noFixAfterMs > 0 && freshFixTimeoutMs > 0 && maxCachedAgeMs > 0) {
            "times must be positive"
        }
    }

    companion object {
        /** Defaults when the resource is missing or bad: navigation must not crash on a config error. */
        fun load(resourcePath: String = "/config/gps.json"): GpsConfig {
            val text = GpsConfig::class.java.getResourceAsStream(resourcePath)
                ?.bufferedReader()
                ?.use { it.readText() }
                ?: return GpsConfig()
            return runCatching { parse(text) }.getOrDefault(GpsConfig())
        }

        fun parse(json: String): GpsConfig {
            val root = Json.parseToJsonElement(json).jsonObject
            fun ms(key: String) = root.getValue(key).jsonPrimitive.long
            return GpsConfig(
                movingIntervalMs = ms("movingIntervalMs"),
                stationaryIntervalMs = ms("stationaryIntervalMs"),
                maxAccuracyM = root.getValue("maxAccuracyM").jsonPrimitive.float,
                stationaryRadiusM = root.getValue("stationaryRadiusM").jsonPrimitive.double,
                stationaryAfterMs = ms("stationaryAfterMs"),
                noFixAfterMs = ms("noFixAfterMs"),
                freshFixTimeoutMs = ms("freshFixTimeoutMs"),
                maxCachedAgeMs = ms("maxCachedAgeMs")
            )
        }
    }
}

/** The platform side of GPS: raw fixes. [PlatformGpsBackend] is the only real one. */
interface GpsBackend {
    fun hasPermission(): Boolean

    fun updates(intervalMs: Long): Flow<LocationFix>

    /** One fresh fix. May take long: the caller bounds it. */
    suspend fun current(): LocationFix?

    fun cached(): LocationFix?
}

/** Decides from good fixes how often to ask for the next one: slower once the user has stood still a while. */
internal class StationaryDetector(private val config: GpsConfig) {
    private var anchor: LocationFix? = null

    fun intervalAfter(fix: LocationFix): Long {
        val from = anchor
        if (from == null ||
            RouteTracker.distanceMeters(from.lat, from.lon, fix.lat, fix.lon) > config.stationaryRadiusM
        ) {
            anchor = fix
            return config.movingIntervalMs
        }
        val still = fix.timestampMs - from.timestampMs >= config.stationaryAfterMs
        return if (still) config.stationaryIntervalMs else config.movingIntervalMs
    }
}

/**
 * WS20-04 (AVN-120): the real [LocationSource] on the phone's GPS.
 *
 * - [locations]: about 1 fix a second while moving, fewer when standing still. Fixes that are too inaccurate are
 *   dropped, so a bad one never moves the route tracker.
 * - No permission and a lost signal are told to the user once each, through the engine; so is the signal's return.
 * - [startFix] is for navigation: a good, recent fix, or a spoken reason and null.
 * - [lastKnown] is for SOS: the best there is, however inaccurate or old, and silent. The SOS message carries the
 *   accuracy and age, and a rough place is better than none.
 * - Logs never carry coordinates.
 */
@Singleton
class FusedGpsProvider(
    private val backend: GpsBackend,
    private val engine: EngineInput,
    private val log: JsonLinesLogger,
    private val config: GpsConfig,
    private val clock: () -> Long
) : LocationSource {
    @Inject
    constructor(backend: PlatformGpsBackend, engine: EngineInput, log: JsonLinesLogger) :
        this(backend, engine, log, GpsConfig.load(), System::currentTimeMillis)

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun locations(): Flow<LocationFix> = channelFlow {
        if (!permitted()) {
            say(NO_PERMISSION)
            return@channelFlow
        }
        val interval = MutableStateFlow(config.movingIntervalMs)
        val stationary = StationaryDetector(config)
        val goodFixes = MutableStateFlow(0L)
        val lost = AtomicBoolean(false)
        launch {
            // Each good fix restarts the wait, so this only runs out when the signal is gone.
            goodFixes.collectLatest {
                delay(config.noFixAfterMs)
                lost.set(true)
                log.log("location", "signal_lost")
                say(NO_SIGNAL)
            }
        }
        interval.flatMapLatest(backend::updates).collect { fix ->
            if (!isUsable(fix)) {
                log.log("location", "fix_dropped", fields = mapOf("accuracy_m" to fix.accuracyM))
                return@collect
            }
            goodFixes.update { it + 1 }
            if (lost.getAndSet(false)) {
                log.log("location", "signal_back")
                say(SIGNAL_BACK)
            }
            interval.value = stationary.intervalAfter(fix)
            send(fix)
        }
    }

    override suspend fun startFix(): LocationFix? {
        if (!permitted()) {
            say(NO_PERMISSION)
            return null
        }
        val fix = fresh()?.takeIf(::isUsable)
            ?: backend.cached()?.takeIf { isUsable(it) && clock() - it.timestampMs <= config.maxCachedAgeMs }
        if (fix == null) {
            log.log("location", "no_usable_fix")
            say(NO_SIGNAL)
        }
        return fix
    }

    override suspend fun lastKnown(): LocationFix? = if (permitted()) fresh() ?: backend.cached() else null

    private suspend fun fresh(): LocationFix? = withTimeoutOrNull(config.freshFixTimeoutMs) { backend.current() }

    private fun permitted(): Boolean =
        backend.hasPermission().also { granted -> if (!granted) log.log("location", "permission_denied") }

    /** Accuracy 0 means the platform gave none, not a perfect fix. */
    private fun isUsable(fix: LocationFix) = fix.accuracyM > 0f && fix.accuracyM <= config.maxAccuracyM

    private fun say(text: String) = engine.submit(
        SpeechCandidate(
            text = text,
            source = Source.NAVIGATION,
            type = EventType.SYSTEM_NOTICE,
            timeSensitive = true
        )
    )

    companion object {
        const val NO_PERMISSION = "I can't use your location. Please allow location for this app in settings."
        const val NO_SIGNAL = "No GPS. I can't tell where you are right now. Being outside, in the open, may help."
        const val SIGNAL_BACK = "GPS is back."
    }
}
