package dev.nanochat.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.nanochat.ai.NanoMode
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

data class Settings(
    val defaultMode: NanoMode = NanoMode.FULL,
    val defaultThinking: Boolean = false,
    val systemPrompt: String = "",
    val preferPreview: Boolean = true,
    /** null = model default. */
    val temperature: Float? = null,
    val braveApiKey: String = "",
    val defaultWebSearch: Boolean = false,
    val localToolsEnabled: Boolean = true,
    val urlFetchEnabled: Boolean = true,
    val offlineWikiEnabled: Boolean = true,
    val deviceActionsEnabled: Boolean = false,
    val codeExecutionEnabled: Boolean = true,
    val autoTitleEnabled: Boolean = true,
    val autoCompactEnabled: Boolean = false,
    val speechLocaleTag: String = "",
    val ttsRate: Float = 1.0f,
    val ttsVoiceName: String = "",
    val ttsAutoSpeak: Boolean = false,
    val biometricLockEnabled: Boolean = false,
    val sessionCacheEnabled: Boolean = true,
    val agentMaxCalls: Int = 14,
    val agentSandboxTimeoutSec: Int = 8,
    val miniAppAutoRunInline: Boolean = true,
)

private val Context.dataStore by preferencesDataStore("settings")

internal fun sanitizeTemperature(value: Float?): Float? =
    value?.takeIf { it.isFinite() }?.coerceIn(0f, 2f)

internal fun sanitizeTtsRate(value: Float): Float =
    value.takeIf { it.isFinite() }?.coerceIn(0.5f, 2.0f) ?: 1.0f

internal fun sanitizeAgentMaxCalls(value: Int): Int = value.coerceIn(6, 24)

internal fun sanitizeAgentSandboxTimeoutSec(value: Int): Int = value.coerceIn(3, 20)

