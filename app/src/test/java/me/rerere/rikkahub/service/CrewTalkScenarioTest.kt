package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.room.ROOM_PASS_TOOL
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomPass
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * B7b, CT-8: talk mode is untouched when the room's members are crew members (the hidden
 * assistants B7a made from seats): an @name wakes only that member, a whisper reaches only its
 * member's round, and room_pass leaves no bubble. The fixtures of RoomInTurnScenarioTest,
 * RoomSocialScenarioTest and RoomPassScenarioTest, with migrated members.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewTalkScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val leonieModel = Model(modelId = "rig-leonie", displayName = "Leonie model")
    private val rexModel = Model(modelId = "rig-rex", displayName = "Rex model")

    /** Crew members, as the migration makes them: hidden-group assistants, memory off. */
    private val leonie = Assistant(name = "Leonie", chatModelId = leonieModel.id, tags = listOf(CREW_MEMBERS_TAG_ID), enableMemory = false)
    private val rex = Assistant(name = "Rex", chatModelId = rexModel.id, tags = listOf(CREW_MEMBERS_TAG_ID), enableMemory = false)

    /** The current assistant leads; Leonie and Rex are its seats' crew members. */
    private fun newRig(): ChatEngineRig = ChatEngineRig { s ->
        s.copy(
            providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + leonieModel + rexModel) },
            assistants = s.assistants.map {
                if (it.id == s.assistantId) {
                    it.copy(
                        subAgents = listOf(
                            SubAgentProfile(name = "Leonie", linkedAssistantId = leonie.id),
                            SubAgentProfile(name = "Rex", linkedAssistantId = rex.id),
                        ),
                    )
                } else {
                    it
                }
            } + leonie + rex,
        )
    }.also { rig = it }

    private fun crewChat(rig: ChatEngineRig, kind: RoomKind = RoomKind.SOCIAL): Uuid {
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(leonie.id, rex.id),
                    roomConfig = c.roomConfig.copy(kind = kind),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    private fun spares(n: Int = 8) = Array(n) { reply("{}") }

    private fun streamed(rig: ChatEngineRig) = rig.provider.requests.filter { it.streamed }

    private fun UIMessage.reactions() = annotations.filterIsInstance<UIMessageAnnotation.Reactions>().flatMap { it.items }

    @Test
    fun `CT-8 an @name wakes only that crew member`() {
        val rig = newRig()
        rig.provider.script(rexModel.modelId, reply("The 9:40, it is the fast one."), *spares())
        rig.provider.script(MODEL_ID, *spares())
        rig.provider.script(leonieModel.modelId, *spares())
        val id = crewChat(rig)

        rig.send(id, "@Rex which train?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "The 9:40, it is the fast one." } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertTrue(rig.provider.routerPrompts.isEmpty())
        assertEquals(listOf(rex.id), live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }.map { it.speakerId })
        assertEquals("nobody else was asked", listOf(rexModel.modelId), streamed(rig).map { it.modelId })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `CT-8 a whisper to a crew member reaches only her round`() {
        val rig = newRig()
        val secret = "act surprised, she doesn't know yet"
        rig.provider.script(leonieModel.modelId, reply("Got it."), *spares())
        rig.provider.script(MODEL_ID, *spares())
        rig.provider.script(rexModel.modelId, *spares())
        val id = crewChat(rig)

        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text(secret)), replyTo = leonie.id, whisper = true) }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Got it." } }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val seen = rig.provider.requests.filter { r -> r.streamed && r.messages.any { it.toText().contains(secret) } }
        assertTrue("her round ran", seen.isNotEmpty())
        assertTrue("only her model read it: ${seen.map { it.modelId }}", seen.all { it.modelId == leonieModel.modelId })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `CT-8 a crew member that calls room_pass leaves no bubble and is on record as passing`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, reply("Hey! Long time."), *spares())
        rig.provider.script(leonieModel.modelId, toolCall("p1", ROOM_PASS_TOOL, "{}"), *spares())
        rig.provider.script(rexModel.modelId, toolCall("p2", ROOM_PASS_TOOL, "{}"), *spares())
        val id = crewChat(rig)

        rig.send(id, "anyone around tonight?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Hey! Long time." } }
        rig.awaitIdle(id, timeoutMs = 10_000)
        val live = rig.awaitState(id, timeoutMs = 5_000) { c ->
            c.currentMessages.any { message ->
                message.role == MessageRole.USER && message.reactions().any { it.from == leonie.id.toString() && it.kind == RoomPass.REACTION_KIND }
            }
        }

        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
        assertEquals(listOf("Hey! Long time."), answers.map { it.toText() })
        assertTrue("no bubble of hers", live.currentMessages.none { it.speakerId == leonie.id })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
