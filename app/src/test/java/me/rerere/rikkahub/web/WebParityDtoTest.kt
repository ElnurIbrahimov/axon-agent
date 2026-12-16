package me.rerere.rikkahub.web

import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.StepUsage
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.room.RoomAside
import me.rerere.rikkahub.service.AppOrigin
import me.rerere.rikkahub.service.MessageQueueState
import me.rerere.rikkahub.service.QueuedMessage
import me.rerere.rikkahub.ui.pages.chat.visibleInChat
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ConversationDto
import me.rerere.rikkahub.web.dto.MessageDto
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.routes.singleNodeDiffOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** B8b W7/W11: the web companion reads what the phone shows, from the same rules. */
class WebParityDtoTest {

    private fun json(message: UIMessage): JsonObject =
        Json.parseToJsonElement(JsonInstant.encodeToString(MessageDto.serializer(), message.toDto())).jsonObject

    @Test
    fun `a reply carries what the phone shows under it`() {
        val speaker = Uuid.random()
        val reply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("cut off")),
            speakerId = speaker,
            stopReason = "truncated",
            finishReason = "length",
            stepUsages = listOf(StepUsage(prompt = 1_000, cached = 800, completion = 50, miss = "idle")),
            usage = TokenUsage(promptTokens = 1_000, completionTokens = 50, cacheWriteTokens = 120, cost = 0.0123, lastRequestPromptTokens = 700),
        )
        val dto = json(reply)
        assertEquals("ASSISTANT", dto["role"]!!.jsonPrimitive.content)
        assertEquals(speaker.toString(), dto["speakerId"]!!.jsonPrimitive.content)
        assertEquals("truncated", dto["stopReason"]!!.jsonPrimitive.content)
        assertEquals("length", dto["finishReason"]!!.jsonPrimitive.content)
        assertEquals("idle", dto["stepUsages"]!!.jsonArray.single().jsonObject["miss"]!!.jsonPrimitive.content)
        val usage = dto["usage"]!!.jsonObject
        assertEquals("0.0123", usage["cost"]!!.jsonPrimitive.content)
        assertEquals("120", usage["cacheWriteTokens"]!!.jsonPrimitive.content)
        assertEquals("700", usage["lastRequestPromptTokens"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a reply is priced as the phone prices it`() {
        val reported = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), usage = TokenUsage(promptTokens = 10, cost = 0.0123))
        assertEquals(me.rerere.rikkahub.web.dto.CostDto(usd = 0.0123, estimated = false), reported.toDto().cost)

        val model = me.rerere.ai.provider.Model(modelId = "priced", pricePromptPerToken = 0.000001, priceCompletionPerToken = 0.000002)
        val listed = UIMessage(
            role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id,
            usage = TokenUsage(promptTokens = 1_000, completionTokens = 500),
        )
        val priced = listed.toDto { id -> model.takeIf { it.id == id } }.cost!!
        assertEquals(0.002, priced.usd, 1e-12)
        assertNull("no price, nothing reported", listed.toDto().cost)
    }

    @Test
    fun `a message he sent carries its research depth, an app-written one its origin`() {
        val asked = json(UIMessage.user("dig into it").copy(researchDepth = "deep"))
        assertEquals("deep", asked["researchDepth"]!!.jsonPrimitive.content)
        val job = json(UIMessage.user("[System] run the job").copy(appOrigin = AppOrigin.SCHEDULED_JOB))
        assertEquals(AppOrigin.SCHEDULED_JOB, job["appOrigin"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the web hides exactly what the phone hides`() {
        val brief = MessageNode.of(UIMessage.user("[System] the job's task").copy(appOrigin = AppOrigin.SCHEDULED_JOB))
        val helper = MessageNode.of(UIMessage.user("helper results").copy(appOrigin = AppOrigin.SUB_AGENT))
        val aside = MessageNode.of(UIMessage.user("an aside's line").copy(appOrigin = RoomAside.ORIGIN))
        val typed = MessageNode.of(UIMessage.user("thanks"))
        val reply = MessageNode.of(UIMessage.assistant("you're welcome"))
        val nodes = listOf(brief, typed, helper, reply, aside)

        val shownOnWeb = nodes.filterNot { it.currentMessage.toDto().hiddenInChat }
        assertEquals(nodes.visibleInChat(), shownOnWeb)
        assertEquals(listOf(typed, reply, aside), shownOnWeb)
    }

    @Test
    fun `a conversation carries its own model, memory switch, stars and queue`() {
        val model = Uuid.random()
        val starred = MessageNode(messages = listOf(UIMessage.assistant("keep this")), isFavorite = true)
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(MessageNode.of(UIMessage.user("hi")), starred),
            chatModelId = model,
            memoryEnabled = false,
        )
        val queued = QueuedMessage(parts = listOf(UIMessagePart.Text("after the reply")), restored = true)
        val dto = conversation.toDto(isGenerating = true, queue = MessageQueueState(messages = listOf(queued), paused = false))
        val encoded = Json.parseToJsonElement(JsonInstant.encodeToString(ConversationDto.serializer(), dto)).jsonObject

        assertEquals(model.toString(), encoded["chatModelId"]!!.jsonPrimitive.content)
        assertFalse(encoded["memoryEnabled"]!!.jsonPrimitive.boolean)
        val nodes = encoded["messages"]!!.jsonArray
        assertFalse(nodes[0].jsonObject["isFavorite"]!!.jsonPrimitive.boolean)
        assertTrue(nodes[1].jsonObject["isFavorite"]!!.jsonPrimitive.boolean)
        val queue = encoded["queue"]!!.jsonObject
        assertEquals(queued.id.toString(), queue["messages"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
        assertTrue("kept messages wait for Resume", queue["waitsForResume"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `a change to the chat's own fields is sent whole, not as a node update`() {
        val node = MessageNode.of(UIMessage.assistant("v1"))
        val before = Conversation(assistantId = Uuid.random(), messageNodes = listOf(node)).toDto()
        val nodeChanged = Conversation(
            id = Uuid.parse(before.id), assistantId = Uuid.parse(before.assistantId),
            messageNodes = listOf(node.copy(messages = listOf(UIMessage.assistant("v2")))),
        ).toDto().copy(createAt = before.createAt)
        assertEquals("a plain node change is a node update", 0, before.singleNodeDiffOrNull(nodeChanged)?.nodeIndex)
        assertNull("the chat's model", before.singleNodeDiffOrNull(nodeChanged.copy(chatModelId = Uuid.random().toString())))
        assertNull("its memory switch", before.singleNodeDiffOrNull(nodeChanged.copy(memoryEnabled = true)))
        val queued = MessageQueueState(messages = listOf(QueuedMessage(parts = listOf(UIMessagePart.Text("next")))))
        assertNull("its queue", before.singleNodeDiffOrNull(nodeChanged.copy(queue = queued.toDto())))
    }

    @Test
    fun `a pending tool names the grant its approval card offers`() {
        fun pending(name: String, input: String = "{}") = UIMessagePart.Tool(
            toolCallId = "call-$name", toolName = name, input = input, approvalState = ToolApprovalState.Pending,
        )
        val chat = pending("send_note")
        val task = pending("termux_run_command", """{"command":"ls"}""")
        val host = pending("termux_run_command", """{"command":"curl -s https://api.example.com/v1"}""").copy(toolCallId = "call-host")
        val none = pending("calendar_delete_event")
        val done = pending("send_note").copy(toolCallId = "call-done", approvalState = ToolApprovalState.Approved)
        val offers = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(chat, task, host, none, done)).toDto().grantOffers

        assertEquals(
            listOf(Triple("call-send_note", "chat", null), Triple("call-termux_run_command", "task", null), Triple("call-host", "host", "api.example.com")),
            offers.map { Triple(it.toolCallId, it.scope, it.host) },
        )
    }

    @Test
    fun `the card's grant rule refuses what the phone never offers`() {
        fun offer(name: String) = ToolApprovalDefaults.grantOffer(UIMessagePart.Tool(toolCallId = "c", toolName = name, input = "{}"))
        assertEquals(ToolApprovalDefaults.GrantOffer.Scope.CHAT, offer("web_fetch")?.scope)
        assertNull("no grant covers a calendar delete", offer("calendar_delete_event"))
        assertNull("installs ask every call", offer("mcp_add"))
        assertNull("argument-scoped", offer("termux_read_file"))
        assertNull("workspace tools", offer("workspace_write_file"))
    }

    @Test
    fun `what the browser queued is still the browser's after a restart`() {
        val queued = QueuedMessage(parts = listOf(UIMessagePart.Text("from the browser")), webTurn = true)
        val his = QueuedMessage(parts = listOf(UIMessagePart.Text("from the phone")))
        val kept = me.rerere.rikkahub.service.persistableInput(listOf(queued, his), listOf("a note"), 1L, steerFromWeb = true)!!
        val back = me.rerere.rikkahub.service.restoredInput(kept).messages

        assertEquals(listOf(true, false, true), back.map { it.webTurn })
        assertTrue("held for Resume", back.all { it.restored })
    }
}
