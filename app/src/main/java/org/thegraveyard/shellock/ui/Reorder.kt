package org.thegraveyard.shellock.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.thegraveyard.shellock.R

/** A scrolling column that a drag scrolls when it comes near the top or the bottom. */
@Stable
class DragScroll(val state: ScrollState) {
    internal var bounds: Rect? = null
}

/** The [DragScroll] of the column around, which [ReorderItems] scrolls. */
val LocalDragScroll = staticCompositionLocalOf<DragScroll?> { null }

@Composable
fun rememberDragScroll(): DragScroll {
    val state = rememberScrollState()
    return remember(state) { DragScroll(state) }
}

fun Modifier.verticalDragScroll(area: DragScroll) = onGloballyPositioned { area.bounds = it.boundsInRoot() }.verticalScroll(area.state)

/** What an item of [ReorderItems] needs: its drag handle, and moves for screen readers on its focusable part. */
class ReorderItem internal constructor(val handle: @Composable () -> Unit, val semantics: Modifier, val dragging: Boolean)

/** Where an item is laid out, without the moves of a drag. */
private class Place(val top: Float, val height: Float)

@Stable
private class Reordering {
    var dragged by mutableStateOf<Any?>(null)
    var from by mutableIntStateOf(-1)
    var target by mutableIntStateOf(-1)
    var offset by mutableFloatStateOf(0f)
    var pointer = 0f
    var keys: List<Any> = emptyList()
    val places = mutableMapOf<Any, Place>()

    private fun place(index: Int) = places[keys[index]]

    /** How far the others move to make room. */
    fun room(): Float {
        val dragged = place(from) ?: return 0f
        val gap = (0 until keys.lastIndex).firstNotNullOfOrNull { i ->
            val (a, b) = (place(i) ?: return@firstNotNullOfOrNull null) to (place(i + 1) ?: return@firstNotNullOfOrNull null)
            b.top - a.top - a.height
        } ?: 0f
        return dragged.height + gap
    }

    /** The place where the dragged item lands: where its middle passed the middle of others. */
    fun retarget() {
        val dragged = place(from) ?: return
        val middle = dragged.top + offset + dragged.height / 2
        fun middleOf(index: Int) = place(index)?.let { it.top + it.height / 2 }
        var target = from
        while (target < keys.lastIndex && middle > (middleOf(target + 1) ?: Float.MAX_VALUE)) target++
        while (target > 0 && middle < (middleOf(target - 1) ?: -Float.MAX_VALUE)) target--
        this.target = target
    }

    fun finish(onMove: (Int, Int) -> Unit) {
        val (from, target) = from to target
        dragged = null
        offset = 0f
        this.from = -1
        this.target = -1
        if (from >= 0 && target >= 0 && from != target) onMove(from, target)
    }

    suspend fun scroll(area: DragScroll, edge: Float) {
        while (true) {
            withFrameNanos {}
            val bounds = area.bounds ?: continue
            val speed = when {
                pointer < bounds.top + edge -> -((bounds.top + edge - pointer) / edge).coerceAtMost(1f)
                pointer > bounds.bottom - edge -> ((pointer - bounds.bottom + edge) / edge).coerceAtMost(1f)
                else -> 0f
            }
            if (speed != 0f) {
                // The item moves with what scrolls, while the finger stays.
                offset += area.state.scrollBy(speed * edge / 4)
                retarget()
            }
        }
    }
}

/**
 * Items of a column that are put in another order by dragging their handle. [onMove] takes the item
 * at the first index out and puts it in at the second.
 */
@Composable
fun <T : Any> ReorderItems(
    items: List<T>,
    label: (T) -> String,
    onMove: (from: Int, to: Int) -> Unit,
    shape: Shape = RectangleShape,
    content: @Composable (index: Int, item: T, reorder: ReorderItem) -> Unit,
) {
    val reordering = remember { Reordering() }
    val area = LocalDragScroll.current
    val currentOnMove by rememberUpdatedState(onMove)
    val edge = with(LocalDensity.current) { 64.dp.toPx() }
    val elevation = with(LocalDensity.current) { 8.dp.toPx() }
    // Equal items, such as a snippet that runs twice, are told apart by how many came before.
    val seen = mutableMapOf<T, Int>()
    reordering.keys = items.map { it to seen.merge(it, 1, Int::plus) }
    items.forEachIndexed { index, item ->
        val itemKey = reordering.keys[index]
        key(itemKey) {
            val currentIndex by rememberUpdatedState(index)
            val dragging = reordering.dragged == itemKey
            val shift = remember { Animatable(0f) }
            val room = when {
                reordering.dragged == null || dragging -> 0f
                index in reordering.from + 1..reordering.target -> -reordering.room()
                index in reordering.target until reordering.from -> reordering.room()
                else -> 0f
            }
            LaunchedEffect(room, reordering.dragged == null) {
                // When the drag ends, the items are laid out in their new places at once.
                if (reordering.dragged == null) shift.snapTo(0f) else shift.animateTo(room)
            }
            var handlePlace by remember { mutableStateOf<LayoutCoordinates?>(null) }
            val name = label(item)
            val actions = listOfNotNull(
                if (index > 0) CustomAccessibilityAction("Move $name earlier") { currentOnMove(currentIndex, currentIndex - 1); true } else null,
                if (index < items.lastIndex) CustomAccessibilityAction("Move $name later") { currentOnMove(currentIndex, currentIndex + 1); true } else null,
            )
            val handle: @Composable () -> Unit = {
                AppIcon(
                    R.drawable.ic_drag, null,
                    Modifier
                        .onGloballyPositioned { handlePlace = it }
                        .pointerInput(itemKey) {
                            coroutineScope {
                                var scrolling: Job? = null
                                detectVerticalDragGestures(
                                    onDragStart = { position ->
                                        reordering.dragged = itemKey
                                        reordering.from = currentIndex
                                        reordering.target = currentIndex
                                        reordering.offset = 0f
                                        reordering.pointer = handlePlace?.localToRoot(position)?.y ?: 0f
                                        if (area != null) scrolling = launch { reordering.scroll(area, edge) }
                                    },
                                    onDragEnd = {
                                        scrolling?.cancel()
                                        reordering.finish(currentOnMove)
                                    },
                                    onDragCancel = {
                                        scrolling?.cancel()
                                        reordering.finish(currentOnMove)
                                    },
                                    onVerticalDrag = { change, amount ->
                                        change.consume()
                                        reordering.offset += amount
                                        reordering.pointer += amount
                                        reordering.retarget()
                                    },
                                )
                            }
                        }
                        // Screen readers move items with the actions instead.
                        .clearAndSetSemantics {}
                        // The icon at its own size, in the middle of a larger area to touch.
                        .size(48.dp)
                        .padding(12.dp),
                )
            }
            Box(
                Modifier
                    .onGloballyPositioned { reordering.places[itemKey] = Place(it.positionInParent().y, it.size.height.toFloat()) }
                    .zIndex(if (dragging) 1f else 0f)
                    .graphicsLayer {
                        translationY = if (dragging) reordering.offset else shift.value
                        if (dragging) {
                            shadowElevation = elevation
                            this.shape = shape
                        }
                    }
                    .then(if (dragging) Modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest, shape) else Modifier),
            ) {
                content(index, item, ReorderItem(handle, Modifier.semantics { customActions = actions }, dragging))
            }
        }
    }
}

/** The list with the item at [from] taken out and put in at [to]. */
fun <T> List<T>.moved(from: Int, to: Int): List<T> = toMutableList().apply { add(to, removeAt(from)) }
