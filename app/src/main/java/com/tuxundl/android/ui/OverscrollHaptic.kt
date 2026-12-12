package com.tuxundl.android.ui

import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.util.Haptics
import kotlin.math.abs

/**
 * Scroll edge ("overscroll") haptic, 1.7.39: one light tick when a
 * scrollable page is dragged or flung into its top/bottom (or
 * left/right) edge. Holding the push against the edge does not
 * repeat it; the edge has to be left and hit again for another
 * tick. No visual change: the connection below only observes the
 * nested-scroll leftovers and consumes nothing.
 *
 * Why nested scroll leftovers instead of watching
 * canScrollForward/Backward edges: a leftover delta in
 * [NestedScrollConnection.onPostScroll] is exactly "the user (or
 * their fling) pushed further than the content can go", so a
 * gentle arrival that stops right at the edge, a programmatic
 * scroll, and the initial composition at the top all stay silent
 * without extra bookkeeping. The scroll state is still consulted
 * for one thing leftovers cannot tell apart: content that fits
 * one screen produces leftovers on every drag, and that must not
 * tick — so a container only ticks while it can actually scroll
 * ([isScrollable]).
 *
 * Wiring is a drop-in rename at each container:
 * `.verticalScroll(rememberScrollState())` becomes
 * `.overscrollVerticalScroll()`, `LazyColumn(...)` becomes
 * `OverscrollLazyColumn(...)`. The connection sits outside the
 * scrollable in the modifier chain, so it sees the delta only
 * after the container itself consumed what it could; nested
 * containers each judge their own edge (an inner list ticking
 * before the outer page takes over is intended), and
 * [Haptics.buzzEdge]'s minimum interval keeps a nested pair from
 * double-ticking in the same gesture.
 */
private class OverscrollHapticConnection(
    private val vertical: Boolean,
    private val isScrollable: () -> Boolean,
    private val canMoveTowardStart: () -> Boolean,
    private val canMoveTowardEnd: () -> Boolean,
    private val onEdge: () -> Unit,
) : NestedScrollConnection {

    // One latch per edge: set when the edge ticks, cleared once
    // the container can move away from that edge again.
    private var latchedStart = false
    private var latchedEnd = false

    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset {
        // Only direct drags and the fling they launch count.
        // Relocate (keyboard / bring-into-view) and any other
        // side-effect source stay silent, as does programmatic
        // scrolling that does not come through a gesture.
        if (source != NestedScrollSource.Drag &&
            source != NestedScrollSource.Fling
        ) {
            return Offset.Zero
        }

        if (canMoveTowardStart()) latchedStart = false
        if (canMoveTowardEnd()) latchedEnd = false

        val leftover = if (vertical) available.y else available.x
        if (abs(leftover) <= EDGE_LEFTOVER_THRESHOLD_PX) {
            return Offset.Zero
        }
        if (!isScrollable()) return Offset.Zero

        // Leftover > 0: pushed past the start edge (top / left).
        // Leftover < 0: pushed past the end edge (bottom / right).
        if (leftover > 0f) {
            if (!latchedStart) {
                latchedStart = true
                onEdge()
            }
        } else {
            if (!latchedEnd) {
                latchedEnd = true
                onEdge()
            }
        }
        return Offset.Zero
    }

    private companion object {
        /**
         * Sub-pixel leftovers happen when a drag merely settles
         * onto the edge; that is an arrival, not a hit. A real
         * push or fling keeps producing larger leftovers, so
         * skipping the first tiny one delays nothing.
         */
        const val EDGE_LEFTOVER_THRESHOLD_PX = 1.5f
    }
}

@Composable
private fun rememberOverscrollConnection(
    vertical: Boolean,
    isScrollable: () -> Boolean,
    canMoveTowardStart: () -> Boolean,
    canMoveTowardEnd: () -> Boolean,
): NestedScrollConnection {
    val context = LocalContext.current
    val store = remember(context) { UiStore(context) }
    // The state lambdas read live scroll state, so remembering
    // the first instances is safe even though they are recreated
    // on every recomposition.
    return remember(context) {
        OverscrollHapticConnection(
            vertical = vertical,
            isScrollable = isScrollable,
            canMoveTowardStart = canMoveTowardStart,
            canMoveTowardEnd = canMoveTowardEnd,
            onEdge = { Haptics.buzzEdge(context, store) },
        )
    }
}

