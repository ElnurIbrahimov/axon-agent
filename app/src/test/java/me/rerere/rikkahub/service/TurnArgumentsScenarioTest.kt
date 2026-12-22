package me.rerere.rikkahub.service

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.agent.ports.MemorySnapshot
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.ReflectionPolicy
import me.rerere.rikkahub.data.ai.RoomPromptContext
import me.rerere.rikkahub.data.ai.TurnClock
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.ai.tools.ConversationSystemAddendum
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.OTHERS_REFUSAL
import me.rerere.rikkahub.data.ai.tools.TelegramOwnerChat
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.TelegramChatRepository
import me.rerere.rikkahub.room.RoomClaimStore
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomRoundRecord
import me.rerere.rikkahub.room.RoomStanding
import me.rerere.rikkahub.room.RoomTaskStore
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import me.rerere.rikkahub.testsupport.chat.LoopArguments
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Everything a turn tells the generation loop arrives there. The loop has a default for nearly all
 * of its forty-odd arguments, so one forgotten in a change still compiles and a rule is off without
 * a word: a shell call runs while he is away, a chat's own prompt is ignored. Here each kind of turn
 * is compared with a turn the loop is told nothing about ([LoopArguments]); what stays at its default
 * is named one by one, and in all turns together only one argument does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TurnArgumentsScenarioTest {

    private var rig: ChatEngineRig? = null
    private val ownerLookup = TelegramOwnerChat.lookup
    private val limited = mutableListOf<Uuid>()
    private val marked = mutableListOf<Uuid>()

    /** What the loop was told, one entry per streamed request. */
    private val told = CopyOnWriteArrayList<Map<String, Any?>>()

    @After
    fun tearDown() {
        TelegramOwnerChat.lookup = ownerLookup
        limited.forEach {
            ToolRuntimeLimits.clearConversationMaxToolSteps(it.toString())
            ConversationSystemAddendum.clear(it)
        }
        marked.forEach(HeadlessConversations::unmark)
        rig?.close()
    }

    private val leonie = Assistant(name = "Leonie")

    private val time = Tool(
        name = "get_time_info",
        description = "time",
        parameters = { InputSchema.Obj(buildJsonObject {}) },
        execute = { listOf(UIMessagePart.Text("""{"time":"12:00"}""")) },
    )

    private fun newRig(configure: (Settings) -> Settings = { it }): ChatEngineRig =
        ChatEngineRig(listOf(time)) { s -> configure(s.copy(enablePlanningPass = false, assistants = s.assistants + leonie)) }.also {
            rig = it
            it.provider.loopWasTold = { arguments -> told += arguments }
        }

    /** A turn of the loop that is told only what it cannot do without: everything else is its default. */
    private fun ChatEngineRig.untold(): Map<String, Any?> {
        provider.script(MODEL_ID, reply("Hello."))
        val now = settings.settingsFlow.value
        drive(timeoutMs = 10_000) {
            koin.get<GenerationLoop>()
                .generateText(settings = now, model = model, messages = listOf(UIMessage.user("hi")), assistant = now.assistants.first())
                .collect { }
        }
        return told.last()
    }

    private fun names(transformers: Any?): List<String> = (transformers as List<*>).map { it!!.javaClass.simpleName }

    @Test
    fun `his own turn and its second try pass on all there is to say`() {
        val rig = newRig { s ->
            s.copy(
                assistants = s.assistants.map {
                    if (it.id == s.assistantId) it.copy(enableMemory = true, useGlobalMemory = true, tokenBudgetHardCap = 1_000_000) else it
                },
            )
        }
        val assistantId = rig.settings.settingsFlow.value.assistantId
        val companion = rig.companionInMemory()
        val modes = setOf(Uuid.random())
        val books = setOf(Uuid.random())
        rig.drive {
            companion.recordTurn(assistantId.toString(), "an earlier chat")
            rig.koin.get<MemoryRepository>().addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "The owner's sister paints")
        }
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "get_time_info", "{}", usage = TokenUsage(promptTokens = 100, completionTokens = 10, totalTokens = 110)),
            // The reflection (no fast model set, so the chat model) finds a way on.
            reply("GUIDANCE: Read the south office too."),
            reply("Noon in both."),
        )
        val id = rig.newChat()
        // Held open as the chat screen holds it: a chat with no message yet lives in memory only.
        val session = rig.service.getOrCreateSession(id).also { it.acquire() }
        rig.service.updateConversationState(id) {
            it.copy(
                isEphemeral = true,
                customSystemPrompt = "You are a clock.",
                modeInjectionIds = modes,
                lorebookIds = books,
                workspaceCwd = "notes",
            )
        }
        limited += id
        ToolRuntimeLimits.setConversationMaxToolSteps(id.toString(), 1)
        ConversationSystemAddendum.set(id, "He writes from his watch.")

        rig.send(id, "What time is it at both offices?")
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertEquals("the first try and the second", 2, told.size)
        val (first, second) = told.toList()
        val untold = rig.untold()

        // Not said, because there is nothing to say in such a turn; probeTarget is the loop's own.
        assertEquals(
            listOf("continueReply", "continueTask", "othersRefusal", "othersTurn", "probeTarget", "replanNote", "room", "tokenBudgetBaseline"),
            LoopArguments.leftOut(first, untold),
        )
        // A second try has its note and the first one's cost, and is not reflected on again.
        assertEquals(
            listOf("continueReply", "continueTask", "othersRefusal", "othersTurn", "probeTarget", "room", "wrapUpStopReasons"),
            LoopArguments.leftOut(second, untold),
        )

        // The ones a mix-up could still pass off as said: two of one type, or a value of another turn.
        assertEquals(modes, first["conversationModeInjectionIds"])
        assertEquals(books, first["conversationLorebookIds"])
        assertEquals("You are a clock.", first["conversationSystemPrompt"])
        assertEquals("notes", first["workspaceCwd"])
        assertEquals(id, first["conversationId"])
        assertEquals(true, first["ephemeral"])
        assertEquals("He writes from his watch.", first["systemAddendum"])
        assertTrue(first["continuityNote"].toString(), first["continuityNote"].toString().startsWith("## Continuity"))
        assertEquals(listOf("The owner's sister paints"), (first["memories"] as List<*>).map { (it as MemorySnapshot).content })
        assertTrue((first["tools"] as List<*>).any { (it as Tool).name == "get_time_info" })
        assertSame("the line the chat shows", session.processingStatus, first["processingStatus"])
        assertEquals(1, first["maxSteps"])
        assertEquals(setOf("turn_budget"), first["wrapUpStopReasons"])
        assertEquals(
            listOf(
                "TimeReminderTransformer", "PromptInjectionTransformer", "PlaceholderTransformer", "DocumentAsPromptTransformer",
                "OcrTransformer", "ResearchDepthTransformer", "TemplateTransformer", "WorkspaceReminderTransformer",
            ),
            names(first["inputTransformers"]),
        )
        assertEquals(
            listOf("ThinkTagTransformer", "Base64ImageToLocalFileTransformer", "RegexOutputTransformer"),
            names(first["outputTransformers"]),
        )

        assertEquals("Read the south office too.", second["replanNote"])
        assertTrue(second["systemAddendum"].toString(), second["systemAddendum"].toString().contains("## Reflection\nRead the south office too."))
        assertEquals("what the first try cost still counts", 110L, second["tokenBudgetBaseline"])
        assertEquals(ReflectionPolicy.REFLECTION_MAX_EXTRA_STEPS, second["maxSteps"])
        // One budget of time for both: the same clock, the same end.
        assertSame(first["turnClock"], second["turnClock"])
        assertEquals(first["turnDeadlineMs"], second["turnDeadlineMs"])
        assertEquals(first["turnDeadlineMs"], (first["turnClock"] as TurnClock).deadlineMs)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `what only some turns have to say is said there`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, *Array(4) { reply("Done.") })

        // A room member's turn.
        val room = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(room) { c ->
                c.copy(
                    title = "Weekend",
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(leonie.id),
                    roomConfig = c.roomConfig.copy(kind = RoomKind.SOCIAL),
                )
            }
            rig.service.persistLiveState(room)
        }
        rig.send(room, "@Leonie is it noon?")
        rig.awaitIdle(room, timeoutMs = 10_000)
        val inARoom = told.single()

        // Someone else's turn, with no chat of his own set for the bot.
        TelegramOwnerChat.lookup = { null }
        val group = rig.newChat()
        rig.drive {
            rig.koin.get<TelegramChatRepository>()
                .upsert(TelegramChatEntity(chatId = -100_555L, conversationId = group.toString(), createdAtMs = 0, lastMessageAtMs = 0))
        }
        HeadlessConversations.markOwnerChannel(group)
        marked += group
        rig.service.sendMessageForTurn(group, listOf(UIMessagePart.Text("is it noon?")), ownerTyped = true, notPresent = true)
        rig.awaitState(group, timeoutMs = 10_000) { it.currentMessages.lastOrNull()?.toText() == "Done." }
        rig.awaitIdle(group, timeoutMs = 10_000)
        assertEquals(2, told.size)
        val someoneElses = told.last()

        // His Continue of a cut-off text, and of a task that ran out of steps.
        val textGoesOn = rig.continued(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("It is")), stopReason = "truncated"))
        val ran = UIMessagePart.Tool(toolCallId = "call-1", toolName = "get_time_info", input = "{}", output = listOf(UIMessagePart.Text("12:00")))
        val taskGoesOn = rig.continued(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(ran), stopReason = "max_steps"))
        assertEquals(4, told.size)
        val untold = rig.untold()

        assertNotNull(inARoom["room"])
        assertNull("a room has nudges of its own", inARoom["steering"])
        assertNull("a room does not reflect", inARoom["decideWrapUp"])
        assertEquals("so every forced stop gets its closing words", untold["wrapUpStopReasons"], inARoom["wrapUpStopReasons"])

        assertEquals(true, someoneElses["othersTurn"])
        val refusal = someoneElses["othersRefusal"] as String
        assertTrue("it says how he sets his own chat: $refusal", refusal.startsWith(OTHERS_REFUSAL) && refusal.length > OTHERS_REFUSAL.length)
        assertEquals(
            "nothing of his: no reading of photos by his model, no phone placeholders, no workspace",
            listOf(
                "TimeReminderTransformer", "PromptInjectionTransformer", "OthersPlaceholderTransformer", "DocumentAsPromptTransformer",
                "OthersOcrTransformer", "ResearchDepthTransformer", "TemplateTransformer",
            ),
            names(someoneElses["inputTransformers"]),
        )

        assertEquals("the same text goes on", true to false, textGoesOn["continueReply"] to textGoesOn["continueTask"])
        assertEquals("the task goes on", false to true, taskGoesOn["continueReply"] to taskGoesOn["continueTask"])

        // Whatever kind of turn: the questions a call is asked, and the rest of the wiring, are never left to the loop.
        val always = setOf(
            "awaitToolStartSaved", "conversationId", "hostGrantLive", "hostGrantUsed", "inputTransformers", "isHeadlessPerCallConsentBlock",
            "isToolAutoApproved", "onAfterToolExecution", "onBeforeModelRequest", "onModelStepStart", "outputTransformers", "parksWhenAway",
            "pauseHostGrant", "processingStatus", "refusesPersonalRead", "turnClock", "turnDeadlineMs", "workspaceDownloadOn",
        )
        mapOf("a room" to inARoom, "someone else" to someoneElses, "a text" to textGoesOn, "a task" to taskGoesOn).forEach { (kind, turn) ->
            assertEquals("left out for $kind", emptySet<String>(), always intersect LoopArguments.leftOut(turn, untold).toSet())
        }
        assertFalse("a member plans nothing of its own", (inARoom["settings"] as Settings).enablePlanningPass)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    /** The room part of a request is filled in the same way, from fifteen fields that may each be left out. */
    @Test
    fun `all a work room knows reaches the member he asks`() {
        val rig = newRig { s ->
            s.copy(
                assistants = s.assistants.map {
                    if (it.id == leonie.id) it.copy(roomRole = "knows the trains", roomVoice = "dry, a little rude") else it
                },
            )
        }
        rig.provider.script(MODEL_ID, reply("The 9:40."), reply("Two."), *Array(4) { reply("{}") })
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    title = "The trip",
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(leonie.id),
                    roomConfig = c.roomConfig.copy(
                        kind = RoomKind.WORK,
                        purpose = "Plan the lake trip",
                        standing = RoomStanding(agreed = "They go by train.", anchorId = "round-1"),
                        lastRound = RoomRoundRecord(anchorId = "round-1"),
                    ),
                )
            }
            rig.service.persistLiveState(id)
            rig.koin.get<RoomClaimStore>().add(id.toString(), leonie.id.toString(), "The lake road is closed", "the town's page", decision = false)
        }

        rig.send(id, "@Leonie which train?")
        val live = rig.awaitIdle(id, timeoutMs = 10_000)
        val asked = told.single()["room"] as RoomPromptContext
        val rules = asked.preamble
        assertTrue("what the room is for: $rules", rules.contains("Plan the lake trip"))
        assertTrue("who is good at what", rules.contains("knows the trains"))
        assertTrue("how to work with claims, as one is open", rules.contains("Team work lives on the board"))
        val cue = asked.cue.orEmpty()
        assertTrue("how she talks: $cue", cue.contains("dry, a little rude"))
        assertTrue("where the last round ended", cue.contains("They go by train."))
        assertTrue("what was claimed", cue.contains("The lake road is closed"))
        val question = live.currentMessages.first { it.role == MessageRole.USER }
        assertTrue("she writes into nothing that was there before", question.id in asked.replyOwner!!.sealed)
        assertEquals("$id/${leonie.id}", asked.cacheSessionId)
        assertNotNull("his notes while she works", asked.nudges)

        rig.drive { rig.koin.get<RoomTaskStore>().add(id.toString(), "Book the cabins") }
        rig.send(id, "@Leonie how many cabins are left?")
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertEquals(2, told.size)
        val onTheBoard = (told.last()["room"] as RoomPromptContext).cue.orEmpty()
        assertTrue("what is on the board: $onTheBoard", onTheBoard.contains("Book the cabins"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    /** What the loop is told when he taps Continue on [stopped]. */
    private fun ChatEngineRig.continued(stopped: UIMessage): Map<String, Any?> {
        val id = newChat(listOf(UIMessage.user("Is it noon?"), stopped))
        service.continueAtMessage(id, stopped)
        awaitIdle(id, timeoutMs = 10_000)
        return told.last()
    }
}