class SettingsStore(
    private val context: Context,
    private val cipher: KeyCipher = AndroidKeystoreCipher(),
) {
    private object Keys {
        val mode = stringPreferencesKey("default_mode")
        val thinking = booleanPreferencesKey("default_thinking")
        val systemPrompt = stringPreferencesKey("system_prompt")
        val preferPreview = booleanPreferencesKey("prefer_preview")
        val temperature = floatPreferencesKey("temperature")
        val braveApiKey = stringPreferencesKey("brave_api_key")
        val defaultWebSearch = booleanPreferencesKey("default_web_search")
        val localToolsEnabled = booleanPreferencesKey("local_tools_enabled")
        val urlFetchEnabled = booleanPreferencesKey("url_fetch_enabled")
        val offlineWikiEnabled = booleanPreferencesKey("offline_wiki_enabled")
        val deviceActionsEnabled = booleanPreferencesKey("device_actions_enabled")
        val codeExecutionEnabled = booleanPreferencesKey("code_execution_enabled")
        val autoTitleEnabled = booleanPreferencesKey("auto_title_enabled")
        val autoCompactEnabled = booleanPreferencesKey("auto_compact_enabled")
        val speechLocaleTag = stringPreferencesKey("speech_locale_tag")
        val ttsRate = floatPreferencesKey("tts_rate")
        val ttsVoiceName = stringPreferencesKey("tts_voice_name")
        val ttsAutoSpeak = booleanPreferencesKey("tts_auto_speak")
        val biometricLockEnabled = booleanPreferencesKey("biometric_lock_enabled")
        val sessionCacheEnabled = booleanPreferencesKey("session_cache_enabled")
        val agentMaxCalls = intPreferencesKey("agent_max_calls")
        val agentSandboxTimeoutSec = intPreferencesKey("agent_sandbox_timeout_sec")
        val miniAppAutoRunInline = booleanPreferencesKey("mini_app_auto_run_inline")
    }

    val settings: Flow<Settings> = context.dataStore.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { p ->
            Settings(
                defaultMode = NanoMode.parse(p[Keys.mode]),
                defaultThinking = p[Keys.thinking] ?: false,
                systemPrompt = p[Keys.systemPrompt].orEmpty(),
                preferPreview = p[Keys.preferPreview] ?: true,
                temperature = sanitizeTemperature(p[Keys.temperature]),
                braveApiKey = cipher.decrypt(p[Keys.braveApiKey].orEmpty()),
                defaultWebSearch = p[Keys.defaultWebSearch] ?: false,
                localToolsEnabled = p[Keys.localToolsEnabled] ?: true,
                urlFetchEnabled = p[Keys.urlFetchEnabled] ?: true,
                offlineWikiEnabled = p[Keys.offlineWikiEnabled] ?: true,
                deviceActionsEnabled = p[Keys.deviceActionsEnabled] ?: false,
                codeExecutionEnabled = p[Keys.codeExecutionEnabled] ?: true,
                autoTitleEnabled = p[Keys.autoTitleEnabled] ?: true,
                autoCompactEnabled = p[Keys.autoCompactEnabled] ?: false,
                speechLocaleTag = p[Keys.speechLocaleTag].orEmpty(),
                ttsRate = sanitizeTtsRate(p[Keys.ttsRate] ?: 1.0f),
                ttsVoiceName = p[Keys.ttsVoiceName].orEmpty(),
                ttsAutoSpeak = p[Keys.ttsAutoSpeak] ?: false,
                biometricLockEnabled = p[Keys.biometricLockEnabled] ?: false,
                sessionCacheEnabled = p[Keys.sessionCacheEnabled] ?: true,
                agentMaxCalls = sanitizeAgentMaxCalls(p[Keys.agentMaxCalls] ?: 14),
                agentSandboxTimeoutSec = sanitizeAgentSandboxTimeoutSec(p[Keys.agentSandboxTimeoutSec] ?: 8),
                miniAppAutoRunInline = p[Keys.miniAppAutoRunInline] ?: true,
            )
        }

    suspend fun current() = settings.first()

    suspend fun setDefaultMode(mode: NanoMode) = context.dataStore.edit { it[Keys.mode] = mode.name }
    suspend fun setDefaultThinking(on: Boolean) = context.dataStore.edit { it[Keys.thinking] = on }
    suspend fun setSystemPrompt(text: String) = context.dataStore.edit { it[Keys.systemPrompt] = text }
    suspend fun setPreferPreview(on: Boolean) = context.dataStore.edit { it[Keys.preferPreview] = on }
    suspend fun setBraveApiKey(key: String) = context.dataStore.edit {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) {
            it.remove(Keys.braveApiKey)
        } else {
            it[Keys.braveApiKey] = cipher.encrypt(trimmed)
        }
    }
    suspend fun setDefaultWebSearch(on: Boolean) = context.dataStore.edit { it[Keys.defaultWebSearch] = on }
    suspend fun setTemperature(value: Float?) = context.dataStore.edit {
        val sanitized = sanitizeTemperature(value)
        if (sanitized == null) it.remove(Keys.temperature) else it[Keys.temperature] = sanitized
    }
    suspend fun setLocalToolsEnabled(on: Boolean) = context.dataStore.edit { it[Keys.localToolsEnabled] = on }
    suspend fun setUrlFetchEnabled(on: Boolean) = context.dataStore.edit { it[Keys.urlFetchEnabled] = on }
    suspend fun setOfflineWikiEnabled(on: Boolean) = context.dataStore.edit { it[Keys.offlineWikiEnabled] = on }
    suspend fun setDeviceActionsEnabled(on: Boolean) = context.dataStore.edit { it[Keys.deviceActionsEnabled] = on }
    suspend fun setCodeExecutionEnabled(on: Boolean) = context.dataStore.edit { it[Keys.codeExecutionEnabled] = on }
    suspend fun setAutoTitleEnabled(on: Boolean) = context.dataStore.edit { it[Keys.autoTitleEnabled] = on }
    suspend fun setAutoCompactEnabled(on: Boolean) = context.dataStore.edit { it[Keys.autoCompactEnabled] = on }
    suspend fun setSpeechLocaleTag(tag: String) = context.dataStore.edit { it[Keys.speechLocaleTag] = tag.trim() }
    suspend fun setTtsRate(rate: Float) = context.dataStore.edit { it[Keys.ttsRate] = sanitizeTtsRate(rate) }
    suspend fun setTtsVoiceName(name: String) = context.dataStore.edit { it[Keys.ttsVoiceName] = name.trim() }
    suspend fun setTtsAutoSpeak(on: Boolean) = context.dataStore.edit { it[Keys.ttsAutoSpeak] = on }
    suspend fun setBiometricLockEnabled(on: Boolean) = context.dataStore.edit { it[Keys.biometricLockEnabled] = on }
    suspend fun setSessionCacheEnabled(on: Boolean) = context.dataStore.edit { it[Keys.sessionCacheEnabled] = on }
    suspend fun setAgentMaxCalls(calls: Int) = context.dataStore.edit { it[Keys.agentMaxCalls] = sanitizeAgentMaxCalls(calls) }
    suspend fun setAgentSandboxTimeoutSec(seconds: Int) = context.dataStore.edit { it[Keys.agentSandboxTimeoutSec] = sanitizeAgentSandboxTimeoutSec(seconds) }
    suspend fun setMiniAppAutoRunInline(on: Boolean) = context.dataStore.edit { it[Keys.miniAppAutoRunInline] = on }

    suspend fun restoreNonSecretSettings(snapshot: Settings) {
        context.dataStore.edit {
            it[Keys.mode] = snapshot.defaultMode.name
            it[Keys.thinking] = snapshot.defaultThinking
            it[Keys.systemPrompt] = snapshot.systemPrompt
            it[Keys.preferPreview] = snapshot.preferPreview
            val sanitizedTemp = sanitizeTemperature(snapshot.temperature)
            if (sanitizedTemp == null) it.remove(Keys.temperature) else it[Keys.temperature] = sanitizedTemp
            it[Keys.defaultWebSearch] = snapshot.defaultWebSearch
            it[Keys.localToolsEnabled] = snapshot.localToolsEnabled
            it[Keys.urlFetchEnabled] = snapshot.urlFetchEnabled
            it[Keys.offlineWikiEnabled] = snapshot.offlineWikiEnabled
            it[Keys.deviceActionsEnabled] = snapshot.deviceActionsEnabled
            it[Keys.codeExecutionEnabled] = snapshot.codeExecutionEnabled
            it[Keys.autoTitleEnabled] = snapshot.autoTitleEnabled
            it[Keys.autoCompactEnabled] = snapshot.autoCompactEnabled
            it[Keys.speechLocaleTag] = snapshot.speechLocaleTag.trim()
            it[Keys.ttsRate] = sanitizeTtsRate(snapshot.ttsRate)
            it[Keys.ttsVoiceName] = snapshot.ttsVoiceName.trim()
            it[Keys.ttsAutoSpeak] = snapshot.ttsAutoSpeak
            it[Keys.biometricLockEnabled] = snapshot.biometricLockEnabled
            it[Keys.sessionCacheEnabled] = snapshot.sessionCacheEnabled
            it[Keys.agentMaxCalls] = sanitizeAgentMaxCalls(snapshot.agentMaxCalls)
            it[Keys.agentSandboxTimeoutSec] = sanitizeAgentSandboxTimeoutSec(snapshot.agentSandboxTimeoutSec)
            it[Keys.miniAppAutoRunInline] = snapshot.miniAppAutoRunInline
        }
    }
}
