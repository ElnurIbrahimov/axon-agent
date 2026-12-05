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
 */
internal fun Throwable.isContextLimitError(): Boolean {
    val markers = listOf(
        "context length exceeded",
        "context length",
        "context window",
        "maximum context",
        "max context",
        "maximum tokens",
        "prompt is too long",
        "prompt too long",
        "too many tokens",
        "token limit",
        "input is too long",
        // Gemini: "The input token count (N) exceeds the maximum number of tokens allowed (M)".
        "exceeds the maximum number of tokens",
        "exceeds the model",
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
