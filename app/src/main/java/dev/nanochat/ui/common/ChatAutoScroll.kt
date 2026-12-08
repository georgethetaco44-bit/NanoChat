package dev.nanochat.ui.common

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.isActive

internal data class ChatViewportMetrics(
    val totalItemsCount: Int,
    val lastVisibleItemIndex: Int?,
    val lastVisibleItemEndOffset: Int?,
    val viewportEndOffset: Int,
    val afterContentPadding: Int,
)

internal fun LazyListLayoutInfo.toViewportMetrics(): ChatViewportMetrics {
    val last = visibleItemsInfo.lastOrNull()
    return ChatViewportMetrics(
        totalItemsCount = totalItemsCount,
        lastVisibleItemIndex = last?.index,
        lastVisibleItemEndOffset = last?.let { it.offset + it.size },
        viewportEndOffset = viewportEndOffset,
        afterContentPadding = afterContentPadding,
    )
}

/**
 * Returns how many pixels the end of the last item extends past the bottom content edge,
 * `0` if empty or already scrolled to/above the bottom, or [Int.MAX_VALUE] if trailing items
 * are not yet visible.
 */
internal fun bottomOverflowPx(metrics: ChatViewportMetrics): Int {
    if (metrics.totalItemsCount <= 0) return 0
    val lastIndex = metrics.lastVisibleItemIndex ?: return 0
    val lastEnd = metrics.lastVisibleItemEndOffset ?: return 0
    if (lastIndex < metrics.totalItemsCount - 1) return Int.MAX_VALUE
    val contentEnd = metrics.viewportEndOffset - metrics.afterContentPadding
    return (lastEnd - contentEnd).coerceAtLeast(0)
}

internal fun isAtBottom(metrics: ChatViewportMetrics, tolerancePx: Int): Boolean {
    if (metrics.totalItemsCount <= 0 || metrics.lastVisibleItemIndex == null) return true
    return bottomOverflowPx(metrics) <= tolerancePx
}

internal enum class ScrollDirection { NONE, UP, DOWN }

/**
 * Tracks sticky auto-follow intent from user scroll input and viewport settlement.
 *
 * In Compose screen coordinates, `deltaY > 0f` is a downward drag (scrolling up toward older
 * messages) and `deltaY < 0f` is an upward drag (scrolling down toward newer messages).
 */
internal class ChatAutoScrollPolicy(initialFollow: Boolean = true) {
    var autoFollow: Boolean = initialFollow
        private set

    private var lastUserDirection: ScrollDirection = ScrollDirection.NONE
    private var reachedBottomDuringDownScroll: Boolean = false

    fun onUserScrollInput(deltaY: Float, canScrollBackward: Boolean) {
        if (deltaY > 0f) {
            lastUserDirection = ScrollDirection.UP
            reachedBottomDuringDownScroll = false
            if (canScrollBackward) {
                autoFollow = false
            }
        } else if (deltaY < 0f) {
            lastUserDirection = ScrollDirection.DOWN
        }
    }

    fun onScrollConsumed(consumedY: Float, unconsumedY: Float, canScrollForward: Boolean) {
        if (consumedY > 0f) {
            lastUserDirection = ScrollDirection.UP
            reachedBottomDuringDownScroll = false
            autoFollow = false
        } else if (consumedY < 0f || unconsumedY < 0f) {
            if (lastUserDirection == ScrollDirection.DOWN && (!canScrollForward || unconsumedY < 0f)) {
                reachedBottomDuringDownScroll = true
            }
        }
    }

    fun onScrollSettled(metrics: ChatViewportMetrics, tolerancePx: Int) {
        if (!autoFollow &&
            lastUserDirection == ScrollDirection.DOWN &&
            (reachedBottomDuringDownScroll || isAtBottom(metrics, tolerancePx))
        ) {
            autoFollow = true
        }
        if (lastUserDirection != ScrollDirection.NONE) {
            lastUserDirection = ScrollDirection.NONE
            reachedBottomDuringDownScroll = false
        }
    }

    fun resumeFollowing() {
        autoFollow = true
        lastUserDirection = ScrollDirection.NONE
        reachedBottomDuringDownScroll = false
    }

    fun onPauseChanged(paused: Boolean, metrics: ChatViewportMetrics, tolerancePx: Int) {
        lastUserDirection = ScrollDirection.NONE
        reachedBottomDuringDownScroll = false
        if (!paused) {
            autoFollow = isAtBottom(metrics, tolerancePx)
        }
    }
}

/**
 * Coordinates sticky bottom auto-scrolling for a chat [LazyListState] while letting users
 * freely scroll up during active streaming.
 */
