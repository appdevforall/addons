package org.appdevforall.shareyourapps

import org.appdevforall.codeonthego.plugins.IPlugin
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.extensions.DocumentationExtension
import org.appdevforall.codeonthego.plugins.extensions.MenuItem
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipEntry
import org.appdevforall.codeonthego.plugins.extensions.NavigationItem
import org.appdevforall.codeonthego.plugins.extensions.TabItem
import org.appdevforall.codeonthego.plugins.extensions.UIExtension
import org.appdevforall.codeonthego.plugins.services.IdeEnvironmentService
import org.appdevforall.codeonthego.plugins.services.IdeTooltipService
import java.io.File

class ShareYourAppsPlugin : IPlugin, UIExtension, DocumentationExtension {

    companion object {
        @Volatile var context: PluginContext? = null
            private set

        /** The plugin's private data directory, where catalog.json lives. */
        fun dataDir(): File? = try {
            context?.services?.get(IdeEnvironmentService::class.java)?.getPluginDataDirectory()
        } catch (e: Exception) {
            null
        }

        fun tooltips(): IdeTooltipService? = try {
            context?.services?.get(IdeTooltipService::class.java)
        } catch (e: Exception) {
            null
        }
    }

    override fun initialize(context: PluginContext): Boolean {
        ShareYourAppsPlugin.context = context
        return true
    }

    override fun activate(): Boolean = true
    override fun deactivate(): Boolean = true
    override fun dispose() {
        PublishFlow.dispose()
        ServerInstaller.dispose()
        CatalogState.dispose()
        context = null
    }

    override fun getEditorTabs(): List<TabItem> = listOf(
        TabItem(
            id = "org_appdevforall_shareyourapps_tab",
            title = "Share Your Apps",
            fragmentFactory = { ShareYourAppsFragment() },
            isEnabled = true,
            isVisible = true,
            order = 0,
            tooltipTag = Help.OVERVIEW,
        )
    )

    // CodeOnTheGo files these under plugin_<pluginId> itself; this value is informational.
    override fun getTooltipCategory(): String = "plugin_org.appdevforall.shareyourapps"
    override fun getTooltipEntries(): List<PluginTooltipEntry> = Help.entries
    override fun onDocumentationInstall(): Boolean = true
    override fun onDocumentationUninstall() {}
    /** Tier 3: the offline pages in src/main/assets/docs/, which CodeOnTheGo indexes and serves. */
    override fun getTier3DocsAssetPath(): String = "docs"

    override fun getMainMenuItems(): List<MenuItem> = emptyList()
    override fun getSideMenuItems(): List<NavigationItem> = emptyList()
}
