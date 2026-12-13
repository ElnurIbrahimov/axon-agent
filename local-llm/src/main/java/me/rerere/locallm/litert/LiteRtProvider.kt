package me.rerere.locallm.litert

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import android.content.Context
import me.rerere.ai.util.audioBytes
import me.rerere.ai.util.toBitmap
import me.rerere.locallm.GpuInitFailure
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences
import com.google.ai.edge.litertlm.tool as litertTool
import com.google.ai.edge.litertlm.ToolProvider

private const val TAG = "LiteRtProvider"

/** How often a stream turns a touched liveness into a heartbeat, as the network providers do. */
private const val HEARTBEAT_TICK_MS = 15_000L

/** How often silent engine work is vouched for: a few times per heartbeat tick. */
private const val SILENT_WORK_PULSE_MS = 5_000L

/**
 * Outcome of [decideImageForwarding]: whether to hand image bytes to the runtime this turn,
 * and whether the user's attached images were dropped in a way that warrants a chat note.
 */
internal data class ImageForwardingDecision(
    val forwardImages: Boolean,
    val noteImagesDropped: Boolean,
)

/**
 * Decide whether the current turn's images may be forwarded to [LiteRtRuntime.streamTurns].
 *
 * The forward gate keys off [visionEnabledPostLoad] — the ACTUAL vision state of the loaded
 * engine ([LiteRtRuntime.LoadOutcome.visionEnabled]) — NOT the pre-load estimate. When the GPU
 * vision executor fails to initialise (Adreno 7xx + OEM ROMs; upstream LiteRT-LM #2292), the
 * runtime falls back to a text-only engine; forwarding image bytes to that engine null-derefs
 * the native runtime (SIGSEGV in `liblitertlm_jni.so`). Reading the pre-load estimate here was
 * the root cause of that crash.
 *
 * [ImageForwardingDecision.noteImagesDropped] is true only when the user actually attached
 * images to an image-capable model whose vision is not live — i.e. a vision model that could
 * not bring up its encoder on this device. A plain text-only model with a stray image
 * attachment keeps the prior silent drop (the device's vision capability was never the issue).
 */
internal fun decideImageForwarding(
    modelImageCapable: Boolean,
    visionEnabledPostLoad: Boolean,
    userSentImages: Boolean,
): ImageForwardingDecision = ImageForwardingDecision(
    forwardImages = visionEnabledPostLoad,
    noteImagesDropped = userSentImages && modelImageCapable && !visionEnabledPostLoad,
)

/**
 * The engine's side of a stream's liveness. The LiteRT-LM SDK reports no progress while an engine
 * initialises or reads the prompt, and the app's stall watchdog ends a stream that stays quiet,
 * so a slow but healthy first turn was cut. While such work runs, [silentWork] vouches for it by
 * touching the liveness every few seconds, up to a cap, so a hung engine still meets the
 * watchdog. The first message ends the vouching: from then on each message touches the liveness
 * itself ([onMessage]), including the ones that carry no text.
 */
internal class EngineLiveness(
    private val scope: CoroutineScope,
    private val liveness: StreamLiveness,
    private val pulseMs: Long,
) {
    @Volatile
    private var vouching: Job? = null

    /** Work that sends nothing until the engine's first message has started: vouch for it for
     *  at most [capMs]. */
    fun silentWork(capMs: Long) {
        vouching?.cancel()
        vouching = scope.launch {
            var vouchedMs = 0L
            while (vouchedMs < capMs) {
                liveness.touch()
                delay(pulseMs)
                vouchedMs += pulseMs
            }
        }
    }

    /** The engine delivered a message. Called on the SDK's callback thread. */
    fun onMessage() {
        vouching?.cancel()
        liveness.touch()
    }

    fun stop() {
        vouching?.cancel()
    }
}

/**
 * A provider stream with heartbeats: one [StreamChunk.Heartbeat] for every [tickMs] in which the
 * engine's liveness was touched (see [EngineLiveness]), the way the network providers send them
 * for bytes on the wire. [body] produces the reply.
 */
internal fun engineStream(
    tickMs: Long = HEARTBEAT_TICK_MS,
    pulseMs: Long = SILENT_WORK_PULSE_MS,
    clock: () -> Long = { System.nanoTime() },
    body: suspend ProducerScope<StreamChunk>.(EngineLiveness) -> Unit,
): Flow<StreamChunk> = channelFlow {
    val liveness = StreamLiveness(clock)
    val beats = launchByteHeartbeats(liveness, tickMs)
    val engine = EngineLiveness(this, liveness, pulseMs)
    try {
        body(this, engine)
    } finally {
        engine.stop()
        beats.cancel()
    }
}

/**
 * Implements the existing Provider interface so any assistant can pick a LiteRT
 * model the same way it picks an OpenAI / Claude model. Routes inference through
 * [LiteRtRuntime] and tool calls through [LiteRtToolPrefix].
 *
 * When [LiteRtRuntime.ensureLoaded] throws [LiteRtModelCorruptException], this provider
 * self-heals: the broken file is deleted from disk, removed from [LocalRuntimePreferences],
 * and removed from [ProviderSetting.LiteRtLocal.models] via [settingsUpdater]. The caller
 * receives a user-readable [RuntimeException] explaining what happened.
 *
 * @param settingsUpdater Suspend lambda that lets the provider mutate the persisted
 *   [ProviderSetting] list without coupling the `local-llm` module to `SettingsStore`
 *   directly. Supply `{ fn -> settingsStore.update { old -> old.copy(providers = fn(old.providers)) } }`
 *   from the DI layer.
 */
