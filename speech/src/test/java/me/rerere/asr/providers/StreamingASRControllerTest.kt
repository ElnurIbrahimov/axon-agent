package me.rerere.asr.providers

import android.Manifest
import android.app.Application
import me.rerere.asr.ASRStatus
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** Streaming speech input: the socket's own error is what the user sees, and a restart closes the old socket. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StreamingASRControllerTest {

    private val app: Application = org.robolectric.RuntimeEnvironment.getApplication()

    private class FakeSocket(private val request: Request) : WebSocket {
        var cancelled = false
        var closed = false
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String) = true
        override fun send(bytes: ByteString) = true
        override fun close(code: Int, reason: String?): Boolean {
            closed = true
            return true
        }
        override fun cancel() {
            cancelled = true
        }
    }

    private class FakeFactory : WebSocket.Factory {
        val sockets = mutableListOf<Pair<FakeSocket, WebSocketListener>>()
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
            FakeSocket(request).also { sockets += it to listener }
    }

    private val protocol = object : StreamingProtocol {
        override fun request() = Request.Builder().url("https://asr.example/stream").build()
        override fun finishMessage(): String? = null
        override fun read(text: String): List<StreamEvent> = if (text == "error") listOf(StreamEvent.Error("session expired")) else emptyList()
    }

    private fun response(code: Int) = Response.Builder()
        .request(protocol.request()).protocol(Protocol.HTTP_1_1).code(code).message("x").build()

    @Before
    fun grantMicrophone() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    @Test
    fun `a refused key is the error shown, not a later recorder error`() {
        val factory = FakeFactory()
        val controller = StreamingASRController(app, factory, "test") { protocol }
        controller.start {}
        val (socket, listener) = factory.sockets.single()

        listener.onFailure(socket, java.io.IOException("401"), response(401))
        ShadowLooper.idleMainLooper()
        // The recorder then fails too (its microphone was released under it).
        controller.recorderFailed("AudioRecord read error: -3")
        ShadowLooper.idleMainLooper()

        assertEquals(ASRStatus.Error, controller.state.value.status)
        assertEquals("The speech service refused the API key", controller.state.value.errorMessage)
    }

    @Test
    fun `starting again closes the connection left from before`() {
        val factory = FakeFactory()
        val controller = StreamingASRController(app, factory, "test") { protocol }
        controller.start {}
        val (first, listener) = factory.sockets.single()
        // The service reports an error; its socket is still open.
        listener.onMessage(first, "error")
        ShadowLooper.idleMainLooper()
        assertEquals(ASRStatus.Error, controller.state.value.status)

        controller.start {}

        assertEquals(2, factory.sockets.size)
        assertTrue(first.cancelled || first.closed)
    }
}
