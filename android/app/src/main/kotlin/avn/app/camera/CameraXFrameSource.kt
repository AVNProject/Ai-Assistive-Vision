package avn.app.camera

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import avn.app.core.consent.ConsentCheck
import avn.app.core.consent.ConsentGuard
import avn.app.core.consent.ConsentScope
import avn.app.core.logging.JsonLinesLogger
import avn.app.core.state.AppEvent
import avn.app.core.state.AppStateStore
import avn.app.core.state.Health
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.Executor
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Live CameraX capture (WS-04/WS05-09). [frames] is the continuous analyzer stream the hazard
 * pipeline consumes; [captureStill] is the separate, on-demand single shot the OCR and the debug
 * "detect objects" screen use. CameraX replaces the *whole* bound use-case set on every
 * [ProcessCameraProvider.bindToLifecycle] call, so both use cases are tracked here and [rebind]
 * re-binds whichever of them currently exist, in whatever order [bind] and [frames] happen to be
 * called or torn down.
 */
@Singleton
class CameraXFrameSource @Inject constructor(
    @ApplicationContext private val context: Context,
    private val log: JsonLinesLogger,
    private val consent: ConsentGuard,
    private val store: AppStateStore
) : FrameSource {
    @Volatile private var imageCapture: ImageCapture? = null

    @Volatile private var imageAnalysis: ImageAnalysis? = null

    @Volatile private var cameraProvider: ProcessCameraProvider? = null

    @Volatile private var boundLifecycleOwner: LifecycleOwner? = null
    private val callbackExecutor: Executor = ContextCompat.getMainExecutor(context)

    private val owners = CameraOwners<LifecycleOwner>()
    private val power = context.getSystemService(PowerManager::class.java)
    private var watching = false
    private var generation = 0L
    private var observed: androidx.lifecycle.LiveData<CameraState>? = null
    private val health = Observer<CameraState> { state ->
        if (state.error != null) report(Health.DEGRADED)
        if (state.type == CameraState.Type.OPEN && state.error == null) report(Health.OK)
    }
    private val thermal = PowerManager.OnThermalStatusChangedListener { status ->
        selectOwner(status >= PowerManager.THERMAL_STATUS_CRITICAL)
    }
    private val lifecycle = object : DefaultLifecycleObserver {
        override fun onPause(owner: LifecycleOwner) {
            if (owner is Activity) release(owner)
        }

        override fun onDestroy(owner: LifecycleOwner) = release(owner)
    }

    private fun report(value: Health) = store.dispatch(AppEvent.ModuleHealth("camera", value))

    private fun release(owner: LifecycleOwner) {
        owner.lifecycle.removeObserver(lifecycle)
        owners.remove(owner)
        if (owners.active(false) == null && watching) {
            power?.removeThermalStatusListener(thermal)
            watching = false
        }
        selectOwner()
    }

    private fun selectOwner(
        paused: Boolean = (power?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_CRITICAL
    ) {
        val allowed = consent.check(ConsentScope.CAMERA) is ConsentCheck.Allowed
        val next = owners.active(paused || !allowed)
        if (next === boundLifecycleOwner && (next == null || imageCapture != null)) return
        generation++
        boundLifecycleOwner = next
        imageCapture = null
        observed?.removeObserver(health)
        observed = null
        cameraProvider?.unbindAll()
        if (paused) report(Health.DEGRADED)
        if (next != null) open(next, generation)
    }

    override fun bind(lifecycleOwner: LifecycleOwner) {
        if (lifecycleOwner.lifecycle.currentState == Lifecycle.State.DESTROYED) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (!watching && power != null) {
            power.addThermalStatusListener(callbackExecutor, thermal)
            watching = true
        }
        owners.add(lifecycleOwner, lifecycleOwner is Activity)
        lifecycleOwner.lifecycle.addObserver(lifecycle)
        selectOwner()
        (lifecycleOwner as? Activity)?.display?.rotation?.let {
            imageCapture?.targetRotation = it
            imageAnalysis?.targetRotation = it
        }
    }

    private fun open(lifecycleOwner: LifecycleOwner, token: Long) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            if (token != generation) return@addListener
            if (consent.check(ConsentScope.CAMERA) is ConsentCheck.Denied) {
                selectOwner()
                return@addListener
            }
            runCatching {
                cameraProvider = providerFuture.get()
                imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setTargetRotation((lifecycleOwner as? Activity)?.display?.rotation ?: Surface.ROTATION_0)
                    .build()
                rebind()
                log.log("camera", "camerax_bound")
            }.onFailure { error ->
                imageCapture = null
                report(Health.DEGRADED)
                log.log("camera", "camerax_bind_failed", fields = mapOf("error" to error.javaClass.simpleName))
            }
        }, callbackExecutor)
    }

    /**
     * Drop-oldest (android/CLAUDE.md architecture rule 3): [ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST]
     * means a frame CameraX cannot hand to a still-busy analyzer is discarded, never queued -- a
     * slow consumer (detector inference) never back-pressures the camera.
     */
    override fun frames(): Flow<Frame> = callbackFlow {
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(callbackExecutor) { image ->
            if (consent.check(ConsentScope.CAMERA) is ConsentCheck.Denied) {
                image.close()
                selectOwner()
                return@setAnalyzer
            }
            val frame = try {
                Frame(
                    bitmap = image.toBitmap(),
                    rotationDegrees = image.imageInfo.rotationDegrees,
                    timestampMs = System.currentTimeMillis()
                )
            } catch (error: Exception) {
                log.log("camera", "frame_conversion_failed", fields = mapOf("error" to error.javaClass.simpleName))
                null
            } finally {
                image.close()
            }
            if (frame != null && (imageCapture == null || imageAnalysis !== analysis || trySend(frame).isFailure)) {
                frame.bitmap?.recycle()
            }
        }
        imageAnalysis = analysis
        callbackExecutor.execute { rebind() }
        awaitClose {
            analysis.clearAnalyzer()
            callbackExecutor.execute {
                if (imageAnalysis === analysis) {
                    imageAnalysis = null
                    rebind()
                }
            }
        }
    }.conflate()

    /** Must only run on [callbackExecutor] (the main thread) -- CameraX binding is not thread-safe. */
    private fun rebind() {
        val provider = cameraProvider ?: return
        val owner = boundLifecycleOwner ?: return
        if (imageCapture == null) return
        val useCases: Array<UseCase> = listOfNotNull(imageCapture, imageAnalysis).toTypedArray()
        provider.unbindAll()
        if (useCases.isEmpty()) return
        runCatching {
            observed?.removeObserver(health)
            val camera = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, *useCases)
            observed = camera.cameraInfo.cameraState
            observed?.observe(owner, health)
        }.onFailure { error ->
            report(Health.DEGRADED)
            imageCapture = null
            log.log("camera", "camerax_rebind_failed", fields = mapOf("error" to error.javaClass.simpleName))
        }
    }

    override suspend fun captureStill(): Frame? {
        if (consent.check(ConsentScope.CAMERA) is ConsentCheck.Denied) return null
        val capture = imageCapture ?: return null
        return suspendCancellableCoroutine { continuation ->
            capture.takePicture(
                callbackExecutor,
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val frame = try {
                            Frame(
                                bitmap = image.toBitmap(),
                                rotationDegrees = image.imageInfo.rotationDegrees,
                                timestampMs = System.currentTimeMillis()
                            )
                        } catch (error: Exception) {
                            log.log(
                                "camera",
                                "frame_conversion_failed",
                                fields = mapOf(
                                    "error" to error.javaClass.simpleName
                                )
                            )
                            null
                        } finally {
                            image.close()
                        }
                        if (continuation.isActive &&
                            imageCapture === capture &&
                            consent.check(ConsentScope.CAMERA) is ConsentCheck.Allowed
                        ) {
                            continuation.resume(frame)
                        } else {
                            frame?.bitmap?.recycle()
                            if (continuation.isActive) continuation.resume(null)
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        log.log("camera", "capture_failed", fields = mapOf("error" to exception.imageCaptureError))
                        if (continuation.isActive) continuation.resume(null)
                    }
                }
            )
        }
    }
}
