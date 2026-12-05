package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * v44 -> v45 (per-chat wallpaper): one text column on conversations, defaulting to empty.
 * Empty inherits the assistant background; "gradient"/"none" force a mode; any other
 * value is an image ref. DDL mirrors what Room expects for the entity field.
 */
val Migration_44_45 = object : Migration(44, 45) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `ConversationEntity` ADD COLUMN `wallpaper` TEXT NOT NULL DEFAULT ''")
    }
}
