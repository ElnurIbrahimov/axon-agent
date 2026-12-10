package me.rerere.rikkahub.data.ai.local

/**
 * How fast a model reads a prompt on the processor it runs on: new (not cached) tokens a second,
 * and what a turn costs before the first of them is read.
 */
data class PromptSpeed(val prefillTokensPerSecond: Double, val fixedCostMs: Long)

/**
 * What one turn on a model on the phone may send, from how fast that model reads a prompt there and
 * how big its context is. Pure, so the numbers can be checked without a phone.
 *
 * The time to the first word is about the fixed cost plus the unread tokens over the reading speed
 * ([firstWordMs]). A warm turn finds the chat's prompt still in the engine's cache and reads only
 * what is new: the newest message and the memories that ride it, sized to start within
 * [WARM_TARGET_MS]. A cold turn (a new chat, or a prompt read again after a new day, a compaction or
 * another model) reads the whole prefix as well: the system prompt, the tools and the chat's
 * context block. What the app puts there is capped so that reading takes about [COLD_TARGET_MS],
 * and never more than [PREFIX_INPUT_PERCENT] of what the provider lets the whole prompt hold
 * ([inputTokens]): the chat's history needs the rest. The assistant's own instructions are never
 * cut: the tools and the block give way, the block first.
 *
 * Without a measurement for this model on this processor a cautious speed is assumed
 * ([CPU_DEFAULT], [GPU_DEFAULT]).
 */
