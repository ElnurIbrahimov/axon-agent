package me.rerere.rikkahub.ui.pages.setting.doctor

import android.app.Application
import me.rerere.llamacpp.PromptStarts
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.LocalRuntimePreferences.ContextCap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The Doctor's llama.cpp rows, in plain words, from what the app knows; none while nothing is installed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DoctorLlamaCppRowsTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val sample = LocalRuntimePreferences.SpeedSample(45.2, 8.1, 1_500, 3)

    private fun facts(
        installed: Set<String> = setOf("spark.gguf"),
        buildCommit: String? = "9b2d800",
        cpuFeatures: List<String>? = listOf("NEON", "DOTPROD", "MATMUL_INT8"),
        fastCores: List<Int> = listOf(4, 5, 6, 7),
        pinThreads: Boolean = true,
        checkpoints: Boolean = true,
        speeds: Map<String, LocalRuntimePreferences.SpeedSample> = emptyMap(),
        caps: Map<String, ContextCap> = emptyMap(),
    ) = LlamaCppDoctorFacts(installed, buildCommit, cpuFeatures, fastCores, pinThreads, checkpoints, speeds, caps)

    private fun rows(facts: LlamaCppDoctorFacts) = llamaCppDoctorChecks(context, facts).associateBy { it.id }

    @Test
    fun `with no model installed there are no llama cpp rows`() {
        assertTrue(llamaCppDoctorChecks(context, facts(installed = emptySet())).isEmpty())
    }

    @Test
    fun `the build, the CPU code, the fast cores and checkpoints read plainly`() {
        val rows = rows(facts())
        assertEquals("llama.cpp commit 9b2d800.", rows.getValue("net.llamacpp_build").detail)
        assertEquals("The CPU code llama.cpp picked for this processor uses NEON, DOTPROD, MATMUL_INT8.", rows.getValue("net.llamacpp_cpu").detail)
        assertEquals("4 fast cores found (4, 5, 6, 7); llama.cpp's threads stay on them.", rows.getValue("net.llamacpp_cores").detail)
        assertTrue(rows.getValue("net.llamacpp_checkpoints").detail.startsWith("On:"))
        assertEquals(
            "No speeds measured yet. A chat, or Test speed in Local llama.cpp, measures them.",
            rows.getValue("net.llamacpp_speeds").detail,
        )
        assertTrue("no ceiling, no row", "net.llamacpp_ceilings" !in rows)
    }

    @Test
    fun `what was not asked or is unknown is skipped or said plainly`() {
        val rows = rows(facts(buildCommit = null, cpuFeatures = emptyList(), fastCores = emptyList(), checkpoints = false))
        assertTrue("net.llamacpp_build" !in rows)
        assertTrue("net.llamacpp_cpu" !in rows)
        assertEquals("No core speeds could be read here, so llama.cpp's threads go on all cores.", rows.getValue("net.llamacpp_cores").detail)
        assertTrue(rows.getValue("net.llamacpp_checkpoints").detail.startsWith("Off:"))
        assertEquals(
            "This llama.cpp was built without its commit name.",
            rows(facts(buildCommit = "unknown")).getValue("net.llamacpp_build").detail,
        )
    }

    @Test
    fun `threads Android places are named, as are each installed model's speeds`() {
        val rows = rows(
            facts(
                pinThreads = false,
                speeds = mapOf(
                    LocalRuntimePreferences.speedKey("spark.gguf", "CPU-unpinned", 4) to sample,
                    LocalRuntimePreferences.speedKey("deleted.gguf", "CPU", 4) to sample,
                ),
            ),
        )
        assertEquals(
            "4 fast cores found (4, 5, 6, 7), but keeping the threads on them is switched off, so Android places them.",
            rows.getValue("net.llamacpp_cores").detail,
        )
        assertEquals(
            "a model no longer installed is left out",
            "spark.gguf: reads 45.2 tokens/s, writes 8.1 tokens/s (CPU-unpinned, 4 threads)",
            rows.getValue("net.llamacpp_speeds").detail,
        )
    }

    @Test
    fun `ceilings and their causes warn`() {
        val row = rows(
            facts(
                installed = setOf("lfm3.gguf", "spark.gguf"),
                caps = mapOf(
                    "spark.gguf" to ContextCap(8_192, 16_384, 1_000, ContextCap.Cause.MEMORY),
                    "lfm3.gguf" to ContextCap(4_096, 8_192, 1_000, ContextCap.Cause.CRASH),
                ),
            ),
        ).getValue("net.llamacpp_ceilings")
        assertEquals(Severity.WARN, row.severity)
        assertEquals(
            "lfm3.gguf: 4,096 tokens, since the app crashed while it loaded\n" +
                "spark.gguf: 8,192 tokens, since Android stopped the app for memory while it loaded",
            row.detail,
        )
    }

    @Test
    fun `saved prompt starts say how many there are and their size, or that they are off`() {
        assertEquals(
            "On: none saved yet. The first chat with an assistant saves its start.",
            rows(facts()).getValue("net.llamacpp_starts").detail,
        )
        val two = rows(facts().copy(starts = PromptStarts.Summary(2, 300_000_000L))).getValue("net.llamacpp_starts").detail
        assertTrue(two, two.startsWith("On: 2 starts saved, 300") && two.endsWith(" in all."))
        val one = rows(facts().copy(starts = PromptStarts.Summary(1, 40_000_000L))).getValue("net.llamacpp_starts").detail
        assertTrue(one, one.startsWith("On: 1 start saved, 40"))
        assertEquals(
            "Off: every new chat reads its assistant's instructions and tools from the start.",
            rows(facts().copy(savedStarts = false)).getValue("net.llamacpp_starts").detail,
        )
    }
}
