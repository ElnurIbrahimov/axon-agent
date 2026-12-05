package me.rerere.ai.provider.stream

import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.rerere.ai.ui.StreamChunk
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.buffer

/**
 * When the stream last moved a byte. okhttp-sse drops ":" comment lines before the listener, so
 * a host that only sends keep-alive comments while its model thinks (OpenRouter's
 * ": OPENROUTER PROCESSING") gave the stall watchdog nothing; the raw bytes do.
 */
class StreamLiveness(private val clock: () -> Long = { System.nanoTime() }) {
    @Volatile
    var lastByteAt: Long = 0L
        private set

    fun touch() {
        lastByteAt = clock()
    }
}

internal fun Source.countingBytes(liveness: StreamLiveness): Source = object : ForwardingSource(this) {
    override fun read(sink: Buffer, byteCount: Long): Long =
        super.read(sink, byteCount).also { if (it > 0) liveness.touch() }
}

/** The same client, with every response body stamping [liveness] as its bytes are read. */
fun OkHttpClient.withByteLiveness(liveness: StreamLiveness): OkHttpClient = newBuilder().addInterceptor { chain ->
    val response = chain.proceed(chain.request())
    val body = response.body
    response.newBuilder()
        .body(body.source().countingBytes(liveness).buffer().asResponseBody(body.contentType(), body.contentLength()))
        .build()
}.build()

/**
 * Every [tickMs], one [StreamChunk.Heartbeat] when bytes arrived since the last tick, so the
 * watchdog sees a stream that is talking but has not finished an event. Cancel it on close.
 */
fun ProducerScope<StreamChunk>.launchByteHeartbeats(liveness: StreamLiveness, tickMs: Long = 15_000L): Job = launch {
    var seen = liveness.lastByteAt
    while (isActive) {
        delay(tickMs)
        val now = liveness.lastByteAt
        if (now != seen) {
            seen = now
            trySend(StreamChunk.Heartbeat)
        }
    }
}
