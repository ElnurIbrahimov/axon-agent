package me.rerere.asr.providers

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.asr.ASRController
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.asr.appendAmplitude
import me.rerere.asr.calculateRmsAmplitude
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString

private const val MAX_WEBSOCKET_QUEUE_BYTES = 100_000L
private const val FINISH_WAIT_MS = 2_500L
private const val KEEP_ALIVE_MS = 5_000L

/** What a streaming recogniser said, in the terms the controller needs. */
internal sealed interface StreamEvent {
    /** The live, still-changing text of the current utterance; replaces the previous partial. */
    data class Partial(val text: String) : StreamEvent

    /** A settled stretch of text; [endOfTurn] when the speaker has finished the utterance. */
    data class Final(val text: String, val endOfTurn: Boolean = false) : StreamEvent

    data class Error(val message: String) : StreamEvent

    /** The server has sent everything it heard after the finish message. */
    data object Finished : StreamEvent
}

/**
 * One vendor's streaming websocket protocol. A fresh instance serves one session, so it may
 * keep per-session state. Everything here is pure, so each vendor is tested without a socket.
 */
internal interface StreamingProtocol {
    val sampleRate: Int get() = 16_000

    fun request(): Request

    /** Text frames to send as soon as the socket opens (session configuration). */
    fun openMessages(): List<String> = emptyList()

    /** A text frame carrying the audio, for vendors that want JSON; null sends raw PCM bytes. */
    fun audioText(pcm: ByteArray, length: Int): String? = null

    /** The text frame asking the server to flush what it heard and finish; null to just close. */
    fun finishMessage(): String?

    /** A text frame that keeps an idle session open while the microphone is paused. */
    fun keepAliveMessage(): String? = null

    fun read(text: String): List<StreamEvent>
}

/** The transcript built from stream events: settled text plus the live tail of the utterance. */
internal class StreamTranscript {
    private val settled = mutableListOf<String>()
    private val turnText = mutableListOf<String>()
    private var live = ""
    private var turn = 0

    val turnId: String get() = "turn-$turn"

    fun reset() {
        settled.clear()
        turnText.clear()
        live = ""
        turn = 0
    }

    fun partial(text: String) {
        live = text.trim()
    }

    fun final(text: String) {
        val trimmed = text.trim()
        if (trimmed.isNotEmpty()) {
            settled += trimmed
            turnText += trimmed
        }
        live = ""
    }

    /** Closes the current utterance and returns its id and text. */
    fun endTurn(): Pair<String, String> {
        val id = turnId
        val text = (turnText + live).filter { it.isNotBlank() }.joinToString(" ")
        turnText.clear()
        turn++
        return id to text
    }

    fun text(): String = (settled + live).filter { it.isNotBlank() }.joinToString(" ")
}

/**
 * Microphone to websocket for any [StreamingProtocol]: 16-bit mono PCM out, transcript and
 * server-detected turns in. The vendor classes only describe their protocol.
 */
