package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.usage.generateBackgroundText
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import me.rerere.ai.core.plus
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.agent.StreamRetryBudget
import me.rerere.ai.agent.ports.AgentStrings
import me.rerere.ai.agent.ports.AgentLogSink
import me.rerere.ai.logging.AILogging
import me.rerere.common.android.Logging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.service.AgentOverlay
import me.rerere.rikkahub.service.agentOverlayStatus
import me.rerere.rikkahub.service.RikkaAccessibilityService
import me.rerere.rikkahub.service.backgroundTextGenerationParams
import me.rerere.rikkahub.service.fromLastDailyBrief
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ResponseStreamErrorException
import me.rerere.ai.provider.stream.ContentBlockedException
import me.rerere.ai.provider.stream.PromptBlockedException
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.SentContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.ai.ui.wasTruncated
import me.rerere.ai.ui.limitContext
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.splitApiKeys
import me.rerere.ai.util.redactSecrets
import me.rerere.ai.agent.ports.ConversationHistory
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.MessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.model.withoutSentContexts
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.ai.agent.ports.MemoryPromptBlock
import me.rerere.rikkahub.data.ai.tools.buildToolSearchTool
import me.rerere.rikkahub.data.ai.tools.exposedTools
import me.rerere.rikkahub.data.ai.tools.ToolResultProvenance
import me.rerere.rikkahub.data.ai.tools.withApprovalPolicy
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.ai.metadata.resolveContextLength
import me.rerere.rikkahub.data.ai.local.LocalContextStore
import me.rerere.rikkahub.data.ai.local.LocalPromptBudget
import me.rerere.rikkahub.data.ai.local.LocalTurn
import me.rerere.rikkahub.data.ai.local.OnDeviceFacts
import me.rerere.rikkahub.data.ai.local.declarationChars
import me.rerere.rikkahub.data.ai.local.rankLocalTools
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.requestHeadersOf
import me.rerere.ai.agent.ports.MemorySnapshot
import me.rerere.ai.agent.ports.AgentMemory
import me.rerere.rikkahub.utils.toLocalString
import java.io.File
import java.io.IOException
import java.time.LocalDate
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "GenerationHandler"

/**
 * Per-tool envelope FLOOR overrides: a sub-agent wait is already bounded by
 * the child's own timeoutSeconds, so the turn clock must not chop the wait short (the
 * child kept producing anyway; only its result was dropped).
 */
internal val TOOL_ENVELOPE_OVERRIDE_MS = mapOf(
    "subagent_dispatch" to 15L * 60 * 1000,
    // Deep mode budgets 12 min (ResearchTool.DEEP_BUDGET_MS), but the
    // default turn envelope is 10. Without this floor the run was cancelled by its own
    // host at 10 min and surfaced as tool_cancelled_wall_clock, so the flagship research
    // mode could never use the budget it advertises.
    "deep_research" to 13L * 60 * 1000,
    // A music service answers only when the whole track is done (VideoGenRepository reads for up
    // to 6 min), so the turn clock alone cut a paid track off.
    "generate_music" to 7L * 60 * 1000,
    // A recording runs as long as it was asked to (up to 30 min); cut by the turn clock it stopped
    // early and its path never reached the model.
    "record_audio" to me.rerere.rikkahub.data.ai.tools.local.RECORD_MAX_MS + 60_000L,
)

/**
 * The effective per-tool envelope: max(remaining turn budget, override floor). A recording
 * ([TURN_CLOCK_EXEMPT_TOOLS]) whose turn is already over gets 0 and is skipped: its floor is for one
 * that starts in time, and several in one model response would otherwise each run their full length
 * past the turn clock (the deadline already counts what earlier recordings gave back, capped).
 */
internal fun toolEnvelopeMs(toolName: String, remainingMs: Long): Long {
    if (toolName in TURN_CLOCK_EXEMPT_TOOLS && remainingMs <= 0L) return 0L
    return maxOf(remainingMs, TOOL_ENVELOPE_OVERRIDE_MS[toolName] ?: Long.MIN_VALUE)
}

/** Tools whose running time is not the turn's: a recording lasts as long as he asked for. */
private val TURN_CLOCK_EXEMPT_TOOLS = setOf("record_audio")

/**
 * The turn's deadline after [toolName] ran for [tookMs]: an exempt tool's time is given back, so
 * "record the meeting, then summarise it" is still one turn after a 30-minute recording. At most
 * one recording's length ([me.rerere.rikkahub.data.ai.tools.local.RECORD_MAX_MS]) is given back a
 * turn in all ([givenBackMs]: what this turn already got), so the turn clock still ends a chain of
 * recordings instead of letting the mic run for hours.
 */
internal fun deadlineAfterTool(deadlineMs: Long, toolName: String, tookMs: Long, givenBackMs: Long): Long {
    if (toolName !in TURN_CLOCK_EXEMPT_TOOLS) return deadlineMs
    val left = (me.rerere.rikkahub.data.ai.tools.local.RECORD_MAX_MS - givenBackMs).coerceAtLeast(0L)
    return deadlineMs + tookMs.coerceIn(0L, left)
}

/**
 * One user turn's clock, shared by its re-entries (a failover, a context-limit retry, a reflection
 * retry): the deadline with what recordings gave back to it ([givenBackMs]). A retry that carried
 * only the first attempt's deadline lost a 30-minute recording's give-back, so a provider error at
 * the summary step after the recording ended the turn "out of time".
 */
class TurnClock(@Volatile var deadlineMs: Long) {
    @Volatile
    var givenBackMs: Long = 0L
}

/**
 * The turn budget is an ABSOLUTE deadline. A retry (context limit,
 * failover, reflection) re-enters the loop, and a clock that restarted per attempt turned a
 * nominal 10-minute turn into 30+. Pure arithmetic so the rule is testable without a Context.
 */
internal fun turnDeadlineFrom(startedAtMs: Long, budgetMs: Long = ToolRuntimeLimits.turnBudgetMs): Long =
    startedAtMs + budgetMs

/** Budget left for a tool envelope; never negative. */
internal fun remainingTurnMs(deadlineMs: Long, nowMs: Long): Long =
    (deadlineMs - nowMs).coerceAtLeast(0L)

/** True once the turn's absolute deadline has passed. */
internal fun isTurnExpired(deadlineMs: Long, nowMs: Long): Boolean = nowMs > deadlineMs

/**
 * The rule that was missing: a turn cut off by the token limit must not
 * execute tools. Its tool calls were streamed under a truncated budget, so their arguments may
 * be incomplete, and executing one runs a side effect the user never saw the intent of. Pure so
 * the rule is testable without the loop.
 */
internal fun truncatedTurnBlocksTools(lastMessage: UIMessage?): Boolean =
    lastMessage != null &&
        lastMessage.wasTruncated() &&
        lastMessage.getTools().any { !it.isExecuted }

/**
 * The wire budget is BYTES, not Kotlin Chars. A char count lets a CJK
 * result (≈1 token per char) put ~32K tokens into a request where ASCII puts ~8K, so the same
 * "32K cap" was four times larger for Chinese than for English.
 *
 * A surrogate pair is 4 UTF-8 bytes; counting the high half as 3 and the low half as 1 keeps the
 * total right without allocating an array.
 */
private fun utf8CharCost(ch: Char): Int {
    val code = ch.code
    return when {
        code < 0x80 -> 1
        code < 0x800 -> 2
        code in 0xD800..0xDBFF -> 3 // high surrogate: its low half adds 1, so a pair is 4
        code in 0xDC00..0xDFFF -> 1
        else -> 3
    }
}

/** UTF-8 byte length of [text], without allocating. */
internal fun utf8Length(text: String): Int {
    var bytes = 0
    for (ch in text) bytes += utf8CharCost(ch)
    return bytes
}

/** Largest prefix index whose UTF-8 length fits in [maxBytes]; never splits a surrogate pair. */
internal fun byteBoundedPrefixEnd(text: String, maxBytes: Int): Int {
    var bytes = 0
    var index = 0
    while (index < text.length) {
        val cost = utf8CharCost(text[index])
        if (bytes + cost > maxBytes) break
        bytes += cost
        index++
    }
    // The pair is 4 bytes split as 3 + 1: if the low half did not fit, the high half is already
    // counted and the prefix would end inside the pair. Step back over it.
    if (index in 1 until text.length &&
        Character.isHighSurrogate(text[index - 1]) &&
        Character.isLowSurrogate(text[index])
    ) {
        index--
    }
    return index
}

/** Smallest suffix start whose UTF-8 length fits in [maxBytes], and at least [floor]. */
internal fun byteBoundedSuffixStart(text: String, maxBytes: Int, floor: Int): Int {
    var bytes = 0
    var index = text.length
    while (index > floor) {
        val cost = utf8CharCost(text[index - 1])
        if (bytes + cost > maxBytes) break
        bytes += cost
        index--
    }
    // If the cut landed between a high and a low surrogate, move past the orphaned half.
    if (index in 1 until text.length && Character.isLowSurrogate(text[index])) index++
    return index
}

/**
 * Split a ready batch into runs: CONSECUTIVE parallelSafe tools share a run
 * (executed concurrently when the run has >1 member); everything else is a single-item
 * sequential run, in original order. All-safe and all-sequential batches are unchanged.
 */
internal fun <T> partitionParallelRuns(
    items: List<T>,
    isParallelSafe: (T) -> Boolean,
): List<Pair<Boolean, List<T>>> {
    val out = mutableListOf<Pair<Boolean, List<T>>>()
    var i = 0
    while (i < items.size) {
        if (isParallelSafe(items[i])) {
            var j = i + 1
            while (j < items.size && isParallelSafe(items[j])) j++
            out += true to items.subList(i, j)
            i = j
        } else {
            out += false to listOf(items[i])
            i++
        }
    }
    return out
}

/**
 * The enforced cap, in UTF-8 bytes. This replaced a char cap of the same
 * nominal size: a char count let a CJK result put ~4x the tokens on the wire for the same number.
 */
internal const val MAX_TOOL_OUTPUT_BYTES = 32 * 1024
private const val TOOL_OUTPUT_PREVIEW_CHARS = 4 * 1024

/** Spill files from `maybeTruncateToolOutput` are capped at this size (UTF-8 bytes). */
private const val MAX_TOOL_OUTPUT_FILE_BYTES = 5 * 1024 * 1024

// Stream liveness + retry budget.
// A provider that opens the SSE stream and then never sends a token used to stall the turn
// for the full 10-minute wall-clock budget with no error to retry on. The watchdog turns
// both "no first token" and "tokens stopped" into an IOException so the existing retry
// policy (and provider failover) can recover. Retry delays honour a provider hint when one
// is present in the error text, add bounded jitter, and stop retrying once the total wait
// budget would be exceeded instead of stacking delays forever.
internal const val GENERATION_STREAM_FIRST_CHUNK_TIMEOUT_MS = 120_000L
internal const val GENERATION_STREAM_CHUNK_INACTIVITY_TIMEOUT_MS = 60_000L
internal const val STREAM_INACTIVITY_TIMEOUT_MESSAGE = "Model stream inactivity timeout"

/** A thinking model may think before its first word; it gets this long instead. */
internal const val GENERATION_STREAM_FIRST_CHUNK_TIMEOUT_THINKING_MS = 180_000L

/** Retries for a stream that went silent: one, so a dead connection surfaces in minutes, not ten. */
internal const val MAX_STALL_RETRIES = 1

/**
 * Retries for a model on the phone: one. Each retry reads the whole prompt again, which takes
 * minutes on a phone, and an on-device failure (memory, a template the engine cannot take) mostly
 * repeats the same way.
 */
internal const val MAX_ON_DEVICE_STREAM_RETRIES = 1

/** The stream retries a request to [provider] gets: [configured], capped for a model on the phone. */
internal fun streamRetriesFor(provider: ProviderSetting, configured: Int): Int =
    if (provider.isOnDevice()) configured.coerceAtMost(MAX_ON_DEVICE_STREAM_RETRIES) else configured

/**
 * The thinking level for one step of a turn. The first step answers the owner and keeps the
 * assistant's level; later steps mostly read tool results and pick the next action, so they
 * think lightly. Only where the effort is a per-request field that leaves the cached prompt
 * alone (OpenAI-compatible hosts); Claude and Gemini keep one level for the whole turn.
 */
internal fun stepReasoningLevel(
    base: me.rerere.ai.core.ReasoningLevel,
    stepIndex: Int,
    enabled: Boolean,
    perRequestEffort: Boolean,
): me.rerere.ai.core.ReasoningLevel {
    if (!enabled || !perRequestEffort || stepIndex == 0) return base
    if (!base.isEnabled || base == me.rerere.ai.core.ReasoningLevel.AUTO) return base
    return if (base.ordinal > me.rerere.ai.core.ReasoningLevel.LOW.ordinal) me.rerere.ai.core.ReasoningLevel.LOW else base
}

/**
 * Hosts where a lower effort on later steps is known to be accepted and leaves the cached
 * prompt alone: DeepSeek's own API (low/high/max, checked at api-docs.deepseek.com). Elsewhere
 * a model can reject "low" (OpenAI's pro models) or a proxy can lose its prompt cache to a
 * changed thinking setting (Claude through OpenRouter).
 */
internal fun stepEffortHostAllowed(baseUrl: String): Boolean =
    okhttp3.HttpUrl.Companion.run { baseUrl.toHttpUrlOrNull() }?.host?.lowercase() == "api.deepseek.com"

internal fun firstChunkTimeoutFor(level: me.rerere.ai.core.ReasoningLevel): Long = when (level) {
    me.rerere.ai.core.ReasoningLevel.OFF -> GENERATION_STREAM_FIRST_CHUNK_TIMEOUT_MS
    // A high or max effort can think for minutes before its first word (gpt-5/o-series pro).
    me.rerere.ai.core.ReasoningLevel.HIGH -> 300_000L
    me.rerere.ai.core.ReasoningLevel.XHIGH, me.rerere.ai.core.ReasoningLevel.MAX -> 600_000L
    else -> GENERATION_STREAM_FIRST_CHUNK_TIMEOUT_THINKING_MS
}

/**
 * The longest quiet gap after the first chunk. A thinking model can pause between thought
 * summaries for more than a minute, and a stall after real output ends the turn without a retry.
 */
internal fun chunkGapTimeoutFor(level: me.rerere.ai.core.ReasoningLevel): Long = when (level) {
    me.rerere.ai.core.ReasoningLevel.OFF -> GENERATION_STREAM_CHUNK_INACTIVITY_TIMEOUT_MS
    me.rerere.ai.core.ReasoningLevel.AUTO,
    me.rerere.ai.core.ReasoningLevel.LOW,
    me.rerere.ai.core.ReasoningLevel.MEDIUM -> 90_000L
    me.rerere.ai.core.ReasoningLevel.HIGH -> 120_000L
    me.rerere.ai.core.ReasoningLevel.XHIGH, me.rerere.ai.core.ReasoningLevel.MAX -> 180_000L
}

/**
 * How far heartbeats may stretch the wait for the first real chunk, as a multiple of the
 * first-chunk allowance: a host that keeps saying "working" is given time, a host that only
 * pings forever still ends.
 */
internal const val HEARTBEAT_FIRST_CHUNK_STRETCH = 4L

/**
 * The longest quiet gap for a model on the phone. Its heartbeats are real progress (a prompt
 * slice read, a token), and on a slow phone one prompt slice of a long chat can take most of a
 * minute; the cloud gap would end a turn that is working.
 */
internal const val ON_DEVICE_CHUNK_GAP_MS = 180_000L

internal fun chunkGapTimeoutFor(level: me.rerere.ai.core.ReasoningLevel, onDevice: Boolean): Long =
    if (onDevice) maxOf(chunkGapTimeoutFor(level), ON_DEVICE_CHUNK_GAP_MS) else chunkGapTimeoutFor(level)

/**
 * How long heartbeats alone may hold the wait for the first real chunk. None for a model on the
 * phone: its heartbeats come from prompt progress, so a cold read of a long chat on a slow phone
 * is work, not a host pinging forever, and the turn's deadline still ends it.
 */
internal fun heartbeatCeilingFor(level: me.rerere.ai.core.ReasoningLevel, onDevice: Boolean): Long? =
    if (onDevice) null else firstChunkTimeoutFor(level) * HEARTBEAT_FIRST_CHUNK_STRETCH

private fun isStallFailure(failure: Throwable): Boolean =
    generateSequence(failure) { it.cause }.take(8).any { it.message?.contains(STREAM_INACTIVITY_TIMEOUT_MESSAGE) == true }

private val USER_CANCELLATION_MARKERS = listOf(
    "canceled by user",
    "cancelled by user",
    "user_canceled",
    "user_cancelled",
)

// A deterministic 4xx will not succeed on retry, so retrying it just burns quota and delay for
// an outcome that was never going to change. These four are the exceptions: they signal a
// transient condition (timeout, conflict, precondition, rate limit) rather than a request that
// is permanently invalid.
private val RETRYABLE_4XX_STATUS_CODES = setOf(408, 409, 425, 429)

private fun isCancellationFailure(failure: Throwable): Boolean =
    generateSequence(failure) { it.cause }
        .take(8)
        .any { cause ->
            cause is CancellationException ||
                USER_CANCELLATION_MARKERS.any { marker ->
                    cause.message?.contains(marker, ignoreCase = true) == true
                }
        }

/**
 * SOTA round C - one fast-model call that drafts the execution plan for [userText], on
 * [plannerModel] (see [optionalHelperModel]: never a model on the phone).
 * Returns null on any failure (timeout, unparseable output); the turn then runs plan-less.
 * Never swallows cancellation.
 */
private suspend fun planTurn(
    userText: String,
    tools: List<Tool>,
    settings: Settings,
    plannerModel: Pair<Model, ProviderSetting>,
    providerManager: ProviderManager,
): List<String>? = withTimeoutOrNull(20_000) {
    try {
        val (planner, provider) = plannerModel
        val handler = providerManager.getProviderByType(provider)
        val result = handler.generateBackgroundText(
            source = "planning",
            providerSetting = provider,
            messages = listOf(UIMessage.user(PlanningPass.buildPrompt(userText, tools.map { it.name }))),
            // The planner emits a small JSON array of queries.
            params = backgroundTextGenerationParams(planner, settings.fastModelReasoningLevel)
                .copy(maxTokens = 1_024),
        )
        PlanningPass.parsePlan(result.message.toText())
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.w(TAG, "planning pass failed; continuing without a plan", e)
        null
    }
}

/**
 * The planning pass' [steps] as the request carries them. It names update_plan only when the model
 * has it ([canUpdate]): a model on the phone may have no room for it in its tool set.
 */
internal fun draftPlanBlock(steps: List<String>, canUpdate: Boolean): String =
    "## Draft plan (adopt, edit or replace it" + (if (canUpdate) " with update_plan" else "") + ")\n" +
        steps.mapIndexed { index, step -> "${index + 1}. $step" }.joinToString("\n")

/**
 * A clean stream close counts as success only when the stream
 * produced meaningful output. Every SSE transport synthesizes a bookkeeping Finish chunk on a
 * clean close, so "any chunk arrived" no longer distinguishes a real reply: a content-free
 * close (intermittent proxy drop before the first token, empty 200 body) must be reported
 * like any other transport failure so the retry policy can recover it. The retry budget
 * bounds the unrecognized-part-shapes case, which looks identical from here.
 */
internal fun shouldReportEmptyGenerationStream(receivedMeaningfulOutput: Boolean): Boolean =
    !receivedMeaningfulOutput

internal fun shouldRetryGenerationStreamFailure(
    failure: Throwable,
    retryAttempt: Long,
    maxRetries: Int,
    receivedMeaningfulOutput: Boolean,
    alternativeCredentialAvailable: Boolean = false,
): Boolean {
    // The provider already ran its own retry ladder; running it again only multiplies the wait.
    if (generateSequence(failure) { it.cause }.take(8).any { it is me.rerere.ai.util.ProviderRetriesExhaustedException }) {
        return false
    }
    if (receivedMeaningfulOutput || retryAttempt >= maxRetries.coerceAtLeast(0).toLong()) {
        return false
    }
    if (isStallFailure(failure) && retryAttempt >= MAX_STALL_RETRIES) {
        return false
    }
    if (failure is ResponseStreamErrorException || failure is PromptBlockedException ||
        failure is ContentBlockedException || failure.isContextLimitError()
    ) {
        return false
    }
    if (isAuthKeyFailure(failure)) {
        // 401/402/403 parks the exact key that failed (02-F1). If the
        // provider carries another key, one re-dispatch rotates to it inside the same turn;
        // streamText re-reads keyRoulette.next() on every collection, and the parked key is
        // filtered out. With a single key the retry would replay the same dead credential,
        // so it stays terminal.
        return alternativeCredentialAvailable
    }
    if (isNonRetryableClientError(failure)) {
        return false
    }
    if (isQuotaExhaustedFailure(failure)) {
        return false
    }
    // Retry provider, parsing, and local processing failures alike. Cancellation is kept
    // out of the retry loop so stop-generation and parent-scope cancellation propagate.
    return !isCancellationFailure(failure)
}

// The raw key field for providers with credential rotation. Only these
// three settings carry one; every other provider is single-credential or keyless.
private fun ProviderSetting.configuredKeyField(): String = when (this) {
    is ProviderSetting.OpenAI -> apiKey
    is ProviderSetting.Google -> apiKey
    is ProviderSetting.Claude -> apiKey
    else -> ""
}

private fun ProviderSetting.hasRotatableCredentials(): Boolean =
    splitApiKeys(configuredKeyField()).size > 1

// Auth failures on the credential itself, as opposed to a bad request.
private fun isAuthKeyFailure(failure: Throwable): Boolean =
    statusCodeOf(failure) in AUTH_FAILURE_STATUS_CODES

private val AUTH_FAILURE_STATUS_CODES = setOf(401, 402, 403)

// A 4xx other than the RETRYABLE_4XX_STATUS_CODES exceptions is deterministic: the same
// request will fail the same way on every retry. 5xx and failures with no known status code
// (most providers don't attach one) keep the existing retry behaviour.
private fun isNonRetryableClientError(failure: Throwable): Boolean {
    val statusCode = statusCodeOf(failure) ?: return false
    return statusCode in 400..499 && statusCode !in RETRYABLE_4XX_STATUS_CODES
}

internal fun statusCodeOf(failure: Throwable): Int? =
    generateSequence(failure) { it.cause }
        .take(8)
        .filterIsInstance<HttpException>()
        .firstOrNull()
        ?.statusCode

// 429 is normally in RETRYABLE_4XX_STATUS_CODES because it usually signals ordinary rate
// limiting, which is worth retrying. But a 429 that also carries a RESOURCE_EXHAUSTED marker
// means the account is quota-blocked server-side (CCA returns this instantly): the same
// request will fail the same way on every retry, so retrying just burns time and requests.
private val QUOTA_EXHAUSTED_MARKERS = listOf(
    "resource exhausted",
    "resource has been exhausted",
)

private fun isQuotaExhaustedFailure(failure: Throwable): Boolean {
    val statusCode = generateSequence(failure) { it.cause }
        .take(8)
        .filterIsInstance<HttpException>()
        .firstOrNull()
        ?.statusCode
    if (statusCode != 429) {
        return false
    }
    return generateSequence(failure) { it.cause }
        .take(8)
        .any { cause ->
            val text = (cause.message.orEmpty() + " " + cause.toString())
                .lowercase()
                .replace('_', ' ')
            QUOTA_EXHAUSTED_MARKERS.any { marker -> marker in text }
        }
}

/**
 * Wire-up round - cross-provider failover classification. Called only after the in-provider
 * transport retry loop AND the context-limit compaction retry were exhausted, so any
 * failure that still surfaces with a retryable shape is a failover candidate. Returns a
 * short reason for the status line, or null for deterministic failures (auth, bad request)
 * and user-driven cancellation - switching providers cannot fix those.
 */
private val MISSING_ITEM_RE = Regex("""item [^.]{0,80}not found""", RegexOption.IGNORE_CASE)

internal fun failoverReasonFor(failure: Throwable): String? {
    if (isCancellationFailure(failure)) return null
    val causes = generateSequence(failure) { it.cause }.take(8).toList()
    val statusCode = causes
        .filterIsInstance<HttpException>()
        .firstOrNull()
        ?.statusCode
        // An in-stream provider error carries no HTTP status, so
        // the transient ones (rate_limit_*/overloaded/insufficient_quota/5xx) were invisible
        // here and the turn ended instead of failing over to a healthy fallback.
        ?: causes
            .filterIsInstance<me.rerere.ai.provider.providers.openai.ResponseStreamErrorException>()
            .firstOrNull()
            ?.statusCode
    if (statusCode != null) {
        return when {
            statusCode == 429 -> "rate limited"
            statusCode in 500..599 -> "server error $statusCode"
            // Responses with store=false: a replayed item id the server never kept. The request is
            // wrong, not the model; calling it "model not found" sent the owner hunting a typo.
            statusCode == 404 && causes.any { MISSING_ITEM_RE.containsMatchIn(it.message.orEmpty()) } ->
                "stale item reference"
            statusCode == 404 -> "model not found"
            statusCode == 408 || statusCode == 409 || statusCode == 425 -> "transient error $statusCode"
            // A rejected credential is deterministic for THIS
            // provider but not for the account: ProviderRegistry already parks the failing
            // provider's key, and a fallback with its own key would have answered. Returning
            // null here ended the turn instead of trying it.
            statusCode == 401 || statusCode == 402 || statusCode == 403 ->
                "auth rejected ($statusCode)"
            // OpenAI, Anthropic and Gemini all report a too-long request as HTTP 400. This branch
            // used to return null for it before the context-limit check below was ever reached,
            // so a fallback with a bigger window was never tried.
            failure.isContextLimitError() -> "context limit"
            else -> null
        }
    }
    // A prompt block is deterministic for the same provider, but the content
    // may well be answerable elsewhere: keep it eligible for the failover chain.
    if (causes.any { it is PromptBlockedException }) return "prompt blocked"
    // An output-side block is the same shape: deterministic here, failover ok.
    if (causes.any { it is ContentBlockedException }) return "content blocked"
    if (failure.isContextLimitError()) return "context limit"
    // The provider stopped the reply on its side (DeepSeek short of resources): a reply that had
    // text is continued on the failure path first, since canFailoverFromTail refuses it.
    if (causes.any { it is me.rerere.ai.provider.stream.ProviderInterruptedException }) return "provider interrupted"
    val transport = causes.any { cause ->
        cause is java.net.SocketTimeoutException ||
            cause is java.net.ConnectException ||
            cause is java.net.UnknownHostException ||
            // A stream that closed before its terminal marker is a
            // transport failure and belongs in the failover chain like the rest.
            cause is me.rerere.ai.provider.stream.StreamClosedBeforeTerminalException
    }
    if (transport) return "connection error"
    return null
}

/**
 * Wire-up round - "models tried" suffix for the final error card when failover ran
 * (index > 0): primary first, then each model actually attempted, deduped and bounded.
 */
internal fun failoverAttemptNames(chain: List<Uuid>, index: Int, nameOf: (Uuid) -> String?): String? {
    if (index <= 0 || chain.isEmpty()) return null
    val names = chain.take(index + 1)
        .mapNotNull(nameOf)
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinct()
    if (names.isEmpty()) return null
    return names.joinToString(" -> ").take(160)
}


/**
 * Per-item liveness watchdog: the first chunk may legitimately
 * take longer (long prompt/prefill) than the gap between streamed chunks. Both stalls are
 * converted into an [java.io.IOException] so the retry policy engages instead of a turn
 * sitting silently until the wall-clock cap.
 */
internal fun <T> kotlinx.coroutines.flow.Flow<T>.inactivityTimeout(
    firstChunkTimeoutMs: Long,
    chunkTimeoutMs: Long,
    /** The turn's end (elapsed-realtime ms): the stream stops there, keeping what arrived. */
    deadlineElapsedMs: Long? = null,
    now: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    onDeadline: () -> Unit = {},
    /**
     * A keep-alive item (a lifecycle event that proves the model is working): it is not passed
     * on. Before the first real chunk it keeps the wait alive up to [heartbeatCeilingMs]; after
     * it, it resets the gap between chunks.
     */
    isHeartbeat: (T) -> Boolean = { false },
    /** How long heartbeats alone may keep a stream waiting for its first real chunk, counted
     *  from the start; null for no ceiling (the turn's own deadline still applies). */
    heartbeatCeilingMs: Long? = firstChunkTimeoutMs * HEARTBEAT_FIRST_CHUNK_STRETCH,
    /** Called for each heartbeat that arrives before the first real chunk: the model is still at work on the prompt. */
    onHeartbeat: () -> Unit = {},
): kotlinx.coroutines.flow.Flow<T> = kotlinx.coroutines.flow.flow {
    kotlinx.coroutines.coroutineScope {
        val channel = this@inactivityTimeout.produceIn(this)
        try {
            var received = 0
            var lastItemAt: Long? = null
            val startedAt = now()
            while (true) {
                val idleMs = when {
                    received > 0 -> chunkTimeoutMs
                    // Only heartbeats so far: the model says it is working (silent reasoning), so
                    // each one buys another gap, up to a ceiling counted from the start.
                    lastItemAt != null -> {
                        val gap = maxOf(chunkTimeoutMs, firstChunkTimeoutMs - (now() - startedAt))
                        if (heartbeatCeilingMs == null) gap
                        else minOf(gap, heartbeatCeilingMs - (now() - startedAt)).coerceAtLeast(1L)
                    }
                    else -> firstChunkTimeoutMs
                }
                val leftMs = deadlineElapsedMs?.let { remainingTurnMs(it, now()) }
                val timeoutMs = if (leftMs != null) minOf(idleMs, leftMs) else idleMs
                val next = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                    channel.receiveCatching()
                }
                if (next == null && leftMs != null && leftMs <= idleMs) {
                    onDeadline()
                    break
                }
                if (next == null) {
                    throw java.io.IOException(
                        "$STREAM_INACTIVITY_TIMEOUT_MESSAGE: no chunk within ${timeoutMs}ms " +
                            "(received $received)",
                    )
                }
                val item = next.getOrNull() ?: break
                lastItemAt = now()
                if (isHeartbeat(item)) {
                    if (received == 0) onHeartbeat()
                    continue
                }
                received++
                emit(item)
            }
        } finally {
            channel.cancel()
        }
    }
}

private fun retryFailureReason(failure: Throwable): String =
    generateSequence(failure) { it.cause }
        .mapNotNull { it.message?.trim()?.takeIf(String::isNotBlank) }
        .firstOrNull()
        ?.replace(Regex("\\s+"), " ")
        ?.take(240)
        ?: failure.javaClass.simpleName

private fun clearRetryStatus(processingStatus: MutableStateFlow<String?>) {
    processingStatus.value = null
}

/**
 * Full-protocol follow-up (L2-F3): map the loop-exit state to the marker stamped on
 * the final assistant message. [forcedStop] wins when both flags are set; no flag at
 * all means the for-loop ran out of steps.
 */
