package me.rerere.rikkahub.ui.pages.setting.locallm

import android.app.Application
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.llamacpp.ChatInProgressException
import me.rerere.llamacpp.LlamaCppLoadGuard
import me.rerere.llamacpp.SpeedTestResult
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.litert.LiteRtRuntime
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.api.HuggingFaceAPI
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.model.HfModelDetail
import me.rerere.rikkahub.data.model.HfModelSearchResult
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import javax.crypto.KeyGenerator

/**
 * The llama.cpp settings tile's model: its switches, the speed test, a delete that forgets
 * every flag of the file, an import that shows progress at once, and a search that says "nothing
 * found" only after one ran.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingLocalLlmLlamaCppTest {

    private class Memory : DataStore<Preferences> {
        private val lock = Mutex()
        val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            lock.withLock { transform(state.value).also { state.value = it } }
    }

    /** Answers every search with [results]. */
    private class FakeHf(var results: List<HfModelSearchResult> = emptyList()) : HuggingFaceAPI {
        var searches = 0
        override suspend fun searchModels(search: String, filter: String, limit: Int): List<HfModelSearchResult> {
            searches++
            return results
        }

        /** The commit the repo stands at; each lookup waits for [lookup]. */
        val sha = "0f1e2d3c4b5a69788796a5b4c3d2e1f001122334"
        val lookup = CompletableDeferred<Unit>()
        var lookups = 0
        override suspend fun getModel(repoId: String, blobs: Boolean): HfModelDetail {
            lookups++
            lookup.await()
            return HfModelDetail(id = repoId, sha = sha)
        }
    }

    /** Refuses every download (503) and keeps the address and the Range it was asked for. */
    private class Downloads {
        val asked = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String?>>()
        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            asked += request.url.toString() to request.header("Range")
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).code(503).message("busy")
                .body("".toResponseBody(null)).build()
        }.build()
    }

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val scope = AppScope()
    private lateinit var prefs: LocalRuntimePreferences
    private val hf = FakeHf()
    private val vms = mutableListOf<SettingLocalLlmViewModel>()
    private val loaded = MutableStateFlow<me.rerere.llamacpp.LoadedModel?>(null)

    @Before
    fun setUp() {
        startKoin { modules(module { single { PebbleEngine.Builder().build() } }) }
        prefs = LocalRuntimePreferences(app, Memory())
    }

    @After
    fun tearDown() {
        vms.forEach { it.viewModelScope.cancel() }
        scope.cancel()
        stopKoin()
    }

    private fun vm(
        speedTest: suspend (String) -> SpeedTestResult = { error("not asked") },
        delete: suspend (String, suspend () -> Unit) -> Unit = { _, removeFileAndFlags -> removeFileAndFlags() },
        facts: suspend (String) -> me.rerere.llamacpp.LlamaCppLoadFacts? = { null },
        savedStarts: suspend (Boolean) -> Unit = {},
        httpClient: OkHttpClient = OkHttpClient(),
    ) =
        SettingLocalLlmViewModel(
            runtime = LocalRuntime.LlamaCpp,
            context = app,
            prefs = prefs,
            liteRtRuntime = LiteRtRuntime(app),
            httpClient = httpClient,
            settingsStore = SettingsStore(app, scope, Memory(), SecretKeyProvider { key }),
            hfApi = hf,
            llamaCppTemplateThinks = { null },
            llamaCppLoadFacts = facts,
            llamaCppSpeedTest = speedTest,
            llamaCppLoadedModel = { loaded },
            llamaCppDelete = delete,
            llamaCppSavedStarts = savedStarts,
        ).also { vms += it }

    private fun waitUntil(condition: suspend () -> Boolean) = runBlocking {
        val deadline = System.currentTimeMillis() + 20_000
        while (!condition()) {
            assertTrue("timed out", System.currentTimeMillis() < deadline)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    @Test
    fun `a searched model is asked for at a commit, once however often he taps`() {
        val downloads = Downloads()
        val vm = vm(httpClient = downloads.client)

        vm.installFromHuggingFace("someone/model-GGUF", "model.gguf")
        assertNotNull("the button is off before the commit is known", vm.downloadProgress.value)
        vm.installFromHuggingFace("someone/model-GGUF", "model.gguf")
        waitUntil { hf.lookups > 0 }
        hf.lookup.complete(Unit)
        waitUntil { vm.downloadProgress.value == null }

        assertEquals(listOf("https://huggingface.co/someone/model-GGUF/resolve/${hf.sha}/model.gguf" to null), downloads.asked.toList())
        assertEquals(1, hf.lookups)
    }

    @Test
    fun `an unfinished searched model goes on from the commit it started at`() {
        val started = "https://huggingface.co/someone/model-GGUF/resolve/cd0c74c575b5c416f3011b5b4c298077f26ca8c2/model.gguf"
        val target = me.rerere.locallm.ModelInstall.targetFile(me.rerere.locallm.ModelInstall.localModelsDir(app), LocalRuntime.LlamaCpp, "model.gguf")
        target.parentFile!!.mkdirs()
        val partial = File(target.path + ".partial").apply { writeText("GGUF") }
        val note = File(target.path + ".partial.url").apply { writeText(started) }
        hf.lookup.complete(Unit)
        val downloads = Downloads()
        val vm = vm(httpClient = downloads.client)
        try {
            // The repo stands at another commit by now.
            vm.installFromHuggingFace("someone/model-GGUF", "model.gguf")
            waitUntil { vm.downloadProgress.value == null }
            assertEquals(listOf<Pair<String, String?>>(started to "bytes=4-"), downloads.asked.toList())
            assertEquals("no need to ask", 0, hf.lookups)

            // Another repo's file of the same name is another file.
            vm.installFromHuggingFace("another/model-GGUF", "model.gguf")
            waitUntil { vm.downloadProgress.value == null }
            assertEquals("https://huggingface.co/another/model-GGUF/resolve/${hf.sha}/model.gguf" to null, downloads.asked.last())
        } finally {
            partial.delete()
            note.delete()
        }
    }

    @Test
    fun `both switches start on and are stored as the owner sets them`() = runBlocking {
        val vm = vm()
        assertTrue(prefs.pinThreads(LocalRuntime.LlamaCpp))
        assertTrue(prefs.checkpoints(LocalRuntime.LlamaCpp))

        vm.setPinThreads(false)
        vm.setCheckpoints(false)
        waitUntil { !prefs.pinThreads(LocalRuntime.LlamaCpp) && !prefs.checkpoints(LocalRuntime.LlamaCpp) }

        vm.setCheckpoints(true)
        waitUntil { prefs.checkpoints(LocalRuntime.LlamaCpp) }
        assertFalse("the other switch is left as it was", prefs.pinThreads(LocalRuntime.LlamaCpp))
    }

    @Test
    fun `saved prompt starts start on, and the switch is stored, then told to llama cpp`() = runBlocking {
        val told = java.util.concurrent.CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
        val vm = vm(savedStarts = { on -> told += on to prefs.savedStarts(LocalRuntime.LlamaCpp) })
        assertTrue(prefs.savedStarts(LocalRuntime.LlamaCpp))

        vm.setSavedStarts(false)
        waitUntil { told.size == 1 }
        vm.setSavedStarts(true)
        waitUntil { told.size == 2 }
        assertEquals("each told after it was stored", listOf(false to false, true to true), told.toList())
        assertTrue("the other switches are left as they were", prefs.pinThreads(LocalRuntime.LlamaCpp) && prefs.checkpoints(LocalRuntime.LlamaCpp))
    }

    @Test
    fun `a speed test reports its speeds, and one at a time`() {
        val answer = CompletableDeferred<SpeedTestResult>()
        var asked = 0
        val vm = vm(speedTest = { asked++; answer.await() })

        vm.testSpeed("a.gguf")
        assertEquals(SettingLocalLlmViewModel.SpeedTestState.Running("a.gguf"), vm.speedTest.value)
        vm.testSpeed("b.gguf")
        waitUntil { asked == 1 }

        val result = SpeedTestResult(512, 51.2, 64, 8.0)
        answer.complete(result)
        waitUntil { vm.speedTest.value is SettingLocalLlmViewModel.SpeedTestState.Done }
        assertEquals(SettingLocalLlmViewModel.SpeedTestState.Done("a.gguf", result), vm.speedTest.value)
        assertEquals("the second asked while one ran was not started", 1, asked)
    }

    @Test
    fun `a speed test asked while a chat replies says so`() {
        val vm = vm(speedTest = { throw ChatInProgressException() })
        vm.testSpeed("a.gguf")
        waitUntil { vm.speedTest.value is SettingLocalLlmViewModel.SpeedTestState.Busy }
    }

    @Test
    fun `a speed test whose native library cannot load fails instead of crashing the app`() {
        val vm = vm(speedTest = { throw UnsatisfiedLinkError("dlopen failed: library \"libllama_jni.so\" not found") })
        vm.testSpeed("a.gguf")
        waitUntil { vm.speedTest.value is SettingLocalLlmViewModel.SpeedTestState.Failed }
        assertEquals(
            SettingLocalLlmViewModel.SpeedTestState.Failed("a.gguf", "dlopen failed: library \"libllama_jni.so\" not found"),
            vm.speedTest.value,
        )
    }

    @Test
    fun `a stopped speed test leaves nothing behind`() {
        val started = CompletableDeferred<Unit>()
        val vm = vm(speedTest = {
            started.complete(Unit)
            CompletableDeferred<SpeedTestResult>().await()
        })
        vm.testSpeed("a.gguf")
        waitUntil { started.isCompleted }
        vm.cancelSpeedTest()
        assertNull(vm.speedTest.value)
    }

    @Test
    fun `deleting a model forgets its ceiling, speeds and load marker, and only its own`() = runBlocking {
        val runtime = LocalRuntime.LlamaCpp
        val dir = File(app.filesDir, "local-models/llamacpp").apply { mkdirs() }
        val gone = File(dir, "gone.gguf").apply { writeText("GGUF") }
        // The digest a URL install with no catalog checksum pinned, and an interrupted download.
        val pinned = File(gone.path + ".sha256").apply { writeText("ab".repeat(32)) }
        val partial = File(gone.path + ".partial").apply { writeText("GG") }
        prefs.addInstalledModel(runtime, "gone.gguf", gone.absolutePath)
        prefs.addInstalledModel(runtime, "kept.gguf", File(dir, "kept.gguf").absolutePath)
        prefs.setContextCap(runtime, "gone.gguf", LocalRuntimePreferences.ContextCap(8192, 16384, System.currentTimeMillis()))
        prefs.recordSpeed(runtime, "gone.gguf", "CPU", 4, newTokens = 512, promptMs = 10_000, decodedTokens = 64, decodeMs = 8_000, fixedCostMs = 500)
        prefs.recordSpeed(runtime, "kept.gguf", "CPU", 4, newTokens = 512, promptMs = 10_000, decodedTokens = 64, decodeMs = 8_000, fixedCostMs = 500)
        val guard = LlamaCppLoadGuard(app)
        // The marker as the next launch would read it (markerFromEarlierProcess skips this process's own).
        val marker = {
            app.getSharedPreferences("llamacpp_load_guard", android.content.Context.MODE_PRIVATE)
                .getString("load", null)?.let(me.rerere.llamacpp.LoadMarker::decode)
        }
        guard.arm("gone.gguf", 16384)
        assertEquals("gone.gguf", marker()?.fileName)

        vm().deleteModel("gone.gguf")
        waitUntil { "gone.gguf" !in prefs.installedModels(runtime) }
        waitUntil { marker() == null }

        assertFalse(gone.exists())
        assertFalse("a pinned digest would fail the next install of a re-uploaded file", pinned.exists())
        assertFalse(partial.exists())
        assertNull(prefs.contextCap(runtime, "gone.gguf"))
        assertNull(prefs.speedSample(runtime, "gone.gguf", "CPU", 4))
        assertNotNull("another model's speed stays", prefs.speedSample(runtime, "kept.gguf", "CPU", 4))

        guard.arm("kept.gguf", 8192)
        val other = vm()
        other.deleteModel("missing.gguf")
        waitUntil { other.errorMessage.value == null }
        Thread.sleep(200)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("another model's marker stays", "kept.gguf", marker()?.fileName)
        guard.disarm()
    }

    @Test
    fun `an import shows its progress at once and a second one waits`() {
        val vm = vm()
        // The copy runs on IO; held there, it cannot finish (and clear the progress) before the checks.
        val copying = java.util.concurrent.CountDownLatch(1)
        val first = object : java.io.InputStream() {
            override fun read(): Int = read(ByteArray(1), 0, 1)
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                copying.await(10, java.util.concurrent.TimeUnit.SECONDS)
                return -1
            }
        }
        vm.installPickedFile(first, "picked.gguf")
        assertNotNull("progress before the copy reports anything", vm.downloadProgress.value)

        val second = object : ByteArrayInputStream(ByteArray(0)) {
            var closed = false
            override fun close() {
                closed = true
            }
        }
        vm.installPickedFile(second, "other.gguf")
        assertTrue("a refused import closes its stream", second.closed)
        copying.countDown()
    }

    @Test
    fun `nothing found is said only after a search came back empty`() {
        val vm = vm()
        assertFalse("no search ran yet", vm.hfSearchAnswered.value)

        vm.searchHuggingFace("nanbeige")
        waitUntil { hf.searches == 1 && !vm.hfSearchInProgress.value }
        assertTrue(vm.hfSearchAnswered.value)
        assertTrue(vm.hfSearchResults.value.isEmpty())
    }

    @Test
    fun `the cards' load facts are asked for every installed model`() = runBlocking {
        prefs.addInstalledModel(LocalRuntime.LlamaCpp, "a.gguf", "/m/a.gguf")
        prefs.addInstalledModel(LocalRuntime.LlamaCpp, "b.gguf", "/m/b.gguf")
        val asked = mutableListOf<String>()
        val vm = SettingLocalLlmViewModel(
            runtime = LocalRuntime.LlamaCpp,
            context = app,
            prefs = prefs,
            liteRtRuntime = LiteRtRuntime(app),
            httpClient = OkHttpClient(),
            settingsStore = SettingsStore(app, scope, Memory(), SecretKeyProvider { key }),
            hfApi = hf,
            llamaCppTemplateThinks = { null },
            llamaCppLoadFacts = { id ->
                synchronized(asked) { asked += id }
                me.rerere.llamacpp.LlamaCppLoadFacts(4096, 2_000_000_000L, false, 4, true, "CPU")
            },
            llamaCppLoadedModel = { loaded },
        ).also { vms += it }
        // The card's screen collects it.
        val screen = CoroutineScope(Dispatchers.Default)
        screen.launch { vm.llamaCppLoadFactsByModel.collect {} }
        waitUntil { vm.llamaCppLoadFactsByModel.value.keys == setOf("a.gguf", "b.gguf") }
        assertEquals(setOf("a.gguf", "b.gguf"), synchronized(asked) { asked.toSet() })

        // A chat loads a model: the cards are measured again.
        loaded.value = me.rerere.llamacpp.LoadedModel("/m/a.gguf", me.rerere.llamacpp.LlamaCppLoadSettings(), 2_000_000_000L)
        waitUntil { synchronized(asked) { asked.size } >= 4 }
        assertEquals("what it holds counts as free for an install", 2_000_000_000L, vm.llamaCppReclaimableBytes())
        screen.cancel()
    }

    @Test
    fun `a model is not deleted while a chat replies, and the owner is told`() = runBlocking {
        val runtime = LocalRuntime.LlamaCpp
        prefs.addInstalledModel(runtime, "busy.gguf", "/m/busy.gguf")
        val vm = vm(delete = { _, _ -> throw ChatInProgressException() })
        vm.deleteModel("busy.gguf")
        waitUntil { vm.errorMessage.value != null }
        assertEquals("A chat is replying on llama.cpp. Delete the model when the reply is done.", vm.errorMessage.value)
        assertTrue("its file and flags stay", "busy.gguf" in prefs.installedModels(runtime))
    }

    @Test
    fun `a stopped speed test still measures the cards again`() = runBlocking {
        prefs.addInstalledModel(LocalRuntime.LlamaCpp, "a.gguf", "/m/a.gguf")
        val started = CompletableDeferred<Unit>()
        var asked = 0
        val vm = vm(
            speedTest = {
                started.complete(Unit)
                CompletableDeferred<SpeedTestResult>().await()
            },
            facts = { asked++; null },
        )
        val screen = CoroutineScope(Dispatchers.Default)
        screen.launch { vm.llamaCppLoadFactsByModel.collect {} }
        waitUntil { asked >= 1 }
        val before = asked
        vm.testSpeed("a.gguf")
        waitUntil { started.isCompleted }
        vm.cancelSpeedTest()
        waitUntil { asked > before }
        screen.cancel()
    }
}
