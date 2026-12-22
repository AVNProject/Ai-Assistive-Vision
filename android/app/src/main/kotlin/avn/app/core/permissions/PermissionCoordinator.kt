package avn.app.core.permissions

import android.Manifest
import avn.app.core.consent.ConsentScope
import avn.app.core.consent.ConsentStore

/** WS03-07. A system permission never substitutes for the user's AVN consent. */
class PermissionCoordinator(
    private val granted: (Access) -> Boolean,
    private val consent: ConsentStore,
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

    fun request(access: Access, launch: (Array<String>) -> Unit): String {
        val permission = access.permission ?: return access.label
        if (granted(access)) return "${access.label} already granted."
        val scope = when (access) {
            Access.CAMERA -> ConsentScope.CAMERA
            Access.MICROPHONE -> ConsentScope.MICROPHONE
            else -> null
        }
        if (scope != null && !consent.isGranted(scope)) {
            return "Enable ${access.label} in Consent first.".also(speak)
        }
        val permissions = if (access == Access.LOCATION) {
            arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, permission)
        } else {
            arrayOf(permission)
        }
        val message = rationale(access)
        speak(message)
        return try {
            launch(permissions)
            message
        } catch (_: IllegalStateException) {
            result(access, false)
        } catch (_: SecurityException) {
            result(access, false)
        }
    }

    fun result(access: Access, approved: Boolean): String =
        if (approved) "${access.label} granted." else access.deniedSpeech.also(speak)
}
