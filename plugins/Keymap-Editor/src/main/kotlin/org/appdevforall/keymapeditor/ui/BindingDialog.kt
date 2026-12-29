package org.appdevforall.keymapeditor.ui

import android.app.AlertDialog
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import org.appdevforall.codeonthego.plugins.base.PluginWindows
import org.appdevforall.codeonthego.plugins.services.KeymapBinding
import org.appdevforall.codeonthego.plugins.services.KeymapContext
import org.appdevforall.codeonthego.plugins.services.KeymapParameter
import org.appdevforall.codeonthego.plugins.services.UserKeymap
import org.appdevforall.keymapeditor.KeymapEditorHelp
import org.appdevforall.keymapeditor.R
import org.appdevforall.keymapeditor.model.ArgumentEdit
import org.appdevforall.keymapeditor.model.KeyNotation
import org.appdevforall.keymapeditor.model.KeymapModel
import org.appdevforall.keymapeditor.model.ShownBinding
import org.appdevforall.keymapeditor.model.TargetRow
import org.appdevforall.keymapeditor.model.editArguments

/**
 * Adds a binding to [row], or changes [shown]. Stays open until the IDE accepts the change, so a
 * key the IDE rejects is reported where the user can fix it. [loaded] is the keymap [model] was
 * built from: the screen may reload while this is open, and saving must still notice that edit.
 */
