package dev.nanochat.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfOcrExtractorTest {
    @Test
    fun emptyAndBlankPagesProduceEmptyNonTruncatedText() {
        assertEquals("" to false, assembleOcrPdfText(emptyList(), maxBudget = 1_000))
        assertEquals("" to false, assembleOcrPdfText(listOf("", "   ", "\n\t"), maxBudget = 1_000))
    }

    @Test
    fun singleNonBlankPageOmitsPageHeader() {
        assertEquals(
            "Scanned receipt total: $42.50" to false,
            assembleOcrPdfText(listOf("  Scanned receipt total: $42.50  "), maxBudget = 1_000),
        )
        assertEquals(
            "Only page two has text." to false,
            assembleOcrPdfText(listOf("  ", "Only page two has text.", ""), maxBudget = 1_000),
        )
    }

    @Test
    fun multiPageFormattingPreservesPageNumbersAndSkipsBlankPages() {
        val (text, truncated) = assembleOcrPdfText(
            pageTexts = listOf("  First page header  ", "   ", "Third page body\nLine two"),
            maxBudget = 1_000,
        )
        assertFalse(truncated)
        assertEquals(
            "[Page 1]\nFirst page header\n\n[Page 3]\nThird page body\nLine two",
            text,
        )
    }

    @Test
    fun clampsLongOcrOutputToBudgetAndFlagsTruncated() {
        val pageOne = "Line one of scanned page.\n" + "A".repeat(40)
        val pageTwo = "Line two of scanned page.\n" + "B".repeat(40)
        val (text, truncated) = assembleOcrPdfText(
            pageTexts = listOf(pageOne, pageTwo),
            maxBudget = 60,
        )
        assertTrue(truncated)
        assertTrue(text.length <= 60)
        assertTrue(text.startsWith("[Page 1]\nLine one of scanned page."))
    }

    @Test
    fun nonPositiveBudgetReturnsEmptyAndFlagsTruncatedWhenTextExists() {
        val (text, truncated) = assembleOcrPdfText(listOf("Recognized text"), maxBudget = 0)
        assertEquals("", text)
        assertTrue(truncated)
    }

    @Test
    fun thresholdChecksEnforceMinimumCharacterCount() {
        assertEquals(40, MIN_OCR_PDF_TEXT)
        assertFalse(meetsOcrTextThreshold("   " + "x".repeat(39) + "   "))
        assertTrue(meetsOcrTextThreshold("   " + "x".repeat(40) + "   "))
        assertFalse(meetsOcrTextThreshold("", minChars = 1))
        assertTrue(meetsOcrTextThreshold("ok", minChars = 2))
    }
}
