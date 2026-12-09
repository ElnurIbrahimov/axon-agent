package me.rerere.llamacpp

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.stream.StreamLiveness
import me.rerere.ai.provider.stream.launchByteHeartbeats
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.floor

private const val TAG = "LlamaCppProvider"

/**
 * Turns one [ChatDeltaTracker] channel's deltas into the safe suffix to forward downstream,
 * given that the shared chunk protocol (UIMessage's delta-append fold) can only ever append,
 * never retract, what it has already been sent.
 *
 * A non-reset delta is already a safe suffix and is forwarded unchanged. A reset delta
 * carries the channel's full corrected value instead of a suffix (see [ChatDelta]'s doc); what
 * has already been forwarded downstream cannot be un-sent, so re-sending the corrected value
 * in full would duplicate whatever of it was already shown rather than fix it. Mid-stream
 * ([isFinal] false), forwarding nothing and silently resyncing to the corrected value is the
 * right call: a later, non-reset delta will extend past the corrected value and its suffix
 * carries the correction downstream, so nothing is lost - keeping the stale watermark instead
 * would make every later delta fail its "is this an extension of what's shown" check forever,
 * since the true text no longer contains the stale prefix at all once it has diverged.
 *
 * On the terminal delta ([isFinal] true - the final `isPartial = false` parse, see
 * [ChatDeltaTracker.consume]) there is no later delta to rely on: generation has already
 * stopped, so swallowing a reset there would drop the model's real final text permanently
 * instead of merely delaying its correction. [advance] forwards the full corrected value in
 * that one case instead, accepting a possible duplicate suffix in exchange for never silently
 * losing content the model actually produced.
 */
private class ChannelWatermark {
    private var shown = ""

    fun advance(deltaValue: String, reset: Boolean, isFinal: Boolean): String {
        if (reset) {
            shown = deltaValue
            return if (isFinal) deltaValue else ""
        }
        shown += deltaValue
        return deltaValue
    }
}

/**
 * What one generation cost: native code's [stats], [fixedCostMs] of the turn that was neither
 * reading the prompt nor writing the reply (templating, counting, setting up the sampler), and
 * the [threads] it ran with.
 */
internal data class GenerationCost(
    val stats: GenerationStats,
    val fixedCostMs: Long,
    val threads: Int?,
)

/**
 * What a conversation's last fit leaves for its next turn (see [LlamaCppProvider.fitPrompt]):
 * the share of the history's byte budget that fit ([scale], under 1; the smallest one tried when
 * the newest turn went alone), for the conversation that starts with the message
 * [firstMessageId], and [cutMessageId], the first message of that request's history that the app
 * did not put in: where the prompt the cache holds now starts.
 */
internal data class HistoryFit(val scale: Double, val firstMessageId: String?, val cutMessageId: String?)

/**
 * The conversations' last fits by session id: only the ones under full scale, and only the
 * [capacity] used most recently. A conversation without one starts from the plain byte budget.
 */
internal class HistoryFits(private val capacity: Int = 32) {
    private val fits = object : LinkedHashMap<String, HistoryFit>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, HistoryFit>?): Boolean =
            size > capacity
    }

    @Synchronized
    operator fun get(sessionId: String?): HistoryFit? = sessionId?.let { fits[it] }

    @Synchronized
    fun put(sessionId: String?, fit: HistoryFit?) {
        if (sessionId == null) return
        if (fit == null || fit.scale >= 1.0) fits.remove(sessionId) else fits[sessionId] = fit
    }

    @Synchronized
    fun clear() = fits.clear()

    @Synchronized
    fun size(): Int = fits.size
}

/**
 * [body], run until it has once finished without throwing: a caller that comes while it runs
 * waits for it, and after a run that threw the next call runs it again. A flag set before the
 * check finished let a caller meanwhile go on without it, and a check that failed never ran again.
 */
internal class OneTimeCheck(private val body: suspend () -> Unit) {
    private val mutex = Mutex()

    @Volatile
    private var done = false

    suspend fun run() {
        if (done) return
        mutex.withLock {
            if (done) return
            body()
            done = true
        }
    }
}

/**
 * Streams generation from a locally loaded GGUF through [LlamaCppRuntime]. The prompt, the
 * grammar that constrains tool-call syntax, and the rules for parsing the reply all come from
 * the applied-template blob [LlamaCppRuntime.applyTemplate] returns; this provider treats that
 * blob as opaque, only ever handing it back to [LlamaCppRuntime.generate] and
 * [LlamaCppRuntime.replyParser], never parsing or rebuilding it.
 *
 * [streamText] resolves [TextGenerationParams.model]'s `modelId` - a bare file name, never a
 * path (see [LocalRuntimePreferences.installedModels]) - to the GGUF's absolute path, loads it
 * via [LlamaCppRuntime.load], and only then templates and generates. [loadedPath] tracks which
 * path is currently loaded so a repeat call for the same model is a no-op: reloading a
 * multi-GB model on every turn would make every message pay the load cost again.
 *
 * [LlamaCppRuntime.generate] blocks the calling thread for the whole generation, so it runs on
 * a child coroutine on [Dispatchers.IO] rather than inline in the flow body: cancelling a
 * coroutine only takes effect at a suspension point, and a blocking native call has none, so a
 * cancelled collector could not otherwise interrupt it. [awaitClose] runs concurrently with
 * that child and calls [LlamaCppRuntime.cancelGeneration] - the only way to interrupt a prefill,
 * per its doc - when the flow is cancelled before the generation finished on its own.
 *
 * A chat ([streamText]) can go minutes without a chunk while a model loads or a long prompt is
 * read, so it sends [StreamChunk.Heartbeat]s while the native side reports real progress (see
 * [withHeartbeats]), and the generation loop's stall watchdog sees a live stream.
 */
