package me.rerere.rikkahub.web

import java.time.LocalDate
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.CrewNotes
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomSpend
import me.rerere.rikkahub.room.TeamItem
import me.rerere.rikkahub.room.TeamPhase
import me.rerere.rikkahub.room.TeamTaskState
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.ui.pages.chat.visibleInChat
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ConversationDto
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.dto.toListDto
import me.rerere.rikkahub.web.dto.webCrew
import me.rerere.rikkahub.web.routes.SPLIT_SETTLE
import me.rerere.rikkahub.web.routes.nodeDiffsOrNull
import me.rerere.rikkahub.web.routes.requireWebEditableAssistant
import me.rerere.rikkahub.web.routes.webAssistantPickOrNull
import me.rerere.rikkahub.web.routes.webAssistantScope
import me.rerere.rikkahub.web.routes.webCrewReplyTo
import me.rerere.rikkahub.web.routes.webCrewSend
import me.rerere.rikkahub.web.routes.webSplitDecision
import me.rerere.rikkahub.web.routes.withSplitDecided
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** B8c W7/W8: a chat's crew as the browser reads it, from the phone's own rules. */
class WebCrewDtoTest {

    private val today = LocalDate.now().toString()
    private val rex = Assistant(
        name = "Rex", avatar = Avatar.Emoji("🦖"), roomRole = "Finds sources",
        systemPrompt = "Rex's private persona", tags = listOf(CREW_MEMBERS_TAG_ID),
    )
    private val vera = Assistant(name = "Vera", avatar = Avatar.Image("file:///data/vera.png"), tags = listOf(CREW_MEMBERS_TAG_ID))
    private val rexSeat = SubAgentProfile(name = "Rex", description = "Finds sources", linkedAssistantId = rex.id, lessons = listOf("Rex's private lesson"))
    private val lead = Assistant(name = "Lead", systemPrompt = "The lead's own prompt", subAgents = listOf(rexSeat))
    private val plain = Assistant(name = "Plain")
    private val settings = Settings(assistantId = lead.id, assistants = listOf(lead, rex, vera, plain))

    private fun row(id: String, title: String, status: String, runId: String? = null) = RoomTaskEntity(
        id = id, conversationId = "c", title = title, status = status, runId = runId, createdAtMs = 1, updatedAtMs = 1,
    )

    private val task = TeamTaskState(
        id = "task-1", goal = "Plan the trip", lead = lead.id.toString(), phase = TeamPhase.RUNNING, turnsUsed = 2,
        items = linkedMapOf(
            "i1" to TeamItem(assignee = rex.id.toString(), kind = TeamItem.KIND_READ, runId = "run-1"),
            "i2" to TeamItem(assignee = lead.id.toString(), kind = TeamItem.KIND_ACT),
        ),
    )
    private val board = listOf(row("i2", "Book it", "open"), row("i1", "Find flights", "done"), row("other", "Not in the task", "open"))

    private val gone = Uuid.random()
    private val crewChat = Conversation(
        assistantId = lead.id,
        messageNodes = emptyList(),
        participants = listOf(rex.id, vera.id, gone),
        roomHostId = lead.id,
        roomMode = RoomMode.MENTION,
        roomConfig = RoomConfig(kind = RoomKind.WORK, spend = RoomSpend(day = today, usd = 0.25), teamTask = task).withCap(1.0),
    )

    @Test
    fun `a crew chat carries its members lead first, who @ names, and a summary of its settings`() {
        val crew = webCrew(crewChat, settings, board, today)!!
        assertEquals(listOf(lead.id, rex.id, vera.id, gone).map { it.toString() }, crew.members.map { it.id })
        assertEquals(listOf(true, false, false, false), crew.members.map { it.lead })
        assertEquals("🦖", crew.members[1].emoji)
        assertEquals("Finds sources", crew.members[1].role)
        assertEquals("file:///data/vera.png", crew.members[2].imageUrl)
        assertTrue("a deleted member is a former member", crew.members[3].gone && crew.members[3].name.isEmpty())
        assertEquals(listOf("Lead", "Rex", "Vera"), crew.mentions.map { it.name })
        assertTrue(crew.everyone)
        assertEquals("work", crew.kind)
        assertEquals(1.0, crew.capUsd!!, 1e-9)
        assertEquals(0.25, crew.spentUsd, 1e-9)
        assertFalse(crew.overBudget)

        val card = crew.task!!
        assertEquals("running", card.phase)
        assertEquals("the plan's items in plan order, from the board", listOf("Find flights", "Book it"), card.items.map { it.title })
        assertEquals(listOf("done", "open"), card.items.map { it.status })
        assertEquals(listOf(rex.id.toString(), lead.id.toString()), card.items.map { it.assignee })
        assertEquals(listOf("read", "act"), card.items.map { it.kind })
        assertEquals("run-1", card.items[0].runId)

        val dto = crewChat.toDto(crew = crew)
        assertEquals(listOf(rex.id, vera.id, gone).map { it.toString() }, dto.participants)
        assertEquals("mention", dto.roomMode)
        assertEquals(lead.id.toString(), dto.roomHostId)
        assertEquals(crew, dto.crew)
    }

