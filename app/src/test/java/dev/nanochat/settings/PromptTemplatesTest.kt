package dev.nanochat.settings

import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptTemplatesTest {

    private val fixedNow: ZonedDateTime = ZonedDateTime.of(
        2026,
        11,
        20,
        9,
        5,
        30,
        0,
        ZoneId.of("UTC"),
    )

    @Test
    fun noPlaceholdersReturnsOriginalStringAndDoesNotReadClipboard() {
        var clipboardReads = 0
        val template = "You are a concise assistant. Keep answers brief."
        val result = PromptTemplates.expand(template, now = fixedNow) {
            clipboardReads++
            "secret clipboard"
        }

        assertEquals(template, result)
        assertEquals(0, clipboardReads)
        assertFalse(PromptTemplates.hasClipboardPlaceholder(template))
    }

    @Test
    fun dateTimeAndWeekdayExpandWithoutReadingClipboard() {
        var clipboardReads = 0
        val template = "Date={{date}} Time={{time}} Full={{datetime}} Day={{weekday}} Unknown={{foo}}"
        val result = PromptTemplates.expand(template, now = fixedNow) {
            clipboardReads++
            "should not be read"
        }

        val expectedDatetime = fixedNow.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z", Locale.getDefault()))
        val expectedWeekday = fixedNow.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())
        assertEquals(
            "Date=2026-11-20 Time=09:05 Full=$expectedDatetime Day=$expectedWeekday Unknown={{foo}}",
            result,
        )
        assertEquals(0, clipboardReads)
    }

    @Test
    fun clipboardPlaceholderReadsLazilyOnceAndExpandsRepeatedOccurrences() {
        var clipboardReads = 0
        val template = "First:\n{{clipboard}}\nSecond:\n{{clipboard}}"
        assertTrue(PromptTemplates.hasClipboardPlaceholder(template))

        val result = PromptTemplates.expand(template, now = fixedNow) {
            clipboardReads++
            "notes"
        }

        assertEquals("First:\nnotes\nSecond:\nnotes", result)
        assertEquals(1, clipboardReads)
    }

    @Test
    fun clipboardNullOrBlankExpandsToEmptyString() {
        assertEquals(
            "Clip=[]",
            PromptTemplates.expand("Clip=[{{clipboard}}]", now = fixedNow) { null },
        )
        assertEquals(
            "Clip=[]",
            PromptTemplates.expand("Clip=[{{clipboard}}]", now = fixedNow) { "   \n\t  " },
        )
    }

    @Test
    fun clipboardIsTruncatedToMaxClipboardChars() {
        val huge = "x".repeat(PromptTemplates.MAX_CLIPBOARD_CHARS + 500)
        val result = PromptTemplates.expand("Clip:{{clipboard}}", now = fixedNow) { huge }

        assertEquals(5 + PromptTemplates.MAX_CLIPBOARD_CHARS, result.length)
        assertEquals("Clip:" + "x".repeat(PromptTemplates.MAX_CLIPBOARD_CHARS), result)
    }

    @Test
    fun clipboardContainingTemplateTokensOrRegexCharsIsNotReexpanded() {
        val tricky = "Literal {{date}} and $1 \\n \\\\ {{clipboard}}"
        val result = PromptTemplates.expand("Date={{date}} Clip={{clipboard}}", now = fixedNow) { tricky }

        assertEquals("Date=2026-11-20 Clip=$tricky", result)
    }
}
