package me.rerere.ai.provider.stream

import me.rerere.ai.ui.StreamChunk

/**
 * 一次 Provider 响应流所使用的有状态、传输无关解码器。
 * 每条响应流必须创建独立实例。
 */
interface StreamChunkDecoder {
    /** 将单个原始 SSE 事件转换为通用流事件。解析失败时直接抛出异常。 */
    fun accept(event: SseEvent): DecodeResult

    /** SSE 正常关闭时收尾。实现必须保证该方法及显式终止事件产生的 Finish 幂等。 */
    fun onClosed(): List<StreamChunk>

    /**
     * True once the provider's terminal marker has been observed for this
     * stream (finish_reason / [DONE] / stop_reason + message_stop / candidate
     * finishReason / response.completed). Transports check it in onClosed: a clean close
     * without the marker after partial output is a truncated reply, not a completed one.
     * Fail-closed by default so a decoder cannot silently reintroduce accepted truncation.
     */
    val sawTerminalMarker: Boolean get() = false
}

data class DecodeResult(
    val chunks: List<StreamChunk> = emptyList(),
    /** Provider 协议已经明确结束，传输层可以主动关闭连接。 */
    val completed: Boolean = false,
)
