package com.appdevforall.python.plugin

import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.Toast
import com.appdevforall.python.plugin.InstallDiagnostics.Check
import org.appdevforall.codeonthego.plugins.IPlugin
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.extensions.BuildActionCategory
import org.appdevforall.codeonthego.plugins.extensions.BuildActionExtension
import org.appdevforall.codeonthego.plugins.extensions.CommandResult
import org.appdevforall.codeonthego.plugins.extensions.CommandSpec
import org.appdevforall.codeonthego.plugins.extensions.DocumentationExtension
import org.appdevforall.codeonthego.plugins.extensions.LanguageDefinition
import org.appdevforall.codeonthego.plugins.extensions.LanguageExtension
import org.appdevforall.codeonthego.plugins.extensions.LanguageServerDefinition
import org.appdevforall.codeonthego.plugins.extensions.PluginBuildAction
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipEntry
import org.appdevforall.codeonthego.plugins.extensions.ToolbarActionIds
import org.appdevforall.codeonthego.plugins.extensions.TreeSitterGrammar
import org.appdevforall.codeonthego.plugins.extensions.UIExtension
import org.appdevforall.codeonthego.plugins.services.IdeCommandService
import org.appdevforall.codeonthego.plugins.services.IdeEditorService
import org.appdevforall.codeonthego.plugins.services.IdeProjectService
import org.appdevforall.codeonthego.plugins.services.IdeTemplateService
import org.appdevforall.codeonthego.plugins.services.IdeTooltipService
import org.appdevforall.codeonthego.plugins.services.IdeUIService
import org.appdevforall.codeonthego.plugins.services.IdeTerminalService
import org.appdevforall.codeonthego.plugins.services.TerminalCommandResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream
import java.util.concurrent.atomic.AtomicReference

/**
 * Python Tools plugin.
 *
 * Contributes two project templates — a Flask web app and a starter Python project — built from
 * `.peb` Pebble assets. When the open project is in the Python domain it hides the built-in Gradle
 * toolbar actions and contributes Python build actions instead; non-Python projects are untouched.
 * On activate it ensures a Python interpreter is present, installing it with `apt-get` if not.
 *
 * Structure follows the flask-plugin standard (asset-based templates, vector icons, `sh -c`
 * commands). The Python-domain gating and the interpreter bootstrap are intentional additions: the
 * plugin must not steal the toolbar from Java/Kotlin/Android projects, and it must be usable on a
 * fresh device without Python pre-installed.
 */
class PythonToolsPlugin : IPlugin, BuildActionExtension, DocumentationExtension, LanguageExtension, UIExtension {

    private var pluginContext: PluginContext? = null
    private var templateService: IdeTemplateService? = null
    private var projectService: IdeProjectService? = null
    private var editorService: IdeEditorService? = null
    private var commandService: IdeCommandService? = null
    private var uiService: IdeUIService? = null
    private var tooltipService: IdeTooltipService? = null
    private var terminalService: IdeTerminalService? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile
    private var installJob: Job? = null

    // True only while Python is being installed because the probe found python itself missing. It stays
    // false during the probe, and while an install repairs only pip, so a run failure then is reported.
    @Volatile
    private var pythonInstalling = false

    // True from the start of an install until ensurePython succeeds. A sync that waited for the install
    // does not run pip if it is still true, because pip cannot work without Python.
    @Volatile
    private var pythonSetupFailed = false

    // The in-flight requirements install, set only by compareAndSet so two failures cannot start two pips.
    private val requirementsInstall = AtomicReference<RequirementsInstall?>(null)
    private var toolbarContainer: WeakReference<ViewGroup>? = null
    private val tooltipBindingScheduled = AtomicBoolean(false)
    private val requirementsSyncedRoot = AtomicReference<String?>(null)
    /** When each action label last passed (System.nanoTime), so an install that ends after a passing run stays quiet. */
    private val lastSuccessAt = ConcurrentHashMap<String, Long>()

    private enum class TestInstall { INSTALLING, DONE }

    /**
     * One entry per "project:module" key: [TestInstall.INSTALLING] while the recovery install runs, then
     * [TestInstall.DONE] once the module is installed. A key is claimed with one atomic putIfAbsent and changed at
     * the end in one step, so there is no gap in which a second install can start or a tap is told the wrong thing.
     * No entry means no install is running or finished, so a tap may start one.
     */
    private val testInstalls = ConcurrentHashMap<String, TestInstall>()

    /** The project each running action started in, by action id; read when the action ends. */
    private val startedRoots = ConcurrentHashMap<String, File>()

    /**
     * Held around the requirements.txt installs and the bundled-package install this plugin starts, so two never
     * write the same site-packages at once. The `pip install pytest` in the Run tests build action and the Install
     * requirements build action run through the IDE's build-action runner, outside this lock (tracked as ADFA-7637).
     */
    private val pipLock = Mutex()

    /** One Run action's Terminal run: tapping the same action again stops its last run first. */
    private class TerminalSlot {
        var job: Job? = null // Read and written only while holding terminalLock.
        @Volatile var commandId: String? = null
        @Volatile var root: File? = null // The project root the run in commandId started in.
        var file: File? = null // The file the run in commandId runs, if any. Read and written only while holding terminalLock.
        val taps = AtomicInteger()
    }

    /** What a Run tap starts: the [command], and the [file] it runs, so another slot running that file stops first. */
    private class RunTarget(val command: String, val file: File?)

    // Run app and Run current file keep separate runs, so a script can talk to a server that Run app started.
    // Run current file on the entry point itself uses Run app's run.
    private val terminalLock = Mutex()
    private val terminalSlots = mapOf(ACTION_RUN_APP to TerminalSlot(), ACTION_RUN_CURRENT_FILE to TerminalSlot())
    // Run current file taps in the order the student made them, counted on the main thread before any file check.
    private val currentFileTaps = AtomicLong()

    // One sync or Python check at a time: each check starts Python and can take over a minute, and the
    // toolbar refreshes often.
    private val syncInFlight = AtomicBoolean(false)

    override fun initialize(context: PluginContext): Boolean {
        pluginContext = context
        templateService = context.services.get(IdeTemplateService::class.java)
        projectService = context.services.get(IdeProjectService::class.java)
        editorService = context.services.get(IdeEditorService::class.java)
        commandService = context.services.get(IdeCommandService::class.java)
        uiService = context.services.get(IdeUIService::class.java)
        tooltipService = context.services.get(IdeTooltipService::class.java)
        terminalService = try {
            context.services.get(IdeTerminalService::class.java)
        } catch (e: LinkageError) {
            // Code on the Go before 26.42 has no Terminal service: Run then uses Build Output, as before.
            Log.w(TAG, "IdeTerminalService is not available", e)
            null
        }
        Log.i(TAG, "Python Tools initialized")
        return true
    }

