package org.appdevforall.shellhooks

import org.appdevforall.codeonthego.plugins.IPlugin
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.extensions.DocumentationExtension
import org.appdevforall.codeonthego.plugins.extensions.FileOpenExtension
import org.appdevforall.codeonthego.plugins.extensions.FileTabMenuItem
import org.appdevforall.codeonthego.plugins.extensions.PluginSettingsEntry
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipEntry
import org.appdevforall.codeonthego.plugins.extensions.SettingsExtension
import org.appdevforall.codeonthego.plugins.extensions.TabItem
import org.appdevforall.codeonthego.plugins.extensions.UIExtension
import org.appdevforall.codeonthego.plugins.services.BuildStatusListener
import org.appdevforall.codeonthego.plugins.services.FileChangeListener
import org.appdevforall.codeonthego.plugins.services.IdeBuildService
import org.appdevforall.codeonthego.plugins.services.IdeCommandService
import org.appdevforall.codeonthego.plugins.services.IdeEditorService
import org.appdevforall.codeonthego.plugins.services.IdeProjectService
import org.appdevforall.codeonthego.plugins.services.IdeTerminalService
import org.appdevforall.codeonthego.plugins.services.TerminalCommandResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.appdevforall.shellhooks.engine.ActionLauncher
import org.appdevforall.shellhooks.engine.Coalescer
import org.appdevforall.shellhooks.engine.Hook
import org.appdevforall.shellhooks.engine.HookDiscovery
import org.appdevforall.shellhooks.engine.HookEvent
import org.appdevforall.shellhooks.engine.HookInvocation
import org.appdevforall.shellhooks.engine.HookLog
import org.appdevforall.shellhooks.engine.HookPaths
import org.appdevforall.shellhooks.engine.HookRun
import org.appdevforall.shellhooks.engine.HookRunner
import org.appdevforall.shellhooks.engine.HookRunners
import org.appdevforall.shellhooks.engine.IdeCommandRunner
import org.appdevforall.shellhooks.engine.IdeStartedTrigger
import org.appdevforall.shellhooks.engine.LaunchGate
import org.appdevforall.shellhooks.engine.Outcome
import org.appdevforall.shellhooks.engine.SampleHooks
import org.appdevforall.shellhooks.engine.ScriptSource
import org.appdevforall.shellhooks.engine.TrustStore
import org.appdevforall.shellhooks.engine.VerifiedCopies
import org.appdevforall.shellhooks.ui.HooksPanelFragment
import org.appdevforall.shellhooks.ui.ShellHooksSettingsFragment
import java.io.File
import java.io.IOException

/**
 * Runs the user's shell scripts at the IDE's integration points. The plugin only listens and
 * queues; [HookRunner] finds the scripts for each event and runs them one at a time through the
 * IDE's command service. Nothing runs until the user turns hooks on in Preferences.
 */
