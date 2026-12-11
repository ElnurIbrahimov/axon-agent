package me.rerere.llamacpp

import org.json.JSONObject

/**
 * The entire JNI surface for llama.cpp. Nothing else in the codebase calls native code
 * directly, so every native contract change is visible in this one file.
 */
object LlamaCppJni {

    init {
        System.loadLibrary("llamajni")
    }

    /**
     * Registers ggml's compute backends from [nativeLibDir], the app's
     * `applicationInfo.nativeLibraryDir`, and returns the registered backends' names (the CPU
     * backend is "CPU").
     *
     * llama.cpp is built with GGML_BACKEND_DL (see this module's build.gradle.kts), so the CPU
     * backend is not linked into anything [System.loadLibrary] loads: it ships as one
     * `libggml-cpu-<tier>.so` per instruction-set tier, and ggml opens the best one this
     * device's cores support. Until this has run nothing is registered and [nativeLoadModel]
     * refuses to run. ggml's own default search path (the executable's directory and the
     * working directory) means /system/bin and / inside an app, hence the explicit directory,
     * and why native libraries must be extracted at install time (`useLegacyPackaging = true`).
     *
     * Thread-safe and idempotent: only the first successful call registers anything, and
     * later calls return the same names. Throws RuntimeException, naming [nativeLibDir], when
     * no backend could be registered from it.
     */
    external fun nativeLoadBackends(nativeLibDir: String): Array<String>

    fun loadBackends(nativeLibDir: String): List<String> {
        require(nativeLibDir.isNotBlank()) { "nativeLibDir must be applicationInfo.nativeLibraryDir" }
        return nativeLoadBackends(nativeLibDir).toList()
    }

    /**
     * Which CPU features the loaded build detected, for diagnostics and bug reports. Read
     * from the registered backends, so call [nativeLoadBackends] first.
     */
    external fun nativeSystemInfo(): String

    fun systemInfo(): String = nativeSystemInfo()

    /**
     * Loads a GGUF and returns an opaque handle. Throws RuntimeException on failure.
     * The handle is only valid until [nativeFreeModel] releases it: passing it to any
     * function here afterward, or freeing it twice, is undefined behaviour, since nothing
     * here tracks live handles to turn that into a checked error.
     */
    external fun nativeLoadModel(path: String): Long

    /**
     * [nativeLoadModel] that reports the load's progress to [sink] as it goes, on the calling
     * thread. A sink that throws stops the load, and its exception is what this throws.
     */
    external fun nativeLoadModelWithProgress(path: String, sink: LoadProgressSink): Long

    /** Receives a model load's progress. Called from native code, so it is kept from R8. */
    interface LoadProgressSink {
        /** The share of the model's weights loaded so far, 0 to 1, at each whole-percent step. */
        fun onLoadProgress(fraction: Float)
    }

    /** [nativeLoadModelWithProgress] with a plain callback. */
    fun loadModel(path: String, onProgress: (Float) -> Unit): Long =
        nativeLoadModelWithProgress(
            path,
            object : LoadProgressSink {
                override fun onLoadProgress(fraction: Float) = onProgress(fraction)
            },
        )

    /**
     * Whether the GGUF at [path] has a chat template that can think: 1 yes, 0 no, -1 when the
     * file or its template cannot be read. Reads the file's metadata only, never its weights,
     * and needs no registered backend and no loaded model. Blocking.
     */
    external fun nativeTemplateSupportsThinking(path: String): Int

    /** [nativeTemplateSupportsThinking] as true, false, or null for unreadable. */
    fun templateSupportsThinking(path: String): Boolean? =
        when (nativeTemplateSupportsThinking(path)) {
            1 -> true
            0 -> false
            else -> null
        }

    /** Releases a handle from [nativeLoadModel]. Safe to call with 0; see its doc for the freed-handle caveat. */
    external fun nativeFreeModel(handle: Long)

    /** A loaded model's metadata as a JSON object (layers, heads, trained context, sliding
     *  window, weights): what the loader reports, for diagnostics. */
    external fun nativeModelInfo(handle: Long): String

