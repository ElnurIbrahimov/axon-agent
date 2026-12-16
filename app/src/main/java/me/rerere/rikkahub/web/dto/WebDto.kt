package me.rerere.rikkahub.web.dto

import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.StepUsage
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.cost.usageCost
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.hiddenInChat
import me.rerere.rikkahub.data.model.isFoldedCopy
import me.rerere.rikkahub.service.MessageQueueState

// ========== Request DTOs ==========

@Serializable
data class SendMessageRequest(
    val parts: List<UIMessagePart>,
    val modeInjectionIds: List<String>? = null,
    val lorebookIds: List<String>? = null,
    /**
     * A new chat only: the assistant this browser has picked (the phone's own pick is not changed).
     * Ignored for a chat that already has messages.
     */
    val assistantId: String? = null,
    /** The model this browser picked for the chat before its first message (see [UpdateConversationModelRequest]). */
    val chatModelId: String? = null,
    /** Crew chats: the member this message answers (its id), as the phone's reply bar sets it. */
    val replyTo: String? = null,
    /** Crew chats: only [replyTo] sees this message and its answer (the phone's whisper). */
    val whisper: Boolean = false,
    /** Crew chats: "Hear X out": [replyTo] makes its case first, then each other member answers it. */
    val hearOut: Boolean = false,
)

/** A note typed while a reply runs: it goes into the running task, as the phone's steer arrow does. */
@Serializable
data class SteerRequest(
    val text: String,
)

/** The model for this chat only; the assistant's default for every other chat stays. */
@Serializable
data class UpdateConversationModelRequest(
    val modelId: String,
)

@Serializable
data class RegenerateRequest(
    val messageId: String
)

@Serializable
data class ToolApprovalRequest(
    val toolCallId: String,
    val approved: Boolean,
    val reason: String = "",
    val answer: String? = null,
    /**
     * Approval scope. "once" (default) approves only this specific call; "chat" grants
     * "Allow for this chat" (in-memory until /new); "always" grants the persistent
     * "Always Allow" written to DataStore. Required when [approved] is true and
     * [toolName] is provided.
     */
    val scope: String? = null,
    /** Tool name — required when [scope] != "once" so the persistent grant can key by name. */
    val toolName: String? = null,
)

@Serializable
data class EditMessageRequest(
    val parts: List<UIMessagePart>
)

@Serializable
data class ForkConversationRequest(
    val messageId: String
)

@Serializable
data class SelectMessageNodeRequest(
    val selectIndex: Int
)

/** Star ([favorite] true) or unstar a message, as the app's "Add favorite" / "Remove favorite". */
@Serializable
data class SetFavoriteRequest(
    val favorite: Boolean,
)

@Serializable
data class MoveConversationRequest(
    val assistantId: String
)

@Serializable
data class UpdateConversationTitleRequest(
    val title: String
)

@Serializable
data class UpdateConversationInjectionsRequest(
    val modeInjectionIds: List<String>,
    val lorebookIds: List<String>,
)

@Serializable
data class CreateFolderRequest(
    val name: String,
    /** The assistant this browser has picked; null = the phone's current one. */
    val assistantId: String? = null,
)

@Serializable
data class RenameFolderRequest(
    val name: String
)

@Serializable
data class MoveConversationToFolderRequest(
    // null 表示移出文件夹（未归类）
    val folderId: String? = null
)

@Serializable
data class UpdateAssistantRequest(
    val assistantId: String
)

@Serializable
data class UpdateAssistantModelRequest(
    val assistantId: String,
    val modelId: String,
)

@Serializable
data class UpdateAssistantReasoningLevelRequest(
    val assistantId: String,
    val reasoningLevel: ReasoningLevel,
)

@Serializable
data class UpdateAssistantMcpServersRequest(
    val assistantId: String,
    val mcpServerIds: List<String>,
)

@Serializable
data class UpdateAssistantInjectionsRequest(
    val assistantId: String,
    val modeInjectionIds: List<String>,
    val lorebookIds: List<String>,
    val quickMessageIds: List<String> = emptyList(),
)

@Serializable
data class UpdateSearchEnabledRequest(
    val assistantId: String,
    val enabled: Boolean,
)

