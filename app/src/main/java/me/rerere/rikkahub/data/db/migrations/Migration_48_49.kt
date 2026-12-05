package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * v48 -> v49 (recency index): a single-column index on
 * ConversationEntity.update_at. The global recency reads (Life Timeline collector,
 * recentRewrite scan, chat list default order across all assistants) sort the whole
 * conversation table; without a leading update_at index SQLite scanned + temp-sorted
 * every row per call at N conversations x M quick switches.
 */
val Migration_48_49 = object : Migration(48, 49) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_ConversationEntity_update_at` ON `ConversationEntity` (`update_at`)"
        )
    }
}
