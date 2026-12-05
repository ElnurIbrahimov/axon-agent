package me.rerere.rikkahub.data.datastore

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.secure.StoreUnavailableException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import java.security.ProviderException

/**
 * A settings read that failed with an IOException (a keystore hiccup right after boot is one)
 * used to emit factory defaults marked as loaded, and the next write saved them over every real
 * setting. The store now retries, then serves the placeholder, which no write path accepts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsUnreadableStoreTest {

    /** Reads fail [failures] times with a keystore error, then return [stored]. */
    private class FlakyStore(
        private val failures: Int,
        private val stored: Preferences = emptyPreferences(),
    ) : DataStore<Preferences> {
        var reads = 0
        var writes = 0

        override val data: Flow<Preferences> = flow {
            reads++
            if (reads <= failures) throw StoreUnavailableException(ProviderException("Keystore operation failed"))
            emit(stored)
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            writes++
            return transform(stored)
        }
    }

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

    private fun store(dataStore: DataStore<Preferences>) =
        SettingsStore(RuntimeEnvironment.getApplication(), scope, dataStore)

    @Test
    fun `a read that keeps failing yields the placeholder, not defaults marked as loaded`() = runBlocking {
        val failing = FlakyStore(failures = Int.MAX_VALUE)

        val settings = store(failing).settingsFlowRaw.first()

        assertTrue("an unreadable store must surface as the placeholder", settings.init)
        assertEquals("the first read plus three quick retries", 4, failing.reads)
    }

    @Test
    fun `nothing is written while the store is unreadable`() = runBlocking {
        val failing = FlakyStore(failures = Int.MAX_VALUE)
        val store = store(failing)
        val placeholder = store.settingsFlowRaw.first()

        store.update(placeholder.copy(launchCount = placeholder.launchCount + 1))
        val transformed = withTimeoutOrNull(300) { store.update { it.copy(launchCount = 42) } }

        assertNull("the guarded update must wait for real settings", transformed)
        assertEquals("no write may reach the store", 0, failing.writes)
    }

    @Test
    fun `a passing keystore error is retried and the real settings load`() = runBlocking {
        val flaky = FlakyStore(failures = 2, stored = preferencesOf(intPreferencesKey("launch_count") to 7))

        val settings = store(flaky).settingsFlowRaw.first()

        assertFalse(settings.init)
        assertEquals(7, settings.launchCount)
        assertEquals(3, flaky.reads)
    }
}
