package me.rerere.ai.provider.stream

import kotlinx.serialization.Serializable

/**
 * 与具体 HTTP 客户端无关的 Server-Sent Event。
 *
 * [event] 对应 SSE 的 `event` 字段；Provider 响应 JSON 中的 `type` 仍保留在 [data] 内。
 * 轨迹测试记录这一层，因此可以在 OkHttp、Ktor 或其他传输实现之间复用。
 */
@Serializable
data class SseEvent(
    val id: String? = null,
    val event: String? = null,
    val data: String,
    val retryMillis: Long? = null,
)

/**
 * A single SSE event is inflated into a String and then a
 * JsonElement tree. The HttpBodyLimit caps protect whole bodies only; the stream path never
 * sees them, so a hostile or broken baseUrl could push hundreds of MB through the OkHttp
 * dispatcher thread. Bounded at 8 MiB, which is far above the largest legitimate payload
 * (a base64 inline image is a few MB). P10: okhttp-sse buffers a whole event into a String
 * before [requireBounded] can see it, so the limit is enforced on the bytes as they are read
 * ([withSseEventCap]); [requireBounded] still guards the parse.
 */
const val MAX_SSE_EVENT_CHARS: Int = 8 * 1024 * 1024

/**
 * P10: the same client, with every response body failing once one event (the bytes between two
 * blank lines) passes [maxEventBytes] while it is read. Every body is read as events: some
 * gateways send a stream with the wrong content type. The cap is the outermost interceptor, so
 * it reads the body every other interceptor hands back.
 */
fun okhttp3.OkHttpClient.withSseEventCap(maxEventBytes: Long = MAX_SSE_EVENT_CHARS.toLong()): okhttp3.OkHttpClient =
    newBuilder().apply {
        interceptors().add(0, me.rerere.common.http.responseSizeCap(Long.MAX_VALUE, maxEventBytes, everyBodyIsEvents = true))
    }.build()

/**
 * P6: what the stream transport logs when a stream fails: the status, not the response.
 * Response.toString() carries the full URL, and Vertex's used to hold its key.
 */
internal fun sseFailureLogLine(t: Throwable?, response: okhttp3.Response?): String =
    "onFailure: ${t?.javaClass?.name} ${t?.message} / HTTP ${response?.code}"

/** Throws when this event is too large to parse safely. */
fun SseEvent.requireBounded(maxChars: Int = MAX_SSE_EVENT_CHARS): SseEvent {
    if (data.length > maxChars) {
        throw java.io.IOException(
            "SSE event of ${data.length} chars exceeds the ${maxChars / (1024 * 1024)} MiB limit",
        )
    }
    return this
}
