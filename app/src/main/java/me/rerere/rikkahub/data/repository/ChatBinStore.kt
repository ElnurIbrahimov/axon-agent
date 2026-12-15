package me.rerere.rikkahub.data.repository

import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ChatBinEntity
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.service.PENDING_TOOL_JSON_MARKER
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

/**
 * "Recently deleted" chats. The delete itself stays a hard delete; this parks a copy of the
 * header, of every node row (shown and stashed) and of its side rows in other tables (see
 * [ChatBinLinks]) next to it, so no reader of the live tables needs a deleted filter.
 */
internal class ChatBinStore(private val db: AppDatabase) {
    private val dao get() = db.chatBinDao()

    /**
     * Inside the delete's transaction, BEFORE the conversation row goes (its nodes and its
     * compaction summary cascade with it). An older entry under the same id (an imported or ghost
     * twin deleted before) is kept beside it under a fresh id, which is returned; binned rows that
     * share a node id with this chat keep their place under fresh node ids. Nothing already in the
     * bin is replaced.
     */
    suspend fun keep(entry: ChatBinEntity): String? {
        val id = entry.conversationId
        val movedTo = if (dao.byId(id) != null) {
            Uuid.random().toString().also { fresh ->
                dao.rekeyEntry(id, fresh)
                dao.rekeyNodes(id, fresh)
                dao.rekeyLinks(id, fresh)
            }
        } else {
            null
        }
        dao.nodeIdsClashingWith(id).forEach { old ->
            val fresh = Uuid.random().toString()
            val entry = dao.entryOfNode(old)
            dao.renameNode(old, fresh)
            // That entry's parked star and summary name the node too.
            if (entry != null) dao.renameNodeInLinks(entry, old, fresh)
        }
        dao.insert(entry)
        dao.copyNodesIn(id)
        ChatBinLinks.park(db, id)
        return movedTo
    }

    /**
     * Header first (message_node's FK needs it), then rows, then its side rows. A live chat holding
     * the id again: comes back beside it under fresh ids; nodes whose ids a live chat uses come back
     * under fresh ones too, and its stars and summary follow them. Returns the id it is back under,
     * or null when there is no such entry.
     */
    suspend fun putBack(id: String, header: (target: String) -> ConversationEntity): String? = db.withTransaction {
        dao.byId(id) ?: return@withTransaction null
        val target = if (db.conversationDao().existsById(id)) Uuid.random().toString() else id
        db.conversationDao().insert(header(target))
        val renamed = if (target == id && !dao.nodeIdsInUse(id)) {
            dao.copyNodesOut(id, PENDING_TOOL_JSON_MARKER)
            emptyMap<String, String>()
        } else {
            dao.nodeIds(id).associateWith { Uuid.random().toString() }.onEach { (old, new) ->
                dao.copyNodeOutAs(old, new, target, PENDING_TOOL_JSON_MARKER)
            }
        }
        ChatBinLinks.putBack(db, id, target, renamed)
        dao.deleteLinks(id)
        dao.deleteNodes(id)
        dao.delete(id)
        target
    }

    /**
     * Drops the entry, its side rows, and returns its file urls. Its room board goes too, unless a
     * live chat holds the id again (an undo put the room back): nothing else can bring the board back.
     */
    suspend fun forget(id: String): List<String> = db.withTransaction {
        val row = dao.byId(id) ?: return@withTransaction emptyList()
        dao.deleteLinks(id)
        dao.deleteNodes(id)
        dao.delete(id)
        if (!db.conversationDao().existsById(id)) {
            db.roomTaskDao().deleteForConversation(id)
            db.roomClaimDao().deleteForConversation(id)
        }
        runCatching { JsonInstant.decodeFromString<List<String>>(row.fileUrls) }
            .onFailure { Logging.log("ChatBinStore", "binned chat $id lists its files unreadably; they stay on disk: ${it.message}") }
            .getOrDefault(emptyList())
    }