@Stable
class ChatAutoScrollState internal constructor(
    private val listState: LazyListState,
    initialFollow: Boolean,
) {
    private val policy = ChatAutoScrollPolicy(initialFollow)

    var isAutoFollowing by mutableStateOf(policy.autoFollow)
        private set

    val nestedScrollConnection: NestedScrollConnection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (source == NestedScrollSource.UserInput) {
                policy.onUserScrollInput(available.y, listState.canScrollBackward)
                isAutoFollowing = policy.autoFollow
            }
            return Offset.Zero
        }

        override fun onPostScroll(
            consumed: Offset,
            available: Offset,
            source: NestedScrollSource,
        ): Offset {
            policy.onScrollConsumed(consumed.y, available.y, listState.canScrollForward)
            isAutoFollowing = policy.autoFollow
            return Offset.Zero
        }
    }

    fun resumeFollowing() {
        policy.resumeFollowing()
        isAutoFollowing = policy.autoFollow
    }

    internal fun onScrollSettled(metrics: ChatViewportMetrics, tolerancePx: Int) {
        policy.onScrollSettled(metrics, tolerancePx)
        isAutoFollowing = policy.autoFollow
    }

    internal fun onPauseChanged(paused: Boolean, metrics: ChatViewportMetrics, tolerancePx: Int) {
        policy.onPauseChanged(paused, metrics, tolerancePx)
        isAutoFollowing = policy.autoFollow
    }
}

private data class AutoScrollFrame(
    val shouldFollow: Boolean,
    val canScrollForward: Boolean,
    val metrics: ChatViewportMetrics,
)

/**
 * Creates and drives a [ChatAutoScrollState] attached to [listState].
 *
 * Attach [ChatAutoScrollState.nestedScrollConnection] to the scrollable list via `Modifier.nestedScroll(...)`
 * so upward user drags disengage auto-follow immediately and downward scrolls back to the bottom re-engage it.
 */
@Composable
fun rememberChatAutoScrollState(
    listState: LazyListState,
    itemCount: Int,
    generating: Boolean,
    paused: Boolean = false,
): ChatAutoScrollState {
    val state = remember(listState) { ChatAutoScrollState(listState, initialFollow = !paused) }
    val tolerancePx = with(LocalDensity.current) { 36.dp.roundToPx() }
    val isDraggedState = listState.interactionSource.collectIsDraggedAsState()
    val pausedState = rememberUpdatedState(paused)
    val toleranceState = rememberUpdatedState(tolerancePx)

    var previousPaused by remember(listState) { mutableStateOf(paused) }
    LaunchedEffect(listState, paused) {
        if (paused != previousPaused) {
            previousPaused = paused
            state.onPauseChanged(paused, listState.layoutInfo.toViewportMetrics(), toleranceState.value)
        }
    }

    var wasGenerating by remember(listState) { mutableStateOf(generating) }
    LaunchedEffect(listState, generating) {
        if (generating && !wasGenerating) {
            state.resumeFollowing()
        }
        wasGenerating = generating
    }

    LaunchedEffect(listState, itemCount == 0) {
        if (itemCount == 0 && !pausedState.value) {
            state.resumeFollowing()
        }
    }

    LaunchedEffect(listState, state) {
        snapshotFlow { isDraggedState.value || listState.isScrollInProgress }
            .collect { active ->
                if (!active) {
                    state.onScrollSettled(listState.layoutInfo.toViewportMetrics(), toleranceState.value)
                }
            }
    }

    LaunchedEffect(listState, state) {
        snapshotFlow {
            AutoScrollFrame(
                shouldFollow = state.isAutoFollowing &&
                    !pausedState.value &&
                    !isDraggedState.value &&
                    !listState.isScrollInProgress,
                canScrollForward = listState.canScrollForward,
                metrics = listState.layoutInfo.toViewportMetrics(),
            )
        }
            .conflate()
            .collect { frame ->
                if (!frame.shouldFollow || !frame.canScrollForward) return@collect
                if (!state.isAutoFollowing ||
                    pausedState.value ||
                    isDraggedState.value ||
                    listState.isScrollInProgress ||
                    !listState.canScrollForward
                ) {
                    return@collect
                }
                val liveMetrics = listState.layoutInfo.toViewportMetrics()
                val overflow = bottomOverflowPx(liveMetrics)
                if (overflow <= 0 || liveMetrics.totalItemsCount <= 0) return@collect
                try {
                    if (overflow == Int.MAX_VALUE) {
                        listState.scrollToItem(liveMetrics.totalItemsCount - 1, Int.MAX_VALUE / 2)
                    } else {
                        listState.scrollBy(overflow.toFloat())
                    }
                } catch (e: CancellationException) {
                    // MutatorMutex interrupts a Default-priority scroll with MutationInterruptedException
                    // when a UserInput scroll starts; only rethrow if this effect was cancelled.
                    if (!currentCoroutineContext().isActive) throw e
                }
            }
    }

    return state
}
