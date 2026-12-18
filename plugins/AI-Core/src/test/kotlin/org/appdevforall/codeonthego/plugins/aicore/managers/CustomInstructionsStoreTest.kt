package org.appdevforall.codeonthego.plugins.aicore.managers

import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

/** Unit tests for [CustomInstructionsStore], the instructions the user wrote in AI Settings. */
class CustomInstructionsStoreTest {

    private val prefs: SharedPreferences = mockk()

    private fun stored(text: String?) {
        every { prefs.getString(CustomInstructionsStore.PREFERENCE_KEY, null) } returns text
    }

    @Test
    fun givenTypedInstructions_whenReadForAPrompt_thenOnlyTheSurroundingWhitespaceIsDropped() {
        stored("\n  Explain things simply.\nReply in Spanish.  \n")

        assertEquals("Explain things simply.\nReply in Spanish.", CustomInstructionsStore.forPrompt(prefs))
    }

    @Test
    fun givenTypedInstructions_whenReadForTheSettingsField_thenTheyAreAsTyped() {
        stored("Explain things simply.\n")

        assertEquals("Explain things simply.\n", CustomInstructionsStore.typed(prefs))
    }

    @Test
    fun givenOnlyWhitespace_whenReadForAPrompt_thenThereAreNone() {
        stored(" \n\t ")

        assertEquals("", CustomInstructionsStore.forPrompt(prefs))
    }

    @Test
    fun givenNothingStored_whenRead_thenThereAreNone() {
        stored(null)

        assertEquals("", CustomInstructionsStore.forPrompt(prefs))
        assertEquals("", CustomInstructionsStore.typed(prefs))
    }
}
