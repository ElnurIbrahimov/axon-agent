package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import me.rerere.rikkahub.data.db.entity.MediaLedgerEntity

/** Paid media calls per day (v65). */
@Dao
interface MediaLedgerDao {
    @Insert
    suspend fun insert(row: MediaLedgerEntity): Long

    @Query("SELECT COALESCE(SUM(`count`), 0) FROM media_ledger WHERE kind = :kind AND day = :day")
    suspend fun countFor(kind: String, day: String): Int

    /** Rows of days before [beforeDay] (yyyy-MM-dd); the caps read today's rows only. */
    @Query("DELETE FROM media_ledger WHERE day < :beforeDay")
    suspend fun pruneBefore(beforeDay: String): Int

    /** A reservation whose call made nothing gives its slot back. */
    @Query("DELETE FROM media_ledger WHERE id = :id")
    suspend fun delete(id: Long)

    /** A deleted chat's calls stay counted for the day's cap; only their link to the chat goes. */
    @Query("UPDATE media_ledger SET conversation_id = NULL WHERE conversation_id = :conversationId")
    suspend fun clearConversation(conversationId: String): Int

    /** A reservation becomes what the call made, and by which service. */
    @Query("UPDATE media_ledger SET `count` = :count, service = :service WHERE id = :id")
    suspend fun settle(id: Long, count: Int, service: String)
}
