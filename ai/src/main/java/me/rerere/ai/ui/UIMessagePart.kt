package me.rerere.ai.ui

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.ai.util.json
import kotlin.time.Clock
import kotlin.time.Instant

@Serializable
sealed class ToolApprovalState {
    @Serializable
    @SerialName("auto")
    data object Auto : ToolApprovalState()

    @Serializable
    @SerialName("pending")
    data object Pending : ToolApprovalState()

    @Serializable
    @SerialName("approved")
    data object Approved : ToolApprovalState()

    /**
     * The call did not run. [source] says why - the owner declining it reads very differently
     * to the model from the app cutting a reply off or the safety floor blocking a command.
     * Rows stored before the field existed decode as [DenialSource.USER]; use [effectiveSource].
     */
    @Serializable
    @SerialName("denied")
    data class Denied(val reason: String = "", val source: DenialSource = DenialSource.USER) : ToolApprovalState()

    @Serializable
    @SerialName("answered")
    data class Answered(val answer: String) : ToolApprovalState()
}

@Serializable
enum class DenialSource {
    @SerialName("user") USER,
    @SerialName("safety_floor") SAFETY_FLOOR,
    @SerialName("unattended") UNATTENDED,
    @SerialName("interrupted") INTERRUPTED,
    @SerialName("generation_failed") GENERATION_FAILED,
    @SerialName("truncated") TRUNCATED,
    @SerialName("turn_ended") TURN_ENDED,
    /** A read of his personal data in a turn he is not present for: only he may ask for it. */
    @SerialName("not_present") NOT_PRESENT,
}

/**
 * [ToolApprovalState.Denied.source], with rows stored before the field existed recognised by
 * the reason text the app wrote for them. For labels and counts only.
 */
val ToolApprovalState.Denied.effectiveSource: DenialSource
    get() = when {
        source != DenialSource.USER -> source
        reason.startsWith("blocked by safety floor") -> DenialSource.SAFETY_FLOOR
        reason.startsWith("This tool cannot run in an unattended run") -> DenialSource.UNATTENDED
        reason.startsWith("interrupted_unknown_outcome") ||
            reason.startsWith("Previous generation interrupted") -> DenialSource.INTERRUPTED
        reason.startsWith("generation_failed:") -> DenialSource.GENERATION_FAILED
        reason.startsWith("the reply was cut off") -> DenialSource.TRUNCATED
        else -> DenialSource.USER
    }

/**
 * A refusal (the owner, the safety floor, a run nobody could approve, a personal read he was not
 * present for) rather than the app's own cut-off.
 */
val ToolApprovalState.Denied.isRefusal: Boolean
    get() = effectiveSource == DenialSource.USER ||
        effectiveSource == DenialSource.SAFETY_FLOOR ||
        effectiveSource == DenialSource.UNATTENDED ||
        effectiveSource == DenialSource.NOT_PRESENT

fun ToolApprovalState.canResumeToolExecution(): Boolean {
    return when (this) {
        ToolApprovalState.Approved -> true
        is ToolApprovalState.Denied -> true
        is ToolApprovalState.Answered -> true
        ToolApprovalState.Auto,
        ToolApprovalState.Pending,
            -> false
    }
}

/**
 * 服务端工具调用的通用生命周期状态。
 *
 * Provider 返回的更细粒度状态应保存在 [UIMessagePart.ServerTool.metadata] 中，避免在通用层绑定具体协议。
 */
@Serializable
enum class ServerToolStatus {
    @SerialName("in_progress")
    IN_PROGRESS,

    @SerialName("completed")
    COMPLETED,

    @SerialName("failed")
    FAILED,
}

/** The kind of text carried by a reasoning part. */
@Serializable
enum class ReasoningType {
    @SerialName("reasoning_text")
    REASONING_TEXT,

    @SerialName("summary_text")
    SUMMARY_TEXT,
}

@Serializable
sealed class UIMessagePart {
    abstract val metadata: JsonObject?

