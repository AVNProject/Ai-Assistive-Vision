package avn.app.screen.notifications

import android.content.Context
import avn.app.core.logging.JsonLinesLogger
import avn.app.screen.AppNotification
import avn.app.screen.FakeNotificationSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** WS19-03/AVN-212: allowed-apps filter. Invented content only, never a real message. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppFilterTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val config = NotificationAppsConfig.load()

    private fun item(pkg: String, ongoing: Boolean = false, category: String? = null) =
        AppNotification(pkg, "Ahmed", "See you at the lecture", 1_760_000_001_000L, ongoing, category)

    private val whatsapp = item("com.whatsapp", category = "msg")
    private val sms = item("com.google.android.apps.messaging", category = "msg")

    @Test
    fun theShippedConfigAllowsOnlyWhatsAppByDefault() {
        assertEquals(setOf("com.whatsapp"), config.defaultAllowed)
        assertTrue("systemui must be a system package", "com.android.systemui" in config.systemPackages)
    }

    @Test
    fun testFilterAllowed() {
        val filter = AppFilter(InMemoryAllowedAppsStore(config.defaultAllowed), config)

        assertTrue(filter.allows(whatsapp))
        assertEquals(FilterVerdict.NOT_ALLOWED, filter.verdict(sms))
        assertEquals(FilterVerdict.NOT_ALLOWED, filter.verdict(item("com.facebook.orca")))
    }

    @Test
    fun testFilterIgnoresSystem() {
        val store = InMemoryAllowedAppsStore(config.defaultAllowed)
        val filter = AppFilter(store, config)

        assertEquals(FilterVerdict.SYSTEM, filter.verdict(item("com.android.systemui")))
        assertEquals(FilterVerdict.SYSTEM, filter.verdict(item("android")))
        // A system category from an allowed app (e.g. WhatsApp's "backup in progress") is dropped too.
        assertEquals(FilterVerdict.SYSTEM, filter.verdict(item("com.whatsapp", category = "progress")))
        assertEquals(FilterVerdict.SYSTEM, filter.verdict(item("com.whatsapp", category = "sys")))
        // Adding a system package to the list does not make it readable.
        store.allow("com.android.systemui")
        assertFalse(filter.allows(item("com.android.systemui")))
    }

    @Test
    fun ongoingItemsAreIgnoredEvenFromAnAllowedApp() {
        val filter = AppFilter(InMemoryAllowedAppsStore(config.defaultAllowed), config)

        assertEquals(FilterVerdict.ONGOING, filter.verdict(item("com.whatsapp", ongoing = true, category = "call")))
    }

    @Test
    fun theListIsEditableAndCanBeReset() {
        val store = InMemoryAllowedAppsStore(config.defaultAllowed)
        val filter = AppFilter(store, config)

        store.allow("com.google.android.apps.messaging")
        assertTrue(filter.allows(sms))
        store.disallow("com.whatsapp")
        assertFalse(filter.allows(whatsapp))
        store.reset()
        assertTrue(filter.allows(whatsapp))
        assertFalse(filter.allows(sms))
    }

    @Test
    fun thePrefsStoreKeepsEditsAndFallsBackToTheDefaults() {
        val prefs = context.getSharedPreferences("notification_apps_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val store = PrefsAllowedAppsStore(prefs, config.defaultAllowed)
        assertEquals(setOf("com.whatsapp"), store.allowed())

        store.allow("com.google.android.apps.messaging")
        store.disallow("com.whatsapp")
        // A new store over the same prefs (an app restart) sees the edited list.
        assertEquals(
            setOf("com.google.android.apps.messaging"),
            PrefsAllowedAppsStore(prefs, config.defaultAllowed).allowed()
        )
        store.reset()
        assertEquals(setOf("com.whatsapp"), store.allowed())
    }

    @Test
    fun aBrokenConfigFallsBackToWhatsAppOnly() {
        assertEquals(NotificationAppsConfig.DEFAULT, NotificationAppsConfig.load("/config/does_not_exist.json"))
        assertEquals(setOf("com.whatsapp"), NotificationAppsConfig.DEFAULT.defaultAllowed)
    }

    @Test
    fun theFilteredSourceHidesOtherAppsAndLogsCountsOnly() {
        ShadowLog.clear()
        val log = JsonLinesLogger(context)
        val fake = FakeNotificationSource(log)
        val source =
            FilteredNotificationSource(fake, AppFilter(InMemoryAllowedAppsStore(config.defaultAllowed), config), log)
        val music = item("com.spotify.music", ongoing = true, category = "transport")
        fake.load(listOf(whatsapp, sms, music, item("com.android.systemui")))

        assertEquals(listOf(whatsapp), source.pending())
        source.markRead()
        assertTrue(fake.pending().isEmpty())

        val logged = ShadowLog.getLogs().joinToString("\n") { it.msg }
        assertTrue("expected a filtered line", logged.contains("\"filtered\""))
        listOf("Ahmed", "lecture", "com.google.android.apps.messaging", "com.spotify.music").forEach {
            assertFalse("$it leaked into the log", logged.contains(it))
        }
    }
}
