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
    }
}

dependencies {
    implementation(project(":ai"))
    implementation(project(":local-llm"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    // Real org.json impl for JVM unit tests: the stub android.jar throws "not mocked" on
    // every JSONObject call, and ChatRequestMapper builds its request with org.json to
    // keep one JSON object model in that file.
    testImplementation(libs.json)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
