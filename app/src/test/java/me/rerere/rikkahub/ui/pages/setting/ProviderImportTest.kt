package me.rerere.rikkahub.ui.pages.setting

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.pebbletemplates.pebble.PebbleEngine
import javax.crypto.KeyGenerator
import kotlin.uuid.Uuid
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import io.github.g00fy2.quickie.QRResult
import io.github.g00fy2.quickie.content.QRContent
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.DEFAULT_CODEX_PROVIDER_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.datastore.withUniqueProviderIds
import me.rerere.rikkahub.ui.components.ui.encodeForShare
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Sharing a provider from one phone and importing it on another: built-in providers carry the same
 * id on every install, so an import that kept the sender's id replaced the owner's own entry (his
 * key, his models) and the duplicate id crashed the provider list. An import now sits beside his
 * entry, and no settings write ever stores two providers with one id.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProviderImportTest {

    private class Memory : DataStore<Preferences> {
        val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val scope = AppScope()
    private val builtInOpenAi = Uuid.parse("1eeea727-9ee5-4cae-93e6-6fb01a4d051e")

    @Before
    fun setUp() {
        startKoin { modules(module { single { PebbleEngine.Builder().build() } }) }
    }

    @After
    fun tearDown() {
        scope.cancel()
        stopKoin()
    }

    /** A loaded store whose built-in OpenAI holds his own key and model. */
    private fun storeWithHisOpenAi(): SettingsStore {
        val store = SettingsStore(
            context = RuntimeEnvironment.getApplication(),
            scope = scope,
            dataStore = Memory(),
            rescueKey = SecretKeyProvider { key },
        )
        val deadline = System.currentTimeMillis() + 20_000
        while (store.settingsFlow.value.init && System.currentTimeMillis() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        runBlocking {
            store.update { s ->
                s.copy(providers = s.providers.map { p ->
                    if (p.id == builtInOpenAi) {
                        (p as ProviderSetting.OpenAI).copy(apiKey = "sk-mine", models = listOf(Model(modelId = "gpt-mine", displayName = "Mine")))
                    } else {
                        p
                    }
                })
            }
        }
        return store
    }

    private fun List<ProviderSetting>.his() = single { it.id == builtInOpenAi } as ProviderSetting.OpenAI

    /** In memory right after the write, and as the store decodes it from disk. */
    private fun SettingsStore.bothViews(): List<List<ProviderSetting>> =
        listOf(settingsFlow.value.providers, runBlocking { settingsFlowRaw.first() }.providers)

    /**
     * Scans [shared] the way the provider page's import button does: the QR result handler, then the
     * page's own write ([importProvider]) into [store]. Returns what the page toasted.
     */
    private fun scan(store: SettingsStore, shared: String): List<String> {
        val toasts = mutableListOf<String>()
        handleQRResult(
            result = QRResult.QRSuccess(QRContent.Plain(shared.encodeToByteArray(), shared)),
            onAdd = importProvider { transform -> runBlocking { store.update(transform) } },
            toast = { message, _ -> toasts += message },
            context = RuntimeEnvironment.getApplication(),
        )
        return toasts
    }

    @Test
    fun `scanning a shared built-in provider keeps his own entry, key and models beside it`() {
        val store = storeWithHisOpenAi()
        // Phone A shares its own built-in OpenAI: the same id, its own key (a share drops the models).
        val shared = ProviderSetting.OpenAI(id = builtInOpenAi, name = "OpenAI", apiKey = "sk-theirs", builtIn = true).encodeForShare()

        val toasts = scan(store, shared)

        assertEquals(listOf(RuntimeEnvironment.getApplication().getString(R.string.setting_provider_page_import_success)), toasts)
        store.bothViews().forEach { providers ->
            assertEquals("one entry per id", providers.size, providers.distinctBy { it.id }.size)
            assertEquals("sk-mine", providers.his().apiKey)
            assertEquals(listOf("gpt-mine"), providers.his().models.map { it.modelId })
            // A reused id loses the import here: the write keeps his entry under that id.
            val imported = providers.filterIsInstance<ProviderSetting.OpenAI>().single { it.apiKey == "sk-theirs" }
            assertNotEquals(builtInOpenAi, imported.id)
            assertFalse(imported.builtIn)
        }
    }

    @Test
    fun `a scanned provider is never built in, whatever kind it is, after a reload too`() {
        val store = storeWithHisOpenAi()
        // Codex decodes as built in (its kind's default, since builtIn is never stored).
        val shared = ProviderSetting.Codex(id = DEFAULT_CODEX_PROVIDER_ID, name = "Codex", builtIn = true).encodeForShare()

        scan(store, shared)

        store.bothViews().forEach { providers ->
            val codex = providers.filterIsInstance<ProviderSetting.Codex>()
            assertEquals("his own Codex is still the built-in one", true, codex.single { it.id == DEFAULT_CODEX_PROVIDER_ID }.builtIn)
            val imported = codex.single { it.id != DEFAULT_CODEX_PROVIDER_ID }
            assertFalse("an import is never built in", imported.builtIn)
        }
    }

    @Test
    fun `after a load every seeded default keeps its built-in mark and nothing else gets one`() {
        val store = storeWithHisOpenAi()
        // A Codex added under its own id (as an import is): its kind decodes as built in.
        runBlocking { store.update { it.copy(providers = it.providers + ProviderSetting.Codex(name = "Second Codex")) } }

        val loaded = runBlocking { store.settingsFlowRaw.first() }.providers
        val defaults = me.rerere.rikkahub.data.datastore.DEFAULT_PROVIDERS.associateBy { it.id }
        loaded.forEach { provider ->
            val seeded = defaults[provider.id]
            if (seeded != null) {
                assertEquals("${provider.name} keeps its mark", seeded.builtIn, provider.builtIn)
            } else {
                assertFalse("${provider.name} is not one of the defaults", provider.builtIn)
            }
        }
        assertTrue("the defaults are there", loaded.count { it.id in defaults && it.builtIn } >= 6)
        assertFalse(loaded.single { it.name == "Second Codex" }.builtIn)
    }

    @Test
    fun `a write holding two providers with one id keeps the stored one, in memory and on disk`() {
        val store = storeWithHisOpenAi()
        // The shape the import used to write: the sender's copy in front of his, under his id.
        val theirs = ProviderSetting.OpenAI(id = builtInOpenAi, name = "OpenAI", apiKey = "sk-theirs")

        runBlocking { store.update { it.copy(providers = listOf(theirs) + it.providers) } }

        store.bothViews().forEach { providers ->
            assertEquals("one entry per id", providers.size, providers.distinctBy { it.id }.size)
            assertEquals("sk-mine", providers.his().apiKey)
            assertEquals(listOf("gpt-mine"), providers.his().models.map { it.modelId })
        }
    }

    @Test
    fun `with nothing stored under the id the first copy stays, and a clean list is left as it is`() {
        val id = Uuid.random()
        val first = ProviderSetting.OpenAI(id = id, apiKey = "first")
        val second = ProviderSetting.OpenAI(id = id, apiKey = "second")
        val written = Settings.dummy().copy(providers = listOf(first, second))

        assertEquals(listOf(first), written.withUniqueProviderIds(stored = Settings.dummy().copy(providers = emptyList())).providers)

        val clean = Settings.dummy().copy(providers = listOf(first))
        assertSame(clean, clean.withUniqueProviderIds(stored = Settings.dummy()))
    }
}
