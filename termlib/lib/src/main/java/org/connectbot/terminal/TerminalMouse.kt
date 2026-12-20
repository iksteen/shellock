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

/**
 * How long a first finger waits for a second one before it counts as a press. Without this,
 * every two-finger scroll would start with a click.
 */
private const val TOUCH_PRESS_DELAY_MS = 90L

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
 * One finger is the left button: a tap clicks, a drag presses, moves and releases. Two fingers
 * turn the wheel.
 */
internal suspend fun AwaitPointerEventScope.touchMouseGesture(down: PointerInputChange, reporter: MouseReporter) {
    down.consume()
    val second = try {
        withTimeout(TOUCH_PRESS_DELAY_MS) { awaitSecondFinger(down.id) }
    } catch (_: PointerEventTimeoutCancellationException) {
        SecondFinger.None
    }
    when (second) {
        SecondFinger.Down -> wheelGesture(reporter)

        SecondFinger.Tap -> {
            reporter.button(down.position, MouseButton.LEFT, true)
            reporter.button(down.position, MouseButton.LEFT, false)
        }

        SecondFinger.None -> {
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

        SecondFinger.Cancelled -> {}
    }
}

private enum class SecondFinger { Down, Tap, None, Cancelled }

private suspend fun AwaitPointerEventScope.awaitSecondFinger(first: PointerId): SecondFinger {
    while (true) {
        val event = awaitPointerEvent()
        if (event.changes.any { it.isConsumed }) return SecondFinger.Cancelled
        if (event.changes.count { it.pressed } > 1) return SecondFinger.Down
        val change = event.changes.find { it.id == first } ?: return SecondFinger.Cancelled
        change.consume()
        if (!change.pressed) return SecondFinger.Tap
    }
}

private fun PointerEvent.centroid(): Offset {
    val pressed = changes.filter { it.pressed }
    return pressed.fold(Offset.Zero) { sum, change -> sum + change.position } / pressed.size.toFloat()
}

private suspend fun AwaitPointerEventScope.wheelGesture(reporter: MouseReporter) {
    val steps = WheelSteps(reporter)
    var fingers = currentEvent.changes.count { it.pressed }
    var previous = currentEvent.centroid()
    while (true) {
        val event = awaitPointerEvent()
        event.changes.forEach { it.consume() }
        val pressed = event.changes.count { it.pressed }
        if (pressed == 0) return
        val position = event.centroid()
        // The centre jumps when a finger is added or lifted; that is not movement.
        if (pressed == fingers && pressed > 1) steps.drag(position, position - previous)
        fingers = pressed
        previous = position
    }
}

/** Turns movement into whole wheel steps. Content follows the fingers. */
private class WheelSteps(private val reporter: MouseReporter) {
    private var pending = Offset.Zero

    fun drag(position: Offset, amount: Offset) {
        pending += amount
        val unit = reporter.wheelUnit
        val horizontal = (pending.x / unit.x).toInt()
        val vertical = (pending.y / unit.y).toInt()
        reporter.wheel(position, if (vertical > 0) MouseButton.WHEEL_UP else MouseButton.WHEEL_DOWN, abs(vertical))
        reporter.wheel(position, if (horizontal > 0) MouseButton.WHEEL_LEFT else MouseButton.WHEEL_RIGHT, abs(horizontal))
        pending -= Offset(horizontal * unit.x, vertical * unit.y)
    }
}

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
