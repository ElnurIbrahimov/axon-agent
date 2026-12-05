package me.rerere.rikkahub.data.datastore

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression pin for the 2026-10-10 settings-reset incident: the write guard must never
 * accept the pre-load placeholder ([Settings.dummy] with init=true); it waits for the
 * first real emission. Without this, a startup writer racing the initial disk read
 * persists the placeholder - which carries factory defaults - over every setting.
 */
class SettingsLoadedValueGuardTest {

    @Test
    fun `guard waits for the real value instead of accepting the init placeholder`() = runBlocking {
        val flow = MutableStateFlow(Settings.dummy())
        var returned: Settings? = null

        val job = launch { returned = loadedSettings(flow) }
        repeat(5) { yield() }
        assertNull("must not return the placeholder", returned)

        flow.value = Settings(init = false, launchCount = 7)
        job.join()

        val result = returned!!
        assertFalse("real value must not carry the init marker", result.init)
        assertEquals(7, result.launchCount)
    }

    @Test
    fun `already-loaded value returns immediately`() = runBlocking {
        val flow = MutableStateFlow(Settings(init = false, launchCount = 3))
        val result = loadedSettings(flow)
        assertEquals(3, result.launchCount)
    }

    @Test
    fun `assistant switch routes through the guarded update path`() {
        // deep-10 C03 - a bare dataStore.edit left the in-memory Settings stale; the
        // switch must ride update{} so it participates in the transform lock.
        val src = java.io.File(
            "src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(src.contains("update { settings -> settings.copy(assistantId = assistantId) }"))
        val fromFn = src.substringAfter("suspend fun updateAssistant(assistantId: Uuid)")
        assertFalse(
            "the assistant switch must not write the DataStore directly",
            fromFn.substringBefore("suspend fun").contains("dataStore.edit {"),
        )
    }
}
