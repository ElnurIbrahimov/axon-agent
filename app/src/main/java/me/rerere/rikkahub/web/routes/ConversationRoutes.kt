package me.rerere.rikkahub.web.routes

import io.ktor.http.HttpStatusCode
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.ChatBinReason
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.repository.ChatBinNote
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.isCrewMember
import me.rerere.rikkahub.data.model.movedToAssistant
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.web.WEB_API_BODY_LIMIT_BYTES
import me.rerere.rikkahub.web.WebStreamGuard
import me.rerere.rikkahub.web.streamWhileSignedIn
import me.rerere.rikkahub.web.receiveBoundedJson
import me.rerere.rikkahub.web.requireDeviceConfirmation
import me.rerere.rikkahub.service.chat.pendingToolForGrant
import me.rerere.rikkahub.service.chat.WebCompanionTurns
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.web.dto.ConversationDto
import me.rerere.rikkahub.web.dto.ConversationNodeUpdateEvent
import me.rerere.rikkahub.web.dto.ConversationSnapshotEvent
import me.rerere.rikkahub.web.dto.EditMessageRequest
import me.rerere.rikkahub.web.dto.ErrorEvent
import me.rerere.rikkahub.web.dto.ForkConversationRequest
import me.rerere.rikkahub.web.dto.ForkConversationResponse
import me.rerere.rikkahub.web.dto.MoveConversationRequest
import me.rerere.rikkahub.web.dto.MoveConversationToFolderRequest
import me.rerere.rikkahub.web.dto.PagedResult
import me.rerere.rikkahub.web.dto.RegenerateRequest
import me.rerere.rikkahub.web.dto.SelectMessageNodeRequest
import me.rerere.rikkahub.web.dto.SendMessageRequest
import me.rerere.rikkahub.web.dto.SetFavoriteRequest
import me.rerere.rikkahub.web.dto.SteerRequest
import me.rerere.rikkahub.web.dto.UpdateConversationModelRequest
import me.rerere.rikkahub.web.dto.ToolApprovalRequest
import me.rerere.rikkahub.web.dto.MessageSearchResultDto
import me.rerere.rikkahub.web.dto.UpdateConversationInjectionsRequest
import me.rerere.rikkahub.web.dto.UpdateConversationTitleRequest
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.dto.toListDto
import me.rerere.rikkahub.web.dto.webCrew
import me.rerere.rikkahub.web.dto.webModelLookup
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

