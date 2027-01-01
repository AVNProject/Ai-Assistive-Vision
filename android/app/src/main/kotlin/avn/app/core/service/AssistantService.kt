package avn.app.core.service

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import avn.app.R
import avn.app.core.connectivity.ConnectivityMonitor
import avn.app.core.device.BatteryMonitor
import avn.app.core.device.HeadsetMonitor
import avn.app.core.logging.JsonLinesLogger
import avn.app.core.permissions.Access
import avn.app.core.permissions.PermissionManager
import avn.app.core.state.AppEvent
import avn.app.core.state.AppStateStore
import avn.app.core.state.Health
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private const val CHANNEL_ID = "assistant"
private const val NOTIFICATION_ID = 1
private const val WAKE_LOCK_TIMEOUT_MS = 60_000L

/**
 * The one long-lived component: owns the modules and keeps running with the screen off.
 * A module failure sets that module's health; it never stops this service.
 */
@AndroidEntryPoint
class AssistantService : LifecycleService() {
    @Inject lateinit var registry: ModuleRegistry

    @Inject lateinit var permissions: PermissionManager

    @Inject lateinit var connectivity: ConnectivityMonitor

    @Inject lateinit var battery: BatteryMonitor

    @Inject lateinit var headset: HeadsetMonitor

    @Inject lateinit var store: AppStateStore

    @Inject lateinit var log: JsonLinesLogger

    private var wakeLock: PowerManager.WakeLock? = null

    /** What Android currently lets this service use in the background; 0 until it is promoted. */
    private var promotedTypes = 0
    private var cameraBound = false
    private var pipelineStarted = false

    /**
     * Onboarding can grant the camera after the service started. Both the system dialog and the
     * Settings page end with an activity resume, and the app is visible then, which Android requires
     * before a running service may add the camera type.
     */
    private val permissionWatcher = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) = onAppVisible()

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

        override fun onActivityStarted(activity: Activity) = Unit

        override fun onActivityPaused(activity: Activity) = Unit

        override fun onActivityStopped(activity: Activity) = Unit

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    override fun onCreate() {
        super.onCreate()
        registry.modules.keys.forEach { store.dispatch(AppEvent.ModuleHealth(it, Health.OK)) }
        // Not started yet, so not OK: without the camera permission obstacle warnings are off.
        CAMERA_MODULES.forEach { store.dispatch(AppEvent.ModuleHealth(it, Health.DOWN)) }
        application.registerActivityLifecycleCallbacks(permissionWatcher)
        guarded("connectivity") { connectivity.start() }
        guarded("battery") { battery.start() }
        guarded("headset") { headset.start() }
        lifecycleScope.launch {
            store.state.map { it.listening }.distinctUntilChanged().collect(::holdWakeLock)
        }
        log.log("service", "created", fields = mapOf("modules" to registry.modules.size))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val types = foregroundTypes()
        if (types == 0) {
            // A typed foreground service needs at least one of its permissions; onboarding explains why.
            log.log("service", "no_permission_for_any_type")
            store.dispatch(AppEvent.ModuleHealth("service", Health.DOWN))
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            promote(types)
            log.log("service", "foreground", fields = mapOf("types" to types, "restart" to (intent == null)))
        } catch (e: Exception) {
            // Seen when the system restarts the service from the background: camera and microphone
            // types need the app to be visible. The user reopens the app to restore them.
            log.log("service", "foreground_refused", fields = mapOf("error" to e.javaClass.simpleName))
            store.dispatch(AppEvent.ModuleHealth("service", Health.DOWN))
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        application.unregisterActivityLifecycleCallbacks(permissionWatcher)
        connectivity.stop()
        battery.stop()
        headset.stop()
        holdWakeLock(false)
        log.log("service", "destroyed")
        super.onDestroy()
    }

    /** Promote first: a refused foreground start throws here and must not start the camera. */
    private fun promote(types: Int) {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), types)
        promotedTypes = types
        store.dispatch(AppEvent.ModuleHealth("service", Health.OK))
        if ((types and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0) startCamera()
    }

    /** Adds what was granted since the last promotion. A refusal keeps the running service as it is. */
    private fun onAppVisible() {
        val types = foregroundTypes()
        if (promotedTypes == 0 || types == promotedTypes) return
        try {
            promote(types)
            log.log("service", "foreground_types_changed", fields = mapOf("types" to types))
        } catch (e: Exception) {
            log.log("service", "foreground_change_refused", fields = mapOf("error" to e.javaClass.simpleName))
        }
    }

    /**
     * Bound to this service's own lifecycle, not an activity's, so the camera and the detection
     * pipeline keep running with the screen off and no activity visible -- the chest-mounted,
     * hands-free use this app is built for (android/CLAUDE.md). Each one starts once, and each one
     * reports its own failure.
     */
    private fun startCamera() {
        if (!cameraBound) {
            guarded("camera") {
                registry.frameSource.bind(this)
                cameraBound = true
                store.dispatch(AppEvent.ModuleHealth("camera", Health.OK))
            }
        }
        if (!pipelineStarted) {
            guarded("detection_pipeline") {
                registry.detectionPipeline.start(lifecycleScope)
                pipelineStarted = true
                store.dispatch(AppEvent.ModuleHealth("detection_pipeline", Health.OK))
            }
        }
    }

    private fun foregroundTypes(): Int {
        var types = 0
        if (permissions.isGranted(Access.CAMERA)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (permissions.isGranted(Access.MICROPHONE)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (permissions.isGranted(Access.LOCATION)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        return types
    }

    private fun notification(): Notification {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.service_channel),
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.service_running))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    /** Partial wake lock only while listening. Nothing sets AppState.listening until Phase 4. */
    private fun holdWakeLock(listening: Boolean) {
        if (listening) {
            val lock = wakeLock ?: getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "avn:listening")
                .also { wakeLock = it }
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        } else {
            wakeLock?.takeIf { it.isHeld }?.release()
        }
    }

    private inline fun guarded(module: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            log.log(module, "failed", fields = mapOf("error" to e.javaClass.simpleName))
            store.dispatch(AppEvent.ModuleHealth(module, Health.DOWN))
        }
    }

    companion object {
        /** Off until the camera type is granted and promoted; the keys match [ModuleRegistry.modules]. */
        private val CAMERA_MODULES = listOf("camera", "detection_pipeline")

        fun start(context: Context) =
            ContextCompat.startForegroundService(context, Intent(context, AssistantService::class.java))

        fun stop(context: Context) = context.stopService(Intent(context, AssistantService::class.java))
    }
}
