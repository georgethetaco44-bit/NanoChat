package dev.nanochat.ai.sandbox

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutputScraperTest {
    @Test fun passesThroughSmallOutputWithoutCallingNano() = runTest {
        var nanoCalled = false
        val scraper = OutputScraper { _, _ ->
            nanoCalled = true
            "should not be called"
        }
        val result = CodeExecutionResult(
            ok = true,
            stdout = "sum = 5050\n",
            result = "5050",
            durationMs = 12,
        )

        val scraped = scraper.process("sum(range(101))", result)
        assertFalse(nanoCalled)
        assertFalse(scraped.scrapedByModel)
        assertFalse(scraped.truncated)
        assertTrue(scraped.text.contains("sum = 5050"))
        assertTrue(scraped.text.contains("Result: 5050"))
    }

    @Test fun invokesNanoForOversizedOutputAndMarksDistilled() = runTest {
        var capturedSystem = ""
        var capturedUser = ""
        val scraper = OutputScraper { sys, user ->
            capturedSystem = sys
            capturedUser = user
            "Key result: 42 items processed; final error ZeroDivisionError at line 18."
        }
        val noisyStdout = (1..200).joinToString("\n") { "step $it: ok value=${it * 2}" }
        val result = CodeExecutionResult(
            ok = false,
            stdout = noisyStdout,
            error = "Traceback:\n  File \"<sandbox>\", line 18\nZeroDivisionError: division by zero",
            durationMs = 45,
        )

        val scraped = scraper.process("for i in range(200): print(i)", result)
        assertTrue(scraped.scrapedByModel)
        assertTrue(scraped.truncated)
        assertTrue(capturedSystem.contains("extract the essential output"))
        assertTrue(capturedUser.contains("Status: ERROR"))
        assertTrue(scraped.text.contains("ZeroDivisionError"))
    }

    @Test fun fallsBackDeterministicallyWhenNanoThrowsOrReturnsBlank() = runTest {
        val longOutput = buildString {
            repeat(80) { append("log line $it normal progress\n") }
            append("ValueError: bad input at row 81\n")
            repeat(80) { append("tail line $it finished\n") }
        }
        val result = CodeExecutionResult(ok = false, stdout = longOutput, durationMs = 20)

        val throwingScraper = OutputScraper { _, _ -> error("AICore busy") }
        val scrapedOnThrow = throwingScraper.process("x = 1", result)
        assertFalse(scrapedOnThrow.scrapedByModel)
        assertTrue(scrapedOnThrow.truncated)
        assertTrue(scrapedOnThrow.text.length <= OutputScraper.FALLBACK_MAX_CHARS)
        assertTrue(scrapedOnThrow.text.contains("ValueError: bad input at row 81"))

        val blankScraper = OutputScraper { _, _ -> "   " }
        val scrapedOnBlank = blankScraper.process("x = 1", result)
        assertFalse(scrapedOnBlank.scrapedByModel)
        assertTrue(scrapedOnBlank.truncated)
        assertTrue(scrapedOnBlank.text.length <= OutputScraper.FALLBACK_MAX_CHARS)
    }

    @Test fun propagatesCancellationException() = runTest {
        val scraper = OutputScraper { _, _ -> throw CancellationException("cancelled") }
        val oversized = CodeExecutionResult(ok = true, stdout = "x".repeat(OutputScraper.RAW_PASSTHROUGH_CHARS + 200))

        var caught = false
        try {
            scraper.process("print('x')", oversized)
        } catch (_: CancellationException) {
            caught = true
        }
        assertTrue(caught)
    }
}
