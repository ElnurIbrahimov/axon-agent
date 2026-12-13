package me.rerere.llamacpp

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.locallm.MemoryGuard
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Parses the replies to one applied template ([LlamaCppRuntime.replyParser]): resolved once for
 *  a generation, then used for each of its parses. */
fun interface ReplyParser {
    /** Mirrors [LlamaCppJni.parseChat] for the template this parser was resolved for. */
    fun parse(text: String, isPartial: Boolean): String
}

/**
 * The owner's switches a load is made with (Settings → Local → llama.cpp). A model already loaded
 * keeps the ones it was loaded with until it loads again ([LlamaCppRuntime.loadedSettings]).
 */
data class LlamaCppLoadSettings(
    /** The threads stay on the fast cores ([FastCores]). Off: no core is singled out and the
     *  system places them, as it does on a phone whose core speeds cannot be read. */
    val pinToFastCores: Boolean = true,
    /** A cache that cannot be cut back at any position is checkpointed ([PromptCheckpoints]), and a
     *  sliding window's cache holds only its window. Off: neither, as before checkpoints. */
    val checkpoints: Boolean = true,
)

/** The model a runtime has loaded: its file, the switches it was loaded with, and what its plan
 *  holds in memory ([ContextPlan.residentBytes]), which unloading it gives back. */
data class LoadedModel(val path: String, val settings: LlamaCppLoadSettings, val residentBytes: Long)

/**
 * What [loaded] holds in memory, which a load gives back before it reads the free memory
 * ([LlamaCppRuntime.load]); 0 with nothing loaded. Whatever sizes a load ahead of it (the planned
 * context, a model's card, the install check) counts it as free, as the load itself will.
 *
 * An over-estimate where weights stay memory-mapped: the dry run's figure counts every weight, and
 * those the CPU backend does not repack stay file pages that Android already counts as available.
 * The repacked ones (Q4_0 on a phone's CPU, most of a catalog model) and the cache are the app's
 * own memory. The dry run does not tell the two apart, so a plan ahead of a switch can come out a
 * size larger than the load then makes, which reads the free memory itself after the unload.
 */
fun reclaimableBytes(loaded: LoadedModel?): Long = loaded?.residentBytes?.coerceAtLeast(0L) ?: 0L

/**
 * Seam over [LlamaCppJni] so the runtime's state machine is testable on the JVM without
 * loading native code. Mirrors [LlamaCppJni]'s String-in/String-out convenience wrappers
 * rather than the raw byte-array externs.
 */
interface LlamaCppNative {
    /** Mirrors [LlamaCppJni.loadBackends]: registers ggml's backends from the app's native
     *  library directory, once per process. Must run before [loadModel] and [measureMemory]. */
    fun loadBackends(nativeLibDir: String) {}

    /** Mirrors [LlamaCppJni.loadModel]: [onProgress] gets the share of the weights loaded so
     *  far, on the calling thread. */
    fun loadModel(path: String, onProgress: (Float) -> Unit): Long
    fun freeModel(handle: Long)

    /** Mirrors [LlamaCppJni.measureMemory]: a dry run of loading the GGUF at [path] with a context
     *  of [nCtx] tokens and [checkpoints] as [createContext] takes it, allocating nothing. Null
     *  when the file does not load or such a context cannot be made. */
    fun measureMemory(
        path: String,
        nCtx: Int,
        nBatch: Int,
        nUBatch: Int,
        cacheTypeK: String,
        cacheTypeV: String,
        checkpoints: Boolean,
    ): MemoryMeasure?

    /** Mirrors [LlamaCppJni.nativeCreateContext]. */
    fun createContext(
        modelHandle: Long,
        nCtx: Int,
        nBatch: Int,
        nUBatch: Int,
        cacheTypeK: String,
        cacheTypeV: String,
        nThreads: Int,
        checkpoints: Boolean,
    ): Long

    fun freeContext(handle: Long)

    /** Mirrors [LlamaCppJni.nativeStateSettings]. Null when unknown: no start is then saved or
     *  loaded for that context ([PromptStarts]). */
    fun stateSettings(ctxHandle: Long): String? = null

    /** Mirrors [LlamaCppJni.nativeCreateThreadpool]: a paused pool of [nThreads] on [cores], or 0
     *  when the CPU backend offers none. */
    fun createThreadpool(nThreads: Int, cores: IntArray): Long = 0L

    /** Mirrors [LlamaCppJni.nativeAttachThreadpool]. */
    fun attachThreadpool(ctxHandle: Long, pool: Long) {}

