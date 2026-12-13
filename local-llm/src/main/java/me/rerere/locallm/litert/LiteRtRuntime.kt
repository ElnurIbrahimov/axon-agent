package me.rerere.locallm.litert

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Capabilities
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ToolProvider
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.locallm.BuildConfig
import me.rerere.locallm.GpuCrashMarker
import me.rerere.locallm.GpuInitFailure
import me.rerere.locallm.LocalModelTooLargeException
import me.rerere.locallm.MemoryTrim
import me.rerere.locallm.MemoryGuard
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Role labels used in [Turn] signatures. Kept as plain strings so [turnSignature] is a
 *  pure function the provider and the runtime can both call without sharing an enum. */
const val ROLE_USER = "user"
const val ROLE_ASSISTANT = "assistant"

/**
 * Stable, content-derived signature for one conversation turn. Used to decide whether the
 * warm [Conversation]'s KV cache can be reused (see [planTurns]). Length + hashCode keeps
 * the collision rate negligible; a collision would only cause a (correct) cold reload, never
 * wrong output.
 */
fun turnSignature(role: String, text: String): String = "$role|${text.length}|${text.hashCode()}"

/**
 * One rendered conversation turn handed from [LiteRtProvider] to [LiteRtRuntime].
 *
 * [rawText] is the turn's content WITHOUT any "User:/Assistant:" markers — when this turn is
 * the single new turn appended to a warm Conversation, [rawText] is sent as-is and the SDK's
 * chat template applies the role wrapping (the same path Gallery uses). The marker-prefixed
 * cold blob is built separately by the provider for the rebuild-from-scratch path.
 *
 * [signatureText] is what the turn is signed by. It defaults to [rawText]; the provider passes
 * a user turn's text without the per-request `<context>` block, which moves to the newest user
 * turn every request and would otherwise make the previous one look edited.
 */
data class Turn(val role: String, val rawText: String, val signatureText: String = rawText) {
    val signature: String get() = turnSignature(role, signatureText)
}

/**
 * One tool call the model asked for, lifted out of the SDK's `ToolCall` so callers do not
 * have to depend on litertlm types. [argumentsJson] is the arguments object serialised back
 * to a JSON string, matching the `input` field of `UIMessagePart.Tool`.
 */
data class RuntimeToolCall(val name: String, val argumentsJson: String)

/**
 * What [LiteRtRuntime.streamTurns] emits.
 *
 * The runtime disables the SDK's automatic tool calling, so a turn can end either with
 * generated text, with tool calls the host must execute, or with both. Tool calls are
 * surfaced rather than run here so the host can apply approval and the HARDLINE floor.
 */
sealed interface StreamEvent {
    /** The **cumulative** response so far, not a delta, same contract the SDK's
     *  `MessageCallback` uses. Downstream computes deltas itself. */
    data class Delta(val cumulative: String) : StreamEvent

    /** Tool calls the model emitted this turn, in the order the model produced them. */
    data class ToolCalls(val calls: List<RuntimeToolCall>) : StreamEvent
}

/**
 * Outcome of [planTurns]: whether the live [Conversation]'s KV cache can be reused.
 */
sealed interface TurnPlan {
    /** Reuse the warm Conversation; send only `history[sendFromIndex]` (guaranteed exactly
     *  one new turn). The KV cache already holds every turn before [sendFromIndex]. */
    data class Warm(val sendFromIndex: Int) : TurnPlan

    /** Recreate the Conversation (clearing the KV cache) and send the full cold blob. */
    data object Cold : TurnPlan
}

/**
 * Thrown when a `.litertlm` model file is structurally broken in a way that retrying
 * with a different accelerator won't fix (e.g. corrupt tokenizer data, invalid magic
 * number, schema mismatch). Callers should treat [modelPath] as permanently unloadable,
 * delete the file from disk, and remove it from the provider's models list.
 */
class LiteRtModelCorruptException(
    val modelPath: String,
    cause: Throwable,
) : RuntimeException(
    "LiteRT model file appears corrupt or incompatible: ${cause.message}",
    cause,
)

/**
 * Thrown when engine init fails specifically inside the vision executor — the model file
 * itself is fine, but this device's GPU vision pipeline cannot be initialised. The
 * canonical signature is an error message containing `vision_litert_compiled_model_executor`
 * (the SDK's per-modality executor that fails when `CreateSharedMemoryManager` is
 * unimplemented in the OpenGL fallback path — upstream LiteRT-LM #2292, hitting Adreno
 * 7xx + OEM ROMs that block `libvndksupport.so` discovery).
 *
 * The runtime self-recovers by retrying with `supportImage=false` (text-only) once. The
 * provider catches this and persists the per-model decision so subsequent loads skip
 * the doomed GPU vision attempt entirely. Multimodal models still load — they just
 * cannot accept images on this device.
 */
class LiteRtVisionUnavailableException(
    val modelPath: String,
    cause: Throwable,
) : RuntimeException(
    "LiteRT vision encoder failed to initialise on this device's GPU: ${cause.message}",
    cause,
)

/**
 * Wraps Google's LiteRT-LM runtime (`com.google.ai.edge.litertlm:litertlm-android`, version
 * pinned in the version catalog) for on-device inference of `.litertlm` model files.
 *
 * # Why this rewrite (vs. the simpler v22A original)
 *
 * The original implementation made three SDK-misuse mistakes Gallery's
 * `LlmChatModelHelper` does NOT make. Each was silently broken on production devices:
 *
 *   1. **Skipped `engine.initialize()`.** `Engine(config)` returns a partially-constructed
 *      handle; only `initialize()` actually loads tokenizer, KV cache, and weights into the
 *      backend.
 *   2. **Did not pass `EngineConfig.maxNumTokens`.** The SDK falls back to an internal default
 *      (~16) when `maxNumTokens` is null, so users saw "I" then nothing.
 *   3. **Inlined the system prompt as `User: …\nAssistant: …` plain text.** The LiteRT-LM
 *      runtime ships per-model chat templates; without `systemInstruction` going through the
 *      template engine, Qwen2.5 (and any chat-tuned model) emits gibberish.
 *
 * # KV-cache reuse across turns (the perf rewrite)
 *
 * The original recreated the [Conversation] on every [ensureLoaded] call, so every turn
 * re-prefilled the ENTIRE conversation history from a cold KV cache — turn N paid for
 * turns 1..N every time. Gallery instead keeps ONE Conversation alive and sends only the
 * new user message each turn, so the KV cache stays warm and each turn prefills only its
 * own new tokens.
 *
 * This runtime now does the same. The Conversation is kept across turns when the
 * (model, accelerator, sampler, system instruction) tuple is unchanged. [streamTurns]
 * compares the caller's full turn list against [LoadedModel.processed] (the signatures the
 * live Conversation has already consumed): a clean single-turn append reuses the warm KV
 * cache; anything else (a new chat, an edited/regenerated turn, a tool round-trip, a config
 * change) falls back to recreating the Conversation and re-sending the full history. The
 * cold path is always correct — the warm path is purely an optimisation, and a signature
 * mismatch can only cost a cold reload, never produce wrong output.
 *
 * # Concurrency
 *
 * A single [mutex] serialises all access. The mutex is held for the full duration of each
 * inference, so [LoadedModel.processed] is only ever touched by one coroutine at a time.
 */
