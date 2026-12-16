package me.rerere.rikkahub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.first
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.updateRoomMessage
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.ConflictException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.web.WEB_API_BODY_LIMIT_BYTES
import me.rerere.rikkahub.web.dto.RoomSplitDecisionRequest
import me.rerere.rikkahub.web.receiveBoundedJson

/**
 * B8c: the crew actions the phone's crew rows and task card take, for the browser.
 * - End task: [ChatService.endTeamTask], as the card's End.
 * - A split card's answer: the mark ChatVM.markRoomSplit writes, so the card closes on the phone
 *   too; the browser then sends the words the phone sends (POST /messages, with `replyTo` for
 *   "Go with X").
 *
 * Carry on, Run as crew task, a reply, a whisper and Hear X out are plain sends. A locked or
 * incognito chat is absent here, as on every per-chat route.
 */
fun Route.crewRoutes(
    chatService: ChatService,
    conversationRepo: ConversationRepository,
    settingsStore: SettingsStore,
) {
    suspend fun requireOpen(id: Uuid) {
        if (id.toString() in settingsStore.settingsFlowRaw.first().lockedChatIds) throw NotFoundException("Conversation not found")
        val stored = conversationRepo.getConversationById(id) ?: throw NotFoundException("Conversation not found")
        if (incognitoForWeb(chatService.peekConversationState(id), stored)) throw NotFoundException("Conversation not found")
    }

    route("/conversations") {
        // POST /api/conversations/{id}/crew-task/end - End the chat's crew task (the card's End)
        post("/{id}/crew-task/end") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireOpen(it) }
            chatService.initializeConversation(uuid)
            chatService.ensureHydrated(uuid)
            if (chatService.getConversationFlow(uuid).value.roomConfig.teamTask?.active != true) {
                call.respond(HttpStatusCode.Conflict, mapOf("error" to "no_crew_task"))
                return@post
            }
            chatService.endTeamTask(uuid)
            call.respond(HttpStatusCode.OK, mapOf("status" to "ended"))
        }

        // POST /api/conversations/{id}/split - A split card's answer: go with one member, or let them settle it
        post("/{id}/split") {
            val uuid = call.parameters["id"].toUuid("conversation id").also { requireOpen(it) }
            val request = call.receiveBoundedJson<RoomSplitDecisionRequest>(WEB_API_BODY_LIMIT_BYTES)
            val messageId = request.messageId.toUuid("message id")
            chatService.initializeConversation(uuid)
            chatService.ensureHydrated(uuid)
            val decided = webSplitDecision(chatService.getConversationFlow(uuid).value, messageId, request.decided)
            chatService.updateConversationState(uuid) { it.withSplitDecided(messageId, decided) }
            chatService.saveLiveState(uuid)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }
    }
}

/** "Let them settle it" on a split card ([UIMessageAnnotation.RoomSplit.decided]). */
internal const val SPLIT_SETTLE = "settle"

/**
 * A split card's answer, checked: [SPLIT_SETTLE], or a member whose option the card on [messageId]
 * shows and who is still in the chat (the phone offers only its roster). No such card is a 404, a
 * member who has left a 409, any other answer a 400.
 */
internal fun webSplitDecision(conversation: Conversation, messageId: Uuid, decided: String): String {
    val split = conversation.messageNodes.asSequence()
        .flatMap { node -> node.messages.asSequence() }
        .firstOrNull { it.id == messageId }
        ?.annotations
        ?.filterIsInstance<UIMessageAnnotation.RoomSplit>()
        ?.firstOrNull()
        ?: throw NotFoundException("No split card on that message")
    val answer = decided.trim()
    if (answer == SPLIT_SETTLE) return answer
    if (split.positions.none { it.member == answer }) {
        throw BadRequestException("decided must be \"settle\" or a member of the split")
    }
    val roster = me.rerere.rikkahub.room.RoomScheduler.members(conversation.roomHostId ?: conversation.assistantId, conversation.participants)
    if (roster.none { it.toString() == answer }) throw ConflictException("That member is no longer in this chat")
    return answer
}

/** The split card on [messageId] marked [decided], as ChatVM.markRoomSplit marks it. */
internal fun Conversation.withSplitDecided(messageId: Uuid, decided: String): Conversation =
    updateRoomMessage(messageId) { message ->
        message.copy(
            annotations = message.annotations.map { annotation ->
                if (annotation is UIMessageAnnotation.RoomSplit) annotation.copy(decided = decided) else annotation
            },
        )
    }
