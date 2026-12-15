package org.appdevforall.favoritesnippets.ui

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.TextView
import androidx.fragment.app.Fragment
import org.appdevforall.favoritesnippets.R
import org.appdevforall.favoritesnippets.SnippetEntry
import org.appdevforall.favoritesnippets.SnippetsConfig
import org.appdevforall.favoritesnippets.SnippetsConfigParser
import org.appdevforall.favoritesnippets.SnippetsPlugin
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import org.appdevforall.codeonthego.plugins.base.PluginWindows
import org.appdevforall.codeonthego.plugins.base.PluginFragmentHelper

class SnippetManagerFragment : Fragment() {

    private var listContainer: LinearLayout? = null
    private var emptyView: TextView? = null
    private var snippetCount: TextView? = null
    private val snippets = mutableListOf<SnippetEntry>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            PluginFragmentHelper.getServiceRegistry(PLUGIN_ID)
        } catch (e: Exception) {
            Log.w("SnippetManager", "Services not yet available", e)
        }
    }

    override fun onGetLayoutInflater(savedInstanceState: Bundle?): LayoutInflater {
        val inflater = super.onGetLayoutInflater(savedInstanceState)
        return PluginFragmentHelper.getPluginInflater(PLUGIN_ID, inflater)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View? {
        return inflater.inflate(R.layout.fragment_snippet_manager, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        listContainer = view.findViewById(R.id.snippetList)
        emptyView = view.findViewById(R.id.emptyView)
        snippetCount = view.findViewById(R.id.snippetCount)

        view.findViewById<Button>(R.id.btnAdd).setOnClickListener {
            showEditor(null, -1)
        }
    }

    override fun onResume() {
        super.onResume()
        loadAndRender()
    }

    private fun loadAndRender() {
        val file = SnippetsPlugin.instance?.getSnippetsFile() ?: return
        val config = SnippetsConfigParser.parse(file)
        snippets.clear()
        config?.snippets?.let { snippets.addAll(it) }
        renderList()
    }

    private fun renderList() {
        val container = listContainer ?: return
        container.removeAllViews()

        if (snippets.isEmpty()) {
            emptyView?.visibility = View.VISIBLE
            snippetCount?.text = ""
            return
        }

        emptyView?.visibility = View.GONE
        snippetCount?.text = "${snippets.size} snippets"

        snippets.forEachIndexed { index, entry ->
            container.addView(createSnippetCard(entry, index))
        }
    }

    private fun createSnippetCard(entry: SnippetEntry, index: Int): View {
        val inflater = layoutInflater
        val card = inflater.inflate(R.layout.item_snippet_card, listContainer, false)

        card.findViewById<TextView>(R.id.snippetPrefix).text = entry.prefix
        card.findViewById<TextView>(R.id.snippetDescription).text = entry.description
        card.findViewById<TextView>(R.id.tagLanguage).text = entry.language
        card.findViewById<TextView>(R.id.tagScope).text = entry.scope
        card.findViewById<TextView>(R.id.bodyPreview).text =
            entry.body.joinToString(" ").let { if (it.length > 60) it.take(60) + "..." else it }

        (card as? MaterialCardView)?.setOnClickListener { showEditor(entry, index) }

        card.findViewById<ImageButton>(R.id.btnDelete).setOnClickListener {
            confirmDelete(index)
        }

        return card
    }

    private fun showEditor(existing: SnippetEntry?, index: Int) {
        val ctx = context ?: return
        val inflater = layoutInflater
        val dialogView = inflater.inflate(R.layout.dialog_snippet_editor, null)

        val prefixInput = dialogView.findViewById<TextInputEditText>(R.id.inputPrefix)
        val descInput = dialogView.findViewById<TextInputEditText>(R.id.inputDescription)
        val langSpinner = dialogView.findViewById<Spinner>(R.id.spinnerLanguage)
        val scopeSpinner = dialogView.findViewById<Spinner>(R.id.spinnerScope)
        val bodyInput = dialogView.findViewById<TextInputEditText>(R.id.inputBody)

        val languages = arrayOf("java", "xml", "kotlin", "groovy", "json")
        val scopes = arrayOf("global", "local", "member", "top-level")
        langSpinner.adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, languages)
        scopeSpinner.adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, scopes)

        if (existing != null) {
            prefixInput.setText(existing.prefix)
            descInput.setText(existing.description)
            langSpinner.setSelection(languages.indexOf(existing.language).coerceAtLeast(0))
            scopeSpinner.setSelection(scopes.indexOf(existing.scope).coerceAtLeast(0))
            bodyInput.setText(existing.body.joinToString("\n"))
        } else {
            langSpinner.setSelection(0)
            scopeSpinner.setSelection(1)
        }

        val editDialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(
                ctx.getString(
                    if (existing != null) R.string.snippet_editor_title_edit else R.string.snippet_editor_title_new
                )
            )
            .setView(dialogView)
            .setPositiveButton(ctx.getString(R.string.snippet_action_save)) { _, _ ->
                val prefix = prefixInput.text?.toString()?.trim() ?: ""
                val desc = descInput.text?.toString()?.trim() ?: ""
                val lang = langSpinner.selectedItem?.toString() ?: ""
                val scope = scopeSpinner.selectedItem?.toString() ?: ""
                val body = bodyInput.text?.toString()?.split("\n") ?: emptyList()

                if (prefix.isEmpty() || desc.isEmpty() || lang.isEmpty() || scope.isEmpty()) {
                    PluginWindows.showToast(ctx, ctx.getString(R.string.snippet_msg_all_fields_required))
                    return@setPositiveButton
                }

                val entry = SnippetEntry(
                    language = lang,
                    scope = scope,
                    prefix = prefix,
                    description = desc,
                    body = body
                )

                if (existing != null && index >= 0) {
                    snippets[index] = entry
                } else {
                    snippets.add(entry)
                }

                save()
                renderList()
            }
            .setNegativeButton(ctx.getString(R.string.snippet_action_cancel), null)
            .create()
        PluginWindows.showDialog(editDialog)
        applyDialogButtonColors(editDialog)
    }

    private fun confirmDelete(index: Int) {
        val ctx = context ?: return
        val entry = snippets.getOrNull(index) ?: return

        val deleteDialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(ctx.getString(R.string.snippet_delete_title))
            .setMessage(ctx.getString(R.string.snippet_delete_confirm, entry.prefix))
            .setPositiveButton(ctx.getString(R.string.snippet_action_delete)) { _, _ ->
                snippets.removeAt(index)
                save()
                renderList()
            }
            .setNegativeButton(ctx.getString(R.string.snippet_action_cancel), null)
            .create()
        PluginWindows.showDialog(deleteDialog)
        applyDialogButtonColors(deleteDialog)
    }

    private fun applyDialogButtonColors(dialog: AlertDialog) {
        val ctx = context ?: return
        val color = ContextCompat.getColor(ctx, R.color.plugin_primary)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(color)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(color)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(color)
    }

    private fun save() {
        val file = SnippetsPlugin.instance?.getSnippetsFile() ?: return
        try {
            SnippetsConfigParser.write(file, SnippetsConfig(snippets.toList()))
            SnippetsPlugin.instance?.invalidateCache()
            SnippetsPlugin.instance?.refreshRegistry()
            PluginWindows.showToast(requireContext(), getString(R.string.snippet_msg_saved))
        } catch (e: Exception) {
            Log.e("SnippetManager", "Failed to save snippets", e)
            PluginWindows.showToast(requireContext(), getString(R.string.snippet_msg_save_failed))
        }
    }

    companion object {
        private const val PLUGIN_ID = "org.appdevforall.favoritesnippets"
    }
}