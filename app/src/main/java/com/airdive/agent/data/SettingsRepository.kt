package com.airdive.agent.data

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.airdive.agent.model.AgentMode
import com.airdive.agent.model.AgentSettings
import com.airdive.agent.model.ProviderType
import com.airdive.agent.model.SpeedPreset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "airdive_settings")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val PROVIDER = stringPreferencesKey("provider")
        val API_KEY = stringPreferencesKey("api_key_enc")
        val OPENAI_API_KEY = stringPreferencesKey("openai_api_key_enc")
        val MODEL_NAME = stringPreferencesKey("model_name")
        val OPENAI_BASE_URL = stringPreferencesKey("openai_base_url")
        val OPENAI_MODEL_NAME = stringPreferencesKey("openai_model_name")
        val AGENT_MODE = stringPreferencesKey("agent_mode")
        val SPEED_PRESET = stringPreferencesKey("speed_preset")
        val SPEAK_REPLIES = booleanPreferencesKey("speak_replies")
        // Not "continuous_listen": that key holds the old default, off, for everyone who saved any setting.
        val CONTINUOUS_LISTEN = booleanPreferencesKey("hands_free")
        val CONFIRM_SENSITIVE = booleanPreferencesKey("confirm_sensitive")
        val USE_SET_OF_MARK = booleanPreferencesKey("use_set_of_mark")
        val CUSTOM_INSTRUCTIONS = stringPreferencesKey("custom_instructions")
        val MAX_STEPS = intPreferencesKey("max_steps")
        val MIC_SOUND = booleanPreferencesKey("mic_sound")
        val VOICE_LANGUAGE = stringPreferencesKey("voice_language")
    }

    val settingsFlow: Flow<AgentSettings> = context.dataStore.data.map(::read)

    suspend fun current(): AgentSettings = settingsFlow.first()

    /**
     * Applies [transform] to the stored settings in one transaction, so quick successive
     * edits (typing in a field, dragging a slider) never overwrite each other.
     */
    suspend fun update(transform: (AgentSettings) -> AgentSettings) {
        context.dataStore.edit { prefs ->
            val before = read(prefs)
            write(prefs, before, transform(before))
        }
    }

    private fun read(prefs: Preferences): AgentSettings {
        val defaults = AgentSettings()
        val provider = prefs[Keys.PROVIDER]
            ?.let { runCatching { ProviderType.valueOf(it) }.getOrNull() }
            ?: defaults.provider
        // v1.0 kept one key for both providers. It belongs to whichever provider was selected.
        val storedKey = ApiKeyCipher.decrypt(prefs[Keys.API_KEY].orEmpty())
        val isLegacyStore = Keys.OPENAI_API_KEY !in prefs
        val legacyOpenAi = isLegacyStore && provider == ProviderType.OPENAI_COMPATIBLE

        return AgentSettings(
            provider = provider,
            apiKey = if (legacyOpenAi) "" else storedKey,
            openAiApiKey = when {
                legacyOpenAi -> storedKey
                else -> ApiKeyCipher.decrypt(prefs[Keys.OPENAI_API_KEY].orEmpty())
            },
            modelName = prefs[Keys.MODEL_NAME] ?: defaults.modelName,
            openAiBaseUrl = prefs[Keys.OPENAI_BASE_URL] ?: defaults.openAiBaseUrl,
            openAiModelName = prefs[Keys.OPENAI_MODEL_NAME] ?: defaults.openAiModelName,
            mode = prefs[Keys.AGENT_MODE]
                ?.let { runCatching { AgentMode.valueOf(it) }.getOrNull() }
                ?: defaults.mode,
            speedPreset = prefs[Keys.SPEED_PRESET]
                ?.let { runCatching { SpeedPreset.valueOf(it) }.getOrNull() }
                ?: defaults.speedPreset,
            speakReplies = prefs[Keys.SPEAK_REPLIES] ?: defaults.speakReplies,
            continuousListen = prefs[Keys.CONTINUOUS_LISTEN] ?: defaults.continuousListen,
            confirmSensitiveActions = prefs[Keys.CONFIRM_SENSITIVE] ?: defaults.confirmSensitiveActions,
            useSetOfMark = prefs[Keys.USE_SET_OF_MARK] ?: defaults.useSetOfMark,
            customInstructions = prefs[Keys.CUSTOM_INSTRUCTIONS].orEmpty(),
            maxStepsPerTurn = (prefs[Keys.MAX_STEPS] ?: defaults.maxStepsPerTurn).coerceIn(3, 40),
            voiceLanguages = prefs[Keys.VOICE_LANGUAGE].orEmpty().split(',').filter { it.isNotBlank() },
            micSound = prefs[Keys.MIC_SOUND] ?: defaults.micSound
        )
    }

    private fun write(prefs: MutablePreferences, before: AgentSettings, updated: AgentSettings) {
        prefs[Keys.PROVIDER] = updated.provider.name
        val migrating = Keys.OPENAI_API_KEY !in prefs
        if (migrating || updated.apiKey != before.apiKey) {
            prefs[Keys.API_KEY] = ApiKeyCipher.encrypt(updated.apiKey.trim())
        }
        if (migrating || updated.openAiApiKey != before.openAiApiKey) {
            prefs[Keys.OPENAI_API_KEY] = ApiKeyCipher.encrypt(updated.openAiApiKey.trim())
        }
        prefs[Keys.MODEL_NAME] = updated.modelName.trim()
        prefs[Keys.OPENAI_BASE_URL] = updated.openAiBaseUrl.trim()
        prefs[Keys.OPENAI_MODEL_NAME] = updated.openAiModelName.trim()
        prefs[Keys.AGENT_MODE] = updated.mode.name
        prefs[Keys.SPEED_PRESET] = updated.speedPreset.name
        prefs[Keys.SPEAK_REPLIES] = updated.speakReplies
        prefs[Keys.CONTINUOUS_LISTEN] = updated.continuousListen
        prefs[Keys.CONFIRM_SENSITIVE] = updated.confirmSensitiveActions
        prefs[Keys.USE_SET_OF_MARK] = updated.useSetOfMark
        prefs[Keys.CUSTOM_INSTRUCTIONS] = updated.customInstructions
        prefs[Keys.MAX_STEPS] = updated.maxStepsPerTurn.coerceIn(3, 40)
        prefs[Keys.MIC_SOUND] = updated.micSound
        prefs[Keys.VOICE_LANGUAGE] = updated.voiceLanguages.joinToString(",")
    }
}