@Serializable
data class UpdateSearchServiceRequest(
    val index: Int,
)

@Serializable
data class UpdateBuiltInToolRequest(
    val modelId: String,
    val tool: String,
    val enabled: Boolean,
)

@Serializable
data class UpdateFavoriteModelsRequest(
    val modelIds: List<String>,
)

@Serializable
data class WebAuthTokenRequest(
    val password: String,
)

/**
 * The short numeric code the phone displays for pairing, entered
 * in the browser instead of the shared access password.
 */
@Serializable
data class WebAuthPairRequest(
    val code: String,
)

// ========== Response DTOs ==========

@Serializable
data class ConversationListDto(
    val id: String,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val folderId: String? = null,
    val createAt: Long,
    val updateAt: Long,
    val isGenerating: Boolean = false,
    /** A crew chat (the phone lists them in their own Crew section). */
    val isCrew: Boolean = false,
)

@Serializable
data class FolderDto(
    val id: String,
    val assistantId: String,
    val name: String,
    val sortIndex: Int,
    val createAt: Long,
)

@Serializable
data class PagedResult<T>(
    val items: List<T>,
    val nextOffset: Int? = null,
    val hasMore: Boolean = nextOffset != null
)

@Serializable
data class UploadedFileDto(
    val id: Long,
    val url: String,
    val fileName: String,
    val mime: String,
    val size: Long
)

@Serializable
data class UploadFilesResponseDto(
    val files: List<UploadedFileDto>
)

@Serializable
data class ConversationDto(
    val id: String,
    val assistantId: String,
    val title: String,
    val messages: List<MessageNodeDto>,
    val chatSuggestions: List<String>,
    val isPinned: Boolean,
    val customSystemPrompt: String? = null,
    val modeInjectionIds: List<String> = emptyList(),
    val lorebookIds: List<String> = emptyList(),
    val workspaceCwd: String? = null,
    val folderId: String? = null,
    val createAt: Long,
    val updateAt: Long,
    val isGenerating: Boolean = false,
    /** The model picked for this chat only; null = the assistant's default. */
    val chatModelId: String? = null,
    /** Memory recall for this chat only; null = the assistant's setting. */
    val memoryEnabled: Boolean? = null,
    /** Messages waiting to be sent after the running reply, as the phone's queue panel shows them. */
    val queue: MessageQueueDto = MessageQueueDto(),
    /** Crew chats: the members (assistant ids); empty in a 1:1 chat. */
    val participants: List<String> = emptyList(),
    /** Crew chats: how the chat picks who answers ("mention", ...); "" = a 1:1 chat. */
    val roomMode: String = "",
    /** Crew chats: the lead. */
    val roomHostId: String? = null,
    /** Who the crew is and what it is doing ([CrewDto]); null for a chat with no crew. */
    val crew: CrewDto? = null,
)

@Serializable
data class MessageNodeDto(
    val id: String,
    val messages: List<MessageDto>,
    val selectIndex: Int,
    /** Starred in the app (the favorites list). */
    val isFavorite: Boolean = false,
)

/**
 * One message as the web companion reads it. `sentContext` (the context block a cloud turn sent)
 * is never part of it.
 */
@Serializable
data class MessageDto(
    val id: String,
    /** The role's name as sent: "USER", "ASSISTANT", "SYSTEM" or "TOOL". */
    val role: String,
    val parts: List<UIMessagePart>,
    val annotations: List<UIMessageAnnotation> = emptyList(),
    val createdAt: String,
    val finishedAt: String? = null,
    val modelId: String? = null,
    val usage: TokenUsage? = null,
    val translation: String? = null,
    /** Rooms: the assistant that wrote this turn; null = the chat's own assistant. */
    val speakerId: String? = null,
    /** Set when the app wrote this message itself (a job's task, a helper's brief...). */
    val appOrigin: String? = null,
    /** The research depth picked for this message ("research" | "deep"). */
    val researchDepth: String? = null,
    /** Why the turn was ended early (turn_budget, loop_guard, truncated, cancelled...); null = it finished. */
    val stopReason: String? = null,
    /** The provider's own end reason (length, max_tokens, content_filter...). */
    val finishReason: String? = null,
    /** One entry per model request of the turn that wrote this reply. */
    val stepUsages: List<StepUsage> = emptyList(),
    /** The chat does not show it ([hiddenInChat], the same rule as the phone). */
    val hiddenInChat: Boolean = false,
    /** Crew chats: a near-copy folded under the reply it repeats ([isFoldedCopy], the phone's rule). */
    val foldedCopy: Boolean = false,
    /** For each tool waiting for approval whose card offers a standing grant: which one. */
    val grantOffers: List<GrantOfferDto> = emptyList(),
    /**
     * What this message cost, priced as the phone prices it (the provider's own figure, else the
     * model's list prices); null when it cannot be priced.
     */
    val cost: CostDto? = null,
)

