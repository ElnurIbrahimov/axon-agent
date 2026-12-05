package me.rerere.rikkahub.di

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA round - guards the class of bug where a new DAO is declared on AppDatabase but never
 * provided in Koin: the graph only fails at RUNTIME, so unit tests stay green while the app
 * crashes at startup (happened with the two v37 derived-cache DAOs). Every
 * `abstract fun XxxDAO()` accessor must have a `get<AppDatabase>().xxxDAO()` provider
 * somewhere under di/.
 */
class DiDaoProvidersTest {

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
    fun `every AppDatabase dao accessor has a Koin provider`() {
        val dbSrc = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/AppDatabase.kt").readText().replace("\r\n", "\n")
        val diDir = repoFile("app/src/main/java/me/rerere/rikkahub/di")
        val moduleSrc = diDir.listFiles().orEmpty()
            .filter { it.extension == "kt" }
            .joinToString("\n") { it.readText().replace("\r\n", "\n") }

        // Accessor names are mixed-case across rounds (conversationDAO vs messageEmbeddingDao).
        val accessors = Regex("abstract fun (\\w+)\\(\\): (\\w*[Dd]a[oO])")
            .findAll(dbSrc)
            .map { it.groupValues[1] }
            .toList()

        assertTrue("no DAO accessors found - regex drifted", accessors.size >= 5)
        // Match both the short form `get<AppDatabase>().xDao()` and the fully-qualified
        // `get<me.rerere.rikkahub.data.db.AppDatabase>().xDao()` used in some modules.
        val missing = accessors.filterNot { moduleSrc.contains("AppDatabase>().$it()") }
        assertTrue("DAOs without a Koin provider: $missing", missing.isEmpty())
    }
}
