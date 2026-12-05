package me.rerere.rikkahub.subagent

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.lock.LockedChats
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import kotlin.uuid.Uuid

private const val TAG = "SubAgentRetention"

/**
 * Batch 4 Team: a team run leaves one child chat per member, so a busy roster would pile up
 * hundreds of `[Sub-agent] …` transcripts. Finished ones go after [RETENTION_MS]; a pinned or
 * locked one, and the chat of a run still going, is kept. Runs in the nightly maintenance worker
 * (charging and idle) and deletes through [ChatService.deleteConversation], the same
 * cancel-aware path as a delete by hand (its files wait in the chat trash for the undo window).
 */
object SubAgentChildRetention {
    /** The title every child chat gets (`SubAgentEngine.subAgentRunConversation`). */
    const val TITLE_PREFIX = "[Sub-agent] "

    /** Two weeks: long enough to open last week's work from the card or Runs. */
    const val RETENTION_MS = 14L * 24 * 60 * 60 * 1000
}

/** One candidate child chat, as the selection sees it. */
internal data class ChildChatRow(
    val id: String,
    val title: String,
    val pinned: Boolean,
    val updatedAtMs: Long,
    val locked: Boolean = false,
    val isRoom: Boolean = false,
)

/** What one retention pass did. Failures are reported to the caller, which logs them. */
internal data class ChildRetentionResult(
    val deleted: List<String>,
    val skipped: List<String>,
    val failed: List<Pair<String, Throwable>>,
)

/**
 * Child chats whose runs may still be writing: a run the registry has as pending or running, a
 * chat generating right now, and a chat still marked headless (marked for the whole run).
 */
internal fun activeChildChatIds(
    runs: Collection<SubAgentRun>,
    generatingIds: Set<String>,
    headlessIds: Set<String>,
): Set<String> =
    runs.filter { it.status == SubAgentStatus.PENDING || it.status == SubAgentStatus.RUNNING }
        .mapNotNull { it.childConversationId }
        .toSet() + generatingIds + headlessIds

/**
 * Pure selection: a child chat (its title, or a run the registry knows it by) that is not pinned,
 * not locked, not a room, not active, and was last touched at least [retentionMs] ago.
 */
internal fun selectExpiredChildChats(
    chats: List<ChildChatRow>,
    registeredChildIds: Set<String>,
    activeIds: Set<String>,
    nowMs: Long,
    retentionMs: Long = SubAgentChildRetention.RETENTION_MS,
): List<String> = chats.asSequence()
    .filter { it.title.startsWith(SubAgentChildRetention.TITLE_PREFIX) || it.id in registeredChildIds }
    .filter { !it.pinned && !it.locked && !it.isRoom }
    .filter { it.id !in activeIds }
    .filter { nowMs - it.updatedAtMs >= retentionMs }
    .map { it.id }
    .distinct()
    .toList()

/**
 * Selects, then deletes one by one. [delete] re-checks the chat right before it goes and returns
 * false to leave it (it became active or pinned since the selection). One failure never stops
 * the rest.
 */
internal suspend fun sweepExpiredChildChats(
    chats: List<ChildChatRow>,
    registeredChildIds: Set<String>,
    activeIds: Set<String>,
    nowMs: Long,
    retentionMs: Long = SubAgentChildRetention.RETENTION_MS,
    delete: suspend (String) -> Boolean,
): ChildRetentionResult {
    val deleted = mutableListOf<String>()
    val skipped = mutableListOf<String>()
    val failed = mutableListOf<Pair<String, Throwable>>()
    for (id in selectExpiredChildChats(chats, registeredChildIds, activeIds, nowMs, retentionMs)) {
        try {
            if (delete(id)) deleted += id else skipped += id
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed += id to e
        }
    }
    return ChildRetentionResult(deleted, skipped, failed)
}

private fun Conversation.toChildRow() = ChildChatRow(
    id = id.toString(),
    title = title,
    pinned = isPinned,
    updatedAtMs = updateAt.toEpochMilli(),
    locked = LockedChats.isLocked(id.toString()),
    isRoom = roomMode.isRoom,
)

private fun parseUuid(raw: String): Uuid? = try {
    Uuid.parse(raw)
} catch (e: IllegalArgumentException) {
    Log.w(TAG, "not a chat id: $raw", e)
    null
}

/**
 * The nightly wiring of [sweepExpiredChildChats]. Returns how many child chats were deleted.
 */
suspend fun pruneFinishedSubAgentChats(
    conversations: ConversationRepository,
    chatService: ChatService,
    registry: SubAgentRegistry,
    nowMs: Long = System.currentTimeMillis(),
): Int {
    // Before the stored lock list is read, "nothing is locked" is not known yet.
    if (!LockedChats.loaded.value) {
        Log.i(TAG, "locked chats not loaded yet; retention waits for the next pass")
        return 0
    }
    val runs = registry.runs.value.values
    val registered = runs.mapNotNull { it.childConversationId }.toSet()
    fun activeNow() = activeChildChatIds(
        runs = registry.runs.value.values,
        generatingIds = chatService.generatingConversationIds().mapTo(HashSet()) { it.toString() },
        headlessIds = HeadlessConversations.activeIds().mapTo(HashSet()) { it.toString() },
    )

    val byTitle = conversations.searchConversations(SubAgentChildRetention.TITLE_PREFIX).first()
    val titled = byTitle.mapTo(HashSet()) { it.id.toString() }
    // A run's chat the title search missed (renamed): looked up by id.
    val byRun = (registered - titled).mapNotNull { raw ->
        parseUuid(raw)?.let { conversations.getConversationById(it) }
    }
    val rows = (byTitle + byRun).map { it.toChildRow() }

    val result = sweepExpiredChildChats(rows, registered, activeNow(), nowMs) { raw ->
        val id = parseUuid(raw) ?: return@sweepExpiredChildChats false
        // Re-check right before the delete: a run may have started, or he pinned it, since.
        if (raw in activeNow()) return@sweepExpiredChildChats false
        val conversation = conversations.getConversationById(id) ?: return@sweepExpiredChildChats false
        if (conversation.isPinned || LockedChats.isLocked(raw)) return@sweepExpiredChildChats false
        chatService.deleteConversation(conversation)
        true
    }
    result.failed.forEach { (id, error) -> Log.w(TAG, "could not delete finished sub-agent chat $id", error) }
    if (result.deleted.isNotEmpty()) {
        Log.i(TAG, "deleted ${result.deleted.size} finished sub-agent chat(s) older than 14 days")
    }
    return result.deleted.size
}
