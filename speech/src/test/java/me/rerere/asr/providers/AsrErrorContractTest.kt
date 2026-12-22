package me.rerere.asr.providers

import android.Manifest
import android.app.Application
import android.media.AudioRecord
import android.os.Bundle
import android.speech.SpeechRecognizer
import java.io.IOException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import me.rerere.asr.ASRController
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.ASRStatus
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.shadows.ShadowSystemClock

/**
 * What every speech engine does when it fails: the message is on the state with a new nonce (the
 * composer shows an error only when the nonce moves), the microphone and the connection are closed
 * before that, the text heard so far stays, and the next start opens one connection. Four engines
 * never moved the nonce, and two left the microphone going to a paid service.
 *
 * One thing is no failure of the session: DashScope reports a single phrase it could not make out.
 * That shows its message the same way, and the dictation goes on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AsrErrorContractTest {

    private val app: Application = RuntimeEnvironment.getApplication()

    /** Every recorder the engines opened, with how often it was read. */
    private val microphones = ConcurrentHashMap<AudioRecord, AtomicInteger>()
    private val controllers = mutableListOf<ASRController>()

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        ShadowAudioRecord.setSourceProvider { record ->
            val reads = microphones.getOrPut(record) { AtomicInteger() }
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int, isBlocking: Boolean): Int {
                    Thread.sleep(10)
                    reads.incrementAndGet()
                    return sizeInBytes
                }
            }
        }
    }

    @After
    fun tearDown() {
        controllers.forEach { it.dispose() }
        ShadowLooper.idleMainLooper()
        ShadowAudioRecord.clearSource()
    }

    private class FakeSocket(private val request: Request) : WebSocket {
        @Volatile var cancelled = false
        val sent = AtomicInteger()
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String): Boolean = sent.incrementAndGet() > 0
        override fun send(bytes: ByteString): Boolean = sent.incrementAndGet() > 0
        override fun close(code: Int, reason: String?) = true
        override fun cancel() {
            cancelled = true
        }
    }

    private class FakeFactory : WebSocket.Factory {
        val sockets = CopyOnWriteArrayList<Pair<FakeSocket, WebSocketListener>>()
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
            FakeSocket(request).also { sockets += it to listener }
    }

    private fun waitFor(what: String, timeoutMs: Long = 15_000, done: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            ShadowLooper.idleMainLooper()
            if (done()) return
            check(System.nanoTime() < deadline) { what }
            Thread.sleep(5)
        }
    }

    private fun reads() = microphones.values.sumOf { it.get() }

    private fun assertMicrophonesReleased(engine: String) {
        waitFor("$engine: a recorder stays open") { microphones.keys.all { it.state == AudioRecord.STATE_UNINITIALIZED } }
        // The read that was going on when the recorder closed still ends; after it there are no more.
        // One that goes on recording is read every 10 ms, so its count never stands still.
        waitFor("$engine: it still records", timeoutMs = 2_000) {
            val before = reads()
            Thread.sleep(60)
            reads() == before
        }
    }

    /** One engine behind a socket: how the service delivers "hello" and how it fails. */
    private class SocketEngine(
        val name: String,
        val controller: ASRController,
        val factory: FakeFactory,
        val message: String,
        val hello: (WebSocketListener, WebSocket) -> Unit,
        val fail: (WebSocketListener, WebSocket) -> Unit,
    )

    private fun opened(socket: WebSocket) = Response.Builder()
        .request(socket.request()).protocol(Protocol.HTTP_1_1).code(101).message("Switching Protocols").build()

    private fun openAi(name: String, error: String) = FakeFactory().let { factory ->
        SocketEngine(
            name, OpenAIRealtimeASRController(app, factory, ASRProviderSetting.OpenAIRealtime(apiKey = "k")), factory, "quota used up",
            hello = { listener, socket ->
                listener.onMessage(socket, """{"type":"conversation.item.input_audio_transcription.completed","item_id":"i1","transcript":"hello"}""")
            },
            fail = { listener, socket -> listener.onMessage(socket, error) },
        )
    }

    private fun dashScope(name: String, error: String) = FakeFactory().let { factory ->
        SocketEngine(
            name, DashScopeASRController(app, factory, ASRProviderSetting.DashScope(apiKey = "k")), factory, "quota used up",
            hello = { listener, socket ->
                listener.onMessage(socket, """{"type":"conversation.item.input_audio_transcription.completed","item_id":"i1","transcript":"hello"}""")
            },
            fail = { listener, socket -> listener.onMessage(socket, error) },
        )
    }

    private fun volcengineFrame(type: Int, payload: String): ByteString {
        val bytes = payload.toByteArray()
        val body = ByteBuffer.allocate(if (type == 15) 8 else 4)
        if (type == 15) body.putInt(45000001)
        body.putInt(bytes.size)
        return (byteArrayOf(0x11, (type shl 4).toByte(), 0x10, 0) + body.array() + bytes).toByteString()
    }

    private fun volcengine() = FakeFactory().let { factory ->
        SocketEngine(
            "Volcengine", VolcengineASRController(app, factory, ASRProviderSetting.Volcengine(apiKey = "k")), factory, "ASR error 45000001: quota used up",
            hello = { listener, socket -> listener.onMessage(socket, volcengineFrame(9, """{"result":{"text":"hello"}}""")) },
            fail = { listener, socket -> listener.onMessage(socket, volcengineFrame(15, "quota used up")) },
        )
    }

    private fun streaming() = FakeFactory().let { factory ->
        val protocol = object : StreamingProtocol {
            override fun request() = Request.Builder().url("https://asr.example/stream").build()
            override fun finishMessage(): String? = null
            override fun read(text: String): List<StreamEvent> =
                if (text == "error") listOf(StreamEvent.Error("quota used up")) else listOf(StreamEvent.Final(text))
        }
        SocketEngine(
            "Streaming", StreamingASRController(app, factory, "test") { protocol }, factory, "quota used up",
            hello = { listener, socket -> listener.onMessage(socket, "hello") },
            fail = { listener, socket -> listener.onMessage(socket, "error") },
        )
    }

    private fun lostConnection(engine: SocketEngine) = SocketEngine(
        "${engine.name}, connection lost", engine.controller, engine.factory, "connection reset", engine.hello,
        fail = { listener, socket -> listener.onFailure(socket, IOException("connection reset"), null) },
    )

    private val serverError = """{"type":"error","error":{"message":"quota used up"}}"""
    private val transcriptionFailed =
        """{"type":"conversation.item.input_audio_transcription.failed","item_id":"i2","error":{"message":"quota used up"}}"""

    /** Starts [engine], lets it listen and hear "hello", and makes the service fail. */
    private fun failOnce(engine: SocketEngine) {
        val heard = CopyOnWriteArrayList<String>()
        engine.controller.start { heard += it }
        val (socket, listener) = engine.factory.sockets.last()
        listener.onOpen(socket, opened(socket))
        waitFor("${engine.name}: never listened") { engine.controller.state.value.status == ASRStatus.Listening }
        val readsBefore = reads()
        waitFor("${engine.name}: never recorded") { reads() > readsBefore + 2 && socket.sent.get() > 2 }
        engine.hello(listener, socket)
        waitFor("${engine.name}: heard $heard") { heard.lastOrNull() == "hello" }

        engine.fail(listener, socket)
        waitFor("${engine.name}: no error, state ${engine.controller.state.value}") { engine.controller.state.value.status == ASRStatus.Error }

        val failed = engine.controller.state.value
        assertEquals(engine.name, engine.message, failed.errorMessage)
        assertEquals("${engine.name}: the text heard so far stays", "hello", failed.transcript)
        assertTrue("${engine.name}: the connection is closed", socket.cancelled)
        assertMicrophonesReleased(engine.name)
        val sent = socket.sent.get()
        Thread.sleep(60)
        assertEquals("${engine.name}: it still sends", sent, socket.sent.get())
        assertEquals("${engine.name}: the text in the composer stays", "hello", heard.last())
    }

    private fun check(engine: SocketEngine) {
        controllers += engine.controller
        val untouched = engine.controller.state.value.errorNonce
        failOnce(engine)
        val first = engine.controller.state.value.errorNonce
        assertNotEquals("${engine.name}: the composer shows a message only when the nonce moves", untouched, first)
        assertEquals(1, engine.factory.sockets.size)

        // The same message again: a new nonce, over one new connection.
        failOnce(engine)
        assertNotEquals("${engine.name}: the same message shows again", first, engine.controller.state.value.errorNonce)
        assertEquals("${engine.name}: a start opens one connection", 2, engine.factory.sockets.size)

        // A start keeps the nonce: set back to zero, a quick second error looked like the first.
        val second = engine.controller.state.value.errorNonce
        engine.controller.start {}
        assertEquals(second, engine.controller.state.value.errorNonce)
        assertNull("${engine.name}: the old message goes", engine.controller.state.value.errorMessage)
    }

    @Test
    fun `OpenAI Realtime stops and says why`() {
        check(openAi("OpenAI error", serverError))
        check(openAi("OpenAI transcription failed", transcriptionFailed))
        check(lostConnection(openAi("OpenAI", serverError)))
    }

    @Test
    fun `DashScope stops and says why`() {
        check(dashScope("DashScope error", serverError))
        check(lostConnection(dashScope("DashScope", serverError)))
    }

    @Test
    fun `a phrase DashScope cannot make out shows its message, and the dictation goes on`() {
        val engine = dashScope("DashScope phrase", transcriptionFailed)
        controllers += engine.controller
        val heard = CopyOnWriteArrayList<String>()
        engine.controller.start { heard += it }
        val (socket, listener) = engine.factory.sockets.single()
        listener.onOpen(socket, opened(socket))
        waitFor("never listened") { engine.controller.state.value.status == ASRStatus.Listening }
        engine.hello(listener, socket)
        // What it guessed of the phrase so far goes with it; the phrases before it stay.
        listener.onMessage(socket, """{"type":"conversation.item.input_audio_transcription.delta","item_id":"i2","delta":"hrm"}""")
        waitFor("heard $heard") { heard.lastOrNull() == "hello hrm" }
        val before = engine.controller.state.value.errorNonce

        engine.fail(listener, socket)

        val warned = engine.controller.state.value
        assertEquals("quota used up", warned.errorMessage)
        assertNotEquals("the composer shows it", before, warned.errorNonce)
        assertEquals("it still listens", ASRStatus.Listening, warned.status)
        assertEquals("hello", warned.transcript)
        assertTrue("the connection stays", !socket.cancelled)
        val sent = socket.sent.get()
        val reads = reads()
        waitFor("it stopped recording or sending") { reads() > reads + 2 && socket.sent.get() > sent + 2 }

        // The next phrase is heard, and the same message shows again when it happens again.
        listener.onMessage(socket, """{"type":"conversation.item.input_audio_transcription.completed","item_id":"i3","transcript":"again"}""")
        waitFor("heard $heard") { heard.lastOrNull() == "hello again" }
        engine.fail(listener, socket)
        assertNotEquals(warned.errorNonce, engine.controller.state.value.errorNonce)
        assertEquals("one connection all along", 1, engine.factory.sockets.size)
    }

    @Test
    fun `Volcengine stops and says why`() {
        check(volcengine())
        check(lostConnection(volcengine()))
    }

    @Test
    fun `the streaming engines stop and say why`() {
        check(streaming())
        check(lostConnection(streaming()))
    }

    @Test
    fun `the phone's recognizer stops and says why`() {
        val controller = OnDeviceASRController(app, "en-US").also { controllers += it }
        fun failOnce(): Long {
            controller.start {}
            ShadowLooper.idleMainLooper()
            val recognizer = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            recognizer.triggerOnReadyForSpeech(Bundle())
            recognizer.triggerOnPartialResults(Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("hello")) })
            recognizer.triggerOnError(SpeechRecognizer.ERROR_AUDIO)
            ShadowLooper.idleMainLooper()
            val failed = controller.state.value
            assertEquals(ASRStatus.Error, failed.status)
            assertEquals("Microphone error", failed.errorMessage)
            assertEquals("hello", failed.transcript)
            assertTrue("the recognizer is closed", recognizer.isDestroyed)
            return failed.errorNonce
        }
        val first = failOnce()
        assertNotEquals(0L, first)
        assertNotEquals(first, failOnce())
    }

    // The two engines without a connection: pieces of the recording go up as separate requests.

    /** Answers each upload from [answers], the last one again and again. */
    private class Uploads(private val hello: String, vararg val answers: Int) {
        val count = AtomicInteger()

        /** Holds an answer back until it opens. */
        @Volatile var gate: CountDownLatch? = null

        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val code = answers[count.getAndIncrement().coerceAtMost(answers.lastIndex)]
            gate?.await(20, TimeUnit.SECONDS)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body((if (code == 200) hello else "wrong key").toResponseBody("application/json".toMediaType())).build()
        }.build()
    }

    private fun uploading(name: String, vararg answers: Int): Pair<ASRController, Uploads> {
        val uploads: Uploads
        val controller: ASRController
        if (name == "MiMo") {
            uploads = Uploads("""{"choices":[{"message":{"content":"hello"}}]}""", *answers)
            controller = MiMoASRController(app, uploads.client, ASRProviderSetting.MiMo(apiKey = "k", segmentDurationSec = 5))
        } else {
            uploads = Uploads("event: transcript.text.done\ndata: {\"text\":\"hello\"}\n\n", *answers)
            controller = StepASRController(app, uploads.client, ASRProviderSetting.Step(apiKey = "k", segmentDurationSec = 5))
        }
        controllers += controller
        return controller to uploads
    }

    /** The recording reaches the length of a piece, which sends it. */
    private fun nextPiece() = ShadowSystemClock.advanceBy(Duration.ofSeconds(6))

    private fun startAndRecord(name: String, controller: ASRController, heard: MutableList<String> = mutableListOf()) {
        val before = reads()
        controller.start { heard += it }
        waitFor("$name: never recorded") { reads() > before + 3 }
    }

    private fun bothUploaders(test: (String) -> Unit) = listOf("MiMo", "Step").forEach(test)

    @Test
    fun `a wrong key on the last upload shows its message, and the session is over`() = bothUploaders { name ->
        val (controller, _) = uploading(name, 401)
        startAndRecord(name, controller)

        controller.stop()
        waitFor("$name: never ended") { controller.state.value.status == ASRStatus.Idle }

        val first = controller.state.value
        assertTrue("$name: ${first.errorMessage}", first.errorMessage.orEmpty().contains("401"))
        assertNotEquals("$name: the composer shows it", 0L, first.errorNonce)
        assertMicrophonesReleased(name)

        startAndRecord(name, controller)
        controller.stop()
        waitFor("$name: never ended again") { controller.state.value.status == ASRStatus.Idle }
        assertNotEquals("$name: and shows it again", first.errorNonce, controller.state.value.errorNonce)
    }

    @Test
    fun `a piece that fails on the way ends the session and keeps the text so far`() = bothUploaders { name ->
        val (controller, uploads) = uploading(name, 200, 401)
        val heard = CopyOnWriteArrayList<String>()
        startAndRecord(name, controller, heard)
        nextPiece()
        waitFor("$name: the first piece was not heard: $heard") { heard.lastOrNull() == "hello" }
        nextPiece()
        waitFor("$name: no error, state ${controller.state.value}") { controller.state.value.status == ASRStatus.Error }

        val failed = controller.state.value
        assertTrue("$name: ${failed.errorMessage}", failed.errorMessage.orEmpty().contains("401"))
        assertNotEquals("$name: the composer shows it", 0L, failed.errorNonce)
        assertEquals("$name: the text so far stays", "hello", failed.transcript)
        assertMicrophonesReleased(name)
        // Nothing more goes up, not even when he taps Stop.
        val sent = uploads.count.get()
        controller.stop()
        nextPiece()
        Thread.sleep(100)
        ShadowLooper.idleMainLooper()
        assertEquals("$name: it still sends", sent, uploads.count.get())
        assertEquals("$name: the error stays", failed.errorNonce, controller.state.value.errorNonce)
        assertEquals("hello", heard.last())
    }

    @Test
    fun `a piece that fails while he taps Stop is the last one sent`() = bothUploaders { name ->
        val (controller, uploads) = uploading(name, 401)
        val gate = CountDownLatch(1).also { uploads.gate = it }
        startAndRecord(name, controller)
        nextPiece()
        waitFor("$name: nothing went up") { uploads.count.get() == 1 }
        val before = reads()
        waitFor("$name: there is more to send") { reads() > before + 3 }

        controller.stop()
        assertEquals(ASRStatus.Stopping, controller.state.value.status)
        gate.countDown()
        waitFor("$name: never ended") { controller.state.value.status == ASRStatus.Idle }

        assertTrue("$name: ${controller.state.value.errorMessage}", controller.state.value.errorMessage.orEmpty().contains("401"))
        // Step tries one upload three times; the rest of the recording is never sent.
        assertEquals(name, if (name == "MiMo") 1 else 3, uploads.count.get())
        assertEquals("$name: one error, not two", 1L, controller.state.value.errorNonce)
    }

    @Test
    fun `an ordinary stop is no error`() = bothUploaders { name ->
        val (controller, _) = uploading(name, 200)
        val heard = CopyOnWriteArrayList<String>()
        startAndRecord(name, controller, heard)
        controller.stop()
        waitFor("$name: never ended") { controller.state.value.status == ASRStatus.Idle && heard.lastOrNull() == "hello" }
        assertMicrophonesReleased(name)
        assertNull("$name: ${controller.state.value.errorMessage}", controller.state.value.errorMessage)
        assertEquals("$name: the recorder closing under its own read is not shown", 0L, controller.state.value.errorNonce)
    }
}
