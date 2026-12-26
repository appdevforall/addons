package org.appdevforall.customidebuilder

import org.appdevforall.codeonthego.plugins.IPlugin
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.extensions.DocumentationExtension
import org.appdevforall.codeonthego.plugins.extensions.MenuItem
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipEntry
import org.appdevforall.codeonthego.plugins.extensions.UIExtension
import org.appdevforall.codeonthego.plugins.services.IdeTooltipService
import org.appdevforall.codeonthego.plugins.services.IdeUIService

/**
 * Custom IDE Builder: makes a copy of the installed Code on the Go with a chosen set of
 * add-ons bundled, signed with the user's own key. The work is in `core`; this class only adds
 * the main-menu entry that opens the screen.
 */
class CustomIdeBuilderPlugin : IPlugin, UIExtension, DocumentationExtension {

    override fun initialize(context: PluginContext): Boolean {
        Companion.context = context
        // Anything a previous run left behind (a crash mid-build) is stale: no build is running yet.
        java.io.File(context.getPluginFilesDir(), "work").deleteRecursively()
        return true
    }

    override fun activate(): Boolean {
        Session.activate()
        return true
    }

    // The host's disable calls only this, not dispose, so a running build must be stopped here.
    override fun deactivate(): Boolean {
        Session.deactivate()
        return true
    }

    override fun dispose() {
        // end() also deletes the staged files, so it runs while the context that locates them is still set.
        Session.end()
        context = null
    }

    override fun getMainMenuItems(): List<MenuItem> = listOf(
        MenuItem(
            id = "custom_ide_builder",
            title = "Custom IDE Builder",
            isEnabled = true,
            isVisible = true,
            shortcut = null,
            subItems = emptyList(),
            action = { open() },
            tooltipTag = Help.MENU,
            icon = R.drawable.ic_custom_ide_builder,
        ),
    )

    private fun open() {
        val opened = context?.services?.get(IdeUIService::class.java)
            ?.openPluginScreen(PLUGIN_ID, BuilderFragment::class.java.name, "Custom IDE Builder") == true
        if (!opened) context?.logger?.warn("Unable to open the Custom IDE Builder screen")
    }

    override fun getTooltipCategory(): String = Help.CATEGORY

    override fun getTooltipEntries(): List<PluginTooltipEntry> = Help.entries

    override fun getTier3DocsAssetPath(): String = "docs"

    companion object {
        const val PLUGIN_ID = "org.appdevforall.customidebuilder"

        /** The host creates the screen by class name and gives it no context, so it reads this one. */
        @Volatile
        var context: PluginContext? = null
            private set

        fun tooltips(): IdeTooltipService? = try {
            context?.services?.get(IdeTooltipService::class.java)
        } catch (e: Exception) {
            null
        }
    }
}