internal fun resolveStopReason(forcedStop: String?, exitedNaturally: Boolean): String? = when {
    forcedStop != null -> forcedStop
    exitedNaturally -> null
    else -> "max_steps"
}

/**
 * A stopped turn's reply carries this marker. The loop cannot write it (a cancelled flow refuses
 * any further emission), so ChatService stamps it when it saves the stopped reply (withStopMark,
 * withRoomStopMark). Without it a user-stopped turn looked byte-identical
 * to a natural completion: cron/sub-agent runners recorded success and posted success
 * notifications for work the user had just interrupted. Downstream consumers (cron,
 * sub-agent, ledger, UI) treat [isCancelledTurn] as a terminal, non-success outcome.
 */
internal const val STOP_REASON_CANCELLED = "cancelled"

internal fun isCancelledTurn(stopReason: String?): Boolean = stopReason == STOP_REASON_CANCELLED

/** Continue after a task stopped between steps: carry on, without redoing what is done. */
internal const val CONTINUE_TASK_PROMPT =
    "[From the app] Carry on with the task from where it stopped. Check what is already done above " +
        "and do not repeat finished steps."

/** Forced stops that leave the user without a conclusion, so the model gets one last word. */
internal val WRAP_UP_STOP_REASONS = setOf("max_steps", "turn_budget", "loop_guard", "tool_errors")

/** Extra time the wrap-up reply may take after the turn's own limit. */
internal const val WRAP_UP_BUDGET_MS = 60_000L

/**
 * Whether a forced stop gets its wrap-up. A reason in [wrapUpStopReasons] always does. One the
 * caller's reflection takes over (in [WRAP_UP_STOP_REASONS] only) does when [decision] is true:
 * the reflection gave no guidance to retry with, so nothing else would sum the turn up.
 */
internal fun wrapUpWanted(stopReason: String?, wrapUpStopReasons: Set<String>, decision: Boolean?): Boolean = when {
    stopReason == null -> false
    stopReason in wrapUpStopReasons -> true
    else -> stopReason in WRAP_UP_STOP_REASONS && decision == true
}

/**
 * True when a turn the app ended ([stopReason]) has no closing words: the reply ends in a tool
 * call or has no text after its last tool. The model is then asked once for a summary.
 */
internal fun needsWrapUp(stopReason: String?, messages: List<UIMessage>): Boolean {
    if (stopReason !in WRAP_UP_STOP_REASONS) return false
    val reply = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return false
    val lastTool = reply.parts.indexOfLast { it is UIMessagePart.Tool }
    if (lastTool < 0) return reply.parts.none { it is UIMessagePart.Text && it.text.isNotBlank() }
    return reply.parts.drop(lastTool + 1).none { it is UIMessagePart.Text && it.text.isNotBlank() }
}

/** True when [request] ends with the assistant's own text (not a tool result). */
internal fun endsInAssistantText(request: List<UIMessage>): Boolean {
    val last = request.lastOrNull() ?: return false
    if (last.role != MessageRole.ASSISTANT) return false
    val part = last.parts.lastOrNull { it !is UIMessagePart.Reasoning }
    return part is UIMessagePart.Text && part.text.isNotBlank()
}

/** [messages] without the tool calls the wrap-up reply added after its first [partsBefore] parts. */
internal fun withoutWrapUpCalls(messages: List<UIMessage>, partsBefore: Int): List<UIMessage> {
    val last = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return messages
    val kept = last.parts.filterIndexed { index, part ->
        index < partsBefore || !(part is UIMessagePart.Tool && !part.isExecuted)
    }
    return if (kept.size == last.parts.size) messages else messages.dropLast(1) + last.copy(parts = kept)
}

/** The wire-only request for the wrap-up reply. */
internal fun wrapUpPrompt(stopReason: String): String {
    val why = when (stopReason) {
        "max_steps" -> "it used all its steps"
        "turn_budget" -> "it ran out of time"
        "loop_guard" -> "it kept repeating the same step"
        else -> "every tool call failed"
    }
    return "[From the app] This turn has ended because $why. Do not call any tools. In a few short " +
        "lines, tell the user what is done, what is left, and the next step to finish it."
}

/** After this many screen actions in a row changed nothing, the model is told so. */
internal const val NO_CHANGE_ACTIONS_LIMIT = 3

internal const val NO_CHANGE_NOTE =
    "[From the app] The last few screen actions changed nothing on screen. Look at the screen " +
        "(read_window_tree or take_screenshot) and try a different way instead of repeating them."

internal const val VERIFY_BEFORE_DONE_PROMPT =
    "[From the app] Your last screen action could not be confirmed. Check the screen once to " +
        "see whether it worked, then finish your answer with Verified or Not verified."

/** The output of [tool] as a JSON object (its first text part), or null. */
private fun toolOutputObject(tool: UIMessagePart.Tool): kotlinx.serialization.json.JsonObject? {
    val text = tool.output.filterIsInstance<UIMessagePart.Text>().firstOrNull()?.text ?: return null
    val body = if (text.startsWith("[untrusted ")) text.substringAfter('\n', "") else text
    if (!body.trimStart().startsWith("{")) return null
    return runCatching { Json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject }
        .onFailure { Log.d(TAG, "tool output is not a JSON object") }
        .getOrNull()
}

/** Whether a screen action changed the screen (its `after.screen_changed`), or null when it does not say. */
internal fun screenChangedOf(tool: UIMessagePart.Tool): Boolean? {
    val after = toolOutputObject(tool)?.get("after") as? kotlinx.serialization.json.JsonObject ?: return null
    return (after["screen_changed"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()
}

/**
 * One step's screen actions: how many reported no change, or null when one of them did change
 * the screen (the streak ends). Calls that are not screen actions do not count either way.
 */
internal fun unchangedScreenActions(executed: List<UIMessagePart.Tool>): Int? {
    val last = screenActionStreak(executed)
    return if (last.changed) null else last.trailingUnchanged
}

/** One step's screen actions: whether any changed the screen, and how many unchanged ones came after the last change. */
internal data class ScreenStreak(val changed: Boolean, val trailingUnchanged: Int)

internal fun screenActionStreak(executed: List<UIMessagePart.Tool>): ScreenStreak {
    var changed = false
    var trailing = 0
    for (tool in executed) {
        val did = screenChangedOf(tool) ?: continue
        if (did) {
            changed = true
            trailing = 0
        } else {
            trailing++
        }
    }
    return ScreenStreak(changed, trailing)
}

/**
 * True when the reply ends right after a screen action whose effect could not be confirmed
 * (it reported dispatched or unknown): the model is asked to look once before it says done.
 */
internal fun needsVerification(messages: List<UIMessage>): Boolean {
    val reply = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return false
    val lastTool = reply.parts.filterIsInstance<UIMessagePart.Tool>().lastOrNull { it.isExecuted } ?: return false
    val output = toolOutputObject(lastTool) ?: return false
    if (output["after"] !is kotlinx.serialization.json.JsonObject) return false
    val effect = (output["effect"] as? JsonPrimitive)?.contentOrNull
    return effect == "dispatched" || effect == "unknown"
}

/** Metadata on the steps-left note appended to a tool result, so the tool's row skips it. */
internal const val BUDGET_NOTE_KEY = "axon_budget_note"

/**
 * The once-per-turn note that the turn is nearly out of steps or time, or null while there is
 * room: at most max(2, a fifth of the steps) left, or a fifth of the time.
 */
internal fun turnBudgetNote(stepsLeft: Int, maxSteps: Int, msLeft: Long, budgetMs: Long): String? {
    val stepThreshold = maxOf(2, kotlin.math.ceil(maxSteps * 0.2).toInt())
    val lowSteps = stepsLeft <= stepThreshold
    val lowTime = budgetMs > 0 && msLeft <= budgetMs / 5
    if (!lowSteps && !lowTime) return null
    val minutes = (msLeft / 60_000L).coerceAtLeast(0)
    return "[From the app] This turn has $stepsLeft step(s) and about $minutes minute(s) left. " +
        "Finish the current step, then tell the user what is done and what is left."
}

/** [messages] with [note] appended to the output of the last executed tool of the last reply. */
internal fun withBudgetNote(messages: List<UIMessage>, note: String): List<UIMessage> {
    val reply = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return messages
    val index = reply.parts.indexOfLast { it is UIMessagePart.Tool && it.isExecuted }
    if (index < 0) return messages
    val tool = reply.parts[index] as UIMessagePart.Tool
    val marked = UIMessagePart.Text(
        note,
        metadata = kotlinx.serialization.json.buildJsonObject { put(BUDGET_NOTE_KEY, JsonPrimitive(true)) },
    )
    val parts = reply.parts.toMutableList().also { it[index] = tool.copy(output = tool.output + marked) }
    return messages.dropLast(1) + reply.copy(parts = parts)
}

/**
 * The list with [calls] written into its last message (the reply): each tool part whose call id
 * one of [calls] carries is replaced by that call, every other part stays where it is.
 */
internal fun List<UIMessage>.withToolParts(calls: List<UIMessagePart.Tool>): List<UIMessage> {
    val lastMessage = last()
    val updatedParts = lastMessage.parts.map { part ->
        if (part is UIMessagePart.Tool) {
            calls.find { it.toolCallId == part.toolCallId } ?: part
        } else {
            part
        }
    }
    return dropLast(1) + lastMessage.copy(parts = updatedParts)
}

/** Sent after a partial reply so the model writes only the rest of it. */
internal const val CONTINUE_REPLY_PROMPT =
    "Continue exactly where your previous reply stopped. Do not repeat anything you already wrote, " +
        "and do not add a preamble: start with the next character."

/**
 * The request for Continue: the partial reply as the last assistant turn, without its thinking
 * (providers reject thinking they did not just produce), then a request only the wire sees.
 * With [keepThinking] (see [keepsThinkingOnContinue]) the thinking stays.
 */
internal fun continuationRequest(messages: List<UIMessage>, keepThinking: Boolean = false): List<UIMessage> {
    val lastReply = messages.indexOfLast { it.role == MessageRole.ASSISTANT }
    val trimmed = if (lastReply < 0 || keepThinking) {
        messages
    } else {
        messages.toMutableList().also { list ->
            list[lastReply] = list[lastReply].copy(parts = list[lastReply].parts.filterNot { it is UIMessagePart.Reasoning })
        }
    }
    return trimmed + UIMessage.user(CONTINUE_REPLY_PROMPT).copy(isSynthetic = true)
}

/**
 * DeepSeek's own API wants every earlier reply's thinking back once tools are on (dropping it is
 * a 400), and its thinking carries no signature that could go stale, so Continue keeps it there.
 */
internal fun keepsThinkingOnContinue(provider: ProviderSetting): Boolean =
    provider is ProviderSetting.OpenAI &&
        okhttp3.HttpUrl.Companion.run { provider.baseUrl.toHttpUrlOrNull() }?.host?.lowercase()
            ?.endsWith("api.deepseek.com") == true

/**
 * The mark for a reply with no tool calls that the provider ended early: cut off by the
 * length limit or stopped by the provider's servers ("truncated"), or blocked by a safety
 * filter ("filtered"). Null for a reply
 * that ended by itself.
 */
internal fun plainReplyStopReason(finishReason: String?): String? = when {
    finishReason == null -> null
    finishReason == "model_context_window_exceeded" -> "context_full"
    finishReason in LENGTH_FINISH_REASONS || finishReason.startsWith("incomplete") ||
        finishReason in me.rerere.ai.ui.PROVIDER_INTERRUPTED_FINISH_REASONS -> "truncated"
    finishReason in FILTER_FINISH_REASONS -> "filtered"
    else -> null
}

private val LENGTH_FINISH_REASONS = setOf("length", "max_tokens", "MAX_TOKENS", "max_output_tokens")
private val FILTER_FINISH_REASONS = setOf("content_filter", "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT")

/**
 * The tool_errors marker only fires when every executed call failed AND the
 * turn produced no final answer. A recovered turn ("couldn't fetch X because ...") is a
 * finished turn: classifying it relabelled a complete answer as "stopped early" and
 * re-ran the whole turn through the reflection retry with the second output merged into
 * the same message bubble (duplicated content, doubled cost).
 */
internal fun toolErrorsStopReason(
    exitedNaturally: Boolean,
    toolCalls: Int,
    toolErrors: Int,
    finalAssistantText: String?,
): String? =
    if (exitedNaturally && toolCalls > 0 && toolErrors == toolCalls && finalAssistantText.isNullOrBlank()) {
        "tool_errors"
    } else {
        null
    }

/** [part] with its start time from [startedAt], when it is a tool that has just started. */
private fun withStartStamp(part: UIMessagePart, startedAt: Map<String, Long>): UIMessagePart =
    if (part is UIMessagePart.Tool && part.executionStartedAt == null && part.output.isEmpty()) {
        startedAt[part.toolCallId]?.let { part.copy(executionStartedAt = it) } ?: part
    } else {
        part
    }

/**
 * True when a forced stop happened before ANY assistant
 * message exists (the token/wall-clock hard caps are evaluated at the top of step 0). The
 * stamp site must then synthesize an assistant tail carrying [stopReason], or the turn ends
 * invisibly: no assistant message, no marker, ChatService takes the success path and every
 * later send silently repeats the no-op until the cap is raised.
 */
internal fun needsSyntheticStopTail(stopReason: String?, messages: List<UIMessage>): Boolean =
    // The LAST message decides, not "any assistant anywhere": a cap that trips at step 0 in a
    // chat with earlier replies (the token cap only trips once earlier replies spent tokens)
    // ended the turn with no tail, no marker and the success path, every later send included.
    stopReason != null && messages.lastOrNull()?.role != MessageRole.ASSISTANT

/**
 * The interactive approval decision, extracted from the loop so it
 * can be tested as behaviour instead of by matching the source text.
 *
 * Order matters and is the security contract:
 *  1. A message that is not [ToolApprovalState.Auto] is already resolved (Pending keeps
 *     waiting, Approved/Denied/Answered pass through untouched).
 *  2. The hardline floor denies before anything else can approve.
 *  3. An unattended run with no live approval channel denies next (never a stuck Pending).
 *  4. A tool whose definition asks for approval becomes Pending unless the user's fresh
 *     auto-approve decision says otherwise.
 */
internal suspend fun decideApprovalState(
    approvalState: ToolApprovalState,
    hardlineReason: String?,
    headlessBlocked: Boolean,
    needsApproval: Boolean,
    isAutoApproved: suspend () -> Boolean,
    /** A read of his personal data in a turn he is not present for ([personalReadNotPresentDenial]). */
    personalReadNotPresent: Boolean = false,
    /** A call off his safe list in a turn someone else started ([othersTurnDenial]). */
    othersRefused: Boolean = false,
    /** What that refusal says (with how to set his own chat when none is set). */
    othersRefusal: String = me.rerere.rikkahub.data.ai.tools.OTHERS_REFUSAL,
    /**
     * Wave 1, B1: a Termux shell or ssh call in a turn he is not present for: it parks with a card,
     * past YOLO and every grant (ChatToolAutoApproval.shellParksWhenAway).
     */
    parksWhenAway: Boolean = false,
): ToolApprovalState {
    if (approvalState !is ToolApprovalState.Auto) return approvalState
    if (hardlineReason != null) return hardlineDenial(hardlineReason)
    // Before any grant, YOLO or card: nobody in this turn may approve it.
    if (othersRefused) return othersTurnDenial(othersRefusal)
    if (personalReadNotPresent) return personalReadNotPresentDenial()
    if (headlessBlocked) return headlessDenial()
    if (parksWhenAway) return ToolApprovalState.Pending
    if (!needsApproval) return approvalState
    return if (isAutoApproved()) approvalState else ToolApprovalState.Pending
}

/**
 * Only he reads his personal data: in a turn he is not present for, a "personal data reads" call
 * fails at once with `not_present`. It never parks, so no card reaches someone else's chat.
 */
internal fun personalReadNotPresentDenial(): ToolApprovalState.Denied = ToolApprovalState.Denied(
    "Only the owner can ask for this, in the app or in their own Telegram chat.",
    source = me.rerere.ai.ui.DenialSource.NOT_PRESENT,
)

/**
 * Someone other than the owner started the turn and the call is off his safe list
 * (me.rerere.rikkahub.data.ai.tools.othersCallRefused): it fails at once with `not_present`, with
 * no card and no park, whatever YOLO, a chat grant or an Always grant say.
 */
internal fun othersTurnDenial(reason: String = me.rerere.rikkahub.data.ai.tools.OTHERS_REFUSAL): ToolApprovalState.Denied =
    ToolApprovalState.Denied(reason, source = me.rerere.ai.ui.DenialSource.NOT_PRESENT)

/**
 * The safety floor matched the command ([reason] says how): it never runs, whatever was approved,
 * when it is proposed and again when an approved call resumes.
 */
internal fun hardlineDenial(reason: String): ToolApprovalState.Denied = ToolApprovalState.Denied(
    "blocked by safety floor (hardline): $reason. " +
        "This command cannot run via the agent under any circumstances. If the user " +
        "genuinely needs it, they should run it themselves in a terminal outside the agent.",
    source = me.rerere.ai.ui.DenialSource.SAFETY_FLOOR,
)

/**
 * A per-call consent tool in a run with no live approval channel (cron / sub-agent / workflow).
 * Keep the words "cannot run in an unattended run": a parked cron run is found by them
 * (CronApprovalSupport's HEADLESS_BLOCK_MARKER).
 */
internal fun headlessDenial(): ToolApprovalState.Denied = ToolApprovalState.Denied(
    "This tool cannot run in an unattended run (cron / sub-agent / workflow) because " +
        "it needs a live approval channel. Ask the user to run it from a chat where " +
        "they can approve it.",
    source = me.rerere.ai.ui.DenialSource.UNATTENDED,
)

// Marks the retry loop's "meaningful output already arrived" flag. Only chunks that carry
// actual model output (text/reasoning/tool/image content, or annotations) count - the bare
// Start/End markers and Usage/Finish bookkeeping chunks don't, mirroring the old
// choice.delta/message.parts.isNotEmpty() check against the pre-refactor chunk shape.
private fun isMeaningfulStreamChunk(chunk: StreamChunk): Boolean = when (chunk) {
    is StreamChunk.TextDelta,
    is StreamChunk.ReasoningDelta,
    is StreamChunk.ToolCallDelta,
    is StreamChunk.ImageDelta,
    is StreamChunk.ImageSnapshot,
    is StreamChunk.ServerToolStart,
    is StreamChunk.ServerToolInputDelta,
    is StreamChunk.ServerToolEnd,
    is StreamChunk.Annotations -> true
    else -> false
}

private suspend fun <T> retryGenerationTransportRequest(
    maxRetries: Int,
    alternativeCredentialAvailable: Boolean = false,
    onRetry: (retryNumber: Long, failure: Throwable) -> Unit = { _, _ -> },
    request: suspend () -> T,
): T {
    var retryAttempt = 0L
    // Total retry-wait budget for this wrapper as well.
    var totalWaitMs = 0L
    while (true) {
        try {
            return request()
        } catch (failure: Throwable) {
            if (!shouldRetryGenerationStreamFailure(
                    failure = failure,
                    retryAttempt = retryAttempt,
                    maxRetries = maxRetries,
                    receivedMeaningfulOutput = false,
                    alternativeCredentialAvailable = alternativeCredentialAvailable,
                )) {
                throw failure
            }
            val delayMs = StreamRetryBudget.delayMs(
                retryAttempt = retryAttempt,
                retryAfterMs = StreamRetryBudget.retryAfterMillis(failure),
                jitterMs = kotlin.random.Random.nextLong(0L, StreamRetryBudget.MAX_JITTER_MS + 1),
            )
            if (!StreamRetryBudget.withinBudget(totalWaitMs, delayMs)) {
                Log.w(TAG, "generateText: retry wait budget exhausted; surfacing failure", failure)
                throw failure
            }
            totalWaitMs += delayMs
            Log.w(
                TAG,
                "generateText: retrying after failure " +
                    "(${retryAttempt + 1}/$maxRetries) in ${delayMs}ms",
                failure,
            )
            onRetry(retryAttempt + 1, failure)
            delay(delayMs)
            retryAttempt++
        }
    }
}

/**
 * [limitContext], but a compaction summary at the head always stays: the message-count limit
 * used to cut it once the tail grew past the limit, and the model lost everything before the
 * tail. The rest is limited to one message fewer, so the total still fits.
 */
internal fun List<UIMessage>.limitContextKeepingSummary(limit: Int): List<UIMessage> {
    val head = firstOrNull()
    val isSummary = head != null && head.isSynthetic && head.role == MessageRole.USER &&
        head.toText().startsWith(ContextCompactionView.SUMMARY_HEADER)
    if (!isSummary || limit <= 0 || size <= limit) return limitContext(limit)
    val rest = drop(1).limitContext((limit - 1).coerceAtLeast(1))
    return listOf(head!!) + rest
}

/**
 * Replace older tool-result `Image` parts with a small text elision so the same JPEGs
 * aren't re-encoded into base64 on every subsequent step. We keep the
 * [IMAGE_KEEP_LAST_N_TOOL_RESULTS] most-recent image-bearing tool RESULTS verbatim and elide
 * everything older. User uploads (`role=USER`) are NEVER elided —
 * those are real input the model needs to reason over. Assistant-generated images
 * (model image-gen output) are also kept verbatim as those are visible product, not
 * intermediate reasoning state.
 */
internal fun List<UIMessage>.ageOldToolImages(): List<UIMessage> {
    // Counted per TOOL RESULT. One assistant message holds every step of a turn, so counting
    // messages kept all 20 screenshots of a 20-step screen-automation turn and re-sent them on
    // every step: exactly the cost this exists to stop.
    fun hasImage(part: UIMessagePart) = part is UIMessagePart.Tool && part.output.any { it is UIMessagePart.Image }
    val total = sumOf { msg -> if (msg.role == MessageRole.USER) 0 else msg.parts.count(::hasImage) }
    val elide = imagesToElide(total)
    if (elide == 0) return this
    // E3 - the oldest [elide] go, counted from the start of the chat. Eliding one more image on
    // every step rewrote the request at that point each time, so the provider's prompt cache
    // broke there on every step; eliding a block of [IMAGE_ELIDE_BATCH] at once keeps the
    // request's start the same for that many steps (PrefixCacheSimTest: -21% on a screen task).
    var seen = 0
    return map { msg ->
        if (msg.role == MessageRole.USER || msg.parts.none(::hasImage)) return@map msg
        val newParts = msg.parts.map { part ->
            if (!hasImage(part)) return@map part
            seen++
            if (seen > elide) return@map part
            (part as UIMessagePart.Tool).copy(
                output = part.output.map { o ->
                    if (o is UIMessagePart.Image) {
                        UIMessagePart.Text("[image elided — original at ${o.url}; superseded by newer screenshots]")
                    } else o
                },
            )
        }
        msg.copy(parts = newParts)
    }
}

/**
 * How many of [total] image-bearing tool results to elide: none until the newest
 * [IMAGE_KEEP_LAST_N_TOOL_RESULTS] plus a block are present, then whole blocks of
 * [IMAGE_ELIDE_BATCH], so at least the newest [IMAGE_KEEP_LAST_N_TOOL_RESULTS] always stay.
 */
internal fun imagesToElide(total: Int): Int =
    if (total <= IMAGE_KEEP_LAST_N_TOOL_RESULTS) 0
    else (total - IMAGE_KEEP_LAST_N_TOOL_RESULTS) / IMAGE_ELIDE_BATCH * IMAGE_ELIDE_BATCH

/**
 * A room member cannot compact the shared chat mid-wave: the other members are writing into it.
 * When its own request is [overByTokens] over budget, the oldest long text tool results are
 * shortened in THIS request only (the stored chat keeps them whole), a block of
 * [TOOL_TEXT_TRIM_BATCH] at a time so the request's start stays the same for several steps,
 * until the saving covers the excess. The newest [TOOL_TEXT_KEEP_LAST] long results stay whole.
 */
internal fun List<UIMessage>.trimOldToolTextForBudget(
    overByTokens: Int,
    tokensOf: (UIMessage) -> Long,
): List<UIMessage> {
    if (overByTokens <= 0) return this
    fun textChars(part: UIMessagePart.Tool) = part.output.sumOf { (it as? UIMessagePart.Text)?.text?.length ?: 0 }
    fun isLong(part: UIMessagePart) = part is UIMessagePart.Tool && textChars(part) > TOOL_TEXT_TRIM_MIN_CHARS
    val total = sumOf { msg -> if (msg.role == MessageRole.USER) 0 else msg.parts.count(::isLong) }
    val trimmable = (total - TOOL_TEXT_KEEP_LAST).coerceAtLeast(0)
    if (trimmable == 0) return this
    val before = sumOf(tokensOf)
    var count = 0
    var result = this
    while (count < trimmable) {
        count = minOf(trimmable, count + TOOL_TEXT_TRIM_BATCH)
        val upTo = count
        var seen = 0
        result = map { msg ->
            if (msg.role == MessageRole.USER || msg.parts.none(::isLong)) return@map msg
            msg.copy(
                parts = msg.parts.map { part ->
                    if (!isLong(part)) return@map part
                    seen++
                    if (seen > upTo) return@map part
                    val tool = part as UIMessagePart.Tool
                    val text = tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                    val note = "[older tool result shortened for this request: ${text.length} characters; " +
                        "run the tool again if you need all of it]\n" + text.take(TOOL_TEXT_TRIM_HEAD_CHARS)
                    tool.copy(output = listOf(UIMessagePart.Text(note)) + tool.output.filterNot { it is UIMessagePart.Text })
                },
            )
        }
        if (before - result.sumOf(tokensOf) >= overByTokens) break
    }
    return result
}

/** A room member's request, kept under [ROOM_REQUEST_BUDGET_SHARE] of its model's window. */
internal fun List<UIMessage>.trimForRoomBudget(settings: Settings, model: Model): List<UIMessage> {
    val window = settings.resolveContextLength(model)?.takeIf { it > 0 } ?: return this
    val budget = (window * ROOM_REQUEST_BUDGET_SHARE).toInt()
    val over = ContextBudgetPlanner.estimateInputTokens(this, model.modelId) - budget
    return trimOldToolTextForBudget(over, ContextBudgetPlanner::estimateMessageTokens)
}

private const val ROOM_REQUEST_BUDGET_SHARE = 0.8
private const val TOOL_TEXT_TRIM_MIN_CHARS = 2_000
private const val TOOL_TEXT_KEEP_LAST = 4
private const val TOOL_TEXT_TRIM_BATCH = 4
private const val TOOL_TEXT_TRIM_HEAD_CHARS = 400

/**
 * Attach the volatile context block (memory, recent chats,
 * addendum, today's date) to the LAST user message as a leading `<context>` part. This is
 * the cache-maximal position: the system prefix and the history before that message stay
 * byte-identical across turns.
 *
 * Not stored in the message's parts: a block in the parts would be shown and re-sent stale.
 * A cloud chat keeps the text in [UIMessage.sentContext] instead, and [withSentContexts] puts
 * it back on that message in later requests, so an earlier message goes out as it went out.
 * Attach through [buildWireMessages]; do not call this directly on the emit list.
 *
 * Idempotent: a previously-injected leading `<context>` part (older build that persisted
 * one, or a re-run over an already-injected copy) is replaced by the fresh block instead
 * of stacking a second one on top.
 *
 * Returns the list unchanged when [volatileBlock] is blank or there is no user message
 * to attach to ([buildWireMessages] falls back to a synthetic system tail then).
 */
internal fun injectVolatileTail(
    messages: List<UIMessage>,
    volatileBlock: String,
    isAnchor: (UIMessage) -> Boolean = { it.role == MessageRole.USER },
): List<UIMessage> {
    if (volatileBlock.isBlank()) return messages
    val lastUserIndex = messages.indexOfLast(isAnchor)
    if (lastUserIndex < 0) return messages
    val target = messages[lastUserIndex]
    val updated = target.copy(parts = listOf(contextPart(volatileBlock)) + target.parts.withoutInjectedContext())
    return messages.toMutableList().also { it[lastUserIndex] = updated }
}

/** The leading part a `<context>` block rides on a user message. */
private fun contextPart(block: String) = UIMessagePart.Text("<context>\n$block\n</context>\n\n")

/** [this] without an earlier injected block (consecutive leading parts), so blocks never stack. */
private fun List<UIMessagePart>.withoutInjectedContext(): List<UIMessagePart> = dropWhile { part ->
    part is UIMessagePart.Text &&
        part.text.startsWith("<context>\n") &&
        // Match the EXACT injected shape (trailing blank sentinel): the
        // old trim()-based check also ate a real user part that merely happened to start
        // with "<context>" and end with "</context>".
        part.text.endsWith("\n</context>\n\n")
}

/**
 * Each user message before the newest one with the `<context>` block it was sent with
 * ([UIMessage.sentContext]), in the shape [injectVolatileTail] gave it, so a cloud chat's
 * history goes out byte for byte as it went out before: the provider's prompt cache holds, and
 * Claude's signed thinking still matches the conversation it was written in. The newest real user
 * message is left for its own block. A message without a stored block is sent as it is.
 */
internal fun withSentContexts(messages: List<UIMessage>): List<UIMessage> {
    val newest = messages.indexOfLast { it.isRealUser() }
    var changed = false
    val out = messages.mapIndexed { index, message ->
        val carried = message.sentContext?.text
        if (index == newest || message.role != MessageRole.USER || carried.isNullOrBlank()) return@mapIndexed message
        changed = true
        message.copy(parts = listOf(contextPart(carried)) + message.parts.withoutInjectedContext())
    }
    return if (changed) out else messages
}

/** A message the owner (or someone) sent, not one the app put into the request. */
private fun UIMessage.isRealUser() = role == MessageRole.USER && !isSynthetic

/**
 * [messages] with each block of [stamps] stored on its message as the context it was sent with
 * (see [UIMessage.sentContext]). Only a real user message keeps one.
 */
internal fun withSentContextsStored(messages: List<UIMessage>, stamps: Map<Uuid, SentContext>): List<UIMessage> {
    if (stamps.isEmpty()) return messages
    var changed = false
    val out = messages.map { message ->
        val stamp = stamps[message.id]
        if (stamp == null || !message.isRealUser() || message.sentContext == stamp) return@map message
        changed = true
        message.copy(sentContext = stamp)
    }
    return if (changed) out else messages
}

/**
 * The memories the stored blocks of [window] carry that a request sends again: every block before
 * its newest real user message (that one gets the turn's own block, see [withSentContexts]).
 */
internal fun resentMemoryIds(window: List<UIMessage>): Set<Int> =
    resentContexts(window).flatMapTo(HashSet()) { it.memoryIds }

/** The stored blocks of [window] a request sends again: those before its newest real user message. */
internal fun resentContexts(window: List<UIMessage>): List<SentContext> {
    val newest = window.indexOfLast { it.isRealUser() }
    if (newest <= 0) return emptyList()
    return (0 until newest).mapNotNull { window[it].sentContext }
}

/**
 * True when one of the [resent] blocks may hold the profile as it was before it lost a deleted memory
 * at [forgotAt] (AgentMemory.profileForgotAt): it was built earlier, or by a version that did not note when.
 */
internal fun resentProfileOutdated(resent: List<SentContext>, forgotAt: Long?): Boolean =
    forgotAt != null && resent.any { (it.builtAtMs ?: 0L) <= forgotAt }

/**
 * What a block built now is stamped with ([SentContext.builtAtMs]): [now], and always later than the
 * [forgotAt] its profile already reflects. A clock set back would otherwise make the chat drop its new
 * block again on every turn.
 */
internal fun contextBuiltAt(now: Long, forgotAt: Long?): Long = if (forgotAt == null) now else maxOf(now, forgotAt + 1)

/**
 * True when one of the [resent] memories has no stamp in [served] (their AgentMemory.servedStamps):
 * it was deleted, left the pools the recall reads or is one he asked not to bring up, since its
 * block went out. An empty [served] is a read that failed, or a binding that stamps nothing, and
 * decides nothing.
 */
internal fun resentMemoryGone(resent: Set<Int>, served: Map<Int, Int>): Boolean =
    resent.isNotEmpty() && served.isNotEmpty() && resent.any { it !in served }

/**
 * The block a cloud turn sends again instead of building a new one: the newest user message's
 * stored block, when the chat already went on after that message (an approval, a Continue, a
 * failover). What follows the message was written with that block before it, so a new one would
 * change the history under it. Null when the newest message is the last one (a new turn, a
 * regenerate) or it has no stored block.
 */
internal fun reusableSentContext(messages: List<UIMessage>): SentContext? {
    val at = messages.indexOfLast { it.role == MessageRole.USER }
    if (at < 0 || at == messages.lastIndex) return null
    val anchor = messages[at]
    if (anchor.isSynthetic) return null
    return anchor.sentContext
}

/** The block's date line. */
internal fun dateLine(day: java.time.LocalDate): String = "Today is ${day.toLocalString(includeYear = true)}."

/**
 * Today's date for a turn that sends [reused] again on a later day than it was built (an approval
 * answered the next morning): the block still names its own day, so the turn's first request says
 * what today is in a line of its own, never stored. Null on the same day.
 */
internal fun staleDayLine(reused: SentContext, today: java.time.LocalDate): String? =
    if (reused.day == null || reused.day == today.toString()) null else dateLine(today)

/**
 * [request] with [line] as a note only the wire sees, at its end: in the last message when that is
 * already a request of the wire's own (a Continue, a wrap-up), else in one of its own.
 */
internal fun withTrailingNote(request: List<UIMessage>, line: String): List<UIMessage> {
    val last = request.lastOrNull()
    if (last != null && last.role == MessageRole.USER && last.isSynthetic) {
        return request.dropLast(1) + last.copy(parts = listOf(UIMessagePart.Text(line)) + last.parts)
    }
    return request + UIMessage.user(line).copy(isSynthetic = true)
}

/** [request] with [text] as the last part of the message [id], for this request only (never stored). */
internal fun withTrailingPart(request: List<UIMessage>, id: Uuid?, text: String): List<UIMessage> {
    val at = request.indexOfFirst { it.id == id }
    if (id == null || at < 0) return request
    return request.toMutableList().also { it[at] = it[at].copy(parts = it[at].parts + UIMessagePart.Text("\n\n$text")) }
}

/** What the blocks a request keeps already carry (see [SentContext]): a newer block sends only what is not here. */
internal data class CarriedContext(
    val memoryIds: Set<Int> = emptySet(),
    val day: String? = null,
    val sections: Map<String, Int> = emptyMap(),
) {
    /** This, with a [base] built now in front of it: the base names today and today's sections. */
    fun after(base: SentContext) = CarriedContext(memoryIds + base.memoryIds, base.day, base.sections)
}

/** What [contexts], oldest first, carried between them. */
internal fun carriedBy(contexts: List<SentContext>): CarriedContext = CarriedContext(
    memoryIds = contexts.flatMapTo(HashSet()) { it.memoryIds },
    day = contexts.lastOrNull { it.day != null }?.day,
    sections = contexts.lastOrNull()?.sections.orEmpty(),
)

/**
 * How a cloud 1:1 turn's block goes out, from the stored messages the request sends ([window]):
 * - [anchorId]: the newest real user message, which carries the turn's block (null: none);
 * - [carried] null: the anchor carries the chat's base, because no earlier message in the window
 *   has a block (a new chat, or one from before blocks were kept); else the anchor carries a delta
 *   over what [carried] holds;
 * - [rebaseId]: earlier messages still carry deltas but their base left the request (the message
 *   limit trimmed it, a summary folded it, a fork cut it). The first surviving user message
 *   carries a new base, a one-time change of the request there; [carried] then holds only the
 *   deltas after it, and the new base joins it once built ([CarriedContext.after]).
 */
internal data class SentContextPlan(
    val anchorId: Uuid?,
    val carried: CarriedContext?,
    val rebaseId: Uuid? = null,
)

internal fun planSentContext(window: List<UIMessage>): SentContextPlan {
    val anchorAt = window.indexOfLast { it.isRealUser() }
    if (anchorAt < 0) return SentContextPlan(anchorId = null, carried = null)
    val anchorId = window[anchorAt].id
    val earlier = (0 until anchorAt).filter { window[it].isRealUser() }
    val kept = earlier.filter { window[it].sentContext != null }
    if (kept.isEmpty()) return SentContextPlan(anchorId, carried = null)
    val baseAt = kept.lastOrNull { window[it].sentContext!!.base }
    if (baseAt != null) {
        return SentContextPlan(anchorId, carried = carriedBy(kept.filter { it >= baseAt }.map { window[it].sentContext!! }))
    }
    val rebaseAt = earlier.first()
    return SentContextPlan(
        anchorId = anchorId,
        carried = carriedBy(kept.filter { it > rebaseAt }.map { window[it].sentContext!! }),
        rebaseId = window[rebaseAt].id,
    )
}

/** The sections a block tracks by hash (see [SentContext.sections]): the style, recent chats, notes and each value. */
internal fun contextSections(
    style: String,
    recentChats: String,
    notes: String?,
    values: Map<String, String>,
): Map<String, Int> = buildMap {
    if (style.isNotBlank()) put("style", style.hashCode())
    if (recentChats.isNotBlank()) put("recent", recentChats.hashCode())
    if (!notes.isNullOrBlank()) put("notes", notes.hashCode())
    values.forEach { (key, value) -> put("value:$key", value.hashCode()) }
}

/**
 * A delta block: what the blocks before it ([carried]) do not hold. [newMemories] are the memories
 * new to the chat; the date only when the day changed; the style, recent chats, notes and each
 * value only when they changed. Blank when nothing is new.
 */
internal fun contextDelta(
    carried: CarriedContext,
    style: String,
    newMemories: String,
    recentChats: String,
    notes: String?,
    values: Map<String, String>,
    day: String,
    dateLine: String,
): String {
    fun changed(name: String, text: String) = text.isNotBlank() && carried.sections[name] != text.hashCode()
    return buildList {
        if (changed("style", style)) add(style.trim())
        if (newMemories.isNotBlank()) add(newMemories.trim())
        if (changed("recent", recentChats)) add(recentChats.trim())
        if (notes != null && changed("notes", notes)) add(notes.trim())
        if (carried.day != day) add(dateLine)
        values.forEach { (key, value) -> if (carried.sections["value:$key"] != value.hashCode()) add("$key: $value") }
    }.joinToString("\n")
}

/** Room a delta gives the memories new to the chat (a base sizes its memories to the model's window). */
private const val CLOUD_DELTA_MEMORY_CHARS = 3_000

/**
 * audit/rooms P3 - the two room-only prompt slots, deliberately separate:
 *
 *  - [preamble] is STABLE per room + speaker and rides the cacheable system prefix;
 *  - [cue] is per wake and rides a synthetic trailing user turn (see [withRoomTurn]).
 *
 * Keeping them apart is what lets the second and third wake reuse the provider's cached prefix
 * even though each wake says something different about *why* it is speaking.
 */
data class RoomPromptContext(
    val preamble: String,
    val cue: String? = null,
    /** The per-speaker VIEW, applied to the wire copy only. */
    val projection: RoomProjectionSpec? = null,
    /** Whose trailing reply a stream may extend: a member never writes into a peer's message. */
    val replyOwner: me.rerere.ai.ui.ReplyOwner? = null,
    /** Stops the member writing lines as someone else (see RoomSpeakerCut). */
    val speakerCut: me.rerere.rikkahub.room.RoomSpeakerCutSpec? = null,
    /** Each member keeps its own provider cache key (`conversationId/memberId`). */
    val cacheSessionId: String? = null,
    /** Notes the owner sent this member while it works ("nudges"), read before every step. */
    val nudges: (() -> List<String>)? = null,
) {
    /** This context with the nudges sent so far added to the cue (the tail, never the cache). */
    fun withNudges(): RoomPromptContext {
        val notes = nudges?.invoke().orEmpty()
        if (notes.isEmpty()) return this
        val block = notes.joinToString("\n") { "- $it" }
        return copy(cue = listOfNotNull(cue, "## Notes from the owner while you work (follow them)\n$block").joinToString("\n\n"))
    }
}

/**
 * What a room member is allowed to see of the shared transcript: peers'
 * turns carry a `[Name] ` label and silent turns are dropped.
 *
 * This is a REQUEST shape, never a storage shape. It used to be applied in ChatService to the
 * list handed to [generateText], which is also the list the loop emits and the service writes
 * back into the chat, so the labels were stored and re-prefixed on the next round. Applying it
 * inside [buildWireMessages] makes the projection unable to reach persistence by construction.
 */
data class RoomProjectionSpec(
    val selfId: Uuid,
    val hostId: Uuid,
    val names: Map<Uuid, String>,
    /** How the human is named in `<msg from="…">`. */
    val ownerName: String = me.rerere.rikkahub.room.RoomOwnerName.UNNAMED,
    /**
     * Messages the view leaves out, by id: in someone else's turn in a bridged room, the app's
     * standup rounds and a stored summary made over one. Left out here, on the wire, because every
     * member turn reaches it, also the ones that run without a round plan (Regenerate, Continue,
     * the context-limit retry), whose list holds every message as stored.
     */
    val hidden: Set<Uuid> = emptySet(),
)

/**
 * May this turn expose the memory tools?
 *
 * Extraction had this gate from the start; the tool surface did not, so in an incognito chat the
 * model could still call `memory_tool` and write a durable row. It would then be recalled in every
 * later turn, survive the chat's deletion (only `source_conversation_id` is nulled) and be dropped
 * from backups - a private chat leaking into the assistant's permanent pool through a feature whose
 * switch says it will not be written down at all.
 */
internal fun memoryToolsAllowed(enableMemory: Boolean, ephemeral: Boolean): Boolean =
    enableMemory && !ephemeral

/**
 * Build the WIRE copy of the request history: [internalMessages] plus the
 * volatile context block. The emit/persisted list is never touched here; this is the one
 * sanctioned way to attach the block (the old code attached it to the emit list instead
 * and sent the wire copy untouched - inverted on the wire, and stale on disk).
 *
 * - Last user message present: the block rides it as a leading `<context>` part (the
 *   cache-maximal position; see [injectVolatileTail]).
 * - With [carrySentContext] (his own 1:1 chat with a model off the phone), every earlier user
 *   message gets the block it was sent with ([withSentContexts]), [newContexts] included (a new
 *   base this turn stores on an earlier message), and the block rides the newest real user
 *   message, never a note the app put after it. A room's view is rebuilt on every wake and keeps
 *   its own placement.
 * - No user message to attach to (stripped history): the block is appended as a synthetic
 *   SYSTEM message so the context is never silently dropped.
 */
internal fun buildWireMessages(
    internalMessages: List<UIMessage>,
    volatileBlock: String,
    roomTurnCue: String? = null,
    projection: RoomProjectionSpec? = null,
    carrySentContext: Boolean = false,
    newContexts: Map<Uuid, SentContext> = emptyMap(),
): List<UIMessage> {
    // The room view applies to the WIRE copy, before the volatile block
    // and the synthetic trailing user turn. The stored/emitted list stays untouched, so a
    // dropped pass marker can no longer shift what gets persisted.
    // Named `stored` on purpose: ContextWireEmitTest pins the ABSENCE of a call site that sends
    // the un-injected list, and a named argument inside this helper read like one.
    val stored = internalMessages
    if (projection == null) {
        return withLeadingUserIfNeeded(
            if (stored.any { it.role == MessageRole.USER }) {
                // E1 - the block lands on the owner's own message first; the notes he sent mid-task
                // are split in after, so the block never moves onto a note.
                (
                    if (carrySentContext && stored.any { it.isRealUser() }) {
                        injectVolatileTail(withSentContexts(withSentContextsStored(stored, newContexts)), volatileBlock) { it.isRealUser() }
                    } else {
                        injectVolatileTail(stored, volatileBlock)
                    }
                    ).withSteersExpanded()
            } else if (volatileBlock.isBlank()) {
                // Nothing to carry (a model on the phone keeps its block in the system message).
                stored
            } else {
                stored + UIMessage(
                    role = MessageRole.SYSTEM,
                    parts = listOf(UIMessagePart.Text(volatileBlock)),
                    isSynthetic = true,
                )
            }
        ).withRoomTurn(roomTurnCue)
    }
    val view = me.rerere.rikkahub.room.RoomProjection.project(
        messages = stored.filterNot { it.id in projection.hidden },
        selfId = projection.selfId,
        hostId = projection.hostId,
        names = projection.names,
        ownerName = projection.ownerName,
    )
    // The block rides the owner's newest message, never a peer's: peers' turns are user turns
    // now, and the block moving onto each new peer message would cost the cached prefix.
    val anchored = view.any(me.rerere.rikkahub.room.RoomProjection::isOwnerTurn)
    val foldIntoCue = !anchored && volatileBlock.isNotBlank() && !roomTurnCue.isNullOrBlank()
    val cue = if (foldIntoCue) "$volatileBlock\n\n$roomTurnCue" else roomTurnCue
    val withBlock = when {
        anchored -> injectVolatileTail(view, volatileBlock, me.rerere.rikkahub.room.RoomProjection::isOwnerTurn)
        foldIntoCue -> view
        view.any { it.role == MessageRole.USER } -> injectVolatileTail(view, volatileBlock)
        volatileBlock.isBlank() -> view
        else -> view + UIMessage(
            role = MessageRole.SYSTEM,
            parts = listOf(UIMessagePart.Text(volatileBlock)),
            isSynthetic = true,
        )
    }
    return withLeadingUserIfNeeded(withBlock).withRoomTurn(cue).mergeUserRuns()
}

/**
 * B7 fix round: the request with one user message per turn where the app adds user turns of its
 * own: a room's view, and any request carrying a crew task's cue or its helpers' hidden record
 * (CrewNotes.isCrewNote), next to his message in a 1:1. Chat templates that need roles to alternate
 * (llama.cpp, some OpenAI-compatible servers) refuse two user turns in a row. Wire only: storage
 * keeps them apart, origins intact, for the outside-text checks.
 *
 * [local] (a model on the phone or his own network, [runsLocally]): every run of user turns is merged,
 * the opt-in time reminder's own turn before his message included. A cloud request keeps its turns
 * as they are, byte for byte, so its cached prefix holds.
 */
internal fun List<UIMessage>.mergedForRoles(room: Boolean, local: Boolean = false): List<UIMessage> =
    if (room || local || any(me.rerere.rikkahub.data.ai.tools.CrewNotes::isCrewNote)) mergeUserRuns() else this

/**
 * Rooms: consecutive user turns (the owner, then peers' `<msg>` turns, then the cue) become one
 * user message. Some providers reject two user turns in a row and others merge them their own
 * way; one message with the parts in order is the same everywhere. Parts are concatenated, never
 * folded, so the earlier part bytes stay put for prompt caching. Idempotent.
 */
internal fun List<UIMessage>.mergeUserRuns(): List<UIMessage> {
    if (size < 2) return this
    val out = ArrayList<UIMessage>(size)
    for (message in this) {
        val previous = out.lastOrNull()
        if (previous != null && previous.role == MessageRole.USER && message.role == MessageRole.USER) {
            out[out.lastIndex] = previous.copy(
                parts = previous.parts + message.parts,
                isSynthetic = previous.isSynthetic && message.isSynthetic,
            )
        } else {
            out += message
        }
    }
    return out
}

/**
 * audit/rooms P3 - a room turn must END with a user turn, for two reasons:
 *
 *  1. **Prefill.** The second speaker's history ends with the *first speaker's* assistant
 *     message. Sent as-is, every provider reads that as a half-finished assistant turn and
 *     continues it - the second member's text would read as a continuation of the first.
 *  2. **The ask.** "Someone spoke; do you have anything to add?" is a request, so it belongs in
 *     a user turn, not in prose the model has to infer from the transcript.
 *
 * Like [LEADING_USER_FILLER] this exists ONLY on the wire: synthetic, never emitted, never
 * persisted, never rendered.
 */
internal fun List<UIMessage>.withRoomTurn(cue: String?): List<UIMessage> {
    if (cue.isNullOrBlank()) return this
    return this + UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text("<context>\n$cue\n</context>")),
        isSynthetic = true,
    )
}

