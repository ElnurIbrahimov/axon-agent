package me.rerere.rikkahub.web.routes

import io.ktor.server.routing.Route
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.loadedSettings
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ConversationListInvalidateEvent
import me.rerere.rikkahub.web.dto.FolderListEvent
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.WebStreamGuard
import me.rerere.rikkahub.web.redactSettingsForWeb
import me.rerere.rikkahub.web.streamWhileSignedIn
import kotlin.time.Duration.Companion.seconds

/**
 * Multiplexed server-sent events stream.
 *
 * A single `/api/events` connection carries several event types, distinguished by the
 * SSE `event:` field, so new event kinds can be added without opening a new connection:
 *  - `settings`                     -> full Settings snapshot
 *  - `conversation_list_invalidate` -> the conversation list for an assistant changed
 *  - `folders`                      -> the folder list for an assistant changed
 *
 * The list and folder events follow the assistant this browser picked (`?assistantId=`), or the
 * phone's current one when it names none; the browser reconnects when its pick changes.
 *
 * Per-conversation streaming (generation updates) keeps its own dedicated connection
 * at `/api/conversations/{id}/stream`.
 */
fun Route.eventsRoutes(
    chatService: ChatService,
    conversationRepo: ConversationRepository,
    folderRepo: FolderRepository,
    settingsStore: SettingsStore,
    /** Ends the stream once the browser that opened it is signed out. */
    streamGuard: WebStreamGuard,
) {
    sse("/events") {
        // Every 5 s (was 15): the browser drops a connection that brings nothing for 20 s, and the
        // sign-in is re-checked on each beat.
        heartbeat {
            period = EVENTS_HEARTBEAT
        }

        streamWhileSignedIn(streamGuard, EVENTS_HEARTBEAT) {
            val assistantScope = eventsAssistantScope(settingsStore.settingsFlow, call.request.queryParameters["assistantId"])
            // Full settings snapshot; StateFlow emits the current value immediately on connect.
            // Secrets (provider API keys, web password, bot tokens) are redacted before they
            // leave the process — any web client on the other end of this stream can render
            // preferences without ever receiving the raw credentials.
            val settingsEvents = settingsStore.settingsFlow.map { settings ->
                EventPayload(event = "settings", json = redactSettingsForWeb(settings))
            }

            // Conversation list invalidation, scoped to the browser's assistant.
            val conversationListEvents = assistantScope
                .flatMapLatest { assistantId ->
                    combine(
                        conversationRepo.getConversationsOfAssistant(assistantId),
                        chatService.getConversationJobs()
                    ) { conversations, generationJobs ->
                        // Key per conversation folds in generation state (so start/stop invalidates the
                        // sidebar even when content isn't persisted) and folderId (so moving a
                        // conversation between folders invalidates other clients' folder views).
                        conversations.map { conversation ->
                            buildString {
                                append(conversation.id)
                                append('|')
                                append(conversation.updateAt.toEpochMilli())
                                append('|')
                                append(generationJobs[conversation.id] != null)
                                append('|')
                                append(conversation.folderId?.toString().orEmpty())
                            }
                        }
                    }
                        .distinctUntilChanged()
                        .map { assistantId }
                }
                .map { assistantId ->
                    EventPayload(
                        event = "conversation_list_invalidate",
                        json = JsonInstant.encodeToString(
                            ConversationListInvalidateEvent(
                                assistantId = assistantId.toString(),
                                timestamp = System.currentTimeMillis()
                            )
                        )
                    )
                }

            // Folder list for the browser's assistant (Room flow emits on any change).
            val folderEvents = assistantScope
                .flatMapLatest { assistantId ->
                    folderRepo.getFoldersOfAssistant(assistantId).map { folders ->
                        EventPayload(
                            event = "folders",
                            json = JsonInstant.encodeToString(
                                FolderListEvent(
                                    assistantId = assistantId.toString(),
                                    folders = folders.map { it.toDto() }
                                )
                            )
                        )
                    }
                }

            merge(settingsEvents, conversationListEvents, folderEvents).collect { payload ->
                send(data = payload.json, event = payload.event)
            }
        }
    }
}

/**
 * The assistant whose list and folders the events stream follows: the browser's pick, read against
 * the loaded settings (right after a restart the flow still holds the placeholder, whose assistants
 * are not his, and a real pick read against it followed the phone's instead), else the phone's
 * current assistant, followed as it changes.
 */
internal suspend fun eventsAssistantScope(settingsFlow: StateFlow<Settings>, requested: String?): Flow<Uuid> {
    val picked = webAssistantPickOrNull(loadedSettings(settingsFlow), requested)
    return if (picked == null) settingsFlow.map { it.assistantId }.distinctUntilChanged() else flowOf(picked)
}

/** The events stream's heartbeat, and how often it re-checks the browser's sign-in. */
private val EVENTS_HEARTBEAT = 5.seconds

private data class EventPayload(
    val event: String,
    val json: String,
)
