package me.rerere.rikkahub.data.datastore

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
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
 * Toggles with live readers must go through the key-value store and come back: completion
 * notifications (on when the key is missing, so installs that never touched it still get scheduled
 * results), the assist panel's screen text, screenshot and voice reply, and model-metadata refresh.
 * They once had no mapping and reverted on every restart. Was a text pin on PreferencesStore.kt.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsKeyRoundTripTest {

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    /** Off the main looper: the store's collector must run while the test waits on update{}. */
    private val scope = AppScope(kotlinx.coroutines.Dispatchers.Default)

    private class MemoryStore(@Volatile var prefs: Preferences) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { emit(prefs) }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(prefs).also { prefs = it }
    }

    @Before
    fun setUp() {
        startKoin { modules(module { single { PebbleEngine.Builder().build() } }) }
    }

    @After
    fun tearDown() {
        scope.cancel()
        stopKoin()
    }

    private fun store(data: DataStore<Preferences>) = SettingsStore(
        context = RuntimeEnvironment.getApplication(),
        scope = scope,
        dataStore = data,
        rescueKey = SecretKeyProvider { key },
    )

    @Test
    fun `the toggles read their defaults from an install that never stored them`() = runBlocking {
        val fresh = store(MemoryStore(emptyPreferences())).settingsFlowRaw.first()

        assertTrue("scheduled results notify by default", fresh.cronNotifyOnSuccess)
        assertTrue(fresh.assistIncludeScreenText)
        assertTrue(fresh.assistIncludeScreenshot)
        assertFalse(fresh.assistVoiceReply)
        assertTrue(fresh.modelMetadataAutoRefresh)
    }

    @Test
    fun `the toggles are stored under their keys and read back`() = runBlocking {
        val memory = MemoryStore(emptyPreferences())
        store(memory).update {
            it.copy(
                cronNotifyOnSuccess = false,
                assistIncludeScreenText = false,
                assistIncludeScreenshot = false,
                assistVoiceReply = true,
                modelMetadataAutoRefresh = false,
            )
        }

        assertEquals(false, memory.prefs[booleanPreferencesKey("cron_notify_on_success")])
        assertEquals(false, memory.prefs[booleanPreferencesKey("assist_include_screen_text")])
        assertEquals(false, memory.prefs[booleanPreferencesKey("assist_include_screenshot")])
        assertEquals(true, memory.prefs[booleanPreferencesKey("assist_voice_reply")])
        assertEquals(false, memory.prefs[booleanPreferencesKey("model_metadata_auto_refresh")])
        val reread = store(MemoryStore(memory.prefs)).settingsFlowRaw.first()
        assertFalse(reread.cronNotifyOnSuccess)
        assertFalse(reread.assistIncludeScreenText)
        assertFalse(reread.assistIncludeScreenshot)
        assertTrue(reread.assistVoiceReply)
        assertFalse(reread.modelMetadataAutoRefresh)
    }

    @Test
    fun `a stored value under the old key name is read, not just the default`() = runBlocking {
        val stored = preferencesOf(
            booleanPreferencesKey("cron_notify_on_success") to false,
            booleanPreferencesKey("assist_voice_reply") to true,
        )
        val read = store(MemoryStore(stored)).settingsFlowRaw.first()

        assertFalse(read.cronNotifyOnSuccess)
        assertTrue(read.assistVoiceReply)
    }
}
