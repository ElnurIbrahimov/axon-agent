package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.ChatBinEntity
import me.rerere.rikkahub.data.db.entity.ChatBinListRow

/** "Recently deleted" chats: the parked header and node rows (see ChatBinStore). */
@Dao
interface ChatBinDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(row: ChatBinEntity)

    @Query(
        "INSERT OR REPLACE INTO chat_bin_node (id, conversation_id, node_index, messages, select_index, branch_owner, branched) " +
            "SELECT id, conversation_id, node_index, messages, select_index, branch_owner, branched FROM message_node WHERE conversation_id = :conversationId"
    )
    suspend fun copyNodesIn(conversationId: String)

    @Query(
        "INSERT INTO message_node (id, conversation_id, node_index, messages, select_index, branch_owner, branched) " +
            "SELECT id, conversation_id, node_index, messages, select_index, branch_owner, branched FROM chat_bin_node WHERE conversation_id = :conversationId"
    )
    suspend fun copyNodesOut(conversationId: String)

    @Query("SELECT id FROM chat_bin_node WHERE conversation_id = :conversationId")
    suspend fun nodeIds(conversationId: String): List<String>

    /** Moves an entry (header row) to [newId]; its node rows move with [rekeyNodes]. */
    @Query("UPDATE chat_bin SET conversation_id = :newId WHERE conversation_id = :oldId")
    suspend fun rekeyEntry(oldId: String, newId: String)

    @Query("UPDATE chat_bin_node SET conversation_id = :newId WHERE conversation_id = :oldId")
    suspend fun rekeyNodes(oldId: String, newId: String)

    /** Binned rows whose node id the live chat [conversationId] uses too (a twin from a backup). */
    @Query("SELECT id FROM chat_bin_node WHERE id IN (SELECT id FROM message_node WHERE conversation_id = :conversationId)")
    suspend fun nodeIdsClashingWith(conversationId: String): List<String>

    @Query("UPDATE chat_bin_node SET id = :newId WHERE id = :oldId")
    suspend fun renameNode(oldId: String, newId: String)

    /** Whether a live chat already uses one of this entry's node ids (they come back under fresh ones). */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM message_node WHERE id IN " +
            "(SELECT id FROM chat_bin_node WHERE conversation_id = :conversationId))"
    )
    suspend fun nodeIdsInUse(conversationId: String): Boolean

    @Query(
        "INSERT INTO message_node (id, conversation_id, node_index, messages, select_index, branch_owner, branched) " +
            "SELECT :newId, :newConversationId, node_index, messages, select_index, branch_owner, branched FROM chat_bin_node WHERE id = :oldId"
    )
    suspend fun copyNodeOutAs(oldId: String, newId: String, newConversationId: String)

    @Query(
        "SELECT conversation_id AS conversationId, assistant_id AS assistantId, assistant_name AS assistantName, title, " +
            "message_count AS messageCount, deleted_at AS deletedAt, reason FROM chat_bin ORDER BY deleted_at DESC"
    )
    fun observeList(): Flow<List<ChatBinListRow>>

    @Query("SELECT COUNT(*) FROM chat_bin")
    fun observeCount(): Flow<Int>

    @Query("SELECT * FROM chat_bin WHERE conversation_id = :id")
    suspend fun byId(id: String): ChatBinEntity?

    @Query("SELECT conversation_id FROM chat_bin WHERE deleted_at < :cutoff")
    suspend fun expiredIds(cutoff: Long): List<String>

    @Query("DELETE FROM chat_bin_node WHERE conversation_id = :id")
    suspend fun deleteNodes(id: String)

    @Query("DELETE FROM chat_bin WHERE conversation_id = :id")
    suspend fun delete(id: String)

    @Query("SELECT EXISTS(SELECT 1 FROM chat_bin_node WHERE instr(messages, :encodedFileUrl) > 0)")
    suspend fun hasFileReference(encodedFileUrl: String): Boolean
}
