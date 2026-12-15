package me.rerere.rikkahub.data.db

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C01 - reconciliation coverage pins.
 *
 * The v51 restore crash (scheduled_jobs.askPolicy missing + cron_approvals never created
 * on the stamp path) shipped green because the JVM pins only covered version/hash and a
 * hardcoded subset of index families. These tests derive their expectations from the
 * newest exported schema instead: every fork-owned table must have a CREATE somewhere in
 * the reconciler's DDL, and every column of every fork-owned table must be covered by
 * (original create shape) + (guarded late backfills) + (guarded inline backfills).
 */
class ForkReconcilerCoverageTest {

    private fun findSchemaDir(): File {
        val candidates = listOf(
            File("schemas/me.rerere.rikkahub.data.db.AppDatabase"),
            File("app/schemas/me.rerere.rikkahub.data.db.AppDatabase"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("could not find the AppDatabase schema export directory, tried: $candidates")
    }

    private fun latestSchemaEntities(): List<JsonObject> {
        val dir = findSchemaDir()
        val file = dir.listFiles { f -> f.extension == "json" }
            ?.maxByOrNull { it.nameWithoutExtension.toIntOrNull() ?: -1 }
            ?: error("no schema JSON files under ${dir.absolutePath}")
        val root = Json.parseToJsonElement(file.readText().replace("\r\n", "\n")).jsonObject
        return root["database"]!!.jsonObject["entities"]!!.jsonArray.map { it.jsonObject }
    }

    /** Every exported schema, oldest first, as (version -> entities). */
    private fun allSchemaVersions(): List<Pair<Int, List<JsonObject>>> {
        val dir = findSchemaDir()
        return dir.listFiles { f -> f.extension == "json" }
            ?.mapNotNull { file ->
                val version = file.nameWithoutExtension.toIntOrNull() ?: return@mapNotNull null
                val root = Json.parseToJsonElement(file.readText().replace("\r\n", "\n")).jsonObject
                val entities = root["database"]!!.jsonObject["entities"]!!.jsonArray.map { it.jsonObject }
                version to entities
            }
            ?.sortedBy { it.first }
            ?: error("no schema JSON files under ${dir.absolutePath}")
    }

    /**
     * Tables the fork added on top of upstream; the reconciler must be able to CREATE each
     * (Room never runs the chain for stamped restores). Keep in step with FORK_ONLY_DDL /
     * CONTEXT_COMPACTION_DDL when a new fork table lands.
     */
    private val forkOwnedTables = listOf(
        "scheduled_jobs", "scheduled_job_runs", "ssh_hosts", "telegram_chats",
        "workflows", "workflow_runs", "agent_runs", "conversation_compaction",
        "VideoGenTaskEntity", "ResearchRunEntity", "MessageEmbeddingEntity",
        "ProviderTelemetryEntity", "artifacts", "commitment", "memory_revision",
        "memory_entities", "memory_entity_link", "her_project", "her_project_log",
        "her_session", "cron_approvals",
        // v63 - the memory upgrade's side tables.
        "memory_belief", "memory_evidence", "behavior_event", "forecast", "intention_cue",
        "memory_idea", "app_usage_day", "place_visit", "known_place", "observation_coverage",
        "self_model",
        // v64 - "Recently deleted" chats.
        "chat_bin", "chat_bin_node",
        // v65 - pinned approvals, notification history, media ledger.
        "pinned_grants", "notification_history", "media_ledger",
        // v66 - a binned chat's side rows.
        "chat_bin_link",
    )

    /**
     * Guarded inline backfills that live inside reconcileDatabaseFile rather than in the
     * list constants (table -> columns). Keep in step when adding branches there.
     */
    private val inlineGuardedColumns = mapOf(
        "ResearchRunEntity" to setOf("stage"),
        // deep-10 D4-F2 - the v38 create no longer pre-creates the v39/v53 columns; all
        // three are added by the guarded backfill in reconcileDatabaseFile (stamp path) or
        // by the legacy chain (auto-migration 38->39 + Migration_52_53).
        "artifacts" to setOf("parent_id", "version", "chain_key"),
        // deep-20 C13 (v52) - ALTER + backfill UPDATE live in the stamp branch.
        "MessageEmbeddingEntity" to setOf("effective_at"),
    )

    @Test
    fun `every fork-owned table has reconciler DDL`() {
        val allDdl = ImportedDatabaseReconciler.FORK_ONLY_DDL + ImportedDatabaseReconciler.CONTEXT_COMPACTION_DDL
        val created = allDdl.mapNotNull {
            Regex("CREATE TABLE IF NOT EXISTS `(\\w+)`").find(it)?.groupValues?.get(1)
        }.toSet()
        forkOwnedTables.forEach { table ->
            assertTrue("fork table `$table` has no CREATE in the reconciler DDL", table in created)
        }
    }

    @Test
    fun `every column of every fork-owned table is reconciler-covered`() {
        val entities = latestSchemaEntities()
        val ddl = ImportedDatabaseReconciler.FORK_ONLY_DDL + ImportedDatabaseReconciler.CONTEXT_COMPACTION_DDL
        for (table in forkOwnedTables) {
            val entity = entities.first { it["tableName"]!!.jsonPrimitive.content == table }
            val columns = entity["fields"]!!.jsonArray.map { it.jsonObject["columnName"]!!.jsonPrimitive.content }
            val create = ddl.first { it.contains("CREATE TABLE IF NOT EXISTS `$table`") }
            val createColumns = Regex("`(\\w+)`").findAll(create).map { it.groupValues[1] }.toSet() - table
            val lateColumns = ImportedDatabaseReconciler.LATE_COLUMN_BACKFILLS
                .filter { it.first == table }.map { it.second }.toSet()
            val covered = createColumns + lateColumns + (inlineGuardedColumns[table] ?: emptySet())
            val missing = columns.filterNot { it in covered }
            assertTrue(
                "`$table` columns with no reconciler coverage (stamped restores would crash " +
                    "on the first read): $missing",
                missing.isEmpty(),
            )
        }
    }

    /**
     * 2026-10-22 ten-lens L05-1 - the previous coverage test counted a column as covered when
     * it appeared in the reconciler's CREATE statement. FORK_ONLY_DDL only runs when the table
     * is ABSENT: on the stamp path an existing table keeps the shape the backup had, so only
     * the guarded late/inline backfills actually apply. Derive each table's baseline from the
     * schema history instead - every column added after the table first appeared must have a
     * late/inline backfill, or a stamped restore of an older file crashes on first read.
     */
    @Test
    fun `columns added after a fork table's debut are late-backfilled`() {
        val versions = allSchemaVersions()
        assertTrue("no schema exports found", versions.isNotEmpty())
        val latestEntities = versions.last().second
        val lateByTable = ImportedDatabaseReconciler.LATE_COLUMN_BACKFILLS
            .groupBy({ it.first }, { it.second })
            .mapValues { entry -> entry.value.toSet() }

        val problems = mutableListOf<String>()
        for (table in forkOwnedTables) {
            val latestEntity = latestEntities.firstOrNull {
                it["tableName"]!!.jsonPrimitive.content == table
            } ?: continue
            val latestColumns = latestEntity["fields"]!!.jsonArray
                .map { it.jsonObject["columnName"]!!.jsonPrimitive.content }
                .toSet()
            val debutEntity = versions.firstNotNullOfOrNull { (_, entities) ->
                entities.firstOrNull { it["tableName"]!!.jsonPrimitive.content == table }
            } ?: continue
            val baseline = debutEntity["fields"]!!.jsonArray
                .map { it.jsonObject["columnName"]!!.jsonPrimitive.content }
                .toSet()
            val added = latestColumns - baseline
            val covered = (lateByTable[table] ?: emptySet()) + (inlineGuardedColumns[table] ?: emptySet())
            val missing = added - covered
            if (missing.isNotEmpty()) {
                problems += "`$table` gained $added after its debut, not late-backfilled: $missing"
            }
        }
        assertTrue(
            "a stamped restore of an older file would crash on the first read of these " +
                "tables - add the columns to LATE_COLUMN_BACKFILLS (or an inline guard):\n" +
                problems.joinToString("\n"),
            problems.isEmpty(),
        )
    }

    @Test
    fun `v51 additions are covered explicitly`() {
        assertTrue(
            "cron_approvals missing from FORK_ONLY_DDL",
            ImportedDatabaseReconciler.FORK_ONLY_DDL.any {
                it.contains("CREATE TABLE IF NOT EXISTS `cron_approvals`")
            },
        )
        assertTrue(
            "cron_approvals indices missing",
            ImportedDatabaseReconciler.FORK_ONLY_DDL.any { it.contains("index_cron_approvals_jobId") } &&
                ImportedDatabaseReconciler.FORK_ONLY_DDL.any { it.contains("index_cron_approvals_status") },
        )
        assertTrue(
            "scheduled_jobs.askPolicy missing from LATE_COLUMN_BACKFILLS",
            ImportedDatabaseReconciler.LATE_COLUMN_BACKFILLS.any {
                it.first == "scheduled_jobs" && it.second == "askPolicy"
            },
        )
    }
}
