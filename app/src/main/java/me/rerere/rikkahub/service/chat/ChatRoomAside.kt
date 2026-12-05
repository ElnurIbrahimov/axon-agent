package me.rerere.rikkahub.service.chat

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.usage.generateBackgroundText
import me.rerere.rikkahub.room.RoomAside
import me.rerere.rikkahub.room.RoomQuickLimits
import me.rerere.rikkahub.room.RoomScheduler
import me.rerere.rikkahub.room.roomQuickModel
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.backgroundTextGenerationParams
import kotlin.uuid.Uuid

/**
 * C3 - closing an aside. Once its members have said something, one fast call sums it up in a few
 * words (else the last reply's first sentence stands in) and the line goes to the room it came
 * from, in place of that aside's earlier line. The line is written into the room directly, never
 * sent: no round, no queue, no Telegram.
 *
 * While a turn runs in the room (a round, a team task, a reply) the line waits here, in memory,
 * and is written the moment that turn ends; it is never given up. A room only waiting on his
 * approval takes it at once, before the replies that wait ([RoomAside.withLine]). A close while a
 * line waits replaces it with the newer one. If the app is killed first, the next Done makes it again.
 */
internal class ChatRoomAside(private val service: ChatService) {

    /** Asides whose line is being made now: a second Done (or Done, then Back) meanwhile does nothing. */
    private val closing: MutableSet<Uuid> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** A line made and not yet written into its room. */
    private data class Waiting(val roomId: Uuid, val line: UIMessage)

    /** Lines waiting for their room's turn to end, by aside; the newest close's line wins. */
    private val waitingLines = java.util.concurrent.ConcurrentHashMap<Uuid, Waiting>()

    /** The line made for [asideId] that waits for its room's turn to end; null when none waits. */
    internal fun waiting(asideId: Uuid): UIMessage? = waitingLines[asideId]?.line

    suspend fun close(asideId: Uuid) {
        if (!closing.add(asideId)) return
        val made = try {
            make(asideId)
        } finally {
            closing.remove(asideId)
        }
        // A line already waiting is replaced, and the close that is waiting writes this one.
        if (made == null || waitingLines.put(asideId, made) != null) return
        deliver(asideId)
    }

    /** Writes the aside's waiting line once its room has no turn running; a newer line replacing it is written instead. */
    private suspend fun deliver(asideId: Uuid) {
        try {
            while (true) {
                val next = waitingLines[asideId] ?: return
                if (tryPost(next.roomId) { RoomAside.withLine(it, next.line) }) {
                    // Replaced while it was written: write the newer one too (in place of this one).
                    if (waitingLines.remove(asideId, next)) return
                } else {
                    awaitNoTurn(next.roomId)
                }
            }
        } catch (e: Throwable) {
            // A failed write (or a cancelled wait) must not leave a line waiting with nobody to
            // write it: every later Done would stop at it. Dropped, the next Done makes it again.
            waitingLines.remove(asideId)
            throw e
        }
    }

    /** The aside's line, or null when there is nothing (new) to bring back. */
    private suspend fun make(asideId: Uuid): Waiting? {
        // A member still writing finishes first, so the line reads the whole talk.
        awaitNoTurn(asideId)
        val aside = service.peekConversationState(asideId)?.takeIf { it.messageNodes.isNotEmpty() }
            ?: service.conversationRepo.getConversationById(asideId)
            ?: return null
        val roomId = aside.roomConfig.asideOf ?: return null
        val messages = aside.currentMessages
        val replies = RoomAside.memberReplies(messages)
        if (replies.isEmpty()) return null
        // A room deleted since has nowhere to take the line (and no call is spent on it).
        val room = service.peekConversationState(roomId)?.takeIf { it.messageNodes.isNotEmpty() }
            ?: service.conversationRepo.getConversationById(roomId)
            ?: return null
        // Nothing said since its line was written (or since the one still waiting): no call, no rewrite.
        val newest = replies.last().id
        if (RoomAside.upToDate(room.currentMessages, asideId, newest)) return null
        if (waitingLines[asideId]?.line?.let(RoomAside::upToOf) == newest) return null
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(service.settingsStore.settingsFlow)
        val names = settings.assistants.associate { it.id to it.name }
        val host = aside.roomHostId ?: aside.assistantId
        val members = RoomScheduler.members(host, aside.participants)
        val together = RoomAside.names(members.mapNotNull { names[it] })
        val owner = me.rerere.rikkahub.room.RoomOwnerName.label(service.rooms.ownerName(settings))
        val prompt = RoomAside.prompt(RoomAside.transcript(messages, host, names, owner), together, owner)
        val summary = summarise(roomId, aside, host, replies, settings, prompt)
        val result = RoomAside.result(summary, replies) ?: return null
        return Waiting(roomId, RoomAside.line(asideId, members, together, result, upTo = newest))
    }