fun Route.conversationRoutes(
    chatService: ChatService,
    conversationRepo: ConversationRepository,
    folderRepo: FolderRepository,
    settingsStore: SettingsStore,
    context: android.content.Context,
    /** Ends a live stream once the browser that opened it is signed out. */
    streamGuard: WebStreamGuard,
    /** Crew: the board a running crew task's card lists. */
    roomTaskStore: me.rerere.rikkahub.room.RoomTaskStore,
) {
    // A locked chat opens only behind the phone's fingerprint or screen lock. The web token is
    // not that, so every web surface treats a locked chat as absent: hidden from lists and
    // search, and not found by id (read or write).
    suspend fun lockedIds(): Set<String> = settingsStore.settingsFlowRaw.first().lockedChatIds.toSet()

    suspend fun requireNotLocked(id: Uuid) {
        if (id.toString() in lockedIds()) throw NotFoundException("Conversation not found")
    }

    // An incognito chat is absent from the web (GET /{id} and the stream read it as not found).
    suspend fun requireNotIncognito(id: Uuid) {
        if (incognitoForWeb(chatService.peekConversationState(id), conversationRepo.getConversationById(id))) {
            throw NotFoundException("Conversation not found")
        }
    }

    // The settings a decision may rest on: right after a restart the flow still holds the
    // placeholder, whose assistants and models are not his.
    suspend fun currentSettings() = me.rerere.rikkahub.data.datastore.loadedSettings(settingsStore.settingsFlow)

    // Crew: who is in the chat and what its crew task is doing (faces and board rows, never a
    // member's prompt or settings).
    suspend fun crewOf(conversation: Conversation, settings: me.rerere.rikkahub.data.datastore.Settings) = webCrew(
        conversation,
        settings,
        if (conversation.roomConfig.teamTask?.active == true) roomTaskStore.board(conversation.id.toString()).first() else emptyList(),
    )

    // A helper's own chat is its log, read-only in the app (isSubAgentLogChat): a message sent there
    // would run as an ordinary turn of the assistant the helper ran as, on the helper's model, with
    // that assistant's request headers (a seat sharing its lead's memory ran as the lead).
    suspend fun requireNotSubAgentLog(id: Uuid) {
        val title = chatService.peekConversationState(id)?.title ?: conversationRepo.getConversationShell(id)?.title.orEmpty()
        val running = if (me.rerere.rikkahub.subagent.SubAgentChildren.isChild(id)) listOf(id.toString()) else emptyList()
        if (me.rerere.rikkahub.ui.components.subagent.isSubAgentLogChat(id.toString(), title, running)) {
            throw me.rerere.rikkahub.web.ConflictException("A helper's chat is read-only")
        }
    }

    route("/conversations") {
        // GET /api/conversations?assistantId= - List conversations of the browser's assistant
        get {
            val settings = settingsStore.settingsFlowRaw.first()
            val assistantId = webAssistantScope(settings, call.request.queryParameters["assistantId"])
            val generationJobs = chatService.getConversationJobs().first()
            val conversations = conversationRepo
                .getConversationsOfAssistant(assistantId)
                .first()
                // Incognito conversations are hidden from every web read
                // surface (the browser is a separate surface; the app still lists them).
                .filter { !it.isEphemeral }
                .filter { it.id.toString() !in settings.lockedChatIds }
                .map { conversation ->
                    conversation.toListDto(isGenerating = generationJobs[conversation.id] != null)
                }
            call.respond(conversations)
        }

        // GET /api/conversations/paged?offset=0&limit=20&query=foo&folderId=none|<uuid>&assistantId=<uuid>
        // folderId: absent = all conversations, "none" = unfiled only, <uuid> = that folder
        // assistantId: the browser's pick; absent = the phone's current assistant
        get("/paged") {
            val settings = settingsStore.settingsFlowRaw.first()
            val assistantId = webAssistantScope(settings, call.request.queryParameters["assistantId"])
            val offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 20
            val query = call.request.queryParameters["query"]?.trim().orEmpty()
            val folderParam = call.request.queryParameters["folderId"]?.trim()

            if (offset < 0) {
                throw BadRequestException("offset must be >= 0")
            }
            if (limit !in 1..100) {
                throw BadRequestException("limit must be in 1..100")
            }

            val page = when {
                // Search ignores folder filter (searches across all conversations of the assistant)
                query.isNotBlank() -> conversationRepo.searchConversationsOfAssistantPage(
                    assistantId = assistantId,
                    titleKeyword = query,
                    offset = offset,
                    limit = limit
                )

                folderParam == null -> conversationRepo.getConversationsOfAssistantPage(
                    assistantId = assistantId,
                    offset = offset,
                    limit = limit
                )

                folderParam.isEmpty() || folderParam == "none" ->
                    conversationRepo.getUnfiledConversationsOfAssistantPage(
                        assistantId = assistantId,
                        offset = offset,
                        limit = limit
                    )

                else -> conversationRepo.getConversationsOfFolderPage(
                    folderId = folderParam.toUuid("folderId"),
                    offset = offset,
                    limit = limit
                )
            }
            val generationJobs = chatService.getConversationJobs().first()
            val unfiled = query.isBlank() && folderParam != null && (folderParam.isEmpty() || folderParam == "none")

            call.respond(
                PagedResult(
                    // Incognito hidden (a page may under-fill; nextOffset
                    // pagination is unaffected).
                    items = page.items.filter { !it.isEphemeral }
                        .filter { it.id.toString() !in settings.lockedChatIds }
                        // Unfiled: crew chats have their own section, as in the phone's side panel.
                        .filter { !(unfiled && it.roomMode.isRoom) }
                        .map { conversation ->
                        conversation.toListDto(isGenerating = generationJobs[conversation.id] != null)
                    },
                    nextOffset = page.nextOffset
                )
            )
        }

        // GET /api/conversations/search?query=foo - Full-text search messages
        get("/search") {
            val query = call.request.queryParameters["query"]?.trim().orEmpty()
            if (query.isBlank()) {
                call.respond(emptyList<MessageSearchResultDto>())
                return@get
            }
            // Assistant-scoped search, matching the sidebar list
            // (which uses the browser's assistant). This used to be assistant-global: the
            // browser search box reached conversations belonging to OTHER assistants, which
            // the list surface never shows. FTS/semantic search already exclude incognito.
            val settings = settingsStore.settingsFlowRaw.first()
            val assistantId = webAssistantScope(settings, call.request.queryParameters["assistantId"])
            val results = conversationRepo.searchMessages(query, assistantId = assistantId)
                .filter { it.conversationId.toString() !in settings.lockedChatIds }
            call.respond(results.map { result ->
                MessageSearchResultDto(
                    nodeId = result.nodeId,
                    messageId = result.messageId,
                    conversationId = result.conversationId,
                    title = result.title,
                    updateAt = result.updateAt.toEpochMilli(),
                    snippet = result.snippet,
                )
            })
        }

        // GET /api/conversations/crew - Crew chats across assistants (the phone's Crew section)
        get("/crew") {
            val settings = settingsStore.settingsFlowRaw.first()
            val generationJobs = chatService.getConversationJobs().first()
            // The phone's query: unfiled crew chats of every assistant, no asides, no incognito.
            val crewChats = conversationRepo.observeRooms().first()
                .filter { it.id.toString() !in settings.lockedChatIds }
                .map { it.toListDto(isGenerating = generationJobs[it.id] != null) }
            call.respond(crewChats)
        }

        // GET /api/conversations/{id} - Get single conversation
        get("/{id}") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            val conversation = conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")
            // Direct fetch of an incognito conversation reads as not-found
            // on the web surface, mirroring the list/paged hides.
            if (conversation.isEphemeral) throw NotFoundException("Conversation not found")

            val isGenerating = chatService.getGenerationJobStateFlow(uuid).first() != null
            val settings = currentSettings()
            call.respond(conversation.toDto(isGenerating, chatService.queueState(uuid), settings.webModelLookup(), crewOf(conversation, settings)))
        }

        // GET /api/conversations/{id}/messages/{messageId}/memories - what a reply's memory chip opens
        get("/{id}/messages/{messageId}/memories") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            requireNotIncognito(uuid)
            val messageId = call.parameters["messageId"].toUuid("messageId")
            val memories = org.koin.core.context.GlobalContext.get()
                .get<me.rerere.rikkahub.data.repository.MemoryRepository>()
            // The live chat first: a reply still being written is not saved yet.
            call.respond(
                webRecalledMemories(
                    live = chatService.peekConversationState(uuid),
                    stored = { conversationRepo.getConversationById(uuid) },
                    memoriesById = memories::getByIds,
                    messageId = messageId,
                ),
            )
        }

        // GET /api/conversations/{id}/child-cost - what the chat's sub-agents spent (the phone adds it to the chat's cost)
        get("/{id}/child-cost") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            requireNotIncognito(uuid)
            val ledger = org.koin.core.context.GlobalContext.get()
                .get<me.rerere.rikkahub.data.agentrun.AgentRunRepository>()
            val live = me.rerere.rikkahub.subagent.SubAgentLive.members.value.values
            call.respond(webChildCost(uuid, ledger, conversationRepo, live, currentSettings().webModelLookup()))
        }

        // DELETE /api/conversations/{id} - Delete conversation
        delete("/{id}") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            val conversation = conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")

            // Destructive: the phone must confirm.
            if (!call.requireDeviceConfirmation(
                    context = context,
                    action = "Delete conversation",
                    detail = conversation.title.ifBlank { uuid.toString() },
                    // Bound to this conversation: one approval used to delete any chat with the same title.
                    key = uuid.toString(),
                )
            ) return@delete

            // Deleted from his own web page: it waits in "Recently deleted" like a delete on the phone.
            val assistantName = settingsStore.settingsFlowRaw.first().getAssistantById(conversation.assistantId)?.name.orEmpty()
            chatService.deleteConversation(conversation, ChatBinNote(ChatBinReason.DELETED, assistantName))
            call.respond(HttpStatusCode.NoContent)
        }

        // POST /api/conversations/{id}/pin - Toggle pinned status
        post("/{id}/pin") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            val conversation = conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")

            // Live-first decision + session-synced column write: a whole-row
            // save from this stale read could revert fields the stream persisted later.
            val currentPinned = chatService.peekConversationState(uuid)?.isPinned
                ?: conversation.isPinned
            chatService.setConversationPinned(uuid, !currentPinned)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/regenerate-title - Regenerate conversation title
        post("/{id}/regenerate-title") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            val conversation = conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")

            chatService.generateTitle(uuid, conversation, force = true)
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/title - Update conversation title
        post("/{id}/title") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            val request = call.receiveBoundedJson<UpdateConversationTitleRequest>(WEB_API_BODY_LIMIT_BYTES)
            val title = request.title.trim()

            if (title.isEmpty()) {
                throw BadRequestException("Title must not be blank")
            }

            conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")

            // Field-targeted title write (syncs the live session + FTS index);
            // a whole-row save from this stale read could revert streaming-persisted fields.
            chatService.renameConversation(uuid, title)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/injections - Update conversation-scoped prompt injections
        post("/{id}/injections") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            val request = call.receiveBoundedJson<UpdateConversationInjectionsRequest>(WEB_API_BODY_LIMIT_BYTES)
            conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")

            chatService.initializeConversation(uuid)
            val conversation = chatService.getConversationFlow(uuid).first()
            val settings = settingsStore.settingsFlowRaw.first()
            val assistant = settings.assistants.firstOrNull { it.id == conversation.assistantId }
                ?: throw NotFoundException("Assistant not found")
            if (!assistant.allowConversationPromptInjection) {
                throw BadRequestException("Conversation prompt injection is not enabled for this assistant")
            }

            val (modeInjectionIds, lorebookIds) = validateConversationInjectionIds(
                settings = settings,
                modeInjectionIds = request.modeInjectionIds,
                lorebookIds = request.lorebookIds,
            )
            val updatedConversation = conversation.copy(
                modeInjectionIds = modeInjectionIds,
                lorebookIds = lorebookIds,
            )
            chatService.saveConversation(uuid, updatedConversation)

            val isGenerating = chatService.getGenerationJobStateFlow(uuid).first() != null
            call.respond(
                HttpStatusCode.OK,
                updatedConversation.toDto(isGenerating, chatService.queueState(uuid), settings.webModelLookup(), crewOf(updatedConversation, settings)),
            )
        }

        // POST /api/conversations/{id}/move - Move conversation to another assistant
        post("/{id}/move") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            val request = call.receiveBoundedJson<MoveConversationRequest>(WEB_API_BODY_LIMIT_BYTES)
            val targetAssistantId = request.assistantId.toUuid("assistant id")

            val settings = settingsStore.settingsFlowRaw.first()
            // A crew member is a hidden assistant: no chat moves to one.
            if (settings.assistants.none { it.id == targetAssistantId && !it.isCrewMember() }) {
                throw BadRequestException("Assistant not found")
            }

            val conversation = conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")

            // Refused while a turn runs in the chat, as on the phone (see ChatService.isGenerating):
            // the turn would write the old assistant's context blocks back. 409 so the client can
            // retry after Stop.
            if (chatService.isGenerating(uuid)) {
                call.respond(
                    HttpStatusCode.Conflict,
                    mapOf("error" to "generation_in_progress"),
                )
                return@post
            }

            // Same rationale as ChatVM.moveConversationToAssistant — drop ChatScope grants
            // because they were authorised under the previous assistant's behaviour.
            me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.clearChat(uuid)
            // The old assistant's context blocks go too (see movedToAssistant).
            chatService.saveConversation(uuid, conversation.movedToAssistant(targetAssistantId))
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/folder - Move conversation to a folder (null = unfiled)
        post("/{id}/folder") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            val request = call.receiveBoundedJson<MoveConversationToFolderRequest>(WEB_API_BODY_LIMIT_BYTES)

            val conversation = conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")

            val targetFolderId = request.folderId?.takeIf { it.isNotBlank() }?.toUuid("folder id")
            if (targetFolderId != null) {
                val folder = folderRepo.getFolderById(targetFolderId)
                    ?: throw NotFoundException("Folder not found")
                if (folder.assistantId != conversation.assistantId) {
                    throw BadRequestException("Folder belongs to another assistant")
                }
            }

            chatService.moveConversationToFolder(uuid, targetFolderId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/messages - Send a message
        post("/{id}/messages") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            requireNotSubAgentLog(uuid)
            val request = call.receiveBoundedJson<SendMessageRequest>(WEB_API_BODY_LIMIT_BYTES)
            val parts = sanitizeWebMessageParts(request.parts, editedFrom = null, filesDir = context.filesDir)
                ?: throw BadRequestException("message parts must be text or this app's uploads")
            val settings = currentSettings()
            // A new chat starts under the browser's assistant, with the model picked for it there.
            val newChatAssistant = request.assistantId?.let { webAssistantScope(settings, it) }
            val chatModel = request.chatModelId?.let { webChatModelId(settings, it) }
            // Crew chats: a reply to one member, a whisper only that member sees, or "Hear X out". The
            // live session's members are read when it is loaded; the stored row otherwise.
            val replyTo = if (request.replyTo == null && !request.whisper && !request.hearOut) {
                null
            } else {
                val crewChat = chatService.peekConversationState(uuid)?.takeIf { it.roomMode.isRoom } ?: conversationRepo.getConversationById(uuid)
                webCrewSend(crewChat, request.replyTo, request.whisper, request.hearOut)
            }

            chatService.initializeConversation(uuid, newChatAssistantId = newChatAssistant)
            applyInitialConversationInjections(
                chatService = chatService,
                settingsStore = settingsStore,
                conversationId = uuid,
                modeInjectionIds = request.modeInjectionIds,
                lorebookIds = request.lorebookIds,
            )
            if (chatModel != null) chatService.updateConversationState(uuid) { it.copy(chatModelId = chatModel) }
            // A turn the browser starts does not get his YOLO, also when it waits in the queue.
            WebCompanionTurns.mark(uuid)
            chatService.sendMessage(uuid, parts, answer = true, webTurn = true, replyTo = replyTo, whisper = request.whisper, hearOut = request.hearOut)

            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/messages/{messageId}/edit - Edit a message as a new branch version
        post("/{id}/messages/{messageId}/edit") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            val messageId = call.parameters["messageId"].toUuid("message id")
            val request = call.receiveBoundedJson<EditMessageRequest>(WEB_API_BODY_LIMIT_BYTES)

            chatService.initializeConversation(uuid)
            chatService.ensureHydrated(uuid)
            val before = chatService.peekConversationState(uuid)
            val original = before
                ?.getMessageNodeByMessageId(messageId)
                ?.messages
                ?.firstOrNull { it.id == messageId }
                ?.parts
                .orEmpty()
            val parts = sanitizeWebMessageParts(request.parts, editedFrom = original, filesDir = context.filesDir)
                ?: throw BadRequestException("an edit may keep the message's own parts and add text or uploads")
            // Read before the edit, as the app does (ChatVM.handleMessageEdit): correcting a reply
            // is the whole edit, and regenerating it threw the correction away.
            val editsReply = editsAssistantReply(before, messageId)
            WebCompanionTurns.mark(uuid)
            chatService.editMessage(uuid, messageId, parts)
            // A question edit is an edit-and-resend: rewind to the selected
            // variant and generate the reply, matching the in-app composer.
            if (!editsReply) {
                chatService.peekConversationState(uuid)
                    ?.getMessageNodeByMessageId(messageId)
                    ?.currentMessage
                    ?.let { chatService.regenerateAtMessage(uuid, it) }
            }

            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/fork - Create a forked conversation up to message
        post("/{id}/fork") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            val request = call.receiveBoundedJson<ForkConversationRequest>(WEB_API_BODY_LIMIT_BYTES)
            val messageId = request.messageId.toUuid("message id")

            chatService.initializeConversation(uuid)
            val fork = chatService.forkConversationAtMessage(uuid, messageId)

            call.respond(HttpStatusCode.Created, ForkConversationResponse(conversationId = fork.id.toString()))
        }

        // DELETE /api/conversations/{id}/messages/{messageId} - Delete a message
        delete("/{id}/messages/{messageId}") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            val messageId = call.parameters["messageId"].toUuid("message id")

            chatService.initializeConversation(uuid)
            // Refuse while a generation is in flight: mid-stream the
            // generation writes back every message it holds, so a deleted reply would come
            // back (the in-app path never deletes mid-generation either). 409 so
            // the client can retry after Stop.
            if (chatService.getGenerationJobStateFlow(uuid).first() != null) {
                call.respond(
                    HttpStatusCode.Conflict,
                    mapOf("error" to "generation_in_progress"),
                )
                return@delete
            }
            chatService.deleteMessage(uuid, messageId)

            call.respond(HttpStatusCode.OK, mapOf("status" to "deleted"))
        }

        // POST /api/conversations/{id}/nodes/{nodeId}/select - Switch branch selection for a message node
        post("/{id}/nodes/{nodeId}/select") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            val nodeId = call.parameters["nodeId"].toUuid("node id")
            val request = call.receiveBoundedJson<SelectMessageNodeRequest>(WEB_API_BODY_LIMIT_BYTES)

            chatService.initializeConversation(uuid)
            chatService.selectMessageNode(uuid, nodeId, request.selectIndex)

            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/nodes/{nodeId}/favorite - Star or unstar a message
        post("/{id}/nodes/{nodeId}/favorite") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            requireNotIncognito(uuid)
            val nodeId = call.parameters["nodeId"].toUuid("node id")
            val request = call.receiveBoundedJson<SetFavoriteRequest>(WEB_API_BODY_LIMIT_BYTES)

            chatService.initializeConversation(uuid)
            chatService.ensureHydrated(uuid)
            val conversation = chatService.getConversationFlow(uuid).value
            val node = conversation.messageNodes.firstOrNull { it.id == nodeId }
                ?: throw NotFoundException("Message not found")
            val favorites = org.koin.core.context.GlobalContext.get()
                .get<me.rerere.rikkahub.data.repository.FavoriteRepository>()
            me.rerere.rikkahub.data.favorite.setNodeFavorite(favorites, chatService, uuid, conversation.title, node, request.favorite)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/regenerate - Regenerate message
        post("/{id}/regenerate") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            val request = call.receiveBoundedJson<RegenerateRequest>(WEB_API_BODY_LIMIT_BYTES)
            val messageId = request.messageId.toUuid("message id")

            val message = webRegenerateTarget(chatService, uuid, messageId)
                ?: throw NotFoundException("Message not found")

            WebCompanionTurns.mark(uuid)
            chatService.regenerateAtMessage(uuid, message)
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/stop - Stop generation
        post("/{id}/stop") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            chatService.stopGeneration(uuid)
            call.respond(HttpStatusCode.OK, mapOf("status" to "stopped"))
        }

        // POST /api/conversations/{id}/steer - A note into the running reply (sent as a message when none runs)
        post("/{id}/steer") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            requireNotIncognito(uuid)
            val request = call.receiveBoundedJson<SteerRequest>(WEB_API_BODY_LIMIT_BYTES)
            val text = request.text.trim()
            if (text.isEmpty()) throw BadRequestException("text must not be blank")

            chatService.initializeConversation(uuid)
            chatService.ensureHydrated(uuid)
            val outcome = webSteer(chatService, uuid, text)
            call.respond(HttpStatusCode.Accepted, mapOf("status" to outcome))
        }

        // POST /api/conversations/{id}/model - The model for this chat only
        post("/{id}/model") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            requireNotIncognito(uuid)
            val request = call.receiveBoundedJson<UpdateConversationModelRequest>(WEB_API_BODY_LIMIT_BYTES)
            val modelId = webChatModelId(currentSettings(), request.modelId)
            conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")

            chatService.initializeConversation(uuid)
            chatService.ensureHydrated(uuid)
            // The phone's picker does the same (ChatVM.setChatModel): this chat, not the assistant.
            chatService.updateConversationState(uuid) { it.copy(chatModelId = modelId) }
            chatService.saveLiveState(uuid)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // DELETE /api/conversations/{id}/queue/{queuedId} - Take back a message waiting to be sent
        delete("/{id}/queue/{queuedId}") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            val queuedId = call.parameters["queuedId"].toUuid("queued message id")
            chatService.removeQueuedMessage(uuid, queuedId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "removed"))
        }

        // POST /api/conversations/{id}/queue/resume - Send what waits in a paused queue
        post("/{id}/queue/resume") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            // The turn it starts is the browser's.
            WebCompanionTurns.mark(uuid)
            chatService.resumeMessageQueue(uuid)
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/tool-approval - Handle tool approval
        post("/{id}/tool-approval") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireNotLocked(it) }
            val request = call.receiveBoundedJson<ToolApprovalRequest>(WEB_API_BODY_LIMIT_BYTES)
            // Load the conversation first: an evicted session is an empty placeholder, and the
            // gate below must judge the tool that is really pending, not an empty list.
            chatService.ensureHydrated(uuid)
            // The browser's toolName is untrusted: the phone prompt and the grant name the tool that
            // is actually pending in this conversation.
            val pendingTool = pendingToolForGrant(
                chatService.getConversationFlow(uuid).value.currentMessages.flatMap { it.getTools() },
                request.toolCallId,
            )
            val pendingToolName = pendingTool?.toolName
            // A web token alone must not be able to approve a shell command or an SMS: every
            // approval of a tool that could not run unattended needs one tap on the phone. Deny
            // and ask_user answers stay frictionless.
            // The phone confirmation shows one line. A shell call longer than that (or with a working
            // folder, a background run, a host) must be read whole, so it is approved in the app.
            if (request.approved && pendingTool != null &&
                !me.rerere.rikkahub.data.ai.tools.ShellApprovalText.approvableOutsideApp(pendingTool.toolName, pendingTool.input)
            ) {
                call.respond(HttpStatusCode.Conflict, mapOf("error" to "approve_in_app"))
                return@post
            }
            when (webApprovalGate(request.approved, request.answer, request.scope, pendingToolName)) {
                WebApprovalGate.NOT_PENDING -> {
                    call.respond(HttpStatusCode.Conflict, mapOf("error" to "not_pending"))
                    return@post
                }
                WebApprovalGate.PHONE ->
                    if (!call.requireDeviceConfirmation(
                            context,
                            "Approve tool from the web",
                            pendingTool?.let(::webApprovalDetail).orEmpty(),
                        )
                    ) {
                        return@post
                    }
                WebApprovalGate.PROCEED -> Unit
            }
            // Resolve the scope string to the enum. Default "once" preserves backwards
            // compatibility with web clients that don't know about the broader scopes.
            val scope = when (request.scope?.lowercase()) {
                // "always" is a standing grant; the web API has
                // no device-side confirmation for it, so it is refused rather than silently
                // downgraded to once (which would mislead the browser about what it approved).
                "always" -> throw BadRequestException("scope=always is not available over the web API")
                // "chat" is a standing grant too: it re-arms the same
                // tool for the rest of the conversation, so approving it from a browser silently
                // widens what the agent may do without asking. The phone confirms the standing
                // part; `once` stays frictionless, because it approves the single call the user
                // is looking at and expires with it.
                "chat" -> {
                    // Only where the phone's card offers one: the browser may not ask the phone to
                    // confirm a grant the app never offers for this call.
                    if (webChatGrantRefused(pendingTool)) {
                        call.respond(HttpStatusCode.Conflict, mapOf("error" to "no_chat_grant"))
                        return@post
                    }
                    if (!call.requireDeviceConfirmation(
                            context,
                            "Allow tool for this chat",
                            pendingTool?.let(::webApprovalDetail) ?: request.toolName ?: uuid.toString(),
                        )
                    ) {
                        return@post
                    }
                    me.rerere.rikkahub.service.ChatService.ApprovalScope.ChatScope
                }
                else -> me.rerere.rikkahub.service.ChatService.ApprovalScope.Once
            }
            // The answer resumes the turn: the rest of it runs without his YOLO.
            WebCompanionTurns.mark(uuid)
            chatService.handleToolApproval(
                conversationId = uuid,
                toolCallId = request.toolCallId,
                approved = request.approved,
                reason = request.reason,
                answer = request.answer,
                scope = scope,
                toolName = request.toolName,
            )
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // SSE /api/conversations/{id}/stream - Stream conversation updates
        sse("/{id}/stream") {
            val id = call.parameters["id"] ?: return@sse
            val uuid = runCatching { Uuid.parse(id) }
                .onFailure { android.util.Log.d("ConversationRoutes", "stream id '$id' is not a uuid") }
                .getOrNull() ?: return@sse
            // A locked or incognito chat streams nothing to the web (same rule as GET /{id}).
            if (uuid.toString() in lockedIds()) return@sse
            if (conversationRepo.getConversationById(uuid)?.isEphemeral == true) return@sse

            chatService.initializeConversation(uuid)
            chatService.addConversationReference(uuid)

            heartbeat {
                period = CONVERSATION_STREAM_HEARTBEAT
            }

            try {
                // The browser's sign-in is checked again on every heartbeat: revoking it (or every
                // browser, or changing the password) ends this stream.
                streamWhileSignedIn(streamGuard, CONVERSATION_STREAM_HEARTBEAT) {
                    var sequence = 0L
                    var previousDto: ConversationDto? = null

                    val knownErrorIds = chatService.errors.value.map { it.id }.toMutableSet()

                    val conversationFlow = chatService.getConversationFlow(uuid)
                    val conversationEvents = combine(
                        conversationFlow,
                        chatService
                            .getGenerationJobStateFlow(uuid)
                            .map { it != null }
                            .distinctUntilChanged(),
                        // What waits to be sent after the reply, as the phone's queue panel shows it.
                        chatService.getMessageQueueFlow(uuid),
                        // Crew: a running task's board, read when it changes, never once per chunk.
                        webCrewBoardFlow(conversationFlow, roomTaskStore, uuid),
                    ) { conversation, isGenerating, queue, board -> ConversationStreamState(conversation, isGenerating, queue, board) }
                        // About ten updates a second: every streamed chunk was a send of its own. The
                        // DTO is built after the pause, for the newest state only.
                        .throttleLatest(CONVERSATION_STREAM_MIN_INTERVAL)
                        .map { state ->
                            val settings = currentSettings()
                            ConversationStreamPayload.Conversation(
                                state.conversation.toDto(
                                    state.isGenerating,
                                    state.queue,
                                    settings.webModelLookup(),
                                    webCrew(state.conversation, settings, state.board),
                                ),
                            )
                        }

                    val errorEvents = chatService.errors.map { errors ->
                        errors
                            .asSequence()
                            .filter { it.conversationId == uuid && knownErrorIds.add(it.id) }
                            .map { chatError ->
                                chatError.error.message?.takeIf { it.isNotBlank() }
                                    ?: chatError.error.toString()
                            }
                            .toList()
                    }.map { events ->
                        ConversationStreamPayload.BatchErrors(events)
                    }

                    merge(conversationEvents, errorEvents).collect { payload ->
                        when (payload) {
                            is ConversationStreamPayload.Conversation -> {
                                val currentDto = payload.value
                                val events = conversationStreamEvents(sequence + 1, previousDto, currentDto)
                                if (events.isNotEmpty()) sequence += 1
                                events.forEach { send(it) }
                                previousDto = currentDto
                            }

                            is ConversationStreamPayload.BatchErrors -> {
                                payload.messages.forEach { message ->
                                    val json = JsonInstant.encodeToString(
                                        ErrorEvent(message = message)
                                    )
                                    send(data = json, event = "error")
                                }
                            }
                        }
                    }
                }
            } finally {
                chatService.removeConversationReference(uuid)
            }
        }
    }
}

