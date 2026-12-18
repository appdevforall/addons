package org.appdevforall.keymapeditor.ui

import android.view.KeyEvent
import org.appdevforall.keymapeditor.model.KeyNotation

/** Turns a key press into the keymap's notation, as the IDE matches it. */
object KeyRecorder {
    /** What a key press records. */
    sealed interface Result {
        /** A keystroke the IDE can match. */
        data class Recorded(val key: KeyNotation) : Result

        /** A modifier on its own: keep waiting for the key it modifies. */
        data object Waiting : Result

        /** The right Alt key was held; the IDE never matches it. */
        data object AltGr : Result

        /** A key with no `KEYCODE_` name. */
        data object Unnamed : Result
    }

    private val MODIFIER_KEYS =
        setOf(
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT,
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT,
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT,
            KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT,
            KeyEvent.KEYCODE_FUNCTION, KeyEvent.KEYCODE_SYM,
            KeyEvent.KEYCODE_CAPS_LOCK, KeyEvent.KEYCODE_NUM_LOCK, KeyEvent.KEYCODE_SCROLL_LOCK,
        )

    /**
     * Records [event], a key-down. Alt means the left Alt key only, as in the IDE, because Android
     * reports AltGr as Alt too and AltGr types characters on many layouts.
     */
    fun record(event: KeyEvent): Result {
        if (event.keyCode in MODIFIER_KEYS) return Result.Waiting
        val meta = event.metaState
        if (meta and KeyEvent.META_ALT_RIGHT_ON != 0 && meta and KeyEvent.META_ALT_LEFT_ON == 0) return Result.AltGr
        val name = KeyEvent.keyCodeToString(event.keyCode)
        if (!name.startsWith(KEYCODE_PREFIX)) return Result.Unnamed
        return Result.Recorded(
            KeyNotation(
                ctrl = meta and KeyEvent.META_CTRL_ON != 0,
                shift = meta and KeyEvent.META_SHIFT_ON != 0,
                alt = meta and KeyEvent.META_ALT_LEFT_ON != 0,
                meta = meta and KeyEvent.META_META_ON != 0,
                key = name.removePrefix(KEYCODE_PREFIX).lowercase(),
            ),
        )
    }

    private const val KEYCODE_PREFIX = "KEYCODE_"
}
