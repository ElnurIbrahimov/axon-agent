package me.rerere.llamacpp

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.locallm.MemoryGuard
import org.json.JSONObject

/**
 * Seam over [LlamaCppJni] so the runtime's state machine is testable on the JVM without
 * loading native code. Mirrors [LlamaCppJni]'s String-in/String-out convenience wrappers
 * rather than the raw byte-array externs.
 */
interface LlamaCppNative {
    /** Mirrors [LlamaCppJni.loadBackends]: registers ggml's backends from the app's native
     *  library directory, once per process. Must run before [loadModel]. */
    fun loadBackends(nativeLibDir: String) {}

    /** Mirrors [LlamaCppJni.loadModel]: [onProgress] gets the share of the weights loaded so
     *  far, on the calling thread. */
    fun loadModel(path: String, onProgress: (Float) -> Unit): Long
    fun freeModel(handle: Long)
    fun modelInfo(handle: Long): String
    fun createContext(
        modelHandle: Long,
        nCtx: Int,
        nBatch: Int,
        nUBatch: Int,
        cacheTypeK: String,
        cacheTypeV: String,
        nThreads: Int,
    ): Long

    fun freeContext(handle: Long)

    /** Mirrors [LlamaCppJni.nativeCancelGeneration]: safe from any thread, harmless when
     *  nothing is running. */
    fun cancelGeneration(handle: Long)

    /** Mirrors [LlamaCppJni.nativeResetCancel]: clears a stale cancel before a generation starts. */
    fun resetCancel(handle: Long) {}

    fun applyTemplate(modelHandle: Long, requestJson: String): String

    /** Mirrors [LlamaCppJni.templateSupportsThinking]: reads the file's metadata, never its
     *  weights. Null when unknown. */
    fun templateSupportsThinking(modelPath: String): Boolean? = null

    /** Mirrors [LlamaCppJni.nativeReadModelInfo]: [modelInfo] for a file that is not loaded,
     *  read from its metadata. Null when the file cannot be read. */
    fun readModelInfo(path: String): String? = null

    /** Mirrors [LlamaCppJni.nativeBuildCommit]: the llama.cpp commit this library was built
     *  from. Null when unknown. */
    fun buildCommit(): String? = null

    /**
     * Mirrors [LlamaCppJni.generate]. [appliedTemplateJson] is the opaque blob
     * [LlamaCppJni.nativeApplyTemplate] returned, carrying the prompt, the grammar and
     * the grammar's triggers together; it must be passed through unchanged. [onProgress] runs
     * after each prompt slice, [onStats] once at the end however it ended.
     */
    fun generate(
        ctxHandle: Long,
        modelHandle: Long,
        appliedTemplateJson: String,
        maxTokens: Int,
        onProgress: (done: Int, total: Int) -> Unit,
        onStats: (GenerationStats) -> Unit,
        onPiece: (String) -> Boolean,
    ): GenerationStop

    fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String
}

/** Delegates straight to [LlamaCppJni]'s String-in/String-out wrappers. */
object RealLlamaCppNative : LlamaCppNative {
    override fun loadBackends(nativeLibDir: String) {
        LlamaCppJni.loadBackends(nativeLibDir)
    }

    override fun loadModel(path: String, onProgress: (Float) -> Unit) = LlamaCppJni.loadModel(path, onProgress)
    override fun freeModel(handle: Long) = LlamaCppJni.nativeFreeModel(handle)
    override fun modelInfo(handle: Long): String = LlamaCppJni.nativeModelInfo(handle)
    override fun createContext(
        modelHandle: Long,
        nCtx: Int,
        nBatch: Int,
        nUBatch: Int,
        cacheTypeK: String,
        cacheTypeV: String,
        nThreads: Int,
    ) = LlamaCppJni.nativeCreateContext(
        modelHandle, nCtx, nBatch, nUBatch, cacheTypeK, cacheTypeV, nThreads,
    )

