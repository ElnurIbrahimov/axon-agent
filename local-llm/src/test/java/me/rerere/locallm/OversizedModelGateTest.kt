package me.rerere.locallm

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.2.2 - the memory guard is a hard runtime gate (with a per-file
 * "load anyway" bypass), not a display-only hint. Android APIs make the load path
 * emulator-bound, so the invariants are pinned at the source level plus the pure decision.
 */
class OversizedModelGateTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `too-large errors carry the numbers the UI needs`() {
        val error = LocalModelTooLargeException(
            modelFileBytes = 4_000_000_000,
            availMemBytes = 2_000_000_000,
            requiredFreeBytes = 5_714_000_000,
        )
        val message = error.message.orEmpty()
        assertEquals(4_000_000_000, error.modelFileBytes)
        assertEquals(2_000_000_000, error.availMemBytes)
        assertEquals(5_714_000_000, error.requiredFreeBytes)
        assertTrue("reports the requirement", message.contains("5714 MB"))
        assertTrue("reports the model size", message.contains("4000 MB"))
        assertTrue("reports the available memory", message.contains("2000 MB"))
        assertTrue("suggests the escape hatch", message.contains("confirm loading anyway"))
    }

    @Test
    fun `the runtime refuses oversized models unless explicitly forced`() {
        val runtime = repoFile(
            "local-llm/src/main/java/me/rerere/locallm/litert/LiteRtRuntime.kt",
        ).readText()
        val body = runtime.substringAfter("suspend fun ensureLoaded(")
        val ensureLoaded = body.substringBefore("val requestedAccel")
        assertTrue("the guard runs inside ensureLoaded", ensureLoaded.contains("MemoryGuard.canLoad(context"))
        assertTrue("the real file size is used", ensureLoaded.contains("java.io.File(modelPath).length()"))
        assertTrue("the bypass requires an explicit flag", ensureLoaded.contains("if (!forceLoadOversized)"))
        assertTrue("refusal is a typed error", ensureLoaded.contains("throw LocalModelTooLargeException("))
        // The gate must run before the engine/accelerator work that allocates memory.
        val gateIndex = body.indexOf("MemoryGuard.canLoad")
        val accelIndex = body.indexOf("val requestedAccel")
        assertTrue("gate is the first expensive decision", gateIndex >= 0 && accelIndex >= 0 && gateIndex < accelIndex)
    }

    @Test
    fun `the provider passes the per-file bypass and preserves the memory error`() {
        val provider = repoFile(
            "local-llm/src/main/java/me/rerere/locallm/litert/LiteRtProvider.kt",
        ).readText()
        assertTrue(provider.contains("prefs.isOversizedAllowed(LocalRuntime.LiteRT"))
        assertTrue(provider.contains("forceLoadOversized = runCatching"))
        assertTrue("the memory error is not translated into an opaque SDK error", provider.contains("catch (tooLarge: me.rerere.locallm.LocalModelTooLargeException)"))
        assertTrue(provider.contains("throw tooLarge"))
    }

    @Test
    fun `the preference store persists a per-file bypass`() {
        val prefs = repoFile(
            "local-llm/src/main/java/me/rerere/locallm/LocalRuntimePreferences.kt",
        ).readText()
        assertTrue(prefs.contains("private fun oversizedAllowedKey(runtime: LocalRuntime)"))
        assertTrue(prefs.contains("suspend fun isOversizedAllowed(runtime: LocalRuntime, fileName: String)"))
        assertTrue(prefs.contains("suspend fun setOversizedAllowed(runtime: LocalRuntime, fileName: String)"))
        assertTrue(prefs.contains("suspend fun clearOversizedAllowed(runtime: LocalRuntime, fileName: String)"))
    }

    @Test
    fun `the catalog install flow asks before going below the device memory floor`() {
        val ui = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/setting/components/ProviderConfigure.kt",
        ).readText()
        assertTrue(ui.contains("MemoryGuard.deviceTotalMemoryGb(context)"))
        assertTrue(ui.contains("entry.minDeviceMemoryGb > deviceMemoryGb"))
        assertTrue(ui.contains("showMemoryConfirm = true"))
        assertTrue(ui.contains("localRuntimePreferences.setOversizedAllowed("))
        assertTrue(ui.contains("local_llm_memory_confirm_body"))

        val en = repoFile("app/src/main/res/values/strings.xml").readText()
        val zh = repoFile("app/src/main/res/values-zh/strings.xml").readText()
        listOf(
            "local_llm_memory_confirm_title",
            "local_llm_memory_confirm_body",
            "local_llm_memory_confirm_load_anyway",
        ).forEach { key ->
            assertTrue("en strings missing $key", en.contains("name=\"$key\""))
            assertTrue("zh strings missing $key", zh.contains("name=\"$key\""))
        }
    }
}
