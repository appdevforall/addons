package org.appdevforall.keymapeditor.ui

import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.plugins.base.PluginFragmentHelper
import org.appdevforall.codeonthego.plugins.base.PluginWindows
import org.appdevforall.codeonthego.plugins.services.IdeKeymapService
import org.appdevforall.codeonthego.plugins.services.IdeTooltipService
import org.appdevforall.codeonthego.plugins.services.KeymapBinding
import org.appdevforall.codeonthego.plugins.services.KeymapContext
import org.appdevforall.codeonthego.plugins.services.KeymapIssue
import org.appdevforall.codeonthego.plugins.services.KeymapTarget
import org.appdevforall.codeonthego.plugins.services.KeymapUserEntry
import org.appdevforall.codeonthego.plugins.services.UserKeymap
import org.appdevforall.keymapeditor.KeymapEditorHelp
import org.appdevforall.keymapeditor.KeymapEditorPlugin
import org.appdevforall.keymapeditor.R
import org.appdevforall.keymapeditor.model.BindingSource
import org.appdevforall.keymapeditor.model.KeyNotation
import org.appdevforall.keymapeditor.model.KeymapModel
import org.appdevforall.keymapeditor.model.SaveOutcome
import org.appdevforall.keymapeditor.model.ShownBinding
import org.appdevforall.keymapeditor.model.TargetGroup
import org.appdevforall.keymapeditor.model.TargetRow
import org.appdevforall.keymapeditor.model.fileProblem
import org.appdevforall.keymapeditor.model.saveIfUnchanged

/**
 * The Preferences screen: every command and action with its shortcuts, a search field, and the
 * edit dialog. Every change is saved through [IdeKeymapService] at once; the screen then reloads
 * the user's entries, so it always shows what the IDE has in effect.
 */
class KeymapEditorFragment : Fragment() {
    private var tooltips: IdeTooltipService? = null
    private var service: IdeKeymapService? = null

    private var targets: List<KeymapTarget> = emptyList()
    private var defaults: List<KeymapBinding> = emptyList()
    private var model: KeymapModel? = null

