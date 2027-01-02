package avn.app.core.permissions

import android.Manifest
import android.app.Application
import android.content.Intent
import android.provider.Settings
import avn.app.core.consent.ConsentGuard
import avn.app.core.consent.ConsentScope
import avn.app.core.consent.FakeConsentStore
import avn.contracts.Event
import avn.contracts.SpeechCandidate
import avn.engine.EngineInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** WS04-02: every camera permission state, the spoken next steps, and the consent gate. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CameraPermissionManagerTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val consent = FakeConsentStore(setOf(ConsentScope.CAMERA))
    private val spoken = mutableListOf<String>()
    private val engine = object : EngineInput {
        override fun submit(event: Event) = Unit

        override fun submit(candidate: SpeechCandidate) {
            spoken += candidate.text
        }
    }

    private fun manager() = CameraPermissionManager(PermissionManager(app), ConsentGuard(consent), engine)

    @Test
    fun rationaleIsSpokenThroughTheEngineAndShown() {
        val camera = manager()
        camera.explain()
        assertEquals(listOf(CameraPermissionManager.RATIONALE), spoken)
        assertEquals(CameraPermissionManager.RATIONALE, camera.message.value)
    }

    @Test
    fun grantedStartsTheCamera() {
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        val camera = manager()
        assertEquals(CameraPermissionState.GRANTED, camera.state.value)
        assertEquals(CameraPermissionState.GRANTED, camera.onRequestResult(granted = true, showRationale = false))
        var started = false
        assertTrue(camera.startCamera { started = true })
        assertTrue(started)
    }

    @Test
    fun deniedOnceSpeaksTheNextStepAndDoesNotStart() {
        shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
        val camera = manager()
        assertEquals(CameraPermissionState.DENIED, camera.onRequestResult(granted = false, showRationale = true))
        assertEquals(CameraPermissionState.DENIED.nextStep, spoken.last())
        var started = false
        assertFalse(camera.startCamera { started = true })
        assertFalse(started)
    }

    @Test
    fun permanentlyDeniedPointsToSettingsAndStaysUntilGranted() {
        shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
        val camera = manager()
        assertEquals(
            CameraPermissionState.PERMANENTLY_DENIED,
            camera.onRequestResult(granted = false, showRationale = false)
        )
        assertTrue(spoken.last().contains("open the app settings"))
        assertEquals(CameraPermissionState.PERMANENTLY_DENIED, camera.refresh())

        val intent = camera.settingsIntent()
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals("package:${app.packageName}", intent.dataString)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)

        // Back from Settings with the camera switched on.
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        assertEquals(CameraPermissionState.GRANTED, camera.refresh())
    }

    @Test
    fun noConsentBlocksTheStartAndSpeaksTheReasonEvenWithPermission() {
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        consent.revoke(ConsentScope.CAMERA)
        val camera = manager()
        var started = false
        assertFalse(camera.startCamera { started = true })
        assertFalse(started)
        assertEquals(ConsentGuard.deniedMessage(ConsentScope.CAMERA), spoken.single())
    }

    @Test
    fun silentStartSaysNothing() {
        consent.revoke(ConsentScope.CAMERA)
        assertFalse(manager().startCamera(announce = false) { })
        assertTrue(spoken.isEmpty())
    }

    @Test
    fun revokeWhileRunningIsSeenAtTheNextStartWithoutCrashing() {
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        val camera = manager()
        assertTrue(camera.startCamera { })

        shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
        var started = false
        assertFalse(camera.startCamera { started = true })
        assertFalse(started)
        assertEquals(CameraPermissionState.DENIED, camera.state.value)
        assertEquals(CameraPermissionState.DENIED.nextStep, spoken.last())
    }
}
