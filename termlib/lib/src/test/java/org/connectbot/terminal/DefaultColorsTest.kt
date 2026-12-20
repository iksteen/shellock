/*
 * Shellock
 * SPDX-License-Identifier: Apache-2.0
 */
package org.connectbot.terminal

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DefaultColorsTest {
    private val background = Color(0xFF0B100E)
    private val foreground = Color(0xFFDEE5E0)

    /** Leaving a full-screen program restores the pen from before it. */
    @Test
    fun defaultColorsSurviveTheAlternateScreen() {
        val emulator = TerminalEmulatorFactory.create(initialRows = 4, initialCols = 10) as TerminalEmulatorImpl
        emulator.setDefaultColors(foreground.toArgb(), background.toArgb())
        emulator.writeInput("\u001b[?1049h\u001b[2J\u001b[?1049l\u001b[2Ja".toByteArray())
        shadowOf(android.os.Looper.getMainLooper()).idle()
        emulator.processPendingUpdates()
        val lines = emulator.snapshot.value.lines
        for (line in lines) for (col in 0 until 10) assertEquals(background, line.cells.background(col))
        assertEquals(foreground, lines.first().cells.foreground(0))
    }
}