/** The conversation stream's heartbeat, and how often it re-checks the browser's sign-in. */
private val CONVERSATION_STREAM_HEARTBEAT = 1.seconds

/** The shortest time between two conversation updates sent (about ten a second). */
private val CONVERSATION_STREAM_MIN_INTERVAL = 100.milliseconds

/** What a conversation stream sends from, before it is throttled and turned into the DTO. */
private data class ConversationStreamState(
    val conversation: Conversation,
    val isGenerating: Boolean,
    val queue: me.rerere.rikkahub.service.MessageQueueState,
    val board: List<me.rerere.rikkahub.data.db.entity.RoomTaskEntity>,
)

private sealed interface ConversationStreamPayload {
    data class Conversation(val value: ConversationDto) : ConversationStreamPayload
    data class BatchErrors(val messages: List<String>) : ConversationStreamPayload
}

/**
 * One update of a conversation stream: a `node_update` for each node that changed (several at once
 * while crew members stream side by side, so their parallel replies no longer resend the whole
 * chat), or the whole conversation (`snapshot`) when there is no earlier state or node updates
 * cannot say it; nothing when nothing changed. Every event carries [sequence] as its SSE `id`. A
 * browser that reconnects starts a new stream, whose first event is a fresh snapshot, so nothing
 * it missed is lost.
 */
