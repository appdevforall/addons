package org.appdevforall.shellhooks.engine

import org.appdevforall.codeonthego.plugins.extensions.CommandOutput
import org.appdevforall.codeonthego.plugins.extensions.CommandResult
import org.appdevforall.codeonthego.plugins.extensions.CommandSpec
import org.appdevforall.codeonthego.plugins.services.IdeCommandService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Runs one command and suspends until it ends; cancelling the caller stops the command. Each line
 * the command prints also goes to [output] as it arrives, so a run that is stopped before the
 * host reports keeps what it printed.
 */
fun interface CommandRunner {
    suspend fun run(
        spec: CommandSpec.ShellCommand,
        timeoutMs: Long,
        output: OutputTail,
    ): CommandResult
}

/** [CommandRunner] over the IDE's headless command service. */
class IdeCommandRunner(
    private val service: () -> IdeCommandService?,
) : CommandRunner {
    override suspend fun run(
        spec: CommandSpec.ShellCommand,
        timeoutMs: Long,
        output: OutputTail,
    ): CommandResult {
        val commands = service() ?: return CommandResult.Failure(-1, "", "", "The IDE's command service is unavailable", 0)
        val execution = commands.executeCommand(spec, timeoutMs)
        return try {
            coroutineScope {
                // The host buffers every output line until someone reads them; drain them so a
                // chatty script does not hold its whole output twice, and keep the tail for a run
                // that is stopped before the host reports.
                val drain =
                    launch {
                        execution.output.collect { line ->
                            when (line) {
                                is CommandOutput.StdOut -> output.append(line.line)
                                is CommandOutput.StdErr -> output.append(line.line)
                                is CommandOutput.ExitCode -> Unit
                            }
                        }
                    }
                execution.await().also { drain.cancel() }
            }
        } catch (e: CancellationException) {
            execution.cancel()
            throw e
        }
    }
}

/** How each script is launched: the bundled wrapper, the script, then the event's arguments. */
object HookInvocation {
    /** The wrapper's own timeout signal, telling it how long the script may run. */
    const val TIMEOUT_VARIABLE = "COGO_TIMEOUT_SECONDS"

    fun spec(
        wrapper: File,
        script: ResolvedScript,
        event: HookEvent,
        ideVersion: String?,
        timeoutSeconds: Long? = null,
    ): CommandSpec.ShellCommand =
        CommandSpec.ShellCommand(
            executable = "sh",
            arguments = listOf(wrapper.path, script.executable.path) + event.args,
            // Null: the host's current project root, which can be the last project opened even
            // after it closed. The wrapper then changes to COGO_PROJECT_DIR, which for
            // project-closed the host would refuse, or to HOME when that is empty.
            workingDirectory = null,
            environment = environment(script, event, ideVersion) + listOfNotNull(timeoutSeconds?.let { TIMEOUT_VARIABLE to it.toString() }),
        )

    fun environment(
        script: ResolvedScript,
        event: HookEvent,
        ideVersion: String?,
    ): Map<String, String> = variables(event.hook.id, event.projectDir, ideVersion, script.hooksDir, script.original, script.source)

    /** An action's: the same variables as a hook's, with `action` for the hook. Actions are global only. */
    fun actionEnvironment(
        action: File,
        actionsDir: File,
        projectDir: File?,
        ideVersion: String?,
    ): Map<String, String> = variables(HookRun.ACTION, projectDir, ideVersion, actionsDir, action, ScriptSource.GLOBAL)

    // The one list of what every script is told, hook or action; the docs list the same names.
    private fun variables(
        hook: String,
        projectDir: File?,
        ideVersion: String?,
        hooksDir: File,
        script: File,
        source: ScriptSource,
    ): Map<String, String> =
        buildMap {
            put("COGO_HOOK", hook)
            put("COGO_PROJECT_DIR", projectDir?.path ?: "")
            ideVersion?.let { put("COGO_IDE_VERSION", it) }
            put("COGO_HOOKS_DIR", hooksDir.path)
            put("COGO_HOOK_SCRIPT", script.path)
            put("COGO_HOOK_SOURCE", source.id)
        }
}

