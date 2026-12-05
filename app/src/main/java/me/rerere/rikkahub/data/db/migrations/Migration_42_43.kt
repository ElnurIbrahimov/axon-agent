package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * v42 -> v43 (artifacts revision chains): the content_hash index becomes non-unique.
 *
 * The UNIQUE constraint contradicted the revision model: restoring (or editing back to) an
 * older revision's content re-inserts that hash as a NEW revision, and INSERT OR REPLACE
 * silently deleted the older row, leaving the chain dangling. Dedupe now lives in code
 * (ArtifactRepository.planSave -> content_hash lookups); the index stays for those lookups,
 * now non-unique. DROP/CREATE are idempotent, so a reconciled file that stamped the index
 * itself survives a re-run.
 */
val Migration_42_43 = object : Migration(42, 43) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("DROP INDEX IF EXISTS `index_artifacts_content_hash`")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_artifacts_content_hash` ON `artifacts` (`content_hash`)")
    }
}
