package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity

@Dao
interface TelegramChatDao {
    @Query("SELECT * FROM telegram_chats WHERE chatId = :chatId LIMIT 1")
    suspend fun getByChatId(chatId: Long): TelegramChatEntity?

    @Query("SELECT * FROM telegram_chats WHERE conversationId = :conversationId LIMIT 1")
    suspend fun getByConversationId(conversationId: String): TelegramChatEntity?

    /** Every chat bound to the conversation: /room can bridge one room to several chats. */
    @Query("SELECT chatId FROM telegram_chats WHERE conversationId = :conversationId")
    suspend fun chatIdsForConversation(conversationId: String): List<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: TelegramChatEntity)

    @Query("DELETE FROM telegram_chats WHERE chatId = :chatId")
    suspend fun deleteByChatId(chatId: Long)

    @Query("UPDATE telegram_chats SET lastMessageAtMs = :ms WHERE chatId = :chatId")
    suspend fun touch(chatId: Long, ms: Long)

    /** A deleted conversation releases its chat: the next message starts a new one. */
    @Query("DELETE FROM telegram_chats WHERE conversationId = :conversationId")
    suspend fun deleteForConversation(conversationId: String)
}
