package avn.app.screen.notifications

import android.content.SharedPreferences
import avn.app.core.logging.JsonLinesLogger
import avn.app.screen.AppNotification
import avn.app.screen.NotificationSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** WS19-03 settings from `config/notification_apps.json`. Package names only, never content. */
data class NotificationAppsConfig(
    val defaultAllowed: Set<String>,
    val systemPackages: Set<String>,
    val ignoredCategories: Set<String>
) {
    companion object {
        /** The fail-soft fallback: WhatsApp only, the usual system packages and categories dropped. */
        val DEFAULT = NotificationAppsConfig(
            defaultAllowed = setOf("com.whatsapp"),
            systemPackages = setOf("android", "com.android.systemui", "com.android.phone", "avn.app"),
            ignoredCategories = setOf("sys", "service", "progress", "transport", "status")
        )

        fun load(resourcePath: String = "/config/notification_apps.json"): NotificationAppsConfig {
            val text = NotificationAppsConfig::class.java.getResourceAsStream(resourcePath)
                ?.bufferedReader()
                ?.use { it.readText() }
                ?: return DEFAULT
            return runCatching { parse(text) }.getOrDefault(DEFAULT)
        }

        fun parse(json: String): NotificationAppsConfig {
            val values = Json.parseToJsonElement(json).jsonObject
            fun set(key: String) = values.getValue(key).jsonArray.map { it.jsonPrimitive.content.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
            return NotificationAppsConfig(set("defaultAllowed"), set("systemPackages"), set("ignoredCategories"))
        }
    }
}

/** The user's list of apps whose notifications may be read. Editable at runtime. */
interface AllowedAppsStore {
    fun allowed(): Set<String>

    fun allow(packageName: String)

    fun disallow(packageName: String)

    /** Back to the config's default list. */
    fun reset()
}

/** In memory; for tests and until a settings screen exists. */
class InMemoryAllowedAppsStore(private val defaults: Set<String>) : AllowedAppsStore {
    private val apps = defaults.toMutableSet()

    @Synchronized
    override fun allowed(): Set<String> = apps.toSet()

    @Synchronized
    override fun allow(packageName: String) {
        apps += packageName.trim()
    }

    @Synchronized
    override fun disallow(packageName: String) {
        apps -= packageName.trim()
    }

    @Synchronized
    override fun reset() {
        apps.clear()
        apps += defaults
    }
}

/**
 * Stores the list in SharedPreferences (package names only). Until the user edits it, the config's
 * default list applies, so a config change reaches installs that never touched the setting.
 */
class PrefsAllowedAppsStore(private val prefs: SharedPreferences, private val defaults: Set<String>) :
    AllowedAppsStore {
    override fun allowed(): Set<String> = prefs.getStringSet(KEY, null)?.toSet() ?: defaults

    override fun allow(packageName: String) = save(allowed() + packageName.trim())

    override fun disallow(packageName: String) = save(allowed() - packageName.trim())

    override fun reset() = prefs.edit().remove(KEY).apply()

    private fun save(apps: Set<String>) = prefs.edit().putStringSet(
        KEY,
        apps.filter {
            it.isNotEmpty()
        }.toSet()
    ).apply()

    private companion object {
        const val KEY = "allowed_apps"
    }
}

/** Why [AppFilter] dropped an item; logged as a count per reason, never with the package or content. */
enum class FilterVerdict { READ, NOT_ALLOWED, SYSTEM, ONGOING }

/**
 * WS19-03: only notifications from allowed apps are read aloud. Ongoing items (music, calls,
 * downloads) and system items are dropped even from an allowed app; system packages are dropped
 * even if someone adds them to the list.
 */
class AppFilter(
    private val store: AllowedAppsStore,
    private val config: NotificationAppsConfig = NotificationAppsConfig.load()
) {
    fun verdict(item: AppNotification): FilterVerdict = when {
        item.packageName in config.systemPackages -> FilterVerdict.SYSTEM
        item.category != null && item.category in config.ignoredCategories -> FilterVerdict.SYSTEM
        item.ongoing -> FilterVerdict.ONGOING
        item.packageName !in store.allowed() -> FilterVerdict.NOT_ALLOWED
        else -> FilterVerdict.READ
    }

    fun allows(item: AppNotification): Boolean = verdict(item) == FilterVerdict.READ
}

/** Wraps a [NotificationSource] so callers only ever see allowed items. Logs counts only. */
class FilteredNotificationSource(
    private val source: NotificationSource,
    private val filter: AppFilter,
    private val log: JsonLinesLogger? = null
) : NotificationSource {
    override fun pending(): List<AppNotification> {
        val items = source.pending()
        val verdicts = items.map(filter::verdict)
        val dropped = verdicts.filter { it != FilterVerdict.READ }
        if (dropped.isNotEmpty()) {
            log?.log(
                "notifications",
                "filtered",
                fields = mapOf("kept" to items.size - dropped.size) +
                    dropped.groupingBy { it.name.lowercase() }.eachCount()
            )
        }
        return items.filterIndexed { index, _ -> verdicts[index] == FilterVerdict.READ }
    }

    override fun markRead() = source.markRead()
}