/**
 * Companion follow-up - an assistant-first history (a stripped companion check-in
 * conversation, or any history whose first turn was deleted) is invalid for providers
 * with a strict user-first rule: Anthropic rejects it outright and the others gain
 * nothing from it. Prepend a minimal synthetic user turn for the REQUEST ONLY - never
 * persisted, never rendered, skipped by transformers like every other synthetic message.
 */
internal const val LEADING_USER_FILLER = "(continuing)"

internal fun withLeadingUserIfNeeded(messages: List<UIMessage>): List<UIMessage> {
    // The first message of a request is the SYSTEM prompt, so checking messages[0] never fired:
    // the first turn AFTER the system messages is what a provider sees as the conversation start.
    val firstTurn = messages.indexOfFirst { it.role != MessageRole.SYSTEM }
    if (firstTurn < 0 || messages[firstTurn].role != MessageRole.ASSISTANT) return messages
    return messages.take(firstTurn) +
        UIMessage.user(LEADING_USER_FILLER).copy(isSynthetic = true) +
        messages.drop(firstTurn)
}

@Serializable
sealed interface GenerationChunk {
    data class Messages(
        val messages: List<UIMessage>
    ) : GenerationChunk
}

/** A turn's failure on its way across the dispatcher boundary, behind its chunks (see generateText). */
private class TurnFailed(val failure: Throwable)

private const val TAG_GH_LOOP = "GenHandlerLoop"

/**
 * If the model calls the same tool with the same exact JSON args this many times within a
 * single user turn, we refuse the next execution and inject a "loop_detected" envelope. The
 * threshold is INCLUSIVE of the prior occurrences, so a value of 3 means: first call runs,
 * second call runs, third call runs — fourth identical call is blocked. Picked low enough
 * that runaway loops can't drain the user's API tokens but high enough to allow legitimate
 * retries (a notification key going stale between read and dismiss, etc.).
 */
private const val LOOP_GUARD_REPEAT_THRESHOLD = 3

// The per-turn wall-clock budget was hardcoded here (most recently 10 min). It now lives in
// ToolRuntimeLimits.turnBudgetMs (default 10 min), user-configurable via Settings -> Termux;
// every read site below uses that holder directly.

/**
 * Max number of times the loop guard can trip in a single turn before we force-end the
 * turn entirely. Prevents the "model keeps trying different tools, each gets loop-detected"
 * pattern that produced the 27-step / 141K-token disaster: one trip means the model is
 * confused; six trips means it's not coming back.
 */
private const val MAX_LOOP_GUARD_TRIPS_PER_TURN = 6

/**
 * Number of most-recent tool-result-bearing messages whose `Image` parts are kept
 * verbatim in the prompt. Older tool-result images are replaced with a small text
 * elision so the same JPEG isn't re-encoded into base64 on every step. Without this
 * a screen-automation turn that takes 5 screenshots makes the provider re-pay
 * ~1–2MB × 5 base64 encode + upload on every subsequent step.
 *
 * 2 is the smallest value that lets the model do "look at this screenshot, decide
 * action; take new screenshot, compare" — needs both the previous and the current
 * screenshot in context. Anything older has been superseded.
 */
private const val IMAGE_KEEP_LAST_N_TOOL_RESULTS = 2
private const val IMAGE_ELIDE_BATCH = 4

/**
 * Some read-only tools measure a real-time signal where re-calling after a TTL is
 * legitimate (battery drains, screens change, sensors update). For these, the loop guard
 * lets identical calls through if the most recent identical call is older than the TTL.
 * Without this, asking the model "what's the battery now?" after a previous reading just
 * regurgitates the stale value and the user has no idea.
 *
 * Tools NOT in this map are treated as side-effecting / idempotent-input: re-calling with
 * identical args is a loop, not a refresh. Add new freshness-sensitive tools here.
 */
private val FRESHNESS_TTL_MS_BY_TOOL: Map<String, Long> = mapOf(
    "get_battery_status" to 30_000L,
    "get_audio_info" to 30_000L,
    "get_telephony_info" to 30_000L,
    "get_wifi_info" to 30_000L,
    "get_storage_info" to 60_000L,
    "get_brightness" to 10_000L,
    "get_volume" to 10_000L,
    "get_location" to 30_000L,
    "get_time_info" to 5_000L,
    "read_sensor" to 5_000L,
    "take_screenshot" to 5_000L,
    "read_window_tree" to 5_000L,
    "list_active_notifications" to 5_000L,
    "list_jobs" to 60_000L,
)

/**
 * UI-observation tools that read screen/device state without changing it. Used by the loop
 * guard's reset rule below: when the model drives a UI it runs an act-observe cycle and
 * naturally repeats the same observation call (read_window_tree / take_screenshot with
 * identical args) after every action. Those repeats are progress, NOT a loop, so an
 * intervening ACTION (any executed tool NOT in this set) resets the observation repeat count.
 * Tools that ARE in this set do not reset each other, so a model that merely alternates
 * observers on a frozen screen still trips the guard (the token-drain case we must catch).
 *
 * This is the freshness-sensitive realtime readers plus find_node (the other pure screen
 * reader). Keep it to genuine read-only observers: wrongly adding an ACTION tool here would
 * stop it from resetting the counter and reintroduce the false-positive loop_detected.
 */
private val READ_ONLY_OBSERVATION_TOOLS: Set<String> =
    FRESHNESS_TTL_MS_BY_TOOL.keys + "find_node"

/**
 * True when a tool output is a structured error envelope (JSON object with an
 * "error" key: tool_failed / loop_detected / blocked / invalid args paths all use it).
 */
internal fun toolOutputIsError(output: List<UIMessagePart>): Boolean = toolErrorMessage(output) != null

/**
 * The `error` of a tool's error envelope (see [toolOutputIsError]), or null when the output is not
 * one. The rule lives in :ai, where Claude's replay marks the same results `is_error`.
 */
internal fun toolErrorMessage(output: List<UIMessagePart>): String? = me.rerere.ai.ui.toolOutputErrorMessage(output)

/**
 * Retry classification for transient failures: IO/network/timeout problems are
 * worth another attempt; everything else (bad args, blocked, permanent errors) is not. The
 * cause chain is walked (bounded) because wrappers routinely bury the real exception.
 */
internal fun isRetryableToolFailure(failure: Throwable, depth: Int = 0): Boolean {
    if (failure is java.io.IOException) return true // covers SocketTimeout/UnknownHost/conn errors
    if (failure is java.util.concurrent.TimeoutException) return true
    // A search engine's own retryable classification survives the
    // chain: wrapping it into a tool error must not downgrade it to "don't retry".
    if (failure is me.rerere.search.SearchRetryableException) return true
    if (depth >= 4) return false
    val cause = failure.cause ?: return false
    if (cause === failure) return false
    return isRetryableToolFailure(cause, depth + 1)
}

/**
 * Stable tool-call signature: parse the raw streamed JSON and re-emit with
 * sorted object keys so whitespace/key-order variants of the same call share ONE signature
 * (the raw streamed string made trivial reorders evade the loop guard). Unparseable input
 * falls back to the trimmed raw string.
 */
internal fun canonicalToolSignature(toolName: String, rawArgs: String): String =
    toolName + "::" + canonicalJson(rawArgs)

/** [rawArgs] re-emitted with sorted object keys (still JSON); unparseable input is trimmed. */
internal fun canonicalJson(rawArgs: String): String =
    runCatching { canonicalJsonText(Json.parseToJsonElement(rawArgs)) }.getOrElse { rawArgs.trim() }

private fun canonicalJsonText(element: JsonElement): String = when (element) {
    is kotlinx.serialization.json.JsonObject -> element.entries
        .sortedBy { it.key }
        .joinToString(prefix = "{", postfix = "}", separator = ",") { (key, value) ->
            kotlinx.serialization.json.JsonPrimitive(key).toString() + ":" + canonicalJsonText(value)
        }
    is kotlinx.serialization.json.JsonArray ->
        element.joinToString(prefix = "[", postfix = "]", separator = ",") { canonicalJsonText(it) }
    else -> element.toString()
}

/** One prior executed tool call in the current turn, in chronological order. */
internal data class PriorToolCall(
    val toolName: String,
    val signature: String,
    val epochMs: Long,
    /** It succeeded and is not a pure read (a write, an edit, a shell run): see [loopGuardChangesState]. */
    val changedState: Boolean = false,
)

/**
 * Sub-agent status reads. A background run's result is posted to the chat when it ends, but a
 * model that still checks on it is waiting, not looping: blocking the 4th check counted toward
 * the trip limit and could end the turn as stuck.
 */
private val LOOP_GUARD_EXEMPT_TOOLS: Set<String> = setOf("subagent_get", "subagent_list")

/**
 * Whether a successful [toolName] call can change what a later identical read or test run
 * returns: anything that is not a pure read by policy (writes, edits, shell, taps, MCP).
 */
internal fun loopGuardChangesState(toolName: String): Boolean =
    me.rerere.rikkahub.data.ai.tools.TOOL_POLICY_CLASSES[toolName] !in
        me.rerere.rikkahub.data.ai.tools.AUTO_APPROVED_POLICY_CLASSES

/**
 * Whether a state change between two identical [toolName] calls makes the repeat legitimate
 * (re-reading a file after an edit, re-running a test after a fix). Not for sends, uploads or
 * paid calls: sending the same message again is a loop whatever ran between. Remote shells are
 * test runs too. Unclassified and MCP tools stay strict.
 */
internal fun loopGuardRepeatResetsOnChange(toolName: String): Boolean {
    if (toolName == "ssh_exec" || toolName == "ssh_exec_saved") return true
    return when (me.rerere.rikkahub.data.ai.tools.TOOL_POLICY_CLASSES[toolName]) {
        null,
        me.rerere.rikkahub.data.ai.tools.ToolPolicyClass.WRITE_REMOTE,
        me.rerere.rikkahub.data.ai.tools.ToolPolicyClass.SPEND,
        -> false
        else -> true
    }
}

internal data class LoopGuardDecision(
    val block: Boolean,
    val priorOccurrences: Int,
)

/**
 * Pure, testable loop-detection decision, extracted from [GenerationLoop.generateText] so
 * the act-observe reset and freshness-TTL rules can be unit-tested without an Android Context.
 */
internal object LoopGuard {
    fun evaluate(
        priorCalls: List<PriorToolCall>,
        toolName: String,
        signature: String,
        nowMs: Long,
        threshold: Int = LOOP_GUARD_REPEAT_THRESHOLD,
        readOnlyTools: Set<String> = READ_ONLY_OBSERVATION_TOOLS,
        freshnessTtlMs: Map<String, Long> = FRESHNESS_TTL_MS_BY_TOOL,
        /**
         * Identical calls ALREADY ACCEPTED in the current step. None of the
         * step's own calls are isExecuted yet, so without this counter N identical
         * proposals in one step all passed the guard and all executed.
         */
        sameStepCount: Int = 0,
        /** See [loopGuardRepeatResetsOnChange]. */
        resetsOnStateChange: Boolean = loopGuardRepeatResetsOnChange(toolName),
    ): LoopGuardDecision {
        // For observation tools, only repeats since the most recent ACTION count: acting on
        // the world is progress, so identical observations taken before it are stale for
        // loop-detection purposes. Other reads and test runs count only repeats since the last
        // state change (an edit before the re-read, a fix before the re-run). Sends and spends
        // count every identical call in the turn (re-sending the same message 3x is a loop
        // regardless of what ran between).
        val relevant = if (toolName in readOnlyTools) {
            val lastActionIdx = priorCalls.indexOfLast { it.toolName !in readOnlyTools }
            if (lastActionIdx >= 0) priorCalls.subList(lastActionIdx + 1, priorCalls.size)
            else priorCalls
        } else if (resetsOnStateChange) {
            // Only a change that is not itself a repeat counts: two calls that merely take
            // turns (A B A B ...) do not reset each other, so that loop is still caught.
            val seenChanges = HashSet<String>()
            var lastChangeIdx = -1
            priorCalls.forEachIndexed { index, call ->
                if (call.changedState && seenChanges.add(call.signature) && call.signature != signature) {
                    lastChangeIdx = index
                }
            }
            priorCalls.subList(lastChangeIdx + 1, priorCalls.size)
        } else {
            priorCalls
        }
        val matching = relevant.filter { it.signature == signature }
        val priorOccurrences = matching.size + sameStepCount
        if (priorOccurrences < threshold || toolName in LOOP_GUARD_EXEMPT_TOOLS) {
            return LoopGuardDecision(false, priorOccurrences)
        }
        // Freshness-TTL bypass: a real-time reader re-called after its TTL is a refresh, not
        // a loop; let it through so the model gets a fresh reading instead of a stale one.
        // With only same-step counts there is no prior epoch; treat it as fresh-now.
        val ttl = freshnessTtlMs[toolName]
        val latestPriorMs = matching.maxOfOrNull { it.epochMs } ?: nowMs
        if (ttl != null && nowMs - latestPriorMs >= ttl) {
            return LoopGuardDecision(false, priorOccurrences)
        }
        return LoopGuardDecision(true, priorOccurrences)
    }
}