    override fun activate(): Boolean {
        installPyHooks()
        registerTemplates()
        // A cancelled install kills only its shell; wait for it to wind down before starting another.
        val previous = installJob
        previous?.cancel()
        installJob = scope.launch {
            previous?.join()
            pythonSetupFailed = true
            if (ensurePython()) {
                pythonSetupFailed = false
                finishPythonSetup()
            } else {
                // Let the next toolbar refresh look again, even in a project that was synced before this start.
                requirementsSyncedRoot.set(null)
            }
        }
        Log.i(TAG, "Python Tools activated")
        return true
    }

    override fun deactivate(): Boolean {
        installJob?.cancel()
        templateService?.let { service ->
            service.unregisterTemplate(FLASK_CGT)
            service.unregisterTemplate(STARTER_CGT)
        }
        Log.i(TAG, "Python Tools deactivated")
        return true
    }

    override fun getLanguages(): List<LanguageDefinition> = listOf(
        LanguageDefinition(
            languageId = LANGUAGE_ID,
            fileExtensions = setOf("py"),
            grammar = TreeSitterGrammar(name = LANGUAGE_ID, queriesAssetPath = "treesitter/python"),
            server = LanguageServerDefinition(
                command = listOf(LANGUAGE_SERVER_COMMAND),
                environment = mapOf("PYTHONUNBUFFERED" to "1"),
            ),
        ),
    )

    override fun dispose() {
        scope.cancel()
        pluginContext = null
        templateService = null
        projectService = null
        editorService = null
        commandService = null
        uiService = null
        tooltipService = null
        terminalService = null
    }

    // region Build toolbar (Python domain only)

    override fun toolbarActionsToHide(): Set<String> {
        if (!isPythonProjectOpen()) return emptySet()
        syncRequirementsOnce()
        scheduleTooltipBinding()
        return ToolbarActionIds.BUILD_HIDEABLE
    }

    override fun getHiddenToolbarActionIds(): Set<String> =
        if (isPythonProjectOpen()) setOf(QUICK_BUILD_ACTION_ID) else emptySet()

    override fun getBuildActions(): List<PluginBuildAction> {
        if (!isPythonProjectOpen()) return emptyList()
        scheduleTooltipBinding()

        val actions = mutableListOf(
            PluginBuildAction(
                id = ACTION_RUN_APP,
                name = ACTION_LABELS.getValue(ACTION_RUN_APP),
                description = "Run the Python app (app.py, main.py, manage.py, __main__.py, or wsgi.py)",
                icon = R.drawable.ic_run_server,
                category = BuildActionCategory.BUILD,
                command = shell(if (terminalService != null) TERMINAL_HANDOFF else RUN_APP_SCRIPT),
                timeoutMs = if (terminalService != null) 10_000 else 1_800_000,
            ),
        )

        val current = editorService?.getCurrentFile()
        if (current != null && current.name.endsWith(".py")) {
            actions.add(
                PluginBuildAction(
                    id = ACTION_RUN_CURRENT_FILE,
                    name = ACTION_LABELS.getValue(ACTION_RUN_CURRENT_FILE),
                    description = "Run ${current.name}",
                    icon = R.drawable.ic_run_python,
                    category = BuildActionCategory.BUILD,
                    command = shell(if (terminalService != null) TERMINAL_HANDOFF else "exec python \"${current.absolutePath}\""),
                    timeoutMs = if (terminalService != null) 10_000 else 1_800_000,
                ),
            )
        }

        actions.add(
            PluginBuildAction(
                id = ACTION_SYNC_DEPS,
                name = ACTION_LABELS.getValue(ACTION_SYNC_DEPS),
                description = "Install dependencies from requirements.txt",
                icon = R.drawable.ic_sync_deps,
                category = BuildActionCategory.BUILD,
                command = shell(requirementsInstallScript()),
                timeoutMs = 300_000,
            ),
        )
        actions.add(
            PluginBuildAction(
                id = ACTION_TEST,
                name = ACTION_LABELS.getValue(ACTION_TEST),
                description = "Run the test suite with pytest",
                icon = R.drawable.ic_run_tests,
                category = BuildActionCategory.TEST,
                command = shell(
                    "pip show pytest > /dev/null 2>&1 || pip install pytest -q || " +
                        "{ echo 'Could not install pytest (see the pip error above). If you are offline, connect to the internet, then tap Run tests again.'; exit 1; }; " +
                        "python -m pytest -q; rc=\$?; " +
                        // pytest exits 5 when it collected no tests: either there is no test file, or the file has no test functions.
                        "if [ \$rc -eq 5 ]; then " +
                        "if [ -n \"\$(find . -name .venv -prune -o \\( -name 'test_*.py' -o -name '*_test.py' \\) -print | head -n 1)\" ]; then " +
                        "echo 'pytest found no tests to run. Name each test function test_<name>, and check that " +
                        "pytest.ini does not skip them, then tap Run tests again.'; " +
                        "else echo 'No tests yet. Add a file named test_<name>.py with functions " +
                        "named test_<name>, then tap Run tests again.'; fi; exit 0; fi; exit \$rc",
                ),
                timeoutMs = 600_000,
            ),
        )
        return actions
    }

    override fun onActionStarted(actionId: String) {
        Log.i(TAG, "Action started: $actionId")
        // The project the run belongs to, taken now: the student can open another project before it ends.
        val root = projectService?.getCurrentProject()?.rootDir
        if (root != null) startedRoots[actionId] = root else startedRoots.remove(actionId)
        if (terminalService == null) return
        // The host calls this on the main thread, so every file check runs off it, in a coroutine.
        when (actionId) {
            // The build action already said the program runs in the Terminal, so say why nothing does.
            ACTION_RUN_APP -> if (root == null) {
                notify("Open a project first.")
            } else {
                runInTerminal(actionId, root) {
                    val entry = entryPointFile(root) ?: run {
                        notify("No entry point found. Add main.py or app.py to the project folder.", long = true)
                        return@runInTerminal null
                    }
                    // Run app runs manage.py as runserver, a different program from manage.py run bare.
                    RunTarget(entryPointCommand(entry), entry.takeIf { it.name != "manage.py" })
                }
            }
            ACTION_RUN_CURRENT_FILE -> {
                val file = editorService?.getCurrentFile()?.takeIf { it.name.endsWith(".py") }
                if (file == null) {
                    notify("Open a .py file first.")
                    return
                }
                val tap = currentFileTaps.incrementAndGet()
                scope.launch {
                    // The file Run app runs as itself, such as a Flask app.py, shares Run app's run: a
                    // second copy would fail on the port the first still holds. manage.py does not
                    // qualify: Run app runs it with runserver, but this runs it bare, with no port.
                    val entry = root?.let(::entryPointFile)
                    val slotId =
                        if (entry != null && entry.name != "manage.py" && sameFile(file, entry)) ACTION_RUN_APP
                        else actionId
                    // These lookups can finish out of order, so an older tap could replace a newer tap's file.
                    // Checking and queueing under one lock keeps an older tap from queueing after a newer one.
                    synchronized(currentFileTaps) {
                        if (currentFileTaps.get() != tap) return@launch
                        runInTerminal(slotId, root) { RunTarget(runFileCommand(file, root), file) }
                    }
                }
            }
        }
    }

