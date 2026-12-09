plugins {
    // deep-10 10-F12 - shared convention plugin (compileSdk/minSdk/JVM-17); this module
    // adds only its native (NDK/CMake) configuration on top, like :workspace.
    id("rikkahub.android.library")
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "me.rerere.llamacpp"

    defaultConfig {
        ndk {
            // deep-10 10-F13 - single source of truth (gradle.properties).
            abiFilters += providers.gradleProperty("rikkahub.abiFilters").get().split(",")
        }

        externalNativeBuild {
            cmake {
                // C++17 and RTTI/exceptions are required: common links nlohmann/json
                // and a Jinja implementation, both of which throw.
                cppFlags += listOf("-std=c++17", "-fexceptions", "-frtti")
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DLLAMAJNI_ENABLE_OPENCL=OFF",
                    // Audit 2026-10-18 P1.2.1 - the old single-arch build passed
                    // -DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+i8mm+fp16. That defines
                    // __ARM_FEATURE_MATMUL_INT8 at COMPILE time, so ggml selected the i8mm
                    // kernels unconditionally and every arm64 SoC without i8mm (Cortex-
                    // A53/A55/A76/A78: Snapdragon 6xx/7xx, most Dimensity, Tensor G1/G2)
                    // died with SIGILL on the first quantized matmul. The vendored ggml
                    // supports Android runtime dispatch instead: build one CPU backend per
                    // feature tier and let the loader dlopen the best one the current cores
                    // advertise (android_armv8.0_1 -> armv9.2). ALL_VARIANTS and
                    // CPU_ARM_ARCH are mutually exclusive by ggml's own CMake check.
                    "-DGGML_CPU_ALL_VARIANTS=ON",
                    "-DGGML_BACKEND_DL=ON",
                    // Never tune for the build machine: the variants above are the only CPU
                    // selection. Spelled out rather than left to ggml's default, so the APK
                    // cannot depend on the machine that built it.
                    "-DGGML_NATIVE=OFF",
                    // Optimised in every variant. AGP configures debuggable variants with
                    // CMAKE_BUILD_TYPE=Debug (unoptimised), which left llama.cpp's kernels
                    // slow in debug APKs and in the instrumented tests. These arguments come
                    // after AGP's own on the CMake command line, so this one wins. Release
                    // variants already build RelWithDebInfo, so for them nothing changes, and
                    // debug builds still carry debug info. See docs/references/native-deps.md.
                    "-DCMAKE_BUILD_TYPE=RelWithDebInfo",
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        // llama.cpp ships its own copies for tooling; keep only ours.
        jniLibs.pickFirsts += "**/libc++_shared.so"
        // Extract native libraries at install time in this module's own test APK, as :app
        // does for the shipped one. ggml registers its CPU backend by listing
        // applicationInfo.nativeLibraryDir for libggml-cpu-*.so (LlamaCppJni.loadBackends),
        // and a library left inside the APK (the default from minSdk 23) is not in that
        // directory, so the instrumented tests would find no backend.
        jniLibs.useLegacyPackaging = true
    }
}

/**
 * Writes one third-party notice into a generated assets folder, as licenses/<assetName>: a short
 * header naming what it covers, the upstream LICENSE byte for byte, then any upstream NOTICE file
 * (Apache-2.0 section 4(d)). Read from the pinned submodule at build time, so the text can never
 * drift from the code it covers; a missing LICENSE (submodule not checked out) fails the build
 * rather than shipping an APK without it.
 */
abstract class SubmoduleNoticeTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val licenseFile: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val noticeFiles: ConfigurableFileCollection

    @get:Input
    abstract val header: Property<String>

    @get:Input
    abstract val assetName: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun write() {
        val licenses = outputDir.get().dir("licenses").asFile
        licenses.deleteRecursively()
        licenses.mkdirs()
        // Written straight to the file: a qualified java.io name would not compile here, because
        // in a build script `java` is the project's java extension, not the package.
        licenses.resolve(assetName.get()).outputStream().use { out ->
            out.write("${header.get()}\n\n".toByteArray(Charsets.UTF_8))
            out.write(licenseFile.get().asFile.readBytes())
            noticeFiles.files.filter { it.isFile }.forEach { notice ->
                out.write("\n\n---- ${notice.name} ----\n\n".toByteArray(Charsets.UTF_8))
                out.write(notice.readBytes())
            }
        }
    }
}

/**
 * Writes the notice for code llama.cpp vendors, as licenses/<assetName>: a header naming it, every
 * copyright line the vendored file itself states (so they belong to the exact copy compiled in,
 * read from the pinned submodule at build time), then the licence text. A vendored file without a
 * copyright line fails the build rather than shipping a notice that lacks one.
 */
abstract class VendoredCopyrightNoticeTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val licenseText: RegularFileProperty

    @get:Input
    abstract val header: Property<String>

    @get:Input
    abstract val assetName: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun write() {
        val source = sourceFile.get().asFile
        // A holder line reads "Copyright (c) ..." or carries an SPDX-FileCopyrightText tag; only
        // lines that start with one count, so licence prose ("The above copyright notice ...") and
        // code never do. An amalgamated header repeats its own holder per part: kept once each.
        val stated = source.useLines { lines ->
            lines.map { it.trim().trimStart('/', '*', '#').trim() }
                .filter { line ->
                    line.startsWith("Copyright", ignoreCase = true) ||
                        line.startsWith("SPDX-FileCopyrightText:") ||
                        line.startsWith("SPDX-License-Identifier:")
                }
                .distinct()
                .toList()
        }
        val holders = stated.filterNot { it.startsWith("SPDX-License-Identifier:") }
        check(holders.isNotEmpty()) { "no copyright line in $source: the notice would ship without one" }
        val licences = stated.filter { it.startsWith("SPDX-License-Identifier:") }
            .map { it.removePrefix("SPDX-License-Identifier:").trim() }
            .distinct()
        val licenses = outputDir.get().dir("licenses").asFile
        licenses.deleteRecursively()
        licenses.mkdirs()
        licenses.resolve(assetName.get()).outputStream().use { out ->
            out.write("${header.get()}\n\n".toByteArray(Charsets.UTF_8))
            out.write("Copyright, as the vendored ${source.name} states it:\n".toByteArray(Charsets.UTF_8))
            out.write((holders.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8))
            if (licences.isNotEmpty()) {
                out.write("Licences the file declares (SPDX): ${licences.joinToString(", ")}\n".toByteArray(Charsets.UTF_8))
            }
            out.write("\n".toByteArray(Charsets.UTF_8))
            out.write(licenseText.get().asFile.readBytes())
        }
    }
}