internal fun conversationStreamEvents(
    sequence: Long,
    previous: ConversationDto?,
    current: ConversationDto,
): List<ServerSentEvent> {
    if (previous == current) return emptyList()
    val diffs = previous?.nodeDiffsOrNull(current)
    val updates = when {
        diffs == null -> null
        diffs.isNotEmpty() -> diffs
        // Only the generating state or the update time moved: the last node's update carries them.
        else -> current.messages.lastIndex.takeIf { it >= 0 }?.let { listOf(NodeDiff(it, current.messages[it])) }
    }
    if (updates == null) {
        return listOf(
            ServerSentEvent(
                data = JsonInstant.encodeToString(
                    ConversationSnapshotEvent(
                        seq = sequence,
                        conversation = current
                    )
                ),
                event = "snapshot",
                id = sequence.toString(),
            ),
        )
    }
    return updates.map { nodeDiff ->
        ServerSentEvent(
            data = JsonInstant.encodeToString(
                ConversationNodeUpdateEvent(
                    seq = sequence,
                    conversationId = current.id,
                    nodeId = nodeDiff.node.id,
                    nodeIndex = nodeDiff.nodeIndex,
                    node = nodeDiff.node,
                    updateAt = current.updateAt,
                    isGenerating = current.isGenerating
                )
            ),
            event = "node_update",
            id = sequence.toString(),
        )
    }
}

