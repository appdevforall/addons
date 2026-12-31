package org.appdevforall.customidebuilder.core

import java.io.File
import java.io.FileOutputStream

/** What [ApkRewriter.rewrite] did, for the screen and the tests. */
class RewriteReport(
    val copied: Int,
    val dropped: List<String>,
    val added: List<String>,
    val index: String,
    /** What the name and icon edit did; null when no name or icon was chosen. */
    val branding: BrandingReport? = null,
)

/**
 * Makes the unsigned APK: every entry of the source APK copied as it is, minus the old add-on
 * bundle and the old signature, plus the chosen add-ons and a new bundle index.
 *
 * Entries are copied without being inflated or deflated, so a 400 MB APK costs one pass of file
 * IO and no CPU to speak of.
 */
object ApkRewriter {
    const val RESOURCE_TABLE = "resources.arsc"
    private const val MANIFEST = "AndroidManifest.xml"

    /**
     * Every release build of a Code on the Go that installs bundled add-ons carries the index, empty
     * when it bundles nothing (StageBundledAddons). A host without it (26.51 and earlier, or any debug
     * build) would ignore the bundle, so its copy would install nothing.
     */
    const val NO_BUNDLE_SUPPORT =
        "This Code on the Go cannot install bundled add-ons: its APK has no $INDEX_APK_ENTRY. " +
            "A copy of it would start without them. Update Code on the Go to a release build that " +
            "installs bundled add-ons, then build again."

    /** Entries that belong to the build being replaced: its add-ons, their index and its v1 signature. */
    fun isDropped(name: String): Boolean {
        if (isBundledAddon(name)) return true
        if (name == INDEX_APK_ENTRY) return true
        return isV1SignatureFile(name)
    }

    /**
     * A bundled add-on of the host: a file directly in `assets/plugins/` or `assets/templates/` with its
     * kind's extension, not hidden and not `core.cgt`, the rule Code on the Go's build stages them by
     * (`BundledAddonFiles.isAddonName`). Anything else in those folders is the IDE's own: CoGo reads
     * the XML files in `assets/templates/xml/` when it creates layout, menu and drawable files.
     */
    fun isBundledAddon(name: String): Boolean =
        AddonKind.values().any { kind ->
            val prefix = "$ASSETS/${kind.dir}/"
            val file = name.removePrefix(prefix)
            name.startsWith(prefix) && '/' !in file && !file.startsWith(".") &&
                file.endsWith(".${kind.extension}", ignoreCase = true) && !file.equals("core.cgt", ignoreCase = true)
        }

    /** `META-INF/MANIFEST.MF`, the `.SF`, `.RSA`, `.DSA` and `.EC` files and the reserved `SIG-*` names, directly in `META-INF/`. */
    fun isV1SignatureFile(name: String): Boolean {
        val upper = name.uppercase()
        if (!upper.startsWith("META-INF/")) return false
        val rest = upper.removePrefix("META-INF/")
        if ('/' in rest) return false
        return rest == "MANIFEST.MF" || rest.startsWith("SIG-") || rest.endsWith(".SF") || rest.endsWith(".RSA") || rest.endsWith(".DSA") || rest.endsWith(".EC")
    }