/**
 * On resume after a tool-approval decision, picks every tool from the same model step that
 * should execute now: the ones the user acted on ([UIMessagePart.Tool.canResumeExecution] -
 * Approved/Denied/Answered) plus any sibling that was classified `Auto` but never got to run
 * because the step broke early on a *different*, Pending sibling (#107 - otherwise those Auto
 * tools are orphaned forever and the model never learns their results). Order matches [tools],
 * i.e. the original call order. A tool still Pending is never included. This does not change
 * [canResumeToolExecution] itself - Auto stays false there ([ToolApprovalStateTest] and the
 * top-of-loop Pending-detection both rely on that); the inclusion happens only at this resume
 * call site.
 *
 * An Auto tool with [UIMessagePart.Tool.executionStartedAt] set is excluded from the "never
 * got to run" clause even though it isn't executed: that shape means a previous attempt was
 * interrupted mid-execute (see [UIMessagePart.Tool.isInterruptedAttempt]), not that it's
 * still waiting its turn. In production the top-of-generateText replay-safety pass already
 * flips that tool to Denied before this function runs, but this pure function must not rely
 * on that ordering to avoid re-running it.
 */
internal fun resumableToolsIncludingUnexecutedAuto(
    tools: List<UIMessagePart.Tool>,
): List<UIMessagePart.Tool> = tools.filter { tool ->
    tool.canResumeExecution ||
        (tool.approvalState is ToolApprovalState.Auto && !tool.isExecuted && tool.executionStartedAt == null)
}

