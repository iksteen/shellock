package org.thegraveyard.shellock.keybar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyBarModelTest {
    @Test
    fun theDefaultBarHasTheUsualUnixKeys() {
        val labels = DefaultKeyBar.map(BarKey::label)
        val wanted = listOf("Esc", "Tab", "Ctrl", "Alt", "~", "↑", "↓", "←", "→", "PgUp", "PgDn", "Home", "End")
        assertTrue(labels.containsAll(wanted))
        assertTrue(DefaultKeyBar.first { it.label == "↑" }.repeats)
        assertFalse(DefaultKeyBar.first { it.label == "Esc" }.repeats)
        assertEquals("^C", DefaultKeyBar.first { it.label == "Ctrl" }.alternates.first().label)
        assertEquals(12, DefaultKeyBar.first { it.label == "Esc" }.alternates.size)
    }

    @Test
    fun everyActionSurvivesStorage() {
        val bar = DefaultKeyBar + BarKey(
            KeyAction.Special(SpecialKey.LEFT, ctrl = true, alt = true, shift = true),
            name = "word",
            alternates = listOf(KeyAction.Text("ls -la"), KeyAction.Sticky(StickyKey.SHIFT), KeyAction.Combo("x", alt = true)),
        )
        assertEquals(bar, decodeKeyBar(encodeKeyBar(bar)))
        assertNull(decodeKeyBar("[{\"action\":{\"type\":\"from the future\"}}]"))
        assertNull(decodeKeyBar("nonsense"))
    }
}
