package avn.app.data

import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** Only non-secret preferences are published to the speech and engine consumers. */
data class AssistantSettings(
    val rate: Float = 1f,
    val verbosity: String = "normal",
    val haptics: Boolean = true,
    val mockMode: Boolean = true
)

class SettingsRepository @Inject constructor(private val dao: SettingsDao) {
    val settings: Flow<AssistantSettings> = combine(
        dao.observe(SettingKeys.SPEECH_RATE),
        dao.observe(VERBOSITY),
        dao.observe(HAPTICS),
        dao.observe(MOCK)
    ) { rate, verbosity, haptics, mock ->
        AssistantSettings(
            parseRate(rate) ?: 1f,
            verbosity?.takeIf { it in levels } ?: "normal",
            haptics?.toBooleanStrictOrNull() ?: true,
            mock?.toBooleanStrictOrNull() ?: true
        )
    }.distinctUntilChanged()

    suspend fun save(value: AssistantSettings, fields: Map<String, String>) {
        require(value.rate in 0.5f..2f && value.verbosity in levels)
        val entries = listOf(
            SettingEntity(SettingKeys.SPEECH_RATE, value.rate.toString()),
            SettingEntity(VERBOSITY, value.verbosity),
            SettingEntity(HAPTICS, value.haptics.toString()),
            SettingEntity(MOCK, value.mockMode.toString())
        )
        dao.putAll(entries + fields.filterKeys { it in editable }.map { SettingEntity(it.key, it.value.trim()) })
    }

    companion object {
        private const val VERBOSITY = "verbosity"
        private const val HAPTICS = "haptics"
        private const val MOCK = "mock_mode"
        private val editable = setOf(SettingKeys.BACKEND_URL, SettingKeys.API_KEY, SettingKeys.EMERGENCY_CONTACTS)
        val levels = listOf("brief", "normal", "detailed")

        fun parseRate(text: String?) = text?.toFloatOrNull()?.takeIf { it in 0.5f..2f }
    }
}
