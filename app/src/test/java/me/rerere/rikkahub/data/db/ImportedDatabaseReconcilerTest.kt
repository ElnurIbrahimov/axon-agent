package me.rerere.rikkahub.data.db

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit coverage for the pure SQL-list constants behind [ImportedDatabaseReconciler].
 *
 * [ImportedDatabaseReconciler.reconcileDatabaseFile] itself opens a real
 * `android.database.sqlite.SQLiteDatabase`; it is run under Robolectric by
 * ReconcilerStampedRestoreTest. What *is* pure, plain Kotlin is
 * [ImportedDatabaseReconciler.BACKFILL_INDEX_DDL] and the [ImportedDatabaseReconciler.EXPECTED_VERSION]
 * / [ImportedDatabaseReconciler.EXPECTED_IDENTITY_HASH] constants it stamps a reconciled file with.
 *
 * Issue #60: restoring an official upstream backup (db stamped at v24) and letting the
 * reconciler jump it straight to [ImportedDatabaseReconciler.EXPECTED_VERSION] skipped the
 * fork's 27->28 auto-migration entirely, so `ConversationEntity` ended up with no indices at
 * all (`Found: indices = {}`) even though Room's compiled schema for v30 expects two. This test
 * pins the fix: every index that migration would have added is present in the backfill list,
 * every statement is idempotent.
 *
 * Issue #105: EXPECTED_VERSION / EXPECTED_IDENTITY_HASH used to be literals (stale at 30, one
 * schema bump behind AppDatabase's real version 31), so nothing caught the drift. Instead of
 * literals, this now reads the highest-numbered exported schema JSON directly and asserts the
 * reconciler constants match it, so a future schema bump that forgets to update the reconciler
 * fails this test instead of silently breaking restores.
 */
class ImportedDatabaseReconcilerTest {