    /**
     * Writes [output] from [source] and [addons]. [onProgress] gets the fraction done, 0 to 1;
     * [checkCancelled] is called between chunks and may throw to stop.
     */
    fun rewrite(
        source: File,
        output: File,
        addons: List<StagedAddon>,
        branding: Branding? = null,
        checkCancelled: () -> Unit = {},
        onProgress: (Double) -> Unit = {},
    ): RewriteReport {
        RawZipFile(source).use { zip -> if (zip.entries.none { it.name == INDEX_APK_ENTRY }) throw BuildException(NO_BUNDLE_SUPPORT) }
        val clash = addons.groupBy { it.apkEntryName }.filterValues { it.size > 1 }.keys
        if (clash.isNotEmpty()) throw ZipFormatException("two add-ons would be written to ${clash.first()}")

        // Hash first: the index needs every add-on's SHA-256 and the entry needs its CRC before its data.
        val digests = addons.associateWith { digestOf(it.file) { checkCancelled() } }
        val index = BundleIndex.render(
            addons.map { IndexLine(it.kind, it.fileName, digests.getValue(it).size, digests.getValue(it).sha256) },
        )
        val indexBytes = index.toByteArray(Charsets.UTF_8)

        // The resource table is rewritten whole, so it is read (inflated if need be) and edited before the copy starts.
        val branded =
            if (branding == null) {
                null
            } else {
                val (arsc, manifest) =
                    java.util.zip.ZipFile(source).use { z ->
                        val table = z.getEntry(RESOURCE_TABLE) ?: throw BrandingException("The app has no $RESOURCE_TABLE to rename or re-icon.")
                        val manifest = z.getEntry(MANIFEST) ?: throw BrandingException("The app has no $MANIFEST.")
                        z.getInputStream(table).use { it.readBytes() } to z.getInputStream(manifest).use { it.readBytes() }
                    }
                checkCancelled()
                ResourceBranding.apply(arsc, branding).also { ResourceBranding.checkLauncher(it.table, manifest) }
            }
        val extra = branded?.files.orEmpty()

        val dropped = ArrayList<String>()
        var copied = 0
        RawZipFile(source).use { zip ->
            val keep = zip.entries.filter { e ->
                if (isDropped(e.name)) {
                    dropped.add(e.name)
                    false
                } else {
                    // Replaced below, STORED and aligned. A copy branded before carries icons under ICON_DIR at the same
                    // paths a new branding writes, so those are replaced too; any other clash is still refused.
                    !(branded != null && (e.name == RESOURCE_TABLE || (e.name.startsWith("${BrandingRules.ICON_DIR}/") && e.name in extra)))
                }
            }
            val clashing = keep.firstOrNull { it.name in extra }
            if (clashing != null) throw ZipFormatException("the app already has ${clashing.name}")
            // One unit more than the bytes written, kept for closing the writer, so the copy never reaches 1.0 by
            // itself; that matters when the index is empty, as in a thin build.
            val total = keep.sumOf { it.compressedSize } + addons.sumOf { digests.getValue(it).size } + indexBytes.size +
                (branded?.table?.size ?: 0) + extra.values.sumOf { it.size } + 1
            var done = 0L
            val advance = { n: Int -> done += n; checkCancelled(); onProgress(done.toDouble() / total) }
            RawZipWriter(FileOutputStream(output)).use { writer ->
                for (entry in keep) {
                    writer.addRaw(entry) { sink -> zip.copyRaw(entry, sink, advance) }
                    copied++
                }
                for (addon in addons) {
                    val d = digests.getValue(addon)
                    writer.addStored(addon.apkEntryName, d.size, d.crc) { sink ->
                        addon.file.inputStream().use { input -> pump(input) { buf, n -> sink.write(buf, 0, n); advance(n) } }
                    }
                }
                if (branded != null) {
                    // Android 11 and later refuse an app whose resources.arsc is compressed or not 4-byte aligned;
                    // addStored does both (aligned to ZipAlignment.requiredFor).
                    writeStored(writer, RESOURCE_TABLE, branded.table, advance)
                    for ((path, bytes) in extra) writeStored(writer, path, bytes, advance)
                }
                val crc = java.util.zip.CRC32().apply { update(indexBytes) }.value
                writer.addStored(INDEX_APK_ENTRY, indexBytes.size.toLong(), crc) { sink -> sink.write(indexBytes) }
            }
            // Only now: the writer has finished the central directory, so a failure there is not reported as done.
            onProgress(1.0)
        }
        val added = addons.map { it.apkEntryName } + INDEX_APK_ENTRY + (if (branded != null) listOf(RESOURCE_TABLE) + extra.keys else emptyList())
        return RewriteReport(copied, dropped, added, index, branded?.report)
    }

    private fun writeStored(writer: RawZipWriter, name: String, bytes: ByteArray, advance: (Int) -> Unit) {
        val crc = java.util.zip.CRC32().apply { update(bytes) }.value
        writer.addStored(name, bytes.size.toLong(), crc) { sink ->
            sink.write(bytes)
            advance(bytes.size)
        }
    }
}