    /** Mirrors [LlamaCppJni.nativePauseThreadpool]. */
    fun pauseThreadpool(pool: Long) {}

    /** Mirrors [LlamaCppJni.nativeFreeThreadpool]. */
    fun freeThreadpool(pool: Long) {}

    /** Mirrors [LlamaCppJni.nativeCancelGeneration]: safe from any thread, harmless when
     *  nothing is running. */
    fun cancelGeneration(handle: Long)

    /** Mirrors [LlamaCppJni.nativeResetCancel]: clears a stale cancel before a generation starts. */
    fun resetCancel(handle: Long) {}

    fun applyTemplate(modelHandle: Long, requestJson: String): String

    /** Mirrors [LlamaCppJni.templateSupportsThinking]: reads the file's metadata, never its
     *  weights. Null when unknown. */
    fun templateSupportsThinking(modelPath: String): Boolean? = null

    /** Mirrors [LlamaCppJni.nativeBuildCommit]: the llama.cpp commit this library was built
     *  from. Null when unknown. */
    fun buildCommit(): String? = null

    /** Mirrors [LlamaCppJni.systemInfo]: the features the registered backends were built with,
     *  "CPU : NEON = 1 | DOTPROD = 1 | ...". Needs [loadBackends] first. Null when unknown. */
    fun systemInfo(): String? = null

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

    /**
     * [generate] that also loads or saves the prompt's shared start as [start] asks, once
     * [startAllowed] says so right before, and tells [onStart] what it did, as [LlamaCppJni.generate]
     * with a start does. Only called with a start; a seam that does not override it leaves the start
     * alone.
     */
    fun generateWithStart(
        ctxHandle: Long,
        modelHandle: Long,
        appliedTemplateJson: String,
        maxTokens: Int,
        start: PromptStartRequest,
        onProgress: (done: Int, total: Int) -> Unit,
        onStats: (GenerationStats) -> Unit,
        startAllowed: () -> Boolean,
        onStart: (PromptStartOutcome, Long) -> Unit,
        onPiece: (String) -> Boolean,
    ): GenerationStop = generate(ctxHandle, modelHandle, appliedTemplateJson, maxTokens, onProgress, onStats, onPiece)

    /**
     * Mirrors [LlamaCppJni.parseReply]: parses generated text with [parser], which is what
     * [parserOf] read out of the applied-template blob for this generation.
     */
    fun parseChat(text: String, isPartial: Boolean, parser: String): String

    /**
     * What [parseChat] needs of [appliedTemplateJson] to parse the replies to it, read once per
     * generation rather than on every parse: the blob itself unless overridden.
     * [RealLlamaCppNative] reads the id of the parser native code keeps, the blob carrying the
     * whole prompt.
     */
    fun parserOf(appliedTemplateJson: String): String = appliedTemplateJson
}

/** Delegates straight to [LlamaCppJni]'s String-in/String-out wrappers. */
object RealLlamaCppNative : LlamaCppNative {
    override fun loadBackends(nativeLibDir: String) {
        LlamaCppJni.loadBackends(nativeLibDir)
    }

    override fun loadModel(path: String, onProgress: (Float) -> Unit) = LlamaCppJni.loadModel(path, onProgress)
    override fun freeModel(handle: Long) = LlamaCppJni.nativeFreeModel(handle)
    override fun measureMemory(
        path: String,
        nCtx: Int,
        nBatch: Int,
        nUBatch: Int,
        cacheTypeK: String,
        cacheTypeV: String,
        checkpoints: Boolean,
    ) = LlamaCppJni.measureMemory(path, nCtx, nBatch, nUBatch, cacheTypeK, cacheTypeV, checkpoints)

    override fun createContext(
        modelHandle: Long,
        nCtx: Int,
        nBatch: Int,
        nUBatch: Int,
        cacheTypeK: String,
        cacheTypeV: String,
        nThreads: Int,
        checkpoints: Boolean,
    ) = LlamaCppJni.nativeCreateContext(
        modelHandle, nCtx, nBatch, nUBatch, cacheTypeK, cacheTypeV, nThreads, checkpoints,
    )