class LocalPromptBudget(
    /** The context the request really gets, in tokens. */
    val contextTokens: Int,
    /** What the provider lets the whole prompt (system, tools, history) take of [contextTokens]. */
    val inputTokens: Int,
    val speed: PromptSpeed,
    /** True when [speed] was measured for this model on this processor. */
    val measured: Boolean,
) {
    /** Predicted milliseconds to the first word when [unreadTokens] are not in the engine's cache. */
    fun firstWordMs(unreadTokens: Int): Long =
        speed.fixedCostMs + (unreadTokens.coerceAtLeast(0) * 1_000.0 / speed.prefillTokensPerSecond).toLong()

    /** Tokens read within [ms] of a turn's start. */
    private fun tokensReadIn(ms: Long): Long =
        ((ms - speed.fixedCostMs).coerceAtLeast(0L) * speed.prefillTokensPerSecond / 1_000.0).toLong()

    /** New tokens a warm turn may read: the newest message and the context that rides it. */
    val warmTokens: Int = tokensReadIn(WARM_TARGET_MS).coerceAtMost(contextTokens.toLong()).toInt()

    /** Tokens of prefix a cold turn may read: the system prompt, the tools and the chat's block. */
    val coldPrefixTokens: Int =
        minOf(tokensReadIn(COLD_TARGET_MS), inputTokens.toLong() * PREFIX_INPUT_PERCENT / 100).toInt()

    /** The tools' share of the cold prefix in characters, the tools always kept included. */
    val toolChars: Int = (coldPrefixTokens.toLong() * CHARS_PER_TOKEN * TOOL_SHARE_PERCENT / 100).toInt()

    /** The chat's context block's share of the cold prefix in characters; its memories get what the rest of it leaves. */
    val contextBlockChars: Int = (coldPrefixTokens.toLong() * CHARS_PER_TOKEN * BLOCK_SHARE_PERCENT / 100).toInt()

    private val coldPrefixChars: Long = coldPrefixTokens.toLong() * CHARS_PER_TOKEN

    /**
     * Characters the tools past those always kept may take, once the system text ([systemChars],
     * never cut) and the tools always kept ([reservedToolChars]) are counted: what is left of the
     * tools' share, and never more than the prefix has left.
     */
    fun otherToolChars(systemChars: Int, reservedToolChars: Int): Int =
        minOf(toolChars.toLong() - reservedToolChars, coldPrefixChars - systemChars - reservedToolChars)
            .coerceAtLeast(0L)
            .toInt()

    /**
     * Characters the chat's block may take next to [systemChars] of system text and [shownToolChars]
     * of tool declarations: its share, and never more than the prefix has left. When the prefix runs
     * short the block gives way first: the tools are picked before it is built.
     */
    fun blockChars(systemChars: Int, shownToolChars: Int): Int =
        minOf(contextBlockChars.toLong(), coldPrefixChars - systemChars - shownToolChars)
            .coerceAtLeast(0L)
            .toInt()

    /** Milliseconds to the first word of a follow-up that reads a new message with the most
     *  memories that ride it ([RECALL_MAX_CHARS]), the rest of the chat cached. */
    val followUpFirstWordMs: Long get() = firstWordMs(RECALL_MAX_CHARS / CHARS_PER_TOKEN)

    /** Milliseconds to the first word of a new chat: its prefix as big as [coldPrefixTokens] lets
     *  it be, and the same message. */
    val newChatFirstWordMs: Long get() = firstWordMs(coldPrefixTokens + RECALL_MAX_CHARS / CHARS_PER_TOKEN)

    /** Characters of memories that may ride a newest message of [messageChars] on a warm turn. */
    fun recallChars(messageChars: Int): Int =
        (warmTokens.toLong() * CHARS_PER_TOKEN - messageChars.coerceAtLeast(0)).coerceIn(0L, RECALL_MAX_CHARS.toLong()).toInt()

    companion object {
        /** A follow-up turn's first word, with the chat's prompt still cached. */
        const val WARM_TARGET_MS = 15_000L

        /** A turn that reads the whole prompt: a new chat, or a prompt rebuilt. */
        const val COLD_TARGET_MS = 60_000L

        /** The app's usual estimate; the engines count exactly once the prompt is built. */
        const val CHARS_PER_TOKEN = 4

        /** The prefix never takes more than this share of what the whole prompt may hold. */
        const val PREFIX_INPUT_PERCENT = 50

        /** What the whole prompt may hold when the provider does not say, as a share of the context. */
        const val DEFAULT_INPUT_PERCENT = 70

        /** Shares of the cold prefix: the tools, the chat's block, and the rest for the system prompt. */
        const val TOOL_SHARE_PERCENT = 50
        const val BLOCK_SHARE_PERCENT = 30

        /** The memories that ride one message stay small, whatever the speed. */
        const val RECALL_MAX_CHARS = 1_200

        /** Assumed when the engine says nothing about its size: the smallest context a local model has. */
        const val ASSUMED_CONTEXT_TOKENS = 4_096

        /** A phone CPU reading a small model, when nothing was measured yet. */
        val CPU_DEFAULT = PromptSpeed(prefillTokensPerSecond = 40.0, fixedCostMs = 1_500)

        /** A phone GPU, when nothing was measured yet. */
        val GPU_DEFAULT = PromptSpeed(prefillTokensPerSecond = 150.0, fixedCostMs = 1_500)

        /**
         * The budget for a request of [contextTokens] (null: the engine did not say) on a model last
         * measured at [sample] on the processor it will run on ([onGpu]); a missing or unusable
         * sample falls back to that processor's default. [inputTokens] is what the provider lets the
         * whole prompt hold (llama.cpp: the input half of its context, less its headroom); null
         * assumes [DEFAULT_INPUT_PERCENT] of the context.
         */
        fun of(contextTokens: Int?, sample: PromptSpeed?, onGpu: Boolean, inputTokens: Int? = null): LocalPromptBudget {
            val usable = sample?.takeIf { it.prefillTokensPerSecond.isFinite() && it.prefillTokensPerSecond > 0.0 }
            val speed = usable?.copy(fixedCostMs = usable.fixedCostMs.coerceAtLeast(0L))
                ?: if (onGpu) GPU_DEFAULT else CPU_DEFAULT
            val context = contextTokens?.takeIf { it > 0 } ?: ASSUMED_CONTEXT_TOKENS
            return LocalPromptBudget(
                contextTokens = context,
                inputTokens = inputTokens?.takeIf { it > 0 } ?: (context.toLong() * DEFAULT_INPUT_PERCENT / 100).toInt(),
                speed = speed,
                measured = usable != null,
            )
        }
    }
}
