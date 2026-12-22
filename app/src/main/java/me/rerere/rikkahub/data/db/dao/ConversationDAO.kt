package me.rerere.rikkahub.data.db.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.repository.LightConversationEntity

@Dao
interface ConversationDAO {
    @Query("SELECT * FROM conversationentity ORDER BY is_pinned DESC, update_at DESC")
    fun getAll(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversationentity WHERE assistant_id = :assistantId ORDER BY is_pinned DESC, update_at DESC")
    fun getConversationsOfAssistant(assistantId: String): Flow<List<ConversationEntity>>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId, reply_done_at as replyDoneAt, last_read_at as lastReadAt, participants, room_mode as roomMode, room_host_id as roomHostId, is_ephemeral as isEphemeral FROM conversationentity WHERE assistant_id = :assistantId ORDER BY is_pinned DESC, update_at DESC")
    fun getConversationsOfAssistantPaging(assistantId: String): PagingSource<Int, LightConversationEntity>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId, reply_done_at as replyDoneAt, last_read_at as lastReadAt, participants, room_mode as roomMode, room_host_id as roomHostId, is_ephemeral as isEphemeral FROM conversationentity WHERE assistant_id = :assistantId AND folder_id = '' ORDER BY is_pinned DESC, update_at DESC")
    fun getUnfiledConversationsOfAssistantPaging(assistantId: String): PagingSource<Int, LightConversationEntity>

    /** Every room's settings (morning standups, Today's minutes). */
    @Query("SELECT id, title, room_config as roomConfig FROM conversationentity WHERE room_mode != '' AND is_ephemeral = 0")
    suspend fun roomConfigRows(): List<RoomConfigRow>

    @Query("SELECT id, title, room_config as roomConfig FROM conversationentity WHERE room_mode != '' AND is_ephemeral = 0")
    fun observeRoomConfigRows(): Flow<List<RoomConfigRow>>

    /**
     * Every room, across assistants (the drawer's Rooms section). An aside of a room (its settings
     * name the room it came from, "asideOf") is opened from its line in that room, not listed.
     */
    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId, reply_done_at as replyDoneAt, last_read_at as lastReadAt, participants, room_mode as roomMode, room_host_id as roomHostId, is_ephemeral as isEphemeral FROM conversationentity WHERE room_mode != '' AND is_ephemeral = 0 AND folder_id = '' AND room_config NOT LIKE '%\"asideOf\"%' ORDER BY is_pinned DESC, update_at DESC")
    fun observeRooms(): Flow<List<LightConversationEntity>>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId, reply_done_at as replyDoneAt, last_read_at as lastReadAt, participants, room_mode as roomMode, room_host_id as roomHostId, is_ephemeral as isEphemeral FROM conversationentity WHERE folder_id = :folderId ORDER BY is_pinned DESC, update_at DESC")
    fun getConversationsOfFolderPaging(folderId: String): PagingSource<Int, LightConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE assistant_id = :assistantId ORDER BY is_pinned DESC, update_at DESC LIMIT :limit")
    suspend fun getRecentConversationsOfAssistant(assistantId: String, limit: Int): List<ConversationEntity>

    /**
     * The owner's recent chats of an assistant: incognito and machine-made chats (a job's,
     * sub-agent's or automation's run) are left out in the query, so a busy schedule cannot
     * fill the limit. Keep the prefixes in step with AppOrigin.MACHINE_TITLE_PREFIXES.
     */
    @Query(
        "SELECT * FROM conversationentity WHERE assistant_id = :assistantId AND is_ephemeral = 0 " +
            "AND title NOT LIKE '[Scheduled] %' AND title NOT LIKE '[Sub-agent] %' " +
            "AND title NOT LIKE '[External] %' AND title NOT LIKE '[Forge draft]%' " +
            "AND title NOT LIKE '[Skill test]%' ORDER BY is_pinned DESC, update_at DESC LIMIT :limit"
    )
    suspend fun getRecentOwnConversationsOfAssistant(assistantId: String, limit: Int): List<ConversationEntity>

    /** The owner's recent chats of every assistant (see [getRecentOwnConversationsOfAssistant]). */
    @Query(
        "SELECT * FROM conversationentity WHERE is_ephemeral = 0 " +
            "AND title NOT LIKE '[Scheduled] %' AND title NOT LIKE '[Sub-agent] %' " +
            "AND title NOT LIKE '[External] %' AND title NOT LIKE '[Forge draft]%' " +
            "AND title NOT LIKE '[Skill test]%' ORDER BY update_at DESC LIMIT :limit"
    )
    suspend fun recentOwnAll(limit: Int): List<ConversationEntity>

    /** The ids of an assistant's chats (locked and incognito ones too), for deleting them one by one. */
    @Query("SELECT id FROM conversationentity WHERE assistant_id = :assistantId")
    suspend fun idsOfAssistant(assistantId: String): List<String>

    /** SOTA plan 1.1 - timeline substrate: globally recent conversations across assistants. */
    @Query("SELECT * FROM ConversationEntity ORDER BY update_at DESC LIMIT :limit")
    suspend fun recentAll(limit: Int): List<ConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE title LIKE '%' || :searchText || '%' ESCAPE '\\' ORDER BY is_pinned DESC, update_at DESC")
    fun searchConversations(searchText: String): Flow<List<ConversationEntity>>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId, reply_done_at as replyDoneAt, last_read_at as lastReadAt, participants, room_mode as roomMode, room_host_id as roomHostId, is_ephemeral as isEphemeral FROM conversationentity WHERE title LIKE '%' || :searchText || '%' ESCAPE '\\' ORDER BY is_pinned DESC, update_at DESC")
    fun searchConversationsPaging(searchText: String): PagingSource<Int, LightConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE assistant_id = :assistantId AND title LIKE '%' || :searchText || '%' ESCAPE '\\' ORDER BY is_pinned DESC, update_at DESC")
    fun searchConversationsOfAssistant(assistantId: String, searchText: String): Flow<List<ConversationEntity>>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId, reply_done_at as replyDoneAt, last_read_at as lastReadAt, participants, room_mode as roomMode, room_host_id as roomHostId, is_ephemeral as isEphemeral FROM conversationentity WHERE assistant_id = :assistantId AND title LIKE '%' || :searchText || '%' ESCAPE '\\' ORDER BY is_pinned DESC, update_at DESC")
    fun searchConversationsOfAssistantPaging(assistantId: String, searchText: String): PagingSource<Int, LightConversationEntity>

    /** The sidebar filter: a title match, or one of [messageHitIds] (chats whose messages match). */
    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId, reply_done_at as replyDoneAt, last_read_at as lastReadAt, participants, room_mode as roomMode, room_host_id as roomHostId, is_ephemeral as isEphemeral FROM conversationentity WHERE assistant_id = :assistantId AND (title LIKE '%' || :searchText || '%' ESCAPE '\\' OR id IN (:messageHitIds)) ORDER BY is_pinned DESC, update_at DESC")
    fun searchConversationsOfAssistantWithMessagesPaging(
        assistantId: String,
        searchText: String,
        messageHitIds: List<String>,
    ): PagingSource<Int, LightConversationEntity>

    /** SOTA round - one-shot title search for the unified search page (chats arm). */
    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId, reply_done_at as replyDoneAt, last_read_at as lastReadAt, participants, room_mode as roomMode, room_host_id as roomHostId, is_ephemeral as isEphemeral FROM conversationentity WHERE (:assistantId IS NULL OR assistant_id = :assistantId) AND title LIKE '%' || :searchText || '%' ESCAPE '\\' ORDER BY is_pinned DESC, update_at DESC LIMIT 20")
    suspend fun searchConversationsByTitle(searchText: String, assistantId: String?): List<LightConversationEntity>

    @Query("SELECT id FROM conversationentity")
    suspend fun getAllIds(): List<String>

    @Query("SELECT * FROM conversationentity WHERE id = :id")
    suspend fun getConversationById(id: String): ConversationEntity?

    @Query("SELECT id, title FROM ConversationEntity WHERE id IN (:ids)")
    suspend fun getTitlesByIds(ids: List<String>): List<ConversationTitleRow>

    @Query("SELECT EXISTS(SELECT 1 FROM conversationentity WHERE id = :id)")
    suspend fun existsById(id: String): Boolean

    @Insert
    suspend fun insert(conversation: ConversationEntity)

    @Update
    suspend fun update(conversation: ConversationEntity)

    @Delete
    suspend fun delete(conversation: ConversationEntity)

    @Query("DELETE FROM conversationentity WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM conversationentity")
    suspend fun deleteAll()

    @Query("SELECT * FROM conversationentity WHERE is_pinned = 1 ORDER BY update_at DESC")
    fun getPinnedConversations(): Flow<List<ConversationEntity>>

    @Query("UPDATE conversationentity SET is_pinned = :isPinned WHERE id = :id")
    suspend fun updatePinStatus(id: String, isPinned: Boolean)

    /** Changes nothing, but every list query on the table reloads (after a lock change). */
    @Query("UPDATE conversationentity SET is_pinned = is_pinned WHERE id = :id")
    suspend fun touch(id: String)

    /** Toggle is_pinned atomically in a single UPDATE — avoids read→write TOCTOU. */
    @Query("UPDATE conversationentity SET is_pinned = NOT is_pinned WHERE id = :id")
    suspend fun togglePinStatus(id: String)

    @Query("UPDATE conversationentity SET folder_id = :folderId WHERE id = :id")
    suspend fun updateFolderId(id: String, folderId: String)

    @Query("UPDATE conversationentity SET memory_enabled = :memoryEnabled WHERE id = :id")
    suspend fun updateMemoryEnabled(id: String, memoryEnabled: String)

    @Query("UPDATE conversationentity SET title = :title WHERE id = :id")
    suspend fun updateTitle(id: String, title: String)

    /** A reply finished: the sidebar shows the unread dot unless it was [read] on screen. */
    @Query("UPDATE conversationentity SET reply_done_at = :at, last_read_at = CASE WHEN :read THEN :at ELSE last_read_at END WHERE id = :id")
    suspend fun markReplyDone(id: String, at: Long, read: Boolean)

    /** The chat was opened: its unread dot goes (even with a clock behind the reply's time). */
    @Query("UPDATE conversationentity SET last_read_at = MAX(:at, reply_done_at) WHERE id = :id")
    suspend fun markRead(id: String, at: Long)

    @Query("SELECT reply_done_at AS replyDoneAt, last_read_at AS lastReadAt FROM conversationentity WHERE id = :id")
    suspend fun readMarks(id: String): ConversationReadMarks?

    @Query("UPDATE conversationentity SET folder_id = '' WHERE folder_id = :folderId")
    suspend fun clearFolder(folderId: String)

    /**
     * Takes the chats out of folders that do not exist: no list showed them, only search found them.
     * One whose folder exists is never touched. Returns how many came back into the sidebar.
     */
    @Query("UPDATE conversationentity SET folder_id = '' WHERE folder_id != '' AND folder_id NOT IN (SELECT id FROM conversation_folder)")
    suspend fun unfileFromMissingFolders(): Int

    @Query("SELECT COUNT(*) FROM conversationentity")
    suspend fun countAll(): Int

    /** D-9 program Phase 9 - conversations created in [startMs, endMs) for the recap. */
    @Query("SELECT COUNT(*) FROM conversationentity WHERE create_at >= :startMs AND create_at < :endMs")
    suspend fun countCreatedBetween(startMs: Long, endMs: Long): Int
}


/** Minimal projection for cost/stat screens: id + title only. */
data class ConversationTitleRow(
    val id: String,
    val title: String,
)

/** When a chat's last reply finished and when it was last opened (the unread dot). */
data class ConversationReadMarks(val replyDoneAt: Long, val lastReadAt: Long)

/** A room's id, title and settings JSON. */
data class RoomConfigRow(
    val id: String,
    val title: String,
    val roomConfig: String,
)
