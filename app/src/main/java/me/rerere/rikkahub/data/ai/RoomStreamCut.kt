package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.room.RoomSpeakerCut
import me.rerere.rikkahub.room.RoomSpeakerCutSpec

/**
 * Rooms: applies [RoomSpeakerCut] to a reply stream. Text deltas are filtered; held text is
 * released before anything that ends a text run (a tool call, the end of the text, the finish).
 * After a cut only usage and the finish pass through, and a model that keeps talking is stopped
 * after [DRAIN_LIMIT] characters, so its invented turns cost little and never show.
 *
 * State is created per collection, so a retried stream starts clean.
 */
internal fun Flow<StreamChunk>.roomSpeakerCut(spec: RoomSpeakerCutSpec): Flow<StreamChunk> {
    val upstream = this
    return flow {
        val cutter = RoomSpeakerCut(spec)
        var textId: String? = null
        var dropped = 0
        // A cut that dropped the invented turn's tool calls leaves a reply with none: its
        // "tool_calls" finish would send the loop looking for calls that are not there.
        var keptToolCall = false
        emitAll(
            upstream.transformWhile { chunk ->
                if (cutter.cut) {
                    when (chunk) {
                        is StreamChunk.Usage -> {
                            emit(chunk)
                            true
                        }
                        // Some providers send usage after the finish, and a transport may add a
                        // second finish on close: keep listening.
                        is StreamChunk.Finish -> {
                            emit(
                                if (chunk.finishReason == "tool_calls" && !keptToolCall) chunk.copy(finishReason = "stop") else chunk,
                            )
                            true
                        }
                        // The stall watchdog downstream must keep seeing the stream is alive.
                        is StreamChunk.Heartbeat -> {
                            emit(chunk)
                            true
                        }
                        // Text, reasoning and tool calls after a cut belong to the invented turn:
                        // dropped, and counted, so a model that keeps going is stopped soon.
                        else -> {
                            dropped += when (chunk) {
                                is StreamChunk.TextDelta -> chunk.text.length
                                is StreamChunk.ReasoningDelta -> chunk.text.length
                                is StreamChunk.ToolCallDelta -> chunk.inputDelta.length + 1
                                else -> 1
                            }
                            if (dropped > DRAIN_LIMIT) {
                                emit(StreamChunk.Finish(finishReason = "stop"))
                                false
                            } else {
                                true
                            }
                        }
                    }
                } else {
                    when (chunk) {
                        is StreamChunk.TextDelta -> {
                            textId = chunk.id
                            val shown = cutter.feed(chunk.text)
                            if (shown.isNotEmpty()) emit(chunk.copy(text = shown))
                            if (cutter.cut) {
                                textId?.let { emit(StreamChunk.TextEnd(it)) }
                            }
                            true
                        }
                        is StreamChunk.TextEnd,
                        is StreamChunk.ToolCallStart,
                        is StreamChunk.ServerToolStart,
                        is StreamChunk.Finish -> {
                            if (chunk is StreamChunk.ToolCallStart) keptToolCall = true
                            val held = cutter.flush()
                            val id = textId
                            if (held.isNotEmpty() && id != null) emit(StreamChunk.TextDelta(id, held))
                            emit(chunk)
                            true
                        }
                        else -> {
                            emit(chunk)
                            true
                        }
                    }
                }
            }
        )
    }
}

/**
 * The non-streaming path: the same rules over a finished reply's text parts. A part after the
 * cut and any tool call after it are dropped.
 */
internal fun UIMessage.withRoomSpeakerCut(spec: RoomSpeakerCutSpec): UIMessage {
    val cutter = RoomSpeakerCut(spec)
    val kept = mutableListOf<UIMessagePart>()
    for (part in parts) {
        if (cutter.cut) break
        if (part is UIMessagePart.Text) {
            val text = cutter.feed(part.text) + cutter.flush()
            if (text.isNotEmpty()) kept += part.copy(text = text)
        } else {
            kept += part
        }
    }
    return copy(parts = kept)
}

/** Characters an over-talking model may still send after a cut before the stream is stopped. */
internal const val DRAIN_LIMIT = 600
