package me.rerere.llamacpp

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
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
import me.rerere.locallm.MemoryTrim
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
 * reading the prompt nor writing the reply (templating, counting, setting up the sampler), the
 * [threads] it ran with and the processor its speeds are kept under ([accelerator]).
 */
internal data class GenerationCost(
    val stats: GenerationStats,
    val fixedCostMs: Long,
    val threads: Int?,
    val accelerator: String = LlamaCppRuntime.ACCELERATOR,
)

/** What one speed test measured ([LlamaCppProvider.testSpeed]): the prompt tokens read (none the
 *  cache served) and the reply tokens written, each with its speed. */
data class SpeedTestResult(
    val promptTokens: Int,
    val promptTokensPerSecond: Double,
    val replyTokens: Int,
    val replyTokensPerSecond: Double,
)

/** A speed test was asked for while a chat was generating on the model's runtime. */
class ChatInProgressException : IllegalStateException("a chat is generating on this model")

/**
 * What a model's card in Settings shows about its load: the one it has now when it is the model
 * loaded with the current switches, otherwise the one it would get if it loaded now.
 */
data class LlamaCppLoadFacts(
    /** The context in tokens; null when the dry runs of the load could not be made. */
    val contextTokens: Int?,
    /** What that load holds in memory, as the dry runs measured it; null with [contextTokens]. */
    val residentBytes: Long?,
    /** The model is loaded now, with the current switches. */
    val loaded: Boolean,
    /** The threads it computes with. */
    val threads: Int,
    /** The threads stay on the fast cores (pinned there, and the phone's fast cores are known). */
    val onFastCores: Boolean,
    /** The processor its speeds are kept under ([LlamaCppRuntime.speedAccelerator]). */
    val accelerator: String,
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
    /** How long a warm chat keeps its model after Android asked for memory ([MemoryTrim]). */
    warmChatGraceMs: Long = MemoryTrim.WARM_CHAT_GRACE_MS,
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

    /** Gives the loaded model's memory back when nothing uses it ([IdleUnload]): every chat, helper
     *  call and speed test below counts as a use. */
    private val idleUnload = IdleUnload(
        runtime = runtime,
        loadMutex = loadMutex,
        loadedPath = loadedPath,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        warmGraceMs = warmChatGraceMs,
        onUnloaded = { reason -> Log.i(TAG, "unloaded the model to give its memory back ($reason)") },
    )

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
        idleUnload.useStarted()
        if (chat) runtime.chatStarted()
        var cost: GenerationCost? = null
        return try {
            val savedStarts = chat && prefs.savedStarts(LocalRuntime.LlamaCpp)
            val result = loadMutex.withLock {
                // However the load or the first generation after it ended (done, error, Stop, a
                // cancel that showed only once the blocking load returned), the process survived.
                loadThenRun(load = { ensureModelReady(messages, params) }, disarm = ::disarmLoadGuard) {
                    generateFromLoadedModel(
                        runtime,
                        messages,
                        params,
                        onFirstPiece = { disarmLoadGuard() },
                        chat = chat,
                        savedStarts = savedStarts,
                        onCost = { cost = it },
                        lastFit = historyFits[params.sessionId],
                        onFit = { historyFits.put(params.sessionId, it) },
                    )
                }
            }
            // Learnt while the chat still counts as running, so a delete of the model waits for it.
            cost?.let { learnSpeed(params.model.modelId, it) }
            result
        } finally {
            if (chat) runtime.chatEnded()
            idleUnload.useEnded()
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.LlamaCppLocal,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = withHeartbeats { onActivity ->
        // A chat from here on, its load included: a helper that arrives meanwhile must not take
        // the model or the warm prompt this chat is about to use (LlamaCppRuntime.holdsChat).
        idleUnload.useStarted()
        runtime.chatStarted()
        var cost: GenerationCost? = null
        try {
            val savedStarts = prefs.savedStarts(LocalRuntime.LlamaCpp)
            // loadMutex is held across the whole load-then-generate sequence, not just the load -
            // see the mutex's doc comment for why the generation itself must stay inside the lock.
            loadMutex.withLock {
                // However the load or the first generation after it ended (done, error, Stop, a
                // cancel that showed only once the blocking load returned), the process survived.
                loadThenRun(
                    load = { ensureModelReady(messages, params, onLoadProgress = { onActivity() }) },
                    disarm = ::disarmLoadGuard,
                ) {
                    streamFromLoadedModel(
                        runtime,
                        messages,
                        params,
                        onFirstPiece = { disarmLoadGuard() },
                        onActivity = onActivity,
                        chat = true,
                        savedStarts = savedStarts,
                        onCost = { cost = it },
                        lastFit = historyFits[params.sessionId],
                        onFit = { historyFits.put(params.sessionId, it) },
                    ).collect { send(it) }
                }
            }
            // Learnt while the chat still counts as running, so a delete of the model waits for it.
            cost?.let { learnSpeed(params.model.modelId, it) }
        } finally {
            runtime.chatEnded()
            idleUnload.useEnded()
        }
    }

    /**
     * The context a request to [model] gets: the loaded context when [model] is the model loaded
     * now, otherwise the one a load would plan from the file's metadata, the free memory and the
     * model's context ceiling. Reads the file without loading it, on [Dispatchers.IO].
     */
    override suspend fun contextTokens(providerSetting: ProviderSetting.LlamaCppLocal, model: Model): Int? {
        val path = prefs.installedModels(LocalRuntime.LlamaCpp)[model.modelId] ?: return null
        val maxContext = prefs.contextCap(LocalRuntime.LlamaCpp, model.modelId)?.maxContext
        val settings = loadSettings()
        return withContext(Dispatchers.IO) {
            // Asked before a turn's speeds are read: they must be this build's.
            forgetSpeedsOfOtherBuilds()
            try {
                // A model that is not loaded is sized by dry runs of its load, which need the CPU
                // backend registered like a load does.
                runtime.loadBackends(context.applicationInfo.nativeLibraryDir)
                contextTokensFor(runtime, loadedPath, path, { readAvailableRamBytes() }, maxContext, settings)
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
            // A model deleted meanwhile keeps no speed.
            if (modelId !in prefs.installedModels(LocalRuntime.LlamaCpp)) return
            prefs.recordSpeed(
                runtime = LocalRuntime.LlamaCpp,
                modelId = modelId,
                accelerator = cost.accelerator,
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
        // loaded: the planner skips every larger size, and at the smallest one it is not loaded.
        val cap = prefs.contextCap(LocalRuntime.LlamaCpp, params.model.modelId)
        val maxContext = cap?.maxContext
        val settings = loadSettings()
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
                    settings = settings,
                    refusal = refusalOf(cap),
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

    /** The owner's switches for llama.cpp (Settings → Local), which every load is made with. */
    private suspend fun loadSettings(): LlamaCppLoadSettings =
        LlamaCppLoadSettings(
            pinToFastCores = prefs.pinThreads(LocalRuntime.LlamaCpp),
            checkpoints = prefs.checkpoints(LocalRuntime.LlamaCpp),
        )

    /**
     * Measures how fast [modelId] reads and writes here, with no chat: it loads the model if it is
     * not loaded (with the current switches), reads a fixed prompt of about
     * [SPEED_TEST_PROMPT_TOKENS] tokens with a fresh opening line so the cache serves none of it,
     * and writes [SPEED_TEST_REPLY_TOKENS] tokens greedily ([runSpeedTest]). The speeds are kept as
     * a sample of the model on its processor and threads, which the model's card and the prompt
     * budget read. Throws [ChatInProgressException] while a chat is generating on this runtime;
     * cancelling the caller stops the test.
     */
    suspend fun testSpeed(modelId: String): SpeedTestResult {
        if (runtime.chatInFlight()) throw ChatInProgressException()
        idleUnload.useStarted()
        try {
            return measureSpeed(modelId)
        } finally {
            idleUnload.useEnded()
        }
    }

    /** [testSpeed]'s work, counted as a use of the model ([IdleUnload]). */
    private suspend fun measureSpeed(modelId: String): SpeedTestResult {
        val path = resolveModelPath(prefs.installedModels(LocalRuntime.LlamaCpp), modelId)
        val cap = prefs.contextCap(LocalRuntime.LlamaCpp, modelId)
        val maxContext = cap?.maxContext
        val settings = loadSettings()
        val (stats, fixedCostMs) = speedTestUnder(
            runtime = runtime,
            loadMutex = loadMutex,
            load = {
                withContext(Dispatchers.IO) {
                    runtime.loadBackends(context.applicationInfo.nativeLibraryDir)
                    if (loadedPath.get() != path) historyFits.clear()
                    ensureLoaded(
                        runtime = runtime,
                        loadedPath = loadedPath,
                        path = path,
                        tools = emptyList(),
                        systemPromptBytes = 0,
                        availableRamBytes = ::readAvailableRamBytes,
                        maxContext = maxContext,
                        replyTokens = SPEED_TEST_REPLY_TOKENS,
                        settings = settings,
                        refusal = refusalOf(cap),
                        onPlanned = { plan ->
                            loadGuard.arm(modelId, plan.nCtx)
                            loadGuardArmed = true
                        },
                    )
                }
            },
            opening = "Speed test ${System.nanoTime()}.",
            onFirstPiece = { disarmLoadGuard() },
            onEnd = { disarmLoadGuard() },
        )
        forgetSpeedsOfOtherBuilds()
        val result = speedOf(stats)
        try {
            prefs.recordSpeed(
                runtime = LocalRuntime.LlamaCpp,
                modelId = modelId,
                accelerator = runtime.acceleratorFor(settings),
                threads = runtime.loadedThreads ?: LlamaCppRuntime.defaultThreads(),
                newTokens = result.promptTokens,
                promptMs = stats.promptMs,
                decodedTokens = stats.decodedTokens,
                decodeMs = stats.decodeMs,
                fixedCostMs = fixedCostMs,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "recording the speed test of $modelId failed", e)
        }
        return result
    }

    /**
     * Deletes [modelId] through [delete] (its file and every flag kept for it) under the load lock,
     * so no chat or speed test is using it meanwhile ([deleteUnder]). Throws
     * [ChatInProgressException] while a chat runs on llama.cpp.
     */
    suspend fun deleteModel(modelId: String, delete: suspend () -> Unit) {
        deleteUnder(runtime, loadedPath, loadMutex, prefs.installedModels(LocalRuntime.LlamaCpp)[modelId], delete)
    }

    /**
     * The owner turned saved prompt starts [on] or off (Settings → Local → llama.cpp), after the
     * switch was stored: see [switchSavedStarts].
     */
    suspend fun setSavedStarts(on: Boolean) = switchSavedStarts(runtime, loadMutex, on)

    /**
     * Android asked the app for memory (onTrimMemory at TRIM_MEMORY_BACKGROUND or above; from
     * Android 14 at every switch to another app): the loaded model goes now, or as the chat, helper
     * call or speed test using it ends; a chat's warm prompt keeps it at most [MemoryTrim]'s grace
     * longer ([IdleUnload]). Returns at once; safe from the main thread.
     */
    fun onTrimMemory() = idleUnload.memoryLow()

    /**
     * Another on-device engine (LiteRT) is about to load and judge the free memory: the loaded model
     * goes first, so the memory that load would be refused for is not the app's own. Not while a
     * chat, helper call or speed test uses it, nor while a chat's prompt is warm.
     */
    suspend fun releaseForOtherEngine() {
        idleUnload.release(IdleUnload.Reason.OTHER_ENGINE)
    }

    /**
     * What [modelId]'s card shows about its load ([LlamaCppLoadFacts]), with the current switches.
     * A model that is not loaded is sized by dry runs of its load, on [Dispatchers.IO]; when they
     * cannot be made the context and memory are unknown. Null when the model is not installed.
     */
    suspend fun loadFacts(modelId: String): LlamaCppLoadFacts? {
        val path = prefs.installedModels(LocalRuntime.LlamaCpp)[modelId] ?: return null
        val maxContext = prefs.contextCap(LocalRuntime.LlamaCpp, modelId)?.maxContext
        val settings = loadSettings()
        return withContext(Dispatchers.IO) {
            loadFactsFor(runtime, path, settings) {
                try {
                    runtime.loadBackends(context.applicationInfo.nativeLibraryDir)
                    runtime.plannedLoad(path, readAvailableRamBytes(), maxContext, settings)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // A native library that failed to load fails with an Error: the card shows
                    // the load as not measured either way.
                    Log.w(TAG, "could not plan a load of $modelId", e)
                    null
                }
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
         * Why a model is not loaded ([ensureLoaded]'s refusal), or null when it may load: its ceiling
         * [cap] says the app was stopped while it loaded at its smallest context
         * (LocalRuntimePreferences.ContextCap.refusesLoad), in words that fit how it was stopped. A
         * ceiling an older build stored never refuses: it carries no such mark.
         */
        internal fun refusalOf(cap: LocalRuntimePreferences.ContextCap?): String? {
            if (cap == null || !cap.refusesLoad) return null
            val where = "Settings → Providers → Local · llama.cpp"
            return when (cap.cause) {
                LocalRuntimePreferences.ContextCap.Cause.CRASH ->
                    "The app crashed while this model was loading at its smallest context, so it is not " +
                        "loaded again. Pick another model, or tap Load anyway on its banner in $where to " +
                        "try it again."
                else ->
                    "Android stopped the app for memory while this model was loading at its smallest " +
                        "context, so it is not loaded again. Close other apps or pick a smaller model, then " +
                        "tap Load anyway on its banner in $where."
            }
        }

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
         * real load. [settings] are the owner's switches: a model loaded with others loads again
         * with these, so a switch changed in Settings applies at the next turn.
         *
         * [refusal]: why this model is not loaded ([refusalOf]): the app was stopped while it loaded
         * at its smallest context. A real load is then refused with [ModelTooLargeException] and
         * that message before anything is read, and the model loaded now stays. Without that, every later turn loaded it at the same size and could be
         * stopped the same way.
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
            settings: LlamaCppLoadSettings = LlamaCppLoadSettings(),
            refusal: String? = null,
            onPlanned: (ContextPlan) -> Unit = {},
            onLoadProgress: (Float) -> Unit = {},
        ) {
            if (loadedPath.get() == path && runtime.loadedSettings == settings) {
                runtime.replan(tools, systemPromptBytes, replyTokens)
                return
            }
            if (refusal != null) throw ModelTooLargeException(refusal)
            loadedPath.set(null)
            runtime.load(
                path = path,
                tools = tools,
                systemPromptBytes = systemPromptBytes,
                availableRamBytes = availableRamBytes,
                maxContext = maxContext,
                replyTokens = replyTokens,
                settings = settings,
                onPlanned = onPlanned,
                onLoadProgress = onLoadProgress,
            )
            loadedPath.set(path)
        }

        /**
         * [load], then [run], and [disarm] however either ended. A load cancelled after the native
         * load armed the load guard shows its cancel only once the blocking load has returned, so
         * a disarm that wrapped only [run] left the marker armed, and a later death of the process
         * read as a crash while loading.
         */
        internal suspend fun <T> loadThenRun(load: suspend () -> Unit, disarm: () -> Unit, run: suspend () -> T): T =
            try {
                load()
                run()
            } finally {
                disarm()
            }

        /**
         * Deletes the model at [path] (null: not installed) through [delete], under [loadMutex]:
         * refused with [ChatInProgressException] while a chat runs on [runtime], since it may be
         * using the model or waiting to load it. The model is unloaded first when it is the one
         * loaded: a file installed again under its name would otherwise go on serving the old
         * weights, and its speeds and flags are forgotten with no generation left to write them back.
         * Its saved prompt starts go with it ([PromptStarts.forget]): nothing could ever load them
         * again, and they would hold the starts' room until others pushed them out.
         */
        internal suspend fun deleteUnder(
            runtime: LlamaCppRuntime,
            loadedPath: AtomicReference<String?>,
            loadMutex: Mutex,
            path: String?,
            delete: suspend () -> Unit,
        ) {
            if (runtime.chatInFlight()) throw ChatInProgressException()
            loadMutex.withLock {
                if (runtime.chatInFlight()) throw ChatInProgressException()
                // Off the caller's thread: freeing gigabytes of weights and deleting the file take a while.
                withContext(Dispatchers.IO) {
                    if (path != null && (loadedPath.get() == path || runtime.loadedModelPath == path)) {
                        loadedPath.set(null)
                        runtime.unload()
                    }
                    delete()
                    if (path != null) runtime.forgetSavedStarts(path)
                }
            }
        }

        /**
         * Saved prompt starts turned [on] or off on [runtime]. At once for a generation under way,
         * which asks right before it loads or saves one ([LlamaCppRuntime.savedStartsAllowed]). Off,
         * the saved ones are deleted under [loadMutex], once no chat, helper or speed test runs: one
         * that was writing a start as the switch went off has finished by then, and its file goes too.
         */
        internal suspend fun switchSavedStarts(runtime: LlamaCppRuntime, loadMutex: Mutex, on: Boolean) {
            runtime.savedStartsAllowed = on
            if (!on) {
                loadMutex.withLock { withContext(Dispatchers.IO) { runtime.clearSavedStarts() } }
            }
        }

        /** The prompt a speed test reads, in tokens, about: enough that the fixed costs of a read
         *  are a small part of its time. */
        internal const val SPEED_TEST_PROMPT_TOKENS = 512

        /** The reply a speed test writes, in tokens. */
        internal const val SPEED_TEST_REPLY_TOKENS = 64

        /** The text a speed test's prompt repeats until it is [SPEED_TEST_PROMPT_TOKENS] long. */
        private const val SPEED_TEST_PASSAGE =
            "A lighthouse keeper writes down the weather every morning: the wind, the height of the " +
                "waves, the ships that passed in the night and the colour of the sky at dawn. Over the " +
                "years the notebooks fill a whole shelf, and a visitor who reads them can follow the " +
                "seasons as they turn, the storms that came early and the calm weeks of late summer."

        /** A speed test's request with [copies] of the passage after [opening]: no tools, and greedy
         *  sampling for [SPEED_TEST_REPLY_TOKENS]. */
        private fun speedTestRequest(opening: String, copies: Int): String =
            ChatRequestMapper.toRequestJson(
                messages = listOf(
                    UIMessage.user(
                        opening + "\n\n" + List(copies) { SPEED_TEST_PASSAGE }.joinToString("\n\n") +
                            "\n\nRetell these notes in your own words.",
                    ),
                ),
                tools = emptyList(),
                temperature = 0f,
                topK = 1,
                replyTokens = SPEED_TEST_REPLY_TOKENS,
            )

        /**
         * The applied template a speed test reads: [opening], then as many copies of the passage as
         * bring the prompt to about [SPEED_TEST_PROMPT_TOKENS] tokens in the loaded model's own
         * tokens, found from the counts of one copy and of two.
         */
        internal fun speedTestPrompt(runtime: LlamaCppRuntime, opening: String): String {
            val one = runtime.applyTemplate(speedTestRequest(opening, 1))
            val two = runtime.applyTemplate(speedTestRequest(opening, 2))
            val oneTokens = promptTokensOf(one) ?: return two
            val twoTokens = promptTokensOf(two) ?: return two
            val perCopy = (twoTokens - oneTokens).coerceAtLeast(1)
            val fixed = oneTokens - perCopy
            val copies = ((SPEED_TEST_PROMPT_TOKENS - fixed + perCopy / 2) / perCopy).coerceIn(1, MAX_SPEED_TEST_COPIES)
            return when (copies) {
                1 -> one
                2 -> two
                else -> runtime.applyTemplate(speedTestRequest(opening, copies))
            }
        }

        /** No speed test repeats the passage more often, whatever a model's tokens. */
        private const val MAX_SPEED_TEST_COPIES = 32

        /**
         * Runs a speed test on the model [runtime] has loaded ([speedTestPrompt]) as a helper's
         * generation, not a chat's, and returns what it cost. [onFirstPiece] runs at its first token.
         * Cancelling the caller stops the generation; one a Stop kept from starting throws
         * [CancellationException].
         */
        internal suspend fun runSpeedTest(
            runtime: LlamaCppRuntime,
            opening: String,
            onFirstPiece: () -> Unit = {},
        ): GenerationStats {
            // Templating renders and tokenizes the prompt up to three times: off the caller's thread.
            val applied = withContext(Dispatchers.IO) { speedTestPrompt(runtime, opening) }
            val generation = runtime.newGeneration()
            var stats: GenerationStats? = null
            coroutineScope {
                val work = async(Dispatchers.IO) {
                    var first = true
                    runtime.generate(applied, SPEED_TEST_REPLY_TOKENS, generation, chat = false, onStats = { stats = it }) {
                        if (first) {
                            first = false
                            onFirstPiece()
                        }
                        true
                    }
                }
                try {
                    work.await()
                } catch (e: CancellationException) {
                    // The generation blocks its thread: only a Stop ends it early.
                    runtime.cancelGeneration(generation)
                    throw e
                }
            }
            return stats ?: throw CancellationException("the speed test was stopped before it started")
        }

        /**
         * A speed test under the provider's [loadMutex], so it never runs beside a chat's load and
         * generation: refused with [ChatInProgressException] while a chat runs on [runtime], also
         * when one came while the lock was waited for or while the model loaded. [load] makes sure
         * the model is loaded, then [runSpeedTest] runs; [onEnd] runs however either ended
         * ([loadThenRun]). Returns what it cost and the milliseconds of it that were neither
         * reading nor writing.
         */
        internal suspend fun speedTestUnder(
            runtime: LlamaCppRuntime,
            loadMutex: Mutex,
            load: suspend () -> Unit,
            opening: String,
            onFirstPiece: () -> Unit = {},
            onEnd: () -> Unit = {},
        ): Pair<GenerationStats, Long> {
            if (runtime.chatInFlight()) throw ChatInProgressException()
            return loadMutex.withLock {
                if (runtime.chatInFlight()) throw ChatInProgressException()
                loadThenRun(load, onEnd) {
                    // A chat that started during the load waits for this lock: it goes first.
                    if (runtime.chatInFlight()) throw ChatInProgressException()
                    val startedNs = System.nanoTime()
                    val spent = runSpeedTest(runtime, opening, onFirstPiece)
                    val wallMs = (System.nanoTime() - startedNs) / 1_000_000
                    spent to (wallMs - spent.promptMs - spent.decodeMs).coerceAtLeast(0L)
                }
            }
        }

        /** [stats] as a speed test's result: the tokens read and written, and how fast. */
        internal fun speedOf(stats: GenerationStats): SpeedTestResult {
            val read = (stats.promptTokens - stats.reusedTokens).coerceAtLeast(0)
            return SpeedTestResult(
                promptTokens = read,
                promptTokensPerSecond = perSecond(read, stats.promptMs),
                replyTokens = stats.decodedTokens,
                replyTokensPerSecond = perSecond(stats.decodedTokens, stats.decodeMs),
            )
        }

        private fun perSecond(tokens: Int, ms: Long): Double = if (ms > 0) tokens * 1_000.0 / ms else 0.0

        /**
         * [LlamaCppLoadFacts] for the GGUF at [path] with [settings]: the loaded plan when [runtime]
         * has that file loaded with those switches, otherwise [plan], the plan a load would make now.
         */
        internal fun loadFactsFor(
            runtime: LlamaCppRuntime,
            path: String,
            settings: LlamaCppLoadSettings,
            plan: () -> ContextPlan?,
        ): LlamaCppLoadFacts {
            val loaded = runtime.loadedModelPath == path && runtime.loadedSettings == settings
            val chosen = if (loaded) runtime.loadedPlan() else plan()
            return LlamaCppLoadFacts(
                contextTokens = chosen?.nCtx,
                residentBytes = chosen?.residentBytes,
                loaded = loaded,
                threads = (if (loaded) runtime.loadedThreads else null) ?: LlamaCppRuntime.defaultThreads(),
                onFastCores = runtime.onFastCores(settings),
                accelerator = runtime.acceleratorFor(settings),
            )
        }

        /**
         * [generateText]'s logic, given a [runtime] that already has the right model loaded
         * (see [ensureLoaded]). Every chunk [streamFromLoadedModel] emits carries an
         * incremental delta, not the full message, so the pieces are summed here rather than
         * just keeping the last one - mirrors LiteRtProvider.generateText. Kept as a function
         * of an explicit [runtime] parameter for the same testability reason as
         * [streamFromLoadedModel]. [chat] is false for a helper's call (see [isChatTurn]), and
         * [savedStarts] is the owner's switch for a chat's saved prompt starts.
         */
        internal suspend fun generateFromLoadedModel(
            runtime: LlamaCppRuntime,
            messages: List<UIMessage>,
            params: TextGenerationParams,
            onFirstPiece: () -> Unit = {},
            chat: Boolean = false,
            savedStarts: Boolean = false,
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
                savedStarts = savedStarts,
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
         * back tokens included. [chat] marks a chat's generation (see [LlamaCppRuntime.holdsChat]),
         * which starts from its prompt's saved start, or saves it, while [savedStarts] is on
         * ([PromptStarts]).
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
         *
         * A parse llama.cpp fails (text the template's format does not match, which small models
         * write) never fails the reply: a streaming parse that fails sends nothing that time, and a
         * final one that fails falls back to the last streaming parse that worked, else to the
         * whole text as the answer ([finalParseOf]). [onParseFailure] hears it, once each.
         */
        internal fun streamFromLoadedModel(
            runtime: LlamaCppRuntime,
            messages: List<UIMessage>,
            params: TextGenerationParams,
            onFirstPiece: () -> Unit = {},
            onActivity: () -> Unit = {},
            chat: Boolean = false,
            savedStarts: Boolean = false,
            onCost: (GenerationCost) -> Unit = {},
            lastFit: HistoryFit? = null,
            onFit: (HistoryFit?) -> Unit = {},
            clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
            onParseFailure: (String, Throwable) -> Unit = { message, e -> Log.w(TAG, message, e) },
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
                        // Where the start every chat shares ends: a chat's prompt is checkpointed
                        // there and its start saved. A helper pays nothing for finding it.
                        sharedStart = chat,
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
            // The last streaming parse that worked, and how much of the reply it read: what the
            // final parse falls back to.
            var lastGoodPartial: String? = null
            var lastGoodChars = 0
            var partialParseFailed = false
            val worker = launch(Dispatchers.IO) {
                try {
                    var stats: GenerationStats? = null
                    val stop = runtime.generate(
                        appliedTemplateJson,
                        replyTokens,
                        generation,
                        chat = chat,
                        savedStarts = savedStarts,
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
                            val finalParsed = finalParseOf(parser, accumulated.toString(), lastGoodPartial, lastGoodChars, onParseFailure)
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
                            val read = accumulated.toString()
                            val parsed = try {
                                parser.parse(read, true)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: RuntimeException) {
                                if (!partialParseFailed) {
                                    partialParseFailed = true
                                    onParseFailure("a streaming parse of the reply failed; streaming goes on", e)
                                }
                                null
                            }
                            // Counted from the parse's end, and longer after a slow parse.
                            val parsedMs = clockMs()
                            nextParseAtMs = parsedMs + maxOf(PARSE_INTERVAL_MS, (parsedMs - now) * PARSE_COST_SPACING)
                            if (parsed == null) {
                                !isClosedForSend
                            } else {
                                lastGoodPartial = parsed
                                lastGoodChars = read.length
                                sendDelta(tracker.consume(parsed, isPartial = true), false)
                            }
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
                                // A saved start's load or save is not a turn's usual cost.
                                fixedCostMs = (wallMs - spent.promptMs - spent.decodeMs - spent.startMs).coerceAtLeast(0L),
                                threads = runtime.loadedThreads,
                                accelerator = runtime.loadedSettings?.let(runtime::acceleratorFor) ?: LlamaCppRuntime.ACCELERATOR,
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

        /**
         * The final parse of a reply's whole [text] with [parser]. llama.cpp fails one the
         * template's format does not match ("The model produced output that does not match the
         * expected ... format"), which a small model's malformed tool call is; that threw away the
         * whole turn, minutes of it, and the retry ran it all again. Then: [lastGoodPartial], the
         * last streaming parse that worked, which is what the reply showed so far (a tool call in
         * it whose arguments never finished is still handed on, and fails loudly where it runs),
         * with what the reply wrote after the [lastGoodChars] that parse read added to its answer
         * as plain text; else the whole text as the answer. [onFailure] hears why.
         */
        internal fun finalParseOf(
            parser: ReplyParser,
            text: String,
            lastGoodPartial: String?,
            lastGoodChars: Int,
            onFailure: (String, Throwable) -> Unit,
        ): String =
            try {
                parser.parse(text, false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                onFailure(
                    "the final parse of the reply failed; it keeps " +
                        (if (lastGoodPartial != null) "its last streaming parse" else "its text as the answer"),
                    e,
                )
                if (lastGoodPartial == null) {
                    JSONObject().put("role", "assistant").put("content", text).toString()
                } else {
                    withTail(lastGoodPartial, text.substring(lastGoodChars.coerceIn(0, text.length)))
                }
            }

        /** [parsed] with [tail] added to the end of its answer; unchanged for no tail. */
        private fun withTail(parsed: String, tail: String): String {
            if (tail.isEmpty()) return parsed
            val message = JSONObject(parsed)
            val content = if (message.isNull("content")) "" else message.optString("content", "")
            return message.put("content", content + tail).toString()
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
         * says [path] is loaded with [settings], otherwise the plan a load with them would make now
         * ([LlamaCppRuntime.plannedContextTokens]); [availableRamBytes] is read only for that.
         */
        internal fun contextTokensFor(
            runtime: LlamaCppRuntime,
            loadedPath: AtomicReference<String?>,
            path: String,
            availableRamBytes: () -> Long,
            maxContext: Int?,
            settings: LlamaCppLoadSettings = LlamaCppLoadSettings(),
        ): Int? {
            if (loadedPath.get() == path && runtime.loadedSettings == settings) {
                runtime.loadedContextTokens()?.let { return it }
            }
            return runtime.plannedContextTokens(path, availableRamBytes(), maxContext, settings)
        }
    }
}
