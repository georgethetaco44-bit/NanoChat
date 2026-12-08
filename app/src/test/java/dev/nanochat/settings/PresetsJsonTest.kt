package dev.nanochat.settings

import dev.nanochat.ai.NanoMode
import dev.nanochat.chat.resolveSystemPrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PresetsJsonTest {

    @Test
    fun encodeEmptyReturnsEmptyJsonArray() {
        assertEquals("[]", PresetsJson.encode(emptyList()))
        assertTrue(PresetsJson.decode("[]").isEmpty())
    }

    @Test
    fun encodeDecodeRoundTripPreservesAllFieldsAndNullDefaults() {
        val full = PromptPreset(
            id = " custom_1 ",
            name = " Code Mentor ",
            systemPrompt = "Explain step by step with concrete examples.",
            defaultMode = NanoMode.FULL,
            defaultThinking = true,
            defaultWebSearch = false,
            builtIn = false,
        )
        val minimal = PromptPreset(
            id = "custom_2",
            name = "Minimal",
            systemPrompt = "Keep answers short.",
            defaultMode = null,
            defaultThinking = null,
            defaultWebSearch = null,
            builtIn = false,
        )

        val encoded = PresetsJson.encode(listOf(full, minimal))
        val decoded = PresetsJson.decode(encoded)

        assertEquals(2, decoded.size)
        assertEquals(
            PromptPreset(
                id = "custom_1",
                name = "Code Mentor",
                systemPrompt = "Explain step by step with concrete examples.",
                defaultMode = NanoMode.FULL,
                defaultThinking = true,
                defaultWebSearch = false,
                builtIn = false,
            ),
            decoded[0],
        )
        assertEquals(minimal, decoded[1])
    }

    @Test
    fun encodeAndDecodeRejectBuiltInIdsAndBlankIdOrName() {
        val rejected = listOf(
            BUILT_IN_PRESETS.first(),
            PromptPreset(id = "editor", name = "Shadow Editor", systemPrompt = "shadow", builtIn = false),
            PromptPreset(id = "   ", name = "No Id", systemPrompt = "prompt"),
            PromptPreset(id = "valid_id", name = "   ", systemPrompt = "prompt"),
            PromptPreset(id = "kept", name = "Kept Preset", systemPrompt = "kept prompt"),
        )
        val encoded = PresetsJson.encode(rejected)
        val decodedFromEncode = PresetsJson.decode(encoded)
        assertEquals(listOf("kept"), decodedFromEncode.map { it.id })

        val rawJson = """
            [
                {"id": "editor", "name": "Spoof Editor", "systemPrompt": "x"},
                {"id": "critic", "name": "Spoof Critic", "systemPrompt": "x"},
                {"id": "  ", "name": "Blank ID", "systemPrompt": "x"},
                {"id": "missing_name", "name": " ", "systemPrompt": "x"},
                {"id": "custom_ok", "name": "Custom OK", "systemPrompt": "hello"}
            ]
        """.trimIndent()
        val decodedRaw = PresetsJson.decode(rawJson)
        assertEquals(1, decodedRaw.size)
        assertEquals("custom_ok", decodedRaw.first().id)
        assertFalse(decodedRaw.first().builtIn)
    }

    @Test
    fun decodeNullBlankOrMalformedJsonReturnsEmptyList() {
        assertTrue(PresetsJson.decode(null).isEmpty())
        assertTrue(PresetsJson.decode("").isEmpty())
        assertTrue(PresetsJson.decode("   ").isEmpty())
        assertTrue(PresetsJson.decode("{not an array}").isEmpty())
        assertTrue(PresetsJson.decode("[{\"id\": ").isEmpty())
    }

    @Test
    fun decodeSkipsNonObjectElementsAndSanitizesUnknownModeOrInvalidBooleansToNull() {
        val rawJson = """
            [
                "not_an_object",
                42,
                null,
                {
                    "id": "custom_sanitized",
                    "name": "Sanitized",
                    "systemPrompt": "Test prompt",
                    "defaultMode": "TURBO_ULTRA",
                    "defaultThinking": "not_a_bool",
                    "defaultWebSearch": null
                }
            ]
        """.trimIndent()
        val decoded = PresetsJson.decode(rawJson)
        assertEquals(1, decoded.size)
        val preset = decoded.first()
        assertEquals("custom_sanitized", preset.id)
        assertEquals("Sanitized", preset.name)
        assertEquals("Test prompt", preset.systemPrompt)
        assertNull(preset.defaultMode)
        assertNull(preset.defaultThinking)
        assertNull(preset.defaultWebSearch)
    }

    @Test
    fun decodeDeduplicatesByIdKeepingFirst() {
        val rawJson = """
            [
                {"id": "dup", "name": "First", "systemPrompt": "Prompt 1", "defaultMode": "FAST"},
                {"id": "dup", "name": "Second", "systemPrompt": "Prompt 2", "defaultMode": "FULL"}
            ]
        """.trimIndent()
        val decoded = PresetsJson.decode(rawJson)
        assertEquals(1, decoded.size)
        assertEquals("First", decoded.first().name)
        assertEquals("Prompt 1", decoded.first().systemPrompt)
        assertEquals(NanoMode.FAST, decoded.first().defaultMode)
    }

    @Test
    fun builtInPresetsHaveExpectedIdsModesAndCraftedPrompts() {
        assertEquals(
            setOf("editor", "critic", "reviewer", "brief", "translator"),
            BUILT_IN_IDS,
        )
        assertEquals(5, BUILT_IN_PRESETS.size)
        val byId = BUILT_IN_PRESETS.associateBy { it.id }

        assertEquals(NanoMode.FAST, byId.getValue("editor").defaultMode)
        assertEquals(false, byId.getValue("editor").defaultThinking)

        assertEquals(NanoMode.FULL, byId.getValue("critic").defaultMode)
        assertEquals(true, byId.getValue("critic").defaultThinking)

        assertEquals(NanoMode.FULL, byId.getValue("reviewer").defaultMode)
        assertEquals(true, byId.getValue("reviewer").defaultThinking)

        assertEquals(NanoMode.FAST, byId.getValue("brief").defaultMode)
        assertEquals(false, byId.getValue("brief").defaultThinking)

        assertEquals(NanoMode.FAST, byId.getValue("translator").defaultMode)
        assertEquals(false, byId.getValue("translator").defaultThinking)

        BUILT_IN_PRESETS.forEach { preset ->
            assertTrue(preset.builtIn)
            assertTrue(preset.name.isNotBlank())
            assertTrue(preset.systemPrompt.length >= 100)
        }
    }

    @Test
    fun resolveSystemPromptPrefersNonBlankPresetAndFallsBackToGlobalOrNull() {
        assertEquals(
            "Preset prompt",
            resolveSystemPrompt(presetPrompt = "Preset prompt", globalPrompt = "Global prompt"),
        )
        assertEquals(
            "Global prompt",
            resolveSystemPrompt(presetPrompt = null, globalPrompt = "Global prompt"),
        )
        assertEquals(
            "Global prompt",
            resolveSystemPrompt(presetPrompt = "   ", globalPrompt = "Global prompt"),
        )
        assertNull(resolveSystemPrompt(presetPrompt = null, globalPrompt = ""))
        assertNull(resolveSystemPrompt(presetPrompt = "  ", globalPrompt = "   "))
    }

    @Test
    fun encodeDecodeRoundTripPreservesAndSanitizesTemperatureAndMaxOutputTokens() {
        val valid = PromptPreset(
            id = "tuned",
            name = "Tuned",
            systemPrompt = "Prompt",
            temperature = 0.7f,
            maxOutputTokens = 1024,
        )
        val outOfBounds = PromptPreset(
            id = "clamped",
            name = "Clamped",
            systemPrompt = "Prompt",
            temperature = 5.0f,
            maxOutputTokens = 16,
        )
        val nonFiniteAndLow = PromptPreset(
            id = "nan_high",
            name = "NaN High",
            systemPrompt = "Prompt",
            temperature = Float.NaN,
            maxOutputTokens = 99_999,
        )

        val encoded = PresetsJson.encode(listOf(valid, outOfBounds, nonFiniteAndLow))
        val decoded = PresetsJson.decode(encoded)

        assertEquals(3, decoded.size)
        assertEquals(0.7f, decoded[0].temperature!!, 0.0001f)
        assertEquals(1024, decoded[0].maxOutputTokens)

        assertEquals(2.0f, decoded[1].temperature!!, 0.0001f)
        assertEquals(64, decoded[1].maxOutputTokens)

        assertNull(decoded[2].temperature)
        assertEquals(8192, decoded[2].maxOutputTokens)
    }

    @Test
    fun decodeSanitizesInvalidTypesAndOutOfRangeNumbersForTemperatureAndMaxOutputTokens() {
        val rawJson = """
            [
                {
                    "id": "bad_types",
                    "name": "Bad Types",
                    "systemPrompt": "Test",
                    "temperature": "not_a_number",
                    "maxOutputTokens": true
                },
                {
                    "id": "clamped_json",
                    "name": "Clamped JSON",
                    "systemPrompt": "Test",
                    "temperature": -1.5,
                    "maxOutputTokens": 12000
                }
            ]
        """.trimIndent()

        val decoded = PresetsJson.decode(rawJson)
        assertEquals(2, decoded.size)

        assertNull(decoded[0].temperature)
        assertNull(decoded[0].maxOutputTokens)

        assertEquals(0.0f, decoded[1].temperature!!, 0.0001f)
        assertEquals(8192, decoded[1].maxOutputTokens)
    }
}
