package org.thegraveyard.shellock.keybar

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlin.math.abs
import org.thegraveyard.shellock.R
import org.thegraveyard.shellock.ui.AppIcon

private val BarHeight = 48.dp
private const val ALTERNATES_PER_ROW = 6
private const val REPEAT_MILLIS = 55L

/** Sits between the terminal and the keyboard. Only the keys in the middle scroll. */
@Composable
fun KeyBar(
    keys: List<BarKey>,
    modifiers: StickyModifiers,
    keyboardShown: Boolean,
    onToggleKeyboard: () -> Unit,
    onSessions: () -> Unit,
    onAction: (KeyAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.height(BarHeight), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onToggleKeyboard) {
                AppIcon(R.drawable.ic_keyboard, if (keyboardShown) "Hide keyboard" else "Show keyboard")
            }
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), Arrangement.spacedBy(2.dp)) {
                keys.forEach { Key(it, modifiers, onAction) }
            }
            IconButton(onSessions) { AppIcon(R.drawable.ic_sessions, "Sessions") }
        }
    }
}

@Composable
private fun Key(key: BarKey, modifiers: StickyModifiers, onAction: (KeyAction) -> Unit) {
    val haptics = LocalHapticFeedback.current
    val currentOnAction by rememberUpdatedState(onAction)
    var pressed by remember { mutableStateOf(false) }
    val popup = remember(key) { AlternatesState(key.alternates.size) }
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val sticky = (key.action as? KeyAction.Sticky)?.let { modifiers.state(it.key) } ?: StickyState.OFF

    Box(
        Modifier
            .height(BarHeight)
            .padding(vertical = 4.dp)
            .widthIn(min = 44.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(
                when {
                    sticky == StickyState.LOCKED -> MaterialTheme.colorScheme.primary
                    sticky == StickyState.ONCE -> MaterialTheme.colorScheme.primaryContainer
                    pressed -> MaterialTheme.colorScheme.surfaceContainerHighest
                    else -> MaterialTheme.colorScheme.surfaceContainerHigh
                },
            )
            .onGloballyPositioned { coordinates = it }
            .pointerInput(key) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    pressed = true
                    try {
                        when (awaitPress(viewConfiguration.longPressTimeoutMillis)) {
                            Press.TAP -> {
                                haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                                currentOnAction(key.action)
                            }

                            Press.LONG -> when {
                                key.alternates.isNotEmpty() -> {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    popup.open()
                                    val index = awaitAlternate(popup, down.position) { coordinates?.localToScreen(it) }
                                    if (index != null) currentOnAction(key.alternates[index])
                                }

                                key.repeats -> {
                                    do currentOnAction(key.action) while (awaitPress(REPEAT_MILLIS) == Press.LONG)
                                }

                                // Held without a special meaning: still a tap.
                                else -> if (waitForUpOrCancellation() != null) currentOnAction(key.action)
                            }

                            Press.CANCELLED -> {}
                        }
                    } finally {
                        pressed = false
                        popup.close()
                    }
                }
            }
            .clearAndSetSemantics {
                role = Role.Button
                contentDescription = key.label
                if (key.action is KeyAction.Sticky) stateDescription = sticky.name.lowercase()
                onClick {
                    currentOnAction(key.action)
                    true
                }
                customActions = key.alternates.map {
                    CustomAccessibilityAction(it.label) {
                        currentOnAction(it)
                        true
                    }
                }
            },
        Alignment.Center,
    ) {
        Text(
            key.label,
            Modifier.padding(horizontal = 10.dp),
            color = if (sticky == StickyState.LOCKED) MaterialTheme.colorScheme.onPrimary else LocalContentColor.current,
            fontFamily = FontFamily.Monospace,
            fontSize = 14.sp,
            maxLines = 1,
        )
        if (popup.isOpen) Alternates(key.alternates, popup)
    }
}

private enum class Press { TAP, LONG, CANCELLED }

/** Cancelled when the finger starts to scroll the bar or leaves the key. */
private suspend fun AwaitPointerEventScope.awaitPress(timeout: Long): Press = try {
    withTimeout(timeout) { if (waitForUpOrCancellation() != null) Press.TAP else Press.CANCELLED }
} catch (_: PointerEventTimeoutCancellationException) {
    Press.LONG
}

/** The popup of a long-pressed key. Positions are on the screen, because it has its own window. */
private class AlternatesState(size: Int) {
    var isOpen by mutableStateOf(false)
        private set
    var selected by mutableIntStateOf(0)
    val bounds = arrayOfNulls<Rect>(size)

    fun open() {
        selected = 0
        isOpen = true
    }

    fun close() {
        isOpen = false
    }

    /** The nearest alternate, or none when the finger is well below them. */
    fun at(finger: Offset): Int {
        val known = bounds.withIndex().filter { it.value != null }
        val bottom = known.maxOfOrNull { it.value!!.bottom } ?: return selected
        val height = known.first().value!!.height
        if (finger.y > bottom + height * 3) return NOTHING
        return known.minBy { (_, rect) ->
            val center = rect!!.center
            // The row is decided first. Fingers usually stay below the popup.
            abs(center.y - finger.y.coerceAtMost(bottom - height / 2)) * 100 + abs(center.x - finger.x)
        }.index
    }

    companion object {
        const val NOTHING = -1
    }
}

private suspend fun AwaitPointerEventScope.awaitAlternate(
    popup: AlternatesState,
    start: Offset,
    toScreen: (Offset) -> Offset?,
): Int? {
    var moved = false
    while (true) {
        val event = awaitPointerEvent()
        val change = event.changes.first()
        if (!change.pressed) {
            change.consume()
            return popup.selected.takeIf { it != AlternatesState.NOTHING }
        }
        if ((change.position - start).getDistance() > viewConfiguration.touchSlop) moved = true
        if (moved) toScreen(change.position)?.let { popup.selected = popup.at(it) }
        // Keeps the bar from scrolling along.
        event.changes.forEach { it.consume() }
    }
}

private object AboveAnchor : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val centered = anchorBounds.center.x - popupContentSize.width / 2
        val x = centered.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
        return IntOffset(x, anchorBounds.top - popupContentSize.height)
    }
}

@Composable
private fun Alternates(actions: List<KeyAction>, state: AlternatesState) {
    // Not focusable: the keyboard would disappear.
    Popup(AboveAnchor, properties = PopupProperties(focusable = false, clippingEnabled = false)) {
        Surface(
            Modifier.padding(6.dp),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            shadowElevation = 6.dp,
        ) {
            Column(Modifier.padding(4.dp)) {
                actions.withIndex().chunked(ALTERNATES_PER_ROW).forEach { row ->
                    Row {
                        row.forEach { (index, action) ->
                            val selected = index == state.selected
                            Box(
                                Modifier
                                    .size(48.dp, 44.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest)
                                    .onGloballyPositioned { state.bounds[index] = Rect(it.positionOnScreen(), it.size.toSize()) },
                                Alignment.Center,
                            ) {
                                Text(
                                    action.label,
                                    color = if (selected) MaterialTheme.colorScheme.onPrimary else LocalContentColor.current,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 15.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