class LiteRtProvider(
    private val context: Context,
    private val runtime: LiteRtRuntime,
    private val prefs: LocalRuntimePreferences,
    private val settingsUpdater: suspend (transform: (List<ProviderSetting>) -> List<ProviderSetting>) -> Unit,
) : Provider<ProviderSetting.LiteRtLocal> {

    /**
     * Self-heal a permanently corrupt model: delete the file from disk, remove it from
     * [LocalRuntimePreferences], and remove it from the provider's models list in settings.
     * After cleanup, throws a user-readable [RuntimeException] so the chat surface can
     * display an appropriate error message.
     */
    private suspend fun handleCorruptModel(corrupt: LiteRtModelCorruptException): Nothing {
        val file = java.io.File(corrupt.modelPath)
        val fileName = file.name
        Log.w(TAG, "Model file is corrupt — auto-removing: $fileName (${corrupt.modelPath})")

        // 1. Delete the file from disk (best-effort; log if it fails).
        runCatching { file.delete() }.onFailure { e ->
            Log.e(TAG, "Failed to delete corrupt model file: ${corrupt.modelPath}", e)
        }

        // 2. Remove from the installed-models DataStore index.
        runCatching { prefs.removeInstalledModel(LocalRuntime.LiteRT, fileName) }.onFailure { e ->
            Log.e(TAG, "Failed to remove model from prefs: $fileName", e)
        }

        // 3. Remove the matching Model entry from ProviderSetting.LiteRtLocal.models so the
        //    entry disappears from the chat picker without requiring a manual delete.
        runCatching {
            settingsUpdater { providers ->
                providers.map { p ->
                    if (p is ProviderSetting.LiteRtLocal) {
                        val target = p.models.firstOrNull { it.modelId == fileName }
                        if (target != null) p.delModel(target) else p
                    } else {
                        p
                    }
                }
            }
        }.onFailure { e ->
            Log.e(TAG, "Failed to remove model from provider settings: $fileName", e)
        }

        throw RuntimeException(
            "The model file \"$fileName\" could not be loaded because it is corrupt or " +
            "incompatible with this runtime version. The file has been removed automatically. " +
            "Pick a different model in Settings → Providers → Local · LiteRT, or tap " +
            "\"Install default\" to download the recommended model.",
            corrupt,
        )
    }

    /** A display-only preference write: a failure is logged, never allowed to fail the reply. */
    private suspend fun recordQuietly(what: String, write: suspend () -> Unit) {
        try {
            write()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "$what failed", e)
        }
    }

    override suspend fun listModels(providerSetting: ProviderSetting.LiteRtLocal): List<Model> {
        val installed = prefs.installedModels(LocalRuntime.LiteRT)
        return installed.map { (fileName, _) ->
            Model(
                modelId = fileName,
                // The chat picker shows this. Raw filenames like
                // "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm" are
                // unreadable next to cloud model names, so prefer the catalog's label.
                displayName = LiteRtCatalog.displayNameFor(fileName),
            )
        }
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.LiteRtLocal,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        var collected = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
        val handler = StreamChunkHandler(params.model)
        // A chat turn with streaming off comes through here too; only a chat turn carries a
        // session id (helper calls never set one).
        stream(messages, params, chat = params.sessionId != null).collect { chunk ->
            collected = handler.handle(collected, chunk)
        }
        return TextGenerationResult(
            id = "litert-${System.currentTimeMillis()}",
            model = params.model.modelId,
            message = collected.last(),
            finishReason = collected.last().finishReason,
            // A helper's caller books this, as it books a network model's.
            usage = collected.last().usage,
        )
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.LiteRtLocal,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = stream(messages, params, chat = true)

    /**
     * The context a request to [model] gets: the engine's max tokens for it, the user's override
     * or else the model's default, never past what the file can hold (see [engineContextFor]).
     * Reads the file's header, on [Dispatchers.IO].
     */
    override suspend fun contextTokens(providerSetting: ProviderSetting.LiteRtLocal, model: Model): Int? {
        val path = prefs.installedModels(LocalRuntime.LiteRT)[model.modelId] ?: return null
        val maxTokensOverride = prefs.maxNumTokensOverride(LocalRuntime.LiteRT)
        val declaredCeiling = withContext(Dispatchers.IO) {
            LiteRtModelFile.readDeclaredMaxTokens(java.io.File(path))
        }
        return engineContextFor(model.modelId, declaredCeiling, maxTokensOverride)
    }

    /**
     * One reply. A chat turn ([streamText], or [generateText] with a session id) holds the
     * runtime from here to its end, the engine load included (see [LiteRtRuntime.holdsChat]); a
     * helper's call does not.
     */
    private fun stream(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        chat: Boolean,
    ): Flow<StreamChunk> = engineStream { engine ->
        // Every request, a helper's too: Android's request for memory never closes the engine
        // between this request's load and its turn (LiteRtRuntime.closeIfIdle).
        runtime.requestStarted()
        if (chat) runtime.chatStarted()
        try {
            reply(engine, messages, params, chat)
        } finally {
            if (chat) runtime.chatEnded()
            runtime.requestEnded()
        }
    }

    private suspend fun ProducerScope<StreamChunk>.reply(
        engine: EngineLiveness,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        chat: Boolean,
    ) {
        val installed = prefs.installedModels(LocalRuntime.LiteRT)
        val modelPath = installed[params.model.modelId]
            ?: throw IllegalStateException("Model ${params.model.modelId} not installed")

        // Guard against a stale DataStore entry (file registered but later deleted by the user,
        // ADB, or a failed partial download).  Surface a clean message rather than letting the
        // engine throw an opaque native error.
        if (!java.io.File(modelPath).exists()) {
            throw IllegalStateException(
                "Model file for \"${params.model.modelId}\" is no longer present on disk " +
                "($modelPath). Delete the model entry in Settings → Providers → Local · LiteRT " +
                "and re-download it."
            )
        }

        // CPU or GPU is decided when it is read: the user's switch, a native GPU crash inferred
        // under this runtime version, or the device default (GPU everywhere except Google
        // Tensor; see CpuDecision). The accelerator the last load ran on is read only to keep
        // the display record current; it is never passed back in, so a CPU fallback recorded
        // once cannot pin the CPU for good.
        val forceCpu = prefs.forceCpu(LocalRuntime.LiteRT)
        val lastUsedAccel = prefs.acceleratorFlow(LocalRuntime.LiteRT).first()

        // Per-model defaults curated to mirror Gallery's `model_allowlists/1_0_13.json`
        // (topK / topP / temperature / maxTokens / multimodal flags / speculative decoding).
        // For HF-pasted models that aren't in the table, this returns the FALLBACK config.
        val config = LiteRtModelDefaults.forModelFile(params.model.modelId)
        // Note: the old pre-flight refusal here (multimodal + forceCpu = throw) has been
        // removed. With the runtime's vision-encoder fallback path (see
        // [LiteRtRuntime.LoadOutcome.visionFellBackToTextOnly]) and the per-model
        // [LocalRuntimePreferences.isVisionUnavailable] flag, a multimodal model on a
        // force-CPU device just loads text-only — the user can chat with it, they only
        // lose the ability to pass images. Refusing was wrong: it punished users on
        // GPU-broken devices (Adreno 7xx + restrictive OEM ROMs, Google Tensor) by
        // making the bigger Gemma-4 models completely unreachable when a text-only
        // load would have worked.
        // The engine's context: the user's max-context override (it lets capable models such
        // as Gemma 4 E2B use more than Gallery's curated default), else that default, never past
        // the model's real ceiling (see engineContextFor; contextTokens reports the same number).
        val maxNumTokensOverride = prefs.maxNumTokensOverride(LocalRuntime.LiteRT)
        val requestedMaxNumTokens = maxNumTokensOverride ?: config.maxTokens
        val effectiveMaxNumTokens = engineContextFor(
            modelId = params.model.modelId,
            declaredCeiling = LiteRtModelFile.readDeclaredMaxTokens(java.io.File(modelPath)),
            maxTokensOverride = maxNumTokensOverride,
        )
        if (requestedMaxNumTokens > effectiveMaxNumTokens) {
            Log.w(
                TAG,
                "clamped maxNumTokens $requestedMaxNumTokens -> $effectiveMaxNumTokens for " +
                    "${params.model.modelId}: the model cannot hold more than its declared " +
                    "ceiling, and asking for more faults the native executor",
            )
        }

        // ---- System instruction (RADICALLY TRIMMED for small-context local models) ----
        //
        // Cloud providers happily accept full system prompts: agent-core skill body
        // (~3-5k tokens of persona + tool docs) + every tool's JSON schema (~5-10k more)
        // fits comfortably inside a 32k–200k context window. LiteRT models max out at
        // 1-32k TOTAL, often 4k. A fresh "hi" against the default Qwen 4k model SDK-aborts
        // with "Input token ids are too long: 18031 >= 4096" because we forwarded the same
        // bulky system instruction the cloud path uses.
        //
        // For LiteRT we therefore:
        //  - Use [buildCompactPrefix] (one-line `- name: desc` per tool, NO schemas).
        //  - Drop bulky auto-loaded skill bodies — keep at most the first
        //    [SYSTEM_MESSAGE_CHAR_BUDGET] chars of system text (room for the user's
        //    custom system prompt + a short identity line, not for skill prose).
        //
        // A 1.5B model can't usefully consume agent-core's persona docs anyway — the
        // model lacks the capacity to follow that level of instruction.
        val systemTextsRaw = messages
            .filter { it.role == MessageRole.SYSTEM }
            .map { msg ->
                msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
            }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        val trimmedSystemTexts = if (systemTextsRaw.length > SYSTEM_MESSAGE_CHAR_BUDGET) {
            systemTextsRaw.take(SYSTEM_MESSAGE_CHAR_BUDGET) + "\n…(truncated for local model context)"
        } else {
            systemTextsRaw
        }

        // Native tool calling. Every declared tool is handed to the runtime under its real
        // name with its real JSON schema (see [LiteRtToolDeclaration]), so the model calls
        // `web_fetch(url=...)` rather than a generic dispatcher: the model's own chat
        // template renders the declarations, which is what these models were tuned on.
        //
        // The conversation sets `automaticToolCalling = false`, so the runtime hands the
        // calls back and we republish them as ordinary tool parts. That keeps local models
        // on the same execution path as every cloud provider: HARDLINE floor, approval
        // prompt, auto-approve allowlist, and the per-turn wall-clock budget all apply.
        // No system-prompt tool catalogue is needed, and none is added: a duplicate
        // listing would only compete with the template's own rendering for context.
        //
        // Declarations are budgeted like every other part of the prompt, against the context
        // the ENGINE was configured with just above. Budgeting against the file's ceiling
        // instead is what let a prompt built for 32768 tokens reach an engine holding 4096:
        // the catalog deliberately allocates less than the file can hold, so the two numbers
        // differ by 8x on the Gemma 4 entries. A tool that does not fit is skipped rather
        // than truncated: half a JSON schema would render a malformed declaration.
        val contextTokens = effectiveMaxNumTokens
        val toolCharBudget = toolDeclarationCharBudget(contextTokens)
        var toolCharsUsed = 0
        val droppedTools = mutableListOf<String>()
        val declarations = params.tools.mapNotNull { tool ->
            val declaration = LiteRtToolDeclaration(tool)
            val cost = declaration.declarationJson.length
            if (toolCharsUsed + cost > toolCharBudget) {
                droppedTools += tool.name
                null
            } else {
                toolCharsUsed += cost
                declaration
            }
        }
        val nativeTools: List<ToolProvider> = declarations.map { litertTool(it) }
        if (params.tools.isNotEmpty()) {
            Log.i(
                TAG,
                "declared ${nativeTools.size}/${params.tools.size} tool(s) natively, " +
                    "$toolCharsUsed/$toolCharBudget chars (context ${contextTokens}t)",
            )
        }
        // Never drop tools silently: an assistant with a large enabled set on a small model
        // loses real capability here, and that has to be visible when debugging why the
        // model "ignored" a tool.
        if (droppedTools.isNotEmpty()) {
            Log.w(
                TAG,
                "dropped ${droppedTools.size} tool(s) over the declaration budget: " +
                    droppedTools.joinToString(",").take(300),
            )
        }

        val combinedSystem = trimmedSystemTexts.trim()

        // ---- Conversation history → turn list + cold-path blob ----
        //
        // We hand the runtime BOTH:
        //   - `turns`: the full (trimmed) turn list, each carrying a content signature. The
        //     runtime uses these to decide whether its warm Conversation's KV cache already
        //     holds a prefix of this history — if so it sends ONLY the new turn and reuses
        //     the cache (Gallery's behaviour), instead of re-prefilling the whole history.
        //   - `coldBlob`: the full render used only when the cache can't be reused (first
        //     turn, edited/regenerated history, tool round-trip, config change). Always
        //     correct, just not warm.
        //
        // TOOL-role messages are dropped here: their content is already represented inline
        // in the immediately-preceding ASSISTANT message's Tool part output.
        //
        // Trimming: drop the oldest turns one at a time until the cold render fits under
        // HISTORY_CHAR_BUDGET. A trimmed list is no longer a forward-only extension of what
        // the Conversation already processed, so the runtime correctly falls back to a cold
        // rebuild for that turn — exactly the behaviour we want when history is reshaped.
        var trimmed = messages.filter {
            it.role != MessageRole.SYSTEM && it.role != MessageRole.TOOL
        }
        var coldBlob = renderColdBlob(trimmed)
        while (coldBlob.length > HISTORY_CHAR_BUDGET && trimmed.size > 1) {
            trimmed = trimmed.drop(1)
            coldBlob = renderColdBlob(trimmed)
        }
        val turns = trimmed.map { it.toTurn() }

        // Every piece of the prefill, so an overflow is visible in a bug report without a
        // rebuild. The engine has no bounds check we can rely on here: a prompt past its
        // token budget faults inside the native executor rather than returning an error.
        val prefillChars = combinedSystem.length + toolCharsUsed + coldBlob.length
        Log.i(
            TAG,
            "prefill budget: system=${combinedSystem.length} tools=$toolCharsUsed " +
                "history=${coldBlob.length} total=${prefillChars}c " +
                "(~${prefillChars / CHARS_PER_TOKEN}t of ${contextTokens}t)",
        )

        // Check the persisted vision-unavailable flag. If a prior load fell back to
        // text-only on this device, skip the GPU vision attempt entirely — saves ~1 s of
        // doomed engine init per cold load. The user can clear the flag via Settings →
        // Local · LiteRT if they update GPU drivers or move to a capable device.
        val visionPersistentlyUnavailable = runCatching {
            prefs.isVisionUnavailable(LocalRuntime.LiteRT, params.model.modelId)
        }.getOrDefault(false)
        // Also honor the per-model config field [LiteRtModelConfig.visionAccelerator] —
        // when null we never try the GPU vision backend even if the model file contains
        // vision tensors. Today this is set to null for Gemma-3n entries and to "gpu"
        // for Gemma-4 entries; treat null as "skip vision regardless".
        val effectiveSupportImage = config.supportsImage &&
            config.visionAccelerator != null &&
            !visionPersistentlyUnavailable

        // Nothing comes back from the engine before its first message: not while it loads, not
        // while it reads the prompt. Vouch for that silence for as long as this model's measured
        // prompt speed on the processor it is about to load on says it should take, and no longer.
        val speed = prefs.speedSample(
            LocalRuntime.LiteRT,
            params.model.modelId,
            accelerator = runtime.acceleratorFor(modelPath, forceCpu),
            threads = LiteRtRuntime.SPEED_SAMPLE_THREADS,
        )
        engine.silentWork(
            silentWorkCapMs(
                promptChars = prefillChars,
                prefillTokensPerSecond = speed?.prefillTokensPerSecond,
            ),
        )

        // ---- Engine load with full per-model + per-call config ----
        val outcome = try {
            runtime.ensureLoaded(
                modelPath = modelPath,
                forceCpu = forceCpu,
                maxNumTokens = effectiveMaxNumTokens,
                supportImage = effectiveSupportImage,
                supportAudio = config.supportsAudio,
                // Match Google AI Edge Gallery: speculative decoding is an explicit user
                // opt-in (their `ConfigKeys.ENABLE_SPECULATIVE_DECODING` defaults to false).
                // Forcing it on whenever the model file supports it has been a candidate
                // contributor to GPU init regressions on Adreno-class devices; matching
                // Gallery removes that variable. Re-enable if/when we expose a settings
                // toggle and the user explicitly opts in.
                speculativeDecoding = false,
                visionAccelerator = config.visionAccelerator ?: "gpu",
                systemInstructionText = combinedSystem.ifBlank { null },
                tools = nativeTools,
                // Constrained decoding ON when this turn carries tools — matches Gallery's
                // tool-task behaviour. The SDK projects the model's output into the @Tool
                // call grammar so Gemma actually invokes runTool(...) via the bridge
                // instead of producing free-form "I can't do that" text. OFF for plain
                // chat turns to avoid biasing normal language.
                constrainedDecoding = params.tools.isNotEmpty(),
                topK = config.topK,
                topP = config.topP,
                temperature = config.temperature,
                // Per-file "load anyway" bypass; the runtime gate
                // still refuses every other oversized model.
                forceLoadOversized = runCatching {
                    prefs.isOversizedAllowed(LocalRuntime.LiteRT, java.io.File(modelPath).name)
                }.getOrDefault(false),
            )
        } catch (tooLarge: me.rerere.locallm.LocalModelTooLargeException) {
            // Keep the actionable memory message intact instead of wrapping it as an opaque
            // SDK failure: the UI renders this exact text.
            throw tooLarge
        } catch (corrupt: LiteRtModelCorruptException) {
            handleCorruptModel(corrupt)
        } catch (t: Throwable) {
            throw translateSdkError(t, effectiveMaxNumTokens)
        }
        val resolvedAccel = outcome.accelerator
        // Record what this load ran on, and why the GPU did not start when it fell back, for
        // the Settings status line and the Doctor ("CPU: the GPU could not start: ..."). Display
        // only: the next process asks for the GPU again, which costs about a second when the
        // GPU really is broken and recovers by itself when it was not.
        if (resolvedAccel != lastUsedAccel) {
            recordQuietly("setAccelerator($resolvedAccel)") {
                prefs.setAccelerator(LocalRuntime.LiteRT, resolvedAccel)
            }
        }
        outcome.gpuFallbackReason?.let { reason ->
            Log.w(TAG, "the GPU did not start for ${params.model.modelId}; running on $resolvedAccel: $reason")
            recordQuietly("setGpuInitFailure") {
                prefs.setGpuInitFailure(
                    LocalRuntime.LiteRT,
                    GpuInitFailure(atMs = System.currentTimeMillis(), reason = reason),
                )
            }
        }
        // If the runtime had to drop vision to text-only on this load, persist that so the
        // next load skips the doomed GPU vision attempt up front. Only stamp on a true
        // fallback — not when we already skipped vision because of the persisted flag.
        if (outcome.visionFellBackToTextOnly && !visionPersistentlyUnavailable) {
            Log.w(TAG, "Vision encoder unavailable on this device for ${params.model.modelId}; " +
                "persisting decision so future loads skip the GPU vision attempt")
            runCatching {
                prefs.setVisionUnavailable(LocalRuntime.LiteRT, params.model.modelId)
            }.onFailure { Log.w(TAG, "setVisionUnavailable failed", it) }
        }

        // ---- Stream + cumulative→delta conversion ----
        //
        // The SDK's MessageCallback.onMessage emits the CUMULATIVE response so far
        // (Gallery's `partialResult` is consumed via a REPLACE-the-content path). But
        // RikkaHub's downstream chunk-handling APPENDS each Text part (see
        // UIMessage.appendChunk in ai/ui/Message.kt: incoming Text parts are concatenated
        // onto the previous Text part). Emitting cumulative chunks straight through would
        // duplicate the response geometrically. So we hold the previous cumulative and
        // emit only the new suffix as the delta.
        //
        // We also collect the full cumulative response so we can extract tool-call blocks
        // at end-of-stream (see the comment block right after the collect{} below for why
        // we do this once at the end rather than incrementally like AICoreProvider does).
        val streamId = "litert-${System.currentTimeMillis()}"
        // One stable id for the whole turn's prose (the vision-dropped note, if any, plus
        // every generation delta) so StreamChunkHandler appends them into a single Text part,
        // matching the old positional-append merge behaviour.
        val textId = "$streamId-text"
        var previousCumulative = ""
        val fullResponseBuilder = StringBuilder()

        // Extract images + audio from the LAST USER message only (the new turn). Earlier
        // turns' media is already represented in the conversation prefix via the cold-blob
        // text render; the SDK's vision/audio executors only consume current-turn input.
        // Decode here so the runtime gets ready-to-use Bitmaps / encoded audio bytes and
        // doesn't have to know about content URIs.
        val lastUser = messages.lastOrNull { it.role == MessageRole.USER }
        val userImageParts = lastUser?.parts
            ?.filterIsInstance<UIMessagePart.Image>()
            .orEmpty()
        // Gate image forwarding on the ACTUAL post-load vision state (outcome.visionEnabled),
        // NOT the pre-load effectiveSupportImage. ensureLoaded may have fallen back to a
        // text-only engine when the GPU vision executor failed to init; forwarding image bytes
        // to an engine with no vision executor crashes the native runtime (SIGSEGV in
        // liblitertlm_jni.so). See [decideImageForwarding].
        val imageDecision = decideImageForwarding(
            modelImageCapable = config.supportsImage && config.visionAccelerator != null,
            visionEnabledPostLoad = outcome.visionEnabled,
            userSentImages = userImageParts.isNotEmpty(),
        )
        val turnImages: List<android.graphics.Bitmap> = if (imageDecision.forwardImages) {
            userImageParts.mapNotNull { it.toBitmap(context) }
        } else {
            // Vision unavailable / not supported by this model — drop image parts. When the
            // user actually attached images to a vision-capable model, the note below tells
            // them why; otherwise it's a silent no-op (text-only model, no attachment).
            emptyList()
        }
        val turnAudio: List<ByteArray> = if (config.supportsAudio) {
            lastUser?.parts
                ?.filterIsInstance<UIMessagePart.Audio>()
                ?.mapNotNull { it.audioBytes(context) }
                .orEmpty()
        } else {
            emptyList()
        }
        if (turnImages.isNotEmpty() || turnAudio.isNotEmpty()) {
            Log.i(
                TAG,
                "streamText: forwarding ${turnImages.size} image(s) + ${turnAudio.size} " +
                    "audio clip(s) to runtime for modelId=${params.model.modelId}",
            )
        }

        // The user attached image(s) to a vision-capable model whose encoder couldn't
        // initialise on this device, so they were dropped above. Tell the user once, in-line,
        // so a text-only reply to an image prompt isn't silently confusing.
        if (imageDecision.noteImagesDropped) {
            Log.w(
                TAG,
                "vision not live post-load for ${params.model.modelId}; dropped " +
                    "${userImageParts.size} image(s), noting it to the user",
            )
            send(StreamChunk.TextDelta(textId, VISION_DROPPED_NOTE))
        }

        var toolCallCount = 0
        // This turn's cost, from the runtime once the engine finished it.
        var finished: LiteRtRuntime.StreamTelemetry? = null
        run {
            try {
                runtime.streamTurns(
                    history = turns,
                    coldBlob = coldBlob,
                    images = turnImages,
                    audioClips = turnAudio,
                    chat = chat,
                    onProgress = engine::onMessage,
                    onTelemetry = { finished = it },
                ).collect { event ->
                    when (event) {
                        is StreamEvent.Delta -> {
                            val cumulative = event.cumulative
                            // Defensive: if the SDK ever emits a non-monotonic cumulative (e.g.
                            // after an internal retry or template re-tokenisation), treat the new
                            // payload as a fresh start, emitting it whole as the delta rather than
                            // computing a negative-length suffix that would silently drop
                            // characters.
                            val delta = if (cumulative.startsWith(previousCumulative)) {
                                cumulative.substring(previousCumulative.length)
                            } else {
                                cumulative
                            }
                            previousCumulative = cumulative
                            fullResponseBuilder.setLength(0)
                            fullResponseBuilder.append(cumulative)

                            if (delta.isNotEmpty()) {
                                send(StreamChunk.TextDelta(textId, delta))
                            }
                        }

                        is StreamEvent.ToolCalls -> {
                            // Republish as ordinary tool parts. GenerationHandler picks these
                            // up and runs its HARDLINE -> approval -> timeout pipeline, then
                            // re-invokes this provider with the results in the history. The
                            // SDK gives no call id, so mint one that is unique within the
                            // stream. GenerationHandler matches parts by it.
                            event.calls.forEach { call ->
                                val id = "$streamId-tool-${toolCallCount++}"
                                Log.i(TAG, "model requested tool '${call.name}' (id=$id)")
                                send(StreamChunk.ToolCallStart(id = id, toolName = call.name))
                                send(StreamChunk.ToolCallDelta(id = id, inputDelta = call.argumentsJson))
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                // Translate the LiteRT-LM SDK's raw native-error text into something the user
                // and the chat error surface can act on. The most common one — "Input token
                // ids are too long. Exceeding the maximum number of tokens allowed: N >= M"
                // — looks scary but means "your conversation is bigger than this model can
                // hold". Surface that with a recovery hint.
                throw translateSdkError(t, effectiveMaxNumTokens)
            }
        }

        // ---- Persist tok/s telemetry --------------------------------------------------
        // After a clean stream the runtime reports this turn's prefill / decode timings and
        // character counts. Persist them per-model so the Settings page can
        // render "Last gen: 12.4 tok/s prefill, 2.7 tok/s decode" without re-running
        // inference. Best-effort: a write failure must never break the user's reply.
        val telemetry = finished
        telemetry?.let { tele ->
            // Only persist samples with non-trivial timings — a zero-decode case would
            // be the SDK emitting no tokens, which is already a bug we want to see
            // elsewhere; persisting tps=0 muddies the rolling average.
            if (tele.decodeMs > 100 && tele.outputCharCount > 0) {
                runCatching {
                    prefs.setPerfTelemetry(
                        LocalRuntime.LiteRT,
                        LocalRuntimePreferences.PerfSample(
                            modelId = params.model.modelId,
                            prefillTps = tele.prefillTps,
                            decodeTps = tele.decodeTps,
                            specDecodingEngaged = tele.specDecodingEngaged,
                            sampledAtMs = System.currentTimeMillis(),
                        ),
                    )
                }.onFailure { Log.w(TAG, "setPerfTelemetry failed", it) }
                Log.i(
                    TAG,
                    "telemetry: prefill=${"%.2f".format(tele.prefillTps)} tok/s decode=${"%.2f".format(tele.decodeTps)} tok/s " +
                        "(prefillMs=${tele.prefillMs} decodeMs=${tele.decodeMs} inChars=${tele.inputCharCount} outChars=${tele.outputCharCount} " +
                        "specDecoding=${tele.specDecodingEngaged})",
                )
            }
        }

        // What the turn cost, before its Finish: the context meter and the token limits read it.
        val usage = turnUsage(
            promptChars = prefillChars,
            newChars = if (telemetry != null && telemetry.warm) telemetry.inputCharCount else prefillChars,
            replyChars = telemetry?.outputCharCount ?: fullResponseBuilder.length,
            tokensBefore = telemetry?.tokensBefore,
            tokensAfter = telemetry?.tokensAfter,
        )
        send(StreamChunk.Usage(usage))
        // The same numbers teach this model's speed on the processor it ran on.
        if (telemetry != null) {
            recordQuietly("recordSpeed") {
                prefs.recordSpeed(
                    runtime = LocalRuntime.LiteRT,
                    modelId = params.model.modelId,
                    accelerator = resolvedAccel,
                    threads = LiteRtRuntime.SPEED_SAMPLE_THREADS,
                    newTokens = usage.promptTokens - usage.cachedTokens,
                    promptMs = telemetry.prefillMs,
                    decodedTokens = usage.completionTokens,
                    decodeMs = telemetry.decodeMs,
                    fixedCostMs = telemetry.setupMs,
                )
            }
        }

        // Close the stream. Tool calls were republished as tool parts above and have NOT
        // run yet: the host executes them after applying approval and the HARDLINE floor,
        // then calls back in with the results. Reporting "tool_calls" is what tells the
        // agent loop to do that; reporting "stop" would end the turn with the model's
        // request silently dropped.
        send(StreamChunk.Finish(finishReason = if (toolCallCount > 0) "tool_calls" else "stop"))
    }

    /**
     * Render ONE message's content WITHOUT a role marker — the raw turn text.
     *
     * Used both for the warm path (the runtime sends this as-is and the SDK's chat template
     * applies role wrapping, exactly like Gallery) and as the body of each line in
     * [renderHistoryAsChatML]. Tool calls/outputs are kept in the
     * `<tool_call>…</tool_call>` / `<tool_result>…</tool_result>` shape the prompt prefix
     * teaches the model, preserving prompt-engineered tool-calling continuity across turns.
     */
    private fun renderTurnRawText(msg: UIMessage): String = buildString {
        when (msg.role) {
            MessageRole.USER -> {
                append(
                    msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
                )
            }
            MessageRole.ASSISTANT -> {
                // Walk the parts in order so an assistant turn that interleaves text +
                // tool calls is reconstructed faithfully.
                for (part in msg.parts) {
                    when (part) {
                        is UIMessagePart.Text -> append(part.text)
                        is UIMessagePart.Tool -> {
                            val callJson = """{"name":"${part.toolName}","arguments":${part.input.ifBlank { "{}" }}}"""
                            append("<tool_call>").append(callJson).append("</tool_call>")
                            if (part.isExecuted) {
                                val outText = part.output
                                    .filterIsInstance<UIMessagePart.Text>()
                                    .joinToString("") { it.text }
                                if (outText.isNotEmpty()) {
                                    append("\n<tool_result>").append(outText).append("</tool_result>")
                                }
                            }
                        }
                        else -> { /* image/audio/document parts not yet wired into LiteRT input */ }
                    }
                }
            }
            else -> { /* SYSTEM / TOOL are filtered out by the caller */ }
        }
    }

    /** Convert a message into a [Turn] for the runtime's warm/cold KV-cache decision. */
    private fun UIMessage.toTurn(): Turn {
        val turnRole = when (this.role) {
            MessageRole.USER -> ROLE_USER
            MessageRole.ASSISTANT -> ROLE_ASSISTANT
            else -> "other"
        }
        val rawText = renderTurnRawText(this)
        val signatureText = if (this.role == MessageRole.USER) userTurnSignatureText(parts) else rawText
        return Turn(turnRole, rawText, signatureText)
    }

    /**
     * The cold-path render of the (already SYSTEM/TOOL-filtered) history — what the runtime
     * sends when it cannot reuse a warm KV cache.
     *
     * A single message is sent raw, so the SDK chat template wraps it cleanly (identical to
     * the warm path). Multiple messages are crammed into one marker-formatted ChatML blob:
     * Qwen/Gemma recognise the inner "User:/Assistant:" markers from their instruction-tuning
     * data even when the template only wraps the OUTER content.
     */
    private fun renderColdBlob(messages: List<UIMessage>): String =
        if (messages.size == 1) renderTurnRawText(messages[0])
        else renderHistoryAsChatML(messages)

    private fun renderHistoryAsChatML(messages: List<UIMessage>): String = buildString {
        var first = true
        for (msg in messages) {
            if (msg.role == MessageRole.SYSTEM || msg.role == MessageRole.TOOL) continue
            if (!first) append("\n")
            first = false
            when (msg.role) {
                MessageRole.USER -> append("User: ").append(renderTurnRawText(msg))
                MessageRole.ASSISTANT -> append("Assistant: ").append(renderTurnRawText(msg))
                else -> { /* unreachable — filtered above */ }
            }
        }
        // Trailing assistant cue gives the model a clear "your turn" signal even after the
        // chat template wraps the input. Cheap belt-and-braces vs. the model going silent.
        if (isNotEmpty()) append("\nAssistant: ")
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> = error("LiteRT does not support image generation in 22A")

    /**
     * Translate the LiteRT-LM SDK's raw native error message into a user-actionable
     * exception. The SDK throws bare `RuntimeException` with messages like
     * "Status Code: 3. Message: Input token ids are too long. Exceeding the maximum
     * number of tokens allowed: 4610 >= 4096" — technically correct but unhelpful for
     * users on a chat surface.
     */
    private fun translateSdkError(t: Throwable, effectiveMaxNumTokens: Int): Throwable {
        // Typed exception from the runtime — the structural diagnosis already happened.
        // Vision-unavailable here means BOTH "GPU vision tried and failed" AND "text-only
        // retry also failed", i.e. the model truly cannot load on this device's chip class
        // (typically Adreno 7xx + One UI / OriginOS + multimodal Gemma — upstream LiteRT-LM
        // issue #2292, OpenGL fallback's CreateSharedMemoryManager is UNIMPLEMENTED).
        if (t is LiteRtVisionUnavailableException) {
            return RuntimeException(
                "This multimodal model could not be loaded on your device. The GPU vision " +
                    "encoder failed (a known upstream LiteRT-LM issue on Adreno 7xx GPUs + " +
                    "OEM ROMs that restrict vendor library access), and the text-only " +
                    "fallback ALSO failed. Pick a text-only model from Settings → Local · " +
                    "LiteRT (Qwen2.5-1.5B-Instruct is the most reliable) or try a newer " +
                    "device. If a future LiteRT-LM SDK adds an OpenGL fallback path, an " +
                    "app update should pick it up automatically.",
                t,
            )
        }
        // Walk the cause chain too — LiteRtRuntime wraps the SDK error inside a
        // RuntimeException of its own ("LiteRT engine could not load this model on
        // this device's GPU OR CPU. … Underlying: …"), so the SDK's own text only
        // appears in the inner cause. Concatenate so the regex catches either layer.
        val joined = generateSequence<Throwable>(t) { it.cause }
            .map { it.message.orEmpty() }
            .joinToString("\n")

        // Context-length overflow. The numbers in the message tell us the actual
        // input vs. the limit; surface both plus what to do next.
        val overflow = Regex("""(\d+)\s*>=\s*(\d+)""").find(joined)
        if (joined.contains("Input token ids are too long", ignoreCase = true) ||
            (joined.contains("Status Code: 3", ignoreCase = true) && overflow != null)) {
            val (have, limit) = overflow?.let { it.groupValues[1] to it.groupValues[2] }
                ?: ("?" to effectiveMaxNumTokens.toString())
            return RuntimeException(
                "This model can only hold $limit tokens of context, but the conversation " +
                    "needs $have. Tap /new to start a fresh chat, switch to a model with a " +
                    "larger context (e.g. Gemma 4 E2B = 32k), OR raise \"Max context\" in " +
                    "Settings → Local · LiteRT if your model file supports it.",
                t,
            )
        }

        // Vision-executor failure. The SDK's stack trace points at
        // `vision_litert_compiled_model_executor.cc` when the model has vision
        // tensors but the runtime couldn't allocate the GPU vision encoder. The
        // pre-flight check covers force-CPU, but this catches the case where the
        // user has GPU enabled and it STILL fails (older device, GPU compute path
        // not supported for the model's vision config). Recovery: pick text-only.
        if (joined.contains("vision_litert_compiled_model_executor", ignoreCase = true) ||
            joined.contains("vision_litert", ignoreCase = true)) {
            return RuntimeException(
                "This model is multimodal (vision) and the GPU vision executor failed " +
                    "to initialise on this device. The most reliable workaround on devices " +
                    "without compatible GPU compute is to pick a text-only model: " +
                    "Gemma3-1B-IT or Qwen2.5-1.5B-Instruct " +
                    "from the catalog in Settings → Local · LiteRT.",
                t,
            )
        }

        // Anything else — keep the original; GenerationHandler's wrapper already
        // strips the stack trace from the LLM-facing envelope.
        return t
    }

    companion object {
        /** In-chat note shown once when the user attached image(s) to a vision-capable model
         *  whose vision encoder could not initialise on this device (text-only fallback). */
        private const val VISION_DROPPED_NOTE =
            "[Note: this model's vision encoder is unavailable on this device, so attached " +
                "images were not analysed. Replying from text only.]\n\n"

        /** Hard char-cap for the joined SYSTEM-message text. Tight on purpose: we
         *  want the user's actual system prompt ("You are X") to land, but NOT
         *  agent-core's auto-loaded skill body (~3-5k tokens of persona + tool
         *  docs that small models can't usefully consume). 500 chars ≈ 125 tokens. */
        private const val SYSTEM_MESSAGE_CHAR_BUDGET = 500

        /** Hard char-cap for the rendered ChatML history. ~3000 chars ≈ 750 tokens. */
        private const val HISTORY_CHAR_BUDGET = 3000

        /** Rough chars-per-token used to turn a model's token context into a char budget. */
        private const val CHARS_PER_TOKEN = 4

        /** The engine init is never measured: a cold CPU load takes 10-60 s, and a GPU start that
         *  fails and falls back to the CPU pays for both. */
        private const val ENGINE_INIT_ALLOWANCE_MS = 120_000L

        /** For a model whose prompt speed was never measured. */
        private const val UNMEASURED_SILENT_WORK_CAP_MS = 300_000L

        /** However slow the last measurement, silence is never vouched for longer than this. */
        private const val MAX_SILENT_WORK_CAP_MS = 900_000L

        /**
         * How long a stream vouches for an engine that has not delivered its first message yet:
         * the engine init plus twice the prompt read this model's last measured speed predicts,
         * or a generous default when it was never measured. [prefillTokensPerSecond] is the
         * persisted sample, counted at [CHARS_PER_TOKEN] like [promptChars] here.
         */
        internal fun silentWorkCapMs(promptChars: Int, prefillTokensPerSecond: Double?): Long {
            val tokensPerSecond = prefillTokensPerSecond?.takeIf { it > 0.0 && it.isFinite() }
                ?: return UNMEASURED_SILENT_WORK_CAP_MS
            val readMs = promptChars.toDouble() / CHARS_PER_TOKEN / tokensPerSecond * 1000.0
            return (ENGINE_INIT_ALLOWANCE_MS + 2 * readMs)
                .coerceAtMost(MAX_SILENT_WORK_CAP_MS.toDouble())
                .toLong()
        }

        /**
         * Char budget for the joined native tool declarations, scaled to the model's
         * context the way the system prompt and history already are.
         *
         * Declarations are prompt text: the chat template renders every one of them ahead
         * of the conversation. Leaving them uncapped let an assistant with a large enabled
         * tool set push tens of thousands of characters of JSON schema into a model whose
         * whole context is a few thousand tokens, which is far more than the 3.5k chars
         * system + history are allowed between them.
         *
         * Half the context is reserved for the response; the system prompt and history
         * budgets come off the input half first, and the declarations get what is left.
         */
        internal fun toolDeclarationCharBudget(contextTokens: Int): Int =
            (contextTokens * CHARS_PER_TOKEN / 2) -
                SYSTEM_MESSAGE_CHAR_BUDGET -
                HISTORY_CHAR_BUDGET

        /**
         * The context the engine is actually configured with: what was asked for, clamped to
         * the ceiling the model file can hold. Every part of the prefill is budgeted against
         * this one number, so the prompt can never be built for a context larger than the
         * engine that receives it.
         */
        internal fun engineContextTokens(requestedMaxTokens: Int, contextCeiling: Int?): Int =
            contextCeiling?.let { minOf(requestedMaxTokens, it) } ?: requestedMaxTokens

        /**
         * The context the engine gets for [modelId]: the user's [maxTokensOverride], else the
         * model's curated default, clamped to the model's real ceiling ([engineContextTokens]).
         * That ceiling comes from the most trustworthy source first:
         *   1. what the file declares about itself ([declaredCeiling], LlmMetadataProto field 5),
         *   2. the `ekvNNNN` marker its packager put in the filename,
         *   3. our curated table.
         * This is NOT advisory. `EngineConfig.maxNumTokens` is taken on trust by the engine, so
         * a value above the KV cache the file was built for makes prefill run off the end of
         * that cache and fault inside the native executor: SIGSEGV on the execution thread,
         * nothing catchable, process gone. "The underlying KV cache size still caps it" is not
         * true, and that assumption is what once let a 32000-token setting reach a 2048-token
         * model.
         */
        internal fun engineContextFor(modelId: String, declaredCeiling: Int?, maxTokensOverride: Int?): Int {
            val config = LiteRtModelDefaults.forModelFile(modelId)
            val ceiling = declaredCeiling
                ?: LiteRtModelDefaults.contextCeilingFromFileName(modelId)
                ?: config.maxContextLength
            return engineContextTokens(maxTokensOverride ?: config.maxTokens, ceiling)
        }

        /**
         * A turn's token usage. The 0.13.1 SDK counts the tokens its conversation holds
         * (Conversation.getTokenCount: prefill plus decode) but not how they split between the
         * prompt and the reply, so the reply is estimated at [CHARS_PER_TOKEN] chars a token
         * from [replyChars] and the prompt is the rest of [tokensAfter], [tokensBefore] of it
         * reused from the warm cache. Without those counts it is all estimated from the text at
         * the same rate: [promptChars] the whole prompt (system, tools, history), [newChars] the
         * part this turn sent.
         */
        internal fun turnUsage(
            promptChars: Int,
            newChars: Int,
            replyChars: Int,
            tokensBefore: Int?,
            tokensAfter: Int?,
        ): TokenUsage {
            val reply = estimatedTokens(replyChars)
            if (tokensBefore != null && tokensAfter != null && tokensAfter >= tokensBefore) {
                val completion = reply.coerceAtMost(tokensAfter - tokensBefore)
                return TokenUsage(
                    promptTokens = tokensAfter - completion,
                    completionTokens = completion,
                    cachedTokens = tokensBefore,
                    totalTokens = tokensAfter,
                )
            }
            val prompt = estimatedTokens(promptChars)
            return TokenUsage(
                promptTokens = prompt,
                completionTokens = reply,
                cachedTokens = (prompt - estimatedTokens(newChars)).coerceAtLeast(0),
                totalTokens = prompt + reply,
            )
        }

        private fun estimatedTokens(chars: Int): Int = (chars + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN

        /**
         * The text a user turn is signed by for the warm-cache check: its text parts without
         * the leading `<context>` block the host attaches to the newest user message only
         * (exact injected shape). Signing that block made the previous user turn look edited
         * on every request, so every turn went cold. The model still gets the block.
         */
        internal fun userTurnSignatureText(parts: List<UIMessagePart>): String =
            parts.filterIsInstance<UIMessagePart.Text>()
                .dropWhile { it.text.startsWith("<context>\n") && it.text.endsWith("\n</context>\n\n") }
                .joinToString("") { it.text }
    }
}