    override fun freeContext(handle: Long) = LlamaCppJni.nativeFreeContext(handle)
    override fun stateSettings(ctxHandle: Long): String? = LlamaCppJni.nativeStateSettings(ctxHandle)
    override fun createThreadpool(nThreads: Int, cores: IntArray) = LlamaCppJni.nativeCreateThreadpool(nThreads, cores)
    override fun attachThreadpool(ctxHandle: Long, pool: Long) = LlamaCppJni.nativeAttachThreadpool(ctxHandle, pool)
    override fun pauseThreadpool(pool: Long) = LlamaCppJni.nativePauseThreadpool(pool)
    override fun freeThreadpool(pool: Long) = LlamaCppJni.nativeFreeThreadpool(pool)
    override fun cancelGeneration(handle: Long) = LlamaCppJni.nativeCancelGeneration(handle)
    override fun resetCancel(handle: Long) = LlamaCppJni.nativeResetCancel(handle)
    override fun applyTemplate(modelHandle: Long, requestJson: String) =
        LlamaCppJni.applyTemplate(modelHandle, requestJson)

    override fun templateSupportsThinking(modelPath: String) =
        LlamaCppJni.templateSupportsThinking(modelPath)

    override fun buildCommit(): String? = LlamaCppJni.nativeBuildCommit()

    override fun systemInfo(): String? = LlamaCppJni.systemInfo()

    override fun generate(
        ctxHandle: Long,
        modelHandle: Long,
        appliedTemplateJson: String,
        maxTokens: Int,
        onProgress: (done: Int, total: Int) -> Unit,
        onStats: (GenerationStats) -> Unit,
        onPiece: (String) -> Boolean,
    ) = LlamaCppJni.generate(ctxHandle, modelHandle, appliedTemplateJson, maxTokens, onProgress, onStats, onPiece = onPiece)

    override fun generateWithStart(
        ctxHandle: Long,
        modelHandle: Long,
        appliedTemplateJson: String,
        maxTokens: Int,
        start: PromptStartRequest,
        onProgress: (done: Int, total: Int) -> Unit,
        onStats: (GenerationStats) -> Unit,
        startAllowed: () -> Boolean,
        onStart: (PromptStartOutcome, Long) -> Unit,
        onPiece: (String) -> Boolean,
    ) = LlamaCppJni.generate(
        ctxHandle, modelHandle, appliedTemplateJson, maxTokens, onProgress, onStats,
        start = start, startAllowed = startAllowed, onStart = onStart, onPiece = onPiece,
    )

    override fun parseChat(text: String, isPartial: Boolean, parser: String) =
        LlamaCppJni.parseReply(text, isPartial, parser)

    override fun parserOf(appliedTemplateJson: String): String = LlamaCppJni.parserIdOf(appliedTemplateJson)
}

/** Thrown when the planned configuration cannot fit in the memory the device has free. */
class ModelTooLargeException(message: String) : RuntimeException(message)

/** How long a chat's unused prompt keeps helpers off the runtime, and how long an unused model
 *  stays loaded ([IdleUnload]): as long as LiteRT keeps an idle engine loaded. */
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
 *
 * Every generation computes on one thread this runtime keeps for it, with a ggml threadpool
 * pinned to [fastCores] ([LlamaCppJni.nativeCreateThreadpool]). ggml pins the thread that
 * computes as well, so a caller's thread, often one of a shared pool, would leave pinned to one
 * core. ggml never unpins it, so a load with the threads left to Android replaces a thread a
 * pinned pool ran on.
 *
 * A chat's generation may start from a saved prompt start, or save one ([PromptStarts]): what the
 * model made of the part of the prompt every chat of an assistant shares.
 */
