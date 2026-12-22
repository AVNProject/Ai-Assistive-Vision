package avn.app.core.permissions

import avn.app.core.consent.ConsentScope
import avn.app.core.consent.ConsentStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionCoordinatorTest {
    private val said = mutableListOf<String>()
    private var allowed = true
    private val consent = object : ConsentStore {
        override fun isGranted(scope: ConsentScope) = allowed
    }
    private val flow = PermissionCoordinator({ false }, consent) { said.add(it) }

    @Test
    fun allFiveRequestsExplainDenialAndLocationRequestsBothLevels() {
        val runtime = Access.entries.filter { it.permission != null }
        assertEquals(5, runtime.size)
        for (access in runtime) {
            var keys = emptyList<String>()
            flow.request(access) { keys = it.toList() }
            assertTrue(access.permission!! in keys)
            assertEquals(if (access == Access.LOCATION) 2 else 1, keys.size)
            assertEquals(flow.rationale(access), said.last())
            assertEquals(access.deniedSpeech, flow.result(access, false))
            assertEquals(access.deniedSpeech, said.last())
        }
    }

    @Test
    fun missingConsentOrExistingGrantSkipsDialog() {
        allowed = false
        for (access in listOf(Access.CAMERA, Access.MICROPHONE)) {
            assertTrue(flow.request(access) { error("unexpected launch") }.contains("Consent"))
        }
        PermissionCoordinator({ true }, consent) {}.request(Access.NOTIFICATIONS) { error("unexpected launch") }
    }

    @Test
    fun unavailableDialogGivesSpokenFallback() {
        assertEquals(Access.SMS.deniedSpeech, flow.request(Access.SMS) { throw SecurityException() })
        assertEquals(Access.SMS.deniedSpeech, said.last())
    }
}
