package org.appdevforall.codeonthego.plugins.aicore.managers

import android.content.SharedPreferences
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.aicore.backends.AiBackend

/**
 * The instructions the user writes once in AI Settings for every chat, stored as typed in the Agent's
 * settings file beside the backend choice.
 */
object CustomInstructionsStore {

    /** Key the text is stored under in [AiBackend.PREFERENCE_FILE]. */
    const val PREFERENCE_KEY = "custom_instructions"

    /**
     * @param context the plugin context.
     * @return the Agent's settings file, which holds the instructions.
     */
    fun preferences(context: PluginContext): SharedPreferences =
        context.getPluginSharedPreferences(AiBackend.PREFERENCE_FILE)

    /**
     * @param prefs the Agent's settings file.
     * @return the instructions exactly as typed, for the settings field; empty when none are stored.
     */
    fun typed(prefs: SharedPreferences): String = prefs.getString(PREFERENCE_KEY, null).orEmpty()

    /**
     * @param prefs the Agent's settings file.
     * @return the instructions a prompt carries: trimmed, and empty when only whitespace is stored.
     */
    fun forPrompt(prefs: SharedPreferences): String = typed(prefs).trim()

    /**
     * Stores [text] as typed.
     *
     * @param prefs the Agent's settings file.
     * @param text the field's contents.
     */
    fun save(prefs: SharedPreferences, text: String) {
        prefs.edit().putString(PREFERENCE_KEY, text).apply()
    }
}
