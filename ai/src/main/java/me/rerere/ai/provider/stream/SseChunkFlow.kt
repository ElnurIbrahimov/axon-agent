package me.rerere.ai.provider.stream

import android.util.Log
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.util.HttpBodyLimit
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.httpErrorFromResponse
import me.rerere.ai.util.parseErrorDetail
import me.rerere.ai.util.withRetryAfter
import me.rerere.common.android.Logging
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources

/**
 * One collection of a provider's streamed reply. It is built afresh for every collection, so a
 * retry picks its key again (a parked key is skipped) and gets a decoder of its own.
 */
internal class SseStream(
    val request: Request,
    val decoder: StreamChunkDecoder,
    /** Parks the key this collection used when the server rejected the request; gets the HTTP status. */
    val onRejected: (httpStatus: Int) -> Unit = {},
    /**
     * Only for hosts that may send the last chunk and then hold the socket open: true while a
     * real finish reason arrived and the decoder is still open. The stream then completes once
     * it has been quiet for [finishGraceMs].
     */
    val finishReasonSeen: (() -> Boolean)? = null,
    val finishGraceMs: Long = 0L,
    /** The failure a rejected request or a broken stream ends with; null uses [sseFailureCause]. */
    val failure: ((t: Throwable?, response: Response?) -> Throwable)? = null,
    /** The failure for a clean close that never saw the provider's completion marker. */
    val truncated: () -> Throwable = { StreamClosedBeforeTerminalException() },
)

/**
 * The shared SSE transport of the provider clients. [prepare] runs once per collection and
 * builds the request and its decoder; this owns everything after that: the listener, the
 * decoder lock, the finish grace, the byte liveness heartbeats and the failure mapping.
 *
 * Every event is decoded under the decoder's lock, and every path that finishes the decoder
 * closes the flow before it lets go of the lock. An event that cannot be decoded as JSON is
 * skipped; any other decoding failure ends the stream with that failure. A clean close
 * without the provider's completion marker is a truncated reply, not a finished one.
 */