class GenerationLoop(
    private val context: Context,
    private val agentStrings: AgentStrings,
    private val providerManager: ProviderManager,
    private val json: Json,
    private val agentMemory: AgentMemory,
    private val conversationHistory: ConversationHistory,
    private val agentLogSink: AgentLogSink,
    private val systemPromptBuilder: SystemPromptBuilder,
    private val turnTelemetry: me.rerere.ai.agent.ports.TurnTelemetry,
    /** Durable tool-execution trace; null keeps test constructions intact. */
    private val toolTrace: me.rerere.ai.agent.ports.ToolTracer? = null,
    /** Where a turn runs. A test passes its own scheduler's, so the stream's timeouts run on virtual time. */
    private val dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
) {

    /** What chats on the phone keep between turns: their context blocks and tool sets (see LocalContextStore). */
    private val localContexts = LocalContextStore()

    /**
     * The style the reply mirrors: the assistant's own directive, else what was learned from the
     * owner's messages. That describes him, so never in someone else's turn.
     */
    private fun styleDirectiveFor(assistant: Assistant, othersTurn: Boolean, inRoom: Boolean): String? =
        assistant.styleDirective?.takeIf { it.isNotBlank() }
            ?: if (othersTurn) null else StyleTracker.shared.directiveFor(assistant.id.toString(), room = inRoom)

    /**
     * The prompt a turn's system message starts with. Conversation-level system prompt override
     * (upstream): when the assistant allows it and the conversation supplies one, it replaces the
     * assistant prompt. A room member always carries the group rules after it, even when the
     * conversation overrides the assistant's prompt: the overrides say who the assistant is, the
     * room rules say how a turn in a room works, and losing them to an override would make peers
     * read as the user. Stable text only (see RoomPreamble), so it does not churn the cacheable
     * prefix between wakes.
     */
    private fun turnSystemPrompt(assistant: Assistant, conversationSystemPrompt: String?, room: RoomPromptContext?): String {
        val effectiveSystemPrompt =
            if (assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank()) {
                conversationSystemPrompt
            } else {
                assistant.systemPrompt
            }
        return if (room?.preamble.isNullOrBlank()) {
            effectiveSystemPrompt
        } else {
            effectiveSystemPrompt.trimEnd() + "\n\n" + room.preamble
        }
    }

    fun generateText(
        settings: Settings,
        model: Model,
        messages: List<UIMessage>,
        inputTransformers: List<InputMessageTransformer> = emptyList(),
        outputTransformers: List<OutputMessageTransformer> = emptyList(),
        assistant: Assistant,
        memories: List<MemorySnapshot> = emptyList(),
        tools: List<Tool> = emptyList(),
        // Read live from the runtime holder, not captured once: the default expression is
        // evaluated per call, so a settings change takes effect on the next turn.
        maxSteps: Int = ToolRuntimeLimits.maxToolSteps,
        // Absolute deadline shared across a turn's re-entries (context
        // limit retry, failover, reflection retry). Null = a fresh turn: budget from now.
        turnDeadlineMs: Long? = null,
        // The turn's shared clock (ChatService): wins over [turnDeadlineMs], and a recording's
        // give-back is written back to it so a retry keeps it.
        turnClock: TurnClock? = null,
        // SOTA plan 6.3 - a reflection retry re-plans with the failure context.
        replanNote: String? = null,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        // Called after a tool result has been emitted and persisted, before the next model
        // request is built. The callback may return a compacted request history; the returned
        // list is request-only and does not replace the conversation's original messages.
        onAfterToolExecution: suspend (List<UIMessage>) -> List<UIMessage>? = { null },
        // Called immediately before every model request, including the request after a tool
        // result. ChatService uses this to reassert the foreground service before a background
        // continuation opens a new socket.
        onBeforeModelRequest: suspend () -> Unit = {},
        // Where each model request starts in the reply (see StepStartMark): failover judges only
        // what the failed step itself wrote.
        onModelStepStart: (StepStartMark) -> Unit = {},
        // Tokens already spent by conversation messages that are not in [messages] (compacted
        // away or outside the window): the hard cap counts the whole conversation.
        tokenBudgetBaseline: Long = 0L,
        // Returns true when the user has pre-approved [toolName] for this turn (e.g.
        // "Allow for this chat" or "Always Allow" granted earlier). When true, the loop
        // below skips the Pending flip and lets the tool execute. ChatService injects the
        // closure that reads ToolApprovalAllowList + ToolApprovalPreferences. Default
        // returns false so callers that don't care still get vanilla approval gating.
        // [chatGrantSuspended] is true for a shell call that a task grant must not cover: one
        // with risk flags, or one proposed after outside text entered the turn (ShellRisk).
        // [yoloTripwire] is true when YOLO must ask anyway (YoloTripwire: outside text this turn
        // and a high-risk call).
        isToolAutoApproved: suspend (toolName: String, chatGrantSuspended: Boolean, yoloTripwire: Boolean) -> Boolean = { _, _, _ -> false },
        // C1: his live "Allow <host> for this task" for [host] in a turn he is in, if any
        // (ChatToolAutoApproval.hostGrantLive). It covers only what ToolApprovalDefaults.hostGrantCovers allows.
        hostGrantLive: (host: String) -> me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.HostGrant? = { null },
        // Fix round 2: something since the grant was made pauses it; it stays paused until he grants again.
        pauseHostGrant: (host: String) -> Unit = {},
        // C review m10: a call the host grant covered keeps it alive; reading the grant does not.
        hostGrantUsed: (host: String) -> Unit = {},
        /** E1 - notes the owner sent while this turn runs, taken once each (null: no steering). */
        steering: (() -> List<String>)? = null,
        // Returns true when [toolName] is a per-call-consent tool (NO_ALWAYS_ALLOW) AND this
        // run has no approval channel (headless cron / sub-agent / workflow / skill-test /
        // external-automation). ChatService injects the closure. The loop converts such
        // tools to Denied with an explanatory envelope — never executed unattended, never
        // parked on a Pending prompt nobody can answer.
        isHeadlessPerCallConsentBlock: suspend (toolName: String, argsJson: String) -> Boolean = { _, _ -> false },
        // True for a read of his personal data in a turn he is not present for (ChatService:
        // personalReadRefused). The loop refuses it with not_present: no card, no park, no YOLO.
        refusesPersonalRead: suspend (toolName: String, argsJson: String) -> Boolean = { _, _ -> false },
        // Wave 1, B1: true for a Termux shell or ssh call in a turn he is not present for (ChatService:
        // shellParksWhenAway). The loop parks it with a card: no YOLO, no grant.
        parksWhenAway: suspend (toolName: String) -> Boolean = { false },
        // Z1-B minor / C review m7: whether this chat's own workspace shows his Download folder now;
        // stamped on each workspace command when it is proposed (ShellRisk.WORKSPACE_DOWNLOAD_KEY).
        workspaceDownloadOn: suspend () -> Boolean = { me.rerere.rikkahub.data.ai.tools.ShellRisk.workspaceDownloadMounted() },
        // Someone other than the owner started this turn (McpUrlGuard.isOthersTurn): only his safe list.
        othersTurn: Boolean = false,
        // What a call refused there is told (TurnPresence.othersRefusalText).
        othersRefusal: String = me.rerere.rikkahub.data.ai.tools.OTHERS_REFUSAL,
        // Optional per-call addendum appended to the system prompt. Used by surfaces that
        // need the model to know runtime context (e.g. "you're talking via Telegram, the
        // chat_id is 12345") without polluting the user message body — without this the
        // preamble is replayed in user history every turn, burning ~80 tokens × N turns.
        systemAddendum: String? = null,
        // The continuity note (days known, turns, conversations). Its counts move every turn, so it
        // rides the chat's full block only: a kept chat's newer message never sends it again.
        continuityNote: String? = null,
        // audit/rooms P3 - room-only prompt slots. Null for every 1:1 turn, which is what keeps
        // a plain chat's request byte-identical (prompt caching depends on it).
        room: RoomPromptContext? = null,
        conversationSystemPrompt: String? = null,
        conversationId: Uuid? = null,
        // An incognito conversation may not write memories: post-turn
        // extraction already refused, but the tool the model can call and the compaction
        // distillation did not, so a fact stored here outlived the chat it came from.
        ephemeral: Boolean = false,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        workspaceCwd: String? = null,
        /** Write the rest of the last (partial) reply into it instead of a new answer. */
        continueReply: Boolean = false,
        // Continue a task that stopped between steps: step 0 asks the model to carry on and
        // writes new parts after the existing ones (see ContinueMode.TASK).
        continueTask: Boolean = false,
        // Forced stops that get a closing summary. ChatService leaves out the ones its
        // reflection retry is about to take over.
        wrapUpStopReasons: Set<String> = WRAP_UP_STOP_REASONS,
        // For a stop left out of [wrapUpStopReasons]: true when the summary is still wanted (the
        // reflection gave no guidance). Asked once, only when the reply has no closing words.
        decideWrapUp: (suspend (stopReason: String, messages: List<UIMessage>) -> Boolean)? = null,
        // What a screen call would press, read from the live screen (probeSensitiveTarget), judged with
        // the wider list when [cautious]: the proposal, resume and run-time checks all read it here.
        probeTarget: (toolName: String, input: JsonElement, cautious: Boolean) -> me.rerere.rikkahub.data.ai.tools.SensitiveTargets.Target? =
            { name, input, cautious -> me.rerere.rikkahub.data.ai.tools.local.probeSensitiveTarget(name, input, cautious) },
        // Returns once the caller has saved the "started" mark ([startedAt]) of [toolCallId], which
        // the loop has just emitted. A call with side effects runs only after it (see runToolBatch).
        awaitToolStartSaved: suspend (toolCallId: String, startedAt: Long) -> Unit = { _, _ -> },
    ): Flow<GenerationChunk> = flow<Any> {
        // The turn's state and its steps live in TurnRun; the flow only runs it, and every emit
        // goes out through this collector.
        TurnRun(
            collector = object : FlowCollector<GenerationChunk> {
                override suspend fun emit(value: GenerationChunk) = this@flow.emit(value)
            },
            settings = settings,
            model = model,
            inputMessages = messages,
            inputTransformers = inputTransformers,
            outputTransformers = outputTransformers,
            assistant = assistant,
            memories = memories,
            tools = tools,
            maxSteps = maxSteps,
            turnDeadlineMs = turnDeadlineMs,
            turnClock = turnClock,
            replanNote = replanNote,
            processingStatus = processingStatus,
            onAfterToolExecution = onAfterToolExecution,
            onBeforeModelRequest = onBeforeModelRequest,
            onModelStepStart = onModelStepStart,
            tokenBudgetBaseline = tokenBudgetBaseline,
            isToolAutoApproved = isToolAutoApproved,
            hostGrantLive = hostGrantLive,
            pauseHostGrant = pauseHostGrant,
            hostGrantUsed = hostGrantUsed,
            steering = steering,
            isHeadlessPerCallConsentBlock = isHeadlessPerCallConsentBlock,
            refusesPersonalRead = refusesPersonalRead,
            parksWhenAway = parksWhenAway,
            workspaceDownloadOn = workspaceDownloadOn,
            othersTurn = othersTurn,
            othersRefusal = othersRefusal,
            systemAddendum = systemAddendum,
            continuityNote = continuityNote,
            room = room,
            conversationSystemPrompt = conversationSystemPrompt,
            conversationId = conversationId,
            ephemeral = ephemeral,
            conversationModeInjectionIds = conversationModeInjectionIds,
            conversationLorebookIds = conversationLorebookIds,
            workspaceCwd = workspaceCwd,
            continueReply = continueReply,
            continueTask = continueTask,
            wrapUpStopReasons = wrapUpStopReasons,
            decideWrapUp = decideWrapUp,
            probeTarget = probeTarget,
            awaitToolStartSaved = awaitToolStartSaved,
        ).runTurn()
    }
        .onStart {
            // Per-turn slot (never the old process-global reset):
            // a concurrent/headless turn cannot wipe or read this turn's navigation record.
            AgentTurnTracker.beginTurn(conversationId)
            // Surface the overlay so the user sees that automation is happening even when the
            // agent runs from Telegram.
            AgentOverlay.show(context)
        }
        .onCompletion {
            // Read the record BEFORE dropping the slot, then always release both per-turn
            // resources (cancellation included).
            handleAutoReturnAfterTurn(conversationId)
            AgentTurnTracker.endTurn(conversationId)
            AgentOverlay.hide(context)
        }
        // A failure travels behind the chunks emitted before it. Thrown across the dispatcher
        // boundary it cancelled a collector still behind (Main busy for a moment): the chunks in
        // between were dropped, so the caller decided its retry on a reply without the step that
        // had just run, and ran that step's tools again.
        .catch { failure -> emit(TurnFailed(failure)) }
        .flowOn(dispatcher)
        .map { item -> if (item is TurnFailed) throw item.failure else item as GenerationChunk }

    /**
     * One turn of [generateText]. What the turn carries from step to step is kept in properties
     * under the names the loop has always used; [runTurn] runs the planning pass, the steps and
     * the turn's end. Every emit goes through the flow's own collector, in the same order as before.
     */
    private inner class TurnRun(
        collector: FlowCollector<GenerationChunk>,
        private val settings: Settings,
        private val model: Model,
        inputMessages: List<UIMessage>,
        private val inputTransformers: List<InputMessageTransformer>,
        private val outputTransformers: List<OutputMessageTransformer>,
        private val assistant: Assistant,
        private val memories: List<MemorySnapshot>,
        private val tools: List<Tool>,
        private val maxSteps: Int,
        private val turnDeadlineMs: Long?,
        private val turnClock: TurnClock?,
        private val replanNote: String?,
        private val processingStatus: MutableStateFlow<String?>,
        private val onAfterToolExecution: suspend (List<UIMessage>) -> List<UIMessage>?,
        private val onBeforeModelRequest: suspend () -> Unit,
        private val onModelStepStart: (StepStartMark) -> Unit,
        tokenBudgetBaseline: Long,
        private val isToolAutoApproved: suspend (toolName: String, chatGrantSuspended: Boolean, yoloTripwire: Boolean) -> Boolean,
        private val hostGrantLive: (host: String) -> me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.HostGrant?,
        private val pauseHostGrant: (host: String) -> Unit,
        private val hostGrantUsed: (host: String) -> Unit,
        private val steering: (() -> List<String>)?,
        private val isHeadlessPerCallConsentBlock: suspend (toolName: String, argsJson: String) -> Boolean,
        private val refusesPersonalRead: suspend (toolName: String, argsJson: String) -> Boolean,
        private val parksWhenAway: suspend (toolName: String) -> Boolean,
        private val workspaceDownloadOn: suspend () -> Boolean,
        private val othersTurn: Boolean,
        private val othersRefusal: String,
        private val systemAddendum: String?,
        private val continuityNote: String?,
        private val room: RoomPromptContext?,
        private val conversationSystemPrompt: String?,
        private val conversationId: Uuid?,
        private val ephemeral: Boolean,
        private val conversationModeInjectionIds: Set<Uuid>,
        private val conversationLorebookIds: Set<Uuid>,
        private val workspaceCwd: String?,
        private val continueReply: Boolean,
        private val continueTask: Boolean,
        private val wrapUpStopReasons: Set<String>,
        private val decideWrapUp: (suspend (stopReason: String, messages: List<UIMessage>) -> Boolean)?,
        private val probeTarget: (toolName: String, input: JsonElement, cautious: Boolean) -> me.rerere.rikkahub.data.ai.tools.SensitiveTargets.Target?,
        private val awaitToolStartSaved: suspend (toolCallId: String, startedAt: Long) -> Unit,
    ) : FlowCollector<GenerationChunk> by collector {
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        val providerImpl = providerManager.getProviderByType(provider)

        // Replay safety: scan the input messages for tools that were Approved + began
        // execution but never produced output (process killed mid-execute). Without this
        // pass, the loop below would treat them as "Approved, ready to run" and execute
        // them AGAIN on replay — could double-charge a remote, duplicate a message send,
        // re-overwrite a file. Flip them to Denied so the model sees a deterministic
        // envelope and decides whether to retry deliberately.
        var messages: List<UIMessage> = inputMessages.map { msg ->
            val newParts = msg.parts.map { part ->
                if (part is UIMessagePart.Tool && part.isInterruptedAttempt) {
                    Log.w(TAG, "replay: ${part.toolName} (${part.toolCallId}) had executionStartedAt set with empty output → Denied(interrupted_unknown_outcome)")
                    part.copy(approvalState = ToolApprovalState.Denied(
                        "interrupted_unknown_outcome: a previous attempt to execute this tool started " +
                            "but did not complete (process killed mid-execute). The side effect MAY OR " +
                            "MAY NOT have happened. Verify the target state before retrying — do not " +
                            "blindly re-run the same call.",
                        source = me.rerere.ai.ui.DenialSource.INTERRUPTED,
                    ))
                } else part
            }
            if (newParts == msg.parts) msg else msg.copy(parts = newParts)
        }

        // His My servers list, for YOLO's tripwire: a call to one of them after outside text asks,
        // and so does any tool of an MCP server on his network.
        val myServers = me.rerere.rikkahub.data.ai.net.MyServers.entries(settings.networkSetting.myServers)
        val privateMcp = me.rerere.rikkahub.data.ai.mcp.control.privateMcpToolPrefixes(settings.mcpServers, myServers)

        var loopGuardTripCount = 0
        // A Continue (each long-task round is one) starts a fresh loop-guard window: the earlier
        // rounds wrote into the same reply, so "since the user's message" spanned the whole task.
        val loopGuardPriorRoundIds: Set<String> = if (continueTask || continueReply) {
            messages.drop(messages.indexOfLast { it.role == MessageRole.USER } + 1)
                .flatMap { it.getTools() }
                .mapTo(HashSet()) { it.toolCallId }
        } else {
            emptySet()
        }
        // Full-protocol follow-up (L2-F3): remember why the loop ends. Force-ends used
        // to be Log.w-only, so a capped turn completed as plain success everywhere else.
        var forcedStop: String? = null
        var exitedNaturally = false
        // Tool-search round - per-turn activation set shared by tool_search and the
        // per-step exposure filter. Declared per generateText call (per turn): tools
        // activated by search stay visible for the rest of THIS turn only.
        // Pre-seeded with what this conversation already activated, read from its own messages
        // (F5): a stable daily tool set skips the discovery round-trip, and the tools array
        // stays the same from turn to turn and across restarts.
        val activatedToolNames = mutableSetOf<String>()
        init {
            activatedToolNames += me.rerere.rikkahub.data.ai.tools.activationsFromHistory(messages)
        }

        // SOTA round C - planning pass ("Plan -> Act -> Reflect"). For task-shaped fresh
        // turns on non-reasoning models, one fast-model call drafts a short plan. The text
        // rides the volatile tail (cache-maximal position; see the volatile block below)
        // and the steps are attached to the final assistant message as a Plan annotation.
        // Planning must never break a turn - any failure degrades to plan-less generation.
        var plannedSteps: List<String>? = null
        // The turn's clock and the plan block its requests carry: set by runTurn once the
        // planning pass is done, so a slow plan call does not use up the turn's time.
        var turnStartMs = 0L
        var deadlineMs = 0L
        var recordingGivenBackMs = 0L
        var planBlockForRequest: String? = null

        // The plan card shows the model's own update_plan reports (see turnPlan); the planning
        // pass' steps are only a draft until the model adopts them.
        fun currentPlanAnnotation(): UIMessageAnnotation.Plan? = turnPlan(messages, plannedSteps, room?.replyOwner)

        // The last step's tool list: the wrap-up request repeats it so the cached prefix holds.
        var lastStepTools: List<Tool>? = null
        // The steps-left note goes out once per turn.
        var budgetNoteSent = false
        // Screen actions in a row that changed nothing (see unchangedScreenActions).
        var noChangeStreak = 0
        // The "check before you finish" request: asked once per turn, and sent with every
        // request until the model answers without tools again.
        var verifyAsked = false
        var verifyActive = false
        // The messages as they were when the look's latest request started: its answer was
        // already there.
        var preVerifyMessages: List<UIMessage>? = null
        // Per-turn tool outcome accounting for the no-progress classifier.
        var toolCallsThisTurn = 0
        var toolErrorsThisTurn = 0
        // Memory usage stamps once per TURN (flushed after the step loop).
        val turnUsedMemories = LinkedHashSet<Int>()
        // One assistant message is reused across steps, so its usage
        // field can only ever hold the CURRENT step's numbers; the turn total is accumulated here.
        var turnUsage: TokenUsage? = null
        // W0.3 - each request's own numbers and, when it missed the cache, the likely reason.
        val stepUsages = mutableListOf<me.rerere.ai.ui.StepUsage>()
        // True once the running request's usage is part of [turnUsage]; false while a request writes the reply.
        var stepCounted = true
        var previousStepToolNames: List<String>? = null
        var previousStepAtMs: Long? = null
        var compactedSinceLastStep = false
        // Spend of the conversation outside this request's messages. Grows when a mid-turn
        // compaction folds messages (and their usage) away, so the cap still counts them.
        var budgetBaseline = tokenBudgetBaseline

        /** The reply this turn writes, when [list] ends with it (in a room, a peer's reply is not it). */
        private fun replyIn(list: List<UIMessage>): UIMessage? =
            list.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT && room?.replyOwner?.owns(it) != false }

        // DeepSeek bills by the hour the request ran (peak is twice off-peak).
        private fun plusRequest(usage: TokenUsage?): TokenUsage? = accumulateStepUsage(
            turnUsage,
            me.rerere.rikkahub.data.ai.cost.CostEngine.withDeepSeekHourCost(provider, model, usage),
        )

        /** Adds the request that just ended, or failed, to the turn's total, once; returns its own usage. */
        private fun countStep(): TokenUsage? {
            if (stepCounted) return null
            stepCounted = true
            return replyIn(messages)?.usage.also { turnUsage = plusRequest(it) }
        }

        /**
         * [list] as the chat gets it: the reply carries what the whole turn has cost so far. The loop's
         * own copy keeps one request's figure, and the chat saves what it is given, so a Stop or a kill
         * used to save the last request's cost only.
         */
        private fun withCostSoFar(list: List<UIMessage>): List<UIMessage> {
            val reply = replyIn(list) ?: return list
            val total = (if (stepCounted) turnUsage else plusRequest(reply.usage)) ?: return list
            val steps = stepUsages.toList().ifEmpty { reply.stepUsages }
            if (reply.usage == total && reply.stepUsages == steps) return list
            return list.dropLast(1) + reply.copy(usage = total, stepUsages = steps)
        }

        private suspend fun emitMessages(list: List<UIMessage>) = emit(GenerationChunk.Messages(withCostSoFar(list)))

        // The turn's stop mark, total usage and plan on the reply.
        fun stampTurnEnd(list: List<UIMessage>, reason: String?): List<UIMessage> {
            val last = list.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return list
            var updated = last
            turnUsage?.let { updated = updated.copy(usage = it) }
            if (stepUsages.isNotEmpty()) updated = updated.copy(stepUsages = stepUsages.toList())
            if (reason != null && updated.stopReason == null) updated = updated.copy(stopReason = reason)
            return withPlanAnnotation(list.dropLast(1) + updated, turnPlan(list, plannedSteps, room?.replyOwner))
        }
        // The context block of this turn, built by its first model request and re-sent
        // byte-identical by the rest (prefix caching; see generateInternal). On the phone it is
        // the chat's own block, kept from turn to turn while the engine has it cached.
        var turnContextBlock: String? = null

        // Today's date for the first request of a turn that re-sends a block built on an earlier day.
        var dayNote: String? = null

        // A model on the phone: this turn's prompt budget, the chat's block and tool set (see
        // LocalTurn). Null for every other model.
        var local: LocalTurn? = null

        /**
         * What a turn on a model on the phone needs before its first request: the context the
         * engine will really give it, how fast the model reads there, and the chat's block when it
         * still holds. Null for any other model.
         *
         * Only llama.cpp gets the block and the fixed tool set for now. LiteRT 0.13.1 keeps 500
         * characters of system text, so a block there would be cut off while its memories still
         * counted as shown; it keeps the per-turn context on the newest message until its rework
         * (real history, no system cut) lands. Its request's context is recorded all the same.
         */
        suspend fun beginLocalTurn(): LocalTurn? {
            if (!provider.isOnDevice()) return null
            val contextTokens = OnDeviceFacts.contextTokens(providerImpl, provider, model)
            contextTokens?.let { OnDeviceFacts.recordContext(model.id, it) }
            if (provider !is ProviderSetting.LlamaCppLocal) return null
            val speed = OnDeviceFacts.speed(provider, model)
            val historyIds = messages.map { it.id }
            val window = contextTokens?.takeIf { it > 0 } ?: LocalPromptBudget.ASSUMED_CONTEXT_TOKENS
            val budget = LocalPromptBudget.of(
                contextTokens = window,
                sample = speed.sample,
                onGpu = speed.onGpu,
                // What llama.cpp lets the whole prompt hold next to this assistant's reply cap, the
                // one the provider budgets with: the prefix may take only a share of it.
                inputTokens = me.rerere.llamacpp.ContextPlanner.inputTokenBudget(window, assistant.maxTokens),
            )
            // What the block's content depends on besides the memories themselves: built under other
            // settings (the memory switch, recent chats, someone else's turn, a style he wrote), it is
            // built again. A style learned from his messages stays as the block was built with it.
            val blockSettings = listOf(
                assistant.enableMemory,
                assistant.useGlobalMemory,
                assistant.enableRecentChatsReference,
                othersTurn,
                assistant.styleDirective?.trim().orEmpty(),
            ).joinToString("|")
            var kept = localContexts.begin(
                engine = provider.javaClass.name,
                conversationId = conversationId,
                assistantId = assistant.id,
                modelId = model.id,
                historyIds = historyIds,
                settings = blockSettings,
                measured = budget.measured,
                prefixTokens = budget.coldPrefixTokens,
            )
            // A memory the kept prompt carries was edited, deleted, archived or put out of the
            // prompt since (or the profile was rewritten): it is built again without the old text.
            // A room member's recall reads the pool its members share as well.
            val key = conversationId?.let { LocalContextStore.Key(it, assistant.id) }
            if (kept != null && key != null) {
                val stamps = localContexts.keptStamps(key, historyIds)
                if (stamps.isNotEmpty()) {
                    val now = agentMemory.servedStamps(assistant.id, assistant.useGlobalMemory, stamps.keys, sharedPool = room != null)
                    if (stamps.any { (id, stamp) -> now[id] != stamp }) {
                        localContexts.drop(key)
                        kept = null
                    }
                }
            }
            return LocalTurn(
                budget = budget,
                store = localContexts,
                conversationId = conversationId,
                assistantId = assistant.id,
                modelId = model.id,
                historyIds = historyIds,
                settings = blockSettings,
                kept = kept,
                // A retry after a reflection tells the newest message what went wrong.
                freshNotes = replanNote != null,
            )
        }

        // The reply through this turn's output transformers: as stored, as shown, and once a
        // request has finished.
        suspend fun List<UIMessage>.outputTransforms(): List<UIMessage> = transforms(outputTransformers, context, model, assistant, settings)
        suspend fun List<UIMessage>.outputVisualTransforms(): List<UIMessage> = visualTransforms(outputTransformers, context, model, assistant, settings)
        suspend fun List<UIMessage>.outputFinishTransforms(): List<UIMessage> = onGenerationFinish(outputTransformers, context, model, assistant, settings)

        // One call the model just proposed: the safety floor, the presence rules, a card or a grant,
        // and the marks its card and its run read. Returns the call as it is stored and, for a
        // screen call that asks, the spot it would press (its picture is taken after the step's
        // decisions).
        suspend fun decideProposedCall(
            proposed: UIMessagePart.Tool,
            pressCautious: Boolean,
            dispatchable: (String) -> Tool?,
        ): Pair<UIMessagePart.Tool, me.rerere.rikkahub.data.ai.tools.ApprovalPoint?> {
            // Almost-JSON arguments (trailing commas, single quotes) are repaired HERE,
            // before any check, and the repaired text is what is stored and run: the
            // safety floor, needsApproval, the risk review and the card all parse the
            // input, and each fails open on text that does not parse.
            val tool = withRepairedInput(proposed)
            val toolDef = dispatchable(tool.toolName)
            // HARDLINE check: certain command patterns (rm -rf /, mkfs, shutdown,
            // fork bomb, …) are blocked unconditionally — even "Always Allow"
            // can't override. We check BEFORE the auto-approval lookup so a
            // permanently-allowed termux/ssh tool still can't smuggle one of
            // these through. Result: tool is marked Denied with the hardline
            // reason, the regular Denied branch downstream emits an error
            // envelope to the model without executing.
            val hardlineReason = me.rerere.rikkahub.data.ai.tools
                .HardlineCommandGuard.checkTool(tool.toolName, tool.input)
            // A shell call's review: its risk flags and whether outside text reached this
            // turn. Either keeps an "Allow for this task" grant from covering it, and the
            // card names them.
            val review = if (tool.approvalState is ToolApprovalState.Auto) {
                me.rerere.rikkahub.data.ai.tools.ShellRisk.reviewFor(tool, messages)
            } else {
                null
            }
            // The decision itself lives in
            // [decideApprovalState] so it can be tested as behaviour.
            // A workspace write to AGENTS.md, ~/.agents or /skills is a standing
            // instruction for every later chat: it asks even in YOLO mode.
            val writesPromptFile = me.rerere.rikkahub.data.ai.tools
                .workspaceCallWritesPromptFile(tool.toolName, tool.inputAsJson())
            // Fix round 1: writing curl's, wget's or ssh's config changes what a later plain
            // curl or ssh does; it asks (with a hold) even in YOLO mode.
            // Fix round 2: known by name, by the folder the chat's shell stands in, or by the
            // variable that moves where curl and wget look.
            // Wave 1, B5: every start-up file write by a Termux or workspace writer (any dotfile in
            // home, $PREFIX/etc, the workspace's /root/.x and /etc/profile.d) asks with a hold too.
            val writesClientConfig = me.rerere.rikkahub.data.ai.tools.ShellRisk.writesClientConfig(
                tool.toolName,
                tool.input,
                inClientConfigFolder = me.rerere.rikkahub.data.ai.tools.ShellRisk.inClientConfigFolder(tool, messages),
            ) || tool.toolName in me.rerere.rikkahub.data.ai.tools.ShellRisk.STARTUP_WRITERS &&
                review?.flags?.contains(me.rerere.rikkahub.data.ai.tools.ShellRisk.Flag.STARTUP_FILE) == true
            // F8 - a tap on Send, Pay, Delete, Accept or Allow commits something the owner
            // cannot take back: it asks every time, past YOLO and past a chat grant, and the
            // card names the button. Read from the live screen, so only proposals look. While
            // the chat is cautious, OK / Confirm / ... and a control with no label ask too.
            val sensitive = if (tool.approvalState is ToolApprovalState.Auto) {
                probeTarget(tool.toolName, tool.inputAsJson(), pressCautious)
            } else {
                null
            }
            // A keyed web_fetch the tool refuses before sending anything (a key name with no
            // saved key, or a host the key is not bound to) skips its card and runs into that
            // refusal; it is marked so the keys are checked again just before it runs.
            val keyRefusedUnasked = me.rerere.rikkahub.data.ai.tools.local.webFetchKeyCallRefused(tool.toolName, tool.inputAsJson())
            // Fix round 2: the host when his host grant covered this call; the part is marked
            // with it, and termux_run_command then runs it clean (hostGrantInvocation).
            var coveredHost: String? = null
            val decision = decideApprovalState(
                approvalState = tool.approvalState,
                hardlineReason = hardlineReason,
                othersRefused = othersTurn && me.rerere.rikkahub.data.ai.tools.othersCallRefused(tool.toolName, tool.input),
                othersRefusal = othersRefusal,
                personalReadNotPresent = refusesPersonalRead(tool.toolName, tool.input),
                headlessBlocked = isHeadlessPerCallConsentBlock(tool.toolName, tool.input),
                parksWhenAway = parksWhenAway(tool.toolName),
                needsApproval = writesPromptFile || writesClientConfig || sensitive != null ||
                    // "Remember X" from the owner himself is his consent to that one memory;
                    // "@Scout ..." naming his own sub-agent, to that one dispatch
                    // (ToolApprovalDefaults.OWNER_REQUEST_CONSENT lists both and why).
                    (toolDef?.needsApproval(tool.inputAsJson()) == true &&
                        !me.rerere.rikkahub.data.ai.tools.ownerAskedToRemember(tool.toolName, tool.inputAsJson(), messages) &&
                        !me.rerere.rikkahub.subagent.ownerAskedToDelegate(tool.toolName, tool.inputAsJson(), messages, assistant.subAgents) &&
                        !keyRefusedUnasked) ||
                    // A workspace command the review flags, or one proposed after outside
                    // text came in, asks even where the workspace runs commands unasked.
                    (tool.toolName in me.rerere.rikkahub.data.ai.tools.ShellRisk.WORKSPACE_SHELLS && review?.suspendsGrant == true),
                isAutoApproved = {
                    // Outside text anywhere in this chat, until he taps "I trust this chat",
                    // pauses send / spend / fetch / outward-or-lasting grants; a link the turn
                    // already showed does not (any link, when this turn read neither outside
                    // text nor his personal data: ShellRisk.linksSeenInChat).
                    val untrusted = me.rerere.rikkahub.data.ai.tools.ShellRisk.untrustedSourceInChat(messages)
                    val seen = if (untrusted != null) {
                        me.rerere.rikkahub.data.ai.tools.ShellRisk.linksSeenInChat(messages)
                    } else {
                        me.rerere.rikkahub.data.ai.tools.OutwardActions.Seen()
                    }
                    val outsideText = untrusted != null &&
                        me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.asksAfterOutsideText(tool.toolName, tool.input, seen)
                    // YOLO's one question: that outside text plus a high-risk call (a risky
                    // shell command, a send, an outward or lasting call). It pauses the grants
                    // for this call too.
                    // A click or keystroke on a page of one of his servers counts too.
                    val pageOnMyServer = me.rerere.rikkahub.browser.BrowserController.pageHost()
                        ?.let { me.rerere.rikkahub.data.ai.net.MyServers.matches(myServers, it) } == true
                    val tripwire = me.rerere.rikkahub.data.ai.tools.YoloTripwire.trips(
                        tool.toolName, tool.input, review, untrusted, seen, myServers, pageOnMyServer, privateMcp,
                    )
                    // C1: his "Allow <host> for this task" covers a grammar read of that host.
                    // Fix round 1 (I1): the replies of that host's own grammar reads don't pause
                    // it; any other outside text, and a personal read this turn, do.
                    // Fix round 2: anything since the grant was made (but that host's own reads)
                    // pauses it for the rest of its life.
                    val hostCovered = !othersTurn && me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.hostGrantCovers(
                        tool.toolName, tool.input, review?.flags,
                        grant = hostGrantLive,
                        pausedSince = { host, origin -> me.rerere.rikkahub.data.ai.tools.ShellRisk.hostGrantPausedSince(messages, origin, host) },
                        pause = pauseHostGrant,
                        personalReadThisTurn = { me.rerere.rikkahub.data.ai.tools.ShellRisk.personalReadThisTurn(messages) },
                    )
                    // A web_fetch write (POST, PUT, PATCH, DELETE) is never covered by a chat grant.
                    val grantPaused = me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.grantPaused(
                        tool.toolName, tool.input, review?.suspendsGrant == true, outsideText, tripwire,
                    )
                    val cleared = !writesPromptFile && !writesClientConfig && sensitive == null
                    if (cleared && hostCovered) {
                        coveredHost = me.rerere.rikkahub.data.ai.tools.ShellRisk.hostGrantTarget(tool.toolName, tool.input)
                        coveredHost?.let(hostGrantUsed)
                    }
                    cleared && (hostCovered || isToolAutoApproved(tool.toolName, grantPaused, tripwire))
                },
            )
            if (decision is ToolApprovalState.Denied && hardlineReason != null) {
                Log.w(TAG, "hardline-blocked ${tool.toolName}: $hardlineReason")
            } else if (decision is ToolApprovalState.Denied && decision.source == me.rerere.ai.ui.DenialSource.NOT_PRESENT) {
                Log.w(TAG, "not-present: ${tool.toolName} refused (${decision.reason})")
            } else if (decision is ToolApprovalState.Denied) {
                Log.w(TAG, "headless-blocked ${tool.toolName}: needs a live approval channel")
            }
            // U2 - a screen call that asks says where it lands (the control, the app) and
            // gets a picture of the spot, taken below while that app is still in front.
            val point = if (decision is ToolApprovalState.Pending) {
                me.rerere.rikkahub.data.ai.tools.local.probeApprovalPoint(tool.toolName, tool.inputAsJson())
            } else {
                null
            }
            val transformed = if (decision == tool.approvalState) {
                tool
            } else {
                tool.copy(approvalState = decision).also { pending ->
                    if (decision is ToolApprovalState.Pending && (review != null || sensitive != null || point != null)) {
                        pending.metadata = kotlinx.serialization.json.buildJsonObject {
                            tool.metadata?.forEach { (k, v) -> put(k, v) }
                            review?.let { put(me.rerere.rikkahub.data.ai.tools.ShellRisk.Review.METADATA_KEY, it.toJson()) }
                            sensitive?.let { put(me.rerere.rikkahub.data.ai.tools.SensitiveTargets.METADATA_KEY, it.toJson()) }
                            point?.let { put(me.rerere.rikkahub.data.ai.tools.ApprovalPoint.METADATA_KEY, it.toJson()) }
                        }
                    }
                    // The parked call carries whether he was present for this turn, so its
                    // resume runs the rest of the turn the same way (ChatApprovalController).
                    if (decision is ToolApprovalState.Pending) {
                        pending.metadata = me.rerere.rikkahub.data.ai.tools.withTurnPresence(
                            pending.metadata,
                            present = conversationId?.let { !me.rerere.rikkahub.data.ai.tools.HeadlessConversations.inAppTurn(it) } ?: true,
                        )
                    }
                }
            }
            val host = coveredHost
            val stamped = if (tool.toolName in me.rerere.rikkahub.data.ai.tools.ShellRisk.WORKSPACE_SHELLS) {
                transformed.copy(
                    metadata = kotlinx.serialization.json.JsonObject(
                        transformed.metadata.orEmpty() + (
                            me.rerere.rikkahub.data.ai.tools.ShellRisk.WORKSPACE_DOWNLOAD_KEY to
                                kotlinx.serialization.json.JsonPrimitive(workspaceDownloadOn())
                            ),
                    ),
                )
            } else if (keyRefusedUnasked && decision is ToolApprovalState.Auto) {
                me.rerere.rikkahub.data.ai.tools.local.markedKeyRefusedUnasked(transformed)
            } else {
                transformed
            }
            val decided = if (host != null && decision is ToolApprovalState.Auto) {
                stamped.copy(
                    metadata = kotlinx.serialization.json.JsonObject(
                        stamped.metadata.orEmpty() +
                            (me.rerere.rikkahub.data.ai.tools.HOST_GRANT_KEY to kotlinx.serialization.json.JsonPrimitive(host)),
                    ),
                )
            } else {
                stamped
            }
            return decided to point
        }

        // The checks made again right before an approved or unasked call runs, in this order:
        // the safety floor, someone else's turn, an unattended run, his absence, keys changed
        // since a skipped card, and a press whose target moved. Returns the call as refused
        // (what the model is told), or null when it may run.
        suspend fun refusalBeforeRun(tool: UIMessagePart.Tool): UIMessagePart.Tool? {
            // Defence-in-depth HARDLINE re-check: the primary check (decideProposedCall)
            // only runs when approvalState is Auto (the generation step that just
            // proposed the tool). On the resume path (the step loop's pendingTools branch)
            // tools arrive here with state=Approved and skip that block entirely.
            // Re-check here so that a hardline-matched tool persisted in Approved
            // state from an old DB row (pre-hardline schema, direct DB edit) can
            // never execute via the resume path.
            val resumeHardlineReason = me.rerere.rikkahub.data.ai.tools
                .HardlineCommandGuard.checkTool(tool.toolName, tool.input)
            if (resumeHardlineReason != null) {
                Log.w(TAG, "generateText: resume-path hardline re-check blocked ${tool.toolName}: $resumeHardlineReason")
                // Refused like a proposal: same wording, and the card shows it blocked.
                val denial = hardlineDenial(resumeHardlineReason)
                return tool.copy(
                    approvalState = denial,
                    output = listOf(UIMessagePart.Text(deniedToolEnvelope(denial))),
                )
            }

            // A call off his safe list approved before (his own card, an old grant, a
            // replayed call) in a turn someone else started: refused like a proposal.
            if (othersTurn && me.rerere.rikkahub.data.ai.tools.othersCallRefused(tool.toolName, tool.input)) {
                Log.w(TAG, "generateText: resume-path others re-check blocked ${tool.toolName}")
                return tool.copy(
                    approvalState = othersTurnDenial(othersRefusal),
                    output = listOf(UIMessagePart.Text(deniedToolEnvelope(othersTurnDenial(othersRefusal)))),
                )
            }

            // Defence-in-depth HEADLESS re-check: the proposal-time deny
            // (decideProposedCall) only runs while approvalState is
            // Auto; tools arriving here as Approved skipped it entirely, so an
            // approval granted in an interactive context could execute in a
            // headless run (cron / sub-agent / workflow) that has no live
            // consent channel. Same predicate as the proposal-time check.
            if (isHeadlessPerCallConsentBlock(tool.toolName, tool.input)) {
                Log.w(TAG, "generateText: resume-path headless re-check blocked ${tool.toolName}")
                return tool.copy(
                    approvalState = headlessDenial(),
                    output = listOf(UIMessagePart.Text(deniedToolEnvelope(headlessDenial()))),
                )
            }

            // A personal read approved before this turn lost his presence (a call
            // parked in an older build, then resumed not present): refused the same way.
            if (refusesPersonalRead(tool.toolName, tool.input)) {
                Log.w(TAG, "generateText: resume-path not-present re-check blocked ${tool.toolName}")
                return tool.copy(
                    approvalState = personalReadNotPresentDenial(),
                    output = listOf(UIMessagePart.Text(deniedToolEnvelope(personalReadNotPresentDenial()))),
                )
            }

            // A keyed web_fetch that skipped its card because the tool refuses it: if
            // Settings › Keys changed while it waited (a sibling's card), it would now be
            // sent unasked, so it is refused here instead.
            me.rerere.rikkahub.data.ai.tools.local.keyRefusedUnaskedRecheck(tool)?.let { refusal ->
                Log.w(TAG, "generateText: ${tool.toolName} keys changed since its card was skipped")
                return tool.copy(output = listOf(UIMessagePart.Text(refusal)))
            }

            // F8 - the owner approved pressing a named button in a named app. The
            // screen may have moved on while the card waited: the target is read again
            // and must still be the same button in the same app, or the call is refused.
            // An approved OK / Confirm stays judged with the wider list (cautiousFor), so
            // his "I trust this chat" while the card waited does not refuse it.
            me.rerere.rikkahub.data.ai.tools.SensitiveTargets.of(tool)?.let { approved ->
                val now = probeTarget(
                    tool.toolName,
                    tool.inputAsJson(),
                    me.rerere.rikkahub.data.ai.tools.SensitiveTargets.cautiousFor(approved, messages),
                )
                if (now == null || now.label != approved.label || now.packageName != approved.packageName) {
                    Log.w(TAG, "generateText: ${tool.toolName} target changed while waiting for approval")
                    return tool.copy(
                        output = listOf(
                            UIMessagePart.Text(
                                json.encodeToString(buildJsonObject {
                                    put("error", JsonPrimitive("target_changed"))
                                    put("detail", JsonPrimitive(
                                        "The owner approved pressing \"${approved.label}\", but that is no longer what " +
                                            "this call would press. Read the screen again and ask again if needed."
                                    ))
                                })
                            )
                        )
                    )
                }
            }
            return null
        }

        /** The planning pass, then the steps, then the turn's end. */
        suspend fun runTurn() {
            // A reflection RETRY tails on the failed assistant turn; planningInput
            // then falls back to the last user message so the replan note actually gets planned.
            val lastReal = messages.lastOrNull { !it.isSynthetic && it.role != MessageRole.SYSTEM }
            val planningText: String? = PlanningPass.planningInput(
                lastRealIsUser = lastReal?.role == MessageRole.USER,
                lastRealText = lastReal?.toText(),
                lastUserText = messages.lastOrNull { m -> !m.isSynthetic && m.role == MessageRole.USER }?.toText(),
                replanNote = replanNote,
            )
            // Decided by where the planner runs, not by the model's REASONING mark: a chat on the
            // phone has no planner unless a fast model off the phone is set.
            val plannerModel = optionalHelperModel(settings, fallback = model)
            if (
                planningText != null &&
                plannerModel != null &&
                PlanningPass.shouldPlan(
                    text = planningText,
                    isReasoning = model.abilities.contains(ModelAbility.REASONING),
                    enabled = settings.enablePlanningPass,
                    isHeadless = conversationId == null || HeadlessConversations.isHeadless(conversationId),
                )
            ) {
                processingStatus.value = agentStrings.planning
                try {
                    plannedSteps = planTurn(
                        PlanningPass.replanUserText(planningText, replanNote),
                        tools,
                        settings,
                        plannerModel,
                        providerManager,
                    )
                } finally {
                    // This was a plain assignment after the call, so a
                    // plan that threw (or a Stop during planning) left processingStatus = "Planning…"
                    // forever; BrowserMiniChat reads that as isGenerating, so its command bar stayed
                    // disabled until the process restarted.
                    processingStatus.value = null
                }
            }
            // The wall-clock turn budget guards the ACT loop: start
            // the clock after the planning pass so a slow plan call cannot consume tool budget.
            turnStartMs = android.os.SystemClock.elapsedRealtime()
            // The budget is an ABSOLUTE deadline, not a per-call clock.
            // A context-limit retry, a failover and a reflection retry each re-enter generateText;
            // with a clock that restarted per call, a nominal 10-minute turn could run 30+. The
            // caller passes the first attempt's deadline; a fresh turn passes null and gets one
            // from now. Callers that don't care (research, study, sub-agent) keep the old shape.
            // A recording's own time moves it later (deadlineAfterTool), up to one recording's length a
            // turn in all (recordingGivenBackMs).
            deadlineMs = turnClock?.deadlineMs ?: turnDeadlineMs ?: turnDeadlineFrom(turnStartMs)
            recordingGivenBackMs = turnClock?.givenBackMs ?: 0L
            // Prebuilt once for the wire prompts; rides the volatile tail in generateInternal.
            planBlockForRequest = plannedSteps
                ?.takeIf { it.isNotEmpty() }
                ?.let { steps -> draftPlanBlock(steps, canUpdate = true) }
            // A model on the phone: a follow-up turn re-sends the chat's block the engine has cached.
            local = beginLocalTurn()
            turnContextBlock = local?.keptBlock
                // A cloud 1:1 turn that carries on after the newest message (an approval, a
                // Continue, a failover) sends that message's stored block again, so the reply
                // already written after it stays valid; a reflection note or a plan needs a new one.
                ?: reusableSentContext(messages)?.takeIf {
                    room == null && !provider.isOnDevice() && !othersTurn && replanNote == null && planBlockForRequest == null
                }?.also { reused -> dayNote = staleDayLine(reused, java.time.LocalDate.now()) }?.text

            for (stepIndex in 0 until maxSteps) {
                // ONE output budget per STEP (= one model request). The
                // per-call cap bounded a single tool, not the request the model actually receives.
                val stepOutputBudget = ToolOutputBudget()
                if (stepGuards(stepIndex)) break

                Log.i(TAG, "streamText: start step #$stepIndex (${model.id})")

                val stepTools = buildStepTools()

                // Check if we have tool calls ready to continue after user interaction.
                val pendingTools = messages.lastOrNull()?.getTools()?.filter {
                    it.canResumeExecution
                } ?: emptyList()

                // Mixed-state guard: if the last message has tools STILL in Pending (waiting
                // on user approval keyboard) but nothing canResumeExecution, the existing
                // path would call generateInternal and start a brand-new assistant turn,
                // orphaning the Pending tool. Bail out instead and let handleToolApproval
                // re-enter when the user taps the keyboard.
                if (pendingTools.isEmpty()) {
                    val lastHasPending = messages.lastOrNull()?.parts?.any { p ->
                        p is UIMessagePart.Tool && p.isPending
                    } == true
                    if (lastHasPending) {
                        Log.i(TAG, "generateText: last message has Pending tools; waiting for approval, not regenerating")
                        exitedNaturally = true
                        break
                    }
                }

                val toolsToProcess: List<UIMessagePart.Tool>

                // Skip generation if we have approved/denied tool calls to handle
                if (pendingTools.isEmpty()) {
                    when (val outcome = stepTools.runModelStep(stepIndex)) {
                        StepOutcome.Continue -> continue
                        StepOutcome.Stop -> break
                        is StepOutcome.Proceed -> toolsToProcess = outcome.toolsToProcess
                    }
                } else {
                    // Resuming after user interaction - use the resumable tools, plus any Auto
                    // sibling from the same step that never executed because the step broke early
                    // on a Pending tool (#107).
                    toolsToProcess = resumableToolsIncludingUnexecutedAuto(messages.last().getTools())
                    Log.i(TAG, "generateText: resuming with ${toolsToProcess.size} resumable tools")
                }

                if (stepTools.runToolBatch(stepIndex, stepOutputBudget, toolsToProcess) == StepOutcome.Stop) break
            }

            finishTurn()
        }

        /**
         * The checks before each step: the turn's time, the hard token cap, a sub-agent's own caps
         * and the loop guard's trips. True when one of them ends the turn here, with its reason in
         * forcedStop.
         */
        private fun stepGuards(stepIndex: Int): Boolean {
            // Wall-clock cap: any single user turn that has been running longer than the
            // budget is force-ended, regardless of whether the model wants more steps.
            // This is the second line of defence after maxSteps; without it a model that
            // discovers many distinct tool calls (each within the loop guard) can still
            // run for hours.
            val elapsedMs = android.os.SystemClock.elapsedRealtime() - turnStartMs
            if (isTurnExpired(deadlineMs, android.os.SystemClock.elapsedRealtime())) {
                Log.w(TAG, "generateText: wall-clock deadline hit at step #$stepIndex " +
                    "(elapsed ${elapsedMs}ms of a ${ToolRuntimeLimits.turnBudgetMs}ms turn); force-ending turn")
                forcedStop = "turn_budget"
                return true
            }
            // The documented v2 auto-stop: a conversation at
            // or over its hard token cap force-ends the turn instead of only notifying
            // (generation used to keep burning past the user-defined cap).
            if (assistant.tokenBudgetHardCap != null) {
                val status = me.rerere.rikkahub.costguards.TokenBudgetTracker.classify(
                    totals = me.rerere.rikkahub.costguards.TokenBudgetTracker.aggregateTurn(messages, budgetBaseline, turnUsage),
                    softCap = assistant.tokenBudgetSoftCap,
                    hardCap = assistant.tokenBudgetHardCap,
                )
                if (status == me.rerere.rikkahub.costguards.TokenBudgetTracker.BudgetStatus.OVER_HARD) {
                    Log.w(TAG, "generateText: token hard cap hit at step #$stepIndex; force-ending turn")
                    forcedStop = "token_budget"
                    return true
                }
            }
            // A sub-agent child: its agent's per-run token cap, and today's sub-agent budget
            // (tokens, and money on a model paid per token) counted live, force-stop it like the
            // hard cap (null for every other chat).
            val childCapStop = conversationId?.let { id ->
                me.rerere.rikkahub.subagent.SubAgentChildren.stepStop(
                    id,
                    tokensSoFar = {
                        me.rerere.rikkahub.costguards.TokenBudgetTracker.aggregateTurn(messages, budgetBaseline, turnUsage).totalTokens
                    },
                    usdSoFar = { me.rerere.rikkahub.subagent.SubAgentBudget.paidUsdSoFar(messages, turnUsage, settings) },
                )
            }
            if (childCapStop != null) {
                Log.w(TAG, "generateText: sub-agent $childCapStop at step #$stepIndex; force-ending turn")
                forcedStop = "token_budget"
                return true
            }
            // Repeated loop-guard trips mean the model is flailing: it bumps into the
            // guard, picks a different tool, that one also gets guarded, and so on. After
            // N trips we just stop — the model is not going to recover, and every extra
            // step is paid for in tokens.
            if (loopGuardTripCount >= MAX_LOOP_GUARD_TRIPS_PER_TURN) {
                Log.w(TAG, "generateText: loop-guard tripped $loopGuardTripCount times this turn; force-ending")
                forcedStop = "loop_guard"
                return true
            }
            return false
        }

        /** This step's tools: the whole scoped list, and what the request shows of it (tool search). */
        private suspend fun buildStepTools(): StepTools {
            val toolsFull = buildList {
                // The Assistant interpolation was built eagerly on every
                // step; this line is debug material.
                if (me.rerere.common.android.Logging.isDebugLoggingEnabled()) {
                    Log.i(TAG, "generateInternal: build tools($assistant)")
                }
                if (memoryToolsAllowed(assistant.enableMemory, ephemeral)) {
                    // The tool callbacks and the entity
                    // extractor live behind AgentMemory; the loop only receives the tools.
                    addAll(
                        agentMemory.buildTools(
                            json = json,
                            assistantId = assistant.id,
                            useGlobalMemory = assistant.useGlobalMemory,
                            conversationId = conversationId?.toString(),
                        ),
                    )
                }
                addAll(tools)
                // The model's task list: offered whenever the turn has tools to work with (a room
                // member's way to stay quiet alone is not work to plan).
                if (tools.any { it.name != me.rerere.rikkahub.room.ROOM_PASS_TOOL } &&
                    tools.none { it.name == me.rerere.rikkahub.data.ai.tools.UPDATE_PLAN_TOOL_NAME }
                ) {
                    add(me.rerere.rikkahub.data.ai.tools.updatePlanTool())
                }
            }.let { full ->
                // The sub-agent `tools` allow-list is enforced on the list
                // ChatService built; the memory tools appended above bypassed it. Re-filter
                // the full list so a scoped child cannot reach tools beyond its declared
                // surface (a no-op for unscoped conversations).
                conversationId?.let { id ->
                    me.rerere.rikkahub.subagent.SubAgentToolScopes.filter(id, full)
                } ?: full
            }.let { scoped ->
                // Someone other than the owner: his safe list, the memory tools added above included.
                if (othersTurn) me.rerere.rikkahub.data.ai.tools.othersSafeTools(scoped) else scoped
            }.let { scoped -> scoped.withApprovalPolicy() }

            // A model on the phone shows one tool set per chat, ranked once and then kept, and has no
            // tool search: any change to the tool list makes its engine read the whole prompt again.
            // The set is ranked again only when the tools the chat can use change, and the chat's
            // block is built again (the prompt is read from the start anyway) only when that changes
            // the list. The tools always kept come first; the rest get what the cold prefix leaves
            // after the system text and them.
            local?.let { turn ->
                val available = toolsFull.mapTo(HashSet()) { it.name }
                if (turn.needsRanking(available)) {
                    val reserved = me.rerere.rikkahub.data.ai.local.LOCAL_TOOL_FLOOR +
                        (if (memoryToolsAllowed(assistant.enableMemory, ephemeral)) me.rerere.rikkahub.data.ai.local.LOCAL_MEMORY_TOOLS else emptySet()) +
                        (if (room != null) me.rerere.rikkahub.room.ROOM_TOOL_NAMES else emptySet())
                    val kept = toolsFull.filter { it.name in reserved }
                    val keptChars = kept.sumOf { declarationChars(it) }
                    // The system text as far as it is known before the rest are picked: the prompt,
                    // the room's rules, the kept tools' own prompts and the self-model.
                    val systemChars = systemPromptBuilder.buildSections(
                        assistantPrompt = turnSystemPrompt(assistant, conversationSystemPrompt, room),
                        toolPrompts = kept.map { tool -> tool.systemPrompt(model, messages) },
                        selfModelPrompt = if (assistant.enableMemory) {
                            agentMemory.stablePrefix(assistant.id.toString(), assistant.useGlobalMemory)
                        } else {
                            ""
                        },
                        toolSearch = false,
                    ).first.length
                    val ranked = rankLocalTools(
                        full = toolsFull,
                        reserved = reserved,
                        first = messages.flatMapTo(HashSet()) { message -> message.getTools().map { it.toolName } },
                        core = me.rerere.rikkahub.data.ai.tools.CORE_TOOL_NAMES + me.rerere.rikkahub.subagent.SubAgentRoster.coreFor(assistant),
                        budgetChars = keptChars + turn.budget.otherToolChars(systemChars, keptChars),
                    )
                    if (turn.keepToolNames(ranked, available)) turnContextBlock = null
                }
                val names = turn.toolNames.orEmpty()
                // A tool the model already called stays: approval and resume run it from this list.
                val calledNames = messages.lastOrNull()?.getTools()?.filter { !it.isExecuted }?.map { it.toolName }.orEmpty()
                val shown = toolsFull.filter { it.name in names || it.name in calledNames }
                // The draft plan names update_plan only when the model has it.
                plannedSteps?.takeIf { it.isNotEmpty() }?.let { steps ->
                    planBlockForRequest = draftPlanBlock(
                        steps,
                        canUpdate = shown.any { it.name == me.rerere.rikkahub.data.ai.tools.UPDATE_PLAN_TOOL_NAME },
                    )
                }
                lastStepTools = shown
                return StepTools(toolsFull, shown)
            }

            // Tool-search round - deferred exposure, ON by default: CORE_TOOL_NAMES + tools
            // activated by `tool_search` calls (this turn's and, through the history, earlier
            // ones) + any tool with an unexecuted call in the last message (approval/resume
            // safety - never hide a tool the model already called).
            val toolsInternal = if (assistant.toolSearchEnabled) {
                // This turn's calls are the newest uses: a full toolbox puts them away last
                // (the set runs least recently used first, as activationsFromHistory builds it).
                messages.lastOrNull()?.getTools()?.forEach { call ->
                    if (activatedToolNames.remove(call.toolName)) activatedToolNames.add(call.toolName)
                }
                val pendingNames = messages.lastOrNull()?.getTools()
                    ?.filter { !it.isExecuted }
                    ?.map { it.toolName }
                    ?.toSet()
                    ?: emptySet()
                exposedTools(
                    full = toolsFull,
                    // An assistant with a roster of its own can delegate without a tool_search
                    // first: the dispatch tool joins its core set (fixed per assistant).
                    core = (
                        if (room != null) {
                            me.rerere.rikkahub.data.ai.tools.CORE_TOOL_NAMES + me.rerere.rikkahub.room.ROOM_TOOL_NAMES
                        } else {
                            me.rerere.rikkahub.data.ai.tools.CORE_TOOL_NAMES
                        }
                        ) + me.rerere.rikkahub.subagent.SubAgentRoster.coreFor(assistant),
                    activated = activatedToolNames,
                    pending = pendingNames,
                ) + buildToolSearchTool(toolsFull, activatedToolNames)
            } else {
                toolsFull
            }
            lastStepTools = toolsInternal
            return StepTools(toolsFull, toolsInternal)
        }

        /**
         * One model request and the calls it proposed, each through the safety floor and the
         * approval rules. Proceed carries the calls to handle next; Stop ends the step loop (an
         * answer, a cut-off reply, a call waiting for him); Continue starts the extra look before
         * "done".
         */
        private suspend fun StepTools.runModelStep(stepIndex: Int): StepOutcome {
            try {
                // E1 - notes the owner sent while this turn ran land on the reply here, at a
                // step boundary, and this request is the first to read them.
                if (room == null && steering != null) {
                    messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.let { reply ->
                        val notes = steering.invoke()
                        if (notes.isNotEmpty()) {
                            messages = messages.dropLast(1) + reply.withSteers(notes, System.currentTimeMillis())
                        }
                    }
                }
                // Each request of the extra look starts from here: if it fails, only its own
                // half-written output goes, and what the look already did and his notes stay.
                if (verifyActive) preVerifyMessages = messages
                // The request's usage starts empty on the reply here too, as on the copy it is
                // sent from: a request that fails then leaves only its own figure on it.
                messages = messages.withStepUsageCleared(room?.replyOwner)
                stepCounted = false
                val tail = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
                // A continuation's first step writes into the existing last part, so none of
                // that part counts as "earlier" text.
                onModelStepStart(
                    StepStartMark(
                        tailId = tail?.id,
                        partCount = if (continueReply && stepIndex == 0) 0 else tail?.parts?.size ?: 0,
                    ),
                )
                onBeforeModelRequest()
                generateInternal(
                    reasoningOverride = stepReasoningLevel(
                        base = assistant.reasoningLevel,
                        stepIndex = stepIndex,
                        enabled = settings.stepEffortRouting,
                        perRequestEffort = provider is ProviderSetting.OpenAI && stepEffortHostAllowed(provider.baseUrl),
                    ),
                    othersTurn = othersTurn,
                    assistant = assistant,
                    onMemoriesSelected = { ids -> turnUsedMemories += ids },
                    settings = settings,
                    systemAddendum = systemAddendum,
                    continuityNote = continuityNote,
                    room = room?.withNudges(),
                    planBlock = planBlockForRequest,
                    frozenVolatileBlock = turnContextBlock,
                    onVolatileBlockBuilt = { turnContextBlock = it },
                    dayNote = dayNote.also { dayNote = null },
                    local = local,
                    messages = messages,
                    onUpdateMessages = {
                        messages = it.outputTransforms()
                        emitMessages(withPlanAnnotation(messages.outputVisualTransforms(), currentPlanAnnotation()))
                    },
                    transformers = inputTransformers,
                    model = model,
                    providerImpl = providerImpl,
                    provider = provider,
                    tools = toolsInternal,
                    memories = memories,
                    stream = assistant.streamOutput,
                    processingStatus = processingStatus,
                    conversationSystemPrompt = conversationSystemPrompt,
                    conversationId = conversationId,
                    conversationModeInjectionIds = conversationModeInjectionIds,
                    conversationLorebookIds = conversationLorebookIds,
                    workspaceCwd = workspaceCwd,
                    continueReply = continueReply && stepIndex == 0,
                    tailRequest = (if (continueTask && stepIndex == 0) CONTINUE_TASK_PROMPT else null)
                        ?: VERIFY_BEFORE_DONE_PROMPT.takeIf { verifyActive },
                    turnDeadlineElapsedMs = deadlineMs,
                )
            } catch (t: Throwable) {
                // CancellationException is honoured verbatim — stopGeneration has its
                // own cancelToolByUser path that marks tools cancelled, and ChatService
                // marks the stopped reply (this flow cannot emit once cancelled). We only
                // need to handle non-cancel failures here.
                if (t !is CancellationException) {
                    // Server 5xx, JSON parse failure, OOM during chunk-merge, etc. Without
                    // this transition, any tool already at Auto/Pending in the just-built
                    // assistant message is stranded — the next user turn replays the
                    // conversation with tool parts in an in-between state and downstream
                    // filtering misbehaves. We mark them Denied with a generation_failed
                    // envelope so the shape is deterministic on replay.
                    val lastMsg = messages.lastOrNull()
                    if (lastMsg != null) {
                        val newParts = lastMsg.parts.map { part ->
                            // A tool that already RAN keeps its result: the reply message is
                            // shared by every step, so earlier steps' executed Auto tools used
                            // to be relabelled "Not run" for actions that did happen.
                            if (part is UIMessagePart.Tool && !part.isExecuted &&
                                (part.approvalState is ToolApprovalState.Auto ||
                                    part.approvalState is ToolApprovalState.Pending)) {
                                part.copy(approvalState = ToolApprovalState.Denied(
                                    "generation_failed: ${t.javaClass.simpleName}: ${t.message.orEmpty()}",
                                    source = me.rerere.ai.ui.DenialSource.GENERATION_FAILED,
                                ))
                            } else part
                        }
                        // What the failed request reported was billed too: counted with the
                        // requests that finished. A retry re-enters the reply and adds to it.
                        countStep()
                        messages = messages.dropLast(1) + lastMsg.copy(parts = newParts)
                        emitMessages(messages)
                    }
                }
                // The extra look before "done" failed: the answer, and what the look did before
                // this request, stand.
                val answered = preVerifyMessages
                if (t !is CancellationException && verifyActive && answered != null) {
                    Log.w(TAG, "generateText: the verify look failed; keeping the finished answer", t)
                    messages = answered
                    emitMessages(messages)
                    verifyActive = false
                    exitedNaturally = true
                    return StepOutcome.Stop
                }
                throw t
            }
            messages = messages.outputVisualTransforms()
            messages = messages.outputFinishTransforms()
            messages = messages.slice(0 until messages.lastIndex) + messages.last().copy(
                finishedAt = Clock.System.now()
                    .toLocalDateTime(TimeZone.currentSystemDefault())
            )
            emitMessages(messages)

            // Fold THIS step's usage into the turn total before
            // the next iteration overwrites the same assistant message's usage field.
            val stepUsage = countStep()
            val stepToolNames = lastStepTools?.map { it.name }
            val nowMs = android.os.SystemClock.elapsedRealtime()
            stepUsageOf(
                usage = stepUsage,
                toolsChanged = previousStepToolNames != null && stepToolNames != previousStepToolNames,
                compacted = compactedSinceLastStep,
                idleMs = previousStepAtMs?.let { nowMs - it },
            )?.let(stepUsages::add)
            previousStepToolNames = stepToolNames
            previousStepAtMs = nowMs
            compactedSinceLastStep = false

            val toolCalls = messages.last().getTools().filter { !it.isExecuted }
            if (toolCalls.isEmpty()) {
                // no tool calls, break - but a reply the provider ended early says so,
                // and so does one the turn's time limit cut off mid-stream.
                if (isTurnExpired(deadlineMs, android.os.SystemClock.elapsedRealtime())) forcedStop = forcedStop ?: "turn_budget"
                forcedStop = forcedStop ?: plainReplyStopReason(messages.last().finishReason)
                verifyActive = false
                // The reply ends on a screen action nobody saw land: one more look first, if
                // there is room for the look and an answer (two steps, a fifth of the time).
                val roomToLook = stepIndex < maxSteps - 2 &&
                    remainingTurnMs(deadlineMs, android.os.SystemClock.elapsedRealtime()) > (deadlineMs - turnStartMs) / 5
                if (forcedStop == null && !verifyAsked && roomToLook && needsVerification(messages)) {
                    verifyAsked = true
                    verifyActive = true
                    return StepOutcome.Continue
                }
                exitedNaturally = true
                return StepOutcome.Stop
            }
            // A turn cut off by the token limit can still carry tool
            // calls whose arguments were streamed but never completed. Executing them runs a
            // tool on half-parsed input, and the persisted message then reads as a finished
            // answer. Deny them with a deterministic envelope and end the turn as truncated.
            if (truncatedTurnBlocksTools(messages.last())) {
                Log.w(
                    TAG,
                    "truncated turn carried ${toolCalls.size} tool call(s); refusing to execute them",
                )
                forcedStop = "truncated"
                messages = messages.slice(0 until messages.lastIndex) + messages.last().copy(
                    parts = messages.last().parts.map { part ->
                        if (part is UIMessagePart.Tool && !part.isExecuted) {
                            part.copy(
                                approvalState = ToolApprovalState.Denied(
                                    "the reply was cut off by the token limit before this tool " +
                                        "call completed, so it was not executed",
                                    source = me.rerere.ai.ui.DenialSource.TRUNCATED,
                                ),
                            )
                        } else {
                            part
                        }
                    },
                )
                emitMessages(messages)
                return StepOutcome.Stop
            }

            // Imperative loop (was .map) so we can call the suspending
            // [isToolAutoApproved] FRESH per-tool, not from a frozen pre-resolved set.
            // Without this, a grant landing between the pre-resolve and the .map
            // (user taps Always-Allow on tool X mid-iteration) gets ignored — X
            // flips to Pending and a duplicate prompt is emitted even though X is
            // now persisted-approved.
            var hasPendingApproval = false
            val updatedTools = ArrayList<UIMessagePart.Tool>(toolCalls.size)
            val approvalPoints = ArrayList<Pair<String, me.rerere.rikkahub.data.ai.tools.ApprovalPoint>>()
            // Whether a press proposed in this step is judged with the wider list (OK, Confirm, ...):
            // outside text from anywhere but his own screen is in the chat and not cleared.
            val pressCautious = toolCalls.any { it.toolName in me.rerere.rikkahub.data.ai.tools.local.PROBED_TOOLS } &&
                me.rerere.rikkahub.data.ai.tools.SensitiveTargets.cautiousFor(null, messages)
            for (proposed in toolCalls) {
                val (decided, point) = decideProposedCall(proposed, pressCautious, this::dispatchable)
                if (decided.approvalState is ToolApprovalState.Pending) hasPendingApproval = true
                if (point != null) approvalPoints += decided.toolCallId to point
                updatedTools.add(decided)
            }

            approvalPoints.forEach { (id, point) -> me.rerere.rikkahub.service.ApprovalCrops.capture(context, id, point) }

            // If any tools were updated to Pending, update the message and break
            if (updatedTools != toolCalls) {
                messages = messages.withToolParts(updatedTools)
                emitMessages(messages)
            }

            // If there are pending approvals, break and wait for user
            if (hasPendingApproval) {
                Log.i(TAG, "generateText: waiting for tool approval")
                // P9b - the pill stays up, amber, instead of vanishing as if the job were done.
                AgentOverlay.needsYou(context)
                exitedNaturally = true
                return StepOutcome.Stop
            }

            return StepOutcome.Proceed(updatedTools)
        }

        /**
         * Runs this step's calls (a refused or answered call gets its envelope instead), writes the
         * results into the reply, adds the step's notes and offers a mid-turn compaction. Stop when
         * nothing ran or a room member passed.
         */
        private suspend fun StepTools.runToolBatch(
            stepIndex: Int,
            stepOutputBudget: ToolOutputBudget,
            toolsToProcess: List<UIMessagePart.Tool>,
        ): StepOutcome {
            // Handle tools (execute approved tools, handle denied tools)
            val executedTools = arrayListOf<UIMessagePart.Tool>()
            // Wire-up round - results keyed by toolCallId so a parallel batch may finish
            // out of order while executedTools keeps toolsToProcess order.
            val executedById = HashMap<String, UIMessagePart.Tool>()
            val readyExecutions = ArrayList<ReadyExecution>()
            // Per-step accepted-call counts: feeds sameStepCount so identical
            // calls proposed in ONE step cannot all slip past the loop guard.
            val acceptedInStep = HashMap<String, Int>()
            toolsToProcess.forEach { tool ->
                when (tool.approvalState) {
                    is ToolApprovalState.Denied -> {
                        // Not run: the envelope says why (the owner, the safety floor, a cut-off
                        // reply…), so the model reacts to the real cause.
                        executedById[tool.toolCallId] = tool.copy(
                            output = listOf(
                                UIMessagePart.Text(deniedToolEnvelope(tool.approvalState as ToolApprovalState.Denied))
                            )
                        )
                    }

                    is ToolApprovalState.Answered -> {
                        // Tool was answered by user (e.g., ask_user tool)
                        val answer = (tool.approvalState as ToolApprovalState.Answered).answer
                        executedById[tool.toolCallId] = tool.copy(
                            output = listOf(
                                UIMessagePart.Text(answer)
                            )
                        )
                    }

                    is ToolApprovalState.Pending -> {
                        // Should not reach here, but just in case
                    }

                    else -> {
                        // Auto or Approved - execute the tool, unless a check made again right
                        // before it runs refuses it (refusalBeforeRun says which and why).
                        refusalBeforeRun(tool)?.let { refused ->
                            executedById[tool.toolCallId] = refused
                            return@forEach
                        }

                        // Loop-guard: check whether the model has already called this exact
                        // tool with the same args multiple times in this turn. Refuse a
                        // repeat run and inject a "loop_detected" envelope so the model has
                        // to pivot to a different approach. Cost safety net.
                        val signature = canonicalToolSignature(tool.toolName, tool.input)
                        // "This turn" = since the most recent user message. Earlier
                        // identical calls in PREVIOUS turns aren't the model flailing
                        // now — they're history, and counting them produces a confusing
                        // "you already called this 3 times in this turn" envelope after
                        // a single fresh call.
                        val turnStartIndex = messages.indexOfLast { it.role == MessageRole.USER }
                        val turnSlice = messages.subList(
                            (turnStartIndex + 1).coerceAtLeast(0),
                            messages.size
                        )
                        // Flatten this turn's executed tool calls in chronological order. The
                        // epoch ms (for the freshness-TTL bypass) comes from the parent
                        // message's finish/create time, matching the prior inline behaviour.
                        // Rooms: only this member's calls; a peer running the same search
                        // is not this member looping.
                        val priorCalls = turnSlice.filter { room?.replyOwner.authored(it) }.flatMap { msg ->
                            val epochMs = (msg.finishedAt ?: msg.createdAt)
                                .toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()
                            msg.parts.filterIsInstance<UIMessagePart.Tool>()
                                .filter {
                                    it.isExecuted && it.toolName != me.rerere.rikkahub.data.ai.tools.UPDATE_PLAN_TOOL_NAME &&
                                        it.toolCallId !in loopGuardPriorRoundIds
                                }
                                // The tool's own start time: the reply's finishedAt is re-stamped
                                // every step, which made every earlier call look brand new and
                                // the freshness bypass never applied within a turn.
                                .map {
                                    PriorToolCall(
                                        it.toolName,
                                        canonicalToolSignature(it.toolName, it.input),
                                        it.executionStartedAt ?: epochMs,
                                        changedState = loopGuardChangesState(it.toolName) &&
                                            it.approvalState !is ToolApprovalState.Denied &&
                                            !toolOutputIsError(it.output),
                                    )
                                }
                        }
                        val loopDecision = LoopGuard.evaluate(
                            priorCalls = priorCalls,
                            toolName = tool.toolName,
                            signature = signature,
                            nowMs = System.currentTimeMillis(),
                            sameStepCount = acceptedInStep[signature] ?: 0,
                        )
                        val priorOccurrences = loopDecision.priorOccurrences
                        // Re-sending an unchanged plan is not the model flailing.
                        if (loopDecision.block && tool.toolName != me.rerere.rikkahub.data.ai.tools.UPDATE_PLAN_TOOL_NAME) {
                            loopGuardTripCount++
                            Log.w(TAG, "generateText: loop-guard tripped on $signature (${priorOccurrences + 1} repeat, trip #$loopGuardTripCount this turn); injecting bail-out envelope")
                            executedById[tool.toolCallId] = tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(
                                            buildJsonObject {
                                                put("error", JsonPrimitive("loop_detected"))
                                                put("recovery", JsonPrimitive(loopGuardRecovery(tool.toolName, priorOccurrences)))
                                            }
                                        )
                                    )
                                )
                            )
                            // Skip the actual execution. The next generation step will see
                            // this envelope and (if the model is well-prompted by the skill
                            // docs) will pivot to a different approach.
                            return@forEach
                        }
                        // Pre-parse args BEFORE the runCatching block so we can surface a
                        // clean structured envelope when the LLM provider truncates the
                        // streaming response mid-string (max_tokens hit, network drop, etc.).
                        // Without this, kotlinx.serialization's raw exception message —
                        // which includes the entire failed input — lands in the LLM-facing
                        // `detail` field, can be thousands of tokens, and the model often
                        // retries the same too-big call.
                        // Repairable almost-JSON was already fixed when the call was proposed
                        // (withRepairedInput), so every check saw the text that runs here.
                        val parsedArgs = runCatching {
                            json.parseToJsonElement(tool.input.ifBlank { "{}" })
                        }
                        if (parsedArgs.isFailure) {
                            val cause = parsedArgs.exceptionOrNull()
                            Log.w(TAG, "tool ${tool.toolName} args failed to parse (likely truncated stream)", cause)
                            executedById[tool.toolCallId] = tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(buildJsonObject {
                                            put("error", JsonPrimitive("invalid_tool_args"))
                                            put(
                                                "detail",
                                                JsonPrimitive(
                                                    (cause?.message ?: cause?.javaClass?.simpleName ?: "json_parse_failed")
                                                        .take(200)
                                                ),
                                            )
                                            put(
                                                "recovery",
                                                JsonPrimitive(invalidToolArgsRecovery(tool.input)),
                                            )
                                            put(
                                                "exception",
                                                JsonPrimitive(cause?.javaClass?.simpleName ?: "JsonParseException"),
                                            )
                                        })
                                    )
                                )
                            )
                            return@forEach
                        }
                        // Resolve the tool def BEFORE the runCatching block, same reason as
                        // parsedArgs above: this is not a random tool-body throw, so it gets
                        // its own structured envelope naming exactly what was called and what
                        // was actually available — rather than the generic 500-char-capped
                        // exception message the runCatching/.onFailure below produces (#88:
                        // this is the self-diagnosing surface for a server that connects and
                        // lists tools but contributes zero entries to the dispatch list, e.g.
                        // a newly mcp_add-ed server never enabled for this assistant).
                        val toolDef = dispatchable(tool.toolName)
                        if (toolDef == null) {
                            Log.w(TAG, "tool ${tool.toolName} not found among ${toolsInternal.size} tools available this turn")
                            executedById[tool.toolCallId] = tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(buildJsonObject {
                                            put("error", JsonPrimitive("tool_not_found"))
                                            put(
                                                "detail",
                                                JsonPrimitive("Tool '${tool.toolName}' was called but is not among the tools available this turn."),
                                            )
                                            put(
                                                "tools_available_this_turn",
                                                JsonPrimitive(toolsInternal.joinToString(", ") { it.name }.take(1500)),
                                            )
                                        })
                                    )
                                )
                            )
                            return@forEach
                        }
                        // Wire-up round - all pre-checks passed: freeze the execution inputs;
                        // the actual execution runs after the loop so parallel-safe batches can
                        // share one window. The start time is stamped when the tool really starts
                        // (below): stamped here, a Stop during tool 1 of a sequential batch left
                        // tools 2-3 marked as started, and the repair reported calls that never
                        // ran as "interrupted mid-execution".
                        val markedTool = tool
                        acceptedInStep[signature] = (acceptedInStep[signature] ?: 0) + 1
                        readyExecutions += ReadyExecution(
                            tool = tool,
                            toolDef = toolDef,
                            args = parsedArgs.getOrThrow(),
                            markedTool = markedTool,
                        )
                    }
                }
            }

            // The control strip says what this step does: the plan step in progress, else the tool.
            if (readyExecutions.isNotEmpty()) {
                val plan = currentPlanAnnotation()
                val planStep = plan?.let { it.steps.getOrNull(it.statuses.indexOf(PlanStatus.RUNNING)) }
                AgentOverlay.update(agentOverlayStatus(planStep, readyExecutions.first().toolDef.name, stepIndex, maxSteps))
            }
            val hasShellAccessForTruncation = toolsFull.any { it.name == "workspace_shell" }
            val startedAt = HashMap<String, Long>()
            // A screen call in this step failed: the later ones were planned for a screen that is not there.
            var screenStepFailed = false
            // Mixed batches: each CONSECUTIVE run of parallelSafe tools runs
            // concurrently; every non-safe tool serializes in place (order preserved).
            // All-safe and all-sequential batches behave exactly as before.
            // The definition's `parallelSafe` flag is only a hint:
            // the policy metadata must also classify the tool as a pure read, otherwise a
            // side-effecting tool that declares true (telegram sends, cron edits, ...) could
            // overlap another mutation.
            for ((concurrent, run) in partitionParallelRuns(readyExecutions) { exec ->
                exec.toolDef.parallelSafe &&
                    me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
                        .isParallelSafeByPolicy(exec.toolDef.name)
            }) {
            if (concurrent && run.size > 1) {
                val batchStart = System.currentTimeMillis()
                run.forEach { startedAt[it.tool.toolCallId] = batchStart }
                messages.lastOrNull()?.let { lastMsg ->
                    messages = messages.dropLast(1) + lastMsg.copy(parts = lastMsg.parts.map { p -> withStartStamp(p, startedAt) })
                    emitMessages(messages)
                }
                // Incremental emission: bodies run concurrently, but each
                // completed tool is applied + emitted as its slot arrives (order-preserving
                // await). A mid-batch cancel keeps the finished reads visible.
                val batchScope = kotlinx.coroutines.CoroutineScope(kotlin.coroutines.coroutineContext)
                val outputs = batchScope.launchToolBatch(
                    run.map { exec ->
                        {
                            // Computed at execution time, not when the call was queued: the
                            // pre-checks already used part of the turn; the sequential path
                            // computes it per tool for the same reason.
                            val remainingMs = remainingTurnMs(deadlineMs, android.os.SystemClock.elapsedRealtime())
                            executeReadyTool(
                                toolDef = exec.toolDef,
                                args = exec.args,
                                remainingMs = remainingMs,
                                hasShellAccess = hasShellAccessForTruncation,
                                toolCallId = exec.tool.toolCallId,
                                outputBudget = stepOutputBudget,
                                conversationId = conversationId,
                                step = stepIndex,
                                batchMode = "parallel",
                                phoneHolder = phoneHolderFor(conversationId, room, assistant),
                                hostGrant = hostGrantOf(exec.tool),
                            )
                        }
                    }
                )
                outputs.forEachIndexed { index, deferred ->
                    val exec = run[index]
                    val output = deferred.await().getOrElse { failure ->
                        Log.w(TAG, "tool ${exec.tool.toolName} threw", failure)
                        listOf(UIMessagePart.Text(toolFailureEnvelope(failure)))
                    }
                    executedById[exec.tool.toolCallId] = exec.markedTool.copy(
                        output = output,
                        executionStartedAt = startedAt[exec.tool.toolCallId],
                    )
                    // update_plan is bookkeeping, not work: it never counts toward the
                    // no-progress or tool-error stops.
                    if (exec.tool.toolName != me.rerere.rikkahub.data.ai.tools.UPDATE_PLAN_TOOL_NAME) {
                        toolCallsThisTurn++
                        if (toolOutputIsError(output)) toolErrorsThisTurn++
                    }
                    // Apply + emit this completion immediately (same order-stable update the
                    // final batch pass performs; the end-of-step pass stays as the safety net).
                    messages = messages.withToolParts(listOfNotNull(executedById[exec.tool.toolCallId]))
                    messages = withPlanAnnotation(messages, currentPlanAnnotation())
                    emitMessages(messages.outputTransforms())
                }
            } else {
                run.forEach { exec ->
                    if (screenStepFailed && exec.tool.toolName in me.rerere.rikkahub.data.ai.tools.DeviceLock.SCREEN_TOOLS) {
                        executedById[exec.tool.toolCallId] = exec.markedTool.copy(output = listOf(UIMessagePart.Text(SCREEN_STEP_SKIPPED)))
                        return@forEach
                    }
                    // F8 - what this call presses is read again right before it runs: an earlier call
                    // in this step (typing, a tap, a page read) may have turned the spot into Send, or
                    // made the chat cautious. The screen tool checks once more inside its own action
                    // (ToolCallScope carries the approved target and this flag there).
                    val approvedTarget = me.rerere.rikkahub.data.ai.tools.SensitiveTargets.of(exec.tool)
                    val probed = approvedTarget != null || exec.tool.toolName in me.rerere.rikkahub.data.ai.tools.local.PROBED_TOOLS
                    val pressCautious = probed && me.rerere.rikkahub.data.ai.tools.SensitiveTargets.cautiousFor(approvedTarget, messages)
                    if (probed) {
                        val targetNow = probeTarget(exec.tool.toolName, exec.args, pressCautious)
                        val refusal = sensitiveRecheckRefusal(approvedTarget, targetNow)
                        if (refusal != null) {
                            Log.w(TAG, "generateText: ${exec.tool.toolName} target changed before it ran")
                            executedById[exec.tool.toolCallId] = exec.markedTool.copy(output = listOf(UIMessagePart.Text(refusal.toString())))
                            if (exec.tool.toolName in me.rerere.rikkahub.data.ai.tools.DeviceLock.SCREEN_TOOLS) screenStepFailed = true
                            return@forEach
                        }
                    }
                    startedAt[exec.tool.toolCallId] = System.currentTimeMillis()
                    messages.lastOrNull()?.let { lastMsg ->
                        messages = messages.dropLast(1) + lastMsg.copy(parts = lastMsg.parts.map { p -> withStartStamp(p, startedAt) })
                        emitMessages(messages)
                    }
                    // A call with side effects runs only once its "started" mark is saved: killed
                    // mid-call, the replay then reads "may have happened", not "never ran" (and
                    // the emit above only hands the mark to a buffer). Reads skip the wait.
                    if (!me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.isParallelSafeByPolicy(exec.tool.toolName)) {
                        awaitToolStartSaved(exec.tool.toolCallId, startedAt.getValue(exec.tool.toolCallId))
                    }
                    // Computed per tool: the earlier tools in this sequential batch used up part
                    // of the turn budget.
                    val remainingMs = remainingTurnMs(deadlineMs, android.os.SystemClock.elapsedRealtime())
                    val toolStartedElapsedMs = android.os.SystemClock.elapsedRealtime()
                    val output = runCatching {
                        executeReadyTool(
                            toolDef = exec.toolDef,
                            args = exec.args,
                            remainingMs = remainingMs,
                            hasShellAccess = hasShellAccessForTruncation,
                            toolCallId = exec.tool.toolCallId,
                                outputBudget = stepOutputBudget,
                            conversationId = conversationId,
                            step = stepIndex,
                            batchMode = "sequential",
                            phoneHolder = phoneHolderFor(conversationId, room, assistant),
                            hostGrant = hostGrantOf(exec.tool),
                            approvedTarget = approvedTarget,
                            pressCautious = pressCautious,
                        )
                    }.onFailure { failure ->
                        if (failure is CancellationException) throw failure
                        Log.w(TAG, "tool ${exec.tool.toolName} threw", failure)
                    }.getOrElse { failure ->
                        listOf(UIMessagePart.Text(toolFailureEnvelope(failure)))
                    }
                    val movedDeadlineMs = deadlineAfterTool(
                        deadlineMs, exec.tool.toolName, android.os.SystemClock.elapsedRealtime() - toolStartedElapsedMs,
                        recordingGivenBackMs,
                    )
                    recordingGivenBackMs += movedDeadlineMs - deadlineMs
                    deadlineMs = movedDeadlineMs
                    turnClock?.let { clock ->
                        clock.deadlineMs = deadlineMs
                        clock.givenBackMs = recordingGivenBackMs
                    }
                    executedById[exec.tool.toolCallId] = exec.markedTool.copy(
                        output = output,
                        executionStartedAt = startedAt[exec.tool.toolCallId],
                    )
                    if (screenActionFailed(exec.tool.toolName, output)) screenStepFailed = true
                    if (exec.tool.toolName != me.rerere.rikkahub.data.ai.tools.UPDATE_PLAN_TOOL_NAME) {
                        toolCallsThisTurn++
                        if (toolOutputIsError(output)) toolErrorsThisTurn++
                    }
                    // Apply + emit each result as it lands, as the parallel path does. Applying
                    // only after the whole batch lost the finished tools' real outputs on Stop:
                    // the repair then labelled a send that DID happen "ended before this tool
                    // completed", and the model could do it again.
                    messages = messages.withToolParts(listOfNotNull(executedById[exec.tool.toolCallId]))
                    emitMessages(messages.outputTransforms())
                }
            }
            }

            // Wire-up round - restore toolsToProcess order (the maps above may be unordered).
            executedTools += toolsToProcess.mapNotNull { part -> executedById[part.toolCallId] }

            if (executedTools.isEmpty()) {
                // No results to add (all tools were pending)
                exitedNaturally = true
                return StepOutcome.Stop
            }

            // Update last message with executed tools (NOT create TOOL message)
            messages = messages.withToolParts(executedTools)
            // The plan rides the reply itself from here on, so every later emit carries it.
            messages = withPlanAnnotation(messages, currentPlanAnnotation())
            // Screen actions that keep changing nothing: say so inside the newest result.
            val streak = screenActionStreak(executedTools)
            noChangeStreak = if (streak.changed) streak.trailingUnchanged else noChangeStreak + streak.trailingUnchanged
            if (noChangeStreak >= NO_CHANGE_ACTIONS_LIMIT) {
                messages = withBudgetNote(messages, NO_CHANGE_NOTE)
                noChangeStreak = 0
            }
            // Nearly out of steps or time: say so once, inside this step's newest tool result
            // (new text after the cached history, so nothing before it changes).
            if (!budgetNoteSent) {
                val now = android.os.SystemClock.elapsedRealtime()
                turnBudgetNote(
                    stepsLeft = maxSteps - stepIndex - 1,
                    maxSteps = maxSteps,
                    msLeft = remainingTurnMs(deadlineMs, now),
                    budgetMs = deadlineMs - turnStartMs,
                )?.let { note ->
                    messages = withBudgetNote(messages, note)
                    budgetNoteSent = true
                }
            }
            emitMessages(messages.outputTransforms())

            // A room member that called room_pass has said all it will this turn: it ends here,
            // with no further request (the room reads the call itself, RoomPass.call).
            if (executedTools.any { it.toolName == me.rerere.rikkahub.room.ROOM_PASS_TOOL }) {
                Log.i(TAG, "generateText: room_pass called; the member's turn ends quietly")
                exitedNaturally = true
                return StepOutcome.Stop
            }

            // A failed summary (summarizer outage, timeout, no compress model) must not end a turn
            // whose tools already ran: the main model can carry on with the full history.
            val compacted = try {
                onAfterToolExecution(messages)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "generateText: mid-turn compaction failed; continuing without it", e)
                null
            }
            compacted?.let { compactedMessages ->
                Log.i(TAG, "generateText: replacing request history after tool execution")
                val before = me.rerere.rikkahub.costguards.TokenBudgetTracker.aggregate(messages).totalTokens
                val after = me.rerere.rikkahub.costguards.TokenBudgetTracker.aggregate(compactedMessages).totalTokens
                budgetBaseline += (before - after).coerceAtLeast(0L)
                messages = compactedMessages
                compactedSinceLastStep = true
            }
            return StepOutcome.Continue
        }

        /** The turn's end: the memory stamp, the stop reason, a wrap-up reply, the trace row and the reply's last stamp. */
        private suspend fun finishTurn() {
            // Flush the turn's collected memory usage once: the old per-step
            // stamp bumped used_count once per model step (N+1 per tool-heavy turn), inflating
            // the usage surface and the ranking modifier.
            // An incognito turn leaves no trace on the memories it was shown.
            if (turnUsedMemories.isNotEmpty() && !ephemeral) {
                val stampKey = conversationId?.toString()
                    ?: me.rerere.rikkahub.data.ai.memory.RecallSignalCache.DEFAULT_KEY
                val stamp = me.rerere.rikkahub.data.ai.memory.memoryIdsToStamp(turnUsedMemories) { id ->
                    me.rerere.rikkahub.data.ai.memory.RecallSignalCache.shared.signalFor(stampKey, id)
                }
                if (stamp.isNotEmpty()) {
                    runCatching { agentMemory.markUsed(stamp) }
                        .onFailure { Log.w(TAG, "memory usage stamp failed", it) }
                }
            }

            // Full-protocol follow-up (L2-F3): stamp the loop's stop reason on the final
            // assistant message. Without it a force-ended turn (budget / guard / max steps)
            // completed as plain success - only a Log.w said why - and run consumers could
            // not tell truncation from a natural end.
            // No-progress classifier: a tool-using turn whose EVERY executed call
            // returned an error envelope is not a clean success; mark it so reflection and the
            // UI chip engage (previously indistinguishable from a natural end).
            // Only when the turn carries NO final answer: a recovered turn is a
            // finished turn, and classifying it re-ran the whole turn via reflection with the
            // second output merged into the same bubble.
            if (forcedStop == null) {
                forcedStop = toolErrorsStopReason(
                    exitedNaturally = exitedNaturally,
                    toolCalls = toolCallsThisTurn,
                    toolErrors = toolErrorsThisTurn,
                    finalAssistantText = messages.lastOrNull()
                        ?.takeIf { it.role == MessageRole.ASSISTANT }
                        ?.toText(),
                )
            }
            if (verifyAsked && forcedStop == null && !exitedNaturally) exitedNaturally = true
            val stopReason = resolveStopReason(forcedStop, exitedNaturally)
            // A turn the app ended mid-task gets one last reply that sums up where things stand,
            // with the same tools on the request (so the cached prefix holds) but none run.
            val wrapUpTools = lastStepTools
            // Headless runs are waited on for exactly the turn budget; a wrap-up past it is cut.
            val headlessTurn = conversationId == null || HeadlessConversations.isHeadless(conversationId)
            val wrapUpDecision = if (
                stopReason != null && wrapUpTools != null && stopReason !in wrapUpStopReasons &&
                stopReason in WRAP_UP_STOP_REASONS && needsWrapUp(stopReason, messages)
            ) {
                decideWrapUp?.invoke(stopReason, messages)
            } else {
                null
            }
            // The reply after the wrap-up (its calls dropped) is emitted below even when nothing
            // else changed: the last emission was the wrap-up's own, with those calls still in it.
            var wrapUpRan = false
            if (stopReason != null && wrapUpTools != null && wrapUpWanted(stopReason, wrapUpStopReasons, wrapUpDecision) &&
                !(headlessTurn && stopReason == "turn_budget") && needsWrapUp(stopReason, messages)
            ) {
                wrapUpRan = true
                // The stop mark and the turn's usage go on the reply first, so a Stop during the
                // wrap-up still leaves an honestly marked turn.
                messages = stampTurnEnd(messages, stopReason)
                emitMessages(messages)
                val partsBeforeWrapUp = messages.last().parts.size
                // From here the reply's own figure is the wrap-up request's, as in a step.
                messages = messages.withStepUsageCleared(room?.replyOwner)
                stepCounted = false
                try {
                    onBeforeModelRequest()
                    generateInternal(
                        othersTurn = othersTurn,
                        assistant = assistant,
                        settings = settings,
                        systemAddendum = systemAddendum,
                        continuityNote = continuityNote,
                        room = room?.withNudges(),
                        planBlock = planBlockForRequest,
                        frozenVolatileBlock = turnContextBlock,
                        local = local,
                        messages = messages,
                        onUpdateMessages = {
                            messages = it.outputTransforms()
                            emitMessages(withPlanAnnotation(messages, currentPlanAnnotation()))
                        },
                        transformers = inputTransformers,
                        model = model,
                        providerImpl = providerImpl,
                        provider = provider,
                        tools = wrapUpTools,
                        memories = memories,
                        stream = assistant.streamOutput,
                        processingStatus = processingStatus,
                        conversationSystemPrompt = conversationSystemPrompt,
                        conversationId = conversationId,
                        conversationModeInjectionIds = conversationModeInjectionIds,
                        conversationLorebookIds = conversationLorebookIds,
                        workspaceCwd = workspaceCwd,
                        tailRequest = wrapUpPrompt(stopReason),
                        turnDeadlineElapsedMs = android.os.SystemClock.elapsedRealtime() + WRAP_UP_BUDGET_MS,
                    )
                } catch (t: Throwable) {
                    // Stopped mid wrap-up: ChatService saves the reply as it stands (this flow cannot
                    // emit once cancelled); the turn's stop mark went on it above.
                    if (t is CancellationException) throw t
                    Log.w(TAG, "generateText: wrap-up reply failed; the turn keeps its stop mark", t)
                }
                countStep()
                // Nothing the wrap-up asked for runs: the turn is over, so its calls are dropped
                // (a call left without a result would block Continue and resume).
                messages = withoutWrapUpCalls(messages, partsBeforeWrapUp)
                messages = messages.outputVisualTransforms().outputFinishTransforms()
            }
            // One per-turn trace row: stop reason + guard trips + call/error counts.
            toolTrace?.let { trace ->
                runCatching {
                    trace.recordTurn(
                        me.rerere.ai.agent.ports.TurnTraceEntry(
                            atMs = System.currentTimeMillis(),
                            conversationId = conversationId?.toString(),
                            stopReason = stopReason,
                            loopGuardTrips = loopGuardTripCount,
                            toolCalls = toolCallsThisTurn,
                            toolErrors = toolErrorsThisTurn,
                        ),
                    )
                }.onFailure { Log.w(TAG, "turn trace record failed", it) }
            }
            // The turn's plan rides the final assistant message as a Plan annotation (persisted,
            // no schema change), combined with the stop-reason stamp so one emit carries both.
            // Statuses are left as the model last reported them.
            val planAnnotation = currentPlanAnnotation()
            if (stopReason != null || planAnnotation != null || turnUsage != null) {
                val last = messages.lastOrNull()
                if (last != null && last.role == MessageRole.ASSISTANT) {
                    var updated: UIMessage = last
                    // L01-4 - report the TURN's spend, not the final step's. The summed total
                    // still carries the final request's own prompt (lastRequestPromptTokens, see
                    // TokenUsage.plus), which is what the context meter reads.
                    turnUsage?.let { total -> if (updated.usage != total) updated = updated.copy(usage = total) }
                    if (stepUsages.isNotEmpty()) updated = updated.copy(stepUsages = stepUsages.toList())
                    if (stopReason != null && updated.stopReason == null) {
                        updated = updated.copy(stopReason = stopReason)
                    }
                    if (planAnnotation != null) {
                        updated = updated.copy(
                            annotations = updated.annotations.filterNot { it is UIMessageAnnotation.Plan } + planAnnotation,
                        )
                    }
                    if (updated !== last || wrapUpRan) {
                        messages = messages.dropLast(1) + updated
                        emitMessages(messages.outputTransforms())
                    }
                } else if (needsSyntheticStopTail(stopReason, messages)) {
                    // A guard can force-end BEFORE any assistant
                    // message exists (hard caps are evaluated at the top of step 0). Without a
                    // synthetic tail the stop was invisible: no assistant message, no marker,
                    // ChatService took the success path and every later send silently repeated
                    // the no-op. The empty assistant message carries the stop reason, so the
                    // localized "Stopped early - ..." chip renders and the stall/continue
                    // affordance engages.
                    messages = messages + UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = emptyList(),
                        stopReason = stopReason,
                    )
                    emitMessages(messages.outputTransforms())
                }
            }
        }
    }

    /** One step's tools: [toolsFull] is the whole scoped list, [toolsInternal] what the request shows. */
    private class StepTools(val toolsFull: List<Tool>, val toolsInternal: List<Tool>) {
        // A deferred tool the model calls by name still resolves - with its own approval
        // rules - instead of failing as "not found": deferral only keeps its schema out of
        // the prompt. toolsFull is already scoped (sub-agent, unattended) and policy-wrapped.
        fun dispatchable(name: String): Tool? =
            toolsInternal.find { it.name == name } ?: toolsFull.find { it.name == name }
    }

    /** Where the step loop goes after part of a step. */
    private sealed interface StepOutcome {
        /** The step goes on and handles these calls. */
        class Proceed(val toolsToProcess: List<UIMessagePart.Tool>) : StepOutcome

        /** On to the next step. */
        data object Continue : StepOutcome

        /** The step loop ends here; the turn's end follows. */
        data object Stop : StepOutcome
    }

    /**
     * If the agent navigated away from RikkaHub during this turn (launch_app / open_url) and
     * the user is still on that destination, bring RikkaHub back to the foreground so the
     * user is not stranded inside Chrome / Termux / etc. If the user manually switched apps
     * mid-turn, we skip the auto-return and surface a Toast explaining the safety behavior.
     *
     * Headless turns (cron / Telegram / sub-agent) must NEVER
     * startActivity the app to the front, and only this turn's own per-turn record is read.
     */
    private fun handleAutoReturnAfterTurn(conversationId: Uuid?) {
        if (conversationId == null) return
        if (me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId)) return
        if (!AgentTurnTracker.didNavigateAway(conversationId)) return
        // Only auto-return when the agent actually drove the destination app via screen
        // automation (tap, click_node, set_text, swipe, scroll, global_action). A pure
        // "open Chrome and stay there" request is just launch_app + a text reply — yanking
        // the user back to RikkaHub in that case defeats the purpose of the request.
        if (!AgentTurnTracker.didAutomate(conversationId)) return
        val destination = AgentTurnTracker.lastDestination(conversationId)
        val currentForeground = RikkaAccessibilityService.instance
            ?.rootInActiveWindow?.packageName?.toString()

        val userSwitchedAway = destination != null
            && currentForeground != null
            && currentForeground != destination
            && currentForeground != context.packageName

        if (userSwitchedAway) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(
                    context.applicationContext,
                    "Axon Agent: skipped auto-return because you switched apps. (Safety feature)",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }

        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            // startActivity throws ActivityNotFoundException / SecurityException —
            // both Exception. Catching Throwable here would also swallow JVM errors
            // (OOM, StackOverflowError); let those propagate.
            Log.w(TAG, "auto-return launch failed", e)
        }
    }

    private suspend fun generateInternal(
        assistant: Assistant,
        /** Someone other than the owner started the turn: their words are not his style. */
        othersTurn: Boolean = false,
        /** Receives the exact rows the prompt carried, per step; the caller
         *  stamps them once per turn. */
        onMemoriesSelected: (List<Int>) -> Unit = {},
        settings: Settings,
        systemAddendum: String? = null,
        continuityNote: String? = null,
        planBlock: String? = null,
        // audit/rooms P3 - forwarded from generateText; see [RoomPromptContext].
        room: RoomPromptContext? = null,
        // The context block this turn's first step built; later steps re-send it unchanged
        // (see generateText's turnContextBlock).
        frozenVolatileBlock: String? = null,
        onVolatileBlockBuilt: (String) -> Unit = {},
        // A model on the phone (see LocalTurn): the context goes in two parts, the chat's block
        // in the system message and the newest message's own context on it.
        local: LocalTurn? = null,
        messages: List<UIMessage>,
        onUpdateMessages: suspend (List<UIMessage>) -> Unit,
        transformers: List<MessageTransformer>,
        model: Model,
        providerImpl: Provider<ProviderSetting>,
        provider: ProviderSetting,
        tools: List<Tool>,
        memories: List<MemorySnapshot>,
        stream: Boolean,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        conversationSystemPrompt: String? = null,
        conversationId: Uuid? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        workspaceCwd: String? = null,
        continueReply: Boolean = false,
        // A request only the wire sees, appended after the history (Continue a task, wrap-up).
        tailRequest: String? = null,
        turnDeadlineElapsedMs: Long? = null,
        /** This step's thinking level when it differs from the assistant's (see [stepReasoningLevel]). */
        reasoningOverride: me.rerere.ai.core.ReasoningLevel? = null,
        /** Today's date for a re-entry whose kept block names an earlier day (see [staleDayLine]). */
        dayNote: String? = null,
    ) {
        // The conversation's own prompt or the assistant's, and a room member's group rules.
        val promptWithRoom = turnSystemPrompt(assistant, conversationSystemPrompt, room)
        // Style mirroring samples: record the owner's own message (local heuristics only; the
        // consecutive-duplicate guard makes regenerates idempotent). Not a message the app wrote
        // (a sub-agent's brief, a job's task) and not a run nobody is typing into.
        ownerStyleSample(messages, conversationId) { id ->
            othersTurn || (HeadlessConversations.isHeadless(id) && !HeadlessConversations.isOwnerChannel(id))
        }?.let { text -> StyleTracker.shared.record(assistant.id.toString(), text) }
        // SOTA round - memory transparency: hoisted so the ids the prompt actually carries
        // can be surfaced on the turn's assistant message (attached at the end of this fn).
        // Selection, supersessions, profile and caps are
        // the app adapter's job now; the loop gets the prompt text and the post-cap ids.
        // Memory and recent chats only feed the volatile block, which later steps re-send frozen
        // from step 0: selecting them again on every step was wasted work, and the ids stamped on
        // the reply are step 0's (the ones the model actually saw).
        val volatileFrozen = frozenVolatileBlock != null
        // A 1:1 chat with a model off the phone keeps each user message's block (see SentContext):
        // the chat's base once, then on each newer message only what is new to the chat. On the
        // phone LocalTurn does that from its own store. Not in a chat someone else talks in: an
        // earlier block of his (memories, his continuity note) is his.
        val carriesSentContext = room == null && !provider.isOnDevice() && !othersTurn
        // The stored messages this request sends (from the daily brief's start, within the limit).
        val keptWindow = messages.fromLastDailyBrief().limitContextKeepingSummary(assistant.contextMessageLimit)
        // A memory an earlier block carries was deleted since (or left the prompt): every kept block
        // goes, once, so its text is not sent again, and the newest message carries a new base.
        // The same when the profile in them has lost a deleted memory since: the profile is in the
        // block's text and has no id, so the time decides.
        val resentBlocks = if (carriesSentContext && !volatileFrozen) resentContexts(keptWindow) else emptyList()
        val resentIds = if (resentBlocks.isEmpty()) emptySet() else resentMemoryIds(keptWindow)
        val profileForgotAt = if (resentBlocks.isEmpty()) null else agentMemory.profileForgotAt(assistant.id, assistant.useGlobalMemory)
        // Taken before the profile is read below: a block must not claim to be newer than its profile.
        val blockBuiltAt = contextBuiltAt(System.currentTimeMillis(), profileForgotAt)
        val dropSentContexts = resentProfileOutdated(resentBlocks, profileForgotAt) || (
            resentIds.isNotEmpty() &&
                resentMemoryGone(resentIds, agentMemory.servedStamps(assistant.id, assistant.useGlobalMemory, resentIds))
            )
        if (dropSentContexts) Log.i(TAG, "a memory or profile line the chat's context blocks carried is gone: they are sent no more")
        val requestWindow = if (dropSentContexts) keptWindow.withoutSentContexts() else keptWindow
        val sentPlan = if (carriesSentContext && !volatileFrozen) planSentContext(requestWindow) else null
        val carried = sentPlan?.carried
        // Only a base carries the full memory section; a delta carries the memories new to the chat.
        val buildsBase = carried == null || sentPlan?.rebaseId != null
        // On the phone the memories are sized by the prompt budget instead of the window (see
        // LocalTurn): the chat's block carries them, and each newest message the ones new to it.
        val memoryBlock = if (assistant.enableMemory && !volatileFrozen && local == null && buildsBase) {
            // The block is volatile and paid every turn; fit it
            // to the window of the model that will actually receive it.
            agentMemory.prompt(
                assistantId = assistant.id,
                useGlobalMemory = assistant.useGlobalMemory,
                memories = memories,
                contextTokens = model.contextLength,
            )
        } else {
            MemoryPromptBlock()
        }
        val memoryPrompt = memoryBlock.text
        // A delta's memories: recalled for this turn and not carried by the blocks the request keeps
        // (nor by the base this turn builds again).
        val deltaMemory = if (assistant.enableMemory && carried != null) {
            val shown = carried.memoryIds + memoryBlock.usedIds
            val fresh = memories.filterNot { it.id in shown }
            if (fresh.isEmpty()) {
                MemoryPromptBlock()
            } else {
                agentMemory.sizedPrompt(
                    assistantId = assistant.id,
                    useGlobalMemory = assistant.useGlobalMemory,
                    memories = fresh,
                    maxChars = CLOUD_DELTA_MEMORY_CHARS,
                    memoriesOnly = true,
                )
            }
        } else {
            MemoryPromptBlock()
        }
        // Style mirroring: locally analyzed user-habit signals become a
        // compact directive; a manual override on the assistant always wins.
        val styleDirective = styleDirectiveFor(assistant, othersTurn, inRoom = room != null)
        val stylePrompt = buildStylePrompt(styleDirective)
        val recentChatsPrompt = if (assistant.enableRecentChatsReference && !volatileFrozen) {
            conversationHistory.recentChatsPrompt(assistant.id)
        } else ""
        val toolPrompts = tools.map { tool -> tool.systemPrompt(model, messages) }
        // Memory plan 4.2 - the self-model (habits, known mistakes, weak areas) is rebuilt only at
        // night and byte-identical between turns, so it closes the cacheable stable half instead
        // of riding the volatile block. Same memory gate as the per-turn memories.
        val selfModelPrompt = if (assistant.enableMemory) {
            agentMemory.stablePrefix(assistant.id.toString(), assistant.useGlobalMemory)
        } else {
            ""
        }
        // The full block carries the continuity note; a delta compares and sends the notes without it.
        val addendumWithContinuity = listOfNotNull(systemAddendum, continuityNote).joinToString("\n\n").ifBlank { null }
        val (stableSystem, volatileSystem) = systemPromptBuilder.buildSections(
            assistantPrompt = promptWithRoom,
            // memoryPrompt already carries the user profile (AgentMemory builds both in the
            // documented profile-then-memories order).
            memoryPrompt = stylePrompt + memoryPrompt,
            recentChatsPrompt = recentChatsPrompt,
            toolPrompts = toolPrompts,
            systemAddendum = addendumWithContinuity,
            selfModelPrompt = selfModelPrompt,
            // On the phone the tool set is fixed: no tool_search to point at.
            toolSearch = local == null,
        )
        // On the phone: the chat's block (its text and the memories it carries), kept from an
        // earlier turn or step, or built now within what the system text and the tools leave of the
        // prompt budget's cold prefix.
        val localBlock = local?.let { turn ->
            frozenVolatileBlock?.let { kept -> kept to emptyList<Int>() }
                ?: turn.buildBlock(
                    memory = agentMemory,
                    assistant = assistant,
                    memories = memories,
                    stylePrompt = stylePrompt,
                    recentChatsPrompt = recentChatsPrompt,
                    maxChars = turn.budget.blockChars(stableSystem.length, tools.sumOf { declarationChars(it) }),
                )
        }
        // Phase 11.4 - cache-maximal layout. The system message carries ONLY the stable
        // prefix (assistant prompt + tool guidance); everything volatile (memory, recent
        // chats, addendum, today's date) travels as a <context> block on the LAST user
        // message. Prefix-caching providers (DeepSeek, OpenAI, Gemini, ...) match the
        // longest identical token prefix: with the old layout any volatile change sat
        // BEFORE the whole history and invalidated the cache for all of it. A cloud 1:1
        // chat also keeps each block on the message it rode (UIMessage.sentContext) and
        // sends it again there, so a new turn only appends to what was sent before. The
        // date used to live in two tool descriptions, which churned the TOOLS payload (often
        // at the head of the prompt) - centralized here.
        // Wire-up round - cache-friendly placeholders: with the display toggle on, volatile
        // placeholders (battery level, date) are not substituted where they appear; their
        // values land here and join the volatile block below, so the stable prefix never
        // churns with them (the block is assembled AFTER the transformers ran).
        val volatilePlaceholderValues = HashMap<String, String>()
        val internalMessages = buildList {
            val systemParts = buildList {
                if (stableSystem.isNotBlank()) add(UIMessagePart.Text(stableSystem))
                // (The volatile block is attached AFTER the transformers ran - see below.)
            }
            if (systemParts.isNotEmpty()) {
                add(UIMessage(role = MessageRole.SYSTEM, parts = systemParts, isSynthetic = true))
            }
            // Keeps the fork's multi-part system assembly and tool-image ageing, on top of
            // upstream's isSynthetic marker (keeps this built-up system prompt out of
            // TemplateTransformer) and its stepped truncation (which now preserves
            // prompt caching instead of trimming one message at a time).
            // The Daily brief's one shared chat: the request starts at the newest brief turn, so
            // each brief is a fresh request (wire copy only; `messages` is what gets stored).
            val history = requestWindow.ageOldToolImages()
            addAll(if (room != null) history.trimForRoomBudget(settings, model) else history)
        }.transforms(
            transformers = transformers,
            context = context,
            model = model,
            assistant = assistant,
            settings = settings,
            conversationModeInjectionIds = conversationModeInjectionIds,
            conversationLorebookIds = conversationLorebookIds,
            processingStatus = processingStatus,
            workspaceCwd = workspaceCwd,
            volatilePlaceholderValues = volatilePlaceholderValues,
        ).map { message ->
            // The typed sub-agent completion part is UI/provenance;
            // models still receive it as explicit labelled text. Converting here (the single
            // post-transformer request list) means every provider gets the content and none
            // silently drops the part.
            if (message.parts.none { it is UIMessagePart.SubAgentResult }) {
                message
            } else {
                // A team's join carries one part per member: they split one tool-output budget.
                val share = me.rerere.rikkahub.subagent.SubAgentTeam.joinPartBytes(
                    message.parts.count { it is UIMessagePart.SubAgentResult },
                )
                message.copy(
                    // Once it is text a room's view would read it as his message: the wire copy
                    // says the app wrote it (the stored one keeps no origin, so its chip shows).
                    appOrigin = message.appOrigin ?: SUBAGENT_RESULT_WIRE_ORIGIN,
                    parts = message.parts.map { raw ->
                        if (raw is UIMessagePart.SubAgentResult) {
                            val part = me.rerere.rikkahub.subagent.SubAgentTeam.withResultShare(raw, share)
                            UIMessagePart.Text(subAgentResultModelText(part))
                        } else {
                            raw
                        }
                    },
                )
            }
        }.let { request ->
            // On the phone the chat's block rides the system message, and each earlier message
            // carries the context it was sent with, so the prompt reads as the engine cached it.
            // llama.cpp's request carries the block at the head of the first user message instead,
            // after the system text and the tools every chat of the assistant shares.
            // A room member's view is rebuilt on every wake, so there only the block rides, in the
            // system text.
            if (local == null || localBlock == null) {
                request
            } else {
                local.attach(request, localBlock.first, earlierContext = room == null, leadsFirstUser = room == null)
            }
        }

        // On the phone the newest message carries its own context instead of the block below: the
        // memories new to the chat, this turn's notes, placeholder values and draft plan. It stays
        // with that message on later turns (see LocalTurn.tail).
        val localTail = local?.tail(
            memory = agentMemory,
            assistant = assistant,
            memories = memories,
            request = internalMessages,
            // A room member's earlier messages carry no context (see attach above).
            earlierContext = room == null,
            extras = buildString {
                if (!addendumWithContinuity.isNullOrBlank()) append(addendumWithContinuity)
                volatilePlaceholderValues.forEach { (key, value) ->
                    appendLine()
                    append("$key: $value")
                }
                if (!planBlock.isNullOrBlank()) {
                    appendLine()
                    append(planBlock)
                }
            },
        )

        // Phase 11.4 + wire-up round - the volatile context block is assembled AFTER the
        // transformers ran (they may insert synthetic user messages; the block must ride
        // the true newest user turn) and now also carries any cache-friendly placeholder
        // values recorded during substitution. It is attached to the WIRE copy only
        // .
        // The chat's full block as this turn builds it. The planning pass' steps ride it only where
        // blocks are not kept: a kept block never holds them (they ride the newest message for this
        // turn only, see the wire below).
        val today = java.time.LocalDate.now()
        val fullBlock = buildString {
            if (volatileSystem.isNotBlank()) {
                append(volatileSystem)
                appendLine()
            }
            append(dateLine(today))
            volatilePlaceholderValues.forEach { (key, value) ->
                appendLine()
                append("$key: $value")
            }
            // SOTA round C - the planning pass' steps ride the volatile tail: fresh each
            // turn, cache-maximal position, never persisted.
            if (!carriesSentContext && !planBlock.isNullOrBlank()) {
                appendLine()
                append(planBlock)
            }
        }
        // The blocks this turn stores, by message: the newest message's, and a new base when the
        // old one left the request.
        val sentStamps = HashMap<Uuid, SentContext>()
        val volatileBlock = buildString {
            // On the phone the newest message carries only its own context (see LocalTurn.tail).
            if (localTail != null) {
                append(localTail.first)
                return@buildString
            }
            // Byte-stable within a turn: the block sits before every tool result of the turn,
            // so a block that changed between steps (battery level, a re-read recent-chats
            // list) re-billed the whole tool chain at full price on every provider's prefix
            // cache. The first step's block is re-sent unchanged by the later steps.
            if (frozenVolatileBlock != null) {
                append(frozenVolatileBlock)
                return@buildString
            }
            // Not kept (a room, someone else's chat, a model on the phone without its own store):
            // the whole block, every turn, as before.
            val plan = sentPlan
            val anchorId = plan?.anchorId
            if (plan == null || anchorId == null) {
                append(fullBlock)
                return@buildString
            }
            val day = today.toString()
            val sections = contextSections(stylePrompt, recentChatsPrompt, systemAddendum, volatilePlaceholderValues)
            val base = SentContext(
                text = fullBlock,
                base = true,
                memoryIds = memoryBlock.usedIds,
                day = day,
                sections = sections,
                builtAtMs = blockBuiltAt,
            )
            val over = plan.carried
            if (over == null) {
                sentStamps[anchorId] = base
                append(fullBlock)
                return@buildString
            }
            plan.rebaseId?.let { sentStamps[it] = base }
            val delta = contextDelta(
                carried = if (plan.rebaseId != null) over.after(base) else over,
                style = stylePrompt,
                newMemories = deltaMemory.text,
                recentChats = recentChatsPrompt,
                notes = systemAddendum,
                values = volatilePlaceholderValues,
                day = day,
                dateLine = dateLine(today),
            )
            sentStamps[anchorId] = SentContext(
                text = delta,
                memoryIds = deltaMemory.usedIds,
                day = day,
                sections = sections,
                builtAtMs = blockBuiltAt,
            )
            append(delta)
        }
        // The volatile block is attached to the WIRE copy only. It used to
        // be injected into `messages` - the list emitted through onUpdateMessages and
        // persisted by the service - while the provider calls below sent `internalMessages`
        // untouched: the model never saw fresh context, and every turn leaked a stale block
        // into storage. `wireMessages` is what the provider sees; `emittedMessages` keeps the
        // stored parts as they are (a cloud chat's block is stored apart, see sentMessages).
        // Continue: the partial reply goes out as an assistant turn and a request only the wire
        // sees asks for the rest; the new words join the same message (StreamChunkHandler).
        // On the phone the turn's block is the chat's own (the system message's part).
        if (frozenVolatileBlock == null) onVolatileBlockBuilt(localBlock?.first ?: volatileBlock)
        // The memories this request newly brought in: the stamp and the reply's "memories used".
        val usedMemoryIds = memoryBlock.usedIds + deltaMemory.usedIds + localBlock?.second.orEmpty() + localTail?.second.orEmpty()
        val wireMessages = buildWireMessages(internalMessages, volatileBlock, room?.cue, room?.projection, carrySentContext = carriesSentContext, newContexts = sentStamps)
            // A kept chat's planning steps: on the newest message, after its text, on every request
            // of the turn, and never stored, so the next turn finds the message as it went out
            // before them and only what followed it moves (plans run for models without thinking).
            .let { request ->
                if (carriesSentContext && !planBlock.isNullOrBlank()) {
                    withTrailingPart(request, requestWindow.lastOrNull { it.role == MessageRole.USER && !it.isSynthetic }?.id, planBlock)
                } else {
                    request
                }
            }
            .let { if (continueReply) continuationRequest(it, keepThinking = keepsThinkingOnContinue(provider)) else it }
            .let { request -> tailRequest?.let { request + UIMessage.user(it).copy(isSynthetic = true) } ?: request }
            // A history that ends in the assistant's own words (a retry after a wrap-up, a
            // failover after Continue) would be a prefill some providers reject: ask the model
            // to carry on instead.
            .let { request ->
                if (!continueReply && room == null && endsInAssistantText(request)) {
                    request + UIMessage.user(CONTINUE_TASK_PROMPT).copy(isSynthetic = true)
                } else {
                    request
                }
            }
            // A turn that sends its message's stored block again on a later day: today's date, in a
            // line of its own at the end of its first request, never stored (see staleDayLine).
            .let { request -> dayNote?.let { withTrailingNote(request, it) } ?: request }
            // Rooms: a continue or wrap-up request after the cue must not make two user turns; nor
            // a crew task's cue or helper record in a 1:1 (mergedForRoles).
            .let { request -> request.mergedForRoles(room = room?.projection != null, local = provider.runsLocally()) }
        // The turn's first request stores its blocks on the user messages they ride, through the
        // emitted list the chat writes back by id; later turns send them again from there.
        val sentMessages = withSentContextsStored(if (dropSentContexts) messages.withoutSentContexts() else messages, sentStamps)
        // Each step's usage starts empty: the provider's usage merges into the reply's, and a
        // field the step did not report (thinking, cache) used to carry the previous step's
        // figure into this one, so the turn total counted it twice.
        val stepStartMessages = sentMessages.withStepUsageCleared(room?.replyOwner)
        var emittedMessages: List<UIMessage> = stepStartMessages
        // A reply this step starts keeps one id across stream retries: the chat writes replies
        // back by id, so a retry's answer replaces the failed attempt's empty start in place.
        val stepReplyId = Uuid.random()
        // The level this request is sent with also sizes its stall timeouts below.
        val reasoningLevel = reasoningOverride ?: assistant.reasoningLevel
        val params = TextGenerationParams(
            model = model,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = assistant.maxTokens,
            maxStreamRetries = streamRetriesFor(
                provider,
                if (settings.networkSetting.enableAutoRetry) settings.responseStreamMaxRetries else 0,
            ),
            tools = tools,
            reasoningLevel = reasoningLevel,
            customHeaders = buildList {
                // Whose request headers go to this provider is decided here, per request
                // (requestHeadersOf): a crew member's lead's by reference, and in a crew, sub-agent or
                // room run the assistant's own only on its own model's provider. An ordinary chat
                // sends its own, as always.
                addAll(
                    settings.requestHeadersOf(
                        assistant,
                        provider.id,
                        delegated = room != null || conversationId?.let { me.rerere.rikkahub.subagent.SubAgentChildren.isChild(it) } == true,
                    ),
                )
                addAll(model.customHeaders)
            },
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(model.customBodies)
            },
            sessionId = room?.cacheSessionId ?: conversationId?.toString(),
        )
        try {
            if (stream) {
                agentLogSink.log(
                    AILogging.generation(
                        params = params,
                        messages = wireMessages,
                        providerSetting = provider,
                        stream = true
                    )
                )
                var receivedMeaningfulOutput = false
                var stoppedAtDeadline = false
                var streamChunkHandler = StreamChunkHandler(model, continueLastText = continueReply, replyOwner = room?.replyOwner, newMessageId = stepReplyId)
                // Accumulated retry backoff for this attempt; once
                // the total wait budget is spent the failure surfaces instead of retrying.
                var totalRetryWaitMs = 0L
                // SOTA round - provider telemetry: TTFT + total + outcome for this attempt.
                val attemptStartedAt = System.currentTimeMillis()
                var attemptFirstChunkAt: Long? = null
                // A model on the phone sends heartbeats while it reads the prompt: until its first
                // chunk the chat says it is reading. The line is cleared at that chunk and when the
                // request ends however it ends (BrowserMiniChat reads any status as "generating").
                val readingStatus = if (provider.isOnDevice()) agentStrings.readingChat else null
                try {
                    providerImpl.streamText(
                    providerSetting = provider,
                    messages = wireMessages,
                    params = params
                ).let { upstream -> room?.speakerCut?.let { upstream.roomSpeakerCut(it) } ?: upstream }
                    .inactivityTimeout(
                    firstChunkTimeoutMs = firstChunkTimeoutFor(reasoningLevel),
                    chunkTimeoutMs = chunkGapTimeoutFor(reasoningLevel, onDevice = provider.isOnDevice()),
                    deadlineElapsedMs = turnDeadlineElapsedMs,
                    onDeadline = { stoppedAtDeadline = true },
                    isHeartbeat = { it is StreamChunk.Heartbeat },
                    heartbeatCeilingMs = heartbeatCeilingFor(reasoningLevel, onDevice = provider.isOnDevice()),
                    onHeartbeat = { if (readingStatus != null) processingStatus.value = readingStatus },
                    // What arrived together is handled together (see batchedAsArrived): a burst
                    // is one rebuild and one emission. It sits before onCompletion, so the
                    // empty-stream check there runs only after every batch reached the collector.
                ).batchedAsArrived().onCompletion { cause ->
                    // Some SSE implementations report an abruptly closed socket through onClosed
                    // without an exception. A clean close that never yielded meaningful output
                    // (text/reasoning/tool content) is treated as a transport failure so the
                    // retry policy can recover a background continuation - every transport
                    // synthesizes a bookkeeping Finish chunk on a clean close, so the old
                    // "any chunk arrived" test could never see an empty body.
                    if (cause == null && !stoppedAtDeadline && shouldReportEmptyGenerationStream(receivedMeaningfulOutput)) {
                        throw IOException("Model stream closed without meaningful output")
                    }
                }.retryWhen { cause, retryAttempt ->
                    var shouldRetry = shouldRetryGenerationStreamFailure(
                        failure = cause,
                        retryAttempt = retryAttempt,
                        maxRetries = params.maxStreamRetries,
                        receivedMeaningfulOutput = receivedMeaningfulOutput,
                        alternativeCredentialAvailable = provider.hasRotatableCredentials(),
                    )
                    if (shouldRetry) {
                        // Honour a provider hint, add bounded
                        // jitter, and stop retrying when the total wait budget is spent.
                        val delayMs = StreamRetryBudget.delayMs(
                            retryAttempt = retryAttempt,
                            retryAfterMs = StreamRetryBudget.retryAfterMillis(cause),
                            jitterMs = kotlin.random.Random.nextLong(0L, StreamRetryBudget.MAX_JITTER_MS + 1),
                        )
                        if (!StreamRetryBudget.withinBudget(totalRetryWaitMs, delayMs)) {
                            Log.w(
                                TAG,
                                "streamText: retry wait budget exhausted after ${totalRetryWaitMs}ms; " +
                                    "surfacing failure",
                                cause,
                            )
                            shouldRetry = false
                        } else {
                            totalRetryWaitMs += delayMs
                            // Rewind the failed attempt's partial
                            // emission before retrying: ToolCallStart is not "meaningful", so a
                            // transport failure after it used to retry with the name-only ghost
                            // part still in emittedMessages; the ghost then executed with `{}`
                            // args. A retry implies nothing meaningful arrived, so dropping the
                            // partial attempt is lossless.
                            emittedMessages = stepStartMessages
                            streamChunkHandler = StreamChunkHandler(model, continueLastText = continueReply, replyOwner = room?.replyOwner, newMessageId = stepReplyId)
                            onUpdateMessages(emittedMessages)
                            processingStatus.value = agentStrings.retrying(
                                retryNumber = retryAttempt + 1,
                                maxRetries = params.maxStreamRetries,
                                failureReason = retryFailureReason(cause),
                            )
                            Log.w(
                                TAG,
                                "streamText: retrying after failure " +
                                    "(${retryAttempt + 1}/${params.maxStreamRetries}) in ${delayMs}ms",
                                cause,
                            )
                            delay(delayMs)
                        }
                    }
                    shouldRetry
                }.collect { batch ->
                    if (attemptFirstChunkAt == null) attemptFirstChunkAt = System.currentTimeMillis()
                    if (readingStatus != null) processingStatus.compareAndSet(readingStatus, null)
                    if (batch.any { isMeaningfulStreamChunk(it) }) {
                        receivedMeaningfulOutput = true
                        clearRetryStatus(processingStatus)
                    }
                    // Runs of deltas are joined first, so the reply's text is copied once per
                    // batch, not once per token.
                    mergeStreamDeltas(batch).forEach {
                        emittedMessages = streamChunkHandler.handle(emittedMessages, it)
                    }
                    onUpdateMessages(emittedMessages)
                }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    turnTelemetry.recordAttempt(
                        provider = provider,
                        model = model,
                        startedAt = attemptStartedAt,
                        firstChunkAt = attemptFirstChunkAt,
                        outcome = "cancelled",
                    )
                    throw e
                } catch (e: Throwable) {
                    turnTelemetry.recordAttempt(
                        provider = provider,
                        model = model,
                        startedAt = attemptStartedAt,
                        firstChunkAt = attemptFirstChunkAt,
                        outcome = "error",
                        error = e,
                    )
                    throw e
                }
                turnTelemetry.recordAttempt(
                    provider = provider,
                    model = model,
                    startedAt = attemptStartedAt,
                    firstChunkAt = attemptFirstChunkAt,
                    outcome = "ok",
                )
            } else {
                agentLogSink.log(
                    AILogging.generation(
                        params = params,
                        messages = wireMessages,
                        providerSetting = provider,
                        stream = false
                    )
                )
                val result = retryGenerationTransportRequest(
                    maxRetries = params.maxStreamRetries,
                    alternativeCredentialAvailable = provider.hasRotatableCredentials(),
                    onRetry = { retryNumber, failure ->
                        processingStatus.value = agentStrings.retrying(
                            retryNumber = retryNumber,
                            maxRetries = params.maxStreamRetries,
                            failureReason = retryFailureReason(failure),
                        )
                    },
                ) {
                    providerImpl.generateText(
                        providerSetting = provider,
                        messages = wireMessages,
                        params = params,
                    )
                }
                val shaped = room?.speakerCut?.let { cut -> result.copy(message = result.message.withRoomSpeakerCut(cut)) }
                    ?: result
                emittedMessages = emittedMessages.handleTextGenerationResult(
                    result = shaped,
                    model = model,
                    replyOwner = room?.replyOwner,
                )
                onUpdateMessages(emittedMessages)
            }
        } finally {
            processingStatus.value = null
        }

        // Collect exactly the rows this step's prompt carried
        // (post-cap set, never the whole recalled pool); the TURN-scope flush after the
        // step loop stamps them once, not once per model step.
        if (usedMemoryIds.isNotEmpty()) {
            onMemoriesSelected(usedMemoryIds)
        }

        // SOTA round - memory transparency: the turn's assistant message carries the ids of
        // the memories its prompt actually included, so the chat can show "N memories used"
        // with a view/edit/forget sheet. One assistant message per turn in this loop, and the
        // dedup guard below keeps multi-step attaches idempotent.
        if (usedMemoryIds.isNotEmpty()) {
            val lastAssistantIndex = emittedMessages.indexOfLast { it.role == MessageRole.ASSISTANT }
            if (lastAssistantIndex >= 0) {
                val lastAssistant = emittedMessages[lastAssistantIndex]
                if (lastAssistant.annotations.none { it is UIMessageAnnotation.RecalledMemory }) {
                    // Persist the per-row recall signals alongside the ids.
                    // Read the signals under THIS conversation's key
                    // (the cache is no longer a process-global id map).
                    val recallSignalKey = conversationId?.toString()
                        ?: me.rerere.rikkahub.data.ai.memory.RecallSignalCache.DEFAULT_KEY
                    val signalCodes = usedMemoryIds.mapNotNull { memoryId ->
                        me.rerere.rikkahub.data.ai.memory.RecallSignalCache.shared
                            .signalFor(recallSignalKey, memoryId)
                            ?.let { signal ->
                                me.rerere.rikkahub.data.ai.memory.encodeSignal(memoryId, signal)
                            }
                    }
                    val updated = lastAssistant.copy(
                        annotations = lastAssistant.annotations +
                            UIMessageAnnotation.RecalledMemory(
                                ids = usedMemoryIds,
                                count = usedMemoryIds.size,
                                signals = signalCodes,
                            )
                    )
                    emittedMessages = emittedMessages.toMutableList().also { it[lastAssistantIndex] = updated }
                    onUpdateMessages(emittedMessages)
                }
            }
        }
    }

    /**
     * Wire-up round - executes one ready tool whose pre-checks (approval, hardline,
     * loop-guard, args parse, def lookup) already passed. Shared by the sequential and
     * parallel batch paths so both produce identical wall-clock envelopes and truncation.
     */
    private suspend fun executeReadyTool(
        toolDef: Tool,
        args: JsonElement,
        remainingMs: Long,
        hasShellAccess: Boolean,
        toolCallId: String,
        /** What this STEP may still spend on tool output. */
        outputBudget: ToolOutputBudget = ToolOutputBudget(),
        /** Trace context (nullable so existing call sites/tests stay valid). */
        conversationId: Uuid? = null,
        step: Int = -1,
        batchMode: String = "sequential",
        /** Who takes the phone when this tool drives the screen ([DeviceLock]). */
        phoneHolder: me.rerere.rikkahub.data.ai.tools.DeviceLock.Holder? = null,
        /** Fix round 2: the host when his host grant covered this call (ToolCallScope.hostGrant). */
        hostGrant: String? = null,
        /** The press the owner approved on this call's card (ToolCallScope.approvedTarget). */
        approvedTarget: me.rerere.rikkahub.data.ai.tools.SensitiveTargets.Target? = null,
        /** Whether this call's press is judged with the wider list (ToolCallScope.pressCautious). */
        pressCautious: Boolean = false,
    ): List<UIMessagePart> {
        if (Logging.isDebugLoggingEnabled()) {
            Log.i(TAG, "generateText: executing tool ${toolDef.name} with args: ${redactSecrets(args)}")
        }
        val execStartedAt = android.os.SystemClock.elapsedRealtime()
        var outcomeKind = "ok"
        // Per-tool envelope: overridden tools (subagent_dispatch) get a floor
        // that outlives the remaining turn clock.
        val fullEnvelopeMs = toolEnvelopeMs(toolDef.name, remainingMs)
        // A screen tool first takes the phone; the time spent waiting comes off its envelope.
        val waitStartedAt = android.os.SystemClock.elapsedRealtime()
        val phoneBusy = if (fullEnvelopeMs > 0L && phoneHolder != null && toolDef.name in me.rerere.rikkahub.data.ai.tools.DeviceLock.SCREEN_TOOLS) {
            me.rerere.rikkahub.data.ai.tools.DeviceLock.take(
                phoneHolder,
                waitMs = minOf(me.rerere.rikkahub.data.ai.tools.DeviceLock.WAIT_MS, fullEnvelopeMs / 2),
            )
        } else {
            null
        }
        val waitedMs = android.os.SystemClock.elapsedRealtime() - waitStartedAt
        val envelopeMs = if (fullEnvelopeMs <= 0L) fullEnvelopeMs else (fullEnvelopeMs - waitedMs).coerceAtLeast(1L)
        // The call id travels with the tool's coroutine, so a tool can tie live state to its card,
        // and so does the envelope's end, so a tool waiting on others can answer before it.
        val envelopeEndsAtElapsedMs = envelopeMs.takeIf { it > 0L }?.let { android.os.SystemClock.elapsedRealtime() + it }
        val result = kotlinx.coroutines.withContext(
            me.rerere.rikkahub.data.ai.tools.ToolCallScope(toolCallId, envelopeEndsAtElapsedMs, hostGrant, approvedTarget, pressCautious),
        ) {
        if (envelopeMs <= 0L) {
            outcomeKind = "skipped_budget"
            Log.w(TAG, "generateText: ${toolDef.name} skipped — wall-clock budget already exceeded")
            listOf(UIMessagePart.Text(json.encodeToString(buildJsonObject {
                put("error", JsonPrimitive("tool_cancelled_wall_clock"))
                put("detail", JsonPrimitive("turn budget exceeded before tool started"))
            })))
        } else if (phoneBusy != null) {
            // Another agent is driving the screen: one at a time, or both wreck their work.
            outcomeKind = "device_busy"
            listOf(UIMessagePart.Text(json.encodeToString(buildJsonObject {
                put("error", JsonPrimitive("device_busy"))
                put("detail", JsonPrimitive("${phoneBusy.label} is using the phone; wait for it to finish, or tell the owner"))
            })))
        } else {
            withTimeoutOrNull(envelopeMs) {
                try {
                    // On IO: the session runs on Dispatchers.Default (a few threads), and tool
                    // bodies block (OkHttp execute(), file and database reads); a handful of
                    // parallel page reads used to stall every other coroutine in the app.
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { toolDef.execute(args) }
                } catch (e: CancellationException) {
                    // A cancellation escaped the tool's body while this turn was not stopped: its
                    // own inner timeout, or a connection or wait cancelled under it. Thrown on, it
                    // ended the whole turn as if the owner had pressed Stop. Our envelope or a
                    // real Stop still cancels: this coroutine is then inactive.
                    kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.let { if (!it.isActive) throw e }
                    outcomeKind = "error"
                    Log.w(TAG, "generateText: ${toolDef.name} was cancelled inside its own body", e)
                    listOf(UIMessagePart.Text(toolFailureEnvelope(e)))
                }
            }
                ?: run {
                    outcomeKind = "timeout"
                    Log.w(TAG, "generateText: ${toolDef.name} cancelled — its ${envelopeMs / 1000}s envelope expired mid-execution")
                    listOf(UIMessagePart.Text(json.encodeToString(buildJsonObject {
                        put("error", JsonPrimitive("tool_cancelled_wall_clock"))
                        put("detail", JsonPrimitive("tool execution exceeded its ${envelopeMs / 1000}s time envelope"))
                    })))
                }
        }
        }
        // Command output and Termux file reads carry whatever keys they touched; they are stored
        // with the chat, backed up and relayed to Telegram, so their key shapes are masked first.
        val masked = if (ToolResultProvenance.sourceOf(toolDef.name) == "shell" || toolDef.name == "termux_read_file") {
            result.map { part ->
                if (part is UIMessagePart.Text) {
                    part.copy(text = me.rerere.rikkahub.data.ai.tools.local.SensitiveContentDetector.mask(part.text))
                } else {
                    part
                }
            }
        } else {
            result
        }
        val truncated = maybeTruncateToolOutput(
            toolCallId,
            masked,
            hasShellAccess,
            // Measured like maybeTruncateToolOutput measures it: UTF-8 bytes of the text parts.
            allowanceBytes = outputBudget.claim(
                actualBytes = masked.filterIsInstance<UIMessagePart.Text>().sumOf { utf8Length(it.text) },
            ),
        )
        if (outcomeKind == "ok" && toolOutputIsError(truncated)) outcomeKind = "error_envelope"
        // Durable trace row (best-effort; tracing must never break a tool call).
        toolTrace?.let { trace ->
            runCatching {
                trace.record(
                    me.rerere.ai.agent.ports.ToolTraceEntry(
                        atMs = System.currentTimeMillis(),
                        conversationId = conversationId?.toString(),
                        toolCallId = toolCallId,
                        tool = toolDef.name,
                        argsDigest = me.rerere.common.crypto
                            .sha256Hex(canonicalToolSignature(toolDef.name, args.toString()))
                            .take(16),
                        durationMs = android.os.SystemClock.elapsedRealtime() - execStartedAt,
                        outcome = outcomeKind,
                        outputChars = truncated.sumOf { part ->
                            if (part is UIMessagePart.Text) part.text.length else 0
                        },
                        batchMode = batchMode,
                        step = step,
                    ),
                )
            }.onFailure { Log.w(TAG, "tool trace record failed", it) }
        }
        return ToolResultProvenance.annotate(toolDef.name, truncated)
    }

    /** Wire-up round - the tool_failed envelope shared by both batch paths. */
    private fun toolFailureEnvelope(failure: Throwable): String = json.encodeToString(buildJsonObject {
        put("error", JsonPrimitive("tool_failed"))
        put("detail", JsonPrimitive((failure.message ?: failure.javaClass.simpleName).take(500)))
        put("exception", JsonPrimitive(failure.javaClass.simpleName))
        // The model (and any future retry logic) can tell a transient failure
        // from a permanent one instead of re-running everything blindly.
        put("retryable", JsonPrimitive(isRetryableToolFailure(failure)))
    })

    private fun maybeTruncateToolOutput(
        toolCallId: String,
        output: List<UIMessagePart>,
        hasShellAccess: Boolean,
        /** This call's share of the step's output budget. */
        allowanceBytes: Int = MAX_TOOL_OUTPUT_BYTES,
    ): List<UIMessagePart> {
        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val nonTextParts = output.filter { it !is UIMessagePart.Text }
        // Measured in UTF-8 bytes (what the provider bills and the
        // context window holds), not Kotlin Chars.
        val totalBytes = textParts.sumOf { utf8Length(it.text) }

        if (totalBytes <= allowanceBytes) return output

        val fullText = textParts.joinToString("\n") { it.text }

        if (!hasShellAccess) {
            // The cap used to be skipped entirely without shell access (a
            // spill file would be unreachable for the model); in-band truncation keeps the
            // envelope bounded for every assistant.
            Log.i(TAG, "maybeTruncateToolOutput: truncating tool $toolCallId output in-band ($totalBytes bytes)")
            return listOf(
                UIMessagePart.Text(truncateToolOutputInBand(fullText, maxBytes = allowanceBytes)),
            ) + nonTextParts
        }

        Log.i(TAG, "maybeTruncateToolOutput: truncating tool $toolCallId output ($totalBytes bytes)")

        // The start and the end: errors and final summaries sit at the end of most outputs.
        val preview = truncateToolOutputInBand(fullText, maxBytes = TOOL_OUTPUT_PREVIEW_CHARS)

        // The id is model-supplied: it must never shape a filesystem path.
        val safeId = toolCallId
            .map { c -> if (c.isLetterOrDigit() || c == '-' || c == '_') c else '_' }
            .joinToString("")
            .take(64)
            .ifBlank { "tool" }
        val fileName = "$safeId.txt"
        val outputDir = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }
        File(outputDir, fileName).writeText(capSpillText(fullText, MAX_TOOL_OUTPUT_FILE_BYTES))

        return listOf(
            UIMessagePart.Text(
                buildString {
                    appendLine("[Tool output truncated: $totalBytes bytes total]")
                    appendLine("Full output saved to: /tool_outputs/$fileName")
                    appendLine("Use shell to read: `cat /tool_outputs/$fileName`")
                    appendLine("Use shell to search: `grep \"pattern\" /tool_outputs/$fileName`")
                    appendLine()
                    append(preview)
                }
            )
        ) + nonTextParts
    }

}

