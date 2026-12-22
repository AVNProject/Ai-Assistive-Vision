package avn.app.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsRepositoryTest {
    private val rows = MutableStateFlow(emptyMap<String, String>())
    private val dao = object : SettingsDao {
        override fun observe(name: String) = rows.map { it[name] }
        override suspend fun get(name: String) = rows.value[name]
        override suspend fun put(setting: SettingEntity) = putAll(listOf(setting))

        override suspend fun putAll(settings: List<SettingEntity>) {
            rows.value = rows.value + settings.associate { it.name to it.value }
        }
    }

    @Test
    fun defaultsAndReloadFromSameStore() = runBlocking {
        val repo = SettingsRepository(dao)
        assertEquals(AssistantSettings(), repo.settings.first())
        val changed = AssistantSettings(1.2f, "brief", false, false)
        repo.save(changed, mapOf(SettingKeys.BACKEND_URL to "https://example.invalid"))
        assertEquals(changed, SettingsRepository(dao).settings.first())
        assertEquals("https://example.invalid", dao.get(SettingKeys.BACKEND_URL))
    }

    @Test
    fun rejectsInvalidRates() {
        for (input in listOf("NaN", "0", "2.5", "invalid")) assertNull(SettingsRepository.parseRate(input))
    }
}
