package org.thegraveyard.shellock.keybar

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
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
import kotlin.math.roundToInt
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
    onNextSession: () -> Unit,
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
            // An IconButton, which only knows taps. Holding it goes to the next session.
            Box(
                Modifier.minimumInteractiveComponentSize().size(40.dp).clip(CircleShape).combinedClickable(
                    role = Role.Button,
                    onLongClickLabel = "Next session",
                    onLongClick = onNextSession,
                    onClick = onSessions,
                ),
                contentAlignment = Alignment.Center,
            ) { AppIcon(R.drawable.ic_sessions, "Sessions") }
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
    val keypad = key.action == KeyAction.Keypad
    val keypadOpen = keypad && KeypadState.open
    val act by rememberUpdatedState { action: KeyAction ->
        if (action == KeyAction.Keypad) KeypadState.open = !KeypadState.open else currentOnAction(action)
    }
    val lit = sticky == StickyState.LOCKED || keypadOpen

    Box(
        Modifier
            .height(BarHeight)
            .padding(vertical = 4.dp)
            .widthIn(min = 44.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(
                when {
                    lit -> MaterialTheme.colorScheme.primary
                    sticky == StickyState.ONCE -> MaterialTheme.colorScheme.primaryContainer
                    pressed -> MaterialTheme.colorScheme.surfaceContainerHighest
                    else -> MaterialTheme.colorScheme.surfaceContainerHigh
                },
            )
            .onGloballyPositioned { coordinates = it }
            .pointerInput(key) {
                awaitEachGesture {
                    awaitFirstDown()
                    pressed = true
                    try {
                        when (awaitPress(viewConfiguration.longPressTimeoutMillis)) {
                            Press.TAP -> {
                                haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                                act(key.action)
                            }

                            Press.LONG -> when {
                                key.alternates.isNotEmpty() -> {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    popup.open(coordinates?.localToScreen(currentEvent.changes.first().position))
                                    val index = awaitAlternate(popup) { coordinates?.localToScreen(it) }
                                    if (index != null) act(key.alternates[index])
                                }

                                key.repeats -> {
                                    do act(key.action) while (awaitPress(REPEAT_MILLIS) == Press.LONG)
                                }

                                // Held without a special meaning: still a tap.
                                else -> if (waitForUpOrCancellation() != null) act(key.action)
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
                if (keypad) stateDescription = if (keypadOpen) "open" else "closed"
                onClick {
                    act(key.action)
                    true
                }
                // The keypad's keys too, as its popup is out of reach of a screen reader.
                val keypadKeys = if (keypad) KeypadLayout.flatten().filterNotNull().map { KeyAction.Special(it) } else emptyList()
                customActions = (key.alternates + keypadKeys).map {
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
            color = if (lit) MaterialTheme.colorScheme.onPrimary else LocalContentColor.current,
            fontFamily = FontFamily.Monospace,
            fontSize = 14.sp,
            maxLines = 1,
        )
        if (popup.isOpen) Alternates(key.alternates, popup)
        if (keypadOpen) Keypad(currentOnAction)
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

    /** Where the finger is. */
    var finger by mutableStateOf<Offset?>(null)
    val bounds = mutableStateListOf<Rect?>().apply { repeat(size) { add(null) } }

    /** The alternate nearest to the finger, from the moment the popup is laid out. */
    val selected: Int get() = finger?.let(::at) ?: 0

    fun open(finger: Offset?) {
        this.finger = finger
        isOpen = true
    }

    fun close() {
        isOpen = false
    }

    /** The nearest alternate, or none when the finger is well below them. */
    private fun at(finger: Offset): Int {
        val known = bounds.withIndex().filter { it.value != null }
        val bottom = known.maxOfOrNull { it.value!!.bottom } ?: return 0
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

private suspend fun AwaitPointerEventScope.awaitAlternate(popup: AlternatesState, toScreen: (Offset) -> Offset?): Int? {
    while (true) {
        val event = awaitPointerEvent()
        val change = event.changes.first()
        if (!change.pressed) {
            change.consume()
            return popup.selected.takeIf { it != AlternatesState.NOTHING }
        }
        toScreen(change.position)?.let { popup.finger = it }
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
                                    .onGloballyPositioned {
                                        val bounds = Rect(it.positionOnScreen(), it.size.toSize())
                                        if (state.bounds[index] != bounds) state.bounds[index] = bounds
                                    },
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

/** Whether the keypad is open, and where it was moved to from its place above its key. Kept while the app runs. */
private object KeypadState {
    var open by mutableStateOf(false)
    var offset by mutableStateOf(Offset.Zero)
}

/** The offsets that keep the keypad inside the free area, as of its last placement. */
private class KeypadLimits {
    var offsets = Rect.Zero
}

/**
 * Above its key, moved by [offset], within [area]: the window without its bars and the keyboard.
 * The window size is not taken from Compose's popup, whose idea of it may leave out those parts.
 * It never goes lower than its key, so that it cannot cover the key bar and the key that closes it.
 */
private class KeypadPlacement(private val offset: Offset, private val area: IntRect, private val limits: KeypadLimits) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val x = anchorBounds.center.x - popupContentSize.width / 2f
        val y = anchorBounds.top - popupContentSize.height.toFloat()
        val maxX = (area.right - popupContentSize.width).coerceAtLeast(area.left)
        val maxY = (minOf(area.bottom, anchorBounds.top) - popupContentSize.height).coerceAtLeast(area.top)
        limits.offsets = Rect(area.left - x, area.top - y, maxX - x, maxY - y)
        return IntOffset((x + offset.x).roundToInt().coerceIn(area.left, maxX), (y + offset.y).roundToInt().coerceIn(area.top, maxY))
    }
}

/**
 * Open until its key is tapped again. Touches around it reach the terminal and the keyboard: it
 * cannot take focus, or the keyboard would disappear. Its centre moves it, and a double tap
 * there puts it back above its key.
 */
@Composable
private fun Keypad(onAction: (KeyAction) -> Unit) {
    val limits = remember { KeypadLimits() }
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val window = LocalWindowInfo.current.containerSize
    val safe = WindowInsets.safeDrawing
    val area = IntRect(
        safe.getLeft(density, direction),
        safe.getTop(density),
        window.width - safe.getRight(density, direction),
        window.height - safe.getBottom(density),
    )
    val placement = remember(KeypadState.offset, area) { KeypadPlacement(KeypadState.offset, area, limits) }
    Popup(placement, properties = PopupProperties(focusable = false, dismissOnClickOutside = false, clippingEnabled = false)) {
        Surface(
            Modifier.padding(6.dp),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            shadowElevation = 6.dp,
        ) {
            Column(Modifier.padding(4.dp), Arrangement.spacedBy(4.dp)) {
                KeypadLayout.forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        row.forEach { if (it == null) KeypadHandle(limits) else KeypadKey(it, onAction) }
                    }
                }
            }
        }
    }
}

/**
 * Drags the keypad. Measured on the screen, because the popup moves along under the finger.
 * Stops at the edges, so that dragging back moves it at once.
 */
@Composable
private fun KeypadHandle(limits: KeypadLimits) {
    val haptics = LocalHapticFeedback.current
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    Box(
        Modifier
            .size(KeypadKeyWidth, KeypadKeyHeight)
            .onGloballyPositioned { coordinates = it }
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { KeypadState.offset = Offset.Zero }) }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val from = coordinates?.localToScreen(down.position) ?: return@awaitEachGesture
                    val start = KeypadState.offset
                    var dragging = false
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        val moved = (coordinates?.localToScreen(change.position) ?: break) - from
                        if (!dragging && moved.getDistance() > viewConfiguration.touchSlop) {
                            dragging = true
                            haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                        }
                        if (dragging) {
                            change.consume()
                            val allowed = limits.offsets
                            val next = start + moved
                            KeypadState.offset = Offset(next.x.coerceIn(allowed.left, allowed.right), next.y.coerceIn(allowed.top, allowed.bottom))
                        }
                    }
                }
            }
            .clearAndSetSemantics { },
        Alignment.Center,
    ) {
        Text("✥", color = LocalContentColor.current.copy(alpha = 0.45f), fontSize = 18.sp)
    }
}

private val KeypadKeyWidth = 60.dp
private val KeypadKeyHeight = 48.dp

/** Types on release; the arrows and page keys repeat while held. Sliding off cancels. */
@Composable
private fun KeypadKey(key: SpecialKey, onAction: (KeyAction) -> Unit) {
    val haptics = LocalHapticFeedback.current
    val currentOnAction by rememberUpdatedState(onAction)
    var pressed by remember { mutableStateOf(false) }
    val action = KeyAction.Special(key)
    Box(
        Modifier
            .size(KeypadKeyWidth, KeypadKeyHeight)
            .clip(RoundedCornerShape(8.dp))
            .background(if (pressed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerLow)
            .pointerInput(key) {
                awaitEachGesture {
                    awaitFirstDown()
                    pressed = true
                    try {
                        when (awaitPress(viewConfiguration.longPressTimeoutMillis)) {
                            Press.TAP -> {
                                haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                                currentOnAction(action)
                            }

                            Press.LONG -> if (key.repeats) {
                                do currentOnAction(action) while (awaitPress(REPEAT_MILLIS) == Press.LONG)
                            } else if (waitForUpOrCancellation() != null) {
                                currentOnAction(action)
                            }

                            Press.CANCELLED -> {}
                        }
                    } finally {
                        pressed = false
                    }
                }
            }
            .clearAndSetSemantics {
                role = Role.Button
                contentDescription = key.label
                onClick {
                    currentOnAction(action)
                    true
                }
            },
        Alignment.Center,
    ) {
        Text(
            key.label,
            color = if (pressed) MaterialTheme.colorScheme.onPrimary else LocalContentColor.current,
            fontFamily = FontFamily.Monospace,
            fontSize = 15.sp,
            maxLines = 1,
        )
    }
}