// llama.cpp's own licence ships in the APK next to the app's other notices (assets/licenses/),
// merged in from this library's assets, and so do the notices of the code it vendors.
androidComponents {
    onVariants { variant ->
        val notice = tasks.register<SubmoduleNoticeTask>(
            "generate${variant.name.replaceFirstChar { it.uppercaseChar() }}ThirdPartyNotice",
        ) {
            licenseFile.set(layout.projectDirectory.file("native/llama.cpp/LICENSE"))
            assetName.set("llama.cpp-MIT.txt")
            header.set(
                "llama.cpp and ggml (https://github.com/ggml-org/llama.cpp), compiled into this " +
                    "app's native libraries from the llama-cpp/native/llama.cpp submodule. " +
                    "Licence: MIT. The text below is that submodule's LICENSE, copied at build " +
                    "time. The nlohmann/json and cpp-httplib code llama.cpp vendors has its own " +
                    "notices: nlohmann-json-MIT.txt and cpp-httplib-MIT.txt.",
            )
        }
        variant.sources.assets?.addGeneratedSourceDirectory(notice, SubmoduleNoticeTask::outputDir)

        // nlohmann/json and cpp-httplib, as llama.cpp vendors them (compiled into its common
        // library): their copyright lines are copied from the vendored files themselves.
        val vendored = listOf(
            Triple(
                "NlohmannJson",
                "nlohmann-json-MIT.txt" to "native/llama.cpp/vendor/nlohmann/json.hpp",
                "JSON for Modern C++ (nlohmann/json, https://github.com/nlohmann/json), built into this " +
                    "app's native libraries as part of llama.cpp's common library, from the copy " +
                    "llama.cpp vendors (vendor/nlohmann/json.hpp) at the commit the " +
                    "llama-cpp/native/llama.cpp submodule pins. Licence: MIT.",
            ),
            Triple(
                "CppHttplib",
                "cpp-httplib-MIT.txt" to "native/llama.cpp/vendor/cpp-httplib/httplib.h",
                "cpp-httplib (https://github.com/yhirose/cpp-httplib), built into this app's native " +
                    "libraries as part of llama.cpp's common library, from the copy llama.cpp vendors " +
                    "(vendor/cpp-httplib/) at the commit the llama-cpp/native/llama.cpp submodule " +
                    "pins. Licence: MIT.",
            ),
        )
        vendored.forEach { (name, files, text) ->
            val vendoredNotice = tasks.register<VendoredCopyrightNoticeTask>(
                "generate${variant.name.replaceFirstChar { it.uppercaseChar() }}${name}Notice",
            ) {
                sourceFile.set(layout.projectDirectory.file(files.second))
                licenseText.set(layout.projectDirectory.file("notices/MIT.txt"))
                assetName.set(files.first)
                header.set(text)
            }
            variant.sources.assets?.addGeneratedSourceDirectory(vendoredNotice, VendoredCopyrightNoticeTask::outputDir)
        }
    }
}

dependencies {
    implementation(project(":ai"))
    implementation(project(":local-llm"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    // Real org.json impl for JVM unit tests: the stub android.jar throws "not mocked" on
    // every JSONObject call, and ChatRequestMapper builds its request with org.json to
    // keep one JSON object model in that file.
    testImplementation(libs.json)
    // Virtual time for the heartbeat tests: a 15-second tick runs in no real time.
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
