package org.appdevforall.androidlint

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.PluginLogger
import org.appdevforall.codeonthego.plugins.ResourceManager
import org.appdevforall.codeonthego.plugins.ServiceRegistry
import org.appdevforall.codeonthego.plugins.services.IdeArchiveService
import org.appdevforall.codeonthego.plugins.services.IdeEnvironmentService
import org.appdevforall.codeonthego.plugins.services.IdeFileService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The plugin as the IDE runs it, on a phone where the app's folder has two paths. */
class AndroidLintPluginTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val lint = "com/android/tools/lint/lint-gradle/1.0/lint-gradle-1.0"
    private val content = mapOf("$lint.jar" to zip(mapOf("A.class" to ByteArray(9))), "$lint.pom" to "pom".toByteArray())
    private val fileService = FakeFileService()
    private val plugin = AndroidLintPlugin()
    private lateinit var repository: File

    @Before
    fun setUp() {
        // On a phone, /data/user/0 is a mount of /data/data. The IDE allows writes to the second only.
        val allowed = folder.newFolder("data", "data", "app")
        val alias = File(folder.newFolder("data", "user", "0"), "app")
        Files.createSymbolicLink(alias.toPath(), allowed.toPath())
        fileService.refuses = { !it.path.startsWith(allowed.path) }

        val home = File(allowed, "files/home")
        val data = File(allowed, "files/home/.cg/plugins/lint/data").apply { mkdirs() }
        repository = File(home, "maven/localMvnRepository")
        File(repository, "com/android/tools/lint/lint-model/1.0").mkdirs()

        val environment =
            fake<IdeEnvironmentService>("getAndroidHomeDirectory" to { File(home, "android-sdk") }, "getPluginDataDirectory" to { data })
        val services = mapOf(
            IdeEnvironmentService::class.java to environment,
            IdeArchiveService::class.java to FakeArchiveService,
            IdeFileService::class.java to fileService.proxy,
        )
        val index = content.map { (path, bytes) -> "${bytes.size} $path" }.joinToString("\n")
        val context =
            fake<PluginContext>(
                "getAppFilesDir" to { File(alias, "files") },
                "getPluginDataDir" to { File(alias, "files/plugin-data") },
                "getServices" to { fake<ServiceRegistry>("get" to { services[it[0]] }) },
                "getLogger" to { fake<PluginLogger>("error" to { }) },
                "getResources" to {
                    fake<ResourceManager>(
                        "openPluginAsset" to { if (it[0] == "lint-libraries.txt") index.byteInputStream() else xz(zip(content)) },
                    )
                },
            )
        plugin.initialize(context)
        plugin.activate()
    }

    @After
    fun tearDown() {
        plugin.deactivate()
        plugin.dispose()
    }

    @Test
    fun `installs by the path that the IDE lets plugins write to`() {
        ready()
        plugin.install()

        val status = ready()
        assertNull(status.failure)
        assertEquals(LintState.INSTALLED, status.state)
        assertTrue(File(repository, "$lint.jar").isFile)
    }

    @Test
    fun `the reason that an install failed is still there when the user comes back to the screen`() {
        ready()
        fileService.failOn = "lint-gradle-1.0.pom"
        plugin.install()
        assertTrue(ready().failure is IOException)

        plugin.refresh()
        assertTrue(ready().failure is IOException)

        fileService.failOn = null
        plugin.install()
        assertNull(ready().failure)
    }

    @Test
    fun `the reason that a removal failed goes away once the removal is finished`() {
        ready()
        plugin.install()
        ready()
        fileService.keeps = "lint-gradle-1.0.jar"
        plugin.remove()
        assertTrue(ready().failure is IOException)

        plugin.refresh()
        assertTrue(ready().failure is IOException)

        fileService.keeps = null
        plugin.refresh()
        assertEquals(LintStatus.Ready(LintState.NOT_INSTALLED), ready())
    }

    @Test
    fun `turning the plugin off removes lint`() {
        ready()
        plugin.install()
        ready()

        plugin.deactivate()

        assertEquals(listOf("com"), repository.list()!!.toList())
        assertEquals(listOf("lint-model"), File(repository, "com/android/tools/lint").list()!!.toList())
    }

    @Test
    fun `turning the plugin off during an install undoes the install`() {
        ready()
        val writing = CountDownLatch(1)
        fileService.onWrite = {
            if (it.name == "lint-gradle-1.0.jar") {
                writing.countDown()
                // Until deactivate() interrupts it, as a slow write on a phone.
                runCatching { Thread.sleep(10_000) }.onFailure { Thread.currentThread().interrupt() }
            }
        }
        plugin.install()
        assertTrue(writing.await(10, TimeUnit.SECONDS))

        plugin.deactivate()

        assertFalse("the install went on", fileService.written.any { it.extension == "pom" })
        assertEquals(listOf("com"), repository.list()!!.toList())
        assertEquals(listOf("lint-model"), File(repository, "com/android/tools/lint").list()!!.toList())
    }

    private fun ready() =
        runBlocking { withTimeout(10_000) { plugin.status.first { it is LintStatus.Ready || it is LintStatus.Broken } } } as LintStatus.Ready

    private inline fun <reified T> fake(vararg methods: Pair<String, (Array<Any?>) -> Any?>): T {
        val byName = methods.toMap()
        return Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            val result = (byName[method.name] ?: throw UnsupportedOperationException(method.name))(args ?: emptyArray())
            if (method.returnType == Void.TYPE) null else result
        } as T
    }
}
