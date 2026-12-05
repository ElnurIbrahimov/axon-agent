// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.android.test) apply false
}

// improve-10 M56 - run the JVM suites with a small fork pool so the gate's test stage stops
// being serial. Audit 2026-10-18 P2.2.3 - fixed at 2 instead of reading
// Runtime.availableProcessors() at configuration time (a configuration-cache input that
// changed cacheability across machines); override with RIKKAHUB_TEST_FORKS when a beefier
// CI host wants more.
subprojects {
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        maxParallelForks = providers.environmentVariable("RIKKAHUB_TEST_FORKS")
            .map { it.toIntOrNull()?.coerceIn(1, 8) ?: 2 }
            .getOrElse(2)
        // Gradle's default 512 MB per fork ran out during the full Robolectric suite (2026-12-04).
        maxHeapSize = "1536m"
    }
}