    /**
     * A dry run of a load: the GGUF at [path] and a context of [nCtx] tokens with the given cache
     * types, made exactly as [nativeLoadModel] and [nativeCreateContext] make them (with the same
     * [checkpoints]) but with nothing allocated and no weight read. Returns what the load would
     * hold in memory as JSON, shaped for [MemoryMeasure], or null when the file does not load or
     * such a context cannot be made. Needs [nativeLoadBackends] first and no lock: it touches no
     * loaded model. Blocking: it reads the metadata (the whole vocabulary included) and builds the
     * compute graphs.
     */
    external fun nativeMeasureMemory(
        path: String,
        nCtx: Int,
        nBatch: Int,
        nUBatch: Int,
        cacheTypeK: String,
        cacheTypeV: String,
        checkpoints: Boolean,
    ): String?

    /** [nativeMeasureMemory], read. */
    fun measureMemory(
        path: String,
        nCtx: Int,
        nBatch: Int,
        nUBatch: Int,
        cacheTypeK: String,
        cacheTypeV: String,
        checkpoints: Boolean = true,
    ): MemoryMeasure? =
        nativeMeasureMemory(path, nCtx, nBatch, nUBatch, cacheTypeK, cacheTypeV, checkpoints)?.let(MemoryMeasure::fromJson)

    /** The llama.cpp commit this library was built from (llama.cpp's own build info), or
     *  "unknown" when the build had no git to ask. */
    external fun nativeBuildCommit(): String

    /**
     * Renders an OpenAI-shaped request through the model's own chat template.
     * Returns prompt, grammar and stop conditions as JSON. Optional numeric "temperature",
     * "top_p", "top_k" (a whole number, 0 for off) and "repeat_penalty" in the request are copied
     * into the result for [nativeGenerate]'s sampler; left out, the sampler keeps llama.cpp's
     * defaults (0.8, 0.95, 40 and 1.0, which is off).
     *
     * Thinking: "enable_thinking" (the template's own default is on), "chat_template_kwargs"
     * (extra template variables such as "reasoning_effort") and "reasoning_budget_tokens" (how
     * long the thinking may run before the sampler closes it; kept only for a request that
     * thinks on a template that can). The result's "supports_thinking" says whether the
     * template can think at all.
     *
     * The result's "prompt_tokens" is the rendered prompt's size in tokens, counted exactly as
     * [nativeGenerate] will tokenize it; absent when it could not be counted. Its
     * "message_delimiters" is the text each message starts with, by role, which [nativeGenerate]
     * checkpoints the first and the last user message's starts by; empty when the template has
     * none known.
     *
     * Bytes, not a String: request or rendered prompt text containing a supplementary-plane
     * character (an emoji, for example) is not valid Modified UTF-8, which is what a jstring
     * would require crossing this boundary. [applyTemplate] carries the standard-UTF-8
     * conversion for callers that just want a String in and a String out.
     */
    external fun nativeApplyTemplate(modelHandle: Long, requestJson: ByteArray): ByteArray

    fun applyTemplate(modelHandle: Long, requestJson: String): String =
        String(nativeApplyTemplate(modelHandle, requestJson.toByteArray(Charsets.UTF_8)), Charsets.UTF_8)

    /**
     * Creates the inference context for a loaded model, sized exactly as planned.
     *
     * With [checkpoints], a cache that cannot be cut back at any position is checkpointed while
     * prompts are read ([PromptCheckpoints]) and a sliding window's cache holds its window and one
     * batch. Without, nothing is checkpointed and a window's cache holds the whole context, as
     * before checkpoints: a recurrent state is then reused only by a prompt that carries on from
     * everything it took in.
     *
     * The handle is not a raw `llama_context`: it also owns the cancellation flag
     * [nativeCancelGeneration] sets. Release it with [nativeFreeContext], never with
     * [nativeFreeModel], and free it before the model it was created from.
     */
    external fun nativeCreateContext(
        modelHandle: Long,
        nCtx: Int,
        nBatch: Int,
        nUBatch: Int,
        cacheTypeK: String,
        cacheTypeV: String,
        nThreads: Int,
        checkpoints: Boolean,
    ): Long

    /** Releases a handle from [nativeCreateContext]. Safe to call with 0. */
    external fun nativeFreeContext(handle: Long)

