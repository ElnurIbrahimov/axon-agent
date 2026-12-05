package me.rerere.rikkahub.data.datastore

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

/**
 * Memory plan Batch 2 - the four new memory switches (daily self-check, app usage summary, places
 * visited, learn from what I do) are written to their own keys and read back after a restart;
 * an install that never touched them gets self-check and say-do on, the two day logs off.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsMemoryTogglesTest {

    private class Memory : DataStore<Preferences> {
        val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val scope = AppScope()

    @Before
    fun setUp() {
        startKoin { modules(module { single { PebbleEngine.Builder().build() } }) }
    }

    @After
    fun tearDown() {
        scope.cancel()
        stopKoin()
    }

    private fun store(memory: Memory) = SettingsStore(
        context = RuntimeEnvironment.getApplication(),
        scope = scope,
        dataStore = memory,
        rescueKey = SecretKeyProvider { key },
    )

    @Test
    fun `an install that never set them reads self-check and say-do on, usage and places off`() = runBlocking {
        val read = store(Memory()).settingsFlowRaw.first()

        assertTrue(read.memorySurpriseLoop)
        assertFalse(read.memoryUsageSummary)
        assertFalse(read.memoryPlacesVisited)
        assertTrue(read.memorySayDo)
    }

    @Test
    fun `each switch is written to its own key and survives a restart`() = runBlocking {
        val memory = Memory()
        store(memory).update(
            Settings(
                memorySurpriseLoop = false,
                memoryUsageSummary = true,
                memoryPlacesVisited = true,
                memorySayDo = false,
            ),
        )

        val stored = memory.state.value
        assertEquals(false, stored[booleanPreferencesKey("memory_surprise_loop")])
        assertEquals(true, stored[booleanPreferencesKey("memory_usage_summary")])
        assertEquals(true, stored[booleanPreferencesKey("memory_places_visited")])
        assertEquals(false, stored[booleanPreferencesKey("memory_say_do")])

        // A fresh store over the same data: what the app reads after a restart.
        val read = store(memory).settingsFlowRaw.first()
        assertFalse(read.memorySurpriseLoop)
        assertTrue(read.memoryUsageSummary)
        assertTrue(read.memoryPlacesVisited)
        assertFalse(read.memorySayDo)
    }

    @Test
    fun `turning the switches back flips only them`() = runBlocking {
        val memory = Memory()
        val first = store(memory)
        first.update(Settings(memoryUsageSummary = true, memoryPlacesVisited = true, memoryInsightsEnabled = false))
        first.update(first.settingsFlowRaw.first().copy(memoryUsageSummary = false, memoryPlacesVisited = false))

        val read = store(memory).settingsFlowRaw.first()
        assertFalse(read.memoryUsageSummary)
        assertFalse(read.memoryPlacesVisited)
        assertTrue(read.memorySurpriseLoop)
        assertTrue(read.memorySayDo)
        assertFalse("a neighbouring memory switch is left as it was", read.memoryInsightsEnabled)
    }

    @Test
    fun `the self-model switch is on by default and survives a restart when turned off`() = runBlocking {
        assertTrue(store(Memory()).settingsFlowRaw.first().memorySelfModel)

        val memory = Memory()
        store(memory).update(Settings(memorySelfModel = false))
        assertEquals(false, memory.state.value[booleanPreferencesKey("memory_self_model")])

        val read = store(memory).settingsFlowRaw.first()
        assertFalse(read.memorySelfModel)
        assertTrue("a neighbouring memory switch is left as it was", read.memorySayDo)
    }
}