/**
 * A note typed in the browser while a reply runs, as the phone's steer arrow sends it: into the
 * running task (read at its next step, or as "no, do this instead" to a step waiting for approval);
 * with nothing running (or in a room, which never steers) it is sent as an ordinary message. The
 * chat's turn is the browser's either way: it is marked first, and the note keeps the mark (only
 * his own typing in the app clears it). Returns "steered" or "sent".
 */
internal fun webSteer(chatService: ChatService, conversationId: Uuid, text: String): String {
    WebCompanionTurns.mark(conversationId)
    if (chatService.steer(conversationId, text, ownerTyped = false)) return "steered"
    chatService.sendMessage(conversationId, listOf(UIMessagePart.Text(text)), answer = true, webTurn = true)
    return "sent"
}

/**
 * The member a browser's reply or whisper names: one of the crew chat's members (lead included).
 * Anything else is a 400: a 1:1 chat has nobody to whisper to, and an unknown id is never passed on.
 */
internal fun webCrewReplyTo(conversation: Conversation?, raw: String): Uuid {
    val member = raw.trim().toUuid("replyTo")
    if (conversation == null || !conversation.roomMode.isRoom) throw BadRequestException("replyTo needs a crew chat")
    val members = me.rerere.rikkahub.room.RoomScheduler.members(conversation.roomHostId ?: conversation.assistantId, conversation.participants)
    if (member !in members) throw BadRequestException("replyTo is not a member of this crew chat")
    return member
}

