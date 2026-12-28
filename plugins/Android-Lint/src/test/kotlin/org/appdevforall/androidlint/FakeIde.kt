package org.appdevforall.androidlint

import org.appdevforall.codeonthego.plugins.services.ArchiveFormat
import org.appdevforall.codeonthego.plugins.services.ExtractResult
import org.appdevforall.codeonthego.plugins.services.IdeArchiveService
import org.appdevforall.codeonthego.plugins.services.IdeFileService
import org.junit.Assert.assertEquals
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZInputStream
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.Proxy
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun zip(entries: Map<String, ByteArray>): ByteArray {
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

internal fun xz(content: ByteArray): InputStream {
    val bytes = ByteArrayOutputStream()
    XZOutputStream(bytes, LZMA2Options(0)).use { it.write(content) }
    return bytes.toByteArray().inputStream()
}

internal object FakeArchiveService : IdeArchiveService {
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
internal class FakeFileService {
    val written = mutableListOf<File>()
    val deleted = mutableListOf<File>()
    var failOn: String? = null
    var failOnText: String? = null
    var keeps: String? = null
    var onWrite: (File) -> Unit = { }
    var refuses: (File) -> Boolean = { false }

    // A proxy, so that the test does not have to name the methods that the installer never calls.
    val proxy =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IdeFileService::class.java)) { _, method, args ->
            val file = args[0] as File
            if (refuses(file)) throw SecurityException("no access to $file")
            when (method.name) {
                "writeStream" -> write(file, args[1] as InputStream)
                "delete" -> if (file.name == keeps) false else file.deleteRecursively().also { deleted += file }
                else -> throw UnsupportedOperationException(method.name)
            }
        } as IdeFileService

    private fun write(
        file: File,
        content: InputStream,
    ): Long {
        file.parentFile!!.mkdirs()
        written += file
        onWrite(file)
        val bytes = content.readBytes()
        val fails = file.name == failOn || failOnText?.let { bytes.decodeToString().startsWith(it) } == true
        file.writeBytes(if (fails) ByteArray(0) else bytes)
        return if (fails) -1 else bytes.size.toLong()
    }
}
