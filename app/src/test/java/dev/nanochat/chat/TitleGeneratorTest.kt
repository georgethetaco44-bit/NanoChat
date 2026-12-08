package dev.nanochat.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TitleGeneratorTest {

    @Test fun returnsNullForBlankOrTooShortInput() {
        assertNull(cleanGeneratedTitle(""))
        assertNull(cleanGeneratedTitle("   \n\t  \n "))
        assertNull(cleanGeneratedTitle("A"))
        assertNull(cleanGeneratedTitle("Title: X"))
        assertNull(cleanGeneratedTitle("# - : ."))
        assertNull(cleanGeneratedTitle("\"a\""))
    }

    @Test fun takesFirstNonBlankLineAndCollapsesWhitespace() {
        val raw = "\n\n   Kotlin   Coroutines\t\tGuide  \nHere is a short explanation on line 2."
        assertEquals("Kotlin Coroutines Guide", cleanGeneratedTitle(raw))
    }

    @Test fun stripsMarkdownPrefixesLabelsQuotesAndTrailingPunctuation() {
        assertEquals("Jetpack Compose Lists", cleanGeneratedTitle("### Jetpack Compose Lists"))
        assertEquals("Room Database Migration", cleanGeneratedTitle("- Room Database Migration"))
        assertEquals("Android Build Fix", cleanGeneratedTitle("* Android Build Fix"))
        assertEquals("SQLite FTS4 Search", cleanGeneratedTitle("Title: SQLite FTS4 Search."))
        assertEquals("Offline AI Summary", cleanGeneratedTitle("chat title:   \"Offline AI Summary:\""))
        assertEquals("Smart Quote Handling", cleanGeneratedTitle("“Smart Quote Handling.”"))
        assertEquals("Single Smart Quotes", cleanGeneratedTitle("‘Single Smart Quotes.’"))
        assertEquals("Backtick Title", cleanGeneratedTitle("`Backtick Title`"))
        assertEquals("Single Quoted", cleanGeneratedTitle("'Single Quoted:'"))
        assertEquals("Combined Cleanup", cleanGeneratedTitle("## Chat Title: **\"Combined Cleanup.\"**"))
    }

    @Test fun preservesInternalApostrophesAndTrailingPossessive() {
        assertEquals("Don't Block Main Thread", cleanGeneratedTitle("Don't Block Main Thread."))
        assertEquals("Users' Guide to Kotlin", cleanGeneratedTitle("Title: Users' Guide to Kotlin"))
    }

    @Test fun rejectsOverEightyCharsBeforeClamping() {
        val tooLong = "This generated title has way too many words and definitely exceeds eighty characters in total"
        assertTrue(tooLong.length > 80)
        assertNull(cleanGeneratedTitle(tooLong))

        // Exactly 80 chars before clamping is accepted and clamped to <= 48 at word boundary.
        val eightyChars = "Alpha Bravo Charlie Delta Echo Foxtrot Golf Hotel India Juliet Kilo Lima Mike No"
        assertEquals(80, eightyChars.length)
        val cleaned = cleanGeneratedTitle(eightyChars)
        assertNotNull(cleaned)
        assertTrue(cleaned!!.length <= 48)
        assertEquals("Alpha Bravo Charlie Delta Echo Foxtrot Golf", cleaned)
    }

    @Test fun clampsCleanlyAtWordBoundaryToFortyEightCharsOrLess() {
        // Exact word ending at index 48 (char 48 is a space).
        val exactBoundary = "How to Optimize Kotlin Coroutines in Android App Today"
        assertEquals(' ', exactBoundary[48])
        assertEquals(
            "How to Optimize Kotlin Coroutines in Android App",
            cleanGeneratedTitle(exactBoundary),
        )

        // Mid-word at 48 ("Jetpack" crosses 48) steps back to the previous space.
        val midWord = "Building an Offline Android Chat App with Jetpack Compose"
        val clamped = cleanGeneratedTitle(midWord)
        assertNotNull(clamped)
        assertTrue(clamped!!.length <= 48)
        assertEquals("Building an Offline Android Chat App with", clamped)

        // Spaceless input <= 80 chars still respects <= 48 limit.
        val noSpaces = "a".repeat(60)
        val clampedNoSpaces = cleanGeneratedTitle(noSpaces)
        assertEquals("a".repeat(48), clampedNoSpaces)
    }
}
