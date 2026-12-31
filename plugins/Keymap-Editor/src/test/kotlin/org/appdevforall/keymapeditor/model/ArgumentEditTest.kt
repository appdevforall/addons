package org.appdevforall.keymapeditor.model

import org.appdevforall.codeonthego.plugins.services.KeymapParameter
import org.appdevforall.codeonthego.plugins.services.KeymapParameter.Type
import org.junit.Assert.assertEquals
import org.junit.Test

class ArgumentEditTest {
    private fun parameter(
        type: Type,
        required: Boolean = false,
    ) = KeymapParameter("arg", type, emptyList(), required)

    private fun ready(vararg arguments: Pair<String, Any?>) = ArgumentEdit.Ready(mapOf(*arguments))

    @Test
    fun argumentsWithoutAFieldAreKept() {
        val existing = mapOf("path" to "notes", "arg" to "old")

        assertEquals(ready("path" to "notes"), editArguments(mapOf("path" to "notes"), emptyList()))
        assertEquals(ready("path" to "notes", "arg" to "new"), editArguments(existing, listOf(parameter(Type.TEXT) to "new")))
    }

    @Test
    fun textKeepsItsWhitespace() {
        assertEquals(ready("arg" to " notes "), editArguments(emptyMap(), listOf(parameter(Type.TEXT) to " notes ")))
        assertEquals(ready("arg" to "  "), editArguments(emptyMap(), listOf(parameter(Type.TEXT, required = true) to "  ")))
    }

    @Test
    fun anEmptyTextArgumentSurvivesAnEdit() {
        val existing = mapOf("arg" to "")

        assertEquals(ready("arg" to ""), editArguments(existing, listOf(parameter(Type.TEXT, required = true) to "")))
        assertEquals(ready("arg" to ""), editArguments(existing, listOf(parameter(Type.TEXT) to "")))
    }

    @Test
    fun clearingAFieldRemovesAnOptionalArgumentAndReportsARequiredOne() {
        val required = parameter(Type.TEXT, required = true)
        val existing = mapOf("arg" to "old")

        assertEquals(ready(), editArguments(existing, listOf(parameter(Type.TEXT) to "")))
        assertEquals(ready(), editArguments(existing, listOf(parameter(Type.WHOLE_NUMBER) to null)))
        assertEquals(ArgumentEdit.Missing(required), editArguments(existing, listOf(required to "")))
    }

    @Test
    fun anUncheckedFlagIsStoredOnlyWhenRequiredOrAlreadyPresent() {
        assertEquals(ready("arg" to false), editArguments(emptyMap(), listOf(parameter(Type.FLAG, required = true) to false)))
        assertEquals(ready("arg" to false), editArguments(mapOf("arg" to true), listOf(parameter(Type.FLAG) to false)))
        assertEquals(ready(), editArguments(emptyMap(), listOf(parameter(Type.FLAG) to false)))
    }
}
