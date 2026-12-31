package org.appdevforall.androidlint

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile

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
        record = file(".android-lint-plugin")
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
    fun `lint can be installed again after its files are gone from the repository`() {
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
    fun `an install that failed says why, even if undoing it fails too`() {
        service.failOn = "groovy-3.0.pom"
        service.keeps = "groovy-3.0.jar"

        val failure = assertThrows(IOException::class.java) { installer().install(archive()) { _, _ -> } }

        assertEquals("could not write groovy-3.0.pom", failure.message)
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
    fun `the next start undoes an install that the app did not live to finish`() {
        val before = tree()
        installer().install(archive()) { _, _ -> }
        record.writeText(record.readText().replaceFirst("installed", "installing"))
        File(tmp, "android-lint.zip").writeText("half a zip")
        File(tmp, "android-lint.jar").writeText("half a jar")

        installer().recover()

        assertEquals(before, tree())
        assertEquals(emptyList<String>(), tmp.list()!!.toList())
    }

    @Test
    fun `the next start finishes a removal that failed halfway`() {
        val before = tree()
        installer().install(archive()) { _, _ -> }
        service.keeps = "groovy-3.0.jar"
        assertThrows(IOException::class.java) { installer().remove() }
        assertEquals(LintState.NOT_INSTALLED, installer().state())

        service.keeps = null
        installer().recover()

        assertEquals(before, tree())
    }

    @Test
    fun `the next start finishes a removal that failed when there was no room to write`() {
        val before = tree()
        installer().install(archive()) { _, _ -> }
        service.failOn = ".android-lint-plugin.new"
        service.keeps = "groovy-3.0.jar"
        assertThrows(IOException::class.java) { installer().remove() }

        service.keeps = null
        installer().recover()

        assertEquals(before, tree())
    }

    @Test
    fun `lint can be removed when there is no room to write`() {
        val before = tree()
        installer().install(archive()) { _, _ -> }
        service.failOn = ".android-lint-plugin.new"

        installer().remove()

        assertEquals(before, tree())
    }

    @Test
    fun `a jar stays as long as its POM cannot be deleted`() {
        installer().install(archive()) { _, _ -> }
        service.keeps = "groovy-3.0.pom"

        assertThrows(IOException::class.java) { installer().remove() }

        assertTrue(file("org/groovy/groovy/3.0/groovy-3.0.jar").isFile)
    }

    @Test
    fun `the next start keeps a finished install, without its temporary files`() {
        installer().install(archive()) { _, _ -> }
        File(tmp, "android-lint.zip").writeText("a zip")

        installer().recover()

        assertEquals(LintState.INSTALLED, installer().state())
        assertEquals(emptyList<String>(), tmp.list()!!.toList())
    }

    @Test
    fun `the libraries of another version of the plugin are removed`() {
        val before = tree()
        val old = "com/android/tools/lint/lint-gradle/0.9/lint-gradle-0.9.jar"
        fun addOld() {
            ship(old)
            record.writeText("installed\n$old")
        }

        addOld()
        installer().recover()
        assertEquals(before, tree())

        addOld()
        installer().install(archive()) { _, _ -> }
        assertFalse(file(old).exists())
        assertEquals(LintState.INSTALLED, installer().state())
    }

    @Test
    fun `the next start touches nothing where lint was never installed`() {
        service.refuses = { true }

        installer().recover()

        assertEquals(LintState.NOT_INSTALLED, installer().state())
    }

    @Test
    fun `a failure to note that the install finished leaves nothing behind`() {
        val before = tree()
        service.failOnText = "installed"

        assertThrows(IOException::class.java) { installer().install(archive()) { _, _ -> } }

        assertEquals(before, tree())
        assertEquals(LintState.NOT_INSTALLED, installer().state())
    }

    @Test
    fun `files that the IDE's setup unpacks are the IDE's, even if this plugin added them before`() {
        val shipped = listOf("org/groovy/groovy/3.0/groovy-3.0.jar", "org/groovy/groovy/3.0/groovy-3.0.pom")
        installer().install(archive()) { _, _ -> }
        setUpIdeAgain(shipped)

        installer().install(archive()) { _, _ -> }
        installer().remove()

        shipped.forEach { assertEquals("shipped", file(it).readText()) }
    }

    @Test
    fun `lint that the IDE's setup unpacks is the IDE's, even if this plugin added it before`() {
        installer().install(archive()) { _, _ -> }
        setUpIdeAgain(files.map { it.path })
        val before = tree()

        assertEquals(LintState.INCLUDED, installer().state())
        installer().remove()

        assertEquals(before, tree())
    }

    @Test
    fun `a POM is written after every jar and deleted before every jar`() {
        installer().install(archive()) { _, _ -> }
        assertEquals(listOf("jar", "jar", "pom", "pom"), service.written.map { it.extension }.filter { it in setOf("jar", "pom") })

        service.deleted.clear()
        installer().remove()
        assertEquals(listOf("pom", "pom", "jar", "jar"), service.deleted.filter { it.extension in setOf("jar", "pom") }.map { it.extension })
    }

    @Test
    fun `an IDE that refuses the write is told apart, before anything is unpacked`() {
        service.refuses = { true }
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
    private fun installer() = LintInstaller(repository, tmp, files, FakeArchiveService, service.proxy)

    private fun file(path: String) = File(repository, path)

    private fun ship(path: String) = file(path).apply { parentFile!!.mkdirs() }.writeText("shipped")

    /** The IDE deletes the whole repository, then unpacks the new one. */
    private fun setUpIdeAgain(shipped: List<String>) {
        repository.deleteRecursively()
        (shipped + "com/android/tools/lint/lint-model/1.0/lint-model-1.0.jar").forEach(::ship)
    }

    private fun tree() = repository.walk().map { it.relativeTo(repository).path }.toSet()

    private fun archive() = xz(zip(content))
}