internal class BindingDialog(
    private val fragment: KeymapEditorFragment,
    inflater: LayoutInflater,
    private val row: TargetRow,
    private val shown: ShownBinding?,
    private val model: KeymapModel,
    private val loaded: UserKeymap?,
) {
    private val view: View = inflater.inflate(R.layout.dialog_edit_binding, null, false)
    private val keyField: EditText = view.findViewById(R.id.keKeyField)
    private val recordButton: Button = view.findViewById(R.id.keRecord)
    private val keyStatus: TextView = view.findViewById(R.id.keKeyStatus)
    private val contextBoxes: Map<KeymapContext, CheckBox> =
        mapOf(
            KeymapContext.GLOBAL to view.findViewById(R.id.keGlobal),
            KeymapContext.MAIN to view.findViewById(R.id.keMain),
            KeymapContext.EDITOR to view.findViewById(R.id.keEditor),
            KeymapContext.MODAL to view.findViewById(R.id.keModal),
        )
    private val textInputBox: CheckBox = view.findViewById(R.id.keTextInput)
    private val conflictView: TextView = view.findViewById(R.id.keConflict)
    private val errorView: TextView = view.findViewById(R.id.keDialogError)

    /** Reads each parameter's value from its field: null when the field is empty. */
    private val argumentReaders = mutableListOf<Pair<KeymapParameter, () -> Any?>>()

    private var recording = false
    private var updatingContexts = false

    private val dialog: AlertDialog =
        AlertDialog
            .Builder(fragment.requireContext())
            .setTitle(
                fragment.text(if (shown == null) R.string.ke_dialog_title_add else R.string.ke_dialog_title_edit, row.title),
            ).setView(view)
            .setPositiveButton(fragment.text(R.string.ke_save), null)
            .setNegativeButton(fragment.text(R.string.ke_cancel), null)
            .create()

    fun show() {
        val binding = shown?.binding
        keyField.setText(binding?.key?.let { KeyNotation.parse(it)?.canonical ?: it }.orEmpty())
        val contexts = binding?.contexts ?: setOf(defaultContext())
        contextBoxes.forEach { (context, box) -> box.isChecked = context in contexts }
        textInputBox.isChecked = binding?.inTextInput ?: false
        buildArguments(binding?.arguments.orEmpty())

        fragment.help(keyField, KeymapEditorHelp.TAG_EDIT)
        fragment.help(recordButton, KeymapEditorHelp.TAG_EDIT)
        recordButton.setOnClickListener { if (recording) stopRecording(null) else startRecording() }
        keyField.addTextChangedListener(afterChange { updateConflict() })
        contextBoxes.forEach { (context, box) -> box.setOnCheckedChangeListener { _, checked -> onContextChanged(context, checked) } }
        dialog.setOnKeyListener { _, _, event -> recording && onRecordedKey(event) }
        updateConflict()

        if (!PluginWindows.showDialog(dialog)) return
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { save() }
    }

    /** The context a new binding starts in: the one its ID says it belongs to. */
    private fun defaultContext(): KeymapContext =
        when {
            row.id.startsWith("ide.editor.") -> KeymapContext.EDITOR
            row.id.startsWith("ide.main.") -> KeymapContext.MAIN
            else -> KeymapContext.GLOBAL
        }

    // Everywhere already covers every place, so it excludes the others.
    private fun onContextChanged(
        context: KeymapContext,
        checked: Boolean,
    ) {
        if (updatingContexts) return
        updatingContexts = true
        if (checked && context == KeymapContext.GLOBAL) {
            contextBoxes.filterKeys { it != KeymapContext.GLOBAL }.values.forEach { it.isChecked = false }
        } else if (checked) {
            contextBoxes.getValue(KeymapContext.GLOBAL).isChecked = false
        }
        updatingContexts = false
        updateConflict()
    }

    private fun startRecording() {
        recording = true
        recordButton.setText(R.string.ke_cancel)
        keyStatus.setText(R.string.ke_recording)
        keyStatus.setTextColor(color(R.color.plugin_primary))
        // The soft keyboard sees hardware keys before the dialog while it is connected to a text
        // field, and commits AltGr+S as a typed character. Unfocusing the field is not enough: the
        // keyboard stays connected to it until a view that is not a text field takes focus, so the
        // Record button does.
        setKeyFieldFocusable(false)
        recordButton.isFocusableInTouchMode = true
        recordButton.requestFocus()
        fragment.pluginContext
            .getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(keyField.windowToken, 0)
    }

    private fun stopRecording(message: Int?) {
        recording = false
        recordButton.isFocusableInTouchMode = false
        setKeyFieldFocusable(true)
        recordButton.setText(R.string.ke_record)
        keyStatus.text = message?.let { fragment.text(it) }.orEmpty()
        keyStatus.setTextColor(color(R.color.plugin_error))
    }

    /** Consumes every key while recording; Back cancels. */
    private fun onRecordedKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return true
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            stopRecording(null)
            return true
        }
        when (val result = KeyRecorder.record(event)) {
            is KeyRecorder.Result.Recorded -> {
                keyField.setText(result.key.canonical)
                stopRecording(null)
            }
            KeyRecorder.Result.Waiting -> Unit
            KeyRecorder.Result.AltGr -> stopRecording(R.string.ke_error_altgr)
            KeyRecorder.Result.Unnamed -> stopRecording(R.string.ke_error_unknown_key)
        }
        return true
    }

    private fun buildArguments(current: Map<String, Any?>) {
        val container = view.findViewById<LinearLayout>(R.id.keArguments)
        if (row.parameters.isEmpty()) return
        view.findViewById<View>(R.id.keArgumentsLabel).visibility = View.VISIBLE
        val context = fragment.requireContext()
        for (parameter in row.parameters) {
            val label = if (parameter.isRequired) fragment.text(R.string.ke_argument_required, parameter.name) else parameter.name
            val value = current[parameter.name]
            when (parameter.type) {
                KeymapParameter.Type.FLAG -> {
                    val box =
                        CheckBox(context).apply {
                            text = label
                            isChecked = value == true
                            minHeight = fragment.pluginContext.resources.getDimensionPixelSize(R.dimen.touch_target_min)
                        }
                    container.addView(box)
                    argumentReaders += parameter to { box.isChecked }
                }
                KeymapParameter.Type.ONE_OF -> {
                    container.addView(TextView(context).apply { text = label })
                    // A blank first choice lets an optional argument stay unset.
                    val choices = listOf("") + parameter.allowedValues
                    val spinner =
                        Spinner(context).apply {
                            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, choices)
                            setSelection(choices.indexOf(value?.toString()).coerceAtLeast(0))
                            minimumHeight = fragment.pluginContext.resources.getDimensionPixelSize(R.dimen.touch_target_min)
                        }
                    container.addView(spinner)
                    argumentReaders += parameter to { (spinner.selectedItem as String).ifEmpty { null } }
                }
                KeymapParameter.Type.TEXT, KeymapParameter.Type.WHOLE_NUMBER -> {
                    val number = parameter.type == KeymapParameter.Type.WHOLE_NUMBER
                    val field =
                        EditText(context).apply {
                            hint = label
                            contentDescription = label
                            inputType =
                                if (number) InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED else InputType.TYPE_CLASS_TEXT
                            setText(value?.let { if (it is Number) it.toLong().toString() else it.toString() }.orEmpty())
                        }
                    container.addView(field)
                    argumentReaders += parameter to {
                        val text = field.text.toString()
                        when {
                            !number -> text
                            text.isBlank() -> null
                            else -> text.trim().toLongOrNull() ?: NotANumber
                        }
                    }
                }
            }
        }
    }

    private fun updateConflict() {
        val key = KeyNotation.parse(keyField.text.toString())
        val contexts = checkedContexts()
        val conflicts =
            if (key == null || contexts.isEmpty()) {
                emptyList()
            } else {
                model.conflictsWith(KeymapBinding(key.canonical, row.id, contexts = contexts), shown)
            }
        val first = conflicts.firstOrNull()
        if (first == null) {
            conflictView.visibility = View.GONE
            return
        }
        val owner = model.rows().firstOrNull { it.id == first.binding.command }?.title ?: first.binding.command
        conflictView.text = fragment.text(R.string.ke_conflict, owner, fragment.contextNames(first.binding.contexts))
        conflictView.visibility = View.VISIBLE
    }

    private fun save() {
        val key = KeyNotation.parse(keyField.text.toString()) ?: return showError(fragment.text(R.string.ke_error_key))
        val contexts = checkedContexts()
        if (contexts.isEmpty()) return showError(fragment.text(R.string.ke_error_context))
        val fields = argumentReaders.map { (parameter, read) -> parameter to read() }
        fields.firstOrNull { (_, value) -> value === NotANumber }?.let { (parameter, _) ->
            return showError(fragment.text(R.string.ke_error_number, parameter.name))
        }
        val arguments =
            when (val edit = editArguments(shown?.binding?.arguments.orEmpty(), fields)) {
                is ArgumentEdit.Missing -> return showError(fragment.text(R.string.ke_error_argument, edit.parameter.name))
                is ArgumentEdit.Ready -> edit.arguments
            }
        val binding = KeymapBinding(key.canonical, row.id, arguments, contexts, textInputBox.isChecked)
        if (shown != null && binding == shown.binding) {
            dialog.dismiss()
            return
        }
        errorView.visibility = View.GONE
        setSaving(true)
        fragment.save(
            model.entriesWith(shown, binding),
            expected = loaded,
            onProblems = { problems ->
                setSaving(false)
                showError(fragment.text(R.string.ke_save_failed, problems.joinToString("\n") { it.message }))
            },
            onStale = { dialog.dismiss() },
        ) {
            dialog.dismiss()
            fragment.text(R.string.ke_saved)
        }
    }

    private fun setSaving(saving: Boolean) {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            isEnabled = !saving
            text = fragment.text(if (saving) R.string.ke_saving else R.string.ke_save)
        }
    }

    private fun setKeyFieldFocusable(focusable: Boolean) {
        keyField.isFocusable = focusable
        keyField.isFocusableInTouchMode = focusable
    }

    private fun checkedContexts(): Set<KeymapContext> = contextBoxes.filterValues { it.isChecked }.keys

    private fun showError(message: String) {
        errorView.text = message
        errorView.visibility = View.VISIBLE
        errorView.parent.requestChildFocus(errorView, errorView)
    }

    private fun color(id: Int): Int = fragment.pluginContext.resources.getColor(id, null)

    private fun afterChange(block: () -> Unit) =
        object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = block()

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        }

    /** Marks a whole-number field holding something else. */
    private object NotANumber
}
