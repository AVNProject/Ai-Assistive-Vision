package avn.app

import avn.app.core.di.RealSeams
import avn.app.core.di.SeamsModule
import avn.app.core.service.ModuleRegistry
import avn.app.core.state.AppStateStore
import avn.app.ui.UiDeps
import avn.app.voice.RealWakeWord
import avn.app.voice.VoiceFlow
import avn.app.voice.VoiceState
import avn.app.voice.WakeStatus
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import dagger.hilt.android.testing.UninstallModules
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * WS11-06: "wakeword" in REAL_SEAMS is the whole swap from fake to real. The model files are not in this build, which
 * is also what a fresh checkout has: the engine reports it and the Debug button still starts a turn.
 */
@HiltAndroidTest
@UninstallModules(SeamsModule::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [34])
class WakeWordSeamTest {
    @get:Rule
    val hilt = HiltAndroidRule(this)

    @BindValue @JvmField
    val seams: RealSeams = RealSeams(setOf("wakeword"))

    @Inject lateinit var registry: ModuleRegistry

    @Inject lateinit var ui: UiDeps

    @Inject lateinit var flow: VoiceFlow

    @Inject lateinit var store: AppStateStore

    @Test
    fun theRealEngineIsBoundAndTheDebugButtonStillStartsATurn() = runBlocking {
        hilt.inject()
        val wake = registry.wakeWord as RealWakeWord
        flow.start()
        try {
            withTimeout(5_000) {
                wake.status.first { it == WakeStatus.MODELS_MISSING }
                while (flow.state.value == VoiceState.IDLE) {
                    ui.wakeWord.trigger()
                    kotlinx.coroutines.delay(20)
                }
                store.state.first { it.listening }
            }
            assertTrue(flow.state.value == VoiceState.LISTENING)
        } finally {
            flow.stop()
        }
    }
}
