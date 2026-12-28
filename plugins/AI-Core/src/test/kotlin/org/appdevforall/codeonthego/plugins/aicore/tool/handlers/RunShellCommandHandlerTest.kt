package org.appdevforall.codeonthego.plugins.aicore.tool.handlers

import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.ServiceRegistry
import org.appdevforall.codeonthego.plugins.aicore.tool.ApprovalPreview
import org.appdevforall.codeonthego.plugins.aicore.tool.Validation
import org.appdevforall.codeonthego.plugins.aicore.tool.pathsIn
import org.appdevforall.codeonthego.plugins.services.IdeTerminalService
import org.appdevforall.codeonthego.plugins.services.TerminalCommandResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [RunShellCommandHandler] — the tool that runs a shell command in the IDE's visible
 * Terminal, so the agent runs a script itself instead of handing it to the user (ADFA-6339).
 */
class RunShellCommandHandlerTest {

    private lateinit var context: PluginContext
    private lateinit var services: ServiceRegistry
    private lateinit var terminal: IdeTerminalService
    private lateinit var handler: RunShellCommandHandler

    @Before
    fun setup() {
        terminal = mockk()
        services = mockk()
        context = mockk()
        every { context.services } returns services
        every { context.logger } returns mockk(relaxed = true)
        every { services.get(IdeTerminalService::class.java) } returns terminal
        handler = RunShellCommandHandler(context)
    }

    private fun answerWith(result: TerminalCommandResult) {
        coEvery { terminal.runInTerminal(any(), any()) } returns result
    }

    @Test
    fun givenNoTerminalService_whenRunning_thenItFails() = runTest {
        every { services.get(IdeTerminalService::class.java) } returns null

        val result = handler.execute(mapOf("command" to "ls"))

        assertFalse(result.success)
        assertTrue(result.message.contains("not available"))
    }

    @Test
    fun givenABlankCommand_whenValidating_thenItIsRejectedBeforeApproval() = runTest {
        val validation = handler.validate(mapOf("command" to "  "))

        assertTrue(validation is Validation.Rejected)
    }

    @Test
    fun givenNoCommand_whenRunning_thenNothingRuns() = runTest {
        val result = handler.execute(emptyMap())

        assertFalse(result.success)
        coVerify(exactly = 0) { terminal.runInTerminal(any(), any()) }
    }

    @Test
    fun givenACommandAndDirectory_whenRunning_thenTheTerminalGetsThemAsWritten() = runTest {
        answerWith(TerminalCommandResult.Completed(0, "ok"))

        handler.execute(mapOf("command" to "./scripts/check.sh --all", "working_directory" to " app "))

        coVerify { terminal.runInTerminal("./scripts/check.sh --all", "app") }
    }

    @Test
    fun givenNoDirectory_whenRunning_thenItRunsAtTheProjectRoot() = runTest {
        answerWith(TerminalCommandResult.Completed(0, "ok"))

        handler.execute(mapOf("command" to "pwd", "working_directory" to ""))

        coVerify { terminal.runInTerminal("pwd", null) }
    }

    @Test
    fun givenExitCodeZero_whenRunning_thenItSucceedsWithTheOutput() = runTest {
        answerWith(TerminalCommandResult.Completed(0, "$ ls\nbuild.gradle.kts"))

        val result = handler.execute(mapOf("command" to "ls"))

        assertTrue(result.success)
        assertEquals("$ ls\nbuild.gradle.kts", result.data)
    }

    @Test
    fun givenANonZeroExitCode_whenRunning_thenItSucceedsWithTheCodeAndOutput() = runTest {
        answerWith(TerminalCommandResult.Completed(1, "$ grep -rn TODO app/src"))

        val result = handler.execute(mapOf("command" to "grep -rn TODO app/src"))

        // grep finding nothing exits 1: that is the answer, not a failed tool call.
        assertTrue(result.success)
        assertTrue(result.message.contains("exited with code 1"))
        assertEquals("$ grep -rn TODO app/src", result.data)
    }

