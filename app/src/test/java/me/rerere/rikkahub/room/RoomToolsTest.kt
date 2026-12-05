package me.rerere.rikkahub.room

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit/2026-10-29 room-3 - the tool contract a member actually talks to.
 *
 * Two properties matter more than the happy path:
 *
 *  - the room and the member come from the tool CONTEXT, so a model cannot address another room;
 *  - every refusal is a readable reason in the result, because the model has one turn to react.
 */
class RoomToolsTest {

    private val conversation = "conv-1"
    private val coder = "assistant-coder"
    private val writer = "assistant-writer"
    private val names = mapOf(coder to "Coder", writer to "Writer")

    private val dao = RoomTaskFakeDao()
    private var now = 1_000_000L
    private val store = RoomTaskStore(dao = dao, nowMs = { now }, newId = { "task-${dao.rows.size + 1}" })

    private fun tools(
        conversationId: String? = conversation,
        member: String? = coder,
    ) = createRoomTools(
        store = store,
        invocation = ToolInvocationContext(
            callerAssistantId = member,
            callerConversationId = conversationId,
        ),
        memberNames = names,
    )

    private suspend fun call(toolName: String, args: String, origin: List<me.rerere.ai.core.Tool> = tools()): String {
        val tool = origin.first { it.name == toolName }
        val result = tool.execute(Json.parseToJsonElement(args).jsonObject)
        return result.joinToString("") { part ->
            when (part) {
                is UIMessagePart.Text -> part.text
                else -> ""
            }
        }
    }