/**
 * Runs hook scripts one at a time, in the order their events reach the plugin. That is not always
 * the order things happened: the IDE reports project and save events through a thread of its own,
 * other events directly. Events wait in a bounded queue; when it is full the oldest is dropped.
 * One at a time keeps the plugin far under the host's limit of three concurrent commands, and
 * keeps a burst of saves from starting a burst of processes.
 *
 * A script gets the user's timeout three times over. The wrapper stops it, and every process it
 * started, at the limit when the Terminal has GNU `timeout` ([timeoutAvailable]). The host is asked
 * to stop it [WRAPPER_KILL_GRACE_MS] later, which a blocking wait in the host does not always
 * honour. This runner gives up [TIMEOUT_GRACE_MS] after that and cancels the command.
 *
 * [clock] is wall time, for when a run started. How long a run took comes from [elapsedClock],
 * which must not jump: a clock set back mid-run must not make a timeout look like an early exit.
 */
class HookRunner(
    scope: CoroutineScope,
    private val resolver: ScriptResolver,
    private val commands: CommandRunner,
    private val log: HookLog,
    private val wrapper: () -> File?,
    private val timeoutMs: () -> Long,
    private val timeoutAvailable: () -> Boolean = { false },
    private val ideVersion: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val elapsedClock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val warn: (String, Throwable?) -> Unit = { _, _ -> },
    capacity: Int = DEFAULT_QUEUE_CAPACITY,
) {
    private val queue =
        Channel<HookEvent>(capacity, BufferOverflow.DROP_OLDEST) { dropped ->
            warn("Shell Hooks: queue full, dropped ${dropped.hook.id}", null)
        }

    private val worker: Job =
        scope.launch {
            for (event in queue) process(event)
        }

    /** Queues [event]; false once the runner is closed. */
    fun submit(event: HookEvent): Boolean = queue.trySend(event).isSuccess

    /** Stops taking events and cancels the script running now. */
    fun close() {
        queue.close()
        worker.cancel()
    }

    private suspend fun process(event: HookEvent) {
        val scripts =
            try {
                resolver.resolve(event)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // An Error too (say OutOfMemoryError): it must not end the worker for the session.
                warn("Shell Hooks: cannot list scripts for ${event.hook.id}: $e", e)
                return
            }
        for (script in scripts) runOne(event, script)
    }

    private suspend fun runOne(
        event: HookEvent,
        script: ResolvedScript,
    ) {
        val started = clock()
        val startedElapsed = elapsedClock()
        val limit = timeoutMs()
        // Checked per run, as the wrapper checks: `timeout` can be installed or removed between runs.
        val underTimeout = timeoutAvailable()
        val wrapperFile = wrapper()
        val tail = OutputTail()
        val (outcome, exitCode, output) =
            if (wrapperFile == null) {
                Triple(Outcome.NOT_STARTED, null, "The hook runner script is missing")
            } else {
                val spec = HookInvocation.spec(wrapperFile, script, event, ideVersion, timeoutSeconds = (limit + 999) / 1000)
                val hostLimit = limit + WRAPPER_KILL_GRACE_MS
                try {
                    withTimeoutOrNull(hostLimit + TIMEOUT_GRACE_MS) { commands.run(spec, hostLimit, tail) }
                        ?.let { describe(it, elapsed = elapsedClock() - startedElapsed, limit = limit, underTimeout = underTimeout) }
                        ?: Triple(Outcome.TIMED_OUT, null, stopped(tail.text(), limit))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // A refused start: the concurrency limit, or a permission the plugin lacks. An
                    // Error too: a LinkageError from a host with another API, or running out of
                    // memory while the IDE builds. Rethrown, it would reach the thread's
                    // uncaught-exception handler and end Code on the Go, not just this run. Logged as
                    // well as recorded: the Hooks tab's log is in memory, so a restart or newer runs lose it.
                    val reason = notStarted(e)
                    warn("Shell Hooks: ${script.original.name} for ${event.hook.id} did not start: $reason", e)
                    Triple(Outcome.NOT_STARTED, null, reason)
                }
            }
        log.record(
            HookRun(
                startedAtMillis = started,
                hook = event.hook,
                script = script.original,
                source = script.source,
                target = event.target,
                outcome = outcome,
                exitCode = exitCode,
                durationMillis = elapsedClock() - startedElapsed,
                output = output,
            ),
        )
    }

    private fun describe(
        result: CommandResult,
        elapsed: Long,
        limit: Long,
        underTimeout: Boolean,
    ): Triple<Outcome, Int?, String> =
        when (result) {
            is CommandResult.Success -> Triple(Outcome.SUCCEEDED, result.exitCode, HookLog.combineOutput(result.stdout, result.stderr))
            is CommandResult.Failure -> {
                val output = HookLog.combineOutput(result.stdout, result.stderr)
                val error = result.error
                when {
                    error != null && error.contains("timed out", ignoreCase = true) ->
                        Triple(Outcome.TIMED_OUT, null, listOf(output, error).filter { it.isNotBlank() }.joinToString("\n"))
                    // Mostly a start that failed, but the host reports an error after a start the
                    // same way, so whatever the script printed is kept.
                    error != null && result.exitCode == -1 ->
                        Triple(Outcome.NOT_STARTED, null, listOf(output, error).filter { it.isNotBlank() }.joinToString("\n"))
                    // GNU timeout: 124 after TERM, 137 when it had to KILL. Only when the wrapper ran
                    // the script under timeout, and only once the run reached its limit: otherwise a
                    // 124 or 137 is the script's own (passed on from an inner timeout, or a kill for
                    // memory), an ordinary failure.
                    (result.exitCode == TIMEOUT_EXIT || result.exitCode == TIMEOUT_KILL_EXIT) && underTimeout && elapsed >= limit ->
                        Triple(Outcome.TIMED_OUT, null, stopped(output, limit))
                    else -> Triple(Outcome.FAILED, result.exitCode, output)
                }
            }
            is CommandResult.Cancelled -> Triple(Outcome.CANCELLED, null, HookLog.combineOutput(result.partialStdout, result.partialStderr))
        }

    private fun stopped(
        output: String,
        limit: Long,
    ): String = listOf(output.trimEnd(), "Stopped after ${limit / 1000} s").filter { it.isNotBlank() }.joinToString("\n")

    // A refused start's message is meant for the user. An Error's often is not ("executeCommand" for a
    // NoSuchMethodError), so its type goes first.
    private fun notStarted(e: Throwable): String =
        when {
            e !is Error -> e.message ?: e.javaClass.simpleName
            e.message.isNullOrBlank() -> e.javaClass.simpleName
            else -> "${e.javaClass.simpleName}: ${e.message}"
        }

    companion object {
        const val DEFAULT_QUEUE_CAPACITY = 64

        /** How much longer than the user's limit the host gets, so the wrapper's own stop comes first. */
        const val WRAPPER_KILL_GRACE_MS = 10_000L

        /** How much longer than that this runner waits for the host before cancelling the command. */
        const val TIMEOUT_GRACE_MS = 5_000L

        const val TIMEOUT_EXIT = 124
        const val TIMEOUT_KILL_EXIT = 137
    }
}

/**
 * Collapses a burst of events into the last one, delivered [delayMs] after the burst ends.
 * Switching through five tabs runs file-activated once, for the tab the user stopped on.
 */
class Coalescer(
    private val scope: CoroutineScope,
    private val delayMs: Long,
    private val emit: (HookEvent) -> Unit,
) {
    private var pending: Job? = null

    fun offer(event: HookEvent) {
        synchronized(this) {
            pending?.cancel()
            pending =
                scope.launch {
                    delay(delayMs)
                    emit(event)
                }
        }
    }

    fun cancel() {
        synchronized(this) { pending?.cancel() }
    }
}
