package com.itsaky.androidide.plugins.aiagentlocal.packaging

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the committed llama.cpp AAR against a bad regeneration.
 * The plugin filters packaging to one ABI, so the AAR losing that ABI - or a
 * partial native build - would only surface as an UnsatisfiedLinkError on device.
 */
class PrebuiltAarAbiTest {

    // Gradle passes the AAR path; the relative fallback keeps an IDE test runner - which sets no
    // system properties but does run from the module directory - reporting a real assertion.
    private val aar: File = File(System.getProperty("prebuiltAarPath") ?: AAR_RELATIVE_PATH)

    private val expectedAbi: String = System.getProperty("expectedAbi") ?: DEFAULT_ABI

    private val wrapperSource: File =
        File(System.getProperty("llamaAndroidSourcePath") ?: WRAPPER_SOURCE_RELATIVE_PATH)

    // One pass over the archive; every test reads this map instead of reopening it.
    private val jniLibs: Map<String, Long> by lazy {
        ZipFile(aar).use { zip ->
            zip.entries()
                .asSequence()
                .filter { !it.isDirectory && it.name.startsWith("jni/") && it.name.endsWith(".so") }
                .associate { it.name to it.size }
        }
    }

    private val wrapperEntry = "jni/$expectedAbi/libllama-android.so"

    private fun abisPresent(): Set<String> =
        jniLibs.keys.map { it.removePrefix("jni/").substringBefore('/') }.toSet()

    @Test
    fun givenTheCommittedAar_whenLocated_thenItExists() {
        assertTrue("Missing prebuilt AAR at ${aar.absolutePath}", aar.isFile)
    }

    @Test
    fun givenTheCommittedAar_whenInspected_thenItShipsTheExpectedAbi() {
        assertTrue(
            "AAR carries $expectedAbi? Found ${abisPresent()}",
            abisPresent().contains(expectedAbi),
        )
    }

    @Test
    fun givenTheCommittedAar_whenInspected_thenTheExpectedAbiCarriesEveryNativeLibrary() {
        // A partial native build drops one .so and fails at load time, not at build time.
        val actual = jniLibs.keys
            .filter { it.startsWith("jni/$expectedAbi/") }
            .map { it.substringAfterLast('/') }
            .toSet()
        // Subset, not equality: an upstream llama.cpp bump may legitimately add a library.
        assertEquals(
            "Prebuilt AAR is missing native libraries (found $actual)",
            emptySet<String>(),
            REQUIRED_LIBS - actual,
        )
    }

    @Test
    fun givenTheCommittedAar_whenInspected_thenTheJniWrapperIsNotEmpty() {
        val size = jniLibs[wrapperEntry] ?: -1
        assertTrue("libllama-android.so is missing or empty (size=$size)", size > 0)
    }

    @Test
    fun givenTheCommittedAar_whenInspected_thenEveryLibraryIsAlignedForLargePages() {
        // Nothing else holds -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES: dropped, the .so still builds,
        // still loads on a 4 KB device, and fails only on a 16 KB one nobody tests on.
        val offenders = jniLibs.keys
            .filter { it.startsWith("jni/$expectedAbi/") }
            .associateWith { loadSegmentAlignments(it) }
            .filterValues { aligns -> aligns.isEmpty() || aligns.any { it < MIN_SEGMENT_ALIGNMENT } }
        assertEquals(
            "Native libraries are not built for $MIN_SEGMENT_ALIGNMENT-byte pages" +
                " (PT_LOAD p_align per library; empty means the ELF could not be read): $offenders",
            emptyMap<String, List<Long>>(),
            offenders,
        )
    }

    @Test
    fun givenTheCommittedAar_whenInspected_thenTheJniWrapperWasBuiltFromTheCommittedSource() {
        // CI never compiles the .cpp, so an edit that skipped rebuild-llama-aar.sh would ship as a no-op.
        assertTrue("AAR has no $wrapperEntry to read a stamp from", wrapperEntry in jniLibs)
        val expected = SOURCE_STAMP_PREFIX + sha256Hex(wrapperSource.readText().replace("\r", ""))
        val binary = String(wrapperBytes(), Charsets.ISO_8859_1)
        val found = Regex(Regex.escape(SOURCE_STAMP_PREFIX) + "[0-9a-f]{64}").find(binary)?.value
        assertEquals(
            "libllama-android.so was not built from ${wrapperSource.path}; run" +
                " scripts/rebuild-llama-aar.sh and commit the AAR (no stamp means it predates the check)",
            expected,
            found,
        )
    }

