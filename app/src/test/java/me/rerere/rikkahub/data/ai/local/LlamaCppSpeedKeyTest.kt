package me.rerere.rikkahub.data.ai.local

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.llamacpp.LlamaCppRuntime
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A turn's prompt budget reads the llama.cpp speed kept for how the threads will be placed: with
 * pinning off on a phone whose fast cores are known, the speeds learnt with Android placing them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LlamaCppSpeedKeyTest {

    private class Memory : DataStore<Preferences> {
        val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun `the budget reads the speed learnt with the threads placed as the switch says`() = runBlocking {
        val prefs = LocalRuntimePreferences(RuntimeEnvironment.getApplication(), Memory())
        val runtime = LlamaCppRuntime(fastCores = listOf(4, 5, 6, 7))
        startKoin { modules(module { single { prefs }; single { runtime } }) }
        val model = Model(modelId = "spark.gguf", displayName = "Spark")
        val threads = LlamaCppRuntime.defaultThreads()
        prefs.recordSpeed(
            LocalRuntime.LlamaCpp, "spark.gguf", LlamaCppRuntime.ACCELERATOR_UNPINNED, threads,
            newTokens = 512, promptMs = 20_000, decodedTokens = 64, decodeMs = 8_000, fixedCostMs = 1_000,
        )

        assertNull("pinned: nothing learnt on the fast cores yet", measuredSpeed(ProviderSetting.LlamaCppLocal(), model).sample)

        prefs.setPinThreads(LocalRuntime.LlamaCpp, false)
        assertEquals(25.6, measuredSpeed(ProviderSetting.LlamaCppLocal(), model).sample!!.prefillTokensPerSecond, 1e-9)
    }
}
