package me.rerere.rikkahub.web.routes

import io.ktor.server.routing.Route
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.loadedSettings
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ConversationListInvalidateEvent
import me.rerere.rikkahub.web.dto.CrewListInvalidateEvent
import me.rerere.rikkahub.web.dto.FolderListEvent
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.WebStreamGuard
import me.rerere.rikkahub.web.redactSettingsJsonForWeb
import me.rerere.rikkahub.web.streamWhileSignedIn
import kotlin.time.Duration.Companion.seconds

/**
 * Multiplexed server-sent events stream.
 *
 * A single `/api/events` connection carries several event types, distinguished by the
 * SSE `event:` field, so new event kinds can be added without opening a new connection:
 *  - `settings`                     -> full Settings snapshot, once per connection
 *  - `settings_patch`               -> after that, only the top-level sections that changed
 *  - `conversation_list_invalidate` -> the conversation list for an assistant changed
 *  - `folders`                      -> the folder list for an assistant changed
 *  - `crew_list_invalidate`         -> the crew chats (listed across assistants) changed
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
            // After the first, only the sections that changed go out: the whole settings (every
            // provider's models, every assistant) were sent again for each small change.
            val settingsEvents = flow {
                var previous: JsonObject? = null
                settingsStore.settingsFlow.collect { settings ->
                    val current = redactSettingsJsonForWeb(settings) as? JsonObject ?: return@collect
                    val payload = settingsEvent(previous, current) ?: return@collect
                    previous = current
                    emit(payload)
                }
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

            // Crew chats, across assistants as the phone's Crew section lists them: a new or gone chat,
            // a reorder, a rename, a pin, answering or not, and a lock (the rows already leave locked
            // chats out, but locking writes no row). Not each save of a streaming reply.
            val crewListEvents = combine(
                conversationRepo.observeRooms(),
                chatService.getConversationJobs(),
                settingsStore.settingsFlow.map { it.lockedChatIds.toSet() }.distinctUntilChanged(),
            ) { rooms, jobs, locked ->
                rooms.map { room -> "${room.id}|${jobs[room.id] != null}|${room.isPinned}|${room.title}" } + locked.sorted()
            }
                .distinctUntilChanged()
                .map {
                    EventPayload(
                        event = "crew_list_invalidate",
                        json = JsonInstant.encodeToString(CrewListInvalidateEvent(timestamp = System.currentTimeMillis())),
                    )
                }

            merge(settingsEvents, conversationListEvents, folderEvents, crewListEvents).collect { payload ->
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

/**
 * The settings event for [current]: the whole settings when nothing was sent yet ([previous] is
 * null), else a `settings_patch` with only the top-level sections that differ (`changed`) and any
 * that are gone (`removed`); null when nothing the browser sees changed.
 */
internal fun settingsEvent(previous: JsonObject?, current: JsonObject): EventPayload? {
    if (previous == null) return EventPayload(event = "settings", json = current.toString())
    val changed = current.filter { (key, value) -> previous[key] != value }
    val removed = previous.keys - current.keys
    if (changed.isEmpty() && removed.isEmpty()) return null
    val patch = buildJsonObject {
        put("changed", JsonObject(changed))
        put("removed", JsonArray(removed.map { JsonPrimitive(it) }))
    }
    return EventPayload(event = "settings_patch", json = patch.toString())
}

/** The events stream's heartbeat, and how often it re-checks the browser's sign-in. */
private val EVENTS_HEARTBEAT = 5.seconds

internal data class EventPayload(
    val event: String,
    val json: String,
)
