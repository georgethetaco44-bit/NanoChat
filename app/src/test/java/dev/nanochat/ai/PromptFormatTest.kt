package dev.nanochat.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptFormatTest {
    @Test fun clampLeavesShortTextAlone() {
        assertEquals("abc" to false, PromptFormat.clamp("abc", 10))
    }

    @Test fun clampCutsAtLineBoundary() {
        val text = "line one\nline two\nline three is long"
        val (out, cut) = PromptFormat.clamp(text, 20)
        assertTrue(cut)
        assertEquals("line one\nline two", out)
    }

    @Test fun clampHardCutsWhenNoNearbyNewline() {
        val (out, cut) = PromptFormat.clamp("x".repeat(100), 30)
        assertTrue(cut)
        assertEquals(30, out.length)
    }

    @Test fun documentsAreWrappedBeforeTheQuestion() {
        val out = PromptFormat.withDocuments(
            "What is this?",
            listOf(PromptFormat.Document("notes.md", "hello", false)),
            1000,
        )
        assertEquals("Attached file \"notes.md\":\n```\nhello\n```\n\nWhat is this?", out)
    }

    @Test fun truncatedDocumentsAreMarked() {
        val out = PromptFormat.withDocuments("q", listOf(PromptFormat.Document("a.txt", "x", true)), 1000)
        assertTrue(out.contains("(truncated)"))
    }

    @Test fun blankQuestionAsksForSummary() {
        val out = PromptFormat.withDocuments("  ", listOf(PromptFormat.Document("a.txt", "x", false)), 1000)
        assertTrue(out.endsWith("Summarize the attached file."))
    }

    @Test fun noDocumentsReturnsTextUnchanged() {
        assertEquals("hi", PromptFormat.withDocuments("hi", emptyList(), 1000))
    }

    @Test fun budgetIsSharedBetweenDocuments() {
        val big = "word ".repeat(2000)
        val out = PromptFormat.withDocuments("q", listOf(PromptFormat.Document("a", big, false), PromptFormat.Document("b", big, false)), 2000)
        assertTrue(out.length < 2600)
        assertEquals(2, Regex("\\(truncated\\)").findAll(out).count())
    }

    @Test fun searchGuidanceAppendsToSystemPrompt() {
        assertTrue(PromptFormat.SEARCH_GUIDANCE.contains("webSearch"))
        assertEquals(PromptFormat.SEARCH_GUIDANCE, PromptFormat.systemWithSearch(null))
        assertTrue(PromptFormat.systemWithSearch("Be brief.").startsWith("Be brief.\n\n"))
    }

    @Test fun toolCallMarkupIsHidden() {
        assertEquals("", PromptFormat.visibleText("<ctrl42>call:webSearch{query:<ctrl46>x<ctrl46>}<ctrl43>"))
        assertEquals("", PromptFormat.visibleText("<ctrl42>call:web_search{query:<ctrl46>x<ctrl46>}<ctrl43>"))
        assertEquals("", PromptFormat.visibleText("<ctrl4"))
        assertEquals("", PromptFormat.visibleText(""))
        assertEquals("Hello there", PromptFormat.visibleText("Hello there"))
        assertFalse(PromptFormat.visibleText("Hi <ctrl99>x").contains("ctrl"))
    }

    @Test fun whitespaceAndProsePrefixedToolCallMarkupIsHidden() {
        val open = "<ctrl42>"
        val close = "<ctrl43>"
        val quote = "<" + "ctrl46>"
        val call = "${open}call:webSearch{query:${quote}x${quote}}${close}"
        assertEquals("", PromptFormat.visibleText("  \n $call"))
        assertEquals("Let me check ", PromptFormat.visibleText("Let me check $call"))
        assertEquals("Checking ", PromptFormat.visibleText("Checking ${open}call:webSearch{query:oslo"))
    }

    @Test fun trailingMarkerPrefixHiddenMidStreamButKeptOnFinal() {
        assertEquals("Hello ", PromptFormat.visibleText("Hello <ctrl4", isFinal = false))
        assertEquals("", PromptFormat.visibleText("  <ctrl4", isFinal = false))
        assertEquals("<", PromptFormat.visibleText("<", isFinal = true))
        assertEquals("a < b", PromptFormat.visibleText("a < b", isFinal = true))
        assertEquals("a <", PromptFormat.visibleText("a <", isFinal = true))
    }
}
