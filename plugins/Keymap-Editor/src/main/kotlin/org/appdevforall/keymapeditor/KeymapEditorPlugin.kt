package org.appdevforall.keymapeditor

import org.appdevforall.codeonthego.plugins.IPlugin
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.extensions.DocumentationExtension
import org.appdevforall.codeonthego.plugins.extensions.PluginSettingsEntry
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipEntry
import org.appdevforall.codeonthego.plugins.extensions.SettingsExtension
import org.appdevforall.codeonthego.plugins.services.IdeKeymapService
import org.appdevforall.keymapeditor.ui.KeymapEditorFragment

/**
 * Edits the IDE's keyboard shortcuts from a Preferences screen. The IDE owns the keymap: this
 * plugin reads and replaces the user's entries through [IdeKeymapService] and never touches
 * keybindings.json itself.
 */
class KeymapEditorPlugin :
    IPlugin,
    SettingsExtension,
    DocumentationExtension {
    private lateinit var context: PluginContext

    override fun initialize(context: PluginContext): Boolean {
        this.context = context
        instance = this
        return true
    }

    override fun activate(): Boolean = true

    override fun deactivate(): Boolean = true

    override fun dispose() {
        if (instance === this) instance = null
    }

    /** The keymap service, or null when the IDE does not offer one (an IDE older than this plugin). */
    fun keymapService(): IdeKeymapService? =
        runCatching { context.services.get(IdeKeymapService::class.java) }.getOrNull()

    override fun getSettingsEntries(): List<PluginSettingsEntry> =
        listOf(
            PluginSettingsEntry(
                id = "keymap_editor",
                title = "Keyboard shortcuts",
                summary = "Add, change or remove the IDE's keyboard shortcuts",
                fragmentClassName = KeymapEditorFragment::class.java.name,
            ),
        )

    override fun getTooltipCategory(): String = TOOLTIP_CATEGORY

    override fun getTooltipEntries(): List<PluginTooltipEntry> = KeymapEditorHelp.entries()

    override fun getTier3DocsAssetPath(): String = "docs"

    companion object {
        const val PLUGIN_ID = "org.appdevforall.keymapeditor"
        const val TOOLTIP_CATEGORY = "plugin_$PLUGIN_ID"

        @Volatile
        private var instance: KeymapEditorPlugin? = null

        fun getInstance(): KeymapEditorPlugin? = instance
    }
}
