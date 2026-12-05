package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * v47 -> v48 (semantic message search honesty): the embedding cache gains the MESSAGE's own
 * timestamp so the 90-day search window keys on message time instead of embedding refresh
 * time.
 *
 * The column is added ONLY: pre-column rows stay NULL. The search query
 * COALESCEs message_at with updated_at, so materializing that fallback here was redundant
 * (it duplicated a per-row write on upgrade) and it erased the legacy-null distinction the
 * window test pins. Repair-backfill rows get a real (conversation-level) stamp from the
 * embedding backfill itself.
 */
val Migration_47_48 = object : Migration(47, 48) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `MessageEmbeddingEntity` ADD COLUMN `message_at` INTEGER")
    }
}