/** [verticalScroll] plus the edge tick, owning its scroll state. */
@Composable
fun Modifier.overscrollVerticalScroll(): Modifier =
    overscrollVerticalScroll(rememberScrollState())

/** [verticalScroll] plus the edge tick, for a hoisted [state]. */
@Composable
fun Modifier.overscrollVerticalScroll(
    state: ScrollState,
    enabled: Boolean = true,
): Modifier {
    val connection = rememberOverscrollConnection(
        vertical = true,
        isScrollable = { state.maxValue > 0 },
        canMoveTowardStart = { state.canScrollBackward },
        canMoveTowardEnd = { state.canScrollForward },
    )
    return this
        .nestedScroll(connection)
        .verticalScroll(state, enabled = enabled)
}

/** [horizontalScroll] plus the edge tick, owning its scroll state. */
@Composable
fun Modifier.overscrollHorizontalScroll(): Modifier {
    val state = rememberScrollState()
    val connection = rememberOverscrollConnection(
        vertical = false,
        isScrollable = { state.maxValue > 0 },
        canMoveTowardStart = { state.canScrollBackward },
        canMoveTowardEnd = { state.canScrollForward },
    )
    return this
        .nestedScroll(connection)
        .horizontalScroll(state)
}

/**
 * [LazyColumn] plus the edge tick. Only the parameters this app
 * actually passes are mirrored; the list state is owned here
 * because the tick needs it to tell "fits one screen" apart
 * from "at the edge of a long list".
 */
@Composable
fun OverscrollLazyColumn(
    modifier: Modifier = Modifier,
    reverseLayout: Boolean = false,
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    content: LazyListScope.() -> Unit,
) {
    val state = rememberLazyListState()
    // reverseLayout can flip at runtime (log streaming), and the
    // latch unlock checks below read it through this holder.
    val reversed by rememberUpdatedState(reverseLayout)
    LazyColumn(
        state = state,
        modifier = modifier.overscrollHaptic(state) { reversed },
        reverseLayout = reverseLayout,
        verticalArrangement = verticalArrangement,
        content = content,
    )
}

@Composable
private fun Modifier.overscrollHaptic(
    state: LazyListState,
    reverseLayout: () -> Boolean,
): Modifier {
    // "Start" here is the physical top edge. In a reversed list
    // that is the list's end, so the unlock checks swap sides.
    val connection = rememberOverscrollConnection(
        vertical = true,
        isScrollable = {
            state.canScrollForward || state.canScrollBackward
        },
        canMoveTowardStart = {
            if (reverseLayout()) {
                state.canScrollForward
            } else {
                state.canScrollBackward
            }
        },
        canMoveTowardEnd = {
            if (reverseLayout()) {
                state.canScrollBackward
            } else {
                state.canScrollForward
            }
        },
    )
    return this.nestedScroll(connection)
}

/**
 * Edge tick for the two remaining view-based pages (crash /
 * broken-package fallback), whose scroll root is a plain
 * ScrollView. Observes touches without consuming them: a drag
 * that keeps pushing while the view cannot scroll further in
 * that direction ticks once per edge, same latch rules as the
 * Compose containers. Content that fits (neither direction can
 * scroll) never ticks. A fling into the edge is not observed
 * here — these are fallback pages, drag coverage is enough.
 */
fun View.attachOverscrollHaptic() {
    val store = UiStore(context)
    var lastY = 0f
    var latchedTop = false
    var latchedBottom = false
    setOnTouchListener { view, event ->
        runCatching {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> lastY = event.y
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.y - lastY
                    lastY = event.y
                    if (view.canScrollVertically(-1)) {
                        latchedTop = false
                    }
                    if (view.canScrollVertically(1)) {
                        latchedBottom = false
                    }
                    if (dy > EDGE_DRAG_THRESHOLD_PX &&
                        !view.canScrollVertically(-1) &&
                        view.canScrollVertically(1) &&
                        !latchedTop
                    ) {
                        latchedTop = true
                        Haptics.buzzEdge(view.context, store)
                    } else if (dy < -EDGE_DRAG_THRESHOLD_PX &&
                        !view.canScrollVertically(1) &&
                        view.canScrollVertically(-1) &&
                        !latchedBottom
                    ) {
                        latchedBottom = true
                        Haptics.buzzEdge(view.context, store)
                    }
                }
            }
        }
        false
    }
}

private const val EDGE_DRAG_THRESHOLD_PX = 2f
