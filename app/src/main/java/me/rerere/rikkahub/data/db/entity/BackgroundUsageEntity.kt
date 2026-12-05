package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity

/**
 * Model calls made outside a chat turn (journal, research, titles, workflows...), summed per day,
 * kind, chat and model. Chat replies keep their usage on the message; these calls kept theirs
 * nowhere, so the cost page never saw them. [conversationId] is "" when the call belongs to no chat.
 */
@Entity(tableName = "background_usage", primaryKeys = ["day", "source", "conversation_id", "model_id"])
data class BackgroundUsageEntity(
    @ColumnInfo("day") val day: String,
    @ColumnInfo("source") val source: String,
    @ColumnInfo("conversation_id") val conversationId: String,
    @ColumnInfo("model_id") val modelId: String,
    @ColumnInfo("calls") val calls: Int,
    @ColumnInfo("prompt_tokens") val promptTokens: Int,
    @ColumnInfo("completion_tokens") val completionTokens: Int,
    @ColumnInfo("cached_tokens") val cachedTokens: Int,
    @ColumnInfo("cache_write_tokens") val cacheWriteTokens: Int,
    /** What the provider itself reported the calls cost (OpenRouter does); 0 when it reports nothing. */
    @ColumnInfo("reported_cost_usd") val reportedCostUsd: Double,
)
