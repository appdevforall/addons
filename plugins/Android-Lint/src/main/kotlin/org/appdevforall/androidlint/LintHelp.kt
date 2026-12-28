package org.appdevforall.androidlint

import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipButton
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipEntry

/** The plugin's in-IDE help. Every tag here is attached to a part of the Preferences screen. */
object LintHelp {
    /** The IDE looks a plugin's tooltips up under exactly this category. */
    const val CATEGORY = "plugin_${AndroidLintPlugin.PLUGIN_ID}"

    const val TAG_STATUS = "androidlint.status"
    const val TAG_INSTALL = "androidlint.install"
    const val TAG_REMOVE = "androidlint.remove"
    const val TAG_BACK = "androidlint.back"

    private val guide = listOf(PluginTooltipButton(description = "Android Lint guide", uri = "index.html", order = 0))

    fun entries(): List<PluginTooltipEntry> =
        listOf(
            PluginTooltipEntry(
                tag = TAG_STATUS,
                summary = "Shows whether lint can run without an internet connection.",
                detail =
                    """
                    <p>Lint checks your app for common mistakes, such as a call that fails on older phones. The
                    <code>lint</code>, <code>check</code> and <code>build</code> tasks run it.</p>
                    <p>If lint is not installed and there is no connection, those tasks skip it and say so.</p>
                    """.trimIndent(),
                buttons = guide,
            ),
            PluginTooltipEntry(
                tag = TAG_INSTALL,
                summary = "Adds lint's libraries to the phone.",
                detail =
                    """
                    <p>Needs about 450 MB of free storage while it installs. Afterwards, lint uses about 110 MB.
                    No connection is needed.</p>
                    <p>An update of Code on the Go can remove the libraries. If it does, install them again
                    here.</p>
                    """.trimIndent(),
                buttons = guide,
            ),
            PluginTooltipEntry(
                tag = TAG_REMOVE,
                summary = "Deletes lint's libraries from the phone.",
                detail =
                    """
                    <p>Frees about 110 MB. Your projects still build. Lint then needs a connection.</p>
                    <p>Turning this plugin off, updating it or uninstalling it also deletes them.</p>
                    """.trimIndent(),
                buttons = guide,
            ),
            PluginTooltipEntry(
                tag = TAG_BACK,
                summary = "Returns to Preferences.",
                detail = "<p>An install or a removal continues if you leave this screen.</p>",
                buttons = guide,
            ),
        )
}
