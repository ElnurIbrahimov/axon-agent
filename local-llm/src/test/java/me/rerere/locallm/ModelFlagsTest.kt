package me.rerere.locallm

import androidx.datastore.preferences.core.mutablePreferencesOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Deleting a model forgets everything kept for its file: its place in the index, its marks, its
 * context ceiling, its telemetry and every speed learnt for it. Another model's flags stay.
 */
class ModelFlagsTest {

    private val runtime = LocalRuntime.LlamaCpp
    private val keys = LocalRuntimePreferences.Keys
    private val gone = "Nanbeige4.3-3B-Q4_K_M.gguf"
    private val kept = "LFM3-1.7B-QAD-Q4_0.gguf"

    @Test
    fun `deleting a model removes every flag of its file and nothing of another's`() {
        val prefs = mutablePreferencesOf(
            keys.installed(runtime) to """{"$gone":"/m/$gone","$kept":"/m/$kept"}""",
            keys.visionUnavailable(runtime) to """["$gone"]""",
            keys.oversizedAllowed(runtime) to """["$gone","$kept"]""",
            keys.contextCaps(runtime) to """{"$gone":"8192|16384|1000|crash","$kept":"4096|8192|1000"}""",
            keys.perfTelemetry(runtime) to """{"$gone":"10.0|5.0|false|1000"}""",
            keys.speedSamples(runtime) to
                """{"$gone|CPU|4":"x","$gone|CPU-unpinned|4":"x","$kept|CPU|4":"y"}""",
        )

        LocalRuntimePreferences.forgetModelIn(prefs, runtime, gone)

        assertEquals("""{"$kept":"/m/$kept"}""", prefs[keys.installed(runtime)])
        assertNull("an emptied set goes", prefs[keys.visionUnavailable(runtime)])
        assertEquals("""["$kept"]""", prefs[keys.oversizedAllowed(runtime)])
        assertEquals("""{"$kept":"4096|8192|1000"}""", prefs[keys.contextCaps(runtime)])
        assertNull(prefs[keys.perfTelemetry(runtime)])
        assertEquals("its speeds on every processor go", """{"$kept|CPU|4":"y"}""", prefs[keys.speedSamples(runtime)])
    }

    @Test
    fun `a speed key reads back from the end, so a model name may hold the separator`() {
        val key = LocalRuntimePreferences.speedKey("odd|name.gguf", "CPU-unpinned", 4)
        assertEquals(
            LocalRuntimePreferences.SpeedKeyParts("odd|name.gguf", "CPU-unpinned", 4),
            LocalRuntimePreferences.parseSpeedKey(key),
        )
        assertNull(LocalRuntimePreferences.parseSpeedKey("model|CPU"))
        assertNull(LocalRuntimePreferences.parseSpeedKey("model.gguf"))
    }

    @Test
    fun `a ceiling keeps how the load ended, and one stored before that still reads`() {
        val cap = LocalRuntimePreferences.ContextCap(8192, 16384, 1_000, LocalRuntimePreferences.ContextCap.Cause.CRASH)
        assertEquals("8192|16384|1000|crash", LocalRuntimePreferences.ContextCap.encode(cap))
        assertEquals(cap, LocalRuntimePreferences.ContextCap.decode("8192|16384|1000|crash"))
        assertEquals(
            LocalRuntimePreferences.ContextCap(4096, 8192, 1_000, cause = null),
            LocalRuntimePreferences.ContextCap.decode("4096|8192|1000"),
        )
        assertNull(LocalRuntimePreferences.ContextCap.decode("4096|8192"))
    }
}
