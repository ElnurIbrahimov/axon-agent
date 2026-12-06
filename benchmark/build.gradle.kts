plugins {
    alias(libs.plugins.android.test)
}

/**
 * I7.2 - macrobenchmark module. Drives the :app "benchmark" build type (release-like,
 * non-debuggable, minified, profileable) so numbers and profiles map to shipped code.
 *
 * Run on a device/emulator:
 *   ./gradlew :benchmark:connectedBenchmarkAndroidTest
 * Single class:
 *   ./gradlew :benchmark:connectedBenchmarkAndroidTest \
 *       -Pandroid.testInstrumentationRunnerArguments.class=me.rerere.rikkahub.benchmark.StartupBenchmark
 *
 * Deliberately NOT using the androidx.baselineprofile plugin (1.5.0-rc02 vs AGP 9.3.1 is
 * unverified): the BaselineProfileGenerator test below produces the profile and the
 * generated file is copied into app/src/main/baselineProfiles/ by hand (documented in
 * docs/references/startup-baseline.md).
 */
android {
    namespace = "me.rerere.rikkahub.benchmark"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
        targetSdk = 37
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // :app has a "distribution" dimension (full/foss) that this module does not declare, so
        // without this the target variant is ambiguous. TARGET_PACKAGE ("excp.rikkahub.benchmark")
        // is the full flavor's benchmark package; foss would install as excp.rikkahub.foss.benchmark.
        missingDimensionStrategy("distribution", "full")
    }

    buildTypes {
        create("benchmark") {
            isDebuggable = false
            matchingFallbacks += listOf("release")
            // The test APK must be signed to install; its signature is independent of the
            // target app's (debug key is the standard choice for benchmark tooling).
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    // com.android.test drives the target app directly.
    targetProjectPath = ":app"
    experimentalProperties["android.experimental.self-instrumenting"] = true

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents {
    beforeVariants(selector().all()) { variant ->
        variant.enable = variant.buildType == "benchmark"
    }
}

dependencies {
    implementation(libs.androidx.benchmark.macro.junit4)
    implementation(libs.androidx.junit)
    implementation(libs.androidx.uiautomator)
}