    @Test
    fun `a crew chat over today's limit says so, and a finished task has no card`() {
        val spent = crewChat.copy(
            roomConfig = crewChat.roomConfig.copy(spend = RoomSpend(day = today, usd = 1.5), teamTask = task.copy(phase = TeamPhase.DONE)),
        )
        val crew = webCrew(spent, settings, board, today)!!
        assertTrue(crew.overBudget)
        assertNull(crew.task)
    }

    @Test
    fun `a 1-1 chat with a lead lists its working crew and @ its seats, with no everyone`() {
        val chat = Conversation(assistantId = lead.id, messageNodes = emptyList())
        val crew = webCrew(chat, settings, today = today)!!
        assertEquals(listOf(lead.id.toString(), rex.id.toString()), crew.members.map { it.id })
        assertEquals(listOf("Rex"), crew.mentions.map { it.name })
        assertEquals(rex.id.toString(), crew.mentions.single().id)
        assertEquals("Finds sources", crew.mentions.single().detail)
        assertFalse(crew.everyone)
        assertNull("a 1:1 chat has no crew limit", crew.capUsd)
        assertNull("an assistant with no crew has none", webCrew(Conversation(assistantId = plain.id, messageNodes = emptyList()), settings, today = today))
    }

    @Test
    fun `a 1-1 crew task whose crew is gone shows the lead alone and says so`() {
        val alone = lead.copy(subAgents = emptyList())
        val chat = Conversation(assistantId = lead.id, messageNodes = emptyList(), roomConfig = RoomConfig(teamTask = task))
        val crew = webCrew(chat, settings.copy(assistants = listOf(alone, rex)), board, today)!!
        assertEquals(listOf(lead.id.toString()), crew.members.map { it.id })
        assertTrue(crew.crewGone)
        assertNotNull(crew.task)
    }

    @Test
    fun `a crew member's prompt, model and lessons never reach the browser`() {
        val conversation = JsonInstant.encodeToString(ConversationDto.serializer(), crewChat.toDto(crew = webCrew(crewChat, settings, board, today)))
        assertFalse(conversation.contains("Rex's private persona"))

        val streamed = redactSettingsForWeb(settings)
        assertFalse("the member's prompt", streamed.contains("Rex's private persona"))
        assertFalse("the seat's lessons", streamed.contains("Rex's private lesson"))
        assertTrue("a visible assistant is sent as before", streamed.contains("The lead's own prompt"))
        val face = assistantForWeb(rex)
        assertEquals(listOf(rex.id, rex.name, rex.avatar, rex.roomRole, rex.tags), listOf(face.id, face.name, face.avatar, face.roomRole, face.tags))
        assertEquals("", face.systemPrompt)
    }

    /** A pin (B7 already hides crew notes through hiddenInChat): the browser reads that rule, not a copy. */
    @Test
    fun `crew notes are hidden through the one shared rule`() {
        val cue = MessageNode.of(UIMessage.user("Crew task: the plan").copy(appOrigin = CrewNotes.CREW_CUE_ORIGIN))
        val results = MessageNode.of(UIMessage.user("helpers found").copy(appOrigin = CrewNotes.CREW_RESULTS_ORIGIN))
        val asked = MessageNode.of(UIMessage.user("Crew task: plan the trip"))
        val answer = MessageNode.of(UIMessage.assistant("Here is the plan"))
        val nodes = listOf(asked, cue, results, answer)

        assertEquals(listOf(false, true, true, false), nodes.map { it.currentMessage.toDto().hiddenInChat })
        assertEquals(nodes.visibleInChat(), nodes.filterNot { it.currentMessage.toDto().hiddenInChat })
    }

