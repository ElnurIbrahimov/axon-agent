package me.rerere.rikkahub.data.db

import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunDao
import me.rerere.rikkahub.data.db.dao.CronApprovalDao
import me.rerere.rikkahub.data.db.dao.ArtifactDAO
import me.rerere.rikkahub.data.db.dao.HerStudyDAO
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.CommitmentDao
import me.rerere.rikkahub.data.db.dao.RoomTaskDao
import me.rerere.rikkahub.data.db.dao.ConversationCompactionDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.FolderDAO
import me.rerere.rikkahub.data.db.dao.GenMediaDAO
import me.rerere.rikkahub.data.db.dao.ManagedFileDAO
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.dao.MessageEmbeddingDao
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.dao.ProviderTelemetryDao
import me.rerere.rikkahub.data.db.dao.ScheduledJobDao
import me.rerere.rikkahub.data.db.dao.ScheduledJobRunDao
import me.rerere.rikkahub.data.db.dao.SshHostDao
import me.rerere.rikkahub.data.db.dao.TelegramChatDao
import me.rerere.rikkahub.data.db.dao.VideoGenTaskDao
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.ArtifactEntity
import me.rerere.rikkahub.data.db.entity.HerProjectEntity
import me.rerere.rikkahub.data.db.entity.HerProjectLogEntity
import me.rerere.rikkahub.data.db.entity.HerSessionEntity
import me.rerere.rikkahub.data.db.entity.CronApprovalEntity
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.data.db.entity.ConversationCompactionEntity
import me.rerere.rikkahub.data.db.entity.FavoriteEntity
import me.rerere.rikkahub.data.db.entity.FolderEntity
import me.rerere.rikkahub.data.db.entity.GenMediaEntity
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityLinkEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityRow
import me.rerere.rikkahub.data.db.entity.MemoryRevisionEntity
import me.rerere.rikkahub.data.db.entity.MessageEmbeddingEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.entity.ProviderTelemetryEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.db.migrations.Migration_16_17
import me.rerere.rikkahub.data.db.migrations.Migration_20_21
import me.rerere.rikkahub.data.db.migrations.Migration_21_22
import me.rerere.rikkahub.data.db.migrations.Migration_22_23
import me.rerere.rikkahub.data.db.migrations.Migration_8_9
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.data.db.dao.ResearchRunDao
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity
import me.rerere.rikkahub.workflow.db.WorkflowDao
import me.rerere.rikkahub.workflow.db.WorkflowEntity
import me.rerere.rikkahub.workflow.db.WorkflowRunDao
import me.rerere.rikkahub.workflow.db.WorkflowRunEntity

/**
 * The current Room schema version as a runtime constant, so the
 * restore guard can explain a newer-schema backup instead of surfacing Room's raw downgrade
 * error. Must equal the `version =` argument below (pinned by NewerBackupSchemaTest).
 */
const val DATABASE_SCHEMA_VERSION = 66

