package avn.app.ui

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import avn.app.core.di.RealSeams
import avn.app.core.di.SeamsModule
import avn.app.voice.FakeSpeaker
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import dagger.hilt.android.testing.UninstallModules
import javax.inject.Inject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** WS03-07: the onboarding buttons drive the real Android request, its answers, and the way to Settings. */
@HiltAndroidTest
@UninstallModules(SeamsModule::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [34])
class OnboardingPermissionsTest {
    @get:Rule
    val hilt = HiltAndroidRule(this)

    @BindValue @JvmField
    val seams: RealSeams = RealSeams.ALL_FAKES

    @Inject lateinit var speaker: FakeSpeaker

    private val app: Application = RuntimeEnvironment.getApplication()
    private lateinit var screen: ActivityController<MainActivity>

    @Before
    fun setUp() {
        hilt.inject()
        screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun aDeniedLocationOffersSettingsAndComingBackWithAGrantIsSpoken() {
        pressGrant("Precise location")
        assertTrue(lastSpoken().contains("Press Continue"))
        assertNull("the dialog waits for Continue", shadowOf(screen.get()).lastRequestedPermission)

        press("Continue")
        val request = shadowOf(screen.get()).lastRequestedPermission
        assertArrayEquals(
            arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION),
            request.requestedPermissions
        )

        // "Approximate", and Android will not show the dialog again.
        answer(request.requestCode, request.requestedPermissions, listOf(true, false))
        assertTrue(lastSpoken().contains("Only approximate location is allowed"))

        press("Open settings")
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(app).nextStartedActivity.action)

        screen.pause()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        screen.resume()
        ShadowLooper.idleMainLooper()
        assertEquals("Precise location granted.", lastSpoken())
        assertFalse(texts().contains("Open settings"))
    }

    private fun answer(code: Int, permissions: Array<String>, granted: List<Boolean>) {
        val results = granted.map { if (it) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED }
        screen.get().onRequestPermissionsResult(code, permissions, results.toIntArray())
        ShadowLooper.idleMainLooper()
    }

    private fun lastSpoken() = speaker.spoken.value.last().text

    private fun texts() = nodes().mapNotNull(::text)

    private fun press(label: String) = click(nodes().first { text(it) == label && it.isButton() })

    /** The Grant button that follows [access] on the screen. */
    private fun pressGrant(access: String) =
        click(nodes().dropWhile { text(it) != "$access: missing" }.first { text(it) == "Grant" && it.isButton() })

    private fun click(button: SemanticsNode) {
        button.config[SemanticsActions.OnClick].action!!.invoke()
        ShadowLooper.idleMainLooper()
    }

    private fun SemanticsNode.isButton() = config.getOrNull(SemanticsActions.OnClick) != null

    private fun text(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("")

    private fun nodes(): List<SemanticsNode> = compose(screen.get().window.decorView)!!.semanticsOwner
        .getAllSemanticsNodes(mergingEnabled = true)
        .sortedWith(compareBy({ it.positionInRoot.y }, { it.positionInRoot.x }))

    private fun compose(view: View): ViewRootForTest? = view as? ViewRootForTest
        ?: (view as? ViewGroup)?.let { group ->
            (0 until group.childCount).firstNotNullOfOrNull { compose(group.getChildAt(it)) }
        }
}
