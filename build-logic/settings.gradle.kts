pluginManagement {
    repositories {
        // `kotlin-dsl` (org.gradle.kotlin.kotlin-dsl -> org.gradle.kotlin:gradle-kotlin-dsl-plugins)
        // is published only to the Gradle Plugin Portal, yet this block used to ask Google Maven
        // and Maven Central for it first. Each of those requests can time out or be answered with
        // a 429/5xx; Gradle retries such an error, then disables that repository for the rest of
        // the build, and whatever only it serves fails. Gradle's own groups now go to the portal
        // and nowhere else; the plain portal at the end serves what it did before.
        exclusiveContent {
            forRepository { gradlePluginPortal() }
            filter { includeGroupAndSubgroups("org.gradle") }
        }
        // Same filter as the root settings: Google Maven is only asked for Google's groups.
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

dependencyResolutionManagement {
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
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "build-logic"
