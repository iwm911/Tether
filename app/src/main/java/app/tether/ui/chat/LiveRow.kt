package app.tether.ui.chat

import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first

/**
 * What the next frame does with a row that wants to be [natural] px tall and is drawn [shown] px tall.
 * [room] is how far the row's top may still rise before it leaves the screen: null = the list doesn't move at all
 * (everything fits), negative = its top is already above the screen (the user chose the live end), keep following.
 */
internal sealed interface GrowthStep {
    /** Grow to [height] with the end in view: what is above moves up by the difference. */
    data class Glide(val height: Int) : GrowthStep
    /** The reply fills the screen: rise the last [room] px, then stay put while the rest lands below the fold. */
    data class Hold(val room: Int) : GrowthStep
}

internal fun growthStep(shown: Int, natural: Int, stepPx: Int, room: Int?): GrowthStep {
    val step = minOf(stepPx, natural - shown)
    return if (room != null && room in 0..<step) GrowthStep.Hold(room) else GrowthStep.Glide(shown + step)
}

/** Shared by the rows of one list: whether a reply is growing right now (older rows must move with it, not after it). */
internal class LiveGrowth {
    var active by mutableStateOf(false)
}

private class RowHeight(shown: Int) {
    /** What the content measures. */
    var natural by mutableIntStateOf(-1)
    /** What the list is told; -1 = the natural height. */
    var shown by mutableIntStateOf(shown)
}

/**
 * A reply that is being written. Text reaches the phone in chunks of several lines, about one a second, and the list
 * is anchored at its bottom, so each chunk used to shove everything the user was reading up at once.
 *
 * Here the row's height catches up at an even pace instead, so the text glides while the end is followed. Once the
 * reply's first line reaches the top of the screen it stops there ([onHold]): the rest is written below the fold and
 * nothing moves under the reader's eyes. Not following, growth never moves what is on screen.
 *
 * @param fromZero the message has just arrived: unfold it, rather than draw it at full height at once.
 * @param onKeptPlace the row grew by that many px below the reader (bottom-relative positions saved earlier are off by it).
 */
@Composable
internal fun LiveRow(
    rowKey: Any,
    listState: LazyListState,
    growth: LiveGrowth,
    streaming: Boolean,
    fromZero: Boolean,
    following: () -> Boolean,
    onHold: () -> Unit,
    onKeptPlace: (Int) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val h = remember { RowHeight(if (fromZero) 0 else -1) }
    val writing by rememberUpdatedState(streaming)
    val isFollowing by rememberUpdatedState(following)
    val hold by rememberUpdatedState(onHold)
    val keptPlace by rememberUpdatedState(onKeptPlace)
    val minSpeed = with(LocalDensity.current) { 60.dp.toPx() }

    LaunchedEffect(h, listState) {
        // A draft that gets shorter for a moment (Markdown closing) keeps its height: the next words fill it.
        fun behind() = h.natural >= 0 && (h.shown < h.natural || (h.shown > h.natural && !writing))

        /** Takes the full height at once, below the reader: what is on screen stays where it is. */
        fun settle() {
            val delta = h.natural - h.shown
            h.shown = h.natural
            val row = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == rowKey } ?: return
            if (row.index < listState.firstVisibleItemIndex) return
            keptPlace(delta)
            // Applied in the same layout pass as the new height. It would end a drag or fling, so mid-scroll the
            // position is shifted instead.
            if (listState.isScrollInProgress) (listState as ScrollableState).dispatchRawDelta(delta.toFloat())
            else listState.requestScrollToItem(listState.firstVisibleItemIndex, (listState.firstVisibleItemScrollOffset + delta).coerceAtLeast(0))
        }

        fun room(): Int? {
            if (!listState.canScrollBackward && !listState.canScrollForward) return null
            val info = listState.layoutInfo
            val row = info.visibleItemsInfo.firstOrNull { it.key == rowKey } ?: return -1
            return info.viewportEndOffset - info.afterContentPadding - (row.offset + row.size)
        }

        while (true) {
            snapshotFlow { behind() }.first { it }
            if (h.shown < 0) { h.shown = h.natural; continue }
            try {
                var last = withFrameNanos { growth.active = true; it }
                var goal = -1
                var speed = 0f
                var carry = 0f
                while (behind()) withFrameNanos { now ->
                    val dt = ((now - last) / 1e9f).coerceIn(0f, 0.05f)
                    last = now
                    // A reply that is still being written glides even when the list isn't following (the reader
                    // reopened it mid-stream, holding their place): room() keeps what is on screen still. Only the
                    // final landing of a held, no-longer-writing row takes its height at once, below the fold.
                    if (settleAtOnce(following = isFollowing(), writing = writing)) { settle(); return@withFrameNanos }
                    if (h.shown > h.natural) { h.shown = h.natural; return@withFrameNanos }
                    if (goal != h.natural) {
                        goal = h.natural
                        speed = maxOf(minSpeed, (goal - h.shown) / if (writing) GLIDE_S else LAND_S)
                    }
                    carry += speed * dt
                    val px = carry.toInt()
                    carry -= px
                    if (px == 0) return@withFrameNanos
                    when (val s = growthStep(h.shown, h.natural, px, room())) {
                        is GrowthStep.Glide -> h.shown = s.height
                        is GrowthStep.Hold -> {
                            hold()
                            // The last px of the rise count as following; only the rest is below the fold.
                            h.shown += s.room
                            settle()
                        }
                    }
                }
            } finally {
                growth.active = false
            }
        }
    }

    Box(
        modifier
            .clipToBounds()
            .layout { measurable, constraints ->
                val p = measurable.measure(constraints)
                h.natural = p.height
                layout(p.width, if (h.shown < 0) p.height else h.shown) { p.place(0, 0) }
            },
    ) { content() }
}

/**
 * Whether a growing row takes its full height in one step (below the fold, nothing on screen moves) rather than
 * gliding. Following, it always glides. Not following, a reply still being [writing] keeps gliding too — room()
 * keeps the reader's view still — so reopening a session mid-stream streams smoothly instead of jumping a chunk at
 * a time; only its final landing, once it is no longer being written, settles at once.
 */
internal fun settleAtOnce(following: Boolean, writing: Boolean): Boolean = !following && !writing

/** A chunk is spread over about the time until the next one. */
private const val GLIDE_S = 0.9f
private const val LAND_S = 0.35f
