package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.StreamChunk

/**
 * Hands [this] flow's items on in batches: whatever arrived while the previous batch was being
 * handled goes out together. A provider that pauses and then dumps 50-100 tokens costs one
 * rebuild of the reply and one emission, not one per token.
 *
 * Nothing is held back to wait for more: a batch is cut the moment nothing else is queued, so no
 * chunk is delayed. That is also why there is no timed window here: a Stop cancels the flow, a
 * cancelled flow cannot emit, and a chunk held for a window would be dropped with it (the saved
 * reply would lose text the provider had already sent). The time cap on what reaches the screen
 * stays with ChatService's StreamStateCoalescer, which flushes its tail on completion.
 *
 * An upstream failure arrives after every item delivered before it, as it did without batching.
 */
internal fun <T> Flow<T>.batchedAsArrived(): Flow<List<T>> = flow {
    coroutineScope {
        val channel = Channel<T>(Channel.UNLIMITED)
        val producer = launch {
            try {
                this@batchedAsArrived.collect { channel.send(it) }
                channel.close()
            } catch (e: Throwable) {
                // Handed on, not swallowed: the consumer delivers what came first, then throws it.
                channel.close(e)
                if (e is CancellationException) throw e
            }
        }
        try {
            while (true) {
                val first = channel.receiveCatching()
                if (first.isClosed) {
                    first.exceptionOrNull()?.let { throw it }
                    break
                }
                val batch = mutableListOf(first.getOrThrow())
                var next = channel.tryReceive()
                while (next.isSuccess) {
                    batch += next.getOrThrow()
                    next = channel.tryReceive()
                }
                // A close seen by tryReceive is seen again by the next receiveCatching.
                emit(batch)
            }
        } finally {
            producer.cancel()
        }
    }
}

/**
 * The item a stream's channel gave, or null once the stream is over. The provider clients end a
 * refused request or a broken connection by closing their channel with the failure, and that is
 * thrown here: read as a plain end, it left a cut reply looking finished and never reached the
 * retries, the backup model or the error card.
 */
internal fun <T> ChannelResult<T>.itemOrEnd(): T? {
    exceptionOrNull()?.let { throw it }
    return getOrNull()
}

/**
 * Joins each run of deltas for the same part into one delta, so the reply's text is copied once
 * per batch instead of once per token (`text + delta` on every chunk made a long reply O(n²)).
 * The handler ends up with the same text, the same last metadata and the same part boundaries:
 * only adjacent deltas of one id (and, for reasoning, one kind) are joined, and nothing is
 * reordered.
 */
internal fun mergeStreamDeltas(chunks: List<StreamChunk>): List<StreamChunk> {
    if (chunks.size < 2) return chunks
    val out = ArrayList<StreamChunk>(chunks.size)
    var i = 0
    while (i < chunks.size) {
        val first = chunks[i]
        var end = i + 1
        while (end < chunks.size && joins(first, chunks[end])) end++
        out += if (end - i == 1) first else joined(chunks.subList(i, end))
        i = end
    }
    return out
}

private fun joins(first: StreamChunk, next: StreamChunk): Boolean = when (first) {
    is StreamChunk.TextDelta -> next is StreamChunk.TextDelta && next.id == first.id
    is StreamChunk.ReasoningDelta ->
        next is StreamChunk.ReasoningDelta && next.id == first.id && next.reasoningType == first.reasoningType
    is StreamChunk.ToolCallDelta -> next is StreamChunk.ToolCallDelta && next.id == first.id
    else -> false
}

/** One delta for a run [joins] accepted. Metadata: the last non-null wins, as in the handler. */
private fun joined(run: List<StreamChunk>): StreamChunk {
    var metadata: JsonObject? = null
    return when (val first = run.first()) {
        is StreamChunk.TextDelta -> {
            val text = StringBuilder()
            run.forEach { chunk ->
                chunk as StreamChunk.TextDelta
                text.append(chunk.text)
                if (chunk.metadata != null) metadata = chunk.metadata
            }
            StreamChunk.TextDelta(first.id, text.toString(), metadata)
        }
        is StreamChunk.ReasoningDelta -> {
            val text = StringBuilder()
            run.forEach { chunk ->
                chunk as StreamChunk.ReasoningDelta
                text.append(chunk.text)
                if (chunk.metadata != null) metadata = chunk.metadata
            }
            StreamChunk.ReasoningDelta(first.id, text.toString(), metadata, first.reasoningType)
        }
        is StreamChunk.ToolCallDelta -> {
            val name = StringBuilder()
            val input = StringBuilder()
            var replace = false
            run.forEach { chunk ->
                chunk as StreamChunk.ToolCallDelta
                name.append(chunk.toolNameDelta)
                // A cumulative re-send replaces what came before it; an append adds to it.
                if (chunk.replace) {
                    input.setLength(0)
                    replace = true
                }
                input.append(chunk.inputDelta)
                if (chunk.metadata != null) metadata = chunk.metadata
            }
            StreamChunk.ToolCallDelta(
                id = first.id,
                toolNameDelta = name.toString(),
                inputDelta = input.toString(),
                metadata = metadata,
                replace = replace,
            )
        }
        else -> error("only deltas are joined, not $first")
    }
}
