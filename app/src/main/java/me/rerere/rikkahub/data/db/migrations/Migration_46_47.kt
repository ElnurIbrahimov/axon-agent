package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * v46 -> v47 (folder paging): index on ConversationEntity.folder_id - the folder / unfiled
 * conversation lists page with `WHERE folder_id = ? ORDER BY is_pinned, update_at` and
 * scanned + sorted the whole table without it.
 */
val Migration_46_47 = object : Migration(46, 47) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_ConversationEntity_folder_id` ON `ConversationEntity` (`folder_id`)"
        )
    }
}