    override fun onActionCompleted(actionId: String, result: CommandResult) {
        val status = when (result) {
            is CommandResult.Success -> "completed (${result.durationMs}ms)"
            is CommandResult.Failure -> "failed (exit ${result.exitCode})"
            is CommandResult.Cancelled -> "stopped"
        }
        Log.i(TAG, "Action $actionId $status")
        // The project the run started in, so the recovery install runs there even if another project opened meanwhile.
        // Taken before the Terminal-mode return below, so a run action's entry never stays behind.
        val failedRoot = startedRoots.remove(actionId) ?: projectService?.getCurrentProject()?.rootDir
        // In the Terminal mode the build action only echoes a line; runInTerminal handles the real run.
        if (terminalService != null && isRunAction(actionId)) return
        // After that return: in the Terminal mode, a run action's echo passing says nothing about the program.
        if (result is CommandResult.Success) lastSuccessAt[actionLabel(actionId)] = System.nanoTime()
        when (result) {
            is CommandResult.Failure -> {
                // Only a run that failed because python is missing: "still installing" would hide a real
                // error such as no entry point or a failing script.
                if (installJob?.isActive == true &&
                    InstallDiagnostics.isMissingInterpreter(
                        result.exitCode, result.stderr, result.stdout, pythonMissing = pythonInstalling,
                    )
                ) {
                    notify(InstallDiagnostics.Messages.STILL_INSTALLING)
                    return
                }
                val testFailure =
                    if (actionId == ACTION_TEST) testCollectionImportFailure(result, failedRoot) else null
                if (isRunAction(actionId) &&
                    isMissingDependencyOutput(result.stderr + "\n" + result.stdout, failedRoot)
                ) {
                    installRequirements(failedRoot = failedRoot)
                } else if (testFailure?.ownModule == true) {
                    notify(TestRecovery.ownModuleMessage(testFailure.module))
                } else if (testFailure != null && testInstalls.putIfAbsent(testFailure.key, TestInstall.INSTALLING) == null) {
                    // Claimed before the install so a second tap can't start another. Released if the module still
                    // isn't installed afterwards, so a later tap retries (after the user edits requirements.txt).
                    installRequirements(actionLabel(actionId), failedRoot, testFailure.module) { installed ->
                        if (installed) testInstalls[testFailure.key] = TestInstall.DONE else testInstalls.remove(testFailure.key)
                    }
                } else if (testFailure != null && testInstalls[testFailure.key] == TestInstall.INSTALLING) {
                    notify("Still installing from requirements.txt. Tap ${actionLabel(actionId)} again when it finishes.")
                } else if (testFailure != null) {
                    notify(notFoundMessage(testFailure.module))
                } else {
                    notify("${actionLabel(actionId)} failed (exit ${result.exitCode})")
                }
            }
            is CommandResult.Cancelled ->
                if (isRunAction(actionId)) notify("${actionLabel(actionId)} stopped.")
            is CommandResult.Success -> Unit
        }
    }

    private fun actionLabel(actionId: String): String = ACTION_LABELS[actionId] ?: actionId

    private fun isRunAction(actionId: String): Boolean =
        actionId == ACTION_RUN_APP || actionId == ACTION_RUN_CURRENT_FILE

    private fun isMissingDependencyOutput(output: String, root: File?): Boolean =
        output.contains("ModuleNotFoundError") ||
            output.contains("No module named") ||
            isRequiredPackageImportError(output, root)

    /**
     * True for "cannot import name 'X' from 'pkg'" when pkg is listed in [root]'s requirements.txt: installing
     * may bring the version of pkg that has X. Any other such ImportError, for example from the student's own
     * module, is a code error that an install cannot fix.
     */
    private fun isRequiredPackageImportError(output: String, root: File?): Boolean {
        if (root == null) return false
        val modules = CANNOT_IMPORT_NAME.findAll(output)
            .map { normalizePackageName(it.groupValues[1].substringBefore('.')) }
            .toSet()
        if (modules.isEmpty()) return false
        val lines = runCatching { File(root, "requirements.txt").readLines() }.getOrNull() ?: return false
        return lines.any { line ->
            val requirement = line.substringBefore('#').trim()
            // Lines such as "-r other.txt" and "--find-links" are options, not packages.
            !requirement.startsWith("-") &&
                normalizePackageName(requirement.takeWhile { it.isLetterOrDigit() || it in "-_." }) in modules
        }
    }

    // pip treats case, "-" and "_" in a package name as the same.
    private fun normalizePackageName(name: String): String = name.lowercase().replace('-', '_')

    /** What Run app runs in the Terminal for its entry point [file]. */
    private fun entryPointCommand(file: File): String =
        if (file.name == "manage.py") "python manage.py runserver" else "python ${file.name}"

    /** The file Run app runs: the first of [ENTRY_POINTS] in [root]. */
    private fun entryPointFile(root: File): File? = ENTRY_POINTS.map { File(root, it) }.firstOrNull { it.isFile }

    private fun sameFile(a: File, b: File): Boolean = a.absoluteFile.normalize() == b.absoluteFile.normalize()

    /** Runs [file] by its path from [root] when it is inside it, so the echoed line stays short. */
    private fun runFileCommand(file: File, root: File?): String {
        val path = if (root != null && file.startsWith(root)) file.relativeTo(root).path else file.absolutePath
        // Python would read a path that starts with "-" as an option.
        return "python " + shellWord(if (path.startsWith("-")) "./$path" else path)
    }

    /** [s] as one shell word: unchanged when it is plainly safe, otherwise in single quotes. */
    private fun shellWord(s: String): String =
        if (s.isNotEmpty() && s.all { it.isLetterOrDigit() || it in "_./-" }) s
        else "'" + s.replace("'", "'\\''") + "'"

