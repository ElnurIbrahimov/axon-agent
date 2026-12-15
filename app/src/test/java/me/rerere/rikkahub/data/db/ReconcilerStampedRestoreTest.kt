package me.rerere.rikkahub.data.db

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The restore path on the JVM. A restored database is stamped straight to the current version by
 * [ImportedDatabaseReconciler] and never walks Room's migration chain, so everything a newer
 * schema added since the backup was made has to come from the reconciler itself.
 *
 * Each case builds a database from an exported schema (app/schemas, on the test classpath), runs
 * the reconciler on the file, and compares what is on disk with the newest export the way Room's
 * schema check does: column affinity, NOT NULL, primary key and declared default, and index
 * columns and uniqueness. Room skips that check when the identity hash matches, which the
 * reconciler stamps, so a gap would surface later as a missing column or a failed migration.
 *
 * A file older than v25 is the exception: it is not stamped, and Room's chain upgrades it on the
 * tables the reconciler added. One case opens such a file with Room and the app's migrations.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReconcilerStampedRestoreTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        context.deleteDatabase(NAME)
    }

    @Test
    fun `a backup from any fork version since 25 ends at the current schema`() {
        val current = shapeOf(schema(ImportedDatabaseReconciler.EXPECTED_VERSION))
        val problems = mutableListOf<String>()
        for (version in FIRST_STAMPED_VERSION..ImportedDatabaseReconciler.EXPECTED_VERSION) {
            createDatabase(version)
            ImportedDatabaseReconciler.reconcileDatabaseFile(context.getDatabasePath(NAME))
            open { db ->
                if (db.version != ImportedDatabaseReconciler.EXPECTED_VERSION) {
                    problems += "v$version: left at user_version ${db.version}"
                }
                problems += differences(current, shapeOf(db)).map { "v$version: $it" }
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun `an upstream 2_4_1 backup gains every fork table and keeps its chats`() {
        // Upstream 2.4.1 carries the fork's shared tables, none of the fork's own, and stamps
        // user_version 24 with its own identity.
        createDatabase(ImportedDatabaseReconciler.EXPECTED_VERSION, stampAs = 24) {
            FORK_ONLY_TABLES.forEach { execSQL("DROP TABLE IF EXISTS `$it`") }
            execSQL("UPDATE room_master_table SET identity_hash = ? WHERE id = 42", arrayOf<Any>(UPSTREAM_IDENTITY))
            insert("ConversationEntity", "id" to "c1", "title" to "hello", "nodes" to "[]", "create_at" to 1_000L, "update_at" to 1_000L)
        }

        ImportedDatabaseReconciler.reconcileDatabaseFile(context.getDatabasePath(NAME))

        open { db ->
            assertEquals(ImportedDatabaseReconciler.EXPECTED_VERSION, db.version)
            val identity = db.rawQuery("SELECT identity_hash FROM room_master_table WHERE id = 42", null)
                .use { it.moveToFirst(); it.getString(0) }
            assertEquals(
                "Room opens the file without migrating only if the identity is the current export's",
                schema(ImportedDatabaseReconciler.EXPECTED_VERSION).str("identityHash"),
                identity,
            )
            assertEquals(emptyList<String>(), differences(shapeOf(schema(ImportedDatabaseReconciler.EXPECTED_VERSION)), shapeOf(db)))
            val title = db.rawQuery("SELECT title FROM ConversationEntity WHERE id = 'c1'", null)
                .use { if (it.moveToFirst()) it.getString(0) else null }
            assertEquals("the chat survives the restore", "hello", title)
        }
    }

    @Test
    fun `a stamped restore fills the new columns from the old ones`() {
        createDatabase(51) {
            val vector = byteArrayOf(1, 2, 3, 4)
            insert("MessageEmbeddingEntity", "message_id" to "dated", "conversation_id" to "c1", "model" to "embed-1", "text_hash" to "h1", "vector" to vector, "updated_at" to 9_000L, "message_at" to 5_000L)
            insert("MessageEmbeddingEntity", "message_id" to "undated", "conversation_id" to "c1", "model" to "embed-1", "text_hash" to "h2", "vector" to vector, "updated_at" to 9_000L)
            insert(
                "artifacts",
                "id" to "artifact-1", "title" to "Budget sheet", "kind" to "html", "content" to "<table></table>",
                "content_hash" to "c1", "source" to "chat", "pinned" to 0, "created_at" to 1_000L, "updated_at" to 2_000L,
            )
        }

        ImportedDatabaseReconciler.reconcileDatabaseFile(context.getDatabasePath(NAME))

        open { db ->
            val effectiveAt = db.rawQuery("SELECT message_id, effective_at FROM MessageEmbeddingEntity", null).use { cursor ->
                buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getLong(1)) }
            }
            assertEquals("the message time when the row has one", 5_000L, effectiveAt["dated"])
            assertEquals("else the time it was embedded", 9_000L, effectiveAt["undated"])
            val chainKey = db.rawQuery("SELECT chain_key FROM artifacts WHERE id = 'artifact-1'", null)
                .use { it.moveToFirst(); it.getString(0) }
            assertEquals("an old artifact starts its own revision chain", "Budget sheet", chainKey)
        }
    }

    @Test
    fun `a pre-v25 backup is left to the migration chain, which brings its rows to the current schema`() {
        // A file without the v25 sentinel columns is not stamped. The reconciler only adds the
        // fork tables in their first shape; Room's own chain then walks 24 -> current, including
        // the plain ADD COLUMN steps of the later hops, on the tables the reconciler made. The
        // message is written in today's format.
        val messages = JsonInstant.encodeToString(listOf(PRE_V25_QUESTION))
        createDatabase(24) {
            insert(
                "ConversationEntity",
                "id" to PRE_V25_CONVERSATION, "title" to "Leonie's reading list", "nodes" to "[]",
                "create_at" to 1_000L, "update_at" to 2_000L,
            )
            insert(
                "message_node",
                "id" to PRE_V25_NODE, "conversation_id" to PRE_V25_CONVERSATION, "node_index" to 0,
                "messages" to messages, "select_index" to 0,
            )
            insert("MemoryEntity", "assistant_id" to PRE_V25_ASSISTANT, "content" to "Sam reads before breakfast")
        }

        ImportedDatabaseReconciler.reconcileDatabaseFile(context.getDatabasePath(NAME))

        open { db ->
            assertEquals("not stamped: the migration chain owns this upgrade", 24, db.version)
            val shape = shapeOf(db)
            assertTrue("the reconciler added the fork tables", "ResearchRunEntity" in shape && "commitment" in shape)
            assertFalse("a later column is left for its own hop", "stage" in shape.getValue("ResearchRunEntity").columns)
            assertFalse("a later column is left for its own hop", "nudged_at" in shape.getValue("commitment").columns)
        }

        // Room walks the chain and then checks every table against the compiled entities, so a
        // hop that failed or left a wrong shape throws here.
        val room = Room.databaseBuilder(context, AppDatabase::class.java, NAME)
            .addMigrations(*MANUAL_MIGRATIONS.toTypedArray())
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals(ImportedDatabaseReconciler.EXPECTED_VERSION, room.openHelper.writableDatabase.version)
            runBlocking {
                assertEquals("Leonie's reading list", room.conversationDao().getConversationById(PRE_V25_CONVERSATION)!!.title)
                val node = room.messageNodeDao().getNodesOfConversation(PRE_V25_CONVERSATION).single()
                assertEquals(PRE_V25_NODE, node.id)
                val read = JsonInstant.decodeFromString<List<UIMessage>>(node.messages)
                assertEquals(listOf(PRE_V25_QUESTION.id), read.map { it.id })
                assertEquals(listOf(PRE_V25_QUESTION.toText()), read.map { it.toText() })
                assertEquals(
                    listOf("Sam reads before breakfast"),
                    room.memoryDao().getMemoriesOfAssistant(PRE_V25_ASSISTANT).map { it.content },
                )
            }
        } finally {
            room.close()
        }
    }

    private data class Column(val affinity: String, val notNull: Boolean, val primaryKeyPosition: Int, val default: String?)
    private data class Index(val columns: List<String>, val unique: Boolean)
    private data class Table(val columns: Map<String, Column>, val indices: Map<String, Index>)

    private fun shapeOf(schema: JsonObject): Map<String, Table> =
        schema.getValue("entities").jsonArray.map { it.jsonObject }.associate { entity ->
            val primaryKey = entity.getValue("primaryKey").jsonObject.getValue("columnNames").jsonArray.map { it.jsonPrimitive.content }
            val columns = entity.getValue("fields").jsonArray.map { it.jsonObject }.associate { field ->
                val name = field.str("columnName")
                name to Column(
                    affinity = field.str("affinity"),
                    notNull = field["notNull"]?.jsonPrimitive?.boolean ?: false,
                    primaryKeyPosition = primaryKey.indexOf(name) + 1,
                    default = field["defaultValue"]?.jsonPrimitive?.content,
                )
            }
            val indices = entity["indices"]?.jsonArray.orEmpty().map { it.jsonObject }.associate { index ->
                index.str("name") to Index(index.getValue("columnNames").jsonArray.map { it.jsonPrimitive.content }, index.getValue("unique").jsonPrimitive.boolean)
            }
            entity.str("tableName") to Table(columns, indices)
        }

    private fun shapeOf(db: SQLiteDatabase): Map<String, Table> {
        val tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }.filterNot { it == "room_master_table" || it == "android_metadata" || it.startsWith("sqlite_") }
        return tables.associateWith { table ->
            val columns = db.rawQuery("PRAGMA table_info(`$table`)", null).use { cursor ->
                buildMap {
                    while (cursor.moveToNext()) {
                        put(
                            cursor.getString(cursor.getColumnIndexOrThrow("name")),
                            Column(
                                affinity = affinityOf(cursor.getString(cursor.getColumnIndexOrThrow("type")) ?: ""),
                                notNull = cursor.getInt(cursor.getColumnIndexOrThrow("notnull")) != 0,
                                primaryKeyPosition = cursor.getInt(cursor.getColumnIndexOrThrow("pk")),
                                default = cursor.getString(cursor.getColumnIndexOrThrow("dflt_value")),
                            ),
                        )
                    }
                }
            }
            val indexNames = db.rawQuery("PRAGMA index_list(`$table`)", null).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(cursor.getString(cursor.getColumnIndexOrThrow("name")) to (cursor.getInt(cursor.getColumnIndexOrThrow("unique")) != 0))
                    }
                }
            }.filterNot { (name, _) -> name.startsWith("sqlite_autoindex") }
            val indices = indexNames.associate { (name, unique) ->
                val indexColumns = db.rawQuery("PRAGMA index_info(`$name`)", null).use { cursor ->
                    buildList { while (cursor.moveToNext()) add(cursor.getInt(0) to cursor.getString(2)) }
                }.sortedBy { it.first }.map { it.second }
                name to Index(indexColumns, unique)
            }
            Table(columns, indices)
        }
    }

    /** What Room's TableInfo check would reject, plus tables that are missing outright. */
    private fun differences(expected: Map<String, Table>, actual: Map<String, Table>): List<String> = buildList {
        for ((table, want) in expected) {
            val have = actual[table]
            if (have == null) {
                add("missing table $table")
                continue
            }
            for ((name, column) in want.columns) {
                val got = have.columns[name]
                when {
                    got == null -> add("$table.$name missing")
                    got.affinity != column.affinity -> add("$table.$name is ${got.affinity}, schema says ${column.affinity}")
                    got.notNull != column.notNull -> add("$table.$name NOT NULL is ${got.notNull}, schema says ${column.notNull}")
                    got.primaryKeyPosition != column.primaryKeyPosition -> add("$table.$name primary key position ${got.primaryKeyPosition}, schema says ${column.primaryKeyPosition}")
                    column.default != null && unwrap(column.default) != unwrap(got.default) -> add("$table.$name default ${got.default}, schema says ${column.default}")
                }
            }
            (have.columns.keys - want.columns.keys).forEach { add("$table.$it is not in the schema") }
            for ((name, index) in want.indices) {
                val got = have.indices[name]
                when {
                    got == null -> add("index $name on $table missing")
                    got != index -> add("index $name on $table is $got, schema says $index")
                }
            }
            (have.indices.keys - want.indices.keys).forEach { add("index $it on $table is not in the schema") }
        }
    }

    /** SQLite's type-affinity rules, as Room applies them to a declared column type. */
    private fun affinityOf(type: String): String {
        val t = type.uppercase()
        return when {
            "INT" in t -> "INTEGER"
            "CHAR" in t || "CLOB" in t || "TEXT" in t -> "TEXT"
            t.isEmpty() || "BLOB" in t -> "BLOB"
            "REAL" in t || "FLOA" in t || "DOUB" in t -> "REAL"
            else -> "NUMERIC"
        }
    }

    private fun unwrap(value: String?): String? {
        var v = value?.trim() ?: return null
        while (v.length >= 2 && v.startsWith("(") && v.endsWith(")")) v = v.substring(1, v.length - 1).trim()
        return v
    }

    @Test
    fun `a stamped v65 restore flags the rows that hold a call waiting on him`() {
        val pending = """[{"id":"r1","role":"assistant","parts":[{"type":"tool","toolCallId":"c","toolName":"t","input":"{}",""" +
            """"output":[],"approvalState":{"type":"pending"}}]}]"""
        createDatabase(65) {
            insert("ConversationEntity", "id" to "c1", "title" to "hello", "nodes" to "[]", "create_at" to 1_000L, "update_at" to 1_000L)
            insert("message_node", "id" to "n0", "conversation_id" to "c1", "node_index" to 0, "messages" to "[]", "select_index" to 0)
            insert("message_node", "id" to "n1", "conversation_id" to "c1", "node_index" to 1, "messages" to pending, "select_index" to 0)
        }

        ImportedDatabaseReconciler.reconcileDatabaseFile(context.getDatabasePath(NAME))

        open { db ->
            assertEquals(ImportedDatabaseReconciler.EXPECTED_VERSION, db.version)
            val flags = db.rawQuery("SELECT id, has_pending_tool FROM message_node ORDER BY id", null).use { c ->
                buildMap { while (c.moveToNext()) put(c.getString(0), c.getInt(1)) }
            }
            assertEquals("filled from the messages, not left at the default", mapOf("n0" to 0, "n1" to 1), flags)
        }
    }

    private fun <T> open(block: (SQLiteDatabase) -> T): T =
        SQLiteDatabase.openDatabase(context.getDatabasePath(NAME).absolutePath, null, SQLiteDatabase.OPEN_READONLY).use(block)

    /** The exported schema of [version], as Room wrote it to app/schemas. */
    private fun schema(version: Int): JsonObject {
        val text = javaClass.classLoader!!
            .getResourceAsStream("me.rerere.rikkahub.data.db.AppDatabase/$version.json")!!
            .bufferedReader()
            .use { it.readText() }
        return Json.parseToJsonElement(text).jsonObject.getValue("database").jsonObject
    }

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    /** The tables and indices of the exported schema [version] plus Room's identity row, then [fill], stamped as [stampAs]. */
    private fun createDatabase(version: Int, stampAs: Int = version, fill: SQLiteDatabase.() -> Unit = {}) {
        val schema = schema(version)
        val path = context.getDatabasePath(NAME)
        path.parentFile!!.mkdirs()
        SQLiteDatabase.deleteDatabase(path)
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            for (entity in schema.getValue("entities").jsonArray.map { it.jsonObject }) {
                val table = entity.str("tableName")
                db.execSQL(entity.str("createSql").replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray?.forEach { index ->
                    db.execSQL(index.jsonObject.str("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            schema.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
            db.fill()
            db.version = stampAs
        }
    }

    private fun SQLiteDatabase.insert(table: String, vararg values: Pair<String, Any>) {
        val row = ContentValues()
        for ((column, value) in values) {
            when (value) {
                is String -> row.put(column, value)
                is Int -> row.put(column, value)
                is Long -> row.put(column, value)
                is ByteArray -> row.put(column, value)
                else -> error("unsupported value for $column")
            }
        }
        insertOrThrow(table, null, row)
    }

    private companion object {
        const val NAME = "reconciler-restore"

        /**
         * From v25 on a file carries at least one of the sentinel columns, so the reconciler stamps
         * it instead of leaving it to the migration chain (v25 and v26 fill in the rest of the
         * 2.2.6 -> 2.4 window on the way).
         */
        const val FIRST_STAMPED_VERSION = 25

        const val UPSTREAM_IDENTITY = "0ea1aaebfa031c7995c45a1e35822e1a"

        const val PRE_V25_CONVERSATION = "9b2e4f61-3c8a-4d17-8f05-a6c1d0e7b294"
        const val PRE_V25_NODE = "1d7c5a93-e2b4-4f68-9a30-58f4c6b1e0d2"
        const val PRE_V25_ASSISTANT = "e4a8c217-5f3d-4b92-b6e1-0c9d7f2a3b58"
        val PRE_V25_QUESTION = UIMessage(
            id = Uuid.parse("6f0b3d82-9a4e-4c15-8d27-b1e5a0c9f473"),
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("Leonie, which book should Sam start next?")),
        )

        /** Tables upstream RikkaHub never had. */
        val FORK_ONLY_TABLES = listOf(
            "scheduled_jobs", "scheduled_job_runs", "ssh_hosts", "telegram_chats",
            "workflows", "workflow_runs", "agent_runs", "conversation_compaction",
            "VideoGenTaskEntity", "ResearchRunEntity", "MessageEmbeddingEntity",
            "ProviderTelemetryEntity", "artifacts", "commitment", "memory_revision",
            "memory_entities", "memory_entity_link", "her_project", "her_project_log",
            "her_session", "cron_approvals", "room_tasks", "background_usage", "memory_trash",
            "research_checkpoint", "room_claims", "memory_belief", "memory_evidence", "behavior_event",
            "forecast", "intention_cue", "memory_idea", "app_usage_day", "place_visit", "known_place",
            "observation_coverage", "self_model", "chat_bin", "chat_bin_node", "pinned_grants",
            "notification_history", "media_ledger",
        )
    }
}
