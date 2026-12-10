package me.rerere.llamacpp

import kotlin.math.abs

/**
 * When to save the cache while a prompt is read, and which saved state a later prompt starts from,
 * for a cache that cannot be cut back at any position: a sliding-window cache keeps only its last
 * window and overwrites what came before, and a recurrent state (a hybrid's included) holds only
 * the point it reached. Such a state is saved with llama.cpp's partial sequence state (the window's
 * cells, the recurrent state); the full-attention layers keep every position and are simply cut.
 *
 * Native code keeps the checkpoints with its context ([LlamaCppJni.nativeGenerate]) and asks this
 * object at each decision through the `...ForNative` functions, which only translate arrays. The
 * rules follow llama.cpp's own server (tools/server: create_checkpoint, get_reuse), sized for a
 * phone: a few checkpoints, in memory only, one of them kept at the end of the system prompt.
 */
object PromptCheckpoints {

    /** The most checkpoints a context keeps. */
    const val MAX_COUNT = 3

    /**
     * The most memory a context's checkpoints take together. Spark-X2.6's is 54 MiB (512 window
     * cells of 27 layers), so the one kept at the system prompt's end and two more fit. A model
     * whose window alone could not fit keeps its window cache full-size instead
     * ([keepsWindowWhole]). A plan reserves at most this ([ContextPlanner]).
     */
    const val MAX_BYTES = 200L * 1024 * 1024

    /** The fewest tokens a checkpoint is from the prompt's start, and the first user message's from
     *  any other checkpoint: a closer one would save less reading than the slot and the copy it
     *  costs. The points near the end and at the last user message are kept however close they are,
     *  as llama.cpp's server keeps them: each serves its own kind of next prompt. */
    const val MIN_SPACING = 32

    /** Tokens before the prompt's end a checkpoint is taken at. A follow-up shares the prompt up to
     *  about there: the template often renders the end of the last turn differently once a reply
     *  follows it, and a regenerated reply needs at least one token read again. */
    private const val END_OFFSET = 4

    /** Bytes of one cached K or V element at f16, the widest cache type a plan picks. */
    private const val F16_BYTES = 2L

    /** One saved state: the cache as it was after [nTokens] tokens of a prompt, holding positions
     *  [posMin] to [posMax], in [bytes]. A window's [posMin] is where its saved cells start. */
    data class Checkpoint(val nTokens: Int, val posMin: Int, val posMax: Int, val bytes: Long = 0)

    /**
     * What a prompt reuses: the first [nPast] of its tokens stay in the cache and the rest is read;
     * [restore] is the index of the checkpoint to load first, -1 to use the cache as it is. [keep]
     * says, for each checkpoint, whether it stays once that is done: one made for tokens this prompt
     * does not share is no use to it or to any later prompt.
     */
    data class Reuse(val nPast: Int, val restore: Int, val keep: List<Boolean>)

    /**
     * What a prompt of [nPrompt] tokens, whose first [nPrefix] are what the cache was filled with,
     * can reuse. [nSwa] is the sliding window when the cache's state may start inside the window
     * the next token reads (a plain sliding-window model), 0 when the state must end right before
     * the next token (a dense or a recurrent model). [livePosMin] is the earliest position the cache
     * holds now, -1 for none.
     *
     * Reading goes on from the end of what is kept, except that a prompt kept whole reads its last
     * token again, for the logits the first reply token is sampled from. What is kept serves when it
     * holds everything that first token attends to: the cache as it is, else the checkpoint with the
     * most tokens that does, read on from where it ends. A window checkpoint may end one token past
     * the shared prefix, since its last cell is cut like any window cell; a recurrent state has
     * taken in every token it saw and cannot give one back, so its checkpoint must end within the
     * shared prefix. With neither, nothing is reused and every checkpoint goes, since the cache is
     * cleared.
     */
    fun reuse(nPrefix: Int, nPrompt: Int, nSwa: Int, livePosMin: Int, checkpoints: List<Checkpoint>): Reuse {
        val none = Reuse(0, -1, checkpoints.map { false })
        if (nPrefix <= 0) return none
        fun firstRead(kept: Int) = if (kept == nPrompt) kept - 1 else kept
        // Whether a state starting at posMin holds what the token at read attends to: its window
        // back from it, or everything before it. A state starting at 0 holds every position up to
        // its end; llama.cpp's server lets only checkpoints count that, so a short prompt on a
        // sliding window would be read again whole with its cache intact.
        fun serves(posMin: Int, read: Int) = when {
            posMin < 0 || read <= 0 -> false
            posMin == 0 -> true
            nSwa > 0 -> posMin <= read - nSwa + 1
            else -> posMin < read
        }
        fun keep(posNext: Int) = checkpoints.map { it.posMax <= posNext && it.nTokens <= nPrefix }

        val liveRead = firstRead(nPrefix)
        if (serves(livePosMin, liveRead)) return Reuse(liveRead, -1, keep(nPrefix))

        var restore = -1
        var nPast = 0
        var posNext = 0
        checkpoints.forEachIndexed { i, checkpoint ->
            if (checkpoint.posMax > nPrefix) return@forEachIndexed
            if (nSwa == 0 && checkpoint.nTokens > nPrefix) return@forEachIndexed
            val end = minOf(nPrefix, checkpoint.nTokens)
            val read = firstRead(end)
            if (!serves(checkpoint.posMin, read)) return@forEachIndexed
            if (restore < 0 || checkpoint.nTokens > checkpoints[restore].nTokens) {
                restore = i
                nPast = read
                posNext = end
            }
        }
        return if (restore < 0) none else Reuse(nPast, restore, keep(posNext))
    }

