package org.thegraveyard.shellock.keybar

import kotlinx.serialization.SerialName
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.connectbot.terminal.VTermKey

@Serializable
/** [moves]: moves the cursor or the view, so that modifiers stay on for the next press. */
enum class SpecialKey(val label: String, val code: Int, val repeats: Boolean = false, val moves: Boolean = false) {
    ESCAPE("Esc", VTermKey.ESCAPE),
    TAB("Tab", VTermKey.TAB),
    ENTER("Enter", VTermKey.ENTER),
    BACKSPACE("⌫", VTermKey.BACKSPACE, true),
    INSERT("Ins", VTermKey.INS),
    DELETE("Del", VTermKey.DEL, true),
    UP("↑", VTermKey.UP, true, true),
    DOWN("↓", VTermKey.DOWN, true, true),
    LEFT("←", VTermKey.LEFT, true, true),
    RIGHT("→", VTermKey.RIGHT, true, true),
    HOME("Home", VTermKey.HOME, moves = true),
    END("End", VTermKey.END, moves = true),
    PAGE_UP("PgUp", VTermKey.PAGEUP, true, true),
    PAGE_DOWN("PgDn", VTermKey.PAGEDOWN, true, true),
    F1("F1", VTermKey.FUNCTION_1),
    F2("F2", VTermKey.FUNCTION_2),
    F3("F3", VTermKey.FUNCTION_3),
    F4("F4", VTermKey.FUNCTION_4),
    F5("F5", VTermKey.FUNCTION_5),
    F6("F6", VTermKey.FUNCTION_6),
    F7("F7", VTermKey.FUNCTION_7),
    F8("F8", VTermKey.FUNCTION_8),
    F9("F9", VTermKey.FUNCTION_9),
    F10("F10", VTermKey.FUNCTION_10),
    F11("F11", VTermKey.FUNCTION_11),
    F12("F12", VTermKey.FUNCTION_12),
}

/**
 * Whether Ctrl, Alt and Shift that hold for one key stay on after this one: after moving, such as
 * with Ctrl+→ to skip words, the next press usually wants them too.
 */
val KeyAction.keepsModifiers get() = this is KeyAction.Special && key.moves

@Serializable
enum class StickyKey(val label: String) { CTRL("Ctrl"), ALT("Alt"), SHIFT("Shift") }

/** What a key on the bar does. */
@Serializable
sealed interface KeyAction {
    val label: String

    /** Types text as is. Active Ctrl and Alt apply if it is a single character. */
    @Serializable
    @SerialName("text")
    data class Text(val text: String) : KeyAction {
        override val label get() = text
    }

    @Serializable
    @SerialName("special")
    data class Special(
        val key: SpecialKey,
        val ctrl: Boolean = false,
        val alt: Boolean = false,
        val shift: Boolean = false,
    ) : KeyAction {
        override val label get() = prefix(ctrl, alt) + (if (shift) "⇧" else "") + key.label
    }

    /** A character with modifiers, such as Ctrl+C. */
    @Serializable
    @SerialName("combo")
    data class Combo(val char: String, val ctrl: Boolean = true, val alt: Boolean = false) : KeyAction {
        override val label get() = prefix(ctrl, alt) + if (ctrl) char.uppercase() else char
    }

    /** Applies to the next key, or until switched off. */
    @Serializable
    @SerialName("sticky")
    data class Sticky(val key: StickyKey) : KeyAction {
        override val label get() = key.label
    }

    /** Opens and closes [KeypadLayout] above the bar. */
    @Serializable
    @SerialName("keypad")
    data object Keypad : KeyAction {
        override val label get() = "✥"
    }
}

/** The keys of [KeyAction.Keypad], laid out as on a numeric keypad. Null is the handle that moves it. */
val KeypadLayout: List<List<SpecialKey?>> = listOf(
    listOf(SpecialKey.HOME, SpecialKey.UP, SpecialKey.PAGE_UP),
    listOf(SpecialKey.LEFT, null, SpecialKey.RIGHT),
    listOf(SpecialKey.END, SpecialKey.DOWN, SpecialKey.PAGE_DOWN),
)

private fun prefix(ctrl: Boolean, alt: Boolean) = (if (ctrl) "^" else "") + if (alt) "M-" else ""

@Serializable
data class BarKey(
    val action: KeyAction,
    /** Shown instead of the action's own label. */
    val name: String? = null,
    /** Revealed by a long press. */
    val alternates: List<KeyAction> = emptyList(),
) {
    val label get() = name ?: action.label

    /** Keys without alternates repeat while held, if that is useful. */
    val repeats get() = alternates.isEmpty() && (action as? KeyAction.Special)?.key?.repeats == true
}

private fun special(key: SpecialKey, vararg alternates: KeyAction) = BarKey(KeyAction.Special(key), alternates = alternates.toList())

private fun texts(vararg texts: String) = texts.map(KeyAction::Text)

private fun combos(chars: String) = chars.map { KeyAction.Combo(it.toString()) }

val DefaultKeyBar: List<BarKey> = listOf(
    BarKey(
        KeyAction.Special(SpecialKey.ESCAPE),
        alternates = SpecialKey.entries.filter { it >= SpecialKey.F1 }.map { KeyAction.Special(it) },
    ),
    special(SpecialKey.TAB, KeyAction.Special(SpecialKey.TAB, shift = true)),
    BarKey(KeyAction.Sticky(StickyKey.CTRL), alternates = combos("cdzrlwua")),
    BarKey(KeyAction.Sticky(StickyKey.ALT), alternates = listOf("b", "f", "d", ".").map { KeyAction.Combo(it, ctrl = false, alt = true) }),
    BarKey(KeyAction.Text("~"), alternates = texts("`", "|", "\\", "/", "-", "_")),
    // The arrows, Home, End, PgUp and PgDn. They can still be added as keys of their own.
    BarKey(KeyAction.Keypad),
)

private val json = Json { ignoreUnknownKeys = true }

fun encodeKeyBar(keys: List<BarKey>): String = json.encodeToString(keys)

/** Null if the stored text cannot be read, so that the default is used. */
fun decodeKeyBar(text: String): List<BarKey>? = try {
    json.decodeFromString<List<BarKey>>(text)
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}
