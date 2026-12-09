package me.rerere.rikkahub.data.ai

/**
 * There used to be TWO context-limit classifiers with different
 * marker lists: this one (llama.cpp/phrase set) inside GenerationLoop and a richer one in
 * ChatSupportFunctions used by the compaction retry. A failure recognised by one and not the
 * other behaved inconsistently: the loop failed over ("context limit") while the compaction
 * retry did not fire, or vice versa.
 *
 * One predicate, union of both marker sets, walking the cause chain. Lowercased and
 * underscore-normalised so `context_length_exceeded` matches `context length exceeded`.
 *
 * The HTTP status decides first when there is one: a rate limit, a sign-in or payment problem,
 * a missing model or a timeout ([NOT_CONTEXT_LIMIT_STATUSES]) is never a too-long chat, even when
 * its text mentions tokens, so it keeps its own handling (wait and retry, the error card) instead
 * of squashing the chat into a summary. A provider's "answer too big" (max_tokens) refusal is no
 * overflow either: phrases that fit it as well as a too-long prompt are not markers.
 */
internal fun Throwable.isContextLimitError(): Boolean {
    val status = statusCodeOf(this)
        ?: generateSequence(this) { it.cause }
            .take(8)
            .filterIsInstance<me.rerere.ai.provider.providers.openai.ResponseStreamErrorException>()
            .firstOrNull()
            ?.statusCode
    if (status != null && status in NOT_CONTEXT_LIMIT_STATUSES) return false
    val markers = listOf(
        "context length exceeded",
        "context length",
        "context window",
        "maximum context",
        "max context",
        "prompt is too long",
        "prompt too long",
        "too many tokens",
        "token limit",
        "input is too long",
        // Gemini: "The input token count (N) exceeds the maximum number of tokens allowed (M)".
        "exceeds the maximum number of tokens",
        // Native llama.cpp: "prompt does not fit the context" is thrown during prefill when
        // the prompt is longer than the planned context, and "ran out of context while
        // generating" when decoding exhausts it. Deterministic for the same prompt.
        "prompt does not fit the context",
        "ran out of context while generating",
        // llama-server: "request (N tokens) exceeds the available context size (M tokens), try
        // increasing it", error type exceed_context_size_error. Not a bare "context size": a
        // setup error that names it ("invalid context size") is no overflow.
        "available context size",
        "context size has been exceeded",
        "exceed context size",
        "exceeds the available context",
        // LiteRT-LM (the texts in its native library, 0.13 and 0.20): a prompt longer than the
        // engine's max_num_tokens ("Input token ids are too long. Exceeding the maximum number of
        // tokens allowed: N >= M"), a reply that fills it ("Reached maximum number of tokens.",
        // "Max number of tokens reached, the context window is full.", the MaxNumTokensReached
        // task state), "(N) exceeds max_num_tokens (M)" and "... exceeds the KV cache size ...".
        // They come as a RESOURCE_EXHAUSTED or INVALID_ARGUMENT status, and are known by these
        // words, not by the code: RESOURCE_EXHAUSTED alone is also an engine out of memory or,
        // from Google's APIs, a spent quota. "context window" above covers its "Not enough space
        // left in the context window for the input".
        "input token ids are too long",
        "exceeding the maximum number of tokens",
        "reached maximum number of tokens",
        "max number of tokens reached",
        "maxnumtokensreached",
        "exceeds max num tokens",
        "exceeds the kv cache size",
    )
    return generateSequence(this) { it.cause }
        .take(8)
        .any { cause ->
            val text = (cause.message.orEmpty() + " " + cause.toString())
                .lowercase()
                .replace('_', ' ')
            markers.any { marker -> marker in text }
        }
}

/** Statuses that are never a too-long chat, whatever the error's text says. */
private val NOT_CONTEXT_LIMIT_STATUSES = setOf(401, 402, 403, 404, 408, 409, 425, 429)