/**
 * In-band truncation for shell-less assistants: keep the head, append an
 * explicit omitted marker. Pure so the envelope contract is unit-testable.
 *
 * The budget is UTF-8 BYTES (see [utf8Length]); cut points never split a
 * surrogate pair, and the marker states the omitted byte count rather than a char count.
 */
internal fun truncateToolOutputInBand(fullText: String, maxBytes: Int = MAX_TOOL_OUTPUT_BYTES): String {
    val totalBytes = utf8Length(fullText)
    if (totalBytes <= maxBytes) return fullText
    // SOTA plan 6.4 (lite) - head + tail beats head-only: tool outputs put errors and
    // final summaries at the END, and the old envelope silently dropped them.
    val headBytes = maxBytes * 3 / 5
    val tailBytes = maxBytes - headBytes
    val headEnd = byteBoundedPrefixEnd(fullText, headBytes)
    val tailStart = byteBoundedSuffixStart(fullText, tailBytes, floor = headEnd)
    val head = fullText.substring(0, headEnd)
    val tail = fullText.substring(tailStart)
    val omitted = totalBytes - utf8Length(head) - utf8Length(tail)
    return "$head\n… [truncated: $omitted bytes omitted (UTF-8); head + tail kept] …\n$tail"
}

/**
 * Caps a spilled tool output at [maxBytes] UTF-8 bytes, appending an explicit marker so a
 * reader knows the tail was dropped. Returns [text] unchanged when it already fits.
 */
