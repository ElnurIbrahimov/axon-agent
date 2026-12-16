package me.rerere.rikkahub.web.routes

import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.cost.CostEstimate
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.ui.components.subagent.LiveChildCost
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ConversationDto
import me.rerere.rikkahub.web.dto.ConversationNodeUpdateEvent
import me.rerere.rikkahub.web.dto.MessageDto
import me.rerere.rikkahub.web.dto.MessageNodeDto
import me.rerere.rikkahub.web.redactSettingsJsonForWeb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B8d W14 - lighter streams: the conversation stream sends each changed node on its own (parallel
 * crew replies no longer resend the chat) at about ten a second, and the settings stream sends only
 * the sections that changed. Plus what the web chat shows beside its messages: the memories a
 * reply used and the sub-agents' spend.
 */
class WebLighterStreamsTest {

    private fun messageDto(id: String, text: String) = MessageDto(
        id = id,
        role = "ASSISTANT",
        parts = listOf(UIMessagePart.Text(text)),
        createdAt = "2026-12-15T10:00:00",
    )

    private fun node(id: String, text: String) = MessageNodeDto(id, listOf(messageDto("m-$id", text)), 0)

    private fun dto(vararg nodes: MessageNodeDto, generating: Boolean = true) = ConversationDto(
        id = "c1",
        assistantId = "a1",
        title = "Crew chat",
        messages = nodes.toList(),
        chatSuggestions = emptyList(),
        isPinned = false,
        createAt = 1,
        updateAt = 2,
        isGenerating = generating,
    )

    private fun decode(event: io.ktor.sse.ServerSentEvent) =
        JsonInstant.decodeFromString<ConversationNodeUpdateEvent>(event.data!!)

    @Test
    fun `two replies streaming side by side are two node updates, not a snapshot`() {
        val before = dto(node("q", "Plan the trip"), node("a", "Vera: I"), node("b", "Rex: We"))
        val after = dto(node("q", "Plan the trip"), node("a", "Vera: I think"), node("b", "Rex: We could"))

        val events = conversationStreamEvents(sequence = 4, previous = before, current = after)

        assertEquals(listOf("node_update", "node_update"), events.map { it.event })
        assertEquals(listOf(1, 2), events.map { decode(it).nodeIndex })
        assertEquals(listOf("a", "b"), events.map { decode(it).nodeId })
        assertTrue("one sequence for the one update", events.all { it.id == "4" })
    }

    @Test
    fun `a node added at the end goes as an update after the changed one`() {
        val before = dto(node("q", "Hi"), node("a", "Hel"))
        val after = dto(node("q", "Hi"), node("a", "Hello"), node("c", "Rex: and"))

        val events = conversationStreamEvents(sequence = 5, previous = before, current = after)

        assertEquals(listOf(1, 2), events.map { decode(it).nodeIndex })
    }

    @Test
    fun `a removed node or another node in a node's place is a snapshot`() {
        val before = dto(node("q", "Hi"), node("a", "Hello"), node("b", "Hey"))

        val removed = conversationStreamEvents(6, before, dto(node("q", "Hi"), node("a", "Hello")))
        val replaced = conversationStreamEvents(7, before, dto(node("q", "Hi"), node("b", "Hey"), node("c", "New")))

        assertEquals(listOf("snapshot"), removed.map { it.event })
        assertEquals(listOf("snapshot"), replaced.map { it.event })
    }

    @Test
    fun `the end of a reply alone is the last node's update, and no change sends nothing`() {
        val running = dto(node("q", "Hi"), node("a", "Hello"))
        val done = dto(node("q", "Hi"), node("a", "Hello"), generating = false)

        val events = conversationStreamEvents(8, running, done)

        assertEquals(listOf("node_update"), events.map { it.event })
        assertFalse(decode(events.single()).isGenerating)
        assertEquals(1, decode(events.single()).nodeIndex)
        assertTrue(conversationStreamEvents(9, done, done.copy()).isEmpty())
    }

    @Test
    fun `updates are sent about ten a second, and the last one always`() = runTest {
        val values = flow {
            repeat(30) { index ->
                emit(index)
                delay(10)
            }
        }

        val sent = values.throttleLatest(100.milliseconds).toList()

        assertEquals("the first at once", 0, sent.first())
        assertEquals("the final state", 29, sent.last())
        assertTrue("about one per 100 ms, not one per chunk: $sent", sent.size in 3..5)
    }

