package me.rerere.rikkahub.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import me.rerere.rikkahub.data.db.migrations.V66Schema
import me.rerere.rikkahub.service.PENDING_TOOL_JSON_MARKER
import java.io.File

/**
 * Reconciles a database file that was just restored from a backup so Room can open it.
 *
 * The fork added several tables (scheduled jobs, workflows, ssh hosts, telegram chats,
 * the agent-run ledger) on top of upstream RikkaHub, and it renumbered its Room schema so
 * the same version number no longer means the same thing in the two apps. A backup exported
 * from *upstream* RikkaHub therefore breaks a fresh restore in two ways:
 *  - it is missing the fork-only tables, so Room fails its integrity check or hits "no such
 *    table: scheduled_jobs" at first query (issue #8); and
 *  - it is stamped with upstream's user_version (24 for 2.4.x), which is LOWER than the
 *    fork's schema-equivalent version (27), so Room replays the fork's 24->25 / 25->26 /
 *    26->27 auto-migrations and re-ADDs columns the file already carries, crashing with
 *    "duplicate column name: custom_system_prompt" (issues #10, #11).
 * Either way the app crashes on the very first launch after the import.
 *
 * This step runs once, right after the restore writes `rikka_hub.db`, on the raw file before
 * Room touches it:
 *  - It creates any of the fork-only tables that are missing, empty, with the exact schema
 *    Room expects at that point in the chain (see FORK_ONLY_DDL), so the file looks like a
 *    clean agent install for those tables.
 *  - It backfills the indices and columns that Room would normally add via the auto-migrations
 *    between the restored version and [EXPECTED_VERSION] (see [BACKFILL_INDEX_DDL] and the
 *    `chat_model_id` column below). Those auto-migrations never run on the "already current"
 *    path, since it jumps straight to [EXPECTED_VERSION] instead of walking the chain, so
 *    anything they would have added has to be recreated here too (issue #60).
 *  - If the file is already at the fork's current schema (stamped at the matching version, or
 *    an upstream file whose shared tables already carry every modern column), it stamps Room's
 *    user_version and identity row to the fork's current values so Room opens the file with no
 *    migration. Without this Room either replays colliding migrations or rejects the foreign
 *    hash, even though every table is now present. The shared tables match column-for-column
 *    because the fork tracks upstream's schema, so trusting the hash is sound.
 *
 * If the backup is at an older version that is not yet schema-complete, Room runs its normal
 * migrations up to current and sets the identity itself; pre-creating the tables/indices just
 * lets those migrations find them. All statements are `IF NOT EXISTS`, and every fork table
 * is created in the shape its own migration created it in: later-added columns (`stage` on
 * ResearchRunEntity, `nudged_at` on commitment) are deliberately NOT pre-created, so the
 * chain's plain ADD COLUMN steps apply cleanly. Pre-creating the latest shape made exactly
 * those two hops fail with "duplicate column name" on the legacy path.
 * Backups newer than the app are left untouched (Room reports the downgrade).
 *
 * Best-effort: any failure here is logged and swallowed so a restore never half-breaks. The
 * worst case is the same pre-existing crash on next open, never data loss: there is no
 * destructive-migration fallback configured, so the restored rows always survive on disk.
 */
object ImportedDatabaseReconciler {

    private const val TAG = "DbReconciler"

    /**
     * Room's schema version and identity hash for [AppDatabase]. Both are copied verbatim
     * from app/schemas/me.rerere.rikkahub.data.db.AppDatabase/53.json (this was kept
     * pointer honest through the v47/v48 bumps; keep it in step with EXPECTED_VERSION) (the identity hash also
     * appears in the generated AppDatabase_Impl RoomOpenDelegate). When the schema version is
     * bumped, update BOTH constants (and the table DDL below if the fork-only tables changed,
     * BACKFILL_INDEX_DDL if any entity gained/lost an index, and MODERN_COLUMN_SENTINELS if
     * newer *shared* conversation columns were added) or this reconciliation will silently stop
     * matching. `internal` so a JVM test can assert these stay in sync with the schema export.
     */
    internal const val EXPECTED_VERSION = 66
    internal const val EXPECTED_IDENTITY_HASH = "587e0cda582c3b5d88151076ccca64e5"

    /**
     * P-4 - the exact ALTERs the fork's 24->27 auto-migrations run for the sentinel columns
     * (DDL from app/schemas/.../25/26/27.json). Applied guarded on the normalization path so
     * a partially-modern file gets the columns it is missing without the duplicate-ADD
     * crash the plain replay would hit for the ones it already carries. The v25 group is
     * custom_system_prompt + mode_injection_ids + lorebook_ids (upstream 2.2.6, one
     * release); workspace_cwd is 2.3.1; folder_id is 2.4.
     */
    internal val MODERN_SENTINEL_DDL: List<Pair<String, String>> = listOf(
        "custom_system_prompt" to "ALTER TABLE `ConversationEntity` ADD COLUMN `custom_system_prompt` TEXT NOT NULL DEFAULT ''",
        "mode_injection_ids" to "ALTER TABLE `ConversationEntity` ADD COLUMN `mode_injection_ids` TEXT NOT NULL DEFAULT '[]'",
        "lorebook_ids" to "ALTER TABLE `ConversationEntity` ADD COLUMN `lorebook_ids` TEXT NOT NULL DEFAULT '[]'",
        "workspace_cwd" to "ALTER TABLE `ConversationEntity` ADD COLUMN `workspace_cwd` TEXT NOT NULL DEFAULT ''",
        "folder_id" to "ALTER TABLE `ConversationEntity` ADD COLUMN `folder_id` TEXT NOT NULL DEFAULT ''",
    )