class LiteRtRuntime(
    private val context: Context,
    /**
     * Runs before [ensureLoaded] builds an engine for a file not loaded now, before the memory gate
     * reads what is free: the app's other on-device engine (llama.cpp) gives its model's memory back
     * there, so a load is never refused for memory the app itself holds.
     */
    private val beforeEngineLoad: suspend () -> Unit = {},
) {

    private val mutex = Mutex()

    @Volatile
    private var loaded: LoadedModel? = null

    // ---- GPU fallback and the durable crash guard ----
    //
    // A GPU delegate that faults takes the whole process down with it: no exception reaches
    // Kotlin, so the CPU retry in [ensureLoaded] never runs. The only thing that outlives a
    // SIGSEGV is a file, so a marker is armed before native work on the GPU (an engine load, a
    // conversation rebuild, a turn) and disarmed when that work returns: the end of the load,
    // or the end of the turn however it ended (done, error, Stop). A marker still on disk at the
    // next launch is judged there by how the process ended; only a native crash counts against
    // the GPU (see GpuFallbackState). The key carries the runtime version and the model file.
    private val gpu = GpuFallbackState(
        store = SharedPrefsCrashMarkerStore(context),
        pid = { Process.myPid() },
    )

    private fun crashMarkerKey(modelPath: String, accel: String): String =
        "${BuildConfig.LITERTLM_SDK_VERSION}|$accel|${File(modelPath).name}"

    /** Arm the crash marker before native work, unless that work runs on the CPU. */
    private fun armFor(modelPath: String, accel: String) {
        if (accel != "CPU") gpu.arm(crashMarkerKey(modelPath, accel))
    }

    /**
     * "Try GPU again": forget this process's CPU fallback after a failed GPU start and every
     * crash marker on disk. The next load asks for the GPU (unless the CPU is chosen or
     * inferred) and rebuilds the engine for it.
     */
    fun resetGpuFallback() = gpu.reset()

    /**
     * The processor ("GPU" or "CPU") the next [ensureLoaded] of [modelPath] asks the engine for,
     * decided as it decides: the CPU when [forceCpu], after a failed GPU start in this process,
     * or while an earlier process's death in GPU work on this model awaits the launch sweep;
     * otherwise the GPU. A GPU that then fails to start still lands the load on the CPU.
     */
    fun acceleratorFor(modelPath: String, forceCpu: Boolean): String =
        gpu.acceleratorFor(forceCpu) { accel -> crashMarkerKey(modelPath, accel) }

    /** Crash markers earlier processes left on disk, for the app's launch sweep to judge. */
    fun crashMarkersFromEarlierProcesses(): List<GpuCrashMarker> = gpu.markersFromEarlierProcesses()

    /** Drop markers the launch sweep has judged. */
    fun clearCrashMarkers(markers: Collection<GpuCrashMarker>) = gpu.clear(markers.map { it.key })

    // ---- Chat hold ----
    //
    // The app keeps helper calls (titles, summaries) off this runtime while it serves a chat. A
    // helper's prompt would replace the chat's turns in the KV cache, so the next chat turn would
    // read the whole chat again, or it would land between the chat's engine load and its turn.
    private val chatHold = ChatHold()

    /**
     * True while a chat request runs here, from the provider's start (the engine load included)
     * to its end, or while the loaded Conversation's KV cache holds a chat's turns that the next
     * chat turn would reuse. A chat is a request through [LiteRtProvider.streamText], or through
     * [LiteRtProvider.generateText] with a session id (a chat with streaming off); a helper's call
     * carries none and never holds it. Takes no lock, so it is safe to ask from any thread.
     */
    fun holdsChat(): Boolean = chatHold.holds()

    /** The provider brackets every chat request with [chatStarted] and [chatEnded]. */
    internal fun chatStarted() = chatHold.chatStarted()

    internal fun chatEnded() = chatHold.chatEnded()

    /** Last-known telemetry from [streamTurns]. Read by [LiteRtProvider] after each stream
     *  completes so the rolling perf samples can be persisted. Cleared on engine teardown. */
    @Volatile
    var lastTelemetry: StreamTelemetry? = null
        private set

    /**
     * Per-stream timing + token counts. `prefillTps` = input tokens / time from
     * `sendMessageAsync` to first `onMessage`; `decodeTps` = output tokens / time from
     * first onMessage to onDone. Token counts are character-based estimates (cumulative
     * String.length divided by ~4 chars/token) because the SDK does not surface a per-call
     * tokenizer counter — accurate within ~10% for English text, less for CJK.
     *
     * [outputCharCount] covers the reply's text and its tool calls. [warm] says the turn sent only
     * its new message to a conversation that held the rest; [setupMs] is the turn's work before
     * that send (a conversation rebuilt, images encoded). [tokensBefore] and [tokensAfter] are what
     * the conversation's KV cache held before the send and after the reply, as the engine counts
     * them (prefill plus decode; a rebuilt conversation starts at 0); null when it could not say.
     */
    data class StreamTelemetry(
        val prefillMs: Long,
        val decodeMs: Long,
        val inputCharCount: Int,
        val outputCharCount: Int,
        val specDecodingEngaged: Boolean,
        val warm: Boolean = false,
        val setupMs: Long = 0L,
        val tokensBefore: Int? = null,
        val tokensAfter: Int? = null,
    ) {
        val prefillTps: Double = if (prefillMs > 0)
            (inputCharCount.toDouble() / CHARS_PER_TOKEN) * 1000.0 / prefillMs else 0.0
        val decodeTps: Double = if (decodeMs > 0)
            (outputCharCount.toDouble() / CHARS_PER_TOKEN) * 1000.0 / decodeMs else 0.0

        companion object {
            /** Conservative estimate. Underestimates speed for English (true rate ~3.5
             *  chars/token) and overestimates for CJK (~1.5 chars/token), but consistent
             *  enough for relative speed comparisons across runs on the same model. */
            const val CHARS_PER_TOKEN: Int = 4
        }
    }

    // ---- Idle teardown ----
    //
    // The Engine + Conversation pin ~2-4 GB of native heap for the loaded model.
    // Keeping them warm is great for response latency on consecutive turns but expensive
    // for an app the user has wandered away from. After [idleTeardownDelayMs] of no
    // [streamTurns] activity, close the engine. Next request re-loads cold (10-60 s on
    // CPU). Configurable per-runtime via [setIdleTeardownDelayMs]; pass 0 to disable.

    @Volatile
    private var idleTeardownDelayMs: Long = TimeUnit.MINUTES.toMillis(15)

    @Volatile
    private var idleTeardownJob: kotlinx.coroutines.Job? = null

    private val idleScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
    )

    /** Set the idle window. 0 disables the watchdog (engine stays warm until manually
     *  closed). Negative values are clamped to 0. Honored on the next idle event. */
    fun setIdleTeardownDelayMs(ms: Long) {
        idleTeardownDelayMs = ms.coerceAtLeast(0L)
        // If a teardown was scheduled with the old delay, re-arm with the new one.
        armIdleTeardown()
    }

    /** Cancel any pending teardown and schedule a fresh one at the current delay. Called
     *  from the streamTurns finally so a new turn always resets the clock. */
    private fun armIdleTeardown() {
        idleTeardownJob?.cancel()
        val delay = idleTeardownDelayMs
        if (delay <= 0L || loaded == null) return
        idleTeardownJob = idleScope.launch {
            kotlinx.coroutines.delay(delay)
            mutex.withLock {
                val current = loaded ?: return@withLock
                val sinceLastUseMs = android.os.SystemClock.elapsedRealtime() - current.lastUseAtMs
                if (sinceLastUseMs >= delay) {
                    android.util.Log.i(
                        "LiteRtRuntime",
                        "armIdleTeardown: idle ${sinceLastUseMs}ms >= ${delay}ms; closing engine",
                    )
                    closeLocked(current)
                }
            }
        }
    }

    /** Closes [current], the loaded engine and its conversation. Under [mutex]. */
    private fun closeLocked(current: LoadedModel) {
        try { current.conversation.close() } catch (_: Throwable) {}
        try { current.engine.close() } catch (_: Throwable) {}
        loaded = null
        chatHold.turnsLost()
        lastTelemetry = null
    }

    /** Requests under way through [LiteRtProvider], helpers' included ([requestStarted]). */
    private val requestsInFlight = AtomicInteger(0)

    /** A request begins, a helper's too, before its engine load: [closeIfIdle] never closes the
     *  engine between that load and its turn. Pair it with [requestEnded]. */
    internal fun requestStarted() {
        requestsInFlight.incrementAndGet()
    }

    internal fun requestEnded() {
        requestsInFlight.decrementAndGet()
    }

    /** A request is under way ([requestStarted]). */
    internal fun requestInFlight(): Boolean = requestsInFlight.get() > 0

    /**
     * Android asked the app for memory (onTrimMemory at TRIM_MEMORY_BACKGROUND or above; from
     * Android 14 at every switch to another app). With a chat's turns warm in the engine
     * ([holdsChat]), what is left of the idle hold is cut to at most [MemoryTrim.WARM_CHAT_GRACE_MS]:
     * the engine closes then unless a turn ran meanwhile. Otherwise the engine closes now, as the
     * idle teardown would later, unless a request or a load holds the runtime. Returns at once;
     * safe from the main thread.
     */
    fun closeIfIdle() {
        val current = loaded ?: return
        val askedAtMs = android.os.SystemClock.elapsedRealtime()
        if (chatHold.holds()) {
            val remaining = idleTeardownDelayMs - (askedAtMs - current.lastUseAtMs)
            val delayMs = MemoryTrim.releaseDelayMs(holdsChat = true, remainingHoldMs = remaining)
            if (delayMs < remaining) armTrimTeardown(delayMs, notUsedSinceMs = askedAtMs)
            return
        }
        idleScope.launch {
            if (requestsInFlight.get() > 0 || !mutex.tryLock()) return@launch
            try {
                val now = loaded ?: return@launch
                if (requestsInFlight.get() > 0) return@launch
                android.util.Log.i("LiteRtRuntime", "closeIfIdle: Android asked for memory; closing engine")
                idleTeardownJob?.cancel()
                closeLocked(now)
            } finally {
                mutex.unlock()
            }
        }
    }

    /** In place of the idle teardown armed: the engine closes [delayMs] from now, unless a turn
     *  ended after [notUsedSinceMs] or a request is under way. A turn's end arms the full hold again. */
    private fun armTrimTeardown(delayMs: Long, notUsedSinceMs: Long) {
        idleTeardownJob?.cancel()
        idleTeardownJob = idleScope.launch {
            kotlinx.coroutines.delay(delayMs)
            mutex.withLock {
                val current = loaded ?: return@withLock
                if (current.lastUseAtMs > notUsedSinceMs || requestsInFlight.get() > 0) return@withLock
                android.util.Log.i("LiteRtRuntime", "closeIfIdle: a warm chat's grace after Android asked for memory ended; closing engine")
                closeLocked(current)
            }
        }
    }

    /**
     * Snapshot of every config bit that requires Engine teardown. The Engine is the
     * expensive resource (cold-load 10-60s); changing any of these forces a full reload.
     */
    private data class EngineKey(
        val modelPath: String,
        val accelerator: String,
        val maxNumTokens: Int,
        val supportImage: Boolean,
        val supportAudio: Boolean,
        val speculativeDecoding: Boolean,
        /** Per-model vision-backend choice. Mirrors Gallery's `ConfigKeys.VISION_ACCELERATOR`
         *  field. "gpu" / "cpu" / "npu". Default "gpu" matches Gallery's default; null
         *  is reserved for non-multimodal models where supportImage is also false. */
        val visionAccelerator: String,
    )

    /**
     * Snapshot of every config bit that requires only Conversation recreation (cheap) — NOT
     * an Engine reload. When this is unchanged the warm Conversation (and its KV cache) is
     * kept across [ensureLoaded] calls.
     */
    private data class ConversationKey(
        val systemInstructionText: String?,
        val constrainedDecoding: Boolean,
        val topK: Int,
        val topP: Double,
        val temperature: Double,
    )

    /** Everything needed to (re)build a [Conversation] for the cold path without re-deriving
     *  it from scattered call parameters. */
    private data class ConversationSpec(
        val systemInstruction: Contents?,
        val tools: List<ToolProvider>,
        val constrainedDecoding: Boolean,
        val topK: Int,
        val topP: Double,
        val temperature: Double,
    )

    private class LoadedModel(
        val engineKey: EngineKey,
        var conversationKey: ConversationKey,
        var conversationSpec: ConversationSpec,
        val engine: Engine,
        var conversation: Conversation,
        /** Captured from `Capabilities.hasSpeculativeDecodingSupport()` at engine build
         *  time. Persisted so we can surface it on warm-reuse paths too. */
        val fileSupportsSpeculativeDecoding: Boolean,
        /** True iff [engineKey.speculativeDecoding] was true at engine.initialize() time.
         *  Surfaced by [LoadOutcome.speculativeDecodingEngaged]. */
        val speculativeDecodingEngaged: Boolean,
        /** Signatures of the turns the live Conversation's KV cache currently holds, in
         *  order — the caller-supplied history turns plus one synthetic assistant turn for
         *  the response generated last. Cleared whenever the Conversation is recreated. */
        val processed: MutableList<String> = mutableListOf(),
        /** Monotonic timestamp of the last [streamTurns] invocation. The idle-teardown
         *  watchdog ([armIdleTeardown]) uses this to decide whether to close the engine. */
        @Volatile var lastUseAtMs: Long = android.os.SystemClock.elapsedRealtime(),
        /** The tokens the KV cache held after the last finished turn, as the engine counted
         *  them; what the next warm turn reuses. Null when the engine could not say. */
        var heldTokens: Int? = null,
    )

    /**
     * Inspect a raw engine throwable and re-wrap it as [LiteRtModelCorruptException] if the
     * error message indicates a structural file problem that won't be fixed by switching
     * accelerators or retrying. Returns the original throwable unchanged for transient /
     * hardware errors so the GPU→CPU fallback still works.
     */
    private fun classifyEngineError(modelPath: String, t: Throwable): Throwable {
        // Walk the cause chain — the SDK's native exception is typically the innermost
        // cause; surrounding wrappers add their own (less specific) messages.
        val msg = generateSequence<Throwable>(t) { it.cause }
            .map { it.message.orEmpty() }
            .joinToString("\n")
        if (isVisionExecutorError(msg)) {
            return LiteRtVisionUnavailableException(modelPath, t)
        }
        val isCorrupt =
            msg.contains("Invalid magic number", ignoreCase = true) ||
            msg.contains("Failed to decompress", ignoreCase = true) ||
            msg.contains("No KV cache inputs found", ignoreCase = true) ||
            msg.contains("FAILED_PRECONDITION", ignoreCase = true) ||
            (msg.contains("INVALID_ARGUMENT", ignoreCase = true) &&
                (msg.contains("tokenizer", ignoreCase = true) ||
                 msg.contains("Section not found", ignoreCase = true) ||
                 msg.contains("Uncompressed size", ignoreCase = true)))
        return if (isCorrupt) LiteRtModelCorruptException(modelPath, t) else t
    }

    /**
     * Map our internal accelerator label → the SDK's [Backend] sealed-class instance.
     *
     * NPU/TPU both map to `Backend.NPU` with the app's native library dir, matching
     * Gallery's `LlmChatModelHelper.kt`: both labels share the QNN delegate loader path.
     */
    private fun acceleratorToBackend(accel: String): Backend = when (accel) {
        "QNN", "NPU", "TPU" -> Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
        "GPU" -> Backend.GPU()
        else -> Backend.CPU()
    }

    /**
     * Configure the engine + conversation for the next [streamTurns] call.
     *
     * Engine reuse: when every [EngineKey] field matches, the (expensive) Engine is kept.
     * Conversation reuse: when the [ConversationKey] ALSO matches, the warm Conversation —
     * and its KV cache — is kept untouched, so the next [streamTurns] can warm-continue.
     * When only the ConversationKey changed (system instruction / sampler), the Engine is
     * kept but the Conversation is recreated and [LoadedModel.processed] is cleared.
     *
     * When the GPU fails to start (e.g. the OpenCL/OpenGL stack is absent), automatically
     * retries with CPU. The fallback is remembered for this process only, and its reason is
     * reported in [LoadOutcome.gpuFallbackReason].
     *
     * Returns the resolved accelerator label that was actually used.
     */
    @OptIn(ExperimentalApi::class) // ExperimentalFlags.* + Capabilities.hasSpeculativeDecodingSupport
    suspend fun ensureLoaded(
        modelPath: String,
        /** The effective "use the CPU": the user's switch, an inferred GPU crash or the device
         *  default (LocalRuntimePreferences.cpuDecision), never a past run's fallback. */
        forceCpu: Boolean = false,
        maxNumTokens: Int = 4096,
        supportImage: Boolean = false,
        supportAudio: Boolean = false,
        speculativeDecoding: Boolean = false,
        /** "gpu" | "cpu" | "npu". Defaults to "gpu" matching Gallery's
         *  DEFAULT_VISION_ACCELERATOR. Ignored when supportImage = false. */
        visionAccelerator: String = "gpu",
        systemInstructionText: String? = null,
        tools: List<ToolProvider> = emptyList(),
        constrainedDecoding: Boolean = false,
        topK: Int = 64,
        topP: Double = 0.95,
        temperature: Double = 1.0,
        /** Set only after the user's explicit "load anyway"
         *  confirmation; otherwise the memory guard's refusal is a hard error. */
        forceLoadOversized: Boolean = false,
    ): LoadOutcome = mutex.withLock {
        // An engine for another file is about to be built: the other engine's model goes first,
        // before the gate below reads the free memory. It only tries its own lock, so it never
        // waits here on a generation of its own.
        if (asksOtherEngineFirst(loaded?.engineKey?.modelPath, modelPath)) beforeEngineLoad()
        // Hard memory gate with the REAL model file size. Loading
        // a model that does not fit in ~70% of free RAM OOMs the process on the next native
        // allocation (process death, no error envelope). Refuse with an actionable
        // exception; the bypass exists only per-file through the explicit confirmation.
        if (!forceLoadOversized) {
            val modelBytes = java.io.File(modelPath).length()
            when (val decision = MemoryGuard.canLoad(context, modelFileBytes = modelBytes)) {
                is MemoryGuard.Decision.TooLarge -> throw LocalModelTooLargeException(
                    modelFileBytes = decision.modelFileBytes,
                    availMemBytes = decision.availMemBytes,
                    requiredFreeBytes = decision.requiredFreeBytes,
                )
                MemoryGuard.Decision.Ok -> Unit
            }
        }
        // The CPU when it was chosen or inferred, else this process's fallback after a failed
        // GPU start, else the GPU.
        val requestedAccel = gpu.requestedAccelerator(forceCpu)
        // An earlier process died inside GPU work on this model and the launch sweep has not
        // judged it yet (a process started in the background never runs the sweep). Stay on
        // the CPU for this load only; the sweep clears or confirms the marker at the next launch.
        val accel = if (requestedAccel != "CPU" &&
            gpu.armedByEarlierProcess(crashMarkerKey(modelPath, requestedAccel))
        ) {
            android.util.Log.w(
                "LiteRtRuntime",
                "ensureLoaded: an earlier process died during $requestedAccel work on " +
                    "${File(modelPath).name} and has not been checked yet; this load uses the CPU",
            )
            "CPU"
        } else {
            requestedAccel
        }

        // Probe the file for speculative-decoding support BEFORE building the engine.
        val supportsSpeculativeDecoding = try {
            Capabilities(modelPath).use { it.hasSpeculativeDecodingSupport() }
        } catch (_: Throwable) {
            false
        }
        val effectiveSpeculativeDecoding = speculativeDecoding && supportsSpeculativeDecoding

        val desiredEngineKey = EngineKey(
            modelPath = modelPath,
            accelerator = accel,
            maxNumTokens = maxNumTokens,
            supportImage = supportImage,
            supportAudio = supportAudio,
            speculativeDecoding = effectiveSpeculativeDecoding,
            visionAccelerator = visionAccelerator,
        )
        val systemInstruction: Contents? =
            if (!systemInstructionText.isNullOrBlank()) Contents.of(systemInstructionText) else null
        val desiredConversationKey = ConversationKey(
            systemInstructionText = systemInstructionText?.takeIf { it.isNotBlank() },
            constrainedDecoding = constrainedDecoding,
            topK = topK,
            topP = topP,
            temperature = temperature,
        )
        val desiredConversationSpec = ConversationSpec(
            systemInstruction = systemInstruction,
            tools = tools,
            constrainedDecoding = constrainedDecoding,
            topK = topK,
            topP = topP,
            temperature = temperature,
        )

        val current = loaded
        if (current != null && current.engineKey == desiredEngineKey) {
            if (current.conversationKey == desiredConversationKey) {
                // Full reuse — Engine AND Conversation kept. The KV cache (and therefore
                // [processed]) is left intact so the next streamTurns can warm-continue.
                return@withLock LoadOutcome(
                    accelerator = accel,
                    visionEnabled = current.engineKey.supportImage,
                    visionFellBackToTextOnly = false,
                    fileSupportsSpeculativeDecoding = current.fileSupportsSpeculativeDecoding,
                    speculativeDecodingEngaged = current.speculativeDecodingEngaged,
                )
            }
            // Engine kept, Conversation config changed — recreate just the Conversation.
            // The KV cache is gone, so [processed] must be cleared. On the GPU, creating a
            // conversation allocates on the delegate too, so it is guarded like a load.
            chatHold.turnsLost()
            armFor(modelPath, current.engineKey.accelerator)
            try {
                try { current.conversation.close() } catch (_: Throwable) {}
                current.conversation = createConversationWithFlags(
                    engine = current.engine,
                    backend = acceleratorToBackend(current.engineKey.accelerator),
                    spec = desiredConversationSpec,
                )
            } finally {
                gpu.disarm()
            }
            current.conversationKey = desiredConversationKey
            current.conversationSpec = desiredConversationSpec
            current.processed.clear()
            return@withLock LoadOutcome(
                accelerator = accel,
                visionEnabled = current.engineKey.supportImage,
                visionFellBackToTextOnly = false,
                fileSupportsSpeculativeDecoding = current.fileSupportsSpeculativeDecoding,
                speculativeDecodingEngaged = current.speculativeDecodingEngaged,
            )
        }

        // Engine swap path: tear down any prior Engine + Conversation.
        try { current?.conversation?.close() } catch (_: Throwable) {}
        try { current?.engine?.close() } catch (_: Throwable) {}
        loaded = null
        chatHold.turnsLost()

        // Try the requested accelerator first; fall back to CPU if it isn't already CPU.
        // Arm the durable marker first: engine init is one of the places a broken GPU delegate
        // can fault, and such a fault leaves no exception to catch. Getting past this block at
        // all, with an engine or with an error, means the process survived the load.
        armFor(modelPath, accel)
        // Why the GPU did not start, when the load fell back to the CPU.
        var gpuFailure: Throwable? = null
        val loadResult = try {
            val firstAttempt = runCatching {
                tryLoadWithBackend(desiredEngineKey, accel, desiredConversationSpec)
            }
            firstAttempt.getOrElse { firstError ->
                val classified = classifyEngineError(modelPath, firstError)
                // Vision executor failed (typically Adreno 7xx + OEM linker namespace blocking
                // libvndksupport.so → OpenCL discovery fails → OpenGL fallback hits the 0.11
                // `CreateSharedMemoryManager` UNIMPLEMENTED stub; upstream issue #2292). The
                // text path is fine on this device, so retry once with the vision backend off.
                // The provider catches the typed exception we surface after the retry and
                // persists the "vision unavailable" flag so subsequent loads skip the doomed
                // GPU vision attempt entirely.
                if (classified is LiteRtVisionUnavailableException && desiredEngineKey.supportImage) {
                    android.util.Log.w(
                        "LiteRtRuntime",
                        "Vision executor failed on $accel (${firstError.message}); " +
                            "retrying without vision backend (text-only)",
                    )
                    val textOnlyKey = desiredEngineKey.copy(supportImage = false)
                    try {
                        tryLoadWithBackend(textOnlyKey, accel, desiredConversationSpec).also {
                            // The retry succeeded text-only — record this on the LoadedModel
                            // so the provider can see it via the resolved engine key and
                            // persist the per-model decision. We still throw a typed signal
                            // up after the LoadedModel is committed, see below.
                        }
                    } catch (retryError: Throwable) {
                        // Text-only retry ALSO failed → the model just won't load on this
                        // device. Surface the original vision-unavailable error so the
                        // user message names the right root cause.
                        throw classifyEngineError(
                            modelPath,
                            RuntimeException(
                                "LiteRT engine could not load this model even with vision " +
                                    "disabled. Underlying: ${retryError.message}",
                                retryError,
                            )
                        )
                    }
                } else if (accel == "CPU") {
                    throw classifyEngineError(
                        modelPath,
                        RuntimeException(
                            "LiteRT engine could not load this model on this device's GPU OR CPU. " +
                            "This usually means the model file is packaged for a different runtime version. " +
                            "Try a different model from the Gallery allowlist (tap Install default, or " +
                            "paste a litert-community/ HuggingFace URL). " +
                            "Underlying: ${firstError.message}",
                            firstError,
                        )
                    )
                } else {
                    if (classified is LiteRtModelCorruptException) throw classified

                    gpuFailure = firstError
                    android.util.Log.w(
                        "LiteRtRuntime",
                        "Engine init failed on $accel (${firstError.message}); retrying on CPU",
                    )
                    try {
                        tryLoadWithBackend(
                            desiredEngineKey.copy(accelerator = "CPU"),
                            "CPU",
                            desiredConversationSpec,
                        )
                    } catch (cpuError: Throwable) {
                        val cpuClassified = classifyEngineError(modelPath, cpuError)
                        // Vision-side error even on CPU main backend → text-only retry too.
                        if (cpuClassified is LiteRtVisionUnavailableException &&
                            desiredEngineKey.supportImage
                        ) {
                            android.util.Log.w(
                                "LiteRtRuntime",
                                "Vision executor failed on CPU too; retrying without vision backend",
                            )
                            val textOnlyCpuKey = desiredEngineKey
                                .copy(accelerator = "CPU", supportImage = false)
                            try {
                                tryLoadWithBackend(textOnlyCpuKey, "CPU", desiredConversationSpec)
                            } catch (lastError: Throwable) {
                                throw classifyEngineError(
                                    modelPath,
                                    RuntimeException(
                                        "LiteRT engine could not load this model on this device " +
                                            "even with vision disabled. Underlying: ${lastError.message}",
                                        lastError,
                                    )
                                )
                            }
                        } else {
                            throw classifyEngineError(
                                modelPath,
                                RuntimeException(
                                    "LiteRT engine could not load this model on this device's GPU OR CPU. " +
                                    "This usually means the model file is packaged for a different runtime version. " +
                                    "Try a different model from the Gallery allowlist (tap Install default, or " +
                                    "paste a litert-community/ HuggingFace URL). " +
                                    "Underlying: ${cpuError.message}",
                                    cpuError,
                                )
                            )
                        }
                    }
                }
            }
        } finally {
            gpu.disarm()
        }

        // If we fell back to CPU from a non-CPU accelerator, remember it for this process only:
        // the next process tries the GPU again.
        if (loadResult.accelerator != accel) {
            gpu.recordFallback(loadResult.accelerator)
        }

        loaded = LoadedModel(
            engineKey = desiredEngineKey.copy(
                accelerator = loadResult.accelerator,
                supportImage = loadResult.supportImage,
            ),
            conversationKey = desiredConversationKey,
            conversationSpec = desiredConversationSpec,
            engine = loadResult.engine,
            conversation = loadResult.conversation,
            fileSupportsSpeculativeDecoding = supportsSpeculativeDecoding,
            speculativeDecodingEngaged = effectiveSpeculativeDecoding,
        )
        android.util.Log.i(
            "LiteRtRuntime",
            "ensureLoaded: accel=${loadResult.accelerator} visionEnabled=${loadResult.supportImage} " +
                "fileSupportsSpecDecoding=$supportsSpeculativeDecoding " +
                "specDecodingEngaged=$effectiveSpeculativeDecoding",
        )
        LoadOutcome(
            accelerator = loadResult.accelerator,
            visionEnabled = loadResult.supportImage,
            visionFellBackToTextOnly = desiredEngineKey.supportImage && !loadResult.supportImage,
            fileSupportsSpeculativeDecoding = supportsSpeculativeDecoding,
            speculativeDecodingEngaged = effectiveSpeculativeDecoding,
            gpuFallbackReason = gpuFailure?.let { GpuInitFailure.summarize(it.message ?: it.javaClass.simpleName) },
        )
    }

    private class LoadResult(
        val engine: Engine,
        val conversation: Conversation,
        val accelerator: String,
        /** The resolved supportImage value (may differ from the requested value when the
         *  runtime had to fall back to text-only after the vision executor failed). */
        val supportImage: Boolean,
    )

    /**
     * Result returned by [ensureLoaded]. Tells the caller (a) which accelerator the engine
     * ended up on, (b) whether the vision encoder is live or had to be dropped to
     * text-only mode to get the model loaded, and (c) whether speculative decoding was
     * available on the file and engaged for this load. The provider persists
     * [visionFellBackToTextOnly] so future loads skip the doomed GPU vision attempt; the
     * Doctor uses the speculative-decoding fields to surface a regression (file capability
     * vanishing after an SDK bump) visibly.
     */
    data class LoadOutcome(
        val accelerator: String,
        val visionEnabled: Boolean,
        val visionFellBackToTextOnly: Boolean,
        /** True iff `Capabilities.hasSpeculativeDecodingSupport()` returned true for the
         *  model file. */
        val fileSupportsSpeculativeDecoding: Boolean,
        /** True iff the caller requested speculative decoding AND the file supports it
         *  AND the SDK's experimental flag was set during engine init. */
        val speculativeDecodingEngaged: Boolean,
        /** Set when the GPU did not start on this load and the engine fell back to the CPU:
         *  the engine's own first line about why, for the settings status and the Doctor. */
        val gpuFallbackReason: String? = null,
    )

    /**
     * Build + initialize an Engine, then open a Conversation. Throws if either step fails.
     *
     * Mirrors Gallery's `LlmChatModelHelper.initialize()`:
     *   - EngineConfig with explicit `maxNumTokens`
     *   - `cacheDir` only when modelPath sits in `/data/local/tmp`
     *   - the `enableSpeculativeDecoding` flag dance around construct + initialize
     */
    @OptIn(ExperimentalApi::class)
    private suspend fun tryLoadWithBackend(
        engineKey: EngineKey,
        accel: String,
        conversationSpec: ConversationSpec,
    ): LoadResult {
        val backend = acceleratorToBackend(accel)
        // Vision backend MUST be GPU for Gemma 3n; audio backend MUST be CPU (Gallery's
        // mandate). Leave each null when the caller didn't request that modality so the
        // engine doesn't allocate the corresponding executor memory.
        // Vision backend mirrors Gallery's `LlmChatModelHelper`: configurable per model
        // via the visionAccelerator label. GPU is default (Gemma 3n / 4 train with GPU
        // vision); CPU and NPU are valid alternates the SDK accepts.
        val visionBackend: Backend? = if (engineKey.supportImage) {
            when (engineKey.visionAccelerator) {
                "cpu" -> Backend.CPU()
                "npu", "tpu" -> Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
                else -> Backend.GPU()
            }
        } else null
        val audioBackend: Backend? = if (engineKey.supportAudio) Backend.CPU() else null

        // cacheDir: matches Google AI Edge Gallery's LlmChatModelHelper exactly. Only set
        // when the model path is the ADB push debug location (/data/local/tmp). For
        // installed models (filesDir/local-models/...) the SDK does its own cache
        // management internally; passing a non-null cacheDir for those paths diverges
        // from Gallery's reference build with unknown side effects on vision-backend init.
        val engineConfig = EngineConfig(
            modelPath = engineKey.modelPath,
            backend = backend,
            visionBackend = visionBackend,
            audioBackend = audioBackend,
            maxNumTokens = engineKey.maxNumTokens,
            cacheDir = if (engineKey.modelPath.startsWith("/data/local/tmp"))
                context.getExternalFilesDir(null)?.absolutePath
            else null,
        )

        val engine = withContext(Dispatchers.IO) {
            // The flag dance: set BEFORE constructing the Engine, reset AFTER initialize().
            ExperimentalFlags.enableSpeculativeDecoding = engineKey.speculativeDecoding
            val e = try {
                Engine(engineConfig).also { built ->
                    try {
                        built.initialize()
                    } catch (t: Throwable) {
                        // Close the partially-constructed engine to release its native
                        // handle before propagating.
                        try { built.close() } catch (_: Throwable) {}
                        throw t
                    }
                }
            } finally {
                ExperimentalFlags.enableSpeculativeDecoding = false
            }
            e
        }

        val conv = createConversationWithFlags(
            engine = engine,
            backend = backend,
            spec = conversationSpec,
        )
        return LoadResult(engine, conv, accel, engineKey.supportImage)
    }

    /**
     * Build a Conversation with the constrained-decoding flag dance.
     *
     * Sampler choice mirrors Gallery:
     *   - NPU backend → samplerConfig MUST be null.
     *   - GPU/CPU backend → explicit SamplerConfig with the caller's topK/topP/temperature.
     */
    @OptIn(ExperimentalApi::class)
    private fun createConversationWithFlags(
        engine: Engine,
        backend: Backend,
        spec: ConversationSpec,
    ): Conversation {
        ExperimentalFlags.enableConversationConstrainedDecoding = spec.constrainedDecoding
        return try {
            engine.createConversation(
                ConversationConfig(
                    samplerConfig = if (backend is Backend.NPU) {
                        null
                    } else {
                        SamplerConfig(
                            topK = spec.topK,
                            topP = spec.topP,
                            temperature = spec.temperature,
                        )
                    },
                    systemInstruction = spec.systemInstruction,
                    tools = spec.tools,
                    // Surface tool calls instead of dispatching them. The SDK would happily
                    // run them itself, but that path skips the host's approval prompt, the
                    // auto-approve allowlist, the HARDLINE floor, and the per-turn
                    // wall-clock budget. [LiteRtProvider] republishes the calls as ordinary
                    // tool parts so the normal execution path applies.
                    automaticToolCalling = false,
                )
            )
        } finally {
            ExperimentalFlags.enableConversationConstrainedDecoding = false
        }
    }

    /** The tokens [conversation]'s KV cache holds (prefill plus decode), as the engine counts
     *  them; null when it cannot say. */
    private fun tokenCountOf(conversation: Conversation): Int? = countOrNull { conversation.getTokenCount() }

    /** Close + rebuild the live Conversation in place, clearing its KV cache. Caller must
     *  hold [mutex] and must clear [LoadedModel.processed] itself. */
    private fun recreateConversationLocked(instance: LoadedModel) {
        try { instance.conversation.close() } catch (_: Throwable) {}
        instance.conversation = createConversationWithFlags(
            engine = instance.engine,
            backend = acceleratorToBackend(instance.engineKey.accelerator),
            spec = instance.conversationSpec,
        )
    }

    /**
     * Stream one assistant response.
     *
     * [history] is the FULL turn list for the conversation (already trimmed to the model's
     * context budget by the caller). The runtime decides — via [planTurns] — whether the
     * live Conversation's KV cache already holds a prefix of [history]:
     *
     *  - **Warm:** the cache holds everything except exactly one newly-appended turn → send
     *    only that turn's [Turn.rawText]; the SDK's chat template applies role wrapping and
     *    the prior turns are reused from the cache (Gallery's behaviour).
     *  - **Cold:** anything else (first turn, config change, edited/regenerated history,
     *    a tool round-trip, media inputs) → recreate the Conversation and send [coldBlob],
     *    the caller's full marker-formatted render of the history.
     *
     * Each emitted String is the **cumulative** response so far, NOT a delta — same contract
     * as Gallery's `partialResult`. Downstream consumers compute deltas themselves.
     *
     * Caller MUST have called [ensureLoaded] first. The [mutex] is held for the whole
     * inference so two concurrent callers queue up rather than racing the Conversation.
     */
    fun streamTurns(
        history: List<Turn>,
        coldBlob: String,
        images: List<Bitmap> = emptyList(),
        audioClips: List<ByteArray> = emptyList(),
        onThinking: ((String) -> Unit)? = null,
        /** A chat's turn rather than a helper's call: the turns the KV cache keeps afterwards
         *  then count for [holdsChat]. */
        chat: Boolean = false,
        /** Called for every message the engine delivers in this turn, the ones that carry no
         *  text included, so the caller can tell an engine at work from a hung one. */
        onProgress: (() -> Unit)? = null,
        /** Called once the engine finished this turn, with what it cost (also [lastTelemetry]),
         *  before the flow completes. Not called for a turn that failed or was stopped. */
        onTelemetry: ((StreamTelemetry) -> Unit)? = null,
    ): Flow<StreamEvent> = callbackFlow {
        // GPU-boost the inference. Three levers, in order of effectiveness:
        //   1. PerformanceHintManager (API 33+). Opens a hint session for this thread
        //      with a 50ms target — the OS scheduler treats the process as doing
        //      sustained compute and refuses to downclock GPU/CPU like it would for a
        //      productivity app. This is exactly what Android game engines use.
        //   2. THREAD_PRIORITY_URGENT_DISPLAY on the calling thread. LiteRT's native
        //      worker threads inherit nice values from their creator; boosting our
        //      thread propagates a higher scheduling priority into the compute work.
        //   3. (Manifest) game_mode_config.xml declares we accept PERFORMANCE mode,
        //      so OEM game-mode frameworks (Adreno GPP, Mali frame rate control,
        //      Tensor Game Mode) also bump GPU clocks + relax DCVS throttling.
        // All cleaned up in the finally so an idle app doesn't keep the boost.
        val callerTid = Process.myTid()
        val originalPriority = runCatching {
            Process.getThreadPriority(callerTid)
        }.getOrDefault(Process.THREAD_PRIORITY_DEFAULT)
        val hintSession = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val phm = context.getSystemService(PerformanceHintManager::class.java)
                phm?.createHintSession(intArrayOf(callerTid), 50_000_000L)  // 50 ms target
            }.getOrNull()
        } else null
        runCatching {
            Process.setThreadPriority(callerTid, Process.THREAD_PRIORITY_URGENT_DISPLAY)
        }

        try { mutex.withLock {
            val setupStartNs = System.nanoTime()
            val instance = loaded
                ?: throw IllegalStateException("Call ensureLoaded(...) before streamTurns()")

            val hasMedia = images.isNotEmpty() || audioClips.isNotEmpty()
            val historySignatures = history.map { it.signature }
            val plan = planTurns(instance.processed, historySignatures, hasMedia)

            // The other place a broken GPU delegate faults: it can survive engine init and only
            // die once real work reaches it, the cold path's conversation rebuild included, and
            // a fault can come at any token. Armed for the whole turn; its end, however it ends
            // (done, error, Stop), disarms it, so only a process death leaves it on disk.
            armFor(instance.engineKey.modelPath, instance.engineKey.accelerator)
            // Tells a natural end from a cancellation, and keeps a callback that arrives after
            // Stop away from the Conversation state the next turn may already be using.
            val turn = TurnGuard()
            // This turn's telemetry once the engine finished it; the token count is added below.
            val finishedTelemetry = java.util.concurrent.atomic.AtomicReference<StreamTelemetry?>(null)
            val conv = try {
                val inputText: String = when (plan) {
                    is TurnPlan.Warm -> history[plan.sendFromIndex].rawText
                    TurnPlan.Cold -> {
                        // ensureLoaded may have kept a warm Conversation that this turn cannot
                        // reuse (a /new, an edit, a regeneration, a tool round-trip, or media).
                        // Recreate it to clear the KV cache, then send the full history.
                        chatHold.turnsLost()
                        recreateConversationLocked(instance)
                        instance.processed.clear()
                        coldBlob
                    }
                }
                // What the KV cache holds that this turn reuses: what the last finished turn
                // left, on a warm path; nothing in a rebuilt conversation.
                val tokensBefore = if (plan is TurnPlan.Warm) instance.heldTokens else 0

                val started = instance.conversation
                // Build Contents in Gallery's order: images and audio first, text last.
                val contentList = mutableListOf<Content>()
                for (image in images) contentList.add(Content.ImageBytes(image.toPngByteArray()))
                for (clip in audioClips) contentList.add(Content.AudioBytes(clip))
                if (inputText.trim().isNotEmpty()) contentList.add(Content.Text(inputText))

                // Telemetry. We measure character counts as a proxy for token counts (the SDK
                // does not surface a per-call tokenizer counter). The cold-path text input
                // includes the full history + system prompt; the warm path is just the new
                // turn's raw text. Either way `inputText.length` is the prefill character
                // budget for this call.
                val telemetryInputChars = inputText.length
                val callStartedNs = System.nanoTime()
                val setupMs = (callStartedNs - setupStartNs) / 1_000_000L
                var firstMessageNs: Long = 0L
                var lastCumulative = ""
                // How many of the message's tool calls have already been forwarded. The SDK
                // re-delivers the full list on each callback, so forward only the new tail.
                var emittedToolCalls = 0
                // The forwarded calls' names and arguments: written tokens too, with no text.
                var toolCallChars = 0
                started.sendMessageAsync(
                    Contents.of(contentList),
                    object : MessageCallback {
                        override fun onMessage(message: Message) {
                            turn.ifLive { onLiveMessage(message) }
                        }

                        private fun onLiveMessage(message: Message) {
                            onProgress?.invoke()
                            if (firstMessageNs == 0L) firstMessageNs = System.nanoTime()
                            message.channels["thought"]?.let { thinking ->
                                if (thinking.isNotEmpty()) onThinking?.invoke(thinking)
                            }
                            val text = message.toString()
                            if (text.isNotEmpty()) {
                                lastCumulative = text
                                trySend(StreamEvent.Delta(text))
                            }
                            val calls = message.toolCalls
                            if (calls.size > emittedToolCalls) {
                                val fresh = calls.drop(emittedToolCalls).map { call ->
                                    RuntimeToolCall(
                                        name = call.name,
                                        argumentsJson = argumentsToJson(call.arguments),
                                    )
                                }
                                emittedToolCalls = calls.size
                                toolCallChars += fresh.sumOf { it.name.length + it.argumentsJson.length }
                                trySend(StreamEvent.ToolCalls(fresh))
                            }
                        }
                        override fun onDone() {
                            turn.finish {
                                recordFinishedTurn()
                                gpu.disarm()
                            }
                            close()
                        }

                        private fun recordFinishedTurn() {
                            // The Conversation's KV cache now holds [history…] + the assistant
                            // turn just generated. Record that so the NEXT call can warm-continue
                            // if it is a clean single-turn append. Safe only for a live turn: after
                            // Stop the mutex is gone, hence TurnGuard.
                            instance.processed.clear()
                            instance.processed.addAll(historySignatures)
                            instance.processed.add(turnSignature(ROLE_ASSISTANT, lastCumulative))
                            chatHold.turnKept(chat)
                            // Stamp telemetry for the provider to read + persist.
                            val endNs = System.nanoTime()
                            val prefillMs = if (firstMessageNs > 0L)
                                (firstMessageNs - callStartedNs) / 1_000_000L else 0L
                            val decodeMs = if (firstMessageNs > 0L)
                                (endNs - firstMessageNs) / 1_000_000L else 0L
                            val telemetry = StreamTelemetry(
                                prefillMs = prefillMs,
                                decodeMs = decodeMs,
                                inputCharCount = telemetryInputChars,
                                outputCharCount = lastCumulative.length + toolCallChars,
                                specDecodingEngaged = instance.speculativeDecodingEngaged,
                                warm = plan is TurnPlan.Warm,
                                setupMs = setupMs,
                                tokensBefore = tokensBefore,
                            )
                            lastTelemetry = telemetry
                            finishedTelemetry.set(telemetry)
                            instance.lastUseAtMs = android.os.SystemClock.elapsedRealtime()
                        }
                        override fun onError(throwable: Throwable) {
                            turn.finish {
                                // The KV-cache state is now unknown — force the next turn cold.
                                instance.processed.clear()
                                chatHold.turnsLost()
                                instance.lastUseAtMs = android.os.SystemClock.elapsedRealtime()
                                // An error the engine reported is not a crash: the process lives.
                                gpu.disarm()
                            }
                            if (throwable is CancellationException) close() else close(throwable)
                        }
                    },
                    emptyMap(),
                )
                started
            } catch (t: Throwable) {
                // The turn never reached the engine, or the engine refused it in-process:
                // nothing for the next launch to judge.
                gpu.disarm()
                throw t
            }
            awaitClose {
                // Reached either because the SDK finished (the callbacks close the channel
                // above) or because the collector went away first: the user hit stop, or
                // the surface collecting this flow was torn down.
                //
                // In the second case the native generation is STILL RUNNING: it keeps the
                // GPU busy writing into a channel nobody reads, and because the mutex is
                // released as soon as this block returns, the next turn can call
                // sendMessageAsync on a Conversation that has not finished the previous
                // one. Cancel it so stopping actually stops.
                if (turn.abandon()) {
                    android.util.Log.i(
                        "LiteRtRuntime",
                        "stream cancelled before completion; cancelling native generation",
                    )
                    runCatching { conv.cancelProcess() }
                        .onFailure {
                            android.util.Log.w("LiteRtRuntime", "cancelProcess failed", it)
                        }
                    // The KV cache now holds a partial turn, so the next turn must go cold.
                    instance.processed.clear()
                    chatHold.turnsLost()
                    // A Stop (the user's, a closed screen, the thermal guard) is not a crash,
                    // even one that lands while the prompt is still being read.
                    gpu.disarm()
                }
            }
            // Reached when the engine ended the turn (a Stop cancels out of awaitClose above).
            // A finished turn asks the engine what its KV cache holds now: here, between turns
            // and still under the lock, never from the engine's own callbacks.
            finishedTelemetry.get()?.let { finished ->
                val held = tokenCountOf(conv)
                instance.heldTokens = held
                val complete = finished.copy(tokensAfter = held)
                lastTelemetry = complete
                onTelemetry?.invoke(complete)
            }
        } } finally {
            runCatching { hintSession?.close() }
            runCatching { Process.setThreadPriority(callerTid, originalPriority) }
            // Arm (or re-arm) the idle teardown. A new turn cancels the prior schedule and
            // starts a fresh window from now; no turn keeps the existing one ticking.
            armIdleTeardown()
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Cancel the currently-running generation, if any. Safe to call when nothing is
     * generating. Does NOT tear down the Engine or Conversation; the runtime stays warm.
     */
    fun stop() {
        try { loaded?.conversation?.cancelProcess() } catch (_: Throwable) {}
    }

    /**
     * Tear down the currently loaded engine + conversation, if any.
     */
    suspend fun closeIfLoaded() {
        idleTeardownJob?.cancel()
        idleTeardownJob = null
        mutex.withLock {
            try { loaded?.conversation?.close() } catch (_: Throwable) {}
            try { loaded?.engine?.close() } catch (_: Throwable) {}
            loaded = null
            chatHold.turnsLost()
            lastTelemetry = null
        }
    }

    private fun Bitmap.toPngByteArray(): ByteArray {
        val stream = ByteArrayOutputStream()
        this.compress(Bitmap.CompressFormat.PNG, 100, stream)
        return stream.toByteArray()
    }

    companion object {
        /** Whether a load of [modelPath] asks the other engine for its memory first
         *  ([beforeEngineLoad]): not when the engine loaded now ([loadedPath]) is the one it needs. */
        internal fun asksOtherEngineFirst(loadedPath: String?, modelPath: String): Boolean = loadedPath != modelPath

        /** The thread count LiteRT's speed samples are kept under: the engine picks its own
         *  threads (LocalRuntimePreferences.speedSample). */
        const val SPEED_SAMPLE_THREADS = 0

        /**
         * [count], or null when it fails in any way: the count only feeds the usage, read after
         * the reply has streamed, and an SDK error there (an Error included) must not fail that
         * turn; the usage is then estimated. A cancellation still cancels.
         */
        internal fun countOrNull(count: () -> Int): Int? =
            try {
                count()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.w("LiteRtRuntime", "the engine could not count its tokens", e)
                null
            }

        /**
         * Pure decision function: given the signatures the live Conversation has already
         * consumed ([processed]) and the caller's full [historySignatures], decide whether
         * the warm KV cache can be reused. Extracted for unit testing.
         *
         * Warm reuse requires ALL of:
         *  - no media inputs (the warm path sends one turn's text and has nowhere to attach
         *    per-call images/audio onto a prior turn);
         *  - the runtime has prior warm state ([processed] non-empty);
         *  - [processed] is a strict prefix of [historySignatures];
         *  - exactly one turn was appended (a clean continuation — more than one, or a
         *    rewritten earlier turn, goes cold so the full history is re-sent correctly).
         *
         * Any "no" answer is [TurnPlan.Cold], which is always correct — the warm path is
         * purely an optimisation.
         */
        internal fun planTurns(
            processed: List<String>,
            historySignatures: List<String>,
            hasMedia: Boolean,
        ): TurnPlan {
            if (hasMedia) return TurnPlan.Cold
            if (processed.isEmpty()) return TurnPlan.Cold
            if (processed.size >= historySignatures.size) return TurnPlan.Cold
            if (historySignatures.subList(0, processed.size) != processed) return TurnPlan.Cold
            if (historySignatures.size - processed.size != 1) return TurnPlan.Cold
            return TurnPlan.Warm(sendFromIndex = processed.size)
        }

        /**
         * True if the joined cause-chain message text indicates the SDK's vision-modality
         * executor failed at compile / init time. Extracted as a pure function for unit
         * testing. The canonical signature is `vision_litert_compiled_model_executor` (the
         * source file path in the SDK's native stack), but in practice the error can also
         * surface as `vision_litert` truncated, `CreateSharedMemoryManager is not
         * implemented` (the upstream root cause on Adreno 7xx + One UI / OriginOS), or
         * `gpu_backend_opengl.cc` (the file that hosts the stub). Match any of those.
         */
        /**
         * Serialise a `ToolCall`'s argument map to a JSON object string, matching the
         * `input` field of `UIMessagePart.Tool` so the host can parse it exactly like a
         * cloud provider's arguments payload.
         *
         * The SDK decodes arguments into plain Kotlin values (`String`, `Number`,
         * `Boolean`, `List`, `Map`, null) and its own converter is internal, so we walk the
         * structure ourselves. An unrecognised leaf is stringified rather than dropped: a
         * tool receiving a stringly-typed argument can still fail loudly, whereas a missing
         * key looks like the model never supplied it.
         */
        internal fun argumentsToJson(arguments: Map<String, Any?>): String =
            JsonObject(arguments.mapValues { (_, v) -> toJsonElement(v) }).toString()

        private fun toJsonElement(value: Any?): JsonElement = when (value) {
            null -> JsonNull
            is String -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is Map<*, *> -> JsonObject(
                value.entries.associate { (k, v) -> k.toString() to toJsonElement(v) }
            )

            is Iterable<*> -> JsonArray(value.map { toJsonElement(it) })
            is Array<*> -> JsonArray(value.map { toJsonElement(it) })
            else -> JsonPrimitive(value.toString())
        }

        internal fun isVisionExecutorError(joinedMessage: String): Boolean =
            joinedMessage.contains("vision_litert", ignoreCase = true) ||
                joinedMessage.contains("CreateSharedMemoryManager", ignoreCase = true) ||
                joinedMessage.contains("gpu_backend_opengl", ignoreCase = true)
    }
}

