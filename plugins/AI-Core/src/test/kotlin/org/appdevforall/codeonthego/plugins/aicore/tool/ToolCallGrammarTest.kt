package org.appdevforall.codeonthego.plugins.aicore.tool

import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for [ToolCallGrammar]'s argument names, which a contributed tool's schema can widen. */
class ToolCallGrammarTest {

    private fun keyRule(vararg names: String): String =
        ToolCallGrammar.build(listOf("respond"), names.toList()).lines().single { it.startsWith("key") }

    @Test
    fun givenOnlyPlainNames_whenBuilt_thenTheKeyRuleIsUnchanged() {
        assertTrue(keyRule("file_path", "query").endsWith("::= [a-z_]+"))
    }

    @Test
    fun givenNamesThePlainShapeCannotSpell_whenBuilt_thenEachIsAllowedWhole() {
        val rule = keyRule("repoName", "line2", "per-page", "repoName")

        assertTrue(rule, rule.endsWith("::= [a-z_]+ | \"repoName\" | \"line2\" | \"per-page\""))
    }

    @Test
    fun givenANameThatCouldEndTheQuote_whenBuilt_thenItIsLeftOut() {
        // Schema property names are remote text; one bad name must not break or rewrite the grammar.
        assertTrue(keyRule("a\" | \"b", "x\\", "new\nline", "").endsWith("::= [a-z_]+"))
    }
}