@Database(
    entities = [
        ConversationEntity::class,
        ConversationCompactionEntity::class,
        MemoryEntity::class,
        MemoryRevisionEntity::class,
        MemoryEntityRow::class,
        MemoryEntityLinkEntity::class,
        GenMediaEntity::class,
        MessageNodeEntity::class,
        ManagedFileEntity::class,
        FavoriteEntity::class,
        ScheduledJobEntity::class,
        ScheduledJobRunEntity::class,
        SshHostEntity::class,
        TelegramChatEntity::class,
        WorkflowEntity::class,
        WorkflowRunEntity::class,
        AgentRun::class,
        WorkspaceEntity::class,
        FolderEntity::class,
        VideoGenTaskEntity::class,
        ResearchRunEntity::class,
        MessageEmbeddingEntity::class,
        ProviderTelemetryEntity::class,
        ArtifactEntity::class,
        HerProjectEntity::class,
        HerProjectLogEntity::class,
        HerSessionEntity::class,
        CommitmentEntity::class,
        // The room work board. A new TABLE is the one schema change
        // Room can auto-migrate without a spec: nothing existing is rewritten.
        RoomTaskEntity::class,
            CronApprovalEntity::class,
        // v57 - model calls made outside a chat turn, summed per day, kind, chat and model.
        me.rerere.rikkahub.data.db.entity.BackgroundUsageEntity::class,
        // v60 - "Recently deleted": every deleted memory, kept 30 days for restore.
        me.rerere.rikkahub.data.db.entity.MemoryTrashEntity::class,
        // v61 - where a background deep research run stood, so a stopped run resumes.
        me.rerere.rikkahub.data.db.entity.ResearchCheckpointEntity::class,
        // v62 - a room's claims list: claims, who backs or disputes them, and decisions.
        me.rerere.rikkahub.data.db.entity.RoomClaimEntity::class,
        // v63 - memory beliefs, evidence, say-do events, forecasts, cues, ideas, day logs, self-model.
        me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity::class,
        me.rerere.rikkahub.data.db.entity.MemoryEvidenceEntity::class,
        me.rerere.rikkahub.data.db.entity.BehaviorEventEntity::class,
        me.rerere.rikkahub.data.db.entity.ForecastEntity::class,
        me.rerere.rikkahub.data.db.entity.IntentionCueEntity::class,
        me.rerere.rikkahub.data.db.entity.MemoryIdeaEntity::class,
        me.rerere.rikkahub.data.db.entity.AppUsageDayEntity::class,
        me.rerere.rikkahub.data.db.entity.PlaceVisitEntity::class,
        me.rerere.rikkahub.data.db.entity.KnownPlaceEntity::class,
        me.rerere.rikkahub.data.db.entity.ObservationCoverageEntity::class,
        me.rerere.rikkahub.data.db.entity.SelfModelEntity::class,
        // v64 - "Recently deleted" chats, kept 30 days (new tables only).
        me.rerere.rikkahub.data.db.entity.ChatBinEntity::class,
        me.rerere.rikkahub.data.db.entity.ChatBinNodeEntity::class,
        // v65 - pinned approvals, the 3-day notification history, the media spending ledger.
        me.rerere.rikkahub.data.db.entity.PinnedGrantEntity::class,
        me.rerere.rikkahub.data.db.entity.NotificationHistoryEntity::class,
        me.rerere.rikkahub.data.db.entity.MediaLedgerEntity::class,
        // v66 - a binned chat's side rows (Migration_65_66 also adds message_node.has_pending_tool).
        me.rerere.rikkahub.data.db.entity.ChatBinLinkEntity::class,
],
    version = 66,
    autoMigrations = [
        AutoMigration(from = 1, to = 2),
        AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4),
        AutoMigration(from = 4, to = 5),
        AutoMigration(from = 5, to = 6),
        AutoMigration(from = 7, to = 8),
        AutoMigration(from = 8, to = 9, spec = Migration_8_9::class),
        AutoMigration(from = 9, to = 10),
        AutoMigration(from = 10, to = 11),
        AutoMigration(from = 12, to = 13),
        AutoMigration(from = 16, to = 17, spec = Migration_16_17::class),
        AutoMigration(from = 17, to = 18),
        AutoMigration(from = 18, to = 19),
        AutoMigration(from = 19, to = 20),
        AutoMigration(from = 20, to = 21, spec = Migration_20_21::class),
        AutoMigration(from = 21, to = 22, spec = Migration_21_22::class),
        AutoMigration(from = 22, to = 23, spec = Migration_22_23::class),
        // v25: upstream 2.2.6 added conversation-level custom_system_prompt / mode_injection_ids
        // / lorebook_ids columns (all carry defaultValue, so a plain auto-migration suffices).
        AutoMigration(from = 24, to = 25),
        // v26: the 2.3.1 merge brings upstream's workspaces table (WorkspaceEntity). Existing
        // fork users never had it, so Room auto-creates the table on this step.
        AutoMigration(from = 25, to = 26),
        // v27: upstream 2.4.x added conversation folders (FolderEntity -> conversation_folder
        // table) plus a folder_id column on ConversationEntity (defaultValue ""). Both are pure
        // additions; upstream numbered it as their v24, folded into the fork's version space here.
        AutoMigration(from = 26, to = 27),
        // v28: indices only. Conversation listing, assistant memory lookup, the enabled-job
        // scan and per-job run history were all full table scans; see each entity for which
        // query shape its index covers. Pure additions, so Room generates the CREATE INDEX
        // statements itself.
        AutoMigration(from = 27, to = 28),
        // v29: the conversation_compaction table backing automatic context compaction. The
        // table is a pure addition and the original message nodes are left untouched, so Room
        // creates it outright. Numbered 29 rather than 28 because the fork's v28 was already
        // taken by the index migration above.
        AutoMigration(from = 28, to = 29),
        // v30: a chat_model_id column on ConversationEntity so subagent_dispatch's model_id
        // override (#28) survives ChatService.initializeConversation reloading the conversation
        // from Room. Nullable-equivalent (empty string default, matching folder_id), so a plain
        // auto-migration suffices.
        AutoMigration(from = 29, to = 30),
        // v31: the 2.5.1 merge brings upstream's workspace "Shell compatibility mode" flag,
        // adding a column to WorkspaceEntity. Hand-written as Migration_30_31 (registered in
        // AppDatabaseFactory) instead of a plain auto-migration: a database restored from an
        // upstream 2.5.x backup can already carry this column, and an unconditional ADD COLUMN
        // crash-loops the app on every launch (issue #105).
        // v32: provenance + recency columns on `memoryentity` (Phase 9.1) - all nullable,
        // so a plain auto-migration suffices. The reconciler backfills the same columns for
        // restored files that skip the migration chain.
        AutoMigration(from = 31, to = 32),
        // v33: the fork-only `VideoGenTaskEntity` table backing generate_video's
        // create->poll lifecycle. A pure table addition, so Room creates it outright.
        AutoMigration(from = 32, to = 33),
        // v34: nullable embedding + embedding_model columns on the shared `memoryentity`
        // table for semantic recall (wire-up round). Both nullable - auto-migration adds them.
        AutoMigration(from = 33, to = 34),
        // v35: the fork-only `ResearchRunEntity` table backing the deep_research tool
        // (persisted report + sources so a run survives process death and the chat card can
        // re-open it). A pure table addition, so Room creates it outright.
        AutoMigration(from = 34, to = 35),
        AutoMigration(from = 35, to = 36),
        // v37 (SOTA round): ConversationEntity.memory_enabled (per-conversation memory
        // override) + the two derived-cache tables (message_embeddings for semantic search,
        // provider_telemetry for latency samples). All additive; no destructive fallback.
        AutoMigration(from = 36, to = 37),
        // v38 (artifacts round): the user-saved artifact gallery table (HTML/SVG documents
        // from chat). A pure table addition, so Room creates it outright.
        AutoMigration(from = 37, to = 38),
        // v39 (artifacts v2): parent_id + version on the fork-only artifacts table for
        // revision chains. Additive columns (+ one index), so a plain auto-migration works.
        AutoMigration(from = 38, to = 39),
        // v40 (memory SOTA program): the memory_revision truth trail + reviewed_at on
        // memoryentity. New table + nullable column, so a plain auto-migration works.
        AutoMigration(from = 39, to = 40),
        // v41 (memory SOTA program): entity/link tables + the tags column. Additive.
        AutoMigration(from = 40, to = 41),
        // v42 (Her Own Life / The Study): her_project + her_project_log + her_session.
        // All-new tables, so a plain auto-migration works.
        AutoMigration(from = 41, to = 42),
        // v50: ConversationEntity.is_ephemeral (incognito marker).
        // Additive column with a default, so a plain auto-migration works.
        AutoMigration(from = 49, to = 50),
        AutoMigration(from = 50, to = 51),
        // v52: MessageEmbeddingEntity.effective_at + five index gaps.
        // Hand-written as Migration_51_52 (registered in AppDatabaseFactory): the
        // backfill UPDATE cannot be expressed as an auto-migration.
        // v54: scheduled_jobs.maxRunsPerDay for the per-job daily
        // run cap. Additive nullable column, so a plain auto-migration works.
        AutoMigration(from = 53, to = 54),
        // v56: `room_tasks`, the room work board. A brand-new table is
        // the one schema change Room auto-migrates correctly without a spec - nothing existing is
        // rewritten, and the reconciler's FORK_ONLY_DDL carries the same DDL for stamped restores.
        AutoMigration(from = 55, to = 56),
        // v57: `background_usage`, the cost ledger for calls outside a chat turn. A new table only.
        AutoMigration(from = 56, to = 57),
        // v58: message_node.branch_owner + branched (each version keeps its own later
        // messages) and ConversationEntity.reply_done_at + last_read_at (the unread dot).
        // Added columns with defaults and one index, so a plain auto-migration works.
        AutoMigration(from = 57, to = 58),
        // v59: ConversationEntity.room_config, a room's own settings as one JSON column.
        AutoMigration(from = 58, to = 59),
        // v60: memory_trash, the "Recently deleted" bin (a new table only).
        AutoMigration(from = 59, to = 60),
        // v61: research_checkpoint, where a background deep run stood (a new table only).
        AutoMigration(from = 60, to = 61),
        // v62: room_claims, a room's claims list (a new table only).
        AutoMigration(from = 61, to = 62),
        // v63: eleven new side tables for the memory upgrade (new tables only, no existing table changes).
        AutoMigration(from = 62, to = 63),
        // v64: chat_bin + chat_bin_node, the "Recently deleted" chats (new tables only).
        AutoMigration(from = 63, to = 64),
        // v65: pinned_grants, notification_history, media_ledger (new tables) and the nullable
        // scheduled_jobs.deliverTo column; no existing row is rewritten.
        AutoMigration(from = 64, to = 65),
        // v66: Migration_65_66 (registered in AppDatabaseMigrations) - the has_pending_tool
        // backfill is an UPDATE, which an auto-migration cannot express.

    ]
)
@TypeConverters(TokenUsageConverter::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDAO

    abstract fun conversationCompactionDao(): ConversationCompactionDAO

    abstract fun memoryDao(): MemoryDAO

    abstract fun genMediaDao(): GenMediaDAO

    abstract fun messageNodeDao(): MessageNodeDAO

    abstract fun messageEmbeddingDao(): MessageEmbeddingDao

    abstract fun providerTelemetryDao(): ProviderTelemetryDao

    abstract fun managedFileDao(): ManagedFileDAO

    abstract fun favoriteDao(): FavoriteDAO

    abstract fun scheduledJobDao(): ScheduledJobDao

    abstract fun scheduledJobRunDao(): ScheduledJobRunDao

    abstract fun commitmentDao(): CommitmentDao

    abstract fun backgroundUsageDao(): me.rerere.rikkahub.data.db.dao.BackgroundUsageDao

    abstract fun roomTaskDao(): RoomTaskDao

    abstract fun sshHostDao(): SshHostDao

    abstract fun telegramChatDao(): TelegramChatDao

    abstract fun workflowDao(): WorkflowDao

    abstract fun workflowRunDao(): WorkflowRunDao

    abstract fun agentRunDao(): AgentRunDao

    abstract fun workspaceDao(): WorkspaceDAO

    abstract fun folderDao(): FolderDAO

    abstract fun videoGenTaskDao(): VideoGenTaskDao

    abstract fun researchRunDao(): ResearchRunDao

    abstract fun researchCheckpointDao(): me.rerere.rikkahub.data.db.dao.ResearchCheckpointDao

    abstract fun roomClaimDao(): me.rerere.rikkahub.data.db.dao.RoomClaimDao

    abstract fun chatBinDao(): me.rerere.rikkahub.data.db.dao.ChatBinDao

    abstract fun pinnedGrantDao(): me.rerere.rikkahub.data.db.dao.PinnedGrantDao

    abstract fun notificationHistoryDao(): me.rerere.rikkahub.data.db.dao.NotificationHistoryDao

    abstract fun mediaLedgerDao(): me.rerere.rikkahub.data.db.dao.MediaLedgerDao

    abstract fun beliefDao(): me.rerere.rikkahub.data.db.dao.BeliefDao

    abstract fun behaviorDao(): me.rerere.rikkahub.data.db.dao.BehaviorDao

    abstract fun forecastDao(): me.rerere.rikkahub.data.db.dao.ForecastDao

    abstract fun intentionCueDao(): me.rerere.rikkahub.data.db.dao.IntentionCueDao

    abstract fun phoneLogDao(): me.rerere.rikkahub.data.db.dao.PhoneLogDao

    abstract fun cronApprovalDao(): CronApprovalDao

    abstract fun artifactDao(): ArtifactDAO

    abstract fun herStudyDao(): HerStudyDAO
}

object TokenUsageConverter {
    @TypeConverter
    fun fromTokenUsage(usage: TokenUsage?): String {
        return JsonInstant.encodeToString(usage)
    }

    @TypeConverter
    fun toTokenUsage(usage: String): TokenUsage? {
        return JsonInstant.decodeFromString(usage)
    }
}