internal class StreamingASRController(
    private val context: Context,
    /** OkHttpClient in the app; a fake in tests. */
    private val httpClient: WebSocket.Factory,
    private val tag: String,
    private val newProtocol: () -> StreamingProtocol,
) : ASRController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(ASRState(isAvailable = true))
    override val state: StateFlow<ASRState> = _state.asStateFlow()

    private var webSocket: WebSocket? = null
    private var protocol: StreamingProtocol? = null
    private var recorderJob: Job? = null
    private var keepAliveJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var onTranscriptChange: ((String) -> Unit)? = null
    private val transcript = StreamTranscript()
    private var finished = CompletableDeferred<Unit>()

    override fun start(onTranscriptChange: (String) -> Unit) {
        if (state.value.isRecording) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            setError("Microphone permission is required")
            return
        }

        // A session that ended in an error can leave its socket open and its recorder running;
        // a new start used to open a second socket next to them.
        teardown()
        this.onTranscriptChange = onTranscriptChange
        transcript.reset()
        finished = CompletableDeferred()
        val session = newProtocol()
        protocol = session
        _state.update { ASRState(status = ASRStatus.Connecting, isAvailable = true) }

        webSocket = httpClient.newWebSocket(session.request(), object : WebSocketListener() {
            // Socket callbacks arrive on OkHttp's threads and hop onto the main thread, which owns
            // the socket, recorder and state; they used to race the main thread's own changes.
            override fun onOpen(webSocket: WebSocket, response: Response) {
                scope.launch {
                    if (this@StreamingASRController.webSocket !== webSocket || state.value.status != ASRStatus.Connecting) {
                        webSocket.cancel()
                        return@launch
                    }
                    session.openMessages().forEach { webSocket.send(it) }
                    _state.update { it.copy(status = ASRStatus.Listening, errorMessage = null) }
                    startRecorder(session, webSocket)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (this@StreamingASRController.webSocket === webSocket) {
                    scope.launch { handle(session.read(text)) }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                scope.launch {
                    if (this@StreamingASRController.webSocket === webSocket && code != 1000 && code != 1005) {
                        setError(reason.ifBlank { "Speech service closed the connection ($code)" })
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                finished.complete(Unit)
                val refused = response?.code == 401 || response?.code == 403
                scope.launch {
                    if (this@StreamingASRController.webSocket !== webSocket) return@launch
                    Log.e(tag, "streaming ASR websocket failed", t)
                    setError(if (refused) "The speech service refused the API key" else t.message ?: "ASR websocket failed")
                    stopRecorder()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finished.complete(Unit)
                scope.launch {
                    if (this@StreamingASRController.webSocket !== webSocket) return@launch
                    stopRecorder()
                    _state.update { if (it.status == ASRStatus.Error) it else it.copy(status = ASRStatus.Idle, errorMessage = null) }
                }
            }
        })
    }

    override fun pauseCapture() {
        stopRecorder()
        val socket = webSocket ?: return
        val message = protocol?.keepAliveMessage() ?: return
        keepAliveJob?.cancel()
        keepAliveJob = scope.launch {
            while (isActive && webSocket === socket) {
                delay(KEEP_ALIVE_MS)
                socket.send(message)
            }
        }
    }

    override fun stop() {
        keepAliveJob?.cancel()
        stopRecorder()
        val socket = webSocket
        if (socket == null) {
            _state.update { it.copy(status = ASRStatus.Idle) }
            return
        }
        _state.update { it.copy(status = ASRStatus.Stopping) }
        protocol?.finishMessage()?.let { socket.send(it) }
        scope.launch {
            withTimeoutOrNull(FINISH_WAIT_MS) { finished.await() }
            socket.close(1000, "stop")
            if (webSocket === socket) {
                webSocket = null
                _state.update { if (it.status == ASRStatus.Error) it else it.copy(status = ASRStatus.Idle) }
            }
        }
    }

    override fun dispose() {
        teardown()
        scope.cancel()
    }

    /** Ends the current session at once: its recorder, keep-alive and socket. */
    private fun teardown() {
        keepAliveJob?.cancel()
        stopRecorder()
        val socket = webSocket
        webSocket = null
        socket?.cancel()
    }

    private fun handle(events: List<StreamEvent>) {
        if (events.isEmpty()) return
        for (event in events) {
            when (event) {
                is StreamEvent.Partial -> {
                    transcript.partial(event.text)
                    if (event.text.isNotBlank()) startTurn()
                }

                is StreamEvent.Final -> {
                    transcript.final(event.text)
                    if (event.text.isNotBlank()) startTurn()
                    if (event.endOfTurn) endTurn()
                }

                is StreamEvent.Error -> setError(event.message)
                StreamEvent.Finished -> finished.complete(Unit)
            }
        }
        val text = transcript.text()
        _state.update { it.copy(transcript = text) }
        onTranscriptChange?.invoke(text)
    }

    private fun startTurn() {
        val id = transcript.turnId
        _state.update { it.copy(voiceTurn = it.voiceTurn.started(id)) }
    }

    private fun endTurn() {
        val (id, text) = transcript.endTurn()
        if (text.isBlank()) return
        _state.update { it.copy(voiceTurn = it.voiceTurn.started(id).stopped(id).completed(id, text)) }
    }

    @SuppressLint("MissingPermission")
    private fun startRecorder(session: StreamingProtocol, socket: WebSocket) {
        recorderJob?.cancel()
        keepAliveJob?.cancel()
        recorderJob = scope.launch(Dispatchers.IO) {
            val rate = session.sampleRate
            val minBufferSize = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            // About 100 ms per frame: inside every vendor's accepted chunk length (20 ms - 1 s).
            val bufferSize = (rate / 10 * 2).coerceAtLeast(minBufferSize / 2).coerceAtLeast(1024)
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                (bufferSize * 2).coerceAtLeast(minBufferSize),
            )
            audioRecord = recorder
            try {
                recorder.startRecording()
                val buffer = ByteArray(bufferSize)
                while (isActive) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        val amplitude = calculateRmsAmplitude(buffer, read)
                        _state.update { it.copy(amplitudes = it.amplitudes.appendAmplitude(amplitude)) }
                        if (socket.queueSize() < MAX_WEBSOCKET_QUEUE_BYTES) {
                            val text = session.audioText(buffer, read)
                            if (text != null) socket.send(text) else socket.send(buffer.toByteString(0, read))
                        } else {
                            Log.w(tag, "websocket queue full, dropping audio frame")
                        }
                    } else if (read < 0) {
                        throw IllegalStateException("AudioRecord read error: $read")
                    }
                }
            } catch (e: Exception) {
                if (isActive) {
                    Log.e(tag, "audio recording failed", e)
                    val message = e.message ?: "Audio recording failed"
                    withContext(NonCancellable + Dispatchers.Main.immediate) { recorderFailed(message) }
                }
            } finally {
                // Only this job releases its recorder; others stop it so the read returns.
                runCatching { recorder.stop() }.onFailure { Log.w(tag, "recorder stop failed", it) }
                runCatching { recorder.release() }.onFailure { Log.w(tag, "recorder release failed", it) }
                if (audioRecord === recorder) audioRecord = null
            }
        }
    }

    /**
     * The recorder failed. Its microphone is often released under it because the socket failed
     * first, and its own error then replaced the socket's real one ("refused the API key"); an
     * error already shown stays.
     */
    internal fun recorderFailed(message: String) {
        if (state.value.status == ASRStatus.Error) return
        setError(message)
    }

    /** Cancels the recorder job; stopping its AudioRecord makes a blocked read return. */
    private fun stopRecorder() {
        recorderJob?.cancel()
        recorderJob = null
        runCatching { audioRecord?.stop() }.onFailure { Log.w(tag, "recorder stop failed", it) }
    }

    private fun setError(message: String) {
        _state.update {
            it.copy(status = ASRStatus.Error, errorMessage = message, errorNonce = it.errorNonce + 1)
        }
    }

}