    /**
     * Stops [actionId]'s last run, then runs what [commandFor] returns in the Terminal; null runs nothing.
     *
     * Starting the command and storing its id both happen under [terminalLock], in a job that a later
     * tap never cancels. So the id is never lost, and the next tap can always stop this run and wait
     * for it to exit before starting its own. Taps that queue on the lock collapse into the newest one.
     */
    private fun runInTerminal(actionId: String, root: File?, commandFor: () -> RunTarget?) {
        val terminal = terminalService ?: return
        val slot = terminalSlots[actionId] ?: return
        val tap = slot.taps.incrementAndGet()
        scope.launch {
            terminalLock.withLock {
                // A newer tap of the same action is queued behind this one; let it run instead.
                if (slot.taps.get() != tap) return@launch
                val target = commandFor()
                // Even when there is nothing to run, the last run stops: a server must not outlive the tap.
                if (!stopPreviousRun(terminal, slot)) return@launch
                if (target == null) return@launch
                // The other slot may still run this file, from before the entry point changed, for example when
                // app.py was added after main.py ran as the entry point. A second copy could clash on a port.
                val file = target.file
                if (file != null) {
                    for (other in terminalSlots.values) {
                        val otherFile = other.file
                        if (other === slot || other.commandId == null || otherFile == null || !sameFile(otherFile, file)) continue
                        if (!stopPreviousRun(terminal, other)) return@launch
                    }
                }
                // Checked after the stops above, so a tap still ends a server while pip runs. An install for
                // another project doesn't hold this one back.
                val install = requirementsInstall.get()
                if (install?.job?.isActive == true && install.root == root) {
                    notify(stillInstallingMessage("Run"))
                    return@launch
                }
                val started = try {
                    // waitMillis = 0 returns as soon as a session takes the command, with its id.
                    // The root captured at the tap, so a project switch cannot run it in another project.
                    terminal.runInTerminal(target.command, root?.absolutePath, waitMillis = 0L)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Could not run in the Terminal", e)
                    notify("Could not open the Terminal.")
                    return@launch
                }
                if (started is TerminalCommandResult.Running) {
                    slot.root = root
                    slot.file = file
                    slot.commandId = started.commandId
                    slot.job = scope.launch { watchTerminalRun(terminal, slot, started.commandId, root) }
                } else {
                    onTerminalRunEnded(started, root)
                }
            }
        }
    }

    /**
     * Stops [slot]'s last run and waits for it to exit. Returns false when the caller must not start another
     * run: the last one could not be stopped, or it had failed on a missing module and the install began.
     * Call it holding [terminalLock].
     */
    private suspend fun stopPreviousRun(terminal: IdeTerminalService, slot: TerminalSlot): Boolean {
        // A new run replaces the last one, so a Flask server frees its port first.
        slot.job?.cancelAndJoin()
        val previous = slot.commandId
        if (previous != null) {
            val after = try {
                terminal.stopCommand(previous)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep its id and keep watching it, so the next tap tries again.
                Log.w(TAG, "Could not stop $previous", e)
                notify("Could not stop the last run. Press Ctrl+\\ in the Terminal.", long = true)
                slot.job = scope.launch { watchTerminalRun(terminal, slot, previous, slot.root) }
                return false
            }
            if (after is TerminalCommandResult.Running) {
                // It ignored Ctrl+C. Keep its id and keep watching it, so the next tap tries again.
                notify("Last run is still going. Press Ctrl+\\ in the Terminal.", long = true)
                slot.job = scope.launch { watchTerminalRun(terminal, slot, previous, slot.root) }
                return false
            }
            slot.commandId = null
            // It may have ended by itself between polls. If it failed on a missing module, install the
            // requirements instead of starting a run that would fail the same way: installRequirements
            // says so and asks for another tap when it is done. Starting the run too would race the
            // install and could start a second pip install when that run failed.
            if (after is TerminalCommandResult.Completed && onTerminalRunEnded(after, slot.root)) return false
        }
        return true
    }

