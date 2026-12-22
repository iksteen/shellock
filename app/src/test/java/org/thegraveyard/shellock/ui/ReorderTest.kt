package org.thegraveyard.shellock.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp-mdpi", application = android.app.Application::class)
class ReorderTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private var items by mutableStateOf(listOf("a", "b", "c", "d"))
    private lateinit var area: DragScroll

    /** Rows of 60 dp with 12 dp between them, in a column of [height]. */
    private fun show(height: Int = 800) = compose.setContent {
        area = rememberDragScroll()
        CompositionLocalProvider(LocalDragScroll provides area) {
            Column(Modifier.height(height.dp).verticalDragScroll(area), Arrangement.spacedBy(12.dp)) {
                ReorderItems(items, label = { it }, onMove = { from, to -> items = items.moved(from, to) }) { _, item, reorder ->
                    Row(Modifier.height(60.dp)) {
                        reorder.handle()
                        Text(item, Modifier.padding(12.dp).then(reorder.semantics))
                    }
                }
            }
        }
    }

    /** The middle of the handle of an item, which is left of its text. */
    private fun handle(item: String): Offset {
        val text = compose.onNodeWithText(item).fetchSemanticsNode().boundsInRoot
        return Offset(text.left - 24f, text.center.y)
    }

    @Test
    fun draggingTheHandleMovesAnItemPastTheMiddleOfOthers() {
        show()
        val start = handle("a")
        // Each row with its space takes 72 dp: past the middle of c, not of d.
        compose.onRoot().performTouchInput {
            down(start)
            for (step in 1..20) moveTo(start + Offset(0f, step * 9f))
            up()
        }
        compose.waitForIdle()
        assertEquals(listOf("b", "c", "a", "d"), items)

        val back = handle("a")
        compose.onRoot().performTouchInput {
            down(back)
            for (step in 1..20) moveTo(back - Offset(0f, step * 10f))
            up()
        }
        compose.waitForIdle()
        assertEquals(listOf("a", "b", "c", "d"), items)
    }

    @Test
    fun aShortDragLeavesTheOrder() {
        show()
        val start = handle("b")
        compose.onRoot().performTouchInput {
            down(start)
            for (step in 1..10) moveTo(start + Offset(0f, step * 3f))
            up()
        }
        compose.waitForIdle()
        assertEquals(listOf("a", "b", "c", "d"), items)
    }

    @Test
    fun holdingNearTheBottomScrolls() {
        items = List(20) { "item $it" }
        show(height = 300)
        val start = handle("item 0")
        compose.mainClock.autoAdvance = false
        compose.onRoot().performTouchInput {
            down(start)
            for (step in 1..25) moveTo(start + Offset(0f, step * 11f))
        }
        compose.mainClock.advanceTimeBy(1500)
        compose.onRoot().performTouchInput { up() }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertTrue("scrolled ${area.state.value}", area.state.value > 0)
        assertTrue("$items", items.indexOf("item 0") > 4)
    }

    @Test
    fun screenReadersMoveItemsWithActions() {
        show()
        val actions = compose.onNodeWithText("b").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Move b earlier", "Move b later"), actions.map { it.label })
        actions.last().action()
        compose.waitForIdle()
        assertEquals(listOf("a", "c", "b", "d"), items)
        val first = compose.onNodeWithText("a").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Move a later"), first.map { it.label })
    }
}
