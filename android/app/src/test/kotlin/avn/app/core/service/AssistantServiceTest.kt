package avn.app.core.service

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.Service
import android.content.pm.ServiceInfo
import avn.app.camera.FakeFrameSource
import avn.app.core.di.RealSeams
import avn.app.core.di.SeamsModule
import avn.app.core.state.AppStateStore
import avn.app.core.state.Health
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import dagger.hilt.android.testing.UninstallModules
import javax.inject.Inject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** WS03-10: when the service starts the camera and the warning loop, and what health says meanwhile. */
@HiltAndroidTest
@UninstallModules(SeamsModule::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [34])
class AssistantServiceTest {
    @get:Rule
    val hilt = HiltAndroidRule(this)

    @BindValue @JvmField
    val seams: RealSeams = RealSeams.ALL_FAKES

    @Inject lateinit var camera: FakeFrameSource

    @Inject lateinit var store: AppStateStore

    private val app: Application = RuntimeEnvironment.getApplication()
    private lateinit var service: ServiceController<AssistantService>
    private var stopped = false

    @Before
    fun setUp() {
        hilt.inject()
        service = Robolectric.buildService(AssistantService::class.java)
    }

    @After
    fun tearDown() = stop()

    @Test
    fun cameraGrantedAfterTheStartStartsOneWarningLoop() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        service.create().startCommand(0, 1)
        assertCamera(binds = 0, loops = 0, Health.DOWN)
        assertEquals(Health.OK, health("service"))

        // The system dialog closes: the permission is there and the activity resumes.
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        val screen = Robolectric.buildActivity(Activity::class.java).setup()
        assertCamera(binds = 1, loops = 1, Health.OK)
        assertSame(service.get(), camera.owners.single())
        // Without the camera type Android stops the camera once the app is no longer visible.
        val types = service.get().foregroundServiceType
        assertTrue(types and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA != 0)

        screen.pause().resume()
        service.startCommand(0, 2)
        assertCamera(binds = 1, loops = 1, Health.OK)
    }

    @Test
    fun startingTwiceKeepsOneWarningLoopAndStoppingEndsIt() {
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        service.create().startCommand(0, 1).startCommand(0, 2)
        assertCamera(binds = 1, loops = 1, Health.OK)

        stop()
        ShadowLooper.idleMainLooper()
        assertEquals(0, camera.loops)
        // A resume after the stop must not bring the camera back.
        Robolectric.buildActivity(Activity::class.java).setup()
        ShadowLooper.idleMainLooper()
        assertEquals(1, camera.owners.size)
    }

    @Test
    fun aPipelineFailureIsReportedAsThePipelineAndIsTriedAgain() {
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        camera.framesFailure = IllegalStateException("no stream")
        service.create().startCommand(0, 1)
        assertEquals(Health.OK, health("camera"))
        assertEquals(Health.DOWN, health("detection_pipeline"))
        assertEquals(Health.OK, health("service"))

        camera.framesFailure = null
        service.startCommand(0, 2)
        assertCamera(binds = 1, loops = 1, Health.OK)
    }

    @Test
    fun noPermissionStopsTheServiceAndNeverStartsTheCamera() {
        service.create()
        assertEquals(Service.START_NOT_STICKY, service.get().onStartCommand(null, 0, 1))
        assertTrue(shadowOf(service.get() as Service).isStoppedBySelf)
        assertCamera(binds = 0, loops = 0, Health.DOWN)
        assertEquals(Health.DOWN, health("service"))
    }

    @Test
    fun refusedForegroundStartNeverStartsTheCamera() {
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        service.create()
        shadowOf(service.get() as Service).setThrowInStartForeground(SecurityException("refused"))
        assertEquals(Service.START_NOT_STICKY, service.get().onStartCommand(null, 0, 1))
        assertTrue(shadowOf(service.get() as Service).isStoppedBySelf)
        assertCamera(binds = 0, loops = 0, Health.DOWN)
    }

    @Test
    fun refusedCameraTypeKeepsTheRunningServiceAndIsTriedAgain() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        service.create().startCommand(0, 1)
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        shadowOf(service.get() as Service).setThrowInStartForeground(SecurityException("refused"))
        val screen = Robolectric.buildActivity(Activity::class.java).setup()
        assertEquals(false, shadowOf(service.get() as Service).isStoppedBySelf)
        assertCamera(binds = 0, loops = 0, Health.DOWN)

        shadowOf(service.get() as Service).setThrowInStartForeground(null)
        screen.pause().resume()
        assertCamera(binds = 1, loops = 1, Health.OK)
    }

    private fun stop() {
        if (!stopped) service.destroy()
        stopped = true
    }

    private fun health(module: String) = store.state.value.moduleHealth[module]

    private fun assertCamera(binds: Int, loops: Int, health: Health) {
        ShadowLooper.idleMainLooper()
        assertEquals("camera binds", binds, camera.owners.size)
        assertEquals("frame loops", loops, camera.loops)
        assertEquals(health, health("camera"))
        assertEquals(health, health("detection_pipeline"))
    }
}
