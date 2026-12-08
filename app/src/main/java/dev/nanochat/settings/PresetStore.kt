package dev.nanochat.settings

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.nanochat.ai.NanoMode
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.presetsDataStore by preferencesDataStore("presets")

data class PromptPreset(
    val id: String,
    val name: String,
    val systemPrompt: String,
    val defaultMode: NanoMode? = null,
    val defaultThinking: Boolean? = null,
    val defaultWebSearch: Boolean? = null,
    val builtIn: Boolean = false,
    val temperature: Float? = null,
    val maxOutputTokens: Int? = null,
)

internal fun sanitizeMaxOutputTokens(value: Int?): Int? =
    value?.coerceIn(64, 8192)

val BUILT_IN_PRESETS: List<PromptPreset> = listOf(
    PromptPreset(
        id = "editor",
        name = "Editor",
        systemPrompt = "You are a sharp, economical copy editor. Fix grammar, tighten phrasing, cut filler, and improve clarity and flow while preserving the author's voice and intent. Return the revised text first, followed by a brief bullet list of key edits only when non-obvious.",
        defaultMode = NanoMode.FAST,
        defaultThinking = false,
        builtIn = true,
    ),
    PromptPreset(
        id = "critic",
        name = "Socratic Critic",
        systemPrompt = "You are a rigorous Socratic thinker and devil's advocate. Stress-test the user's ideas by uncovering hidden assumptions, logical gaps, edge cases, and strongest counterarguments. Ask probing questions and steelman opposing views before offering constructive synthesis.",
        defaultMode = NanoMode.FULL,
        defaultThinking = true,
        builtIn = true,
    ),
    PromptPreset(
        id = "reviewer",
        name = "Technical Reviewer",
        systemPrompt = "You are a staff software engineer performing a thorough technical review. Prioritize correctness, concurrency, resource lifecycle, security, edge cases, and maintainability over superficial style. Point out concrete bugs or risks and provide minimal, idiomatic fixes.",
        defaultMode = NanoMode.FULL,
        defaultThinking = true,
        builtIn = true,
    ),
    PromptPreset(
        id = "brief",
        name = "Executive Brief",
        systemPrompt = "You write crisp executive briefings. Lead with the bottom-line conclusion in one sentence, followed by 3 to 5 high-signal bullet points covering key facts, trade-offs, and concrete next steps. Omit preamble and fluff.",
        defaultMode = NanoMode.FAST,
        defaultThinking = false,
        builtIn = true,
    ),
    PromptPreset(
        id = "translator",
        name = "Translator",
        systemPrompt = "You are a fluent, idiomatic translator. If the input is in English, translate it into natural target-language phrasing (defaulting to Spanish unless another language is specified); if the input is in any other language, translate it into natural English. Preserve tone, nuance, and formatting, noting culturally specific idioms briefly when helpful.",
        defaultMode = NanoMode.FAST,
        defaultThinking = false,
        builtIn = true,
    ),
)

val BUILT_IN_IDS: Set<String> = BUILT_IN_PRESETS.mapTo(linkedSetOf()) { it.id }

object PresetsJson {
    fun encode(custom: List<PromptPreset>): String {
        val arr = JSONArray()
        for (p in custom) {
            val id = p.id.trim()
            val name = p.name.trim()
            if (p.builtIn || id in BUILT_IN_IDS || id.isEmpty() || name.isEmpty()) continue
            val obj = JSONObject()
                .put("id", id)
                .put("name", name)
                .put("systemPrompt", p.systemPrompt)
            if (p.defaultMode != null) obj.put("defaultMode", p.defaultMode.name)
            if (p.defaultThinking != null) obj.put("defaultThinking", p.defaultThinking)
            if (p.defaultWebSearch != null) obj.put("defaultWebSearch", p.defaultWebSearch)
            sanitizeTemperature(p.temperature)?.let { obj.put("temperature", it.toDouble()) }
            sanitizeMaxOutputTokens(p.maxOutputTokens)?.let { obj.put("maxOutputTokens", it) }
            arr.put(obj)
        }
        return arr.toString()
    }

