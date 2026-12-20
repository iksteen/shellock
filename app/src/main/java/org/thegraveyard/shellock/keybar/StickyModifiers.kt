package org.thegraveyard.shellock.keybar

import androidx.compose.runtime.mutableStateMapOf
import org.connectbot.terminal.ModifierManager

enum class StickyState { OFF, ONCE, LOCKED }

/**
 * Ctrl, Alt and Shift on the key bar: a tap holds the modifier for the next key, a double tap
 * until it is tapped again. The terminal applies them to the on-screen keyboard too.
 */
class StickyModifiers(private val doubleTapMillis: Long = 350, private val now: () -> Long) : ModifierManager {
    private val states = mutableStateMapOf<StickyKey, StickyState>()
    private var lastTap: Pair<StickyKey, Long>? = null

    fun state(key: StickyKey) = states[key] ?: StickyState.OFF

    fun tap(key: StickyKey) {
        val time = now()
        val isDoubleTap = lastTap?.let { it.first == key && time - it.second <= doubleTapMillis } == true
        states[key] = when (state(key)) {
            StickyState.OFF -> StickyState.ONCE
            StickyState.ONCE -> if (isDoubleTap) StickyState.LOCKED else StickyState.OFF
            StickyState.LOCKED -> StickyState.OFF
        }
        lastTap = key to time
    }

    override fun isCtrlActive() = state(StickyKey.CTRL) != StickyState.OFF
    override fun isAltActive() = state(StickyKey.ALT) != StickyState.OFF
    override fun isShiftActive() = state(StickyKey.SHIFT) != StickyState.OFF

    override fun clearTransients() {
        states.filterValues { it == StickyState.ONCE }.keys.forEach { states[it] = StickyState.OFF }
    }
}
