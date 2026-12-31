package org.appdevforall.androidlint

import android.content.Context
import android.os.Bundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.appdevforall.codeonthego.plugins.base.PluginFragmentHelper
import org.appdevforall.codeonthego.plugins.services.IdeTooltipService

/** The Preferences screen: whether lint is installed, and buttons to install and remove it. */
class LintSettingsFragment : Fragment() {
    // Inflates against this plugin's resources, in a Context that follows the IDE's day/night mode.
    override fun onGetLayoutInflater(savedInstanceState: Bundle?): LayoutInflater =
        PluginFragmentHelper.getPluginInflater(AndroidLintPlugin.PLUGIN_ID, super.onGetLayoutInflater(savedInstanceState))

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_lint_settings, container, false)

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        val back = view.findViewById<View>(R.id.lintBack)
        val install = view.findViewById<Button>(R.id.lintInstall)
        val remove = view.findViewById<Button>(R.id.lintRemove)
        help(back, LintHelp.TAG_BACK)
        help(install, LintHelp.TAG_INSTALL)
        help(remove, LintHelp.TAG_REMOVE)
        listOf(R.id.lintTitle, R.id.lintAbout, R.id.lintStatus, R.id.lintProgress, R.id.lintError).forEach {
            help(view.findViewById(it), LintHelp.TAG_STATUS)
        }
        back.setOnClickListener { leaveScreen() }

        val plugin = AndroidLintPlugin.getInstance() ?: return
        install.setOnClickListener { plugin.install() }
        remove.setOnClickListener { plugin.remove() }
        plugin.refresh()
        viewLifecycleOwner.lifecycleScope.launch { plugin.status.collect { show(view, it) } }
    }

    private fun show(
        view: View,
        status: LintStatus,
    ) {
        val context = view.context
        val state = (status as? LintStatus.Ready)?.state
        val failure = (status as? LintStatus.Ready)?.failure ?: (status as? LintStatus.Broken)?.failure
        view.findViewById<TextView>(R.id.lintStatus).text = describe(context, status)
        view.findViewById<View>(R.id.lintProgress).isVisible = status !is LintStatus.Ready && status !is LintStatus.Broken
        view.findViewById<View>(R.id.lintInstall).isVisible = state == LintState.NOT_INSTALLED
        view.findViewById<View>(R.id.lintRemove).isVisible = state == LintState.INSTALLED
        view.findViewById<TextView>(R.id.lintError).apply {
            isVisible = failure != null
            text = failure?.let { describe(context, it) }
        }
    }

    private fun describe(
        context: Context,
        status: LintStatus,
    ): String =
        when (status) {
            LintStatus.Checking -> context.getString(R.string.lint_checking)
            LintStatus.Unpacking -> context.getString(R.string.lint_unpacking)
            is LintStatus.Adding -> context.getString(R.string.lint_adding, status.done + 1, status.total)
            LintStatus.Removing -> context.getString(R.string.lint_removing)
            is LintStatus.Broken -> context.getString(R.string.lint_broken)
            is LintStatus.Ready ->
                context.getString(
                    when (status.state) {
                        LintState.NO_REPOSITORY -> R.string.lint_no_repository
                        LintState.WRONG_VERSION -> R.string.lint_wrong_version
                        LintState.NOT_INSTALLED -> R.string.lint_not_installed
                        LintState.INSTALLED -> R.string.lint_installed
                        LintState.INCLUDED -> R.string.lint_included
                    },
                )
        }

    private fun describe(
        context: Context,
        failure: Throwable,
    ): String =
        when (failure) {
            is SecurityException -> context.getString(R.string.lint_error_old_app)
            is NotEnoughSpaceException ->
                context.getString(R.string.lint_error_space, Formatter.formatShortFileSize(context, failure.neededBytes))
            else -> context.getString(R.string.lint_error, failure.message ?: failure.javaClass.simpleName)
        }

    private fun help(
        view: View,
        tag: String,
    ) {
        view.setOnLongClickListener { anchor ->
            val tooltips =
                PluginFragmentHelper.getServiceRegistry(AndroidLintPlugin.PLUGIN_ID)?.get(IdeTooltipService::class.java)
                    ?: return@setOnLongClickListener false
            tooltips.showTooltip(anchor, LintHelp.CATEGORY, tag)
            true
        }
    }

    // The IDE mounts a settings screen on its own back stack or as the whole activity.
    private fun leaveScreen() {
        if (parentFragmentManager.backStackEntryCount > 0) {
            parentFragmentManager.popBackStack()
        } else {
            requireActivity().finish()
        }
    }
}
