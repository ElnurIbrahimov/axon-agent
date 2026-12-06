plugins {
    id("rikkahub.android.library.compose")
}

android {
    namespace = "me.rerere.material3"
    sourceSets {
        named("main") {
            kotlin.directories.add("$projectDir/material-color-utilities/kotlin")
        }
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

// Material Color Utilities' licence (and NOTICE, if upstream has one) ships in the APK next to the
// app's other notices (assets/licenses/), merged in from this library's assets.
androidComponents {
    onVariants { variant ->
        val notice = tasks.register<SubmoduleNoticeTask>(
            "generate${variant.name.replaceFirstChar { it.uppercaseChar() }}ThirdPartyNotice",
        ) {
            licenseFile.set(layout.projectDirectory.file("material-color-utilities/LICENSE"))
            noticeFiles.from(layout.projectDirectory.file("material-color-utilities/NOTICE"))
            assetName.set("material-color-utilities-Apache-2.0.txt")
            header.set(
                "Material Color Utilities (https://github.com/material-foundation/" +
                    "material-color-utilities), whose Kotlin sources are compiled into this app " +
                    "from the material3/material-color-utilities submodule. Licence: Apache-2.0. " +
                    "The text below is that submodule's LICENSE, copied at build time.",
            )
        }
        variant.sources.assets?.addGeneratedSourceDirectory(notice, SubmoduleNoticeTask::outputDir)
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.material3)
    testImplementation(libs.junit)
    // deep-10 C36 follow-up - the module's androidTest stub imports
    // androidx.test.platform/ext.junit; the dependencies were never declared because
    // nothing compiled this source set until verify.sh gained the androidTest compile
    // stage. Mirrors :web.
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
