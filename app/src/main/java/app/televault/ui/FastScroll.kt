package app.televault.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * Fast-scroll thumb (0.5.9) for long lists: a slim bar on the
 * right edge, faint while idle, clear while scrolling/dragging.
 * Dragging (or tapping) jumps through the list and shows a small
 * bubble with the date/position being landed on. It sits above
 * the list content but is only 28dp wide, so it never fights the
 * selection panel or grid taps.
 */
@Composable
internal fun BoxScope.FastScrollThumb(
    totalItems: Int,
    firstVisibleIndex: Int,
    visibleCount: Int,
    isScrollInProgress: Boolean,
    labelForIndex: (Int) -> String,
    onScrollToIndex: suspend (Int) -> Unit,
) {
    // Hooks first, guard after: crossing the 60-item threshold
    // must not change the slot table (hook-order crash).
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    var trackHeightPx by remember { mutableStateOf(1) }
    val density = LocalDensity.current
    if (totalItems < 60 || visibleCount <= 0 ||
        totalItems <= visibleCount
    ) {
        return
    }
    val thumbHeightDp = 56.dp
    val thumbHeightPx = with(density) { thumbHeightDp.toPx() }

    val fraction = dragFraction ?: (
        firstVisibleIndex.toFloat() /
            (totalItems - visibleCount).coerceAtLeast(1)
        ).coerceIn(0f, 1f)
    val targetIndex = (fraction * (totalItems - 1)).roundToInt()
        .coerceIn(0, totalItems - 1)

    fun scrollToFraction(raw: Float) {
        val clamped = raw.coerceIn(0f, 1f)
        dragFraction = clamped
        val index = (clamped * (totalItems - 1)).roundToInt()
            .coerceIn(0, totalItems - 1)
        scope.launch { onScrollToIndex(index) }
    }

    Box(
        Modifier
            .align(Alignment.CenterEnd)
            .fillMaxHeight()
            .width(20.dp)
            .onSizeChanged { trackHeightPx = it.height.coerceAtLeast(1) }
            // Drag only, no tap detector: a tap on the right edge
            // (row ⋮ menu, grid cell) must reach the content
            // underneath instead of jumping the list.
            .pointerInput(totalItems) {
                detectVerticalDragGestures(
                    onDragStart = { offset ->
                        dragging = true
                        scrollToFraction(offset.y / trackHeightPx)
                    },
                    onDragEnd = {
                        dragging = false
                        dragFraction = null
                    },
                    onDragCancel = {
                        dragging = false
                        dragFraction = null
                    },
                ) { change, _ ->
                    change.consume()
                    scrollToFraction(change.position.y / trackHeightPx)
                }
            },
    ) {
        val thumbOffsetY = (
            fraction * (trackHeightPx - thumbHeightPx)
            ).roundToInt().coerceAtLeast(0)
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .offset { IntOffset(0, thumbOffsetY) }
                .padding(end = 3.dp)
                .width(6.dp)
                .fillMaxHeight(
                    fraction = (thumbHeightDp.value /
                        with(density) { trackHeightPx.toDp().value })
                        .coerceIn(0.02f, 1f),
                )
                .clip(RoundedCornerShape(3.dp))
                .alpha(
                    when {
                        dragging -> 1f
                        isScrollInProgress -> 0.75f
                        else -> 0.3f
                    },
                )
                .background(MaterialTheme.colorScheme.primary),
        )
        if (dragging) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .offset {
                        IntOffset(
                            x = with(density) { (-36).dp.roundToPx() },
                            y = thumbOffsetY,
                        )
                    }
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.primary)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    labelForIndex(targetIndex),
                    color = MaterialTheme.colorScheme.onPrimary,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
internal fun BoxScope.FastScrollThumb(
    state: LazyGridState,
    labelForIndex: (Int) -> String,
) {
    val scope = rememberCoroutineScope()
    FastScrollThumb(
        totalItems = state.layoutInfo.totalItemsCount,
        firstVisibleIndex = state.firstVisibleItemIndex,
        visibleCount = state.layoutInfo.visibleItemsInfo.size,
        isScrollInProgress = state.isScrollInProgress,
        labelForIndex = labelForIndex,
        onScrollToIndex = { index -> state.scrollToItem(index) },
    )
    // scope kept for symmetry with list variant; scrollToItem is
    // called from the thumb's own coroutine.
    @Suppress("UNUSED_EXPRESSION") scope
}

@Composable
internal fun BoxScope.FastScrollThumb(
    state: LazyListState,
    labelForIndex: (Int) -> String,
) {
    FastScrollThumb(
        totalItems = state.layoutInfo.totalItemsCount,
        firstVisibleIndex = state.firstVisibleItemIndex,
        visibleCount = state.layoutInfo.visibleItemsInfo.size,
        isScrollInProgress = state.isScrollInProgress,
        labelForIndex = labelForIndex,
        onScrollToIndex = { index -> state.scrollToItem(index) },
    )
}
