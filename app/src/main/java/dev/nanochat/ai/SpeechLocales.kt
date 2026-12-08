package dev.nanochat.ai

import java.util.IllformedLocaleException
import java.util.Locale

data class SpeechLocaleOption(
    val tag: String,
    val label: String,
)

object SpeechLocales {
    const val SYSTEM_DEFAULT_LABEL = "System default"

    val options: List<SpeechLocaleOption> = listOf(
        SpeechLocaleOption(tag = "", label = SYSTEM_DEFAULT_LABEL),
        SpeechLocaleOption(tag = "en-US", label = "English (US)"),
        SpeechLocaleOption(tag = "en-GB", label = "English (UK)"),
        SpeechLocaleOption(tag = "es-ES", label = "Spanish (Spain)"),
        SpeechLocaleOption(tag = "es-MX", label = "Spanish (Mexico)"),
        SpeechLocaleOption(tag = "fr-FR", label = "French (France)"),
        SpeechLocaleOption(tag = "de-DE", label = "German (Germany)"),
        SpeechLocaleOption(tag = "it-IT", label = "Italian (Italy)"),
        SpeechLocaleOption(tag = "pt-BR", label = "Portuguese (Brazil)"),
        SpeechLocaleOption(tag = "ja-JP", label = "Japanese"),
        SpeechLocaleOption(tag = "ko-KR", label = "Korean"),
        SpeechLocaleOption(tag = "zh-CN", label = "Chinese (Simplified)"),
        SpeechLocaleOption(tag = "hi-IN", label = "Hindi (India)"),
        SpeechLocaleOption(tag = "nl-NL", label = "Dutch (Netherlands)"),
        SpeechLocaleOption(tag = "pl-PL", label = "Polish"),
        SpeechLocaleOption(tag = "ru-RU", label = "Russian"),
        SpeechLocaleOption(tag = "ar-SA", label = "Arabic (Saudi Arabia)"),
    )

    fun resolveLocale(tag: String, defaultLocale: Locale = Locale.getDefault()): Locale =
        parseValidLocale(tag) ?: defaultLocale

    fun displayLabel(tag: String): String {
        val trimmed = tag.trim()
        if (trimmed.isEmpty()) return SYSTEM_DEFAULT_LABEL
        options.firstOrNull { it.tag.equals(trimmed, ignoreCase = true) }?.let { return it.label }
        val parsed = parseValidLocale(trimmed) ?: return trimmed
        return parsed.displayName.takeIf { it.isNotBlank() } ?: trimmed
    }

    private fun parseValidLocale(tag: String): Locale? {
        val trimmed = tag.trim()
        if (trimmed.isEmpty()) return null
        val parsed = try {
            Locale.Builder().setLanguageTag(trimmed).build()
        } catch (_: IllformedLocaleException) {
            return null
        }
        if (parsed.language.isBlank() || parsed.language.equals("und", ignoreCase = true)) {
            return null
        }
        return parsed
    }
}