    /**
     * The settings the context at [handle] was made with that shape what its cache holds for each
     * token: the side of the model's original context its size is on (a long-context RoPE rotates
     * the keys with other factors past it), the K and V cache types, whether a window's cache is
     * full-size, the flash-attention mode asked for and the sequences. Not the size itself: saved
     * cells load into any cache with room for them. A saved prompt start ([PromptStarts]) is keyed
     * by them, so a state saved under others is never loaded into it.
     */
    external fun nativeStateSettings(handle: Long): String

    /**
     * Makes a ggml threadpool of [nThreads] for a context to compute with ([nativeAttachThreadpool]),
     * or returns 0 when the CPU backend offers none. Without one, ggml starts and joins a set of
     * threads for every graph, which is every token. With [cores], each thread is pinned to one of
     * them in turn, the thread that computes on the pool included: the pool starts paused, and ggml
     * pins that thread when the pool next resumes, which the next graph does by itself. So compute
     * on a thread kept for that, never a caller's. Needs [nativeLoadBackends] first.
     */
    external fun nativeCreateThreadpool(nThreads: Int, cores: IntArray): Long

    /** Hands a pool from [nativeCreateThreadpool] to a context from [nativeCreateContext] for all
     *  its computing. Free the context before the pool. */
    external fun nativeAttachThreadpool(ctxHandle: Long, pool: Long)

    /** Puts a pool's threads to sleep until the next graph wakes them; between generations only,
     *  never while one runs on it. Safe with 0. */
    external fun nativePauseThreadpool(pool: Long)

    /** Joins a pool's threads and frees it, after the context it computed for. Safe with 0. */
    external fun nativeFreeThreadpool(pool: Long)

    /**
     * Asks the generation running on this context to stop, from any thread.
     *
     * This is the only call on a model or context that may be made while [nativeGenerate] is
     * running ([nativeTemplateSupportsThinking] and [nativeMeasureMemory] touch neither), and
     * the only reason it exists: returning false from a [TokenSink] can only stop generation
     * between tokens, so it cannot interrupt a long prefill, during which no token is
     * produced at all. Setting the flag when nothing is running is harmless, since each
     * generation clears it before starting.
     *
     * The caller must not free the context concurrently with a generation or with this call.
     */
    external fun nativeCancelGeneration(handle: Long)

    /** Clears the cancel flag of the context at [handle]; called under the runtime lock before a generation. */
    external fun nativeResetCancel(handle: Long)

    /**
     * For tests: cuts the last byte off every checkpoint the context at [ctxHandle] keeps
     * ([PromptCheckpoints]), so the next prompt that would start from one finds it damaged, as a
     * state that no longer loads would be, and reads the whole prompt instead. Returns how many it
     * cut. Never while [nativeGenerate] runs on the context.
     */
    external fun nativeDamageCheckpoints(ctxHandle: Long): Int

    /**
     * Receives generated text, and how the generation is going. Return false from [onToken] to
     * stop generation. Called from native code by name, so it is kept from R8.
     */
    interface TokenSink {
        /**
         * One slice of generated text as UTF-8 bytes, guaranteed to end on a character
         * boundary. Bytes rather than a String because a token can carry part of a character:
         * a byte-level vocabulary emits one token per byte for any character it has no whole
         * token for, and decoding half a character on its own turns it permanently into a
         * replacement character.
         */
        fun onToken(pieceUtf8: ByteArray): Boolean

        /**
         * After each slice of the prompt is read: [done] of the prompt's [total] tokens are in
         * the cache, the ones reused from the previous generation included. No token comes out
         * while a long prompt is read, so this is the only sign of life then.
         */
        fun onProgress(done: Int, total: Int) {}

        /**
         * Once, as the last call of every generation however it ended (finished, stopped, or
         * failed once under way; a call refused for bad handles gets none): the prompt's size and
         * how much of it the cache already held, the time spent reading the rest, and the tokens
         * generated and the time that took. A failure's exception still reaches the caller.
         */
        fun onStats(promptTokens: Int, reusedTokens: Int, promptMs: Long, decodedTokens: Int, decodeMs: Long) {}