    /**
     * Polls run [id] until it ends: often at first, when a missing module shows up, then less often, because
     * each read renders the Terminal transcript. Cancelling this stops only the polling, never the program.
     */
    private suspend fun watchTerminalRun(terminal: IdeTerminalService, slot: TerminalSlot, id: String, root: File?) {
        var polls = 0
        var failures = 0
        while (true) {
            delay(if (polls++ < TERMINAL_FAST_POLLS) TERMINAL_POLL_MS else TERMINAL_SLOW_POLL_MS)
            val state = try {
                terminal.readCommand(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not read $id", e)
                // Stop watching, but keep the id, so the next tap can still stop the run.
                if (++failures >= MAX_TERMINAL_READ_FAILURES) return
                continue
            }
            failures = 0
            if (state is TerminalCommandResult.Running) continue
            if (slot.commandId == id) slot.commandId = null
            onTerminalRunEnded(state, root)
            return
        }
    }

    /** Reacts to a run that has ended. Returns true when it started installing the requirements. */
    private fun onTerminalRunEnded(state: TerminalCommandResult?, root: File?): Boolean {
        when (state) {
            is TerminalCommandResult.Completed -> {
                Log.i(TAG, "Terminal run exited with ${state.exitCode}")
                // 0 is success, and Ctrl+C ends a run with 0 or 130, depending on the program. -1 means the
                // Terminal couldn't tell, for example because the session closed.
                if (state.exitCode !in setOf(0, 130, -1) && isMissingDependencyOutput(state.output, root)) {
                    installRequirements(failedRoot = root)
                    return true
                }
            }
            is TerminalCommandResult.NotStarted ->
                notify("Could not start the program in the Terminal: ${state.reason}", long = true)
            else -> Unit
        }
        return false
    }

    /** A requirements.txt install running for the project at [root]. */
    private class RequirementsInstall(val root: File, val job: Job)

    /**
     * The missing module and its once-per-module key when pytest stopped while collecting a test file because a module
     * is missing and the project has a requirements.txt, or null otherwise. A failing test that only mentions ImportError doesn't count.
     * The caller claims the key in [testInstalls] and releases it when the module still isn't installed after the
     * install (not started, failed, or not provided by requirements.txt), so each module gets at most one successful
     * install and a later tap retries only a module that is still missing. A tap during the install is told to wait.
     */
    private fun testCollectionImportFailure(result: CommandResult.Failure, root: File?): TestImportFailure? {
        // pytest exits 2 when collection errors stop the run, and 1 when tests ran and failed. A failing
        // test's captured output can print text that looks like a collection error, so the code decides.
        if (result.exitCode != PYTEST_INTERRUPTED) return null
        val error = TestRecovery.collectionImportError(result.stdout + "\n" + result.stderr) ?: return null
        if (root == null) return null
        val requirements = File(root, "requirements.txt").takeIf { it.isFile }
        // The student's own file (a renamed main.py) is not a pip package: installing can't provide it.
        if (TestRecovery.isOwnModule(root, error.module, error.testPath, requirements?.readText())) {
            return TestImportFailure(error.module, "${root.path}:${error.module}", ownModule = true)
        }
        if (requirements == null) return null
        return TestImportFailure(error.module, "${root.path}:${error.module}")
    }

    private class TestImportFailure(val module: String, val key: String, val ownModule: Boolean = false)

    private fun stillInstallingMessage(retryLabel: String): String =
        "Still installing dependencies. Tap $retryLabel again when it says \"Dependencies installed\"."

    // An import name can't tell the student's own file from a package, so name both causes.
    // Short, because Android shows only two lines of a toast.
    private fun notFoundMessage(module: String): String =
        "Can't find $module. Check the file name or requirements.txt."

    /**
     * Whether [module] is installed in [root]'s Python: true or false when the check settled it, null when it timed out
     * or failed some other way (so a slow or broken import is never reported as "not installed"). The check looks the
     * package up without importing it. A name that isn't a plain dotted identifier is never put in a command.
     */
    private suspend fun moduleInstalled(cmd: IdeCommandService, root: File, module: String): Boolean? {
        if (!TestRecovery.isPlainModuleName(module)) return false
        val script = TestRecovery.moduleCheckScript(root, module, ::singleQuote)
        return try {
            val result = cmd.executeCommand(shell(script), timeoutMs = PROBE_TIMEOUT_MS).await()
            TestRecovery.probeVerdict(
                succeeded = result is CommandResult.Success && result.exitCode == 0,
                exitCode = (result as? CommandResult.Failure)?.exitCode,
            )
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * Installs requirements.txt after a failure on a missing module; [retryLabel] names the button to tap again.
     * [missingModule], when known, is checked after a successful install: pip can succeed without installing it when
     * requirements.txt doesn't list it. [onFinished] runs exactly once, last, whatever the outcome, with true only when
     * the install succeeded and the module is now installed (false when not started, failed, cancelled, or not provided).
     */
    private fun installRequirements(
        retryLabel: String = "Run",
        failedRoot: File? = null,
        missingModule: String? = null,
        onFinished: (installed: Boolean) -> Unit = {},
    ) {
        val cmd = commandService ?: return onFinished(false)
        val root = failedRoot ?: projectService?.getCurrentProject()?.rootDir ?: return onFinished(false)
        if (!File(root, "requirements.txt").exists()) {
            onFinished(false)
            notify("$retryLabel failed: a package is missing and no requirements.txt.")
            return
        }
        if (requirementsInstall.get()?.job?.isActive == true) {
            onFinished(false)
            notify(stillInstallingMessage(retryLabel))
            return
        }
        val startedAt = System.nanoTime()
        // A LAZY job cancelled before start() never runs its body, so onFinished runs once either way.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var installed = false
            try {
                when (val result = pipInstallRequirements(cmd, root)) {
                    is CommandResult.Success ->
                        if (missingModule == null || moduleInstalled(cmd, root, missingModule) != false) {
                            installed = true
                            // A tap that passed while pip was unpacking needs no "tap again".
                            val passedMeanwhile = lastSuccessAt[retryLabel]?.let { it - startedAt > 0 } ?: false
                            if (!passedMeanwhile) notify("Dependencies installed. Tap $retryLabel again.")
                        } else {
                            notify(notListedMessage(missingModule, retryLabel))
                        }
                    is CommandResult.Failure -> {
                        Log.e(TAG, "Recovery install failed (exit ${result.exitCode}): ${result.error} ${result.stderr.take(2000)}")
                        notify(TestRecovery.installFailureMessage(result.exitCode, result.error, result.stderr, retryLabel))
                    }
                    is CommandResult.Cancelled, null -> Unit
                }
            } finally {
                onFinished(installed)
            }
        }
        val previous = requirementsInstall.get()
        if (previous?.job?.isActive == true || !requirementsInstall.compareAndSet(previous, RequirementsInstall(root, job))) {
            job.cancel()
            onFinished(false)
            return
        }
        notify("Missing dependencies — installing from requirements.txt…")
        job.start()
    }

    private fun syncRequirementsOnce() {
        val cmd = commandService ?: return
        val root = projectService?.getCurrentProject()?.rootDir ?: return
        val path = root.absolutePath
        // Another check or sync is running: the next toolbar refresh tries again.
        if (!syncInFlight.compareAndSet(false, true)) return
        if (requirementsSyncedRoot.getAndSet(path) == path) {
            syncInFlight.set(false)
            return
        }
        scope.launch {
            var retry = false
            try {
                installJob?.join()
                if (pythonSetupFailed) {
                    // Python may have been fixed since (by the student, or another start): look again, so
                    // setup finishes and the sync resumes without a reactivation.
                    if (pythonAvailable(cmd)) {
                        pythonSetupFailed = false
                        finishPythonSetup()
                    } else {
                        // The failure was already shown. Let the next toolbar refresh try again.
                        Log.i(TAG, "Skipping the requirements sync: Python is not set up")
                        retry = true
                        return@launch
                    }
                }
                runRequirementsSync(cmd, root)
            } finally {
                syncInFlight.set(false)
                if (retry) requirementsSyncedRoot.compareAndSet(path, null)
            }
        }
    }

    private suspend fun runRequirementsSync(cmd: IdeCommandService, root: File) {
        if (!File(root, "requirements.txt").exists()) return
        // Pass the root: the install can wait on pipLock, and the current project may change meanwhile.
        val result = pipInstallRequirements(cmd, root) ?: return
        when (result) {
            is CommandResult.Success ->
                if (result.stdout.contains("Successfully installed")) notify("Project dependencies installed.")
            is CommandResult.Failure -> {
                Log.e(TAG, "pip install -r requirements.txt failed: ${result.stderr.take(2000)}")
                notify(
                    "Install failed. Check internet, tap ${actionLabel(ACTION_SYNC_DEPS)}.",
                )
            }
            is CommandResult.Cancelled -> Log.i(TAG, "pip install -r requirements.txt cancelled")
        }
    }

    private suspend fun pipInstallRequirements(cmd: IdeCommandService, root: File? = null): CommandResult? = try {
        pipLock.withLock {
            cmd.executeCommand(
                shell(requirementsInstallScript(root)),
                timeoutMs = 300_000L,
            ).await()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Log.e(TAG, "Could not start pip", t)
        notify("Could not start dependency install.")
        null
    }

    private fun isPythonProjectOpen(): Boolean =
        PythonDomain.isPythonProject(projectService?.getCurrentProject()?.rootDir)

    private fun shell(script: String): CommandSpec.ShellCommand {
        val environment = mutableMapOf("PYTHONUNBUFFERED" to "1")
        pyHooksDir()?.absolutePath?.let { environment["PYTHONPATH"] = it }
        return CommandSpec.ShellCommand(
            executable = "sh",
            arguments = listOf("-c", script),
            environment = environment,
        )
    }

    private fun pyHooksDir(): File? =
        pluginContext?.resources?.getPluginDirectory()?.let { File(it, "pyhooks") }

    private fun installPyHooks() {
        val dir = pyHooksDir() ?: return
        runCatching {
            dir.mkdirs()
            File(dir, "sitecustomize.py").writeText(SITE_CUSTOMIZE)
        }.onFailure { Log.e(TAG, "Failed to install Python process hooks", it) }
    }

    // endregion

    // region Templates

    private fun registerTemplates() {
        val service = templateService ?: return
        val ctx = pluginContext ?: return

        runCatching {
            val flask = service.createTemplateBuilder("Python Flask App")
                .description("A Flask web app with routes, templates, static files, and error handling")
                .showPackageNameOption()
                .thumbnailFromAssets("templates/flask/thumb.png", ctx)
                .addTextParameter("Port", "PORT", "5000")
                .addTemplateFromAssets("app.py", "templates/flask/app.py.peb", ctx)
                .addStaticFromAssets("test_app.py", "templates/flask/test_app.py", ctx)
                .addTemplateFromAssets("config.py", "templates/flask/config.py.peb", ctx)
                .addTemplateFromAssets("templates/base.html", "templates/flask/base.html.peb", ctx)
                .addTemplateFromAssets("templates/index.html", "templates/flask/index.html.peb", ctx)
                .addTemplateFromAssets("templates/about.html", "templates/flask/about.html.peb", ctx)
                .addTemplateFromAssets("templates/404.html", "templates/flask/404.html.peb", ctx)
                .addTemplateFromAssets("README.md", "templates/flask/README.md.peb", ctx)
                .addStaticFromAssets("static/css/style.css", "templates/flask/static/css/style.css", ctx)
                .addStaticFromAssets("requirements.txt", "templates/flask/requirements.txt", ctx)
                .addStaticFromAssets(".gitignore", "templates/flask/gitignore", ctx)
                .build(ctx.resources.getPluginDirectory())
            service.registerTemplate(flask)

            val starter = service.createTemplateBuilder("Python Starter")
                .description("A minimal Python project with a main entry point")
                .showPackageNameOption()
                .thumbnailFromAssets("templates/starter/thumb.png", ctx)
                .addTemplateFromAssets("main.py", "templates/starter/main.py.peb", ctx)
                .addStaticFromAssets("test_main.py", "templates/starter/test_main.py", ctx)
                .addTemplateFromAssets("README.md", "templates/starter/README.md.peb", ctx)
                .addStaticFromAssets("requirements.txt", "templates/starter/requirements.txt", ctx)
                .addStaticFromAssets(".gitignore", "templates/starter/gitignore", ctx)
                .build(ctx.resources.getPluginDirectory())
            service.registerTemplate(starter)

            Log.i(TAG, "Registered Python templates: Flask + Starter")
        }.onFailure {
            Log.e(TAG, "Failed to register Python templates", it)
        }
    }

    // endregion

    override fun getTooltipCategory(): String = PythonToolsDocumentation.CATEGORY

    override fun getTooltipEntries(): List<PluginTooltipEntry> = PythonToolsDocumentation.entries()

    override fun getTier3DocsAssetPath(): String = PythonToolsDocumentation.DOCS_ASSET_PATH

    private fun scheduleTooltipBinding() {
        if (tooltipService == null) return
        val activity = uiService?.takeIf { it.isUIAvailable() }?.getCurrentActivity() ?: return
        if (!tooltipBindingScheduled.compareAndSet(false, true)) return
        activity.runOnUiThread {
            val decor = activity.window?.decorView
            if (decor == null) {
                tooltipBindingScheduled.set(false)
                return@runOnUiThread
            }
            decor.post {
                tooltipBindingScheduled.set(false)
                bindActionTooltips(decor)
            }
        }
    }

    private fun bindActionTooltips(decor: View) {
        val tooltips = tooltipService ?: return
        val container = toolbarContainer?.get()
        if (container != null && container.isAttachedToWindow && bindTooltipsIn(container, tooltips)) return
        (decor as? ViewGroup)?.let { bindTooltipsIn(it, tooltips) }
    }

    private fun bindTooltipsIn(group: ViewGroup, tooltips: IdeTooltipService): Boolean {
        var bound = false
        for (index in 0 until group.childCount) {
            when (val child = group.getChildAt(index)) {
                is ImageButton -> if (bindTooltip(child, tooltips)) bound = true
                is ViewGroup -> if (bindTooltipsIn(child, tooltips)) bound = true
            }
        }
        return bound
    }

    private fun bindTooltip(button: ImageButton, tooltips: IdeTooltipService): Boolean {
        val actionId = TOOLTIP_TARGETS[button.contentDescription?.toString()] ?: return false
        val tag = PythonToolsDocumentation.tagFor(actionId)
        button.setOnLongClickListener { view ->
            tooltips.showTooltip(view, PythonToolsDocumentation.CATEGORY, tag)
            true
        }
        (button.parent as? ViewGroup)?.let { toolbarContainer = WeakReference(it) }
        return true
    }

    // region Python interpreter bootstrap

    private suspend fun ensurePython(): Boolean {
        val cmd = commandService ?: run {
            Log.e(TAG, "IdeCommandService unavailable; cannot manage Python")
            return false
        }

        val pythonAndPip = check(cmd, PYTHON_AND_PIP_CHECK)
        if (pythonAndPip == Check.WORKS) {
            Log.i(TAG, "Python is already installed")
            return true
        }
        // The full install can upgrade Python, which drops the student's packages, so it needs proof that
        // Python doesn't work. A slow or failed check is not proof.
        val python = if (pythonAndPip == Check.UNKNOWN) Check.UNKNOWN else check(cmd, InstallScripts.PYTHON_CHECK)
        if (python == Check.UNKNOWN) {
            notify(InstallDiagnostics.Messages.PYTHON_CHECK_FAILED)
            return false
        }

        // python works but pip does not: install only pip, so apt does not touch a working Python.
        val pipOnly = python == Check.WORKS
        pythonInstalling = !pipOnly
        val label = if (pipOnly) "pip" else "Python"
        // No early refusal here: the package lists may be stale. PIP_INSTALL_SCRIPT updates first, then
        // simulates and refuses with exit 3 if Python would change, which maps to PIP_WOULD_UPGRADE_PYTHON.
        notify(if (pipOnly) InstallDiagnostics.Messages.PIP_MISSING else InstallDiagnostics.Messages.DOWNLOADING)
        // The script itself waits for another apt or dpkg, up to 5 minutes; say so, or it looks hung.
        if (probe(cmd, InstallScripts.APT_BUSY_CHECK)) notify(InstallDiagnostics.Messages.WAITING_FOR_APT)
        try {
            // "Installed Python." waits for the check, so a failed check is not announced as a success.
            val installed = runInstall(
                cmd, label, if (pipOnly) InstallScripts.PIP_INSTALL_SCRIPT else InstallScripts.PYTHON_INSTALL_SCRIPT, PYTHON_INSTALL_TIMEOUT_MS,
                ::pythonInstallFailureMessage,
                announceSuccess = false,
            )
            if (!installed) return false
            if (!pythonAvailable(cmd)) {
                notify(
                    when (check(cmd, InstallScripts.PYTHON_CHECK)) {
                        Check.WORKS -> InstallDiagnostics.Messages.PIP_NOT_WORKING
                        Check.FAILS -> InstallDiagnostics.Messages.PYTHON_NOT_WORKING
                        Check.UNKNOWN -> InstallDiagnostics.Messages.PYTHON_CHECK_FAILED
                    },
                )
                return false
            }
            notify(InstallDiagnostics.Messages.installed(label))
            return true
        } finally {
            pythonInstalling = false
        }
    }

    /**
     * Lets Ctrl+C stop a program waiting in input(). On Android, Python only wakes from input() on Ctrl+C when the
     * readline module is loaded, and a script doesn't load it. This puts a .pth file in Python's site-packages that
     * loads readline whenever a program's input and output are a terminal, so Ctrl+C, and tapping Run again, can stop
     * it. Programs with piped input, such as the language server and Run tests, don't load it.
     */
    private suspend fun ensureInterruptibleInput() {
        val cmd = commandService ?: return
        val source = File(pluginDir(), READLINE_HOOK)
        val copied = runCatching { source.writeText(READLINE_HOOK_LINE + "\n") }
            .onFailure { Log.w(TAG, "Could not write $READLINE_HOOK", it) }
            .isSuccess &&
            probe(
                cmd,
                "d=\$(python -c 'import site; print(site.getsitepackages()[0])') && " +
                    "{ cmp -s ${quote(source.absolutePath)} \"\$d/$READLINE_HOOK\" || " +
                    "cp ${quote(source.absolutePath)} \"\$d/$READLINE_HOOK\"; }",
            )
        if (copied) Log.i(TAG, "$READLINE_HOOK is in place") else Log.w(TAG, "Could not install $READLINE_HOOK")
    }

    /** What follows once Python works: at activation, or when a later check finds that it was repaired. */
    private suspend fun finishPythonSetup() {
        ensureInterruptibleInput()
        ensureBundledPackages()
    }

    // All under pipLock: activation and a repaired Python can both get here, and the second then finds the
    // packages already installed.
    private suspend fun ensureBundledPackages() = pipLock.withLock {
        val cmd = commandService ?: return
        if (!extractWheelhouse()) {
            notify(InstallDiagnostics.Messages.BUNDLED_UNPACK_FAILED)
            return
        }
        if (probe(cmd, "command -v $LANGUAGE_SERVER_COMMAND >/dev/null && python -c 'import flask, gunicorn'")) {
            Log.i(TAG, "Bundled Python packages are already installed")
            return
        }

        notify(InstallDiagnostics.Messages.BUNDLED_INSTALLING)
        val wheelhouse = quote(wheelhouseDir().absolutePath)
        runInstall(
            cmd,
            "Python packages",
            "python -m pip install --disable-pip-version-check --no-index --find-links $wheelhouse " +
                "\"$LANGUAGE_SERVER_PACKAGE\" $BUNDLED_PACKAGES",
            INSTALL_TIMEOUT_MS,
        )
        Unit
    }

    private suspend fun runInstall(
        cmd: IdeCommandService,
        label: String,
        script: String,
        timeoutMs: Long,
        failureMessage: ((String, CommandResult.Failure) -> String)? = null,
        announceSuccess: Boolean = true,
    ): Boolean {
        val execution = try {
            cmd.executeCommand(shell(script), timeoutMs = timeoutMs)
        } catch (t: Throwable) {
            Log.e(TAG, "Could not start the $label install", t)
            notify(InstallDiagnostics.Messages.couldNotStart(label))
            return false
        }
        val result = try {
            execution.await()
        } catch (e: CancellationException) {
            execution.cancel()
            throw e
        } catch (t: Throwable) {
            // The command did start; it is the wait for its result that failed.
            Log.e(TAG, "The $label install did not finish", t)
            notify(InstallDiagnostics.Messages.didNotFinish(label))
            return false
        }
        return when (result) {
            is CommandResult.Success -> {
                if (announceSuccess) notify(InstallDiagnostics.Messages.installed(label))
                true
            }
            is CommandResult.Failure -> {
                val detail = result.error ?: result.stderr.takeIf { it.isNotBlank() } ?: "exit ${result.exitCode}"
                Log.e(TAG, "$label install failed: $detail")
                Log.e(TAG, "$label install stderr: ${result.stderr.takeLast(4000)}")
                notify(
                    failureMessage?.invoke(label, result)
                        ?: InstallDiagnostics.Messages.installFailed(
                            label,
                            InstallDiagnostics.errorLine(result.error, result.stderr, result.stdout) ?: detail,
                        ),
                )
                false
            }
            is CommandResult.Cancelled -> {
                Log.i(TAG, "$label install cancelled")
                false
            }
        }
    }

    private fun pythonInstallFailureMessage(label: String, result: CommandResult.Failure): String =
        InstallDiagnostics.pythonInstallFailureMessage(label, result.error, result.stderr, result.stdout, result.exitCode)

    private suspend fun probe(cmd: IdeCommandService, script: String): Boolean = try {
        val result = cmd.executeCommand(shell(script), timeoutMs = PROBE_TIMEOUT_MS).await()
        result is CommandResult.Success && result.exitCode == 0
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        false
    }

    private fun extractWheelhouse(): Boolean {
        val assets = pluginContext?.androidContext?.assets ?: return false
        val target = wheelhouseDir()
        return runCatching {
            target.mkdirs()
            ZipInputStream(assets.open(WHEELHOUSE_ASSET)).use { zip ->
                generateSequence { zip.nextEntry }.forEach { entry ->
                    val out = File(target, entry.name)
                    if (!out.canonicalPath.startsWith(target.canonicalPath + File.separator)) {
                        throw SecurityException("Wheelhouse entry escapes its directory: ${entry.name}")
                    }
                    if (!out.exists()) {
                        val partial = File(target, "${entry.name}.partial")
                        partial.outputStream().use { zip.copyTo(it) }
                        if (!partial.renameTo(out)) throw IOException("Could not move ${partial.name} into place")
                    }
                }
            }
            true
        }.getOrElse {
            Log.e(TAG, "Failed to extract the bundled wheelhouse", it)
            false
        }
    }

    private fun pluginDir(): File = pluginContext!!.resources.getPluginDirectory()

    private fun wheelhouseDir(): File = File(pluginDir(), "wheelhouse")

    private fun quote(path: String): String = "\"" + path + "\""

    /** Quotes [s] for sh so that $, ` and " in a project name are taken literally. */
    private fun singleQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun requirementsInstallScript(root: File? = null): String =
        (root?.let { "cd ${singleQuote(it.absolutePath)} && " } ?: "") + "python -m pip install --disable-pip-version-check --find-links ${quote(wheelhouseDir().absolutePath)} -r requirements.txt"

    // pip is checked too: an install stopped after python was set up but before python-pip leaves
    // python working without pip, and only the install path repairs that.
    private suspend fun pythonAvailable(cmd: IdeCommandService): Boolean = check(cmd, PYTHON_AND_PIP_CHECK) == Check.WORKS

    /** Runs a check [script]. Without an answer it tries once more, with longer for a slow first start of Python. */
    private suspend fun check(cmd: IdeCommandService, script: String): Check {
        val first = checkOnce(cmd, script, PROBE_TIMEOUT_MS)
        if (first != Check.UNKNOWN) return first
        delay(CHECK_RETRY_DELAY_MS)
        return checkOnce(cmd, script, CHECK_RETRY_TIMEOUT_MS)
    }

    private suspend fun checkOnce(cmd: IdeCommandService, script: String, timeoutMs: Long): Check = try {
        when (val result = cmd.executeCommand(shell(script), timeoutMs = timeoutMs).await()) {
            is CommandResult.Success -> Check.WORKS
            is CommandResult.Failure -> InstallDiagnostics.checkResult(result.exitCode, result.error)
            is CommandResult.Cancelled -> Check.UNKNOWN
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Log.w(TAG, "Could not run a Python check", t)
        Check.UNKNOWN
    }

    private fun notify(message: String, long: Boolean = false) {
        Log.i(TAG, message)
        // The same advice on every start would only nag: once per IDE launch.
        val activity = uiService?.takeIf { it.isUIAvailable() }?.getCurrentActivity()
        if (!InstallDiagnostics.mayShow(message, activity != null, pipChangeNotified)) return
        activity ?: return
        activity.runOnUiThread {
            Toast.makeText(activity, InstallDiagnostics.TOAST_PREFIX + message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
        }
    }

    // endregion

    companion object {
        private val ENTRY_POINTS = listOf("app.py", "main.py", "manage.py", "__main__.py", "wsgi.py")
        // Python 3's message for a name missing from an importable module; group 1 is the module.
        private val CANNOT_IMPORT_NAME = Regex("""cannot import name '[^']+' from '([^']+)'""")
        private const val PYTEST_INTERRUPTED = 2
        private const val TAG = "PythonToolsPlugin"

        // Static, so it lasts for the IDE launch even if the plugin is activated again.
        private val pipChangeNotified = AtomicBoolean(false)
        private const val RUN_APP_SCRIPT =
            "if [ -f app.py ]; then exec python app.py; " +
                "elif [ -f main.py ]; then exec python main.py; " +
                "elif [ -f manage.py ]; then exec python manage.py runserver; " +
                "elif [ -f __main__.py ]; then exec python __main__.py; " +
                "elif [ -f wsgi.py ]; then exec python wsgi.py; " +
                "else echo 'No Python entry point found " +
                "(looked for app.py, main.py, manage.py, __main__.py, wsgi.py)'; exit 1; fi"
        private const val TERMINAL_HANDOFF =
            "echo 'Running in the Terminal. Type your answers there. Press Ctrl+C to stop.'"
        private const val TERMINAL_POLL_MS = 2_000L
        private const val TERMINAL_FAST_POLLS = 30 // The first minute of a run.
        private const val TERMINAL_SLOW_POLL_MS = 10_000L
        private const val MAX_TERMINAL_READ_FAILURES = 5
        private const val LANGUAGE_ID = "python"
        private const val LANGUAGE_SERVER_COMMAND = "pylsp"
        private const val LANGUAGE_SERVER_PACKAGE = "python-lsp-server[pyflakes,yapf]"
        private const val PROBE_TIMEOUT_MS = 20_000L
        private const val CHECK_RETRY_TIMEOUT_MS = 60_000L
        private const val CHECK_RETRY_DELAY_MS = 3_000L
        private const val PYTHON_AND_PIP_CHECK = "${InstallScripts.PYTHON_CHECK} && ${InstallScripts.PIP_CHECK}"
        private const val READLINE_HOOK = "python_tools_readline.pth"

        // A .pth line that starts with "import" runs at every Python start. Any error is swallowed, so a Python without
        // readline starts as before.
        private const val READLINE_HOOK_LINE =
            """import os; exec("try:\n if os.isatty(0) and os.isatty(1): import readline\nexcept Exception: pass")"""
        private const val INSTALL_TIMEOUT_MS = 20 * 60_000L
        private const val PYTHON_INSTALL_TIMEOUT_MS = 60 * 60_000L
        private const val WHEELHOUSE_ASSET = "python/wheelhouse.zip"
        private const val BUNDLED_PACKAGES = "flask gunicorn"
        private const val QUICK_BUILD_ACTION_ID = "ide.editor.build.quickBuild"

        internal const val PLUGIN_ID = "com.appdevforall.python.plugin"
        internal const val ACTION_RUN_APP = "python.run.app"
        internal const val ACTION_RUN_CURRENT_FILE = "python.run.currentFile"
        internal const val ACTION_SYNC_DEPS = "python.sync.deps"
        internal const val ACTION_TEST = "python.test"

        internal val ACTION_LABELS: Map<String, String> = mapOf(
            ACTION_RUN_APP to "Run app",
            ACTION_RUN_CURRENT_FILE to "Run current file",
            ACTION_SYNC_DEPS to "Install requirements",
            ACTION_TEST to "Run tests",
        )

        private val TOOLTIP_TARGETS: Map<String, String> =
            ACTION_LABELS.entries.flatMap { (id, label) -> listOf(label to id, "Cancel " + label to id) }.toMap()

        private const val FLASK_CGT = "PythonFlaskApp.cgt"
        private const val STARTER_CGT = "PythonStarter.cgt"

        private val SITE_CUSTOMIZE = """
            import ctypes
            import signal

            _libc = None
            for _name in ("libc.so", "libc.so.6", None):
                try:
                    _libc = ctypes.CDLL(_name, use_errno=True)
                    break
                except OSError:
                    _libc = None
            if _libc is not None:
                try:
                    _libc.prctl(1, signal.SIGKILL)
                except Exception:
                    pass
        """.trimIndent()
    }
}