class LlamaCppProvider(
    private val context: Context,
    private val runtime: LlamaCppRuntime,
    private val prefs: LocalRuntimePreferences,
) : Provider<ProviderSetting.LlamaCppLocal> {

    /** Path [runtime] currently has loaded, or null before the first call. Read and set by
     *  [ensureLoaded] so a repeat [streamText] call for the same model skips the reload. */
    private val loadedPath = AtomicReference<String?>(null)

    /** Serializes each [generateText]/[streamText] call's load-then-generate sequence into one
     *  atomic step, held from [ensureModelReady]'s already-loaded check through the generation
     *  that consumes the loaded model. [runtime] holds at most one model at a time, so releasing
     *  the lock right after loading (as a mutex guarding only [ensureModelReady] would) leaves a
     *  window where a second concurrent call - e.g. a post-turn generateTitle and
     *  generateSuggestion firing right after each other, configurable to different model ids -
     *  swaps [runtime] to its own model before the first call's generation reads it, feeding a
     *  mismatched template/tokenizer/grammar into native code. Mirrors LiteRtRuntime.streamTurns,
     *  which holds its own mutex for the whole inference so concurrent callers queue up rather
     *  than racing the loaded model. */
    private val loadMutex = Mutex()

    /** Durable record of a load in progress, read by the app's launch sweep (see [LlamaCppLoadGuard]). */
    private val loadGuard by lazy { LlamaCppLoadGuard(context) }

    /** True from a load's planned context until the first prompt reading after it returns.
     *  Set under [loadMutex]; cleared there or from the generation thread's first piece. */
    @Volatile
    private var loadGuardArmed = false

    private fun disarmLoadGuard() {
        if (!loadGuardArmed) return
        loadGuardArmed = false
        loadGuard.disarm()
    }

    /** Each conversation's history budget as its last turn left it (see [fitPrompt]). Tokens
     *  depend on the model's tokenizer, so a model load forgets them all. */
    private val historyFits = HistoryFits()

    /** Makes sure, once per process, that the stored speeds were learnt on this llama.cpp build. */
    private val buildCheck = OneTimeCheck {
        runtime.buildCommit()?.let { prefs.resetSpeedsIfEngineChanged(LocalRuntime.LlamaCpp, it) }
    }

    /**
     * Forgets the speeds learnt on another llama.cpp build than this one, once per process: a new
     * build can read and write at other speeds. The launch reset cannot see it, since it tracks
     * the LiteRT runtime's version. A caller meanwhile waits for it; a failure is logged, does not
     * stop the turn, and the next call checks again.
     */
    private suspend fun forgetSpeedsOfOtherBuilds() {
        try {
            buildCheck.run()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "could not check which llama.cpp build the speeds were learnt on", e)
        }
    }

    override suspend fun listModels(providerSetting: ProviderSetting.LlamaCppLocal): List<Model> =
        providerSetting.models

    override suspend fun generateText(
        providerSetting: ProviderSetting.LlamaCppLocal,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        val chat = isChatTurn(params)
        if (chat) runtime.chatStarted()
        var cost: GenerationCost? = null
        val result = try {
            loadMutex.withLock {
                ensureModelReady(messages, params)
                try {
                    generateFromLoadedModel(
                        runtime,
                        messages,
                        params,
                        onFirstPiece = { disarmLoadGuard() },
                        chat = chat,
                        onCost = { cost = it },
                        lastFit = historyFits[params.sessionId],
                        onFit = { historyFits.put(params.sessionId, it) },
                    )
                } finally {
                    disarmLoadGuard()
                }
            }
        } finally {
            if (chat) runtime.chatEnded()
        }
        cost?.let { learnSpeed(params.model.modelId, it) }
        return result
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.LlamaCppLocal,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = withHeartbeats { onActivity ->
        // A chat from here on, its load included: a helper that arrives meanwhile must not take
        // the model or the warm prompt this chat is about to use (LlamaCppRuntime.holdsChat).
        runtime.chatStarted()
        var cost: GenerationCost? = null
        try {
            // loadMutex is held across the whole load-then-generate sequence, not just the load -
            // see the mutex's doc comment for why the generation itself must stay inside the lock.
            loadMutex.withLock {
                ensureModelReady(messages, params, onLoadProgress = { onActivity() })
                try {
                    streamFromLoadedModel(
                        runtime,
                        messages,
                        params,
                        onFirstPiece = { disarmLoadGuard() },
                        onActivity = onActivity,
                        chat = true,
                        onCost = { cost = it },
                        lastFit = historyFits[params.sessionId],
                        onFit = { historyFits.put(params.sessionId, it) },
                    ).collect { send(it) }
                } finally {
                    // However the first generation after a load ended (done, error, Stop), the
                    // process survived reading its prompt.
                    disarmLoadGuard()
                }
            }
        } finally {
            runtime.chatEnded()
        }
        cost?.let { learnSpeed(params.model.modelId, it) }
    }

    /**
     * The context a request to [model] gets: the loaded context when [model] is the model loaded
     * now, otherwise the one a load would plan from the file's metadata, the free memory and the
     * model's context ceiling. Reads the file without loading it, on [Dispatchers.IO].
     */
    override suspend fun contextTokens(providerSetting: ProviderSetting.LlamaCppLocal, model: Model): Int? {
        val path = prefs.installedModels(LocalRuntime.LlamaCpp)[model.modelId] ?: return null
        val maxContext = prefs.contextCap(LocalRuntime.LlamaCpp, model.modelId)?.maxContext
        return withContext(Dispatchers.IO) {
            // Asked before a turn's speeds are read: they must be this build's.
            forgetSpeedsOfOtherBuilds()
            try {
                // A model that is not loaded is sized by dry runs of its load, which need the CPU
                // backend registered like a load does.
                runtime.loadBackends(context.applicationInfo.nativeLibraryDir)
                contextTokensFor(runtime, loadedPath, path, { readAvailableRamBytes() }, maxContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // A native library that failed to load fails with an Error: the turn goes on
                // without the size either way.
                Log.w(TAG, "could not size the context for ${model.modelId}", e)
                null
            }
        }
    }

    /**
     * Learns the model's speeds from a finished generation (LocalRuntimePreferences.recordSpeed,
     * which keeps only turns that read enough new tokens). A failed write is logged; it never
     * fails the reply.
     */
    private suspend fun learnSpeed(modelId: String, cost: GenerationCost) {
        forgetSpeedsOfOtherBuilds()
        val stats = cost.stats
        try {
            prefs.recordSpeed(
                runtime = LocalRuntime.LlamaCpp,
                modelId = modelId,
                accelerator = LlamaCppRuntime.ACCELERATOR,
                threads = cost.threads ?: LlamaCppRuntime.defaultThreads(),
                newTokens = stats.promptTokens - stats.reusedTokens,
                promptMs = stats.promptMs,
                decodedTokens = stats.decodedTokens,
                decodeMs = stats.decodeMs,
                fixedCostMs = cost.fixedCostMs,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "recording the speed of $modelId failed", e)
        }
    }

    /** Resolves [TextGenerationParams.model]'s modelId to a path and loads it into [runtime]
     *  (a no-op when it is already loaded - see [ensureLoaded]). Shared by [generateText] and
     *  [streamText] so the two agree on exactly one load path; both already hold [loadMutex]
     *  before calling this. [onLoadProgress] hears the model file's load progress. */
    private suspend fun ensureModelReady(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        onLoadProgress: (Float) -> Unit = {},
    ) {
        val installed = prefs.installedModels(LocalRuntime.LlamaCpp)
        val modelPath = resolveModelPath(installed, params.model.modelId)
        // A ceiling the launch sweep set after Android stopped this model for memory while it
        // loaded: the planner skips every larger size.
        val maxContext = prefs.contextCap(LocalRuntime.LlamaCpp, params.model.modelId)?.maxContext
        // The load blocks the calling thread on a multi-gigabyte mmap, metadata parse and
        // context allocation, so it runs on Dispatchers.IO rather than whatever dispatcher the
        // caller used - mirrors LiteRtRuntime's engine init (LiteRtRuntime.kt:758). Without this,
        // a Main-confined caller like ProviderConnectionTester's rememberCoroutineScope would
        // load the model on the UI thread and ANR.
        withContext(Dispatchers.IO) {
            // The CPU backend is a separate library ggml must be pointed at before any model
            // can load (see LlamaCppJni.nativeLoadBackends); a cheap no-op after the first call.
            runtime.loadBackends(context.applicationInfo.nativeLibraryDir)
            if (loadedPath.get() != modelPath) historyFits.clear()
            try {
                ensureLoaded(
                    runtime = runtime,
                    loadedPath = loadedPath,
                    path = modelPath,
                    tools = ChatRequestMapper.toolDeclarations(params.tools),
                    systemPromptBytes = systemPromptBytesOf(messages),
                    availableRamBytes = ::readAvailableRamBytes,
                    maxContext = maxContext,
                    replyTokens = params.maxTokens,
                    onPlanned = { plan ->
                        loadGuard.arm(params.model.modelId, plan.nCtx)
                        loadGuardArmed = true
                    },
                    onLoadProgress = onLoadProgress,
                )
            } catch (t: Throwable) {
                // The load was refused or failed with an error: the process lives, so there is
                // nothing for the next launch to judge.
                disarmLoadGuard()
                throw t
            }
        }
    }

    /** Bytes of SYSTEM-role text across [messages] - the figure [LlamaCppRuntime.load] feeds
     *  `ContextPlanner` so the system prompt is accounted for before tools are fit into the
     *  context. */
    private fun systemPromptBytesOf(messages: List<UIMessage>): Int =
        messages
            .filter { it.role == MessageRole.SYSTEM }
            .flatMap { it.parts }
            .filterIsInstance<UIMessagePart.Text>()
            .sumOf { it.text.toByteArray(Charsets.UTF_8).size }

    /** Free RAM to size the context against - the same `ActivityManager.MemoryInfo.availMem`
     *  source `MemoryGuard.canLoad` reads, so the planner and the load-time refusal agree on
     *  what "available" means. */
    private fun readAvailableRamBytes(): Long {
        val info = ActivityManager.MemoryInfo()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        am.getMemoryInfo(info)
        return info.availMem
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> = error("llama.cpp does not support image generation")

    companion object {
        /** How often a chat may send a heartbeat: one per tick, only after real progress. */
        internal const val HEARTBEAT_TICK_MS = 15_000L

        /** A streaming reply is parsed at most this often: each parse tokenizes and parses the
         *  whole reply so far, so a parse on every token costs the square of the reply's length. */
        internal const val PARSE_INTERVAL_MS = 100L

        /** The gap after a parse is at least this many times what the parse took, so a long reply's
         *  parses, which grow with it, never take more than a fifth of the time it streams. */
        internal const val PARSE_COST_SPACING = 4L

        /** The finish reason of a reply the token cap cut short, as OpenAI-style providers name it. */
        internal const val FINISH_LENGTH = "length"

        /**
         * Whether a [generateText] call is a chat turn rather than a helper's (a title, a
         * summary). The generation loop calls generateText for an assistant that does not stream
         * and gives every chat turn a session id; helper calls never set one. A [streamText]
         * call is always a chat turn.
         */
        internal fun isChatTurn(params: TextGenerationParams): Boolean = params.sessionId != null

        /**
         * A stream that sends one [StreamChunk.Heartbeat] per [tickMs] in which [block] called
         * its onActivity (from any thread), and none while it stays silent. A chat calls it on
         * model load progress, on each prompt slice and on each token, so the generation loop's
         * stall watchdog keeps a slow but working local model alive and still ends a hung one.
         * The heartbeats start before [block] and stop when it returns.
         */
        internal fun withHeartbeats(
            tickMs: Long = HEARTBEAT_TICK_MS,
            block: suspend ProducerScope<StreamChunk>.(onActivity: () -> Unit) -> Unit,
        ): Flow<StreamChunk> = channelFlow {
            val liveness = StreamLiveness()
            val beats = launchByteHeartbeats(liveness, tickMs)
            try {
                block { liveness.touch() }
            } finally {
                beats.cancel()
            }
        }

        /**
         * Resolves [modelId] - a bare file name, never a path - against [installed], the
         * `filename -> absolutePath` index [LocalRuntimePreferences.installedModels] returns.
         * Throws a user-readable, model-named error rather than letting a missing or stale
         * entry fail opaquely later on - mirrors `LiteRtProvider.streamText`'s guard.
         */
        internal fun resolveModelPath(installed: Map<String, String>, modelId: String): String {
            val path = installed[modelId]
                ?: throw IllegalStateException("Model $modelId not installed")
            if (!File(path).exists()) {
                throw IllegalStateException(
                    "Model file for \"$modelId\" is no longer present on disk ($path). " +
                        "Delete the model entry in Settings → Providers → Local · llama.cpp " +
                        "and re-download it."
                )
            }
            return path
        }

        /**
         * Loads [path] into [runtime] unless it is already the loaded model. Reloading a
         * multi-GB model on every turn is the obvious wrong implementation, so [loadedPath]
         * is checked first and only set to [path] after a real load succeeds.
         *
         * [LlamaCppRuntime.load] unconditionally unloads whatever was loaded before it
         * attempts [path], so the moment it is called the runtime no longer has
         * [loadedPath]'s old value loaded even if the new load then fails (e.g. an
         * oversized model throwing [ModelTooLargeException], or a corrupt file failing
         * natively). [loadedPath] is cleared to null right before that call so a failed
         * load leaves it reflecting "nothing loaded" rather than a model the runtime has
         * already discarded - otherwise a later call for that still-installed model would
         * see it as already loaded, skip the reload, and hit "no model is loaded" on the
         * very generation call this method exists to prevent.
         *
         * A path match still calls [LlamaCppRuntime.replan]: [tools], [systemPromptBytes] and
         * [replyTokens] (the request's reply cap, null for the default) are this request's, not
         * the ones the model happened to be loaded with, and they can change turn to turn (a
         * different assistant/tool config) even when the model itself does not. Skipping that
         * would leave a stale [ContextPlan.droppedToolNames]/[ContextPlan.reservedInputBytes] in
         * effect for every request after the first against a given model.
         *
         * [maxContext], [onPlanned] and [onLoadProgress] reach [LlamaCppRuntime.load] only on a
         * real load.
         */
        internal suspend fun ensureLoaded(
            runtime: LlamaCppRuntime,
            loadedPath: AtomicReference<String?>,
            path: String,
            tools: List<ToolDeclaration>,
            systemPromptBytes: Int,
            availableRamBytes: () -> Long,
            maxContext: Int? = null,
            replyTokens: Int? = null,
            onPlanned: (ContextPlan) -> Unit = {},
            onLoadProgress: (Float) -> Unit = {},
        ) {
            if (loadedPath.get() == path) {
                runtime.replan(tools, systemPromptBytes, replyTokens)
                return
            }
            loadedPath.set(null)
            runtime.load(
                path = path,
                tools = tools,
                systemPromptBytes = systemPromptBytes,
                availableRamBytes = availableRamBytes,
                maxContext = maxContext,
                replyTokens = replyTokens,
                onPlanned = onPlanned,
                onLoadProgress = onLoadProgress,
            )
            loadedPath.set(path)
        }

        /**
         * [generateText]'s logic, given a [runtime] that already has the right model loaded
         * (see [ensureLoaded]). Every chunk [streamFromLoadedModel] emits carries an
         * incremental delta, not the full message, so the pieces are summed here rather than
         * just keeping the last one - mirrors LiteRtProvider.generateText. Kept as a function
         * of an explicit [runtime] parameter for the same testability reason as
         * [streamFromLoadedModel]. [chat] is false for a helper's call (see [isChatTurn]).
         */
        internal suspend fun generateFromLoadedModel(
            runtime: LlamaCppRuntime,
            messages: List<UIMessage>,
            params: TextGenerationParams,
            onFirstPiece: () -> Unit = {},
            chat: Boolean = false,
            onCost: (GenerationCost) -> Unit = {},
            lastFit: HistoryFit? = null,
            onFit: (HistoryFit?) -> Unit = {},
        ): TextGenerationResult {
            var collected = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
            val handler = StreamChunkHandler(params.model)
            streamFromLoadedModel(
                runtime,
                messages,
                params,
                onFirstPiece,
                chat = chat,
                onCost = onCost,
                lastFit = lastFit,
                onFit = onFit,
            ).collect { chunk ->
                collected = handler.handle(collected, chunk)
            }
            return TextGenerationResult(
                id = "llamacpp-${System.currentTimeMillis()}",
                model = params.model.modelId,
                message = collected.last(),
                // Callers that read the result rather than the message ("cut off, ask again with
                // more room") need the length stop here too.
                finishReason = collected.last().finishReason,
                // A helper's caller books this, as it books a network model's.
                usage = collected.last().usage,
            )
        }

        /**
         * The streaming/chunking logic, given a [runtime] that already has the right model
         * loaded (see [ensureLoaded]). Kept as a function of an explicit [runtime] parameter
         * rather than an instance method reading a provider's own field so it stays
         * unit-testable without a live [Context]/[LocalRuntimePreferences] - see
         * `LlamaCppProviderTest`.
         *
         * [onFirstPiece] runs once, on the generation thread, when the first token arrives: the
         * prompt has been read by then, which ends the load guard's window. [onActivity] runs on
         * the generation thread after each prompt slice and on every token, a tool call's held
         * back tokens included. [chat] marks a chat's generation (see [LlamaCppRuntime.holdsChat]).
         *
         * The request carries [TextGenerationParams.reasoningLevel] as the template's thinking
         * settings (see [ChatRequestMapper.toRequestJson]), unless the loaded model's template is
         * known not to think, and the loaded model's sampling defaults ([SamplerDefaults]) for
         * what the assistant left unset. A reply the token cap cut short ends with
         * `Finish(finishReason = "length")`, so the generation loop runs none of its tool calls.
         *
         * While the reply streams it is parsed again no sooner than [PARSE_INTERVAL_MS] of
         * [clockMs] after the last parse ended, or [PARSE_COST_SPACING] times what that parse took
         * when that is longer, and once more at its end.
         *
         * Every reply that ends (its own end, the cap, tool calls, a Stop) sends a
         * [StreamChunk.Usage] right before its Finish: the whole prompt (the reused part
         * included), the reused part as cached, and the tokens written. [onCost] hears the same
         * generation's cost, for the speed samples.
         *
         * [lastFit] and [onFit] carry the conversation's history budget from turn to turn (see
         * [fitPrompt]).
         */
        internal fun streamFromLoadedModel(
            runtime: LlamaCppRuntime,
            messages: List<UIMessage>,
            params: TextGenerationParams,
            onFirstPiece: () -> Unit = {},
            onActivity: () -> Unit = {},
            chat: Boolean = false,
            onCost: (GenerationCost) -> Unit = {},
            lastFit: HistoryFit? = null,
            onFit: (HistoryFit?) -> Unit = {},
            clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
        ): Flow<StreamChunk> = callbackFlow {
            val startedNs = System.nanoTime()
            val streamId = "llamacpp-${System.currentTimeMillis()}"
            // One stable id per channel for the whole turn, so StreamChunkHandler appends
            // every delta into a single Text / Reasoning part - mirrors the old positional
            // append-only merge.
            val textId = "$streamId-text"
            val reasoningId = "$streamId-reasoning"
            // History is trimmed to the input half of the planned context before templating, so
            // a long conversation drops its oldest turns instead of overflowing the prompt.
            val budgetBytes = runtime.inputBudgetBytes()
            // Send only the tools the plan kept: the budget above reserved bytes for those
            // alone, so a dropped tool sent anyway overflows the context.
            val droppedTools = runtime.droppedToolNames().toSet()
            val plannedTools = params.tools.filter { it.name !in droppedTools }
            // The sampling settings ride along in the request, the assistant's own and the model's
            // defaults for the rest; native code carries them into the applied blob for the
            // sampler (unset keeps llama.cpp's). So do the thinking settings, except to a model
            // whose template cannot think.
            val replyTokens = params.maxTokens ?: ContextPlanner.DEFAULT_REPLY_TOKENS
            val reasoningLevel = params.reasoningLevel.takeUnless { runtime.templateThinks == false }
            val sampling = SamplerDefaults.forArchitecture(runtime.architecture)
            val appliedTemplateJson = fitPrompt(
                messages = messages,
                budgetBytes = budgetBytes,
                budgetTokens = runtime.inputBudgetTokens(),
                contextTokens = runtime.loadedContextTokens() ?: error("no model is loaded"),
                lastFit = lastFit,
                onFit = onFit,
            ) { kept ->
                runtime.applyTemplate(
                    ChatRequestMapper.toRequestJson(
                        messages = kept,
                        tools = plannedTools,
                        temperature = params.temperature ?: sampling?.temperature,
                        topP = params.topP ?: sampling?.topP,
                        reasoningLevel = reasoningLevel,
                        replyTokens = replyTokens,
                        topK = sampling?.topK,
                        repeatPenalty = sampling?.repeatPenalty,
                    )
                )
            }
            // Resolved once for the whole reply, not on each of its parses.
            val parser = runtime.replyParser(appliedTemplateJson)
            val tracker = ChatDeltaTracker()
            val accumulated = StringBuilder()
            val finished = AtomicBoolean(false)
            // The chunk protocol downstream (UIMessage's delta-append fold) can only ever
            // append, never retract, so these mirror what has actually been forwarded for
            // each channel - see ChannelWatermark's doc for how that reconciles textReset/
            // reasoningReset.
            val textWatermark = ChannelWatermark()
            val reasoningWatermark = ChannelWatermark()

            // A plain captured lambda, not an extension function: it closes over this
            // callbackFlow's ProducerScope directly, so calling it from inside the doubly-nested
            // onPiece callback below needs no implicit-receiver resolution of its own. isFinal
            // marks the terminal (isPartial = false) call so a reset there can still be
            // forwarded - see ChannelWatermark's doc.
            // Tracks whether a ReasoningDelta has been sent that a ReasoningEnd has not yet
            // closed, so a later delta with text but no reasoning can close it - mirrors the
            // old merge logic's "a delta with no reasoning part closes any open reasoning part".
            var reasoningOpen = false

            val sendDelta: (ChatDelta, Boolean) -> Boolean = { delta, isFinal ->
                val textDelta = textWatermark.advance(delta.textDelta, delta.textReset, isFinal)
                val reasoningDelta = reasoningWatermark.advance(delta.reasoningDelta, delta.reasoningReset, isFinal)
                var sentAny = false
                var allOk = true
                if (reasoningDelta.isNotEmpty()) {
                    sentAny = true
                    reasoningOpen = true
                    allOk = trySend(StreamChunk.ReasoningDelta(reasoningId, reasoningDelta)).isSuccess && allOk
                } else if (reasoningOpen && textDelta.isNotEmpty()) {
                    reasoningOpen = false
                    allOk = trySend(StreamChunk.ReasoningEnd(reasoningId)).isSuccess && allOk
                }
                if (textDelta.isNotEmpty()) {
                    sentAny = true
                    allOk = trySend(StreamChunk.TextDelta(textId, textDelta)).isSuccess && allOk
                }
                delta.completedToolCalls.forEach { call ->
                    sentAny = true
                    allOk = trySend(StreamChunk.ToolCallStart(id = call.id, toolName = call.name)).isSuccess && allOk
                    allOk = trySend(StreamChunk.ToolCallDelta(id = call.id, inputDelta = call.arguments)).isSuccess && allOk
                }
                if (sentAny) allOk else !isClosedForSend
            }

            // Numbered before the worker starts, so a Stop that comes first still names it.
            val generation = runtime.newGeneration()
            var firstPiece = true
            // When the reply may next be parsed ([clockMs]); null before the first parse.
            var nextParseAtMs: Long? = null
            val worker = launch(Dispatchers.IO) {
                try {
                    var stats: GenerationStats? = null
                    val stop = runtime.generate(
                        appliedTemplateJson,
                        replyTokens,
                        generation,
                        chat = chat,
                        onProgress = { _, _ -> onActivity() },
                        onStats = { stats = it },
                        // The final parse is authoritative: it flushes any tool call whose
                        // arguments were still settling when generation stopped (see
                        // ChatDeltaTracker.consume), and whatever came after the last partial
                        // parse. It runs here, while the runtime still holds the model: a request
                        // waiting on the runtime could otherwise load another model the moment the
                        // generation ended, native code then refuses the parse, and the reply's
                        // last tool call is lost.
                        onEnd = {
                            val finalParsed = parser.parse(accumulated.toString(), false)
                            sendDelta(tracker.consume(finalParsed, isPartial = false), true)
                        },
                    ) { piece ->
                        // Every token is a sign of life, a tool call's included: its tokens reach
                        // no chunk until its arguments are complete.
                        onActivity()
                        if (firstPiece) {
                            firstPiece = false
                            onFirstPiece()
                        }
                        accumulated.append(piece)
                        val now = clockMs()
                        val due = nextParseAtMs
                        if (due != null && now < due) {
                            !isClosedForSend
                        } else {
                            val parsed = parser.parse(accumulated.toString(), true)
                            // Counted from the parse's end, and longer after a slow parse.
                            val parsedMs = clockMs()
                            nextParseAtMs = parsedMs + maxOf(PARSE_INTERVAL_MS, (parsedMs - now) * PARSE_COST_SPACING)
                            sendDelta(tracker.consume(parsed, isPartial = true), false)
                        }
                    }

                    // What the reply cost, before its Finish: the context meter and the token
                    // limits read it. None when a Stop kept the generation from starting.
                    stats?.let { spent ->
                        trySend(StreamChunk.Usage(usageOf(spent)))
                        val wallMs = (System.nanoTime() - startedNs) / 1_000_000
                        onCost(
                            GenerationCost(
                                stats = spent,
                                fixedCostMs = (wallMs - spent.promptMs - spent.decodeMs).coerceAtLeast(0L),
                                threads = runtime.loadedThreads,
                            )
                        )
                    }
                    // A reply the cap cut short may end inside a tool call; "length" tells the
                    // generation loop not to run its tools.
                    trySend(
                        if (stop == GenerationStop.LENGTH) {
                            StreamChunk.Finish(finishReason = FINISH_LENGTH)
                        } else {
                            StreamChunk.Finish()
                        }
                    )
                } finally {
                    finished.set(true)
                    close()
                }
            }

            awaitClose {
                if (!finished.get()) {
                    runtime.cancelGeneration(generation)
                }
                worker.cancel()
            }
        }

        /** [stats] as the usage the app books: the whole prompt with the reused part included,
         *  that part as cached, and the tokens written. */
        internal fun usageOf(stats: GenerationStats): TokenUsage = TokenUsage(
            promptTokens = stats.promptTokens,
            completionTokens = stats.decodedTokens,
            cachedTokens = stats.reusedTokens,
            totalTokens = stats.promptTokens + stats.decodedTokens,
        )

        /** Times the older history is cut to its measured share and templated again, at most,
         *  before the request comes down to the newest turn: with the first try and the newest
         *  turn alone, a request is templated [MAX_FIT_ROUNDS] + 2 times at most, a try from the
         *  cached start included. */
        internal const val MAX_FIT_ROUNDS = 2

        /** The steps a conversation's history budget moves in (see [fitPrompt]). */
        internal const val HISTORY_SCALE_STEP = 1.0 / 16

        /**
         * The applied template for [messages], trimmed to fit by the prompt's real size.
         *
         * The history is trimmed to [budgetBytes] ([LlamaCppRuntime.inputBudgetBytes]) in whole
         * turns ([ChatRequestMapper.trimTurnsToBudget]: the owner's newest message always goes,
         * with all that follows it) and templated, and native code counts the rendered prompt's
         * tokens ([promptTokensOf]). The byte budget assumes [ContextPlanner.BYTES_PER_TOKEN] bytes
         * a token, which undershoots on dense text (code, many languages) and on long tool schemas,
         * and native code then failed the read with "prompt does not fit the context", on every
         * turn of a chat with nothing to compact it. So when the count is over [budgetTokens], the
         * newest turn is templated alone once: that is what the system prompt, the tools and the
         * turn cost whatever history goes with them. The older history then keeps the share of its
         * tokens that the rest of the budget holds, as a share of the byte budget rounded down to a
         * [HISTORY_SCALE_STEP]. At most [MAX_FIT_ROUNDS] + 2 templates in all; after them, or when
         * no older turn fits beside the newest, the newest turn goes alone, even over the budget
         * when the model's [contextTokens] can hold it (the reply gets what is left). One it cannot
         * hold fails here, before minutes of reading.
         *
         * [onFit] hears what the conversation's next turn starts from ([HistoryFit]; null is the
         * plain byte budget): the share that fit, or the smallest one tried when the newest turn
         * went alone, so the next turn does not go through every try again. Carried over, the
         * share keeps the cut moving in [ChatRequestMapper.trimToBudget]'s steps and a dense chat
         * fits at the first try, and the start of the prompt the cache holds stays while the
         * window from it fits. The window never starts before it: a regenerate or an edit that
         * shortened the history used to move the cut back over turns the cache no longer holds.
         * Where the share would move the cut past it, the window from that start is tried first,
         * and when it fits the share grows a step; it grows a step for free when the bigger share
         * would send the same request. A fit learnt for another start of the conversation (after a
         * compaction, say) is dropped.
         */
        internal fun fitPrompt(
            messages: List<UIMessage>,
            budgetBytes: Int,
            budgetTokens: Int,
            contextTokens: Int,
            lastFit: HistoryFit? = null,
            onFit: (HistoryFit?) -> Unit = {},
            template: (List<UIMessage>) -> String,
        ): String {
            val firstMessageId = ChatRequestMapper.firstMessageId(messages)
            val carried = lastFit?.takeIf { it.firstMessageId == firstMessageId && it.scale < 1.0 }
            var scale = carried?.scale ?: 1.0
            // Where the prompt the cache holds starts: the turn the last request began with, or -1.
            val cacheStart = carried?.let { ChatRequestMapper.turnStartOf(messages, it.cutMessageId) } ?: -1
            val base = historyAt(messages, budgetBytes, scale)
            val baseStart = ChatRequestMapper.startOf(messages, base)
            var kept = if (baseStart < cacheStart) ChatRequestMapper.keptFrom(messages, cacheStart) else base
            var templates = 0
            var applied = ""
            // Templates [window] and returns its count: null when native code gave none.
            fun countOf(window: List<UIMessage>): Int? {
                templates++
                applied = template(window)
                return promptTokensOf(applied)
            }
            if (carried != null) {
                val up = scale + HISTORY_SCALE_STEP
                if (cacheStart in 0 until baseStart) {
                    // The share would move the cut on: the cached start first, while it still fits.
                    val cached = ChatRequestMapper.keptFrom(messages, cacheStart)
                    val cachedTokens = countOf(cached) ?: return applied
                    if (cachedTokens <= budgetTokens) {
                        onFit(fitOf(up, firstMessageId, cached))
                        return applied
                    }
                }
                // The same request either way: the share grows for free.
                if (historyAt(messages, budgetBytes, up).size == base.size) scale = up
            }
            var tokens = countOf(kept) ?: return applied
            if (tokens <= budgetTokens) {
                onFit(fitOf(scale, firstMessageId, kept))
                return applied
            }
            // Over: what the prompt costs with none of the older history.
            val newest = ChatRequestMapper.newestTurn(messages)
            val fixedTokens = if (newest.size == kept.size) tokens else (countOf(newest) ?: return applied)
            val newestApplied = applied
            val newestBytes = ChatRequestMapper.historyBytes(newest)
            while (fixedTokens < budgetTokens && kept.size > newest.size && templates < MAX_FIT_ROUNDS + 2) {
                val olderTokens = tokens - fixedTokens
                val olderBytes = ChatRequestMapper.historyBytes(kept) - newestBytes
                if (olderTokens <= 0 || olderBytes <= 0 || budgetBytes <= 0) break
                val fitBytes = newestBytes + (budgetTokens - fixedTokens).toDouble() * olderBytes / olderTokens
                scale = minOf(
                    floor(fitBytes / budgetBytes / HISTORY_SCALE_STEP) * HISTORY_SCALE_STEP,
                    scale - HISTORY_SCALE_STEP,
                )
                if (scale < HISTORY_SCALE_STEP) break
                // Fewer bytes than the window that did not fit, so it starts later than that one.
                kept = historyAt(messages, budgetBytes, scale)
                tokens = countOf(kept) ?: return applied
                if (tokens <= budgetTokens) {
                    onFit(fitOf(scale, firstMessageId, kept))
                    return applied
                }
            }
            // No older turn fits beside what the newest one needs anyway.
            onFit(fitOf(maxOf(scale, HISTORY_SCALE_STEP), firstMessageId, newest))
            // The same words native code uses, so the app knows it for an overflow.
            check(fixedTokens < contextTokens) {
                "prompt does not fit the context: $fixedTokens tokens, and this model's context holds $contextTokens"
            }
            return newestApplied
        }

        /** [messages] trimmed in whole turns to [scale] of [budgetBytes]. */
        private fun historyAt(messages: List<UIMessage>, budgetBytes: Int, scale: Double): List<UIMessage> =
            ChatRequestMapper.trimTurnsToBudget(messages, (budgetBytes * scale).toInt())

        /** What a fit at [scale] leaves for the next turn: nothing at full scale. */
        private fun fitOf(scale: Double, firstMessageId: String?, kept: List<UIMessage>): HistoryFit? =
            if (scale >= 1.0) null else HistoryFit(scale, firstMessageId, ChatRequestMapper.firstMessageId(kept))

        /** The rendered prompt's token count in an applied-template blob, or null when the blob
         *  carries none ("prompt_tokens", see [LlamaCppJni.nativeApplyTemplate]). */
        internal fun promptTokensOf(appliedTemplateJson: String): Int? {
            val applied = JSONObject(appliedTemplateJson)
            return if (applied.has("prompt_tokens")) applied.getInt("prompt_tokens") else null
        }

        /**
         * [contextTokens]' answer for the GGUF at [path]: the loaded context when [loadedPath]
         * says [path] is loaded, otherwise the plan a load would make now
         * ([LlamaCppRuntime.plannedContextTokens]); [availableRamBytes] is read only for that.
         */
        internal fun contextTokensFor(
            runtime: LlamaCppRuntime,
            loadedPath: AtomicReference<String?>,
            path: String,
            availableRamBytes: () -> Long,
            maxContext: Int?,
        ): Int? {
            if (loadedPath.get() == path) runtime.loadedContextTokens()?.let { return it }
            return runtime.plannedContextTokens(path, availableRamBytes(), maxContext)
        }
    }
}
