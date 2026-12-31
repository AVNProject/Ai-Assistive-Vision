package avn.app

import avn.app.core.di.RealSeams
import avn.app.core.di.SeamsModule
import avn.app.core.service.ModuleRegistry
import avn.app.navigation.NavIntentHandler
import avn.app.ui.UiDeps
import avn.app.voice.VoiceLocalCommands
import avn.contracts.Transcript
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import dagger.hilt.android.testing.UninstallModules
import javax.inject.Inject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** WS20-10 in the app's own graph: with "intent" and "action_router" real, a typed command reaches navigation. */
@HiltAndroidTest
@UninstallModules(SeamsModule::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [34])
class VoiceCommandSeamTest {
    @get:Rule
    val hilt = HiltAndroidRule(this)

    @BindValue @JvmField
    val seams: RealSeams = RealSeams(setOf("intent", "action_router"))

    @Inject lateinit var registry: ModuleRegistry

    @Inject lateinit var ui: UiDeps

    @Test
    fun aTypedCommandGoesFromTheRulesToNavigationAndBackToTheSpeaker() = runBlocking {
        hilt.inject()
        val plan = registry.intentRouter.route(Transcript("Take me to the nearest pharmacy", 1.0, "en"))
        assertEquals("Getting directions to Nearest Pharmacy.", plan.spokenAck)
        // The fake navigation finds no route, which is the "unknown place" answer.
        registry.actionRouter.execute(plan)
        registry.intentRouter.route(Transcript("stop navigation", 1.0, "en"))
        assertEquals(
            listOf(NavIntentHandler.noRoute("nearest pharmacy"), VoiceLocalCommands.NO_NAVIGATION),
            ui.speaker.spokenTexts
        )
    }
}