        /**
         * What the generation did with the saved prompt start it was given ([nativeGenerate]'s
         * startPath): a [PromptStartOutcome] number, the file's size in bytes when it was saved
         * (what it would have taken when it was not), and the milliseconds it took, which
         * [onStats]' prompt time leaves out. At most twice: a start that did not load is dropped,
         * then saved anew.
         */
        fun onPromptStart(outcome: Int, bytes: Long, ms: Long) {}

        /** Asked right before a saved start is loaded or saved: false when the owner turned saved
         *  starts off meanwhile, and nothing is loaded or saved then. */
        fun promptStartAllowed(): Boolean = true
    }

    /**
     * Streams a completion for a prompt already rendered by [nativeApplyTemplate], and returns
     * how it ended as a [GenerationStop] number (see [GenerationStop.fromNative]).
     *
     * [maxTokens] is capped at the room the prompt leaves in the context; a reply that ends on
     * either cap is a length stop.
     *
     * The context's cache keeps what the last generation read and wrote, a Stop's included. This
     * one reuses as much of it as its prompt shares and the cache can serve: as it is, or from a
     * checkpoint saved while an earlier prompt was read, for a cache with a sliding window or a
     * recurrent state that cannot be cut back at any position ([PromptCheckpoints]). The rest is
     * read. [TokenSink.onStats]' reusedTokens is what was kept.
     *
     * [startPath] names the file for the prompt's shared start (the blob's "shared_start_tokens",
     * see [PromptStarts]); null for none. [startMode] 1 loads it when the cache, a checkpoint
     * included, serves at least 64 fewer of its tokens, checked whole first
     * (a file that fails is deleted and, with [startMaxBytes] above 0, saved anew); 2 saves it when
     * the prompt is read through the start, unless it would take more than [startMaxBytes]. Either
     * waits for a Stop and for [TokenSink.promptStartAllowed]; [TokenSink.onPromptStart] hears what
     * was done. The prompt is checkpointed where the start ends ([PromptCheckpoints]).
     *
     * [appliedTemplateJson] is the bytes that call returned, passed through unchanged. It
     * carries the prompt, the grammar and the grammar's triggers and preserved tokens
     * together, so a caller cannot forward the grammar while dropping the triggers it needs
     * in order to ever activate.
     *
     * CONTRACT: the blob is opaque to Kotlin. Do not rebuild it, filter it, re-serialise it,
     * or pass a subset of it. Turning it into a typed data class is the obvious-looking
     * improvement and it is precisely what this shape exists to prevent: every field in it is
     * load-bearing for either generation or parsing, several in ways that fail silently rather
     * than loudly, and a hand-maintained mirror of it will drift. Reading a field out of it is
     * fine ([LlamaCppRuntime] reads "supports_thinking", [parserIdOf] the parser's id); handing
     * back anything but these exact bytes is not. Hold the bytes, hand them back.
     */
    external fun nativeGenerate(
        ctxHandle: Long,
        modelHandle: Long,
        appliedTemplateJson: ByteArray,
        maxTokens: Int,
        sink: TokenSink,
        startPath: String?,
        startMode: Int,
        startMaxBytes: Long,
    ): Int

    /**
     * Parses generated text into an OpenAI-shaped message. Safe on partial text.
     *
     * Takes the same [appliedTemplateJson] blob as [nativeGenerate], under the same opacity
     * contract: reading a response requires the parser the template layer built for that exact
     * request, which no amount of format name alone can reconstruct. Passing a blob with no
     * parser is refused rather than quietly parsed as plain content, since that silently
     * discards every tool call.
     *
     * The blob names that parser; native code keeps it, and the text is tokenized with the
     * vocabulary of the model that applied the template. So the parse is refused once that model
     * is freed, or once 8 later templates have been applied without this parser being used.
     */
    external fun nativeParseChat(
        textUtf8: ByteArray,
        isPartial: Boolean,
        appliedTemplateJson: ByteArray,
    ): ByteArray

    /**
     * [nativeParseChat] for the parser the applied blob names in its "parser" field, given that id
     * ([parserIdOf]) instead of the blob. A streaming reply is parsed many times and the blob
     * carries the whole prompt, so the id is read out of it once per generation. An empty id is
     * refused like a blob without a parser.
     */
    external fun nativeParseReply(textUtf8: ByteArray, isPartial: Boolean, parserId: String): ByteArray

