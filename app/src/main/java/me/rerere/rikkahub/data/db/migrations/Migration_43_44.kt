package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * v43 -> v44 (commitment ledger): pure table addition with two indices. DDL verbatim
 * from app/schemas/.../44.json (${TABLE_NAME} -> real name). IF NOT EXISTS keeps a
 * reconciled file that pre-created the table from failing the re-run.
 */
val Migration_43_44 = object : Migration(43, 44) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `commitment` (`id` TEXT NOT NULL, `text` TEXT NOT NULL, `status` TEXT NOT NULL, `due_at` INTEGER, `source_conversation_id` TEXT, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`id`))")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_commitment_status` ON `commitment` (`status`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_commitment_due_at` ON `commitment` (`due_at`)")
    }
}
