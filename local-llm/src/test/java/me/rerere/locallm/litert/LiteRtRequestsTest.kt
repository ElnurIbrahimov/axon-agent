package me.rerere.locallm.litert

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Android's request for memory closes an idle LiteRT engine, but never one a request is about to
 * use: a helper's call counted only once its turn began, so the engine could close between its
 * load and its turn. Every request now counts from before its engine load.
 */
class LiteRtRequestsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class Memory : DataStore<Preferences> {
        private val lock = Mutex()
        val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            lock.withLock { transform(state.value).also { state.value = it } }
    }

    private class StopAtLoad : RuntimeException("stopped at the engine load")

    @Test
    fun `a helper's call counts as a request from before its engine load to its end`() = runBlocking {
        val prefs = LocalRuntimePreferences(ContextWrapper(null), Memory())
        val file = tmp.newFile("m.litertlm").apply { writeText("not a real model") }
        prefs.addInstalledModel(LocalRuntime.LiteRT, "m.litertlm", file.absolutePath)
        // On the CPU, so nothing asks for the GPU crash markers on the way.
        prefs.setUserForceCpu(LocalRuntime.LiteRT, true)
        var inFlightAtLoad: Boolean? = null
        lateinit var runtime: LiteRtRuntime
        runtime = LiteRtRuntime(ContextWrapper(null), beforeEngineLoad = {
            inFlightAtLoad = runtime.requestInFlight()
            throw StopAtLoad()
        })
        val provider = LiteRtProvider(ContextWrapper(null), runtime, prefs, settingsUpdater = {})

        val error = runCatching {
            provider.generateText(
                // Built by its serializer: its constructor carries Compose's lambdas, which this
                // module's tests are not compiled to call.
                Json.decodeFromString(ProviderSetting.serializer(), """{"type":"local_litert"}""") as ProviderSetting.LiteRtLocal,
                listOf(UIMessage.user("hi")),
                TextGenerationParams(model = Model(modelId = "m.litertlm")),
            )
        }.exceptionOrNull()

        assertEquals("the engine load is part of the helper's request (the call ended with ${error?.stackTraceToString()?.take(1500)})", true, inFlightAtLoad)
        assertFalse("and the request ended with the call", runtime.requestInFlight())
    }
}
