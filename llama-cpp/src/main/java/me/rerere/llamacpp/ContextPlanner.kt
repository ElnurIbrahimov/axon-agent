package me.rerere.llamacpp

import me.rerere.locallm.MemoryGuard
import kotlin.math.roundToLong

/**
 * Decides the context size and KV cache types for a model on this device.
 *
 * The single invariant this exists to hold: the context returned here is both what the
 * engine is created with and what every prompt budget is computed from. LiteRT budgeted
 * the prompt against the model file's ceiling while configuring the engine with the
 * catalog's smaller allocation, and an oversized prefill was the result.
 *
 * Sizes come from dry runs of the load ([LlamaCppJni.nativeMeasureMemory]), never from the
 * metadata: a figure worked out from the layer count and head sizes missed what llama.cpp
 * really holds (a looped model's repeated layers, a hybrid's recurrent state, the window-sized
 * cache of a sliding-window model's window layers, repacked weights). The planner itself stays
 * pure: it is handed a measure function and takes two measurements of it. A model whose cache
 * is checkpointed is planned with room for its checkpoints too ([MemoryLine.checkpointBytes]).
 */
object ContextPlanner {

    /** Candidate context sizes, smallest first. Reading a bigger prompt on a phone's CPU takes
     *  minutes, so none is offered. */
    val LADDER = listOf(4096, 8192, 16384)

    /** The two context sizes a model is measured at; every other size is read off the straight
     *  line through them, since the cache and the attention's buffers grow with the context and
     *  the weights do not. */
    internal val MEASURED_SIZES = LADDER[0] to LADDER[1]

    /** Rough bytes of prompt text per token. JSON tool schemas run denser than prose. */
    const val BYTES_PER_TOKEN = 4

    /** The reply cap the provider asks for when the assistant sets none. */
    const val DEFAULT_REPLY_TOKENS = 2048

    /** Room kept for the reply beyond its own cap: the template's end-of-turn tokens and a
     *  thinking block's closing tag take some. */
    private const val REPLY_SLACK_TOKENS = 256

    /** The most of the context a reply keeps for itself, whatever its cap. */
    private const val REPLY_RESERVE_SHARE = 0.35

    /** Tokens kept free for conversation history growth. */
    private const val HISTORY_HEADROOM_TOKENS = 750

    internal const val N_BATCH = 512
    internal const val N_UBATCH = 512

    /**
     * An f16 cache that grows by this many bytes a token (2 GiB at 16K) is quantised to q8_0
     * before a smaller context is taken. Below it the cache is a small part of the load, so
     * halving it rarely changes the size that fits, and a quantised cache reads prompts slower.
     * The growth is measured, so a sliding window counts by what its cache really keeps: all of
     * it with a full-size window cache, only the full-attention layers otherwise. Recurrent
     * models always keep f16.
     */
    internal const val BIG_CACHE_BYTES_PER_TOKEN = 128 * 1024L

    /**
     * The rung below [nCtx]: the ceiling a model gets after Android stopped the app for memory
     * while that model was loading at [nCtx] (see [LlamaCppLoadGuard]). At the smallest rung it
     * stays put: a model that cannot load at that size needs memory freed or a smaller file, not
     * a smaller context.
     */
    fun stepDown(nCtx: Int): Int = LADDER.lastOrNull { it < nCtx } ?: minOf(nCtx, LADDER.first())

