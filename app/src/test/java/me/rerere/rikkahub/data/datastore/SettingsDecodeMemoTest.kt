package me.rerere.rikkahub.data.datastore

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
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
import org.junit.Assert.assertSame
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
 * Settings were decoded from scratch by every reader - 70-odd `.first()` callers and two
 * always-on collectors, on the main thread. A decode now runs once per stored Preferences
 * instance, off the main thread, and a read right after a write still sees the write.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsDecodeMemoTest {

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
    fun `repeated reads of the same stored settings decode once`() = runBlocking {
        val store = store(Memory())
        val before = store.decodeCount.get()

        val first = store.settingsFlowRaw.first()
        val second = store.settingsFlowRaw.first()
        val third = store.settingsFlowRaw.first()

        assertEquals(1, store.decodeCount.get() - before)
        assertSame(first, second)
        assertSame(second, third)
        // Ids generated for missing keys no longer change between reads.
        assertEquals(first.ocrModelId, third.ocrModelId)
    }

    /** A store whose writes do not reach [data] until the test says so (a slow decode in between). */
    private class Delayed : DataStore<Preferences> {
        val flow = kotlinx.coroutines.flow.MutableSharedFlow<Preferences>(replay = 1)
        var current: Preferences = emptyPreferences()
        override val data: Flow<Preferences> = flow
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(current).also { current = it }
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (!condition() && System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    @Test
    fun `a value decoded from an older store state never reverts a newer write`() = runBlocking {
        val delayed = Delayed()
        val store = SettingsStore(
            context = RuntimeEnvironment.getApplication(),
            scope = scope,
            dataStore = delayed,
            rescueKey = SecretKeyProvider { key },
        )
        val before = delayed.current
        delayed.flow.emit(before)
        waitFor { !store.settingsFlow.value.init }

        store.update { it.copy(launchCount = 7) }
        assertEquals(7, store.settingsFlow.value.launchCount)

        // The decode of the state before the write lands after it: it must be skipped.
        delayed.flow.emit(before)
        repeat(20) { org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertEquals("the stale value must not revert the write", 7, store.settingsFlow.value.launchCount)

        // The decode of the written state applies as usual.
        delayed.flow.emit(delayed.current)
        waitFor { store.settingsFlow.value.launchCount == 7 }
        assertEquals(7, store.settingsFlow.value.launchCount)
    }

    @Test
    fun `a read after a write sees the write`() = runBlocking {
        val memory = Memory()
        val store = store(memory)
        store.settingsFlowRaw.first()

        memory.state.value = memory.state.value.toMutablePreferences().apply {
            this[intPreferencesKey("launch_count")] = 41
        }

        assertEquals(41, store.settingsFlowRaw.first().launchCount)
    }
}
