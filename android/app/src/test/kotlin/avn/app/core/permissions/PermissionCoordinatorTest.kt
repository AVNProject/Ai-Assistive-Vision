package avn.app.core.permissions

import android.Manifest
import avn.app.core.consent.ConsentGuard
import avn.app.core.consent.ConsentScope
import avn.app.core.consent.FakeConsentStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionCoordinatorTest {
    private val said = mutableListOf<String>()
    private val granted = mutableSetOf<Access>()
    private val consent = FakeConsentStore(setOf(ConsentScope.CAMERA, ConsentScope.MICROPHONE))
    private val flow = PermissionCoordinator({ it in granted }, ConsentGuard(consent)) { said.add(it) }
    private val runtime = Access.entries.filter { it.permission != null }

    @Test
    fun theReasonIsSpokenBeforeTheDialogAndLocationAsksForBothLevels() {
        assertEquals(5, runtime.size)
        for (access in runtime) {
            said.clear()
            val why = flow.explain(access)
            assertEquals(NextAction.CONTINUE, why.next)
            assertTrue(why.message.startsWith(flow.rationale(access)))
            assertEquals(listOf(why.message), said)

            var keys = emptyList<String>()
            flow.request(access) { keys = it.toList() }
            assertTrue(access.permission!! in keys)
            assertEquals(if (access == Access.LOCATION) 2 else 1, keys.size)
            // Nothing is spoken while the Android dialog opens.
            assertEquals(1, said.size)
        }
    }

    @Test
    fun aGrantIsSpoken() {
        for (access in runtime) {
            val step = flow.result(access, mapOf(access.permission!! to true), canAskAgain = false)
            assertEquals(PermissionStep(access, "${access.label} granted.", NextAction.NONE), step)
            assertEquals(step.message, said.last())
        }
    }

    @Test
    fun aDenialOffersGrantWhileAndroidStillAsksAndSettingsAfterThat() {
        for (access in runtime) {
            val answers = mapOf(access.permission!! to false)
            val first = flow.result(access, answers, canAskAgain = true)
            assertEquals(NextAction.GRANT, first.next)
            assertTrue(first.message.startsWith(access.deniedSpeech))
            assertFalse("Settings" in first.message || "settings" in first.message)

            val last = flow.result(access, answers, canAskAgain = false)
            assertEquals(NextAction.OPEN_SETTINGS, last.next)
            assertTrue(last.message.startsWith(access.deniedSpeech))
            assertTrue("Open settings" in last.message)
            assertEquals(last.message, said.last())
        }
    }

    @Test
    fun approximateLocationIsItsOwnAnswer() {
        val answers = mapOf(
            Manifest.permission.ACCESS_COARSE_LOCATION to true,
            Manifest.permission.ACCESS_FINE_LOCATION to false
        )
        val first = flow.result(Access.LOCATION, answers, canAskAgain = true)
        assertEquals(NextAction.GRANT, first.next)
        assertFalse(Access.LOCATION.deniedSpeech in first.message)
        assertTrue("approximate" in first.message && "choose Precise" in first.message)

        val last = flow.result(Access.LOCATION, answers, canAskAgain = false)
        assertEquals(NextAction.OPEN_SETTINGS, last.next)
        assertTrue("approximate" in last.message && "Use precise location" in last.message)
    }

    @Test
    fun missingConsentOrExistingGrantSkipsTheDialog() {
        for ((access, scope) in listOf(
            Access.CAMERA to ConsentScope.CAMERA,
            Access.MICROPHONE to ConsentScope.MICROPHONE
        )) {
            consent.revoke(scope)
            for (step in listOf(flow.explain(access), flow.request(access) { error("unexpected launch") })) {
                assertTrue(step.message.startsWith(ConsentGuard.deniedMessage(scope)))
                assertEquals(NextAction.GRANT, step.next)
                assertEquals(step.message, said.last())
            }
        }
        granted += Access.NOTIFICATIONS
        assertEquals(NextAction.NONE, flow.explain(Access.NOTIFICATIONS).next)
        assertEquals(NextAction.NONE, flow.request(Access.NOTIFICATIONS) { error("unexpected launch") }.next)
    }

    @Test
    fun anUnavailableOrInterruptedDialogGivesASpokenFallback() {
        val failures = listOf(SecurityException(), IllegalStateException())
        val steps = failures.map { failure -> flow.request(Access.SMS) { throw failure } } +
            flow.result(Access.SMS, emptyMap(), canAskAgain = false)
        for (step in steps) {
            assertTrue(step.message.startsWith(Access.SMS.deniedSpeech))
            assertEquals(NextAction.GRANT, step.next)
        }
        assertEquals(steps.map { it.message }, said)
    }

    @Test
    fun aGrantInSettingsIsConfirmedOnceWhenTheAppComesBack() {
        val denied = flow.result(Access.CAMERA, mapOf(Manifest.permission.CAMERA to false), canAskAgain = false)
        said.clear()
        assertSame(denied, flow.refresh(denied))
        assertTrue(said.isEmpty())

        granted += Access.CAMERA
        val confirmed = flow.refresh(denied)
        assertEquals(NextAction.NONE, confirmed.next)
        assertSame(confirmed, flow.refresh(confirmed))
        assertEquals(listOf("Camera granted."), said)
    }
}