internal fun sseChunkFlow(
    client: OkHttpClient,
    tag: String,
    /** P10: the most one event may carry, enforced while it is read ([sseEventCap]). */
    maxEventBytes: Long = MAX_SSE_EVENT_CHARS.toLong(),
    prepare: suspend () -> SseStream,
): Flow<StreamChunk> = callbackFlow {
    val stream = prepare()
    val decoder = stream.decoder

    fun sendChunks(chunks: Iterable<StreamChunk>) {
        chunks.forEach { chunk ->
            trySend(chunk).onFailure { e ->
                Log.w(tag, "onEvent: chunk dropped (${e?.message})")
            }
        }
    }

    // Guarded by the decoder's lock, as every decoder call is: okhttp's callbacks and the
    // finish grace run on different threads.
    var finishGrace: Job? = null
    var streamEnded = false
    val canceledByCollector = AtomicBoolean(false)

    /**
     * Ends the flow as a whole reply. The decoder can still fail the attempt here (a provider
     * interruption, a cut tool call): that closes the flow with the failure, and must not escape
     * okhttp. Call it under the decoder's lock.
     */
    fun closeFinished() {
        try {
            sendChunks(decoder.onClosed())
            close()
        } catch (e: Throwable) {
            Log.w(tag, "Stream ended with a failure", e)
            close(e)
        }
    }

    /**
     * Once a finish reason arrived, completes the stream [SseStream.finishGraceMs] after the last
     * event (a gateway can send the last chunk and hold the socket open). A later event that
     * carries something, such as the usage chunk, starts the wait again; an empty keep-alive
     * (decoded to a heartbeat) does not, and a later chunk that blanks the finish reason stops
     * it. The decoder still fails a DeepSeek interruption.
     */
    fun restartFinishGrace(eventSource: EventSource, chunks: List<StreamChunk>) = synchronized(decoder) {
        val finishReasonSeen = stream.finishReasonSeen ?: return@synchronized
        if (streamEnded) return@synchronized
        if (!finishReasonSeen()) {
            finishGrace?.cancel()
            finishGrace = null
            return@synchronized
        }
        if (finishGrace != null && chunks.all { it is StreamChunk.Heartbeat }) return@synchronized
        finishGrace?.cancel()
        finishGrace = launch {
            delay(stream.finishGraceMs)
            // The flow is closed before the lock is let go (on every path that finishes the
            // decoder): otherwise another path could take it, find the decoder finished and
            // close the flow as a success ahead of a DeepSeek interruption thrown here.
            synchronized(decoder) {
                if (!isActive) return@launch
                closeFinished()
            }
            eventSource.cancel()
        }
    }

    val listener = object : EventSourceListener() {
        override fun onEvent(
            eventSource: EventSource,
            id: String?,
            type: String?,
            data: String
        ) {
            if (Logging.isDebugLoggingEnabled()) {
                Log.d(tag, "onEvent: $id/$type $data")
            }
            synchronized(decoder) {
                try {
                    val result = decoder.accept(SseEvent(id = id, event = type, data = data).requireBounded())
                    sendChunks(result.chunks)
                    if (result.completed) close() else restartFinishGrace(eventSource, result.chunks)
                } catch (e: HttpException) {
                    close(e)
                } catch (e: PromptBlockedException) {
                    // A prompt block is a typed IOException raised by the decoder: the stream
                    // ends with it, so the error card shows and failover can take the turn.
                    Log.e(tag, "Stream terminated: prompt blocked (${e.reason})")
                    close(e)
                } catch (e: ContentBlockedException) {
                    // Output-side block; typed so the retry loop suppresses
                    // the replay while failover stays available.
                    Log.e(tag, "Stream terminated: content blocked (${e.reason})")
                    close(e)
                } catch (e: IllegalStateException) {
                    // A decoder-raised protocol desync terminates the stream; only genuinely
                    // unparseable single lines may be skipped. Skipping desyncs silently
                    // dropped deltas while the reply still counted as successful.
                    Log.e(tag, "Stream terminated", e)
                    close(e)
                } catch (e: SerializationException) {
                    // The salvage branch is for one undecodable line only.
                    // Everything else is a protocol failure and closes the stream below:
                    // a catch-all skip swallowed decoder bugs (a role outside the
                    // enum, a non-object reasoning_details element, a non-image Gemini
                    // inlineData part) and let the turn finish as a truncated "success".
                    Log.w(tag, "onEvent: skipping undecodable chunk (${e.message})", e)
                } catch (e: Throwable) {
                    Log.e(tag, "Stream terminated", e)
                    close(e)
                }
            }
        }

        override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
            if (response != null && !response.isSuccessful) {
                // 401/402/403/429 park this key so the next attempt
                // (including the retry path, which keeps the same sessionId) rotates.
                stream.onRejected(response.code)
            }
            // The collector already stopped (or the reply completed and the source was let
            // go): the flow is closed and nothing said here can reach it.
            if (canceledByCollector.get()) return
            // The model had already said it was done: only the goodbye was lost (no [DONE], a reset
            // instead of a clean close), so the reply is whole, as in onClosed. A real finish reason
            // is asked for where the client can tell: some hosts send a blank one on every chunk.
            if (response == null || response.isSuccessful) synchronized(decoder) {
                if (stream.finishReasonSeen?.invoke() ?: decoder.sawTerminalMarker) {
                    Log.w(tag, "The connection broke after the reply was finished", t)
                    closeFinished()
                    return
                }
            }
            // P6: the status only. Response.toString() carries the full URL, and Vertex's used to hold its key.
            Log.w(tag, sseFailureLogLine(t, response), t)
            close(stream.failure?.invoke(t, response) ?: sseFailureCause(t, response, tag))
        }

        override fun onClosed(eventSource: EventSource) {
            synchronized(decoder) {
                if (decoder.sawTerminalMarker) {
                    closeFinished()
                } else {
                    // A clean close without the provider's terminal marker is
                    // a truncated reply, not success.
                    close(stream.truncated())
                }
            }
        }
    }

    // Keep-alive comments never reach the listener; their bytes still prove the host is alive.
    val liveness = StreamLiveness()
    val beats = launchByteHeartbeats(liveness)
    val eventSource = EventSources.createFactory(client.withByteLiveness(liveness).withSseEventCap(maxEventBytes))
        .newEventSource(stream.request, listener)

    awaitClose {
        canceledByCollector.set(true)
        synchronized(decoder) {
            streamEnded = true
            finishGrace?.cancel()
        }
        beats.cancel()
        eventSource.cancel()
    }
    // trySend 在缓冲满时会静默丢弃 delta，导致回复中间缺字 (#1295)，因此缓冲必须无界
}.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

/**
 * The default failure for a rejected request or a broken stream. The error body, while okhttp
 * still lets it be read (a rejected request, or a reply that was not an event stream at all),
 * gives the server's own message, its status and any wait it asked for. An empty body still
 * keeps the status and the Retry-After header. Otherwise the transport's own failure stands,
 * and a failure with no cause at all still fails the attempt: a null cause would close the flow
 * as a normal completion, with no Finish and no error for the retry guards to see.
 */
internal fun sseFailureCause(t: Throwable?, response: Response?, tag: String): Throwable {
    var exception = t
    // A stripped (EventSource-owned) response is expected
    // here; the guarded read degrades to "" instead of crashing the process.
    val bodyRaw = HttpBodyLimit.readCappedStringOrEmpty(response, HttpBodyLimit.ERROR_BYTES)
    try {
        if (bodyRaw.isNotBlank()) {
            val bodyElement = Json.parseToJsonElement(bodyRaw)
            if (Logging.isDebugLoggingEnabled()) {
                Log.d(tag, "onFailure: error body $bodyElement")
            }
            exception = bodyElement.parseErrorDetail(response?.code)
                .withRetryAfter(response?.headers, bodyRaw)
        } else if (response != null && !response.isSuccessful) {
            // An HTTP failure with an empty body must still carry its status; a
            // null exception would close the flow as a NORMAL completion and
            // mask the error from the retry guards.
            exception = HttpException("Failed to get response: ${response.code}", response.code)
                .withRetryAfter(response.headers, null)
        }
    } catch (e: Throwable) {
        Log.w(tag, "onFailure: failed to parse from $bodyRaw", e)
        // A 2xx body that is not JSON (a stream with the wrong content type, a proxy's page):
        // the transport's own failure says more than the parse error.
        exception = if (response != null && !response.isSuccessful) {
            httpErrorFromResponse(response.code, bodyRaw, response.headers)
        } else {
            t ?: e
        }
    }
    return exception ?: IOException("Stream failed without a cause")
}