    /** [nativeParseReply] with String in and out. */
    fun parseReply(text: String, isPartial: Boolean, parserId: String): String =
        String(nativeParseReply(text.toByteArray(Charsets.UTF_8), isPartial, parserId), Charsets.UTF_8)

    /** The id of the parser [appliedTemplateJson] names ("parser"), empty when it names none. */
    fun parserIdOf(appliedTemplateJson: String): String =
        JSONObject(appliedTemplateJson).optString("parser", "")

    /**
     * [nativeGenerate] with String in and out. Decoding each piece separately is safe because
     * native only ever emits whole characters. [start] is the saved prompt start to load or save on
     * the way (null for none), [startAllowed] is asked right before either, and [onStart] hears
     * what was done with it. The stats' [GenerationStats.startMs] is the time that took.
     */
    fun generate(
        ctxHandle: Long,
        modelHandle: Long,
        appliedTemplateJson: String,
        maxTokens: Int,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        onStats: (GenerationStats) -> Unit = {},
        start: PromptStartRequest? = null,
        startAllowed: () -> Boolean = { true },
        onStart: (PromptStartOutcome, Long) -> Unit = { _, _ -> },
        onPiece: (String) -> Boolean,
    ): GenerationStop {
        // Renamed for the sink below: inside it, onProgress and onStats would name the sink's
        // own methods and call themselves.
        val reportProgress = onProgress
        val reportStats = onStats
        val reportStart = onStart
        val askAllowed = startAllowed
        // Every onPromptStart comes before onStats, the last call.
        var startMs = 0L
        val stop = nativeGenerate(
            ctxHandle,
            modelHandle,
            appliedTemplateJson.toByteArray(Charsets.UTF_8),
            maxTokens,
            object : TokenSink {
                override fun onToken(pieceUtf8: ByteArray): Boolean =
                    onPiece(String(pieceUtf8, Charsets.UTF_8))

                override fun onProgress(done: Int, total: Int) = reportProgress(done, total)

                override fun onStats(
                    promptTokens: Int,
                    reusedTokens: Int,
                    promptMs: Long,
                    decodedTokens: Int,
                    decodeMs: Long,
                ) = reportStats(GenerationStats(promptTokens, reusedTokens, promptMs, decodedTokens, decodeMs, startMs))

                override fun onPromptStart(outcome: Int, bytes: Long, ms: Long) {
                    startMs += ms
                    PromptStartOutcome.fromNative(outcome)?.let { reportStart(it, bytes) }
                }

                override fun promptStartAllowed(): Boolean = askAllowed()
            },
            start?.path,
            start?.mode ?: 0,
            start?.saveMaxBytes ?: 0L,
        )
        return GenerationStop.fromNative(stop)
    }

    /** [nativeParseChat] with String in and out. */
    fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String =
        String(
            nativeParseChat(
                text.toByteArray(Charsets.UTF_8),
                isPartial,
                appliedTemplateJson.toByteArray(Charsets.UTF_8),
            ),
            Charsets.UTF_8,
        )
}

/** How a generation ended. */
enum class GenerationStop {
    /** The model ended its reply. */
    END,

    /** The token cap ended it: the request's own cap, or the room the prompt left in the context. */
    LENGTH,

    /** It was stopped: the sink refused a token or a cancel arrived, or it never started. */
    STOPPED;

    companion object {
        /** The number [LlamaCppJni.nativeGenerate] returns (llama_jni.cpp's STOP_ values). */
        internal fun fromNative(code: Int): GenerationStop = when (code) {
            0 -> END
            1 -> LENGTH
            2 -> STOPPED
            else -> error("unknown stop reason from native code: $code")
        }
    }
}

/**
 * What one generation cost, as native code reported it at its end
 * ([LlamaCppJni.TokenSink.onStats]): [promptTokens] is the whole rendered prompt and
 * [reusedTokens] the part of it the cache already held, so only the rest was read, in
 * [promptMs]; [decodedTokens] were generated in [decodeMs]. [startMs] went on loading or saving
 * the prompt's saved start ([PromptStarts]), and is in neither.
 */
data class GenerationStats(
    val promptTokens: Int,
    val reusedTokens: Int,
    val promptMs: Long,
    val decodedTokens: Int,
    val decodeMs: Long,
    val startMs: Long = 0,
)