    /** The user's file as [model] shows it, to detect edits made outside this screen. */
    private var loadedKeymap: UserKeymap? = null
    private var query = ""
    private var saving = false
    private var loadJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tooltips =
            runCatching {
                PluginFragmentHelper.getServiceRegistry(KeymapEditorPlugin.PLUGIN_ID)?.get(IdeTooltipService::class.java)
            }.getOrNull()
        service = KeymapEditorPlugin.getInstance()?.keymapService()
    }

    // Inflates against this plugin's resources, in a Context that follows the IDE's day/night mode.
    override fun onGetLayoutInflater(savedInstanceState: Bundle?): LayoutInflater =
        PluginFragmentHelper.getPluginInflater(KeymapEditorPlugin.PLUGIN_ID, super.onGetLayoutInflater(savedInstanceState))

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_keymap_editor, container, false)

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<View>(R.id.keBack).apply {
            help(this, KeymapEditorHelp.TAG_BACK)
            setOnClickListener { leaveScreen() }
        }
        help(view.findViewById(R.id.keTitle), KeymapEditorHelp.TAG_SCREEN)
        view.findViewById<EditText>(R.id.keSearch).addTextChangedListener(
            object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString().orEmpty().trim()
                    render()
                }

                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            },
        )
        // A new view starts empty, so the load in onResume must fill it even if nothing changed.
        model = null
        loadedKeymap = null
    }

    // Also picks up edits made to the file while the user was away, such as in the terminal.
    override fun onResume() {
        super.onResume()
        load()
    }

    /**
     * The Context holding this plugin's resources. The fragment's own Context is the IDE's
     * activity, whose Resources have none of this plugin's IDs, so plugin strings, colors and
     * dimensions must be read through this one.
     */
    val pluginContext: Context
        get() = layoutInflater.context

    /** This plugin's string [id], formatted with [args]. */
    fun text(
        id: Int,
        vararg args: Any,
    ): String = pluginContext.getString(id, *args)

    private fun load() {
        val service = service
        if (service == null) {
            showNotice(text(R.string.ke_unavailable, "this version of Code on the Go has no keymap service"))
            return
        }
        // A save in progress reads the file itself, and notices an outside edit.
        if (saving) return
        if (model == null) listView()?.let { it.removeAllViews(); it.addView(message(text(R.string.ke_loading))) }
        loadJob?.cancel()
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val loaded =
                withContext(Dispatchers.IO) {
                    runCatching { Triple(service.getBindableTargets(), service.getDefaultBindings(), service.getUserKeymap()) }
                }
            loaded
                .onSuccess { (targets, defaults, user) ->
                    // Redrawing an unchanged list would lose the scroll position.
                    val unchanged =
                        model != null && user == loadedKeymap &&
                            targets == this@KeymapEditorFragment.targets && defaults == this@KeymapEditorFragment.defaults
                    if (unchanged) return@onSuccess
                    this@KeymapEditorFragment.targets = targets
                    this@KeymapEditorFragment.defaults = defaults
                    showUserKeymap(user)
                }.onFailure {
                    showLoadFailure(text(R.string.ke_unavailable, it.message ?: it.javaClass.simpleName))
                }
        }
    }

    /** Shows [notice] instead of the list, which would no longer match the file. */
    private fun showLoadFailure(notice: String) {
        model = null
        loadedKeymap = null
        listView()?.removeAllViews()
        showNotice(notice)
    }

    private fun showUserKeymap(user: UserKeymap) {
        loadedKeymap = user
        model = KeymapModel(targets, defaults, user.entries)
        val fileProblem = user.fileProblem
        val first = user.problems.firstOrNull()
        when {
            fileProblem != null -> showNotice(text(R.string.ke_file_broken, fileProblem.message))
            first != null -> showNotice(text(R.string.ke_file_problems, first.message))
            else -> hideNotice()
        }
        render()
    }

    private fun render() {
        val list = listView() ?: return
        val model = model ?: return
        list.removeAllViews()
        val rows = model.rows().filter { it.matches(query) }
        if (rows.isEmpty()) {
            list.addView(message(text(R.string.ke_empty)))
            return
        }
        var group: TargetGroup? = null
        for (row in rows) {
            if (row.group != group) {
                group = row.group
                list.addView(
                    (layoutInflater.inflate(R.layout.item_group_header, list, false) as TextView).apply { text = row.group.title },
                )
            }
            list.addView(rowView(list, row, model))
        }
    }

    private fun rowView(
        parent: ViewGroup,
        row: TargetRow,
        model: KeymapModel,
    ): View {
        val view = layoutInflater.inflate(R.layout.item_target, parent, false)
        view.findViewById<TextView>(R.id.keTargetTitle).text = row.title
        view.findViewById<TextView>(R.id.keTargetId).apply {
            text = row.id
            visibility = if (row.title == row.id) View.GONE else View.VISIBLE
        }
        val bindings = view.findViewById<LinearLayout>(R.id.keBindings)
        if (row.bindings.isEmpty()) bindings.addView(message(text(R.string.ke_no_shortcut)))
        row.bindings.forEach { bindings.addView(bindingView(bindings, row, it, model)) }
        view.findViewById<Button>(R.id.keAdd).apply {
            allowOnlyIfSavable()
            setOnClickListener { openEditor(row, null, model) }
        }
        view.findViewById<Button>(R.id.keReset).apply {
            visibility = if (row.isCustomized) View.VISIBLE else View.GONE
            allowOnlyIfSavable()
            setOnClickListener {
                save(model.entriesResetting(row.id)) { text(R.string.ke_reset_done, row.title) }
            }
        }
        return view
    }

    private fun bindingView(
        parent: ViewGroup,
        row: TargetRow,
        shown: ShownBinding,
        model: KeymapModel,
    ): View {
        val view = layoutInflater.inflate(R.layout.item_binding, parent, false)
        val binding = shown.binding
        view.findViewById<TextView>(R.id.keBindingKey).text = KeyNotation.displayOf(binding.key)
        view.findViewById<TextView>(R.id.keBindingDetail).text = detailOf(shown)
        help(view.findViewById(R.id.keBindingKey), KeymapEditorHelp.TAG_BINDING)
        view.findViewById<Button>(R.id.keEdit).apply {
            allowOnlyIfSavable()
            setOnClickListener { openEditor(row, shown, model) }
        }
        view.findViewById<Button>(R.id.keRemove).apply {
            allowOnlyIfSavable()
            setOnClickListener {
                save(model.entriesWithout(shown)) { text(R.string.ke_removed, KeyNotation.displayOf(binding.key)) }
            }
        }
        return view
    }

    /**
     * Disables this button while the file is broken as a whole: a save would erase entries nobody
     * could read. Dims it too, because the button style's text color is the same when disabled.
     */
    private fun Button.allowOnlyIfSavable() {
        isEnabled = loadedKeymap?.fileProblem == null
        alpha = if (isEnabled) 1f else DISABLED_ALPHA
    }

    private fun detailOf(shown: ShownBinding): String {
        val places = contextNames(shown.binding.contexts)
        val source = text(if (shown.source == BindingSource.DEFAULT) R.string.ke_source_default else R.string.ke_source_user)
        val detail = text(R.string.ke_binding_detail, places, source)
        return if (shown.binding.inTextInput) text(R.string.ke_binding_detail, detail, text(R.string.ke_in_text_fields)) else detail
    }

    /** The user-facing names of [contexts], most general first. */
    fun contextNames(contexts: Set<KeymapContext>): String =
        KeymapContext.entries.filter { it in contexts }.joinToString(", ") { text(contextLabel(it)) }

    private fun openEditor(
        row: TargetRow,
        shown: ShownBinding?,
        model: KeymapModel,
    ) {
        if (saving) return
        BindingDialog(this, layoutInflater, row, shown, model, loadedKeymap).show()
    }

    /**
     * Saves [entries] as the user's keymap. On success, reloads and reports [done]; on failure,
     * reports the first problem. [onProblems], when given, receives the problems instead, so the
     * edit dialog can show them and stay open.
     *
     * Saves nothing when the file no longer matches [expected], the keymap [entries] was made from,
     * since that would overwrite an outside edit: shows the current file and calls [onStale]
     * instead. The IDE offers no compare-and-write, so an edit landing between this check and the
     * write is still lost.
     */
    fun save(
        entries: List<KeymapUserEntry>,
        expected: UserKeymap? = loadedKeymap,
        onProblems: ((List<KeymapIssue>) -> Unit)? = null,
        onStale: () -> Unit = {},
        done: () -> String,
    ) {
        val service = service ?: return
        if (saving) return
        saving = true
        // It may have read the file before this save, and would then show the old entries.
        loadJob?.cancel()
        viewLifecycleOwner.lifecycleScope.launch {
            val result =
                try {
                    withContext(Dispatchers.IO) { runCatching { service.saveIfUnchanged(expected, entries) } }
                } finally {
                    // Also when the view is destroyed mid-save: this instance can be shown again.
                    saving = false
                }
            result
                .onSuccess { outcome ->
                    when (outcome) {
                        is SaveOutcome.Saved -> {
                            showUserKeymap(outcome.keymap)
                            toast(done())
                        }
                        is SaveOutcome.SavedNotReloaded -> {
                            val error = outcome.error
                            showLoadFailure(text(R.string.ke_saved_not_reloaded, error.message ?: error.javaClass.simpleName))
                            toast(done())
                        }
                        is SaveOutcome.Stale -> {
                            showUserKeymap(outcome.keymap)
                            onStale()
                            toast(text(R.string.ke_file_changed))
                        }
                        is SaveOutcome.Rejected ->
                            if (onProblems != null) {
                                onProblems(outcome.problems)
                            } else {
                                toast(text(R.string.ke_save_failed, outcome.problems.firstOrNull()?.message.orEmpty()))
                            }
                    }
                }.onFailure { error ->
                    val message =
                        if (error is SecurityException) text(R.string.ke_no_permission) else error.message ?: error.javaClass.simpleName
                    if (onProblems != null) {
                        onProblems(listOf(KeymapIssue(null, message)))
                    } else {
                        toast(text(R.string.ke_save_failed, message))
                    }
                }
        }
    }

    fun help(
        view: View,
        tag: String,
    ) {
        view.setOnLongClickListener { anchor ->
            val service = tooltips ?: return@setOnLongClickListener false
            service.showTooltip(anchor, KeymapEditorPlugin.TOOLTIP_CATEGORY, tag)
            true
        }
    }

    private fun TargetRow.matches(query: String): Boolean {
        if (query.isEmpty()) return true
        // A whole shortcut such as ctrl+s finds that key only, not ctrl+shift+f.
        val wholeKey = '+' in query && KeyNotation.parse(query) != null
        return title.contains(query, ignoreCase = true) ||
            id.contains(query, ignoreCase = true) ||
            bindings.any { shown ->
                if (wholeKey) {
                    KeymapModel.sameKey(shown.binding.key, query)
                } else {
                    shown.binding.key.contains(query, ignoreCase = true) ||
                        KeyNotation.displayOf(shown.binding.key).contains(query, ignoreCase = true)
                }
            }
    }

    private fun message(text: String): TextView =
        TextView(requireContext()).apply {
            this.text = text
            setTextColor(pluginContext.resources.getColor(R.color.plugin_text_muted, null))
            textSize = SMALL_TEXT_SP
            setPadding(0, pluginContext.resources.getDimensionPixelSize(R.dimen.space_sm), 0, 0)
        }

    private fun showNotice(text: String) {
        view?.findViewById<TextView>(R.id.keNotice)?.apply {
            this.text = text
            visibility = View.VISIBLE
        }
    }

    private fun hideNotice() {
        view?.findViewById<TextView>(R.id.keNotice)?.visibility = View.GONE
    }

    private fun toast(text: String) {
        context?.let { PluginWindows.showToast(it, text) }
    }

    private fun listView(): LinearLayout? = view?.findViewById(R.id.keList)

    private fun leaveScreen() {
        if (parentFragmentManager.backStackEntryCount > 0) {
            parentFragmentManager.popBackStack()
        } else {
            requireActivity().finish()
        }
    }

    companion object {
        private const val SMALL_TEXT_SP = 13f
        private const val DISABLED_ALPHA = 0.38f

        /** The string naming [context] for the user. */
        fun contextLabel(context: KeymapContext): Int =
            when (context) {
                KeymapContext.GLOBAL -> R.string.ke_context_global
                KeymapContext.MAIN -> R.string.ke_context_main
                KeymapContext.EDITOR -> R.string.ke_context_editor
                KeymapContext.MODAL -> R.string.ke_context_modal
            }
    }
}