    @Test
    fun `a near-copy folds in the browser exactly as on the phone`() {
        val said = MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Take the train")), speakerId = rex.id))
        val copy = MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("The train, yes")), speakerId = vera.id,
                annotations = listOf(UIMessageAnnotation.RoomTurn(reason = "duplicate", target = said.currentMessage.id.toString())),
            ),
        )
        val other = MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Fly")), speakerId = vera.id))
        val nodes = listOf(said, copy, other)

        val dtos = nodes.map { it.currentMessage.toDto() }
        assertEquals(listOf(false, true, false), dtos.map { it.foldedCopy })
        assertFalse("folded, not hidden", dtos[1].hiddenInChat)
        assertEquals(nodes.visibleInChat(), nodes.filterNot { it.currentMessage.toDto().let { dto -> dto.hiddenInChat || dto.foldedCopy } })
    }

    @Test
    fun `a crew chat is flagged in the list`() {
        assertTrue(crewChat.toListDto().isCrew)
        assertFalse(Conversation(assistantId = lead.id, messageNodes = emptyList()).toListDto().isCrew)
    }

    @Test
    fun `a change to the crew is sent whole, not as a node update`() {
        val node = MessageNode.of(UIMessage.assistant("v1"))
        val before = crewChat.copy(messageNodes = listOf(node)).toDto(crew = webCrew(crewChat, settings, board, today))
        val moved = before.copy(messages = listOf(node.copy(messages = listOf(UIMessage.assistant("v2"))).toDto()))
        assertEquals("a plain node change is a node update", 0, before.nodeDiffsOrNull(moved)?.single()?.nodeIndex)
        assertNull("the members", before.nodeDiffsOrNull(moved.copy(participants = moved.participants.drop(1))))
        assertNull("the lead", before.nodeDiffsOrNull(moved.copy(roomHostId = rex.id.toString())))
        assertNull("the mode", before.nodeDiffsOrNull(moved.copy(roomMode = "")))
        assertNull("the crew task", before.nodeDiffsOrNull(moved.copy(crew = moved.crew!!.copy(task = null))))
    }

    @Test
    fun `the crew rebuilt for each streamed chunk is no change, its board moving on is`() {
        // B8d M12: the crew fields are judged by the diff's copy-equality guard, by value.
        val node = MessageNode.of(UIMessage.assistant("Vera: I"))
        val before = crewChat.copy(messageNodes = listOf(node)).toDto(crew = webCrew(crewChat, settings, board, today))
        val chunk = before.copy(
            messages = listOf(node.copy(messages = listOf(UIMessage.assistant("Vera: I think"))).toDto()),
            // What the stream builds for the next chunk: a new crew, equal to the last one.
            crew = webCrew(crewChat, settings, board, today),
        )
        assertTrue("a new instance", chunk.crew !== before.crew)
        assertEquals("a chunk is a node update, not a snapshot", 0, before.nodeDiffsOrNull(chunk)?.single()?.nodeIndex)

        val itemDone = board.map { if (it.id == "i2") it.copy(status = "done") else it }
        val boardMoved = chunk.copy(crew = webCrew(crewChat, settings, itemDone, today))
        assertNull("a task item done on the board is sent whole", before.nodeDiffsOrNull(boardMoved))
        val spent = crewChat.copy(roomConfig = crewChat.roomConfig.copy(spend = RoomSpend(day = today, usd = 0.5)))
        assertNull("the day's spend moving on too", before.nodeDiffsOrNull(chunk.copy(crew = webCrew(spent, settings, board, today))))
    }

    @Test
    fun `a reply or a whisper names a member of the crew chat, or is refused`() {
        assertEquals(rex.id, webCrewReplyTo(crewChat, rex.id.toString()))
        assertEquals("the lead is a member", lead.id, webCrewReplyTo(crewChat, " ${lead.id} "))
        assertThrows(BadRequestException::class.java) { webCrewReplyTo(crewChat, plain.id.toString()) }
        assertThrows(BadRequestException::class.java) { webCrewReplyTo(crewChat, "not-an-id") }
        assertThrows(BadRequestException::class.java) { webCrewReplyTo(Conversation(assistantId = lead.id, messageNodes = emptyList()), lead.id.toString()) }
        assertThrows(BadRequestException::class.java) { webCrewReplyTo(null, rex.id.toString()) }
    }

    @Test
    fun `a whisper or a hear-out names its member, and is never sent to everyone`() {
        assertEquals(rex.id, webCrewSend(crewChat, rex.id.toString(), whisper = true, hearOut = false))
        assertEquals(vera.id, webCrewSend(crewChat, vera.id.toString(), whisper = false, hearOut = true))
        assertNull("a plain message names nobody", webCrewSend(crewChat, null, whisper = false, hearOut = false))
        assertThrows(BadRequestException::class.java) { webCrewSend(crewChat, null, whisper = true, hearOut = false) }
        assertThrows(BadRequestException::class.java) { webCrewSend(crewChat, null, whisper = false, hearOut = true) }
        assertThrows(BadRequestException::class.java) { webCrewSend(crewChat, rex.id.toString(), whisper = true, hearOut = true) }
    }

    @Test
    fun `a split card's answer is a member of the split or settle, and closes the card as the phone does`() {
        val rexSaid = UIMessage.assistant("Train")
        val split = UIMessage(
            role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Or fly")), speakerId = vera.id,
            annotations = listOf(
                UIMessageAnnotation.RoomSplit(
                    positions = listOf(
                        me.rerere.ai.ui.SplitPositionItem(rex.id.toString(), "Train", rexSaid.id.toString()),
                        me.rerere.ai.ui.SplitPositionItem(vera.id.toString(), "Fly", Uuid.random().toString()),
                    ),
                ),
            ),
        )
        val chat = crewChat.copy(messageNodes = listOf(MessageNode.of(rexSaid), MessageNode.of(split)))
        assertEquals(rex.id.toString(), webSplitDecision(chat, split.id, " ${rex.id} "))
        assertEquals(SPLIT_SETTLE, webSplitDecision(chat, split.id, "settle"))
        assertThrows(BadRequestException::class.java) { webSplitDecision(chat, split.id, plain.id.toString()) }
        assertThrows(NotFoundException::class.java) { webSplitDecision(chat, rexSaid.id, "settle") }
        // B8c deferred 2: a member who has left the chat since is no longer an answer (the phone offers
        // only its roster), so the card is not closed for a reply that would then be refused.
        val rexLeft = chat.copy(participants = listOf(vera.id))
        assertThrows(ConflictException::class.java) { webSplitDecision(rexLeft, split.id, rex.id.toString()) }
        assertEquals(vera.id.toString(), webSplitDecision(rexLeft, split.id, vera.id.toString()))

        val decided = chat.withSplitDecided(split.id, rex.id.toString())
        val card = decided.messageNodes[1].currentMessage.annotations.filterIsInstance<UIMessageAnnotation.RoomSplit>().single()
        assertEquals(rex.id.toString(), card.decided)
        assertEquals("nothing else moves", chat.messageNodes[0], decided.messageNodes[0])
    }

    @Test
    fun `a browser's assistant settings never reach a crew member`() {
        // B8c deferred 4: /settings/assistant* refuse a crew member's id, as the pickers leave them out.
        requireWebEditableAssistant(settings, lead.id)
        assertThrows(NotFoundException::class.java) { requireWebEditableAssistant(settings, vera.id) }
        assertThrows(NotFoundException::class.java) { requireWebEditableAssistant(settings, Uuid.random()) }
    }

    @Test
    fun `those who spoke and left keep their face`() {
        val juno = Assistant(name = "Juno", tags = listOf(CREW_MEMBERS_TAG_ID))
        val deleted = Uuid.random()
        val chat = crewChat.copy(
            messageNodes = listOf(
                MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("old")), speakerId = juno.id)),
                MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("older")), speakerId = deleted)),
                MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("now")), speakerId = rex.id)),
            ),
        )
        val crew = webCrew(chat, settings.copy(assistants = settings.assistants + juno), board, today)!!
        assertEquals(listOf(juno.id.toString(), deleted.toString()), crew.speakers.map { it.id })
        assertEquals("Juno", crew.speakers[0].name)
        assertFalse(crew.speakers[0].gone)
        assertTrue(crew.speakers[1].gone)
        assertFalse("not offered to @", crew.mentions.any { it.name == "Juno" })
    }

    @Test
    fun `a crew member is never a browser's scope, pick or new chat's assistant`() {
        assertThrows(BadRequestException::class.java) { webAssistantScope(settings, rex.id.toString()) }
        assertEquals(lead.id, webAssistantScope(settings, lead.id.toString()))
        assertNull(webAssistantPickOrNull(settings, rex.id.toString()))
        assertEquals(plain.id, webAssistantPickOrNull(settings, plain.id.toString()))
    }
}
