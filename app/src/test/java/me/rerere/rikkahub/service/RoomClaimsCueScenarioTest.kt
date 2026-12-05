package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomClaimStore
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** C3: a member woken in a room reads the claims list in its cue, dispute and all. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomClaimsCueScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `the woken member's request carries the claims list`() {
        val rex = Assistant(name = "Rex", roomRole = "APIs")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Then we plan for 60."))
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                // Claims ride a work room (a chat room carries them only while a team task runs).
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = listOf(rex.id),
                    roomConfig = c.roomConfig.copy(kind = me.rerere.rikkahub.room.RoomKind.WORK),
                )
            }
            rig.service.persistLiveState(id)
            val claims = rig.koin.get<RoomClaimStore>()
            val claim = claims.add(id.toString(), host.toString(), "The API allows 100 calls a minute", "api docs", decision = false)!!
            claims.dispute(id.toString(), claim, rex.id.toString(), "it is 60 since v2")
        }

        rig.send(id, "@Rex what limit should we plan for?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Then we plan for 60." } }
        rig.awaitIdle(id)

        val sent = rig.provider.requests.joinToString("\n---\n") { request -> request.messages.joinToString("\n") { it.toText() } }
        assertTrue(sent, sent.contains("Claims and decisions so far:"))
        assertTrue(sent, sent.contains("The API allows 100 calls a minute") && sent.contains("Rex disputes: it is 60 since v2"))
    }
}
