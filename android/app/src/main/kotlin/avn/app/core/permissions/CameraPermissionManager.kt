package avn.app.core.permissions

import android.content.Intent
import avn.app.core.consent.ConsentCheck
import avn.app.core.consent.ConsentGuard
import avn.app.core.consent.ConsentScope
import avn.contracts.EventType
import avn.contracts.Source
import avn.contracts.SpeechCandidate
import avn.engine.EngineInput
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Camera permission as the user experiences it. Each state carries the spoken next step. */
enum class CameraPermissionState(val nextStep: String) {
    GRANTED("The camera is ready."),

    /** Not granted, and Android will still show its dialog (never asked, or denied once). */
    DENIED(
        "Without the camera I can't warn you about obstacles or read text. " +
            "Press Grant camera to be asked again."
    ),

    /** Denied with "don't ask again" (or twice): only the app's settings page can turn it on. */
    PERMANENTLY_DENIED(
        "The camera is blocked. To turn it on, open the app settings, choose Permissions, " +
            "then Camera, then Allow only while using the app. Press Open settings to go there."
    )
}

/**
 * WS04-02: the camera permission flow on top of [PermissionManager], plus the consent gate every
 * camera start goes through. Everything said is submitted to the engine (never TTS directly) and
 * mirrored in [message] so a sighted helper can read it on screen.
 */
@Singleton
class CameraPermissionManager @Inject constructor(
    private val permissions: PermissionManager,
    private val consent: ConsentGuard,
    private val engine: EngineInput
) {
    private val mutableState = MutableStateFlow(
        if (permissions.isGranted(Access.CAMERA)) CameraPermissionState.GRANTED else CameraPermissionState.DENIED
    )
    private val mutableMessage = MutableStateFlow<String?>(null)

    val state: StateFlow<CameraPermissionState> = mutableState.asStateFlow()

    /** The last sentence spoken by this flow, for the screen. */
    val message: StateFlow<String?> = mutableMessage.asStateFlow()

    /** Speak (and show) why the camera is needed. Call this before launching the system dialog. */
    fun explain() = say(RATIONALE)

    /**
     * After the system dialog. [showRationale] is `shouldShowRequestPermissionRationale(CAMERA)`
     * read right after the result: false after a denial means Android will not ask again.
     */
    fun onRequestResult(granted: Boolean, showRationale: Boolean): CameraPermissionState {
        mutableState.value = when {
            granted -> CameraPermissionState.GRANTED
            showRationale -> CameraPermissionState.DENIED
            else -> CameraPermissionState.PERMANENTLY_DENIED
        }
        say(mutableState.value.nextStep)
        return mutableState.value
    }

    /** Re-reads the permission (on resume, after Settings, or after a revoke while running). */
    fun refresh(): CameraPermissionState {
        mutableState.value = when {
            permissions.isGranted(Access.CAMERA) -> CameraPermissionState.GRANTED
            // Only a new request can tell whether Android would ask again, so keep the stronger state.
            mutableState.value == CameraPermissionState.PERMANENTLY_DENIED -> CameraPermissionState.PERMANENTLY_DENIED
            else -> CameraPermissionState.DENIED
        }
        return mutableState.value
    }

    /** Opens this app's settings page, where the camera permission is switched on by hand. */
    fun settingsIntent(): Intent = permissions.settingsIntent(Access.CAMERA)

    /**
     * Consent-gate hook (WS28-01): consent first, then permission, then [start]. Returns whether
     * [start] ran. With [announce], a refusal is spoken; silent callers (activity resume) just skip.
     */
    fun startCamera(announce: Boolean = true, start: () -> Unit): Boolean {
        val check = consent.check(ConsentScope.CAMERA)
        if (check is ConsentCheck.Denied) {
            if (announce) say(check.spokenMessage)
            return false
        }
        if (refresh() != CameraPermissionState.GRANTED) {
            if (announce) say(mutableState.value.nextStep)
            return false
        }
        start()
        return true
    }

    private fun say(text: String) {
        mutableMessage.value = text
        engine.submit(SpeechCandidate(text, Source.SYSTEM, EventType.SYSTEM_NOTICE, userRequested = true))
    }

    companion object {
        const val RATIONALE =
            "I need the camera to warn you about obstacles and to read text for you. " +
                "Pictures are never saved. Android will now ask you; choose Allow."
    }
}
