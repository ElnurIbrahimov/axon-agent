package me.rerere.rikkahub.data.db

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 D4-F1/F2 - two ordering invariants in [ImportedDatabaseReconciler]:
 *
 *  1. The v52 index on `MessageEmbeddingEntity(model, effective_at)` used to run in
 *     BACKFILL_INDEX_DDL, which executes before the `effective_at` column is added. Every
 *     pre-v52 restore threw "no such column" and rolled the whole reconcile transaction back
 *     (silently: the catch logs and continues).
 *  2. `FORK_ONLY_DDL` created `artifacts` with the v39/v53 columns, so the legacy chain would
 *     duplicate-ADD them on any imported pre-v39 file (masked by (1) until it was fixed).
 *
 * The reconcile body needs android.database.sqlite, so this pins the source ordering and the
 * DDL shape rather than executing it.
 */
class ReconcilerOrderingTest {

    private val source = File(
        "src/main/java/me/rerere/rikkahub/data/db/ImportedDatabaseReconciler.kt",
    ).readText().replace("\r\n", "\n")

    @Test
    fun `the effective_at index is created after its column`() {
        val alterAt = source.indexOf("ADD COLUMN `effective_at`")
        val indexAt = source.indexOf("index_MessageEmbeddingEntity_model_effective_at")
        assertTrue("expected an effective_at ALTER in the reconciler", alterAt >= 0)
        assertTrue("expected the v52 index in the reconciler", indexAt >= 0)
        assertTrue(
            "the index must be created after the column exists (alter=$alterAt, index=$indexAt)",
            indexAt > alterAt,
        )
        assertFalse(
            "the index must not be in BACKFILL_INDEX_DDL (it runs before the column)",
            ImportedDatabaseReconciler.BACKFILL_INDEX_DDL.any { "effective_at" in it },
        )
    }

    @Test
    fun `the artifacts DDL is created in its v38 shape`() {
        val ddl = ImportedDatabaseReconciler.FORK_ONLY_DDL
            .first { it.contains("CREATE TABLE IF NOT EXISTS `artifacts`") }
        assertFalse("parent_id is a v39 column", ddl.contains("`parent_id`"))
        assertFalse("version is a v39 column", ddl.contains("`version`"))
        assertFalse("chain_key is a v53 column", ddl.contains("`chain_key`"))
    }

    /**
     * Same class as the artifacts case, for every fork table. An archive takes the migration
     * chain only when it carries none of the modern sentinel columns - an upstream file, at
     * user_version 24 at most - and the chain runs after FORK_ONLY_DDL, ADDing each later column
     * itself; a CREATE that already has one fails with "duplicate column name" and the import
     * aborts. scheduled_jobs carried its v54 maxRunsPerDay. So each CREATE must have the table's
     * shape at the newest version the chain can start from, or its first shape if it appeared
     * later; the stamped path adds the rest through guarded backfills (ForkReconcilerCoverageTest).
     */
    @Test
    fun `every fork-only table is created in the shape the migration chain starts from`() {
        val schemaDir = listOf(
            File("schemas/me.rerere.rikkahub.data.db.AppDatabase"),
            File("app/schemas/me.rerere.rikkahub.data.db.AppDatabase"),
        ).first { it.isDirectory }
        val newestChainStart = 24
        val shapes = mutableMapOf<String, Pair<Int, Set<String>>>()
        schemaDir.listFiles { f -> f.extension == "json" }!!
            .map { it.nameWithoutExtension.toInt() to it }
            .sortedBy { it.first }
            .forEach { (version, file) ->
                val entities = Json.parseToJsonElement(file.readText().replace("\r\n", "\n")).jsonObject["database"]!!
                    .jsonObject["entities"]!!.jsonArray
                entities.forEach { entity ->
                    val table = entity.jsonObject["tableName"]!!.jsonPrimitive.content
                    val columns = entity.jsonObject["fields"]!!.jsonArray
                        .map { it.jsonObject["columnName"]!!.jsonPrimitive.content }
                        .toSet()
                    // Keep the first shape, then follow it up to the newest chain start.
                    if (table !in shapes || version <= newestChainStart) shapes[table] = version to columns
                }
            }
        val create = Regex("""CREATE TABLE IF NOT EXISTS `([^`]+)` \((.*)\)""")
        val column = Regex("""`([^`]+)` (TEXT|INTEGER|REAL|BLOB)""")
        ImportedDatabaseReconciler.FORK_ONLY_DDL.mapNotNull { create.find(it) }.forEach { match ->
            val table = match.groupValues[1]
            val columns = column.findAll(match.groupValues[2]).map { it.groupValues[1] }.toSet()
            val (version, expected) = shapes[table] ?: return@forEach
            assertEquals("$table must be created in its v$version shape", expected, columns)
        }
    }

    @Test
    fun `no fork-only index is created before its column`() {
        // The v39 parent_id index was bundled with the table creation; it must live with the
        // guarded backfill that adds the column instead.
        val createBatch = ImportedDatabaseReconciler.FORK_ONLY_DDL.filter { it.contains("CREATE INDEX") }
        assertFalse(
            "index_artifacts_parent_id must follow the parent_id backfill, not the table create",
            createBatch.any { "index_artifacts_parent_id" in it },
        )
    }
}