    @Test
    fun `settings go whole once, then only the sections that changed`() {
        val first = Settings()
        val whole = settingsEvent(null, redact(first))!!
        assertEquals("settings", whole.event)

        val changed = first.copy(assistantId = Uuid.random())
        val patch = settingsEvent(redact(first), redact(changed))!!
        assertEquals("settings_patch", patch.event)
        val body = JsonInstant.parseToJsonElement(patch.json).jsonObject
        assertEquals(setOf("assistantId"), body["changed"]!!.jsonObject.keys)
        assertEquals(changed.assistantId.toString(), body["changed"]!!.jsonObject["assistantId"]!!.jsonPrimitive.content)
        assertTrue(body["removed"]!!.jsonArray.isEmpty())

        val gone = JsonObject(redact(first) - "displaySetting")
        val removal = JsonInstant.parseToJsonElement(settingsEvent(redact(first), gone)!!.json).jsonObject
        assertEquals(listOf("displaySetting"), removal["removed"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `a change the browser cannot see sends nothing, such as a new API key`() {
        val provider = ProviderSetting.OpenAI(apiKey = "old-key-value")
        // One Settings, changed only in the key: Settings() draws new random ids for its default
        // models each time, and two of them would differ in those sections.
        val before = Settings(providers = listOf(provider))
        val after = before.copy(providers = listOf(provider.copy(apiKey = "new-key-value")))

        assertNull(settingsEvent(redact(before), redact(after)))
    }

    private fun redact(settings: Settings): JsonObject = redactSettingsJsonForWeb(settings) as JsonObject

    @Test
    fun `the memory chip lists the memories its reply used, once each, in order`() {
        val reply = UIMessage.assistant("Your sister lives in Baku.").copy(
            annotations = listOf(
                UIMessageAnnotation.RecalledMemory(ids = listOf(7, 3), count = 2),
                UIMessageAnnotation.RecalledMemory(ids = listOf(3, 9), count = 2),
            ),
        )
        val ids = recalledMemoryIds(reply)
        assertEquals(listOf(7, 3, 9), ids)

        val listed = recalledMemoryDtos(
            ids,
            listOf(AssistantMemory(id = 9, content = "Likes tea"), AssistantMemory(id = 7, content = "Sister in Baku", pinned = true)),
        )
        assertEquals("one no longer on the phone is left out", listOf(7, 9), listed.map { it.id })
        assertTrue(listed.first().pinned)
    }

    @Test
    fun `the memory chip finds a reply still being written, before it is saved`() = runTest {
        val reply = UIMessage.assistant("Your sister lives in Baku.").copy(
            annotations = listOf(UIMessageAnnotation.RecalledMemory(ids = listOf(7), count = 1)),
        )
        val live = Conversation.ofId(id = Uuid.random(), messages = listOf(MessageNode.of(reply)))
        val memoriesById: suspend (List<Int>) -> List<AssistantMemory> = { ids -> ids.map { AssistantMemory(id = it, content = "memory $it") } }
        var storedRead = false

        val fromLive = webRecalledMemories(live, stored = { storedRead = true; null }, memoriesById = memoriesById, messageId = reply.id)
        assertEquals(listOf(7), fromLive.map { it.id })
        assertFalse("the saved chat is not read", storedRead)

        val fromSaved = webRecalledMemories(null, stored = { live }, memoriesById = memoriesById, messageId = reply.id)
        assertEquals(listOf(7), fromSaved.map { it.id })

        val missing = runCatching { webRecalledMemories(null, { null }, memoriesById, Uuid.random()) }.exceptionOrNull()
        assertTrue("a message in neither is not found: $missing", missing is NotFoundException)
    }

    @Test
    fun `the chat's cost counts what its sub-agents spent, the running ones as an estimate`() {
        val settled = CostEstimate(0.20, estimated = false)
        val running = LiveChildCost(runningIds = setOf("run-1"), runningUsd = 0.05)

        val both = childCostDto(settled, running)
        assertEquals(0.25, both.usd, 1e-9)
        assertTrue("a live tally is an estimate", both.estimated)

        assertEquals(0.20, childCostDto(settled, LiveChildCost()).usd, 1e-9)
        assertFalse(childCostDto(settled, LiveChildCost()).estimated)
        assertEquals("nothing spent", 0.0, childCostDto(null, LiveChildCost()).usd, 0.0)
    }
}
