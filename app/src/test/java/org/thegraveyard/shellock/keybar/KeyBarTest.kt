package org.thegraveyard.shellock.keybar

import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp-mdpi", application = android.app.Application::class)
class KeyBarTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val symbols = listOf("1", "2", "3", "4", "5", "6")
    private val actions = mutableListOf<KeyAction>()

    private fun show() = compose.setContent {
        val keys = listOf("a", "b", "c", "d").map { BarKey(KeyAction.Text(it)) } +
            BarKey(KeyAction.Text("~"), alternates = symbols.map(KeyAction::Text))
        KeyBar(keys, StickyModifiers { 0L }, keyboardShown = true, {}, {}, {}, { actions += it })
    }

    /** The symbol of the popup that is nearest to the finger, left to right. */
    private fun nearest(x: Float) = symbols.minBy { abs(middle(compose.onNodeWithText(it)) - x) }

    /** On the screen, as the popup has its own window. */
    private fun middle(node: SemanticsNodeInteraction) = node.fetchSemanticsNode().let { it.positionOnScreen.x + it.size.width / 2f }

    private fun key() = compose.onNodeWithContentDescription("~")

    @Test
    fun holdingAKeyChoosesTheSymbolAboveTheFinger() {
        show()
        val finger = middle(key())
        key().performTouchInput {
            down(center)
            advanceEventTime(1000)
            move()
        }
        compose.waitForIdle()
        // The popup is wider than the key, so the one above the finger is not the first.
        val expected = nearest(finger)
        assertNotEquals(symbols.first(), expected)
        key().performTouchInput { up() }
        compose.waitForIdle()
        assertEquals(listOf(KeyAction.Text(expected)), actions)
    }

    @Test
    fun movingTheFingerChoosesAnother() {
        show()
        key().performTouchInput {
            down(center)
            advanceEventTime(1000)
            move()
        }
        compose.waitForIdle()
        val first = middle(compose.onNodeWithText(symbols.first()))
        val start = middle(key())
        key().performTouchInput {
            for (step in 1..10) moveTo(center - Offset((start - first) * step / 10, 0f))
            up()
        }
        compose.waitForIdle()
        assertEquals(listOf(KeyAction.Text(symbols.first())), actions)
    }
}
