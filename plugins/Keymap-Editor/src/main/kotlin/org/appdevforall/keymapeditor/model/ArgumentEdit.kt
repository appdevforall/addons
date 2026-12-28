package org.appdevforall.keymapeditor.model

import org.appdevforall.codeonthego.plugins.services.KeymapParameter

/** The outcome of [editArguments]. */
sealed interface ArgumentEdit {
    /** The arguments to save. */
    data class Ready(
        val arguments: Map<String, Any?>,
    ) : ArgumentEdit

    /** The required [parameter] was left empty. */
    data class Missing(
        val parameter: KeymapParameter,
    ) : ArgumentEdit
}

/**
 * Applies the dialog's field values to a binding's [existing] arguments. An argument with no field
 * is kept: a plugin's command that has not registered yet lists no parameters.
 *
 * An empty text field means "not supplied", except where the binding already held an empty string.
 * An unchecked flag is stored as false when it is required or the binding already held it.
 *
 * @param fields Each parameter that has a field, with the field's value; null when it is empty.
 */
fun editArguments(
    existing: Map<String, Any?>,
    fields: List<Pair<KeymapParameter, Any?>>,
): ArgumentEdit {
    val arguments = existing.toMutableMap()
    for ((parameter, value) in fields) {
        val name = parameter.name
        val supplied =
            when (value) {
                null, "" -> existing[name] == "" && parameter.type == KeymapParameter.Type.TEXT
                false -> parameter.isRequired || existing[name] != null
                else -> true
            }
        when {
            supplied -> arguments[name] = value ?: ""
            parameter.isRequired -> return ArgumentEdit.Missing(parameter)
            else -> arguments.remove(name)
        }
    }
    return ArgumentEdit.Ready(arguments)
}
