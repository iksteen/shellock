/*
 * Shellock
 * SPDX-License-Identifier: Apache-2.0
 */
package org.connectbot.terminal

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import kotlin.math.abs

/** Which mouse events the remote application asked for (DECSET 1000, 1002 and 1003). */
enum class MouseMode {
    /** No events; touches select text and scroll the history. */
    Off,

    /** Button presses and releases. */
    Click,

    /** Also movement while a button is held. */
    Drag,

    /** Also movement without a button. */
    Move,
}

/** Button numbers as libvterm counts them. */
object MouseButton {
    const val LEFT = 1
    const val MIDDLE = 2
    const val RIGHT = 3
    const val WHEEL_UP = 4
    const val WHEEL_DOWN = 5
    const val WHEEL_LEFT = 6
    const val WHEEL_RIGHT = 7
}

/** Translates pointer positions to terminal mouse events for one gesture. */
internal class MouseReporter(
    private val terminal: TerminalEmulator,
    private val cellWidth: Float,
    private val cellHeight: Float,
    private val modifierManager: ModifierManager?,
) {
    var modifiers = 0

    fun readModifiers(keyboard: PointerKeyboardModifiers) {
        val ctrl = keyboard.isCtrlPressed || modifierManager?.isCtrlActive() == true
        val alt = keyboard.isAltPressed || modifierManager?.isAltActive() == true
        val shift = keyboard.isShiftPressed || modifierManager?.isShiftActive() == true
        modifiers = (if (shift) 1 else 0) or (if (alt) 2 else 0) or (if (ctrl) 4 else 0)
    }

    private fun row(position: Offset) = (position.y / cellHeight).toInt().coerceIn(0, terminal.dimensions.rows - 1)

    private fun column(position: Offset) = (position.x / cellWidth).toInt().coerceIn(0, terminal.dimensions.columns - 1)

    fun move(position: Offset) = terminal.dispatchMouseMove(modifiers, row(position), column(position))

    fun button(position: Offset, button: Int, pressed: Boolean) = terminal.dispatchMouseButton(modifiers, row(position), column(position), button, pressed)

    /** The movement that makes one step of the wheel: a row, or two columns. */
    val wheelUnit = Offset(cellWidth * 2, cellHeight)

    fun wheel(position: Offset, button: Int, steps: Int) = repeat(steps) { button(position, button, true) }
}

/**
 * A tap clicks and a swipe turns the wheel, also with two fingers. Holding still first presses
 * the left button, until the finger is lifted.
 */
/** [onTap] can take a tap for itself, by returning true, instead of the program getting a click. */
internal suspend fun AwaitPointerEventScope.touchMouseGesture(
    down: PointerInputChange,
    reporter: MouseReporter,
    onTap: (Offset) -> Boolean,
    onHold: () -> Unit,
) {
    down.consume()
    val start = try {
        withTimeout(viewConfiguration.longPressTimeoutMillis) { awaitTouchStart(down) }
    } catch (_: PointerEventTimeoutCancellationException) {
        TouchStart.Hold
    }
    when (start) {
        TouchStart.Tap -> if (!onTap(down.position)) {
            reporter.button(down.position, MouseButton.LEFT, true)
            reporter.button(down.position, MouseButton.LEFT, false)
        }

        TouchStart.Swipe -> wheelGesture(down.position, reporter)

        TouchStart.SecondFinger -> wheelGesture(currentEvent.centroid(), reporter)

        TouchStart.Hold -> {
            onHold()
            dragGesture(down, reporter)
        }

        TouchStart.Cancelled -> {}
    }
}

private enum class TouchStart { Tap, Swipe, SecondFinger, Hold, Cancelled }

private suspend fun AwaitPointerEventScope.awaitTouchStart(down: PointerInputChange): TouchStart {
    while (true) {
        val event = awaitPointerEvent()
        if (event.changes.any { it.isConsumed }) return TouchStart.Cancelled
        if (event.changes.count { it.pressed } > 1) return TouchStart.SecondFinger
        val change = event.changes.find { it.id == down.id } ?: return TouchStart.Cancelled
        change.consume()
        if (!change.pressed) return TouchStart.Tap
        if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) return TouchStart.Swipe
    }
}

