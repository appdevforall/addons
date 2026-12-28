package org.appdevforall.androidlint

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.appdevforall.codeonthego.plugins.IPlugin
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.extensions.DocumentationExtension
import org.appdevforall.codeonthego.plugins.extensions.PluginSettingsEntry
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipEntry
import org.appdevforall.codeonthego.plugins.extensions.SettingsExtension
import org.appdevforall.codeonthego.plugins.services.IdeArchiveService
import org.appdevforall.codeonthego.plugins.services.IdeEnvironmentService
import org.appdevforall.codeonthego.plugins.services.IdeFileService
import java.io.IOException

/** What the Preferences screen shows. */
sealed interface LintStatus {
    data object Checking : LintStatus

    data object Unpacking : LintStatus

    data class Adding(
        val done: Int,
        val total: Int,
    ) : LintStatus

    data object Removing : LintStatus

    /** Nothing runs. [failure] is why the last install or removal did not work, if it did not. */
    data class Ready(
        val state: LintState,
        val failure: Throwable? = null,
    ) : LintStatus

    /** The plugin could not start. */
    data class Broken(
        val failure: Throwable,
    ) : LintStatus
}

class AndroidLintPlugin :
    IPlugin,
    SettingsExtension,
    DocumentationExtension {
    private lateinit var context: PluginContext
    private var scope: CoroutineScope? = null
    private var job: Job? = null
    private var installer: LintInstaller? = null

    /**
     * Why the last install did not work. Kept until the next install or removal starts. Not kept for
     * a removal: the next [refresh] finishes it, or fails for a reason of its own.
     */
    @Volatile
    private var installFailure: Throwable? = null

    private val mutableStatus = MutableStateFlow<LintStatus>(LintStatus.Checking)
    val status: StateFlow<LintStatus> = mutableStatus.asStateFlow()

    override fun initialize(context: PluginContext): Boolean {
        this.context = context
        instance = this
        return true
    }

    @Synchronized
    override fun activate(): Boolean {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        refresh()
        return true
    }

    /**
     * Also runs when the user disables, updates or uninstalls the plugin. The libraries go with it:
     * nothing else in the IDE could remove them, and the plugin can't tell an update apart.
     */
    @Synchronized
    override fun deactivate(): Boolean {
        // Interrupts an install, which then undoes itself; remove() waits for that.
        scope?.cancel()
        scope = null
        job = null
        installFailure = null
        runCatching { installer().remove() }
            .onFailure { context.logger.error("Android Lint: cannot remove the lint libraries", it) }
        return true
    }

    override fun dispose() {
        if (instance === this) instance = null
    }

    /** Looks at the library folder again: the IDE's setup can replace it, and an install or a removal can be cut off. */
    fun refresh() = run(LintStatus.Checking) { it.recover() }

    fun install() =
        run(LintStatus.Unpacking) { installer ->
            asset(ARCHIVE).use { archive ->
                installer.install(archive) { done, total -> mutableStatus.value = LintStatus.Adding(done, total) }
            }
        }

    fun remove() = run(LintStatus.Removing) { it.remove() }

    // One at a time: a tap while something runs does nothing.
    @Synchronized
    private fun run(
        busy: LintStatus,
        work: (LintInstaller) -> Unit,
    ) {
        val scope = scope ?: return
        if (job != null) return
        if (busy != LintStatus.Checking) installFailure = null
        mutableStatus.value = busy
        job = scope.launch {
            var failure: Throwable? = null
            val status =
                try {
                    val installer = installer()
                    failure = runInterruptible { runCatching { work(installer) }.exceptionOrNull() }
                    failure?.let { context.logger.error("Android Lint: ${it.message}", it) }
                    LintStatus.Ready(installer.state(), failure ?: installFailure)
                } catch (e: IOException) {
                    context.logger.error("Android Lint: cannot start", e)
                    LintStatus.Broken(e)
                }
            synchronized(this@AndroidLintPlugin) {
                // Not after deactivate(), which cancels this and removes the libraries.
                ensureActive()
                if (busy == LintStatus.Unpacking) installFailure = failure
                // Before the status, so that a tap right after it is not taken for a second one.
                job = null
                mutableStatus.value = status
            }
        }
    }

    @Synchronized
    private fun installer(): LintInstaller =
        installer ?: LintInstaller(
            // Not from getAppFilesDir(): that is /data/user/0/..., and the IDE only lets plugins write
            // to /data/data/.... Both are the same folder, but by a mount that canonicalPath can't see.
            repository = service(IdeEnvironmentService::class.java).getAndroidHomeDirectory().resolveSibling("maven/localMvnRepository"),
            // Not getTmpDirectory(): closing the terminal empties that folder, also during an install.
            tmp = service(IdeEnvironmentService::class.java).getPluginDataDirectory(),
            files = LintFile.parse(asset(INDEX).use { it.readBytes().decodeToString() }),
            archiveService = service(IdeArchiveService::class.java),
            fileService = service(IdeFileService::class.java),
        ).also { installer = it }

    private fun asset(name: String) = context.resources.openPluginAsset(name) ?: throw IOException("$name is missing from the plugin")

    private fun <T> service(type: Class<T>): T = context.services.get(type) ?: throw IOException("${type.simpleName} is not available")

    // SettingsExtension

    override fun getSettingsEntries(): List<PluginSettingsEntry> =
        listOf(
            PluginSettingsEntry(
                id = "android_lint",
                title = "Android Lint",
                summary = "Check your code for common mistakes without a connection",
                fragmentClassName = LintSettingsFragment::class.java.name,
            ),
        )

    // DocumentationExtension

    override fun getTooltipCategory(): String = LintHelp.CATEGORY

    override fun getTooltipEntries(): List<PluginTooltipEntry> = LintHelp.entries()

    override fun getTier3DocsAssetPath(): String = "docs"

    companion object {
        const val PLUGIN_ID = "org.appdevforall.androidlint"
        private const val ARCHIVE = "lint-libraries.zip.xz"
        private const val INDEX = "lint-libraries.txt"

        @Volatile
        private var instance: AndroidLintPlugin? = null

        fun getInstance(): AndroidLintPlugin? = instance
    }
}
