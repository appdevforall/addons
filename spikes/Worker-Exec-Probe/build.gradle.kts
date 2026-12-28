import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// ADFA-7281 spike 1. Throwaway: lives under spikes/, so `addons discover` never
// publishes it. Build with ../../gradlew assemblePluginDebug.

plugins {
    id("com.android.application")
    id("org.appdevforall.codeonthego.plugins.build")
}

pluginBuilder {
    pluginName = "worker-exec-probe"
}

android {
    namespace = "org.appdevforall.spikes.execprobe"
    compileSdk = 36
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "org.appdevforall.spikes.execprobe"
        minSdk = 28
        targetSdk = 36
        versionCode = 11
        versionName = "0.5.0"
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures { buildConfig = true }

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

dependencies {
    compileOnly(files("../../libs/plugin-api.jar"))
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.3.21")
}

// The probe is an *executable*, which AGP's CMake integration does not package, so it is
// compiled straight with the NDK's clang into the default jniLibs folder (gitignored).
// The lib*.so name is what makes the plugin manager extract it and mark it executable.
val ndkDir = androidComponents.sdkComponents.ndkDirectory
val probeSrc = layout.projectDirectory.file("src/main/cpp/exec_probe.c")
val probeOut = layout.projectDirectory.file("src/main/jniLibs/arm64-v8a/libcogo_exec_probe.so")

val probeBuildId = android.defaultConfig.versionName ?: "unknown"

val buildExecProbe by tasks.registering(Exec::class) {
    inputs.file(probeSrc)
    inputs.property("probeBuildId", probeBuildId)
    outputs.file(probeOut)
    doFirst {
        probeOut.asFile.parentFile.mkdirs()
        val host = if (System.getProperty("os.name").startsWith("Mac")) "darwin-x86_64" else "linux-x86_64"
        executable = ndkDir.get().file("toolchains/llvm/prebuilt/$host/bin/aarch64-linux-android28-clang").asFile.absolutePath
    }
    args(
        "-O2", "-Wall", "-Wextra", "-fPIE", "-pie",
        "-DPROBE_BUILD=\"$probeBuildId\"",
        "-Wl,-z,max-page-size=16384",
        "-o", probeOut.asFile.absolutePath, probeSrc.asFile.absolutePath,
    )
}

// Spike 3. The production llama.cpp libraries come straight from AI-Agent-Local's committed AAR,
// so the bench runs exactly what users run. Only the small bench core is compiled here, against
// the headers of the llama.cpp commit that AAR was built from (the AI-Agent-Local submodule:
// `git submodule update --init --depth 1 plugins/AI-Agent-Local/subprojects/llama.cpp`).
val jniLibsDir = layout.projectDirectory.dir("src/main/jniLibs/arm64-v8a")
val llamaAar = layout.projectDirectory.file("../../plugins/AI-Agent-Local/libs/v8/llama-v8-release.aar")
val llamaSrc = layout.projectDirectory.dir("../../plugins/AI-Agent-Local/subprojects/llama.cpp")
val benchDir = layout.projectDirectory.dir("src/main/cpp/bench")

val copyLlamaLibs by tasks.registering(Copy::class) {
    from(zipTree(llamaAar)) {
        include("jni/arm64-v8a/*.so")
        exclude("jni/arm64-v8a/libllama-android.so") // AI-Agent-Local's JNI layer, not needed here
        eachFile { path = name }
        includeEmptyDirs = false
    }
    into(jniLibsDir)
}

fun registerBenchBinary(taskName: String, output: String, extraArgs: List<String>, sources: List<String>) =
    tasks.register<Exec>(taskName) {
        dependsOn(copyLlamaLibs)
        inputs.files(sources.map { benchDir.file(it) }, benchDir.file("bench_core.h"))
        outputs.file(jniLibsDir.file(output))
        doFirst {
            check(llamaSrc.file("include/llama.h").asFile.isFile) {
                "llama.cpp headers missing: run git submodule update --init --depth 1 plugins/AI-Agent-Local/subprojects/llama.cpp"
            }
            val host = if (System.getProperty("os.name").startsWith("Mac")) "darwin-x86_64" else "linux-x86_64"
            executable = ndkDir.get().file("toolchains/llvm/prebuilt/$host/bin/aarch64-linux-android28-clang++").asFile.absolutePath
        }
        args(
            listOf("-O2", "-std=c++17", "-Wall", "-Wextra") + extraArgs +
                sources.map { benchDir.file(it).asFile.absolutePath } +
                listOf(
                    "-I${llamaSrc.dir("include").asFile}", "-I${llamaSrc.dir("ggml/include").asFile}",
                    "-Wl,-z,max-page-size=16384", "-static-libstdc++",
                    "-L${jniLibsDir.asFile}", "-lllama", "-lggml", "-lggml-base",
                    "-o", jniLibsDir.file(output).asFile.absolutePath,
                ),
        )
    }

val buildBenchWorker = registerBenchBinary(
    "buildBenchWorker", "libcogo_bench_worker.so",
    listOf("-fPIE", "-pie", "-Wl,-rpath,\$ORIGIN"), listOf("bench_core.cpp", "bench_worker.cpp"),
)
val buildBenchJni = registerBenchBinary(
    "buildBenchJni", "libcogo_bench_jni.so",
    listOf("-fPIC", "-shared"), listOf("bench_core.cpp", "bench_jni.cpp"),
)

// Spike 5. GGML_OPENMP only affects the CPU backend, so only those four libraries are rebuilt, with
// llama-impl's NDK, CMake version and flags. They get their own file names (the production ones ship too).
val cpuVariants = listOf("8.0_1", "8.2_1", "8.2_2", "8.6_1")
val noOmpDir = layout.buildDirectory.dir("noomp")
val sdkDir = androidComponents.sdkComponents.sdkDirectory
val llamaNdk = "27.0.12077973"

val configureNoOmpCpu by tasks.registering(Exec::class) {
    inputs.property("ndk", llamaNdk)
    inputs.file(llamaSrc.file("ggml/CMakeLists.txt"))
    outputs.file(noOmpDir.map { it.file("build.ninja") })
    doFirst {
        val cmakeBin = sdkDir.get().dir("cmake/3.22.1/bin")
        executable = cmakeBin.file("cmake").asFile.absolutePath
        args(
            "-S", llamaSrc.asFile, "-B", noOmpDir.get().asFile, "-G", "Ninja",
            "-DCMAKE_MAKE_PROGRAM=${cmakeBin.file("ninja")}",
            "-DCMAKE_TOOLCHAIN_FILE=${sdkDir.get().file("ndk/$llamaNdk/build/cmake/android.toolchain.cmake")}",
            "-DANDROID_ABI=arm64-v8a", "-DANDROID_PLATFORM=android-33",
            "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON", "-DCMAKE_BUILD_TYPE=Release",
            "-DLLAMA_CURL=OFF", "-DLLAMA_BUILD_TESTS=OFF", "-DLLAMA_BUILD_TOOLS=OFF", "-DLLAMA_BUILD_EXAMPLES=OFF",
            "-DLLAMA_BUILD_SERVER=OFF", "-DGGML_LLAMAFILE=OFF", "-DBUILD_SHARED_LIBS=ON",
            "-DGGML_BACKEND_DL=ON", "-DGGML_CPU_ALL_VARIANTS=ON",
            "-DGGML_OPENMP=OFF",
        )
    }
}

val compileNoOmpCpu by tasks.registering(Exec::class) {
    dependsOn(configureNoOmpCpu)
    inputs.dir(llamaSrc.dir("ggml/src"))
    outputs.files(cpuVariants.map { v -> noOmpDir.map { it.file("bin/libggml-cpu-android_armv$v.so") } })
    doFirst {
        executable = sdkDir.get().file("cmake/3.22.1/bin/cmake").asFile.absolutePath
        args(listOf("--build", noOmpDir.get().asFile.absolutePath, "--target") + cpuVariants.map { "ggml-cpu-android_armv$it" })
    }
}

val copyNoOmpCpu by tasks.registering(Copy::class) {
    dependsOn(compileNoOmpCpu)
    from(noOmpDir.map { it.dir("bin") }) { include("libggml-cpu-android_armv*.so") }
    rename("libggml-cpu-(.*)", "libggml-cpu-noomp-$1")
    into(jniLibsDir)
}

tasks.named("preBuild") { dependsOn(buildExecProbe, buildBenchWorker, buildBenchJni, copyNoOmpCpu) }

tasks.matching {
    it.name.contains("checkDebugAarMetadata") || it.name.contains("checkReleaseAarMetadata")
}.configureEach {
    enabled = false
}
