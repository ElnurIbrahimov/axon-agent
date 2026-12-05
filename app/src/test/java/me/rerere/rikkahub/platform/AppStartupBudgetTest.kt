package me.rerere.rikkahub.platform

import java.io.File
import me.rerere.rikkahub.AppInitializer
import me.rerere.rikkahub.AppStartupBudget
import me.rerere.rikkahub.measureStartupInitializers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P2.1.5 - startup sweeps are an ordered, named, measured initializer
 * registry with a hard registration budget.
 */
class AppStartupBudgetTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `initializers run in order and are measured`() {
        val order = mutableListOf<String>()
        val clockValues = ArrayDeque(listOf(0L, 1L, 1L, 6L, 6L, 6L))
        val measured = mutableListOf<Pair<String, Long>>()
        val total = measureStartupInitializers(
            initializers = listOf(
                AppInitializer("first") { order += "first" },
                AppInitializer("second") { order += "second" },
                AppInitializer("third") { order += "third" },
            ),
            clock = { clockValues.removeFirst() },
            onMeasured = { name, ms -> measured += name to ms },
        )
        assertEquals(listOf("first", "second", "third"), order)
        assertEquals(listOf("first" to 1L, "second" to 5L, "third" to 0L), measured)
        assertEquals(6L, total)
    }

    @Test
    fun `a failing initializer is isolated and the rest still run`() {
        val ran = mutableListOf<String>()
        val failures = mutableListOf<String>()
        val total = measureStartupInitializers(
            initializers = listOf(
                AppInitializer("ok-1") { ran += "ok-1" },
                AppInitializer("boom") { throw IllegalStateException("boom") },
                AppInitializer("ok-2") { ran += "ok-2" },
            ),
            clock = { 0L },
            onFailure = { name, _ -> failures += name },
        )
        assertEquals(listOf("ok-1", "ok-2"), ran)
        assertEquals(listOf("boom"), failures)
        assertEquals(0L, total)
    }

    @Test
    fun `the boot registry is ordered, named uniquely and inside budget`() {
        val app = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        assertTrue("registry is used", app.contains("measureStartupInitializers("))
        assertTrue("budget constants are declared", app.contains("AppStartupBudget.REGISTRATION_BUDGET_MS"))
        assertTrue("per-initializer warning exists", app.contains("AppStartupBudget.PER_INITIALIZER_WARN_MS"))
        val names = Regex("""AppInitializer\("([a-z0-9-]+)"\)""").findAll(app).map { it.groupValues[1] }.toList()
        assertTrue("the launch sweep cluster is registered (${names.size} entries)", names.size >= 20)
        assertTrue("initializer names are unique", names.toSet().size == names.size)
        // Ordering contract: destructive cleanups first, launch accounting last.
        assertEquals("delete-temp-files", names.first())
        assertEquals("increment-launch-count", names.last())
        assertTrue(AppStartupBudget.REGISTRATION_BUDGET_MS in 1..100)
        assertTrue(AppStartupBudget.PER_INITIALIZER_WARN_MS in 1..AppStartupBudget.REGISTRATION_BUDGET_MS)
    }
}
