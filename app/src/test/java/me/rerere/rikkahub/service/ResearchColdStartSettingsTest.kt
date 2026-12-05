package me.rerere.rikkahub.service

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import io.pebbletemplates.pebble.PebbleEngine
import javax.crypto.KeyGenerator
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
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

/**
 * Background and watched research runs start in a cold process. They read the settings StateFlow,
 * which starts as a placeholder with no providers, so every run had no model to research with.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ResearchColdStartSettingsTest {

    private val scope = AppScope()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    /** A store whose first read takes a moment, the way DataStore does on a cold start. */
    private class SlowStore(private val stored: Preferences) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow {
            delay(300)
            emit(stored)
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            error("not written in this test")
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

    @Test
    fun `a research run started cold gets the owner's providers`() = runBlocking {
        val provider = ProviderSetting.OpenAI(name = "Owner's provider", models = listOf(Model(modelId = "research-model")))
        val store = SettingsStore(
            context = RuntimeEnvironment.getApplication(),
            scope = scope,
            dataStore = SlowStore(
                preferencesOf(
                    stringPreferencesKey("providers") to
                        JsonInstant.encodeToString(ListSerializer(ProviderSetting.serializer()), listOf(provider)),
                ),
            ),
            rescueKey = SecretKeyProvider { key },
        )

        val settings = loadedResearchSettings(store)

        // Loaded settings always carry the built-in provider list; the placeholder lacked the owner's.
        assertTrue(settings?.providers.orEmpty().any { it.name == "Owner's provider" })
    }
}