    /**
     * Where a prompt of [nPrompt] tokens, read from token [start] on in slices of [nBatch], is
     * checkpointed, as token counts in increasing order:
     * - the start of the first user message ([firstUserStart]), which is the end of the system
     *   prompt, the tools and the context: a prompt whose older turns were trimmed or edited is read
     *   again from there;
     * - the start of the last user message ([lastUserStart]), for an edit of that message;
     * - two points near the end, for a follow-up or a regenerated reply.
     *
     * A boundary is -1 when the template names none. A point the cache is already past, within
     * [MIN_SPACING] of the prompt's start, or where a checkpoint the context keeps ([kept], their
     * token counts) already is, is left out, and so is the first user message's start when it is
     * within [MIN_SPACING] of a kept checkpoint or an earlier point.
     */
    fun positions(
        nPrompt: Int,
        start: Int,
        nBatch: Int,
        nUbatch: Int,
        firstUserStart: Int,
        lastUserStart: Int,
        kept: List<Int>,
    ): List<Int> {
        val unspaced = sortedSetOf<Int>()
        if (lastUserStart >= 0) unspaced += lastUserStart
        for (offset in listOf(END_OFFSET + nUbatch, END_OFFSET)) {
            unspaced += nPrompt - minOf(nBatch, offset)
        }
        val candidates = sortedSetOf<Int>().apply {
            addAll(unspaced)
            if (firstUserStart >= 0) add(firstUserStart)
        }
        val taken = mutableListOf<Int>()
        for (position in candidates) {
            if (position < start || position >= nPrompt || position < MIN_SPACING || position in kept) continue
            if (position !in unspaced && (kept + taken).any { abs(position - it) < MIN_SPACING }) continue
            taken += position
        }
        return taken
    }

    /**
     * Which [checkpoints] go to make room for a new one after [nTokens] tokens taking [bytes], until
     * no more than [MAX_COUNT] remain with the new one and together they take no more than
     * [MAX_BYTES]: one at the same point first, then the ones with the fewest tokens, the earliest
     * spared. That one is the end of the system prompt a trimmed history is read again from, and it
     * goes only when nothing else makes room. Indices in increasing order; null when the new one is
     * not made at all because it alone is over the cap or has no size.
     */
    fun evictions(checkpoints: List<Checkpoint>, nTokens: Int, bytes: Long): List<Int>? {
        if (bytes <= 0 || bytes > MAX_BYTES) return null
        val evicted = checkpoints.indices.filter { checkpoints[it].nTokens == nTokens }.toMutableSet()
        val others = checkpoints.indices.filterNot { it in evicted }.sortedBy { checkpoints[it].nTokens }
        // The earliest is spared unless the new one comes before it, and then takes its place.
        val spared = others.firstOrNull()?.takeIf { checkpoints[it].nTokens < nTokens }
        val order = if (spared == null) others else others.drop(1) + spared
        var count = others.size
        var total = others.sumOf { checkpoints[it].bytes }
        for (i in order) {
            if (count < MAX_COUNT && total + bytes <= MAX_BYTES) break
            evicted += i
            count -= 1
            total -= checkpoints[i].bytes
        }
        return evicted.sorted()
    }

