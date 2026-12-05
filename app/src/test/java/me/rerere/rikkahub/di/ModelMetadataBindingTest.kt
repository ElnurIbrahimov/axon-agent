package me.rerere.rikkahub.di

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Full-protocol follow-up - guards the class of bug where a dependency is registered under its
 * CONCRETE type while the consumer resolves the INTERFACE. Koin binds only the type you declare,
 * so `single { Impl() }` does NOT satisfy a `client = get()` whose parameter type is the
 * interface. Live crash (Settings -> Model, 2026-10-03): NoDefinitionFoundException for
 * ModelMetadataSource while constructing ModelMetadataStore; the guarded startup refresh was
 * also silently failing for the same reason. Scanned at source level because the real graph
 * needs an Android context.
 */
class ModelMetadataBindingTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from ${System.getProperty("user.dir")}")
    }

    @Test
    fun `ModelMetadataStore's client resolves the interface it declares`() {
        val storeSrc = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/metadata/ModelMetadataStore.kt").readText().replace("\r\n", "\n")
        val diDir = repoFile("app/src/main/java/me/rerere/rikkahub/di")
        val moduleSrc = diDir.listFiles().orEmpty()
            .filter { it.extension == "kt" }
            .joinToString("\n") { it.readText().replace("\r\n", "\n") }

        // The constructor param is the interface...
        assertTrue(
            "ModelMetadataStore must keep the ModelMetadataSource seam",
            storeSrc.contains("ModelMetadataSource"),
        )
        // ...so the graph must bind THAT interface, not only the concrete client.
        assertTrue(
            "no Koin definition for ModelMetadataSource: registering only ModelsDevClient makes " +
                "Settings -> Model crash with NoDefinitionFoundException",
            moduleSrc.contains("single<ModelMetadataSource>"),
        )
    }
}
