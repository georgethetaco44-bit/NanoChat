package dev.nanochat.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAutoScrollTest {

    private fun metrics(
        totalItemsCount: Int = 2,
        lastVisibleItemIndex: Int? = totalItemsCount - 1,
        lastVisibleItemEndOffset: Int? = 1500,
        viewportEndOffset: Int = 1548,
        afterContentPadding: Int = 48,
    ) = ChatViewportMetrics(
        totalItemsCount = totalItemsCount,
        lastVisibleItemIndex = lastVisibleItemIndex,
        lastVisibleItemEndOffset = lastVisibleItemEndOffset,
        viewportEndOffset = viewportEndOffset,
        afterContentPadding = afterContentPadding,
    )

    @Test
    fun `empty or unmeasured list has zero overflow and is at bottom`() {
        val empty = metrics(totalItemsCount = 0, lastVisibleItemIndex = null, lastVisibleItemEndOffset = null)
        assertEquals(0, bottomOverflowPx(empty))
        assertTrue(isAtBottom(empty, tolerancePx = 100))

        val unmeasured = metrics(totalItemsCount = 3, lastVisibleItemIndex = null, lastVisibleItemEndOffset = null)
        assertEquals(0, bottomOverflowPx(unmeasured))
        assertTrue(isAtBottom(unmeasured, tolerancePx = 100))
    }

    @Test
    fun `short list fitting inside viewport has zero overflow and is at bottom`() {
        val m = metrics(
            totalItemsCount = 2,
            lastVisibleItemIndex = 1,
            lastVisibleItemEndOffset = 800,
            viewportEndOffset = 1548,
            afterContentPadding = 48,
        )
        assertEquals(0, bottomOverflowPx(m))
        assertTrue(isAtBottom(m, tolerancePx = 100))
    }

    @Test
    fun `tall streaming message scrolled up is not treated as at bottom`() {
        val m = metrics(
            totalItemsCount = 2,
            lastVisibleItemIndex = 1,
            lastVisibleItemEndOffset = 2200,
            viewportEndOffset = 1548,
            afterContentPadding = 48,
        )
        assertEquals(700, bottomOverflowPx(m))
        assertFalse(isAtBottom(m, tolerancePx = 100))
    }

    @Test
    fun `exact bottom alignment with afterContentPadding has zero overflow`() {
        val m = metrics(
            totalItemsCount = 4,
            lastVisibleItemIndex = 3,
            lastVisibleItemEndOffset = 1500,
            viewportEndOffset = 1548,
            afterContentPadding = 48,
        )
        assertEquals(0, bottomOverflowPx(m))
        assertTrue(isAtBottom(m, tolerancePx = 0))
    }

    @Test
    fun `isAtBottom respects tolerance boundary`() {
        val m = metrics(
            totalItemsCount = 3,
            lastVisibleItemIndex = 2,
            lastVisibleItemEndOffset = 1600,
            viewportEndOffset = 1548,
            afterContentPadding = 48,
        )
        assertEquals(100, bottomOverflowPx(m))
        assertTrue(isAtBottom(m, tolerancePx = 100))
        assertFalse(isAtBottom(m, tolerancePx = 99))
    }

    @Test
    fun `unrendered trailing items return Int MAX_VALUE overflow and are not at bottom`() {
        val m = metrics(
            totalItemsCount = 5,
            lastVisibleItemIndex = 3,
            lastVisibleItemEndOffset = 1500,
            viewportEndOffset = 1548,
            afterContentPadding = 48,
        )
        assertEquals(Int.MAX_VALUE, bottomOverflowPx(m))
        assertFalse(isAtBottom(m, tolerancePx = 100))
    }

    @Test
    fun `policy initialFollow matches constructor argument`() {
        assertTrue(ChatAutoScrollPolicy(initialFollow = true).autoFollow)
        assertFalse(ChatAutoScrollPolicy(initialFollow = false).autoFollow)
    }

    @Test
    fun `upward scroll while scrollable disengages autoFollow even within tolerance`() {
        val policy = ChatAutoScrollPolicy(initialFollow = true)
        val withinTolerance = metrics(
            totalItemsCount = 2,
            lastVisibleItemIndex = 1,
            lastVisibleItemEndOffset = 1520,
            viewportEndOffset = 1548,
            afterContentPadding = 48,
        )

        policy.onUserScrollInput(deltaY = 12f, canScrollBackward = true)
        assertFalse(policy.autoFollow)

        policy.onScrollConsumed(consumedY = 12f, unconsumedY = 0f, canScrollForward = true)
        policy.onScrollSettled(withinTolerance, tolerancePx = 100)
        assertFalse(policy.autoFollow)
    }

    @Test
    fun `upward scroll on short non-scrollable chat does not disengage autoFollow`() {
        val policy = ChatAutoScrollPolicy(initialFollow = true)
        val shortList = metrics(
            totalItemsCount = 2,
            lastVisibleItemIndex = 1,
            lastVisibleItemEndOffset = 600,
            viewportEndOffset = 1548,
            afterContentPadding = 48,
        )

        policy.onUserScrollInput(deltaY = 20f, canScrollBackward = false)
        assertTrue(policy.autoFollow)

        policy.onScrollConsumed(consumedY = 0f, unconsumedY = 20f, canScrollForward = false)
        policy.onScrollSettled(shortList, tolerancePx = 100)
        assertTrue(policy.autoFollow)
    }

    @Test
    fun `downward scroll stopping mid-list keeps autoFollow false`() {
        val policy = ChatAutoScrollPolicy(initialFollow = false)
        val midList = metrics(
            totalItemsCount = 5,
            lastVisibleItemIndex = 2,
            lastVisibleItemEndOffset = 1500,
        )

        policy.onUserScrollInput(deltaY = -40f, canScrollBackward = true)
        policy.onScrollConsumed(consumedY = -40f, unconsumedY = 0f, canScrollForward = true)
        policy.onScrollSettled(midList, tolerancePx = 100)
        assertFalse(policy.autoFollow)
    }

    @Test
    fun `downward scroll settling within bottom tolerance re-engages autoFollow`() {
        val policy = ChatAutoScrollPolicy(initialFollow = false)
        val nearBottom = metrics(
            totalItemsCount = 3,
            lastVisibleItemIndex = 2,
            lastVisibleItemEndOffset = 1580,
            viewportEndOffset = 1548,
            afterContentPadding = 48,
        )

        policy.onUserScrollInput(deltaY = -50f, canScrollBackward = true)
        policy.onScrollConsumed(consumedY = -50f, unconsumedY = 0f, canScrollForward = true)
        policy.onScrollSettled(nearBottom, tolerancePx = 100)
        assertTrue(policy.autoFollow)
    }

    @Test
    fun `downward scroll hitting bottom edge re-engages autoFollow even if streamed content grew past tolerance`() {
        val policy = ChatAutoScrollPolicy(initialFollow = false)
        val grownPastTolerance = metrics(
            totalItemsCount = 3,
            lastVisibleItemIndex = 2,
            lastVisibleItemEndOffset = 1800,
            viewportEndOffset = 1548,
            afterContentPadding = 48,
        )

        policy.onUserScrollInput(deltaY = -60f, canScrollBackward = true)
        policy.onScrollConsumed(consumedY = -45f, unconsumedY = -15f, canScrollForward = false)
        policy.onScrollSettled(grownPastTolerance, tolerancePx = 100)
        assertTrue(policy.autoFollow)
    }

    @Test
    fun `downward scroll hitting bottom then reversing upward before lift keeps autoFollow false`() {
        val policy = ChatAutoScrollPolicy(initialFollow = false)
        val atBottom = metrics(
            totalItemsCount = 3,
            lastVisibleItemIndex = 2,
            lastVisibleItemEndOffset = 1500,
            viewportEndOffset = 1548,
            afterContentPadding = 48,
        )

        policy.onUserScrollInput(deltaY = -60f, canScrollBackward = true)
        policy.onScrollConsumed(consumedY = -45f, unconsumedY = -15f, canScrollForward = false)
        policy.onUserScrollInput(deltaY = 25f, canScrollBackward = true)
        policy.onScrollConsumed(consumedY = 25f, unconsumedY = 0f, canScrollForward = true)
        policy.onScrollSettled(atBottom, tolerancePx = 100)
        assertFalse(policy.autoFollow)
    }

    @Test
    fun `resumeFollowing re-engages autoFollow after scrolling up`() {
        val policy = ChatAutoScrollPolicy(initialFollow = true)
        policy.onUserScrollInput(deltaY = 30f, canScrollBackward = true)
        assertFalse(policy.autoFollow)

        policy.resumeFollowing()
        assertTrue(policy.autoFollow)
    }

    @Test
    fun `onPauseChanged keeps autoFollow false when unpaused away from bottom and true when at bottom`() {
        val policy = ChatAutoScrollPolicy(initialFollow = true)
        val awayFromBottom = metrics(
            totalItemsCount = 8,
            lastVisibleItemIndex = 2,
            lastVisibleItemEndOffset = 1500,
        )
        val atBottom = metrics(
            totalItemsCount = 8,
            lastVisibleItemIndex = 7,
            lastVisibleItemEndOffset = 1500,
            viewportEndOffset = 1548,
            afterContentPadding = 48,
        )

        policy.onPauseChanged(paused = true, metrics = awayFromBottom, tolerancePx = 100)
        assertTrue(policy.autoFollow)

        policy.onPauseChanged(paused = false, metrics = awayFromBottom, tolerancePx = 100)
        assertFalse(policy.autoFollow)

        policy.onPauseChanged(paused = true, metrics = awayFromBottom, tolerancePx = 100)
        policy.onPauseChanged(paused = false, metrics = atBottom, tolerancePx = 100)
        assertTrue(policy.autoFollow)
    }
}
