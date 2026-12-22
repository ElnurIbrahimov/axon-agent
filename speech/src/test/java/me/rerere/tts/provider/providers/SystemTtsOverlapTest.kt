package me.rerere.tts.provider.providers

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import me.rerere.common.android.appTempFolder
import me.rerere.tts.model.TTSRequest
import me.rerere.tts.provider.TTSProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The System voice: the player asks for the piece playing now and the next two at once. Each request
 * replaced the engine's only listener, so the first "done" went to the last request, which read its
 * own empty file, and the other two waited for good: the second long reply read aloud was silent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SystemTtsOverlapTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val setting = TTSProviderSetting.SystemTTS()

    /** What one piece was started with: the engine's settings at that moment. */
    private data class Piece(val id: String, val text: String, val file: File, val language: String, val rate: Float, val pitch: Float)

    /** An engine that holds each piece until the test ends it, on a thread of its own as Android's does. */
    private class FakeEngine(val waiters: UtteranceWaiters) : SpeechEngine {
        val pieces = CopyOnWriteArrayList<Piece>()
        @Volatile var shutdowns = 0
        @Volatile var refuses = false
        /** Ends each piece at once, before the start call returns. */
        @Volatile var instant = false
        @Volatile private var language = ""
        @Volatile private var rate = 0f
        @Volatile private var pitch = 0f

        override fun hasVoice(locale: Locale) = true
        override fun setLanguage(locale: Locale): Boolean {
            language = locale.language
            Thread.sleep(5)
            return true
        }

        override fun setSpeechRate(rate: Float) {
            this.rate = rate
            Thread.sleep(5)
        }

        override fun setPitch(pitch: Float) {
            this.pitch = pitch
            Thread.sleep(5)
        }

        override fun synthesizeToFile(text: String, file: File, id: String): Boolean {
            if (refuses) return false
            file.writeText("")
            val piece = Piece(id, text, file, language, rate, pitch).also { pieces += it }
            if (instant) speak(piece)
            return true
        }

        override fun shutdown() {
            shutdowns++
        }

        private fun speak(piece: Piece) {
            piece.file.writeText("audio of ${piece.text}")
            waiters.finished(piece.id)
        }

        fun finish(text: String) = piece(text).let { piece -> thread { speak(piece) }.join() }
        fun fail(text: String) = piece(text).let { piece -> thread { waiters.failed(piece.id, -4) }.join() }
        private fun piece(text: String) = pieces.last { it.text == text }
    }

    private val engines = CopyOnWriteArrayList<FakeEngine>()
    private val comingUp = ConcurrentHashMap<FakeEngine, (Boolean) -> Unit>()

    /** Engines come up by themselves unless [startsItself] says otherwise. */
    @Volatile private var startsItself = true
    @Volatile private var configure: (FakeEngine) -> Unit = {}

    private fun provider(engineStartMs: Long = 10_000, pieceMs: Long = 20_000) = SystemTTSProvider(
        openEngine = { _, waiters, onReady ->
            FakeEngine(waiters).also { engine ->
                configure(engine)
                engines += engine
                comingUp[engine] = onReady
                if (startsItself) onReady(true)
            }
        },
        engineStartMs = engineStartMs,
        pieceMs = pieceMs,
    )

    private fun CoroutineScope.read(provider: SystemTTSProvider, text: String, setting: TTSProviderSetting.SystemTTS = this@SystemTtsOverlapTest.setting): Deferred<Result<String>> =
        async(Dispatchers.IO) { runCatching { String(provider.generateSpeech(context, setting, TTSRequest(text)).single().data) } }

    private suspend fun waitFor(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000
        while (!done()) {
            check(System.nanoTime() < deadline) { what }
            delay(5)
        }
    }

    private suspend fun started(pieces: Int) = waitFor("$pieces pieces never started: ${engines.map { it.pieces }}") { engines.sumOf { it.pieces.size } >= pieces }

    private fun tempFiles() = context.appTempFolder.listFiles().orEmpty().filter { it.name.startsWith("tts_") }

    @Test
    fun `three pieces at once each get their own audio, whatever order they end in`() = runBlocking {
        val provider = provider()
        // The engine is up already, as for the second reply read aloud.
        val first = read(provider, "zero")
        started(1)
        engines.single().finish("zero")
        assertEquals("audio of zero", first.await().getOrThrow())

        val pieces = listOf("one", "two", "three").map { read(provider, it) }
        started(4)
        listOf("three", "one", "two").forEach { engines.single().finish(it) }

        assertEquals(listOf("audio of one", "audio of two", "audio of three"), pieces.awaitAll().map { it.getOrThrow() })
        assertEquals(1, engines.size)
        assertEquals(emptyList<File>(), tempFiles())
    }

    @Test
    fun `an engine that answers before the start call returns loses nothing`() = runBlocking {
        configure = { it.instant = true }
        val provider = provider()
        assertEquals("audio of one", read(provider, "one").await().getOrThrow())
        assertEquals("audio of two", read(provider, "two").await().getOrThrow())
    }

    @Test
    fun `a piece that fails takes no other piece with it`() = runBlocking {
        val provider = provider()
        val pieces = listOf("one", "two", "three").map { read(provider, it) }
        started(3)
        engines.single().fail("two")
        val failure = pieces[1].await().exceptionOrNull()
        assertTrue(failure.toString(), failure is IOException)
        engines.single().finish("three")
        engines.single().finish("one")

        assertEquals("audio of one", pieces[0].await().getOrThrow())
        assertEquals("audio of three", pieces[2].await().getOrThrow())
        assertEquals("the engine is kept", 0, engines.single().shutdowns)
        assertEquals(emptyList<File>(), tempFiles())
    }

    @Test
    fun `a piece that never ends is given up, and the next one gets a new engine`() = runBlocking {
        val provider = provider(pieceMs = 2_000)
        val stuck = read(provider, "one")
        started(1)
        delay(200)
        val behindIt = read(provider, "two")
        started(2)

        assertEquals("The phone's voice engine did not answer", stuck.await().exceptionOrNull()?.message)
        assertEquals("the piece behind it does not wait out its own time", "The phone's voice engine was restarted", behindIt.await().exceptionOrNull()?.message)
        assertEquals("the stuck engine is shut down once", 1, engines.single().shutdowns)

        configure = { it.instant = true }
        assertEquals("audio of three", read(provider, "three").await().getOrThrow())
        assertEquals(2, engines.size)
        assertEquals(0, engines.last().shutdowns)
        assertEquals(emptyList<File>(), tempFiles())
    }

    @Test
    fun `an engine that takes no piece any more is replaced`() = runBlocking {
        configure = { it.refuses = true }
        val provider = provider()
        assertTrue(read(provider, "one").await().exceptionOrNull() is IOException)
        configure = { it.instant = true }
        assertEquals("audio of two", read(provider, "two").await().getOrThrow())
        assertEquals(listOf(1, 0), engines.map { it.shutdowns })
    }

    @Test
    fun `a text longer than the engine takes is an error of its own`() = runBlocking {
        val provider = provider()
        val reading = read(provider, "one")
        started(1)

        val failure = read(provider, "x".repeat(android.speech.tts.TextToSpeech.getMaxSpeechInputLength() + 1)).await().exceptionOrNull()

        assertTrue(failure.toString(), failure is IOException && failure !is VoiceEngineStuckException && "too long" in failure.message!!)
        assertEquals("the engine never saw it", 1, engines.single().pieces.size)
        assertEquals("and is kept", 0, engines.single().shutdowns)
        engines.single().finish("one")
        assertEquals("the piece it worked on is fine", "audio of one", reading.await().getOrThrow())
    }

    @Test
    fun `three requests on a cold start share one engine`() = runBlocking {
        startsItself = false
        val provider = provider()
        val pieces = listOf("one", "two", "three").map { read(provider, it) }
        waitFor("no engine was started") { engines.isNotEmpty() }
        delay(200)
        assertEquals(1, engines.size)
        thread { comingUp.getValue(engines.single())(true) }.join()
        started(3)
        listOf("one", "two", "three").forEach { engines.single().finish(it) }

        pieces.awaitAll().forEach { it.getOrThrow() }
        assertEquals(1, engines.size)
    }

    @Test
    fun `an engine that does not come up is an error, not a wait, and is tried again`() = runBlocking {
        startsItself = false
        val provider = provider(engineStartMs = 200)
        assertTrue("it never answered", read(provider, "one").await().exceptionOrNull() is IOException)
        assertEquals(1, engines.single().shutdowns)

        val second = read(provider, "two")
        waitFor("no second engine") { engines.size == 2 }
        comingUp.getValue(engines.last())(false)
        assertTrue("it said no", second.await().exceptionOrNull() is IOException)
        assertEquals(1, engines.last().shutdowns)

        startsItself = true
        configure = { it.instant = true }
        assertEquals("audio of three", read(provider, "three").await().getOrThrow())
    }

    @Test
    fun `language, speed and pitch stay with their own piece`() = runBlocking {
        configure = { it.instant = true }
        val provider = provider()
        val wanted = (1..12).map { i ->
            val text = if (i % 2 == 0) "Привет, это часть $i" else "Hello, this is piece $i"
            text to setting.copy(speechRate = 0.5f + i / 10f, pitch = 1.5f - i / 20f)
        }
        wanted.map { (text, own) -> read(provider, text, own) }.awaitAll().forEach { it.getOrThrow() }

        val started = engines.single().pieces.associateBy { it.text }
        wanted.forEach { (text, own) ->
            val piece = started.getValue(text)
            assertEquals(text, own.speechRate, piece.rate)
            assertEquals(text, own.pitch, piece.pitch)
            assertEquals(text, if ("Привет" in text) "ru" else Locale.getDefault().language, piece.language)
        }
    }

    @Test
    fun `stopping a read leaves no file and no wait behind`() = runBlocking {
        val provider = provider()
        val stopped = listOf("one", "two", "three").map { read(provider, it) }
        started(3)
        assertEquals("precondition: the engine writes into three files", 3, tempFiles().size)
        stopped.forEach { it.cancelAndJoin() }

        assertEquals(emptyList<File>(), tempFiles())
        assertEquals(0, engines.single().waiters.count)
        // The engine still works through what was queued; that reaches nobody, and the next read is fine.
        engines.single().finish("one")
        tempFiles().forEach { it.delete() }
        val next = read(provider, "four")
        started(4)
        engines.single().finish("four")
        assertEquals("audio of four", next.await().getOrThrow())
        assertEquals("the engine is kept", 1, engines.size)
        assertFalse(tempFiles().any())
    }
}