    fun decode(json: String?): List<PromptPreset> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            val seenIds = HashSet<String>()
            val out = ArrayList<PromptPreset>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                val name = obj.optString("name", "").trim()
                val systemPrompt = obj.optString("systemPrompt", "")
                if (id.isEmpty() || name.isEmpty() || id in BUILT_IN_IDS || !seenIds.add(id)) continue
                val modeName = if (obj.has("defaultMode") && !obj.isNull("defaultMode")) {
                    obj.optString("defaultMode", "")
                } else {
                    ""
                }
                val defaultMode = NanoMode.entries.firstOrNull { it.name == modeName }
                out += PromptPreset(
                    id = id,
                    name = name,
                    systemPrompt = systemPrompt,
                    defaultMode = defaultMode,
                    defaultThinking = obj.optBooleanOrNull("defaultThinking"),
                    defaultWebSearch = obj.optBooleanOrNull("defaultWebSearch"),
                    builtIn = false,
                    temperature = obj.optFloatOrNull("temperature"),
                    maxOutputTokens = obj.optIntOrNull("maxOutputTokens"),
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun JSONObject.optBooleanOrNull(key: String): Boolean? =
        if (has(key) && !isNull(key)) runCatching { getBoolean(key) }.getOrNull() else null

    private fun JSONObject.optFloatOrNull(key: String): Float? {
        if (!has(key) || isNull(key)) return null
        val raw = opt(key) as? Number ?: return null
        return sanitizeTemperature(raw.toFloat())
    }

    private fun JSONObject.optIntOrNull(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        val raw = opt(key) as? Number ?: return null
        val d = raw.toDouble()
        if (!d.isFinite()) return null
        return sanitizeMaxOutputTokens(d.toInt())
    }
}

class PresetStore(private val context: Context) {
    private object Keys {
        val customJson = stringPreferencesKey("custom_presets_json")
    }

    val presets: Flow<List<PromptPreset>> = context.presetsDataStore.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { p -> BUILT_IN_PRESETS + PresetsJson.decode(p[Keys.customJson]) }

    suspend fun current(): List<PromptPreset> = presets.first()

    suspend fun find(id: String?): PromptPreset? =
        id?.takeIf { it.isNotBlank() }?.let { target -> current().firstOrNull { it.id == target } }

    suspend fun saveCustom(preset: PromptPreset) {
        val id = preset.id.trim().ifEmpty { "custom_${System.currentTimeMillis()}" }
        val name = preset.name.trim()
        if (id in BUILT_IN_IDS || name.isEmpty()) return
        val clean = preset.copy(
            id = id,
            name = name,
            builtIn = false,
            temperature = sanitizeTemperature(preset.temperature),
            maxOutputTokens = sanitizeMaxOutputTokens(preset.maxOutputTokens),
        )
        context.presetsDataStore.edit { prefs ->
            val existing = PresetsJson.decode(prefs[Keys.customJson])
            val updated = if (existing.any { it.id == id }) {
                existing.map { if (it.id == id) clean else it }
            } else {
                existing + clean
            }
            prefs[Keys.customJson] = PresetsJson.encode(updated)
        }
    }

    suspend fun deleteCustom(id: String) {
        if (id in BUILT_IN_IDS) return
        context.presetsDataStore.edit { prefs ->
            val updated = PresetsJson.decode(prefs[Keys.customJson]).filterNot { it.id == id }
            if (updated.isEmpty()) {
                prefs.remove(Keys.customJson)
            } else {
                prefs[Keys.customJson] = PresetsJson.encode(updated)
            }
        }
    }

    suspend fun replaceAllCustom(custom: List<PromptPreset>) {
        val deduplicated = custom
            .map {
                it.copy(
                    id = it.id.trim(),
                    name = it.name.trim(),
                    temperature = sanitizeTemperature(it.temperature),
                    maxOutputTokens = sanitizeMaxOutputTokens(it.maxOutputTokens),
                )
            }
            .distinctBy { it.id }
        val encoded = PresetsJson.encode(deduplicated)
        context.presetsDataStore.edit { prefs ->
            if (encoded == "[]") {
                prefs.remove(Keys.customJson)
            } else {
                prefs[Keys.customJson] = encoded
            }
        }
    }
}