    /** The one fast call; null when there is no model, or it fails or times out. */
    private suspend fun summarise(
        roomId: Uuid,
        aside: Conversation,
        host: Uuid,
        replies: List<UIMessage>,
        settings: Settings,
        prompt: String,
    ): String? {
        val ownModel = replies.last().modelId
            ?: aside.roomConfig.modelOf(host)
            ?: settings.getAssistantById(host)?.chatModelId
            ?: settings.chatModelId
        val quick = roomQuickModel(settings, ownModel, LIMITS) ?: return null
        return try {
            withTimeoutOrNull(quick.timeoutMs) {
                service.providerManager.getProviderByType(quick.provider).generateBackgroundText(
                    source = "room_aside",
                    // Booked to the room the line goes to.
                    conversationId = roomId.toString(),
                    providerSetting = quick.provider,
                    messages = listOf(UIMessage.user(prompt)),
                    params = backgroundTextGenerationParams(quick.model, quick.reasoning).copy(maxTokens = quick.maxTokens),
                ).message.toText()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "room aside: the summary call failed", failure)
            null
        }
    }

    /** False while a turn runs in the room. */
    private suspend fun tryPost(roomId: Uuid, change: (Conversation) -> Conversation): Boolean {
        val session = service.sessions[roomId]
        if (session != null) {
            // Checked and written under the lock a send takes to start a turn, so a turn that
            // starts next reads the line already in place. A room only waiting on an approval
            // (no turn running) takes it: the line goes in before the replies that wait.
            val written = synchronized(session) {
                if (session.getJob() != null) return false
                if (!session.loaded.value || session.state.value.messageNodes.isEmpty()) {
                    false
                } else {
                    service.updateConversationState(roomId, change)
                    true
                }
            }
            if (written) {
                service.saveLiveState(roomId)
                return true
            }
        }
        // Not open: nothing runs in it, and the stored room takes the line.
        service.persistenceMutexFor(roomId).withLock {
            val stored = service.conversationRepo.getConversationById(roomId) ?: return true
            service.persistConversationSnapshot(roomId, change(stored))
        }
        // Opened meanwhile from the older row: it gets the same line (in place, so never twice).
        service.sessions[roomId]?.takeIf { it.loaded.value && it.state.value.messageNodes.isNotEmpty() }?.let {
            service.updateConversationState(roomId, change)
        }
        return true
    }

    /** Until no turn runs in [conversationId] (nothing runs in a chat that is not open). */
    private suspend fun awaitNoTurn(conversationId: Uuid) {
        val session = service.sessions[conversationId] ?: return
        session.generationJob.first { it == null }
    }

    private companion object {
        const val TAG = "ChatRoomAside"

        /** One short line, like the mind-change read; an own model that thinks gets room for it. */
        val LIMITS = RoomQuickLimits(
            fastTimeoutMs = 8_000L,
            ownTimeoutMs = 15_000L,
            tokens = 120,
            thinkingTimeoutMs = 25_000L,
            thinkingTokens = 3_000,
        )
    }
}
