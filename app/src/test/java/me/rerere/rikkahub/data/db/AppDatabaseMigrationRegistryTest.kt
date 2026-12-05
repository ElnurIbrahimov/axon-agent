package me.rerere.rikkahub.data.db

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.1.2 - the wiring around the migration chain that running it cannot show: the
 * shared spec list must match AppDatabase's annotation, the production factory must consume the
 * shared migration list, and the instrumented v1 chain test must stay in the nightly sweep. The
 * chain itself (v31 -> latest, with real rows) runs on the JVM in MigrationChainRobolectricTest,
 * which also checks the version constants.
 */
class AppDatabaseMigrationRegistryTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun appDatabaseText() =
        repoFile("app/src/main/java/me/rerere/rikkahub/data/db/AppDatabase.kt").readText().replace("\r\n", "\n")

    @Test
    fun `every auto-migration spec is instantiated in the shared list`() {
        val specs = Regex("""spec = (Migration_\d+_\d+)::class""")
            .findAll(appDatabaseText())
            .map { it.groupValues[1] }
            .toSet()
        val provided = AUTO_MIGRATION_SPECS.map { it::class.simpleName }.toSet()
        assertEquals("spec classes in AppDatabase vs AUTO_MIGRATION_SPECS", specs, provided)
    }

    @Test
    fun `the factory and the chain test share one migration list`() {
        val factory = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/AppDatabaseFactory.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "production factory must add the shared manual migrations",
            factory.contains(".addMigrations(*MANUAL_MIGRATIONS.toTypedArray())"),
        )
        assertTrue("manual list is not empty", MANUAL_MIGRATIONS.isNotEmpty())

        val chainTest = repoFile(
            "app/src/androidTest/java/me/rerere/rikkahub/data/db/migrations/MigrationChainTest.kt",
        )
        assertTrue("full-chain instrumented test exists", chainTest.isFile)
        val text = chainTest.readText().replace("\r\n", "\n")
        assertTrue("chain test starts at v1", text.contains("createDatabase(testDb, 1)"))
        assertTrue("chain test validates to latest", text.contains("LATEST_SCHEMA_VERSION"))
        assertTrue("chain test uses the shared migration list", text.contains("*MANUAL_MIGRATIONS.toTypedArray()"))
        assertTrue("chain test uses the shared spec list", text.contains("AUTO_MIGRATION_SPECS"))

        val instrumented = repoFile("tools/verify-instrumented.sh").readText().replace("\r\n", "\n")
        assertTrue(
            "nightly instrumented sweep runs the chain test",
            instrumented.contains("me.rerere.rikkahub.data.db.migrations.MigrationChainTest"),
        )
    }
}
