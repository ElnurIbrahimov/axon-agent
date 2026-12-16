package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * B7c (design §2.2): a talk-only crew chat never starts a crew task. "Crew task: …" there is
 * answered as talk (here: the crew member he named answers), and no task, plan or board appears.
 * Work mode still starts one: CrewTaskScenarioTest (CT-1).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewTalkOnlyScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val rexModel = Model(modelId = "rig-rex", displayName = "Rex model")
    private val rex = Assistant(name = "Rex", chatModelId = rexModel.id, tags = listOf(CREW_MEMBERS_TAG_ID), enableMemory = false)

    private fun newRig(): ChatEngineRig = ChatEngineRig { s ->
        s.copy(
            providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + rexModel) },
            assistants = s.assistants.map {
                if (it.id == s.assistantId) it.copy(subAgents = listOf(SubAgentProfile(name = "Rex", linkedAssistantId = rex.id))) else it
            } + rex,
        )
    }.also { rig = it }

    private fun crewChat(rig: ChatEngineRig, kind: RoomKind): Uuid {
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = RoomMode.MENTION,
                    roomHostId = c.assistantId,
                    participants = listOf(rex.id),
                    roomConfig = c.roomConfig.copy(kind = kind),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    private fun spares(n: Int = 8) = Array(n) { reply("{}") }

    @Test
    fun `a talk-only crew chat answers Crew task as talk and starts no task`() {
        val rig = newRig()
        rig.provider.script(rexModel.modelId, reply("The 9:40 and the 11:10."), *spares())
        rig.provider.script(MODEL_ID, *spares())
        val id = crewChat(rig, RoomKind.SOCIAL)

        rig.send(id, "Crew task: find the train times @Rex")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "The 9:40 and the 11:10." } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertNull("no crew task in a talk-only crew chat", live.roomConfig.teamTask)
        assertEquals(
            "the member he named answered, as talk",
            listOf(rex.id),
            live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }.map { it.speakerId },
        )
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
