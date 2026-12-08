package dev.nanochat.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class SpeechLocalesTest {
    @Test
    fun optionsContainSystemDefaultAndExpectedLanguages() {
        val expectedTags = listOf(
            "",
            "en-US",
            "en-GB",
            "es-ES",
            "es-MX",
            "fr-FR",
            "de-DE",
            "it-IT",
            "pt-BR",
            "ja-JP",
            "ko-KR",
            "zh-CN",
            "hi-IN",
            "nl-NL",
            "pl-PL",
            "ru-RU",
            "ar-SA",
        )
        assertEquals(expectedTags, SpeechLocales.options.map { it.tag })
        assertEquals("System default", SpeechLocales.options.first().label)
        assertTrue(SpeechLocales.options.all { it.label.isNotBlank() })
    }

    @Test
    fun resolveLocaleReturnsDefaultForBlankAndInvalidTags() {
        val fallback = Locale.CANADA_FRENCH
        assertEquals(fallback, SpeechLocales.resolveLocale("", fallback))
        assertEquals(fallback, SpeechLocales.resolveLocale("   ", fallback))
        assertEquals(fallback, SpeechLocales.resolveLocale("und", fallback))
        assertEquals(fallback, SpeechLocales.resolveLocale("not a valid tag", fallback))
        assertEquals(fallback, SpeechLocales.resolveLocale("en_US", fallback))
        assertEquals(fallback, SpeechLocales.resolveLocale("toolonglanguage", fallback))
        assertEquals(fallback, SpeechLocales.resolveLocale("en--US", fallback))
        assertEquals(fallback, SpeechLocales.resolveLocale("en!US", fallback))
        assertEquals(fallback, SpeechLocales.resolveLocale("123", fallback))
    }

    @Test
    fun resolveLocaleParsesValidBcp47Tags() {
        val fallback = Locale.US
        assertEquals(Locale.FRANCE, SpeechLocales.resolveLocale("fr-FR", fallback))
        assertEquals(Locale.JAPAN, SpeechLocales.resolveLocale("  ja-JP  ", fallback))
        assertEquals("pt", SpeechLocales.resolveLocale("pt-BR", fallback).language)
        assertEquals("BR", SpeechLocales.resolveLocale("pt-BR", fallback).country)
        assertEquals("de", SpeechLocales.resolveLocale("de", fallback).language)
    }

    @Test
    fun displayLabelHandlesDefaultOptionsAndCustomTags() {
        assertEquals("System default", SpeechLocales.displayLabel(""))
        assertEquals("System default", SpeechLocales.displayLabel("   "))
        assertEquals("English (US)", SpeechLocales.displayLabel("en-US"))
        assertEquals("English (US)", SpeechLocales.displayLabel("  en-us  "))
        assertEquals("Japanese", SpeechLocales.displayLabel("ja-JP"))

        val svLabel = Locale.forLanguageTag("sv-SE").displayName
        assertEquals(svLabel, SpeechLocales.displayLabel("sv-SE"))
        assertEquals("invalid!", SpeechLocales.displayLabel("invalid!"))
    }
}
