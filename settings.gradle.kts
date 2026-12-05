pluginManagement {
    includeBuild("build-logic")

    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Ten-lens L13-02 - scope JitPack to the groups actually consumed from it: an
        // unfiltered repository can silently serve unrelated coordinates and widens the
        // build-on-demand third-party surface. Keep in sync with libs.versions.toml
        // (io.github.* artifacts there resolve from Maven Central; add a group here only
        // when a coordinate genuinely lives on JitPack).
        maven("https://jitpack.io") {
            content {
                includeGroupByRegex("com\\.github\\.rikkahub.*")
                includeGroupByRegex("com\\.github\\.yalantis.*")
                // termux-app's terminal-view is served by JitPack under its own group
                // (the content filter above made every resolution fail without it).
                includeGroupByRegex("com\\.termux.*")
                // insurance only - resolved from Central first when present there
                includeGroupByRegex("io\\.github\\.petterpx.*")
            }
        }
    }
}

rootProject.name = "axon-agent"
include(":app")
include(":highlight")
include(":ai")
include(":local-llm")
include(":llama-cpp")
include(":search")
include(":speech")
include(":common")
include(":document")
include(":web")
include(":material3")
include(":workspace")
include(":videogen")
include(":oauth")
include(":benchmark")