    /**
     * The largest rung of the ladder (up to the model's trained context) whose measured load, with
     * room for its checkpoints, fits the memory MemoryGuard allows a measured load out of
     * [availableRamBytes] ([MemoryGuard.decideMeasured]), with an f16 cache, or a q8_0 one for a model whose cache
     * grows fast ([BIG_CACHE_BYTES_PER_TOKEN]) before stepping down: a
     * context too small to hold the tools costs the agent its capabilities outright, a quantised
     * cache only a little quality. The guard judges the same figure the same way, so it never
     * refuses a plan made here; when nothing fits, the smallest rung is planned with the smallest
     * cache this model takes and the guard refuses it with an actionable message.
     *
     * [measure] is a dry run of the load at a context size and cache type, null when the model
     * cannot be loaded or such a context cannot be made; the plan is null when the f16 dry runs
     * fail. [maxContext] is a per-model ceiling from an earlier kill while loading (null for
     * none): every rung above it is skipped, so the next load cannot walk into the same kill.
     * [replyTokens] is the request's reply cap (null: [DEFAULT_REPLY_TOKENS]). [checkpoints] off
     * keeps no room for checkpoints, as none are made then; [measure] measures that load too.
     */
    fun plan(
        measure: (nCtx: Int, cache: KvCacheType) -> MemoryMeasure?,
        availableRamBytes: Long,
        tools: List<ToolDeclaration>,
        systemPromptBytes: Int,
        maxContext: Int? = null,
        replyTokens: Int? = null,
        checkpoints: Boolean = true,
    ): ContextPlan? {
        val f16 = MemoryLine.of(measure, KvCacheType.F16, checkpoints) ?: return null
        val trainedCtx = f16.nCtxTrain
        val trained = if (trainedCtx <= 0) LADDER else LADDER.filter { it <= trainedCtx }.ifEmpty { listOf(trainedCtx) }
        val rungs = if (maxContext == null) {
            trained
        } else {
            trained.filter { it <= maxContext }.ifEmpty { listOf(trained.first()) }
        }
        // Measured only when an f16 cache does not fit somewhere, and only for a model it suits.
        val q8 by lazy { if (f16.quantisable) MemoryLine.of(measure, KvCacheType.Q8_0, checkpoints) else null }

        fun fits(bytes: Long) = MemoryGuard.decideMeasured(bytes, availableRamBytes) == MemoryGuard.Decision.Ok
        fun planAt(nCtx: Int, cache: KvCacheType, residentBytes: Long): ContextPlan {
            val request = replanForRequest(nCtx, tools, systemPromptBytes, replyTokens)
            return ContextPlan(
                nCtx = nCtx,
                cacheTypeK = cache,
                cacheTypeV = cache,
                nBatch = N_BATCH,
                nUBatch = N_UBATCH,
                droppedToolNames = request.droppedToolNames,
                residentBytes = residentBytes,
                reservedInputBytes = request.reservedInputBytes,
                replyTokens = request.replyTokens,
            )
        }

        for (nCtx in rungs.reversed()) {
            val f16Bytes = f16.residentAt(nCtx)
            if (fits(f16Bytes)) return planAt(nCtx, KvCacheType.F16, f16Bytes)
            val q8Bytes = q8?.residentAt(nCtx)
            if (q8Bytes != null && fits(q8Bytes)) return planAt(nCtx, KvCacheType.Q8_0, q8Bytes)
        }
        val smallest = rungs.first()
        return q8?.let { planAt(smallest, KvCacheType.Q8_0, it.residentAt(smallest)) }
            ?: planAt(smallest, KvCacheType.F16, f16.residentAt(smallest))
    }

    /**
     * Tokens of [nCtx] kept for the reply: its cap ([replyTokens], null for
     * [DEFAULT_REPLY_TOKENS]) and [REPLY_SLACK_TOKENS] more, but never more than
     * [REPLY_RESERVE_SHARE] of the context. Half the context used to go to the reply whatever its
     * cap, which left a 16K context's prompt 7,442 tokens for a 2,048-token reply.
     */
    fun replyReserveTokens(nCtx: Int, replyTokens: Int? = null): Int {
        val cap = (replyTokens ?: DEFAULT_REPLY_TOKENS).coerceAtLeast(1).toLong()
        return minOf(cap + REPLY_SLACK_TOKENS, (nCtx * REPLY_RESERVE_SHARE).toLong()).toInt()
    }

    /**
     * Bytes available for prompt input (history, system prompt and tools combined) at
     * [nCtx]: the context less the reply's reserve ([replyReserveTokens]) and the
     * [HISTORY_HEADROOM_TOKENS] kept free for conversation growth. Shared by the tool fit (which
     * subtracts the system prompt and tool schemas from it) and [LlamaCppRuntime.inputBudgetBytes]
     * (which subtracts [ContextPlan.reservedInputBytes] from it), so the two can never drift
     * apart into disagreeing about what the input part of the context actually holds.
     */
    fun inputByteBudget(nCtx: Int, replyTokens: Int? = null): Int = inputTokenBudget(nCtx, replyTokens) * BYTES_PER_TOKEN

    /**
     * [inputByteBudget] in tokens: what the whole rendered prompt (system prompt, tools and
     * history) may take of [nCtx] next to a reply capped at [replyTokens]. The provider checks the
     * prompt's real token count against it once the template is applied, since the byte estimate
     * undershoots on dense text; the app sizes an on-device turn's prompt from it as well.
     */
    fun inputTokenBudget(nCtx: Int, replyTokens: Int? = null): Int =
        nCtx - replyReserveTokens(nCtx, replyTokens) - HISTORY_HEADROOM_TOKENS

    /** The per-request outcome of fitting tools and the system prompt into a context's input
     *  budget: which tools had to be dropped, how many of the input budget's bytes the system
     *  prompt plus the surviving tools reserve, and the reply cap the budget was worked out for -
     *  the figures a request-specific replan (see [LlamaCppRuntime.replan]) needs without
     *  re-picking the context size itself. */
    data class RequestPlan(val droppedToolNames: List<String>, val reservedInputBytes: Int, val replyTokens: Int)

