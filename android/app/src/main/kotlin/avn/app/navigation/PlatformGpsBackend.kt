package avn.app.navigation

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import avn.app.core.logging.JsonLinesLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * The phone's own fused location provider -- no network call, no API key. [LocationManager]
 * (not Play Services' FusedLocationProviderClient) so the app has no Play Services dependency.
 * Raw fixes only: filtering, rate and speech are [FusedGpsProvider]'s.
 *
 * Lint's permission check is suppressed because every call runs in [guarded], which handles the
 * SecurityException; lint cannot see that through the lambda.
 */
@SuppressLint("MissingPermission")
@Singleton
class PlatformGpsBackend @Inject constructor(
    @ApplicationContext private val context: Context,
    private val log: JsonLinesLogger
) : GpsBackend {
    private val manager = context.getSystemService(LocationManager::class.java)

    override fun hasPermission() = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

    /** A fix without an accuracy keeps 0, which [FusedGpsProvider] treats as unknown. */
    private fun Location.toFix() = LocationFix(latitude, longitude, accuracy, time)

    /** Minimum distance 0: a person standing still must still get fixes, or it looks like a lost signal. */
    override fun updates(intervalMs: Long): Flow<LocationFix> = callbackFlow {
        val listener = LocationListener { location -> trySend(location.toFix()) }
        val requested = guarded("updates_failed") {
            manager.requestLocationUpdates(
                LocationManager.FUSED_PROVIDER,
                intervalMs,
                0f,
                listener,
                context.mainLooper
            )
            true
        }
        if (requested != true) {
            close()
            return@callbackFlow
        }
        awaitClose { manager.removeUpdates(listener) }
    }

    override suspend fun current(): LocationFix? = suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        val asked = guarded("current_location_failed") {
            manager.getCurrentLocation(LocationManager.FUSED_PROVIDER, signal, context.mainExecutor) { location ->
                if (continuation.isActive) continuation.resume(location?.toFix())
            }
            true
        }
        if (asked != true && continuation.isActive) continuation.resume(null)
    }

    override fun cached(): LocationFix? =
        guarded("last_known_failed") { manager.getLastKnownLocation(LocationManager.FUSED_PROVIDER)?.toFix() }

    /** Permission can be revoked mid-call, and a phone may have no fused provider: both mean "no fix". */
    private fun <T> guarded(event: String, block: () -> T): T? = try {
        block()
    } catch (error: SecurityException) {
        log.log("location", event, fields = mapOf("error" to error.javaClass.simpleName))
        null
    } catch (error: IllegalArgumentException) {
        log.log("location", event, fields = mapOf("error" to error.javaClass.simpleName))
        null
    }
}
