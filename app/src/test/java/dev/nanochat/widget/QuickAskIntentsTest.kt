package dev.nanochat.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickAskIntentsTest {

    @Test
    fun `parseFields handles widget quick ask action`() {
        val parsed = QuickAskIntents.parseFields(
            action = QuickAskActivity.ACTION_QUICK_ASK,
            extraVoice = false,
        )
        assertEquals(QuickAskSource.WIDGET, parsed.source)
        assertFalse(parsed.autoVoice)
        assertNull(parsed.sharedText)
        assertNull(parsed.sharedSubject)
        assertFalse(parsed.acceptStream)
    }

    @Test
    fun `parseFields detects voice launch from action or extra`() {
        val byAction = QuickAskIntents.parseFields(
            action = QuickAskActivity.ACTION_QUICK_ASK_VOICE,
            extraVoice = false,
        )
        assertEquals(QuickAskSource.WIDGET, byAction.source)
        assertTrue(byAction.autoVoice)

        val byExtra = QuickAskIntents.parseFields(
            action = QuickAskActivity.ACTION_QUICK_ASK,
            extraVoice = true,
        )
        assertEquals(QuickAskSource.WIDGET, byExtra.source)
        assertTrue(byExtra.autoVoice)
    }

    @Test
    fun `parseFields extracts shared text and subject from ACTION_SEND`() {
        val parsed = QuickAskIntents.parseFields(
            action = "android.intent.action.SEND",
            extraText = "  https://example.com/article  ",
            extraSubject = "  Interesting Article  ",
        )
        assertEquals(QuickAskSource.SHARE, parsed.source)
        assertFalse(parsed.autoVoice)
        assertEquals("https://example.com/article", parsed.sharedText)
        assertEquals("Interesting Article", parsed.sharedSubject)
        assertTrue(parsed.acceptStream)
    }

    @Test
    fun `parseFields promotes subject to sharedText when ACTION_SEND has blank text`() {
        val parsed = QuickAskIntents.parseFields(
            action = "android.intent.action.SEND",
            extraText = "   ",
            extraSubject = "Subject Only Share",
        )
        assertEquals(QuickAskSource.SHARE, parsed.source)
        assertEquals("Subject Only Share", parsed.sharedText)
        assertNull(parsed.sharedSubject)
        assertTrue(parsed.acceptStream)
    }

    @Test
    fun `parseFields accepts stream-only ACTION_SEND with no text`() {
        val parsed = QuickAskIntents.parseFields(
            action = "android.intent.action.SEND",
            extraText = null,
            extraSubject = null,
        )
        assertEquals(QuickAskSource.SHARE, parsed.source)
        assertNull(parsed.sharedText)
        assertNull(parsed.sharedSubject)
        assertTrue(parsed.acceptStream)
    }

    @Test
    fun `parseFields extracts selected text from ACTION_PROCESS_TEXT`() {
        val parsed = QuickAskIntents.parseFields(
            action = "android.intent.action.PROCESS_TEXT",
            processText = "  Kotlin coroutines use structured concurrency.  ",
        )
        assertEquals(QuickAskSource.PROCESS_TEXT, parsed.source)
        assertFalse(parsed.autoVoice)
        assertEquals("Kotlin coroutines use structured concurrency.", parsed.sharedText)
        assertNull(parsed.sharedSubject)
        assertFalse(parsed.acceptStream)
    }

    @Test
    fun `parseFields normalizes blank ACTION_PROCESS_TEXT selection to null`() {
        val parsed = QuickAskIntents.parseFields(
            action = "android.intent.action.PROCESS_TEXT",
            processText = "   \n  ",
        )
        assertEquals(QuickAskSource.PROCESS_TEXT, parsed.source)
        assertNull(parsed.sharedText)
    }

    @Test
    fun `formatSharedContext combines subject and text without duplicating subject`() {
        assertNull(QuickAskIntents.formatSharedContext(null, null))
        assertNull(QuickAskIntents.formatSharedContext("  ", " \n "))
        assertEquals("Hello world", QuickAskIntents.formatSharedContext("  Hello world ", null))
        assertEquals("Subject line", QuickAskIntents.formatSharedContext(null, " Subject line "))
        assertEquals(
            "Release Notes\n\nVersion 2.0 adds offline search.",
            QuickAskIntents.formatSharedContext("Version 2.0 adds offline search.", "Release Notes"),
        )
        // Subject already contained in text (case-insensitive) -> do not duplicate
        assertEquals(
            "Release Notes: Version 2.0 adds offline search.",
            QuickAskIntents.formatSharedContext(
                "Release Notes: Version 2.0 adds offline search.",
                "release notes",
            ),
        )
    }

    @Test
    fun `buildPrompt combines user instruction and shared context cleanly`() {
        assertEquals(
            "Translate to Spanish\n\nGood morning, everyone!",
            QuickAskIntents.buildPrompt("  Translate to Spanish ", " Good morning, everyone! "),
        )
        assertEquals(
            "Only shared text",
            QuickAskIntents.buildPrompt("   ", "  Only shared text "),
        )
        assertEquals(
            "Only user prompt",
            QuickAskIntents.buildPrompt("  Only user prompt ", null),
        )
        assertEquals(
            "Explain this: quantum tunneling",
            QuickAskIntents.buildPrompt("Explain this: quantum tunneling", "quantum tunneling"),
        )
    }

    @Test
    fun `buildQuickActionPrompt pairs preset instruction with shared context or attachment`() {
        assertEquals(
            "Summarize this concisely.\n\nLong article body here.",
            QuickAskIntents.buildQuickActionPrompt(QuickAction.SUMMARIZE, "Long article body here."),
        )
        assertEquals(
            "Explain this clearly.",
            QuickAskIntents.buildQuickActionPrompt(QuickAction.EXPLAIN, null),
        )
        assertEquals(
            "Critique this and point out any gaps or issues.\n\nDraft proposal text.",
            QuickAskIntents.buildQuickActionPrompt(QuickAction.CRITIQUE, "Draft proposal text."),
        )
        assertEquals(
            "Extract the key action items.\n\nMeeting notes: Bob will send the report.",
            QuickAskIntents.buildQuickActionPrompt(
                QuickAction.ACTION_ITEMS,
                "Meeting notes: Bob will send the report.",
            ),
        )
    }

    @Test
    fun `formatFetchedPageContext formats title url and content without duplicating identical title`() {
        assertEquals(
            "Example Article\nhttps://example.com/post\n\nParagraph one.",
            QuickAskIntents.formatFetchedPageContext(
                title = " Example Article ",
                url = " https://example.com/post ",
                content = " Paragraph one. ",
            ),
        )
        assertEquals(
            "https://example.com/plain\n\nPlain text body.",
            QuickAskIntents.formatFetchedPageContext(
                title = "https://example.com/plain",
                url = "https://example.com/plain",
                content = "Plain text body.",
            ),
        )
        assertEquals(
            "Only Content",
            QuickAskIntents.formatFetchedPageContext("", "", "Only Content"),
        )
    }
}