    private fun payload(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `delegation is its own tool, offered only when a worker is wired`() {
        // It was an action of room_task, so an "Always allow" on room_task let a member start
        // background sub-agents silently, even with the assistant's Sub-agents toggle off.
        assertTrue(tools().none { it.name == "room_delegate" })
        val withWorker = createRoomTools(
            store = store,
            invocation = ToolInvocationContext(callerAssistantId = coder, callerConversationId = conversation),
            memberNames = names,
            delegate = { _, _, _, _ -> true },
        )
        assertTrue(withWorker.any { it.name == "room_delegate" })
    }

    @Test
    fun `room_task no longer delegates`() = runBlocking {
        val refused = payload(call("room_task", """{"action":"delegate","task_id":"t"}"""))
        assertEquals(false, refused["ok"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(refused["error"]!!.jsonPrimitive.content.startsWith("use_room_delegate"))
    }

    @Test
    fun `room_delegate asks every time it is used and never runs unattended`() {
        val policy = me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
        assertTrue(policy.requiresApproval("room_delegate"))
        assertFalse(policy.allowedUnattended("room_delegate"))
    }

    @Test
    fun `the tools refuse to act outside a room`() = runBlocking {
        val noConversation = payload(call("room_task", """{"action":"add","title":"x"}""", tools(conversationId = null)))
        assertEquals(false, noConversation["ok"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(noConversation["error"]!!.jsonPrimitive.content.startsWith("not_in_a_room"))

        val noMember = payload(call("room_board", "{}", tools(member = null)))
        assertTrue(noMember["error"]!!.jsonPrimitive.content.startsWith("not_in_a_room"))
    }

    @Test
    fun `add then claim then complete is the ordinary path`() = runBlocking {
        val added = payload(call("room_task", """{"action":"add","title":"write the parser"}"""))
        assertEquals(true, added["ok"]!!.jsonPrimitive.content.toBoolean())
        val id = added["task_id"]!!.jsonPrimitive.content

        val claimed = payload(call("room_task", """{"action":"claim","task_id":"$id"}"""))
        assertEquals(true, claimed["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(coder, dao.rows[id]!!.ownerMember)

        val done = payload(call("room_task", """{"action":"complete","task_id":"$id","result":"parsed 4 files"}"""))
        assertEquals(true, done["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(RoomTaskEntity.Status.DONE.wire, dao.rows[id]!!.status)
        assertEquals("parsed 4 files", dao.rows[id]!!.result)
    }

    @Test
    fun `a blank title is refused with a reason, not an exception`() = runBlocking {
        val result = payload(call("room_task", """{"action":"add","title":"   "}"""))
        assertEquals(false, result["ok"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(result["error"]!!.jsonPrimitive.content.startsWith("title_required"))
    }

    @Test
    fun `claiming somebody else's task names the holder`() = runBlocking {
        val id = store.add(conversation, "already owned")!!
        store.claim(id, writer)
        val result = payload(call("room_task", """{"action":"claim","task_id":"$id"}"""))
        assertEquals(false, result["ok"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(
            "the refusal must say who holds it: ${result["error"]}",
            result["error"]!!.jsonPrimitive.content.contains("Writer"),
        )
    }

    @Test
    fun `completing a task you do not own is refused`() = runBlocking {
        val id = store.add(conversation, "not mine")!!
        store.claim(id, writer)
        val result = payload(call("room_task", """{"action":"complete","task_id":"$id","result":"done"}"""))
        assertEquals(false, result["ok"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(result["error"]!!.jsonPrimitive.content.startsWith("not_your_task"))
    }

    @Test
    fun `assign hands the task to the named member`() = runBlocking {
        val id = store.add(conversation, "hand this on")!!
        val result = payload(call("room_task", """{"action":"assign","task_id":"$id","member":"Writer"}"""))
        assertEquals(true, result["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(writer, dao.rows[id]!!.ownerMember)
    }

    @Test
    fun `assigning to somebody outside the room is refused`() = runBlocking {
        val id = store.add(conversation, "x")!!
        val result = payload(call("room_task", """{"action":"assign","task_id":"$id","member":"Researcher"}"""))
        assertEquals(false, result["ok"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(result["error"]!!.jsonPrimitive.content.startsWith("unknown_member"))
    }

    @Test
    fun `block needs a reason and keeps it`() = runBlocking {
        val id = store.add(conversation, "deploy")!!
        store.claim(id, coder)
        val refused = payload(call("room_task", """{"action":"block","task_id":"$id","reason":" "}"""))
        assertEquals(false, refused["ok"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(refused["error"]!!.jsonPrimitive.content.startsWith("reason_required"))

        val parked = payload(call("room_task", """{"action":"block","task_id":"$id","reason":"needs a token"}"""))
        assertEquals(true, parked["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("needs a token", dao.rows[id]!!.blockedOn)
    }

    @Test
    fun `an unknown action says which actions exist`() = runBlocking {
        val result = payload(call("room_task", """{"action":"teleport"}"""))
        assertEquals(false, result["ok"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(result["error"]!!.jsonPrimitive.content.startsWith("unknown_action"))
    }

    @Test
    fun `an empty board says so instead of inviting invented work`() = runBlocking {
        val board = payload(call("room_board", "{}"))
        assertEquals("empty", board["board"]!!.jsonPrimitive.content)
        assertTrue(board.containsKey("note"))
    }

    @Test
    fun `the board counts live work and shows the owners`() = runBlocking {
        val open = store.add(conversation, "open one")!!
        val held = store.add(conversation, "held one")!!
        val finished = store.add(conversation, "finished one")!!
        store.claim(held, coder)
        store.claim(finished, coder)
        store.complete(finished, coder, "done")

        val board = payload(call("room_board", "{}"))
        assertEquals("1", board["open"]!!.jsonPrimitive.content)
        assertEquals("1", board["claimed"]!!.jsonPrimitive.content)
        assertEquals("1", board["done"]!!.jsonPrimitive.content)
        val text = board["text"]!!.jsonPrimitive.content
        assertTrue("the owner must be named: $text", text.contains("Coder"))
        assertFalse("a done task is not open work", text.contains("[open] finished one"))
        assertTrue(open.isNotBlank() && held.isNotBlank())
    }
}