class ShellHooksPlugin :
    IPlugin,
    UIExtension,
    FileOpenExtension,
    SettingsExtension,
    DocumentationExtension {
    private lateinit var context: PluginContext
    lateinit var paths: HookPaths
        private set
    lateinit var settings: ShellHooksSettings
        private set
    lateinit var trust: TrustStore
        private set
    private lateinit var launchGate: LaunchGate
    val log = HookLog()

    private var scope: CoroutineScope? = null
    private var runner: HookRunner? = null
    private var coalescer: Coalescer? = null

    @Volatile
    private var wrapper: File? = null

    // Created inside a guarded block, never at construction: see WorkspaceHooks.
    private var workspaceHooks: WorkspaceHooks? = null

    private val fileChangeListener =
        FileChangeListener { file ->
            if (isOn()) coalescer?.offer(HookEvent.fileActivated(file, currentProjectDir()))
        }

    private val buildListener =
        object : BuildStatusListener {
            override fun onBuildStarted() = submit(HookEvent.buildStarted(currentProjectDir()))

            override fun onBuildFinished() = submit(HookEvent.buildSucceeded(currentProjectDir()))

            override fun onBuildFailed(error: String?) = submit(HookEvent.buildFailed(error, currentProjectDir()))
        }

    override fun initialize(context: PluginContext): Boolean =
        try {
            this.context = context
            paths = HookPaths(context.getAppFilesDir())
            settings = ShellHooksSettings(context.getPluginSharedPreferences(ShellHooksSettings.PREFS))
            trust = TrustStore(PrefsKeyValueStore(context.getPluginSharedPreferences(ShellHooksSettings.TRUST_PREFS)))
            launchGate = LaunchGate(PrefsKeyValueStore(context.getPluginSharedPreferences(ShellHooksSettings.PREFS)))
            instance = this
            true
        } catch (t: Throwable) {
            context.logger.error("Shell Hooks failed to initialize", t)
            false
        }

    // Synchronized with deactivate(): the host activates only a disabled plugin, but its enable and
    // disable are not serialized. Keep at most one activation live, or each event would run its hooks
    // once per activation. Neither holds the lock while waiting: closing the runner and cancelling the
    // scope only signal them.
    @Synchronized
    override fun activate(): Boolean {
        if (scope != null) deactivate()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope = it }
        wrapper = installWrapper()
        val warn: (String, Throwable?) -> Unit = { message, error ->
            if (error == null) context.logger.warn(message) else context.logger.warn(message, error)
        }
        val verifiedDir = File(context.getPluginDataDir(), VERIFIED_DIR)
        // Before the runner exists, so no copy is staged while this deletes.
        runCatching { VerifiedCopies.prune(verifiedDir, trust.trustedShas()) }
            .onFailure { context.logger.warn("Shell Hooks: cannot prune old trusted copies", it) }
        runCatching { ActionLauncher.sweep(File(context.getPluginDataDir(), ActionLauncher.DIR)) }
            .onFailure { context.logger.warn("Shell Hooks: cannot remove old action launchers", it) }
        runner =
            HookRunners.create(
                scope = scope,
                paths = paths,
                switches = settings,
                trust = trust,
                log = log,
                verifiedDir = verifiedDir,
                commands = IdeCommandRunner { service(IdeCommandService::class.java) },
                wrapper = { wrapper },
                timeoutMs = { settings.timeoutSeconds * 1000L },
                ideVersion = ideVersion(),
                warn = warn,
            )
        coalescer = Coalescer(scope, FILE_ACTIVATED_DEBOUNCE_MS) { submit(it) }

        // Each in its own try: a host without one listener, or a refused permission, must not
        // cost the others.
        listen("project") { service(IdeProjectService::class.java)?.let { workspace().addTo(it) } }
        listen("file change") { service(IdeEditorService::class.java)?.addFileChangeListener(fileChangeListener) }
        listen("file save") { service(IdeEditorService::class.java)?.let { workspace().addTo(it) } }
        listen("build") { service(IdeBuildService::class.java)?.addBuildStatusListener(buildListener) }

        // activate() also runs when the user re-enables or updates the plugin mid-session.
        IdeStartedTrigger(launchGate, { isOn() && settings.isHookEnabled(Hook.IDE_STARTED) }) {
            submit(HookEvent.ideStarted())
        }.onActivate(launchId())
        return true
    }

    @Synchronized
    override fun deactivate(): Boolean {
        val workspace = workspaceHooks
        if (workspace != null) {
            listen("project") { service(IdeProjectService::class.java)?.let { workspace.removeFrom(it) } }
            listen("file save") { service(IdeEditorService::class.java)?.let { workspace.removeFrom(it) } }
        }
        workspaceHooks = null
        listen("file change") { service(IdeEditorService::class.java)?.removeFileChangeListener(fileChangeListener) }
        listen("build") { service(IdeBuildService::class.java)?.removeBuildStatusListener(buildListener) }
        coalescer?.cancel()
        coalescer = null
        runner?.close()
        runner = null
        scope?.cancel()
        scope = null
        return true
    }

    override fun dispose() {
        if (instance === this) instance = null
    }

    // FileOpenExtension

    override fun onFileOpened(file: File) = submit(HookEvent.fileOpened(file, currentProjectDir()))

    override fun onFileClosed(file: File) = submit(HookEvent.fileClosed(file, currentProjectDir()))

    /**
     * One "Run <name>" per script in the actions folder, for a file only: the host also asks for
     * folders, from the file tree's long-press menu.
     */
    override fun getFileTabMenuItems(file: File): List<FileTabMenuItem> {
        if (!isOn()) return emptyList()
        return HookDiscovery.actionsFor(file, paths.actions).mapIndexed { index, action ->
            FileTabMenuItem(
                id = "action:${action.name}",
                title = "Run ${action.name}",
                order = ACTION_MENU_ORDER + index,
                tooltipTag = ShellHooksHelp.TAG_ACTION,
                action = { runAction(action, file) },
            )
        }
    }

    // UIExtension

    override fun getEditorTabs(): List<TabItem> =
        listOf(
            TabItem(
                id = TAB_ID,
                title = "Hooks",
                fragmentFactory = { HooksPanelFragment() },
                order = 210,
                tooltipTag = ShellHooksHelp.TAG_TAB,
            ),
        )

    // SettingsExtension

    override fun getSettingsEntries(): List<PluginSettingsEntry> =
        listOf(
            PluginSettingsEntry(
                id = "shell_hooks",
                title = "Shell Hooks",
                summary = "Run your scripts when a project opens, a file is saved, or a build ends",
                fragmentClassName = ShellHooksSettingsFragment::class.java.name,
            ),
        )

    // DocumentationExtension

    override fun getTooltipCategory(): String = TOOLTIP_CATEGORY

    override fun getTooltipEntries(): List<PluginTooltipEntry> = ShellHooksHelp.entries()

    override fun getTier3DocsAssetPath(): String = "docs"

    /** Writes the sample hooks; returns how many files, or throws when the folder is not writable. */
    @Throws(IOException::class)
    fun writeSamples(): Int = SampleHooks.write(paths)

    fun isOn(): Boolean = ::settings.isInitialized && settings.enabled

    fun <T> service(type: Class<T>): T? = runCatching { context.services.get(type) }.getOrNull()

    fun logger() = context.logger

    private fun submit(event: HookEvent) {
        if (!isOn() || !settings.isHookEnabled(event.hook)) return
        runner?.submit(event)
    }

    private fun currentProjectDir(): File? =
        runCatching { service(IdeProjectService::class.java)?.getCurrentProject()?.rootDir }.getOrNull()

    private fun workspace(): WorkspaceHooks =
        workspaceHooks ?: WorkspaceHooks(::submit, ::currentProjectDir).also { workspaceHooks = it }

    // Same for every activation within one IDE process, different after a restart.
    private fun launchId(): String = "${android.os.Process.myPid()}:${android.os.Process.getStartElapsedRealtime()}"

    /**
     * Runs [action] on [file] in the visible Terminal, so the user sees what it prints. If it
     * cannot start, the Hooks tab says so.
     */
    private fun runAction(
        action: File,
        file: File,
    ) {
        val scope = scope ?: return
        val started = System.currentTimeMillis()
        val failed = { reason: String ->
            context.logger.warn("Shell Hooks: action ${action.name} did not start: $reason")
            log.record(
                HookRun(
                    startedAtMillis = started,
                    hook = null,
                    script = action,
                    source = ScriptSource.GLOBAL,
                    target = file.path,
                    outcome = Outcome.NOT_STARTED,
                    exitCode = null,
                    durationMillis = System.currentTimeMillis() - started,
                    output = reason,
                ),
            )
        }
        val runnerScript = wrapper ?: return failed("The hook runner script is missing")
        val terminal =
            try {
                service(IdeTerminalService::class.java)
            } catch (e: LinkageError) {
                // The class itself is missing: plugins got a Terminal service in Code on the Go 26.42.
                return failed("This IDE has no Terminal service for plugins; Code on the Go 26.42 or later is needed")
            } ?: return failed("The IDE's Terminal is not available")
        val environment = HookInvocation.actionEnvironment(action, paths.actions, currentProjectDir(), ideVersion())
        val launchers = File(context.getPluginDataDir(), ActionLauncher.DIR)
        scope.launch {
            // The Terminal prints the command line it runs, so the variables and paths go in a
            // one-use launcher and the line is only `sh '<launcher>'` (ADFA-7334).
            val launcher =
                try {
                    ActionLauncher.write(launchers, runnerScript, action, file, environment)
                } catch (e: IllegalArgumentException) {
                    return@launch failed(e.message ?: "The action's launcher could not be built")
                } catch (e: IOException) {
                    return@launch failed("The action's launcher could not be written: ${e.message}")
                }
            // Once the Terminal runs it, the launcher deletes itself; otherwise it goes here.
            try {
                val result = terminal.runInTerminal(ActionLauncher.command(launcher))
                if (result is TerminalCommandResult.NotStarted) {
                    launcher.delete()
                    failed(result.reason)
                }
            } catch (e: CancellationException) {
                launcher.delete()
                throw e
            } catch (e: Exception) {
                launcher.delete()
                failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    // The runner script ships as an asset and is copied out on every activation, so an update to
    // the plugin replaces it.
    private fun installWrapper(): File? =
        try {
            val target = File(context.getPluginDataDir(), WRAPPER_NAME)
            val stream = context.resources.openPluginAsset(WRAPPER_NAME) ?: throw IOException("asset missing")
            stream.use { input -> target.outputStream().use { input.copyTo(it) } }
            target
        } catch (e: Exception) {
            context.logger.error("Shell Hooks: cannot install $WRAPPER_NAME; no hook will run", e)
            null
        }

    private fun ideVersion(): String? =
        runCatching {
            val app = context.androidContext.applicationContext
            app.packageManager.getPackageInfo(app.packageName, 0).versionName
        }.getOrNull()

    private inline fun listen(
        what: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (e: Exception) {
            context.logger.warn("Shell Hooks: no $what events: ${e.message}")
        } catch (e: LinkageError) {
            // A host older than 26.48 has no such method; that hook simply never fires.
            context.logger.warn("Shell Hooks: this IDE has no $what events")
        }
    }

    companion object {
        const val PLUGIN_ID = "org.appdevforall.shellhooks"
        const val TOOLTIP_CATEGORY = "plugin_$PLUGIN_ID"
        const val TAB_ID = "shell_hooks_tab"
        const val WRAPPER_NAME = "cogo-hook-run.sh"
        private const val VERIFIED_DIR = "verified"
        private const val FILE_ACTIVATED_DEBOUNCE_MS = 500L
        private const val ACTION_MENU_ORDER = 500

        @Volatile
        private var instance: ShellHooksPlugin? = null

        fun getInstance(): ShellHooksPlugin? = instance
    }
}
