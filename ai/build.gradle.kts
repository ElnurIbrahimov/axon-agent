import org.gradle.api.tasks.testing.Test
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("rikkahub.android.library.compose")
    alias(libs.plugins.kotlin.serialization)
    jacoco
}

android {
    namespace = "me.rerere.ai"

    defaultConfig {
//        externalNativeBuild {
//            cmake {
//                cppFlags += listOf("-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
//                abiFilters += listOf("arm64-v8a", "x86_64")
//            }
//        }
    }

//    externalNativeBuild {
//        cmake {
//            path = file("src/main/cpp/CMakeLists.txt")
//            version = "3.22.1"
//        }
//    }
    testOptions {
        // Return default values for Android framework calls in JVM unit tests instead of
        // throwing "not mocked". The provider parse paths log through android.util.Log, so
        // without this any test that decodes a real response payload dies in Log.i rather
        // than on its own assertion. Same reason and same setting as :local-llm.
        unitTests.isReturnDefaultValues = true
    }
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions.optIn.add("kotlin.uuid.ExperimentalUuidApi")
        compilerOptions.optIn.add("kotlin.time.ExperimentalTime")
        // Audit 2026-10-18 P2.4.3 - test compilation is warning-free; the pilot starts with
        // :ai so a new test warning fails this module's gate (not the whole repo yet).
        if (name.contains("UnitTest") || name.contains("AndroidTest")) {
            compilerOptions.allWarningsAsErrors.set(true)
        }
    }
}

// Audit 2026-10-18 P2.4.5 - line-coverage report for :ai unit tests. AGP 9 removed
// testOptions.enableUnitTestCoverage, so the JaCoCo agent is attached to the plain Test
// tasks directly (this also keeps the task independent of variant names).
tasks.withType<Test>().configureEach {
    extensions.configure<JacocoTaskExtension> {
        isEnabled = true
        destinationFile = layout.buildDirectory.file("jacoco/${name}.exec").get().asFile
    }
}

tasks.register<JacocoReport>("jacocoTestReport") {
    dependsOn("testDebugUnitTest")
    reports {
        // tools/coverage-check.mjs reads the XML only.
        xml.required.set(true)
        html.required.set(false)
    }
    classDirectories.setFrom(
        // AGP 9 built-in Kotlin emits here (tmp/kotlin-classes/debug is the old AGP layout).
        fileTree(layout.buildDirectory.dir("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes")) {
            exclude("**/R.class", "**/R\$*.class", "**/BuildConfig.*", "**/Manifest*.*")
        },
    )
    sourceDirectories.setFrom(files("src/main/java"))
    executionData.setFrom(
        fileTree(layout.buildDirectory) { include("jacoco/*.exec") },
    )
}

dependencies {
    implementation(project(":common"))

    // Compose
    implementation(libs.androidx.core.ktx)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.material3)

    // okhttp
    api(libs.okhttp)
    api(libs.okhttp.sse)
    api(libs.okhttp.logging)

    // Audit 2026-10-18 P2.1.2 - direct dependency: this module formats/case-converts text
    // with commons-text, it used to compile only because :common leaked it via api().
    implementation(libs.commons.text)

    // ML Kit GenAI (AICore / Gemini Nano on-device).
    // Only loads runtime native code on GenAI-capable devices; on others
    // checkStatus() returns UNAVAILABLE and the provider self-disables.
    api(libs.genai.prompt)

    // kotlinx
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.datetime)

    // tests
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
