package com.airdive.agent.data

import android.content.Context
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
        val MODEL_NAME = stringPreferencesKey("model_name")
        val OPENAI_BASE_URL = stringPreferencesKey("openai_base_url")
        val OPENAI_MODEL_NAME = stringPreferencesKey("openai_model_name")
        val AGENT_MODE = stringPreferencesKey("agent_mode")
        val SPEED_PRESET = stringPreferencesKey("speed_preset")
        val SPEAK_REPLIES = booleanPreferencesKey("speak_replies")
        val CONTINUOUS_LISTEN = booleanPreferencesKey("continuous_listen")
        val CONFIRM_SENSITIVE = booleanPreferencesKey("confirm_sensitive")
        val USE_SET_OF_MARK = booleanPreferencesKey("use_set_of_mark")
        val CUSTOM_INSTRUCTIONS = stringPreferencesKey("custom_instructions")
        val MAX_STEPS = intPreferencesKey("max_steps")
    }

    val settingsFlow: Flow<AgentSettings> = context.dataStore.data.map { prefs ->
        AgentSettings(
            provider = prefs[Keys.PROVIDER]
                ?.let { runCatching { ProviderType.valueOf(it) }.getOrNull() }
                ?: ProviderType.GEMINI,
            apiKey = ApiKeyCipher.decrypt(prefs[Keys.API_KEY].orEmpty()),
            modelName = prefs[Keys.MODEL_NAME] ?: "gemini-3.5-flash-lite",
            openAiBaseUrl = prefs[Keys.OPENAI_BASE_URL] ?: "https://openrouter.ai/api/v1",
            openAiModelName = prefs[Keys.OPENAI_MODEL_NAME] ?: "google/gemma-3-27b-it:free",
            mode = prefs[Keys.AGENT_MODE]
                ?.let { runCatching { AgentMode.valueOf(it) }.getOrNull() }
                ?: AgentMode.FULL_CONTROL,
            speedPreset = prefs[Keys.SPEED_PRESET]
                ?.let { runCatching { SpeedPreset.valueOf(it) }.getOrNull() }
                ?: SpeedPreset.BALANCED,
            speakReplies = prefs[Keys.SPEAK_REPLIES] ?: true,
            continuousListen = prefs[Keys.CONTINUOUS_LISTEN] ?: false,
            confirmSensitiveActions = prefs[Keys.CONFIRM_SENSITIVE] ?: true,
            useSetOfMark = prefs[Keys.USE_SET_OF_MARK] ?: true,
            customInstructions = prefs[Keys.CUSTOM_INSTRUCTIONS].orEmpty(),
            maxStepsPerTurn = (prefs[Keys.MAX_STEPS] ?: 15).coerceIn(3, 40)
        )
    }

    suspend fun current(): AgentSettings = settingsFlow.first()

    suspend fun update(transform: (AgentSettings) -> AgentSettings) {
        val updated = transform(current())
        context.dataStore.edit { prefs ->
            prefs[Keys.PROVIDER] = updated.provider.name
            prefs[Keys.API_KEY] = ApiKeyCipher.encrypt(updated.apiKey.trim())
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
        }
    }
}
