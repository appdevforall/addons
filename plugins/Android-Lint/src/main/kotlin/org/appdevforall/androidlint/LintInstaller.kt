package org.appdevforall.androidlint

import org.appdevforall.codeonthego.plugins.services.ArchiveFormat
import org.appdevforall.codeonthego.plugins.services.ExtractResult
import org.appdevforall.codeonthego.plugins.services.IdeArchiveService
import org.appdevforall.codeonthego.plugins.services.IdeFileService
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** One file of lint's libraries: its [path] in a Maven repository, and its [size] in the archive. */
data class LintFile(
    val path: String,
    val size: Long,
) {
    companion object {
        /** Reads the `lint-libraries.txt` asset: one "<size> <path>" line per file. */
        fun parse(index: String): List<LintFile> =
            index.lines().filter { it.isNotBlank() }.map { line ->
                LintFile(path = line.substringAfter(' '), size = line.substringBefore(' ').toLong())
            }
    }
}

enum class LintState {
    /** The IDE's setup has not finished, so there is no offline library folder yet. */
    NO_REPOSITORY,

    /** The offline libraries need another version of lint than this plugin has. */
    WRONG_VERSION,
    NOT_INSTALLED,
    INSTALLED,

    /** Lint is there, but this plugin did not add it: the IDE includes it. */
    INCLUDED,
}

class NotEnoughSpaceException(
    val neededBytes: Long,
) : IOException("$neededBytes bytes needed")

/**
 * Adds lint's libraries to the IDE's offline Maven repository, and removes them.
 *
 * A record lists the files this plugin added, so that [remove] never deletes one that the IDE came
 * with. Its first line says whether lint is complete, so that [recover] can finish a removal or undo
 * an install that was cut off. It is in the repository itself: if the IDE's setup replaces the
 * repository, that also deletes the record, which would no longer be true.
 */