/**
 * What a browser's crew send asks for: the member it answers ([webCrewReplyTo]), or null for a
 * message to the whole chat. A whisper or a "Hear X out" names its member, and a message is one or
 * the other: anything else is a 400, never sent to everyone.
 */
internal fun webCrewSend(conversation: Conversation?, replyTo: String?, whisper: Boolean, hearOut: Boolean): Uuid? {
    if ((whisper || hearOut) && replyTo == null) throw BadRequestException("whisper and hearOut need replyTo")
    if (whisper && hearOut) throw BadRequestException("a message is a whisper or a hear-out, not both")
    return replyTo?.let { webCrewReplyTo(conversation, it) }
}

/**
 * The board a running crew task's card lists, as it changes: read from [store] while the chat's
 * crew task is active (a claim or a settled run reaches the browser on its own), nothing otherwise.
 * One query per board change, never one per streamed chunk.
 */
internal fun webCrewBoardFlow(
    conversations: Flow<Conversation>,
    store: me.rerere.rikkahub.room.RoomTaskStore,
    conversationId: Uuid,
): Flow<List<me.rerere.rikkahub.data.db.entity.RoomTaskEntity>> =
    conversations
        .map { it.roomConfig.teamTask?.active == true }
        .distinctUntilChanged()
        .flatMapLatest { active -> if (active) store.board(conversationId.toString()) else flowOf(emptyList()) }
        // Room re-emits the board on any room_tasks write, for any chat: only a change of this one counts.
        .distinctUntilChanged()

