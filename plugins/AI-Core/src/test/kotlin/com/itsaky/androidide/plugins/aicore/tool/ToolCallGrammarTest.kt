package com.itsaky.androidide.plugins.aicore.tool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [ToolCallGrammar]: a call can only carry its own tool's arguments, and always
 * carries the required ones, so "Missing required argument" is not a reply the model can earn.
 */
class ToolCallGrammarTest {

    private fun ruleOf(grammar: String, tool: String): String =
        grammar.lines().single { it.contains("\"\\\"$tool\\\",") }.substringAfter("\\\"args\\\":\" ")

    private val edit = ToolSchema.objectOf(
        "file_path" to ToolSchema.string(),
        "old_string" to ToolSchema.string(),
        "new_string" to ToolSchema.string(),
        "replace_all" to ToolSchema.boolean(),
        required = listOf("file_path", "old_string", "new_string"),
    )

    @Test
    fun givenAToolWithRequiredArguments_whenBuilt_thenACallMustCarryThemByNameAndMayAddTheOptionalOne() {
        // The model sent create_file a "new_string", and edit_file no "old_string" at all.
        val rule = ruleOf(ToolCallGrammar.build(mapOf("edit_file" to edit)), "edit_file")

        assertEquals(
            """"{" "\"file_path\":\"" val "\"" "," "\"old_string\":\"" val "\"" "," "\"new_string\":\"" val "\"" """ +
                """("," "\"replace_all\":\"" bool "\"")? "}"""",
            rule,
        )
    }

    @Test
    fun givenAToolWithOnlyOptionalArguments_whenBuilt_thenACallMayCarryAnyOfThemInOrderOrNone() {
        val schema = ToolSchema.objectOf("path" to ToolSchema.string(), "depth" to ToolSchema.integer())

        val rule = ruleOf(ToolCallGrammar.build(mapOf("list_files" to schema)), "list_files")

        assertEquals(
            """"{" ("\"path\":\"" val "\"" ("," "\"depth\":\"" int "\"")? | "\"depth\":\"" int "\"")? "}"""",
            rule,
        )
    }

    @Test
    fun givenAToolWithNoArguments_whenBuilt_thenItsCallCarriesNone() {
        val rule = ruleOf(ToolCallGrammar.build(mapOf("gradle_sync" to ToolSchema.objectOf())), "gradle_sync")

        assertEquals("\"{}\"", rule)
    }

    @Test
    fun givenAToolWhoseArgumentsAreNotPlainValues_whenBuilt_thenAnyArgumentsAreAllowed() {
        // A contributed tool may take a list or an object, which this grammar does not spell out.
        val nested = ToolSchema.objectOf("items" to mapOf("type" to "array"))

        val grammar = ToolCallGrammar.build(mapOf("plugin_tool" to nested, "unknown_tool" to null))

        assertEquals("args", ruleOf(grammar, "plugin_tool"))
        assertEquals("args", ruleOf(grammar, "unknown_tool"))
    }

    @Test
    fun givenSeveralTools_whenBuilt_thenTheCallIsOneOfThemInTheEnvelope() {
        val grammar = ToolCallGrammar.build(mapOf("gradle_sync" to ToolSchema.objectOf(), "edit_file" to edit))

        assertTrue(grammar, grammar.startsWith("root ::= \"<tool_call>{\\\"tool\\\":\" (t0 | t1) \"}</tool_call>\"\n"))
        assertTrue(grammar, grammar.contains("\nt0 ::= \"\\\"gradle_sync\\\",\\\"args\\\":\" \"{}\"\n"))
        assertTrue(grammar, grammar.contains("\nt1 ::= \"\\\"edit_file\\\",\\\"args\\\":\" \"{\""))
    }
}
