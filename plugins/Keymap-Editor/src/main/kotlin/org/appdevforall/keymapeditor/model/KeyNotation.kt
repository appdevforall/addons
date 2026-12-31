package org.appdevforall.keymapeditor.model

/**
 * One keystroke in the keymap file's notation: modifiers and a key name joined with `+`, such as
 * `ctrl+shift+e`. The IDE accepts modifiers in any order and any case; [canonical] puts them in
 * the order ctrl, shift, alt, meta, lowercase, so two spellings of one key compare equal.
 */
data class KeyNotation(
    val ctrl: Boolean,
    val shift: Boolean,
    val alt: Boolean,
    val meta: Boolean,
    /** The `KeyEvent.KEYCODE_*` name after the prefix, lowercase, such as `e` or `f4`. */
    val key: String,
) {
    /** The file form, such as `ctrl+shift+e`. */
    val canonical: String
        get() = (modifierNames() + key).joinToString("+")

    /** The form shown to the user, such as `Ctrl+Shift+E` or `Alt+Dpad Up`. */
    val display: String
        get() = (modifierNames().map { it.replaceFirstChar(Char::uppercase) } + displayKey()).joinToString("+")

    private fun modifierNames() =
        listOfNotNull(
            "ctrl".takeIf { ctrl },
            "shift".takeIf { shift },
            "alt".takeIf { alt },
            "meta".takeIf { meta },
        )

    private fun displayKey() = key.split('_').joinToString(" ") { part -> part.replaceFirstChar(Char::uppercase) }

    companion object {
        private val MODIFIERS = setOf("ctrl", "shift", "alt", "meta")

        /**
         * Reads [text] as one keystroke, or returns null when it is not one: empty, a multi-key
         * sequence, an unknown modifier, or only modifiers. Whether the key name exists is left to
         * the IDE, which reports an unknown one when the keymap is saved.
         */
        fun parse(text: String): KeyNotation? {
            val trimmed = text.trim().lowercase()
            if (trimmed.isEmpty() || trimmed.any(Char::isWhitespace)) return null
            val tokens = trimmed.split('+')
            if (tokens.any { it.isEmpty() }) return null
            val modifiers = tokens.dropLast(1)
            val key = tokens.last()
            if (modifiers.any { it !in MODIFIERS } || key in MODIFIERS) return null
            return KeyNotation("ctrl" in modifiers, "shift" in modifiers, "alt" in modifiers, "meta" in modifiers, key)
        }

        /** [text]'s display form, or [text] itself when it does not [parse]. */
        fun displayOf(text: String): String = parse(text)?.display ?: text
    }
}