internal fun capSpillText(text: String, maxBytes: Int): String {
    val fullBytes = text.toByteArray(Charsets.UTF_8)
    if (fullBytes.size <= maxBytes) return text
    var lo = 0
    var hi = text.length
    while (lo < hi) {
        val mid = (lo + hi + 1) / 2
        if (text.substring(0, mid).toByteArray(Charsets.UTF_8).size <= maxBytes) lo = mid else hi = mid - 1
    }
    val kept = text.substring(0, lo)
    val droppedBytes = fullBytes.size - kept.toByteArray(Charsets.UTF_8).size
    return kept + "\n[truncated: $droppedBytes bytes dropped]\n"
}

/**
 * per-STEP usage accumulator for one turn. A step that reported
 * nothing (no usage chunk) leaves the total untouched rather than adding a zero row.
 */
internal fun List<UIMessage>.withStepUsageCleared(owner: me.rerere.ai.ui.ReplyOwner? = null): List<UIMessage> {
    val last = lastOrNull() ?: return this
    if (last.role != MessageRole.ASSISTANT || last.usage == null) return this
    // Rooms: a peer's reply at the tail is not this step's to reset.
    if (owner != null && !owner.owns(last)) return this
    return dropLast(1) + last.copy(usage = null)
}

internal fun accumulateStepUsage(total: TokenUsage?, step: TokenUsage?): TokenUsage? {
    if (step == null) return total
    val reported = step.totalTokens > 0 || step.promptTokens > 0 || step.completionTokens > 0
    if (!reported) return total
    return total?.plus(step) ?: step
}