    /**
     * P-4 - the shared (upstream + fork) tables the 25->27 auto-migrations create, for
     * partially-modern files that predate them. Every statement is IF NOT EXISTS - a no-op
     * on files that already carry the tables/indices. DDL verbatim from 26.json / 27.json.
     */
    internal val MODERN_SHARED_TABLE_DDL: List<String> = listOf(
        "CREATE TABLE IF NOT EXISTS `workspaces` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `root` TEXT NOT NULL, `shell_status` TEXT NOT NULL, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, `last_access_at` INTEGER, `tool_approvals` TEXT NOT NULL DEFAULT '{}', PRIMARY KEY(`id`))",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_workspaces_root` ON `workspaces` (`root`)",
        "CREATE INDEX IF NOT EXISTS `index_workspaces_updated_at` ON `workspaces` (`updated_at`)",
        "CREATE TABLE IF NOT EXISTS `conversation_folder` (`id` TEXT NOT NULL, `assistant_id` TEXT NOT NULL, `name` TEXT NOT NULL, `sort_index` INTEGER NOT NULL DEFAULT 0, `create_at` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        "CREATE INDEX IF NOT EXISTS `index_conversation_folder_assistant_id` ON `conversation_folder` (`assistant_id`)",
    )

    /**
     * v45/v46 columns the already-current path must backfill
     * (Room migrations never run there): `wallpaper` on the shared conversation table and
     * `nudged_at` on the fork's commitment table. (table, column, DDL) triples, guarded per
     * column so an already-migrated file is a no-op. Restoring a <=v45 backup used to
     * report success and then crash on the missing column.
     */
    internal val LATE_COLUMN_BACKFILLS: List<Triple<String, String, String>> = listOf(
        Triple(
            "ConversationEntity",
            "wallpaper",
            "ALTER TABLE `ConversationEntity` ADD COLUMN `wallpaper` TEXT NOT NULL DEFAULT ''",
        ),
        Triple(
            "commitment",
            "nudged_at",
            "ALTER TABLE `commitment` ADD COLUMN `nudged_at` INTEGER",
        ),
        // audit/rooms (P1) - v55 group-conversation columns on the SHARED conversation table.
        // A stamped restore jumps straight to EXPECTED_VERSION and never runs Migration_54_55,
        // so without these a restored room row would throw getColumnIndexOrThrow on first read.
        // Each triple is guarded per column, so an already-migrated file is a no-op.
        Triple(
            "ConversationEntity",
            "participants",
            "ALTER TABLE `ConversationEntity` ADD COLUMN `participants` TEXT NOT NULL DEFAULT '[]'",
        ),
        Triple(
            "ConversationEntity",
            "room_mode",
            "ALTER TABLE `ConversationEntity` ADD COLUMN `room_mode` TEXT NOT NULL DEFAULT ''",
        ),
        Triple(
            "ConversationEntity",
            "room_host_id",
            "ALTER TABLE `ConversationEntity` ADD COLUMN `room_host_id` TEXT NOT NULL DEFAULT ''",
        ),
        // 2026-10-12 improvement I2.3 - v48 message-time column on the embedding cache; a
        // stamped v37-v47 file carries the table without it, and a memory search would then
        // crash on the missing column.
        // Deliberately NO COALESCE backfill here: the v47->48 migration does
        // not backfill either (it would join MessageNode at migration time and can be slow
        // on big histories); the window keys on message time, and the embedding search
        // COALESCEs message_at to the refresh stamp so pre-column rows still window sanely.
        // Reconciliation and migration therefore agree on the post-state - keep it that way.
        Triple(
            "MessageEmbeddingEntity",
            "message_at",
            "ALTER TABLE `MessageEmbeddingEntity` ADD COLUMN `message_at` INTEGER",
        ),
        // v58: each version keeps its own later messages (message_node) and the unread dot
        // (ConversationEntity). A stamped restore never runs 57->58, so the columns come here;
        // DDL verbatim from app/schemas/.../58.json.
        Triple(
            "message_node",
            "branch_owner",
            "ALTER TABLE `message_node` ADD COLUMN `branch_owner` TEXT",
        ),
        Triple(
            "message_node",
            "branched",
            "ALTER TABLE `message_node` ADD COLUMN `branched` INTEGER NOT NULL DEFAULT 0",
        ),
        Triple(
            "ConversationEntity",
            "reply_done_at",
            "ALTER TABLE `ConversationEntity` ADD COLUMN `reply_done_at` INTEGER NOT NULL DEFAULT 0",
        ),
        Triple(
            "ConversationEntity",
            "last_read_at",
            "ALTER TABLE `ConversationEntity` ADD COLUMN `last_read_at` INTEGER NOT NULL DEFAULT 0",
        ),
        // v59: a room's own settings. DDL verbatim from app/schemas/.../59.json.
        Triple(
            "ConversationEntity",
            "room_config",
            "ALTER TABLE `ConversationEntity` ADD COLUMN `room_config` TEXT NOT NULL DEFAULT '{}'",
        ),
        // Index additions ride BACKFILL_INDEX_DDL below; the
        // effective_at column is materialized with its backfill in reconcileDatabaseFile
        // (needs an UPDATE, which this ALTER-only list cannot express).
        // v51 parked-run policy column on the fork's scheduled_jobs
        // table. FORK_ONLY_DDL intentionally creates the table in its ORIGINAL
        // (pre-askPolicy) shape so the legacy chain's plain ADD COLUMN applies; this
        // guarded backfill is the only path that adds it for STAMPED files (where the
        // chain never runs). Without it, every scheduled_jobs read throws
        // getColumnIndexOrThrow(askPolicy) and CronBootReceiver could crash the
        // process on every boot after such a restore.
        Triple(
            "scheduled_jobs",
            "askPolicy",
            "ALTER TABLE `scheduled_jobs` ADD COLUMN `askPolicy` TEXT",
        ),
        // v65 - where a job's result goes (null or "telegram"). Same contract as askPolicy: a
        // stamped restore of any pre-v65 file keeps scheduled_jobs without it.
        Triple(
            "scheduled_jobs",
            "deliverTo",
            "ALTER TABLE `scheduled_jobs` ADD COLUMN `deliverTo` TEXT",
        ),
        // v65 - what happened to a run's Telegram delivery; FORK_ONLY_DDL keeps the runs table
        // in its first shape, so this is the only path that adds it on a stamped restore.
        Triple(
            "scheduled_job_runs",
            "delivery",
            "ALTER TABLE `scheduled_job_runs` ADD COLUMN `delivery` TEXT",
        ),
        // v54 adds the per-job daily run cap. Same contract as
        // askPolicy: FORK_ONLY_DDL creates the table only when it is ABSENT, so a stamped
        // restore of any pre-v54 file keeps the old shape while the reconciler points
        // user_version at 54. Room then skips both the chain and the column validation, and
        // every scheduled_jobs read throws - CronBootReceiver swallows it, so cron silently
        // dies after a restore that reported success. ForkReconcilerCoverageTest used to
        // count the CREATE's columns as coverage for this path; it now derives "columns added
        // after the table's first appearance" from the schema history instead.
        Triple(
            "scheduled_jobs",
            "maxRunsPerDay",
            "ALTER TABLE `scheduled_jobs` ADD COLUMN `maxRunsPerDay` INTEGER",
        ),
        // Same class, found by the history-derived pin: the
        // table debuted with id/name/prompt/assistantId/scheduleType/at*/interval/enabled/
        // lastRunAtMs/nextRunAtMs only; everything below arrived in later versions. A stamped
        // restore of such a file kept the old shape (FORK_ONLY_DDL is a no-op when the table
        // exists) and every read threw. DDL byte-identical to the CREATE in FORK_ONLY_DDL.
        Triple("scheduled_jobs", "mode", "ALTER TABLE `scheduled_jobs` ADD COLUMN `mode` TEXT NOT NULL DEFAULT 'llm'"),
        Triple("scheduled_jobs", "actionsJson", "ALTER TABLE `scheduled_jobs` ADD COLUMN `actionsJson` TEXT"),
        Triple("scheduled_jobs", "cronExpression", "ALTER TABLE `scheduled_jobs` ADD COLUMN `cronExpression` TEXT"),
        Triple("scheduled_jobs", "timezone", "ALTER TABLE `scheduled_jobs` ADD COLUMN `timezone` TEXT"),
        Triple("scheduled_jobs", "startAtUnixMs", "ALTER TABLE `scheduled_jobs` ADD COLUMN `startAtUnixMs` INTEGER"),
        Triple("scheduled_jobs", "endAtUnixMs", "ALTER TABLE `scheduled_jobs` ADD COLUMN `endAtUnixMs` INTEGER"),
        Triple("scheduled_jobs", "maxRuns", "ALTER TABLE `scheduled_jobs` ADD COLUMN `maxRuns` INTEGER"),
        Triple(
            "scheduled_jobs",
            "runsSoFar",
            "ALTER TABLE `scheduled_jobs` ADD COLUMN `runsSoFar` INTEGER NOT NULL DEFAULT 0",
        ),
        Triple(
            "scheduled_jobs",
            "catchup",
            "ALTER TABLE `scheduled_jobs` ADD COLUMN `catchup` TEXT NOT NULL DEFAULT 'fire_once'",
        ),
        Triple("scheduled_jobs", "description", "ALTER TABLE `scheduled_jobs` ADD COLUMN `description` TEXT"),
        Triple("scheduled_jobs", "tags", "ALTER TABLE `scheduled_jobs` ADD COLUMN `tags` TEXT"),
    )

    /** P-4 - classification of a restored file's shared-schema modernity. See [modernSentinelState]. */
    enum class ModernSentinelState { NONE, PARTIAL, FULL }

    /**
     * P-4 - classify how modern a restored file's shared schema is, from how many sentinel
     * columns it carries. NONE = a genuine pre-2.2.6 file (or an old fork file) that still
     * migrates normally; FULL = carries every sentinel (upstream >=2.4 / current); PARTIAL
     * = the 2.2.6-2.3.x window, where Room's replay for that family would duplicate-ADD the
     * columns the file already has - so it takes the guarded normalization path instead.
     */
    internal fun modernSentinelState(present: Int, total: Int): ModernSentinelState = when {
        present <= 0 -> ModernSentinelState.NONE
        present >= total -> ModernSentinelState.FULL
        else -> ModernSentinelState.PARTIAL
    }

    internal const val CONTEXT_COMPACTION_DDL =
        "CREATE TABLE IF NOT EXISTS `conversation_compaction` (`conversation_id` TEXT NOT NULL, `summary` TEXT NOT NULL, `tail_start_node_id` TEXT, `source_end_node_id` TEXT NOT NULL, `summary_model_id` TEXT NOT NULL, `is_auto` INTEGER NOT NULL, `source_token_estimate` INTEGER NOT NULL, `created_at` INTEGER NOT NULL, PRIMARY KEY(`conversation_id`), FOREIGN KEY(`conversation_id`) REFERENCES `ConversationEntity`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"

    /**
     * v31 adds this column to `workspaces` via [me.rerere.rikkahub.data.db.migrations.Migration_30_31].
     * That migration never runs on the "already current" path below, so it has to be backfilled
     * here too (issue #105), same reasoning as `chat_model_id` further down. DDL byte-identical
     * to the migration's.
     */
    private const val SHELL_COMPATIBILITY_MODE_DDL =
        "ALTER TABLE `workspaces` ADD COLUMN `shell_compatibility_mode` INTEGER NOT NULL DEFAULT 0"

    /**
     * Phase 9.1 - v32 adds four provenance columns to `MemoryEntity` (a SHARED table) via
     * a Room auto-migration. The "already current" path below skips Room migrations, so
     * the columns are backfilled here. (column, DDL) pairs so each ALTER runs only when
     * its column is missing - an imported fork file at v32 is a safe no-op.
     */
    internal val MEMORY_PROVENANCE_DDL: List<Pair<String, String>> = listOf(
        "created_at" to "ALTER TABLE `MemoryEntity` ADD COLUMN `created_at` INTEGER",
        "updated_at" to "ALTER TABLE `MemoryEntity` ADD COLUMN `updated_at` INTEGER",
        "last_used_at" to "ALTER TABLE `MemoryEntity` ADD COLUMN `last_used_at` INTEGER",
        "source_conversation_id" to "ALTER TABLE `MemoryEntity` ADD COLUMN `source_conversation_id` TEXT",
    )

    /**
     * Wire-up round - v34 adds semantic-recall columns to the shared `MemoryEntity` table
     * (nullable BLOB + model-id TEXT). Backfilled on the "already current" path, guarded
     * per column so an already-migrated file is a no-op.
     */
    internal val MEMORY_EMBEDDING_DDL: List<Pair<String, String>> = listOf(
        "embedding" to "ALTER TABLE `MemoryEntity` ADD COLUMN `embedding` BLOB",
        "embedding_model" to "ALTER TABLE `MemoryEntity` ADD COLUMN `embedding_model` TEXT",
    )

    /**
     * Memory round - v36 adds the pin flag and the serve counter to the shared
     * `MemoryEntity` table. Same guarded-per-column contract as the maps above.
     */
    internal val MEMORY_USAGE_DDL: List<Pair<String, String>> = listOf(
        "pinned" to "ALTER TABLE `MemoryEntity` ADD COLUMN `pinned` INTEGER NOT NULL DEFAULT 0",
        "used_count" to "ALTER TABLE `MemoryEntity` ADD COLUMN `used_count` INTEGER NOT NULL DEFAULT 0",
    )

    /**
     * Fork-only tables absent from an upstream backup, with their exact v25 create + index
     * statements. Every statement is IF NOT EXISTS so running it against a genuine agent
     * backup (where the tables already exist) is a no-op.
     */
    internal val FORK_ONLY_DDL: List<String> = listOf(
        "CREATE TABLE IF NOT EXISTS `scheduled_jobs` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `prompt` TEXT, `assistantId` TEXT NOT NULL, `scheduleType` TEXT NOT NULL, `atUnixMs` INTEGER, `intervalSeconds` INTEGER, `enabled` INTEGER NOT NULL, `createdAtMs` INTEGER NOT NULL, `lastRunAtMs` INTEGER, `nextRunAtMs` INTEGER, `mode` TEXT NOT NULL DEFAULT 'llm', `actionsJson` TEXT, `cronExpression` TEXT, `timezone` TEXT, `startAtUnixMs` INTEGER, `endAtUnixMs` INTEGER, `maxRuns` INTEGER, `runsSoFar` INTEGER NOT NULL DEFAULT 0, `catchup` TEXT NOT NULL DEFAULT 'fire_once', `description` TEXT, `tags` TEXT, PRIMARY KEY(`id`))",
        "CREATE TABLE IF NOT EXISTS `scheduled_job_runs` (`id` TEXT NOT NULL, `jobId` TEXT NOT NULL, `mode` TEXT NOT NULL, `scheduledAtMs` INTEGER NOT NULL, `startedAtMs` INTEGER NOT NULL, `finishedAtMs` INTEGER, `outcome` TEXT NOT NULL, `conversationId` TEXT, `errorMessage` TEXT, PRIMARY KEY(`id`))",
        "CREATE TABLE IF NOT EXISTS `ssh_hosts` (`name` TEXT NOT NULL, `host` TEXT NOT NULL, `port` INTEGER NOT NULL, `user` TEXT NOT NULL, `password` TEXT, `privateKey` TEXT, `passphrase` TEXT, `createdAtMs` INTEGER NOT NULL, PRIMARY KEY(`name`))",
        "CREATE TABLE IF NOT EXISTS `telegram_chats` (`chatId` INTEGER NOT NULL, `conversationId` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `lastMessageAtMs` INTEGER NOT NULL, PRIMARY KEY(`chatId`))",
        "CREATE TABLE IF NOT EXISTS `workflows` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `description` TEXT, `enabled` INTEGER NOT NULL DEFAULT 1, `definitionJson` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, `lastRunAtMs` INTEGER, `lastRunStatus` TEXT, `lastRunError` TEXT, `runsTodayCount` INTEGER NOT NULL DEFAULT 0, `runsTodayDate` TEXT NOT NULL DEFAULT '', PRIMARY KEY(`id`))",
        "CREATE TABLE IF NOT EXISTS `workflow_runs` (`rowId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `workflowId` TEXT NOT NULL, `firedAtMs` INTEGER NOT NULL, `status` TEXT NOT NULL, `durationMs` INTEGER NOT NULL, `errorMessage` TEXT)",
        "CREATE INDEX IF NOT EXISTS `index_workflow_runs_workflowId_firedAtMs` ON `workflow_runs` (`workflowId`, `firedAtMs`)",
        "CREATE TABLE IF NOT EXISTS `agent_runs` (`id` TEXT NOT NULL, `kind` TEXT NOT NULL, `domain_id` TEXT NOT NULL, `parent_run_id` TEXT, `status` TEXT NOT NULL, `created_at_ms` INTEGER NOT NULL, `updated_at_ms` INTEGER NOT NULL, `started_at_ms` INTEGER, `finished_at_ms` INTEGER, `last_error` TEXT, `metadata_json` TEXT, PRIMARY KEY(`id`))",
        "CREATE INDEX IF NOT EXISTS `idx_runs_status` ON `agent_runs` (`status`)",
        "CREATE INDEX IF NOT EXISTS `idx_runs_kind_dom` ON `agent_runs` (`kind`, `domain_id`)",
        "CREATE INDEX IF NOT EXISTS `idx_runs_parent` ON `agent_runs` (`parent_run_id`)",
        "CREATE INDEX IF NOT EXISTS `idx_runs_updated_at` ON `agent_runs` (`updated_at_ms`)",
        // v33 — VideoGenTaskEntity (`generate_video` create->poll rows); pure table
        // addition, DDL verbatim from app/schemas/.../34.json (${TABLE_NAME} -> real name).
        "CREATE TABLE IF NOT EXISTS `VideoGenTaskEntity` (`id` TEXT NOT NULL, `provider` TEXT NOT NULL, `taskId` TEXT NOT NULL, `modelId` TEXT NOT NULL, `prompt` TEXT NOT NULL, `paramsJson` TEXT NOT NULL, `status` TEXT NOT NULL, `progress` INTEGER, `outputUrl` TEXT, `localPath` TEXT, `error` TEXT, `conversationId` TEXT, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `notified` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        // v35 — ResearchRunEntity (deep_research persisted reports); pure table addition,
        // DDL verbatim from app/schemas/.../35.json (${TABLE_NAME} -> real name), i.e.
        // WITHOUT the v36 `stage` column: the migration chain's ADD COLUMN adds it on the
        // legacy NONE path, and the guarded ALTER below adds it on the stamp path.
        // Pre-creating v46 shape here made the chain's unguarded ADD crash with
        // "duplicate column name: stage" for exactly the old backups this exists for
        // .
        "CREATE TABLE IF NOT EXISTS `ResearchRunEntity` (`id` TEXT NOT NULL, `question` TEXT NOT NULL, `status` TEXT NOT NULL, `reportMd` TEXT, `sourcesJson` TEXT, `conversationId` TEXT, `runId` TEXT, `error` TEXT, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        // SOTA round - v37 derived caches: semantic message-search embeddings and the
        // provider latency samples. DDL verbatim from app/schemas/.../37.json.
        "CREATE TABLE IF NOT EXISTS `MessageEmbeddingEntity` (`message_id` TEXT NOT NULL, `conversation_id` TEXT NOT NULL, `model` TEXT NOT NULL, `text_hash` TEXT NOT NULL, `vector` BLOB NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`message_id`))",
        "CREATE TABLE IF NOT EXISTS `ProviderTelemetryEntity` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `ts` INTEGER NOT NULL, `provider` TEXT NOT NULL, `model` TEXT NOT NULL, `ttft_ms` INTEGER, `total_ms` INTEGER, `outcome` TEXT NOT NULL, `error_kind` TEXT, `source` TEXT NOT NULL)",
        // Artifacts round - v38 user-saved artifact gallery table. DDL verbatim from
        // app/schemas/.../38.json.
        // v38 shape, verbatim as this comment always claimed. Pre-creating
        // parent_id/version (v39) and chain_key (v53) made the legacy chain duplicate-ADD
        // them on every imported pre-v39 file; the guarded backfills below (stamp path) and
        // Room's auto-migration 38->39 + Migration_52_53 (legacy path) add them instead.
        "CREATE TABLE IF NOT EXISTS `artifacts` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `kind` TEXT NOT NULL, `content` TEXT NOT NULL, `content_hash` TEXT NOT NULL, `source` TEXT NOT NULL, `conversation_id` TEXT, `pinned` INTEGER NOT NULL, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        "CREATE INDEX IF NOT EXISTS `index_artifacts_content_hash` ON `artifacts` (`content_hash`)",
        "CREATE INDEX IF NOT EXISTS `index_artifacts_created_at` ON `artifacts` (`created_at`)",
        "CREATE INDEX IF NOT EXISTS `index_artifacts_pinned` ON `artifacts` (`pinned`)",
        // SOTA plan 2.2 - v44 commitment ledger. DDL verbatim from app/schemas/.../44.json,
        // i.e. WITHOUT the v46 `nudged_at` column: Migration_45_46 adds it on the legacy
        // NONE path and LATE_COLUMN_BACKFILLS adds it on the stamp path.
        "CREATE TABLE IF NOT EXISTS `commitment` (`id` TEXT NOT NULL, `text` TEXT NOT NULL, `status` TEXT NOT NULL, `due_at` INTEGER, `source_conversation_id` TEXT, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        "CREATE INDEX IF NOT EXISTS `index_commitment_status` ON `commitment` (`status`)",
        "CREATE INDEX IF NOT EXISTS `index_commitment_due_at` ON `commitment` (`due_at`)",
        // index_artifacts_parent_id is created by the guarded v39 backfill
        // (stamp path) or by the 38->39 auto-migration (legacy path), never before its column.
        "CREATE TABLE IF NOT EXISTS `memory_revision` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `memory_id` INTEGER NOT NULL, `content` TEXT NOT NULL, `valid_from` INTEGER, `valid_to` INTEGER NOT NULL, `reason` TEXT NOT NULL, `source_conversation_id` TEXT, `created_at` INTEGER NOT NULL)",
        "CREATE INDEX IF NOT EXISTS `index_memory_revision_memory_id` ON `memory_revision` (`memory_id`)",
        "CREATE TABLE IF NOT EXISTS `memory_entities` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `assistant_id` TEXT NOT NULL, `name` TEXT NOT NULL, `normalized_name` TEXT NOT NULL, `type` TEXT NOT NULL, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_memory_entities_assistant_id_normalized_name` ON `memory_entities` (`assistant_id`, `normalized_name`)",
        "CREATE TABLE IF NOT EXISTS `memory_entity_link` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `memory_id` INTEGER NOT NULL, `entity_id` INTEGER NOT NULL)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_memory_entity_link_memory_id_entity_id` ON `memory_entity_link` (`memory_id`, `entity_id`)",
        // v42 - Her Own Life (The Study): her_project + her_project_log + her_session.
        // Pure table additions, DDL verbatim from app/schemas/.../42.json ({TABLE_NAME} -> real name).
        "CREATE TABLE IF NOT EXISTS `her_project` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `kind` TEXT NOT NULL, `goal` TEXT NOT NULL, `status` TEXT NOT NULL, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, `archived_at` INTEGER, `conversation_id` TEXT, `workspace_id` TEXT, `source_assistant_id` TEXT, PRIMARY KEY(`id`))",
        "CREATE INDEX IF NOT EXISTS `index_her_project_status` ON `her_project` (`status`)",
        "CREATE TABLE IF NOT EXISTS `her_project_log` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `project_id` TEXT NOT NULL, `entry_type` TEXT NOT NULL, `content` TEXT NOT NULL, `evidence_ref` TEXT, `session_run_id` TEXT, `created_at` INTEGER NOT NULL)",
        "CREATE INDEX IF NOT EXISTS `index_her_project_log_project_id_created_at` ON `her_project_log` (`project_id`, `created_at`)",
        "CREATE TABLE IF NOT EXISTS `her_session` (`id` TEXT NOT NULL, `project_id` TEXT NOT NULL, `started_at` INTEGER NOT NULL, `finished_at` INTEGER, `outcome` TEXT, `steps` INTEGER NOT NULL, `tokens_used` INTEGER NOT NULL, `note` TEXT, PRIMARY KEY(`id`))",
        "CREATE INDEX IF NOT EXISTS `index_her_session_project_id_started_at` ON `her_session` (`project_id`, `started_at`)",
        // v51 - cron approvals (parked headless runs awaiting a user decision). A
        // genuinely fork-only table; created in its ORIGINAL v51 shape (no later
        // migration touches it) so a stamped pre-v51 file gains it BEFORE Room's
        // identity stamp - Room never runs the 50->51 migration on the stamp path.
        // DDL verbatim from app/schemas/.../51.json.
        "CREATE TABLE IF NOT EXISTS `cron_approvals` (`id` TEXT NOT NULL, `jobId` TEXT NOT NULL, `conversationId` TEXT NOT NULL, `toolName` TEXT NOT NULL, `argsJson` TEXT NOT NULL, `runId` TEXT, `createdAtMs` INTEGER NOT NULL, `status` TEXT NOT NULL, `resolvedAtMs` INTEGER, PRIMARY KEY(`id`))",
        "CREATE INDEX IF NOT EXISTS `index_cron_approvals_jobId` ON `cron_approvals` (`jobId`)",
        "CREATE INDEX IF NOT EXISTS `index_cron_approvals_status` ON `cron_approvals` (`status`)",
        // v56 `room_tasks`. A restored file is stamped straight to
        // EXPECTED_VERSION, so Room's 55->56 auto-migration never runs on that path; the DDL is
        // verbatim from app/schemas/.../56.json (created_at_ms/updated_at_ms/attempts are NOT NULL,
        // everything else nullable, PK id).
        "CREATE TABLE IF NOT EXISTS `room_tasks` (`id` TEXT NOT NULL, `conversation_id` TEXT NOT NULL, `round_id` TEXT, `title` TEXT NOT NULL, `detail` TEXT, `owner_member` TEXT, `status` TEXT NOT NULL, `blocked_on` TEXT, `result` TEXT, `created_by` TEXT, `attempts` INTEGER NOT NULL, `claimed_at_ms` INTEGER, `lease_until_ms` INTEGER, `run_id` TEXT, `created_at_ms` INTEGER NOT NULL, `updated_at_ms` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        "CREATE INDEX IF NOT EXISTS `idx_room_tasks_conversation` ON `room_tasks` (`conversation_id`)",
        "CREATE INDEX IF NOT EXISTS `idx_room_tasks_status` ON `room_tasks` (`status`)",
        "CREATE INDEX IF NOT EXISTS `idx_room_tasks_owner` ON `room_tasks` (`owner_member`)",
        // v57 `background_usage`, verbatim from app/schemas/.../57.json (a restored file never runs 56->57).
        "CREATE TABLE IF NOT EXISTS `background_usage` (`day` TEXT NOT NULL, `source` TEXT NOT NULL, `conversation_id` TEXT NOT NULL, `model_id` TEXT NOT NULL, `calls` INTEGER NOT NULL, `prompt_tokens` INTEGER NOT NULL, `completion_tokens` INTEGER NOT NULL, `cached_tokens` INTEGER NOT NULL, `cache_write_tokens` INTEGER NOT NULL, `reported_cost_usd` REAL NOT NULL, PRIMARY KEY(`day`, `source`, `conversation_id`, `model_id`))",
        // v60 `memory_trash` ("Recently deleted"), verbatim from app/schemas/.../60.json.
        "CREATE TABLE IF NOT EXISTS `memory_trash` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `original_id` INTEGER NOT NULL, `assistant_id` TEXT NOT NULL, `content` TEXT NOT NULL, `tags` TEXT, `pinned` INTEGER NOT NULL, `created_at` INTEGER, `source_conversation_id` TEXT, `entity_ids` TEXT NOT NULL, `deleted_at` INTEGER NOT NULL, `reason` TEXT NOT NULL)",
        // v61 `research_checkpoint` (where a background deep run stood), verbatim from 61.json.
        "CREATE TABLE IF NOT EXISTS `research_checkpoint` (`run_id` TEXT NOT NULL, `state_json` TEXT NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`run_id`))",
        // v62 `room_claims` (a room's claims list), verbatim from 62.json.
        "CREATE TABLE IF NOT EXISTS `room_claims` (`id` TEXT NOT NULL, `conversation_id` TEXT NOT NULL, `kind` TEXT NOT NULL, `text` TEXT NOT NULL, `author` TEXT, `source` TEXT, `status` TEXT NOT NULL, `backed_by` TEXT, `disputed_by` TEXT, `dispute` TEXT, `created_at_ms` INTEGER NOT NULL, `updated_at_ms` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        "CREATE INDEX IF NOT EXISTS `idx_room_claims_conversation` ON `room_claims` (`conversation_id`)",
        // v63 - the memory upgrade's eleven side tables, verbatim from 63.json.
        "CREATE TABLE IF NOT EXISTS `memory_belief` (`memory_id` INTEGER NOT NULL, `source_type` TEXT NOT NULL, `hedge` TEXT, `conf0` REAL NOT NULL, `confidence` REAL NOT NULL, `support` INTEGER NOT NULL DEFAULT 0, `against` INTEGER NOT NULL DEFAULT 0, `did_k` INTEGER, `did_n` INTEGER, `dimension` TEXT, `test_json` TEXT, `last_tested_at` INTEGER, `next_test_at` INTEGER, `test_interval_days` REAL, `test_passes` INTEGER NOT NULL DEFAULT 0, `test_fails` INTEGER NOT NULL DEFAULT 0, `labile_until` INTEGER, `hyper_stage` INTEGER NOT NULL DEFAULT 0, `hyper_due_at` INTEGER, `hyper_revision_id` INTEGER, `quiet` INTEGER NOT NULL DEFAULT 0, `asked_at` INTEGER, `lang` TEXT, `backfilled` INTEGER NOT NULL DEFAULT 0, `meta_json` TEXT, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`memory_id`))",
        "CREATE INDEX IF NOT EXISTS `index_memory_belief_next_test_at` ON `memory_belief` (`next_test_at`)",
        "CREATE INDEX IF NOT EXISTS `index_memory_belief_source_type` ON `memory_belief` (`source_type`)",
        "CREATE TABLE IF NOT EXISTS `memory_evidence` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `memory_id` INTEGER NOT NULL, `polarity` INTEGER NOT NULL, `channel` TEXT NOT NULL, `independence_key` TEXT NOT NULL, `weight` REAL NOT NULL, `source_conversation_id` TEXT, `ref` TEXT, `note` TEXT, `at_ms` INTEGER NOT NULL)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_memory_evidence_memory_id_independence_key` ON `memory_evidence` (`memory_id`, `independence_key`)",
        "CREATE INDEX IF NOT EXISTS `index_memory_evidence_memory_id` ON `memory_evidence` (`memory_id`)",
        "CREATE TABLE IF NOT EXISTS `behavior_event` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `dedupe_key` TEXT NOT NULL, `kind` TEXT NOT NULL, `at_ms` INTEGER NOT NULL, `source_conversation_id` TEXT, `chat_type` TEXT, `model_id` TEXT, `subject` TEXT, `features_json` TEXT, `excerpt` TEXT)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_behavior_event_dedupe_key` ON `behavior_event` (`dedupe_key`)",
        "CREATE INDEX IF NOT EXISTS `index_behavior_event_kind_at_ms` ON `behavior_event` (`kind`, `at_ms`)",
        "CREATE TABLE IF NOT EXISTS `forecast` (`id` TEXT NOT NULL, `made_at` INTEGER NOT NULL, `target_day` TEXT NOT NULL, `area` TEXT NOT NULL, `type` TEXT NOT NULL, `params_json` TEXT NOT NULL, `statement` TEXT NOT NULL, `probability` REAL NOT NULL, `baseline` REAL, `based_on` TEXT, `status` TEXT NOT NULL, `outcome` REAL, `brier` REAL, `scored_at` INTEGER, `evidence_note` TEXT, `model_id` TEXT, PRIMARY KEY(`id`))",
        "CREATE INDEX IF NOT EXISTS `index_forecast_target_day` ON `forecast` (`target_day`)",
        "CREATE INDEX IF NOT EXISTS `index_forecast_area_status` ON `forecast` (`area`, `status`)",
        "CREATE TABLE IF NOT EXISTS `intention_cue` (`commitment_id` TEXT NOT NULL, `cue_type` TEXT NOT NULL, `cue_json` TEXT NOT NULL, `state` TEXT NOT NULL, `origin` TEXT NOT NULL, `armed_at` INTEGER, `fired_at` INTEGER, `fire_count` INTEGER NOT NULL DEFAULT 0, `last_exposure_at` INTEGER, `exposures` INTEGER NOT NULL DEFAULT 0, `expires_at` INTEGER, `meta_json` TEXT, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`commitment_id`))",
        "CREATE INDEX IF NOT EXISTS `index_intention_cue_state` ON `intention_cue` (`state`)",
        "CREATE TABLE IF NOT EXISTS `memory_idea` (`memory_id` INTEGER NOT NULL, `status` TEXT NOT NULL, `status_reason` TEXT, `origin_type` TEXT NOT NULL, `origin_ref` TEXT, `parent_memory_id` INTEGER, `revival_condition` TEXT, `revival_hits_json` TEXT, `last_checked_at` INTEGER, `watch_question` TEXT, `meta_json` TEXT, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`memory_id`))",
        "CREATE INDEX IF NOT EXISTS `index_memory_idea_status` ON `memory_idea` (`status`)",
        "CREATE INDEX IF NOT EXISTS `index_memory_idea_parent_memory_id` ON `memory_idea` (`parent_memory_id`)",
        "CREATE TABLE IF NOT EXISTS `app_usage_day` (`day` TEXT NOT NULL, `package` TEXT NOT NULL, `foreground_ms` INTEGER NOT NULL, `launches` INTEGER NOT NULL, `first_at` INTEGER, `last_at` INTEGER, PRIMARY KEY(`day`, `package`))",
        "CREATE TABLE IF NOT EXISTS `place_visit` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `day` TEXT NOT NULL, `place_key` TEXT NOT NULL, `label` TEXT, `arrived_at` INTEGER NOT NULL, `left_at` INTEGER, `source` TEXT NOT NULL)",
        "CREATE INDEX IF NOT EXISTS `index_place_visit_day` ON `place_visit` (`day`)",
        "CREATE INDEX IF NOT EXISTS `index_place_visit_place_key` ON `place_visit` (`place_key`)",
        "CREATE TABLE IF NOT EXISTS `known_place` (`place_key` TEXT NOT NULL, `label` TEXT, `named_by_owner` INTEGER NOT NULL DEFAULT 0, `lat` REAL NOT NULL, `lng` REAL NOT NULL, `visits` INTEGER NOT NULL DEFAULT 0, `last_seen_at` INTEGER, PRIMARY KEY(`place_key`))",
        "CREATE TABLE IF NOT EXISTS `observation_coverage` (`day` TEXT NOT NULL, `channel` TEXT NOT NULL, `covered_minutes` INTEGER NOT NULL, `gap_note` TEXT, PRIMARY KEY(`day`, `channel`))",
        "CREATE TABLE IF NOT EXISTS `self_model` (`scope` TEXT NOT NULL, `text` TEXT NOT NULL, `inputs_hash` TEXT NOT NULL, `built_at` INTEGER NOT NULL, `lessons_json` TEXT, PRIMARY KEY(`scope`))",
        // v64 - "Recently deleted" chats (chat_bin + chat_bin_node), verbatim from 64.json.
        "CREATE TABLE IF NOT EXISTS `chat_bin` (`conversation_id` TEXT NOT NULL, `assistant_id` TEXT NOT NULL, `assistant_name` TEXT NOT NULL, `title` TEXT NOT NULL, `message_count` INTEGER NOT NULL, `conversation_json` TEXT NOT NULL, `file_urls` TEXT NOT NULL, `deleted_at` INTEGER NOT NULL, `reason` TEXT NOT NULL, PRIMARY KEY(`conversation_id`))",
        "CREATE INDEX IF NOT EXISTS `index_chat_bin_deleted_at` ON `chat_bin` (`deleted_at`)",
        "CREATE TABLE IF NOT EXISTS `chat_bin_node` (`id` TEXT NOT NULL, `conversation_id` TEXT NOT NULL, `node_index` INTEGER NOT NULL, `messages` TEXT NOT NULL, `select_index` INTEGER NOT NULL, `branch_owner` TEXT, `branched` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`))",
        "CREATE INDEX IF NOT EXISTS `index_chat_bin_node_conversation_id` ON `chat_bin_node` (`conversation_id`)",
        // v65 - pinned approvals, the notification history, the media ledger, verbatim from 65.json.
        "CREATE TABLE IF NOT EXISTS `pinned_grants` (`id` TEXT NOT NULL, `owner_kind` TEXT NOT NULL, `owner_id` TEXT NOT NULL, `kind` TEXT NOT NULL, `tool` TEXT NOT NULL, `args_canonical` TEXT, `content_hash` TEXT NOT NULL, `created_at_ms` INTEGER NOT NULL, `mac` TEXT NOT NULL, PRIMARY KEY(`id`))",
        "CREATE TABLE IF NOT EXISTS `notification_history` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `key` TEXT NOT NULL, `package_name` TEXT NOT NULL, `label` TEXT NOT NULL, `title` TEXT NOT NULL, `text` TEXT NOT NULL, `sub_text` TEXT NOT NULL, `post_time_ms` INTEGER NOT NULL, `action_titles` TEXT NOT NULL)",
        "CREATE INDEX IF NOT EXISTS `index_notification_history_post_time_ms` ON `notification_history` (`post_time_ms`)",
        "CREATE INDEX IF NOT EXISTS `index_notification_history_key` ON `notification_history` (`key`)",
        "CREATE TABLE IF NOT EXISTS `media_ledger` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `conversation_id` TEXT, `kind` TEXT NOT NULL, `service` TEXT NOT NULL, `count` INTEGER NOT NULL, `day` TEXT NOT NULL, `at_ms` INTEGER NOT NULL)",
        "CREATE INDEX IF NOT EXISTS `index_media_ledger_day` ON `media_ledger` (`day`)",
        // v66 - a binned chat's side rows (the same statements as Migration_65_66).
        V66Schema.CHAT_BIN_LINK_TABLE,
        V66Schema.CHAT_BIN_LINK_INDEX,
    )

    /**
     * Indices the fork's 27->28 auto-migration adds on tables that already exist before that
     * step (`ConversationEntity`, `MemoryEntity`) or that [FORK_ONLY_DDL] just created fresh
     * (`scheduled_jobs`, `scheduled_job_runs`). That migration is a pure schema diff compiled
     * from app/schemas/.../27.json and 28.json, so it never runs on the "already current" path
     * below, which stamps the file straight to [EXPECTED_VERSION]: the indices would otherwise
     * be silently missing (issue #60, `Found: indices = {}` on `ConversationEntity`). Every
     * statement is `IF NOT EXISTS`, so running this against a database that already has the
     * indices - including a genuine backup already on v30 - is a safe no-op that touches no data.
     */
    internal val BACKFILL_INDEX_DDL: List<String> = listOf(
        "CREATE INDEX IF NOT EXISTS `index_ConversationEntity_assistant_id_is_pinned_update_at` ON `ConversationEntity` (`assistant_id`, `is_pinned`, `update_at`)",
        "CREATE INDEX IF NOT EXISTS `index_ConversationEntity_is_pinned_update_at` ON `ConversationEntity` (`is_pinned`, `update_at`)",
        // Recency index for global `ORDER BY update_at` reads; a
        // stamped older file carries the table without it.
        "CREATE INDEX IF NOT EXISTS `index_ConversationEntity_update_at` ON `ConversationEntity` (`update_at`)",
        "CREATE INDEX IF NOT EXISTS `index_MemoryEntity_assistant_id` ON `MemoryEntity` (`assistant_id`)",
        "CREATE INDEX IF NOT EXISTS `index_scheduled_jobs_enabled` ON `scheduled_jobs` (`enabled`)",
        "CREATE INDEX IF NOT EXISTS `index_scheduled_job_runs_jobId_startedAtMs` ON `scheduled_job_runs` (`jobId`, `startedAtMs`)",
        "CREATE INDEX IF NOT EXISTS `index_scheduled_job_runs_jobId_outcome` ON `scheduled_job_runs` (`jobId`, `outcome`)",
        // SOTA round - v37 derived-cache indices (created alongside their tables above).
        "CREATE INDEX IF NOT EXISTS `index_MessageEmbeddingEntity_conversation_id` ON `MessageEmbeddingEntity` (`conversation_id`)",
        "CREATE INDEX IF NOT EXISTS `index_ProviderTelemetryEntity_ts` ON `ProviderTelemetryEntity` (`ts`)",
        // Fork-table index additions (their tables are created above,
        // so pre-creating these before the legacy chain is safe too).
        // The MessageEmbeddingEntity(model, effective_at) index is NOT here:
        // `effective_at` is added later in this function, so creating the index in this list
        // made every pre-v52 restore throw "no such column" and roll back the whole
        // reconcile transaction. It is created after the column backfill (guarded).
        "CREATE INDEX IF NOT EXISTS `index_scheduled_job_runs_startedAtMs` ON `scheduled_job_runs` (`startedAtMs`)",
        "CREATE INDEX IF NOT EXISTS `index_her_project_updated_at` ON `her_project` (`updated_at`)",
        "CREATE INDEX IF NOT EXISTS `index_her_project_log_created_at` ON `her_project_log` (`created_at`)",
    )

    /**
     * Testable core of [reconcile]: operate on the raw db file at [dbFile] directly, so a test
     * can exercise it against a temp file instead of the app's live `rikka_hub` database.
     */
    internal fun reconcileDatabaseFile(dbFile: File) {
        if (!dbFile.exists()) {
            Log.i(TAG, "reconcile: no database file at ${dbFile.absolutePath}, skipping")
            return
        }
        try {
            SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READWRITE,
            ).use { db ->
                val version = db.version // PRAGMA user_version
                if (version > EXPECTED_VERSION) {
                    Log.w(TAG, "reconcile: backup db version $version is newer than $EXPECTED_VERSION; leaving untouched")
                    return
                }

                // A file whose shared schema already matches the fork's current schema must not
                // be migrated: Room would replay the fork's 24->27 auto-migrations and re-ADD
                // columns the file already has, crashing with "duplicate column name" (an
                // upstream 2.4.x backup stamps user_version 24 but carries every modern column;
                // see issues #10, #11). Detect that case by the sentinel columns those very
                // migrations add.
                val sentinelsPresent = MODERN_SENTINEL_DDL.count { (column, _) ->
                    hasColumn(db, "ConversationEntity", column)
                }
                val sentinelState = modernSentinelState(sentinelsPresent, MODERN_SENTINEL_DDL.size)
                val alreadyCurrent = sentinelState == ModernSentinelState.FULL

                db.beginTransaction()
                try {
                    FORK_ONLY_DDL.forEach(db::execSQL)
                    BACKFILL_INDEX_DDL.forEach(db::execSQL)

                    if (version == EXPECTED_VERSION || sentinelState != ModernSentinelState.NONE) {
                        // P-4 - partially-modern files (upstream >=2.2.6 but <2.4, or any
                        // file carrying a subset of the sentinels): the replay for their
                        // family would duplicate-ADD the columns they already carry, so
                        // they normalize here instead. Fill in the pieces of the 2.2.6->2.4
                        // window the fork's 24->27 auto-migrations would have added - each
                        // guarded, each a no-op for files (and FULL files) that already
                        // carry it.
                        if (sentinelState != ModernSentinelState.FULL) {
                            MODERN_SENTINEL_DDL.forEach { (column, ddl) ->
                                if (!hasColumn(db, "ConversationEntity", column)) {
                                    db.execSQL(ddl)
                                }
                            }
                            MODERN_SHARED_TABLE_DDL.forEach(db::execSQL)
                        }
                        // v29 adds this table and v30 adds the chat_model_id column below,
                        // both through Room auto-migrations. Imported upstream databases and
                        // genuine v27/v28 fork databases are stamped straight to
                        // EXPECTED_VERSION here, so create/add them before installing the
                        // identity for EXPECTED_VERSION.
                        db.execSQL(CONTEXT_COMPACTION_DDL)
                        if (!hasColumn(db, "ConversationEntity", "chat_model_id")) {
                            db.execSQL(
                                "ALTER TABLE `ConversationEntity` ADD COLUMN `chat_model_id` TEXT NOT NULL DEFAULT ''"
                            )
                        }
                        // A restored file without a `workspaces` table (pre-2.3 upstream) has
                        // nothing to add this column to; running the ALTER would fail and roll
                        // back the whole transaction, so only attempt it when the table exists.
                        if (tableExists(db, "workspaces") &&
                            !hasColumn(db, "workspaces", "shell_compatibility_mode")
                        ) {
                            db.execSQL(SHELL_COMPATIBILITY_MODE_DDL)
                        }
                        // The real table name is
                        // `MemoryEntity`: sqlite_master compares names case-sensitively
                        // (BINARY), so the previous lowercase probe never matched and
                        // ALL five memory backfills below were silently skipped on every
                        // stamped restore (leaving up to 10 missing columns).
                        // Phase 9.1 - v32 provenance columns on the shared `MemoryEntity`
                        // table; guarded per column so an already-backfilled file is a no-op.
                        if (tableExists(db, "MemoryEntity")) {
                            MEMORY_PROVENANCE_DDL.forEach { (column, ddl) ->
                                if (!hasColumn(db, "MemoryEntity", column)) {
                                    db.execSQL(ddl)
                                }
                            }
                        }
                        // Wire-up round - v34 embedding columns, same shared table + guard.
                        if (tableExists(db, "MemoryEntity")) {
                            MEMORY_EMBEDDING_DDL.forEach { (column, ddl) ->
                                if (!hasColumn(db, "MemoryEntity", column)) {
                                    db.execSQL(ddl)
                                }
                            }
                        }
                        // Memory round - v36 pin/usage columns, same shared table + guard.
                        if (tableExists(db, "MemoryEntity")) {
                            MEMORY_USAGE_DDL.forEach { (column, ddl) ->
                                if (!hasColumn(db, "MemoryEntity", column)) {
                                    db.execSQL(ddl)
                                }
                            }
                        }
                        // Memory SOTA program - v40 review-queue column on the shared memory
                        // table; guarded so an already-migrated file is a no-op.
                        if (tableExists(db, "MemoryEntity") &&
                            !hasColumn(db, "MemoryEntity", "reviewed_at")
                        ) {
                            db.execSQL("ALTER TABLE `MemoryEntity` ADD COLUMN `reviewed_at` INTEGER")
                        }
                        // Memory SOTA program - v41 tags column on the shared memory table;
                        // guarded so an already-migrated file is a no-op.
                        if (tableExists(db, "MemoryEntity") &&
                            !hasColumn(db, "MemoryEntity", "tags")
                        ) {
                            db.execSQL("ALTER TABLE `MemoryEntity` ADD COLUMN `tags` TEXT")
                        }
                        // Research round - v36 stage column on the fork-only research table.
                        if (tableExists(db, "ResearchRunEntity") &&
                            !hasColumn(db, "ResearchRunEntity", "stage")
                        ) {
                            db.execSQL("ALTER TABLE `ResearchRunEntity` ADD COLUMN `stage` TEXT")
                        }
                        // v50 incognito marker on the shared Conversation
                        // table; guarded so an already-migrated file is a no-op.
                        if (tableExists(db, "ConversationEntity") &&
                            !hasColumn(db, "ConversationEntity", "is_ephemeral")
                        ) {
                            db.execSQL(
                                "ALTER TABLE `ConversationEntity` ADD COLUMN `is_ephemeral` INTEGER NOT NULL DEFAULT 0"
                            )
                        }
                        // SOTA round - v37 per-conversation memory override on the shared
                        // ConversationEntity table; guarded so an already-migrated file is a no-op.
                        if (tableExists(db, "ConversationEntity") &&
                            !hasColumn(db, "ConversationEntity", "memory_enabled")
                        ) {
                            db.execSQL(
                                "ALTER TABLE `ConversationEntity` ADD COLUMN `memory_enabled` TEXT NOT NULL DEFAULT ''"
                            )
                        }
                        // Artifacts v2 - v39 revision columns on the fork-only artifacts
                        // table (parent_id + version); guarded so an already-migrated file
                        // is a no-op, and the index is re-asserted idempotently.
                        if (tableExists(db, "artifacts")) {
                            if (!hasColumn(db, "artifacts", "parent_id")) {
                                db.execSQL("ALTER TABLE `artifacts` ADD COLUMN `parent_id` TEXT")
                            }
                            if (!hasColumn(db, "artifacts", "version")) {
                                db.execSQL("ALTER TABLE `artifacts` ADD COLUMN `version` INTEGER NOT NULL DEFAULT 1")
                            }
                            db.execSQL(
                                "CREATE INDEX IF NOT EXISTS `index_artifacts_parent_id` ON `artifacts` (`parent_id`)"
                            )
                            // Stable chain key; absent on pre-v53 rows.
                            // Backfill from the (then-current) title; renamed chains may fork
                            // once more on their next save (original derived title is lost).
                            if (!hasColumn(db, "artifacts", "chain_key")) {
                                db.execSQL("ALTER TABLE `artifacts` ADD COLUMN `chain_key` TEXT")
                                db.execSQL("UPDATE `artifacts` SET `chain_key` = `title`")
                            }
                            db.execSQL(
                                "CREATE INDEX IF NOT EXISTS `index_artifacts_chain_key` ON `artifacts` (`chain_key`)"
                            )
                        }
                        // v45/v46 column backfills for the
                        // already-current path (Room migrations never run here): restoring a
                        // <=v45 backup used to succeed then crash on the missing column.
                        LATE_COLUMN_BACKFILLS.forEach { (table, column, ddl) ->
                            if (tableExists(db, table) && !hasColumn(db, table, column)) {
                                db.execSQL(ddl)
                            }
                        }
                        // The materialized window timestamp on the
                        // fork's embedding cache. BOTH statements are required on the stamp
                        // path: the default 0 would drop every legacy row out of the search
                        // window (the ALTER-only list above cannot carry the UPDATE).
                        if (tableExists(db, "MessageEmbeddingEntity") &&
                            !hasColumn(db, "MessageEmbeddingEntity", "effective_at")
                        ) {
                            db.execSQL(
                                "ALTER TABLE `MessageEmbeddingEntity` ADD COLUMN `effective_at` INTEGER NOT NULL DEFAULT 0"
                            )
                            db.execSQL(
                                "UPDATE `MessageEmbeddingEntity` SET `effective_at` = COALESCE(`message_at`, `updated_at`)"
                            )
                        }
                        // v66 - the pending-tool flag, filled from the messages like Migration_65_66
                        // does: with the default 0 alone a restored chat waiting on him would not
                        // show as waiting until its next save.
                        if (tableExists(db, "message_node") && !hasColumn(db, "message_node", "has_pending_tool")) {
                            db.execSQL(V66Schema.ADD_HAS_PENDING_TOOL)
                            db.execSQL(V66Schema.FILL_HAS_PENDING_TOOL, arrayOf<Any>(PENDING_TOOL_JSON_MARKER))
                        }
                        // Index additions on SHARED tables (not created
                        // by FORK_ONLY_DDL), guarded on the table so a pre-table legacy file
                        // cannot crash the reconcile transaction (folder_id precedent).
                        if (tableExists(db, "GenMediaEntity")) {
                            db.execSQL(
                                "CREATE INDEX IF NOT EXISTS `index_GenMediaEntity_create_at` ON `GenMediaEntity` (`create_at`)"
                            )
                        }
                        if (tableExists(db, "message_node")) {
                            db.execSQL(
                                "CREATE INDEX IF NOT EXISTS `index_message_node_conversation_id_node_index` ON `message_node` (`conversation_id`, `node_index`)"
                            )
                        }
                        // v58 stashed-version index; the column comes from LATE_COLUMN_BACKFILLS above.
                        if (tableExists(db, "message_node") && hasColumn(db, "message_node", "branch_owner")) {
                            db.execSQL(
                                "CREATE INDEX IF NOT EXISTS `index_message_node_conversation_id_branch_owner` ON `message_node` (`conversation_id`, `branch_owner`)"
                            )
                        }
                        // v47 folder-paging index on the shared
                        // conversation table for stamped files (the 46->47 chain migration adds
                        // it on the legacy path). Guarded on the column: pre-2.4 files only
                        // gain folder_id via the sentinel backfill above, and a blind
                        // CREATE INDEX in BACKFILL_INDEX_DDL would crash the whole reconcile
                        // transaction on a true v24 file (caught by the legacy-path test).
                        if (tableExists(db, "ConversationEntity") &&
                            hasColumn(db, "ConversationEntity", "folder_id")
                        ) {
                            db.execSQL(
                                "CREATE INDEX IF NOT EXISTS `index_ConversationEntity_folder_id` ON `ConversationEntity` (`folder_id`)"
                            )
                        }
                        // Replicate the v42->43 index flip: the
                        // CREATE IF NOT EXISTS above is a no-op while the old UNIQUE index
                        // survives, and the UNIQUE constraint silently deletes revision rows
                        // on INSERT OR REPLACE (Migration_42_43's fix).
                        if (tableExists(db, "artifacts") &&
                            indexIsUnique(db, "artifacts", "index_artifacts_content_hash")
                        ) {
                            db.execSQL("DROP INDEX IF EXISTS `index_artifacts_content_hash`")
                            db.execSQL(
                                "CREATE INDEX IF NOT EXISTS `index_artifacts_content_hash` ON `artifacts` (`content_hash`)"
                            )
                        }
                        // No migration should run: the file is either already stamped at the
                        // fork's version, or it is an upstream file whose shared schema already
                        // matches it. Point Room's identity row and user_version at the fork so
                        // the integrity check passes now that every fork-only table is present.
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)"
                        )
                        db.execSQL(
                            "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES (42, ?)",
                            arrayOf(EXPECTED_IDENTITY_HASH),
                        )
                        if (version != EXPECTED_VERSION) {
                            // PRAGMA user_version is transactional (SQLiteOpenHelper sets it the
                            // same way inside its own upgrade transaction), so this commits or
                            // rolls back atomically with the DDL and identity row above.
                            db.version = EXPECTED_VERSION
                        }
                    }
                    // Ordering: this index needs the v52 column, which the
                    // stamp-path backfill above (or the legacy chain) creates. Guarded so a
                    // file that never reaches v52 cannot crash the transaction either.
                    if (tableExists(db, "MessageEmbeddingEntity") &&
                        hasColumn(db, "MessageEmbeddingEntity", "effective_at")
                    ) {
                        db.execSQL(
                            "CREATE INDEX IF NOT EXISTS `index_MessageEmbeddingEntity_model_effective_at` ON `MessageEmbeddingEntity` (`model`, `effective_at`)"
                        )
                    }
                    // The same for the v66 pending-tool index: its column comes from the stamp
                    // path above or from Migration_65_66 on the legacy chain.
                    if (tableExists(db, "message_node") && hasColumn(db, "message_node", "has_pending_tool")) {
                        db.execSQL(V66Schema.HAS_PENDING_TOOL_INDEX)
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                Log.i(TAG, "reconcile: reconciled imported db (version=$version, alreadyCurrent=$alreadyCurrent, sentinelState=$sentinelState)")
            }
        } catch (t: Throwable) {
            // Never let reconciliation break the restore. Worst case is the pre-existing
            // behaviour (a crash on next open); the user's rows are still on disk.
            Log.w(TAG, "reconcile: failed to reconcile imported db", t)
        }
    }

    /** True if [table] exists and has a column named [column]. Best-effort; false on error. */
    private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean {
        return try {
            db.rawQuery("PRAGMA table_info(`$table`)", null).use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                var found = false
                if (nameIndex >= 0) {
                    while (!found && cursor.moveToNext()) {
                        found = cursor.getString(nameIndex) == column
                    }
                }
                found
            }
        } catch (t: Throwable) {
            Log.w(TAG, "hasColumn: failed to inspect $table.$column", t)
            false
        }
    }

    /**
     * Whether [indexName] on [table] still carries the UNIQUE
     * flag (PRAGMA index_list); used to replicate the v42->43 non-unique flip on the
     * already-current path.
     */
    private fun indexIsUnique(db: SQLiteDatabase, table: String, indexName: String): Boolean =
        db.rawQuery("PRAGMA index_list(`$table`)", null).use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            val uniqueIndex = cursor.getColumnIndex("unique")
            while (cursor.moveToNext()) {
                if (cursor.getString(nameIndex) == indexName) {
                    return cursor.getInt(uniqueIndex) != 0
                }
            }
            false
        }

    /**
     * True if [table] exists. Best-effort; false on error.
     *
     * COLLATE NOCASE: sqlite_master.name uses BINARY
     * collation, so a case-mismatched probe returned false and silently skipped the
     * guarded backfills behind it. SQLite resolves table names case-insensitively
     * everywhere else (ALTER/PRAGMA), so this check must match that behavior.
     */
    private fun tableExists(db: SQLiteDatabase, table: String): Boolean {
        return try {
            db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? COLLATE NOCASE",
                arrayOf(table),
            ).use { cursor -> cursor.moveToFirst() }
        } catch (t: Throwable) {
            Log.w(TAG, "tableExists: failed to check $table", t)
            false
        }
    }
}