    /**
     * Fits [tools] and [systemPromptBytes] into [nCtx]'s input budget next to a reply capped at
     * [replyTokens], without picking a new context size - [nCtx] is a given here, not a candidate,
     * since the native context cannot be resized once created. Used both when [plan] first sizes a
     * context and by [LlamaCppRuntime.replan] to re-fit a later request's tools/system prompt
     * against an already-loaded model.
     */
    fun replanForRequest(
        nCtx: Int,
        tools: List<ToolDeclaration>,
        systemPromptBytes: Int,
        replyTokens: Int? = null,
    ): RequestPlan {
        val reply = replyTokens ?: DEFAULT_REPLY_TOKENS
        val kept = fitTools(inputByteBudget(nCtx, reply) - systemPromptBytes, tools)
        return RequestPlan(
            droppedToolNames = kept.dropped,
            reservedInputBytes = systemPromptBytes + kept.keptBytes,
            replyTokens = reply,
        )
    }

    private class ToolFit(val dropped: List<String>, val keptBytes: Int)

    /**
     * Keep tools until [availableBytes] of the input budget are spent. Drop order is the reverse
     * of the enabled order, so the tools the user enabled first survive. Dropping by
     * schema size instead would silently favour tools with small schemas regardless of
     * how much the user wants them.
     */
    private fun fitTools(availableBytes: Int, tools: List<ToolDeclaration>): ToolFit {
        if (availableBytes <= 0) {
            return ToolFit(dropped = tools.map { it.name }, keptBytes = 0)
        }

        var used = 0
        val dropped = mutableListOf<String>()
        var fitting = true
        for (tool in tools) {
            if (!fitting || used + tool.jsonBytes > availableBytes) {
                fitting = false
                dropped += tool.name
            } else {
                used += tool.jsonBytes
            }
        }
        return ToolFit(dropped = dropped, keptBytes = used)
    }

    /**
     * A model's load at any context size with one cache type: the straight line through its two
     * dry runs at [MEASURED_SIZES], plus the memory its checkpoints may take. Exact at those two
     * sizes, and past them the cache grows the same amount a token: a sliding window's cache holds
     * its window and one batch at both sizes, so only the full-attention layers grow. A window wider
     * than the smaller size still grows between the two, and the line then overstates past them, on
     * the safe side. With [checkpoints] off none are made, so none take room.
     */
    internal class MemoryLine private constructor(
        private val first: MemoryMeasure,
        private val second: MemoryMeasure,
        private val checkpoints: Boolean,
    ) {

        val nCtxTrain: Int get() = first.nCtxTrain

        /** The cache's growth a token: what a context token costs on top of the weights. */
        private val cacheBytesPerToken: Double =
            if (second.nCtx == first.nCtx) 0.0 else (second.cacheBytes - first.cacheBytes).toDouble() / (second.nCtx - first.nCtx)

        private val residentBytesPerToken: Double =
            if (second.nCtx == first.nCtx) 0.0 else (second.residentBytes - first.residentBytes).toDouble() / (second.nCtx - first.nCtx)

        /** True for a model worth a q8_0 cache: no recurrent state, and a cache that grows fast. */
        val quantisable: Boolean get() = !first.recurrent && cacheBytesPerToken >= BIG_CACHE_BYTES_PER_TOKEN

        /**
         * The room kept for the context's checkpoints ([PromptCheckpoints]): none for a dense cache,
         * which is cut anywhere; otherwise what [PromptCheckpoints.MAX_COUNT] of them take, up to
         * [PromptCheckpoints.MAX_BYTES]. One checkpoint is the window's cells and the recurrent
         * state, and the part of the cache that does not grow with the context holds both (the
         * window cache holds the window and one batch), so that part bounds it: LFM3's is a few MB,
         * where Spark-X2.6's reaches the cap. A dry run cannot size a checkpoint itself, since no
         * cell holds anything until a prompt is read.
         */
        val checkpointBytes: Long =
            if (first.dense || !checkpoints) {
                0L
            } else {
                val constant = (first.cacheBytes - cacheBytesPerToken * first.nCtx).roundToLong().coerceAtLeast(0L)
                minOf(PromptCheckpoints.MAX_BYTES, PromptCheckpoints.MAX_COUNT * constant)
            }

        fun residentAt(nCtx: Int): Long =
            (first.residentBytes + residentBytesPerToken.coerceAtLeast(0.0) * (nCtx - first.nCtx))
                .roundToLong()
                .coerceAtLeast(first.weightsBytes) + checkpointBytes

        companion object {
            /** The line for [cache], or null when either dry run fails. */
            fun of(measure: (Int, KvCacheType) -> MemoryMeasure?, cache: KvCacheType, checkpoints: Boolean = true): MemoryLine? {
                val first = measure(MEASURED_SIZES.first, cache) ?: return null
                val second = measure(MEASURED_SIZES.second, cache) ?: return null
                return MemoryLine(first, second, checkpoints)
            }
        }
    }
}
