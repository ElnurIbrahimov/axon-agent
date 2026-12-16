package me.rerere.common.http

import okhttp3.Interceptor
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.buffer
import java.io.IOException

/** A response read past its size limit: the read fails there, before the rest reaches memory. */
class ResponseSizeLimitException(message: String) : IOException(message)

/**
 * P4/P10: [this] source, failing with [ResponseSizeLimitException] once more than [maxBytes] in
 * total have been read from it.
 */
fun Source.cappedAt(maxBytes: Long): Source = object : ForwardingSource(this) {
    private var total = 0L

    override fun read(sink: Buffer, byteCount: Long): Long {
        val read = super.read(sink, byteCount)
        if (read > 0) {
            total += read
            if (total > maxBytes) throw ResponseSizeLimitException("response is larger than $maxBytes bytes")
        }
        return read
    }
}

/**
 * P4/P10: [this] server-sent event stream, failing with [ResponseSizeLimitException] once one
 * event (the bytes between two blank lines, any of LF, CRLF or CR ending a line) passes
 * [maxEventBytes]. The limit holds while the event is being read: an SSE library buffers a whole
 * event into a String before anyone can look at its size. A long-lived stream of small events
 * goes on for as long as it lasts.
 */
fun Source.cappedPerEvent(maxEventBytes: Long): Source = object : ForwardingSource(this) {
    private var eventBytes = 0L
    private var lineBytes = 0L
    private var afterCr = false

    override fun read(sink: Buffer, byteCount: Long): Long {
        val read = super.read(sink, byteCount)
        if (read <= 0) return read
        val chunk = Buffer()
        sink.copyTo(chunk, sink.size - read, read)
        while (!chunk.exhausted()) {
            when (chunk.readByte()) {
                LF -> {
                    if (!afterCr) endLine()
                    afterCr = false
                }
                CR -> {
                    endLine()
                    afterCr = true
                }
                else -> {
                    afterCr = false
                    lineBytes++
                    if (++eventBytes > maxEventBytes) {
                        throw ResponseSizeLimitException("one server-sent event is larger than $maxEventBytes bytes")
                    }
                }
            }
        }
        return read
    }

    private fun endLine() {
        // A blank line ends the event.
        if (lineBytes == 0L) eventBytes = 0L
        lineBytes = 0L
    }
}

/**
 * An interceptor that applies the limits to every response body as it is read: an event stream
 * (`text/event-stream`, or every body with [everyBodyIsEvents]) per event, [maxEventBytes]; any
 * other body in total, [maxBytes].
 */
fun responseSizeCap(maxBytes: Long, maxEventBytes: Long, everyBodyIsEvents: Boolean = false): Interceptor = Interceptor { chain ->
    val response = chain.proceed(chain.request())
    val body = response.body
    val type = body.contentType()
    val events = everyBodyIsEvents || type != null && type.type == "text" && type.subtype == "event-stream"
    val source = if (events) body.source().cappedPerEvent(maxEventBytes) else body.source().cappedAt(maxBytes)
    response.newBuilder().body(source.buffer().asResponseBody(type, body.contentLength())).build()
}

private const val LF: Byte = 10
private const val CR: Byte = 13