/** True when the approval card offers no standing grant for [pendingTool] (or nothing is pending). */
internal fun webChatGrantRefused(pendingTool: UIMessagePart.Tool?): Boolean =
    pendingTool == null || ToolApprovalDefaults.grantOffer(pendingTool) == null

/**
 * True when [messageId] is shown in a reply (the version its node shows is the assistant's). An
 * edit of a reply is a correction and never regenerates; an edit of a question regenerates the
 * answer. Same rule as the app's composer (ChatVM.handleMessageEdit).
 */
internal fun editsAssistantReply(conversation: Conversation?, messageId: Uuid): Boolean =
    conversation?.getMessageNodeByMessageId(messageId)?.currentMessage?.role == MessageRole.ASSISTANT

/**
 * The message a web regenerate names. The chat is loaded first: a session evicted while idle is an
 * empty placeholder, and the message read as missing (404) until the phone opened the chat again.
 */
internal suspend fun webRegenerateTarget(chatService: ChatService, conversationId: Uuid, messageId: Uuid): UIMessage? {
    chatService.ensureHydrated(conversationId)
    return chatService.getConversationFlow(conversationId).value
        .getMessageNodeByMessageId(messageId)
        ?.messages
        ?.find { it.id == messageId }
}

private data class ConversationInjectionIds(
    val modeInjectionIds: Set<Uuid>,
    val lorebookIds: Set<Uuid>,
)

private fun validateConversationInjectionIds(
    settings: me.rerere.rikkahub.data.datastore.Settings,
    modeInjectionIds: List<String>,
    lorebookIds: List<String>,
): ConversationInjectionIds {
    val validModeInjectionIds = settings.modeInjections.map { it.id }.toSet()
    val requestedModeInjectionIds = modeInjectionIds.map { it.toUuid("modeInjectionIds") }.toSet()
    if (!validModeInjectionIds.containsAll(requestedModeInjectionIds)) {
        throw BadRequestException("modeInjectionIds contains unknown injection id")
    }

    val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
    val requestedLorebookIds = lorebookIds.map { it.toUuid("lorebookIds") }.toSet()
    if (!validLorebookIds.containsAll(requestedLorebookIds)) {
        throw BadRequestException("lorebookIds contains unknown lorebook id")
    }

    return ConversationInjectionIds(
        modeInjectionIds = requestedModeInjectionIds,
        lorebookIds = requestedLorebookIds,
    )
}