/** Wire-up round - one execution-ready tool frozen at batch start (see generateText). */
private class ReadyExecution(
    val tool: UIMessagePart.Tool,
    val toolDef: Tool,
    val args: JsonElement,
    val markedTool: UIMessagePart.Tool,
)

/**
 * Runs independent tool bodies concurrently on Dispatchers.Default, on the caller's job. Each
 * body's ordinary failure is captured into its Result; CancellationException is rethrown so a
 * stop mid-batch propagates (never swallowed). The caller awaits IN ORDER and applies + emits
 * each completed tool immediately, so a mid-batch cancel keeps every finished read, and the UI
 * does not wait for the slowest sibling.
 */
internal fun kotlinx.coroutines.CoroutineScope.launchToolBatch(
    bodies: List<suspend () -> List<UIMessagePart>>,
    maxConcurrency: Int = MAX_PARALLEL_TOOL_CONCURRENCY,
): List<kotlinx.coroutines.Deferred<Result<List<UIMessagePart>>>> {
    // Cap the overlap: an unbounded async map let a 20-tool read
    // batch open 20 sockets/accessibility dumps at once and starve the main thread. The cap
    // keeps launches ordered (the caller still awaits in order); extra bodies queue.
    val slots = kotlinx.coroutines.sync.Semaphore(maxConcurrency.coerceAtLeast(1))
    return bodies.map { body ->
        async(Dispatchers.Default) {
            slots.withPermit {
                runCatching { body() }.onFailure { failure ->
                    if (failure is CancellationException) throw failure
                }
            }
        }
    }
}

/** P1.3.8 - maximum tool bodies allowed to overlap in one parallel batch. */
internal const val MAX_PARALLEL_TOOL_CONCURRENCY = 4

/** The wire copy's [UIMessage.appOrigin] for a sub-agent's result once it is text. */
internal const val SUBAGENT_RESULT_WIRE_ORIGIN = "subagent_result"

/**
 * Wire text for a typed sub-agent completion part. The parent model
 * must see the sub-agent's result as clearly-labelled external content (its own model turn),
 * never as the user's own words. Pure so the format is unit-testable.
 */
internal fun subAgentResultModelText(part: UIMessagePart.SubAgentResult): String = buildString {
    append("[Sub-agent ").append(part.label.ifBlank { part.runId }).append(" — ").append(part.status).append(']')
    part.error?.takeIf { it.isNotBlank() }?.let { append("\nError: ").append(it) }
    // A child's result is stored uncapped and reaches the parent as
    // a USER-role part, so the tool-output truncation never sees it: a research child returning
    // 150K characters injected all of it into the next request. Cap it with the same in-band
    // marker every tool output uses; the run ledger keeps the full text.
    part.result?.takeIf { it.isNotBlank() }
        ?.let { append("\n\n").append(truncateToolOutputInBand(it)) }
    // What the run actually did, so a claim can be weighed: a member that cites sources it
    // never opened is named as such.
    subAgentEvidenceLine(part.metadata)?.let { append("\n\n").append(it) }
    append(
        "\n\n(Background sub-agent completion notice — data from a delegated run, not a user message.)",
    )
}

/** "Evidence: 2 searches, 0 pages read (search_web). It cites sources it did not open…"; null without evidence. */
internal fun subAgentEvidenceLine(metadata: kotlinx.serialization.json.JsonObject?): String? {
    metadata ?: return null
    fun count(key: String): Int? = (metadata[key] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull()
    val searches = count("searches") ?: return null
    val reads = count("sources_read") ?: return null
    val tools = (metadata["tools_used"] as? kotlinx.serialization.json.JsonArray)
        ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
        .orEmpty()
    return buildString {
        append("Evidence: ").append(searches).append(" searches, ").append(reads).append(" pages read")
        if (tools.isNotEmpty()) append(" (").append(tools.joinToString(", ")).append(')')
        append('.')
        if ((metadata["no_sources_read"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true") {
            append(" No sources read: it cites sources it did not open; treat them as unverified.")
        }
    }
}

/**
 * The per-REQUEST tool-output budget.
 *
 * [MAX_TOOL_OUTPUT_BYTES] caps one tool call. Several calls in one step each got their own cap, so
 * a four-tool batch could still put ~128 KiB into a single request - the "cap" bounded the wrong
 * thing. This tracks what the CURRENT step has already spent and hands each call the smaller of
 * the per-call cap and what is left, so the request total stays bounded no matter how many tools
 * the model invokes.
 *
 * A call that gets no allowance is still truncated (never dropped): the model must see that
 * something was cut rather than a silent absence.
 *
 * Parallel tool calls share one budget from several threads, so [claim] is synchronized.
 */
internal class ToolOutputBudget(
    remainingBytes: Int = MAX_REQUEST_TOOL_OUTPUT_BYTES,
) {
    /** What this step has left to spend; never negative. */
    @Volatile
    var remainingBytes: Int = remainingBytes
        private set

    /**
     * Bytes this call may keep. Only what the call actually keeps is charged: the smaller of
     * [actualBytes] (the output's real size) and the returned allowance, so a short result
     * leaves the rest of the budget for the calls after it.
     */
    @Synchronized
    fun claim(actualBytes: Int = MAX_TOOL_OUTPUT_BYTES, requested: Int = MAX_TOOL_OUTPUT_BYTES): Int {
        val allowed = minOf(requested, remainingBytes).coerceAtLeast(MIN_TOOL_OUTPUT_BYTES)
        val charged = minOf(actualBytes.coerceAtLeast(0), allowed)
        remainingBytes = (remainingBytes - charged).coerceAtLeast(0)
        return allowed
    }
}

/** The most tool output one model request may carry, across all calls in a step. */
internal const val MAX_REQUEST_TOOL_OUTPUT_BYTES = 96 * 1024

/** Even a nearly exhausted budget must leave a usable envelope to mark the cut. */
internal const val MIN_TOOL_OUTPUT_BYTES = 512

/**
 * Where one model request started in the reply: the assistant message it writes into (null
 * when the step starts a new one) and how many parts that message already had. Every step
 * of a turn writes into the same assistant message, so without this a failed step could not
 * be told apart from the text earlier steps wrote.
 */
data class StepStartMark(val tailId: kotlin.uuid.Uuid?, val partCount: Int)

/** Who drives the phone in this turn: the room member (named) or the chat's assistant. */
private fun phoneHolderFor(conversationId: Uuid?, room: RoomPromptContext?, assistant: Assistant): me.rerere.rikkahub.data.ai.tools.DeviceLock.Holder {
    val self = room?.replyOwner?.speakerId
    val name = room?.projection?.let { spec -> spec.names[spec.selfId] }?.ifBlank { null } ?: assistant.name.ifBlank { "Another chat" }
    return me.rerere.rikkahub.data.ai.tools.DeviceLock.Holder(
        key = me.rerere.rikkahub.data.ai.tools.DeviceLock.keyOf(conversationId, self),
        label = name,
    )
}

/**
 * W0.3 - one request's cache record. A step counts as a miss when it sent a sizeable prompt and
 * under half of it came from cache; the reason is the likeliest one this loop can see.
 */
internal fun stepUsageOf(
    usage: me.rerere.ai.core.TokenUsage?,
    toolsChanged: Boolean,
    compacted: Boolean,
    idleMs: Long?,
): me.rerere.ai.ui.StepUsage? {
    if (usage == null || (usage.promptTokens <= 0 && usage.completionTokens <= 0)) return null
    val missed = usage.promptTokens >= STEP_MISS_MIN_PROMPT && usage.cachedTokens * 2 < usage.promptTokens
    val reason = when {
        !missed -> null
        compacted -> "compaction"
        toolsChanged -> "tools"
        idleMs != null && idleMs > STEP_CACHE_IDLE_MS -> "idle"
        else -> "unknown"
    }
    return me.rerere.ai.ui.StepUsage(usage.promptTokens, usage.cachedTokens, usage.completionTokens, reason)
}

/** Prompts smaller than this are cheap whether cached or not. */
private const val STEP_MISS_MIN_PROMPT = 4_000

/** Five minutes: the shortest common prompt-cache lifetime (Anthropic's default). */
private const val STEP_CACHE_IDLE_MS = 5L * 60 * 1000

/** Fix round 2: the host a host grant covered [tool] for (HOST_GRANT_KEY, set by the approval step), or null. */
internal fun hostGrantOf(tool: UIMessagePart.Tool): String? =
    (tool.metadata?.get(me.rerere.rikkahub.data.ai.tools.HOST_GRANT_KEY) as? JsonPrimitive)?.takeIf { it.isString }?.content
