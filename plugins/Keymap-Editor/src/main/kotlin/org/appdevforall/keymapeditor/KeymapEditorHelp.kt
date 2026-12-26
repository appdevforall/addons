package org.appdevforall.keymapeditor

import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipButton
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipEntry

/**
 * The plugin's in-IDE help. Every tag here is attached to a UI element; each entry's button opens
 * the full guide, `assets/docs/index.html`.
 */
object KeymapEditorHelp {
    const val TAG_SCREEN = "keymapeditor.screen"
    const val TAG_BINDING = "keymapeditor.binding"
    const val TAG_EDIT = "keymapeditor.edit"
    const val TAG_BACK = "keymapeditor.back"

    private val guide = listOf(PluginTooltipButton(description = "Keymap Editor guide", uri = "index.html", order = 0))

    fun entries(): List<PluginTooltipEntry> =
        listOf(
            PluginTooltipEntry(
                tag = TAG_SCREEN,
                summary = "Every command and action, with the keyboard shortcuts that run it.",
                detail =
                    """
                    <p>Search by name, ID or key. Each shortcut says where it works and whether it is a
                    <b>default</b> or <b>yours</b>.</p>
                    <p>Changes are saved to <code>keybindings.json</code> and work at once.</p>
                    """.trimIndent(),
                buttons = guide,
            ),
            PluginTooltipEntry(
                tag = TAG_BINDING,
                summary = "A shortcut: its keys, where it works, and where it comes from.",
                detail =
                    """
                    <p><b>Edit</b> changes the keys or where it works. Changing a default removes it and
                    adds yours in its place.</p>
                    <p><b>Remove</b> turns a default off, or deletes one of yours. <b>Reset to default</b>
                    undoes every change to that command.</p>
                    """.trimIndent(),
                buttons = guide,
            ),
            PluginTooltipEntry(
                tag = TAG_EDIT,
                summary = "Press Record, then the keys, or type them, such as ctrl+shift+e.",
                detail =
                    """
                    <p>A shortcut is one key with any of Ctrl, Shift, Alt and Meta. The right Alt key
                    (AltGr) never triggers a shortcut.</p>
                    <p>When two shortcuts share a key, yours wins over a default. Between two of the same
                    kind, the more specific place wins: Dialogs, then Editor, then Projects screen, then
                    Everywhere.</p>
                    """.trimIndent(),
                buttons = guide,
            ),
            PluginTooltipEntry(
                tag = TAG_BACK,
                summary = "Back to Preferences. Your changes are already saved.",
                buttons = guide,
            ),
        )
}