    override fun freeContext(handle: Long) = LlamaCppJni.nativeFreeContext(handle)
    override fun cancelGeneration(handle: Long) = LlamaCppJni.nativeCancelGeneration(handle)
    override fun resetCancel(handle: Long) = LlamaCppJni.nativeResetCancel(handle)
    override fun applyTemplate(modelHandle: Long, requestJson: String) =
        LlamaCppJni.applyTemplate(modelHandle, requestJson)

    override fun templateSupportsThinking(modelPath: String) =
        LlamaCppJni.templateSupportsThinking(modelPath)

    override fun readModelInfo(path: String): String? = LlamaCppJni.nativeReadModelInfo(path)

    override fun buildCommit(): String? = LlamaCppJni.nativeBuildCommit()

    override fun generate(
        ctxHandle: Long,
        modelHandle: Long,
        appliedTemplateJson: String,
        maxTokens: Int,
        onProgress: (done: Int, total: Int) -> Unit,
        onStats: (GenerationStats) -> Unit,
        onPiece: (String) -> Boolean,
    ) = LlamaCppJni.generate(ctxHandle, modelHandle, appliedTemplateJson, maxTokens, onProgress, onStats, onPiece)

    override fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String) =
        LlamaCppJni.parseChat(text, isPartial, appliedTemplateJson)
}

/** Thrown when the planned configuration cannot fit in the memory the device has free. */
class ModelTooLargeException(message: String) : RuntimeException(message)

/** How long a chat's unused prompt keeps helpers off the runtime: as long as LiteRT keeps an
 *  idle engine loaded. */
internal const val CHAT_HOLD_IDLE_MS: Long = 15 * 60 * 1000L

/**
 * Owns one loaded model and its context.
 *
 * `llama_context` is not thread-safe, so [generate] holds [mutex] for its whole duration,
 * and a second call made while one is running is refused rather than queued: the caller
 * asked to run inference concurrently on a context that cannot support it, which is a bug
 * at the call site, not something to paper over. [load] and [unload] take the same
 * [mutex], so neither can touch the handles while a generation is inside native code -
 * the use-after-free [LlamaCppJni.nativeCancelGeneration]'s doc warns about. [applyTemplate]
 * takes it too, for the same reason: it dereferences [modelHandle] in native code just like
 * [generate] does.
 *
 * [cancelGeneration] deliberately does not take [mutex]: it is the only way to interrupt
 * a prefill (a [LlamaCppJni.TokenSink] can only refuse a token between tokens, and no
 * token is produced during a prefill at all), so it must work from another thread while
 * [generate] holds the lock. It still cannot be allowed to race the context being freed -
 * that exact pairing is what nativeCancelGeneration's contract forbids - so it and the
 * context-free step share the narrower [cancelFreeLock] instead.
 */
