package org.thegraveyard.shellock.keybar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyBarModelTest {
    @Test
    fun modifiersStayOnAfterKeysThatMove() {
        val moving = listOf(SpecialKey.UP, SpecialKey.DOWN, SpecialKey.LEFT, SpecialKey.RIGHT, SpecialKey.HOME, SpecialKey.END, SpecialKey.PAGE_UP, SpecialKey.PAGE_DOWN)
        assertEquals(moving, SpecialKey.entries.filter { KeyAction.Special(it).keepsModifiers })
        assertFalse(KeyAction.Text("a").keepsModifiers)
        assertFalse(KeyAction.Combo("c").keepsModifiers)
    }

    @Test
    fun theDefaultBarHasTheUsualUnixKeys() {
        val labels = DefaultKeyBar.map(BarKey::label)
        assertTrue(labels.containsAll(listOf("Esc", "Tab", "Ctrl", "Alt", "~")))
        assertTrue(BarKey(KeyAction.Special(SpecialKey.UP)).repeats)
        assertFalse(DefaultKeyBar.first { it.label == "Esc" }.repeats)
        assertEquals("^C", DefaultKeyBar.first { it.label == "Ctrl" }.alternates.first().label)
        assertEquals(12, DefaultKeyBar.first { it.label == "Esc" }.alternates.size)
        assertTrue(DefaultKeyBar.any { it.action == KeyAction.Keypad })
    }

    @Test
    fun theKeypadHasEachMovementKeyOnce() {
        val keys = KeypadLayout.flatten().filterNotNull()
        val wanted = listOf(SpecialKey.UP, SpecialKey.DOWN, SpecialKey.LEFT, SpecialKey.RIGHT, SpecialKey.HOME, SpecialKey.END, SpecialKey.PAGE_UP, SpecialKey.PAGE_DOWN)
        assertEquals(wanted.toSet(), keys.toSet())
        assertEquals(wanted.size, keys.size)
        assertTrue(KeypadLayout.all { it.size == 3 })
    }

    @Test
    fun everyActionSurvivesStorage() {
        val bar = DefaultKeyBar + BarKey(
            KeyAction.Special(SpecialKey.LEFT, ctrl = true, alt = true, shift = true),
            name = "word",
            alternates = listOf(KeyAction.Text("ls -la"), KeyAction.Sticky(StickyKey.SHIFT), KeyAction.Combo("x", alt = true)),
        ) + BarKey(KeyAction.Keypad, name = "pad")
        assertEquals(bar, decodeKeyBar(encodeKeyBar(bar)))
        assertTrue(encodeKeyBar(listOf(BarKey(KeyAction.Keypad))).contains("\"keypad\""))
        assertNull(decodeKeyBar("[{\"action\":{\"type\":\"from the future\"}}]"))
        assertNull(decodeKeyBar("nonsense"))
    }
}
