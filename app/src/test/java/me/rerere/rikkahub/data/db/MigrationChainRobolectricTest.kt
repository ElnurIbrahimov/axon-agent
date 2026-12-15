package me.rerere.rikkahub.data.db

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The migration chain on the JVM, with real rows.
 *
 * An old database is built from its exported schema (app/schemas, on the test classpath), filled
 * with the kind of rows a user has, and then opened by Room with the migration list the app uses.
 * Opening is what runs the chain: Room walks every hop to the current version, then checks each
 * table against the compiled entities and throws on any drift. The rows must come out the other
 * side with their values.
 *
 * Room's MigrationTestHelper is not used: it reads the schemas from the test APK's assets, and
 * local unit tests get none of the test source set's assets.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MigrationChainRobolectricTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        context.deleteDatabase(NAME)
    }

    @Test
    fun `a v31 database keeps its chats, memories and jobs through every migration`() {
        createDatabase(31) {
            insert("conversation_folder", "id" to FOLDER, "assistant_id" to ASSISTANT, "name" to "Travel", "create_at" to 1_700_000_000_000L)
            insert(
                "ConversationEntity",
                "id" to CONVERSATION,
                "assistant_id" to ASSISTANT,
                "title" to "Trip to Baku",
                "nodes" to "[]",
                "create_at" to 1_700_000_000_000L,
                "update_at" to 1_700_000_360_000L,
                "suggestions" to """["Book a hotel"]""",
                "is_pinned" to 1,
                "custom_system_prompt" to "Answer in short sentences.",
                "workspace_cwd" to "/sdcard/trips",
                "folder_id" to FOLDER,
                "chat_model_id" to "model-1",
            )
            insert("message_node", "id" to "node-0", "conversation_id" to CONVERSATION, "node_index" to 0, "messages" to QUESTION, "select_index" to 0)
            insert("message_node", "id" to "node-1", "conversation_id" to CONVERSATION, "node_index" to 1, "messages" to ANSWERS, "select_index" to 1)
            insert("MemoryEntity", "assistant_id" to ASSISTANT, "content" to "Prefers a window seat")
            insert(
                "scheduled_jobs",
                "id" to "job-1",
                "name" to "Morning brief",
                "prompt" to "Summarise my calendar",
                "assistantId" to ASSISTANT,
                "scheduleType" to "cron",
                "cronExpression" to "0 8 * * *",
                "enabled" to 1,
                "createdAtMs" to 1_700_000_000_000L,
                "lastRunAtMs" to 1_700_086_400_000L,
                "runsSoFar" to 3,
            )
        }

        openWithRoom().use { db ->
            val sql = db.openHelper.writableDatabase
            assertEquals("the annotation, LATEST_SCHEMA_VERSION and DATABASE_SCHEMA_VERSION agree", LATEST_SCHEMA_VERSION, sql.version)
            assertEquals(DATABASE_SCHEMA_VERSION, sql.version)
            val tables = sql.query("SELECT name FROM sqlite_master WHERE type = 'table'").use { cursor ->
                buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }.filterNot { it == "room_master_table" || it == "android_metadata" || it.startsWith("sqlite_") }.toSet()
            assertEquals("the migrated tables are exactly the exported current schema", tableNames(schema(LATEST_SCHEMA_VERSION)), tables)

            runBlocking {
                val conversation = db.conversationDao().getConversationById(CONVERSATION)!!
                assertEquals("Trip to Baku", conversation.title)
                assertEquals(ASSISTANT, conversation.assistantId)
                assertEquals(1_700_000_360_000L, conversation.updateAt)
                assertEquals("""["Book a hotel"]""", conversation.chatSuggestions)
                assertEquals(true, conversation.isPinned)
                assertEquals("Answer in short sentences.", conversation.customSystemPrompt)
                assertEquals("/sdcard/trips", conversation.workspaceCwd)
                assertEquals(FOLDER, conversation.folderId)
                assertEquals("model-1", conversation.chatModelId)
                // Columns added on the way get their defaults, not NULLs Room would choke on.
                assertFalse(conversation.isEphemeral)
                assertEquals("", conversation.memoryEnabled)
                assertEquals("", conversation.wallpaper)
                assertEquals("[]", conversation.participants)
                assertEquals("", conversation.roomMode)

                val nodes = db.messageNodeDao().getNodesOfConversation(CONVERSATION)
                assertEquals(listOf("node-0", "node-1"), nodes.map { it.id })
                assertEquals(listOf(QUESTION, ANSWERS), nodes.map { it.messages })
                assertEquals(listOf(0, 1), nodes.map { it.selectIndex })

                val memory = db.memoryDao().getMemoriesOfAssistant(ASSISTANT).single()
                assertEquals("Prefers a window seat", memory.content)
                assertFalse(memory.pinned)
                assertEquals(0, memory.usedCount)
                assertNull(memory.createdAt)

                val job = db.scheduledJobDao().getById("job-1")!!
                assertEquals("0 8 * * *", job.cronExpression)
                assertEquals(1_700_086_400_000L, job.lastRunAtMs)
                assertEquals(3, job.runsSoFar)
                assertEquals(true, job.enabled)
                assertNull("no daily cap unless the user sets one", job.maxRunsPerDay)
            }
        }
    }

    @Test
    fun `a v1 chat is still readable after all 64 hops`() {
        // The seed is written in today's message format (the app's own encoder, real UUID ids),
        // not in the shape an early build wrote. So this case proves the 64 hops carry a chat to
        // the current schema in a form the app can still read; it does not prove that every old
        // JSON shape survives the 6 -> 7 rewrite.
        val messages = JsonInstant.encodeToString(listOf(V1_QUESTION, V1_ANSWER))
        createDatabase(1) {
            insert(
                "ConversationEntity",
                "id" to V1_CONVERSATION,
                "title" to "Seeds for Dana's garden",
                "messages" to messages,
                "create_at" to 1_700_000_000_000L,
                "update_at" to 1_700_000_360_000L,
            )
        }

        openWithRoom().use { db ->
            val sql = db.openHelper.writableDatabase
            assertEquals("migrated to the current version", LATEST_SCHEMA_VERSION, sql.version)
            runBlocking {
                val conversation = db.conversationDao().getConversationById(V1_CONVERSATION)!!
                assertEquals("Seeds for Dana's garden", conversation.title)
                assertEquals(1_700_000_000_000L, conversation.createAt)
                assertEquals(1_700_000_360_000L, conversation.updateAt)

                // Hop 11 -> 12 moved each message into its own message_node row.
                val nodes = db.messageNodeDao().getNodesOfConversation(V1_CONVERSATION)
                assertEquals(listOf(0, 1), nodes.map { it.nodeIndex })
                val read = nodes.map { JsonInstant.decodeFromString<List<UIMessage>>(it.messages) }
                assertEquals(listOf(listOf(V1_QUESTION.id), listOf(V1_ANSWER.id)), read.map { node -> node.map { it.id } })
                assertEquals(
                    listOf(listOf(V1_QUESTION.toText()), listOf(V1_ANSWER.toText())),
                    read.map { node -> node.map { it.toText() } },
                )
            }
        }
    }

    @Test
    fun `the v52 and v53 backfills fill the new columns from the old ones`() {
        createDatabase(51) {
            val vector = byteArrayOf(1, 2, 3, 4)
            insert("MessageEmbeddingEntity", "message_id" to "dated", "conversation_id" to CONVERSATION, "model" to "embed-1", "text_hash" to "h1", "vector" to vector, "updated_at" to 9_000L, "message_at" to 5_000L)
            insert("MessageEmbeddingEntity", "message_id" to "undated", "conversation_id" to CONVERSATION, "model" to "embed-1", "text_hash" to "h2", "vector" to vector, "updated_at" to 9_000L)
            insert(
                "artifacts",
                "id" to "artifact-1",
                "title" to "Budget sheet",
                "kind" to "html",
                "content" to "<table></table>",
                "content_hash" to "c1",
                "source" to "chat",
                "pinned" to 0,
                "created_at" to 1_000L,
                "updated_at" to 2_000L,
            )
        }

        openWithRoom().use { db ->
            runBlocking {
                val embeddings = db.messageEmbeddingDao().byMessageIds(listOf("dated", "undated")).associateBy { it.messageId }
                assertEquals("the message time when the row has one", 5_000L, embeddings.getValue("dated").effectiveAt)
                assertEquals("else the time it was embedded", 9_000L, embeddings.getValue("undated").effectiveAt)
                assertArrayEquals(byteArrayOf(1, 2, 3, 4), embeddings.getValue("dated").vector)

                val artifact = db.artifactDao().getById("artifact-1")!!
                assertEquals("an old artifact starts its own revision chain", "Budget sheet", artifact.chainKey)
                assertEquals("<table></table>", artifact.content)
            }
        }
    }

    @Test
    fun `v62 to v63 keeps the memories and adds the eleven empty side tables`() {
        createDatabase(62) {
            insert("MemoryEntity", "assistant_id" to ASSISTANT, "content" to "Prefers a window seat", "pinned" to 1)
            insert("MemoryEntity", "assistant_id" to ASSISTANT, "content" to "Drinks tea, not coffee", "tags" to "food")
            insert("MemoryEntity", "assistant_id" to ASSISTANT, "content" to "Lives in Baku", "created_at" to 1_700_000_000_000L)
        }

        openWithRoom().use { db ->
            val sql = db.openHelper.writableDatabase
            assertEquals("migrated to the current version", LATEST_SCHEMA_VERSION, sql.version)
            runBlocking {
                val memories = db.memoryDao().getMemoriesOfAssistant(ASSISTANT).associateBy { it.content }
                assertEquals(setOf("Prefers a window seat", "Drinks tea, not coffee", "Lives in Baku"), memories.keys)
                assertEquals(true, memories.getValue("Prefers a window seat").pinned)
                assertEquals("food", memories.getValue("Drinks tea, not coffee").tags)
                assertEquals(1_700_000_000_000L, memories.getValue("Lives in Baku").createdAt)
            }
            for (table in V63_TABLES) {
                val rows = sql.query("SELECT count(*) FROM `$table`").use { it.moveToFirst(); it.getLong(0) }
                assertEquals("$table exists and starts empty", 0L, rows)
            }
        }
    }

    @Test
    fun `v63 to v64 keeps the chats and adds the empty chat bin`() {
        createDatabase(63) {
            insert(
                "ConversationEntity",
                "id" to CONVERSATION,
                "assistant_id" to ASSISTANT,
                "title" to "Trip to Baku",
                "nodes" to "[]",
                "create_at" to 1_700_000_000_000L,
                "update_at" to 1_700_000_360_000L,
            )
            insert("message_node", "id" to "node-0", "conversation_id" to CONVERSATION, "node_index" to 0, "messages" to QUESTION, "select_index" to 0)
        }

        openWithRoom().use { db ->
            val sql = db.openHelper.writableDatabase
            assertEquals("migrated to the current version", LATEST_SCHEMA_VERSION, sql.version)
            runBlocking {
                assertEquals("Trip to Baku", db.conversationDao().getConversationById(CONVERSATION)!!.title)
                val nodes = db.messageNodeDao().getNodesOfConversation(CONVERSATION)
                assertEquals(listOf("node-0"), nodes.map { it.id })
                assertEquals(listOf(QUESTION), nodes.map { it.messages })
            }
            for (table in listOf("chat_bin", "chat_bin_node")) {
                val rows = sql.query("SELECT count(*) FROM `$table`").use { it.moveToFirst(); it.getLong(0) }
                assertEquals("$table exists and starts empty", 0L, rows)
            }
        }
    }

    @Test
    fun `v64 to v65 keeps the chats, jobs and runs, adds three empty tables, a null deliverTo and a null run delivery`() {
        createDatabase(64) {
            insert(
                "ConversationEntity",
                "id" to CONVERSATION,
                "assistant_id" to ASSISTANT,
                "title" to "Trip to Baku",
                "nodes" to "[]",
                "create_at" to 1_700_000_000_000L,
                "update_at" to 1_700_000_360_000L,
            )
            insert("message_node", "id" to "node-0", "conversation_id" to CONVERSATION, "node_index" to 0, "messages" to QUESTION, "select_index" to 0)
            insert(
                "scheduled_jobs",
                "id" to "job-1",
                "name" to "Morning brief",
                "prompt" to "Summarise my calendar",
                "assistantId" to ASSISTANT,
                "scheduleType" to "cron",
                "cronExpression" to "0 8 * * *",
                "enabled" to 1,
                "createdAtMs" to 1_700_000_000_000L,
                "askPolicy" to "ask",
            )
            insert(
                "scheduled_job_runs",
                "id" to "run-1",
                "jobId" to "job-1",
                "mode" to "llm",
                "scheduledAtMs" to 1_700_086_400_000L,
                "startedAtMs" to 1_700_086_400_500L,
                "finishedAtMs" to 1_700_086_460_000L,
                "outcome" to "success",
            )
        }

        openWithRoom().use { db ->
            val sql = db.openHelper.writableDatabase
            assertEquals("migrated to the current version", LATEST_SCHEMA_VERSION, sql.version)
            runBlocking {
                assertEquals("Trip to Baku", db.conversationDao().getConversationById(CONVERSATION)!!.title)
                val nodes = db.messageNodeDao().getNodesOfConversation(CONVERSATION)
                assertEquals(listOf(QUESTION), nodes.map { it.messages })
            }
            val job = sql.query("SELECT name, askPolicy, deliverTo FROM scheduled_jobs WHERE id = 'job-1'").use {
                it.moveToFirst()
                Triple(it.getString(0), it.getString(1), it.isNull(2))
            }
            assertEquals("the job keeps its fields and gains a null deliverTo", Triple("Morning brief", "ask", true), job)
            val run = sql.query("SELECT outcome, delivery FROM scheduled_job_runs WHERE id = 'run-1'").use {
                it.moveToFirst()
                it.getString(0) to it.isNull(1)
            }
            assertEquals("an old run keeps its outcome and has no delivery", "success" to true, run)
            for (table in listOf("pinned_grants", "notification_history", "media_ledger")) {
                val rows = sql.query("SELECT count(*) FROM `$table`").use { it.moveToFirst(); it.getLong(0) }
                assertEquals("$table exists and starts empty", 0L, rows)
            }
        }
    }

    @Test
    fun `v65 to v66 flags the waiting rows exactly as the old full read found them and adds the bin's side table`() {
        val chats = listOf(CONVERSATION, V1_CONVERSATION, FOLDER)
        var waitingBefore = emptySet<String>()
        createDatabase(65) {
            chats.forEach { id ->
                insert("ConversationEntity", "id" to id, "assistant_id" to ASSISTANT, "title" to "t", "nodes" to "[]", "create_at" to 1L, "update_at" to 2L)
            }
            // Waiting: the newest shown node holds the pending call.
            insert("message_node", "id" to "a0", "conversation_id" to CONVERSATION, "node_index" to 0, "messages" to QUESTION, "select_index" to 0)
            insert("message_node", "id" to "a1", "conversation_id" to CONVERSATION, "node_index" to 1, "messages" to PENDING_CALL, "select_index" to 0)
            // An old pending call, a newer node after it: not waiting, but the row is flagged.
            insert("message_node", "id" to "b0", "conversation_id" to V1_CONVERSATION, "node_index" to 0, "messages" to PENDING_CALL, "select_index" to 0)
            insert("message_node", "id" to "b1", "conversation_id" to V1_CONVERSATION, "node_index" to 1, "messages" to QUESTION, "select_index" to 0)
            // Pending only in a stashed version: not waiting.
            insert("message_node", "id" to "c0", "conversation_id" to FOLDER, "node_index" to 0, "messages" to QUESTION, "select_index" to 0)
            insert("message_node", "id" to "c1", "conversation_id" to FOLDER, "node_index" to 1, "messages" to PENDING_CALL, "select_index" to 0, "branch_owner" to "u1")
            // The query "Waiting on you" ran before v66, over every row.
            waitingBefore = rawQuery(
                "SELECT DISTINCT mn.conversation_id FROM message_node mn WHERE mn.branch_owner IS NULL " +
                    "AND mn.node_index = (SELECT MAX(m2.node_index) FROM message_node m2 WHERE m2.conversation_id = mn.conversation_id AND m2.branch_owner IS NULL) " +
                    "AND instr(mn.messages, ?) > 0",
                arrayOf(me.rerere.rikkahub.service.PENDING_TOOL_JSON_MARKER),
            ).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
        }
        assertEquals("the fixture has one waiting chat", setOf(CONVERSATION), waitingBefore)

        openWithRoom().use { db ->
            val sql = db.openHelper.writableDatabase
            assertEquals("migrated to the current version", LATEST_SCHEMA_VERSION, sql.version)
            runBlocking {
                assertEquals(waitingBefore, db.messageNodeDao().conversationIdsWithPendingTool().toSet())
                assertEquals(listOf(QUESTION, PENDING_CALL), db.messageNodeDao().getNodesOfConversation(CONVERSATION).map { it.messages })
            }
            val flagged = sql.query("SELECT id FROM message_node WHERE has_pending_tool = 1 ORDER BY id").use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }
            assertEquals("every row holding a pending call is flagged, and only those", listOf("a1", "b0", "c1"), flagged)
            val links = sql.query("SELECT count(*) FROM chat_bin_link").use { it.moveToFirst(); it.getLong(0) }
            assertEquals("chat_bin_link exists and starts empty", 0L, links)
        }
    }

    private fun openWithRoom(): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, NAME)
            .addMigrations(*MANUAL_MIGRATIONS.toTypedArray())
            .allowMainThreadQueries()
            .build()

    private inline fun <T> AppDatabase.use(block: (AppDatabase) -> T): T = try {
        block(this)
    } finally {
        close()
    }

    /** The exported schema of [version], as Room wrote it to app/schemas. */
    private fun schema(version: Int): JsonObject {
        val text = javaClass.classLoader!!
            .getResourceAsStream("me.rerere.rikkahub.data.db.AppDatabase/$version.json")!!
            .bufferedReader()
            .use { it.readText().replace("\r\n", "\n") }
        return Json.parseToJsonElement(text).jsonObject["database"]!!.jsonObject
    }

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    private fun tableNames(schema: JsonObject): Set<String> =
        schema.getValue("entities").jsonArray.map { it.jsonObject.str("tableName") }.toSet()

    /**
     * What Room's MigrationTestHelper.createDatabase does: the tables and indices of the exported
     * schema, Room's identity row, then [fill], stamped as [version].
     */
    private fun createDatabase(version: Int, fill: SQLiteDatabase.() -> Unit) {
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
            db.version = version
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
        const val NAME = "migration-chain"
        val V63_TABLES = listOf(
            "memory_belief", "memory_evidence", "behavior_event", "forecast", "intention_cue", "memory_idea",
            "app_usage_day", "place_visit", "known_place", "observation_coverage", "self_model",
        )
        const val ASSISTANT = "b6f1c0de-5a0c-4d6e-9a43-2f7d1c9e8a01"
        const val CONVERSATION = "7d3c6a52-0c1e-4f53-9d55-3f0e8b1d2a10"
        const val FOLDER = "f0a1d2e3-0000-4000-8000-000000000001"
        const val QUESTION = """[{"id":"u1","role":"user","parts":[{"type":"text","text":"Where should I stay?"}]}]"""
        /** A reply whose tool call waits on him, as the app stores it (PendingToolMarkerTest pins the marker). */
        const val PENDING_CALL = """[{"id":"r1","role":"assistant","parts":[{"type":"tool","toolCallId":"call-1","toolName":"book_hotel",""" +
            """"input":"{}","output":[],"approvalState":{"type":"pending"}}]}]"""
        const val ANSWERS = """[{"id":"a1","role":"assistant","parts":[{"type":"text","text":"Old town."}]},""" +
            """{"id":"a2","role":"assistant","parts":[{"type":"text","text":"Near the boulevard."}]}]"""
        const val V1_CONVERSATION = "3e9b7a14-6c2d-4f80-b1a5-0d4c8e2f7b36"
        val V1_QUESTION = UIMessage(
            id = Uuid.parse("5a1f0c3e-8d27-4b64-9e10-7c3b2a9d4e51"),
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("Sam, which seeds should Dana sow first?")),
        )
        val V1_ANSWER = UIMessage(
            id = Uuid.parse("c8d24e7b-1f9a-4c35-a6e2-5b0d3f81c97a"),
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("Peas first, then Leonie's beans a week later.")),
        )
    }
}
