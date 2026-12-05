package me.rerere.rikkahub.di

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Crash-class ratchet: a screen whose default parameter is `koinViewModel()` for an
 * unregistered ViewModel throws `NoDefinitionFoundException` the moment the screen
 * opens (RunsViewModel, Settings -> Agent activity, 2026-10-02). JVM tests never build
 * the Koin graph, so the only cheap guard is a source scan:
 *
 *  - usages: `vm: X = koinViewModel()` and `koinViewModel<X>()` anywhere in app/src/main
 *  - registrations: `viewModelOf(::X)` and parameterised `viewModel<X> { ... }` in
 *    the app's ViewModelModule
 *
 * Every used VM must be registered. If a new screen crashes on open with
 * `No definition found for type ...`, this test is the one that should have failed.
 */
class KoinViewModelRegistrationTest {
    @Test
    fun `every koinViewModel usage has a module registration`() {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                break
            }
            dir = dir.parentFile
        }
        val root = dir ?: error("repo root not found")
        val main = File(root, "app/src/main")

        val used = mutableMapOf<String, String>() // VM name -> first file it is asked for in
        main.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
            val text = f.readText().replace("\r\n", "\n")
            Regex("""(\w+):\s*(\w+)\s*=\s*koinViewModel\(\)""").findAll(text).forEach { m ->
                used.putIfAbsent(m.groupValues[2], f.relativeTo(root).invariantSeparatorsPath)
            }
            Regex("""koinViewModel<(\w+)>\(\)""").findAll(text).forEach { m ->
                used.putIfAbsent(m.groupValues[1], f.relativeTo(root).invariantSeparatorsPath)
            }
        }

        val module = File(root, "app/src/main/java/me/rerere/rikkahub/di/ViewModelModule.kt").readText().replace("\r\n", "\n")
        val registered = mutableSetOf<String>()
        Regex("""viewModelOf\(::(\w+)\)""").findAll(module).forEach { registered += it.groupValues[1] }
        Regex("""viewModel<(\w+)>""").findAll(module).forEach { registered += it.groupValues[1] }

        assertTrue("no koinViewModel usages found - the scanner broke", used.isNotEmpty())
        val missing = used.filterKeys { it !in registered }
        assertTrue(
            "koinViewModel() without a Koin registration (app crashes when the screen opens): $missing",
            missing.isEmpty(),
        )
    }
}
