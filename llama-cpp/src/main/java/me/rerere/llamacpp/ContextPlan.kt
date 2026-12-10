package me.rerere.llamacpp

/** KV cache element types, with the bytes-per-element llama.cpp uses for each. */
enum class KvCacheType(val id: String, val bytesPerElement: Double) {
    F16("f16", 2.0),
    Q8_0("q8_0", 1.0625), // 34/32
}

/** One declared tool and the byte cost of its JSON schema in the prompt. */
data class ToolDeclaration(val name: String, val jsonBytes: Int)

/**
 * The sizing decision. [nCtx] is both the context the engine is created with AND the
 * number every prompt budget is computed from. They are the same field on purpose.
 */
data class ContextPlan(
    val nCtx: Int,
    val cacheTypeK: KvCacheType,
    val cacheTypeV: KvCacheType,
    val nBatch: Int,
    val nUBatch: Int,
    val droppedToolNames: List<String>,
    /** What the load holds in memory at [nCtx] with this cache: the weights, the cache and the
     *  compute buffers, as dry runs of the load measured them, and the room its checkpoints may
     *  take ([ContextPlanner.MemoryLine.checkpointBytes]). The figure MemoryGuard judges. */
    val residentBytes: Long,
    /** Bytes of the input part of [nCtx] already spoken for by the system prompt and the
     *  tools that survived [ContextPlanner.replanForRequest]'s fit - what
     *  [LlamaCppRuntime.inputBudgetBytes] must subtract so the conversation history it budgets for,
     *  plus this reserved amount, never together exceed the input part of the context the engine
     *  was actually created with. */
    val reservedInputBytes: Int,
    /** The reply cap the input budget leaves room for ([ContextPlanner.replyReserveTokens]): the
     *  request's own, or [ContextPlanner.DEFAULT_REPLY_TOKENS]. */
    val replyTokens: Int = ContextPlanner.DEFAULT_REPLY_TOKENS,
)