class LintInstaller(
    private val repository: File,
    private val tmp: File,
    private val files: List<LintFile>,
    private val archiveService: IdeArchiveService,
    private val fileService: IdeFileService,
) {
    private val record = File(repository, RECORD)
    private val zip = File(tmp, "android-lint.zip")
    private val jar = File(tmp, "android-lint.jar")

    // Gradle looks for a library's POM first. Written last and deleted first, a POM never stands
    // beside a missing jar, which would fail an online build instead of downloading the library.
    private val jarsFirst = files.sortedBy { it.path.endsWith(".pom") }

    /** The IDE always ships lint-model, in the version of lint that its Android Gradle Plugin uses. */
    private val lintVersion = files.first { "/lint-gradle/" in it.path }.path.split('/').let { it[it.size - 2] }

    @Synchronized
    fun state(): LintState {
        val shippedVersions = File(repository, LINT_MODEL).list().orEmpty()
        val (finished, added) = readRecord()
        return when {
            shippedVersions.isEmpty() -> LintState.NO_REPOSITORY
            lintVersion !in shippedVersions -> LintState.WRONG_VERSION
            files.any { !File(repository, it.path).isFile } -> LintState.NOT_INSTALLED
            added.isEmpty() -> LintState.INCLUDED
            finished -> LintState.INSTALLED
            else -> LintState.NOT_INSTALLED
        }
    }

    /**
     * Installs from [archive], the `lint-libraries.zip.xz` asset. Interrupting the thread stops it.
     * After a failure it removes what it added; what it cannot remove, [recover] does later.
     *
     * @throws SecurityException if this version of the IDE does not let a plugin write to its
     *   offline Maven repository.
     */
    @Synchronized
    fun install(
        archive: InputStream,
        onLibrary: (done: Int, total: Int) -> Unit,
    ) {
        // Changes nothing, but fails now rather than after minutes of unpacking.
        fileService.delete(File(repository, PERMISSION_PROBE))
        val unpacked = files.sumOf { it.size }
        val needed = unpacked + unpacked / 2
        if (repository.usableSpace < needed) throw NotEnoughSpaceException(needed)

        // Before the record is replaced, which would lose track of any leftovers.
        recover()
        val alreadyAdded = readRecord().second
        val toAdd = jarsFirst.filter { it.path in alreadyAdded || !File(repository, it.path).exists() }
        try {
            writeRecord(finished = false, toAdd.map { it.path })
            archiveService.extract(archive, ArchiveFormat.XZ, zip).let { if (it is ExtractResult.Failure) throw it.error }
            ZipFile(zip).use { libraries ->
                toAdd.forEachIndexed { index, file ->
                    if (Thread.interrupted()) throw InterruptedException()
                    onLibrary(index, toAdd.size)
                    add(libraries, file)
                }
            }
            writeRecord(finished = true, toAdd.map { it.path })
        } catch (e: Throwable) {
            // The user needs the reason that the install failed, not a second one from undoing it.
            runCatching { remove() }.onFailure(e::addSuppressed)
            throw e
        } finally {
            deleteTemporaryFiles()
        }
    }

    /**
     * Undoes an install, or finishes a removal, that was cut off or failed. Also removes the files of
     * another version of this plugin. Leaves complete lint alone.
     */
    @Synchronized
    fun recover() {
        val (finished, added) = readRecord()
        // Also looks at the files: remove() may not have had the room to mark the record.
        val current = files.map { it.path }.containsAll(added)
        if (finished && current && added.all { File(repository, it).isFile }) deleteTemporaryFiles() else remove()
    }

    /** Removes the files that this plugin added. Does nothing if there are none. */
    @Synchronized
    fun remove() {
        deleteTemporaryFiles()
        if (!record.exists()) return
        val (finished, added) = readRecord()
        // For recover(). Not worth failing for: on a full phone, only the removal can make room.
        if (finished) runCatching { writeRecord(finished = false, added) }
        val (poms, others) = added.partition { it.endsWith(".pom") }
        for (paths in listOf(poms, others)) {
            val left = paths.filterNot { fileService.delete(File(repository, it)) }
            if (left.isNotEmpty()) throw IOException("could not delete ${left.first()}")
        }
        // Leaves no empty folders, but none that holds anything else is deleted.
        added.mapNotNull { File(repository, it).parentFile }.distinct().forEach { version ->
            generateSequence(version) { it.parentFile }
                .takeWhile { it != repository && it.list()?.isEmpty() == true }
                .forEach { fileService.delete(it) }
        }
        if (!fileService.delete(record)) throw IOException("could not delete ${record.name}")
    }

    private fun deleteTemporaryFiles() = listOf(zip, jar).filter { it.exists() }.forEach { fileService.delete(it) }

    private fun add(
        libraries: ZipFile,
        file: LintFile,
    ) {
        val entry = libraries.getEntry(file.path) ?: throw IOException("${file.path} is not in the plugin")
        val target = File(repository, file.path)
        if (!file.path.endsWith(".jar")) {
            libraries.getInputStream(entry).use { write(target, it) }
            return
        }
        libraries.getInputStream(entry).use { compress(it) }
        jar.inputStream().use { write(target, it) }
    }

    /** The plugin carries jars without compression, so that xz packs them better. */
    private fun compress(storedJar: InputStream) {
        ZipOutputStream(jar.outputStream().buffered()).use { output ->
            ZipInputStream(storedJar.buffered()).use { input ->
                generateSequence { input.nextEntry }.forEach { entry ->
                    if (Thread.interrupted()) throw InterruptedException()
                    output.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
                    input.copyTo(output)
                    output.closeEntry()
                }
            }
        }
    }

    private fun write(
        target: File,
        content: InputStream,
    ) {
        if (fileService.writeStream(target, content) < 0) throw IOException("could not write ${target.name}")
    }

    private fun readRecord(): Pair<Boolean, Set<String>> {
        val lines = if (record.isFile) record.readLines() else return false to emptySet()
        return (lines.firstOrNull() == FINISHED) to lines.drop(1).toSet()
    }

    private fun writeRecord(
        finished: Boolean,
        added: Collection<String>,
    ) {
        val text = (listOf(if (finished) FINISHED else "unfinished") + added).joinToString("\n")
        // Renamed into place: a write that fails halfway must not lose the list of files to remove.
        val new = File(repository, "$RECORD.new")
        try {
            write(new, text.byteInputStream())
            if (!new.renameTo(record)) throw IOException("could not write ${record.name}")
        } finally {
            if (new.exists()) fileService.delete(new)
        }
    }

    private companion object {
        const val LINT_MODEL = "com/android/tools/lint/lint-model"
        const val RECORD = ".android-lint-plugin"
        const val PERMISSION_PROBE = ".android-lint-plugin-probe"
        const val FINISHED = "installed"
    }
}
