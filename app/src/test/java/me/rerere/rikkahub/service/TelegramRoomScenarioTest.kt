package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.async
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.FakeTelegramTurnOutput
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * B6 in the real engine: a room answering the owner's Telegram message reaches Telegram as a
 * group. The host's answer goes out under its name the moment it is done (while a colleague is
 * still writing), each colleague's reply follows as its own message, and the members' emoji on the
 * host's answer become a Telegram reaction on it, or one short line when Telegram can't take it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramRoomScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val rex = Assistant(name = "Rex", roomRole = "travel and bookings")
    private val juno = Assistant(name = "Juno", roomRole = "budget")

    private fun rig(vararg members: Assistant) = ChatEngineRig { s ->
        s.copy(
            assistants = listOf(s.assistants.first().copy(name = "Axon")) + s.assistants.drop(1) + members,
            fastModelId = s.chatModelId,
        )
    }.also { rig = it }

    private fun room(rig: ChatEngineRig, vararg members: Assistant): Uuid {
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                // A work room: each member takes its own turn after the host and may only react.
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = members.map { it.id },
                    roomConfig = c.roomConfig.copy(kind = me.rerere.rikkahub.room.RoomKind.WORK),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    /** What the service does for one Telegram message: the turn, then its final posts. */
    private fun telegramTurn(rig: ChatEngineRig, id: Uuid, out: FakeTelegramTurnOutput, text: String) = rig.scope.async {
        val bridge = TelegramTurnBridge(rig.service, rig.settings, rig.scope, out)
        val ticket = rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text(text)))
        val baseline = {
            ticket.userMessageId?.let { userId -> rig.service.getConversationFlow(id).value.currentMessages.indexOfFirst { it.id == userId } }
                ?.takeIf { it >= 0 } ?: 0
        }
        bridge.awaitTurn(id, ticket, PLACEHOLDER, baseline)
        bridge.finish(id, PLACEHOLDER, baseline, generationError = null)
    }

    @Test
    fun `each agent's reply is its own message, the host's as soon as it is done, and Rex's thumbs-up is a reaction on it`() {
        val rig = rig(rex, juno)
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            // Rex's own turn after the host: a reaction. Then Juno's: a line.
            reply("REACT 👍"),
            reply("It books out by May, so book this week.", pauseAfterChunk = 1),
            reply("{}"),
            reply("{}"),
            reply("{}"),
            reply("{}"),
        )
        val id = room(rig, rex, juno)
        val out = FakeTelegramTurnOutput()

        val turn = telegramTurn(rig, id, out, "Where should we stay in Lisbon?")
        // Juno is still writing: the host's answer is already in Telegram, under its name.
        rig.awaitGate(rig.provider.gate(MODEL_ID, 3), timeoutMs = 10_000)
        rig.awaitState(id, timeoutMs = 5_000) { out.finals().isNotEmpty() }
        assertEquals(listOf("edit-html $PLACEHOLDER: **Axon**\nTry the Memmo Alfama."), out.finals())

        rig.provider.gate(MODEL_ID, 3).release()
        rig.drive(timeoutMs = 15_000) { turn.await() }

        assertEquals(
            listOf(
                "edit-html $PLACEHOLDER: **Axon**\nTry the Memmo Alfama.",
                "post: **Juno**\nIt books out by May, so book this week.",
                "react $PLACEHOLDER 👍",
            ),
            out.finals(),
        )
        assertTrue("Rex only reacted: no message of its own", out.events.none { "**Rex**" in it })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `an emoji Telegram does not offer as a reaction arrives as one short line after the round`() {
        val rig = rig(rex)
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            reply("REACT 😂"),
            reply("{}"),
            reply("{}"),
            reply("{}"),
        )
        val id = room(rig, rex)
        val out = FakeTelegramTurnOutput()

        val turn = telegramTurn(rig, id, out, "Where should we stay in Lisbon?")
        rig.drive(timeoutMs = 15_000) { turn.await() }

        assertEquals(listOf("edit-html $PLACEHOLDER: **Axon**\nTry the Memmo Alfama.", "send: Rex 😂"), out.finals())
    }

    @Test
    fun `a reaction Telegram refuses falls back to the short line`() {
        val rig = rig(rex)
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            reply("REACT 👍"),
            reply("{}"),
            reply("{}"),
            reply("{}"),
        )
        val id = room(rig, rex)
        val out = FakeTelegramTurnOutput(reactionsWork = false)

        val turn = telegramTurn(rig, id, out, "Where should we stay in Lisbon?")
        rig.drive(timeoutMs = 15_000) { turn.await() }

        assertEquals(
            listOf("edit-html $PLACEHOLDER: **Axon**\nTry the Memmo Alfama.", "react $PLACEHOLDER 👍", "send: Rex 👍"),
            out.finals(),
        )
    }

    @Test
    fun `CT-7 a crew task from Telegram relays its answer once, never a helper's words, and asks for the act's OK`() {
        // B7b, design R2: helpers work in chats of their own, so the room relay never sees them; the
        // act item is an attended turn whose card goes to Telegram; the task's final answer goes
        // out once, in the turn that writes it.
        val leadModel = me.rerere.ai.provider.Model(modelId = "lead-model", displayName = "Lead model", abilities = listOf(me.rerere.ai.provider.ModelAbility.TOOL))
        val rexModel = me.rerere.ai.provider.Model(modelId = "rex-model", displayName = "Rex model", abilities = listOf(me.rerere.ai.provider.ModelAbility.TOOL))
        val junoModel = me.rerere.ai.provider.Model(modelId = "juno-model", displayName = "Juno model", abilities = listOf(me.rerere.ai.provider.ModelAbility.TOOL))
        val crewRex = Assistant(name = "Rex", chatModelId = rexModel.id, tags = listOf(me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID), enableMemory = false)
        val crewJuno = Assistant(name = "Juno", chatModelId = junoModel.id, tags = listOf(me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID), enableMemory = false)
        val clock = me.rerere.ai.core.Tool(name = "get_time_info", description = "test tool", execute = { listOf(UIMessagePart.Text("""{"time":"10:00"}""")) })
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        val note = me.rerere.ai.core.Tool(name = "send_note", description = "test tool", needsApproval = { true }, execute = { input ->
            sent += input.toString()
            listOf(UIMessagePart.Text("sent"))
        })
        val rig = ChatEngineRig(listOf(clock, note)) { s ->
            val provider = s.providers.single() as me.rerere.ai.provider.ProviderSetting.OpenAI
            s.copy(
                providers = listOf(provider.copy(models = provider.models + leadModel + rexModel + junoModel)),
                assistants = listOf(
                    s.assistants.first().copy(
                        name = "Axon",
                        chatModelId = leadModel.id,
                        subAgents = listOf(
                            me.rerere.rikkahub.subagent.SubAgentProfile(name = "Rex", linkedAssistantId = crewRex.id),
                            me.rerere.rikkahub.subagent.SubAgentProfile(name = "Juno", linkedAssistantId = crewJuno.id),
                        ),
                    ),
                ) + s.assistants.drop(1) + crewRex + crewJuno,
            )
        }.also { rig = it }
        var n = 0
        rig.koin.loadModules(
            listOf(org.koin.dsl.module { single { me.rerere.rikkahub.room.RoomTaskStore(get(), newId = { n++; "${n}a1b2c3d-0000-4000-8000-000000000000" }) } }),
            allowOverride = true,
        )
        val spares = Array(12) { reply("[]") }
        val answer = "The museum opens 9 to 5 [#1a1b2c] and the note is sent [#2a1b2c]."
        rig.provider.script(
            "lead-model",
            me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.toolCall(
                "plan-1", "room_task",
                """{"action":"plan","items":[{"title":"Find the hours","assignee":"Rex","kind":"read"},{"title":"Send the note","assignee":"Juno","kind":"act"}]}""",
            ),
            reply("Rex looks; Juno sends."),
            reply("Next: the note."),
            reply("DONE"),
            reply(answer),
            *spares,
        )
        rig.provider.script(
            "rex-model",
            me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.toolCall("t-1", "get_time_info", "{}"),
            reply("Open 9 to 5."),
            reply("ALL OK"),
            *spares,
        )
        rig.provider.script(
            "juno-model",
            me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.toolCall("note-1", "send_note", """{"text":"9 to 5"}"""),
            me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.toolCall("done-2", "room_task", """{"action":"complete","task_id":"2a1b2c","result":"Sent"}"""),
            reply("Sent."),
            *spares,
        )
        rig.provider.script(MODEL_ID, *spares)
        val id = room(rig, crewRex, crewJuno)
        val out = FakeTelegramTurnOutput()

        val first = telegramTurn(rig, id, out, "Crew task: find the hours and send the note")
        rig.awaitState(id, timeoutMs = 60_000) { out.events.contains("approve send_note") }
        assertTrue("nothing sent before the OK", sent.isEmpty())
        rig.drive { rig.service.handleToolApproval(id, "note-1", approved = true) }
        rig.drive(timeoutMs = 30_000) { first.await() }
        val second = telegramTurn(rig, id, out, "Carry on")
        rig.drive(timeoutMs = 60_000) { second.await() }

        assertEquals(me.rerere.rikkahub.room.TeamPhase.DONE, rig.service.getConversationFlow(id).value.roomConfig.teamTask?.phase)
        assertEquals("the act ran once, after his OK", 1, sent.size)
        assertEquals("the act asked once", 1, out.events.count { it == "approve send_note" })
        assertEquals("the answer went out once: ${out.finals()}", 1, out.finals().count { answer in it })
        assertTrue("a helper's words never reach Telegram: ${out.events}", out.events.none { "Open 9 to 5." in it })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private companion object {
        const val PLACEHOLDER = 7L
    }
}