/** A price in USD; [estimated] when worked out from list prices rather than reported. */
@Serializable
data class CostDto(
    val usd: Double,
    val estimated: Boolean,
)

/**
 * The second Allow button the phone's approval card shows for a pending tool:
 * [scope] "chat" (Allow in this chat), "task" (a shell tool: for this task) or "host" ([host] for this task).
 */
@Serializable
data class GrantOfferDto(
    val toolCallId: String,
    val scope: String,
    val host: String? = null,
)

/** The chat's queue: messages to send after the running reply, and whether it waits for Resume. */
@Serializable
data class MessageQueueDto(
    val messages: List<QueuedMessageDto> = emptyList(),
    val paused: Boolean = false,
    /** A paused queue, or messages kept from before the app closed: only Resume sends them. */
    val waitsForResume: Boolean = false,
)

@Serializable
data class QueuedMessageDto(
    val id: String,
    val parts: List<UIMessagePart>,
    /** Kept from before the app closed: waits for Resume. */
    val restored: Boolean = false,
    /** Being edited on the phone. */
    val isEditing: Boolean = false,
)

@Serializable
data class ForkConversationResponse(
    val conversationId: String
)

@Serializable
data class MessageSearchResultDto(
    val nodeId: String,
    val messageId: String,
    val conversationId: String,
    val title: String,
    val updateAt: Long,
    val snippet: String,
)

@Serializable
data class WebAuthTokenResponse(
    val token: String,
    val expiresAt: Long,
)

/**
 * One connected browser, as shown in the phone's web-server
 * settings (name derived from its User-Agent) and used for per-device revocation.
 * [current] marks the session of the browser that asked, in the web UI's Devices list.
 */
@Serializable
data class WebSessionDto(
    val id: String,
    val name: String,
    val createdAt: Long,
    val lastSeenAt: Long,
    val current: Boolean,
)

/**
 * 428 body for destructive web actions: the browser polls
 * `GET /api/device-confirmations/{confirmationId}` until the phone approves or denies, then
 * replays the request with the single-use `X-Device-Confirmation` header.
 */
@Serializable
data class DeviceConfirmationRequiredResponse(
    val error: String,
    val code: Int,
    val confirmationId: String,
    val action: String,
)

// ========== Error Response ==========

@Serializable
data class ErrorResponse(
    val error: String,
    val code: Int
)

// ========== SSE Event DTOs ==========

@Serializable
data class ConversationSnapshotEvent(
    val type: String = "snapshot",
    val seq: Long,
    val conversation: ConversationDto,
    val serverTime: Long = System.currentTimeMillis()
)

@Serializable
data class ConversationNodeUpdateEvent(
    val type: String = "node_update",
    val seq: Long,
    val conversationId: String,
    val nodeId: String,
    val nodeIndex: Int,
    val node: MessageNodeDto,
    val updateAt: Long,
    val isGenerating: Boolean,
    val serverTime: Long = System.currentTimeMillis()
)

@Serializable
data class ErrorEvent(
    val type: String = "error",
    val message: String
)

@Serializable
data class ConversationListInvalidateEvent(
    val type: String = "invalidate",
    val assistantId: String,
    val timestamp: Long
)

@Serializable
data class FolderListEvent(
    val assistantId: String,
    val folders: List<FolderDto>,
)

