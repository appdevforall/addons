package com.appdevforall.python.plugin

import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.Toast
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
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
    private var toolbarContainer: WeakReference<ViewGroup>? = null
    private val tooltipBindingScheduled = AtomicBoolean(false)
    private val requirementsSyncedRoot = AtomicReference<String?>(null)

    // One sync or Python check at a time: each check spawns two processes of up to 20 s, and the toolbar
    // refreshes often.
    private val syncInFlight = AtomicBoolean(false)

    override fun initialize(context: PluginContext): Boolean {
        pluginContext = context
        templateService = context.services.get(IdeTemplateService::class.java)
        projectService = context.services.get(IdeProjectService::class.java)
        editorService = context.services.get(IdeEditorService::class.java)
        commandService = context.services.get(IdeCommandService::class.java)
        uiService = context.services.get(IdeUIService::class.java)
        tooltipService = context.services.get(IdeTooltipService::class.java)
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
                ensureBundledPackages()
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
                command = shell(
                    "if [ -f app.py ]; then exec python app.py; " +
                        "elif [ -f main.py ]; then exec python main.py; " +
                        "elif [ -f manage.py ]; then exec python manage.py runserver; " +
                        "elif [ -f __main__.py ]; then exec python __main__.py; " +
                        "elif [ -f wsgi.py ]; then exec python wsgi.py; " +
                        "else echo 'No Python entry point found " +
                        "(looked for app.py, main.py, manage.py, __main__.py, wsgi.py)'; exit 1; fi"
                ),
                timeoutMs = 1_800_000,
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
                    command = shell("exec python \"${current.absolutePath}\""),
                    timeoutMs = 1_800_000,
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
                command = shell("pip show pytest > /dev/null 2>&1 || pip install pytest -q; python -m pytest -q"),
                timeoutMs = 600_000,
            ),
        )
        return actions
    }

    override fun onActionStarted(actionId: String) {
        Log.i(TAG, "Action started: $actionId")
    }

    override fun onActionCompleted(actionId: String, result: CommandResult) {
        val status = when (result) {
            is CommandResult.Success -> "completed (${result.durationMs}ms)"
            is CommandResult.Failure -> "failed (exit ${result.exitCode})"
            is CommandResult.Cancelled -> "stopped"
        }
        Log.i(TAG, "Action $actionId $status")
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
                if (isRunAction(actionId) && isMissingDependencyFailure(result)) {
                    installRequirements()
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

    private fun isMissingDependencyFailure(result: CommandResult.Failure): Boolean {
        val output = result.stderr + "\n" + result.stdout
        return output.contains("ModuleNotFoundError") ||
            output.contains("No module named") ||
            output.contains("ImportError")
    }

    private fun installRequirements() {
        val cmd = commandService ?: return
        val root = projectService?.getCurrentProject()?.rootDir ?: return
        if (!File(root, "requirements.txt").exists()) {
            notify("Run failed: a dependency is missing and no requirements.txt was found.")
            return
        }
        notify("Missing dependencies — installing from requirements.txt…")
        scope.launch {
            val result = pipInstallRequirements(cmd) ?: return@launch
            when (result) {
                is CommandResult.Success -> notify("Dependencies installed. Tap Run again.")
                is CommandResult.Failure -> notify("Dependency install failed (exit ${result.exitCode}).")
                is CommandResult.Cancelled -> Unit
            }
        }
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
                    // the sync resumes without a reactivation.
                    if (pythonAvailable(cmd)) {
                        pythonSetupFailed = false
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
        val result = pipInstallRequirements(cmd) ?: return
        when (result) {
            is CommandResult.Success ->
                if (result.stdout.contains("Successfully installed")) notify("Project dependencies installed.")
            is CommandResult.Failure -> {
                Log.e(TAG, "pip install -r requirements.txt failed: ${result.stderr.take(2000)}")
                notify(
                    "Could not install project dependencies (exit ${result.exitCode}). It needs a network " +
                        "connection; tap ${actionLabel(ACTION_SYNC_DEPS)} to try again.",
                )
            }
            is CommandResult.Cancelled -> Log.i(TAG, "pip install -r requirements.txt cancelled")
        }
    }

    private suspend fun pipInstallRequirements(cmd: IdeCommandService): CommandResult? = try {
        cmd.executeCommand(
            shell(requirementsInstallScript()),
            timeoutMs = 300_000L,
        ).await()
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

        if (pythonAvailable(cmd)) {
            Log.i(TAG, "Python is already installed")
            return true
        }

        // python works but pip does not: install only pip, so apt does not touch a working Python.
        val pipOnly = probe(cmd, "python --version")
        pythonInstalling = !pipOnly
        val label = if (pipOnly) "pip" else "Python"
        if (pipOnly && probe(cmd, PIP_PLAN_CHECK)) {
            // Fixing pip would move Python to a new version and drop the student's packages: do not
            // announce an install that will be refused. The student or a teacher has to act.
            notify(InstallDiagnostics.Messages.PIP_WOULD_UPGRADE_PYTHON)
            return false
        }
        notify(if (pipOnly) InstallDiagnostics.Messages.PIP_MISSING else InstallDiagnostics.Messages.DOWNLOADING)
        // The script itself waits for another apt or dpkg, up to 5 minutes; say so, or it looks hung.
        if (probe(cmd, APT_BUSY_CHECK)) notify(InstallDiagnostics.Messages.WAITING_FOR_APT)
        try {
            // "Installed Python." waits for the check, so a failed check is not announced as a success.
            val installed = runInstall(
                cmd, label, if (pipOnly) PIP_INSTALL_SCRIPT else PYTHON_INSTALL_SCRIPT, PYTHON_INSTALL_TIMEOUT_MS,
                ::pythonInstallFailureMessage,
                announceSuccess = false,
            )
            if (!installed) return false
            if (!pythonAvailable(cmd)) {
                notify(InstallDiagnostics.Messages.PIP_NOT_WORKING)
                return false
            }
            notify(InstallDiagnostics.Messages.installed(label))
            return true
        } finally {
            pythonInstalling = false
        }
    }

    private suspend fun ensureBundledPackages() {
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

    private fun requirementsInstallScript(): String =
        "python -m pip install --disable-pip-version-check --find-links ${quote(wheelhouseDir().absolutePath)} -r requirements.txt"

    // pip is checked too: an install stopped after python was set up but before python-pip leaves
    // python working without pip, and only the install path repairs that.
    private suspend fun pythonAvailable(cmd: IdeCommandService): Boolean = try {
        val result = cmd.executeCommand(shell("python --version && python -m pip --version"), timeoutMs = 20_000L).await()
        result is CommandResult.Success && result.exitCode == 0
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        false
    }

    private fun notify(message: String) {
        Log.i(TAG, message)
        // The same advice on every start would only nag: once per IDE launch.
        if (message == InstallDiagnostics.Messages.PIP_WOULD_UPGRADE_PYTHON && !pipChangeNotified.compareAndSet(false, true)) return
        val activity = uiService?.takeIf { it.isUIAvailable() }?.getCurrentActivity() ?: return
        activity.runOnUiThread {
            Toast.makeText(activity, InstallDiagnostics.TOAST_PREFIX + message, Toast.LENGTH_SHORT).show()
        }
    }

    // endregion

    companion object {
        private const val TAG = "PythonToolsPlugin"

        // Static, so it lasts for the IDE launch even if the plugin is activated again.
        private val pipChangeNotified = AtomicBoolean(false)
        private const val LANGUAGE_ID = "python"
        private const val LANGUAGE_SERVER_COMMAND = "pylsp"
        private const val LANGUAGE_SERVER_PACKAGE = "python-lsp-server[pyflakes,yapf]"
        private const val PROBE_TIMEOUT_MS = 20_000L
        private const val INSTALL_TIMEOUT_MS = 20 * 60_000L
        private const val PYTHON_INSTALL_TIMEOUT_MS = 60 * 60_000L
        // Succeeds while an apt or dpkg process runs. Found by name in /proc since pgrep may be missing.
        private const val APT_BUSY_CHECK = "cat /proc/[0-9]*/comm 2>/dev/null | grep -qxE 'apt|apt-get|dpkg'"
        private const val APT_OPTS =
            "-q -y -o DPkg::Lock::Timeout=120 -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold"

        // POSIX sh. The two repair steps never stop the chain; -f install has --no-remove so that mending
        // broken dependencies never removes the student's other packages (it stops instead, and the
        // install step reports); update and install decide the outcome.
        // A stopped install kills only its shell, so first wait (up to 60 x 5 s) for any apt or dpkg
        // it left running, found by name in /proc since pgrep may be missing; then the lock retries report.
        // dpkg has no lock timeout, so a held lock is retried (12 x 10 s) and then fails as a lock error.
        // stdin is the IDE's pipe, which never closes, so a config-file prompt would wait forever: read
        // from /dev/null, and have dpkg keep the existing config files, as APT_OPTS does for apt-get.
        // The dpkg repair output goes to stderr, so a failure there reaches the failure text with apt's own.
        private const val INSTALL_SCRIPT_PREAMBLE =
            "export DEBIAN_FRONTEND=noninteractive\n" +
                "exec </dev/null 1>&2\n" +
                "w=0\n" +
                "while $APT_BUSY_CHECK; do\n" +
                "  w=\$((w+1))\n" +
                "  if [ \"\$w\" -gt 60 ]; then break; fi\n" +
                "  sleep 5\n" +
                "done\n" +
                "echo '${InstallDiagnostics.STEP_REPAIR}'\n" +
                "n=0\n" +
                "while :; do\n" +
                "  out=\$(dpkg --force-confdef --force-confold --configure -a 2>&1) && break\n" +
                "  case \"\$out\" in\n" +
                "    *\"locked by another process\"*|*\"Could not get lock\"*)\n" +
                "      n=\$((n+1))\n" +
                "      if [ \"\$n\" -ge 12 ]; then printf '%s\\n' \"\$out\" >&2; exit 1; fi\n" +
                "      sleep 10;;\n" +
                "    *) break;;\n" +
                "  esac\n" +
                "done\n" +
                "printf '%s\\n' \"\$out\" >&2\n" +
                "apt-get $APT_OPTS --no-remove -f install || true\n"

        // stdout goes to stderr (exec 1>&2 above) and each step prints a marker as it starts, so the
        // failure text can tell the repair, update and install steps apart (see InstallDiagnostics).
        private fun marker(step: String) = "echo '$step'\n"

        // update has no Error-Mode=any: that failed the whole install when one source, such as a mirror
        // that is down or a repo the student added, gave a warning. A real outage still fails the install
        // step, and the message then comes from apt's own error line.
        private val PYTHON_INSTALL_SCRIPT = INSTALL_SCRIPT_PREAMBLE + marker(InstallDiagnostics.STEP_UPDATE) +
            "apt-get $APT_OPTS update\n" +
            marker(InstallDiagnostics.STEP_INSTALL) +
            "apt-get $APT_OPTS install python python-pip && " +
            "{ apt-get clean || true; }\n"

        // pip only. A working Python must not change: a new minor version drops the student's
        // site-packages, and --no-upgrade stops only the named package, not a dependency. So the install
        // is simulated first (-s), and is not run if the plan installs, upgrades or removes python,
        // python3* or libpython*; it then exits 3 with PYTHON_CHANGE_MARKER on stderr. When dpkg already
        // lists python-pip as installed, a plain install does nothing for damaged files, so it is reinstalled.
        private const val PIP_FLAGS = "--no-install-recommends"
        private const val PIP_PLAN = "apt-get -s $PIP_FLAGS \$pipflag install python-pip 2>&1"
        private const val PIP_FLAG_SETUP =
            "pipflag=\n" +
                "if dpkg -s python-pip 2>/dev/null | grep -q '^Status: install ok installed'; then pipflag=--reinstall; fi\n"
        private val PIP_INSTALL_SCRIPT = INSTALL_SCRIPT_PREAMBLE + PIP_FLAG_SETUP +
            marker(InstallDiagnostics.STEP_UPDATE) +
            "apt-get $APT_OPTS update\n" +
            marker(InstallDiagnostics.STEP_INSTALL) +
            "plan=\$($PIP_PLAN) || { printf '%s\\n' \"\$plan\" >&2; exit 1; }\n" +
            "if printf '%s\\n' \"\$plan\" | grep -qE '${InstallDiagnostics.PYTHON_PLAN_PATTERN}'; then\n" +
            "  echo '${InstallDiagnostics.PYTHON_CHANGE_MARKER}'; exit 3\n" +
            "fi\n" +
            "apt-get $APT_OPTS $PIP_FLAGS --no-upgrade \$pipflag install python-pip || exit 1\n" +
            "apt-get clean || true\n"

        // The same simulation without update, to ask before announcing an install that would be refused.
        private val PIP_PLAN_CHECK = PIP_FLAG_SETUP + "plan=\$($PIP_PLAN); " +
            "printf '%s\\n' \"\$plan\" | grep -qE '${InstallDiagnostics.PYTHON_PLAN_PATTERN}'"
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
