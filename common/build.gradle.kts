import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("rikkahub.android.library")
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "me.rerere.common"
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions.optIn.add("kotlin.uuid.ExperimentalUuidApi")
        compilerOptions.optIn.add("kotlin.time.ExperimentalTime")
        // Audit 2026-10-21 - the warnings-as-errors pilot now covers :common test code too
        // (the module compiles warning-free today, so this is a real ratchet, not a chore).
        if (name.contains("UnitTest") || name.contains("AndroidTest")) {
            compilerOptions.allWarningsAsErrors.set(true)
        }
    }
}

dependencies {
    // Audit 2026-10-18 P2.1.2 - dependency leaks: these libraries are implementation
    // details of :common, not part of its public API. Exposing them via api() made every
    // consumer compile against them accidentally (and silently coupled the graph);
    // consumers that genuinely import them declare the dependency themselves.
    // okhttp
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)
    implementation(libs.okhttp.logging)

    // kotlinx
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.datetime)

    // apache commons
    implementation(libs.commons.text)

    // floating
    // https://github.com/Petterpx/FloatingX
    implementation(libs.floatingx)
    implementation(libs.floatingx.compose)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)

    // quickjs
    implementation(libs.quickjs)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
