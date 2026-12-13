package me.rerere.llamacpp

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Saved prompt starts: a key that changes with anything the saved state depends on, the least
 * recently used going first beyond the budget, and the runtime asking native code to save a chat's
 * start once and to load it for the next chat that starts the same way, only while the switch is on.
 */
class PromptStartsTest {

    private val dir: File = Files.createTempDirectory("prompt-starts").toFile()

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private val owner = PromptStarts.Owner(
        modelPath = "/data/models/spark.gguf",
        modelBytes = 2_412_137_088L,
        modelModifiedMs = 1_765_000_000_000L,
        buildCommit = "9b2d800",
        stateSettings = "rope_ctx=short;type_k=f16;type_v=f16;swa_full=0;flash_attn=auto;n_seq=1",
    )
    private val start = PromptStarts.Start(tokens = 1_200, hash = "00c0ffee00c0ffee")

    @Test
    fun `any change in the model file, the build, the cache settings or the start gives a new key`() {
        val key = PromptStarts.key(owner, start)
        assertEquals("a sha256 in hex", 64, key.length)
        assertTrue(key.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals("the same inputs, the same key", key, PromptStarts.key(owner.copy(), start.copy()))

        val changed = listOf(
            owner.copy(modelPath = "/data/models/other.gguf") to start,
            owner.copy(modelBytes = owner.modelBytes + 1) to start,
            owner.copy(modelModifiedMs = owner.modelModifiedMs + 1) to start,
            owner.copy(buildCommit = "1510439") to start,
            owner.copy(stateSettings = owner.stateSettings.replace("rope_ctx=short", "rope_ctx=long")) to start,
            owner.copy(stateSettings = owner.stateSettings.replace("n_seq=1", "n_seq=2")) to start,
            owner.copy(stateSettings = owner.stateSettings.replace("type_k=f16", "type_k=q8_0")) to start,
            owner.copy(stateSettings = owner.stateSettings.replace("type_v=f16", "type_v=q8_0")) to start,
            owner.copy(stateSettings = owner.stateSettings.replace("swa_full=0", "swa_full=1")) to start,
            owner.copy(stateSettings = owner.stateSettings.replace("flash_attn=auto", "flash_attn=enabled")) to start,
            owner to start.copy(tokens = 1_201),
            owner to start.copy(hash = "00c0ffee00c0ffef"),
        ).map { (o, s) -> PromptStarts.key(o, s) }
        assertTrue("each change gives a key of its own: $changed", changed.none { it == key })
        assertEquals(changed.size, changed.distinct().size)
    }

    @Test
    fun `the start an applied blob carries is read, and a blob without one has none`() {
        assertEquals(start, PromptStarts.startOf(blob(1_200, "00c0ffee00c0ffee")))
        assertNull(PromptStarts.startOf(JSONObject().put("prompt", "hi").put("shared_start_tokens", 0).toString()))
        assertNull(PromptStarts.startOf("{}"))
    }

    @Test
    fun `beyond the budget the least recently used go, never the one just saved`() {
        var now = 10_000L
        val starts = PromptStarts(dir, budgetBytes = 1_000, clockMs = { now }, usableBytes = { Long.MAX_VALUE / 2 })
        val a = file("a", 400, modified = 1_000)
        val b = file("b", 400, modified = 2_000)
        val leftover = File(dir, "c.state.tmp").apply { writeBytes(ByteArray(100)) }
        val c = file("c", 400, modified = 3_000)

        starts.evictFor(c)
        assertFalse("the oldest went", a.exists())
        assertTrue(b.exists() && c.exists())
        assertFalse("a save the process did not survive leaves nothing behind", leftover.exists())

        // A chat asks for b: now the one used last, so c is the oldest when d is saved.
        now = 20_000L
        assertTrue(starts.requestFor("b")!!.load)
        assertEquals(20_000L, b.lastModified())
        val d = file("d", 400, modified = 5_000)
        now = 30_000L
        starts.record(PromptStartRequest(d.path, load = false, saveMaxBytes = 1_000), PromptStartOutcome.SAVED)
        assertFalse("the least recently used went", c.exists())
        assertTrue(b.exists() && d.exists())
        assertEquals(PromptStarts.Summary(2, 800), starts.summary())
    }

    @Test
    fun `a start is saved only within the budget and the storage it may take`() {
        var usable = Long.MAX_VALUE / 2
        val starts = PromptStarts(dir, budgetBytes = 1_000, usableBytes = { usable })
        val request = starts.requestFor("k1")!!
        assertFalse("nothing saved yet: save it", request.load)
        assertEquals("the budget", 1_000L, request.saveMaxBytes)

        usable = PromptStarts.FREE_RESERVE_BYTES + 300
        assertEquals("what leaves the reserve free", 300L, starts.requestFor("k1")!!.saveMaxBytes)

        usable = PromptStarts.FREE_RESERVE_BYTES - 1
        assertNull("no room: nothing to ask", starts.requestFor("k1"))
        File(request.path).writeBytes(ByteArray(10))
        val load = starts.requestFor("k1")!!
        assertTrue("a saved one is loaded even then", load.load)
        assertEquals("and is not saved again", 0L, load.saveMaxBytes)
    }

    @Test
    fun `a chat saves its start, the next chat that starts the same way loads it, and another start gets its own file`() = runBlocking {
        val native = StartNative()
        val runtime = loaded(native)

        runtime.generate(blob(600, "aaaa"), 8, chat = true, savedStarts = true) { true }
        val saved = native.asked.single()!!
        assertFalse("the first chat saves", saved.load)
        assertTrue(File(saved.path).isFile)
        assertEquals(dir, File(saved.path).parentFile)

        runtime.generate(blob(600, "aaaa"), 8, chat = true, savedStarts = true) { true }
        val loadedStart = native.asked.last()!!
        assertTrue("the next one loads it", loadedStart.load)
        assertEquals(saved.path, loadedStart.path)

        runtime.generate(blob(600, "bbbb"), 8, chat = true, savedStarts = true) { true }
        val other = native.asked.last()!!
        assertFalse("another system prompt or tools: another start, saved anew", other.load)
        assertNotEquals(saved.path, other.path)
        assertEquals(2, PromptStarts(dir).summary().count)
        runtime.unload()
    }

    @Test
    fun `another model or cache settings key the same start apart`() = runBlocking {
        val native = StartNative()
        val runtime = loaded(native)
        runtime.generate(blob(600, "aaaa"), 8, chat = true, savedStarts = true) { true }
        val first = native.asked.last()!!.path

        native.settings = "rope_ctx=short;type_k=q8_0"
        runtime.load("/m/a.gguf", emptyList(), 0, { plenty })
        runtime.generate(blob(600, "aaaa"), 8, chat = true, savedStarts = true) { true }
        assertNotEquals("another cache type", first, native.asked.last()!!.path)

        runtime.load("/m/b.gguf", emptyList(), 0, { plenty })
        runtime.generate(blob(600, "aaaa"), 8, chat = true, savedStarts = true) { true }
        assertEquals("another model", 3, native.asked.map { it!!.path }.distinct().size)
        runtime.unload()
    }

    @Test
    fun `a deleted model's saved starts go with it, another model's stay`() = runBlocking {
        val native = StartNative()
        val runtime = loaded(native)
        runtime.generate(blob(600, "aaaa"), 8, chat = true, savedStarts = true) { true }
        val aStart = File(native.asked.last()!!.path)
        // What a save of it the process did not survive would have left.
        val aLeftover = File(aStart.path + ".tmp").apply { writeBytes(ByteArray(10)) }
        runtime.load("/m/b.gguf", emptyList(), 0, { plenty })
        runtime.generate(blob(600, "aaaa"), 8, chat = true, savedStarts = true) { true }
        val bStart = File(native.asked.last()!!.path)
        assertTrue(aStart.isFile && bStart.isFile)

        LlamaCppProvider.deleteUnder(runtime, java.util.concurrent.atomic.AtomicReference("/m/b.gguf"), kotlinx.coroutines.sync.Mutex(), "/m/a.gguf") {}

        assertFalse("the deleted model's start went", aStart.exists())
        assertFalse(aLeftover.exists())
        assertTrue("another model's stays", bStart.isFile)
        assertEquals("and so does the model loaded", "/m/b.gguf", runtime.loadedModelPath)
        runtime.unload()
    }

    @Test
    fun `a helper, a short start, or a context that cannot say its settings neither saves nor loads`() = runBlocking {
        val native = StartNative()
        val runtime = loaded(native)

        runtime.generate(blob(600, "aaaa"), 8, chat = false, savedStarts = true) { true }
        runtime.generate(blob(PromptStarts.MIN_TOKENS - 1, "aaaa"), 8, chat = true, savedStarts = true) { true }
        runtime.generate("{}", 8, chat = true, savedStarts = true) { true }
        native.settings = null
        runtime.load("/m/b.gguf", emptyList(), 0, { plenty })
        runtime.generate(blob(600, "aaaa"), 8, chat = true, savedStarts = true) { true }

        assertEquals(listOf<PromptStartRequest?>(null, null, null, null), native.asked)
        assertTrue(PromptStarts(dir).isEmpty())
        runtime.unload()
    }

    @Test
    fun `the switch off loads and saves nothing and empties the folder`() = runBlocking {
        val native = StartNative()
        val runtime = loaded(native)
        runtime.generate(blob(600, "aaaa"), 8, chat = true, savedStarts = true) { true }
        assertEquals(1, PromptStarts(dir).summary().count)

        runtime.generate(blob(600, "aaaa"), 8, chat = true, savedStarts = false) { true }
        assertNull("off: native code is given no start", native.asked.last())
        assertTrue("off: the saved ones are deleted", PromptStarts(dir).isEmpty())

        runtime.generate(blob(600, "aaaa"), 8, chat = true, savedStarts = true) { true }
        assertFalse("on again: saved anew", native.asked.last()!!.load)
        runtime.unload()
    }

    @Test
    fun `turned off while a prompt is read, the switch stops its save, and the files go once the load lock is free`() = runBlocking {
        val native = StartNative()
        val runtime = loaded(native)
        val loadMutex = kotlinx.coroutines.sync.Mutex()
        // The owner turns it off while the chat that read it as on is reading its prompt.
        native.whileReading = { runtime.savedStartsAllowed = false }
        runtime.generate(blob(600, "aaaa"), 8, chat = true, savedStarts = true) { true }
        assertNotNull("the request was made while it was on", native.asked.single())
        assertTrue("nothing was saved after it went off", PromptStarts(dir).isEmpty())

        // A request that read the switch as on before it went off is given no start either.
        native.whileReading = {}
        runtime.generate(blob(600, "aaaa"), 8, chat = true, savedStarts = true) { true }
        assertNull(native.asked.last())

        // Off deletes the saved ones only once no generation holds the load lock.
        runtime.savedStartsAllowed = true
        runtime.generate(blob(600, "bbbb"), 8, chat = true, savedStarts = true) { true }
        assertEquals(1, PromptStarts(dir).summary().count)
        loadMutex.lock()
        val switching = launch(kotlinx.coroutines.Dispatchers.IO) { LlamaCppProvider.switchSavedStarts(runtime, loadMutex, on = false) }
        Thread.sleep(200)
        assertFalse("off at once", runtime.savedStartsAllowed)
        assertEquals("still there while a generation holds the lock", 1, PromptStarts(dir).summary().count)
        loadMutex.unlock()
        switching.join()
        assertTrue("deleted once it is free", PromptStarts(dir).isEmpty())

        LlamaCppProvider.switchSavedStarts(runtime, loadMutex, on = true)
        assertTrue(runtime.savedStartsAllowed)
        runtime.unload()
    }

    @Test
    fun `a save makes room under the budget, and a start that did not load is gone`() = runBlocking {
        val old = file("old", 400, modified = 1_000)
        val native = StartNative(savedBytes = 400)
        val runtime = loaded(native, PromptStarts(dir, budgetBytes = 700, usableBytes = { Long.MAX_VALUE / 2 }))

        runtime.generate(blob(600, "aaaa"), 8, chat = true, savedStarts = true) { true }
        assertFalse("the older start made room for the new one", old.exists())
        val saved = File(native.asked.last()!!.path)
        assertTrue(saved.isFile)

        native.loadFails = true
        runtime.generate(blob(600, "aaaa"), 8, chat = true, savedStarts = true) { true }
        assertTrue(native.asked.last()!!.load)
        assertFalse("dropped", saved.exists())
        runtime.unload()
    }

    private val plenty = 12_000_000_000L

    private suspend fun loaded(native: StartNative, starts: PromptStarts = PromptStarts(dir, usableBytes = { Long.MAX_VALUE / 2 })) =
        LlamaCppRuntime(native, fastCores = emptyList(), promptStarts = starts).also {
            it.load("/m/a.gguf", emptyList(), 0, { plenty })
        }

    private fun blob(tokens: Int, hash: String): String =
        JSONObject().put("prompt", "p").put("shared_start_tokens", tokens).put("shared_start_hash", hash).toString()

    private fun file(name: String, bytes: Int, modified: Long): File =
        File(dir, "$name.state").apply {
            writeBytes(ByteArray(bytes))
            setLastModified(modified)
        }

    /** Records the start each generation was given (null for none) and acts on it as native code
     *  would, once the switch as it is now allows it: a save writes the file, a load reports it
     *  loaded, or dropped when [loadFails]. [whileReading] runs before that, as the prompt is read. */
    private class StartNative(private val savedBytes: Int = 300) : LlamaCppNative by NoopNative() {
        val asked = mutableListOf<PromptStartRequest?>()
        var settings: String? = "rope_ctx=short;type_k=f16"
        var loadFails = false
        var whileReading: () -> Unit = {}

        override fun stateSettings(ctxHandle: Long): String? = settings

        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            asked += null
            return GenerationStop.END
        }

        override fun generateWithStart(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            start: PromptStartRequest,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            startAllowed: () -> Boolean,
            onStart: (PromptStartOutcome, Long) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            asked += start
            whileReading()
            if (!startAllowed()) return GenerationStop.END
            val file = File(start.path)
            when {
                start.load && loadFails -> {
                    file.delete()
                    onStart(PromptStartOutcome.DROPPED, 0)
                }
                start.load -> onStart(PromptStartOutcome.LOADED, file.length())
                else -> {
                    assertNotNull(start.saveMaxBytes)
                    file.writeBytes(ByteArray(savedBytes))
                    onStart(PromptStartOutcome.SAVED, savedBytes.toLong())
                }
            }
            return GenerationStop.END
        }
    }
}