    @Serializable
    @SerialName("text")
    data class Text(
        val text: String,
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Serializable
    @SerialName("image")
    data class Image(
        val url: String,
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Serializable
    @SerialName("video")
    data class Video(
        val url: String,
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Serializable
    @SerialName("audio")
    data class Audio(
        val url: String,
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Serializable
    @SerialName("document")
    data class Document(
        val url: String,
        val fileName: String,
        val mime: String = "text/*",
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Serializable
    @SerialName("reasoning")
    data class Reasoning(
        val reasoning: String,
        val createdAt: Instant = Clock.System.now(),
        val finishedAt: Instant? = Clock.System.now(),
        override var metadata: JsonObject? = null,
        val reasoningType: ReasoningType = ReasoningType.REASONING_TEXT,
    ) : UIMessagePart()

    @Deprecated("Deprecated")
    @Serializable
    @SerialName("search")
    data object Search : UIMessagePart() {
        override var metadata: JsonObject? = null
    }

    @Deprecated("Use UIMessagePart.Tool instead")
    @Serializable
    @SerialName("tool_call")
    data class ToolCall(
        val toolCallId: String,
        val toolName: String,
        val arguments: String,
        val approvalState: ToolApprovalState = ToolApprovalState.Auto,
        override var metadata: JsonObject? = null
    ) : UIMessagePart() {
        fun merge(other: ToolCall): ToolCall {
            return ToolCall(
                toolCallId = toolCallId,
                toolName = toolName + other.toolName,
                arguments = arguments + other.arguments,
                approvalState = approvalState,
                metadata = if (other.metadata != null) other.metadata else metadata,
            )
        }
    }

    @Deprecated("Use UIMessagePart.Tool instead")
    @Serializable
    @SerialName("tool_result")
    data class ToolResult(
        val toolCallId: String,
        val toolName: String,
        val content: JsonElement,
        val arguments: JsonElement,
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    /**
     * 由 Provider 在服务端执行的工具调用，例如网页搜索、文件检索或代码执行。
     *
     * 与 [Tool] 不同，此类型只追踪调用及结果，不参与客户端审批或执行流程。[input] 和 [output]
     * 使用通用 JSON，以容纳不同 Provider、不同工具的协议结构；需要原样回传的 Provider 数据也应保留在其中。
     */
    @Serializable
    @SerialName("server_tool")
    data class ServerTool(
        val toolCallId: String,
        val toolName: String,
        val input: JsonElement? = null,
        val output: JsonElement? = null,
        val status: ServerToolStatus,
        override var metadata: JsonObject? = null,
    ) : UIMessagePart() {
        val isFinished: Boolean
            get() = status == ServerToolStatus.COMPLETED || status == ServerToolStatus.FAILED
    }

    @Serializable
    @SerialName("tool")
    data class Tool(
        val toolCallId: String,
        val toolName: String,
        val input: String,
        val output: List<UIMessagePart> = emptyList(),
        val approvalState: ToolApprovalState = ToolApprovalState.Auto,
        /**
         * Unix-millisecond timestamp set by [GenerationHandler] right before it actually
         * starts running the tool's `execute` body. Persisted before execution begins so
         * that on a process kill mid-execute, the post-restart replay can detect that a
         * previous attempt started but didn't complete (output is empty + this is set)
         * and refuse to silently re-run the tool — re-running could double-charge a
         * remote, double-send a message, or duplicate any other side effect. Null means
         * "never started" (Approved-but-not-yet-tried).
         */
        val executionStartedAt: Long? = null,
        override var metadata: JsonObject? = null
    ) : UIMessagePart() {
        /** Whether the tool has been executed (has output) */
        val isExecuted: Boolean get() = output.isNotEmpty()

        /** Whether the tool is pending user approval */
        val isPending: Boolean get() = !isExecuted && approvalState is ToolApprovalState.Pending

        /** Whether generation can resume and handle this tool immediately */
        val canResumeExecution: Boolean get() = !isExecuted && approvalState.canResumeToolExecution()

        /**
         * True iff a previous execution attempt was interrupted: approvalState is Approved or
         * Auto, output is empty, and executionStartedAt is set. Auto tools take the identical
         * mark-then-execute path as Approved ones in GenerationLoop, so they need the same
         * detection - otherwise an Auto tool killed mid-execute is silently re-run on replay.
         * The resume path uses this to synthesise a "we don't know whether the side effect
         * happened" Denied envelope instead of re-running.
         */
        val isInterruptedAttempt: Boolean
            get() = (approvalState is ToolApprovalState.Approved || approvalState is ToolApprovalState.Auto) &&
                output.isEmpty() && executionStartedAt != null

        /** Parse input string as JsonElement */
        fun inputAsJson(): JsonElement = runCatching {
            json.parseToJsonElement(input.ifBlank { "{}" })
        }.getOrElse { JsonObject(emptyMap()) }

        /** True when [input] is parseable JSON (a blank input counts as {}). */
        val hasParseableInput: Boolean
            get() = runCatching {
                json.parseToJsonElement(input.ifBlank { "{}" })
            }.isSuccess

        /**
         * The arguments to put on the wire for this call.
         *
         * Input that is not valid JSON used to be sent as `{}` because [inputAsJson] degrades
         * silently. That fabricates a call the model never made - the assistant message claims
         * `{}` next to a result (an argument error, often) that does not fit it - so the history
         * is quietly falsified. Keep the request valid but say what happened, whether or not
         * the call ran.
         */
        fun wireArguments(): String {
            if (hasParseableInput) return inputAsJson().toString()
            return JsonObject(mapOf("__incomplete_streamed_arguments" to JsonPrimitive(input.take(2_000)))).toString()
        }

        /** [wireArguments] as JSON, for the protocols that carry the arguments as an object. */
        fun wireArgumentsJson(): JsonElement = json.parseToJsonElement(wireArguments())

        /** True when the call ran and its result is the app's error envelope ([toolOutputErrorMessage]). */
        val resultIsError: Boolean
            get() = isExecuted && toolOutputErrorMessage(output) != null

        fun merge(other: Tool): Tool {
            return Tool(
                toolCallId = toolCallId,
                toolName = if (other.toolName.isBlank()) toolName else other.toolName,
                input = input + other.input,
                output = output + other.output,
                approvalState = approvalState,
                executionStartedAt = executionStartedAt ?: other.executionStartedAt,
                metadata = if (other.metadata != null) other.metadata else metadata,
            )
        }
    }

    /**
     * Typed completion notice from a background sub-agent.
     *
     * The engine used to wake the parent chat with a synthetic USER Text message ("[Sub-agent
     * foo — SUCCEEDED] …"), which read as if the user had typed it and carried no structured
     * provenance. This part keeps the same wake behaviour (it rides a user-role message so the
     * generation loop resumes) while the UI renders it as a system chip and the model sees an
     * explicitly-labelled sub-agent result, not user speech.
     */
    @Serializable
    @SerialName("subagent_result")
    data class SubAgentResult(
        val runId: String,
        val label: String,
        /** [me.rerere.rikkahub.subagent.SubAgentStatus] name at completion. */
        val status: String,
        val result: String? = null,
        val error: String? = null,
        /** The assistant that dispatched the run: in a room, the member its result goes back to. */
        val requester: String? = null,
        override var metadata: JsonObject? = null,
    ) : UIMessagePart()
}

/**
 * The `error` of a tool result that is the app's error envelope (a JSON object with an "error"
 * key: failed, blocked, denied, loop-guarded and bad-argument calls all answer with one), or null
 * when the result is not one. An untrusted-content header line may sit in front of the envelope.
 * An API's own `"error": null`, `false` or `""` says there was none.
 */
fun toolOutputErrorMessage(output: List<UIMessagePart>): String? {
    val first = output.filterIsInstance<UIMessagePart.Text>().firstOrNull()?.text ?: return null
    val text = if (first.startsWith("[untrusted ")) first.substringAfter('\n', "") else first
    val envelope = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject
    val error = envelope?.get("error") ?: return null
    if (error is JsonNull) return null
    if (error is JsonPrimitive) {
        if (!error.isString && error.booleanOrNull == false) return null
        return error.content.takeIf { it.isNotBlank() }
    }
    return error.toString()
}