    private fun findSchemaDir(): File {
        val candidates = listOf(
            File("schemas/me.rerere.rikkahub.data.db.AppDatabase"),
            File("app/schemas/me.rerere.rikkahub.data.db.AppDatabase"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("could not find the AppDatabase schema export directory, tried: $candidates")
    }

    private fun latestSchemaFile(): File {
        val dir = findSchemaDir()
        return dir.listFiles { f -> f.extension == "json" }
            ?.maxByOrNull { it.nameWithoutExtension.toIntOrNull() ?: -1 }
            ?: error("no schema JSON files found under ${dir.absolutePath}")
    }

    private fun latestSchemaDatabaseObject(): JsonObject {
        val file = latestSchemaFile()
        val root = Json.parseToJsonElement(file.readText().replace("\r\n", "\n")).jsonObject
        return root["database"]!!.jsonObject
    }

    @Test
    fun `expected version matches the newest exported schema`() {
        val database = latestSchemaDatabaseObject()
        val schemaVersion = database["version"]!!.jsonPrimitive.int
        assertEquals(schemaVersion, ImportedDatabaseReconciler.EXPECTED_VERSION)
    }

    @Test
    fun `late column backfills cover the v45 v46 columns and match the schema`() {
        // Ten-lens 2026-10-11 L6-01 - the already-current path skips Room migrations, so
        // these backfills are the only thing that adds the columns on restore; the newest
        // schema must still carry each backfilled column (drift guard).
        val names = ImportedDatabaseReconciler.LATE_COLUMN_BACKFILLS.map { it.first + "." + it.second }
        assertTrue(names.contains("ConversationEntity.wallpaper"))
        assertTrue(names.contains("commitment.nudged_at"))

        val entities = latestSchemaDatabaseObject()["entities"]!!.jsonArray.map { it.jsonObject }
        for ((table, column, _) in ImportedDatabaseReconciler.LATE_COLUMN_BACKFILLS) {
            val entity = entities.first { it["tableName"]!!.jsonPrimitive.content == table }
            val columns = entity["fields"]!!.jsonArray.map { it.jsonObject["columnName"]!!.jsonPrimitive.content }
            assertTrue("$table.$column missing from the newest schema", columns.contains(column))
        }
    }

    @Test
    fun `expected identity hash matches the newest exported schema`() {
        val database = latestSchemaDatabaseObject()
        val schemaHash = database["identityHash"]!!.jsonPrimitive.content
        assertEquals(schemaHash, ImportedDatabaseReconciler.EXPECTED_IDENTITY_HASH)
    }

    @Test
    fun `expected version matches the newest schema file's own name`() {
        val file = latestSchemaFile()
        val nameVersion = file.nameWithoutExtension.toInt()
        assertEquals(nameVersion, ImportedDatabaseReconciler.EXPECTED_VERSION)
    }

    @Test
    fun `expected version matches the version declared in AppDatabase`() {
        val candidates = listOf(
            File("src/main/java/me/rerere/rikkahub/data/db/AppDatabase.kt"),
            File("app/src/main/java/me/rerere/rikkahub/data/db/AppDatabase.kt"),
        )
        val file = candidates.firstOrNull { it.isFile }
        if (file == null) {
            // Cheap-read only: skip rather than fail the build if the source layout moves.
            return
        }
        val declaredVersion = Regex("""version\s*=\s*(\d+)""").find(file.readText().replace("\r\n", "\n"))
            ?.groupValues?.get(1)?.toInt()
        assertEquals(declaredVersion, ImportedDatabaseReconciler.EXPECTED_VERSION)
    }

    @Test
    fun `backfills both ConversationEntity indices Room's 27-28 migration adds`() {
        val ddl = ImportedDatabaseReconciler.BACKFILL_INDEX_DDL
        assertTrue(ddl.any {
            it.contains("index_ConversationEntity_assistant_id_is_pinned_update_at") &&
                it.contains("ON `ConversationEntity` (`assistant_id`, `is_pinned`, `update_at`)")
        })
        assertTrue(ddl.any {
            it.contains("index_ConversationEntity_is_pinned_update_at") &&
                it.contains("ON `ConversationEntity` (`is_pinned`, `update_at`)")
        })
    }

    @Test
    fun `backfills the MemoryEntity and scheduled-job indices from the same migration`() {
        val ddl = ImportedDatabaseReconciler.BACKFILL_INDEX_DDL
        assertTrue(ddl.any { it.contains("index_MemoryEntity_assistant_id") })
        assertTrue(ddl.any { it.contains("index_scheduled_jobs_enabled") })
        assertTrue(ddl.any { it.contains("index_scheduled_job_runs_jobId_startedAtMs") })
        assertTrue(ddl.any { it.contains("index_scheduled_job_runs_jobId_outcome") })
    }

    @Test
    fun `every backfill statement is idempotent`() {
        ImportedDatabaseReconciler.BACKFILL_INDEX_DDL.forEach {
            assertTrue("not idempotent: $it", it.startsWith("CREATE INDEX IF NOT EXISTS"))
        }
    }

    @Test
    fun `sentinel state classifies none partial and full probes`() {
        assertEquals(ImportedDatabaseReconciler.ModernSentinelState.NONE, ImportedDatabaseReconciler.modernSentinelState(0, 5))
        assertEquals(ImportedDatabaseReconciler.ModernSentinelState.PARTIAL, ImportedDatabaseReconciler.modernSentinelState(1, 5))
        assertEquals(ImportedDatabaseReconciler.ModernSentinelState.PARTIAL, ImportedDatabaseReconciler.modernSentinelState(4, 5))
        assertEquals(ImportedDatabaseReconciler.ModernSentinelState.FULL, ImportedDatabaseReconciler.modernSentinelState(5, 5))
    }

    @Test
    fun `partial-modern sentinel DDL covers the full 2_2_6 to 2_4 window`() {
        val columns = ImportedDatabaseReconciler.MODERN_SENTINEL_DDL.map { it.first }
        assertEquals(
            listOf("custom_system_prompt", "mode_injection_ids", "lorebook_ids", "workspace_cwd", "folder_id"),
            columns,
        )
        ImportedDatabaseReconciler.MODERN_SENTINEL_DDL.forEach { (column, ddl) ->
            assertTrue("ddl does not add $column: $ddl", ddl.contains("ADD COLUMN `$column`"))
        }
    }

    @Test
    fun `partial-modern shared table DDL is idempotent and covers both window tables`() {
        val ddl = ImportedDatabaseReconciler.MODERN_SHARED_TABLE_DDL
        assertTrue(ddl.any { it.contains("CREATE TABLE IF NOT EXISTS `workspaces`") })
        assertTrue(ddl.any { it.contains("CREATE TABLE IF NOT EXISTS `conversation_folder`") })
        assertTrue(ddl.any { it.contains("UNIQUE INDEX IF NOT EXISTS `index_workspaces_root`") })
        ddl.forEach {
            assertTrue(
                "not idempotent: $it",
                it.startsWith("CREATE TABLE IF NOT EXISTS") ||
                    it.startsWith("CREATE INDEX IF NOT EXISTS") ||
                    it.startsWith("CREATE UNIQUE INDEX IF NOT EXISTS"),
            )
        }
    }
}