class LlamaCppRuntime(
    private val native: LlamaCppNative = RealLlamaCppNative,
    /** Monotonic milliseconds, for how long a chat's prompt has sat unused. */
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /** The cores the threadpool runs on ([FastCores]); empty leaves the placement to the system. */
    private val fastCores: List<Int> = FastCores.onThisDevice,
    /** Where saved prompt starts are kept; null keeps none. */
    private val promptStarts: PromptStarts? = null,
) {

    @Volatile
    private var modelHandle: Long = 0

    @Volatile
    private var contextHandle: Long = 0

    /** The loaded context's threadpool, 0 for none. Written under [mutex]. */
    @Volatile
    private var threadpool: Long = 0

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

    /**
     * The thread every generation computes on (see the class doc). Its thread is made at the first
     * generation, by the caller's thread, whose placement a new thread inherits: never this one's.
     */
    @Volatile
    private var generationThread: ExecutorService = newGenerationThread()

    /** True once a pool pinned to the fast cores ran on [generationThread]: ggml pinned it then. */
    @Volatile
    private var generationThreadPinned = false

    private fun newGenerationThread(): ExecutorService =
        Executors.newSingleThreadExecutor { task -> Thread(task, "llama-generate").apply { isDaemon = true } }

    private val _loadedModel = MutableStateFlow<LoadedModel?>(null)

    /** The model loaded now, and how; null while nothing is loaded. Changes at every load and unload. */
    val loadedModel: StateFlow<LoadedModel?> = _loadedModel.asStateFlow()

    /** Dry runs of loads, by file identity: a file replaced in place is measured again. */
    private val measured = ConcurrentHashMap<MeasureKey, MemoryMeasure>()

    private data class MeasureKey(
        val path: String,
        val bytes: Long,
        val modifiedMs: Long,
        val nCtx: Int,
        val cache: KvCacheType,
        val checkpoints: Boolean,
    )

    /** Whether the loaded model's chat template can think, as the first template applied after
     *  the load reported it; null until then, and after [unload]. */
    @Volatile
    var templateThinks: Boolean? = null
        private set

    /** The loaded model's GGUF `general.architecture` ("spark2_5", "nanbeige", "lfm3"...), which
     *  its sampling defaults are keyed by ([SamplerDefaults]); null while nothing is loaded. */
    @Volatile
    var architecture: String? = null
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

    /** The switches the loaded model was loaded with; null while nothing is loaded. */
    @Volatile
    var loadedSettings: LlamaCppLoadSettings? = null
        private set

    /** The file the loaded model was loaded from; null while nothing is loaded. */
    @Volatile
    var loadedModelPath: String? = null
        private set

    /** What the loaded context's saved starts are keyed by besides the start ([PromptStarts.Owner]);
     *  null while nothing is loaded, without [promptStarts], or when the context did not say its
     *  settings. */
    @Volatile
    private var startOwner: PromptStarts.Owner? = null

    /**
     * The owner's switch for saved prompt starts as it is now, which a generation already under way
     * asks again right before it loads or saves one: the switch a request read at its start may have
     * been turned off since. Set by [LlamaCppProvider.setSavedStarts].
     */
    @Volatile
    internal var savedStartsAllowed: Boolean = true

    /** Deletes every saved prompt start. Call it where no generation runs (under the provider's load
     *  lock), so none is being written meanwhile. */
    internal fun clearSavedStarts() {
        promptStarts?.clear()
    }

    /** Deletes the saved prompt starts of the model at [modelPath], which was deleted. Call it where
     *  no generation runs (under the provider's load lock). */
    internal fun forgetSavedStarts(modelPath: String) {
        promptStarts?.forget(modelPath)
    }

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
     * no longer counts: the provider unloads the model about then ([IdleUnload]), but a chat
     * must not keep every helper off the runtime until that has happened. Cheap and thread-safe:
     * it reads three fields and takes no lock.
     */
    fun holdsChat(): Boolean =
        chatInFlight() || (chatResident && clockMs() - chatUsedAtMs < CHAT_HOLD_IDLE_MS)

    /** True while a chat request runs on this runtime ([chatStarted] to [chatEnded], its model
     *  load included): the part of [holdsChat] that is a chat generating or about to. */
    fun chatInFlight(): Boolean = chatsInFlight.get() > 0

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

    /** What the CPU backend ggml picked for this processor was built with ([LlamaCppNative.systemInfo]);
     *  [loadBackends] must have run. Needs no model and takes no lock. */
    fun systemInfo(): String? = native.systemInfo()

    /**
     * Registers ggml's compute backends from [nativeLibDir], the app's
     * `applicationInfo.nativeLibraryDir` (see [LlamaCppJni.nativeLoadBackends]). Must have
     * succeeded before [load] and [plannedContextTokens]. Process-wide and idempotent, so a caller
     * may simply call it before every load; it does not touch the model or context, so it takes
     * no lock here.
     */
    fun loadBackends(nativeLibDir: String) = native.loadBackends(nativeLibDir)

    /**
     * Loads [path] with a context [ContextPlanner] sizes from dry runs of the load against the
     * free memory [availableRamBytes] reads, and creates the engine with exactly that size. Any
     * previously loaded model is released first, and only then is free memory read: a switch
     * from one model to another counts the memory the first one gave back. The plan is made, and
     * judged by MemoryGuard, before a weight is read, so a model that cannot fit is refused
     * before it takes any memory. [loadBackends] must have run: the native load refuses otherwise.
     *
     * [maxContext] is this model's ceiling after an earlier kill while loading (null for
     * none). [replyTokens] is the request's reply cap, which the input budget leaves room for
     * (null: [ContextPlanner.DEFAULT_REPLY_TOKENS]). [settings] are the owner's switches: the
     * threads on the fast cores or placed by the system, and checkpoints, which the plan, the dry
     * runs and the context all follow. [onPlanned] runs with the plan once it passed the memory
     * check, right before the context is created: the provider arms its load guard there.
     * [onLoadProgress] gets the share of the weights loaded so far while the model file loads, on
     * the calling thread.
     */
    suspend fun load(
        path: String,
        tools: List<ToolDeclaration>,
        systemPromptBytes: Int,
        availableRamBytes: () -> Long,
        threads: Int = defaultThreads(),
        maxContext: Int? = null,
        replyTokens: Int? = null,
        settings: LlamaCppLoadSettings = LlamaCppLoadSettings(),
        onPlanned: (ContextPlan) -> Unit = {},
        onLoadProgress: (Float) -> Unit = {},
    ): ContextPlan = mutex.withLock {
        unloadLocked()
        val freeBytes = availableRamBytes()

        // The same words a native load of an unreadable file fails with.
        val plan = ContextPlanner.plan(
            measureOf(path, settings.checkpoints), freeBytes, tools, systemPromptBytes, maxContext, replyTokens,
            checkpoints = settings.checkpoints,
        ) ?: throw IllegalStateException("failed to load model: $path")

        // Refuse before loading anything. An over-budget load is killed by the OS partway through,
        // which looks like a crash rather than a decision. The guard judges what the dry runs
        // measured for this plan, the weights with the cache and the compute buffers, by the same
        // budget the planner picked the size within: it refuses only when even the smallest size
        // does not fit.
        when (val decision = MemoryGuard.decideMeasured(plan.residentBytes, freeBytes)) {
            is MemoryGuard.Decision.TooLarge -> throw ModelTooLargeException(
                "This model needs about ${decision.requiredFreeBytes / 1_000_000}MB free " +
                    "but only ${decision.availMemBytes / 1_000_000}MB is available. " +
                    "Close other apps or pick a smaller model."
            )
            MemoryGuard.Decision.Ok -> Unit
        }

        // Announced before the weights load: that is the biggest allocation, and a memory kill there
        // must leave the load guard's marker for the next launch to judge.
        onPlanned(plan)
        val model = native.loadModel(path, onLoadProgress)
        val ctx = try {
            native.createContext(
                model, plan.nCtx, plan.nBatch, plan.nUBatch,
                plan.cacheTypeK.id, plan.cacheTypeV.id, threads, settings.checkpoints,
            )
        } catch (t: Throwable) {
            native.freeModel(model)
            throw t
        }
        if (!onFastCores(settings) && generationThreadPinned) {
            // ggml pinned the generation thread to a fast core and never unpins it: a fresh thread
            // leaves it to Android. Under the lock no generation runs, so the old one is idle.
            generationThread.shutdown()
            generationThread = newGenerationThread()
            generationThreadPinned = false
        }
        val pool = try {
            // Off the fast cores no core is named: no mask, so the pool is not strict either.
            attachedThreadpool(ctx, threads, if (settings.pinToFastCores) fastCores else emptyList())
        } catch (t: Throwable) {
            native.freeContext(ctx)
            native.freeModel(model)
            throw t
        }

        modelHandle = model
        contextHandle = ctx
        threadpool = pool
        this.plan = plan
        loadedThreads = threads
        loadedSettings = settings
        loadedModelPath = path
        startOwner = promptStarts?.let {
            native.stateSettings(ctx)?.let { state ->
                val file = File(path)
                PromptStarts.Owner(path, file.length(), file.lastModified(), buildCommit() ?: "unknown", state)
            }
        }
        _loadedModel.value = LoadedModel(path, settings, plan.residentBytes)
        architecture = measureOf(path, settings.checkpoints)(ContextPlanner.MEASURED_SIZES.first, KvCacheType.F16)?.architecture
        plan
    }

    /** A threadpool of [threads] on [cores], attached to [ctx]; 0 when the CPU backend offers
     *  none, and the context then computes with threads ggml starts for every graph. */
    private fun attachedThreadpool(ctx: Long, threads: Int, cores: List<Int>): Long {
        val pool = native.createThreadpool(threads, cores.toIntArray())
        if (pool == 0L) return 0L
        try {
            native.attachThreadpool(ctx, pool)
        } catch (t: Throwable) {
            native.freeThreadpool(pool)
            throw t
        }
        return pool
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
        // After the context, which computes with it until it is freed.
        if (threadpool != 0L) {
            native.freeThreadpool(threadpool)
            threadpool = 0
        }
        if (modelHandle != 0L) {
            native.freeModel(modelHandle)
            modelHandle = 0
        }
        plan = null
        loadedThreads = null
        loadedSettings = null
        loadedModelPath = null
        startOwner = null
        _loadedModel.value = null
        templateThinks = null
        architecture = null
        chatResident = false
    }

    /** The loaded context's size in tokens, as it was created; null while nothing is loaded. */
    fun loadedContextTokens(): Int? = plan?.nCtx

    /** The plan the loaded context was created from (its tools and reply budget as last re-fit);
     *  null while nothing is loaded. */
    fun loadedPlan(): ContextPlan? = plan

    /**
     * The context [ContextPlanner] would plan for the GGUF at [path] if it were loaded now: from
     * dry runs of its load, [availableRamBytes] free and [maxContext] (the model's ceiling after
     * an earlier kill while loading, null for none). A load gives the model loaded now back first
     * and only then reads the free memory, so that model's memory counts as free here too
     * ([reclaimableBytes]). Never loads the model and takes no lock, so it is safe while another
     * model generates. Null when the file cannot be loaded. Blocking: the first call for a file
     * runs its dry runs, later ones reuse them. [loadBackends] must have run.
     */
    fun plannedContextTokens(
        path: String,
        availableRamBytes: Long,
        maxContext: Int? = null,
        settings: LlamaCppLoadSettings = LlamaCppLoadSettings(),
    ): Int? = plannedLoad(path, availableRamBytes, maxContext, settings)?.nCtx

    /** The whole plan behind [plannedContextTokens]: its context and what it holds in memory
     *  ([ContextPlan.residentBytes]), for no tools and no system prompt. */
    fun plannedLoad(
        path: String,
        availableRamBytes: Long,
        maxContext: Int? = null,
        settings: LlamaCppLoadSettings = LlamaCppLoadSettings(),
    ): ContextPlan? =
        ContextPlanner.plan(
            measureOf(path, settings.checkpoints), availableRamBytes + reclaimableBytes(_loadedModel.value), emptyList(), 0, maxContext,
            checkpoints = settings.checkpoints,
        )

    /**
     * [LlamaCppNative.measureMemory] for [path], kept by file identity (path, size and modification
     * time) and [checkpoints], which sets the size of a window's cache: a dry run reads the whole
     * metadata and builds the compute graphs, so each size is measured once per version of the
     * file. A failed run is not kept.
     */
    private fun measureOf(path: String, checkpoints: Boolean): (Int, KvCacheType) -> MemoryMeasure? = { nCtx, cache ->
        val file = File(path)
        val key = MeasureKey(path, file.length(), file.lastModified(), nCtx, cache, checkpoints)
        measured[key]
            ?: native.measureMemory(path, nCtx, ContextPlanner.N_BATCH, ContextPlanner.N_UBATCH, cache.id, cache.id, checkpoints)
                ?.also { measured[key] = it }
    }

    /**
     * Bytes of prompt the currently planned context can accept, excluding the reply's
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
        return (ContextPlanner.inputByteBudget(current.nCtx, current.replyTokens) - current.reservedInputBytes)
            .coerceAtLeast(0)
    }

    /** Tokens the whole rendered prompt may take in the planned context next to the planned
     *  reply ([ContextPlanner.inputTokenBudget]). Throws if no model is loaded. */
    fun inputBudgetTokens(): Int {
        val current = plan ?: error("no model is loaded")
        return ContextPlanner.inputTokenBudget(current.nCtx, current.replyTokens)
    }

    /** Names of the tools the current plan left out to fit the context
     *  ([ContextPlan.droppedToolNames]); empty when nothing is loaded. */
    fun droppedToolNames(): List<String> = plan?.droppedToolNames.orEmpty()

    /**
     * Re-fits [tools], [systemPromptBytes] and the request's reply cap ([replyTokens], null for
     * [ContextPlanner.DEFAULT_REPLY_TOKENS]) against the model already loaded, without picking a
     * new context size or touching the native context - see [ContextPlanner]'s class doc for why
     * [ContextPlan.nCtx] must never drift from what the engine was created with.
     * [LlamaCppProvider.ensureLoaded] calls this on every request, including one for a model that
     * is already loaded, since the tools enabled, the system prompt in use and the reply cap are
     * per-request and can change between turns even when the model does not.
     */
    suspend fun replan(tools: List<ToolDeclaration>, systemPromptBytes: Int, replyTokens: Int? = null) = mutex.withLock {
        check(modelHandle != 0L) { "no model is loaded" }
        val current = plan ?: error("no model is loaded")
        val request = ContextPlanner.replanForRequest(current.nCtx, tools, systemPromptBytes, replyTokens)
        plan = current.copy(
            droppedToolNames = request.droppedToolNames,
            reservedInputBytes = request.reservedInputBytes,
            replyTokens = request.replyTokens,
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
     * ended. The work runs on this runtime's own generation thread (see the class doc), and so
     * do the callbacks. Returning false from [onPiece] stops it; so does [cancelGeneration] called
     * from another thread. [onProgress] runs after each slice of the prompt is read, and [onStats]
     * once at the end with what this generation cost (also kept as [lastStats]); a generation a
     * Stop kept from starting reports none. [onEnd] runs once the generation has ended without a
     * failure (a Stop that kept it from starting included), while the model is still held: an
     * unload, or a load of another model, waits for it, so a reply's final parse belongs there
     * ([replyParser]). [chat] marks a chat's generation, whose prompt stays warm for its next turn
     * (see [holdsChat]); a helper's generation passes false. A chat's generation starts from the
     * saved start of its prompt, or saves it, while [savedStarts] is on ([startRequestFor]); off,
     * the saved starts are deleted. Throws [IllegalStateException] if no model is loaded, or if
     * another generation is already running.
     */
    fun generate(
        appliedTemplateJson: String,
        maxTokens: Int,
        generation: Long = newGeneration(),
        chat: Boolean = false,
        savedStarts: Boolean = false,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        onStats: (GenerationStats) -> Unit = {},
        onEnd: (GenerationStop) -> Unit = {},
        onPiece: (String) -> Boolean,
    ): GenerationStop {
        if (!mutex.tryLock()) {
            throw IllegalStateException("this model is busy with another operation (load, unload, or generate)")
        }
        try {
            val model = modelHandle
            val ctx = contextHandle
            check(model != 0L && ctx != 0L) { "no model is loaded" }
            val pool = threadpool
            // A pool with a mask pins the thread it resumes on.
            if (pool != 0L && loadedSettings?.let(::onFastCores) == true) generationThreadPinned = true
            return onGenerationThread {
                // A Stop could land before this thread reached native code, and the native side
                // used to clear its flag as each generation began, so that Stop was lost: the
                // generation ran to the end holding the lock and the next message was refused as
                // busy. Order matters against cancelGeneration: clear the flag, publish the running
                // number, then read the stop record. A Stop after the check sees this number
                // running and sets the native flag, which nothing clears any more.
                native.resetCancel(ctx)
                runningGeneration = generation
                try {
                    val stop = if (generation <= cancelledUpTo.get()) {
                        GenerationStop.STOPPED
                    } else {
                        // From here this generation's prompt replaces whatever the cache held.
                        chatResident = chat
                        if (chat) chatUsedAtMs = clockMs()
                        val reportStats = onStats
                        val start = if (chat) startRequestFor(appliedTemplateJson, savedStarts) else null
                        val keepStats: (GenerationStats) -> Unit = { stats ->
                            lastStats = stats
                            reportStats(stats)
                        }
                        try {
                            if (start == null) {
                                native.generate(ctx, model, appliedTemplateJson, maxTokens, onProgress, keepStats, onPiece)
                            } else {
                                native.generateWithStart(
                                    ctx, model, appliedTemplateJson, maxTokens, start, onProgress, keepStats,
                                    startAllowed = { savedStartsAllowed },
                                    onStart = { outcome, _ -> promptStarts?.record(start, outcome) },
                                    onPiece = onPiece,
                                )
                            }
                        } finally {
                            // Its threads sleep until the next generation's first graph wakes them.
                            if (pool != 0L) native.pauseThreadpool(pool)
                        }
                    }
                    onEnd(stop)
                    stop
                } finally {
                    runningGeneration = 0L
                }
            }
        } finally {
            mutex.unlock()
        }
    }

    /**
     * What a chat's generation of [appliedTemplateJson] does with its prompt's shared start
     * ([PromptStarts.requestFor]): nothing without a folder for them, with [savedStarts] or the switch
     * as it is now ([savedStartsAllowed]) off (the folder is emptied then: on this thread, which no
     * save shares), when the context could not say its settings, or for a start under
     * [PromptStarts.MIN_TOKENS], which reads in a few seconds anyway.
     */
    private fun startRequestFor(appliedTemplateJson: String, savedStarts: Boolean): PromptStartRequest? {
        val starts = promptStarts ?: return null
        if (!savedStarts || !savedStartsAllowed) {
            if (!starts.isEmpty()) starts.clear()
            return null
        }
        val owner = startOwner ?: return null
        val start = PromptStarts.startOf(appliedTemplateJson)?.takeIf { it.tokens >= PromptStarts.MIN_TOKENS } ?: return null
        return starts.requestFor(PromptStarts.key(owner, start), owner.modelPath)
    }

    /**
     * Runs [block] on [generationThread] and waits for it. The wait outlasts an interrupt of the
     * calling thread (which is restored afterwards): [generate]'s lock must stay held while native
     * code still runs on the context.
     */
    private fun <T> onGenerationThread(block: () -> T): T {
        val result = generationThread.submit(Callable { block() })
        var interrupted = false
        try {
            while (true) {
                try {
                    return result.get()
                } catch (e: InterruptedException) {
                    interrupted = true
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /** A number for the next [generate]; take it before starting, so a Stop can name it. */
    fun newGeneration(): Long = generations.incrementAndGet()

    /**
     * Asks the running generation to stop, if any. Safe to call with nothing loaded or
     * nothing running - see the class doc for why this does not take [mutex].
     */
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

    /**
     * The parser for replies to [appliedTemplateJson], resolved once for a generation
     * ([LlamaCppNative.parserOf]). Parse with it inside [generate]'s hold, in its callbacks and its
     * onEnd: native code refuses a parse once the template's model is unloaded, and the hold is
     * what keeps that model loaded.
     */
    fun replyParser(appliedTemplateJson: String): ReplyParser {
        val parser = native.parserOf(appliedTemplateJson)
        return ReplyParser { text, isPartial -> native.parseChat(text, isPartial, parser) }
    }

    /** The applied blob's "supports_thinking", or null when it carries none. */
    private fun supportsThinkingOf(applied: String): Boolean? {
        val o = JSONObject(applied)
        return if (o.has("supports_thinking")) o.getBoolean("supports_thinking") else null
    }

    /** The processor a load with [settings] keeps its speeds under ([speedAccelerator]). */
    fun acceleratorFor(settings: LlamaCppLoadSettings): String = speedAccelerator(settings.pinToFastCores, fastCores)

    /** Whether a load with [settings] computes on the fast cores: pinned there, and they are known. */
    fun onFastCores(settings: LlamaCppLoadSettings): Boolean = settings.pinToFastCores && fastCores.isNotEmpty()

    companion object {
        /** The processor llama.cpp runs on here (no GPU offload), the one its speed samples
         *  (LocalRuntimePreferences.speedSample) are kept for. */
        const val ACCELERATOR = "CPU"

        /** [ACCELERATOR] with the threads left to the system on a phone whose fast cores are known. */
        const val ACCELERATOR_UNPINNED = "CPU-unpinned"

        /**
         * The processor a load's speeds are kept for: [ACCELERATOR] with its threads on the fast
         * cores, or when no fast core is known (the system places the threads either way);
         * [ACCELERATOR_UNPINNED] when the owner left the placement to the system on a phone whose
         * fast cores are known. The two place the threads differently, so they run at different
         * speeds, and an average over both would describe neither.
         */
        fun speedAccelerator(pinToFastCores: Boolean, fastCores: List<Int>): String =
            if (!pinToFastCores && fastCores.isNotEmpty()) ACCELERATOR_UNPINNED else ACCELERATOR

        /**
         * The instruction sets the CPU backend ggml picked for this processor reports, from
         * [systemInfo] ("CPU : NEON = 1 | DOTPROD = 1 | ..."): the CPU part's features that are on.
         * Empty when it names none.
         */
        fun cpuFeatures(systemInfo: String): List<String> =
            systemInfo.substringAfter("CPU :", missingDelimiterValue = "")
                .split('|')
                .map { it.trim() }
                .takeWhile { !it.contains(" : ") }
                .mapNotNull { feature ->
                    val name = feature.substringBefore('=').trim()
                    val value = feature.substringAfter('=', missingDelimiterValue = "").trim()
                    name.takeIf { it.isNotEmpty() && value.isNotEmpty() && value != "0" }
                }

        /** The threads a load computes with unless told otherwise: one for each fast core, or for
         *  each core when the fast ones are unknown, at most [FastCores.MAX_THREADS]. */
        fun defaultThreads(): Int =
            FastCores.threadsFor(FastCores.onThisDevice, Runtime.getRuntime().availableProcessors())
    }
}
