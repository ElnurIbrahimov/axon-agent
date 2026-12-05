package me.rerere.rikkahub.data.ai.memory.saydo

import android.app.Application
import androidx.room.Room
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.DenialSource
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.APPROVED_TOOL_MARKER
import me.rerere.rikkahub.data.db.dao.DENIED_TOOL_MARKER
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.lock.LockedChats
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Memory plan 2.2 - the say-do miner over real Room, with node JSON written the way the app
 * writes it. The candidate query itself needs SQLite's JSON1, which the JVM test SQLite lacks,
 * so the test hands every node in and the miner's own checks (window, chat kind) must hold.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SayDoMinerTest {

    private lateinit var db: AppDatabase
    private lateinit var miner: SayDoMiner
    private val zone = TimeZone.currentSystemDefault()
    private val now = LocalDateTime(2026, 11, 20, 12, 0).toInstant(zone).toEpochMilliseconds()
    private val marked = mutableListOf<Uuid>()
    private val modelA = Uuid.random()
    private val modelB = Uuid.random()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        LockedChats.replace(emptySet())
        miner = SayDoMiner(
            context = RuntimeEnvironment.getApplication(),
            conversationDao = db.conversationDao(),
            nodeDao = db.messageNodeDao(),
            behaviorDao = db.behaviorDao(),
            commitmentDao = db.commitmentDao(),
            candidateNodes = { _, _ -> db.messageNodeDao().getNodesOfConversations(db.conversationDao().getAllIds()) },
        )
    }

    @After
    fun tearDown() {
        db.close()
        LockedChats.replace(emptySet())
        marked.forEach { HeadlessConversations.unmark(it) }
    }

    private fun time(ms: Long) = kotlin.time.Instant.fromEpochMilliseconds(ms).toLocalDateTime(zone)

    private fun user(text: String, depth: String? = null) = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
        createdAt = time(now - 11 * HOUR),
        researchDepth = depth,
    )

    private fun reply(text: String, model: Uuid?, minute: Int = 0, parts: List<UIMessagePart> = emptyList()) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)) + parts,
        createdAt = time(now - 11 * HOUR + minute * MINUTE),
        modelId = model,
    )

    private suspend fun chat(
        updatedAt: Long = now - 10 * HOUR,
        ephemeral: Boolean = false,
        roomMode: String = "",
    ): String {
        val id = Uuid.random().toString()
        db.conversationDao().insert(
            ConversationEntity(
                id = id,
                assistantId = "assistant",
                title = "A chat",
                nodes = "[]",
                createAt = updatedAt - HOUR,
                updateAt = updatedAt,
                chatSuggestions = "[]",
                isPinned = false,
                isEphemeral = ephemeral,
                roomMode = roomMode,
            ),
        )
        return id
    }

    private suspend fun node(conversationId: String, index: Int, messages: List<UIMessage>, select: Int = 0): String {
        val id = Uuid.random().toString()
        db.messageNodeDao().insert(MessageNodeEntity(id, conversationId, index, JsonInstant.encodeToString(messages), select))
        return id
    }

    /** A chat with his question and a regenerated reply (three versions, the first shown). */
    private suspend fun regenChat(updatedAt: Long = now - 10 * HOUR, ephemeral: Boolean = false, roomMode: String = ""): String {
        val id = chat(updatedAt, ephemeral, roomMode)
        node(id, 0, listOf(user("What is a monad?")))
        node(id, 1, listOf(reply("A long answer about monads.", modelA), reply("Short.", modelB, 1), reply("Medium answer.", modelA, 2)))
        return id
    }

    private fun features(json: String?) = JsonInstant.decodeFromString(PairFeatures.serializer(), json!!)

    @Test
    fun `kept is the shown version and a newer one he went back from counts as passed over`() = runBlocking {
        val id = chat()
        node(id, 0, listOf(user("Explain the attention mechanism in transformers", depth = "research")))
        val long = reply("A very long and thorough answer about attention, with many details and examples.", modelA)
        val short = reply("Attention weighs tokens.", modelB, 1)
        val medium = reply("Attention lets each token weigh the others by relevance.", modelA, 2)
        val nodeId = node(id, 1, listOf(long, short, medium), select = 1)

        miner.mine(now)

        val regen = db.behaviorDao().since(0).single { it.kind == SayDoKinds.REGEN_PAIR }
        assertEquals("regen:$nodeId:${short.id}", regen.dedupeKey)
        assertEquals(modelB.toString(), regen.modelId)
        assertEquals(ChatTypes.RESEARCH, regen.chatType)
        val pair = features(regen.featuresJson)
        assertEquals(textOf(short).length, pair.kept.len)
        assertEquals(setOf(textOf(long).length, textOf(medium).length), pair.rejected.map { it.len }.toSet())
        assertEquals("en", pair.userLang)
    }

    @Test
    fun `a version without a model is his edit of the reply it replaced`() = runBlocking {
        val id = chat()
        node(id, 0, listOf(user("Write me a summary")))
        val generated = reply("A long generated summary with every point spelled out in full detail.", modelA)
        val edited = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("A short summary.")),
            createdAt = time(now - 10 * HOUR - 30 * MINUTE),
        )
        val nodeId = node(id, 1, listOf(generated, edited), select = 1)

        miner.mine(now)

        val events = db.behaviorDao().since(0)
        val edit = events.single { it.kind == SayDoKinds.EDIT_PAIR }
        assertEquals("edit:$nodeId:${edited.id}", edit.dedupeKey)
        val pair = features(edit.featuresJson)
        assertEquals(textOf(edited).length, pair.kept.len)
        assertEquals(listOf(textOf(generated).length), pair.rejected.map { it.len })
        assertTrue("an edit is not a regenerate", events.none { it.kind == SayDoKinds.REGEN_PAIR && it.subject == nodeId })
    }

    @Test
    fun `incognito, headless, room, locked and unsettled chats are skipped`() = runBlocking {
        val ok = regenChat()
        val incognito = regenChat(ephemeral = true)
        val room = regenChat(roomMode = "mention")
        val unsettled = regenChat(updatedAt = now - HOUR)
        val headless = regenChat()
        Uuid.parse(headless).also { marked += it; HeadlessConversations.mark(it) }
        val locked = regenChat()
        LockedChats.replace(setOf(locked))

        miner.mine(now)

        val chats = db.behaviorDao().since(0).mapNotNull { it.sourceConversationId }.toSet()
        assertEquals(setOf(ok), chats)
        assertTrue(listOf(incognito, room, unsettled, headless, locked).none { it in chats })
    }

    @Test
    fun `mining a chat touched again adds nothing new`() = runBlocking {
        val id = regenChat()
        db.commitmentDao().upsert(
            me.rerere.rikkahub.data.db.entity.CommitmentEntity(
                id = "k1",
                text = "call mom",
                status = CommitmentStatus.DONE,
                createdAt = now - 3 * DAY,
                updatedAt = now - DAY,
            ),
        )
        val first = miner.mine(now)
        val stored = db.behaviorDao().since(0).size
        assertTrue(first >= 2)
        assertEquals(first, stored)

        // He opened the chat again without choosing anything new: it is read again, nothing is added.
        val entity = db.conversationDao().getConversationById(id)!!
        db.conversationDao().update(entity.copy(updateAt = now + HOUR))
        assertEquals(0, miner.mine(now + DAY))
        assertEquals(stored, db.behaviorDao().since(0).size)
    }

    @Test
    fun `only his own refusals count`() = runBlocking {
        val id = chat()
        node(id, 0, listOf(user("Clean up the server")))
        fun tool(callId: String, name: String, state: ToolApprovalState) = UIMessagePart.Tool(
            toolCallId = callId,
            toolName = name,
            input = "{}",
            output = listOf(UIMessagePart.Text("done")),
            approvalState = state,
        )
        val message = reply(
            "Working on it.",
            modelA,
            parts = listOf(
                tool("c1", "web_fetch", ToolApprovalState.Approved),
                tool("c2", "termux_run_command", ToolApprovalState.Denied("not now", DenialSource.USER)),
                tool("c3", "ssh_exec", ToolApprovalState.Denied("interrupted_unknown_outcome", DenialSource.INTERRUPTED)),
                // Stored before the source existed: decodes as USER, but the reason says the floor blocked it.
                tool("c4", "termux_run_command", ToolApprovalState.Denied("blocked by safety floor: rm -rf")),
                tool("c5", "search_web", ToolApprovalState.Auto),
            ),
        )
        node(id, 1, listOf(message))
        // The candidate query finds such nodes by these markers in the stored JSON.
        val stored = JsonInstant.encodeToString(listOf(message))
        assertTrue(stored.contains(APPROVED_TOOL_MARKER))
        assertTrue(stored.contains(DENIED_TOOL_MARKER))

        miner.mine(now)

        val events = db.behaviorDao().since(0)
        val denied = events.filter { it.kind == SayDoKinds.TOOL_DENIED }
        assertEquals(listOf("termux_run_command"), denied.map { it.subject })
        assertEquals("tool:${message.id}:c2", denied.single().dedupeKey)
        assertEquals(listOf("web_fetch"), events.filter { it.kind == SayDoKinds.TOOL_APPROVED }.map { it.subject })
    }

    @Test
    fun `a commitment closed is logged at once and the night does not count it twice`() = runBlocking {
        val store = CommitmentStore(db.commitmentDao(), db.behaviorDao())
        val done = store.add("send the report", nowMs = now - 3 * DAY)
        store.setStatus(done, CommitmentStatus.DONE, now - DAY)
        assertNotNull(db.behaviorDao().getByDedupeKey("commitment:$done:done"))
        val stale = store.add("renew the passport", dueAt = now - 20 * DAY, nowMs = now - 30 * DAY)
        store.add("buy milk", dueAt = now - 2 * DAY, nowMs = now - 3 * DAY)

        miner.mine(now)

        val events = db.behaviorDao().since(0)
        assertEquals(1, events.count { it.kind == SayDoKinds.COMMITMENT_DONE })
        assertEquals(listOf(stale), events.filter { it.kind == SayDoKinds.COMMITMENT_STALE }.map { it.subject })
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
    }
}