    @Test
    fun givenACommandStillRunning_whenRunning_thenItSaysToLeaveItRunning() = runTest {
        answerWith(TerminalCommandResult.Running("cmd-1", "AI Core 1", "$ npm start\nlistening on 3000"))

        val result = handler.execute(mapOf("command" to "npm start"))

        assertTrue(result.success)
        assertTrue(result.message.contains("still running in Terminal session \"AI Core 1\""))
        assertTrue(result.message.contains("command id \"cmd-1\""))
        assertTrue(result.data!!.contains("do not run it again"))
        assertTrue(result.data!!.contains("leave it running unless the user asks you to stop it"))
        assertTrue(result.data!!.endsWith("listening on 3000"))
    }

    @Test
    fun givenACommandWaitingForInput_whenRunning_thenItIsNotReportedAsSucceeded() = runTest {
        answerWith(TerminalCommandResult.Running("cmd-2", "AI Core 1", "Do you want to continue? [Y/n]"))

        val result = handler.execute(mapOf("command" to "pkg install foo"))

        // An install stopped at a prompt must not reach the user as one that worked.
        assertFalse(result.data!!.contains("succeeded"))
        assertTrue(result.data!!.contains("has not exited yet"))
        assertTrue(result.data!!.contains("if it asks for input"))
        assertTrue(result.data!!.contains("tell the user to answer it there"))
    }

    @Test
    fun givenACommandLeftRunning_whenRunning_thenItIsRecordedUnderItsId() = runTest {
        val started = StartedCommands()
        answerWith(TerminalCommandResult.Running("cmd-3", "AI Core 2", "PING 1.1.1.1"))

        RunShellCommandHandler(context, started).execute(mapOf("command" to "ping 1.1.1.1"))

        assertEquals(StartedCommands.Started("ping 1.1.1.1", "AI Core 2"), started.find("cmd-3"))
    }

    @Test
    fun givenACommandThatDidNotStart_whenRunning_thenItReportsTheReason() = runTest {
        answerWith(TerminalCommandResult.NotStarted("The terminal environment is not installed"))

        val result = handler.execute(mapOf("command" to "ls"))

        assertFalse(result.success)
        assertTrue(result.message.contains("did not start: The terminal environment is not installed"))
    }

    @Test
    fun givenAFixableReasonNotToStart_whenRunning_thenTheModelIsNotToldRetryingWillNotHelp() = runTest {
        answerWith(TerminalCommandResult.NotStarted("Working directory does not exist: ap"))

        val result = handler.execute(mapOf("command" to "ls", "working_directory" to "ap"))

        assertFalse(result.success)
        assertTrue(result.message.contains("Working directory does not exist: ap"))
        assertFalse(result.error_details!!.contains("will not help"))
    }

    @Test
    fun givenADirectoryOutsideTheProject_whenRunning_thenItIsRefusedWithTheReason() = runTest {
        coEvery { terminal.runInTerminal(any(), any()) } throws
            SecurityException("Working directory is outside the project root")

        val result = handler.execute(mapOf("command" to "ls", "working_directory" to "/sdcard"))

        assertFalse(result.success)
        assertTrue(result.message.contains("outside the project root"))
    }

    @Test
    fun givenTheShellTool_whenAskingForApproval_thenItIsShownAsACommandAndNeverSessionApproved() {
        assertEquals(ApprovalPreview.SHELL_COMMAND, handler.approvalPreview)
        assertFalse(handler.allowsSessionApproval)
    }

    @Test
    fun givenTheShellTool_whenDispatched_thenTheWorkingDirectoryIsContainedToTheProject() {
        assertEquals(listOf(RunShellCommandHandler.ARG_WORKING_DIRECTORY), handler.pathArgs)
        assertFalse(handler.resolvesPathsInternally)
    }

    @Test
    fun givenTheShellTool_whenDispatched_thenItMutatesTheProjectWithoutNamingAPath() {
        assertTrue(handler.mutatesProject)
        assertTrue(handler.pathsIn(mapOf("command" to "sed -i s/a/b/ A.kt", "working_directory" to "app")).isEmpty())
    }

    @Test
    fun givenARunningCommand_whenTheAgentIsStopped_thenTheCancellationReachesTheTerminal() = runTest {
        var cancelled = false
        coEvery { terminal.runInTerminal(any(), any()) } coAnswers {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }

        val job = launch { handler.execute(mapOf("command" to "sleep 100")) }
        runCurrent()
        job.cancelAndJoin()

        assertTrue(cancelled)
    }
}
