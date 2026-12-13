package me.rerere.rikkahub.data.ai.local

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.llamacpp.GenerationStats
import me.rerere.llamacpp.GenerationStop
import me.rerere.llamacpp.LlamaCppNative
import me.rerere.llamacpp.LlamaCppProvider
import me.rerere.llamacpp.LlamaCppRuntime
import me.rerere.llamacpp.MemoryMeasure
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A chat, a helper's call and a speed test each count as a use of llama.cpp's model from before
 * the load to their end: when Android asks for memory while one generates, the request waits for
 * it and is answered as it ends (a helper's model goes at once, a chat's prompt stays warm a short
 * grace). A call that did not count found the load lock taken and the model stayed loaded long
 * after.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LlamaCppProviderMemoryTest {

    private class Memory : DataStore<Preferences> {
        private val lock = Mutex()
        val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            lock.withLock { transform(state.value).also { state.value = it } }
    }

    /** A small model whose generation says it began, then writes "ok" only once [gate] opens. */
    private class GatedNative : LlamaCppNative {
        val generating = CountDownLatch(1)
        val gate = CountDownLatch(1)

        override fun loadModel(path: String, onProgress: (Float) -> Unit): Long = 1L
        override fun freeModel(handle: Long) {}
        override fun measureMemory(
            path: String, nCtx: Int, nBatch: Int, nUBatch: Int, cacheTypeK: String, cacheTypeV: String, checkpoints: Boolean,
        ): MemoryMeasure = MemoryMeasure(
            nCtx = nCtx,
            weightsBytes = 300_000_000L,
            cacheBytes = nCtx * 10_000L,
            computeBytes = 50_000_000L,
            nCtxTrain = 32_768,
            slidingWindow = 0,
            recurrent = false,
            architecture = "llama",
        )

        override fun createContext(
            modelHandle: Long, nCtx: Int, nBatch: Int, nUBatch: Int, cacheTypeK: String, cacheTypeV: String, nThreads: Int, checkpoints: Boolean,
        ): Long = 2L

        override fun freeContext(handle: Long) {}
        override fun cancelGeneration(handle: Long) {}
        override fun applyTemplate(modelHandle: Long, requestJson: String): String = "{}"

        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            generating.countDown()
            gate.await(20, TimeUnit.SECONDS)
            onPiece("ok")
            onStats(GenerationStats(promptTokens = 600, reusedTokens = 0, promptMs = 1_000, decodedTokens = 1, decodeMs = 10))
            return GenerationStop.END
        }

        override fun parseChat(text: String, isPartial: Boolean, parser: String): String =
            JSONObject().put("role", "assistant").put("content", text).toString()
    }

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var native: GatedNative
    private lateinit var runtime: LlamaCppRuntime
    private lateinit var provider: LlamaCppProvider
    private lateinit var modelPath: String

    @Before
    fun setUp() = runBlocking {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setMemoryInfo(
            ActivityManager.MemoryInfo().apply {
                totalMem = 16_000_000_000L
                availMem = 12_000_000_000L
            },
        )
        app.applicationInfo.nativeLibraryDir = app.filesDir.path
        val prefs = LocalRuntimePreferences(app, Memory())
        modelPath = File(app.filesDir, "m.gguf").apply { writeText("GGUF") }.absolutePath
        prefs.addInstalledModel(LocalRuntime.LlamaCpp, "m.gguf", modelPath)
        native = GatedNative()
        runtime = LlamaCppRuntime(native, fastCores = emptyList())
        // A short grace, so a chat's warm prompt goes within the test once Android asked.
        provider = LlamaCppProvider(app, runtime, prefs, warmChatGraceMs = 200)
    }

    @After
    fun tearDown() {
        native.gate.countDown()
        scope.cancel()
    }

    private val params = TextGenerationParams(model = Model(modelId = "m.gguf"), maxTokens = 64)

    /**
     * Runs [call] until its generation is under way, asks for memory there, lets it finish, and
     * says whether the model was given back within a few seconds of its end. A model given back
     * only by the retry or the idle clock stays for half a minute or more.
     */
    private fun memoryAskedWhileItGenerates(call: suspend () -> Unit): Boolean {
        val running = scope.async { call() }
        assertTrue("the generation began", native.generating.await(20, TimeUnit.SECONDS))
        provider.onTrimMemory()
        // Longer than the grace: an unload tried now would have found the generation in its way.
        Thread.sleep(600)
        assertEquals("never under the generation", modelPath, runtime.loadedModelPath)
        native.gate.countDown()
        runBlocking { running.await() }
        val deadline = System.currentTimeMillis() + 5_000
        while (runtime.loadedModelPath != null && System.currentTimeMillis() < deadline) Thread.sleep(20)
        return runtime.loadedModelPath == null
    }

    @Test
    fun `a helper's call counts as a use, so Android's request is answered as it ends`() {
        assertTrue(memoryAskedWhileItGenerates { provider.generateText(ProviderSetting.LlamaCppLocal(), listOf(UIMessage.user("hi")), params) })
    }

    @Test
    fun `a chat counts as a use, so its warm prompt goes a short grace after it ends`() {
        assertTrue(
            memoryAskedWhileItGenerates {
                provider.streamText(ProviderSetting.LlamaCppLocal(), listOf(UIMessage.user("hi")), params.copy(sessionId = "chat")).toList()
            },
        )
    }

    @Test
    fun `a speed test counts as a use too`() {
        assertTrue(memoryAskedWhileItGenerates { provider.testSpeed("m.gguf") })
    }
}