private suspend fun applyInitialConversationInjections(
    chatService: ChatService,
    settingsStore: SettingsStore,
    conversationId: Uuid,
    modeInjectionIds: List<String>?,
    lorebookIds: List<String>?,
) {
    if (modeInjectionIds == null && lorebookIds == null) {
        return
    }

    val conversation = chatService.getConversationFlow(conversationId).first()
    val settings = settingsStore.settingsFlowRaw.first()
    val assistant = settings.assistants.firstOrNull { it.id == conversation.assistantId }
        ?: throw NotFoundException("Assistant not found")
    if (!assistant.allowConversationPromptInjection) {
        if (modeInjectionIds.orEmpty().isNotEmpty() || lorebookIds.orEmpty().isNotEmpty()) {
            throw BadRequestException("Conversation prompt injection is not enabled for this assistant")
        }
        return
    }

    val (requestedModeInjectionIds, requestedLorebookIds) = validateConversationInjectionIds(
        settings = settings,
        modeInjectionIds = modeInjectionIds ?: conversation.modeInjectionIds.map { it.toString() },
        lorebookIds = lorebookIds ?: conversation.lorebookIds.map { it.toString() },
    )

    chatService.updateConversationState(conversationId) {
        it.copy(
            modeInjectionIds = requestedModeInjectionIds,
            lorebookIds = requestedLorebookIds,
        )
    }
}

/** True when a web approval of [toolName] must be confirmed on the phone (see the route). */
internal fun webApprovalNeedsPhone(approved: Boolean, answer: String?, toolName: String): Boolean =
    approved && answer == null && !ToolApprovalDefaults.allowedUnattended(toolName)

private fun UIMessagePart.mediaUrl(): String? = when (this) {
    is UIMessagePart.Image -> url
    is UIMessagePart.Video -> url
    is UIMessagePart.Audio -> url
    is UIMessagePart.Document -> url
    else -> null
}

/**
 * Parts from a browser are untrusted. A media `file:` URL must be one of this app's uploads (or,
 * on an edit, a URL the message already had): otherwise the document transformer would read it,
 * a fork would copy it into uploads and a delete would unlink it. On a send only text and media
 * pass. On an edit a part the message already had is replaced by the stored copy (a tool by its
 * id), so a browser cannot flip a tool's approval state or invent output; anything else is
 * refused. Returns the parts to use, or null when a part is refused.
 */
internal fun sanitizeWebMessageParts(
    parts: List<UIMessagePart>,
    editedFrom: List<UIMessagePart>?,
    filesDir: java.io.File,
): List<UIMessagePart>? {
    val stored = editedFrom.orEmpty()
    fun fileAllowed(url: String): Boolean {
        if (!url.startsWith("file:")) return true
        if (stored.any { it.mediaUrl() == url }) return true
        val file = runCatching { java.io.File(java.net.URI(url)) }.getOrNull() ?: return false
        val relative = me.rerere.rikkahub.data.files.FileUtils.chatOwnedRelativePath(filesDir, file) ?: return false
        return relative.startsWith("${me.rerere.rikkahub.data.files.FileFolders.UPLOAD}/")
    }
    return parts.mapNotNull { part ->
        when (part) {
            is UIMessagePart.Text -> part
            is UIMessagePart.Image, is UIMessagePart.Video, is UIMessagePart.Audio, is UIMessagePart.Document ->
                if (fileAllowed(part.mediaUrl().orEmpty())) part else return null
            is UIMessagePart.Tool ->
                stored.filterIsInstance<UIMessagePart.Tool>().firstOrNull { it.toolCallId == part.toolCallId }
                    ?: return null
            else -> {
                // Reasoning and older part kinds are never authored in a browser: a send may not
                // carry them, an edit keeps the stored copy (matched on content, since timestamps
                // need not survive the round trip) and drops one it cannot match.
                if (editedFrom == null) return null
                if (part is UIMessagePart.Reasoning) {
                    stored.filterIsInstance<UIMessagePart.Reasoning>().firstOrNull { it.reasoning == part.reasoning }
                } else {
                    stored.firstOrNull { it == part }
                }
            }
        }
    }
}

internal enum class WebApprovalGate { NOT_PENDING, PHONE, PROCEED }

/**
 * What a web approval may do. [pendingToolName] is the tool actually pending under the request's
 * id; null means nothing is (a stale or double tap) and the request is refused rather than passed
 * on, since the decision path would otherwise hydrate the chat and find a tool nobody confirmed.
 * A "chat" scope is confirmed on the phone by its own branch.
 */
internal fun webApprovalGate(approved: Boolean, answer: String?, scope: String?, pendingToolName: String?): WebApprovalGate =
    when {
        pendingToolName == null -> WebApprovalGate.NOT_PENDING
        scope?.lowercase() != "chat" && webApprovalNeedsPhone(approved, answer, pendingToolName) -> WebApprovalGate.PHONE
        else -> WebApprovalGate.PROCEED
    }

/**
 * The phone prompt's detail for a web approval: the tool, the end of its call id, and for a Termux
 * call the first line of what it runs. The confirmation is bound to this text, so a tap given for
 * one call cannot be spent on another call of the same tool.
 */
internal fun webApprovalDetail(tool: me.rerere.ai.ui.UIMessagePart.Tool): String {
    val head = "${tool.toolName} #${tool.toolCallId.takeLast(6)}"
    val body = me.rerere.rikkahub.data.ai.tools.ShellApprovalText.body(tool.toolName, tool.input) ?: return head
    val first = body.text.lineSequence().firstOrNull().orEmpty().trim()
    val more = if (body.lineCount > 1) " (+${body.lineCount - 1} lines)" else ""
    val room = (WEB_APPROVAL_DETAIL_CHARS - head.length - 2 - more.length).coerceAtLeast(0)
    val shown = if (first.length > room) first.take((room - 1).coerceAtLeast(0)) + "…" else first
    return "$head: $shown$more"
}

private const val WEB_APPROVAL_DETAIL_CHARS = 160
