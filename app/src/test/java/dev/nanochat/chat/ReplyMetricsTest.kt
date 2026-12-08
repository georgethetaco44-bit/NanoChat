package dev.nanochat.chat

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReplyMetricsTest {

    @Test fun returnsNullWhenElapsedMissingOrBelowThreshold() {
        val text = "This is a reasonably long reply."
        assertNull(formatTokensPerSecond(text, null, null))
        assertNull(formatTokensPerSecond(text, null, -50L))
        assertNull(formatTokensPerSecond(text, null, 0L))
        assertNull(formatTokensPerSecond(text, null, 149L))
    }

    @Test fun returnsNullWhenTrimmedCharsBelowMinimum() {
        assertNull(formatTokensPerSecond("", null, 1_000L))
        assertNull(formatTokensPerSecond("   short   ", "   ", 1_000L))
        assertNull(formatTokensPerSecond("123456", "12345", 1_000L)) // 6 + 5 = 11 < 12
        assertNull(formatTokensPerSecond("            ", "     ", 1_000L))
    }

    @Test fun computesTokensPerSecondAtThresholdAndWithThoughts() {
        // 12 chars / 3.5 = 3.428571... tokens; in 150ms = 22.857... -> "22.9 tok/s"
        assertEquals("22.9 tok/s", formatTokensPerSecond("  123456  ", "  123456  ", 150L))

        // 350 chars = 100.0 tokens; in 3521ms = 28.401... -> "28.4 tok/s"
        assertEquals("28.4 tok/s", formatTokensPerSecond("a".repeat(350), null, 3521L))

        // 175 text + 175 thoughts = 350 chars = 100.0 tokens; in 2000ms = 50.0 tok/s
        assertEquals("50.0 tok/s", formatTokensPerSecond("a".repeat(175), "b".repeat(175), 2000L))
    }

    @Test fun alwaysUsesUsDecimalFormattingRegardlessOfDefaultLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.FRANCE)
            assertEquals("28.4 tok/s", formatTokensPerSecond("a".repeat(350), null, 3521L))
        } finally {
            Locale.setDefault(previous)
        }
    }
}
