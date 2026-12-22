/*
 * Shellock
 * SPDX-License-Identifier: Apache-2.0
 */
package org.connectbot.terminal

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Longer than a long press takes. */
private const val HOLD = 600L

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1000dp-h1200dp-xhdpi")
@OptIn(ExperimentalTestApi::class)
class TerminalMouseTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val sent = CopyOnWriteArrayList<String>()
    private val links = CopyOnWriteArrayList<String>()
    private var mouseEnabled by mutableStateOf(true)
    private var ctrl = false
    private lateinit var emulator: TerminalEmulatorImpl

    private val modifiers = object : ModifierManager {
        override fun isCtrlActive() = ctrl
        override fun isAltActive() = false
        override fun isShiftActive() = false
        override fun clearTransients() {
            ctrl = false
        }
    }

    private fun show(modes: String) {
        emulator = TerminalEmulatorFactory.create(
            initialRows = 24,
            initialCols = 80,
            onKeyboardInput = { sent.add(String(it, Charsets.ISO_8859_1)) },
            // As in the app.
            autoDetectUrls = true,
        ) as TerminalEmulatorImpl
        composeTestRule.setContent {
            TerminalWithAccessibility(
                terminalEmulator = emulator,
                modifier = Modifier.size(600.dp, 800.dp),
                modifierManager = modifiers,
                mouseEnabled = mouseEnabled,
                onHyperlinkClick = { links.add(it) },
            )
        }
        composeTestRule.waitForTerminalIdle(emulator)
        receive(modes)
    }

    /** Output of the remote program, until the view shows it. */
    private fun receive(output: String) {
        emulator.writeInput(output.toByteArray())
        composeTestRule.waitForTerminalIdle(emulator)
        // Otherwise up to 12 ms later, on another thread.
        emulator.processPendingUpdates()
        composeTestRule.waitForIdle()
    }

    private fun sent(): String {
        composeTestRule.waitForIdle()
        composeTestRule.waitForTerminalIdle(emulator)
        return sent.joinToString("").also { sent.clear() }
    }

    /** The middle of a cell, counted from 1 like the escape sequences do. */
    private fun cell(column: Int, row: Int): Offset {
        val images = emulator.imageStore
        return Offset((column - 0.5f) * images.cellWidth, (row - 0.5f) * images.cellHeight)
    }

    @Test
    fun aTapClicksInTheEncodingTheApplicationAskedFor() {
        show("\u001b[?1000h\u001b[?1006h")
        assertEquals(MouseMode.Click, emulator.mouseMode.value)
        composeTestRule.onRoot().performTouchInput { click(cell(7, 3)) }
        assertEquals("\u001b[<0;7;3M\u001b[<0;7;3m", sent())

        receive("\u001b[?1006l")
        composeTestRule.onRoot().performTouchInput { click(cell(7, 3)) }
        assertEquals("\u001b[M ${'!' + 6}${'!' + 2}\u001b[M#${'!' + 6}${'!' + 2}", sent())
    }

    @Test
    fun aTapOnALinkOpensItInsteadOfClicking() {
        show("\u001b[?1000h\u001b[?1006h\u001b[3;1Hsee https://example.org/x here")
        composeTestRule.onRoot().performTouchInput { click(cell(12, 3)) }
        assertEquals("", sent())
        assertEquals(listOf("https://example.org/x"), links)

        composeTestRule.onRoot().performTouchInput { click(cell(2, 3)) }
        assertEquals("\u001b[<0;2;3M\u001b[<0;2;3m", sent())
        assertEquals(1, links.size)
    }

    @Test
    fun holdingFirstDrags() {
        show("\u001b[?1002h\u001b[?1006h")
        composeTestRule.onRoot().performTouchInput {
            down(cell(2, 2))
            advanceEventTime(HOLD)
            moveTo(cell(4, 2))
            moveTo(cell(4, 5))
            up()
        }
        assertEquals("\u001b[<0;2;2M\u001b[<32;4;2M\u001b[<32;4;5M\u001b[<0;4;5m", sent())
    }

    @Test
    fun aCancelledDragStillReleases() {
        show("\u001b[?1002h\u001b[?1006h")
        composeTestRule.onRoot().performTouchInput {
            down(cell(2, 2))
            advanceEventTime(HOLD)
            moveTo(cell(4, 2))
            cancel()
        }
        assertEquals("\u001b[<0;2;2M\u001b[<32;4;2M\u001b[<0;4;2m", sent())
    }

    @Test
    fun holdingStillIsALongClick() {
        show("\u001b[?1000h\u001b[?1006h")
        composeTestRule.onRoot().performTouchInput {
            down(cell(2, 2))
            advanceEventTime(HOLD)
            move()
            up()
        }
        assertEquals("\u001b[<0;2;2M\u001b[<0;2;2m", sent())
    }

    private fun swipe(start: Offset, first: Offset, second: Offset = Offset.Zero) = composeTestRule.onRoot().performTouchInput {
        down(start)
        listOf(first, second).forEach {
            advanceEventTime(60)
            moveBy(it)
        }
        up()
    }

    private val row get() = Offset(0f, emulator.imageStore.cellHeight.toFloat())
    private val column get() = Offset(emulator.imageStore.cellWidth.toFloat(), 0f)

    @Test
    fun aSwipeTurnsTheWheelWhereItBegan() {
        show("\u001b[?1002h\u001b[?1006h")
        swipe(cell(5, 10), row * 1.6f, row * 1.6f)
        assertEquals("\u001b[<64;5;10M".repeat(3), sent())
        swipe(cell(5, 10), row * -2.2f)
        assertEquals("\u001b[<65;5;10M".repeat(2), sent())
    }

    @Test
    fun aSwipeStaysOnOneAxis() {
        show("\u001b[?1000h\u001b[?1006h")
        swipe(cell(20, 10), row * 2.2f + column, column * 6f + row * 1f)
        assertEquals("\u001b[<64;20;10M".repeat(3), sent())
        swipe(cell(20, 10), column * 4.2f + row * 0.5f, row * 3f)
        assertEquals("\u001b[<66;20;10M".repeat(2), sent())
    }

    @Test
    fun twoFingersTurnTheWheelWithoutClicking() {
        show("\u001b[?1000h\u001b[?1006h")
        composeTestRule.onRoot().performTouchInput {
            down(0, cell(5, 10))
            advanceEventTime(20)
            down(1, cell(15, 10))
            advanceEventTime(200)
            updatePointerTo(0, cell(5, 10) + row * 2.2f)
            updatePointerTo(1, cell(15, 10) + row * 2.2f)
            move()
            up(0)
            // The finger that is left does not scroll by itself.
            moveBy(1, row * 5f)
            up(1)
        }
        assertEquals("\u001b[<64;10;10M".repeat(2), sent())
    }

    @Test
    fun fullScreenProgramsWithoutMouseScrollWithArrowKeys() {
        show("\u001b[?1049h")
        swipe(cell(5, 10), row * 1.6f, row * 1.6f)
        assertEquals("\u001b[A".repeat(3), sent())
        // In the form the program asked for.
        receive("\u001b[?1h")
        swipe(cell(5, 10), row * -2.2f)
        assertEquals("\u001bOB".repeat(2), sent())
        swipe(cell(5, 10), column * 8f)
        assertEquals("", sent())
        composeTestRule.onRoot().performMouseInput {
            enter(cell(3, 3))
            scroll(1f)
        }
        assertEquals("\u001bOB".repeat(3), sent())
    }

    @Test
    fun noArrowKeysOutsideFullScreenPrograms() {
        show("line\r\n".repeat(60))
        swipe(cell(5, 10), row * 3f)
        assertEquals("", sent())
        // Nor for one that wants the mouse while that is switched off.
        mouseEnabled = false
        receive("\u001b[?1049h\u001b[?1000h")
        swipe(cell(5, 10), row * 3f)
        assertEquals("", sent())
    }

    @Test
    fun modifiersFromTheKeyBarApplyOnce() {
        show("\u001b[?1000h\u001b[?1006h")
        ctrl = true
        repeat(2) { composeTestRule.onRoot().performTouchInput { click(cell(1, 1)) } }
        assertEquals("\u001b[<16;1;1M\u001b[<16;1;1m\u001b[<0;1;1M\u001b[<0;1;1m", sent())
    }

    @Test
    fun physicalMiceHaveButtonsAWheelAndHover() {
        show("\u001b[?1003h\u001b[?1006h")
        composeTestRule.onRoot().performMouseInput {
            enter(cell(3, 3))
            moveTo(cell(4, 4))
            press(MouseButton.Secondary)
            moveTo(cell(5, 4))
            release(MouseButton.Secondary)
            scroll(1f)
        }
        val events = sent()
        val expected = "\u001b[<35;4;4M\u001b[<2;4;4M\u001b[<34;5;4M\u001b[<2;5;4m\u001b[<65;5;4M"
        assertEquals(expected, events.substring(events.indexOf("\u001b[<35;4;4M")))
    }

    @Test
    fun nothingIsSentWhenTheMouseIsSwitchedOffOrUnwanted() {
        show("hello\u001b[?1000h\u001b[?1006h")
        mouseEnabled = false
        composeTestRule.onRoot().performTouchInput { click(cell(2, 1)) }
        assertEquals("", sent())
        mouseEnabled = true
        receive("\u001b[?1000l")
        composeTestRule.onRoot().performTouchInput { click(cell(2, 1)) }
        assertEquals("", sent())
        assertEquals(MouseMode.Off, emulator.mouseMode.value)
    }
}
