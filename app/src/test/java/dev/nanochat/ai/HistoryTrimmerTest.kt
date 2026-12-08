package dev.nanochat.ai

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryTrimmerTest {
    /** Fake tokenizer: one token per character. */
    private val count: suspend (List<Turn>) -> Int = { t -> t.sumOf { it.text.length } }

    private fun convo(vararg texts: String) =
        texts.mapIndexed { i, s -> Turn(if (i % 2 == 0) Role.USER else Role.MODEL, s) }

    @Test fun keepsEverythingWhenUnderBudget() = runTest {
        val turns = convo("hi", "hello", "how are you")
        assertEquals(turns, HistoryTrimmer.trim(turns, 100, count))
    }

    @Test fun dropsOldestTurnsToFit() = runTest {
        val turns = convo("a".repeat(50), "b".repeat(50), "c".repeat(10), "d".repeat(10), "e".repeat(10))
        val out = HistoryTrimmer.trim(turns, 35, count)
        assertEquals(turns.takeLast(3), out)
    }

    @Test fun resultAlwaysStartsWithUserTurn() = runTest {
        val turns = convo("a".repeat(10), "b", "cc", "d", "e")
        // Dropping the first user turn is enough to fit, but the model turn after it must go too.
        val out = HistoryTrimmer.trim(turns, 6, count)
        assertEquals(Role.USER, out.first().role)
        assertEquals(turns.takeLast(3), out)
    }

    @Test fun keepsLastTurnEvenIfTooLong() = runTest {
        val turns = convo("short", "reply", "x".repeat(500))
        assertEquals(listOf(turns.last()), HistoryTrimmer.trim(turns, 100, count))
    }

    @Test fun emptyHistory() = runTest {
        assertEquals(emptyList<Turn>(), HistoryTrimmer.trim(emptyList(), 100, count))
    }

    @Test fun imagesCountTowardTheCheapEstimate() = runTest {
        // Each image is ~270 tokens (~945 chars); with a 1:1 fake tokenizer the precise pass can't see them,
        // so only the cheap estimate drops the older, image-heavy turn.
        val imgs = List(4) { "/tmp/$it.jpg" }
        val turns = listOf(
            Turn(Role.USER, "look", imgs), Turn(Role.MODEL, "ok"), Turn(Role.USER, "and now?"),
        )
        val out = HistoryTrimmer.trim(turns, 500, count)
        assertEquals(listOf(turns.last()), out)
    }
}
