package com.appdevforall.pair.plugin

import com.appdevforall.pair.plugin.ui.main.PairMainFragment
import org.appdevforall.codeonthego.plugins.IPlugin
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.extensions.DocumentationExtension
import org.appdevforall.codeonthego.plugins.extensions.EditorTabExtension
import org.appdevforall.codeonthego.plugins.extensions.EditorTabItem
import org.appdevforall.codeonthego.plugins.extensions.NavigationItem
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipEntry
import org.appdevforall.codeonthego.plugins.extensions.UIExtension
import org.appdevforall.codeonthego.plugins.services.IdeEditorTabService

class PairPlugin : IPlugin, UIExtension, EditorTabExtension, DocumentationExtension {

    private lateinit var pluginContext: PluginContext

    override fun initialize(context: PluginContext): Boolean {
        this.pluginContext = context
        return runCatching {
            PairServiceLocator.init(context)
            context.logger.info("PairPlugin initialized")
            true
        }.getOrElse {
            context.logger.error("PairPlugin: initialize failed", it)
            false
        }
    }

    override fun activate(): Boolean {
        pluginContext.logger.info("PairPlugin activated")
        return true
    }

    override fun deactivate(): Boolean {
        runCatching { PairServiceLocator.get().broker.stopSession() }
        return true
    }

    override fun dispose() {
        runCatching { PairServiceLocator.shutdown() }
    }

    override fun getMainEditorTabs(): List<EditorTabItem> {
        return listOf(
            EditorTabItem(
                id = TAB_ID,
                title = "Pair",
                icon = R.drawable.ic_pair,
                fragmentFactory = { PairMainFragment() },
                isCloseable = true,
                isPersistent = false,
                order = 0,
                isEnabled = true,
                isVisible = true,
                tooltip = "Real-time pair programming over LAN",
            )
        )
    }

    override fun getSideMenuItems(): List<NavigationItem> {
        return listOf(
            NavigationItem(
                id = "pair_open",
                title = "Pair",
                icon = R.drawable.ic_pair,
                isEnabled = true,
                isVisible = true,
                group = "tools",
                order = 0,
                action = { openPairTab() },
                tooltipTag = PairTooltips.SIDEBAR,
            )
        )
    }

    override fun getTooltipCategory(): String = PairTooltips.CATEGORY

    override fun getTooltipEntries(): List<PluginTooltipEntry> = PairTooltips.entries()

    override fun getTier3DocsAssetPath(): String? = "docs"

    private fun openPairTab() {
        val tabService = pluginContext.services.get(IdeEditorTabService::class.java) ?: run {
            pluginContext.logger.error("PairPlugin: editor tab service unavailable")
            return
        }
        if (!tabService.isTabSystemAvailable()) {
            pluginContext.logger.error("PairPlugin: editor tab system not available")
            return
        }
        runCatching { tabService.selectPluginTab(TAB_ID) }
            .onFailure { pluginContext.logger.error("PairPlugin: failed to open tab", it) }
    }

    companion object {
        const val PLUGIN_ID: String = "com.appdevforall.pair.plugin"
        const val TAB_ID: String = "pair_main"
    }
}
