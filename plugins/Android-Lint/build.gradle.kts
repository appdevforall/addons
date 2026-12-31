import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.time.LocalDateTime
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    id("com.android.application")
    id("org.appdevforall.codeonthego.plugins.build")
}

pluginBuilder {
    pluginName = "android-lint"
}

android {
    namespace = "org.appdevforall.androidlint"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.appdevforall.androidlint"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    androidResources {
        noCompress += "xz"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

/**
 * Packs lint's libraries into two assets: `lint-libraries.zip.xz`, a zip in Maven layout, and
 * `lint-libraries.txt`, one "<size> <path>" line per file in it.
 *
 * Each jar is stored without compression before xz packs the whole: 44 MB instead of 107 MB.
 * LintInstaller compresses the jars again on the phone.
 */
abstract class PackLint : DefaultTask() {
    /** "<sha256>  <path in a Maven repository>" for each file. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val checksums: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val libraries: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val assets: DirectoryProperty

    @TaskAction
    fun pack() {
        val downloaded = libraries.files.associateBy { it.name }
        val index = StringBuilder()
        val out = assets.get().asFile.apply { mkdirs() }
        ZipOutputStream(XZOutputStream(File(out, "lint-libraries.zip.xz").outputStream().buffered(), LZMA2Options(6))).use { zip ->
            zip.setMethod(ZipOutputStream.STORED)
            checksums.get().asFile.forEachLine { line ->
                val (sha256, path) = line.split("  ")
                val file = downloaded.getValue(path.substringAfterLast('/'))
                check(sha256Of(file) == sha256) { "$path is not the file that lint-libraries.sha256 names" }
                val plain = if (file.extension == "jar") stored(file) else file
                zip.addStored(path, plain)
                index.append("${plain.length()} $path\n")
            }
        }
        File(out, "lint-libraries.txt").writeText(index.toString())
    }

    private fun stored(jar: File): File {
        val copy = File(temporaryDir, jar.name)
        ZipFile(jar).use { input ->
            ZipOutputStream(copy.outputStream().buffered()).use { output ->
                output.setMethod(ZipOutputStream.STORED)
                input.entries().asSequence().filterNot { it.isDirectory }.forEach { entry ->
                    output.addStored(entry.name, entry.size, entry.crc) { input.getInputStream(entry).use { bytes -> bytes.copyTo(it) } }
                }
            }
        }
        return copy
    }

    private fun ZipOutputStream.addStored(name: String, file: File) {
        val crc = CRC32()
        file.forEachBlock { bytes, count -> crc.update(bytes, 0, count) }
        addStored(name, file.length(), crc.value) { file.inputStream().use { bytes -> bytes.copyTo(it) } }
    }

    // A fixed time, so two builds of one commit give the same archive. setTimeLocal, unlike
    // setTime, does not depend on the build machine's time zone.
    private fun ZipOutputStream.addStored(name: String, size: Long, crc: Long, write: (OutputStream) -> Unit) {
        putNextEntry(
            ZipEntry(name).also {
                it.size = size
                it.crc = crc
                it.timeLocal = LocalDateTime.of(1980, 1, 1, 0, 0)
            },
        )
        write(this)
        closeEntry()
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.forEachBlock { bytes, count -> digest.update(bytes, 0, count) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

val lintChecksums = layout.projectDirectory.file("lint-libraries.sha256")
val lintLibraries = configurations.create("lintLibraries") { isTransitive = false }

val packLint = tasks.register<PackLint>("packLint") {
    checksums.set(lintChecksums)
    libraries.from(lintLibraries)
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(packLint, PackLint::assets)
    }
}

dependencies {
    // com/example/lib/1.0/lib-1.0.jar -> com.example:lib:1.0@jar
    lintChecksums.asFile.forEachLine { line ->
        val parts = line.substringAfter("  ").split('/')
        val (artifact, version) = parts.takeLast(3)
        lintLibraries("${parts.dropLast(3).joinToString(".")}:$artifact:$version@${parts.last().substringAfterLast('.')}")
    }

    // The IDE provides the plugin API at runtime.
    compileOnly(files("../../libs/plugin-api.jar"))

    implementation("androidx.fragment:fragment-ktx:1.8.8")
    implementation("com.google.android.material:material:1.10.0")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.3.21")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation(files("../../libs/plugin-api.jar"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.tukaani:xz:1.10")
}

// The application-as-library packaging trips these checks; see plugins/README.md.
tasks.matching {
    it.name.contains("checkDebugAarMetadata") ||
        it.name.contains("checkReleaseAarMetadata")
}.configureEach {
    enabled = false
}
