package org.connectbot.terminal

import android.graphics.Typeface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SymbolTypefaceTest {
    private val symbols = Typeface.SERIF
    private val paint = TerminalTextPaint(Typeface.MONOSPACE, 20f, symbols)

    private fun typefaceFor(cell: String) = "-$cell-".toCharArray().let { text ->
        paint.forCell(text, 1, cell.length) { paint.typeface }
    }

    @Test
    fun onlySymbolsUseTheSymbolTypeface() {
        // Play, pause, prompt, Braille, Powerline, and one outside the basic plane.
        for (symbol in listOf("\u23F5", "\u23F8", "\u276F", "\u280B", "\uE0B0", "\uD83E\uDF00")) {
            assertSame(symbol, symbols, typefaceFor(symbol))
        }
        // The last two: box drawing, which is not text, and an explicit request for emoji.
        for (other in listOf("a", "é", "日", "🎉", "e\u0301", "─", "\u23F8\uFE0F")) {
            assertSame(other, Typeface.MONOSPACE, typefaceFor(other))
        }
    }

    @Test
    fun theTextTypefaceReturnsAfterEveryCell() {
        runCatching { paint.forCell(charArrayOf('\u23F5'), 0, 1) { error("drawing failed") } }
        assertSame(Typeface.MONOSPACE, paint.typeface)
        assertEquals(Typeface.MONOSPACE, TerminalTextPaint(Typeface.MONOSPACE, 20f).forCell(charArrayOf('\u23F5'), 0, 1) { paint.typeface })
    }
}