    @Test
    fun givenTheCommittedAar_whenInspected_thenNoLibraryCarriesTheBuildersHomeFolder() {
        // Assert messages embed source paths; unmapped, the plugin publishes the builder's user name.
        val offenders = jniLibs.keys
            .associateWith { HOME_FOLDER_PATH.findAll(String(libraryBytes(it), Charsets.ISO_8859_1)).count() }
            .filterValues { it > 0 }
        assertEquals(
            "Native libraries carry absolute paths from the build machine (count per library);" +
                " llama-impl/build.gradle.kts maps them away with -ffile-prefix-map",
            emptyMap<String, Int>(),
            offenders,
        )
    }

    /** The whole JNI wrapper library; the stamp sits in its read-only data, so no prefix suffices. */
    private fun wrapperBytes(): ByteArray = libraryBytes(wrapperEntry)

    private fun libraryBytes(entryName: String): ByteArray = ZipFile(aar).use { zip ->
        zip.getInputStream(zip.getEntry(entryName)).use { it.readBytes() }
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * The PT_LOAD segment alignments of one ELF64 shared library in the AAR.
     *
     * @param entryName zip entry path of the `.so`
     * @return one alignment per PT_LOAD segment; empty when the entry is not a readable ELF64, which
     *   the caller treats as a failure rather than a pass
     */
    private fun loadSegmentAlignments(entryName: String): List<Long> {
        // Only the ELF header and the program-header table are read, and both sit at the front.
        val head = ZipFile(aar).use { zip ->
            val entry = zip.getEntry(entryName) ?: return emptyList()
            zip.getInputStream(entry).use { it.readNBytes(ELF_PROBE_BYTES) }
        }
        if (head.size < ELF64_HEADER_BYTES) return emptyList()
        val elf = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        if (elf.getInt(0) != ELF_MAGIC_LE || head[EI_CLASS].toInt() != ELF_CLASS_64) return emptyList()

        val tableOffset = elf.getLong(E_PHOFF)
        val entrySize = elf.getShort(E_PHENTSIZE).toInt()
        val entryCount = elf.getShort(E_PHNUM).toInt()
        return (0 until entryCount).mapNotNull { index ->
            val at = tableOffset + index.toLong() * entrySize
            // A table reaching past the probe is an unfamiliar layout, so report nothing read.
            if (at < 0L || at + entrySize > head.size) return emptyList()
            val offset = at.toInt()
            if (elf.getInt(offset) != PT_LOAD) null else elf.getLong(offset + P_ALIGN)
        }
    }

    private companion object {
        const val DEFAULT_ABI = "arm64-v8a"

        const val AAR_RELATIVE_PATH = "libs/v8/llama-v8-release.aar"

        const val WRAPPER_SOURCE_RELATIVE_PATH = "llama-impl/src/main/cpp/llama-android.cpp"

        /** Must match SOURCE_STAMP in llama-android.cpp; the hash CMake appends follows it. */
        const val SOURCE_STAMP_PREFIX = "llama-android-source-sha256:"

        /** A path under some user's home folder, on macOS or Linux. */
        val HOME_FOLDER_PATH = Regex("/(?:Users|home)/[^/\\u0000]+/")

        /** The 16 KB page size arm64 Android may use; segments must align to it or the loader rejects. */
        const val MIN_SEGMENT_ALIGNMENT = 16384L

        // ELF64 offsets and values, from the spec; the program-header table follows the 64-byte header.
        const val ELF_PROBE_BYTES = 4096
        const val ELF64_HEADER_BYTES = 64

        /** `\x7fELF` read as a little-endian int, the byte order every Android ABI uses. */
        const val ELF_MAGIC_LE = 0x464C457F
        const val EI_CLASS = 4
        const val ELF_CLASS_64 = 2
        const val E_PHOFF = 32
        const val E_PHENTSIZE = 54
        const val E_PHNUM = 56
        const val PT_LOAD = 1
        const val P_ALIGN = 48

        /**
         * The libraries llama.cpp has to produce for the wrapper to load at all. The CPU backend is one
         * library per instruction-set level and the engine loads the best one the phone supports
         * (ADFA-6757). The ARMv8.0 build is the one every arm64 phone can run: a shipment without it
         * would leave an old Cortex-A53 phone with no CPU backend and nothing but a failed load. The
         * others are what a newer phone is faster with; `llama-android.cpp` loads all four by name.
         */
        val REQUIRED_LIBS = setOf(
            "libggml-base.so",
            "libggml-cpu-android_armv8.0_1.so",
            "libggml-cpu-android_armv8.2_1.so",
            "libggml-cpu-android_armv8.2_2.so",
            "libggml-cpu-android_armv8.6_1.so",
            "libggml.so",
            "libllama-android.so",
            "libllama.so",
            "libomp.so",
        )
    }
}
