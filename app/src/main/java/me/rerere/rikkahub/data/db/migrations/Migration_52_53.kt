package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * `artifacts.chain_key`: the stable revision-family key. Head
 * lookups used the mutable display title, so renaming a saved artifact made the next
 * save miss its head and fork a fresh chain (v1 again). The backfill copies the current
 * title; chains that were renamed BEFORE this upgrade may fork once more on their next
 * save - the original derived title is not recoverable from the row.
 *
 * No other data is touched. Legacy files run this in the chain; stamped restores get
 * the same shapes from ImportedDatabaseReconciler.
 */
val Migration_52_53 = object : Migration(52, 53) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `artifacts` ADD COLUMN `chain_key` TEXT")
        db.execSQL("UPDATE `artifacts` SET `chain_key` = `title`")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_artifacts_chain_key` ON `artifacts` (`chain_key`)"
        )
    }
}