    /**
     * At most what the state of one full window takes, from a model's shape: [nSwa] cells of every
     * layer, each holding K and V of [headK] and [headV] for its KV heads, at f16. llama.cpp names
     * neither which layers have a window nor each layer's KV heads, so every layer counts, with the
     * first layer's KV heads ([nHeadKv]), or the query heads ([nHead]) when that layer has none, as
     * a hybrid whose first layer is a convolution does. A head size of 0 (not in the file) is
     * [nEmbd] over [nHead].
     */
    fun windowStateBytes(nSwa: Int, nLayer: Int, nEmbd: Int, nHead: Int, nHeadKv: Int, headK: Int, headV: Int): Long {
        if (nSwa <= 0) return 0L
        val heads = if (nHeadKv > 0) nHeadKv else nHead
        val fallbackHead = if (nHead > 0) nEmbd / nHead else 0
        val k = if (headK > 0) headK else fallbackHead
        val v = if (headV > 0) headV else fallbackHead
        return nSwa.toLong() * nLayer * heads * (k + v) * F16_BYTES
    }

    /**
     * Whether a model's window cache stays full-size, holding the whole context, instead of its
     * window and one batch: when one window's state ([windowStateBytes]) could not fit
     * [MAX_BYTES], no checkpoint could hold it, and a cache cut to its window would then lose any
     * prompt that shares less than the cache holds. A full-size window cache can be cut anywhere.
     */
    fun keepsWindowWhole(nSwa: Int, nLayer: Int, nEmbd: Int, nHead: Int, nHeadKv: Int, headK: Int, headV: Int): Boolean =
        windowStateBytes(nSwa, nLayer, nEmbd, nHead, nHeadKv, headK, headV) > MAX_BYTES

    /**
     * [reuse] for native code. [checkpoints] holds each checkpoint's token count, first and last
     * position in turn. Returns the tokens kept, the index of the checkpoint to restore (-1 for
     * none), then 1 for each checkpoint that stays and 0 for each that goes.
     */
    @JvmStatic
    fun reuseForNative(nPrefix: Int, nPrompt: Int, nSwa: Int, livePosMin: Int, checkpoints: IntArray): IntArray {
        val reuse = reuse(nPrefix, nPrompt, nSwa, livePosMin, unflatten(checkpoints, LongArray(checkpoints.size / 3)))
        return intArrayOf(reuse.nPast, reuse.restore) + reuse.keep.map { if (it) 1 else 0 }
    }

    /** [positions] for native code; [kept] holds the token counts of the checkpoints the context keeps. */
    @JvmStatic
    fun positionsForNative(
        nPrompt: Int,
        start: Int,
        nBatch: Int,
        nUbatch: Int,
        firstUserStart: Int,
        lastUserStart: Int,
        kept: IntArray,
    ): IntArray = positions(nPrompt, start, nBatch, nUbatch, firstUserStart, lastUserStart, kept.toList()).toIntArray()

    /** [evictions] for native code, with [checkpoints] laid out as for [reuseForNative] and [bytes]
     *  holding each one's size. */
    @JvmStatic
    fun evictionsForNative(checkpoints: IntArray, bytes: LongArray, nTokens: Int, newBytes: Long): IntArray? =
        evictions(unflatten(checkpoints, bytes), nTokens, newBytes)?.toIntArray()

    /** [keepsWindowWhole] for native code, asked for every model with a window before its context
     *  (or a dry run of it) is made. */
    @JvmStatic
    fun keepsWindowWholeForNative(nSwa: Int, nLayer: Int, nEmbd: Int, nHead: Int, nHeadKv: Int, headK: Int, headV: Int): Boolean =
        keepsWindowWhole(nSwa, nLayer, nEmbd, nHead, nHeadKv, headK, headV)

    private fun unflatten(flat: IntArray, bytes: LongArray): List<Checkpoint> {
        require(flat.size % 3 == 0 && flat.size / 3 == bytes.size) { "checkpoints come as triples, one size each" }
        return bytes.indices.map { Checkpoint(flat[3 * it], flat[3 * it + 1], flat[3 * it + 2], bytes[it]) }
    }
}