class LlamaCppRuntime(
    private val native: LlamaCppNative = RealLlamaCppNative,
    /** Monotonic milliseconds, for how long a chat's prompt has sat unused. */
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {

    @Volatile
    private var modelHandle: Long = 0

    @Volatile
    private var contextHandle: Long = 0

    /** The plan [load] created the current context from. Written under [mutex] by [load]
     *  and [unloadLocked], read without it - see the class doc. */
    @Volatile
    private var plan: ContextPlan? = null

    private val mutex = Mutex()

    private val generations = java.util.concurrent.atomic.AtomicLong(0)

    /** The highest generation number a Stop has named; a generation at or below it never starts. */
    private val cancelledUpTo = java.util.concurrent.atomic.AtomicLong(0)

    /** The number of the generation inside native code, 0 when none. */
    @Volatile
    private var runningGeneration = 0L

    /** Guards [contextHandle] between [cancelGeneration] and the free step in
     *  [unloadLocked], since llama.cpp forbids freeing a context while a call to
     *  nativeCancelGeneration on it is in flight. */
    private val cancelFreeLock = Any()

    /** Whether the loaded model's chat template can think, as the first template applied after
     *  the load reported it; null until then, and after [unload]. */
    @Volatile
    var templateThinks: Boolean? = null
        private set

    /** What the last generation cost, as native code reported it at its end however it ended;
     *  null before the first. */
    @Volatile
    var lastStats: GenerationStats? = null
        private set

    /** The threads the loaded context computes with; null while nothing is loaded. */
    @Volatile
    var loadedThreads: Int? = null
        private set

    /** Chat requests between [chatStarted] and [chatEnded]. */
    private val chatsInFlight = java.util.concurrent.atomic.AtomicInteger(0)

    /** The cache holds a chat's prompt: the last generation was a chat's. A helper's generation
     *  replaces that prompt, and so do [load] and [unload]. */
    @Volatile
    private var chatResident = false

    /** When a chat last used this runtime ([clockMs]). */
    @Volatile
    private var chatUsedAtMs = 0L

    /**
     * True while a chat request runs on this runtime ([chatStarted] to [chatEnded], its model
     * load included), and while a chat's prompt is still what the cache holds, the warm prefix
     * the chat's next turn reuses instead of reading the whole prompt again. A helper's
     * generation ([generate] with chat false: a generateText call with no session id) replaces
     * that prompt, and so do [load] and [unload]. A prompt left unused for [CHAT_HOLD_IDLE_MS]
     * no longer counts: nothing unloads this runtime when idle, so without that lapse one chat
     * would keep every helper off it for the rest of the process. Cheap and thread-safe: it
     * reads three fields and takes no lock.
     */
    fun holdsChat(): Boolean =
        chatsInFlight.get() > 0 || (chatResident && clockMs() - chatUsedAtMs < CHAT_HOLD_IDLE_MS)

    /** A chat request begins (the provider's streamText, or a generateText call that carries a
     *  session id), before its model load; pair it with [chatEnded]. */
    internal fun chatStarted() {
        chatsInFlight.incrementAndGet()
        chatUsedAtMs = clockMs()
    }

    /** The chat request [chatStarted] announced is over, however it ended. */
    internal fun chatEnded() {
        chatUsedAtMs = clockMs()
        chatsInFlight.decrementAndGet()
    }

    /**
     * Whether the GGUF at [modelPath] has a chat template that can think, read from the file's
     * metadata without loading its weights; null when the file or its template cannot be read.
     * Blocking, so call it off the main thread. It needs no loaded model and takes no lock, so it
     * is safe while a generation runs.
     */
    fun templateSupportsThinking(modelPath: String): Boolean? = native.templateSupportsThinking(modelPath)

    /** The llama.cpp commit the native library was built from ("unknown" for a build made
     *  without git), or null when it cannot be read. Needs no model and takes no lock. */
    fun buildCommit(): String? = native.buildCommit()

    /**
     * Registers ggml's compute backends from [nativeLibDir], the app's
     * `applicationInfo.nativeLibraryDir` (see [LlamaCppJni.nativeLoadBackends]). Must have
     * succeeded before [load]. Process-wide and idempotent, so a caller may simply call it
     * before every load; it does not touch the model or context, so it takes no lock here.
     */
    fun loadBackends(nativeLibDir: String) = native.loadBackends(nativeLibDir)

    /**
     * Loads [path], plans a context size for it against [availableRamBytes] via
     * [ContextPlanner], and creates the engine with exactly that size. Any previously
     * loaded model is released first. [loadBackends] must have run: the native load refuses
     * otherwise.
     *
     * [maxContext] is this model's ceiling after an earlier kill while loading (null for
     * none). [onPlanned] runs with the plan once it passed the memory check, right before the
     * context is created: the provider arms its load guard there. [onLoadProgress] gets the
     * share of the weights loaded so far while the model file loads, on the calling thread.
     */
    suspend fun load(
        path: String,
        tools: List<ToolDeclaration>,
        systemPromptBytes: Int,
        availableRamBytes: Long,
        threads: Int = defaultThreads(),
        maxContext: Int? = null,
        onPlanned: (ContextPlan) -> Unit = {},
        onLoadProgress: (Float) -> Unit = {},
    ): ContextPlan = mutex.withLock {
        unloadLocked()

        val model = native.loadModel(path, onLoadProgress)
        val plan = try {
            val info = parseModelInfo(native.modelInfo(model))
            val planned = ContextPlanner.plan(info, availableRamBytes, tools, systemPromptBytes, maxContext)

            // Refuse before creating the context. An over-budget load is killed by the OS
            // partway through, which looks like a crash rather than a decision.
            //
            // MemoryGuard's 0.7 budget already reserves the other 30% for the KV cache and
            // compute buffers, so it must see the model file alone (info.weightsBytes), not
            // planned.estimatedBytes - that total already includes KV cache and compute
            // buffer headroom of its own, and adding MemoryGuard's on top double-counts it.
            //
            // A weightsBytes of 0 is not a small model, it is unreadable metadata:
            // MemoryGuard.decide(0, ...) always returns Ok, so it must be refused here
            // rather than passed through, or an unmeasurable model would sail past the
            // guard it was supposed to be judged by.
            if (info.weightsBytes <= 0) {
                throw ModelTooLargeException(
                    "This model's file size could not be read, so it cannot be safely loaded."
                )
            }
            when (val decision = MemoryGuard.decide(info.weightsBytes, availableRamBytes)) {
                is MemoryGuard.Decision.TooLarge -> throw ModelTooLargeException(
                    "This model needs about ${decision.requiredFreeBytes / 1_000_000}MB free " +
                        "but only ${decision.availMemBytes / 1_000_000}MB is available. " +
                        "Close other apps or pick a smaller model."
                )
                MemoryGuard.Decision.Ok -> Unit
            }

            planned
        } catch (t: Throwable) {
            native.freeModel(model)
            throw t
        }

        val ctx = try {
            onPlanned(plan)
            native.createContext(
                model, plan.nCtx, plan.nBatch, plan.nUBatch,
                plan.cacheTypeK.id, plan.cacheTypeV.id, threads,
            )
        } catch (t: Throwable) {
            native.freeModel(model)
            throw t
        }

        modelHandle = model
        contextHandle = ctx
        this.plan = plan
        loadedThreads = threads
        plan
    }

    /** Releases the loaded model and context, if any. Waits for an in-flight [generate]
     *  to finish first, since [mutex] is shared with it. */
    suspend fun unload() = mutex.withLock { unloadLocked() }

    private fun unloadLocked() {
        synchronized(cancelFreeLock) {
            if (contextHandle != 0L) {
                native.freeContext(contextHandle)
                contextHandle = 0
            }
        }
        if (modelHandle != 0L) {
            native.freeModel(modelHandle)
            modelHandle = 0
        }
        plan = null
        loadedThreads = null
        templateThinks = null
        chatResident = false
    }

    /** The loaded context's size in tokens, as it was created; null while nothing is loaded. */
    fun loadedContextTokens(): Int? = plan?.nCtx

    /**
     * The context [ContextPlanner] would plan for the GGUF at [path] if it were loaded now: from
     * the file's metadata, [availableRamBytes] free and [maxContext] (the model's ceiling after
     * an earlier kill while loading, null for none). Reads the metadata only, never loads the
     * model, and takes no lock, so it is safe while another model generates. Null when the file
     * cannot be read. Blocking.
     */
    fun plannedContextTokens(path: String, availableRamBytes: Long, maxContext: Int? = null): Int? {
        val info = native.readModelInfo(path)?.let { parseModelInfo(it) } ?: return null
        return ContextPlanner.plan(info, availableRamBytes, emptyList(), 0, maxContext).nCtx
    }

    /**
     * Bytes of prompt the currently planned context can accept, excluding the response
     * reserve, the system prompt and the tools this request already committed to
     * ([ContextPlan.reservedInputBytes]). Backs [ChatRequestMapper.trimToBudget] so a long
     * conversation is trimmed to what this model's context can actually hold rather than
     * overflowing at generate time. Throws if no model is loaded, rather than returning 0 -
     * a silent 0 budget would trim a conversation down to nothing.
     *
     * Coerced to never go negative: a system prompt and tool set large enough to exceed the
     * whole input budget on their own must still leave [ChatRequestMapper.trimToBudget]
     * something well-defined to compare against, rather than a budget that reads as "plenty
     * of room" because it wrapped negative into a huge Int.
     */
    fun inputBudgetBytes(): Int {
        val current = plan ?: error("no model is loaded")
        return (ContextPlanner.inputByteBudget(current.nCtx) - current.reservedInputBytes)
            .coerceAtLeast(0)
    }

    /** Tokens the whole rendered prompt may take in the planned context
     *  ([ContextPlanner.inputTokenBudget]). Throws if no model is loaded. */
    fun inputBudgetTokens(): Int {
        val current = plan ?: error("no model is loaded")
        return ContextPlanner.inputTokenBudget(current.nCtx)
    }

    /** Names of the tools the current plan left out to fit the context
     *  ([ContextPlan.droppedToolNames]); empty when nothing is loaded. */
    fun droppedToolNames(): List<String> = plan?.droppedToolNames.orEmpty()

    /**
     * Re-fits [tools] and [systemPromptBytes] against the model already loaded, without
     * picking a new context size or touching the native context - see [ContextPlanner]'s
     * class doc for why [ContextPlan.nCtx] must never drift from what the engine was
     * created with. [LlamaCppProvider.ensureLoaded] calls this on every request, including
     * one for a model that is already loaded, since the tools enabled and the system prompt
     * in use are per-request and can change between turns even when the model does not.
     */
    suspend fun replan(tools: List<ToolDeclaration>, systemPromptBytes: Int) = mutex.withLock {
        check(modelHandle != 0L) { "no model is loaded" }
        val current = plan ?: error("no model is loaded")
        val request = ContextPlanner.replanForRequest(current.nCtx, tools, systemPromptBytes)
        plan = current.copy(
            droppedToolNames = request.droppedToolNames,
            reservedInputBytes = request.reservedInputBytes,
        )
    }

    /**
     * Renders [requestJson] through the model's chat template. Takes [mutex], the same
     * guard [generate] uses: [LlamaCppJni.nativeCancelGeneration]'s doc says it is the only
     * native call allowed to overlap [LlamaCppJni.nativeGenerate], so calling this while a
     * generation or an unload is in flight would race the model handle the same way an
     * unmutexed [generate] would.
     *
     * The first result after a load also tells [templateThinks]: the template is the model's
     * own, so that answer holds until the next load.
     */
    fun applyTemplate(requestJson: String): String {
        if (!mutex.tryLock()) {
            throw IllegalStateException("this model is busy with another operation (load, unload, or generate)")
        }
        try {
            val model = modelHandle
            check(model != 0L) { "no model is loaded" }
            val applied = native.applyTemplate(model, requestJson)
            if (templateThinks == null) {
                templateThinks = supportsThinkingOf(applied)
            }
            return applied
        } finally {
            mutex.unlock()
        }
    }

    /**
     * Runs one generation, blocking the calling thread until it completes, and returns how it
     * ended. Returning false from [onPiece] stops it; so does [cancelGeneration] called from
     * another thread. [onProgress] runs after each slice of the prompt is read, and [onStats]
     * once at the end with what this generation cost (also kept as [lastStats]); a generation
     * a Stop kept from starting reports none. [chat] marks a chat's generation, whose prompt
     * stays warm for its next turn (see [holdsChat]); a helper's generation passes false.
     * Throws [IllegalStateException] if no model is loaded, or if another generation is
     * already running.
     */
    fun generate(
        appliedTemplateJson: String,
        maxTokens: Int,
        generation: Long = newGeneration(),
        chat: Boolean = false,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        onStats: (GenerationStats) -> Unit = {},
        onPiece: (String) -> Boolean,
    ): GenerationStop {
        if (!mutex.tryLock()) {
            throw IllegalStateException("this model is busy with another operation (load, unload, or generate)")
        }
        try {
            val model = modelHandle
            val ctx = contextHandle
            check(model != 0L && ctx != 0L) { "no model is loaded" }
            // A Stop could land before this thread reached native code, and the native side used
            // to clear its flag as each generation began, so that Stop was lost: the generation
            // ran to the end holding the lock and the next message was refused as busy. Order
            // matters against cancelGeneration: clear the flag, publish the running number, then
            // read the stop record. A Stop after the check sees this number running and sets the
            // native flag, which nothing clears any more.
            native.resetCancel(ctx)
            runningGeneration = generation
            try {
                if (generation <= cancelledUpTo.get()) return GenerationStop.STOPPED
                // From here this generation's prompt replaces whatever the cache held.
                chatResident = chat
                if (chat) chatUsedAtMs = clockMs()
                val reportStats = onStats
                return native.generate(
                    ctx, model, appliedTemplateJson, maxTokens,
                    onProgress = onProgress,
                    onStats = { stats ->
                        lastStats = stats
                        reportStats(stats)
                    },
                    onPiece = onPiece,
                )
            } finally {
                runningGeneration = 0L
            }
        } finally {
            mutex.unlock()
        }
    }

    /**
     * Asks the running generation to stop, if any. Safe to call with nothing loaded or
     * nothing running - see the class doc for why this does not take [mutex].
     */
    /** A number for the next [generate]; take it before starting, so a Stop can name it. */
    fun newGeneration(): Long = generations.incrementAndGet()

    fun cancelGeneration(generation: Long? = null) {
        // Recorded first, so a generation that has not reached native code yet sees it and
        // never starts; [generation] null stops whatever is running (the old behaviour).
        if (generation != null) cancelledUpTo.accumulateAndGet(generation, ::maxOf)
        synchronized(cancelFreeLock) {
            val ctx = contextHandle
            if (ctx != 0L && (generation == null || runningGeneration == generation)) {
                native.cancelGeneration(ctx)
            }
        }
    }

    /** Parses generated text against the applied-template blob that produced it. Stateless
     *  with respect to the loaded model, so it carries no loaded-model check. */
    fun parse(text: String, isPartial: Boolean, appliedTemplateJson: String): String =
        native.parseChat(text, isPartial, appliedTemplateJson)

    /** The applied blob's "supports_thinking", or null when it carries none. */
    private fun supportsThinkingOf(applied: String): Boolean? {
        val o = JSONObject(applied)
        return if (o.has("supports_thinking")) o.getBoolean("supports_thinking") else null
    }

    private fun parseModelInfo(json: String): GgufModelInfo {
        val o = JSONObject(json)
        return GgufModelInfo(
            nLayers = o.getInt("n_layers"),
            nEmbd = o.getInt("n_embd"),
            nHeadKv = o.getInt("n_head_kv"),
            nEmbdHeadK = o.getInt("n_embd_head_k"),
            nEmbdHeadV = o.getInt("n_embd_head_v"),
            nVocab = o.getInt("n_vocab"),
            nCtxTrain = o.getInt("n_ctx_train"),
            slidingWindow = o.optInt("sliding_window", 0).takeIf { it > 0 },
            weightsBytes = o.getLong("weights_bytes"),
        )
    }

    companion object {
        /** The processor llama.cpp runs on here (no GPU offload), the one its speed samples
         *  (LocalRuntimePreferences.speedSample) are kept for. */
        const val ACCELERATOR = "CPU"

        /** The threads a load computes with unless told otherwise: every core but two, from two
         *  to eight. */
        fun defaultThreads(): Int =
            (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 8)
    }
}