// ========== Conversion Extensions ==========

fun Conversation.toListDto(isGenerating: Boolean = false) = ConversationListDto(
    id = id.toString(),
    assistantId = assistantId.toString(),
    title = title,
    isPinned = isPinned,
    folderId = folderId?.toString(),
    createAt = createAt.toEpochMilli(),
    updateAt = updateAt.toEpochMilli(),
    isGenerating = isGenerating,
    isCrew = roomMode.isRoom,
)

fun me.rerere.rikkahub.data.model.Folder.toDto() = FolderDto(
    id = id.toString(),
    assistantId = assistantId.toString(),
    name = name,
    sortIndex = sortIndex,
    createAt = createAt.toEpochMilli(),
)

fun Conversation.toDto(
    isGenerating: Boolean = false,
    queue: MessageQueueState? = null,
    /** The model a message names, to price it (see [webModelLookup]); none = only reported costs. */
    modelFor: (Uuid?) -> Model? = { null },
    /** The chat's crew ([webCrew]); null = none. */
    crew: CrewDto? = null,
) = ConversationDto(
    id = id.toString(),
    assistantId = assistantId.toString(),
    title = title,
    messages = messageNodes.map { it.toDto(modelFor) },
    chatSuggestions = chatSuggestions,
    isPinned = isPinned,
    customSystemPrompt = customSystemPrompt,
    modeInjectionIds = modeInjectionIds.map { it.toString() },
    lorebookIds = lorebookIds.map { it.toString() },
    workspaceCwd = workspaceCwd,
    folderId = folderId?.toString(),
    createAt = createAt.toEpochMilli(),
    updateAt = updateAt.toEpochMilli(),
    isGenerating = isGenerating,
    chatModelId = chatModelId?.toString(),
    memoryEnabled = memoryEnabled,
    queue = queue?.toDto() ?: MessageQueueDto(),
    participants = participants.map { it.toString() },
    roomMode = roomMode.wire,
    roomHostId = roomHostId?.toString(),
    crew = crew,
)

fun MessageNode.toDto(modelFor: (Uuid?) -> Model? = { null }) = MessageNodeDto(
    id = id.toString(),
    messages = messages.map { it.toDto(modelFor) },
    selectIndex = selectIndex,
    isFavorite = isFavorite,
)

fun UIMessage.toDto(modelFor: (Uuid?) -> Model? = { null }) = MessageDto(
    id = id.toString(),
    role = role.name,
    parts = parts,
    annotations = annotations,
    createdAt = createdAt.toString(),
    finishedAt = finishedAt?.toString(),
    modelId = modelId?.toString(),
    usage = usage,
    translation = translation,
    speakerId = speakerId?.toString(),
    appOrigin = appOrigin,
    researchDepth = researchDepth,
    stopReason = stopReason,
    finishReason = finishReason,
    stepUsages = stepUsages,
    hiddenInChat = hiddenInChat(),
    foldedCopy = isFoldedCopy(),
    grantOffers = parts.filterIsInstance<UIMessagePart.Tool>()
        .filter { it.isPending }
        .mapNotNull { tool -> ToolApprovalDefaults.grantOffer(tool)?.toDto(tool.toolCallId) },
    cost = usage?.let { usageCost(it, modelFor(modelId)) }?.let { CostDto(usd = it.usd, estimated = it.estimated) },
)

/** Finds a message's model by id in one lookup per message (the stream prices every chunk). */
fun Settings.webModelLookup(): (Uuid?) -> Model? {
    val byId = providers.flatMap { it.models }.associateBy { it.id }
    return { id -> id?.let(byId::get) }
}

fun ToolApprovalDefaults.GrantOffer.toDto(toolCallId: String) = GrantOfferDto(
    toolCallId = toolCallId,
    scope = scope.name.lowercase(),
    host = host,
)

fun MessageQueueState.toDto() = MessageQueueDto(
    messages = messages.map { queued ->
        QueuedMessageDto(
            id = queued.id.toString(),
            parts = queued.parts,
            restored = queued.restored,
            isEditing = queued.isEditing,
        )
    },
    paused = paused,
    waitsForResume = waitsForResume,
)
