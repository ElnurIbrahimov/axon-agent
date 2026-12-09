plugins {
    // deep-10 10-F12 - shared convention plugin (compileSdk/minSdk/JVM-17); this module
    // adds only its own runtime/NDK configuration on top.
    id("rikkahub.android.library")
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "me.rerere.locallm"
    defaultConfig {
        // Single source of truth for the runtime's SDK version. LocalRuntimePreferences
        // compares this against the version its persisted accelerator / vision / crash
        // decisions were made under, and invalidates them when the dependency moves.
        // Generated from the version catalog so the two can never drift apart.
        buildConfigField(
            "String",
            "LITERTLM_SDK_VERSION",
            "\"${libs.versions.litertlm.get()}\"",
        )
    }
    buildFeatures {
        buildConfig = true
    }
    testOptions {
        // Return default values (null / 0 / false) for Android framework calls in JVM unit
        // tests instead of throwing "not mocked" exceptions. Required because production
        // code (e.g. LiteRtToolPrefix) calls android.util.Log which isn't available on JVM.
        unitTests.isReturnDefaultValues = true
    }
    packaging {
        // Extract native libraries at install time in this module's own test APK, as :app does
        // for the shipped one (in a library, this block reaches only the test APK; :app's own
        // packaging decides the app's). The LiteRT-LM runtime then sees the same layout as in
        // the app, where Backend.NPU, for one, is handed applicationInfo.nativeLibraryDir to load
        // its libraries from, and a library left inside the APK is not in that directory.
        jniLibs.useLegacyPackaging = true
    }
}

kotlin {
    compilerOptions {
        optIn.add("kotlin.uuid.ExperimentalUuidApi")
        optIn.add("kotlin.time.ExperimentalTime")
    }
}

dependencies {
    api(project(":ai"))
    // Refinement pass 2026-10-21 - shared sha256 (catalog verification) lives in :common.
    implementation(project(":common"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.okhttp)
    // LiteRT-LM runtime: loads .litertlm model files produced by the LiteRT-LM toolchain.
    //
    // We track the latest published release rather than mirroring Google AI Edge Gallery's
    // pin. The version is in the catalog; a bump automatically invalidates the persisted
    // accelerator / vision-unavailable / crash-recovery decisions (see
    // LocalRuntimePreferences.maybeInvalidateOnSdkUpgrade) so a new runtime always gets a
    // fresh probe instead of inheriting a workaround for a bug it may have fixed.
    //
    // A bump is API-safe but not automatically runtime-safe: 0.12.0 once native-SIGSEGV'd
    // inside liblitertlm_jni.so during vision-encoder init on Adreno-class devices. Always
    // load a multimodal model on a real device before shipping a bump.
    implementation(libs.litertlm.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
