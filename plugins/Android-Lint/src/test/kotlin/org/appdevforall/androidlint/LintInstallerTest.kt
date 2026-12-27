package org.appdevforall.androidlint

import org.appdevforall.codeonthego.plugins.services.ArchiveFormat
import org.appdevforall.codeonthego.plugins.services.ExtractResult
import org.appdevforall.codeonthego.plugins.services.IdeArchiveService
import org.appdevforall.codeonthego.plugins.services.IdeFileService
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZInputStream
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.Proxy
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class LintInstallerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val classBytes = ByteArray(20_000) { (it % 7).toByte() }
    private val content =
        mapOf(
            "com/android/tools/lint/lint-gradle/1.0/lint-gradle-1.0.jar" to zip(mapOf("A.class" to classBytes, "META-INF/x" to ByteArray(0))),
            "com/android/tools/lint/lint-gradle/1.0/lint-gradle-1.0.pom" to "lint pom".toByteArray(),
            "org/groovy/groovy/3.0/groovy-3.0.jar" to zip(mapOf("G.class" to classBytes)),
            "org/groovy/groovy/3.0/groovy-3.0.pom" to "groovy pom".toByteArray(),
        )
    private val files = content.map { (path, bytes) -> LintFile(path, bytes.size.toLong()) }

    private lateinit var repository: File
    private lateinit var record: File
    private lateinit var tmp: File
    private val service = FakeFileService()

    @Before
    fun setUp() {
        repository = folder.newFolder("repository")
        tmp = folder.newFolder("tmp")
        record = File(folder.root, "record")
        ship("com/android/tools/lint/lint-model/1.0/lint-model-1.0.jar")
    }

    @Test
    fun `install adds every library, and remove leaves the repository as it was`() {
        val before = tree()

        installer().install(archive()) { _, _ -> }

        assertEquals(LintState.INSTALLED, installer().state())
        ZipFile(file("com/android/tools/lint/lint-gradle/1.0/lint-gradle-1.0.jar")).use {
            assertArrayEquals(classBytes, it.getInputStream(it.getEntry("A.class")).readBytes())
            assertTrue(it.getEntry("A.class").compressedSize < classBytes.size)
        }
        assertEquals("groovy pom", file("org/groovy/groovy/3.0/groovy-3.0.pom").readText())
        assertEquals(emptyList<String>(), tmp.list()!!.toList())

        installer().remove()

        assertEquals(before, tree())
        assertEquals(LintState.NOT_INSTALLED, installer().state())
    }

    @Test
    fun `a library that the IDE came with is neither replaced nor removed`() {
        val shipped = listOf("org/groovy/groovy/3.0/groovy-3.0.jar", "org/groovy/groovy/3.0/groovy-3.0.pom")
        shipped.forEach(::ship)

        installer().install(archive()) { _, _ -> }
        installer().remove()

        shipped.forEach { assertEquals("shipped", file(it).readText()) }
    }

    @Test
    fun `a folder that also holds something else is kept`() {
        installer().install(archive()) { _, _ -> }
        ship("org/groovy/groovy/3.0/other.txt")

        installer().remove()

        assertEquals("shipped", file("org/groovy/groovy/3.0/other.txt").readText())
    }

    @Test
    fun `lint can be installed again after an app update empties the repository`() {
        installer().install(archive()) { _, _ -> }
        File(repository, "org").deleteRecursively()

        assertEquals(LintState.NOT_INSTALLED, installer().state())
        installer().install(archive()) { _, _ -> }

        assertEquals(LintState.INSTALLED, installer().state())
        installer().remove()
        assertFalse(File(repository, "org").exists())
        assertFalse(file("com/android/tools/lint/lint-gradle").exists())
    }

    @Test
    fun `a failed write leaves nothing behind`() {
        val before = tree()
        service.failOn = "groovy-3.0.pom"

        assertThrows(IOException::class.java) { installer().install(archive()) { _, _ -> } }

        assertEquals(before, tree())
        assertEquals(emptyList<String>(), tmp.list()!!.toList())
        assertEquals(LintState.NOT_INSTALLED, installer().state())
    }

    @Test
    fun `an interrupted install leaves nothing behind`() {
        val before = tree()

        assertThrows(InterruptedException::class.java) {
            installer().install(archive()) { done, _ -> if (done == 1) Thread.currentThread().interrupt() }
        }

        assertEquals(before, tree())
    }

    @Test
    fun `an install that the app did not live to finish is not complete, and can be removed`() {
        val before = tree()
        installer().install(archive()) { _, _ -> }
        record.writeText(record.readText().replaceFirst("installed", "installing"))

        assertEquals(LintState.NOT_INSTALLED, installer().state())
        installer().remove()

        assertEquals(before, tree())
    }

    @Test
    fun `a POM is written after every jar and deleted before every jar`() {
        installer().install(archive()) { _, _ -> }
        assertEquals(listOf("jar", "jar", "pom", "pom"), service.written.map { it.extension })

        service.deleted.clear()
        installer().remove()
        assertEquals(listOf("pom", "pom", "jar", "jar"), service.deleted.filter { it.extension in setOf("jar", "pom") }.map { it.extension })
    }

    @Test
    fun `an IDE that refuses the write is told apart, before anything is unpacked`() {
        service.refuse = true
        var opened = false
        val archive = object : InputStream() {
            override fun read(): Int = -1.also { opened = true }
        }

        assertThrows(SecurityException::class.java) { installer().install(archive) { _, _ -> } }

        assertFalse(opened)
        assertFalse(record.exists())
    }

    @Test
    fun `the state follows the lint version that the IDE needs`() {
        File(repository, "com/android/tools/lint/lint-model/1.0").renameTo(file("com/android/tools/lint/lint-model/2.0"))
        assertEquals(LintState.WRONG_VERSION, installer().state())

        File(repository, "com").deleteRecursively()
        assertEquals(LintState.NO_REPOSITORY, installer().state())
    }

    @Test
    fun `lint that this plugin did not add is left alone`() {
        files.forEach { ship(it.path) }
        val before = tree()

        assertEquals(LintState.INCLUDED, installer().state())
        installer().remove()

        assertEquals(before, tree())
    }

    @Test
    fun `the index names a size and a path on each line`() {
        assertEquals(listOf(LintFile("a/b.jar", 12), LintFile("c.pom", 3)), LintFile.parse("12 a/b.jar\n3 c.pom\n"))
    }

    // A new one each time, as after a restart of the IDE.
    private fun installer() = LintInstaller(repository, record, tmp, files, FakeArchiveService, service.proxy)

    private fun file(path: String) = File(repository, path)

    private fun ship(path: String) = file(path).apply { parentFile!!.mkdirs() }.writeText("shipped")

    private fun tree() = repository.walk().map { it.relativeTo(repository).path }.toSet()

    private fun archive(): InputStream {
        val bytes = ByteArrayOutputStream()
        XZOutputStream(bytes, LZMA2Options(0)).use { it.write(zip(content)) }
        return bytes.toByteArray().inputStream()
    }

    private fun zip(entries: Map<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.setLevel(0)
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
            }
        }
        return bytes.toByteArray()
    }

    private object FakeArchiveService : IdeArchiveService {
        override fun extract(
            source: InputStream,
            format: ArchiveFormat,
            destination: File,
            onProgress: ((bytesProcessed: Long, currentEntry: String?) -> Unit)?,
        ): ExtractResult {
            assertEquals(ArchiveFormat.XZ, format)
            val written = destination.outputStream().use { XZInputStream(source).copyTo(it) }
            return ExtractResult.Success(written, 1)
        }
    }

    /** Behaves like the IDE's: a failure is a return value, and a refusal is a SecurityException. */
    private class FakeFileService {
        val written = mutableListOf<File>()
        val deleted = mutableListOf<File>()
        var failOn: String? = null
        var refuse = false

        // A proxy, so that the test does not have to name the methods that the installer never calls.
        val proxy =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IdeFileService::class.java)) { _, method, args ->
                if (refuse) throw SecurityException("no access")
                val file = args[0] as File
                when (method.name) {
                    "writeStream" -> write(file, args[1] as InputStream)
                    "delete" -> file.deleteRecursively().also { deleted += file }
                    else -> throw UnsupportedOperationException(method.name)
                }
            } as IdeFileService

        private fun write(
            file: File,
            content: InputStream,
        ): Long {
            file.parentFile!!.mkdirs()
            written += file
            val count = file.outputStream().use { content.copyTo(it) }
            return if (file.name == failOn) -1 else count
        }
    }
}
