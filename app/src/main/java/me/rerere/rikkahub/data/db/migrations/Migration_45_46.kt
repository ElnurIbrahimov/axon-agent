package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * v45 -> v46 (commitment nudges): the nudge worker stamps the last time it surfaced each
 * due row so a per-row quiet window can be enforced. Nullable; NULL means never nudged.
 */
val Migration_45_46 = object : Migration(45, 46) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `commitment` ADD COLUMN `nudged_at` INTEGER")
    }
}