/** The crash markers in their own SharedPreferences file, written with commit(): a native fault
 *  can easily beat an asynchronous write to disk. */
private class SharedPrefsCrashMarkerStore(context: Context) : CrashMarkerStore {
    private val prefs by lazy {
        context.getSharedPreferences("litert_accel_crash", Context.MODE_PRIVATE)
    }

    override fun all(): Map<String, *> = prefs.all

    override fun put(key: String, value: String) {
        if (!prefs.edit().putString(key, value).commit()) {
            android.util.Log.w("LiteRtRuntime", "could not write the GPU crash marker $key")
        }
    }

    override fun remove(keys: Collection<String>) {
        if (keys.isEmpty()) return
        val editor = prefs.edit()
        keys.forEach { editor.remove(it) }
        if (!editor.commit()) {
            android.util.Log.w("LiteRtRuntime", "could not clear ${keys.size} GPU crash marker(s)")
        }
    }
}

/**
 * What [LiteRtRuntime.holdsChat] reads, kept apart from the runtime so it is testable without a
 * device: the chat requests in flight, and whether the KV cache holds a chat's turns. The
 * runtime reports every change to the cache's turns; the reads take no lock.
 */
internal class ChatHold {
    private val chatsInFlight = AtomicInteger(0)

    @Volatile
    private var chatTurnsKept = false

    fun chatStarted() {
        chatsInFlight.incrementAndGet()
    }

    fun chatEnded() {
        chatsInFlight.decrementAndGet()
    }

    /** A turn finished and the KV cache keeps it; [chat] says whether it was a chat's. A helper's
     *  turn replaces the chat's, so the next chat turn reads its chat again anyway. */
    fun turnKept(chat: Boolean) {
        chatTurnsKept = chat
    }

    /** The cache's turns are gone or unknown: the Conversation was rebuilt, a turn failed or was
     *  stopped, or the engine closed. */
    fun turnsLost() {
        chatTurnsKept = false
    }

    fun holds(): Boolean = chatsInFlight.get() > 0 || chatTurnsKept
}
