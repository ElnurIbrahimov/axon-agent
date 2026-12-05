package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Two classes of pure-additive fixes:
 *
 *  - `message_embeddings.effective_at`: the semantic serving scan filtered/ordered on
 *    COALESCE(message_at, updated_at), which no index can express - every search
 *    full-scanned + temp-sorted the whole cache (vector blobs included). The window
 *    timestamp is now materialized (backfilled from the same COALESCE) and indexed
 *    together with `model`.
 *  - index gaps on five sort/filter paths: genmedia recency, her_project /
 *    her_project_log recency, scheduled_job_runs global recency, and the message_node
 *    paged-load sort.
 *
 * No data is touched besides the backfill UPDATE. Legacy files run this in the chain;
 * stamped restores get the same shapes from ImportedDatabaseReconciler.
 */
val Migration_51_52 = object : Migration(51, 52) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE `MessageEmbeddingEntity` ADD COLUMN `effective_at` INTEGER NOT NULL DEFAULT 0"
        )
        db.execSQL(
            "UPDATE `MessageEmbeddingEntity` SET `effective_at` = COALESCE(`message_at`, `updated_at`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_MessageEmbeddingEntity_model_effective_at` ON `MessageEmbeddingEntity` (`model`, `effective_at`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_GenMediaEntity_create_at` ON `GenMediaEntity` (`create_at`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_scheduled_job_runs_startedAtMs` ON `scheduled_job_runs` (`startedAtMs`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_message_node_conversation_id_node_index` ON `message_node` (`conversation_id`, `node_index`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_her_project_updated_at` ON `her_project` (`updated_at`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_her_project_log_created_at` ON `her_project_log` (`created_at`)"
        )
    }
}