    suspend fun expiredIds(nowMs: Long): List<String> = dao.expiredIds(nowMs - KEEP_MS)

    companion object {
        const val KEEP_MS = 30L * 24 * 60 * 60 * 1000
    }
}

/** A binned chat's header as the bin stores it: the Conversation without its nodes. */
internal fun encodeBinHeader(chat: Conversation): String = JsonInstant.encodeToString(chat.copy(messageNodes = emptyList()))

/**
 * The header [row] is restored under, with the id it is filed under. One that no longer decodes
 * falls back to the list row (assistant and title), so the messages can still come back.
 */
internal fun decodeBinHeader(row: ChatBinEntity): Conversation {
    val id = Uuid.parse(row.conversationId)
    return runCatching { JsonInstant.decodeFromString<Conversation>(row.conversationJson) }
        .onFailure { Logging.log("ChatBinStore", "binned chat header unreadable for $id; restoring with its title only: ${it.message}") }
        .getOrNull()
        ?.copy(id = id, messageNodes = emptyList())
        ?: Conversation(id = id, assistantId = Uuid.parse(row.assistantId), title = row.title, messageNodes = emptyList())
}

/**
 * The [fileUrls] a live chat or a binned one still points at. Each table is read once per
 * [FILE_REFERENCE_CHUNK] urls, not once per url: a long history used to be reread for every file.
 */
internal suspend fun referencedFileUrls(db: AppDatabase, fileUrls: Collection<String>): Set<String> {
    if (fileUrls.isEmpty()) return emptySet()
    // A stored message holds a url as JSON text, quotes and escapes included, so a longer name
    // that starts with the same text does not count.
    val needles = fileUrls.distinct().map { JsonInstant.encodeToString(it) to it }
    val found = HashSet<String>()
    withContext(Dispatchers.IO) {
        val sqlite = db.openHelper.readableDatabase
        for (table in listOf("message_node", "chat_bin_node")) {
            // A url a live chat uses is not looked for again in the bin.
            needles.filterNot { it.second in found }.chunked(FILE_REFERENCE_CHUNK).forEach { chunk ->
                // Rows without the chunk's shared start hold none of its urls and skip the per-url search.
                val shared = chunk.map { it.first }.reduce { a, b -> a.commonPrefixWith(b) }
                // Rows come back by position, so a url's own text never has to survive the trip.
                val values = chunk.indices.joinToString(",") { "($it, ?)" }
                val sql = "WITH c(i, needle) AS (VALUES $values) " +
                    "SELECT DISTINCT c.i FROM $table t CROSS JOIN c " +
                    "WHERE instr(t.messages, ?) > 0 AND instr(t.messages, c.needle) > 0"
                val args = chunk.map { it.first } + shared
                sqlite.query(SimpleSQLiteQuery(sql, args.toTypedArray())).use { c ->
                    while (c.moveToNext()) found += chunk[c.getInt(0)].second
                }
            }
        }
    }
    return found
}

/** Urls per query: with the shared start that is 401 bound values, under SQLite's 999. */
private const val FILE_REFERENCE_CHUNK = 400

/** A restored chat whose assistant, room members or folder were deleted meanwhile still shows up somewhere. */
internal fun rehomeRestoredChat(chat: Conversation, assistants: Set<Uuid>, fallbackAssistant: Uuid, folders: Set<Uuid>): Conversation {
    val members = chat.participants.filter { it in assistants }
    val host = chat.roomHostId?.takeIf { it in assistants }
    val owner = chat.assistantId.takeIf { it in assistants } ?: host ?: members.firstOrNull() ?: fallbackAssistant
    val stillRoom = chat.roomMode.isRoom && members.isNotEmpty()
    return chat.copy(
        assistantId = owner,
        participants = if (stillRoom) members else emptyList(),
        roomHostId = if (stillRoom) host else null,
        roomMode = if (stillRoom) chat.roomMode else RoomMode.NONE,
        folderId = chat.folderId?.takeIf { it in folders },
    )
}