private suspend fun AwaitPointerEventScope.dragGesture(down: PointerInputChange, reporter: MouseReporter) {
    var position = down.position
    reporter.button(position, MouseButton.LEFT, true)
    try {
        while (true) {
            val change = awaitPointerEvent().changes.find { it.id == down.id } ?: break
            if (change.isConsumed) break
            position = change.position
            reporter.move(position)
            change.consume()
            if (change.changedToUpIgnoreConsumed() || !change.pressed) break
        }
    } finally {
        // Also when the gesture is cancelled: a button must never stay down.
        reporter.button(position, MouseButton.LEFT, false)
    }
}

private fun PointerEvent.centroid(): Offset {
    val pressed = changes.filter { it.pressed }
    return pressed.fold(Offset.Zero) { sum, change -> sum + change.position } / pressed.size.toFloat()
}

/** @param start where the fingers went down. The wheel turns there, so that it stays in one pane. */
private suspend fun AwaitPointerEventScope.wheelGesture(start: Offset, reporter: MouseReporter) {
    val steps = WheelSteps(start, reporter)
    val atLeast = currentEvent.changes.count { it.pressed }
    var fingers = atLeast
    var previous = currentEvent.centroid()
    steps.drag(previous - start)
    while (true) {
        val event = awaitPointerEvent()
        event.changes.forEach { it.consume() }
        val pressed = event.changes.count { it.pressed }
        if (pressed == 0) return
        val position = event.centroid()
        // The centre jumps when a finger is added or lifted; that is not movement.
        if (pressed == fingers && pressed >= atLeast) steps.drag(position - previous)
        fingers = pressed
        previous = position
    }
}

/** Turns movement into whole wheel steps, along one axis per gesture. Content follows the fingers. */
private class WheelSteps(private val position: Offset, private val reporter: MouseReporter) {
    private var pending = Offset.Zero
    private var vertical: Boolean? = null

    fun drag(amount: Offset) {
        pending += amount
        val unit = reporter.wheelUnit
        val columns = pending.x / unit.x
        val rows = pending.y / unit.y
        if (vertical == null && maxOf(abs(columns), abs(rows)) >= 1) vertical = abs(rows) >= abs(columns)
        when (vertical) {
            true -> {
                reporter.wheel(position, if (rows > 0) MouseButton.WHEEL_UP else MouseButton.WHEEL_DOWN, abs(rows.toInt()))
                pending -= Offset(0f, rows.toInt() * unit.y)
            }

            false -> {
                reporter.wheel(position, if (columns > 0) MouseButton.WHEEL_LEFT else MouseButton.WHEEL_RIGHT, abs(columns.toInt()))
                pending -= Offset(columns.toInt() * unit.x, 0f)
            }

            null -> {}
        }
    }
}

/**
 * Scrolls a full-screen program that does not use the mouse, such as `less`, with the arrow keys.
 *
 * @param rows positive to go back
 */
internal fun TerminalEmulator.scrollWithArrowKeys(rows: Int) = repeat(abs(rows)) { dispatchKey(0, if (rows > 0) VTermKey.UP else VTermKey.DOWN) }

private val PointerEvent.terminalButtons: Set<Int>
    get() = buildSet {
        if (buttons.isPrimaryPressed) add(MouseButton.LEFT)
        if (buttons.isTertiaryPressed) add(MouseButton.MIDDLE)
        if (buttons.isSecondaryPressed) add(MouseButton.RIGHT)
    }

/** A physical mouse, from the first button that goes down until all are up. */
internal suspend fun AwaitPointerEventScope.physicalMouseGesture(down: PointerInputChange, reporter: MouseReporter) {
    var held = emptySet<Int>()
    var position = down.position
    fun update(buttons: Set<Int>) {
        (held - buttons).forEach { reporter.button(position, it, false) }
        (buttons - held).forEach { reporter.button(position, it, true) }
        held = buttons
    }
    try {
        down.consume()
        update(currentEvent.terminalButtons)
        while (held.isNotEmpty()) {
            val event = awaitPointerEvent()
            val change = event.changes.find { it.id == down.id } ?: break
            position = change.position
            reporter.move(position)
            update(if (change.pressed) event.terminalButtons else emptySet())
            change.consume()
        }
    } finally {
        update(emptySet())
    }
}

internal val PointerInputChange.isPhysicalMouse get() = type == PointerType.Mouse
