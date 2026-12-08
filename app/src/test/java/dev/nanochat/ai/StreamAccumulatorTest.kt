package dev.nanochat.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamAccumulatorTest {
    @Test fun appendsDeltas() {
        val a = StreamAccumulator()
        a.add("Hel", "", false)
        a.add("lo", "", false)
        a.add("!", "", true)
        assertEquals("Hello!", a.currentText)
    }

    @Test fun stripsThoughtMarkerAndReplacesFinalAggregate() {
        val a = StreamAccumulator()
        a.add("", "thought The user wants", false)
        a.add("", " 17 * 23.", false)
        a.add("39", "", false)
        a.add("", " Answer briefly.", false)
        a.add("1", "", false)
        a.add("", "The user wants 17 * 23. Answer briefly.", true)
        assertEquals("391", a.currentText)
        assertEquals("The user wants 17 * 23. Answer briefly.", a.currentThoughts)
    }

    @Test fun shortFinalThoughtIsADelta() {
        val a = StreamAccumulator()
        a.add("", "A long chain of reasoning here", false)
        a.add("", " done", true)
        assertEquals("A long chain of reasoning here done", a.currentThoughts)
    }

    @Test fun markerOnlyStrippedAtStart() {
        val a = StreamAccumulator()
        a.add("", "I thought about it", false)
        assertEquals("I thought about it", a.currentThoughts)
    }

    @Test fun shortTextRepliesAppendFinalDeltaWithoutWiping() {
        val a = StreamAccumulator()
        a.add("Yes", "", false)
        a.add(", sure.", "", true)
        assertEquals("Yes, sure.", a.currentText)

        val b = StreamAccumulator()
        b.add("4", "", false)
        b.add("2", "", true)
        assertEquals("42", b.currentText)
    }

    @Test fun shortFinalThoughtAggregateReplacesWithoutDuplicating() {
        val a = StreamAccumulator()
        a.add("", "thought ok", false)
        a.add("", "ok", true)
        assertEquals("ok", a.currentThoughts)
    }

    @Test fun shortFinalThoughtDeltaAppends() {
        val a = StreamAccumulator()
        a.add("", "thought Yes", false)
        a.add("", ", sure.", true)
        assertEquals("Yes, sure.", a.currentThoughts)
    }
}
