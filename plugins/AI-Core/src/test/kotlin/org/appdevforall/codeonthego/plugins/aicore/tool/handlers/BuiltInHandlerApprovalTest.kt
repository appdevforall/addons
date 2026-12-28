package org.appdevforall.codeonthego.plugins.aicore.tool.handlers

import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolHandler
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The invariant behind the approval gate: whether the user is asked is decided by the handler's own
 * `requiresApproval`, so every built-in that acts on the project has to declare it. A name list
 * beside the gate used to exempt two of them, and nothing failed when it drifted out of step.
 */
class BuiltInHandlerApprovalTest {

    private companion object {
        /** Built-ins that change the project, install an app, start a build, or run or stop a command. */
        val MUTATING_TOOLS = setOf(
            "create_file",
            "update_file",
            "edit_file",
            "add_dependency",
            "run_app",
            "gradle_sync",
            "run_gradle_task",
            "quick_build",
            "run_shell_command",
            "stop_terminal_command",
            "generate_from_template",
        )

        /** The subset that rewrites a project file, which is what the progress guard counts. */
        val WRITING_TOOLS = setOf("create_file", "update_file", "edit_file", "add_dependency", "run_shell_command")

        /**
         * Built-ins that only read. `open_file` belongs here despite opening an editor tab: it
         * shows the user a file rather than changing one, and asking to read is noise.
         */
        val READ_ONLY_TOOLS = setOf(
            "read_file",
            "list_files",
            "search_project",
            "open_file",
            "read_build_output",
            "list_gradle_tasks",
            // Its query goes to the provider already holding the conversation; no new party sees it.
            "web_search",
            // Searches the names and descriptions of tools already listed; calling one still asks.
            "find_tools",
            "read_app_logs",
            "read_ide_logs",
            // Output of a command the user already approved; the host reads only the agent's sessions.
            "read_terminal_command",
        )

        /** Built-ins that reach a host the model chose, so the user sees where before it happens. */
        val OUTBOUND_TOOLS = setOf("fetch_url")
    }

    private val context = mockk<PluginContext>(relaxed = true)

    /** The catalogue the chat registers, not a copy of it, so a new built-in lands here too. */
    private val builtIns: List<ToolHandler> = BuiltInToolHandlers.create(context)

    @Test
    fun givenEveryBuiltIn_whenItIsClassified_thenTheTwoSetsAccountForAllOfThem() {
        // So a new handler cannot be added without someone deciding which side it is on.
        assertEquals(
            "classify the new built-in below before shipping it",
            MUTATING_TOOLS + READ_ONLY_TOOLS + OUTBOUND_TOOLS,
            builtIns.mapTo(mutableSetOf()) { it.toolName },
        )
    }

    @Test
    fun givenABuiltInThatActsOnTheProject_whenItIsRegistered_thenItRequiresApproval() {
        val unguarded = builtIns.filter { it.toolName in MUTATING_TOOLS && !it.requiresApproval }

        assertTrue(
            "these run without asking the user: ${unguarded.map { it.toolName }}",
            unguarded.isEmpty(),
        )
    }

    @Test
    fun givenABuiltInThatReachesAModelChosenHost_whenItIsRegistered_thenItRequiresApproval() {
        val unguarded = builtIns.filter { it.toolName in OUTBOUND_TOOLS && !it.requiresApproval }

        assertTrue("these reach the network without asking: ${unguarded.map { it.toolName }}", unguarded.isEmpty())
    }

    @Test
    fun givenTheBuiltIns_whenListed_thenBothWebToolsAreAlwaysAmongThem() {
        val names = builtIns.map { it.toolName }

        assertTrue(names.contains("web_search"))
        assertTrue(names.contains("fetch_url"))
    }

    @Test
    fun givenABuiltInThatOnlyReads_whenItIsRegistered_thenItNeedsNoApproval() {
        // The other half of the rule: a dialog on every read is what trains the user to tap through.
        val overGuarded = builtIns.filter { it.toolName in READ_ONLY_TOOLS && it.requiresApproval }

        assertTrue(
            "these ask the user for a read: ${overGuarded.map { it.toolName }}",
            overGuarded.isEmpty(),
        )
    }

    @Test
    fun givenEveryBuiltIn_whenItIsRegistered_thenOnlyTheWritersCountAsChangingTheProject() {
        // A build tool asks first without writing, so approval is not the signal the guard reads.
        assertEquals(
            WRITING_TOOLS,
            builtIns.filter { it.mutatesProject }.mapTo(mutableSetOf()) { it.toolName },
        )
    }

    @Test
    fun givenEveryBuiltIn_whenItIsRegistered_thenOnlyTheFileWritersCountForAChangeNotMadeAndOnlyAnEditCorrectsItsPath() {
        // A failed write is keyed as its tool resolves the path; keyed as an edit, a failed create
        // would be matched to another file of the same name.
        assertEquals(
            setOf("create_file", "update_file", "edit_file"),
            builtIns.filter { it.writesFiles }.mapTo(mutableSetOf()) { it.toolName },
        )
        assertEquals(setOf("edit_file"), builtIns.filter { it.correctsPaths }.mapTo(mutableSetOf()) { it.toolName })
    }
}
