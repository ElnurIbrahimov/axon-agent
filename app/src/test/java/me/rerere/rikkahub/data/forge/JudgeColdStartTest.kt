package me.rerere.rikkahub.data.forge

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
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.GenerationLoopHarness
import me.rerere.rikkahub.data.ai.ScriptedProvider
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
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
 * The nightly workers (journal page, forge, web_watch, workflow model steps) run in a cold
 * process. Their judge must wait for the owner's real settings instead of answering from the
 * placeholder the settings StateFlow starts with, or every 03:30 call silently returns nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class JudgeColdStartTest {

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
    fun `the judge answers from the stored settings on a cold start`() = runBlocking {
        val model = Model(modelId = "judge-model")
        val provider = ProviderSetting.OpenAI(models = listOf(model))
        val stored = preferencesOf(
            stringPreferencesKey("providers") to
                JsonInstant.encodeToString(ListSerializer(ProviderSetting.serializer()), listOf(provider)),
            stringPreferencesKey("fast_model") to model.id.toString(),
        )
        val store = SettingsStore(
            context = RuntimeEnvironment.getApplication(),
            scope = scope,
            dataStore = SlowStore(stored),
            rescueKey = SecretKeyProvider { key },
        )
        val scripted = ScriptedProvider(listOf(GenerationLoopHarness.text("verdict")))
        val providers = ProviderManager(OkHttpClient(), RuntimeEnvironment.getApplication()).apply {
            registerProvider("openai", scripted)
        }

        val answer = SkillEvaluator.judgeWith(store, providers)("Is this a good skill?")

        assertEquals("verdict", answer)
        assertEquals("the model was asked once", 1, scripted.requests.size)
    }
}
