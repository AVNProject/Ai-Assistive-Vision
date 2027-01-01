package avn.app.core.permissions

import android.Manifest
import avn.app.core.consent.ConsentCheck
import avn.app.core.consent.ConsentGuard
import avn.app.core.consent.ConsentScope
import java.io.Serializable

/** The button a permission offers after a [PermissionStep]. */
enum class NextAction { GRANT, CONTINUE, OPEN_SETTINGS, NONE }

/** One step of the flow: what was said (and is shown for a helper), and what the user can do next. */
data class PermissionStep(val access: Access, val message: String, val next: NextAction) : Serializable

/**
 * WS03-07. Grant speaks why, Continue opens the Android dialog (so the two never talk over each
 * other), and every answer is spoken with its next step. A system permission never substitutes for
 * the user's AVN consent.
 */
class PermissionCoordinator(
    private val granted: (Access) -> Boolean,
    private val consent: ConsentGuard,
    private val speak: (String) -> Unit
) {
    fun rationale(access: Access): String = when (access) {
        Access.CAMERA -> "Use the camera for obstacle warnings and reading text."
        Access.MICROPHONE -> "Use the microphone for wake words and voice commands."
        Access.LOCATION -> "Use precise location for directions and emergency location sharing."
        Access.SMS -> "Send a text to the emergency contact during SOS."
        Access.NOTIFICATIONS -> "Show a notification while the assistant runs."
        else -> access.label
    }

    /** Grant was pressed: say why, and wait for Continue. */
    fun explain(access: Access): PermissionStep = blocked(access) ?: say(
        access,
        "${rationale(access)} Press Continue and Android will ask you." +
            if (access == Access.LOCATION) " Keep Precise selected." else "",
        NextAction.CONTINUE
    )

    /** Continue was pressed: [launch] opens the dialog, and [result] gets its answer. */
    fun request(access: Access, launch: (Array<String>) -> Unit): PermissionStep {
        blocked(access)?.let { return it }
        val permission = access.permission ?: return PermissionStep(access, access.label, NextAction.NONE)
        val permissions = if (access == Access.LOCATION) {
            arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, permission)
        } else {
            arrayOf(permission)
        }
        return try {
            launch(permissions)
            PermissionStep(access, rationale(access), NextAction.CONTINUE)
        } catch (_: IllegalStateException) {
            result(access, emptyMap(), canAskAgain = true)
        } catch (_: SecurityException) {
            result(access, emptyMap(), canAskAgain = true)
        }
    }

    /**
     * The dialog closed. [canAskAgain] is `shouldShowRequestPermissionRationale` read right after
     * it. False means Android may stay silent the next time, so Settings is offered as well. An
     * empty [answers] means the dialog was interrupted, not refused.
     */
    fun result(access: Access, answers: Map<String, Boolean>, canAskAgain: Boolean): PermissionStep {
        if (answers[access.permission] == true) return confirmed(access)
        val approximate =
            access == Access.LOCATION && answers[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        val problem = if (approximate) APPROXIMATE_ONLY else access.deniedSpeech
        return if (canAskAgain || answers.isEmpty()) {
            val again = if (approximate) "Press Grant again and choose Precise." else "Press Grant to be asked again."
            say(access, "$problem $again", NextAction.GRANT)
        } else {
            say(
                access,
                "$problem If Android does not ask again, press Open settings, " +
                    "choose Permissions, then ${settingsName(access)}.",
                NextAction.OPEN_SETTINGS
            )
        }
    }

    /** The app is visible again: a permission switched on in Settings is confirmed out loud, once. */
    fun refresh(step: PermissionStep): PermissionStep {
        val nowGranted = step.next != NextAction.NONE && granted(step.access)
        return if (nowGranted) confirmed(step.access) else step
    }

    private fun confirmed(access: Access) = say(access, "${access.label} granted.", NextAction.NONE)

    private fun blocked(access: Access): PermissionStep? {
        if (granted(access)) return say(access, "${access.label} already granted.", NextAction.NONE)
        val scope = when (access) {
            Access.CAMERA -> ConsentScope.CAMERA
            Access.MICROPHONE -> ConsentScope.MICROPHONE
            else -> return null
        }
        return when (val check = consent.check(scope)) {
            ConsentCheck.Allowed -> null
            is ConsentCheck.Denied -> say(
                access,
                "${check.spokenMessage} Turn it on under Consent, then press Grant.",
                NextAction.GRANT
            )
        }
    }

    /** The name on the Android permissions page, which is not always [Access.label]. */
    private fun settingsName(access: Access): String = when (access) {
        Access.LOCATION -> "Location, and turn on Use precise location"
        Access.SMS -> "SMS"
        else -> access.label
    }

    private fun say(access: Access, message: String, next: NextAction): PermissionStep {
        speak(message)
        return PermissionStep(access, message, next)
    }

    private companion object {
        const val APPROXIMATE_ONLY =
            "Only approximate location is allowed. I need precise location to guide you and for S O S."
    }
}
