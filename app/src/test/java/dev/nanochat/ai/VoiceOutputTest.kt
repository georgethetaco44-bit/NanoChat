package dev.nanochat.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceOutputTest {
    @Test
    fun sanitizerReplacesFencedCodeBlocksAndKeepsInlineCode() {
        val md = """
            Here is an example:
            ```kotlin
            fun greet() = println("hi")
            ```
            Call `my_helper_fn()` next.
        """.trimIndent()
        assertEquals(
            "Here is an example: Code snippet. Call my_helper_fn() next.",
            MarkdownSpeechSanitizer.clean(md),
        )
    }

    @Test
    fun sanitizerConvertsLinksImagesAndStripsRawUrls() {
        val md = "Read [the docs](https://example.com/docs) and see ![a chart](https://cdn.example.com/a.png) or visit https://nanochat.dev/guide for more."
        assertEquals(
            "Read the docs and see a chart or visit for more.",
            MarkdownSpeechSanitizer.clean(md),
        )
    }

    @Test
    fun sanitizerStripsHeadingsBlockquotesListsAndFormattingMarkers() {
        val md = """
            # Weekly Summary
            > Important note here
            - **First** item with *italic* text
            * __Second__ item ~~old~~ _new_
            1. Third ordered item
        """.trimIndent()
        assertEquals(
            "Weekly Summary Important note here First item with italic text Second item old new Third ordered item",
            MarkdownSpeechSanitizer.clean(md),
        )
    }

    @Test
    fun sanitizerHandlesEmptyAndWhitespaceOnlyInput() {
        assertEquals("", MarkdownSpeechSanitizer.clean(""))
        assertEquals("", MarkdownSpeechSanitizer.clean("   \n\t  "))
        assertEquals("", MarkdownSpeechSanitizer.clean("https://example.com"))
    }

    @Test
    fun incrementalBufferEmitsCompleteSentencesWithoutRepeating() {
        val buffer = IncrementalSentenceBuffer()

        assertEquals(emptyList<String>(), buffer.pushFullText("Hello wor"))
        assertEquals(listOf("Hello world."), buffer.pushFullText("Hello world. "))
        assertEquals(emptyList<String>(), buffer.pushFullText("Hello world. How are"))
        assertEquals(
            listOf("How are you?", "Great!"),
            buffer.pushFullText("Hello world. How are you? Great! Next"),
        )
        assertEquals("Next up", buffer.flushRemaining("Hello world. How are you? Great! Next up"))
        assertNull(buffer.flushRemaining("Hello world. How are you? Great! Next up"))
    }

    @Test
    fun incrementalBufferHandlesNewlinesAndSoftBoundaries() {
        val buffer = IncrementalSentenceBuffer()

        // Short colon phrase (< 20 chars) does not break on ": " alone, but does on newline.
        assertEquals(emptyList<String>(), buffer.pushFullText("Note: still typing"))
        assertEquals(
            listOf("Note: still typing"),
            buffer.pushFullText("Note: still typing\nSecond"),
        )

        // Longer colon/ellipsis clause (>= 20 chars) breaks on ": " and "… ".
        val longLead = "Here is a longer explanation: and a thoughtful pause… before ending."
        assertEquals(
            listOf("Here is a longer explanation:", "and a thoughtful pause…"),
            buffer.pushFullText("Note: still typing\n$longLead"),
        )
        assertEquals(
            "before ending.",
            buffer.flushRemaining("Note: still typing\n$longLead"),
        )
    }

    @Test
    fun incrementalBufferHandlesMarkdownGrowthAndTemporaryShrinkageSafely() {
        val buffer = IncrementalSentenceBuffer()

        assertEquals(
            listOf("First sentence."),
            buffer.pushFullText("First sentence. Check [the guide](https://very-long-url"),
        )
        // Once the link closes, the sanitized text shrinks because the URL disappears.
        assertEquals(
            listOf("Check the guide."),
            buffer.pushFullText("First sentence. Check [the guide](https://very-long-url.example.com/a/b). Next"),
        )

        // Simulate aggressive shrinkage shorter than emittedIndex without crashing.
        assertEquals(emptyList<String>(), buffer.pushFullText("Short"))
        assertNull(buffer.flushRemaining("Short"))

        buffer.reset()
        assertEquals("Fresh start", buffer.flushRemaining("Fresh start"))
    }

    @Test
    fun incrementalBufferDoesNotSplitDecimals() {
        val buffer = IncrementalSentenceBuffer()
        assertEquals(emptyList<String>(), buffer.pushFullText("Pi is 3.14159"))
        assertEquals(listOf("Pi is 3.14159."), buffer.pushFullText("Pi is 3.14159. Next"))
        assertEquals("Next", buffer.flushRemaining("Pi is 3.14159. Next"))
    }

    @Test
    fun splitForSpeechRespectsMaxLengthAtWordOrSentenceBoundaries() {
        val text = "Sentence one is short. Sentence two is also quite short. Sentence three wraps cleanly."
        val chunks = splitForSpeech(text, maxLen = 35)
        assertTrue(chunks.all { it.length <= 35 })
        assertEquals(
            text,
            chunks.joinToString(" "),
        )

        val longWord = "a".repeat(25)
        val hardSplit = splitForSpeech(longWord, maxLen = 10)
        assertEquals(listOf("a".repeat(10), "a".repeat(10), "a".repeat(5)), hardSplit)
    }

    @Test
    fun genAiVoiceIdHelpersIdentifyAndExtractRawNames() {
        assertEquals("genai:", GENAI_VOICE_PREFIX)
        assertTrue(isGenAiVoiceId("genai:en-us-neural-1"))
        assertTrue(isGenAiVoiceId("  genai:aurora  "))
        assertFalse(isGenAiVoiceId("genai:"))
        assertFalse(isGenAiVoiceId("genai:   "))
        assertFalse(isGenAiVoiceId("en-us-x-sfg-local"))
        assertFalse(isGenAiVoiceId(""))

        assertEquals("en-us-neural-1", genAiVoiceRawName("genai:en-us-neural-1"))
        assertEquals("aurora", genAiVoiceRawName(" genai: aurora "))
        assertNull(genAiVoiceRawName("genai:"))
        assertNull(genAiVoiceRawName("genai:   "))
        assertNull(genAiVoiceRawName("en-us-x-sfg-local"))
    }

    @Test
    fun shouldPreferGenAiTtsRoutesAutoRateAndExplicitVoices() {
        assertTrue(shouldPreferGenAiTts("", 1.0f))
        assertTrue(shouldPreferGenAiTts("   ", 1.04f))
        assertTrue(shouldPreferGenAiTts("", 0.96f))
        assertTrue(shouldPreferGenAiTts("", Float.NaN))

        assertFalse(shouldPreferGenAiTts("", 1.06f))
        assertFalse(shouldPreferGenAiTts("", 0.75f))
        assertFalse(shouldPreferGenAiTts("", 1.5f))

        assertTrue(shouldPreferGenAiTts("genai:en-us-neural-1", 1.0f))
        assertTrue(shouldPreferGenAiTts("genai:en-us-neural-1", 1.5f))

        assertFalse(shouldPreferGenAiTts("en-us-x-sfg-local", 1.0f))
        assertFalse(shouldPreferGenAiTts("genai:", 1.0f))
    }
}
