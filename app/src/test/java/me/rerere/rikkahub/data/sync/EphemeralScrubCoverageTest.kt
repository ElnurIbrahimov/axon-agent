package me.rerere.rikkahub.data.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P0.4 - the incognito archive scrub is schema-driven and proven, not
 * hand-maintained.
 *
 * Background: `DatabaseBackup.stripEphemeral` used to DELETE from `message_embeddings`, a
 * table that does not exist (the real Room table is `MessageEmbeddingEntity`). The first
 * statement threw, `BackupManager` swallowed it with `runCatching`, and every backup then
 * archived the unscrubbed snapshot - including incognito rows and every side table
 * (artifacts, research reports, video tasks, memory provenance, ...).
 *
 * These tests parse the newest committed Room schema JSON, so:
 *  - a table/column rename that breaks a DELETE fails here, not on a user's backup;
 *  - a NEW table that references a conversation fails here until it is scrubbed;
 *  - the whole-DB backup can never silently regress to "ephemeral rides along".
 */
class EphemeralScrubCoverageTest {

    private val schemaDirectory = SourcePin.file(
        "app/schemas/me.rerere.rikkahub.data.db.AppDatabase",
    )

    private val schemaFile = schemaDirectory
        .listFiles { file -> file.extension == "json" }
        ?.maxByOrNull { file -> file.nameWithoutExtension.toIntOrNull() ?: -1 }
        ?: error("no exported Room schema found in ${schemaDirectory.path}")

    private val schema = Json.parseToJsonElement(schemaFile.readText().replace("\r\n", "\n"))

    private data class ColumnRef(val table: String, val column: String)

    /** (table, column) pairs declared by the committed schema. */
    private fun schemaColumns(): List<ColumnRef> {
        val entities = schema.jsonObject
            .getValue("database").jsonObject
            .getValue("entities").jsonArray
        return entities.flatMap { entity ->
            val table = entity.jsonObject.getValue("tableName").jsonPrimitive.content
            entity.jsonObject.getValue("fields").jsonArray.map { field ->
                ColumnRef(table, field.jsonObject.getValue("columnName").jsonPrimitive.content)
            }
        }
    }

    private fun conversationColumns(): List<ColumnRef> = schemaColumns().filter { ref ->
        val column = ref.column.lowercase()
        column.contains("conversation") && column.endsWith("id")
    }

    @Test
    fun `every listed scrub target exists in the committed schema`() {
        val columns = schemaColumns().toSet()
        val missing = DatabaseBackup.EPHEMERAL_SCRUB_TARGETS
            .map { ColumnRef(it.table, it.column) }
            .filterNot { it in columns }
        assertTrue(
            "ephemeral scrub targets reference columns that no longer exist in " +
                "${schemaFile.name}; rename or remove them here and in DatabaseBackup: $missing",
            missing.isEmpty(),
        )
    }

    @Test
    fun `every conversation_referencing column is scrubbed`() {
        val targets = DatabaseBackup.EPHEMERAL_SCRUB_TARGETS
            .map { ColumnRef(it.table, it.column) }
            .toSet()
        val unscrubbed = conversationColumns().filterNot { it in targets }
        assertTrue(
            "new conversation-referencing column(s) would ride into backups even for " +
                "incognito chats; add them to DatabaseBackup.EPHEMERAL_SCRUB_TARGETS: " +
                unscrubbed.joinToString { "${it.table}.${it.column}" },
            unscrubbed.isEmpty(),
        )
    }

    @Test
    fun `the historical nonexistent table is not reintroduced`() {
        // Regression pin for the actual shipped bug: there is no `message_embeddings` table.
        assertTrue(
            "`message_embeddings` was never a Room table (the entity is MessageEmbeddingEntity); " +
                "a DELETE against it throws before any scrub runs",
            DatabaseBackup.EPHEMERAL_SCRUB_TARGETS.none { it.table == "message_embeddings" },
        )
    }

    @Test
    fun `the standalone search index is scrubbed and proved empty`() {
        // audit-2026-10-23 2.7 - the derived checks above only see the Room schema, and
        // message_fts is a fts5 VIRTUAL table created at runtime (MessageFtsManager), so it is
        // invisible to them. It is also standalone (no `content=`), so it keeps its own copy of
        // the message text and rides into the archive with the snapshot. Without this arm an
        // incognito conversation indexed before the deep-20 C06 gate left its text in the search
        // index, in the clear, after the conversation rows were scrubbed.
        val src = SourcePin.text("app/src/main/java/me/rerere/rikkahub/data/sync/DatabaseBackup.kt")
        // Asserted as fragments: the SQL literal is concatenated across source lines, and
        // SourcePin.contains is line-oriented.
        assertTrue(
            "the scrub must delete the incognito rows from the standalone search index",
            SourcePin.contains(src, "DELETE FROM message_fts WHERE conversation_id IN"),
        )
        assertTrue(
            "and must prove no orphaned index row survived",
            SourcePin.contains(src, "SELECT count(*) FROM message_fts WHERE conversation_id NOT IN"),
        )
        assertTrue(
            "the index must only be touched when the archive actually carries it",
            SourcePin.contains(src, "name='message_fts'"),
        )
    }

    @Test
    fun `schema parse found the expected conversation tables`() {
        // Guards the parser itself: if these disappear the coverage test above would pass
        // vacuously.
        val tables = conversationColumns().map { it.table }.toSet()
        assertTrue("parser found no conversation columns", tables.isNotEmpty())
        assertEquals(
            "expected conversation-referencing tables changed shape; re-check the scrub list",
            setOf(
                "MessageEmbeddingEntity",
                "message_node",
                "conversation_compaction",
                "artifacts",
                "ResearchRunEntity",
                "her_project",
                "VideoGenTaskEntity",
                "cron_approvals",
                "scheduled_job_runs",
                "telegram_chats",
                "MemoryEntity",
                "memory_revision",
                "commitment",
                // audit/2026-10-29 room-3 - the room board joined the scrub list with v56.
                "room_tasks",
                // v62 - the room claims list.
                "room_claims",
                // v57 - the background cost ledger.
                "background_usage",
                // v60 - "Recently deleted" memories keep their source chat.
                "memory_trash",
                // v63 - memory evidence and mined say-do events.
                "memory_evidence",
                "behavior_event",
                // v64 - "Recently deleted" chats.
                "chat_bin",
                "chat_bin_node",
                // v65 - the media spending ledger books a paid call under its chat.
                "media_ledger",
                // v66 - a binned chat's side rows.
                "chat_bin_link",
            ),
            tables,
        )
    }
}
